package org.metadatacenter.terms.ingest;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.TagHistory;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.model.OWLOntologyManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Rebuilds the served snapshot of a relation-extracted vocabulary without the concepts its source
 * declares as properties.
 *
 * Earlier ingests made a concept of every subject carrying the label predicate, so a SKOS source
 * that declares its metadata fields as {@code owl:AnnotationProperty} with a {@code skos:prefLabel},
 * as HRAVS does, had each field served as a root concept. {@link RelationHierarchyExtractor} no
 * longer does. This job reads the properties declared in the retained download whose hash the catalog
 * records for the latest snapshot, and removes from a copy of that snapshot the concepts among them,
 * with their names, definitions, edges and relations. Nothing else in the copy changes, so it
 * differs from the served snapshot by those concepts alone.
 *
 * Re-extracting the download with the current extractor is the cross-check. Label rules have changed
 * since some snapshots were built, so a re-extraction can differ in other ways as well; those
 * differences are reported and left for a refresh of their own. Where a re-extraction differs in no
 * other way, its identity and roots must equal the copy's, or the job fails. It reports by default and writes
 * only under {@code --apply}, which registers the copy, moves {@code latest} to it if {@code latest}
 * still names the snapshot it replaces, and records a {@code reextract} event. Earlier snapshots stay
 * in the catalog, so a pin to one still resolves.
 */
public final class PropertyConceptRepairJob {

  private PropertyConceptRepairJob() {
  }

  /** What one source's repair removes, and how a re-extraction would differ besides. */
  record Outcome(String acronym, String oldVersion, String newVersion, int removed, int roots,
                 List<String> reextractionDiffers) {
  }

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      throw new IllegalArgumentException("Usage: PropertyConceptRepairJob catalog.sqlite [--apply] ACRONYM ...");
    }
    boolean apply = Arrays.asList(args).contains("--apply");
    List<String> acronyms = new ArrayList<>(Arrays.asList(args).subList(1, args.length));
    acronyms.remove("--apply");
    Path catalogPath = Path.of(args[0]).toAbsolutePath();
    if (!Files.isRegularFile(catalogPath)) {
      throw new IllegalArgumentException("Catalog missing: " + catalogPath);
    }
    // Snapshot paths in the catalog are relative to the directory that holds it.
    Path catalogDirectory = catalogPath.getParent();
    if (catalogDirectory == null) {
      throw new IllegalArgumentException("The catalog " + catalogPath + " is in no directory");
    }
    int stored = 0, unchanged = 0, failed = 0;
    try (CatalogStore catalog = apply ? CatalogStore.openFile(catalogPath.toString())
        : CatalogStore.openForRead(catalogPath.toString())) {
      if (apply) {
        catalog.setBusyTimeoutMillis(60_000);
      }
      for (String acronym : acronyms) {
        try {
          Outcome outcome = repair(catalog, catalogDirectory, acronym, apply);
          String status = outcome.removed() == 0 ? "UNCHANGED" : apply ? "STORED" : "REPAIRABLE";
          if (outcome.removed() == 0) unchanged++;
          else stored++;
          System.out.printf("%s\t%s\t%s\t%s\tremoved=%d\troots=%d%s%n", status, acronym, outcome.oldVersion(),
              outcome.newVersion(), outcome.removed(), outcome.roots(),
              outcome.reextractionDiffers().isEmpty() ? ""
                  : "\tre-extraction also differs: " + String.join("; ", outcome.reextractionDiffers()));
        } catch (Exception e) {
          failed++;
          System.out.println("FAILED\t" + acronym + "\t" + e);
        }
      }
    }
    System.out.printf("SUMMARY %s=%d unchanged=%d failed=%d%n", apply ? "stored" : "repairable", stored,
        unchanged, failed);
    if (failed > 0) {
      System.exit(1);
    }
  }

  static Outcome repair(CatalogStore catalog, Path base, String acronym, boolean apply) throws Exception {
    CatalogStore.SnapshotInfo old = catalog.resolveLatest(acronym)
        .orElseThrow(() -> new IllegalArgumentException("No latest snapshot for " + acronym));
    Path served = base.resolve(old.filePath());
    Path rawDir = base.resolve("snapshots").resolve(acronym).resolve("raw").toAbsolutePath();
    Path raw = PropertyBackfillJob.raw(rawDir, old.fileHash());
    if (raw == null) {
      throw new IllegalArgumentException("No retained download matches " + old.fileHash());
    }
    String archiveRoot;
    try (SnapshotStore existing = SnapshotStore.openForRead(served.toString())) {
      archiveRoot = existing.getMeta("archive_master_file").orElse(null);
    }
    Path loadable = IngestJob.stripOboImports(IngestJob.decompress(raw, archiveRoot));
    Set<String> declared;
    try (ExtractionContext context = replayContext(served, old, rawDir)) {
      declared = declaredProperties(loadable, context);
    }

    Path repaired = Files.createTempFile(served.getParent(), "property-concepts-", ".sqlite.tmp");
    Path extracted = Files.createTempFile(served.getParent(), "property-concepts-check-", ".sqlite.tmp");
    try {
      Files.copy(served, repaired, StandardCopyOption.REPLACE_EXISTING);
      String version;
      int removed;
      int roots;
      Set<String> rootSet;
      Set<String> before;
      try (SnapshotStore copy = SnapshotStore.openFile(repaired.toString())) {
        copy.initSchema();
        before = iris(copy);
        Set<String> gone = new HashSet<>(before);
        gone.retainAll(declared);
        copy.removeConcepts(gone);
        removed = gone.size();
        rootSet = new HashSet<>(copy.roots());
        roots = rootSet.size();
        // The repaired release is a new snapshot, so its identity is computed in the current canonical form.
        copy.selectContentFormat(SnapshotStore.CURRENT_CONTENT_FORMAT);
        version = copy.normalizedContentHash(true);
      }
      // The fixed extractor, run on the same download, is the cross-check. Where it reproduces the
      // served snapshot in every other respect, it must reach the same identity as the removal.
      List<String> notes = new ArrayList<>();
      try (SnapshotStore fresh = SnapshotStore.openFile(extracted.toString());
           SnapshotStore existing = SnapshotStore.openForRead(served.toString());
           ExtractionContext context = replayContext(served, old, rawDir)) {
        fresh.initSchema();
        String freshVersion = new IngestJob(null).extract(fresh, acronym,
            new Submission(0, "", "", old.format(), archiveRoot), loadable, context);
        if (!context.imports().refused().isEmpty()) {
          notes.add(context.imports().refused().size() + " unarchived imports read as empty documents");
        }
        Set<String> after = iris(fresh);
        Set<String> gone = new HashSet<>(before);
        gone.removeAll(after);
        List<String> drift = compare(existing, fresh, before, after, gone, declared);
        if (drift.isEmpty() && !freshVersion.equals(version)) {
          throw new IllegalStateException("Removal reached " + version + " but re-extraction reached " + freshVersion);
        }
        if (drift.isEmpty() && !rootSet.equals(new HashSet<>(fresh.roots()))) {
          throw new IllegalStateException("Removal and re-extraction serve different roots");
        }
        notes.addAll(drift);
      }
      Outcome outcome = new Outcome(acronym, old.versionId(), version, removed, roots, notes);
      if (apply && removed > 0) {
        store(catalog, base, old, repaired, version, raw, served);
      }
      return outcome;
    } finally {
      Files.deleteIfExists(repaired);
      Files.deleteIfExists(extracted);
    }
  }

  /** The differences between the served snapshot and a re-extraction other than removing declared properties. */
  static List<String> compare(SnapshotStore existing, SnapshotStore rebuilt, Set<String> before,
                              Set<String> after, Set<String> gone, Set<String> declared) throws Exception {
    List<String> drift = new ArrayList<>();
    Set<String> added = new HashSet<>(after);
    added.removeAll(before);
    if (!added.isEmpty()) drift.add(added.size() + " concepts added");
    Set<String> undeclared = new HashSet<>(gone);
    undeclared.removeAll(declared);
    if (!undeclared.isEmpty()) drift.add(undeclared.size() + " removed concepts are not declared properties");
    Function<Object, Boolean> kept = iri -> !gone.contains((String) iri);
    differs(drift, "concept states",
        existing.allConceptStates().stream().filter(s -> kept.apply(s.iri())).collect(Collectors.toSet()),
        new HashSet<>(rebuilt.allConceptStates()));
    differs(drift, "names",
        existing.allLabels().stream().filter(l -> kept.apply(l.conceptIri())).collect(Collectors.toSet()),
        new HashSet<>(rebuilt.allLabels()));
    differs(drift, "definitions",
        existing.allDefinitions().stream().filter(d -> kept.apply(d.conceptIri())).collect(Collectors.toSet()),
        new HashSet<>(rebuilt.allDefinitions()));
    differs(drift, "edges",
        existing.allEdgesWithPredicates().stream().filter(e -> kept.apply(e[0]) && kept.apply(e[1]))
            .map(Arrays::asList).collect(Collectors.toSet()),
        rebuilt.allEdgesWithPredicates().stream().map(Arrays::asList).collect(Collectors.toSet()));
    differs(drift, "relations",
        existing.allRelations().stream().filter(r -> kept.apply(r[0]) && kept.apply(r[2]))
            .map(Arrays::asList).collect(Collectors.toSet()),
        rebuilt.allRelations().stream().map(Arrays::asList).collect(Collectors.toSet()));
    differs(drift, "properties", new HashSet<>(existing.properties().all()), new HashSet<>(rebuilt.properties().all()));
    return drift;
  }

  private static <T> void differs(List<String> drift, String what, Set<T> expected, Set<T> actual) {
    if (!expected.equals(actual)) {
      Set<T> missing = new HashSet<>(expected);
      missing.removeAll(actual);
      Set<T> extra = new HashSet<>(actual);
      extra.removeAll(expected);
      drift.add(what + " differ (" + missing.size() + " lost, " + extra.size() + " gained; for example "
          + example(missing) + " became " + example(extra) + ")");
    }
  }

  private static String example(Set<?> rows) {
    return rows.stream().map(r -> r instanceof List<?> l ? l.toString() : String.valueOf(r)).sorted()
        .findFirst().orElse("nothing");
  }

  private static Set<String> iris(SnapshotStore store) throws Exception {
    Set<String> out = new LinkedHashSet<>();
    for (SnapshotStore.ConceptState s : store.allConceptStates()) out.add(s.iri());
    return out;
  }

  /**
   * The context a re-extraction of the served release runs under: the base it recorded, its import manifest
   * replayed without the network (or every unbundled import answered as missing, for a release that predates
   * manifests), and the current canonical form, which the repaired release is identified in.
   */
  private static ExtractionContext replayContext(Path served, CatalogStore.SnapshotInfo old, Path rawDir)
      throws Exception {
    try (SnapshotStore existing = SnapshotStore.openForRead(served.toString())) {
      DocumentBase base = DocumentBase.forReplay(existing, old.sourceSystem(), old.acronym(), old.fileHash());
      ImportSession imports = ImportSession.forSnapshot(existing, rawDir, old.fileHash(), false, null);
      return new ExtractionContext(base, imports, SnapshotStore.CURRENT_CONTENT_FORMAT);
    }
  }

  private static Set<String> declaredProperties(Path loadable, ExtractionContext context) throws Exception {
    OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
    OWLOntology ont = context.imports().load(manager, loadable, context.base().documentIri(),
        new OWLOntologyLoaderConfiguration().setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT));
    return RelationHierarchyExtractor.declaredProperties(ont, Set.of());
  }

  private static void store(CatalogStore catalog, Path base, CatalogStore.SnapshotInfo old, Path temp,
                            String version, Path raw, Path served) throws Exception {
    String startedAt = Instant.now().toString();
    Path target = served.resolveSibling(version + ".sqlite");
    int classes;
    int edges;
    try (SnapshotStore rebuilt = SnapshotStore.openForRead(temp.toString())) {
      classes = (int) rebuilt.conceptCount();
      edges = rebuilt.allEdges().size();
    }
    catalog.inSnapshotTransaction(() -> {
      var existing = catalog.resolveVersion(old.acronym(), version);
      if (existing.isPresent() && !Files.isRegularFile(base.resolve(existing.get().filePath()))) {
        throw new java.io.IOException("Existing rebuilt snapshot is missing; restore it first");
      }
      if (existing.isEmpty()) {
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      }
      var provenance = catalog.snapshotProvenance(old.versionId(), old.acronym())
          .orElse(new CatalogStore.SnapshotProvenance(null, null, null));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(version, old.acronym(), old.declaredVersion(),
          old.releasedAt(), Instant.now().toString(), old.format(), old.hierarchyStatus(), classes, edges,
          base.relativize(target).toString(), old.fileHash(), old.licenseTier()), provenance);
      var current = catalog.resolveLatest(old.acronym());
      if (current.isPresent() && current.get().versionId().equals(old.versionId())) {
        catalog.setTag(SourceKey.DEFAULT_SYSTEM, old.acronym(), CatalogStore.TAG_LATEST, version,
            TagHistory.Reason.PROPERTY_CONCEPT_REPAIR);
      }
      catalog.recordIngestEvent(new CatalogStore.IngestEvent(UUID.randomUUID().toString(), old.acronym(),
          version, "reextract", "succeeded", provenance.backend(), provenance.submissionId(),
          old.declaredVersion(), old.releasedAt(), provenance.sourceDate(), startedAt, null,
          Instant.now().toString(), base.relativize(raw.toAbsolutePath()).toString(), old.fileHash(), null));
    });
  }
}
