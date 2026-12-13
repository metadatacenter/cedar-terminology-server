package org.metadatacenter.terms.ingest;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What one ontology's index rows hold, and when indexing an ontology is skipped. */
class SearchIndexJobTest {

  private static final String EX = "http://ex/";

  @TempDir Path dir;

  @Test
  void offlineLabelOrderServesAnExistingIndexAndStaysCurrentAfterReplacement() throws Exception {
    String path = dir.resolve("order.sqlite").toString();
    try (var writer = SearchIndexStore.openFile(path)) {
      writer.initSchema();
      writer.replaceOntology("EX", "v1", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", "a", "Cell", false, null, true, 2)), Map.of());
    }
    SearchIndexJob.main(new String[] {"--build-label-order", path});
    try (var reader = SearchIndexStore.openForRead(path);
         var writer = SearchIndexStore.openFile(path)) {
      var scope = List.of("EX");
      assertEquals("v1", reader.indexedVersion("EX").orElseThrow());
      assertEquals(1, reader.searchLabelPage("cell", scope, true, 0, 5, 10, null).terms());
      writer.replaceOntology("EX", "v2", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", "b", "Cell type", false, null, false, 0)), Map.of());
      var replaced = reader.searchLabelPages("cell", scope, 0, 5, 10, null, null, true);
      assertEquals(0, replaced.branches().terms());
      assertEquals("b", replaced.classes().hits().get(0).term().iri());
      assertTrue(writer.maintainsLabelOrder());
      assertEquals(1, writer.rebuildLabelOrder());
      assertEquals(replaced, reader.searchLabelPages("cell", scope, 0, 5, 10, null, null, true));
    }
  }

  @Test
  void offlineMarkingPreservesLegacyPagesAndVersions() throws Exception {
    String path = dir.resolve("index.sqlite").toString();
    var scope = List.of("EX");
    try (var index = SearchIndexStore.openFile(path)) {
      index.initSchema();
      index.replaceOntology("EX", "v1", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", "a", "Cell", false, null, true, 2),
          new SearchIndexStore.IndexedTerm("EX", "b", "cell type", false, null, false, 0)),
          Map.of("a", List.of(new SearchIndexStore.IndexedName("label", "en", "Cell"),
              new SearchIndexStore.IndexedName("prefLabel", "de", "Cell"),
              new SearchIndexStore.IndexedName("label", "fr", "CELL")),
              "b", List.of(new SearchIndexStore.IndexedName("synonym", "en", "Cell"))));
    }
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
         var st = db.createStatement()) {
      st.execute("ALTER TABLE name DROP COLUMN pref_copy");
    }
    var before = new java.util.ArrayList<SearchIndexStore.LabelPages>();
    try (var index = SearchIndexStore.openForRead(path)) {
      for (int i = 0; i < 3; i++) before.add(index.searchLabelPages("cell", scope, i, 1, 99, null, null, true));
    }
    SearchIndexJob.main(new String[] {"--mark-preferred-copies", path});
    try (var index = SearchIndexStore.openFile(path)) {
      assertEquals(0, index.markPreferredCopies());
      assertEquals("v1", index.indexedVersion("EX").orElseThrow());
      for (int i = 0; i < 3; i++) {
        assertEquals(before.get(i), index.searchLabelPages("cell", scope, i, 1, 99, null, null, true));
      }
    }
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
         var st = db.createStatement();
         var rs = st.executeQuery("SELECT SUM(pref_copy) FROM name")) {
      assertTrue(rs.next());
      assertEquals(2, rs.getInt(1));
    }
  }

  /**
   * A three-term snapshot: a root, a current child with names, and an obsolete child. Its property
   * extraction ran and found none.
   */
  private Path snapshot() throws Exception {
    Path file = dir.resolve("v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      s.addConcept(EX + "animal", "Animal");
      s.addConcept(EX + "cat", "Cat");
      s.addConcept(EX + "oldcat", "Old cat", true, EX + "cat");
      s.addEdge(EX + "cat", EX + "animal", "rdfs:subClassOf");
      s.addEdge(EX + "oldcat", EX + "animal", "rdfs:subClassOf");
      s.addLabels(List.of(
          new SnapshotStore.LabelRow(EX + "cat", "rdfs:label", "en", "Cat"),
          new SnapshotStore.LabelRow(EX + "cat", "skos:altLabel", "en", "Feline"),
          new SnapshotStore.LabelRow(EX + "cat", "rdfs:label", "fr", "Chat")));
      s.addDefinitions(List.of(
          new SnapshotStore.DefinitionRow(EX + "cat", "skos:definition", "fr", "Un petit felin."),
          new SnapshotStore.DefinitionRow(EX + "cat", "IAO:0000115", "en", "A small feline.")));
      // An extraction that kept properties and found none, as a current ingest records it.
      s.properties().write(List.of());
      s.materialize();
    }
    return file;
  }

  private static void catalogue(CatalogStore catalog, Path file, @Nullable Integer classCount) throws Exception {
    catalog.initSchema();
    catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("v1", "EX", "1", "2026-01-01",
        "2026-01-01T00:00:00Z", "OWL", "subsumption", classCount, 2, file.toString(), "v1", "public"));
    catalog.setTag("EX", CatalogStore.TAG_LATEST, "v1");
  }

  @Test
  void aTermsRowCarriesItsReplacementItsServedDefinitionAndItsOtherNames() throws Exception {
    Path file = snapshot();
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
         SearchIndexStore index = SearchIndexStore.openFile(dir.resolve("index.sqlite").toString())) {
      catalogue(catalog, file, 3);
      index.initSchema();

      SearchIndexJob.Outcome outcome = new SearchIndexJob(catalog, index).indexOntology("EX", false, 0);
      assertTrue(outcome.indexed());
      assertEquals("v1", outcome.versionId());
      assertEquals(3, outcome.terms());
      // The label row that repeats the preferred label is not a second name.
      assertEquals(2, outcome.names());

      SearchIndexStore.IndexedTerm cat = index.term("EX", EX + "cat").orElseThrow();
      assertEquals("A small feline.", cat.definition(), "English, from the definition property proper");
      assertFalse(cat.obsolete());
      assertNull(cat.replacedBy());
      SearchIndexStore.IndexedTerm old = index.term("EX", EX + "oldcat").orElseThrow();
      assertTrue(old.obsolete());
      assertEquals(EX + "cat", old.replacedBy());
      assertNull(old.definition());
      SearchIndexStore.IndexedTerm animal = index.term("EX", EX + "animal").orElseThrow();
      assertEquals(2, animal.descendantCount());
      assertTrue(animal.hasChildren());

      Map<String, List<SearchIndexStore.IndexedName>> names = index.namesOf(List.of(EX + "cat"));
      List<SearchIndexStore.IndexedName> catNames = names.get(SearchIndexStore.nameKey("EX", EX + "cat"));
      // The preferred label is held once, as itself, and the repeating rdfs:label row is not added.
      assertEquals(3, requireNonNull(catNames).size());
      assertTrue(catNames.contains(new SearchIndexStore.IndexedName("prefLabel", null, "Cat")));
      assertTrue(catNames.contains(new SearchIndexStore.IndexedName("skos:altLabel", "en", "Feline")));
      assertTrue(catNames.contains(new SearchIndexStore.IndexedName("rdfs:label", "fr", "Chat")));
    }
  }

  @Test
  void anOntologyAlreadyIndexedAtItsCurrentVersionIsSkippedUnlessForced() throws Exception {
    Path file = snapshot();
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
         SearchIndexStore index = SearchIndexStore.openFile(dir.resolve("index.sqlite").toString())) {
      catalogue(catalog, file, 3);
      index.initSchema();
      SearchIndexJob job = new SearchIndexJob(catalog, index);

      assertTrue(job.indexOntology("EX", false, 0).indexed());
      SearchIndexJob.Outcome again = job.indexOntology("EX", false, 0);
      assertFalse(again.indexed());
      assertEquals("already current", again.skipped());
      assertTrue(job.indexOntology("EX", true, 0).indexed());
    }
  }

  /** A snapshot ingested before properties were kept: it has no property extraction at all. */
  private Path snapshotWithoutPropertyExtraction() throws Exception {
    Path file = dir.resolve("v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      s.addConcept(EX + "animal", "Animal");
      s.materialize();
    }
    return file;
  }

  @Test
  void aSnapshotExtractedBeforePropertiesWereKeptIsCurrentOnceIndexed() throws Exception {
    Path file = snapshotWithoutPropertyExtraction();
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
         SearchIndexStore index = SearchIndexStore.openFile(dir.resolve("index.sqlite").toString())) {
      catalogue(catalog, file, 1);
      index.initSchema();
      SearchIndexJob job = new SearchIndexJob(catalog, index);

      assertTrue(job.indexOntology("EX", false, 0).indexed());
      assertTrue(index.properties().version("EX").isEmpty(), "the index records no property version for it");
      SearchIndexJob.Outcome again = job.indexOntology("EX", false, 0);
      assertFalse(again.indexed());
      assertEquals("already current", again.skipped());
    }
  }

  @Test
  void aForcedRunIndexesASnapshotExtractedBeforePropertiesWereKept() throws Exception {
    Path file = snapshotWithoutPropertyExtraction();
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
         SearchIndexStore index = SearchIndexStore.openFile(dir.resolve("index.sqlite").toString())) {
      catalogue(catalog, file, 1);
      index.initSchema();
      SearchIndexJob job = new SearchIndexJob(catalog, index);

      assertTrue(job.indexOntology("EX", false, 0).indexed());
      SearchIndexJob.Outcome forced = job.indexOntology("EX", true, 0);
      assertTrue(forced.indexed());
      assertEquals(1, forced.terms());
    }
  }

  @Test
  void aSnapshotWhosePropertiesTheIndexLacksIsIndexedAgain() throws Exception {
    // The term rows are current but the property rows were never written, as an index built before
    // the two were published together can be.
    Path file = snapshot();
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
         SearchIndexStore index = SearchIndexStore.openFile(dir.resolve("index.sqlite").toString())) {
      catalogue(catalog, file, 3);
      index.initSchema();
      index.replaceOntology("EX", "v1", "2026-01-01T00:00:00Z", List.of(), Map.of());
      SearchIndexJob job = new SearchIndexJob(catalog, index);

      assertTrue(job.indexOntology("EX", false, 0).indexed());
      assertEquals("v1", index.properties().version("EX").orElseThrow());
      assertEquals("already current", job.indexOntology("EX", false, 0).skipped());
    }
  }

  @Test
  void anOntologyIsSkippedOnlyWhenItIsLargerThanTheLimitOrHasNoSnapshotToRead() throws Exception {
    Path file = snapshot();
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
         SearchIndexStore index = SearchIndexStore.openFile(dir.resolve("index.sqlite").toString())) {
      catalogue(catalog, file, 3);
      index.initSchema();
      SearchIndexJob job = new SearchIndexJob(catalog, index);

      assertEquals("larger than 2 classes (3)", job.indexOntology("EX", true, 2).skipped());
      assertTrue(job.indexOntology("EX", true, 3).indexed(), "an ontology exactly at the limit is indexed");
      assertEquals("no current snapshot", job.indexOntology("NONE", true, 0).skipped());
    }
  }

  @Test
  void aSnapshotWithNoClassCountIsNeverSkippedForSizeAndAMissingFileIsReported() throws Exception {
    Path file = snapshot();
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
         SearchIndexStore index = SearchIndexStore.openFile(dir.resolve("index.sqlite").toString())) {
      catalogue(catalog, file, null);
      index.initSchema();
      SearchIndexJob job = new SearchIndexJob(catalog, index);

      assertTrue(job.indexOntology("EX", true, 1).indexed());
      assertTrue(file.toFile().delete());
      String skipped = job.indexOntology("EX", true, 0).skipped();
      assertTrue(skipped != null && skipped.startsWith("snapshot file missing"), skipped);
    }
  }
}
