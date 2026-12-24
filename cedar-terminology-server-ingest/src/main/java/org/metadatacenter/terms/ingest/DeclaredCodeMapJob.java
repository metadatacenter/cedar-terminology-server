package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.eclipse.rdf4j.rio.helpers.AbstractRDFHandler;
import org.eclipse.rdf4j.rio.helpers.XMLParserSettings;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SnapshotStore.NotationRow;
import org.metadatacenter.terms.store.SourceKey;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Prepare a new, explicitly selected code map from literals in a verified root document.
 * This does not reproduce an old extraction. It neither loads imports nor changes the default map,
 * import record, catalog or input snapshot. The output is an isolated file for review.
 */
public final class DeclaredCodeMapJob {
  private DeclaredCodeMapJob() {}

  private static final String NCI = "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#";
  private static final String SKOS = "http://www.w3.org/2004/02/skos/core";

  record Review(String capture, int entries, long uncoded, String release, String notationDigest) {}

  public static void main(String[] args) throws Exception {
    if (args.length != 5 || !args[1].startsWith("bioportal:")) {
      throw new IllegalArgumentException(
          "Usage: DeclaredCodeMapJob CATALOG bioportal:ACRONYM CONTENT_ID RETAINED_DOWNLOAD NEW_FILE");
    }
    var catalog = Path.of(args[0]).toRealPath();
    try (var db = CatalogStore.openForRead(catalog.toString())) {
      var key = SourceKey.parse(args[1]);
      var snapshot = db.resolveVersion(key.sourceSystem(), key.acronym(), args[2]).orElseThrow();
      var review = prepare(key, catalog.resolveSibling(snapshot.requireFilePath()).toRealPath(),
          snapshot.versionId(), snapshot.fileHash(), Path.of(args[3]), Path.of(args[4]).toAbsolutePath());
      System.out.println(new ObjectMapper().writeValueAsString(review));
    }
  }

  static Review prepare(SourceKey key, Path input, String version, String hash, Path raw, Path output) throws Exception {
    if (!key.isBioPortal() || !Set.of("LOINC", "ICD10CM", "NCIT").contains(key.acronym()))
      throw new IllegalArgumentException("No reviewed code predicates for " + key);
    if (Files.exists(output) || Files.exists(Path.of(input + "-wal")) || Files.exists(Path.of(input + "-journal")))
      throw new IOException("Need a quiescent input and a new output path");
    Path work = Files.createTempDirectory(output.toAbsolutePath().getParent(), ".code-review-");
    try {
      Path temp = Files.copy(input, work.resolve("candidate.sqlite"));
      Review review;
      try (var db = SnapshotStore.openFile(temp.toString())) {
        if (!version.equals(db.normalizedContentHash(true)) || !db.damagedNotationMaps().isEmpty())
          throw new IOException("Snapshot or code map failed verification");
        if (db.getMeta(ExtractionProvenance.META_IMPORTS).isPresent() || db.notationsCaptured())
          throw new IOException("Use the normal replay path for recorded imports or captured codes");
        Path copy = Files.copy(raw, work.resolve(raw.getFileName().toString().endsWith(".gz") ? "input.gz" : "input"));
        var archive = IngestJob.verifyRetainedArchive(copy, hash, db.getMeta("archive_master_file").orElse(null));
        var base = DocumentBase.forReplay(db, key.sourceSystem(), key.acronym(), hash);
        String omitted = "NCIT".equals(key.acronym()) ? "http://protege.stanford.edu/plugins/owl/protege" : SKOS;
        var rows = assertions(archive.expanded(), key.acronym(), base.documentIri(), omitted);
        String capture = "root-assertions-v1:" + key.acronym() + ":" + hash + ":omitted=" + omitted;
        String original = db.notationMapDigest();
        db.initSchema();
        String digest = db.archiveNotationMap(rows, true, db.codeCaseSensitive(), capture, Instant.now().toString());
        var kept = db.notationMap(digest).orElseThrow();
        checkUnique(kept, Boolean.TRUE.equals(db.codeCaseSensitive()));
        if (!version.equals(db.normalizedContentHash(true)) || !original.equals(db.notationMapDigest())
            || !original.equals(db.computeNotationMapDigest()) || !db.damagedNotationMaps().isEmpty()
            || db.notationMaps().stream().noneMatch(m -> !m.current() && digest.equals(m.digest())
                && capture.equals(m.capture())))
          throw new IOException("Candidate failed identity or mapping verification");
        review = new Review(capture, kept.size(), db.conceptCount() - kept.size(), version, digest);
      }
      Files.move(temp, output);
      return review;
    } finally {
      try (var files = Files.walk(work)) {
        for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
      }
    }
  }

  // Rio reads explicit RDF statements, without an OWL import resolver or entailment.
  private static List<NotationRow> assertions(Path root, String acronym, String base, String omitted)
      throws IOException {
    boolean ncit = acronym.equals("NCIT");
    var parser = Rio.createParser(ncit ? RDFFormat.RDFXML : RDFFormat.TURTLE);
    parser.getParserConfig().set(XMLParserSettings.SECURE_PROCESSING, true)
        .set(XMLParserSettings.LOAD_EXTERNAL_DTD, false)
        .set(XMLParserSettings.EXTERNAL_GENERAL_ENTITIES, false)
        .set(XMLParserSettings.EXTERNAL_PARAMETER_ENTITIES, false);
    var imports = new HashSet<String>();
    var rows = new HashSet<NotationRow>();
    parser.setRDFHandler(new AbstractRDFHandler() {
      @Override public void handleStatement(Statement st) {
        String p = st.getPredicate().stringValue();
        if ("http://www.w3.org/2002/07/owl#imports".equals(p)) {
          if (!(st.getObject() instanceof IRI)) throw new IllegalArgumentException("Invalid import");
          imports.add(st.getObject().stringValue());
        }
        String property = switch (p) {
          case SKOS + "#notation" -> ncit ? null : "skos:notation";
          case NCI + "code" -> ncit ? "NCIT:code" : null;
          case NCI + "NHC0" -> ncit ? "NCIT:NHC0" : null;
          default -> null;
        };
        if (property == null) return;
        if (!(st.getSubject() instanceof IRI subject) || !(st.getObject() instanceof Literal value)
            || value.getLabel().isBlank()) throw new IllegalArgumentException("Malformed code assertion");
        rows.add(new NotationRow(subject.stringValue(), property, value.getLabel().trim()));
      }
    });
    try (var in = Files.newInputStream(root)) {
      parser.parse(in, base);
    }
    if (!imports.equals(Set.of(omitted))) throw new IOException("Unexpected import set, review the root first");
    return List.copyOf(rows);
  }

  static void checkUnique(List<NotationRow> rows, boolean sensitive) throws IOException {
    if (rows.isEmpty()) throw new IOException("No declared codes on held concepts");
    var codes = new HashSet<String>();
    var terms = new HashSet<String>();
    for (var row : rows) {
      if (!terms.add(row.conceptIri()) || !codes.add(sensitive ? row.value() : row.value().toLowerCase(Locale.ROOT)))
        throw new IOException("Non-unique code mapping requires review");
    }
  }
}
