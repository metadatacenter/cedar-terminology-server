package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cross-snapshot property search tables: publishing and clearing one source's properties,
 * searching across sources, and serving and migrating tables written before properties were keyed
 * by source system.
 */
class PropertySearchIndexTest {

  private static SnapshotProperties.Property property(String iri, String label, String... parents) {
    return new SnapshotProperties.Property(iri, "object", label, false, List.of(), List.of(parents));
  }

  private static List<String> iris(PropertySearchIndex.Page page) {
    return page.items().stream().map(hit -> hit.property().iri()).toList();
  }

  @Test
  void aHitWithoutASourceSystemIsAddressedInBioPortal() {
    var summary = new SnapshotProperties.Summary("http://ex/partOf", "object", "part of", false, false);
    var hit = new PropertySearchIndex.Hit("EX", "v1", summary);
    assertEquals("bioportal", hit.sourceSystem());
    assertEquals(SourceKey.bioPortal("EX"), hit.sourceKey());
    assertEquals(SourceKey.of("agroportal", "EX"),
        new PropertySearchIndex.Hit(" AgroPortal ", "EX", "v1", summary).sourceKey());
  }

  @Test
  void searchesAcrossSourceSystemsBestLabelFirstAndFiltersByKind() throws Exception {
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      PropertySearchIndex properties = index.properties();
      properties.replace("EX", "v1", List.of(
          property("http://ex/partOf", "part of"),
          property("http://ex/directPartOf", "direct part of", "http://ex/partOf")));
      properties.replace("agroportal", "AG", "a1", List.of(property("http://ag/partOf", "Part of")));

      var page = properties.searchByKey("part",
          List.of(SourceKey.bioPortal("EX"), SourceKey.of("agroportal", "AG")), List.of(), 0, 10);
      assertEquals(3, page.total());
      assertEquals(List.of("http://ag/partOf", "http://ex/partOf", "http://ex/directPartOf"), iris(page));
      assertEquals(List.of(SourceKey.of("agroportal", "AG"), SourceKey.bioPortal("EX"), SourceKey.bioPortal("EX")),
          page.items().stream().map(PropertySearchIndex.Hit::sourceKey).toList());
      assertEquals(List.of("a1", "v1", "v1"), page.items().stream().map(PropertySearchIndex.Hit::versionId).toList());
      assertTrue(page.items().get(1).property().hasChildren(), "a property with a sub-property is a branch");
      assertFalse(page.items().get(2).property().hasChildren());

      var paged = properties.searchByKey("part",
          List.of(SourceKey.bioPortal("EX"), SourceKey.of("agroportal", "AG")), List.of("object"), 1, 1);
      assertEquals(3, paged.total());
      assertEquals(List.of("http://ex/partOf"), iris(paged));

      var annotations = properties.searchByKey("part", List.of(SourceKey.bioPortal("EX")), List.of("annotation"), 0, 10);
      assertEquals(0, annotations.total());
      assertTrue(annotations.items().isEmpty());

      assertEquals(new PropertySearchIndex.Page(0, List.of()),
          properties.searchByKey("part", List.of(), List.of(), 0, 10));
      assertEquals(Optional.of("a1"), properties.version("agroportal", "AG"));
      assertEquals(Optional.empty(), properties.version("AG"));
    }
  }

  @Test
  void theLabelThatIsTheQueryLeadsWhicheverOfTheThreeSearchesReadsIt() throws Exception {
    var held = List.of(
        property("http://ex/1", "alternate name"),
        property("http://ex/2", "Common_Name"),
        property("http://ex/3", "hasOBONamespace"),
        property("http://ex/4", "name"),
        property("http://ex/5", "Name of the author"),
        property("http://ex/6", "namespace"),
        new SnapshotProperties.Property("http://ex/7", "object", "title", false,
            List.of(new SnapshotProperties.Literal("http://www.w3.org/2004/02/skos/core#altLabel", "en", "name")),
            List.of()));
    // The label itself, then labels it opens, holds as a word, begins and holds, then other names.
    var ranked = List.of("http://ex/4", "http://ex/5", "http://ex/2", "http://ex/1", "http://ex/6", "http://ex/7");
    try (SearchIndexStore index = SearchIndexStore.openInMemory();
         SnapshotStore snapshot = SnapshotStore.openInMemory()) {
      index.initSchema();
      index.properties().replace("EX", "v1", held);
      var keys = List.of(SourceKey.bioPortal("EX"));
      assertEquals(ranked, iris(index.properties().searchByKey("name", keys, List.of(), 0, 10)));
      assertEquals(ranked.subList(2, 4), iris(index.properties().searchByKey("NAME", keys, List.of(), 2, 2)));
      assertEquals("http://ex/2", iris(index.properties().searchByKey("common name", keys, List.of(), 0, 10)).get(0));

      snapshot.initSchema();
      snapshot.properties().write(held);
      var one = snapshot.properties().search("name", List.of(), 0, 10).items();
      assertEquals(ranked, one.stream().map(SnapshotProperties.Summary::iri).toList());
      assertEquals(one, one.reversed().stream().sorted(PropertyRank.comparator("name")).toList(),
          "releases merged in memory keep the order each was read in");
    }
  }

  @Test
  void searchingBeforeTheIndexIsBuiltIsRefused() throws Exception {
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      var refused = assertThrows(IllegalStateException.class,
          () -> index.properties().searchByKey("part", List.of(SourceKey.bioPortal("EX")), List.of(), 0, 10));
      assertEquals("The property search index has not been built", refused.getMessage());
      assertEquals(Optional.empty(), index.properties().version("EX"));
    }
  }

  @Test
  void aFailedReplacementKeepsThePreviousRelease() throws Exception {
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      PropertySearchIndex properties = index.properties();
      properties.replace("EX", "v1", List.of(property("http://ex/partOf", "part of")));

      var duplicate = property("http://ex/hasPart", "has part");
      assertThrows(SQLException.class, () -> properties.replace("EX", "v2", List.of(duplicate, duplicate)));

      assertEquals(Optional.of("v1"), properties.version("EX"));
      assertEquals(List.of("http://ex/partOf"),
          iris(properties.search("part", List.of("EX"), List.of(), 0, 10)));
    }
  }

  @Test
  void clearingOneSourceLeavesTheOthersSearchable() throws Exception {
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      PropertySearchIndex properties = index.properties();
      properties.replace("EX", "v1", List.of(property("http://ex/partOf", "part of")));
      properties.replace("OTHER", "o1", List.of(property("http://other/partOf", "part of")));

      properties.clear("EX");

      assertEquals(Optional.empty(), properties.version("EX"));
      assertEquals(Optional.of("o1"), properties.version("OTHER"));
      assertEquals(List.of("http://other/partOf"),
          iris(properties.search("part", List.of("EX", "OTHER"), List.of(), 0, 10)));
    }
  }

  @Test
  void tablesWrittenBeforeSourceSystemsServeBioPortalOnly() throws Exception {
    try (Connection c = legacyTables(true)) {
      PropertySearchIndex properties = new PropertySearchIndex(() -> c);

      assertEquals(Optional.of("v1"), properties.version("EX"));
      assertEquals(Optional.empty(), properties.version("MISSING"));
      assertEquals(Optional.empty(), properties.version("agroportal", "EX"));

      var page = properties.searchByKey("part",
          List.of(SourceKey.bioPortal("EX"), SourceKey.bioPortal("OTHER"), SourceKey.of("agroportal", "EX")),
          List.of(), 0, 10);
      assertEquals(3, page.total());
      assertEquals(List.of("http://ex/partOf", "http://other/partOf", "http://ex/hasPart"), iris(page));
      assertEquals(List.of("v1", "o1", "v1"), page.items().stream().map(PropertySearchIndex.Hit::versionId).toList());
      assertTrue(page.items().stream().allMatch(hit -> hit.sourceSystem().equals("bioportal")));
      assertTrue(page.items().get(0).property().hasChildren());

      assertEquals(new PropertySearchIndex.Page(0, List.of()),
          properties.searchByKey("part", List.of(SourceKey.of("agroportal", "EX")), List.of(), 0, 10));
      assertFalse(hasColumn(c, "property_index", "source_system"), "reading must not migrate");
    }
  }

  @Test
  void clearingTablesWrittenBeforeSourceSystemsTouchesOnlyBioPortal() throws Exception {
    try (Connection c = legacyTables(true)) {
      PropertySearchIndex properties = new PropertySearchIndex(() -> c);

      properties.clear("agroportal", "EX");
      assertEquals(Optional.of("v1"), properties.version("EX"));

      properties.clear("EX");
      assertEquals(Optional.empty(), properties.version("EX"));
      assertEquals(Optional.of("o1"), properties.version("OTHER"));
      assertEquals(1, count(c, "property_index"));
      assertEquals(1, count(c, "property_index_fts"));
    }
  }

  @Test
  void initSchemaMigratesLegacyTablesWithoutRebuildingFullText() throws Exception {
    try (Connection c = legacyTables(true)) {
      PropertySearchIndex properties = new PropertySearchIndex(() -> c);

      properties.initSchema();

      assertTrue(hasColumn(c, "property_indexed_snapshot", "source_system"));
      assertTrue(hasColumn(c, "property_index", "source_system"));
      assertTrue(c.getAutoCommit());
      assertEquals(Optional.of("v1"), properties.version("bioportal", "EX"));
      assertEquals(List.of("http://ex/partOf", "http://ex/hasPart"),
          iris(properties.search("part", List.of("EX"), List.of(), 0, 10)));

      properties.replace("agroportal", "EX", "a1", List.of(property("http://ag/partOf", "part of")));
      assertEquals(Optional.of("a1"), properties.version("agroportal", "EX"));
      assertEquals(Optional.of("v1"), properties.version("EX"));
    }
  }

  @Test
  void initSchemaMigratesWhicheverTableIsStillLegacy() throws Exception {
    for (String legacy : List.of("property_indexed_snapshot", "property_index")) {
      try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:")) {
        PropertySearchIndex properties = new PropertySearchIndex(() -> c);
        try (Statement s = c.createStatement()) {
          if (legacy.equals("property_indexed_snapshot")) {
            s.execute("CREATE TABLE property_indexed_snapshot(acronym TEXT PRIMARY KEY, version TEXT NOT NULL)");
            s.execute("INSERT INTO property_indexed_snapshot VALUES('EX','v1')");
          } else {
            s.execute(LEGACY_PROPERTY_INDEX);
            s.execute("INSERT INTO property_index VALUES(7,'EX','http://ex/partOf','object','part of',0,0)");
            s.execute("CREATE TABLE property_indexed_snapshot(source_system TEXT NOT NULL DEFAULT 'bioportal',"
                + " acronym TEXT NOT NULL, version TEXT NOT NULL, PRIMARY KEY(source_system, acronym))");
            s.execute("INSERT INTO property_indexed_snapshot VALUES('bioportal','EX','v1')");
          }
        }
        assertEquals(Optional.of("v1"), properties.version("EX"), legacy);
        properties.initSchema();
        assertEquals(Optional.of("v1"), properties.version("EX"), legacy);
        assertTrue(hasColumn(c, "property_indexed_snapshot", "source_system"), legacy);
        assertTrue(hasColumn(c, "property_index", "source_system"), legacy);
        if (legacy.equals("property_index")) {
          try (Statement s = c.createStatement();
               ResultSet r = s.executeQuery("SELECT id, source_system FROM property_index")) {
            assertTrue(r.next());
            assertEquals(7, r.getLong(1));
            assertEquals("bioportal", r.getString(2));
          }
        }
      }
    }
  }

  @Test
  void aMigrationInsideTheCallersTransactionCommitsOrRollsBackWithIt() throws Exception {
    try (Connection c = legacyTables(true)) {
      PropertySearchIndex properties = new PropertySearchIndex(() -> c);
      c.setAutoCommit(false);
      properties.initSchema();
      assertTrue(hasColumn(c, "property_index", "source_system"));
      assertFalse(c.getAutoCommit(), "the caller's transaction stays open");
      c.rollback();
      c.setAutoCommit(true);

      assertFalse(hasColumn(c, "property_index", "source_system"));
      assertEquals(Optional.of("v1"), properties.version("EX"));
    }
  }

  @Test
  void aFailedMigrationLeavesTheLegacyTablesIntact() throws Exception {
    try (Connection c = legacyTables(true)) {
      try (Statement s = c.createStatement()) {
        s.execute("CREATE TABLE property_index_scoped(leftover TEXT)");
      }
      PropertySearchIndex properties = new PropertySearchIndex(() -> c);

      assertThrows(SQLException.class, properties::initSchema);

      assertTrue(c.getAutoCommit());
      assertFalse(hasColumn(c, "property_indexed_snapshot", "source_system"));
      assertFalse(hasColumn(c, "property_index", "source_system"));
      assertEquals(Optional.of("v1"), properties.version("EX"));

      c.setAutoCommit(false);
      assertThrows(SQLException.class, properties::initSchema);
      assertFalse(c.getAutoCommit(), "the caller owns the transaction it opened");
      c.rollback();
      c.setAutoCommit(true);
      assertFalse(hasColumn(c, "property_indexed_snapshot", "source_system"));
    }
  }

  @Test
  void aSearchThatFailsRestoresAutoCommit() throws Exception {
    try (Connection c = legacyTables(false)) {
      PropertySearchIndex properties = new PropertySearchIndex(() -> c);

      var failure = assertThrows(SQLException.class,
          () -> properties.search("part", List.of("EX"), List.of(), 0, 10));

      assertTrue(String.valueOf(failure.getMessage()).contains("property_index_fts"), failure.getMessage());
      assertTrue(c.getAutoCommit());
    }
  }

  private static final String LEGACY_PROPERTY_INDEX =
      "CREATE TABLE property_index(id INTEGER PRIMARY KEY, acronym TEXT NOT NULL,iri TEXT NOT NULL,"
          + "kind TEXT NOT NULL,label TEXT NOT NULL,obsolete INTEGER NOT NULL,has_children INTEGER NOT NULL,"
          + "UNIQUE(acronym,iri,kind))";

  /** The property tables as an index wrote them before they carried a source system. */
  private static Connection legacyTables(boolean withFullText) throws SQLException {
    Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
    try (Statement s = c.createStatement()) {
      s.execute("CREATE TABLE property_indexed_snapshot(acronym TEXT PRIMARY KEY, version TEXT NOT NULL)");
      s.execute(LEGACY_PROPERTY_INDEX);
      s.execute("INSERT INTO property_indexed_snapshot VALUES('EX','v1'),('OTHER','o1')");
      s.execute("INSERT INTO property_index VALUES"
          + "(1,'EX','http://ex/partOf','object','part of',0,1),"
          + "(2,'EX','http://ex/hasPart','object','has part',0,0),"
          + "(3,'OTHER','http://other/partOf','object','part of',0,0)");
      if (withFullText) {
        s.execute("CREATE VIRTUAL TABLE property_index_fts USING"
            + " fts5(label,iri,names,tokenize='unicode61 remove_diacritics 2')");
        s.execute("INSERT INTO property_index_fts(rowid,label,iri,names) VALUES"
            + "(1,'part of','http://ex/partOf',''),"
            + "(2,'has part','http://ex/hasPart',''),"
            + "(3,'part of','http://other/partOf','')");
      }
    }
    return c;
  }

  private static boolean hasColumn(Connection c, String table, String column) throws SQLException {
    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (r.next()) {
        if (column.equals(r.getString("name"))) return true;
      }
      return false;
    }
  }

  private static long count(Connection c, String table) throws SQLException {
    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT count(*) FROM " + table)) {
      r.next();
      return r.getLong(1);
    }
  }
}
