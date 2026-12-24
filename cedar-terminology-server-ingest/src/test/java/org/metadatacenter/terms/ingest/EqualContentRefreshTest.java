package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.SourcePresentation;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLClass;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyManager;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A refresh whose candidate has the served release's content, but differs in something content identity leaves out,
 * keeps the served file. Search, a pinned lookup, code resolution and a clean rebuild of the index then all describe
 * that file: activation must not index the candidate it discarded.
 *
 * <p>The refresh is still recorded as an event. Its notation map binding is carried only when the held file has that
 * map, and activation is refused otherwise.
 */
class EqualContentRefreshTest {

  private static final String BASE = "http://ex/";
  private static final String DOG = BASE + "dog";

  /** What one fixture release asserts beyond its classes, preferred labels and hierarchy. */
  private record Enrichment(String notation, String synonym, String definition, boolean french, String authority) {}

  private static final Enrichment SERVED = new Enrichment("C-100", "hound", "A domesticated canid.", false, "Example");
  /** {@link #SERVED} with another code for the same concept, and so another notation map. */
  private static final Enrichment RECODED = new Enrichment("C-200", "hound", "A domesticated canid.", false, "Example");

  /** A served store holding one release, and the directory its candidates are staged in. */
  private record Live(Path catalog, Path search, Path work, String base, Path servedFile) {}

  /** What a refused or rolled-back activation must leave as it was. */
  private record State(String latest, int events, Map<String, String> bindings, Map<String, String> index,
                       String servedBytes) {}

  private Path tempDir;
  private Path sourceOwl;
  private Enrichment current = SERVED;

  @BeforeEach
  void setUp() throws Exception {
    tempDir = Files.createTempDirectory("equal-refresh");
    sourceOwl = tempDir.resolve("source.owl");
  }

  @AfterEach
  void tearDown() throws Exception {
    try (var paths = Files.walk(tempDir)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  @Test
  void aNotationOnlyChangeKeepsTheServedNotationsWhenTheServedFileArchivesItsMap() throws Exception {
    refreshWith(RECODED, true);
  }

  @Test
  void aNotationOnlyChangeIsRefusedUntilTheServedFileArchivesItsMap() throws Exception {
    Live store = serve();
    var staged = stage(store, RECODED, false);
    assertEquals(store.base(), staged.version());
    State before = state(store);
    List<String> files = files(store);

    assertThrows(IOException.class, () -> activate(store, staged.approval()));
    assertEquals(before, state(store));
    assertEquals(files, files(store), "a refused activation publishes no file");

    archiveObservedMap(candidateFile(store.work(), staged.approval()), store.servedFile());
    activate(store, staged.approval());
    assertBound(store, staged.approval(), 2);
    assertObserved(store, "v8", "C-200");
  }

  @Test
  void aDamagedArchivedMapIsNotBound() throws Exception {
    Live store = serve();
    var staged = stage(store, RECODED, false);
    archiveObservedMap(candidateFile(store.work(), staged.approval()), store.servedFile());
    execute(store.servedFile(), "UPDATE notation_map_entry SET value='C-999'");
    State before = state(store);

    assertThrows(IOException.class, () -> activate(store, staged.approval()));
    assertEquals(before, state(store));
  }

  @Test
  void newContentCarriesItsBindingInTheSameTransactionAsItsEvent() throws Exception {
    Live store = serve();
    // A served catalog from before bindings were recorded has no table for them.
    execute(store.catalog(), "DROP TABLE ingest_event_mapping");
    var staged = stage(store, RECODED, true);
    assertNotEquals(store.base(), staged.version());
    State before = state(store);

    // The tag moves last, after the event and its binding are written.
    execute(store.catalog(),
        "CREATE TRIGGER abort_switch BEFORE UPDATE ON version_tag BEGIN SELECT RAISE(ABORT,'stop'); END");
    assertThrows(SQLException.class, () -> activate(store, staged.approval()));
    assertEquals(before, state(store));
    assertFalse(hasBindings(store.catalog()), "the table created for the binding is rolled back with it");
    execute(store.catalog(), "DROP TRIGGER abort_switch");

    activate(store, staged.approval());
    assertBound(store, staged.approval(), 1);
    assertObserved(store, "v8", "C-200");
  }

  @Test
  void equalContentWithNoBindingTableIsRefusedBeforePublication() throws Exception {
    refuseCandidate(false, "DROP TABLE ingest_event_mapping");
  }

  @Test
  void newContentWithNoBindingRowIsRefusedBeforePublication() throws Exception {
    refuseCandidate(true, "DELETE FROM ingest_event_mapping");
  }

  @Test
  void aDifferentObservationMapIsRefusedBeforePublication() throws Exception {
    refuseCandidate(true, "UPDATE ingest_event_mapping SET notation_map_digest=lower(hex(zeroblob(32)))");
  }

  @Test
  void anEventForAnotherReleaseCannotSupplyTheApprovedArchive() throws Exception {
    Live store = serve();
    var staged = stage(store, RECODED, true);
    Path candidate = store.work().resolve(staged.approval());
    execute(candidate.resolve("catalog.sqlite"), "UPDATE ingest_event SET raw_file_hash='wrong'");
    assertThrows(IOException.class, () -> RefreshCandidate.fingerprint(candidate, SourceKey.bioPortal("EX"), store.base()));
  }

  private void refuseCandidate(boolean newContent, String change) throws Exception {
    Live store = serve();
    var staged = stage(store, RECODED, newContent);
    Path candidate = store.work().resolve(staged.approval());
    execute(candidate.resolve("catalog.sqlite"), change);
    // Re-approve the damaged candidate to exercise the semantic checks independently of file identity.
    String approval = RefreshCandidate.fingerprint(candidate, SourceKey.bioPortal("EX"), store.base());
    Files.move(candidate, store.work().resolve(approval));
    State before = state(store);
    List<String> files = files(store);

    assertThrows(IOException.class, () -> activate(store, approval));
    assertEquals(before, state(store));
    assertEquals(files, files(store));
  }

  @Test
  void aSynonymOnlyChangeKeepsTheServedSynonyms() throws Exception {
    refreshWith(new Enrichment("C-100", "pooch", "A domesticated canid.", false, "Example"));
  }

  @Test
  void aMultilingualLabelOnlyChangeKeepsTheServedLabels() throws Exception {
    refreshWith(new Enrichment("C-100", "hound", "A domesticated canid.", true, "Example"));
  }

  @Test
  void aDefinitionOnlyChangeKeepsTheServedDefinitions() throws Exception {
    refreshWith(new Enrichment("C-100", "hound", "A canine companion.", false, "Example"));
  }

  @Test
  void aPresentationOnlyChangeKeepsTheServedPresentation() throws Exception {
    refreshWith(new Enrichment("C-100", "hound", "A domesticated canid.", false, "Another authority"));
  }

  @Test
  void refreshActivationIsIsolatedBySourceSystemWhenTwoAuthoritiesShareAcronymAndBaseId() throws Exception {
    Path live = tempDir.resolve("catalog.sqlite");
    Path search = tempDir.resolve("index.sqlite");
    Path work = Files.createDirectory(tempDir.resolve("staging"));
    Path snaps = tempDir.resolve("snapshots");
    current = SERVED;
    writeOntology(sourceOwl, SERVED);
    String base;
    Path servedFile;
    try (var catalog = CatalogStore.openFile(live.toString());
         var index = SearchIndexStore.openFile(search.toString())) {
      catalog.initSchema();
      index.initSchema();
      base = new IngestJob(source()).ingestLatest(catalog, "EX", snaps).versionId();
      servedFile = file(catalog, base);
      String agroBase = new IngestJob(source()).withSourceSystem("agroportal").ingestLatest(catalog, "EX", snaps).versionId();
      assertEquals(base, agroBase, "both authorities share identical base content hash");
      new SearchIndexJob(catalog, index).indexOntology(org.metadatacenter.terms.store.SourceKey.bioPortal("EX"), true, 0);
      new SearchIndexJob(catalog, index).indexOntology(org.metadatacenter.terms.store.SourceKey.of("agroportal", "EX"), true, 0);
    }

    // 1. Equal-content refresh of bioportal:EX must succeed and never touch agroportal:EX
    current = new Enrichment("C-200", "hound", "A domesticated canid.", false, "Example");
    writeOntology(sourceOwl, current);
    var staged = RefreshCandidate.stage(live, work, "EX", base, source(), new Submission(8, "v8", "2025-01-02", "OWL"), "2");
    assertEquals("Ready", staged.status(), staged.detail());
    archiveObservedMap(candidateFile(work, staged.approval()), servedFile);
    RefreshCandidate.activate(live, search, work, "EX", base, staged.approval());

    try (var catalog = CatalogStore.openForRead(live.toString());
         var index = SearchIndexStore.openForRead(search.toString())) {
      assertEquals(base, catalog.resolveLatest("bioportal", "EX").orElseThrow().versionId());
      assertEquals(base, catalog.resolveLatest("agroportal", "EX").orElseThrow().versionId());
      assertEquals(2, catalog.ingestHistory("bioportal", "EX").size());
      assertEquals(1, catalog.ingestHistory("agroportal", "EX").size());
      assertEquals("C-100", index.term("EX", DOG).orElseThrow().notation());
    }
  }

  private void refreshWith(Enrichment candidate) throws Exception {
    refreshWith(candidate, false);
  }

  private void refreshWith(Enrichment candidate, boolean archiveMap) throws Exception {
    Live served = serve();
    Path live = served.catalog();
    Path search = served.search();
    Path work = served.work();
    String base = served.base();
    Path servedFile = served.servedFile();
    String servedBytes = IngestJob.sha256(servedFile);
    Map<String, String> servedIndex = indexed(search);

    current = candidate;
    writeOntology(sourceOwl, candidate);
    var staged = RefreshCandidate.stage(live, work, "EX", base, source(), new Submission(7, "v7", "2025-01-01", "OWL"),
        "1");
    assertEquals(base, staged.version(), "the candidate has the served content");
    assertEquals("Ready", staged.status(), staged.detail());
    try (var stage = CatalogStore.openForRead(work.resolve(staged.approval()).resolve("catalog.sqlite").toString())) {
      String candidateFile = stage.resolveLatest("EX").orElseThrow().requireFilePath();
      assertNotEquals(servedBytes, IngestJob.sha256(Path.of(candidateFile)),
          "the candidate differs outside content identity");
    }

    if (archiveMap) {
      archiveObservedMap(candidateFile(work, staged.approval()), servedFile);
      servedBytes = IngestJob.sha256(servedFile);
    }

    RefreshCandidate.activate(live, search, work, "EX", base, staged.approval());
    assertBound(served, staged.approval(), 2);

    try (var catalog = CatalogStore.openForRead(live.toString())) {
      assertEquals(base, catalog.resolveLatest("EX").orElseThrow().versionId());
      assertEquals(servedFile, file(catalog, base), "the served file is kept");
      assertEquals(2, catalog.ingestHistory("EX").size(), "the refresh is recorded as another observation");
    }
    assertEquals(servedBytes, IngestJob.sha256(servedFile), "the served file is unchanged");

    // Search describes the served file.
    Map<String, String> activated = indexed(search);
    assertEquals(servedIndex, activated);

    // A pinned lookup and code resolution read the served file.
    try (SnapshotStore store = SnapshotStore.openForRead(servedFile.toString())) {
      assertEquals(SERVED.notation(), SnapshotStore.servedNotation(store.notations(DOG)));
      assertEquals(SERVED.definition(), SnapshotStore.servedDefinition(store.definitions(DOG)));
      assertEquals(activated.get("term " + DOG), termLine(store));
    }

    // A clean rebuild of the index from the catalog reaches the same rows.
    Path rebuilt = tempDir.resolve("rebuilt.sqlite");
    try (var catalog = CatalogStore.openForRead(live.toString());
         var index = SearchIndexStore.openFile(rebuilt.toString())) {
      index.initSchema();
      new SearchIndexJob(catalog, index).indexOntology("EX", true, 0);
    }
    assertEquals(activated, indexed(rebuilt));
  }

  // -- fixtures

  /** Ingests and indexes {@link #SERVED} as EX. */
  private Live serve() throws Exception {
    Path live = tempDir.resolve("catalog.sqlite");
    Path search = tempDir.resolve("index.sqlite");
    Path work = Files.createDirectory(tempDir.resolve("staging"));
    current = SERVED;
    writeOntology(sourceOwl, SERVED);
    try (var catalog = CatalogStore.openFile(live.toString());
         var index = SearchIndexStore.openFile(search.toString())) {
      catalog.initSchema();
      index.initSchema();
      String base = new IngestJob(source()).ingestLatest(catalog, "EX", tempDir.resolve("snapshots")).versionId();
      new SearchIndexJob(catalog, index).indexOntology("EX", true, 0);
      return new Live(live, search, work, base, file(catalog, base));
    }
  }

  /** Stages {@code candidate} as release v8, with a further class when it must have new content. */
  private RefreshCandidate.Outcome stage(Live store, Enrichment candidate, boolean newContent) throws Exception {
    current = candidate;
    writeOntology(sourceOwl, candidate, newContent);
    var staged = RefreshCandidate.stage(store.catalog(), store.work(), "EX", store.base(), source(),
        new Submission(8, "v8", "2025-01-02", "OWL"), "1");
    assertEquals("Ready", staged.status(), staged.detail());
    return staged;
  }

  private static void activate(Live store, String approval) throws Exception {
    RefreshCandidate.activate(store.catalog(), store.search(), store.work(), "EX", store.base(), approval);
  }

  private static Path candidateFile(Path work, String approval) throws Exception {
    try (var stage = CatalogStore.openForRead(work.resolve(approval).resolve("catalog.sqlite").toString())) {
      return Path.of(stage.resolveLatest("EX").orElseThrow().requireFilePath());
    }
  }

  /** Archives the candidate's notation map in the served file, as a separate step before activation. */
  private static void archiveObservedMap(Path candidateFile, Path servedFile) throws Exception {
    try (var candidate = SnapshotStore.openForRead(candidateFile.toString());
         var held = SnapshotStore.openFile(servedFile.toString())) {
      assertNotEquals(candidate.notationMapDigest(), held.notationMapDigest());
      assertEquals(candidate.notationMapDigest(), held.archiveNotationMap(candidate.allNotations(),
          candidate.notationsCaptured(), candidate.codeCaseSensitive(), "test", "2025-01-02T00:00:00Z"));
    }
  }

  /** The candidate's event and binding are in the served catalog, and the held file has the map they name. */
  private static void assertBound(Live store, String approval, int expected) throws Exception {
    var observed = bindings(store.work().resolve(approval).resolve("catalog.sqlite"));
    assertEquals(1, observed.size());
    var binding = observed.entrySet().iterator().next();
    var served = bindings(store.catalog());
    assertEquals(expected, served.size());
    assertEquals(binding.getValue(), served.get(binding.getKey()));
    try (var catalog = CatalogStore.openForRead(store.catalog().toString())) {
      assertTrue(catalog.ingestHistory("EX").stream().anyMatch(e -> e.id().equals(binding.getKey())));
      try (var held = SnapshotStore.openForRead(catalog.resolveLatest("EX").orElseThrow().requireFilePath())) {
        assertTrue(held.notationMaps().stream().anyMatch(m -> m.digest().equals(binding.getValue())));
        assertTrue(held.damagedNotationMaps().isEmpty());
      }
    }
  }

  /** A lookup by {@code declared} version reaches a held map giving the dog {@code code}. */
  private static void assertObserved(Live store, String declared, String code) throws Exception {
    try (var catalog = CatalogStore.openForRead(store.catalog().toString())) {
      var release = catalog.resolveRelease("bioportal", "EX", new ReleaseSelector.Declared(declared)).orElseThrow();
      try (var held = SnapshotStore.openForRead(release.snapshot().requireFilePath())) {
        assertEquals(List.of(code), held.notationMap(release.notationMapDigest()).orElseThrow().stream()
            .filter(row -> DOG.equals(row.conceptIri())).map(SnapshotStore.NotationRow::value).toList());
      }
    }
  }

  private static State state(Live store) throws Exception {
    try (var catalog = CatalogStore.openForRead(store.catalog().toString())) {
      return new State(catalog.resolveLatest("EX").orElseThrow().versionId(), catalog.ingestHistory("EX").size(),
          bindings(store.catalog()), indexed(store.search()), IngestJob.sha256(store.servedFile()));
    }
  }

  private static List<String> files(Live store) throws Exception {
    try (var paths = Files.walk(store.catalog().resolveSibling("snapshots"))) {
      return paths.map(Path::toString).sorted().toList();
    }
  }

  private static void execute(Path database, String sql) throws Exception {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + database); var s = c.createStatement()) {
      s.executeUpdate(sql);
    }
  }

  private static boolean hasBindings(Path catalog) throws Exception {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + catalog); var s = c.createStatement();
         var rs = s.executeQuery("SELECT 1 FROM sqlite_master WHERE name='ingest_event_mapping'")) {
      return rs.next();
    }
  }

  /** Each bound event's notation map digest, by event id; empty for a catalog that records no bindings. */
  private static Map<String, String> bindings(Path catalog) throws Exception {
    Map<String, String> out = new TreeMap<>();
    if (!hasBindings(catalog)) return out;
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + catalog); var s = c.createStatement();
         var rs = s.executeQuery("SELECT event_id, notation_map_digest FROM ingest_event_mapping")) {
      while (rs.next()) out.put(rs.getString(1), rs.getString(2));
    }
    return out;
  }

  private static Path file(CatalogStore catalog, String version) throws Exception {
    String path = catalog.resolveVersion("EX", version).orElseThrow().requireFilePath();
    return catalog.baseDir().map(b -> b.resolve(path)).orElse(Path.of(path)).toAbsolutePath().normalize();
  }

  /** The index's rows for EX, as text: each term with its definition and notation, and each term's other names. */
  private static Map<String, String> indexed(Path search) throws Exception {
    Map<String, String> out = new TreeMap<>();
    try (var index = SearchIndexStore.openForRead(search.toString())) {
      out.put("version", index.indexedVersion("EX").orElseThrow());
      List<String> iris = List.of(BASE + "animal", DOG);
      for (String iri : iris) {
        var term = index.term("EX", iri).orElseThrow();
        out.put("term " + iri, term.prefLabel() + "|" + term.definition() + "|" + term.notation());
      }
      for (var entry : index.namesOf(iris).entrySet()) {
        List<String> names = new ArrayList<>();
        for (var name : entry.getValue()) {
          names.add(name.property() + "@" + name.lang() + "=" + name.value());
        }
        names.sort(null);
        out.put("names " + entry.getKey(), names.toString());
      }
    }
    return out;
  }

  private static String termLine(SnapshotStore store) throws Exception {
    return "dog|" + SnapshotStore.servedDefinition(store.definitions(DOG)) + "|"
        + SnapshotStore.servedNotation(store.notations(DOG));
  }

  private SubmissionSource source() {
    return new SubmissionSource() {
      @Override
      public OntologyAccess accessInfo(String acronym) {
        return new OntologyAccess("public", null);
      }

      @Override
      public List<Submission> listSubmissions(String acronym) {
        return List.of(new Submission(7, "v7", "2025-01-01", "OWL"));
      }

      @Override
      public Submission latestSubmission(String acronym) {
        return new Submission(7, "v7", "2025-01-01", "OWL");
      }

      @Override
      public SourcePresentation presentation(String acronym) {
        return new SourcePresentation("bioportal", current.authority(), Map.of(), Map.of());
      }

      @Override
      public Path download(String acronym, int submissionId, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        Path dest = targetDir.resolve("source.owl");
        Files.copy(sourceOwl, dest, StandardCopyOption.REPLACE_EXISTING);
        return dest;
      }
    };
  }

  private static void writeOntology(Path file, Enrichment enrichment) throws Exception {
    writeOntology(file, enrichment, false);
  }

  private static void writeOntology(Path file, Enrichment enrichment, boolean withCat) throws Exception {
    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    OWLOntology ont = m.createOntology(IRI.create(BASE + "ontology"));
    OWLClass animal = df.getOWLClass(IRI.create(BASE + "animal"));
    OWLClass dog = df.getOWLClass(IRI.create(DOG));
    m.addAxiom(ont, df.getOWLSubClassOfAxiom(dog, animal));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), animal.getIRI(), df.getOWLLiteral("animal")));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), dog.getIRI(), df.getOWLLiteral("dog", "en")));
    if (withCat) {
      OWLClass cat = df.getOWLClass(IRI.create(BASE + "cat"));
      m.addAxiom(ont, df.getOWLSubClassOfAxiom(cat, animal));
      m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), cat.getIRI(), df.getOWLLiteral("cat")));
    }
    if (enrichment.french()) {
      m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), dog.getIRI(),
          df.getOWLLiteral("chien", "fr")));
    }
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(
        df.getOWLAnnotationProperty(IRI.create("http://www.w3.org/2004/02/skos/core#altLabel")), dog.getIRI(),
        df.getOWLLiteral(enrichment.synonym())));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(
        df.getOWLAnnotationProperty(IRI.create("http://www.w3.org/2004/02/skos/core#notation")), dog.getIRI(),
        df.getOWLLiteral(enrichment.notation())));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(
        df.getOWLAnnotationProperty(IRI.create("http://purl.obolibrary.org/obo/IAO_0000115")), dog.getIRI(),
        df.getOWLLiteral(enrichment.definition())));
    try (OutputStream out = Files.newOutputStream(file)) {
      m.saveOntology(ont, out);
    }
  }
}
