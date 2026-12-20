package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A refresh whose candidate has the served release's content, but differs in something content identity leaves out,
 * keeps the served file. Search, a pinned lookup, code resolution and a clean rebuild of the index then all describe
 * that file: activation must not index the candidate it discarded.
 */
class EqualContentRefreshTest {

  private static final String BASE = "http://ex/";
  private static final String DOG = BASE + "dog";

  /** What one fixture release asserts beyond its classes, preferred labels and hierarchy. */
  private record Enrichment(String notation, String synonym, String definition, boolean french, String authority) {}

  private static final Enrichment SERVED = new Enrichment("C-100", "hound", "A domesticated canid.", false, "Example");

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
  void aNotationOnlyChangeKeepsTheServedNotations() throws Exception {
    refreshWith(new Enrichment("C-200", "hound", "A domesticated canid.", false, "Example"));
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
    try (var catalog = CatalogStore.openFile(live.toString());
         var index = SearchIndexStore.openFile(search.toString())) {
      catalog.initSchema();
      index.initSchema();
      base = new IngestJob(source()).ingestLatest(catalog, "EX", snaps).versionId();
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
    Path live = tempDir.resolve("catalog.sqlite");
    Path search = tempDir.resolve("index.sqlite");
    Path work = Files.createDirectory(tempDir.resolve("staging"));
    current = SERVED;
    writeOntology(sourceOwl, SERVED);
    String base;
    Path servedFile;
    try (var catalog = CatalogStore.openFile(live.toString());
         var index = SearchIndexStore.openFile(search.toString())) {
      catalog.initSchema();
      index.initSchema();
      base = new IngestJob(source()).ingestLatest(catalog, "EX", tempDir.resolve("snapshots")).versionId();
      new SearchIndexJob(catalog, index).indexOntology("EX", true, 0);
      servedFile = file(catalog, base);
    }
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

    RefreshCandidate.activate(live, search, work, "EX", base, staged.approval());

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
    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    OWLOntology ont = m.createOntology(IRI.create(BASE + "ontology"));
    OWLClass animal = df.getOWLClass(IRI.create(BASE + "animal"));
    OWLClass dog = df.getOWLClass(IRI.create(DOG));
    m.addAxiom(ont, df.getOWLSubClassOfAxiom(dog, animal));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), animal.getIRI(), df.getOWLLiteral("animal")));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), dog.getIRI(), df.getOWLLiteral("dog", "en")));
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
