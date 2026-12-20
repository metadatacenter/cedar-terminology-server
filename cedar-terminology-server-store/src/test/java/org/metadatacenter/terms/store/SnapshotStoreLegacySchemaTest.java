package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers snapshots written before a table existed (no definitions, notations or labels), the derived
 * label index when its proof table is missing or invalidated, and the rollback of a removal or an
 * index build that fails part way. The old shapes are produced by dropping tables with plain JDBC.
 */
class SnapshotStoreLegacySchemaTest {

  private static final String ROOT = "http://ex/root";
  private static final String HEART = "http://ex/heart";
  private static final String VALVE = "http://ex/valve";

  private static Path writeSnapshot(Path dir, String... droppedTables) throws Exception {
    Path file = dir.resolve("snapshot.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      s.addConcept(ROOT, "Root");
      s.addConcept(HEART, "Heart");
      s.addConcept(VALVE, "Valve");
      s.addEdge(HEART, ROOT, "rdfs:subClassOf");
      s.addEdge(VALVE, HEART, "rdfs:subClassOf");
      s.addLabels(List.of(
          new SnapshotStore.LabelRow(HEART, "rdfs:label", "fr", "coeur"),
          new SnapshotStore.LabelRow(HEART, "skos:altLabel", "en", "cardiac organ")));
      s.addDefinitions(List.of(new SnapshotStore.DefinitionRow(HEART, "IAO:0000115", "en", "A pump")));
      s.addNotations(List.of(new SnapshotStore.NotationRow(HEART, "skos:notation", "H-1")));
      s.materialize();
    }
    drop(file, droppedTables);
    return file;
  }

  private static void drop(Path file, String... tables) throws SQLException {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
         Statement s = c.createStatement()) {
      for (String table : tables) {
        s.executeUpdate("DROP TABLE " + table);
      }
    }
  }

  @Test
  void aSnapshotWithoutDefinitionsOrNotationsReadsAsHavingNone(@TempDir Path dir) throws Exception {
    Path file = writeSnapshot(dir, "definition", "notation");
    try (SnapshotStore s = SnapshotStore.openForRead(file.toString())) {
      assertTrue(s.definitions(HEART).isEmpty());
      assertEquals(0, s.definitionCount());
      assertTrue(s.allDefinitions().isEmpty());
      assertTrue(s.notations(HEART).isEmpty());
      assertEquals(0, s.notationCount());
      assertTrue(s.allNotations().isEmpty());
      assertFalse(s.matchesNotation(HEART, "H-1"));
      assertTrue(s.findByNotation("H-1").isEmpty());
      // A search still finds the concept by name and by identifier, without a notation lookup.
      assertEquals(HEART, s.searchByLabel("cardiac", false, 0).get(0).iri());
      assertEquals(HEART, s.searchByLabel(HEART, false, 0).get(0).iri());
    }
  }

  @Test
  void removingConceptsFromASnapshotWithoutDefinitionsOrNotationsStillWorks(@TempDir Path dir) throws Exception {
    Path file = writeSnapshot(dir, "definition", "notation");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.removeConcepts(List.of(HEART));
      assertFalse(s.contains(HEART));
      assertTrue(s.labels(HEART).isEmpty());
      // The valve lost its only parent and becomes a root.
      assertEquals(List.of(ROOT, VALVE), s.roots().stream().sorted().toList());
    }
  }

  @Test
  void aSnapshotWithoutALabelTableHasNoLanguageVariantsOrMatchedNames(@TempDir Path dir) throws Exception {
    Path file = writeSnapshot(dir, "label");
    try (SnapshotStore s = SnapshotStore.openForRead(file.toString())) {
      assertFalse(s.hasLabelTable());
      assertEquals(Optional.empty(), s.labelInLang(HEART, "fr"));
      assertTrue(s.matchingLabels(HEART, "coeur").isEmpty());
      assertTrue(s.synonyms(HEART).isEmpty());
      // Only the preferred label and identifier can match.
      assertTrue(s.searchByLabel("coeur", false, 0).isEmpty());
      assertEquals(HEART, s.searchByLabel("heart", false, 0).get(0).iri());
    }
  }

  @Test
  void removingConceptsFromASnapshotWithoutALabelTableStillWorks(@TempDir Path dir) throws Exception {
    Path file = writeSnapshot(dir, "label");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      assertFalse(s.hasLabelTable());
      s.removeConcepts(List.of(HEART));
      assertFalse(s.contains(HEART));
      assertTrue(s.contains(ROOT));
      assertTrue(s.contains(VALVE));
      assertEquals(0, s.definitionCount());
      assertEquals(0, s.notationCount());
      // The valve lost its only parent and becomes a root; the closure no longer passes through the heart.
      assertTrue(s.parents(VALVE).isEmpty());
      assertEquals(List.of(ROOT, VALVE), s.roots().stream().sorted().toList());
      assertTrue(s.ancestors(VALVE).isEmpty());
      assertFalse(s.hasLabelTable());
    }
  }

  @Test
  void aFailedRemovalLeavesTheSnapshotAsItWas(@TempDir Path dir) throws Exception {
    Path file = writeSnapshot(dir);
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      String before = s.normalizedContentHash(true);
      List<String> rootsBefore = s.roots().stream().sorted().toList();
      try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
           Statement st = c.createStatement()) {
        st.executeUpdate("CREATE TRIGGER forced_failure BEFORE DELETE ON concept"
            + " BEGIN SELECT RAISE(ABORT, 'forced failure'); END");
      }
      SQLException failure = assertThrows(SQLException.class, () -> s.removeConcepts(List.of(HEART)));
      assertTrue(String.valueOf(failure.getMessage()).contains("forced failure"), failure.toString());
      assertTrue(s.contains(HEART));
      assertEquals(List.of(HEART), s.parents(VALVE));
      assertEquals(List.of(HEART, ROOT), s.ancestors(VALVE).stream().sorted().toList());
      assertEquals(rootsBefore, s.roots().stream().sorted().toList());
      assertEquals(1, s.definitionCount());
      assertEquals(1, s.notationCount());
      assertEquals(2, s.labels(HEART).size());
      assertEquals(before, s.normalizedContentHash(true));

      // The rollback also discarded the working tables, so a retry without the trigger succeeds.
      try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
           Statement st = c.createStatement()) {
        st.executeUpdate("DROP TRIGGER forced_failure");
      }
      s.removeConcepts(List.of(HEART));
      assertFalse(s.contains(HEART));
      assertEquals(0, s.definitionCount());
      assertEquals(0, s.notationCount());
      assertTrue(s.labels(HEART).isEmpty());
    }
  }

  @Test
  void aFailedIndexBuildLeavesNoPartialIndex(@TempDir Path dir) throws Exception {
    Path file = writeSnapshot(dir, "label");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      assertThrows(SQLException.class, s::buildLabelIndex);
      assertFalse(s.hasEmbeddedLabelTable());
      assertFalse(s.hasEmbeddedLabelIndex());
      assertEquals(Optional.empty(), s.getMeta("label_trigram_ready"));
    }
  }

  @Test
  void anEmbeddedIndexWithoutNotationsNarrowsBySearchTermsAlone(@TempDir Path dir) throws Exception {
    Path file = writeSnapshot(dir);
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.buildLabelIndex();
    }
    drop(file, "notation");
    try (SnapshotStore s = SnapshotStore.openForRead(file.toString())) {
      assertTrue(s.hasLabelIndex());
      assertFalse(s.hasPreferredOnlyLabels());
      assertEquals(List.of(HEART), s.searchByLabel("cardiac organ", false, 0).stream()
          .map(SnapshotStore.Concept::iri).toList());
      assertEquals(List.of(VALVE), s.searchByLabel("valve", false, 0).stream()
          .map(SnapshotStore.Concept::iri).toList());
      assertTrue(s.searchByLabel("H-1", false, 0).isEmpty());
    }
  }

  @Test
  void anIndexWithoutItsNameProofStillSearchesCapturedNames(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("preferred.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      s.addConcept(ROOT, "Root");
      s.addConcept(HEART, "Heart");
      s.addEdge(HEART, ROOT, "rdfs:subClassOf");
      s.addLabels(List.of(new SnapshotStore.LabelRow(HEART, "rdfs:label", "en", "Heart")));
      s.materialize();
      assertTrue(s.hasPreferredOnlyLabels());
      s.buildLabelIndex();
    }
    // An index built before the proof table existed cannot claim the names are preferred labels only.
    drop(file, "label_index_info");
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
         Statement st = c.createStatement()) {
      st.executeUpdate("INSERT INTO label (concept_id, property, lang, value)"
          + " SELECT id, 'skos:altLabel', 'en', 'cardiac organ' FROM concept WHERE iri = '" + HEART + "'");
      // The insert trigger withdrew the readiness marker; restore it to model an index trusted as is.
      st.executeUpdate("INSERT INTO meta (key, value) VALUES ('label_trigram_ready', '1')");
    }
    try (SnapshotStore s = SnapshotStore.openForRead(file.toString())) {
      assertTrue(s.hasEmbeddedLabelIndex());
      assertEquals(List.of(HEART), s.searchByLabel("Heart", false, 0).stream()
          .map(SnapshotStore.Concept::iri).toList());
    }
  }

  @Test
  void aWriteAfterIndexingWithdrawsTheEmbeddedIndex(@TempDir Path dir) throws Exception {
    Path file = writeSnapshot(dir);
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.buildLabelIndex();
      assertTrue(s.hasEmbeddedLabelIndex());
      assertTrue(s.hasMetaTable());
      s.addConcept("http://ex/lung", "Lung");
      assertTrue(s.hasEmbeddedLabelTable());
      assertFalse(s.hasEmbeddedLabelIndex());
      assertFalse(s.hasLabelIndex());
      // Without the index the scan still answers.
      assertEquals("http://ex/lung", s.searchByLabel("lung", false, 0).get(0).iri());
    }
    drop(file, "meta");
    try (SnapshotStore s = SnapshotStore.openForRead(file.toString())) {
      assertFalse(s.hasMetaTable());
      assertFalse(s.hasEmbeddedLabelIndex());
    }
  }
}
