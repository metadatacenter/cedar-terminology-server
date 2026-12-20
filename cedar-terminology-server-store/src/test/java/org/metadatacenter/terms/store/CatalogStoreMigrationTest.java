package org.metadatacenter.terms.store;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.metadatacenter.terms.store.CatalogStoreLegacyFixture.DOID_NAMESPACE;
import static org.metadatacenter.terms.store.CatalogStoreLegacyFixture.hasColumn;
import static org.metadatacenter.terms.store.CatalogStoreLegacyFixture.rows;
import static org.metadatacenter.terms.store.CatalogStoreLegacyFixture.sql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.terms.store.CatalogStore.OntologyInfo;
import org.metadatacenter.terms.store.CatalogStore.SnapshotIdentity;
import org.metadatacenter.terms.store.CatalogStore.SnapshotInfo;

/**
 * Brings catalogs written by older releases to the current schema through {@code initSchema}: a
 * catalog keyed by bare acronyms throughout, a current catalog with one table left in the old shape,
 * and the tag table's old single-column snapshot reference. Every migrated row belongs to
 * BioPortal, and a migration that cannot complete leaves the catalog as it found it.
 */
class CatalogStoreMigrationTest {

  private static final SnapshotIdentity REVIEWED =
      new SnapshotIdentity("Reviewed DOID", "urn:reviewed", "urn:reviewed:");

  /** Every table that carries {@code source_system} once a catalog is current. */
  private static final List<String> SCOPED_TABLES = List.of("ontology_source", "snapshot", "version_tag",
      "snapshot_identity", "snapshot_property_enrichment", "ontology_signal", "ontology_base_prefix",
      "ontology_prior", "ingest_event");

  private static final String LEGACY_TAG_REFERENCE = """
      CREATE TABLE version_tag (
        acronym TEXT NOT NULL REFERENCES ontology_source(acronym), tag TEXT NOT NULL,
        version_id TEXT NOT NULL REFERENCES snapshot(version_id), PRIMARY KEY (acronym, tag))""";

  @TempDir Path directory;

  /** Replaces {@code table} with {@code legacyDefinition}, keeping the rows of the given columns. */
  private static void rebuild(Path file, String table, String legacyDefinition, String columns) throws Exception {
    sql(file, "CREATE TEMP TABLE saved AS SELECT " + columns + " FROM " + table,
        "DROP TABLE " + table,
        legacyDefinition,
        "INSERT INTO " + table + " (" + columns + ") SELECT " + columns + " FROM saved",
        "DROP TABLE saved");
  }

  private static void replaceTagTable(Path file, String legacyDefinition) throws Exception {
    rebuild(file, "version_tag", legacyDefinition, "acronym, tag, version_id");
  }

  private static SnapshotInfo snapshot(String version) {
    return new SnapshotInfo(version, "DOID", version, "2025-0" + version.substring(1) + "-01", "2025-07-01",
        "OWL", "subsumption", 1, 0, "DOID/" + version + ".sqlite", version, "open");
  }

  /** A current catalog with a row in every table that {@code source_system} scopes. */
  private Path currentCatalog(String name) throws Exception {
    Path file = directory.resolve(name);
    try (CatalogStore writer = CatalogStore.openFile(file.toString())) {
      writer.initSchema();
      writer.upsertOntology(new OntologyInfo("DOID", "Disease Ontology", null, "OWL"));
      writer.addSnapshot(snapshot("v1"));
      writer.addSnapshot(snapshot("v2"));
      writer.setTag("DOID", CatalogStore.TAG_LATEST, "v2");
      writer.recordIngestEvent(new CatalogStore.IngestEvent("e1", "DOID", "v2", "ingest", "succeeded", "bioportal",
          null, null, null, null, "2025-07-01T00:00:00Z", null, "2025-07-01T00:00:01Z", null, null, null));
      writer.recordSnapshotIdentity("DOID", "v1", REVIEWED);
      writer.recordPropertyEnrichment("DOID", "v1", "v2");
      writer.upsertSignals(List.of(
          new CatalogStore.OntologySignal("DOID", "local", "snapshot_class_count", "", 10, "2025-07-01")));
      writer.replaceBasePrefixes("obofoundry", List.of(
          new CatalogStore.OntologyBasePrefix("DOID", DOID_NAMESPACE, "obofoundry", "2025-07-01")));
      writer.upsertPriors(List.of(new CatalogStore.OntologyPrior("DOID", 0.5, false, "{}", "f1", "2025-07-01")));
    }
    return file;
  }

  private static void assertEveryRowIsBioPortals(Path file) throws Exception {
    for (String table : SCOPED_TABLES) {
      assertTrue(hasColumn(file, table, "source_system"), table);
      assertEquals(List.of(List.of("bioportal")), rows(file, "SELECT DISTINCT source_system FROM " + table), table);
    }
    assertTrue(rows(file, "PRAGMA foreign_key_check").isEmpty());
  }

  @Test
  void aWholeLegacyCatalogMigratesEveryTableAndKeepsEveryRow() throws Exception {
    Path file = CatalogStoreLegacyFixture.legacyCatalog(directory.resolve("legacy.sqlite"));
    replaceTagTable(file, LEGACY_TAG_REFERENCE);
    sql(file, "CREATE INDEX tag_versions ON version_tag(version_id)");
    var tags = rows(file, "SELECT acronym, tag, version_id FROM version_tag ORDER BY acronym, tag");
    var snapshots = rows(file, "SELECT version_id, acronym, file_path, file_hash FROM snapshot ORDER BY acronym, version_id");

    try (CatalogStore catalog = CatalogStore.openFile(file.toString())) {
      assertFalse(catalog.hasSourceSystemSchema());
      assertFalse(catalog.hasSourceSystemSchema(), "a writable legacy catalog is asked again, not cached");
      catalog.initSchema();
      assertTrue(catalog.hasSourceSystemSchema());

      assertEquals("v3", catalog.resolveLatest("DOID").orElseThrow().versionId());
      assertEquals("v1", catalog.resolve("DOID", "release").orElseThrow().versionId());
      assertEquals("Original DOID", catalog.snapshotIdentity("DOID", "v1").orElseThrow().name());
      assertEquals("v2", catalog.propertyEnrichment("DOID", "v1").orElseThrow());
      assertEquals(3, catalog.loadSignals(null, null).size());
      assertEquals(1, catalog.loadBasePrefixes("obofoundry").size());
      assertEquals(0.7, catalog.loadRankingSnapshot().priorOf(SourceKey.bioPortal("DOID")).orElseThrow().priorScore());
      assertEquals(3, catalog.ingestHistory("DOID").size());

      var version = rows(file, "PRAGMA schema_version");
      catalog.initSchema();
      assertEquals(version, rows(file, "PRAGMA schema_version"), "a migrated catalog is not rebuilt again");
    }
    assertEveryRowIsBioPortals(file);
    assertEquals(tags, rows(file, "SELECT acronym, tag, version_id FROM version_tag ORDER BY acronym, tag"));
    assertEquals(snapshots,
        rows(file, "SELECT version_id, acronym, file_path, file_hash FROM snapshot ORDER BY acronym, version_id"));
    assertEquals(1, rows(file, "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = 'tag_versions'").size());
  }

  @ParameterizedTest
  @ValueSource(strings = {"snapshot", "version_tag", "snapshot_identity", "snapshot_property_enrichment",
      "ontology_signal", "ontology_base_prefix", "ontology_prior"})
  void aSingleTableLeftInTheOldShapeMigratesOnItsOwn(String table) throws Exception {
    Path file = currentCatalog(table + ".sqlite");
    var schema = CatalogStoreLegacyFixture.OPTIONAL_SCHEMA;
    switch (table) {
      case "snapshot" -> rebuild(file, table, CatalogStoreLegacyFixture.CORE_SCHEMA.get(2),
          "version_id, acronym, declared_version, released_at, ingested_at, format, hierarchy_status, class_count, "
              + "edge_count, file_path, file_hash, license_tier, backend, submission_id, source_date");
      case "version_tag" -> {
        replaceTagTable(file, "CREATE TABLE version_tag (acronym TEXT NOT NULL, tag TEXT NOT NULL, "
            + "version_id TEXT NOT NULL, PRIMARY KEY (acronym, tag))");
        sql(file, "CREATE INDEX tag_versions ON version_tag(version_id)");
      }
      case "snapshot_identity" -> rebuild(file, table, schema.get(0), "acronym, version_id, name, iri, raw_namespace");
      case "snapshot_property_enrichment" -> rebuild(file, table, schema.get(1), "acronym, old_version, new_version");
      case "ontology_signal" -> rebuild(file, table, schema.get(3),
          "acronym, authority, signal_kind, period, value, fetched_at");
      case "ontology_base_prefix" -> rebuild(file, table, schema.get(4), "acronym, prefix, source, updated_at");
      default -> rebuild(file, table, schema.get(5),
          "acronym, prior_score, retired, components_json, formula_version, computed_at");
    }
    int count = rows(file, "SELECT * FROM " + table).size();
    assertFalse(hasColumn(file, table, "source_system"));

    try (CatalogStore catalog = CatalogStore.openFile(file.toString())) {
      catalog.initSchema();
      assertEquals("v2", catalog.resolveLatest("DOID").orElseThrow().versionId());
      assertEquals(REVIEWED, catalog.snapshotIdentity("DOID", "v1").orElseThrow());
      assertEquals("v2", catalog.propertyEnrichment("DOID", "v1").orElseThrow());
      assertEquals(10.0, catalog.loadSignals("local", "snapshot_class_count").get(0).value());
      assertEquals(DOID_NAMESPACE, catalog.loadBasePrefixes("obofoundry").get(0).prefix());
      assertEquals(0.5, catalog.loadRankingSnapshot().priorOf("DOID").orElseThrow().priorScore());
    }
    assertEquals(count, rows(file, "SELECT * FROM " + table).size());
    assertEveryRowIsBioPortals(file);
  }

  @Test
  void aMigrationThatWouldOrphanARowIsRolledBack() throws Exception {
    Path file = CatalogStoreLegacyFixture.legacyCatalog(directory.resolve("orphan.sqlite"));
    sql(file, "INSERT INTO ontology_signal VALUES ('GHOST', 'bioportal', 'views', '2025-01', 1, '2025-03-01')");
    String tablesQuery = "SELECT name, sql FROM sqlite_master WHERE type = 'table' ORDER BY name";
    var tables = rows(file, tablesQuery);
    var signals = rows(file, "SELECT * FROM ontology_signal ORDER BY acronym, signal_kind");
    try (CatalogStore catalog = CatalogStore.openFile(file.toString())) {
      SQLException failure = assertThrows(SQLException.class, catalog::initSchema);
      assertTrue(requireNonNull(failure.getMessage())
          .startsWith("Foreign key violation after source_system migration in table ontology_signal"), failure.toString());
      assertFalse(catalog.hasSourceSystemSchema());
    }
    assertEquals(tables, rows(file, tablesQuery));
    assertEquals(signals, rows(file, "SELECT * FROM ontology_signal ORDER BY acronym, signal_kind"));
  }

  @Test
  void aMigrationRefusesToRunInsideACallersTransaction() throws Exception {
    Path file = CatalogStoreLegacyFixture.legacyCatalog(directory.resolve("scoped.sqlite"));
    try (CatalogStore catalog = CatalogStore.openFile(file.toString())) {
      SQLException failure = assertThrows(SQLException.class, () -> catalog.inTransaction(catalog::initSchema));
      assertEquals("Catalog schema migration must run outside an existing transaction", failure.getMessage());
    }
    assertFalse(hasColumn(file, "snapshot", "source_system"));

    Path tagged = CatalogStoreLegacyFixture.legacyCatalog(directory.resolve("tagged.sqlite"));
    replaceTagTable(tagged, LEGACY_TAG_REFERENCE);
    var tagSchema = rows(tagged, "SELECT sql FROM sqlite_master WHERE name = 'version_tag'");
    try (CatalogStore catalog = CatalogStore.openFile(tagged.toString())) {
      SQLException failure = assertThrows(SQLException.class, () -> catalog.inTransaction(catalog::initSchema));
      assertEquals("Catalog schema migration must run outside an existing transaction", failure.getMessage());
    }
    assertEquals(tagSchema, rows(tagged, "SELECT sql FROM sqlite_master WHERE name = 'version_tag'"));
  }

  @Test
  void foreignKeyEnforcementTheConnectionAskedForSurvivesTheMigration() throws Exception {
    Path file = CatalogStoreLegacyFixture.legacyCatalog(directory.resolve("enforced.sqlite"));
    try (CatalogStore catalog = CatalogStore.openFile(file + "?foreign_keys=on")) {
      catalog.initSchema();
      assertEquals("v3", catalog.resolveLatest("DOID").orElseThrow().versionId());
      assertThrows(SQLException.class, () -> catalog.addSnapshot(new SnapshotInfo("x", "UNKNOWN", null, null,
          "2025-01-01", "OWL", "flat", null, null, "x.sqlite", "x", "open")));
    }
    assertEveryRowIsBioPortals(file);
  }

  @Test
  void aLegacyTagTableWithColumnsItDoesNotRecogniseIsKept() throws Exception {
    Path file = CatalogStoreLegacyFixture.legacyCatalog(directory.resolve("noted.sqlite"));
    replaceTagTable(file, """
        CREATE TABLE version_tag (
          acronym TEXT NOT NULL, tag TEXT NOT NULL,
          version_id TEXT NOT NULL REFERENCES snapshot(version_id), note TEXT, PRIMARY KEY (acronym, tag))""");
    var tags = rows(file, "SELECT * FROM version_tag ORDER BY acronym, tag");
    try (CatalogStore catalog = CatalogStore.openFile(file.toString())) {
      SQLException failure = assertThrows(SQLException.class, catalog::initSchema);
      assertEquals("Unsupported legacy version_tag columns; refusing to discard data", failure.getMessage());
    }
    assertEquals(tags, rows(file, "SELECT * FROM version_tag ORDER BY acronym, tag"));
    assertTrue(hasColumn(file, "version_tag", "note"));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "acronym TEXT NOT NULL REFERENCES snapshot(acronym), tag TEXT NOT NULL, version_id TEXT NOT NULL",
      "acronym TEXT NOT NULL, tag TEXT NOT NULL, version_id TEXT NOT NULL REFERENCES snapshot(file_hash)"})
  void aSingleColumnTagReferenceToAnotherSnapshotColumnMigratesAsAnyOtherTagTable(String columns) throws Exception {
    Path file = CatalogStoreLegacyFixture.legacyCatalog(directory.resolve("other-reference.sqlite"));
    replaceTagTable(file, "CREATE TABLE version_tag (" + columns + ", PRIMARY KEY (acronym, tag))");
    try (CatalogStore catalog = CatalogStore.openFile(file.toString())) {
      catalog.initSchema();
      assertEquals("v3", catalog.resolveLatest("DOID").orElseThrow().versionId());
      assertEquals("hv1", catalog.resolveLatest("HUMANDO").orElseThrow().versionId());
    }
    assertEveryRowIsBioPortals(file);
  }

  @Test
  void openingToServeMigratesAnExistingCatalogAndRefusesAMissingOne() throws Exception {
    Path file = CatalogStoreLegacyFixture.legacyCatalog(directory.resolve("served.sqlite"));
    try (CatalogStore served = CatalogStore.openForServing(file.toString())) {
      assertTrue(served.hasSourceSystemSchema());
      assertEquals("v3", served.resolveLatest("DOID").orElseThrow().versionId());
      assertThrows(SQLException.class, () -> served.setTag("DOID", "pinned", "v1"), "the served store is read-only");
    }
    assertEveryRowIsBioPortals(file);

    Path missing = directory.resolve("missing.sqlite");
    assertThrows(SQLException.class, () -> CatalogStore.openForServing(missing.toString()));
    assertFalse(Files.exists(missing));
  }

  @Test
  void requiredSchemaNeedsTheSnapshotSourceAndTagTables() throws Exception {
    try (CatalogStore empty = CatalogStore.openInMemory()) {
      assertFalse(empty.hasRequiredCatalogSchema());
      empty.initSchema();
      assertTrue(empty.hasRequiredCatalogSchema());
    }
    Path file = directory.resolve("partial.sqlite");
    sql(file, CatalogStoreLegacyFixture.CORE_SCHEMA.get(2));
    try (CatalogStore partial = CatalogStore.openForRead(file.toString())) {
      assertFalse(partial.hasRequiredCatalogSchema());
    }
    sql(file, CatalogStoreLegacyFixture.CORE_SCHEMA.get(1));
    try (CatalogStore partial = CatalogStore.openForRead(file.toString())) {
      assertFalse(partial.hasRequiredCatalogSchema());
    }
  }
}
