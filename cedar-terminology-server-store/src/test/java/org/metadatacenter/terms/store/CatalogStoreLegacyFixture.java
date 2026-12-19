package org.metadatacenter.terms.store;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds catalog files in the shapes older releases wrote, with plain JDBC, so tests can open them
 * the way a server or an ingest would. The legacy catalog predates {@code source_system}: every table
 * is keyed by the bare acronym, and every row implicitly belongs to BioPortal.
 */
final class CatalogStoreLegacyFixture {

  static final String DOID_IRI = "http://purl.obolibrary.org/obo/doid";
  static final String DOID_NAMESPACE = "http://purl.obolibrary.org/obo/DOID_";

  private CatalogStoreLegacyFixture() {
  }

  /** The core tables of a pre-source_system catalog, with a two-column tag reference. */
  static final List<String> CORE_SCHEMA = List.of(
      "CREATE TABLE ontology (iri TEXT PRIMARY KEY, name TEXT NOT NULL)",
      """
      CREATE TABLE ontology_source (
        acronym TEXT PRIMARY KEY, iri TEXT REFERENCES ontology(iri), name TEXT NOT NULL,
        source_iri TEXT, default_format TEXT, raw_namespace TEXT, kind TEXT NOT NULL DEFAULT 'ontology')""",
      """
      CREATE TABLE snapshot (
        version_id TEXT NOT NULL, acronym TEXT NOT NULL REFERENCES ontology_source(acronym),
        declared_version TEXT, released_at TEXT, ingested_at TEXT NOT NULL, format TEXT NOT NULL,
        hierarchy_status TEXT NOT NULL, class_count INTEGER, edge_count INTEGER,
        file_path TEXT NOT NULL, file_hash TEXT NOT NULL, license_tier TEXT NOT NULL,
        backend TEXT DEFAULT 'bioportal', submission_id INTEGER, source_date TEXT,
        PRIMARY KEY (version_id, acronym))""",
      """
      CREATE TABLE version_tag (
        acronym TEXT NOT NULL REFERENCES ontology_source(acronym), tag TEXT NOT NULL,
        version_id TEXT NOT NULL, PRIMARY KEY (acronym, tag),
        FOREIGN KEY (version_id, acronym) REFERENCES snapshot(version_id, acronym))""");

  /** The optional tables older catalogs could also carry, all without {@code source_system}. */
  static final List<String> OPTIONAL_SCHEMA = List.of(
      """
      CREATE TABLE snapshot_identity (
        acronym TEXT NOT NULL, version_id TEXT NOT NULL, name TEXT NOT NULL, iri TEXT, raw_namespace TEXT,
        PRIMARY KEY (acronym, version_id))""",
      """
      CREATE TABLE snapshot_property_enrichment (
        acronym TEXT NOT NULL, old_version TEXT NOT NULL, new_version TEXT NOT NULL,
        PRIMARY KEY (acronym, old_version))""",
      """
      CREATE TABLE ingest_event (
        id TEXT PRIMARY KEY NOT NULL, acronym TEXT NOT NULL, version_id TEXT, kind TEXT NOT NULL,
        status TEXT NOT NULL, backend TEXT, submission_id INTEGER, declared_version TEXT, released_at TEXT,
        source_date TEXT, started_at TEXT, retrieved_at TEXT, completed_at TEXT,
        raw_file_path TEXT, raw_file_hash TEXT, error_type TEXT)""",
      """
      CREATE TABLE ontology_signal (
        acronym TEXT NOT NULL, authority TEXT NOT NULL, signal_kind TEXT NOT NULL, period TEXT NOT NULL,
        value REAL NOT NULL, fetched_at TEXT NOT NULL,
        PRIMARY KEY (acronym, authority, signal_kind, period))""",
      """
      CREATE TABLE ontology_base_prefix (
        acronym TEXT NOT NULL, prefix TEXT NOT NULL, source TEXT NOT NULL, updated_at TEXT NOT NULL,
        PRIMARY KEY (acronym, prefix))""",
      """
      CREATE TABLE ontology_prior (
        acronym TEXT NOT NULL PRIMARY KEY, prior_score REAL NOT NULL, retired INTEGER NOT NULL DEFAULT 0,
        components_json TEXT NOT NULL, formula_version TEXT NOT NULL, computed_at TEXT NOT NULL)""");

  /**
   * Rows for the core tables. DOID holds three snapshots: {@code v1}, {@code v2}, and {@code v3},
   * a later extraction of v2's bytes that {@code latest} points at. HUMANDO shares DOID's iri, and
   * VS is a value-set collection.
   */
  static final List<String> CORE_ROWS = List.of(
      "INSERT INTO ontology VALUES ('" + DOID_IRI + "', 'Disease Ontology')",
      "INSERT INTO ontology_source VALUES ('DOID', '" + DOID_IRI + "', 'Disease Ontology', 'http://doid.owl', 'OWL', '"
          + DOID_NAMESPACE + "', 'ontology')",
      "INSERT INTO ontology_source VALUES ('HUMANDO', '" + DOID_IRI + "', 'Human DO', null, 'OWL', null, 'ontology')",
      "INSERT INTO ontology_source VALUES ('VS', null, 'Value Sets', null, 'SKOS', null, 'value_set_collection')",
      "INSERT INTO snapshot VALUES ('v1', 'DOID', '2025', '2025-01-01', '2025-01-02T00:00:00Z', 'OWL', "
          + "'subsumption', 10, 9, 'DOID/v1.sqlite', 'h1', 'open', 'bioportal', 1, '2025-01-01')",
      "INSERT INTO snapshot VALUES ('v2', 'DOID', '2025-06', '2025-06-01', '2025-06-02T00:00:00Z', 'OWL', "
          + "'subsumption', 12, 11, 'DOID/v2.sqlite', 'h2', 'open', 'bioportal', 2, null)",
      "INSERT INTO snapshot VALUES ('v3', 'DOID', '2025-06', '2025-06-01', '2025-07-01T00:00:00Z', 'OWL', "
          + "'subsumption', 12, 11, 'DOID/v3.sqlite', 'h2', 'open', 'obofoundry', null, null)",
      "INSERT INTO snapshot VALUES ('hv1', 'HUMANDO', '1', '2024-01-01', '2024-01-02T00:00:00Z', 'OWL', "
          + "'subsumption', 5, 4, 'HUMANDO/hv1.sqlite', 'hh', 'open', 'bioportal', null, null)",
      "INSERT INTO version_tag VALUES ('DOID', 'latest', 'v3')",
      "INSERT INTO version_tag VALUES ('DOID', 'release', 'v1')",
      "INSERT INTO version_tag VALUES ('HUMANDO', 'latest', 'hv1')");

  /** Rows for the optional tables, all about DOID. */
  static final List<String> OPTIONAL_ROWS = List.of(
      "INSERT INTO snapshot_identity VALUES ('DOID', 'v1', 'Original DOID', 'urn:original', 'urn:original:')",
      "INSERT INTO snapshot_property_enrichment VALUES ('DOID', 'v1', 'v2')",
      "INSERT INTO ingest_event (id, acronym, version_id, kind, status, backend, submission_id, completed_at, "
          + "raw_file_path, raw_file_hash) VALUES ('e1', 'DOID', 'v1', 'ingest', 'succeeded', 'bioportal', 1, "
          + "'2025-01-02T00:00:00Z', 'raw/DOID/v1.owl', 'h1')",
      "INSERT INTO ingest_event (id, acronym, kind, status, completed_at, error_type) "
          + "VALUES ('e2', 'DOID', 'ingest', 'failed', '2025-02-01T00:00:00Z', 'IOException')",
      "INSERT INTO ingest_event (id, acronym, version_id, kind, status, completed_at) "
          + "VALUES ('e3', 'DOID', 'v2', 'legacy', 'unknown', '2025-06-02T00:00:00Z')",
      "INSERT INTO ontology_signal VALUES ('DOID', 'local', 'snapshot_class_count', '', 100, '2025-03-01')",
      "INSERT INTO ontology_signal VALUES ('DOID', 'local', 'snapshot_native_count', '', 80, '2025-03-01')",
      "INSERT INTO ontology_signal VALUES ('DOID', 'bioportal', 'views', '2025-01', 12, '2025-03-01')",
      "INSERT INTO ontology_base_prefix VALUES ('DOID', '" + DOID_NAMESPACE + "', 'obofoundry', '2025-03-01')",
      "INSERT INTO ontology_prior VALUES ('DOID', 0.7, 0, '{}', 'f1', '2025-03-01')");

  /** Writes a complete legacy catalog, core and optional tables, with every fixture row. */
  static Path legacyCatalog(Path file) throws Exception {
    List<String> all = new ArrayList<>(CORE_SCHEMA);
    all.addAll(OPTIONAL_SCHEMA);
    all.addAll(CORE_ROWS);
    all.addAll(OPTIONAL_ROWS);
    sql(file, all.toArray(String[]::new));
    return file;
  }

  /** Runs statements against a catalog file through a connection of its own. */
  static void sql(Path file, String... statements) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var statement = db.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }

  /** Every row a query returns, each as a list of its column values. */
  static List<List<Object>> rows(Path file, String query) throws Exception {
    List<List<Object>> result = new ArrayList<>();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + file);
         var statement = db.createStatement(); var rows = statement.executeQuery(query)) {
      int columns = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        List<Object> row = new ArrayList<>();
        for (int i = 1; i <= columns; i++) {
          row.add(rows.getObject(i));
        }
        result.add(row);
      }
    }
    return result;
  }

  /** Whether {@code table} has a column named {@code column}. */
  static boolean hasColumn(Path file, String table, String column) throws Exception {
    for (List<Object> row : rows(file, "PRAGMA table_info(" + table + ")")) {
      if (column.equals(row.get(1))) {
        return true;
      }
    }
    return false;
  }
}
