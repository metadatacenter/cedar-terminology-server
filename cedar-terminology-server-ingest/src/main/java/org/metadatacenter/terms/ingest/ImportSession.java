package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.io.IRIDocumentSource;
import org.semanticweb.owlapi.io.OWLOntologyDocumentSource;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLImportsDeclaration;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyCreationException;
import org.semanticweb.owlapi.model.OWLOntologyFactory;
import org.semanticweb.owlapi.model.OWLOntologyID;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.model.OWLOntologyManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.locks.ReadWriteLock;

/**
 * Answers every document an OWLAPI load reads besides the root, so that what an extraction reads is decided here and
 * recorded, never left to whatever an import IRI names at the time.
 *
 * <p>The session replaces each of the manager's ontology factories with one that intercepts the loads OWLAPI makes
 * for {@code owl:imports}. Each import IRI is answered once, in this order of precedence:
 * <ol>
 *   <li>a member of the download's own archive that the IRI names ({@link OntologyArchive.Bundle}), read from the
 *       verified download and recorded as {@code local};</li>
 *   <li>otherwise, by the session's mode:
 *     <ul>
 *       <li>{@link Mode#CAPTURE}, a live ingest: fetched through {@link ImportFetcher}, kept in the source's
 *           {@link ImportArchive} under its SHA-256 and recorded as {@code archived-fetch}; an import that cannot be
 *           fetched, including one under a scheme other than {@code http} or {@code https}, is recorded as
 *           {@code missing} with its reason. The manifest is written when the extraction is recorded.</li>
 *       <li>{@link Mode#REPLAY}, a re-extraction of a download that has a manifest: the archived document the
 *           manifest names, checked against its SHA-256 before the load begins; an import the manifest records as
 *           missing, or does not name, is missing. Nothing is fetched. A capture that needed no import beyond the
 *           download's own archive writes no manifest, and its replay answers every unbundled import as missing.</li>
 *       <li>{@link Mode#LEGACY_OFFLINE}, a re-extraction of a download retained before manifests existed: nothing is
 *           fetched, every such import is missing, and the session reports that it met one ({@link #refused}), so the
 *           caller can refuse a result the original extraction, which fetched it, may not have produced.</li>
 *       <li>{@link Mode#LEGACY_LIVE}, the same, when the operator has chosen to fetch such imports again: fetched
 *           through {@link ImportFetcher} and recorded as {@code live-fetch}, but not archived, since nothing proves
 *           the original extraction read the same bytes.</li>
 *     </ul>
 *   </li>
 * </ol>
 * A missing import is answered, in every mode, with a document that declares an ontology named by the import IRI and
 * nothing else, so a replay reproduces a miss exactly as the ingest met it. The declaration matters: OWLAPI merges an
 * imported document that declares no ontology into the document importing it and removes the import, which would
 * hide the miss from the record.
 *
 * <p>Every document is read under the IRI that named it, as OWLAPI reads a fetched import, so a relative IRI inside
 * an import or a bundled member never takes a local path ({@link DocumentBase}).
 */
final class ImportSession implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(ImportSession.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  /** The format of the {@code extraction_imports} record. */
  static final String RECORD_FORMAT = "CEDAR-extraction-imports-v2";

  /** How imports the download does not bundle are answered. */
  enum Mode {
    CAPTURE("archived-capture"),
    REPLAY("archived-replay"),
    LEGACY_OFFLINE("legacy-offline"),
    LEGACY_LIVE("legacy-live");

    private final String label;

    Mode(String label) {
      this.label = label;
    }

    String label() {
      return label;
    }
  }

  /** How one requested import was answered. */
  record Request(String requestedIri, String origin, @Nullable String sha256, @Nullable String member,
                 @Nullable String finalUrl, @Nullable String reason) {}

  private record Answer(Request request, Path file) {}

  private final Mode mode;
  private @Nullable String rootVersionIri;
  private final @Nullable ImportArchive archive;
  private final @Nullable ImportFetcher fetcher;
  private final @Nullable String rawFileHash;
  private final ImportArchive.@Nullable Manifest manifest;
  private final Path workDir;
  private final Map<String, Path> verified = new LinkedHashMap<>();
  private final Map<String, Answer> answers = new TreeMap<>();
  // Scoped to the current manager load. Other extraction passes may reuse the same session.
  private final Map<String, AnonymousImport> anonymous = new TreeMap<>();
  private int importDepth;
  private int importAttempts;
  private final List<ImportFetcher.Fetched> fetched = new ArrayList<>();
  private boolean deferredQudtAnnotation;
  private final TreeSet<String> refused = new TreeSet<>();
  private OntologyArchive.@Nullable Bundle bundle;
  private ImportArchive.@Nullable Manifest written;

  private ImportSession(Mode mode, @Nullable ImportArchive archive, @Nullable ImportFetcher fetcher,
                        @Nullable String rawFileHash, ImportArchive.@Nullable Manifest manifest) throws IOException {
    this.mode = mode;
    this.archive = archive;
    this.fetcher = fetcher;
    this.rawFileHash = rawFileHash;
    this.manifest = manifest;
    this.workDir = Files.createTempDirectory("cedar-imports-");
  }

  /**
   * A live ingest of the download {@code rawFileHash} retained in {@code rawDir}: every import the download does not
   * bundle is fetched and archived beside it.
   */
  static ImportSession capture(Path rawDir, String rawFileHash, ImportFetcher fetcher) throws IOException {
    return new ImportSession(Mode.CAPTURE, new ImportArchive(rawDir), fetcher, rawFileHash, null);
  }

  /**
   * A re-extraction of the download {@code rawFileHash} under the manifest {@code manifestName}, without the network.
   * The manifest and every document it names are checked before this returns.
   *
   * @throws IOException when the manifest or an archived document is missing or holds other bytes
   */
  static ImportSession replay(Path rawDir, String rawFileHash, String manifestName) throws IOException {
    ImportArchive archive = new ImportArchive(rawDir);
    ImportArchive.Manifest manifest = archive.read(manifestName, rawFileHash);
    ImportSession session = new ImportSession(Mode.REPLAY, archive, null, rawFileHash, manifest);
    try {
      for (ImportArchive.FetchedImport f : manifest.fetched()) {
        if (!session.verified.containsKey(f.sha256())) {
          session.verified.put(f.sha256(), archive.expandVerified(f.sha256(), f.bytes(), session.workDir));
        }
      }
      return session;
    } catch (IOException e) {
      session.close();
      throw e;
    }
  }

  /**
   * A re-extraction of the download {@code rawFileHash}, whose capture needed no import beyond the download's own
   * archive and so wrote no manifest: every import the download does not bundle is missing, as none was met.
   */
  static ImportSession replayWithoutImports(String rawFileHash) throws IOException {
    return new ImportSession(Mode.REPLAY, null, null, rawFileHash, ImportArchive.Manifest.none(rawFileHash));
  }

  /**
   * A re-extraction of a download retained before import manifests existed. With {@code live} false nothing is
   * fetched and every import the download does not bundle is refused; with {@code live} true such imports are
   * fetched again, unarchived.
   */
  static ImportSession legacy(boolean live, @Nullable ImportFetcher fetcher) throws IOException {
    if (live && fetcher == null) throw new IllegalArgumentException("A live legacy session needs a fetcher");
    return new ImportSession(live ? Mode.LEGACY_LIVE : Mode.LEGACY_OFFLINE, null, live ? fetcher : null, null, null);
  }

  /**
   * The session that re-extracts {@code snapshot}, whose download {@code rawFileHash} is retained in {@code rawDir}:
   * a replay of the manifest the snapshot names; a replay without imports, for a snapshot whose capture needed none;
   * or, for a snapshot extracted before manifests, a legacy session.
   */
  static ImportSession forSnapshot(SnapshotStore snapshot, Path rawDir, String rawFileHash, boolean legacyLive,
                                   @Nullable ImportFetcher fetcher) throws IOException, SQLException {
    String manifest = recordedManifest(snapshot);
    if (manifest != null) {
      return replay(rawDir, rawFileHash, manifest);
    }
    if (capturedWithoutImports(snapshot)) {
      return replayWithoutImports(rawFileHash);
    }
    return legacy(legacyLive, fetcher);
  }

  /** Whether {@code snapshot} was captured, or replayed, under this session's rules and named no manifest. */
  static boolean capturedWithoutImports(SnapshotStore snapshot) throws SQLException {
    String recorded = snapshot.getMeta(ExtractionProvenance.META_IMPORTS).orElse(null);
    if (recorded == null) return false;
    try {
      var node = JSON.readTree(recorded);
      String recordedMode = node.path("mode").asText();
      return RECORD_FORMAT.equals(node.path("format").asText())
          && (Mode.CAPTURE.label().equals(recordedMode) || Mode.REPLAY.label().equals(recordedMode))
          && !node.path("manifest").isTextual();
    } catch (JsonProcessingException e) {
      return false;
    }
  }

  /** The import manifest a snapshot records it was extracted with, or null. */
  static @Nullable String recordedManifest(SnapshotStore snapshot) throws SQLException {
    String recorded = snapshot.getMeta(ExtractionProvenance.META_IMPORTS).orElse(null);
    if (recorded == null) return null;
    try {
      var node = JSON.readTree(recorded).path("manifest");
      return node.isTextual() && !node.asText().isBlank() ? node.asText() : null;
    } catch (JsonProcessingException e) {
      return null;
    }
  }

  /** Only the parsed root supplies release metadata. Imports can have unrelated version IRIs. */
  @Nullable String rootVersionIri() {
    return rootVersionIri;
  }

  Mode mode() {
    return mode;
  }

  /** The import IRIs a legacy offline session refused, sorted. */
  List<String> refused() {
    return List.copyOf(refused);
  }

  /** How each requested import was answered, by requested IRI. */
  List<Request> requests() {
    return answers.values().stream().map(Answer::request).toList();
  }

  /**
   * Binds {@code manager} to this session for documents imported by {@code rootDocument}. Call after
   * {@link SourceOrder#recordOn}, whose recording factory this wraps.
   */
  void install(OWLOntologyManager manager, Path rootDocument) throws OWLOntologyCreationException {
    try {
      bundle = OntologyArchive.bundle(rootDocument);
    } catch (IOException e) {
      throw new OWLOntologyCreationException("Cannot read the archive bundled with " + rootDocument.getFileName(), e);
    }
    List<OWLOntologyFactory> factories = new ArrayList<>();
    for (OWLOntologyFactory factory : manager.getOntologyFactories()) {
      factories.add(factory instanceof Interceptor ? factory : new Interceptor(factory, this));
    }
    manager.getOntologyFactories().set((Iterable<OWLOntologyFactory>) factories);
  }

  /**
   * Loads {@code file} into a manager bound to this session, under {@code documentIri}, with missing imports silent.
   */
  OWLOntology load(OWLOntologyManager manager, Path file, String documentIri, OWLOntologyLoaderConfiguration config)
      throws OWLOntologyCreationException {
    anonymous.clear();
    install(manager, file);
    Path prepared;
    try {
      prepared = QudtRoot.prepare(file, workDir);
    } catch (IOException e) {
      throw new OWLOntologyCreationException("Cannot prepare root document", e);
    }
    deferredQudtAnnotation = prepared != null;
    var document = new LocatedDocumentSource(prepared == null ? file : prepared, IRI.create(documentIri));
    var ontology = manager.loadOntologyFromOntologyDocument(document, config);
    if (prepared != null) QudtRoot.restore(ontology);
    return ontology;
  }

  /** The answer to an import IRI. Called by OWLAPI, through the interceptor, once per IRI. */
  private Answer answer(String iri) throws OWLOntologyCreationException {
    Answer known = answers.get(iri);
    if (known != null) return known;
    Answer answer = resolve(iri);
    answers.put(iri, answer);
    return answer;
  }

  private Answer resolve(String iri) throws OWLOntologyCreationException {
    OntologyArchive.Bundle b = bundle;
    Path member = b == null ? null : b.resolve(iri);
    if (b != null && member != null) {
      try {
        return new Answer(new Request(iri, "local", ImportArchive.sha256(member), b.member(member), null, null), member);
      } catch (IOException e) {
        throw new OWLOntologyCreationException("Cannot read bundled member " + member.getFileName(), e);
      }
    }
    switch (mode) {
      case CAPTURE -> {
        return fetch(iri, true);
      }
      case LEGACY_LIVE -> {
        return fetch(iri, false);
      }
      case REPLAY -> {
        ImportArchive.Manifest m = java.util.Objects.requireNonNull(manifest);
        ImportArchive.FetchedImport f = m.fetched(iri);
        if (f != null) {
          Path file = java.util.Objects.requireNonNull(verified.get(f.sha256()));
          return new Answer(new Request(iri, "archived-fetch", f.sha256(), null, f.finalUrl(), null), file);
        }
        ImportArchive.MissingImport miss = m.missing(iri);
        return missing(iri, miss != null ? miss.reason() : "not-in-manifest");
      }
      case LEGACY_OFFLINE -> {
        refused.add(iri);
        return missing(iri, "unarchived-legacy");
      }
      default -> throw new IllegalStateException(mode.toString());
    }
  }

  private Answer fetch(String iri, boolean keep) throws OWLOntologyCreationException {
    ImportFetcher f = java.util.Objects.requireNonNull(fetcher);
    try {
      ImportFetcher.Fetched doc = f.fetch(iri, workDir);
      if (keep) {
        // The archived copy is written before OWLAPI reads the fetched bytes, so what was read is what is kept.
        java.util.Objects.requireNonNull(archive).keep(doc.file(), doc.sha256());
        fetched.add(doc);
        log.info("Archived import {} ({} bytes, sha256 {})", iri, doc.bytes(), doc.sha256());
        return new Answer(new Request(iri, "archived-fetch", doc.sha256(), null, doc.finalUrl(), null), doc.file());
      }
      log.warn("Fetched import {} live for a download that predates import manifests; not archived", iri);
      return new Answer(new Request(iri, "live-fetch", doc.sha256(), null, doc.finalUrl(), null), doc.file());
    } catch (ImportFetcher.Unavailable e) {
      log.info("Import {} unavailable: {}", iri, e.getMessage());
      return missing(iri, e.reason());
    } catch (IOException e) {
      throw new OWLOntologyCreationException("Cannot archive import " + iri, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new OWLOntologyCreationException("Interrupted fetching import " + iri, e);
    }
  }

  private Answer missing(String iri, String reason) throws OWLOntologyCreationException {
    try {
      Path placeholder = workDir.resolve("missing-" + org.metadatacenter.terms.store.CanonicalFrames.hex(
          org.metadatacenter.terms.store.CanonicalFrames.sha256().digest(
              iri.getBytes(java.nio.charset.StandardCharsets.UTF_8))) + ".owl");
      Files.writeString(placeholder, "<?xml version=\"1.0\"?>\n"
          + "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\" "
          + "xmlns:owl=\"http://www.w3.org/2002/07/owl#\">\n"
          + "  <owl:Ontology rdf:about=\"" + xmlAttribute(iri) + "\"/>\n</rdf:RDF>\n");
      return new Answer(new Request(iri, "missing", null, null, null, reason), placeholder);
    } catch (IOException e) {
      throw new OWLOntologyCreationException("Cannot write the placeholder of missing import " + iri, e);
    }
  }

  private static String xmlAttribute(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
  }

  private static Map<String, Object> loadedDocument(String document, @Nullable Request request,
                                                     @Nullable OWLOntologyID id, int axioms) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("ontologyIri", id == null ? null : id.getOntologyIRI().map(IRI::toString).orElse(null));
    row.put("versionIri", id == null ? null : id.getVersionIRI().map(IRI::toString).orElse(null));
    row.put("document", document);
    row.put("origin", request == null ? "unknown" : request.origin());
    row.put("sha256", request == null ? null : request.sha256());
    if (request != null && request.member() != null) row.put("member", request.member());
    row.put("axioms", axioms);
    return row;
  }

  /**
   * Records in {@code store} what the extraction of {@code root} read ({@link ExtractionProvenance#META_IMPORTS}),
   * writing the manifest first when this session captured.
   */
  void record(OWLOntologyManager manager, OWLOntology root, SnapshotStore store) throws SQLException {
    var version = root.getOntologyID().getVersionIRI();
    rootVersionIri = version.isPresent() ? version.get().toString() : null;
    String manifestName = null;
    if (mode == Mode.CAPTURE) {
      // A manifest is kept only when an import needed the network, so a download that imports nothing, or only
      // what it bundles, leaves nothing beside it that a replay could later fail to find.
      boolean networked = answers.values().stream().anyMatch(a -> !"local".equals(a.request().origin()));
      manifestName = networked ? writeManifest().name() : null;
    } else if (mode == Mode.REPLAY) {
      manifestName = java.util.Objects.requireNonNull(manifest).name();
    }
    List<Map<String, Object>> loaded = new ArrayList<>();
    var accounted = new TreeSet<String>();
    TreeMap<String, String> missing = new TreeMap<>();
    for (OWLOntology member : root.getImportsClosure()) {
      for (OWLImportsDeclaration declaration : member.getImportsDeclarations()) {
        Answer a = answers.get(declaration.getIRI().toString());
        if (a != null && "missing".equals(a.request().origin())) {
          missing.put(declaration.getIRI().toString(), a.request().reason());
        } else if (manager.getImportedOntology(declaration) == null) {
          missing.put(declaration.getIRI().toString(), a == null ? "not-loaded" : "unparsable");
        }
      }
      if (member == root) continue;
      String document = manager.getOntologyDocumentIRI(member).toString();
      Answer a = answers.get(document);
      if (a != null && "missing".equals(a.request().origin())) continue;
      loaded.add(loadedDocument(document, a == null ? null : a.request(), member.getOntologyID(),
          member.getAxiomCount()));
      accounted.add(document);
    }
    for (var entry : answers.entrySet()) {
      String document = entry.getKey();
      Answer answer = entry.getValue();
      Request request = answer.request();
      if ("missing".equals(request.origin())) {
        missing.putIfAbsent(document, request.reason());
      } else if (!accounted.contains(document)) {
        AnonymousImport merge = anonymous.get(document);
        if (merge == null || !merge.verifiedIn(root, answer.file(), request)) {
          missing.putIfAbsent(document, "unconfirmed-load");
          continue;
        }
        var row = loadedDocument(document, request, null, merge.axioms().size());
        row.put("mergedInto", manager.getOntologyDocumentIRI(root).toString());
        row.put("verification", "anonymous-leaf-v1");
        loaded.add(row);
      }
    }
    anonymous.clear();
    loaded.sort(Comparator.comparing(row -> String.valueOf(row.get("document"))));
    List<Map<String, Object>> requests = new ArrayList<>();
    for (Answer a : answers.values()) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("requestedIri", a.request().requestedIri());
      row.put("origin", a.request().origin());
      row.put("sha256", a.request().sha256());
      if (a.request().member() != null) row.put("member", a.request().member());
      if (a.request().finalUrl() != null) row.put("finalUrl", a.request().finalUrl());
      if (a.request().reason() != null) row.put("reason", a.request().reason());
      requests.add(row);
    }
    List<Map<String, Object>> missingRows = new ArrayList<>();
    missing.forEach((iri, reason) -> {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("requestedIri", iri);
      row.put("reason", reason);
      missingRows.add(row);
    });
    Map<String, Object> record = new LinkedHashMap<>();
    record.put("format", RECORD_FORMAT);
    record.put("mode", mode.label());
    if (deferredQudtAnnotation) record.put("rootReader", "qudt-self-reference-v1");
    record.put("rawFileHash", rawFileHash);
    record.put("manifest", manifestName);
    record.put("loaded", loaded);
    record.put("requests", requests);
    record.put("missing", missingRows);
    try {
      store.setMeta(ExtractionProvenance.META_IMPORTS, JSON.writeValueAsString(record));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Cannot write the import record", e);
    }
  }

  /** Writes, once, the manifest of what this capture session fetched, found missing and found bundled. */
  ImportArchive.Manifest writeManifest() throws SQLException {
    if (mode != Mode.CAPTURE) throw new IllegalStateException("Only a capture writes a manifest");
    ImportArchive.Manifest m = written;
    if (m != null) return m;
    List<ImportArchive.FetchedImport> f = new ArrayList<>();
    for (ImportFetcher.Fetched doc : fetched) {
      f.add(new ImportArchive.FetchedImport(doc.requestedIri(), doc.finalUrl(), doc.sha256(), doc.bytes(),
          doc.contentType(), doc.fetchedAt()));
    }
    List<ImportArchive.MissingImport> miss = new ArrayList<>();
    List<ImportArchive.BundledImport> bundled = new ArrayList<>();
    for (Answer a : answers.values()) {
      Request r = a.request();
      if ("missing".equals(r.origin())) {
        miss.add(new ImportArchive.MissingImport(r.requestedIri(), String.valueOf(r.reason())));
      } else if ("local".equals(r.origin())) {
        bundled.add(new ImportArchive.BundledImport(r.requestedIri(), String.valueOf(r.member()),
            String.valueOf(r.sha256())));
      }
    }
    try {
      m = java.util.Objects.requireNonNull(archive).write(java.util.Objects.requireNonNull(rawFileHash), f, miss,
          bundled);
    } catch (IOException e) {
      throw new SQLException("Cannot write the import manifest", e);
    }
    written = m;
    return m;
  }

  @Override
  public void close() {
    try (var paths = Files.walk(workDir)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    } catch (IOException e) {
      log.warn("Could not remove import work directory {}: {}", workDir, e.toString());
    }
  }

  /**
   * The factory OWLAPI loads imports through. A document it is handed by IRI, as OWLAPI hands it every import, is
   * answered by the session; any other document, such as the root read from a local file, passes through.
   */
  private static final class Interceptor implements OWLOntologyFactory {
    private static final long serialVersionUID = 1L;
    private final OWLOntologyFactory delegate;
    private final transient ImportSession session;

    Interceptor(OWLOntologyFactory delegate, ImportSession session) {
      this.delegate = delegate;
      this.session = session;
    }

    @Override
    public OWLOntology createOWLOntology(OWLOntologyManager manager, OWLOntologyID ontologyID, IRI documentIRI,
                                         OWLOntologyCreationHandler handler) throws OWLOntologyCreationException {
      return delegate.createOWLOntology(manager, ontologyID, documentIRI, handler);
    }

    @Override
    public OWLOntology loadOWLOntology(OWLOntologyManager manager, OWLOntologyDocumentSource documentSource,
                                       OWLOntologyCreationHandler handler,
                                       OWLOntologyLoaderConfiguration configuration)
        throws OWLOntologyCreationException {
      if (documentSource instanceof IRIDocumentSource) {
        IRI document = documentSource.getDocumentIRI();
        session.anonymous.remove(document.toString());
        Answer answer = session.answer(document.toString());
        int attempt = ++session.importAttempts;
        session.importDepth++;
        try {
          var parsed = delegate.loadOWLOntology(manager, new LocatedDocumentSource(answer.file(), document),
              handler, configuration);
          // A nested request can disappear during parsing too. Reject even a seemingly empty
          // import list if a child load was attempted, and never credit a transitive merge to the root.
          if (session.importDepth == 1 && attempt == session.importAttempts && AnonymousImport.isLeaf(parsed)) {
            session.anonymous.put(document.toString(), new AnonymousImport(parsed.getAxioms()));
          }
          return parsed;
        } finally {
          session.importDepth--;
        }
      }
      return delegate.loadOWLOntology(manager, documentSource, handler, configuration);
    }

    @Override
    public boolean canCreateFromDocumentIRI(IRI documentIRI) {
      return delegate.canCreateFromDocumentIRI(documentIRI);
    }

    @Override
    public boolean canAttemptLoading(OWLOntologyDocumentSource documentSource) {
      return documentSource instanceof IRIDocumentSource || delegate.canAttemptLoading(documentSource);
    }

    @Override
    public void setLock(ReadWriteLock lock) {
      delegate.setLock(lock);
    }
  }
}
