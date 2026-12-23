package org.metadatacenter.terms;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedTerm;
import org.metadatacenter.terms.store.SnapshotProperties;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Which catalogs and indexes hold enough to serve, and which are refused. */
class LocalStoreReadinessTest {
  private static final String PORTAL = SourceKey.DEFAULT_SYSTEM;
  private static final String CURRENT = "bioportal-current";
  private static final String TERM = "http://ex/cell";
  private static final List<SnapshotProperties.Property> PROPERTIES = List.of(new SnapshotProperties.Property(
      "http://ex/partOf", "object", "part of", false, List.of(), List.of()));

  private enum Content { CONCEPT, PROPERTY, NONE }

  @TempDir
  Path directory;
  private CatalogStore catalog;

  @BeforeEach
  void open() throws Exception {
    catalog = CatalogStore.openFile(directory.resolve("catalog.sqlite").toString());
    catalog.initSchema();
  }

  @AfterEach
  void close() throws Exception {
    catalog.close();
  }

  @Test
  void aCatalogWithNothingToServeIsRefused() throws Exception {
    refusesCatalog("EX");

    catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
    refusesCatalog("EX");

    release(PORTAL, "EX", "empty", Content.NONE, true);
    refusesCatalog("EX");

    Files.delete(release(PORTAL, "GONE", "gone", Content.CONCEPT, true));
    Files.write(release(PORTAL, "BLANK", "blank", Content.CONCEPT, true), new byte[0]);
    Files.writeString(release(PORTAL, "BAD", "bad", Content.CONCEPT, true), "not a database ".repeat(100));
    refusesCatalog("EX", "GONE", "BLANK", "BAD");

    release(PORTAL, "OTHER", "other", Content.CONCEPT, true);
    refusesCatalog("EX", "GONE", "BLANK", "BAD");
    acceptsCatalog("EX", "GONE", "BLANK", "BAD", "OTHER");
  }

  @Test
  void aRetainedReleaseWithoutALatestTagStillServesPins() throws Exception {
    release(PORTAL, "GAZ", "retained", Content.CONCEPT, false);
    acceptsCatalog("GAZ");
  }

  @Test
  void aReleaseOfPropertiesAloneIsUsable() throws Exception {
    release(PORTAL, "EX", "properties", Content.PROPERTY, true);
    acceptsCatalog("EX");
  }

  @Test
  void aWildcardAdmitsTheSourcesOfItsSystemOnly() throws Exception {
    release("fhir", "ADMIN-GENDER", "fhir", Content.CONCEPT, true);
    acceptsCatalog("fhir:*");
    refusesCatalog("agroportal:*");
  }

  @Test
  void anUnversionedDistributionNeedsItsOwnCurrentTerms() throws Exception {
    release(CURRENT, "GAZ", "untagged", Content.CONCEPT, false);
    refusesCatalog(CURRENT + ":GAZ");
    release(CURRENT, "GAZ", "properties", Content.PROPERTY, true);
    refusesCatalog(CURRENT + ":GAZ");
    release(CURRENT, "GAZ", "current", Content.CONCEPT, true);
    acceptsCatalog(CURRENT + ":GAZ");
    refusesCatalog("GAZ");
  }

  @Test
  void anIndexMustHoldContentForAReleaseTheCatalogServes() throws Exception {
    release(PORTAL, "EX", "v1", Content.CONCEPT, true);
    Path other = release(PORTAL, "OTHER", "v1-other", Content.CONCEPT, true);
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      refusesIndex(index, "EX");
      index(index, SourceKey.bioPortal("EX"), "v1", List.of());
      refusesIndex(index, "EX");
      index(index, SourceKey.bioPortal("EX"), "absent", terms("EX"));
      refusesIndex(index, "EX");
      index(index, SourceKey.bioPortal("OTHER"), "v1-other", terms("OTHER"));
      refusesIndex(index, "EX");
      acceptsIndex(index, "EX", "OTHER");
      Files.delete(other);
      refusesIndex(index, "EX", "OTHER");
      index(index, SourceKey.bioPortal("EX"), "v1", terms("EX"));
      acceptsIndex(index, "EX", "OTHER");
    }
  }

  @Test
  void anIndexWithoutFullTextEntriesIsRefused() throws Exception {
    release(PORTAL, "EX", "v1", Content.CONCEPT, true);
    Path file = directory.resolve("index.sqlite");
    try (SearchIndexStore index = SearchIndexStore.openFile(file.toString())) {
      index.initSchema();
      index(index, SourceKey.bioPortal("EX"), "v1", terms("EX"));
    }
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
         var statement = connection.createStatement()) {
      statement.execute("INSERT INTO name_fts(name_fts) VALUES('delete-all')");
    }
    try (SearchIndexStore index = SearchIndexStore.openForServing(file.toString())) {
      refusesIndex(index, "EX");
    }
  }

  @Test
  void aDifferentSourcesFullTextEntriesCannotMakeAnEmptyIndexUsable() throws Exception {
    release(PORTAL, "EX", "v1", Content.CONCEPT, true);
    Path file = directory.resolve("partial.sqlite");
    try (SearchIndexStore index = SearchIndexStore.openFile(file.toString())) {
      index.initSchema();
      index(index, SourceKey.bioPortal("EX"), "v1", terms("EX"));
      index(index, SourceKey.bioPortal("OTHER"), "v2", terms("OTHER"));
    }
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
         var statement = connection.createStatement()) {
      statement.execute("DELETE FROM name WHERE term_id IN (SELECT term_id FROM term WHERE acronym='EX')");
    }
    try (SearchIndexStore index = SearchIndexStore.openForServing(file.toString())) {
      refusesIndex(index, "EX");
    }
  }

  @Test
  void aPreAuthorityIndexRemainsUsableForBioPortal() throws Exception {
    release(PORTAL, "EX", "v1", Content.CONCEPT, true);
    Path file = directory.resolve("legacy.sqlite");
    try (SearchIndexStore index = SearchIndexStore.openFile(file.toString())) {
      index.initSchema();
      index(index, SourceKey.bioPortal("EX"), "v1", terms("EX"));
    }
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
         var statement = connection.createStatement()) {
      statement.execute("ALTER TABLE indexed_snapshot RENAME COLUMN source_system TO legacy_system");
      statement.execute("ALTER TABLE term RENAME COLUMN source_system TO legacy_system");
    }
    try (SearchIndexStore index = SearchIndexStore.openForServing(file.toString())) {
      acceptsIndex(index, "EX");
    }
  }

  @Test
  void anIndexOfPropertiesAloneIsSearchable() throws Exception {
    release(PORTAL, "EX", "v1", Content.PROPERTY, true);
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      index.replaceOntology("EX", "v1", "2026-01-01T00:00:00Z", List.of(), Map.of(), PROPERTIES);
      acceptsIndex(index, "EX");
    }
  }

  @Test
  void anIndexedUnversionedDistributionMustBeTheCurrentOne() throws Exception {
    release(CURRENT, "GAZ", "old", Content.CONCEPT, true);
    release(CURRENT, "GAZ", "new", Content.CONCEPT, true);
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      index(index, SourceKey.of(CURRENT, "GAZ"), "old", terms("GAZ"));
      refusesIndex(index, CURRENT + ":GAZ");
      index(index, SourceKey.of(CURRENT, "GAZ"), "new", terms("GAZ"));
      acceptsIndex(index, CURRENT + ":GAZ");
    }
  }

  private Path release(String system, String acronym, String version, Content content, boolean latest)
      throws Exception {
    Path file = directory.resolve(version + ".sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      if (content == Content.CONCEPT) store.addConcept(TERM, "cell");
      if (content == Content.PROPERTY) store.properties().write(PROPERTIES);
      store.materialize();
    }
    catalog.upsertOntology(new CatalogStore.OntologyInfo(system, acronym, acronym, null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(version, acronym, null, "2026-01-01", "2026-01-01T00:00:00Z",
        "OWL", "subsumption", 1, 0, file.toString(), version, "open", system));
    if (latest) catalog.setTag(system, acronym, CatalogStore.TAG_LATEST, version);
    return file;
  }

  private static List<IndexedTerm> terms(String acronym) {
    return List.of(new IndexedTerm(acronym, TERM, "cell", false, null, false, 0));
  }

  private static void index(SearchIndexStore index, SourceKey key, String version, List<IndexedTerm> terms)
      throws SQLException {
    index.replaceOntology(key, version, "2026-01-01T00:00:00Z", terms, Map.of());
  }

  // The provider owns no resource here beyond the catalog, which each test closes once at its end.
  private CatalogSnapshotProvider provider(String... allowed) {
    return new CatalogSnapshotProvider(catalog, Set.of(allowed));
  }

  private void acceptsCatalog(String... allowed) {
    assertDoesNotThrow(() -> LocalStoreReadiness.requireServableCatalog(provider(allowed)));
  }

  private void refusesCatalog(String... allowed) {
    assertThrows(SQLException.class, () -> LocalStoreReadiness.requireServableCatalog(provider(allowed)));
  }

  private void acceptsIndex(SearchIndexStore index, String... allowed) {
    assertDoesNotThrow(() -> LocalStoreReadiness.requireSearchableIndex(index, provider(allowed)));
  }

  private void refusesIndex(SearchIndexStore index, String... allowed) {
    assertThrows(SQLException.class, () -> LocalStoreReadiness.requireSearchableIndex(index, provider(allowed)));
  }
}
