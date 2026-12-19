package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cross-snapshot index read and migrated in the shapes older builds left on disk: tables
 * without a source system, terms without definitions or notations, names without an ontology
 * column, a full-text table that cannot carry a scope, and a label-order table from before
 * source systems.
 */
class SearchIndexStoreLegacySchemaTest {

  @TempDir Path dir;

  private static final String ROOT = "http://ex/root";
  private static final String MELANOMA = "http://ex/melanoma";
  private static final String UVEAL = "http://ex/uveal";
  private static final String OTHER = "http://other/melanoma";

  @Test
  void anIndexWithoutSourceSystemsServesBioPortalLookups() throws Exception {
    Path file = legacyIndex(true, true);
    try (SearchIndexStore served = SearchIndexStore.openForRead(file.toString())) {
      assertFalse(served.hasSourceSystemSchema());

      var melanoma = served.term("EX", MELANOMA).orElseThrow();
      assertEquals("melanoma", melanoma.prefLabel());
      assertEquals("bioportal", melanoma.sourceSystem());
      assertEquals("neoplasm", melanoma.parentLabel());
      assertEquals("A malignant skin tumour", melanoma.definition());
      assertEquals(Optional.empty(), served.term("EX", "http://ex/missing"));
      assertEquals(Optional.empty(), served.term("agroportal", "EX", MELANOMA));

      assertEquals(List.of(ROOT, MELANOMA),
          served.ancestors("EX", UVEAL, 5).stream().map(SearchIndexStore.IndexedTerm::iri).toList());
      assertEquals(List.of(), served.ancestors("agroportal", "EX", UVEAL, 5));

      assertEquals(3, served.indexedTermCount("EX"));
      assertEquals(0, served.indexedTermCount("MISSING"));
      assertEquals(0, served.indexedTermCount("agroportal", "EX"));
      assertEquals(Optional.of("hash-ex"), served.indexedVersion("EX"));
      assertEquals(Optional.empty(), served.indexedVersion("MISSING"));
      assertEquals(Optional.empty(), served.indexedVersion("agroportal", "EX"));
      assertEquals(Map.of("EX", "hash-ex", "OTHER", "hash-other"), served.indexedVersions());
      assertEquals(List.of("EX", "OTHER"), List.copyOf(served.indexInventory().keySet()));
      assertEquals(3, Objects.requireNonNull(served.indexInventory().get("EX")).terms());
    }
  }

  @Test
  void anIndexWithoutSourceSystemsScansAndNamesTermsAsBioPortal() throws Exception {
    Path file = legacyIndex(true, true);
    try (SearchIndexStore served = SearchIndexStore.openForRead(file.toString())) {
      List<String> rows = new ArrayList<>();
      long scanned = served.scanTermsByKey((system, acronym, iri, obsolete, hasDefinition) ->
          rows.add(system + " " + acronym + " " + iri + " " + hasDefinition));
      assertEquals(4, scanned);
      assertTrue(rows.contains("bioportal EX " + MELANOMA + " true"), rows.toString());
      assertTrue(rows.contains("bioportal OTHER " + OTHER + " false"), rows.toString());

      var names = served.namesOf(List.of(MELANOMA, MELANOMA));
      assertEquals(List.of("melanoma", "malignant melanoma"),
          Objects.requireNonNull(names.get(SearchIndexStore.nameKey("EX", MELANOMA))).stream()
              .map(SearchIndexStore.IndexedName::value).toList());
    }
  }

  @Test
  void anIndexWithoutSourceSystemsSearchesBioPortalScopesOnly() throws Exception {
    Path file = legacyIndex(true, true);
    try (SearchIndexStore served = SearchIndexStore.openForRead(file.toString())) {
      var hits = served.search("melanoma", List.of("EX"), 10);
      assertEquals(List.of(MELANOMA, UVEAL), hits.stream().map(h -> h.term().iri()).toList());
      assertTrue(hits.stream().allMatch(h -> h.term().sourceSystem().equals("bioportal")));

      var agroportal = SourceKey.of("agroportal", "EX");
      assertEquals(List.of(), served.searchByKey("melanoma", List.of(agroportal), false, 10));
      assertEquals(0, served.matchCountByKey("melanoma", List.of(agroportal), false, false, 100));
      assertEquals(hits.stream().map(h -> h.term().iri()).toList(),
          served.searchByKey("melanoma", List.of(SourceKey.bioPortal("EX"), agroportal), false, 10)
              .stream().map(h -> h.term().iri()).toList());

      var page = served.searchLabelPage("melanoma", List.of("EX", "OTHER"), false, 0, 10, 100, null);
      assertEquals(3, page.terms());
      assertEquals(2, page.labels());
      assertEquals(List.of(MELANOMA, OTHER, UVEAL), page.hits().stream().map(h -> h.term().iri()).toList());

      var pages = served.searchLabelPages("melanoma", List.of(), 0, 10, 100, null, null, true);
      assertEquals(3, pages.classes().terms());
      assertEquals(List.of(MELANOMA), pages.branches().hits().stream().map(h -> h.term().iri()).toList());
      assertTrue(pages.classes().hits().stream().allMatch(h -> h.term().sourceSystem().equals("bioportal")));

      var notation = served.search("C69", List.of(), 10);
      assertEquals(List.of(UVEAL), notation.stream().map(h -> h.term().iri()).toList());
      assertTrue(notation.get(0).identifier());
    }
  }

  @Test
  void termsWithoutASourceSystemAreReadAsBioPortalEvenWhenTheSnapshotTableHasOne() throws Exception {
    Path file = legacyIndex(false, true);
    try (SearchIndexStore served = SearchIndexStore.openForRead(file.toString())) {
      assertFalse(served.hasSourceSystemSchema());
      assertEquals("melanoma", served.term("EX", MELANOMA).orElseThrow().prefLabel());
      assertEquals(Optional.of("hash-ex"), served.indexedVersion("EX"));
    }
  }

  @Test
  void aWritingOpenMigratesSourceSystemsOnlyWhenAskedTo() throws Exception {
    Path file = legacyIndex(true, true);
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
         SearchIndexStore writer = new SearchIndexStore(c)) {
      assertFalse(writer.hasSourceSystemSchema());
      assertEquals(Optional.of("hash-ex"), writer.indexedVersion("EX"));

      writer.initSchema();

      assertTrue(writer.hasSourceSystemSchema());
      assertEquals(List.of(SourceKey.bioPortal("EX"), SourceKey.bioPortal("OTHER")),
          List.copyOf(writer.indexedVersionsByKey().keySet()));
      var inventory = writer.indexInventoryByKey();
      assertEquals("2026-08-13T00:00:00Z", Objects.requireNonNull(inventory.get(SourceKey.bioPortal("EX"))).indexedAt());
      assertEquals("bioportal", writer.term("bioportal", "EX", MELANOMA).orElseThrow().sourceSystem());

      writer.replaceOntology(SourceKey.of("agroportal", "EX"), "hash-ag", "2026-08-14T00:00:00Z",
          List.of(new SearchIndexStore.IndexedTerm("EX", "http://ag/melanoma", "melanoma", false, null,
              false, 0, null, null, null, null, "agroportal")),
          Map.of());
      assertEquals(Optional.of("hash-ag"), writer.indexedVersion("agroportal", "EX"));
      assertEquals(Optional.of("hash-ex"), writer.indexedVersion("EX"));
    }
  }

  @Test
  void initSchemaAddsDefinitionNotationAndOntologyColumnsToAnOlderIndex() throws Exception {
    Path file = dir.resolve("oldest.sqlite");
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
         Statement s = c.createStatement()) {
      s.executeUpdate("CREATE TABLE indexed_snapshot (acronym TEXT PRIMARY KEY, version_id TEXT NOT NULL,"
          + " term_count INTEGER NOT NULL, indexed_at TEXT NOT NULL)");
      s.executeUpdate("CREATE TABLE term (term_id INTEGER PRIMARY KEY, acronym TEXT NOT NULL, iri TEXT NOT NULL,"
          + " pref_label TEXT, obsolete INTEGER NOT NULL DEFAULT 0, replaced_by TEXT,"
          + " has_children INTEGER NOT NULL DEFAULT 0, descendant_count INTEGER NOT NULL DEFAULT 0,"
          + " parent_iri TEXT, parent_label TEXT)");
      s.executeUpdate("CREATE TABLE name (name_id INTEGER PRIMARY KEY, term_id INTEGER NOT NULL, property TEXT,"
          + " lang TEXT, value TEXT NOT NULL)");
      s.executeUpdate("INSERT INTO indexed_snapshot VALUES ('EX', 'hash-old', 1, '2025-01-01T00:00:00Z')");
      s.executeUpdate("INSERT INTO term (term_id, acronym, iri, pref_label) VALUES (1, 'EX', 'http://ex/a', 'Alpha')");
      s.executeUpdate("INSERT INTO name VALUES (1, 1, 'prefLabel', NULL, 'Alpha')");
    }
    try (SearchIndexStore writer = SearchIndexStore.openFile(file.toString())) {
      writer.initSchema();
      writer.rebuildFullText();

      var alpha = writer.term("EX", "http://ex/a").orElseThrow();
      assertNull(alpha.definition());
      assertNull(alpha.notation());
      assertEquals(Optional.of("hash-old"), writer.indexedVersion("EX"));
      assertEquals(List.of("http://ex/a"),
          writer.search("alph", List.of(), 10).stream().map(h -> h.term().iri()).toList());
    }
  }

  @Test
  void initSchemaGivesAnOlderLabelOrderTableASourceSystemAndReinstallsItsTriggers() throws Exception {
    Path file = dir.resolve("fold.sqlite");
    try (SearchIndexStore writer = SearchIndexStore.openFile(file.toString())) {
      writer.initSchema();
      writer.replaceOntology("EX", "hash-ex", "now",
          List.of(new SearchIndexStore.IndexedTerm("EX", MELANOMA, "melanoma", false, null, false, 0)), Map.of());
      writer.rebuildLabelOrder();
    }
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
         Statement s = c.createStatement()) {
      for (String event : List.of("INSERT", "DELETE", "UPDATE")) {
        s.executeUpdate("DROP TRIGGER maintain_fold_" + event);
      }
      s.executeUpdate("ALTER TABLE term_fold_live DROP COLUMN source_system");
    }
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
         SearchIndexStore writer = new SearchIndexStore(c)) {
      writer.initSchema();
      assertTrue(writer.maintainsLabelOrder());

      writer.replaceOntology(SourceKey.of("agroportal", "AG"), "hash-ag", "now",
          List.of(new SearchIndexStore.IndexedTerm("AG", "http://ag/melanoma", "melanoma", false, null,
              false, 0, null, null, null, null, "agroportal")),
          Map.of());

      try (Statement s = c.createStatement();
           ResultSet r = s.executeQuery(
               "SELECT source_system, acronym, label_order FROM term_fold_live ORDER BY term_id")) {
        assertTrue(r.next());
        assertEquals("bioportal", r.getString(1));
        long existing = r.getLong(3);
        assertTrue(r.next());
        assertEquals("agroportal", r.getString(1));
        assertEquals("AG", r.getString(2));
        assertEquals(existing, r.getLong(3), "an existing label keeps its position");
        assertFalse(r.next());
      }
      var page = writer.searchLabelPageByKey("melanoma", List.of(SourceKey.of("agroportal", "AG")),
          false, 0, 10, 100, null);
      assertEquals(List.of("http://ag/melanoma"), page.hits().stream().map(h -> h.term().iri()).toList());
    }
  }

  @Test
  void aFullTextTableWithoutTheOntologyColumnScopesThroughSqlAlone() throws Exception {
    Path file = dir.resolve("unscoped-fts.sqlite");
    try (SearchIndexStore writer = SearchIndexStore.openFile(file.toString())) {
      writer.initSchema();
      writeOntologies(writer);
    }
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
         Statement s = c.createStatement()) {
      s.executeUpdate("DROP TABLE name_fts");
      s.executeUpdate("CREATE VIRTUAL TABLE name_fts USING fts5(value, content='name', content_rowid='name_id',"
          + " tokenize='unicode61 remove_diacritics 2')");
      s.executeUpdate("INSERT INTO name_fts(name_fts) VALUES('rebuild')");
    }
    try (SearchIndexStore served = SearchIndexStore.openForRead(file.toString())) {
      assertEquals(List.of(OTHER),
          served.search("melanoma", List.of("OTHER"), 10).stream().map(h -> h.term().iri()).toList());
      assertEquals(2, served.matchCount("melanoma", List.of("EX"), false, 100));
      assertEquals(3, served.matchCount("melanoma", List.of(), false, 100));
    }
  }

  /**
   * An index as a build before source systems wrote it. Either table can be left current, since
   * the serving code reads each one's shape on its own.
   */
  private Path legacyIndex(boolean legacySnapshots, boolean legacyTerms) throws Exception {
    Path file = dir.resolve("legacy.sqlite");
    try (SearchIndexStore writer = SearchIndexStore.openFile(file.toString())) {
      writer.initSchema();
      writeOntologies(writer);
    }
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
         Statement s = c.createStatement()) {
      if (legacySnapshots) {
        s.executeUpdate("CREATE TABLE indexed_snapshot_old (acronym TEXT PRIMARY KEY, version_id TEXT NOT NULL,"
            + " term_count INTEGER NOT NULL, indexed_at TEXT NOT NULL)");
        s.executeUpdate("INSERT INTO indexed_snapshot_old"
            + " SELECT acronym, version_id, term_count, indexed_at FROM indexed_snapshot");
        s.executeUpdate("DROP TABLE indexed_snapshot");
        s.executeUpdate("ALTER TABLE indexed_snapshot_old RENAME TO indexed_snapshot");
      }
      if (legacyTerms) {
        s.executeUpdate("DROP INDEX term_by_source");
        s.executeUpdate("ALTER TABLE term DROP COLUMN source_system");
      }
    }
    return file;
  }

  private static void writeOntologies(SearchIndexStore writer) throws SQLException {
    writer.replaceOntology("EX", "hash-ex", "2026-08-13T00:00:00Z", List.of(
            new SearchIndexStore.IndexedTerm("EX", ROOT, "neoplasm", false, null, true, 2),
            new SearchIndexStore.IndexedTerm("EX", MELANOMA, "melanoma", false, null, true, 1,
                ROOT, "neoplasm", "A malignant skin tumour"),
            new SearchIndexStore.IndexedTerm("EX", UVEAL, "uveal melanoma", false, null, false, 0,
                MELANOMA, "melanoma", null, "C69")),
        Map.of(MELANOMA, List.of(new SearchIndexStore.IndexedName("synonym", "en", "malignant melanoma"))));
    writer.replaceOntology("OTHER", "hash-other", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("OTHER", OTHER, "melanoma", false, null, false, 0)), Map.of());
  }
}
