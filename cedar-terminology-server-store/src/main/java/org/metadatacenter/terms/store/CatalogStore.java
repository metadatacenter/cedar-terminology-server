package org.metadatacenter.terms.store;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.sqlite.SQLiteOpenMode;
import org.jspecify.annotations.Nullable;

/**
 * The global catalog: a small SQLite database that knows which ontology versions have been
 * ingested, where each snapshot file lives, and which version a movable tag such as {@code latest}
 * currently points to.
 *
 * Unlike {@link SnapshotStore} (one file per snapshot, no version columns), the catalog is a single
 * database spanning all ontologies and versions, so its rows carry {@code acronym} and
 * {@code version_id}. Request resolution is: look up {@code (acronym, tag)} here to get a
 * {@link SnapshotInfo}, open that snapshot file, then serve the read from it.
 *
 * <b>Ontology identity is the canonical {@code iri}</b> (VERSIONING-ROADMAP "The Model" §6.4, decision 2), held in
 * the iri-keyed {@code ontology} table. {@code acronym} is a per-source addressing label in
 * {@code ontology_source} — still the public handle every caller uses (REST paths, freeze pins,
 * template constraints), but no longer the identity, so the same ontology reached from two authorities
 * under two acronyms is one identity joined by iri. {@code snapshot} and {@code version_tag} stay
 * acronym-scoped (a snapshot is a specific source's version), so acronym-keyed resolution is unchanged
 * by the re-key; iri-keyed resolution ({@link #resolveLatestByIri}) spans an ontology's sources.
 *
 * A {@code version_id} is a content hash of the frozen subgraph, not the ontology's self-declared
 * version, so a pinned reference is reproducible.
 */
public class CatalogStore implements AutoCloseable {

  /** Metadata about a known ontology. */
  public record OntologyInfo(String acronym, @Nullable String name, @Nullable String sourceIri, @Nullable String defaultFormat) {}

  /** Metadata about one ingested snapshot (an ontology at a version). */
  public record SnapshotInfo(
      String versionId,
      String acronym,
      @Nullable String declaredVersion,
      @Nullable String releasedAt,
      String ingestedAt,
      @Nullable String format,
      String hierarchyStatus,
      @Nullable Integer classCount,
      @Nullable Integer edgeCount,
      @Nullable String filePath,
      String fileHash,
      String licenseTier) {

    /**
     * The date this snapshot's state entered circulation: the calendar-date component of the source's
     * release timestamp, or of the ingest timestamp when the source records no release. BioPortal's
     * timestamps are day-granular, so the time-of-day and UTC offset carry no information; truncating
     * to the day is both faithful and offset-independent. Every response that reports a version's
     * effective date reads it here, so no two of them disagree.
     */
    public String effectiveDate() {
      String source = releasedAt != null ? releasedAt : ingestedAt;
      return source.length() >= 10 ? source.substring(0, 10) : source;
    }

    /** The snapshot's file. Every snapshot ingested to a file records one; only a legacy row lacks it. */
    public String requireFilePath() {
      if (filePath == null)
        throw new IllegalStateException("Snapshot " + acronym + "@" + versionId + " records no file");
      return filePath;
    }
  }

  /**
   * One completed attempt, separate from content identity. Times are UTC instants; retrievedAt is
   * when the download completed, never a publisher's release date. Raw paths are catalog-relative.
   * Legacy entries preserve only facts known before history was introduced. Failed attempts need
   * not have a snapshot or an archive. Error types, rather than messages/URLs, avoid retaining secrets.
   */
  public record IngestEvent(String id, String acronym, @Nullable String versionId, String kind, String status,
      @Nullable String backend, @Nullable Integer submissionId, @Nullable String declaredVersion, @Nullable String releasedAt, @Nullable String sourceDate,
      String startedAt, @Nullable String retrievedAt, String completedAt, @Nullable String rawFilePath, @Nullable String rawFileHash,
      @Nullable String errorType) {}

  /**
   * First-observation provenance for a snapshot: the {@code backend} it came from;
   * the source's {@code submissionId} (BioPortal's monotonic, reliable per-upload
   * key — captured at ingest, not reconstructable offline); and the {@code sourceDate}, the date the
   * source claims for itself, distinct from the upload date in {@code released_at}. None of these
   * participate in identity or resolution.
   */
  public record SnapshotProvenance(@Nullable String backend, @Nullable Integer submissionId, @Nullable String sourceDate) {

    private static final java.util.regex.Pattern ISO_DATE =
        java.util.regex.Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    /**
     * The self-claimed date embedded in a declared-version string, or null when it carries none. The
     * BioPortal version string is often a date or contains one ({@code "2026-06-08"},
     * {@code "releases/2021-10-26"}); this extracts the first valid ISO calendar date. Free-text or
     * non-date labels ({@code "Light"}, {@code "English 051319"}, {@code "10-2024"}) yield null. This
     * is the version-string's self-date (VERSIONING-ROADMAP "The Model" §2), not the BioPortal upload date.
     */
    public static @Nullable String sourceDateFromDeclaredVersion(@Nullable String declaredVersion) {
      if (declaredVersion == null) {
        return null;
      }
      java.util.regex.Matcher m = ISO_DATE.matcher(declaredVersion);
      while (m.find()) {
        try {
          return java.time.LocalDate.parse(m.group()).toString(); // validate; reject 2026-13-40
        } catch (java.time.format.DateTimeParseException notADate) {
          // keep scanning: a later match may be a real date
        }
      }
      return null;
    }
  }

  /** The conventional tag for the current version of an ontology. */
  public static final String TAG_LATEST = "latest";

  /** {@code ontology.kind} for a regular ontology — the default for every existing row. */
  public static final String KIND_ONTOLOGY = "ontology";
  /**
   * {@code ontology.kind} for a BioPortal value-set collection. A collection is a distinct BioPortal
   * artifact type (its members are value sets, not ontology classes), but it is ingested and versioned
   * through the same content-hash mechanism as an ontology, so it lives in the same tables with this
   * discriminator. The discriminator keeps a value-set-collection version lookup from answering for an
   * ontology of the same acronym, and vice versa.
   */
  public static final String KIND_VALUE_SET_COLLECTION = "value_set_collection";

  private final Connection connection;

  /**
   * A connection each reading thread, or {@code null} when this store was opened to write.
   *
   * Every lookup consults the catalog to say which release answered it, so one connection here
   * serialises the whole server however many the snapshots and the index have.
   */
  private final @Nullable ReadConnections reads;

  /** Connections a serving catalog will open before threads start sharing one again. */
  private static final int READ_CONNECTION_LIMIT = 64;
  /**
   * Directory the catalog file lives in, used to resolve snapshot {@code file_path}s stored relative
   * to it. Null for an in-memory catalog, in which case relative paths are left as-is (resolved
   * against the process working directory by the opener).
   */
  private final @Nullable Path baseDir;

  private CatalogStore(Connection connection, @Nullable Path baseDir) {
    this(connection, baseDir, null);
  }

  private CatalogStore(Connection connection, @Nullable Path baseDir, @Nullable ReadConnections reads) {
    this.connection = connection;
    this.baseDir = baseDir;
    this.reads = reads;
  }

  /** The connection this call should use: a reading thread has its own when the store serves. */
  private Connection connection() throws SQLException {
    return reads == null ? connection : reads.get();
  }

  public static CatalogStore openFile(String path) throws SQLException {
    Path parent = Paths.get(path).toAbsolutePath().getParent();
    return new CatalogStore(DriverManager.getConnection("jdbc:sqlite:" + path), parent);
  }

  /**
   * Opens the catalog to answer queries, where lookups arrive on many threads at once.
   *
   * The store this returns writes nothing. An ingest opens the same file with {@link #openFile},
   * keeping the single connection its transactions need.
   *
   * Every connection opens the file read-only, as a served snapshot's and the index's do, so a
   * write through this store fails rather than changing the catalog. {@link #initSchema} still
   * succeeds on a catalog that needs no migration, because it then writes nothing; a catalog that
   * needs one has to be opened with {@link #openFile}. SQLite creates no file it opens read-only,
   * so a mistyped path fails to open, where a read-write open would leave an empty catalog there
   * that the server would then serve.
   */
  public static CatalogStore openForRead(String path) throws SQLException {
    Path parent = Paths.get(path).toAbsolutePath().getParent();
    String readOnly = path + "?open_mode=" + SQLiteOpenMode.READONLY.flag;
    Connection first = DriverManager.getConnection("jdbc:sqlite:" + readOnly);
    return new CatalogStore(first, parent,
        ReadConnections.single(readOnly, first, c -> { }, READ_CONNECTION_LIMIT));
  }

  /**
   * Brings an existing catalog to the current schema, then opens it for queries, as the server does.
   *
   * <p>A migration writes, and {@link #openForRead} cannot, so it runs through a brief writing open
   * and the server then holds the catalog read-only. Each migration step adds only what is missing,
   * so a catalog already current is not written, and a read-only mount still opens. The writing open
   * is made only for a file that exists, because it would otherwise create an empty catalog.
   *
   * <p>A catalog that needs a migration it cannot receive, because the file or its mount is
   * read-only, fails here with SQLITE_READONLY.
   */
  public static CatalogStore openForServing(String path) throws SQLException {
    if (Files.isRegularFile(Path.of(path))) {
      try (CatalogStore schema = openFile(path)) {
        schema.initSchema();
      }
    }
    return openForRead(path);
  }

  /** How long a write waits for a lock held by another connection (e.g. a live server reading the
   *  catalog) before failing, instead of erroring immediately with SQLITE_BUSY. */
  public void setBusyTimeoutMillis(int millis) throws SQLException {
    try (Statement s = connection().createStatement()) {
      s.execute("PRAGMA busy_timeout = " + millis);
    }
  }

  public static CatalogStore openInMemory() throws SQLException {
    return new CatalogStore(DriverManager.getConnection("jdbc:sqlite::memory:"), null);
  }

  /**
   * The directory the catalog file lives in, or empty for an in-memory catalog. Snapshot
   * {@code file_path}s are stored relative to this so the whole store (catalog + snapshots) can be
   * copied to any location and served without rewriting paths. Ingestion uses it to relativize the
   * paths it records.
   */
  public Optional<Path> baseDir() {
    return Optional.ofNullable(baseDir);
  }

  /** The actual main database, so cleanup never opens a second connection to its own reserved file. */
  public Optional<Path> databaseFile() throws SQLException {
    try (Statement s = connection().createStatement(); ResultSet rs = s.executeQuery("PRAGMA database_list")) {
      while (rs.next()) {
        String file = rs.getString("file");
        if ("main".equals(rs.getString("name")) && file != null && !file.isEmpty()) return Optional.of(Path.of(file));
      }
      return Optional.empty();
    }
  }

  record SnapshotBinding(String acronym, String versionId, @Nullable String storedFilePath) {}

  boolean hasRequiredCatalogSchema() throws SQLException {
    return tableExists("snapshot") && tableExists("ontology_source") && tableExists("version_tag");
  }

  boolean hasOntologySource(String acronym) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT 1 FROM ontology_source WHERE acronym = ?")) {
      ps.setString(1, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  List<SnapshotBinding> allSnapshotBindings() throws SQLException {
    List<SnapshotBinding> out = new ArrayList<>();
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT acronym, version_id, file_path FROM snapshot ORDER BY acronym, version_id")) {
      while (rs.next()) {
        out.add(new SnapshotBinding(rs.getString(1), rs.getString(2), rs.getString(3)));
      }
    }
    return out;
  }

  /** Include even untagged snapshots or rows whose source metadata is missing. */
  List<Path> snapshotFiles() throws SQLException {
    return snapshotFiles(connection());
  }

  static List<Path> snapshotFiles(Connection database) throws SQLException {
    List<Path> files = new ArrayList<>();
    try (Statement s = database.createStatement(); ResultSet rs = s.executeQuery("SELECT file_path FROM snapshot")) {
      while (rs.next()) {
        String path = rs.getString(1);
        if (path == null || path.isBlank()) throw new SQLException("Snapshot has no file path");
        files.add(Path.of(path));
      }
    }
    return files;
  }

  /**
   * Resolves a stored snapshot path to an absolute filesystem path. An absolute stored path is
   * returned unchanged (backward compatibility with catalogs written before relative paths); a
   * relative one is resolved against {@link #baseDir}, or left as-is when there is no base dir.
   */
  private @Nullable String resolvePath(String stored) {
    if (stored == null) {
      return null;
    }
    Path p = Paths.get(stored);
    if (p.isAbsolute() || baseDir == null) {
      return stored;
    }
    return baseDir.resolve(p).normalize().toString();
  }

  public void initSchema() throws SQLException {
    // The ontology key is its canonical iri (VERSIONING-ROADMAP "The Model" §6.4, decision 2): iri is the
    // content-derived, source-independent identity, so the same ontology reached from two authorities
    // is one identity. acronym is demoted to a per-source addressing label in `ontology_source` — it
    // stays the public handle (REST paths, freeze pins, template constraints all address by acronym),
    // but it is no longer the identity. Migrate an old acronym-keyed `ontology` table to this split
    // before creating anything, so initSchema stays safe to call on any existing catalog.
    migrateAcronymKeyedOntologyTable();

    try (Statement s = connection().createStatement()) {
      // Canonical cross-source identity, keyed by iri. One row per distinct ontology; populated when
      // an iri is derived (an ontology whose iri cannot be derived — the empty LC-CARRIERS — has a
      // source row but no identity row, and is addressable only by acronym).
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS ontology (
            iri  TEXT PRIMARY KEY,
            name TEXT NOT NULL
          )""");
      // Per-source addressing label. acronym is unique within a catalog and is what callers address;
      // iri links it to its canonical identity (null until derived). Several acronyms can share one
      // iri when the same ontology is ingested from more than one source.
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS ontology_source (
            acronym        TEXT PRIMARY KEY,
            iri            TEXT REFERENCES ontology(iri),
            name           TEXT NOT NULL,
            source_iri     TEXT,
            default_format TEXT,
            raw_namespace  TEXT,
            kind           TEXT NOT NULL DEFAULT 'ontology'
          )""");
      s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ontology_source_iri ON ontology_source(iri)");
      // The key is (version_id, acronym), not version_id alone: version_id is a pure content hash,
      // and two different ontologies can legitimately publish byte-identical downloads (INCENTIVE and
      // INCENTIVE-VARS both resolve to the same SKOS file on BioPortal), which then share a hash.
      // Keying on the pair lets that content live once per source-ontology; keying on the hash alone
      // would let one ontology's snapshot silently overwrite the other's. Snapshots stay acronym-scoped
      // (a snapshot is a specific source's version), so resolution is unchanged by the iri re-key.
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS snapshot (
            version_id       TEXT NOT NULL,
            acronym          TEXT NOT NULL REFERENCES ontology_source(acronym),
            declared_version TEXT,
            released_at      TEXT,
            ingested_at      TEXT NOT NULL,
            format           TEXT NOT NULL,
            hierarchy_status TEXT NOT NULL,
            class_count      INTEGER,
            edge_count       INTEGER,
            file_path        TEXT NOT NULL,
            file_hash        TEXT NOT NULL,
            license_tier     TEXT NOT NULL,
            backend          TEXT DEFAULT 'bioportal',
            submission_id    INTEGER,
            source_date      TEXT,
            PRIMARY KEY (version_id, acronym)
          )""");
      s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_snapshot_acronym ON snapshot(acronym, released_at)");
      s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_snapshot_version ON snapshot(version_id)");
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS version_tag (
            acronym    TEXT NOT NULL REFERENCES ontology_source(acronym),
            tag        TEXT NOT NULL,
            version_id TEXT NOT NULL,
            PRIMARY KEY (acronym, tag),
            FOREIGN KEY (version_id, acronym) REFERENCES snapshot(version_id, acronym)
          )""");
    }
    // Additive column migrations, idempotent, so initSchema stays safe on any existing catalog.
    ensureColumn("ontology_source", "iri", "TEXT");
    ensureColumn("ontology_source", "raw_namespace", "TEXT");
    // Artifact-kind discriminator: value-set collections share these tables with ontologies but must
    // resolve separately. The constant DEFAULT means every existing row reads 'ontology' with no
    // backfill; only a value-set-collection ingest sets it otherwise.
    ensureColumn("ontology_source", "kind", "TEXT NOT NULL DEFAULT 'ontology'");
    // Provenance columns (display/audit only). backend carries a constant DEFAULT so every existing
    // row reads 'bioportal' with no separate backfill; submission_id and source_date are populated at
    // ingest and by the provenance backfill.
    ensureColumn("snapshot", "backend", "TEXT DEFAULT 'bioportal'");
    ensureColumn("snapshot", "submission_id", "INTEGER");
    ensureColumn("snapshot", "source_date", "TEXT");
    migrateVersionTagSnapshotReference();
    initIngestHistory();
    initRankingSchema();
  }

  /**
   * Additive ranking tables: raw upstream/local/CEDAR signals, authoritative term-IRI prefixes,
   * materialized ontology priors, and a collector audit log. Read paths guard on table presence so
   * older read-only catalogs continue serving without migration.
   */
  private void initRankingSchema() throws SQLException {
    try (Statement s = connection().createStatement()) {
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS ontology_signal (
            acronym     TEXT NOT NULL REFERENCES ontology_source(acronym),
            authority   TEXT NOT NULL,
            signal_kind TEXT NOT NULL,
            period      TEXT NOT NULL,
            value       REAL NOT NULL,
            fetched_at  TEXT NOT NULL,
            PRIMARY KEY (acronym, authority, signal_kind, period)
          )""");
      s.executeUpdate("""
          CREATE INDEX IF NOT EXISTS idx_ontology_signal_kind
            ON ontology_signal(authority, signal_kind, period)""");
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS ontology_base_prefix (
            acronym    TEXT NOT NULL REFERENCES ontology_source(acronym),
            prefix     TEXT NOT NULL,
            source     TEXT NOT NULL,
            updated_at TEXT NOT NULL,
            PRIMARY KEY (acronym, prefix)
          )""");
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS ontology_prior (
            acronym         TEXT PRIMARY KEY REFERENCES ontology_source(acronym),
            prior_score     REAL NOT NULL,
            retired         INTEGER NOT NULL DEFAULT 0,
            components_json TEXT NOT NULL,
            formula_version TEXT NOT NULL,
            computed_at     TEXT NOT NULL
          )""");
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS signal_fetch_run (
            id           TEXT PRIMARY KEY,
            authority    TEXT NOT NULL,
            collector    TEXT NOT NULL,
            status       TEXT NOT NULL,
            rows_written INTEGER NOT NULL DEFAULT 0,
            started_at   TEXT NOT NULL,
            completed_at TEXT NOT NULL,
            error_type   TEXT
          )""");
    }
  }

  /** The old tag table referenced the hash alone, before snapshots became acronym-scoped. */
  private boolean hasLegacyVersionTagReference() throws SQLException {
    int snapshotColumns = 0;
    boolean versionColumn = false;
    try (Statement statement = connection().createStatement();
         ResultSet rows = statement.executeQuery("PRAGMA foreign_key_list(version_tag)")) {
      while (rows.next()) {
        if ("snapshot".equals(rows.getString("table"))) {
          snapshotColumns++;
          versionColumn = "version_id".equals(rows.getString("from"))
              && "version_id".equals(rows.getString("to"));
        }
      }
    }
    return snapshotColumns == 1 && versionColumn;
  }

  /**
   * Rebuilds only the known legacy tag table. Validate the scoped references before replacing it;
   * invalid rows, failed DDL, or interrupted work leave the original table and tags intact.
   */
  private void migrateVersionTagSnapshotReference() throws SQLException {
    if (!hasLegacyVersionTagReference()) return;
    if (!connection().getAutoCommit())
      throw new SQLException("Catalog schema migration must run outside an existing transaction");
    boolean foreignKeys;
    try (Statement statement = connection().createStatement();
         ResultSet rows = statement.executeQuery("PRAGMA foreign_keys")) {
      foreignKeys = rows.next() && rows.getInt(1) != 0;
    }
    // SQLite requires this outside the transaction when rebuilding a table. In particular, the
    // malformed old reference can otherwise reject even the zero-row writer-reservation UPDATE.
    try (Statement statement = connection().createStatement()) {
      statement.execute("PRAGMA foreign_keys=OFF");
    }
    try {
      inTransaction(() -> {
        try (Statement statement = connection().createStatement()) {
          statement.executeUpdate("UPDATE snapshot SET file_path=file_path WHERE 0");
          if (!hasLegacyVersionTagReference()) return; // another initializer migrated it first
          List<String> columns = new ArrayList<>();
          try (ResultSet rows = statement.executeQuery("PRAGMA table_info(version_tag)")) {
            while (rows.next()) columns.add(rows.getString("name"));
          }
          if (!columns.equals(List.of("acronym", "tag", "version_id")))
            throw new SQLException("Unsupported legacy version_tag columns; refusing to discard data");
          List<String> schemaObjects = new ArrayList<>();
          try (ResultSet rows = statement.executeQuery("""
              SELECT sql FROM sqlite_master WHERE tbl_name='version_tag'
                AND type IN ('index', 'trigger') AND sql IS NOT NULL ORDER BY type, name""")) {
            while (rows.next()) schemaObjects.add(rows.getString(1));
          }
          statement.executeUpdate("""
              CREATE TABLE version_tag_scoped (
                acronym TEXT NOT NULL REFERENCES ontology_source(acronym),
                tag TEXT NOT NULL,
                version_id TEXT NOT NULL,
                PRIMARY KEY (acronym, tag),
                FOREIGN KEY (version_id, acronym) REFERENCES snapshot(version_id, acronym)
              )""");
          statement.executeUpdate("""
              INSERT INTO version_tag_scoped (rowid, acronym, tag, version_id)
              SELECT rowid, acronym, tag, version_id FROM version_tag""");
          try (ResultSet violations = statement.executeQuery("PRAGMA foreign_key_check(version_tag_scoped)")) {
            if (violations.next())
              throw new SQLException("Cannot migrate version_tag: tag row " + violations.getLong("rowid")
                  + " references a missing source or a snapshot outside its vocabulary");
          }
          statement.executeUpdate("DROP TABLE version_tag");
          statement.executeUpdate("ALTER TABLE version_tag_scoped RENAME TO version_tag");
          for (String sql : schemaObjects) statement.executeUpdate(sql);
        }
      });
    } finally {
      try (Statement statement = connection().createStatement()) {
        statement.execute("PRAGMA foreign_keys=" + (foreignKeys ? "ON" : "OFF"));
      }
    }
  }

  private void initIngestHistory() throws SQLException {
    // A migrated catalog needs no write, and a serving store may hold it read-only, as a container
    // does when the store is bind-mounted read-only. Take the writer lock only when there is work.
    if (tableHasColumn("ingest_event", "id")) return;
    inTransaction(() -> {
      try (Statement s = connection().createStatement()) {
        // Serialize migration with ingest/publication, including the initial legacy copy.
        s.executeUpdate("UPDATE snapshot SET file_path=file_path WHERE 0");
        if (tableHasColumn("ingest_event", "id")) return;
        // No cascading FK: audit records survive explicit snapshot retirement or identity cutover.
        // Ordinary ingest inserts successful events in the same transaction as their snapshot.
        s.executeUpdate("""
            CREATE TABLE ingest_event (
              id TEXT PRIMARY KEY NOT NULL,
              acronym TEXT NOT NULL, version_id TEXT,
              kind TEXT NOT NULL CHECK(kind IN ('ingest', 'reextract', 'legacy')),
              status TEXT NOT NULL CHECK(status IN ('succeeded', 'failed', 'unknown')),
              backend TEXT, submission_id INTEGER, declared_version TEXT, released_at TEXT,
              source_date TEXT, started_at TEXT, retrieved_at TEXT, completed_at TEXT,
              raw_file_path TEXT, raw_file_hash TEXT, error_type TEXT,
              CHECK(status != 'succeeded' OR version_id IS NOT NULL)
            )""");
        s.executeUpdate("CREATE INDEX idx_ingest_event_source ON ingest_event(acronym, completed_at)");
        s.executeUpdate("CREATE INDEX idx_ingest_event_version ON ingest_event(acronym, version_id)");
        s.executeUpdate("""
            INSERT INTO ingest_event (id, acronym, version_id, kind, status, backend, submission_id,
              declared_version, released_at, source_date, completed_at, raw_file_hash)
            SELECT 'legacy:' || acronym || ':' || version_id, acronym, version_id, 'legacy', 'unknown',
              backend, submission_id, declared_version, released_at, source_date, ingested_at, file_hash
            FROM snapshot""");
      }
    });
  }

  /** Appends an event. There is deliberately no update/delete API for ingest history. */
  public void recordIngestEvent(IngestEvent e) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT INTO ingest_event (id, acronym, version_id, kind, status, backend, submission_id,
          declared_version, released_at, source_date, started_at, retrieved_at, completed_at,
          raw_file_path, raw_file_hash, error_type) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
      ps.setString(1, e.id()); ps.setString(2, e.acronym()); ps.setString(3, e.versionId());
      ps.setString(4, e.kind()); ps.setString(5, e.status()); ps.setString(6, e.backend());
      setNullableInt(ps, 7, e.submissionId()); ps.setString(8, e.declaredVersion());
      ps.setString(9, e.releasedAt()); ps.setString(10, e.sourceDate());
      ps.setString(11, e.startedAt()); ps.setString(12, e.retrievedAt());
      ps.setString(13, e.completedAt()); ps.setString(14, e.rawFilePath());
      ps.setString(15, e.rawFileHash()); ps.setString(16, e.errorType());
      ps.executeUpdate();
    }
  }

  /** Chronological audit history for a source, with raw paths resolved against this catalog. */
  public List<IngestEvent> ingestHistory(String acronym) throws SQLException {
    List<IngestEvent> events = new ArrayList<>();
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT * FROM ingest_event WHERE acronym = ? ORDER BY rtrim(completed_at, 'Z'), rowid")) {
      ps.setString(1, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String raw = rs.getString("raw_file_path");
          if (raw != null && baseDir != null) raw = baseDir.resolve(raw).toString();
          events.add(new IngestEvent(rs.getString("id"), acronym, rs.getString("version_id"),
              rs.getString("kind"), rs.getString("status"), rs.getString("backend"),
              getNullableInt(rs, "submission_id"), rs.getString("declared_version"),
              rs.getString("released_at"), rs.getString("source_date"), rs.getString("started_at"),
              rs.getString("retrieved_at"), rs.getString("completed_at"), raw,
              rs.getString("raw_file_hash"), rs.getString("error_type")));
        }
      }
    }
    return events;
  }

  /**
   * Migrates a pre-re-key catalog whose {@code ontology} table is acronym-keyed to the iri-keyed
   * split: the old table becomes {@code ontology_source} (its acronym PK and every column intact), and
   * a fresh iri-keyed {@code ontology} identity table is populated from the distinct canonical iris
   * already stored. Detected by the old table still carrying an {@code acronym} column; a no-op
   * afterwards (the new {@code ontology} has no acronym), so it is safe to call on every open.
   */
  private void migrateAcronymKeyedOntologyTable() throws SQLException {
    if (!tableHasColumn("ontology", "acronym")) {
      return; // fresh catalog, or already migrated
    }
    try (Statement s = connection().createStatement()) {
      s.executeUpdate("ALTER TABLE ontology RENAME TO ontology_source");
    }
    // Old catalogs may predate the iri / raw_namespace / kind columns; ensure the source table has them.
    ensureColumn("ontology_source", "iri", "TEXT");
    ensureColumn("ontology_source", "raw_namespace", "TEXT");
    ensureColumn("ontology_source", "kind", "TEXT NOT NULL DEFAULT 'ontology'");
    try (Statement s = connection().createStatement()) {
      s.executeUpdate("CREATE TABLE IF NOT EXISTS ontology (iri TEXT PRIMARY KEY, name TEXT NOT NULL)");
      // One identity row per distinct derived iri, taking any of the source rows' names.
      s.executeUpdate("""
          INSERT OR IGNORE INTO ontology (iri, name)
          SELECT iri, MIN(name) FROM ontology_source
          WHERE iri IS NOT NULL AND iri <> '' GROUP BY iri""");
    }
  }

  /** Whether {@code table} exists and has a column named {@code column} (case-insensitive). */
  private boolean tableHasColumn(String table, String column) throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  /** Adds {@code column} to {@code table} when absent; a no-op when it is already there. Lets
   *  {@link #initSchema} evolve an on-disk catalog without a full migration. */
  private void ensureColumn(String table, String column, String type) throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return;
        }
      }
    }
    try (Statement s = connection().createStatement()) {
      s.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Registration
   * ------------------------------------------------------------------------------------------ */

  /** Registers or updates an ontology's per-source addressing row. Its canonical iri is linked later
   *  by {@link #setOntologyIri}, once derived from the ingested content. */
  public void upsertOntology(OntologyInfo o) throws SQLException {
    // Never downgrade an existing human-readable name back to the bare acronym. A re-ingest of a source
    // that offers no title (a direct URL or OBO Foundry, where the display name falls back to the
    // acronym) would otherwise wipe a name captured earlier or set by hand. So when the incoming name is
    // just the acronym, keep whatever richer name the row already holds; a real title still overwrites.
    String name = o.name();
    if (name == null || name.equals(o.acronym())) {
      String existing = ontologyName(o.acronym());
      if (existing != null && !existing.isBlank() && !existing.equals(o.acronym())) {
        name = existing;
      }
    }
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT INTO ontology_source (acronym, name, source_iri, default_format) VALUES (?, ?, ?, ?)
        ON CONFLICT(acronym) DO UPDATE SET
          name = excluded.name, source_iri = excluded.source_iri, default_format = excluded.default_format""")) {
      ps.setString(1, o.acronym());
      ps.setString(2, name);
      ps.setString(3, o.sourceIri());
      ps.setString(4, o.defaultFormat());
      ps.executeUpdate();
    }
  }

  /** The display name currently stored for {@code acronym}, or null if the ontology is not registered. */
  public @Nullable String ontologyName(String acronym) throws SQLException {
    try (PreparedStatement ps =
             connection().prepareStatement("SELECT name FROM ontology_source WHERE acronym = ?")) {
      ps.setString(1, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  /** Records an enrichment without removing the old version a template may still pin. */
  public void recordPropertyEnrichment(String acronym, String oldVersion, String newVersion) throws SQLException {
    try (Statement s = connection().createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS snapshot_property_enrichment(acronym TEXT,old_version TEXT,new_version TEXT NOT NULL,PRIMARY KEY(acronym,old_version))");
    }
    try (PreparedStatement p = connection().prepareStatement("INSERT INTO snapshot_property_enrichment VALUES(?,?,?) ON CONFLICT(acronym,old_version) DO UPDATE SET new_version=excluded.new_version")) {
      p.setString(1, acronym); p.setString(2, oldVersion); p.setString(3, newVersion); p.executeUpdate();
    }
  }

  public Optional<String> propertyEnrichment(String acronym, String oldVersion) throws SQLException {
    try (Statement s = connection().createStatement(); ResultSet r = s.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='snapshot_property_enrichment'")) {
      if (!r.next()) return Optional.empty();
    }
    try (PreparedStatement p = connection().prepareStatement("SELECT new_version FROM snapshot_property_enrichment WHERE acronym=? AND old_version=?")) {
      p.setString(1, acronym); p.setString(2, oldVersion);
      try (ResultSet r = p.executeQuery()) { return r.next() ? Optional.of(r.getString(1)) : Optional.empty(); }
    }
  }

  /**
   * Records an ingested snapshot. Idempotent on {@code (version_id, acronym)}: re-ingesting the same
   * content for the same ontology (same content-hash id) preserves the existing row. A different
   * ontology that happens to share the content hash gets its own row rather than overwriting this one.
   */
  public void addSnapshot(SnapshotInfo s) throws SQLException {
    addSnapshot(s, new SnapshotProvenance("bioportal", null, null));
  }

  /** Registers first-observation provenance atomically; false means the snapshot already existed. */
  public boolean addSnapshot(SnapshotInfo s, SnapshotProvenance provenance) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT INTO snapshot (version_id, acronym, declared_version, released_at, ingested_at, format,
                              hierarchy_status, class_count, edge_count, file_path, file_hash, license_tier,
                              backend, submission_id, source_date)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(version_id, acronym) DO NOTHING""")) {
      ps.setString(1, s.versionId());
      ps.setString(2, s.acronym());
      ps.setString(3, s.declaredVersion());
      ps.setString(4, s.releasedAt());
      ps.setString(5, s.ingestedAt());
      ps.setString(6, s.format());
      ps.setString(7, s.hierarchyStatus());
      setNullableInt(ps, 8, s.classCount());
      setNullableInt(ps, 9, s.edgeCount());
      ps.setString(10, s.filePath());
      ps.setString(11, s.fileHash());
      ps.setString(12, s.licenseTier());
      ps.setString(13, provenance.backend());
      setNullableInt(ps, 14, provenance.submissionId());
      ps.setString(15, provenance.sourceDate());
      return ps.executeUpdate() == 1;
    }
  }

  /**
   * Records an ontology's canonical {@code iri} (its cross-source identity) and the raw term-ID
   * {@code rawNamespace} it was derived from (kept as provenance). Set at ingest and by the identity
   * backfills; a no-op when the acronym is unknown. Idempotent — re-deriving overwrites.
   */
  public void setOntologyIri(String acronym, String iri, @Nullable String rawNamespace) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "UPDATE ontology_source SET iri = ?, raw_namespace = ? WHERE acronym = ?")) {
      ps.setString(1, iri);
      ps.setString(2, rawNamespace);
      ps.setString(3, acronym);
      ps.executeUpdate();
    }
    // Link the source to (and create if new) its canonical identity row. This is where an acronym
    // joins the iri-keyed identity: two acronyms deriving the same iri map to one identity row.
    if (iri != null && !iri.isBlank()) {
      try (PreparedStatement ps = connection().prepareStatement(
          "INSERT OR IGNORE INTO ontology (iri, name) SELECT ?, name FROM ontology_source WHERE acronym = ?")) {
        ps.setString(1, iri);
        ps.setString(2, acronym);
        ps.executeUpdate();
      }
    }
  }

  public record SnapshotIdentity(String name, String iri, @Nullable String rawNamespace) {}

  /**
   * Explicit reviewed repair for a reused acronym. Every historical version must be identified;
   * never infer that all old versions belong to either provider. Keeps snapshot rows and all
   * non-latest tags intact, and commits identities, current metadata and latest atomically.
   */
  public void promoteReviewedIdentity(String acronym, String expectedCurrent, String targetVersion,
      java.util.Map<String, SnapshotIdentity> identities) throws SQLException, java.io.IOException {
    inSnapshotTransaction(() -> {
      var held = listSnapshots(acronym).stream().map(SnapshotInfo::versionId)
          .collect(java.util.stream.Collectors.toSet());
      if (!held.equals(identities.keySet()) || !held.contains(targetVersion))
        throw new SQLException("Identity review must cover every held version: " + acronym);
      if (!resolveLatest(acronym).map(SnapshotInfo::versionId).filter(expectedCurrent::equals).isPresent())
        throw new SQLException("Latest changed since identity review: " + acronym);
      for (var entry : identities.entrySet()) {
        var identity = entry.getValue();
        if (identity == null || identity.name() == null || identity.name().isBlank()
            || identity.iri() == null || identity.iri().isBlank()
            || !identity.iri().equals(OntologyIri.canonical(identity.rawNamespace())))
          throw new SQLException("Incomplete or inconsistent reviewed identity: " + acronym);
        recordSnapshotIdentity(acronym, entry.getKey(), identity);
      }
      // The review covers every held version, the target among them, and each identity was checked above.
      var target = java.util.Objects.requireNonNull(identities.get(targetVersion));
      try (PreparedStatement p = connection().prepareStatement("UPDATE ontology_source SET name=? WHERE acronym=?")) {
        p.setString(1, target.name()); p.setString(2, acronym); p.executeUpdate();
      }
      setOntologyIri(acronym, target.iri(), target.rawNamespace());
      setTag(acronym, TAG_LATEST, targetVersion);
    });
  }

  /** Record reviewed version-specific identity without rewriting the snapshot or earlier evidence. */
  public void recordSnapshotIdentity(String acronym, String versionId, SnapshotIdentity identity)
      throws SQLException {
    if (resolveVersion(acronym, versionId).isEmpty())
      throw new SQLException("Cannot identify an unknown snapshot: " + acronym + "@" + versionId);
    createSnapshotIdentityTable();
    try (PreparedStatement p = connection().prepareStatement("""
        INSERT OR IGNORE INTO snapshot_identity(acronym,version_id,name,iri,raw_namespace)
        VALUES(?,?,?,?,?)""")) {
      p.setString(1, acronym); p.setString(2, versionId); p.setString(3, identity.name());
      p.setString(4, identity.iri()); p.setString(5, identity.rawNamespace()); p.executeUpdate();
    }
    if (!snapshotIdentity(acronym, versionId).filter(identity::equals).isPresent())
      throw new SQLException("Snapshot identity is already recorded differently: " + acronym + "@" + versionId);
  }

  /**
   * Explicitly retained identity when one addressing acronym has named different ontologies.
   * Snapshot bytes and existing pins remain immutable; identity belongs to the selected version.
   * Only recording an identity creates the table. {@link #initSchema} leaves it out, because the
   * server runs initSchema on a catalog it may hold on a read-only mount, and an older catalog
   * without the table must still open there; {@link #snapshotIdentity} reads such a catalog as
   * holding no recorded identity.
   */
  private void createSnapshotIdentityTable() throws SQLException {
    try (Statement s = connection().createStatement()) {
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS snapshot_identity (
            acronym TEXT NOT NULL,
            version_id TEXT NOT NULL,
            name TEXT NOT NULL,
            iri TEXT,
            raw_namespace TEXT,
            PRIMARY KEY (acronym, version_id),
            FOREIGN KEY (version_id, acronym) REFERENCES snapshot(version_id, acronym)
          )""");
    }
  }

  private boolean hasSnapshotIdentities() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet r = s.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='snapshot_identity'")) {
      return r.next();
    }
  }

  /** Resolve identity for an exact held version. Older read-only catalogs need no migration. */
  public Optional<SnapshotIdentity> snapshotIdentity(String acronym, String versionId) throws SQLException {
    if (resolveVersion(acronym, versionId).isEmpty()) return Optional.empty();
    if (hasSnapshotIdentities()) {
      try (PreparedStatement p = connection().prepareStatement(
          "SELECT name,iri,raw_namespace FROM snapshot_identity WHERE acronym=? AND version_id=?")) {
        p.setString(1, acronym); p.setString(2, versionId);
        try (ResultSet r = p.executeQuery()) {
          if (r.next()) return Optional.of(new SnapshotIdentity(r.getString(1), r.getString(2), r.getString(3)));
        }
      }
    }
    try (PreparedStatement p = connection().prepareStatement(
        "SELECT name,iri,raw_namespace FROM ontology_source WHERE acronym=?")) {
      p.setString(1, acronym);
      try (ResultSet r = p.executeQuery()) {
        return r.next() ? Optional.of(new SnapshotIdentity(r.getString(1), r.getString(2), r.getString(3))) : Optional.empty();
      }
    }
  }

  /**
   * Detaches an ontology from its canonical identity, leaving it addressable by acronym only. The
   * {@code raw_namespace} is kept as provenance. Used when a derived iri turns out not to identify
   * this ontology — a placeholder/host base, or a namespace it merely imports (de-confliction). The
   * orphaned identity row, if any, is left for {@link #pruneOrphanIdentities} to reap.
   */
  public void clearOntologyIri(String acronym) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "UPDATE ontology_source SET iri = NULL WHERE acronym = ?")) {
      ps.setString(1, acronym);
      ps.executeUpdate();
    }
  }

  /** Canonical iris claimed by more than one source-acronym, ascending — the de-confliction work
   *  list: each is either a true duplicate (same content) or a false merge to resolve. */
  public List<String> sharedIris() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT iri FROM ontology_source "
             + "WHERE iri IS NOT NULL GROUP BY iri HAVING COUNT(*) > 1 ORDER BY iri")) {
      List<String> out = new ArrayList<>();
      while (rs.next()) {
        out.add(rs.getString(1));
      }
      return out;
    }
  }

  /** Deletes identity rows no source-acronym points at any more (after de-confliction cleared their
   *  last referrer). Returns the number removed. */
  public int pruneOrphanIdentities() throws SQLException {
    try (Statement s = connection().createStatement()) {
      return s.executeUpdate("DELETE FROM ontology WHERE iri NOT IN "
          + "(SELECT iri FROM ontology_source WHERE iri IS NOT NULL)");
    }
  }

  /**
   * Records an ontology row's artifact {@code kind} (see {@link #KIND_ONTOLOGY} /
   * {@link #KIND_VALUE_SET_COLLECTION}). Set by the value-set-collection ingest after the shared
   * content-hash ingest has registered the row; a no-op when the acronym is unknown. Idempotent.
   */
  public void setOntologyKind(String acronym, String kind) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "UPDATE ontology_source SET kind = ? WHERE acronym = ?")) {
      ps.setString(1, kind);
      ps.setString(2, acronym);
      ps.executeUpdate();
    }
  }

  /**
   * Every acronym the catalog marks as a value-set collection.
   *
   * A value set is reached through the collection that holds it, so a search that names no source
   * still has a bounded set to look in — one, as it happens, across the whole served catalog.
   */
  public List<String> listValueSetCollections() throws SQLException {
    List<String> out = new ArrayList<>();
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT acronym FROM ontology_source WHERE kind = ? ORDER BY acronym")) {
      ps.setString(1, KIND_VALUE_SET_COLLECTION);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
    }
    return out;
  }

  /**
   * Whether an acronym is registered as a value-set collection (as opposed to an ordinary ontology, or
   * unknown). Gates value-set-collection version resolution so it never answers for an ontology of the
   * same acronym.
   */
  public boolean isValueSetCollection(@Nullable String acronym) throws SQLException {
    if (acronym == null) {
      return false;
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT 1 FROM ontology_source WHERE acronym = ? AND kind = ?")) {
      ps.setString(1, acronym);
      ps.setString(2, KIND_VALUE_SET_COLLECTION);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * The acronym of the ontology that owns a term ID-space (raw namespace) — the reverse of the A6
   * {@code iri} derivation. Resolves <b>only when exactly one</b> ontology claims the namespace: a
   * namespace shared by several (generic webprotege/host bases) is ambiguous and yields empty, so a
   * caller mapping a class IRI to its ontology never guesses. Used to freeze a class-valued
   * constraint: {@code classIri → idspace → acronym → resolve-current}.
   */
  public Optional<String> acronymForNamespace(@Nullable String rawNamespace) throws SQLException {
    if (rawNamespace == null) {
      return Optional.empty();
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT acronym FROM ontology_source WHERE raw_namespace = ?")) {
      ps.setString(1, rawNamespace);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        String only = rs.getString(1);
        return rs.next() ? Optional.empty() : Optional.of(only); // >1 match ⇒ ambiguous ⇒ empty
      }
    }
  }

  /** The ontology's canonical {@code iri}, or empty when the acronym is unknown or its iri is not yet
   *  derived. */
  public Optional<String> ontologyIri(String acronym) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("SELECT iri FROM ontology_source WHERE acronym = ?")) {
      ps.setString(1, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
      }
    }
  }

  /**
   * Every ontology whose canonical {@code iri} equals the given one, by acronym (ascending). The
   * cross-source identity query (VERSIONING-ROADMAP "The Model" §6.4): the canonical iri is content-derived and
   * source-independent, so the same ontology ingested from two authorities under two acronyms shares
   * one iri and this returns both — the join that {@code acronym} alone cannot make. Normally a single
   * acronym; more than one means the same ontology is held under several labels. Empty for an unknown
   * or not-yet-derived iri.
   */
  public List<String> acronymsForIri(@Nullable String iri) throws SQLException {
    List<String> acronyms = new ArrayList<>();
    if (iri == null) {
      return acronyms;
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT acronym FROM ontology_source WHERE iri = ? ORDER BY acronym")) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          acronyms.add(rs.getString(1));
        }
      }
    }
    return acronyms;
  }

  /**
   * Explicit maintenance repair of a snapshot's submission selector and source date. Ordinary ingest
   * supplies provenance to {@link #addSnapshot(SnapshotInfo, SnapshotProvenance)} so repeats cannot
   * overwrite it. A no-op when the snapshot is unknown; leaves the backend unchanged.
   */
  public void setSnapshotProvenance(String versionId, String acronym, @Nullable Integer submissionId, @Nullable String sourceDate)
      throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "UPDATE snapshot SET submission_id = ?, source_date = ? WHERE version_id = ? AND acronym = ?")) {
      setNullableInt(ps, 1, submissionId);
      ps.setString(2, sourceDate);
      ps.setString(3, versionId);
      ps.setString(4, acronym);
      ps.executeUpdate();
    }
  }

  /**
   * Records the backend a snapshot's bytes were ingested from (the {@code snapshot.backend} column).
   * A no-op when the snapshot is unknown. Every snapshot defaults to {@code bioportal}; a
   * non-BioPortal ingest calls this to record its true origin. Backend is audit provenance only — it
   * does not participate in identity, which is the source-independent content hash. Idempotent.
   */
  public void setSnapshotBackend(String versionId, String acronym, String backend) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "UPDATE snapshot SET backend = ? WHERE version_id = ? AND acronym = ?")) {
      ps.setString(1, backend);
      ps.setString(2, versionId);
      ps.setString(3, acronym);
      ps.executeUpdate();
    }
  }

  /** A snapshot's provenance, or empty when the {@code (versionId, acronym)} is unknown. */
  public Optional<SnapshotProvenance> snapshotProvenance(String versionId, String acronym) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT backend, submission_id, source_date FROM snapshot WHERE version_id = ? AND acronym = ?")) {
      ps.setString(1, versionId);
      ps.setString(2, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        return Optional.of(new SnapshotProvenance(rs.getString("backend"),
            getNullableInt(rs, "submission_id"), rs.getString("source_date")));
      }
    }
  }

  /**
   * Points a tag (e.g. {@link #TAG_LATEST}) at a version. Idempotent: re-pointing a tag replaces
   * the previous target in a single statement, so a reader never sees the tag between two versions.
   */
  public void setTag(String acronym, String tag, String versionId) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT INTO version_tag (acronym, tag, version_id)
        SELECT ?, ?, ? WHERE EXISTS (
          SELECT 1 FROM snapshot s JOIN ontology_source o ON o.acronym = s.acronym
          WHERE s.acronym = ? AND s.version_id = ?)
        ON CONFLICT(acronym, tag) DO UPDATE SET version_id = excluded.version_id""")) {
      ps.setString(1, acronym);
      ps.setString(2, tag);
      ps.setString(3, versionId);
      ps.setString(4, acronym);
      ps.setString(5, versionId);
      // Foreign-key enforcement is connection-specific in SQLite. Guard the same scoped target
      // within this statement even when a caller has not enabled PRAGMA foreign_keys.
      if (ps.executeUpdate() == 0)
        throw new SQLException("Cannot tag unknown snapshot " + acronym + " at version " + versionId);
    }
  }

  /**
   * One snapshot's place in a content-hash cutover: its current {@code (acronym, oldVersionId)} and
   * the {@code newVersionId} (normalized content hash) it should take. {@code keep} is false for a
   * merged-away duplicate — a snapshot whose content is byte-different but identical to another of
   * the same ontology; its row is dropped and its tag repointed to the survivor that shares the
   * content hash.
   */
  public record VersionRemap(String acronym, String oldVersionId, String newVersionId, boolean keep) {}

  /**
   * Rewrites {@code version_id}s from the raw-file hash to the normalized content hash in a single
   * transaction (VERSIONING-ROADMAP "The Model" §4.3 cutover). Tags are repointed to the surviving content hash,
   * merged-away duplicate rows are deleted, and surviving rows take their new id. {@code file_path}
   * and {@code file_hash} are left untouched: {@code file_hash} already holds the raw hash (now
   * provenance), and existing snapshot files keep their names ({@code file_path} stays authoritative).
   * Foreign-key enforcement is disabled first so the intermediate state (tags repointed before rows)
   * is allowed.
   */
  public void cutoverToContentHash(List<VersionRemap> remaps) throws SQLException {
    try (Statement fk = connection().createStatement()) {
      fk.execute("PRAGMA foreign_keys=OFF"); // a no-op inside a transaction, so set it before one
    }
    boolean autoCommit = connection().getAutoCommit();
    connection().setAutoCommit(false);
    try (PreparedStatement tag = connection().prepareStatement(
             "UPDATE version_tag SET version_id = ? WHERE acronym = ? AND version_id = ?");
         PreparedStatement del = connection().prepareStatement(
             "DELETE FROM snapshot WHERE acronym = ? AND version_id = ?");
         PreparedStatement upd = connection().prepareStatement(
             "UPDATE snapshot SET version_id = ? WHERE acronym = ? AND version_id = ?")) {
      // 1. Repoint every tag from its old id to the surviving content hash (covers a tag that sat on
      //    a merged-away duplicate — it maps to the survivor).
      for (VersionRemap r : remaps) {
        if (!r.newVersionId().equals(r.oldVersionId())) {
          tag.setString(1, r.newVersionId());
          tag.setString(2, r.acronym());
          tag.setString(3, r.oldVersionId());
          tag.executeUpdate();
        }
      }
      // 2. Drop merged-away duplicate rows.
      for (VersionRemap r : remaps) {
        if (!r.keep()) {
          del.setString(1, r.acronym());
          del.setString(2, r.oldVersionId());
          del.executeUpdate();
        }
      }
      // 3. Give each surviving row its content-hash id.
      for (VersionRemap r : remaps) {
        if (r.keep() && !r.newVersionId().equals(r.oldVersionId())) {
          upd.setString(1, r.newVersionId());
          upd.setString(2, r.acronym());
          upd.setString(3, r.oldVersionId());
          upd.executeUpdate();
        }
      }
      connection().commit();
    } catch (SQLException e) {
      connection().rollback();
      throw e;
    } finally {
      connection().setAutoCommit(autoCommit);
    }
  }

  /** A unit of catalog work run atomically inside one transaction. */
  @FunctionalInterface
  public interface TransactionalWork {
    void run() throws SQLException;
  }

  /**
   * Runs {@code work} inside a single transaction: every catalog write it performs commits together,
   * or on failure rolls back together. Used to register a freshly-ingested snapshot atomically, so a
   * crash mid-registration cannot leave the catalog exposing a half-registered snapshot — a snapshot
   * row without its {@code latest} tag, or a served snapshot with no canonical iri. Each write is also
   * an idempotent upsert, so re-running the work after an interruption heals any partial state; the
   * transaction additionally guarantees no partial state is ever visible to a concurrent reader.
   *
   * Not reentrant: do not nest, and do not call from a method that manages its own transaction
   * ({@link #cutoverToContentHash}). Foreign keys stay enforced, so the work must write in dependency
   * order (ontology_source before snapshot before version_tag).
   */
  public void inTransaction(TransactionalWork work) throws SQLException {
    boolean autoCommit = connection().getAutoCommit();
    connection().setAutoCommit(false);
    try {
      work.run();
      connection().commit();
    } catch (SQLException | RuntimeException | Error e) {
      connection().rollback();
      throw e;
    } finally {
      connection().setAutoCommit(autoCommit);
    }
  }

  /** Files are published or pruned only while holding the catalog's writer reservation. */
  @FunctionalInterface
  public interface SnapshotFileWork {
    void run() throws SQLException, java.io.IOException;
  }

  public void inSnapshotTransaction(SnapshotFileWork work) throws SQLException, java.io.IOException {
    try {
      inTransaction(() -> {
        // Acquire SQLite's writer reservation before looking at files or reading references.
        // A zero-row UPDATE takes that reservation without changing snapshot metadata.
        try (Statement statement = connection().createStatement()) {
          statement.executeUpdate("UPDATE snapshot SET file_path=file_path WHERE 0");
        }
        try {
          work.run();
        } catch (java.io.IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      });
    } catch (java.io.UncheckedIOException e) {
      throw e.getCause();
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Resolution
   * ------------------------------------------------------------------------------------------ */

  /** Exact release metadata used by a corpus search. No open snapshot handles are retained. */
  public record IndexedRelease(SnapshotInfo snapshot, String name, @Nullable String iri,
                               @Nullable String authority, int versionCount, boolean superseded) {}

  /**
   * Resolve the index inventory in bounded batches. The content hash alone can identify snapshots
   * in different ontologies. Match both keys and omit missing pairs, even if a newer release exists.
   * A reviewed identity overrides the entire source identity, including an intentionally absent IRI.
   */
  public Map<String, IndexedRelease> indexedReleases(Map<String, String> versions) throws SQLException {
    Map<String, IndexedRelease> out = new LinkedHashMap<>();
    if (versions.isEmpty()) return out;
    boolean identities = hasSnapshotIdentities();
    String identity = identities
        ? "CASE WHEN i.acronym IS NULL THEN o.name ELSE i.name END, CASE WHEN i.acronym IS NULL THEN o.iri ELSE i.iri END"
        : "o.name, o.iri";
    String join = identities
        ? "LEFT JOIN snapshot_identity i ON i.acronym = s.acronym AND i.version_id = s.version_id" : "";
    var pairs = new ArrayList<>(versions.entrySet());
    // Two parameters per pair, below the older SQLite limit of 999.
    for (int start = 0; start < pairs.size(); start += 400) {
      var batch = pairs.subList(start, Math.min(start + 400, pairs.size()));
      String sql = """
          WITH requested(acronym, version_id) AS (VALUES %s)
          SELECT %s, s.*,
                 (SELECT COUNT(DISTINCT v.file_hash) FROM snapshot v WHERE v.acronym = s.acronym) release_count,
                 EXISTS (SELECT 1 FROM snapshot v WHERE v.acronym = s.acronym AND v.file_hash = s.file_hash
                         AND (v.ingested_at > s.ingested_at
                           OR (v.ingested_at = s.ingested_at AND v.version_id > s.version_id))) superseded
          FROM requested r
          JOIN snapshot s ON s.acronym = r.acronym AND s.version_id = r.version_id
          JOIN ontology_source o ON o.acronym = s.acronym
          %s
          """.formatted(String.join(",", java.util.Collections.nCopies(batch.size(), "(?,?)")), identity, join);
      try (PreparedStatement ps = connection().prepareStatement(sql)) {
        int n = 1;
        for (var pair : batch) {
          ps.setString(n++, pair.getKey());
          ps.setString(n++, pair.getValue());
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            SnapshotInfo snapshot = readSnapshot(rs);
            out.put(snapshot.acronym(), new IndexedRelease(snapshot, rs.getString(1), rs.getString(2),
                rs.getString("backend"), rs.getInt("release_count"), rs.getBoolean("superseded")));
          }
        }
      }
    }
    return out;
  }

  /** Catalog name discovery follows the latest tag even when the searchable index is behind it. */
  public Map<String, String> latestSnapshotPaths() throws SQLException {
    Map<String, String> paths = new LinkedHashMap<>();
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT s.acronym, s.file_path FROM version_tag t
        JOIN snapshot s ON s.acronym = t.acronym AND s.version_id = t.version_id
        WHERE t.tag = ?""")) {
      ps.setString(1, TAG_LATEST);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String path = resolvePath(rs.getString(2));
          if (path != null) paths.put(rs.getString(1), path);
        }
      }
    }
    return paths;
  }

  /** Resolves the snapshot a tag points to for an ontology. */
  public Optional<SnapshotInfo> resolve(@Nullable String acronym, @Nullable String tag) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT s.* FROM version_tag t
        JOIN snapshot s ON s.version_id = t.version_id AND s.acronym = t.acronym
        WHERE t.acronym = ? AND t.tag = ?""")) {
      ps.setString(1, acronym);
      ps.setString(2, tag);
      return firstSnapshot(ps);
    }
  }

  /** Resolves the current ("latest") snapshot for an ontology. */
  public Optional<SnapshotInfo> resolveLatest(String acronym) throws SQLException {
    return resolve(acronym, TAG_LATEST);
  }

  /**
   * Resolves a specific version of an ontology by its {@code version_id}, scoped to the acronym so a
   * content hash shared by two ontologies (INCENTIVE / INCENTIVE-VARS) resolves to this ontology's
   * own snapshot. This is how a pinned reference is served reproducibly, independent of where
   * {@code latest} currently points.
   */
  public Optional<SnapshotInfo> resolveVersion(String acronym, String versionId) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT * FROM snapshot WHERE acronym = ? AND version_id = ?")) {
      ps.setString(1, acronym);
      ps.setString(2, versionId);
      return firstSnapshot(ps);
    }
  }

  /**
   * Resolves the snapshot that was current as of a calendar date: the newest snapshot of the
   * ontology whose release date is on or before {@code asOfDate} (an ISO {@code YYYY-MM-DD}).
   *
   * Comparison is day-granular. BioPortal release timestamps carry varying UTC offsets
   * ({@code 2022-06-26T18:07:50.000-07:00}), so a lexicographic compare of the full timestamps
   * against a bare date would be both offset-sensitive and off by the time-of-day suffix. Comparing
   * on the date component ({@code substr(released_at,1,10)}) is offset-independent and matches the
   * data's true resolution — publications are dated, not timed. Snapshots with no recorded release
   * date are excluded: they cannot be placed on a timeline. Within a day, ties are broken by the
   * full released timestamp, then ingest order, then version id, so the choice is deterministic.
   */
  public Optional<SnapshotInfo> resolveAsOfDate(String acronym, String asOfDate) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT * FROM snapshot
        WHERE acronym = ? AND released_at IS NOT NULL AND substr(released_at, 1, 10) <= ?
        ORDER BY released_at DESC, ingested_at DESC, version_id DESC
        LIMIT 1""")) {
      ps.setString(1, acronym);
      ps.setString(2, asOfDate);
      return firstSnapshot(ps);
    }
  }

  /**
   * The ontology's snapshots whose self-declared version equals {@code declaredVersion}, newest
   * first. Declared versions are author-supplied and not unique — one ontology can publish several
   * submissions under a single label (INCENTIVE has three {@code 0.1.1}s) — so this returns every
   * match rather than a single row. A caller wanting one snapshot takes the first (newest) and
   * should note the ambiguity when the list is longer than one. The match is exact: declared
   * versions are free-form ({@code "Light"}, {@code "English 051319"}, {@code "Version 1.0.0"}) with
   * no reliable internal ordering, so only the release timestamp orders them.
   */
  public List<SnapshotInfo> resolveByDeclaredVersion(String acronym, String declaredVersion) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT * FROM snapshot
        WHERE acronym = ? AND declared_version = ?
        ORDER BY released_at DESC, ingested_at DESC, version_id DESC""")) {
      ps.setString(1, acronym);
      ps.setString(2, declaredVersion);
      try (ResultSet rs = ps.executeQuery()) {
        List<SnapshotInfo> out = new ArrayList<>();
        while (rs.next()) {
          out.add(readSnapshot(rs));
        }
        return out;
      }
    }
  }

  /**
   * Looks up a snapshot by its version id. Since a content hash can be shared by more than one
   * ontology, this returns any one matching row; callers that only need the frozen content (which is
   * identical across the sharers, by definition of the hash) — such as value-set expansion — do not
   * care which. Callers that need a specific ontology's row should use {@link #resolveVersion} instead.
   */
  public Optional<SnapshotInfo> getSnapshot(String versionId) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("SELECT * FROM snapshot WHERE version_id = ? LIMIT 1")) {
      ps.setString(1, versionId);
      return firstSnapshot(ps);
    }
  }

  /** Snapshot metadata for the monitor. Read the catalog once without opening any snapshot. */
  public record InventoryEntry(SnapshotInfo snapshot, @Nullable String backend, boolean current) {}

  public Map<String, List<InventoryEntry>> snapshotInventory() throws SQLException {
    Map<String, List<InventoryEntry>> rows = new LinkedHashMap<>();
    try (Statement st = connection().createStatement();
         ResultSet rs = st.executeQuery("""
             SELECT s.*, t.version_id IS NOT NULL AS is_current FROM snapshot s
             LEFT JOIN version_tag t ON t.acronym=s.acronym AND t.version_id=s.version_id AND t.tag='latest'
             ORDER BY s.acronym, is_current DESC, s.released_at DESC, s.ingested_at DESC, s.version_id DESC""")) {
      while (rs.next()) {
        SnapshotInfo snapshot = readSnapshot(rs);
        rows.computeIfAbsent(snapshot.acronym(), ignored -> new ArrayList<>())
            .add(new InventoryEntry(snapshot, rs.getString("backend"), rs.getBoolean("is_current")));
      }
    }
    return rows;
  }

  /** Retrieval attempts only. Legacy observations and re-extractions do not prove a retrieval. */
  public record Retrieval(String acronym, String status, String completedAt, @Nullable String errorType) {}

  // Instant emits UTC with variable precision. A trailing Z sorts after the decimal point,
  // which would put a whole-second completion ahead of a later fractional second.
  public List<Retrieval> retrievals() throws SQLException {
    List<Retrieval> events = new ArrayList<>();
    try (Statement st = connection().createStatement();
         ResultSet rs = st.executeQuery("""
             SELECT acronym, status, completed_at, error_type FROM ingest_event
             WHERE kind='ingest' AND completed_at IS NOT NULL ORDER BY rtrim(completed_at, 'Z') DESC, rowid DESC""")) {
      while (rs.next()) {
        events.add(new Retrieval(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
      }
    }
    return events;
  }

  public List<OntologyInfo> listOntologies() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT acronym, name, source_iri, default_format FROM ontology_source ORDER BY acronym")) {
      List<OntologyInfo> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new OntologyInfo(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
      }
      return out;
    }
  }

  /** Every canonical ontology identity (iri), ascending — one row per distinct ontology, spanning
   *  sources. The iri-keyed counterpart of {@link #listOntologies} (which lists source acronyms). */
  public List<String> listOntologyIdentities() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT iri FROM ontology ORDER BY iri")) {
      List<String> out = new ArrayList<>();
      while (rs.next()) {
        out.add(rs.getString(1));
      }
      return out;
    }
  }

  /**
   * Resolves the current snapshot for an ontology by its canonical {@code iri}, across every source
   * that holds it — the iri-keyed counterpart of {@link #resolveLatest} (which is scoped to one
   * acronym). When the ontology is held under several acronyms (ingested from more than one authority),
   * the newest {@code latest} snapshot among them wins (by release date, then ingest order, then
   * version id, deterministically). This is the resolution the iri re-key enables: identity is the
   * iri, so a lookup spans sources rather than a single source-acronym. Empty when no source of the
   * iri has a current snapshot.
   */
  public Optional<SnapshotInfo> resolveLatestByIri(String iri) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT s.* FROM version_tag t
        JOIN snapshot s ON s.version_id = t.version_id AND s.acronym = t.acronym
        JOIN ontology_source os ON os.acronym = t.acronym
        WHERE os.iri = ? AND t.tag = ?
        ORDER BY s.released_at DESC, s.ingested_at DESC, s.version_id DESC
        LIMIT 1""")) {
      ps.setString(1, iri);
      ps.setString(2, TAG_LATEST);
      return firstSnapshot(ps);
    }
  }

  public List<SnapshotInfo> listSnapshots(String acronym) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT * FROM snapshot WHERE acronym = ? ORDER BY released_at")) {
      ps.setString(1, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        List<SnapshotInfo> out = new ArrayList<>();
        while (rs.next()) {
          out.add(readSnapshot(rs));
        }
        return out;
      }
    }
  }

  /**
   * An ontology's releases, one a release, each at its newest extraction.
   *
   * A version id hashes what was extracted from a release's bytes, so re-extracting one — which is
   * how a fix to an extractor reaches data already written — mints a second version id for a
   * release that did not change. {@code file_hash} is the bytes as the source served them, so
   * identical bytes under a different version id is exactly a re-extraction and nothing else.
   *
   * Superseded snapshots stay in the catalog and stay resolvable: a template published before one
   * was superseded records its version id, and that pin has to keep meaning what it meant. They are
   * simply not offered, so an author cannot newly pin to an extraction a later one has corrected.
   */
  public List<SnapshotInfo> listCurrentSnapshots(String acronym) throws SQLException {
    // Newest ingest of each file hash, with the version id breaking a tie so the choice is
    // deterministic rather than whatever the scan happened to reach first.
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT * FROM snapshot s
        WHERE s.acronym = ?
          AND NOT EXISTS (
            SELECT 1 FROM snapshot o
            WHERE o.acronym = s.acronym AND o.file_hash = s.file_hash
              AND (o.ingested_at > s.ingested_at
                OR (o.ingested_at = s.ingested_at AND o.version_id > s.version_id)))
        -- Two releases can share a date: EXMO published 1.2 and 2025-04-29 both as 2025-03-12, and
        -- ordering on the date alone left the older of them above the newer in a list that says it
        -- is newest first. The submission id is the source's own upload order and breaks the tie;
        -- the version id keeps it deterministic where even that is absent.
        ORDER BY s.released_at, s.submission_id, s.version_id""")) {
      ps.setString(1, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        List<SnapshotInfo> out = new ArrayList<>();
        while (rs.next()) {
          out.add(readSnapshot(rs));
        }
        return out;
      }
    }
  }

  /**
   * Whether a snapshot has been superseded by a later extraction of the same bytes.
   *
   * Asked of a pinned version so a client can say that what it is pinned to has been corrected,
   * rather than leaving an author to compare ingest dates by hand.
   */
  public boolean isSuperseded(String versionId, String acronym) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT EXISTS (
          SELECT 1 FROM snapshot s JOIN snapshot o
            ON o.acronym = s.acronym AND o.file_hash = s.file_hash
          WHERE s.version_id = ? AND s.acronym = ?
            AND (o.ingested_at > s.ingested_at
              OR (o.ingested_at = s.ingested_at AND o.version_id > s.version_id)))""")) {
      ps.setString(1, versionId);
      ps.setString(2, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Ranking signals, authoritative prefixes, and materialized priors
   * ------------------------------------------------------------------------------------------ */

  /** One raw observation for an ontology, kept unmodified so weights can evolve offline. */
  public record OntologySignal(String acronym, String authority, String signalKind, String period,
      double value, String fetchedAt) {}

  /** One term-IRI prefix owned by an ontology acronym, used to distinguish native from imported terms. */
  public record OntologyBasePrefix(String acronym, String prefix, String source, String updatedAt) {}

  /** Materialized query-time prior in {@code [0.0, 1.0]} with an explainable component breakdown. */
  public record OntologyPrior(String acronym, double priorScore, boolean retired,
      String componentsJson, String formulaVersion, String computedAt) {}

  /** One collector execution record. Stores only the error class/code, never URLs or keys. */
  public record SignalFetchRun(String id, String authority, String collector, String status,
      int rowsWritten, String startedAt, String completedAt, @Nullable String errorType) {}

  /** Catalog summary per ontology source for offline signal collection and prior computation. */
  public record OntologyRankingMetadata(String acronym, @Nullable String iri, @Nullable String rawNamespace,
      String kind, @Nullable String backend, @Nullable Integer classCount, @Nullable String releasedAt) {}

  /** Immutable read-time view of materialized priors and owned IRI prefixes. */
  /** Size and native-term counts per ontology, used for size-dampened Ontologies-tab ranking. */
  public record OntologySizeStats(int classCount, int nativeCount) {
    public double nativeRatio() {
      if (classCount <= 0) {
        return 1.0;
      }
      return Math.max(0.0, Math.min(1.0, (double) nativeCount / classCount));
    }
  }

  public record RankingSnapshot(
      java.util.Map<String, OntologyPrior> priors,
      java.util.Map<String, java.util.Set<String>> basePrefixes,
      @Nullable String formulaVersion,
      @Nullable String computedAt,
      java.util.Map<String, OntologySizeStats> sizeStats,
      double averageClassCount) {

    public RankingSnapshot(
        java.util.Map<String, OntologyPrior> priors,
        java.util.Map<String, java.util.Set<String>> basePrefixes,
        @Nullable String formulaVersion,
        @Nullable String computedAt) {
      this(priors, basePrefixes, formulaVersion, computedAt, java.util.Map.of(), 0.0);
    }

    public static final RankingSnapshot EMPTY = new RankingSnapshot(
        java.util.Map.of(), java.util.Map.of(), null, null, java.util.Map.of(), 0.0);

    public Optional<OntologyPrior> priorOf(String acronym) {
      return Optional.ofNullable(priors.get(acronym));
    }

    public boolean isEmpty() {
      return priors.isEmpty() && basePrefixes.isEmpty();
    }
  }

  public void upsertSignals(List<OntologySignal> signals) throws SQLException {
    if (signals.isEmpty()) {
      return;
    }
    inTransaction(() -> {
      try (PreparedStatement ps = connection().prepareStatement("""
          INSERT INTO ontology_signal(acronym, authority, signal_kind, period, value, fetched_at)
          VALUES (?, ?, ?, ?, ?, ?)
          ON CONFLICT(acronym, authority, signal_kind, period) DO UPDATE SET
            value = excluded.value,
            fetched_at = excluded.fetched_at""")) {
        for (OntologySignal s : signals) {
          ps.setString(1, s.acronym());
          ps.setString(2, s.authority());
          ps.setString(3, s.signalKind());
          ps.setString(4, s.period());
          ps.setDouble(5, s.value());
          ps.setString(6, s.fetchedAt());
          ps.addBatch();
        }
        ps.executeBatch();
      }
    });
  }

  public List<OntologySignal> loadSignals(@Nullable String authority, @Nullable String signalKind)
      throws SQLException {
    if (!tableExists("ontology_signal")) {
      return List.of();
    }
    StringBuilder sql = new StringBuilder(
        "SELECT acronym, authority, signal_kind, period, value, fetched_at FROM ontology_signal WHERE 1=1");
    List<String> params = new ArrayList<>();
    if (authority != null) {
      sql.append(" AND authority = ?");
      params.add(authority);
    }
    if (signalKind != null) {
      sql.append(" AND signal_kind = ?");
      params.add(signalKind);
    }
    sql.append(" ORDER BY acronym, authority, signal_kind, period");
    try (PreparedStatement ps = connection().prepareStatement(sql.toString())) {
      for (int i = 0; i < params.size(); i++) {
        ps.setString(i + 1, params.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        List<OntologySignal> out = new ArrayList<>();
        while (rs.next()) {
          out.add(new OntologySignal(rs.getString(1), rs.getString(2), rs.getString(3),
              rs.getString(4), rs.getDouble(5), rs.getString(6)));
        }
        return out;
      }
    }
  }

  /** Current evidence from one publisher, excluding inferred snapshot prefixes. */
  public List<OntologyBasePrefix> loadBasePrefixes(String source) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT acronym, prefix, updated_at FROM ontology_base_prefix WHERE source = ?")) {
      ps.setString(1, source);
      try (ResultSet rs = ps.executeQuery()) {
        List<OntologyBasePrefix> rows = new ArrayList<>();
        while (rs.next()) {
          rows.add(new OntologyBasePrefix(rs.getString(1), rs.getString(2), source, rs.getString(3)));
        }
        return rows;
      }
    }
  }

  /**
   * Replaces every base-prefix row attributed to {@code source}, leaving rows from other sources
   * untouched.
   */
  public void replaceBasePrefixes(String source, List<OntologyBasePrefix> prefixes) throws SQLException {
    inTransaction(() -> {
      try (PreparedStatement del = connection().prepareStatement(
          "DELETE FROM ontology_base_prefix WHERE source = ?")) {
        del.setString(1, source);
        del.executeUpdate();
      }
      if (!prefixes.isEmpty()) {
        try (PreparedStatement ins = connection().prepareStatement("""
            INSERT INTO ontology_base_prefix(acronym, prefix, source, updated_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(acronym, prefix) DO UPDATE SET
              source = excluded.source,
              updated_at = excluded.updated_at""")) {
          for (OntologyBasePrefix p : prefixes) {
            ins.setString(1, p.acronym());
            ins.setString(2, p.prefix());
            ins.setString(3, source);
            ins.setString(4, p.updatedAt());
            ins.addBatch();
          }
          ins.executeBatch();
        }
      }
    });
  }

  public void upsertPriors(List<OntologyPrior> priors) throws SQLException {
    if (priors.isEmpty()) {
      return;
    }
    inTransaction(() -> {
      try (PreparedStatement ps = connection().prepareStatement("""
          INSERT INTO ontology_prior(acronym, prior_score, retired, components_json, formula_version, computed_at)
          VALUES (?, ?, ?, ?, ?, ?)
          ON CONFLICT(acronym) DO UPDATE SET
            prior_score = excluded.prior_score,
            retired = excluded.retired,
            components_json = excluded.components_json,
            formula_version = excluded.formula_version,
            computed_at = excluded.computed_at""")) {
        for (OntologyPrior p : priors) {
          ps.setString(1, p.acronym());
          ps.setDouble(2, p.priorScore());
          ps.setInt(3, p.retired() ? 1 : 0);
          ps.setString(4, p.componentsJson());
          ps.setString(5, p.formulaVersion());
          ps.setString(6, p.computedAt());
          ps.addBatch();
        }
        ps.executeBatch();
      }
    });
  }

  public void recordSignalFetchRun(SignalFetchRun run) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT INTO signal_fetch_run(id, authority, collector, status, rows_written, started_at, completed_at, error_type)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")) {
      ps.setString(1, run.id());
      ps.setString(2, run.authority());
      ps.setString(3, run.collector());
      ps.setString(4, run.status());
      ps.setInt(5, run.rowsWritten());
      ps.setString(6, run.startedAt());
      ps.setString(7, run.completedAt());
      ps.setString(8, run.errorType());
      ps.executeUpdate();
    }
  }

  public List<SignalFetchRun> listSignalFetchRuns(int limit) throws SQLException {
    if (!tableExists("signal_fetch_run")) {
      return List.of();
    }
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT id, authority, collector, status, rows_written, started_at, completed_at, error_type
        FROM signal_fetch_run
        ORDER BY completed_at DESC, id DESC
        LIMIT ?""")) {
      ps.setInt(1, Math.max(limit, 1));
      try (ResultSet rs = ps.executeQuery()) {
        List<SignalFetchRun> out = new ArrayList<>();
        while (rs.next()) {
          out.add(new SignalFetchRun(rs.getString(1), rs.getString(2), rs.getString(3),
              rs.getString(4), rs.getInt(5), rs.getString(6), rs.getString(7), rs.getString(8)));
        }
        return out;
      }
    }
  }

  /** Read-only safe load of materialized priors and base prefixes. Returns {@link RankingSnapshot#EMPTY} on legacy catalogs. */
  public RankingSnapshot loadRankingSnapshot() throws SQLException {
    boolean hasPriors = tableExists("ontology_prior");
    boolean hasPrefixes = tableExists("ontology_base_prefix");
    if (!hasPriors && !hasPrefixes) {
      return RankingSnapshot.EMPTY;
    }
    java.util.Map<String, OntologyPrior> priors = new java.util.LinkedHashMap<>();
    String formulaVersion = null;
    String latestComputedAt = null;
    if (hasPriors) {
      try (Statement s = connection().createStatement();
           ResultSet rs = s.executeQuery("""
               SELECT acronym, prior_score, retired, components_json, formula_version, computed_at
               FROM ontology_prior ORDER BY acronym""")) {
        while (rs.next()) {
          OntologyPrior p = new OntologyPrior(rs.getString(1), rs.getDouble(2), rs.getInt(3) != 0,
              rs.getString(4), rs.getString(5), rs.getString(6));
          priors.put(p.acronym(), p);
          if (latestComputedAt == null || p.computedAt().compareTo(latestComputedAt) > 0) {
            latestComputedAt = p.computedAt();
            formulaVersion = p.formulaVersion();
          }
        }
      }
    }
    java.util.Map<String, java.util.Set<String>> prefixes = new java.util.LinkedHashMap<>();
    if (hasPrefixes) {
      try (Statement s = connection().createStatement();
           ResultSet rs = s.executeQuery("SELECT acronym, prefix FROM ontology_base_prefix ORDER BY acronym, prefix")) {
        while (rs.next()) {
          prefixes.computeIfAbsent(rs.getString(1), k -> new java.util.LinkedHashSet<>()).add(rs.getString(2));
        }
      }
    }
    java.util.Map<String, java.util.Set<String>> frozenPrefixes = new java.util.LinkedHashMap<>();
    for (var entry : prefixes.entrySet()) {
      frozenPrefixes.put(entry.getKey(), java.util.Set.copyOf(entry.getValue()));
    }
    java.util.Map<String, OntologySizeStats> sizeStats = new java.util.LinkedHashMap<>();
    double avgClassCount = 0.0;
    if (tableExists("ontology_signal")) {
      java.util.Map<String, Integer> classCounts = new java.util.LinkedHashMap<>();
      java.util.Map<String, Integer> nativeCounts = new java.util.LinkedHashMap<>();
      try (Statement s = connection().createStatement();
           ResultSet rs = s.executeQuery("""
               SELECT acronym, signal_kind, value
               FROM ontology_signal
               WHERE authority = 'local' AND period = ''
                 AND signal_kind IN ('snapshot_class_count', 'snapshot_native_count')""")) {
        while (rs.next()) {
          String acr = rs.getString(1);
          String kind = rs.getString(2);
          int val = (int) Math.round(rs.getDouble(3));
          if ("snapshot_class_count".equals(kind)) {
            classCounts.put(acr, val);
          } else {
            nativeCounts.put(acr, val);
          }
        }
      }
      long sumPos = 0L;
      int cntPos = 0;
      for (var entry : classCounts.entrySet()) {
        int cc = Math.max(0, entry.getValue());
        int nc = Math.max(0, nativeCounts.getOrDefault(entry.getKey(), cc));
        sizeStats.put(entry.getKey(), new OntologySizeStats(cc, nc));
        if (cc > 0) {
          sumPos += cc;
          cntPos++;
        }
      }
      avgClassCount = cntPos > 0 ? (double) sumPos / cntPos : 0.0;
    }
    return new RankingSnapshot(java.util.Map.copyOf(priors), java.util.Map.copyOf(frozenPrefixes),
        formulaVersion, latestComputedAt, java.util.Map.copyOf(sizeStats), avgClassCount);
  }

  /** Latest {@code computed_at} timestamp in {@code ontology_prior}, or empty when none exist. */
  public Optional<String> latestPriorComputedAt() throws SQLException {
    if (!tableExists("ontology_prior")) {
      return Optional.empty();
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT MAX(computed_at) FROM ontology_prior")) {
      return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
    }
  }

  /** Per-source catalog metadata joined with {@code latest} snapshot backend, class count, and release date. */
  public List<OntologyRankingMetadata> listOntologyRankingMetadata() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT os.acronym, os.iri, os.raw_namespace, os.kind, s.backend, s.class_count, s.released_at
             FROM ontology_source os
             LEFT JOIN version_tag vt ON vt.acronym = os.acronym AND vt.tag = 'latest'
             LEFT JOIN snapshot s ON s.acronym = vt.acronym AND s.version_id = vt.version_id
             ORDER BY os.acronym""")) {
      List<OntologyRankingMetadata> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new OntologyRankingMetadata(rs.getString(1), rs.getString(2), rs.getString(3),
            rs.getString(4), rs.getString(5), getNullableInt(rs, "class_count"), rs.getString(7)));
      }
      return out;
    }
  }

  private boolean tableExists(String name) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, name);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Helpers
   * ------------------------------------------------------------------------------------------ */

  private Optional<SnapshotInfo> firstSnapshot(PreparedStatement ps) throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      return rs.next() ? Optional.of(readSnapshot(rs)) : Optional.empty();
    }
  }

  private SnapshotInfo readSnapshot(ResultSet rs) throws SQLException {
    // Every ingest records when it ran. A catalog created before the column was declared NOT NULL
    // could still hold a row without one, which is refused here rather than read as a snapshot.
    String ingestedAt = rs.getString("ingested_at");
    if (ingestedAt == null) {
      throw new SQLException("The snapshot " + rs.getString("acronym") + "@" + rs.getString("version_id")
          + " records no ingest time");
    }
    return new SnapshotInfo(
        rs.getString("version_id"),
        rs.getString("acronym"),
        rs.getString("declared_version"),
        rs.getString("released_at"),
        ingestedAt,
        rs.getString("format"),
        rs.getString("hierarchy_status"),
        getNullableInt(rs, "class_count"),
        getNullableInt(rs, "edge_count"),
        resolvePath(rs.getString("file_path")),
        rs.getString("file_hash"),
        rs.getString("license_tier"));
  }

  private static void setNullableInt(PreparedStatement ps, int index, @Nullable Integer value) throws SQLException {
    if (value == null) {
      ps.setNull(index, java.sql.Types.INTEGER);
    } else {
      ps.setInt(index, value);
    }
  }

  private static @Nullable Integer getNullableInt(ResultSet rs, String column) throws SQLException {
    int v = rs.getInt(column);
    return rs.wasNull() ? null : v;
  }

  /**
   * Closes the store. A store opened to serve refuses every later read with an
   * {@link IllegalStateException} rather than opening a connection nothing would close.
   */
  @Override
  public void close() throws SQLException {
    if (reads != null) {
      reads.close();
      return;
    }
    connection.close();
  }
}
