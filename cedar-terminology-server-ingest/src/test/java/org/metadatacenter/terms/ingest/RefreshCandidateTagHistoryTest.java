package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SourceKey;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An ingest records the first activation of its release. A refresh records its activation in the served catalog, and
 * only when it changes the version {@code latest} names. The candidate's private history is never copied.
 */
class RefreshCandidateTagHistoryTest {

  private static final String BASE = "http://ex/";
  private static final SourceKey EX = SourceKey.bioPortal("EX");

  @TempDir Path directory;

  private Path live;
  private Path search;
  private Path work;
  private Path owl;
  private String base;

  @BeforeEach
  void serve() throws Exception {
    live = directory.resolve("catalog.sqlite");
    search = directory.resolve("index.sqlite");
    work = Files.createDirectory(directory.resolve("staging"));
    owl = directory.resolve("source.owl");
    write("animal", "dog");
    try (var catalog = CatalogStore.openFile(live.toString()); var index = SearchIndexStore.openFile(search.toString())) {
      catalog.initSchema();
      index.initSchema();
      base = new IngestJob(source()).ingestLatest(catalog, "EX", directory.resolve("snapshots")).versionId();
      new SearchIndexJob(catalog, index).indexOntology("EX", true, 0);
    }
  }

  @Test
  void ingestRecordsItsFirstActivationOnce() throws Exception {
    assertEquals(List.of("null>" + base + " ingest"), moves());
    try (var catalog = CatalogStore.openFile(live.toString())) {
      new IngestJob(source()).ingestLatest(catalog, "EX", directory.resolve("snapshots"));
      assertEquals(2, catalog.ingestHistory("EX").size(), "the same release is observed again");
    }
    assertEquals(List.of("null>" + base + " ingest"), moves());
  }

  @Test
  void activatingNewContentRecordsTheMoveAndAnAbortedActivationDoesNot() throws Exception {
    write("animal", "dog", "cat");
    var staged = stage();
    assertNotEquals(base, staged.version());
    assertEquals(List.of("null>" + base + " ingest"), moves(), "staging moves no served tag");

    // The history is the last write. Refusing it must undo the tag, the release and the index together.
    execute("CREATE TRIGGER refuse BEFORE INSERT ON version_tag_event BEGIN SELECT RAISE(ABORT,'stop'); END");
    assertThrows(SQLException.class, () -> activate(staged));
    execute("DROP TRIGGER refuse");
    assertEquals(List.of("null>" + base + " ingest"), moves());
    assertServed(base);

    // A served catalog from before history was recorded has no table for it.
    execute("DROP TABLE version_tag_event");
    activate(staged);
    assertEquals(List.of(base + ">" + staged.version() + " refresh-activation"), moves());
    assertServed(staged.version());
  }

  @Test
  void activatingEqualContentRecordsNoMove() throws Exception {
    var staged = stage();
    assertEquals(base, staged.version());
    activate(staged);
    assertServed(base);
    try (var catalog = CatalogStore.openForRead(live.toString())) {
      assertEquals(2, catalog.ingestHistory("EX").size(), "the refresh itself is recorded");
    }
    assertEquals(List.of("null>" + base + " ingest"), moves());
  }

  private RefreshCandidate.Outcome stage() throws Exception {
    var staged = RefreshCandidate.stage(live, work, "EX", base, source(), submission(), "1");
    assertEquals("Ready", staged.status(), staged.detail());
    return staged;
  }

  private void activate(RefreshCandidate.Outcome staged) throws Exception {
    RefreshCandidate.activate(live, search, work, "EX", base, staged.approval());
  }

  private List<String> moves() throws Exception {
    try (var catalog = CatalogStore.openForRead(live.toString())) {
      return catalog.tagHistory(EX, CatalogStore.TAG_LATEST).stream()
          .map(e -> e.previousVersionId() + ">" + e.versionId() + " " + e.reason()).toList();
    }
  }

  private void assertServed(String version) throws Exception {
    try (var catalog = CatalogStore.openForRead(live.toString());
         var index = SearchIndexStore.openForRead(search.toString())) {
      assertEquals(version, catalog.resolveLatest("EX").orElseThrow().versionId());
      assertEquals(version, index.indexedVersion("EX").orElseThrow());
    }
  }

  private void execute(String sql) throws Exception {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + live); var s = c.createStatement()) {
      s.executeUpdate(sql);
    }
  }

  private static Submission submission() {
    return new Submission(7, "v7", "2025-01-01", "OWL");
  }

  private SubmissionSource source() {
    return new SubmissionSource() {
      @Override
      public OntologyAccess accessInfo(String acronym) {
        return new OntologyAccess("public", null);
      }

      @Override
      public List<Submission> listSubmissions(String acronym) {
        return List.of(submission());
      }

      @Override
      public Submission latestSubmission(String acronym) {
        return submission();
      }

      @Override
      public Path download(String acronym, int submissionId, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        return Files.copy(owl, targetDir.resolve("source.owl"), StandardCopyOption.REPLACE_EXISTING);
      }
    };
  }

  /** Writes an ontology whose first class is the parent of the others. */
  private void write(String root, String... children) throws Exception {
    var manager = OWLManager.createOWLOntologyManager();
    var data = manager.getOWLDataFactory();
    var ontology = manager.createOntology(IRI.create(BASE + "ontology"));
    var parent = data.getOWLClass(IRI.create(BASE + root));
    manager.addAxiom(ontology, data.getOWLAnnotationAssertionAxiom(data.getRDFSLabel(), parent.getIRI(),
        data.getOWLLiteral(root)));
    for (String name : children) {
      var child = data.getOWLClass(IRI.create(BASE + name));
      manager.addAxiom(ontology, data.getOWLSubClassOfAxiom(child, parent));
      manager.addAxiom(ontology, data.getOWLAnnotationAssertionAxiom(data.getRDFSLabel(), child.getIRI(),
          data.getOWLLiteral(name)));
    }
    try (var out = Files.newOutputStream(owl)) {
      manager.saveOntology(ontology, out);
    }
  }
}
