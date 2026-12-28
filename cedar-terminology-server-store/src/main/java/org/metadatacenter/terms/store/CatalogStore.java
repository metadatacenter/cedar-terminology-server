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
import java.util.Comparator;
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

  /** Metadata about a known ontology source, addressed by {@code (sourceSystem, acronym)}. */
  public record OntologyInfo(String sourceSystem, String acronym, @Nullable String name,
                             @Nullable String sourceIri, @Nullable String defaultFormat) {
    public OntologyInfo {
      sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    }

    public OntologyInfo(String acronym, @Nullable String name, @Nullable String sourceIri, @Nullable String defaultFormat) {
      this(SourceKey.DEFAULT_SYSTEM, acronym, name, sourceIri, defaultFormat);
    }

    public SourceKey key() {
      return SourceKey.of(sourceSystem, acronym);
    }
  }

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
      String licenseTier,
      String sourceSystem) {

    public SnapshotInfo {
      sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    }

    public SnapshotInfo(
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
      this(versionId, acronym, declaredVersion, releasedAt, ingestedAt, format, hierarchyStatus,
          classCount, edgeCount, filePath, fileHash, licenseTier, SourceKey.DEFAULT_SYSTEM);
    }

    public SourceKey sourceKey() {
      return SourceKey.of(sourceSystem, acronym);
    }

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
      @Nullable String errorType, String sourceSystem) {
    public IngestEvent {
      sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    }

    public IngestEvent(String id, String acronym, @Nullable String versionId, String kind, String status,
        @Nullable String backend, @Nullable Integer submissionId, @Nullable String declaredVersion, @Nullable String releasedAt, @Nullable String sourceDate,
        String startedAt, @Nullable String retrievedAt, String completedAt, @Nullable String rawFilePath, @Nullable String rawFileHash,
        @Nullable String errorType) {
      this(id, acronym, versionId, kind, status, backend, submissionId, declaredVersion, releasedAt, sourceDate,
          startedAt, retrievedAt, completedAt, rawFilePath, rawFileHash, errorType, SourceKey.DEFAULT_SYSTEM);
    }
  }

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
   * {@code ontology.kind} for a value-set collection, whose members are value sets rather than ontology classes.
   * It is ingested and versioned through the same content-hash mechanism as an ontology, so it lives in the same
   * tables with this discriminator. The discriminator keeps a value-set-collection version lookup from answering
   * for an ontology of the same acronym, and vice versa.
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

  record SnapshotBinding(String sourceSystem, String acronym, String versionId, @Nullable String storedFilePath) {
    SnapshotBinding(String acronym, String versionId, @Nullable String storedFilePath) {
      this(SourceKey.DEFAULT_SYSTEM, acronym, versionId, storedFilePath);
    }
  }

  boolean hasRequiredCatalogSchema() throws SQLException {
    return tableExists("snapshot") && tableExists("ontology_source") && tableExists("version_tag");
  }

  private volatile @Nullable Boolean sourceSystemScoped;

  /**
   * Whether this catalog has been migrated to composite {@code (source_system, acronym)} keys.
   * Cached once true (schema never downgrades), and also safe on read-only legacy catalogs where
   * every row belongs to {@link SourceKey#DEFAULT_SYSTEM}.
   */
  public boolean hasSourceSystemSchema() throws SQLException {
    Boolean cached = sourceSystemScoped;
    if (Boolean.TRUE.equals(cached)) {
      return true;
    }
    boolean present = tableHasColumn("ontology_source", "source_system");
    if (present || reads != null) {
      sourceSystemScoped = present;
    }
    return present;
  }

  boolean hasOntologySource(String acronym) throws SQLException {
    return hasOntologySource(SourceKey.DEFAULT_SYSTEM, acronym);
  }

  boolean hasOntologySource(String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return false;
      try (PreparedStatement ps = connection().prepareStatement(
          "SELECT 1 FROM ontology_source WHERE acronym = ?")) {
        ps.setString(1, acronym);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT 1 FROM ontology_source WHERE source_system = ? AND acronym = ?")) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  List<SnapshotBinding> allSnapshotBindings() throws SQLException {
    List<SnapshotBinding> out = new ArrayList<>();
    boolean scoped = hasSourceSystemSchema();
    String sql = scoped
        ? "SELECT source_system, acronym, version_id, file_path FROM snapshot ORDER BY source_system, acronym, version_id"
        : "SELECT 'bioportal', acronym, version_id, file_path FROM snapshot ORDER BY acronym, version_id";
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(sql)) {
      while (rs.next()) {
        out.add(new SnapshotBinding(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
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
      // source row but no identity row, and is addressable only by sourceSystem + acronym).
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS ontology (
            iri  TEXT PRIMARY KEY,
            name TEXT NOT NULL
          )""");
      // Per-source addressing label, keyed by (source_system, acronym). An acronym only has a
      // guaranteed meaning inside its addressing system (bioportal, agroportal, epa, fhir, ...).
      // iri links it to its canonical identity (null until derived).
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS ontology_source (
            source_system  TEXT NOT NULL DEFAULT 'bioportal',
            acronym        TEXT NOT NULL,
            iri            TEXT REFERENCES ontology(iri),
            name           TEXT NOT NULL,
            source_iri     TEXT,
            default_format TEXT,
            raw_namespace  TEXT,
            kind           TEXT NOT NULL DEFAULT 'ontology',
            PRIMARY KEY (source_system, acronym)
          )""");
      s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ontology_source_iri ON ontology_source(iri)");
      // The key is (version_id, source_system, acronym): version_id is a pure content hash, and
      // two sources (or two portals) can share a content hash while maintaining independent
      // release histories and tags.
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS snapshot (
            version_id       TEXT NOT NULL,
            source_system    TEXT NOT NULL DEFAULT 'bioportal',
            acronym          TEXT NOT NULL,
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
            PRIMARY KEY (version_id, source_system, acronym),
            FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym)
          )""");
      s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_snapshot_acronym ON snapshot(acronym, released_at)");
      s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_snapshot_version ON snapshot(version_id)");
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS version_tag (
            source_system TEXT NOT NULL DEFAULT 'bioportal',
            acronym       TEXT NOT NULL,
            tag           TEXT NOT NULL,
            version_id    TEXT NOT NULL,
            PRIMARY KEY (source_system, acronym, tag),
            FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym),
            FOREIGN KEY (version_id, source_system, acronym) REFERENCES snapshot(version_id, source_system, acronym)
          )""");
    }
    // Additive column migrations, idempotent, so initSchema stays safe on any existing catalog.
    ensureColumn("ontology_source", "iri", "TEXT");
    ensureColumn("ontology_source", "raw_namespace", "TEXT");
    ensureColumn("ontology_source", "kind", "TEXT NOT NULL DEFAULT 'ontology'");
    ensureColumn("snapshot", "backend", "TEXT DEFAULT 'bioportal'");
    ensureColumn("snapshot", "submission_id", "INTEGER");
    ensureColumn("snapshot", "source_date", "TEXT");
    migrateVersionTagSnapshotReference();
    migrateToSourceSystemScopedTables();
    if (hasSourceSystemSchema()) {
      try (Statement s = connection().createStatement()) {
        s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ontology_source_acronym ON ontology_source(acronym)");
        s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_snapshot_source ON snapshot(source_system, acronym, released_at)");
      }
    }
    initIngestHistory();
    initRankingSchema();
  }

  /**
   * Migrates a pre-source_system catalog (keyed by bare {@code acronym}) to composite
   * {@code (source_system, acronym)} primary and foreign keys. Every existing row receives
   * {@code source_system = 'bioportal'}. Runs once in a transaction with FK validation; a no-op
   * on catalogs that already carry {@code source_system}, so read-only mounts open cleanly.
   */
  private void migrateToSourceSystemScopedTables() throws SQLException {
    boolean needsCore = !tableHasColumn("ontology_source", "source_system")
        || !tableHasColumn("snapshot", "source_system")
        || !tableHasColumn("version_tag", "source_system");
    boolean needsIdentity = tableExists("snapshot_identity") && !tableHasColumn("snapshot_identity", "source_system");
    boolean needsEnrich = tableExists("snapshot_property_enrichment")
        && !tableHasColumn("snapshot_property_enrichment", "source_system");
    boolean needsRanking = (tableExists("ontology_signal") && !tableHasColumn("ontology_signal", "source_system"))
        || (tableExists("ontology_base_prefix") && !tableHasColumn("ontology_base_prefix", "source_system"))
        || (tableExists("ontology_prior") && !tableHasColumn("ontology_prior", "source_system"));
    if (!needsCore && !needsIdentity && !needsEnrich && !needsRanking) {
      sourceSystemScoped = true;
      return;
    }
    if (!connection().getAutoCommit()) {
      throw new SQLException("Catalog schema migration must run outside an existing transaction");
    }
    boolean foreignKeys = foreignKeysEnabled();
    setForeignKeys(false);
    try {
      inTransaction(() -> {
        try (Statement st = connection().createStatement()) {
          st.executeUpdate("UPDATE snapshot SET file_path=file_path WHERE 0");
          if (!tableHasColumn("ontology_source", "source_system")) {
            st.executeUpdate("""
                CREATE TABLE ontology_source_scoped (
                  source_system  TEXT NOT NULL DEFAULT 'bioportal',
                  acronym        TEXT NOT NULL,
                  iri            TEXT REFERENCES ontology(iri),
                  name           TEXT NOT NULL,
                  source_iri     TEXT,
                  default_format TEXT,
                  raw_namespace  TEXT,
                  kind           TEXT NOT NULL DEFAULT 'ontology',
                  PRIMARY KEY (source_system, acronym)
                )""");
            st.executeUpdate("""
                INSERT INTO ontology_source_scoped (source_system, acronym, iri, name, source_iri, default_format, raw_namespace, kind)
                SELECT 'bioportal', acronym, iri, name, source_iri, default_format, raw_namespace, kind FROM ontology_source""");
            st.executeUpdate("DROP TABLE ontology_source");
            st.executeUpdate("ALTER TABLE ontology_source_scoped RENAME TO ontology_source");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ontology_source_iri ON ontology_source(iri)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ontology_source_acronym ON ontology_source(acronym)");
          }
          if (!tableHasColumn("snapshot", "source_system")) {
            st.executeUpdate("""
                CREATE TABLE snapshot_scoped (
                  version_id       TEXT NOT NULL,
                  source_system    TEXT NOT NULL DEFAULT 'bioportal',
                  acronym          TEXT NOT NULL,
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
                  PRIMARY KEY (version_id, source_system, acronym),
                  FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym)
                )""");
            st.executeUpdate("""
                INSERT INTO snapshot_scoped (version_id, source_system, acronym, declared_version, released_at,
                  ingested_at, format, hierarchy_status, class_count, edge_count, file_path, file_hash,
                  license_tier, backend, submission_id, source_date)
                SELECT version_id, 'bioportal', acronym, declared_version, released_at, ingested_at, format,
                  hierarchy_status, class_count, edge_count, file_path, file_hash, license_tier, backend,
                  submission_id, source_date FROM snapshot""");
            st.executeUpdate("DROP TABLE snapshot");
            st.executeUpdate("ALTER TABLE snapshot_scoped RENAME TO snapshot");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_snapshot_source ON snapshot(source_system, acronym, released_at)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_snapshot_acronym ON snapshot(acronym, released_at)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_snapshot_version ON snapshot(version_id)");
          }
          if (!tableHasColumn("version_tag", "source_system")) {
            List<String> tagSchemaObjects = new ArrayList<>();
            try (ResultSet rows = st.executeQuery("""
                SELECT sql FROM sqlite_master WHERE tbl_name='version_tag'
                  AND type IN ('index', 'trigger') AND sql IS NOT NULL ORDER BY type, name""")) {
              while (rows.next()) tagSchemaObjects.add(rows.getString(1));
            }
            st.executeUpdate("""
                CREATE TABLE version_tag_sys (
                  source_system TEXT NOT NULL DEFAULT 'bioportal',
                  acronym       TEXT NOT NULL,
                  tag           TEXT NOT NULL,
                  version_id    TEXT NOT NULL,
                  PRIMARY KEY (source_system, acronym, tag),
                  FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym),
                  FOREIGN KEY (version_id, source_system, acronym) REFERENCES snapshot(version_id, source_system, acronym)
                )""");
            st.executeUpdate("""
                INSERT INTO version_tag_sys (rowid, source_system, acronym, tag, version_id)
                SELECT rowid, 'bioportal', acronym, tag, version_id FROM version_tag""");
            st.executeUpdate("DROP TABLE version_tag");
            st.executeUpdate("ALTER TABLE version_tag_sys RENAME TO version_tag");
            for (String objSql : tagSchemaObjects) st.executeUpdate(objSql);
          }
          if (tableExists("snapshot_identity") && !tableHasColumn("snapshot_identity", "source_system")) {
            st.executeUpdate("""
                CREATE TABLE snapshot_identity_sys (
                  source_system TEXT NOT NULL DEFAULT 'bioportal',
                  acronym TEXT NOT NULL,
                  version_id TEXT NOT NULL,
                  name TEXT NOT NULL,
                  iri TEXT,
                  raw_namespace TEXT,
                  PRIMARY KEY (source_system, acronym, version_id),
                  FOREIGN KEY (version_id, source_system, acronym) REFERENCES snapshot(version_id, source_system, acronym)
                )""");
            st.executeUpdate("""
                INSERT INTO snapshot_identity_sys (source_system, acronym, version_id, name, iri, raw_namespace)
                SELECT 'bioportal', acronym, version_id, name, iri, raw_namespace FROM snapshot_identity""");
            st.executeUpdate("DROP TABLE snapshot_identity");
            st.executeUpdate("ALTER TABLE snapshot_identity_sys RENAME TO snapshot_identity");
          }
          if (tableExists("snapshot_property_enrichment")
              && !tableHasColumn("snapshot_property_enrichment", "source_system")) {
            st.executeUpdate("""
                CREATE TABLE snapshot_property_enrichment_sys (
                  source_system TEXT NOT NULL DEFAULT 'bioportal',
                  acronym TEXT NOT NULL,
                  old_version TEXT NOT NULL,
                  new_version TEXT NOT NULL,
                  PRIMARY KEY (source_system, acronym, old_version)
                )""");
            st.executeUpdate("""
                INSERT INTO snapshot_property_enrichment_sys (source_system, acronym, old_version, new_version)
                SELECT 'bioportal', acronym, old_version, new_version FROM snapshot_property_enrichment""");
            st.executeUpdate("DROP TABLE snapshot_property_enrichment");
            st.executeUpdate("ALTER TABLE snapshot_property_enrichment_sys RENAME TO snapshot_property_enrichment");
          }
          if (tableExists("ontology_signal") && !tableHasColumn("ontology_signal", "source_system")) {
            st.executeUpdate("""
                CREATE TABLE ontology_signal_sys (
                  source_system TEXT NOT NULL DEFAULT 'bioportal',
                  acronym       TEXT NOT NULL,
                  authority     TEXT NOT NULL,
                  signal_kind   TEXT NOT NULL,
                  period        TEXT NOT NULL,
                  value         REAL NOT NULL,
                  fetched_at    TEXT NOT NULL,
                  PRIMARY KEY (source_system, acronym, authority, signal_kind, period),
                  FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym)
                )""");
            st.executeUpdate("""
                INSERT INTO ontology_signal_sys (source_system, acronym, authority, signal_kind, period, value, fetched_at)
                SELECT 'bioportal', acronym, authority, signal_kind, period, value, fetched_at FROM ontology_signal""");
            st.executeUpdate("DROP TABLE ontology_signal");
            st.executeUpdate("ALTER TABLE ontology_signal_sys RENAME TO ontology_signal");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ontology_signal_kind ON ontology_signal(authority, signal_kind, period)");
          }
          if (tableExists("ontology_base_prefix") && !tableHasColumn("ontology_base_prefix", "source_system")) {
            st.executeUpdate("""
                CREATE TABLE ontology_base_prefix_sys (
                  source_system TEXT NOT NULL DEFAULT 'bioportal',
                  acronym       TEXT NOT NULL,
                  prefix        TEXT NOT NULL,
                  source        TEXT NOT NULL,
                  updated_at    TEXT NOT NULL,
                  PRIMARY KEY (source_system, acronym, prefix),
                  FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym)
                )""");
            st.executeUpdate("""
                INSERT INTO ontology_base_prefix_sys (source_system, acronym, prefix, source, updated_at)
                SELECT 'bioportal', acronym, prefix, source, updated_at FROM ontology_base_prefix""");
            st.executeUpdate("DROP TABLE ontology_base_prefix");
            st.executeUpdate("ALTER TABLE ontology_base_prefix_sys RENAME TO ontology_base_prefix");
          }
          if (tableExists("ontology_prior") && !tableHasColumn("ontology_prior", "source_system")) {
            st.executeUpdate("""
                CREATE TABLE ontology_prior_sys (
                  source_system   TEXT NOT NULL DEFAULT 'bioportal',
                  acronym         TEXT NOT NULL,
                  prior_score     REAL NOT NULL,
                  retired         INTEGER NOT NULL DEFAULT 0,
                  components_json TEXT NOT NULL,
                  formula_version TEXT NOT NULL,
                  computed_at     TEXT NOT NULL,
                  PRIMARY KEY (source_system, acronym),
                  FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym)
                )""");
            st.executeUpdate("""
                INSERT INTO ontology_prior_sys (source_system, acronym, prior_score, retired, components_json, formula_version, computed_at)
                SELECT 'bioportal', acronym, prior_score, retired, components_json, formula_version, computed_at FROM ontology_prior""");
            st.executeUpdate("DROP TABLE ontology_prior");
            st.executeUpdate("ALTER TABLE ontology_prior_sys RENAME TO ontology_prior");
          }
          try (ResultSet violations = st.executeQuery("PRAGMA foreign_key_check")) {
            if (violations.next()) {
              throw new SQLException("Foreign key violation after source_system migration in table "
                  + violations.getString("table") + " rowid " + violations.getLong("rowid"));
            }
          }
        }
      });
      sourceSystemScoped = true;
    } finally {
      setForeignKeys(foreignKeys);
    }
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
            source_system TEXT NOT NULL DEFAULT 'bioportal',
            acronym       TEXT NOT NULL,
            authority     TEXT NOT NULL,
            signal_kind   TEXT NOT NULL,
            period        TEXT NOT NULL,
            value         REAL NOT NULL,
            fetched_at    TEXT NOT NULL,
            PRIMARY KEY (source_system, acronym, authority, signal_kind, period),
            FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym)
          )""");
      s.executeUpdate("""
          CREATE INDEX IF NOT EXISTS idx_ontology_signal_kind
            ON ontology_signal(authority, signal_kind, period)""");
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS ontology_base_prefix (
            source_system TEXT NOT NULL DEFAULT 'bioportal',
            acronym       TEXT NOT NULL,
            prefix        TEXT NOT NULL,
            source        TEXT NOT NULL,
            updated_at    TEXT NOT NULL,
            PRIMARY KEY (source_system, acronym, prefix),
            FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym)
          )""");
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS ontology_prior (
            source_system   TEXT NOT NULL DEFAULT 'bioportal',
            acronym         TEXT NOT NULL,
            prior_score     REAL NOT NULL,
            retired         INTEGER NOT NULL DEFAULT 0,
            components_json TEXT NOT NULL,
            formula_version TEXT NOT NULL,
            computed_at     TEXT NOT NULL,
            PRIMARY KEY (source_system, acronym),
            FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym)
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
    boolean foreignKeys = foreignKeysEnabled();
    // SQLite requires this outside the transaction when rebuilding a table. In particular, the
    // malformed old reference can otherwise reject even the zero-row writer-reservation UPDATE.
    setForeignKeys(false);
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
          boolean snapshotScoped = tableHasColumn("snapshot", "source_system");
          if (snapshotScoped) {
            statement.executeUpdate("""
                CREATE TABLE version_tag_scoped (
                  source_system TEXT NOT NULL DEFAULT 'bioportal',
                  acronym TEXT NOT NULL,
                  tag TEXT NOT NULL,
                  version_id TEXT NOT NULL,
                  PRIMARY KEY (source_system, acronym, tag),
                  FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym),
                  FOREIGN KEY (version_id, source_system, acronym) REFERENCES snapshot(version_id, source_system, acronym)
                )""");
            statement.executeUpdate("""
                INSERT INTO version_tag_scoped (rowid, source_system, acronym, tag, version_id)
                SELECT rowid, 'bioportal', acronym, tag, version_id FROM version_tag""");
          } else {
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
          }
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
      setForeignKeys(foreignKeys);
    }
  }

  private void initIngestHistory() throws SQLException {
    // A migrated catalog needs no write, and a serving store may hold it read-only, as a container
    // does when the store is bind-mounted read-only. Take the writer lock only when there is work.
    if (tableHasColumn("ingest_event", "id")) {
      ensureColumn("ingest_event", "source_system", "TEXT NOT NULL DEFAULT 'bioportal'");
      return;
    }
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
              source_system TEXT NOT NULL DEFAULT 'bioportal',
              acronym TEXT NOT NULL, version_id TEXT,
              kind TEXT NOT NULL CHECK(kind IN ('ingest', 'reextract', 'legacy')),
              status TEXT NOT NULL CHECK(status IN ('succeeded', 'failed', 'unknown')),
              backend TEXT, submission_id INTEGER, declared_version TEXT, released_at TEXT,
              source_date TEXT, started_at TEXT, retrieved_at TEXT, completed_at TEXT,
              raw_file_path TEXT, raw_file_hash TEXT, error_type TEXT,
              CHECK(status != 'succeeded' OR version_id IS NOT NULL)
            )""");
        s.executeUpdate("CREATE INDEX idx_ingest_event_source ON ingest_event(source_system, acronym, completed_at)");
        s.executeUpdate("CREATE INDEX idx_ingest_event_version ON ingest_event(source_system, acronym, version_id)");
        s.executeUpdate("""
            INSERT INTO ingest_event (id, source_system, acronym, version_id, kind, status, backend, submission_id,
              declared_version, released_at, source_date, completed_at, raw_file_hash)
            SELECT 'legacy:' || source_system || ':' || acronym || ':' || version_id, source_system, acronym, version_id,
              'legacy', 'unknown', backend, submission_id, declared_version, released_at, source_date, ingested_at, file_hash
            FROM snapshot""");
      }
    });
  }

  /** Appends an event. There is deliberately no update/delete API for ingest history. */
  public void recordIngestEvent(IngestEvent e) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT INTO ingest_event (id, source_system, acronym, version_id, kind, status, backend, submission_id,
          declared_version, released_at, source_date, started_at, retrieved_at, completed_at,
          raw_file_path, raw_file_hash, error_type) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
      ps.setString(1, e.id()); ps.setString(2, e.sourceSystem()); ps.setString(3, e.acronym()); ps.setString(4, e.versionId());
      ps.setString(5, e.kind()); ps.setString(6, e.status()); ps.setString(7, e.backend());
      setNullableInt(ps, 8, e.submissionId()); ps.setString(9, e.declaredVersion());
      ps.setString(10, e.releasedAt()); ps.setString(11, e.sourceDate());
      ps.setString(12, e.startedAt()); ps.setString(13, e.retrievedAt());
      ps.setString(14, e.completedAt()); ps.setString(15, e.rawFilePath());
      ps.setString(16, e.rawFileHash()); ps.setString(17, e.errorType());
      ps.executeUpdate();
    }
  }

  /** Chronological audit history for a BioPortal source, with raw paths resolved against this catalog. */
  public List<IngestEvent> ingestHistory(String acronym) throws SQLException {
    return ingestHistory(SourceKey.DEFAULT_SYSTEM, acronym);
  }

  /** Chronological audit history for {@code (sourceSystem, acronym)}, with raw paths resolved. */
  public List<IngestEvent> ingestHistory(String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    List<IngestEvent> events = new ArrayList<>();
    boolean scoped = tableHasColumn("ingest_event", "source_system");
    if (!scoped && !SourceKey.DEFAULT_SYSTEM.equals(sys)) {
      return events;
    }
    String sql = scoped
        ? "SELECT * FROM ingest_event WHERE source_system = ? AND acronym = ? ORDER BY rtrim(completed_at, 'Z'), rowid"
        : "SELECT * FROM ingest_event WHERE acronym = ? ORDER BY rtrim(completed_at, 'Z'), rowid";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      if (scoped) {
        ps.setString(1, sys);
        ps.setString(2, acronym);
      } else {
        ps.setString(1, acronym);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String raw = rs.getString("raw_file_path");
          if (raw != null && baseDir != null) raw = baseDir.resolve(raw).toString();
          events.add(new IngestEvent(rs.getString("id"), acronym, rs.getString("version_id"),
              rs.getString("kind"), rs.getString("status"), rs.getString("backend"),
              getNullableInt(rs, "submission_id"), rs.getString("declared_version"),
              rs.getString("released_at"), rs.getString("source_date"), rs.getString("started_at"),
              rs.getString("retrieved_at"), rs.getString("completed_at"), raw,
              rs.getString("raw_file_hash"), rs.getString("error_type"),
              scoped ? rs.getString("source_system") : SourceKey.DEFAULT_SYSTEM));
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
      String existing = ontologyName(o.sourceSystem(), o.acronym());
      if (existing != null && !existing.isBlank() && !existing.equals(o.acronym())) {
        name = existing;
      }
    }
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT INTO ontology_source (source_system, acronym, name, source_iri, default_format)
        VALUES (?, ?, ?, ?, ?)
        ON CONFLICT(source_system, acronym) DO UPDATE SET
          name = excluded.name, source_iri = excluded.source_iri, default_format = excluded.default_format""")) {
      ps.setString(1, o.sourceSystem());
      ps.setString(2, o.acronym());
      ps.setString(3, name);
      ps.setString(4, o.sourceIri());
      ps.setString(5, o.defaultFormat());
      ps.executeUpdate();
    }
  }

  /** The display name currently stored for a BioPortal {@code acronym}, or null if not registered. */
  public @Nullable String ontologyName(String acronym) throws SQLException {
    return ontologyName(SourceKey.DEFAULT_SYSTEM, acronym);
  }

  /** The display name currently stored for {@code (sourceSystem, acronym)}, or null if not registered. */
  public @Nullable String ontologyName(String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return null;
      try (PreparedStatement ps =
               connection().prepareStatement("SELECT name FROM ontology_source WHERE acronym = ?")) {
        ps.setString(1, acronym);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getString(1) : null;
        }
      }
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT name FROM ontology_source WHERE source_system = ? AND acronym = ?")) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  /** Records a content-format cutover (v1 -> v2) without removing the original release a pin may still name. */
  public void recordContentCutover(String sourceSystem, String acronym, String oldVersion, String newVersion,
                                   String cutoverAt) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    try (Statement s = connection().createStatement()) {
      s.execute("""
          CREATE TABLE IF NOT EXISTS snapshot_content_cutover(
            source_system TEXT NOT NULL DEFAULT 'bioportal',
            acronym TEXT NOT NULL,
            old_version TEXT NOT NULL,
            new_version TEXT NOT NULL,
            cutover_at TEXT NOT NULL,
            PRIMARY KEY(source_system, acronym, old_version)
          )""");
    }
    try (PreparedStatement p = connection().prepareStatement("""
        INSERT INTO snapshot_content_cutover(source_system, acronym, old_version, new_version, cutover_at)
        VALUES(?, ?, ?, ?, ?)
        ON CONFLICT(source_system, acronym, old_version) DO UPDATE SET new_version=excluded.new_version""")) {
      p.setString(1, sys);
      p.setString(2, acronym);
      p.setString(3, oldVersion);
      p.setString(4, newVersion);
      p.setString(5, cutoverAt);
      p.executeUpdate();
    }
  }

  /** Bind the artifact rewriter to the exact files and policy checked by the cutover transaction. */
  public void recordCutoverVerification(SourceKey key, String oldId, String newId, String policy,
                                        String oldDigest, String newDigest, @Nullable String sourceIri)
      throws SQLException {
    try (Statement st = connection().createStatement()) {
      st.execute("""
          CREATE TABLE IF NOT EXISTS snapshot_cutover_verification(
            source_system TEXT NOT NULL, acronym TEXT NOT NULL, old_version TEXT NOT NULL,
            new_version TEXT NOT NULL, policy TEXT NOT NULL, original_sha256 TEXT NOT NULL,
            destination_sha256 TEXT NOT NULL, source_iri TEXT,
            PRIMARY KEY(source_system, acronym, old_version))""");
      // A later extraction of the same raw input can change the classification even when
      // neither file in the original pair has changed. Require a fresh cutover assessment.
      st.execute("""
          CREATE TRIGGER IF NOT EXISTS invalidate_cutover_on_reingest AFTER INSERT ON snapshot
          WHEN NOT EXISTS (SELECT 1 FROM snapshot_content_cutover
                            WHERE source_system=NEW.source_system AND acronym=NEW.acronym
                              AND new_version=NEW.version_id)
          BEGIN
            DELETE FROM snapshot_cutover_verification
             WHERE source_system=NEW.source_system AND acronym=NEW.acronym
               AND old_version IN (SELECT version_id FROM snapshot
                                    WHERE source_system=NEW.source_system AND acronym=NEW.acronym
                                      AND file_hash=NEW.file_hash);
          END""");
    }
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT INTO snapshot_cutover_verification VALUES(?,?,?,?,?,?,?,?)
        ON CONFLICT(source_system, acronym, old_version) DO UPDATE SET
          new_version=excluded.new_version, policy=excluded.policy, original_sha256=excluded.original_sha256,
          destination_sha256=excluded.destination_sha256, source_iri=excluded.source_iri
        WHERE new_version<>excluded.new_version OR policy<>excluded.policy
           OR original_sha256<>excluded.original_sha256 OR destination_sha256<>excluded.destination_sha256
           OR source_iri IS NOT excluded.source_iri""")) {
      ps.setString(1, key.sourceSystem());
      ps.setString(2, key.acronym());
      ps.setString(3, oldId);
      ps.setString(4, newId);
      ps.setString(5, policy);
      ps.setString(6, oldDigest);
      ps.setString(7, newDigest);
      ps.setString(8, sourceIri);
      ps.executeUpdate();
    }
  }

  /** The v2 version registered by cutover for {@code oldVersion}, or empty if none. */
  public Optional<String> contentCutoverTarget(@Nullable String sourceSystem, String acronym, String oldVersion)
      throws SQLException {
    if (!tableExists("snapshot_content_cutover")) {
      return Optional.empty();
    }
    String sys = SourceKey.normalizeSystem(sourceSystem);
    try (PreparedStatement p = connection().prepareStatement(
        "SELECT new_version FROM snapshot_content_cutover WHERE source_system=? AND acronym=? AND old_version=?")) {
      p.setString(1, sys);
      p.setString(2, acronym);
      p.setString(3, oldVersion);
      try (ResultSet rs = p.executeQuery()) {
        return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
      }
    }
  }

  /** Every recorded {@code oldVersion -> newVersion} cutover mapping for {@code (sourceSystem, acronym)}. */
  public Map<String, String> contentCutoverMap(@Nullable String sourceSystem, String acronym) throws SQLException {
    Map<String, String> out = new java.util.HashMap<>();
    if (!tableExists("snapshot_content_cutover")) {
      return out;
    }
    String sys = SourceKey.normalizeSystem(sourceSystem);
    try (PreparedStatement p = connection().prepareStatement(
        "SELECT old_version, new_version FROM snapshot_content_cutover WHERE source_system=? AND acronym=?")) {
      p.setString(1, sys);
      p.setString(2, acronym);
      try (ResultSet rs = p.executeQuery()) {
        while (rs.next()) {
          out.put(rs.getString(1), rs.getString(2));
        }
      }
    }
    return out;
  }

  /** Records an enrichment without removing the old version a template may still pin. */
  public void recordPropertyEnrichment(String acronym, String oldVersion, String newVersion) throws SQLException {
    recordPropertyEnrichment(SourceKey.DEFAULT_SYSTEM, acronym, oldVersion, newVersion);
  }

  /** Records an enrichment for {@code (sourceSystem, acronym)} without removing the old version. */
  public void recordPropertyEnrichment(String sourceSystem, String acronym, String oldVersion, String newVersion)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    try (Statement s = connection().createStatement()) {
      s.execute("""
          CREATE TABLE IF NOT EXISTS snapshot_property_enrichment(
            source_system TEXT NOT NULL DEFAULT 'bioportal',
            acronym TEXT NOT NULL,
            old_version TEXT NOT NULL,
            new_version TEXT NOT NULL,
            PRIMARY KEY(source_system, acronym, old_version)
          )""");
    }
    try (PreparedStatement p = connection().prepareStatement("""
        INSERT INTO snapshot_property_enrichment(source_system, acronym, old_version, new_version)
        VALUES(?, ?, ?, ?)
        ON CONFLICT(source_system, acronym, old_version) DO UPDATE SET new_version=excluded.new_version""")) {
      p.setString(1, sys);
      p.setString(2, acronym);
      p.setString(3, oldVersion);
      p.setString(4, newVersion);
      p.executeUpdate();
    }
  }

  public Optional<String> propertyEnrichment(String acronym, String oldVersion) throws SQLException {
    return propertyEnrichment(SourceKey.DEFAULT_SYSTEM, acronym, oldVersion);
  }

  public Optional<String> propertyEnrichment(String sourceSystem, String acronym, String oldVersion)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!tableExists("snapshot_property_enrichment")) {
      return Optional.empty();
    }
    if (!tableHasColumn("snapshot_property_enrichment", "source_system")) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return Optional.empty();
      try (PreparedStatement p = connection().prepareStatement(
          "SELECT new_version FROM snapshot_property_enrichment WHERE acronym=? AND old_version=?")) {
        p.setString(1, acronym);
        p.setString(2, oldVersion);
        try (ResultSet r = p.executeQuery()) {
          return r.next() ? Optional.of(r.getString(1)) : Optional.empty();
        }
      }
    }
    try (PreparedStatement p = connection().prepareStatement(
        "SELECT new_version FROM snapshot_property_enrichment WHERE source_system=? AND acronym=? AND old_version=?")) {
      p.setString(1, sys);
      p.setString(2, acronym);
      p.setString(3, oldVersion);
      try (ResultSet r = p.executeQuery()) {
        return r.next() ? Optional.of(r.getString(1)) : Optional.empty();
      }
    }
  }

  /**
   * Records an ingested snapshot. Idempotent on {@code (version_id, source_system, acronym)}: re-ingesting
   * the same content for the same source preserves the existing row. A different ontology or authority that
   * happens to share the content hash gets its own row rather than overwriting this one.
   */
  public void addSnapshot(SnapshotInfo s) throws SQLException {
    addSnapshot(s, new SnapshotProvenance(s.sourceSystem(), null, null));
  }

  /** Registers first-observation provenance atomically; false means the snapshot already existed. */
  public boolean addSnapshot(SnapshotInfo s, SnapshotProvenance provenance) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT INTO snapshot (version_id, source_system, acronym, declared_version, released_at, ingested_at, format,
                              hierarchy_status, class_count, edge_count, file_path, file_hash, license_tier,
                              backend, submission_id, source_date)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(version_id, source_system, acronym) DO NOTHING""")) {
      ps.setString(1, s.versionId());
      ps.setString(2, s.sourceSystem());
      ps.setString(3, s.acronym());
      ps.setString(4, s.declaredVersion());
      ps.setString(5, s.releasedAt());
      ps.setString(6, s.ingestedAt());
      ps.setString(7, s.format());
      ps.setString(8, s.hierarchyStatus());
      setNullableInt(ps, 9, s.classCount());
      setNullableInt(ps, 10, s.edgeCount());
      ps.setString(11, s.filePath());
      ps.setString(12, s.fileHash());
      ps.setString(13, s.licenseTier());
      ps.setString(14, provenance.backend());
      setNullableInt(ps, 15, provenance.submissionId());
      ps.setString(16, provenance.sourceDate());
      return ps.executeUpdate() == 1;
    }
  }

  /**
   * Register a first release's declaration in an isolated capture, inside the snapshot transaction.
   * Capture claims are provisional until the operator freezes the reviewed selection. A second or
   * third claim withdraws every unfrozen candidate, even if the model hashes happen to agree.
   * Neither a legacy source without a claim nor a recorded historical identity may be withdrawn.
   */
  public void captureSourceClaim(SourceKey key, String version, String iri) throws SQLException {
    if (connection().getAutoCommit()) throw new SQLException("Capture requires a snapshot transaction");
    String sys = key.sourceSystem();
    if (resolveLatest(sys, key.acronym()).isPresent() || ontologyIri(sys, key.acronym()).isPresent()) {
      throw new SQLException("Cannot replace an established source with a provisional claim: " + key);
    }
    try (var st = connection().createStatement()) {
      st.executeUpdate("""
          CREATE TABLE IF NOT EXISTS source_identity_claim (
            source_system TEXT NOT NULL, acronym TEXT NOT NULL, version_id TEXT NOT NULL, iri TEXT NOT NULL,
            PRIMARY KEY (source_system, acronym, version_id),
            FOREIGN KEY (version_id,source_system,acronym) REFERENCES snapshot(version_id,source_system,acronym)
              ON DELETE CASCADE
          )""");
    }
    try (var ps = connection().prepareStatement("""
        INSERT INTO source_identity_claim(source_system,acronym,version_id,iri) VALUES(?,?,?,?)""")) {
      ps.setString(1, sys);
      ps.setString(2, key.acronym());
      ps.setString(3, version);
      ps.setString(4, iri);
      ps.executeUpdate();
    }
    var peers = new ArrayList<String>();
    try (var ps = connection().prepareStatement("""
        SELECT DISTINCT acronym FROM source_identity_claim
        WHERE source_system=? AND rtrim(iri,'/#')=rtrim(?,'/#')""")) {
      ps.setString(1, sys);
      ps.setString(2, iri);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) peers.add(rs.getString(1));
      }
    }
    if (peers.size() == 1 && !identityHasPeer(key, iri)) {
      setOntologyIri(sys, key.acronym(), iri, null);
      return;
    }
    // clearOntologyIri deliberately freezes the old value. Here there was never an approved
    // binding. Withdraw only a matching, single-release claim from this capture.
    for (String acronym : peers) {
      var rows = listSnapshots(sys, acronym);
      if (rows.size() != 1 || snapshotIdentityRecorded(sys, acronym, rows.get(0).versionId())) continue;
      try (var ps = connection().prepareStatement("""
          UPDATE ontology_source SET iri=NULL, raw_namespace=NULL
          WHERE source_system=? AND acronym=? AND rtrim(iri,'/#')=rtrim(?,'/#')
            AND iri=(SELECT iri FROM source_identity_claim WHERE source_system=? AND acronym=? AND version_id=?)""")) {
        ps.setString(1, sys);
        ps.setString(2, acronym);
        ps.setString(3, iri);
        ps.setString(4, sys);
        ps.setString(5, acronym);
        ps.setString(6, rows.get(0).versionId());
        ps.executeUpdate();
      }
    }
    pruneOrphanIdentities();
  }

  /** Look at peers in this authority, including frozen releases even if their source was renamed. */
  public boolean identityHasPeer(SourceKey key, String iri) throws SQLException {
    List<String> tables = new ArrayList<>(List.of("ontology_source"));
    if (hasSnapshotIdentities()) tables.add("snapshot_identity");
    for (String table : tables) {
      boolean scoped = tableHasColumn(table, "source_system");
      if (!scoped && !key.isBioPortal()) continue;
      String sql = "SELECT 1 FROM " + table + " WHERE acronym<>? AND rtrim(iri,'/#')=rtrim(?,'/#')"
          + (scoped ? " AND source_system=?" : "") + " LIMIT 1";
      try (var ps = connection().prepareStatement(sql)) {
        ps.setString(1, key.acronym());
        ps.setString(2, iri);
        if (scoped) ps.setString(3, key.sourceSystem());
        try (var rs = ps.executeQuery()) {
          if (rs.next()) return true;
        }
      }
    }
    return false;
  }

  /**
   * Records an ontology's canonical {@code iri} (its cross-source identity) and the raw term-ID
   * {@code rawNamespace} it was derived from (kept as provenance). Set at ingest and by the identity
   * backfills; a no-op when the acronym is unknown. Idempotent — re-deriving overwrites.
   */
  public void setOntologyIri(String acronym, String iri, @Nullable String rawNamespace) throws SQLException {
    setOntologyIri(SourceKey.DEFAULT_SYSTEM, acronym, iri, rawNamespace);
  }

  /**
   * Source-explicit counterpart of {@link #setOntologyIri(String, String, String)}.
   *
   * <p>A snapshot with no identity of its own reads its source's current identity. Before the source's IRI changes
   * from one value to another, every held snapshot without an identity of its own is given the identity the source
   * has now, so a pin of an earlier release keeps naming the ontology it named when it was published. An acronym
   * reused for a different ontology then changes what {@code latest} names, never what an earlier pin names.
   */
  public void setOntologyIri(String sourceSystem, String acronym, String iri, @Nullable String rawNamespace)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    Optional<String> previous = ontologyIri(sys, acronym);
    if (previous.isPresent() && !previous.get().isBlank() && !previous.get().equals(iri)) {
      freezeSnapshotIdentities(sys, acronym);
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "UPDATE ontology_source SET iri = ?, raw_namespace = ? WHERE source_system = ? AND acronym = ?")) {
      ps.setString(1, iri);
      ps.setString(2, rawNamespace);
      ps.setString(3, sys);
      ps.setString(4, acronym);
      ps.executeUpdate();
    }
    // Link the source to (and create if new) its canonical identity row. This is where a source
    // joins the iri-keyed identity: two sources deriving the same iri map to one identity row.
    if (iri != null && !iri.isBlank()) {
      try (PreparedStatement ps = connection().prepareStatement("""
          INSERT OR IGNORE INTO ontology (iri, name)
          SELECT ?, name FROM ontology_source WHERE source_system = ? AND acronym = ?""")) {
        ps.setString(1, iri);
        ps.setString(2, sys);
        ps.setString(3, acronym);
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
    promoteReviewedIdentity(SourceKey.DEFAULT_SYSTEM, acronym, expectedCurrent, targetVersion, identities);
  }

  /** Source-explicit counterpart of {@link #promoteReviewedIdentity(String, String, String, Map)}. */
  public void promoteReviewedIdentity(String sourceSystem, String acronym, String expectedCurrent, String targetVersion,
      java.util.Map<String, SnapshotIdentity> identities) throws SQLException, java.io.IOException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    inSnapshotTransaction(() -> {
      var held = listSnapshots(sys, acronym).stream().map(SnapshotInfo::versionId)
          .collect(java.util.stream.Collectors.toSet());
      if (!held.equals(identities.keySet()) || !held.contains(targetVersion))
        throw new SQLException("Identity review must cover every held version: " + SourceKey.of(sys, acronym));
      if (!resolveLatest(sys, acronym).map(SnapshotInfo::versionId).filter(expectedCurrent::equals).isPresent())
        throw new SQLException("Latest changed since identity review: " + SourceKey.of(sys, acronym));
      for (var entry : identities.entrySet()) {
        var identity = entry.getValue();
        if (identity == null || identity.name() == null || identity.name().isBlank()
            || identity.iri() == null || identity.iri().isBlank()
            || !identity.iri().equals(OntologyIri.canonical(identity.rawNamespace())))
          throw new SQLException("Incomplete or inconsistent reviewed identity: " + SourceKey.of(sys, acronym));
        recordSnapshotIdentity(sys, acronym, entry.getKey(), identity);
      }
      // The review covers every held version, the target among them, and each identity was checked above.
      var target = java.util.Objects.requireNonNull(identities.get(targetVersion));
      try (PreparedStatement p = connection().prepareStatement(
          "UPDATE ontology_source SET name=? WHERE source_system=? AND acronym=?")) {
        p.setString(1, target.name()); p.setString(2, sys); p.setString(3, acronym); p.executeUpdate();
      }
      setOntologyIri(sys, acronym, target.iri(), target.rawNamespace());
      setTag(sys, acronym, TAG_LATEST, targetVersion, TagHistory.Reason.IDENTITY_REVIEW);
    });
  }

  /**
   * Gives every held snapshot of a source that has no identity of its own the identity the source has now: its name,
   * or its acronym when it has none, its IRI and its raw namespace. A snapshot that has one keeps it.
   */
  public void freezeSnapshotIdentities(String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (hasSnapshotIdentities() && !tableHasColumn("snapshot_identity", "source_system")) {
      throw new SQLException("The snapshot identity table predates source systems; migrate it before changing the "
          + "identity of " + SourceKey.of(sys, acronym));
    }
    createSnapshotIdentityTable();
    try (PreparedStatement p = connection().prepareStatement("""
        INSERT OR IGNORE INTO snapshot_identity(source_system,acronym,version_id,name,iri,raw_namespace)
        SELECT s.source_system, s.acronym, s.version_id, coalesce(o.name, o.acronym), o.iri, o.raw_namespace
        FROM snapshot s JOIN ontology_source o ON o.source_system = s.source_system AND o.acronym = s.acronym
        WHERE s.source_system = ? AND s.acronym = ?""")) {
      p.setString(1, sys);
      p.setString(2, acronym);
      p.executeUpdate();
    }
  }

  /**
   * The outcome of {@link #freezeMissingSnapshotIdentities}: {@code totalSnapshots} catalog rows, {@code alreadyFrozen}
   * that held an identity of their own before, {@code newlyFrozen} given one now (or, in a dry run, that would be),
   * {@code withoutIri} left without one because their source has no canonical IRI yet, and {@code unfreezable} rows
   * whose source row is missing, which nothing can freeze. The four counts sum to {@code totalSnapshots}.
   */
  public record IdentityFreezeSummary(int totalSnapshots, int alreadyFrozen, int newlyFrozen, int withoutIri,
                                      int unfreezable, boolean applied) {}

  /**
   * Gives every catalog release that holds no identity of its own the identity its source has now, in every source
   * system, in one transaction. Afterwards no change to a source's name or IRI can change what an existing pin names.
   * A release whose source has no canonical IRI is left as it is: an IRI it does not have yet is unknown rather than
   * absent, and the first one set fills it in ({@link #setOntologyIri}), as a change of IRI never does. The same rule
   * decides when {@link #setOntologyIri} and {@link #clearOntologyIri} freeze. Idempotent: a release that has an
   * identity keeps it, so a second run freezes nothing. With {@code apply} false nothing is written and the counts say
   * what a run would do.
   */
  public IdentityFreezeSummary freezeMissingSnapshotIdentities(boolean apply) throws SQLException {
    if (hasSnapshotIdentities() && !tableHasColumn("snapshot_identity", "source_system")) {
      throw new SQLException("The snapshot identity table predates source systems; migrate it before freezing");
    }
    IdentityFreezeSummary[] result = new IdentityFreezeSummary[1];
    TransactionalWork count = () -> {
      boolean table = hasSnapshotIdentities();
      String frozen = table
          ? "EXISTS (SELECT 1 FROM snapshot_identity i WHERE i.source_system = s.source_system"
              + " AND i.acronym = s.acronym AND i.version_id = s.version_id)"
          : "0";
      String withIri = "o.acronym IS NOT NULL AND o.iri IS NOT NULL AND trim(o.iri) <> ''";
      try (Statement st = connection().createStatement();
           ResultSet r = st.executeQuery("SELECT count(*), "
               + "coalesce(sum(CASE WHEN " + frozen + " THEN 1 ELSE 0 END), 0), "
               + "coalesce(sum(CASE WHEN NOT " + frozen + " AND " + withIri + " THEN 1 ELSE 0 END), 0), "
               + "coalesce(sum(CASE WHEN NOT " + frozen + " AND o.acronym IS NOT NULL AND NOT (" + withIri + ")"
               + " THEN 1 ELSE 0 END), 0), "
               + "coalesce(sum(CASE WHEN NOT " + frozen + " AND o.acronym IS NULL THEN 1 ELSE 0 END), 0) "
               + "FROM snapshot s LEFT JOIN ontology_source o"
               + " ON o.source_system = s.source_system AND o.acronym = s.acronym")) {
        r.next();
        result[0] = new IdentityFreezeSummary(r.getInt(1), r.getInt(2), r.getInt(3), r.getInt(4), r.getInt(5), apply);
      }
      if (!apply) {
        return;
      }
      createSnapshotIdentityTable();
      int inserted;
      try (Statement st = connection().createStatement()) {
        inserted = st.executeUpdate("""
            INSERT OR IGNORE INTO snapshot_identity(source_system,acronym,version_id,name,iri,raw_namespace)
            SELECT s.source_system, s.acronym, s.version_id, coalesce(o.name, o.acronym), o.iri, o.raw_namespace
            FROM snapshot s JOIN ontology_source o ON o.source_system = s.source_system AND o.acronym = s.acronym
            WHERE o.iri IS NOT NULL AND trim(o.iri) <> ''""");
      }
      if (inserted != result[0].newlyFrozen()) {
        throw new SQLException("Froze " + inserted + " releases where " + result[0].newlyFrozen() + " lacked an identity");
      }
    };
    if (apply) {
      inTransaction(count);
    } else {
      count.run();
    }
    return result[0];
  }

  /**
   * Records a snapshot's identity unless it already has one. Ingest records the identity a new release arrives with
   * before its source's identity changes, so the freeze leaves it as it arrived.
   */
  public void recordSnapshotIdentityIfAbsent(String sourceSystem, String acronym, String versionId,
                                             SnapshotIdentity identity) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (snapshotIdentityRecorded(sys, acronym, versionId)) {
      return;
    }
    recordSnapshotIdentity(sys, acronym, versionId, identity);
  }

  private boolean snapshotIdentityRecorded(String sys, String acronym, String versionId) throws SQLException {
    if (!hasSnapshotIdentities() || !tableHasColumn("snapshot_identity", "source_system")) {
      return false;
    }
    try (PreparedStatement p = connection().prepareStatement(
        "SELECT 1 FROM snapshot_identity WHERE source_system=? AND acronym=? AND version_id=?")) {
      p.setString(1, sys);
      p.setString(2, acronym);
      p.setString(3, versionId);
      try (ResultSet r = p.executeQuery()) {
        return r.next();
      }
    }
  }

  /**
   * Gives the snapshot {@code toVersion} the identity recorded for {@code fromVersion}, when one is recorded and
   * {@code toVersion} has none. The content-format cutover registers a release again under its identity in the
   * current canonical form; a pin of either version must name the same ontology.
   *
   * @return whether an identity was copied
   */
  public boolean copySnapshotIdentity(String sourceSystem, String acronym, String fromVersion, String toVersion)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!snapshotIdentityRecorded(sys, acronym, fromVersion) || snapshotIdentityRecorded(sys, acronym, toVersion)) {
      return false;
    }
    if (resolveVersion(sys, acronym, toVersion).isEmpty())
      throw new SQLException("Cannot identify an unknown snapshot: " + SourceKey.of(sys, acronym) + "@" + toVersion);
    try (PreparedStatement p = connection().prepareStatement("""
        INSERT INTO snapshot_identity(source_system,acronym,version_id,name,iri,raw_namespace)
        SELECT source_system,acronym,?,name,iri,raw_namespace FROM snapshot_identity
        WHERE source_system=? AND acronym=? AND version_id=?""")) {
      p.setString(1, toVersion); p.setString(2, sys); p.setString(3, acronym); p.setString(4, fromVersion);
      return p.executeUpdate() == 1;
    }
  }

  /** Record reviewed version-specific identity without rewriting the snapshot or earlier evidence. */
  public void recordSnapshotIdentity(String acronym, String versionId, SnapshotIdentity identity)
      throws SQLException {
    recordSnapshotIdentity(SourceKey.DEFAULT_SYSTEM, acronym, versionId, identity);
  }

  /** Source-explicit counterpart of {@link #recordSnapshotIdentity(String, String, SnapshotIdentity)}. */
  public void recordSnapshotIdentity(String sourceSystem, String acronym, String versionId, SnapshotIdentity identity)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (resolveVersion(sys, acronym, versionId).isEmpty())
      throw new SQLException("Cannot identify an unknown snapshot: " + SourceKey.of(sys, acronym) + "@" + versionId);
    createSnapshotIdentityTable();
    try (PreparedStatement p = connection().prepareStatement("""
        INSERT OR IGNORE INTO snapshot_identity(source_system,acronym,version_id,name,iri,raw_namespace)
        VALUES(?,?,?,?,?,?)""")) {
      p.setString(1, sys); p.setString(2, acronym); p.setString(3, versionId); p.setString(4, identity.name());
      p.setString(5, identity.iri()); p.setString(6, identity.rawNamespace()); p.executeUpdate();
    }
    if (!snapshotIdentity(sys, acronym, versionId).filter(identity::equals).isPresent())
      throw new SQLException("Snapshot identity is already recorded differently: "
          + SourceKey.of(sys, acronym) + "@" + versionId);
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
            source_system TEXT NOT NULL DEFAULT 'bioportal',
            acronym TEXT NOT NULL,
            version_id TEXT NOT NULL,
            name TEXT NOT NULL,
            iri TEXT,
            raw_namespace TEXT,
            PRIMARY KEY (source_system, acronym, version_id),
            FOREIGN KEY (version_id, source_system, acronym) REFERENCES snapshot(version_id, source_system, acronym)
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
    return snapshotIdentity(SourceKey.DEFAULT_SYSTEM, acronym, versionId);
  }

  /** Source-explicit counterpart of {@link #snapshotIdentity(String, String)}. */
  public Optional<SnapshotIdentity> snapshotIdentity(String sourceSystem, String acronym, String versionId)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (resolveVersion(sys, acronym, versionId).isEmpty()) return Optional.empty();
    if (hasSnapshotIdentities()) {
      boolean idScoped = tableHasColumn("snapshot_identity", "source_system");
      if (idScoped || SourceKey.DEFAULT_SYSTEM.equals(sys)) {
        String sql = idScoped
            ? "SELECT name,iri,raw_namespace FROM snapshot_identity WHERE source_system=? AND acronym=? AND version_id=?"
            : "SELECT name,iri,raw_namespace FROM snapshot_identity WHERE acronym=? AND version_id=?";
        try (PreparedStatement p = connection().prepareStatement(sql)) {
          if (idScoped) {
            p.setString(1, sys); p.setString(2, acronym); p.setString(3, versionId);
          } else {
            p.setString(1, acronym); p.setString(2, versionId);
          }
          try (ResultSet r = p.executeQuery()) {
            if (r.next()) return Optional.of(new SnapshotIdentity(r.getString(1), r.getString(2), r.getString(3)));
          }
        }
      }
    }
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return Optional.empty();
      try (PreparedStatement p = connection().prepareStatement(
          "SELECT name,iri,raw_namespace FROM ontology_source WHERE acronym=?")) {
        p.setString(1, acronym);
        try (ResultSet r = p.executeQuery()) {
          return r.next() ? Optional.of(new SnapshotIdentity(r.getString(1), r.getString(2), r.getString(3))) : Optional.empty();
        }
      }
    }
    try (PreparedStatement p = connection().prepareStatement(
        "SELECT name,iri,raw_namespace FROM ontology_source WHERE source_system=? AND acronym=?")) {
      p.setString(1, sys); p.setString(2, acronym);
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
   *
   * <p>Clearing changes what every release without an identity of its own reads, so, as before any other change of
   * the IRI ({@link #setOntologyIri(String, String, String, String)}), every held release is first given the identity
   * its source has now. A pin published while the IRI stood keeps naming the ontology it named then; only later
   * releases read the source as acronym-only.
   */
  public void clearOntologyIri(String acronym) throws SQLException {
    clearOntologyIri(SourceKey.DEFAULT_SYSTEM, acronym);
  }

  /** Source-explicit counterpart of {@link #clearOntologyIri(String)}. */
  public void clearOntologyIri(String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    Optional<String> previous = ontologyIri(sys, acronym);
    if (previous.isPresent() && !previous.get().isBlank()) {
      freezeSnapshotIdentities(sys, acronym);
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "UPDATE ontology_source SET iri = NULL WHERE source_system = ? AND acronym = ?")) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
      ps.executeUpdate();
    }
  }

  /** Canonical iris claimed by more than one source row, ascending — the de-confliction work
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

  /** Deletes identity rows no source row points at any more (after de-confliction cleared their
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
    setOntologyKind(SourceKey.DEFAULT_SYSTEM, acronym, kind);
  }

  /** Source-explicit counterpart of {@link #setOntologyKind(String, String)}. */
  public void setOntologyKind(String sourceSystem, String acronym, String kind) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    try (PreparedStatement ps = connection().prepareStatement(
        "UPDATE ontology_source SET kind = ? WHERE source_system = ? AND acronym = ?")) {
      ps.setString(1, kind);
      ps.setString(2, sys);
      ps.setString(3, acronym);
      ps.executeUpdate();
    }
  }

  /**
   * Every BioPortal acronym the catalog marks as a value-set collection.
   *
   * A value set is reached through the collection that holds it, so a search that names no source
   * still has a bounded set to look in.
   */
  public List<String> listValueSetCollections() throws SQLException {
    List<String> out = new ArrayList<>();
    for (SourceKey key : listValueSetCollectionKeys()) {
      if (key.isBioPortal()) {
        out.add(key.acronym());
      }
    }
    return out;
  }

  /** Every {@code (sourceSystem, acronym)} registered as a value-set collection, sorted. */
  public List<SourceKey> listValueSetCollectionKeys() throws SQLException {
    List<SourceKey> out = new ArrayList<>();
    boolean scoped = hasSourceSystemSchema();
    String sql = scoped
        ? "SELECT source_system, acronym FROM ontology_source WHERE kind = ? ORDER BY source_system, acronym"
        : "SELECT 'bioportal', acronym FROM ontology_source WHERE kind = ? ORDER BY acronym";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, KIND_VALUE_SET_COLLECTION);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(SourceKey.of(rs.getString(1), rs.getString(2)));
        }
      }
    }
    return out;
  }

  /**
   * Whether an acronym in BioPortal is registered as a value-set collection (as opposed to an
   * ordinary ontology, or unknown). Gates value-set-collection version resolution so it never
   * answers for an ontology of the same acronym.
   */
  public boolean isValueSetCollection(@Nullable String acronym) throws SQLException {
    return isValueSetCollection(SourceKey.DEFAULT_SYSTEM, acronym);
  }

  /** Source-explicit counterpart of {@link #isValueSetCollection(String)}. */
  public boolean isValueSetCollection(@Nullable String sourceSystem, @Nullable String acronym) throws SQLException {
    if (acronym == null) {
      return false;
    }
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return false;
      try (PreparedStatement ps = connection().prepareStatement(
          "SELECT 1 FROM ontology_source WHERE acronym = ? AND kind = ?")) {
        ps.setString(1, acronym);
        ps.setString(2, KIND_VALUE_SET_COLLECTION);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT 1 FROM ontology_source WHERE source_system = ? AND acronym = ? AND kind = ?")) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
      ps.setString(3, KIND_VALUE_SET_COLLECTION);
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
    return sourceKeyForNamespace(rawNamespace).map(SourceKey::acronym);
  }

  /** Source-explicit counterpart of {@link #acronymForNamespace(String)}. */
  public Optional<SourceKey> sourceKeyForNamespace(@Nullable String rawNamespace) throws SQLException {
    if (rawNamespace == null) {
      return Optional.empty();
    }
    boolean scoped = hasSourceSystemSchema();
    String sql = scoped
        ? "SELECT source_system, acronym FROM ontology_source WHERE raw_namespace = ?"
        : "SELECT 'bioportal', acronym FROM ontology_source WHERE raw_namespace = ?";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, rawNamespace);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        SourceKey only = SourceKey.of(rs.getString(1), rs.getString(2));
        return rs.next() ? Optional.empty() : Optional.of(only); // >1 match ⇒ ambiguous ⇒ empty
      }
    }
  }

  /** The ontology's canonical {@code iri}, or empty when the acronym is unknown or its iri is not yet
   *  derived. */
  public Optional<String> ontologyIri(String acronym) throws SQLException {
    return ontologyIri(SourceKey.DEFAULT_SYSTEM, acronym);
  }

  /** Source-explicit counterpart of {@link #ontologyIri(String)}. */
  public Optional<String> ontologyIri(String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return Optional.empty();
      try (PreparedStatement ps = connection().prepareStatement(
          "SELECT iri FROM ontology_source WHERE acronym = ?")) {
        ps.setString(1, acronym);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
        }
      }
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT iri FROM ontology_source WHERE source_system = ? AND acronym = ?")) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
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
        "SELECT DISTINCT acronym FROM ontology_source WHERE iri = ? ORDER BY acronym")) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          acronyms.add(rs.getString(1));
        }
      }
    }
    return acronyms;
  }

  /** Source-explicit counterpart of {@link #acronymsForIri(String)}. */
  public List<SourceKey> sourceKeysForIri(@Nullable String iri) throws SQLException {
    List<SourceKey> out = new ArrayList<>();
    if (iri == null) {
      return out;
    }
    boolean scoped = hasSourceSystemSchema();
    String sql = scoped
        ? "SELECT source_system, acronym FROM ontology_source WHERE iri = ? ORDER BY source_system, acronym"
        : "SELECT 'bioportal', acronym FROM ontology_source WHERE iri = ? ORDER BY acronym";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(SourceKey.of(rs.getString(1), rs.getString(2)));
        }
      }
    }
    return out;
  }

  /** Full source metadata rows whose canonical {@code iri} equals {@code iri}, ordered by {@code (source_system, acronym)}. */
  public List<OntologyInfo> listSourcesByIri(@Nullable String iri) throws SQLException {
    List<OntologyInfo> out = new ArrayList<>();
    if (iri == null || iri.isBlank()) {
      return out;
    }
    boolean scoped = hasSourceSystemSchema();
    String sql = scoped
        ? "SELECT source_system, acronym, name, source_iri, default_format FROM ontology_source WHERE iri = ? ORDER BY source_system, acronym"
        : "SELECT 'bioportal', acronym, name, source_iri, default_format FROM ontology_source WHERE iri = ? ORDER BY acronym";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new OntologyInfo(rs.getString(1), rs.getString(2), rs.getString(3),
              rs.getString(4), rs.getString(5)));
        }
      }
    }
    return out;
  }

  /**
   * Sources that have at least one snapshot whose frozen {@code snapshot_identity.iri} equals {@code iri}.
   * Allows historical URI lookup to resolve pinned releases after a source's current canonical IRI is renamed.
   */
  public List<OntologyInfo> listSourcesByHistoricalIri(@Nullable String iri) throws SQLException {
    List<OntologyInfo> out = new ArrayList<>();
    if (iri == null || iri.isBlank() || !hasSnapshotIdentities()) {
      return out;
    }
    boolean scoped = hasSourceSystemSchema() && tableHasColumn("snapshot_identity", "source_system");
    String sql = scoped
        ? """
          SELECT DISTINCT o.source_system, o.acronym, COALESCE(i.name, o.name), o.source_iri, o.default_format
          FROM snapshot_identity i
          JOIN ontology_source o ON o.source_system = i.source_system AND o.acronym = i.acronym
          WHERE i.iri = ?
          ORDER BY o.source_system, o.acronym"""
        : """
          SELECT DISTINCT 'bioportal', o.acronym, COALESCE(i.name, o.name), o.source_iri, o.default_format
          FROM snapshot_identity i
          JOIN ontology_source o ON o.acronym = i.acronym
          WHERE i.iri = ?
          ORDER BY o.acronym""";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new OntologyInfo(rs.getString(1), rs.getString(2), rs.getString(3),
              rs.getString(4), rs.getString(5)));
        }
      }
    }
    return out;
  }

  /**
   * Explicit maintenance repair of a snapshot's submission selector and source date. Ordinary ingest
   * supplies provenance to {@link #addSnapshot(SnapshotInfo, SnapshotProvenance)} so repeats cannot
   * overwrite it. A no-op when the snapshot is unknown; leaves the backend unchanged.
   */
  public void setSnapshotProvenance(String versionId, String acronym, @Nullable Integer submissionId, @Nullable String sourceDate)
      throws SQLException {
    setSnapshotProvenance(versionId, SourceKey.DEFAULT_SYSTEM, acronym, submissionId, sourceDate);
  }

  /** Source-explicit counterpart of {@link #setSnapshotProvenance(String, String, Integer, String)}. */
  public void setSnapshotProvenance(String versionId, String sourceSystem, String acronym,
      @Nullable Integer submissionId, @Nullable String sourceDate) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    try (PreparedStatement ps = connection().prepareStatement(
        "UPDATE snapshot SET submission_id = ?, source_date = ? WHERE version_id = ? AND source_system = ? AND acronym = ?")) {
      setNullableInt(ps, 1, submissionId);
      ps.setString(2, sourceDate);
      ps.setString(3, versionId);
      ps.setString(4, sys);
      ps.setString(5, acronym);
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
    setSnapshotBackend(versionId, SourceKey.DEFAULT_SYSTEM, acronym, backend);
  }

  /** Source-explicit counterpart of {@link #setSnapshotBackend(String, String, String)}. */
  public void setSnapshotBackend(String versionId, String sourceSystem, String acronym, String backend)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    try (PreparedStatement ps = connection().prepareStatement(
        "UPDATE snapshot SET backend = ? WHERE version_id = ? AND source_system = ? AND acronym = ?")) {
      ps.setString(1, backend);
      ps.setString(2, versionId);
      ps.setString(3, sys);
      ps.setString(4, acronym);
      ps.executeUpdate();
    }
  }

  /** A snapshot's provenance, or empty when the {@code (versionId, acronym)} is unknown. */
  public Optional<SnapshotProvenance> snapshotProvenance(String versionId, String acronym) throws SQLException {
    return snapshotProvenance(versionId, SourceKey.DEFAULT_SYSTEM, acronym);
  }

  /** Source-explicit counterpart of {@link #snapshotProvenance(String, String)}. */
  public Optional<SnapshotProvenance> snapshotProvenance(String versionId, String sourceSystem, String acronym)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return Optional.empty();
      try (PreparedStatement ps = connection().prepareStatement(
          "SELECT backend, submission_id, source_date FROM snapshot WHERE version_id = ? AND acronym = ?")) {
        ps.setString(1, versionId);
        ps.setString(2, acronym);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) return Optional.empty();
          return Optional.of(new SnapshotProvenance(rs.getString("backend"),
              getNullableInt(rs, "submission_id"), rs.getString("source_date")));
        }
      }
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT backend, submission_id, source_date FROM snapshot WHERE version_id = ? AND source_system = ? AND acronym = ?")) {
      ps.setString(1, versionId);
      ps.setString(2, sys);
      ps.setString(3, acronym);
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
    setTag(SourceKey.DEFAULT_SYSTEM, acronym, tag, versionId);
  }

  /** Source-explicit counterpart of {@link #setTag(String, String, String)}. */
  public void setTag(String sourceSystem, String acronym, String tag, String versionId) throws SQLException {
    setTag(sourceSystem, acronym, tag, versionId, TagHistory.Reason.UNSPECIFIED);
  }

  /**
   * Points a tag at a version and records the move with its {@code reason}. The two writes share the caller's
   * transaction, or one of their own when the caller has none. Setting a tag to the version it already has records
   * nothing.
   */
  public void setTag(String sourceSystem, String acronym, String tag, String versionId, TagHistory.Reason reason)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (connection().getAutoCommit()) {
      inTransaction(() -> moveTag(sys, acronym, tag, versionId, reason));
    } else {
      moveTag(sys, acronym, tag, versionId, reason);
    }
  }

  private void moveTag(String sys, String acronym, String tag, String versionId, TagHistory.Reason reason)
      throws SQLException {
    reserveWriter(); // so no other writer moves the tag after its previous version is read
    String previous = tags(sys, acronym).get(tag);
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT INTO version_tag (source_system, acronym, tag, version_id)
        SELECT ?, ?, ?, ? WHERE EXISTS (
          SELECT 1 FROM snapshot s
          JOIN ontology_source o ON o.source_system = s.source_system AND o.acronym = s.acronym
          WHERE s.source_system = ? AND s.acronym = ? AND s.version_id = ?)
        ON CONFLICT(source_system, acronym, tag) DO UPDATE SET version_id = excluded.version_id""")) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
      ps.setString(3, tag);
      ps.setString(4, versionId);
      ps.setString(5, sys);
      ps.setString(6, acronym);
      ps.setString(7, versionId);
      // Foreign-key enforcement is connection-specific in SQLite. Guard the same scoped target
      // within this statement even when a caller has not enabled PRAGMA foreign_keys.
      if (ps.executeUpdate() == 0)
        throw new SQLException("Cannot tag unknown snapshot " + SourceKey.of(sys, acronym) + " at version " + versionId);
    }
    TagHistory.record(connection(), "main", SourceKey.of(sys, acronym), tag, previous, versionId, reason);
  }

  /** The version each tag of a source names, by tag, including a tag whose snapshot is missing. */
  private Map<String, String> tags(String sys, String acronym) throws SQLException {
    Map<String, String> out = new java.util.TreeMap<>();
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT tag, version_id FROM version_tag WHERE source_system = ? AND acronym = ?")) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) out.put(rs.getString(1), rs.getString(2));
      }
    }
    return out;
  }

  /**
   * The recorded moves of one tag, oldest first. Empty when none is recorded, as for a tag set before the catalog
   * kept history. Moves recorded before a source was reassigned stay under the key the tag had then.
   */
  public List<TagHistory.Event> tagHistory(SourceKey key, String tag) throws SQLException {
    List<TagHistory.Event> out = new ArrayList<>();
    if (!tableExists(TagHistory.TABLE)) return out;
    try (PreparedStatement ps = connection().prepareStatement("SELECT * FROM " + TagHistory.TABLE
        + " WHERE source_system = ? AND acronym = ? AND tag = ? ORDER BY id")) {
      ps.setString(1, key.sourceSystem());
      ps.setString(2, key.acronym());
      ps.setString(3, tag);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new TagHistory.Event(key.sourceSystem(), key.acronym(), tag, rs.getString("previous_version_id"),
              rs.getString("version_id"), rs.getString("reason"), rs.getString("recorded_at")));
        }
      }
    }
    return out;
  }

  /**
   * One snapshot's place in a content-hash cutover: its current {@code (sourceSystem, acronym, oldVersionId)} and
   * the {@code newVersionId} (normalized content hash) it should take. {@code keep} is false for a
   * merged-away duplicate — a snapshot whose content is byte-different but identical to another of
   * the same ontology; its row is dropped and its tag repointed to the survivor that shares the
   * content hash.
   */
  public record VersionRemap(String sourceSystem, String acronym, String oldVersionId, String newVersionId, boolean keep) {
    public VersionRemap {
      sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    }

    public VersionRemap(String acronym, String oldVersionId, String newVersionId, boolean keep) {
      this(SourceKey.DEFAULT_SYSTEM, acronym, oldVersionId, newVersionId, keep);
    }
  }

  /**
   * Rewrites {@code version_id}s from the raw-file hash to the normalized content hash in a single
   * transaction (VERSIONING-ROADMAP "The Model" §4.3 cutover). Tags are repointed to the surviving content hash,
   * merged-away duplicate rows are deleted, and surviving rows take their new id. {@code file_path}
   * and {@code file_hash} are left untouched: {@code file_hash} already holds the raw hash (now
   * provenance), and existing snapshot files keep their names ({@code file_path} stays authoritative).
   * Foreign-key enforcement is disabled first so the intermediate state (tags repointed before rows)
   * is allowed, and the connection's prior setting is restored once the transaction has ended,
   * whether it committed or rolled back.
   */
  public void cutoverToContentHash(List<VersionRemap> remaps) throws SQLException {
    boolean foreignKeys = foreignKeysEnabled();
    setForeignKeys(false); // a no-op inside a transaction, so set it before one
    try {
      applyContentHashRemaps(remaps);
    } finally {
      setForeignKeys(foreignKeys); // likewise a no-op until the transaction has ended
    }
  }

  /** Whether this connection currently enforces foreign keys. */
  boolean foreignKeysEnabled() throws SQLException {
    try (Statement st = connection().createStatement();
         ResultSet rows = st.executeQuery("PRAGMA foreign_keys")) {
      return rows.next() && rows.getInt(1) != 0;
    }
  }

  private void setForeignKeys(boolean enabled) throws SQLException {
    try (Statement st = connection().createStatement()) {
      st.execute("PRAGMA foreign_keys=" + (enabled ? "ON" : "OFF"));
    }
  }

  private void applyContentHashRemaps(List<VersionRemap> remaps) throws SQLException {
    boolean autoCommit = connection().getAutoCommit();
    connection().setAutoCommit(false);
    try (PreparedStatement tag = connection().prepareStatement(
             "UPDATE version_tag SET version_id = ? WHERE source_system = ? AND acronym = ? AND version_id = ?");
         PreparedStatement del = connection().prepareStatement(
             "DELETE FROM snapshot WHERE source_system = ? AND acronym = ? AND version_id = ?");
         PreparedStatement upd = connection().prepareStatement(
             "UPDATE snapshot SET version_id = ? WHERE source_system = ? AND acronym = ? AND version_id = ?")) {
      // 1. Repoint every tag from its old id to the surviving content hash (covers a tag that sat on
      //    a merged-away duplicate — it maps to the survivor).
      reserveWriter();
      Map<SourceKey, Map<String, String>> before = new LinkedHashMap<>();
      for (VersionRemap r : remaps) {
        SourceKey key = SourceKey.of(r.sourceSystem(), r.acronym());
        if (!before.containsKey(key)) before.put(key, tags(key.sourceSystem(), key.acronym()));
      }
      for (VersionRemap r : remaps) {
        if (!r.newVersionId().equals(r.oldVersionId())) {
          tag.setString(1, r.newVersionId());
          tag.setString(2, r.sourceSystem());
          tag.setString(3, r.acronym());
          tag.setString(4, r.oldVersionId());
          tag.executeUpdate();
        }
      }
      for (var source : before.entrySet()) {
        SourceKey key = source.getKey();
        for (var after : tags(key.sourceSystem(), key.acronym()).entrySet()) {
          TagHistory.record(connection(), "main", key, after.getKey(), source.getValue().get(after.getKey()),
              after.getValue(), TagHistory.Reason.CONTENT_HASH_CUTOVER);
        }
      }
      // 2. Drop merged-away duplicate rows.
      for (VersionRemap r : remaps) {
        if (!r.keep()) {
          del.setString(1, r.sourceSystem());
          del.setString(2, r.acronym());
          del.setString(3, r.oldVersionId());
          del.executeUpdate();
        }
      }
      // 3. Give each surviving row its content-hash id.
      for (VersionRemap r : remaps) {
        if (r.keep() && !r.newVersionId().equals(r.oldVersionId())) {
          upd.setString(1, r.newVersionId());
          upd.setString(2, r.sourceSystem());
          upd.setString(3, r.acronym());
          upd.setString(4, r.oldVersionId());
          upd.executeUpdate();
        }
      }
      connection().commit();
    } catch (SQLException | RuntimeException | Error e) {
      connection().rollback();
      throw e;
    } finally {
      connection().setAutoCommit(autoCommit);
    }
  }

  /**
   * Moves an ontology source and all its dependent rows from {@code oldSourceSystem} to
   * {@code newSourceSystem} in a single transaction with foreign-key validation. Refuses to overwrite
   * an already-existing {@code (newSourceSystem, acronym)}. Used by the backfill tool to re-home
   * non-BioPortal sources (e.g. {@code EPA-PFAS} or {@code AGROVOC}) that were originally registered
   * under {@code bioportal}. Each tag is recorded as removed from the old key and set under the new one.
   */
  public boolean reassignSourceSystem(String oldSourceSystem, String acronym, String newSourceSystem)
      throws SQLException {
    String oldSys = SourceKey.normalizeSystem(oldSourceSystem);
    String newSys = SourceKey.normalizeSystem(newSourceSystem);
    if (oldSys.equals(newSys)) {
      return false;
    }
    if (!hasOntologySource(oldSys, acronym)) {
      return false;
    }
    if (hasOntologySource(newSys, acronym)) {
      throw new SQLException("Target source already exists: " + SourceKey.of(newSys, acronym));
    }
    if (!connection().getAutoCommit()) {
      throw new SQLException("reassignSourceSystem must run outside an existing transaction");
    }
    boolean foreignKeys = foreignKeysEnabled();
    setForeignKeys(false);
    try {
      inTransaction(() -> {
        String[] tables = {
            "ontology_source", "snapshot", "version_tag", "snapshot_identity",
            "snapshot_property_enrichment", "ontology_signal", "ontology_base_prefix",
            "ontology_prior", "ingest_event"
        };
        for (String table : tables) {
          if (!tableExists(table) || !tableHasColumn(table, "source_system")) continue;
          try (PreparedStatement ps = connection().prepareStatement(
              "UPDATE " + table + " SET source_system = ? WHERE source_system = ? AND acronym = ?")) {
            ps.setString(1, newSys);
            ps.setString(2, oldSys);
            ps.setString(3, acronym);
            ps.executeUpdate();
          }
        }
        for (var moved : tags(newSys, acronym).entrySet()) {
          TagHistory.record(connection(), "main", SourceKey.of(oldSys, acronym), moved.getKey(), moved.getValue(),
              null, TagHistory.Reason.SOURCE_REASSIGNMENT);
          TagHistory.record(connection(), "main", SourceKey.of(newSys, acronym), moved.getKey(), null,
              moved.getValue(), TagHistory.Reason.SOURCE_REASSIGNMENT);
        }
        try (Statement st = connection().createStatement();
             ResultSet violations = st.executeQuery("PRAGMA foreign_key_check")) {
          if (violations.next()) {
            throw new SQLException("Foreign key violation after reassigning " + acronym
                + " from " + oldSys + " to " + newSys + " in table " + violations.getString("table"));
          }
        }
      });
      return true;
    } finally {
      setForeignKeys(foreignKeys);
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
  private long savepointSeq = 0;

  public void inTransaction(TransactionalWork work) throws SQLException {
    Connection c = connection();
    if (!c.getAutoCommit()) {
      String sp = "sp_" + (++savepointSeq);
      try (Statement s = c.createStatement()) {
        s.execute("SAVEPOINT " + sp);
      }
      try {
        work.run();
        try (Statement s = c.createStatement()) {
          s.execute("RELEASE SAVEPOINT " + sp);
        }
      } catch (SQLException | RuntimeException | Error e) {
        try (Statement s = c.createStatement()) {
          s.execute("ROLLBACK TO SAVEPOINT " + sp);
          s.execute("RELEASE SAVEPOINT " + sp);
        } catch (SQLException suppressed) {
          e.addSuppressed(suppressed);
        }
        throw e;
      }
      return;
    }
    c.setAutoCommit(false);
    try {
      work.run();
      c.commit();
    } catch (SQLException | RuntimeException | Error e) {
      c.rollback();
      throw e;
    } finally {
      c.setAutoCommit(true);
    }
  }

  /** Takes SQLite's writer reservation. A zero-row UPDATE takes it without changing snapshot metadata. */
  private void reserveWriter() throws SQLException {
    try (Statement statement = connection().createStatement()) {
      statement.executeUpdate("UPDATE snapshot SET file_path=file_path WHERE 0");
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
        reserveWriter(); // before looking at files or reading references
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
   * Resolve the BioPortal index inventory in bounded batches. Legacy wrapper around
   * {@link #indexedReleasesByKey(Map)}.
   */
  public Map<String, IndexedRelease> indexedReleases(Map<String, String> versions) throws SQLException {
    Map<SourceKey, String> keyed = new LinkedHashMap<>(versions.size());
    for (var entry : versions.entrySet()) {
      keyed.put(SourceKey.bioPortal(entry.getKey()), entry.getValue());
    }
    Map<SourceKey, IndexedRelease> resolved = indexedReleasesByKey(keyed);
    Map<String, IndexedRelease> out = new LinkedHashMap<>(resolved.size());
    for (var entry : resolved.entrySet()) {
      out.put(entry.getKey().acronym(), entry.getValue());
    }
    return out;
  }

  /**
   * Resolve the index inventory in bounded batches keyed by {@link SourceKey}. The content hash alone
   * can identify snapshots in different ontologies or authorities. Match all three keys and omit missing
   * tuples, even if a newer release exists. A reviewed identity overrides the entire source identity,
   * including an intentionally absent IRI.
   */
  public Map<SourceKey, IndexedRelease> indexedReleasesByKey(Map<SourceKey, String> versions) throws SQLException {
    Map<SourceKey, IndexedRelease> out = new LinkedHashMap<>();
    if (versions.isEmpty()) return out;
    boolean scoped = hasSourceSystemSchema();
    boolean identities = hasSnapshotIdentities();
    boolean idScoped = identities && tableHasColumn("snapshot_identity", "source_system");
    String identity = identities
        ? "CASE WHEN i.acronym IS NULL THEN o.name ELSE i.name END, CASE WHEN i.acronym IS NULL THEN o.iri ELSE i.iri END"
        : "o.name, o.iri";
    if (!scoped) {
      List<Map.Entry<SourceKey, String>> pairs = new ArrayList<>();
      for (var entry : versions.entrySet()) {
        if (entry.getKey().isBioPortal()) {
          pairs.add(entry);
        }
      }
      String join = identities
          ? "LEFT JOIN snapshot_identity i ON i.acronym = s.acronym AND i.version_id = s.version_id" : "";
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
            ps.setString(n++, pair.getKey().acronym());
            ps.setString(n++, pair.getValue());
          }
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              SnapshotInfo snapshot = readSnapshot(rs);
              out.put(snapshot.sourceKey(), new IndexedRelease(snapshot, rs.getString(1), rs.getString(2),
                  rs.getString("backend"), rs.getInt("release_count"), rs.getBoolean("superseded")));
            }
          }
        }
      }
      return out;
    }
    String join = identities
        ? (idScoped
            ? "LEFT JOIN snapshot_identity i ON i.source_system = s.source_system AND i.acronym = s.acronym AND i.version_id = s.version_id"
            : "LEFT JOIN snapshot_identity i ON i.acronym = s.acronym AND i.version_id = s.version_id AND s.source_system = 'bioportal'")
        : "";
    var entries = new ArrayList<>(versions.entrySet());
    // Three parameters per tuple, below the older SQLite limit of 999.
    for (int start = 0; start < entries.size(); start += 300) {
      var batch = entries.subList(start, Math.min(start + 300, entries.size()));
      String sql = """
          WITH requested(source_system, acronym, version_id) AS (VALUES %s)
          SELECT %s, s.*,
                 (SELECT COUNT(DISTINCT v.file_hash) FROM snapshot v
                  WHERE v.source_system = s.source_system AND v.acronym = s.acronym) release_count,
                 EXISTS (SELECT 1 FROM snapshot v
                         WHERE v.source_system = s.source_system AND v.acronym = s.acronym
                           AND v.file_hash = s.file_hash
                           AND (v.ingested_at > s.ingested_at
                             OR (v.ingested_at = s.ingested_at AND v.version_id > s.version_id))) superseded
          FROM requested r
          JOIN snapshot s ON s.source_system = r.source_system AND s.acronym = r.acronym AND s.version_id = r.version_id
          JOIN ontology_source o ON o.source_system = s.source_system AND o.acronym = s.acronym
          %s
          """.formatted(String.join(",", java.util.Collections.nCopies(batch.size(), "(?,?,?)")), identity, join);
      try (PreparedStatement ps = connection().prepareStatement(sql)) {
        int n = 1;
        for (var entry : batch) {
          ps.setString(n++, entry.getKey().sourceSystem());
          ps.setString(n++, entry.getKey().acronym());
          ps.setString(n++, entry.getValue());
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            SnapshotInfo snapshot = readSnapshot(rs);
            out.put(snapshot.sourceKey(), new IndexedRelease(snapshot, rs.getString(1), rs.getString(2),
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
    for (var entry : latestSnapshotPathsByKey().entrySet()) {
      if (entry.getKey().isBioPortal() || !paths.containsKey(entry.getKey().acronym())) {
        paths.put(entry.getKey().acronym(), entry.getValue());
      }
    }
    return paths;
  }

  /** Source-explicit counterpart of {@link #latestSnapshotPaths()}. */
  public Map<SourceKey, String> latestSnapshotPathsByKey() throws SQLException {
    Map<SourceKey, String> paths = new LinkedHashMap<>();
    boolean scoped = hasSourceSystemSchema();
    String sql = scoped
        ? """
          SELECT s.source_system, s.acronym, s.file_path FROM version_tag t
          JOIN snapshot s ON s.source_system = t.source_system AND s.acronym = t.acronym AND s.version_id = t.version_id
          WHERE t.tag = ?"""
        : """
          SELECT 'bioportal', s.acronym, s.file_path FROM version_tag t
          JOIN snapshot s ON s.acronym = t.acronym AND s.version_id = t.version_id
          WHERE t.tag = ?""";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, TAG_LATEST);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String path = resolvePath(rs.getString(3));
          if (path != null) paths.put(SourceKey.of(rs.getString(1), rs.getString(2)), path);
        }
      }
    }
    return paths;
  }

  /** Resolves the snapshot a tag points to for a BioPortal ontology. */
  public Optional<SnapshotInfo> resolve(@Nullable String acronym, @Nullable String tag) throws SQLException {
    return resolve(SourceKey.DEFAULT_SYSTEM, acronym, tag);
  }

  /** Resolves the snapshot a tag points to for {@code (sourceSystem, acronym)}. */
  public Optional<SnapshotInfo> resolve(@Nullable String sourceSystem, @Nullable String acronym, @Nullable String tag)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return Optional.empty();
      try (PreparedStatement ps = connection().prepareStatement("""
          SELECT s.* FROM version_tag t
          JOIN snapshot s ON s.version_id = t.version_id AND s.acronym = t.acronym
          WHERE t.acronym = ? AND t.tag = ?""")) {
        ps.setString(1, acronym);
        ps.setString(2, tag);
        return firstSnapshot(ps);
      }
    }
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT s.* FROM version_tag t
        JOIN snapshot s ON s.version_id = t.version_id AND s.source_system = t.source_system AND s.acronym = t.acronym
        WHERE t.source_system = ? AND t.acronym = ? AND t.tag = ?""")) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
      ps.setString(3, tag);
      return firstSnapshot(ps);
    }
  }

  /** Resolves the current ("latest") snapshot for a BioPortal ontology. */
  public Optional<SnapshotInfo> resolveLatest(String acronym) throws SQLException {
    return resolve(SourceKey.DEFAULT_SYSTEM, acronym, TAG_LATEST);
  }

  /** Resolves the current ("latest") snapshot for {@code (sourceSystem, acronym)}. */
  public Optional<SnapshotInfo> resolveLatest(@Nullable String sourceSystem, String acronym) throws SQLException {
    return resolve(sourceSystem, acronym, TAG_LATEST);
  }

  /** Unlike resolveLatest, this also sees a dangling tag. Never join away a broken reference. */
  public boolean hasLatestTag(SourceKey key) throws SQLException {
    boolean scoped = hasSourceSystemSchema();
    if (!scoped && !SourceKey.DEFAULT_SYSTEM.equals(key.sourceSystem())) return false;
    String sql = scoped
        ? "SELECT 1 FROM version_tag WHERE acronym = ? AND tag = ? AND source_system = ?"
        : "SELECT 1 FROM version_tag WHERE acronym = ? AND tag = ?";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, key.acronym());
      ps.setString(2, TAG_LATEST);
      if (scoped) ps.setString(3, key.sourceSystem());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * Resolves a specific version of a BioPortal ontology by its {@code version_id}, scoped to the acronym.
   */
  public Optional<SnapshotInfo> resolveVersion(String acronym, String versionId) throws SQLException {
    return resolveVersion(SourceKey.DEFAULT_SYSTEM, acronym, versionId);
  }

  /**
   * Resolves a specific version of {@code (sourceSystem, acronym)} by its {@code version_id}, scoped to
   * the source so a content hash shared by two ontologies or authorities resolves to this source's own
   * snapshot. This is how a pinned reference is served reproducibly, independent of where {@code latest}
   * currently points.
   */
  public Optional<SnapshotInfo> resolveVersion(@Nullable String sourceSystem, String acronym, String versionId)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return Optional.empty();
      try (PreparedStatement ps = connection().prepareStatement(
          "SELECT * FROM snapshot WHERE acronym = ? AND version_id = ?")) {
        ps.setString(1, acronym);
        ps.setString(2, versionId);
        return firstSnapshot(ps);
      }
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT * FROM snapshot WHERE source_system = ? AND acronym = ? AND version_id = ?")) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
      ps.setString(3, versionId);
      return firstSnapshot(ps);
    }
  }

  /**
   * Resolves the snapshot that was current as of a calendar date for a BioPortal ontology.
   */
  public Optional<SnapshotInfo> resolveAsOfDate(String acronym, String asOfDate) throws SQLException {
    return resolveAsOfDate(SourceKey.DEFAULT_SYSTEM, acronym, asOfDate);
  }

  /**
   * Resolves a calendar date to the newest snapshot of {@code (sourceSystem, acronym)} whose release date is on or
   * before {@code asOfDate} (ISO {@code YYYY-MM-DD}). The release date is the source's; a snapshot without one is
   * never selected by date, although {@link SnapshotInfo#effectiveDate} falls back to its ingest day for display.
   * This answers which release the source had published by that date. It does not answer which release
   * {@code latest} named on that date, which {@link #tagHistory} records from the first move it holds.
   */
  public Optional<SnapshotInfo> resolveAsOfDate(@Nullable String sourceSystem, String acronym, String asOfDate)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return Optional.empty();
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
    boolean hasCutover = tableExists("snapshot_content_cutover");
    String sql = hasCutover
        ? """
          SELECT s.* FROM snapshot s
          LEFT JOIN snapshot_content_cutover c
            ON c.source_system=s.source_system AND c.acronym=s.acronym AND c.new_version=s.version_id
          LEFT JOIN snapshot orig
            ON orig.source_system=s.source_system AND orig.acronym=s.acronym AND orig.version_id=c.old_version
          WHERE s.source_system = ? AND s.acronym = ?
            AND substr(CASE WHEN orig.version_id IS NULL THEN s.released_at ELSE orig.released_at END, 1, 10) <= ?
          ORDER BY CASE WHEN orig.version_id IS NULL THEN s.released_at ELSE orig.released_at END DESC,
            COALESCE(orig.ingested_at,s.ingested_at) DESC, COALESCE(orig.version_id,s.version_id) DESC,
            (orig.version_id IS NOT NULL) DESC
          LIMIT 1"""
        : """
          SELECT * FROM snapshot
          WHERE source_system = ? AND acronym = ? AND released_at IS NOT NULL AND substr(released_at, 1, 10) <= ?
          ORDER BY released_at DESC, ingested_at DESC, version_id DESC
          LIMIT 1""";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
      ps.setString(3, asOfDate);
      return firstSnapshot(ps);
    }
  }

  /**
   * The BioPortal ontology's snapshots whose self-declared version equals {@code declaredVersion}, newest first.
   */
  public List<SnapshotInfo> resolveByDeclaredVersion(String acronym, String declaredVersion) throws SQLException {
    return resolveByDeclaredVersion(SourceKey.DEFAULT_SYSTEM, acronym, declaredVersion);
  }

  /** Source-explicit counterpart of {@link #resolveByDeclaredVersion(String, String)}. */
  public List<SnapshotInfo> resolveByDeclaredVersion(@Nullable String sourceSystem, String acronym,
      String declaredVersion) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return List.of();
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
    boolean hasCutover = tableExists("snapshot_content_cutover");
    String sql = hasCutover
        ? """
          SELECT * FROM snapshot s
          WHERE s.source_system = ? AND s.acronym = ? AND s.declared_version = ?
            AND NOT EXISTS (
              SELECT 1 FROM snapshot_content_cutover c
              JOIN snapshot n ON n.source_system = c.source_system AND n.acronym = c.acronym AND n.version_id = c.new_version
              WHERE c.source_system = s.source_system AND c.acronym = s.acronym AND c.old_version = s.version_id)
          ORDER BY s.released_at DESC, s.ingested_at DESC, s.version_id DESC"""
        : """
          SELECT * FROM snapshot
          WHERE source_system = ? AND acronym = ? AND declared_version = ?
          ORDER BY released_at DESC, ingested_at DESC, version_id DESC""";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
      ps.setString(3, declaredVersion);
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
   * A release a {@link ReleaseSelector} resolved to. {@code matchKind} says how it matched: {@code latest},
   * {@code contentHash}, {@code tag}, {@code releaseDate} or {@code declaredVersion}. {@code candidates} counts the
   * distinct releases that matched equally well; more than one means the selector was ambiguous and the newest was
   * chosen.
   */
  public record ResolvedRelease(SnapshotInfo snapshot, String matchKind, int candidates,
                                @Nullable String notationMapDigest) {
    public ResolvedRelease(SnapshotInfo snapshot, String matchKind, int candidates) {
      this(snapshot, matchKind, candidates, null);
    }

    public boolean ambiguous() {
      return candidates > 1;
    }
  }

  /**
   * One observed publisher release combining a held snapshot with the declared version and optional notation-map
   * digest observed on its ingest event (or on the snapshot row itself when no event was recorded).
   */
  public record DeclaredObservation(SnapshotInfo snapshot, String declaredVersion, @Nullable String releasedAt,
                                    @Nullable String notationMapDigest, String observedAt) {}

  /**
   * Binds an {@code ingest_event} to the notation-map digest observed when that publisher release was ingested.
   * Created lazily so older read-only catalogs open without schema writes.
   */
  public void recordEventNotationMap(String eventId, String notationMapDigest) throws SQLException {
    if (eventId == null || eventId.isBlank() || notationMapDigest == null || notationMapDigest.isBlank()) {
      return;
    }
    try (Statement s = connection().createStatement()) {
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS ingest_event_mapping (
            event_id TEXT PRIMARY KEY NOT NULL,
            notation_map_digest TEXT NOT NULL
          )""");
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "INSERT OR REPLACE INTO ingest_event_mapping (event_id, notation_map_digest) VALUES (?, ?)")) {
      ps.setString(1, eventId);
      ps.setString(2, notationMapDigest);
      ps.executeUpdate();
    }
  }

  /**
   * All declared-version observations for {@code (sourceSystem, acronym)} across succeeded ingest events and
   * snapshot rows, ordered newest-first. Used so event aliases and snapshot declared versions resolve uniformly
   * across all authorities and carry their observed notation-map digest when recorded.
   */
  public List<DeclaredObservation> listDeclaredObservations(@Nullable String sourceSystem, String acronym)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    Map<String, String> cutover = contentCutoverMap(sys, acronym);
    Map<String, SnapshotInfo> byId = new java.util.HashMap<>();
    List<SnapshotInfo> snaps = new ArrayList<>(listSnapshots(sys, acronym));
    for (SnapshotInfo s : snaps) {
      byId.put(s.versionId(), s);
    }
    List<DeclaredObservation> out = new ArrayList<>();
    java.util.Set<String> covered = new java.util.HashSet<>();
    boolean hasMappings = tableExists("ingest_event_mapping");
    var copies = new java.util.HashSet<>(cutover.values());
    if (tableExists("ingest_event") && hasSourceSystemSchema() && tableHasColumn("ingest_event", "source_system")) {
      String sql = hasMappings
          ? """
            SELECT s.*, e.kind AS obs_kind, e.declared_version AS obs_declared, e.released_at AS obs_released,
                   m.notation_map_digest AS obs_map, COALESCE(e.completed_at, e.started_at, s.ingested_at) AS obs_at
            FROM ingest_event e
            JOIN snapshot s ON s.source_system = e.source_system AND s.acronym = e.acronym AND s.version_id = e.version_id
            LEFT JOIN ingest_event_mapping m ON m.event_id = e.id
            WHERE e.source_system = ? AND e.acronym = ?
              AND e.declared_version IS NOT NULL AND TRIM(e.declared_version) != ''
              AND e.status IN ('succeeded', 'unknown') AND e.version_id IS NOT NULL
            ORDER BY obs_at DESC, e.id DESC"""
          : """
            SELECT s.*, e.kind AS obs_kind, e.declared_version AS obs_declared, e.released_at AS obs_released,
                   NULL AS obs_map, COALESCE(e.completed_at, e.started_at, s.ingested_at) AS obs_at
            FROM ingest_event e
            JOIN snapshot s ON s.source_system = e.source_system AND s.acronym = e.acronym AND s.version_id = e.version_id
            WHERE e.source_system = ? AND e.acronym = ?
              AND e.declared_version IS NOT NULL AND TRIM(e.declared_version) != ''
              AND e.status IN ('succeeded', 'unknown') AND e.version_id IS NOT NULL
            ORDER BY obs_at DESC, e.id DESC""";
      try (PreparedStatement ps = connection().prepareStatement(sql)) {
        ps.setString(1, sys);
        ps.setString(2, acronym);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            SnapshotInfo info = readSnapshot(rs);
            // A copy's re-extraction event is internal bookkeeping, not a publisher observation.
            if (copies.contains(info.versionId()) && "reextract".equals(rs.getString("obs_kind"))) continue;
            String targetId = cutover.get(info.versionId());
            if (targetId != null && byId.containsKey(targetId)) {
              info = byId.get(targetId);
            }
            String decl = rs.getString("obs_declared");
            String rel = rs.getString("obs_released");
            String mapDigest = rs.getString("obs_map");
            String obsAt = rs.getString("obs_at");
            String obsKey = info.versionId() + "\u0000" + decl.trim().toLowerCase(java.util.Locale.ROOT)
                + "\u0000" + (mapDigest == null ? "" : mapDigest);
            if (covered.add(obsKey)) {
              out.add(new DeclaredObservation(info, decl, rel != null ? rel : info.releasedAt(), mapDigest,
                  obsAt != null ? obsAt : info.ingestedAt()));
            }
            covered.add(info.versionId() + "\u0000" + decl.trim().toLowerCase(java.util.Locale.ROOT));
          }
        }
      }
    }
    snaps.sort(NEWEST_FIRST);
    for (SnapshotInfo info : snaps) {
      if (info.declaredVersion() == null || info.declaredVersion().isBlank()) {
        continue;
      }
      String targetId = cutover.get(info.versionId());
      if (targetId != null && byId.containsKey(targetId)) {
        info = byId.get(targetId);
      }
      String key = info.versionId() + "\u0000" + info.declaredVersion().trim().toLowerCase(java.util.Locale.ROOT);
      if (covered.add(key)) {
        out.add(new DeclaredObservation(info, info.declaredVersion(), info.releasedAt(), null, info.ingestedAt()));
      }
    }
    // A content copy must never change which logical release wins a timestamp tie.
    Map<String, SnapshotInfo> originals = new java.util.HashMap<>();
    cutover.forEach((from, to) -> {
      SnapshotInfo old = byId.get(from);
      if (old != null) originals.put(to, old);
    });
    out.sort(Comparator.<DeclaredObservation, SnapshotInfo>comparing(
        o -> originals.getOrDefault(o.snapshot().versionId(), o.snapshot()), NEWEST_FIRST)
        .thenComparing(DeclaredObservation::observedAt, Comparator.reverseOrder()));
    return out;
  }

  /**
   * Resolves {@code selector} within {@code (sourceSystem, acronym)}.
   *
   * <p>An exact selector returns the snapshot row of that content identity in that source and nothing else: a
   * missing identity is reported missing even when a tag, a date or a declared version reads the same. The returned
   * row is checked against the request, so a lookup can never hand back another source's row or another release.
   *
   * <p>A discovery selector tries the text as a release identifier, then as a tag, then a calendar date at the start
   * of the text, then a declared version.
   * A declared version is matched against the name recorded on the snapshot row and against the names recorded on
   * the release events that produced it, so a release observed under two names is found by either. A date-shaped
   * declared version is therefore reached by date before by name; ask for {@link ReleaseSelector.Declared} to match
   * the name alone.
   */
  public Optional<ResolvedRelease> resolveRelease(@Nullable String sourceSystem, String acronym,
                                                  ReleaseSelector selector) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    return switch (selector) {
      case ReleaseSelector.Exact exact ->
          resolveExact(sys, acronym, exact.versionId()).map(info -> new ResolvedRelease(info, "contentHash", 1));
      case ReleaseSelector.Tag tag -> resolve(sys, acronym, tag.tag()).map(info -> new ResolvedRelease(info, "tag", 1));
      case ReleaseSelector.AsOfDate date ->
          resolveAsOfDate(sys, acronym, date.date()).map(info -> new ResolvedRelease(info, "releaseDate", 1));
      case ReleaseSelector.Declared declared -> resolveDeclared(sys, acronym, declared.declaredVersion());
      case ReleaseSelector.Discovery discovery -> {
        String text = discovery.text();
        Optional<SnapshotInfo> identified = resolveExact(sys, acronym, text);
        if (identified.isPresent()) {
          yield Optional.of(new ResolvedRelease(identified.get(), "contentHash", 1));
        }
        if (!TAG_LATEST.equalsIgnoreCase(text)) {
          Optional<SnapshotInfo> tagged = resolve(sys, acronym, text);
          if (tagged.isPresent()) {
            yield Optional.of(new ResolvedRelease(tagged.get(), "tag", 1));
          }
        }
        Optional<String> date = isoDatePrefix(text);
        if (date.isPresent()) {
          Optional<SnapshotInfo> dated = resolveAsOfDate(sys, acronym, date.get());
          if (dated.isPresent()) {
            yield Optional.of(new ResolvedRelease(dated.get(), "releaseDate", 1));
          }
        }
        yield resolveDeclared(sys, acronym, text);
      }
      case ReleaseSelector.Latest ignored -> resolveLatest(sys, acronym).map(info -> new ResolvedRelease(info, "latest", 1));
    };
  }

  /**
   * The snapshot of exactly {@code versionId} in {@code (sourceSystem, acronym)}, verified against the request.
   * Identities compare literally; the catalog records them in lower case.
   */
  public Optional<SnapshotInfo> resolveExact(@Nullable String sourceSystem, String acronym, String versionId)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    Optional<SnapshotInfo> found = resolveVersion(sys, acronym, versionId);
    if (found.isEmpty()) {
      return found;
    }
    SnapshotInfo info = found.get();
    boolean same = info.versionId().equals(versionId) && info.acronym().equals(acronym)
        && info.sourceSystem().equals(sys);
    return same ? found : Optional.empty();
  }

  /**
   * The releases of {@code (sourceSystem, acronym)} observed under {@code declaredVersion}, newest first: the
   * snapshot rows that carry it and the snapshots whose successful or legacy release events carry it. A content
   * identity observed under two declared versions keeps one row, which records the first name; the second name
   * lives on the release event.
   */
  public List<SnapshotInfo> releasesDeclaredAs(@Nullable String sourceSystem, String acronym, String declaredVersion)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    Map<String, SnapshotInfo> unique = new LinkedHashMap<>();
    for (DeclaredObservation o : listDeclaredObservations(sys, acronym)) {
      if (o.declaredVersion().equalsIgnoreCase(declaredVersion)) {
        unique.putIfAbsent(o.snapshot().versionId(), o.snapshot());
      }
    }
    return new ArrayList<>(unique.values());
  }

  private Optional<ResolvedRelease> resolveDeclared(String sys, String acronym, String declaredVersion)
      throws SQLException {
    var matches = listDeclaredObservations(sys, acronym).stream()
        .filter(o -> o.declaredVersion().equalsIgnoreCase(declaredVersion)).toList();
    if (matches.isEmpty()) return Optional.empty();
    var selected = matches.get(0);
    var row = selected.snapshot();
    // Surface the actual publisher label even when a later alias reused the first snapshot.
    SnapshotInfo observed = new SnapshotInfo(row.versionId(), row.acronym(), selected.declaredVersion(),
        row.releasedAt(), row.ingestedAt(), row.format(), row.hierarchyStatus(), row.classCount(),
        row.edgeCount(), row.filePath(), row.fileHash(), row.licenseTier(), row.sourceSystem());
    return Optional.of(new ResolvedRelease(observed, "declaredVersion", matches.size(),
        selected.notationMapDigest()));
  }

  /** Newest first: release date, then ingestion date, then identity, each descending, undated releases last. */
  private static final Comparator<SnapshotInfo> NEWEST_FIRST = Comparator
      .comparing(SnapshotInfo::releasedAt, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
      .thenComparing(SnapshotInfo::ingestedAt, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
      .thenComparing(SnapshotInfo::versionId)
      .reversed();

  /**
   * If {@code text} begins with an ISO calendar date ({@code YYYY-MM-DD}, optionally followed by a time or anything
   * else), returns that date; otherwise empty.
   */
  public static Optional<String> isoDatePrefix(@Nullable String text) {
    if (text == null || text.length() < 10) {
      return Optional.empty();
    }
    String head = text.substring(0, 10);
    try {
      java.time.LocalDate.parse(head); // validates the calendar date, rejecting e.g. 2024-13-40
      return Optional.of(head);
    } catch (java.time.format.DateTimeParseException notADate) {
      return Optional.empty();
    }
  }

  /**
   * Looks up a snapshot by its version id alone. Since a content hash can be shared by more than one
   * ontology or authority, this returns any one matching row. It is for maintenance and tests only: a pin is
   * resolved within its source with {@link #resolveExact}, because two sources sharing an identity have their own
   * rows, dates, provenance and canonical IRIs.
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
    for (var entry : snapshotInventoryByKey().entrySet()) {
      String key = entry.getKey().isBioPortal() ? entry.getKey().acronym() : entry.getKey().format();
      rows.put(key, entry.getValue());
    }
    return rows;
  }

  /** Source-explicit counterpart of {@link #snapshotInventory()}. */
  public Map<SourceKey, List<InventoryEntry>> snapshotInventoryByKey() throws SQLException {
    Map<SourceKey, List<InventoryEntry>> rows = new LinkedHashMap<>();
    boolean scoped = hasSourceSystemSchema();
    String sql = scoped
        ? """
          SELECT s.*, t.version_id IS NOT NULL AS is_current FROM snapshot s
          LEFT JOIN version_tag t
            ON t.source_system=s.source_system AND t.acronym=s.acronym AND t.version_id=s.version_id AND t.tag='latest'
          ORDER BY s.source_system, s.acronym, is_current DESC, s.released_at DESC, s.ingested_at DESC, s.version_id DESC"""
        : """
          SELECT s.*, t.version_id IS NOT NULL AS is_current FROM snapshot s
          LEFT JOIN version_tag t ON t.acronym=s.acronym AND t.version_id=s.version_id AND t.tag='latest'
          ORDER BY s.acronym, is_current DESC, s.released_at DESC, s.ingested_at DESC, s.version_id DESC""";
    try (Statement st = connection().createStatement();
         ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        SnapshotInfo snapshot = readSnapshot(rs);
        rows.computeIfAbsent(snapshot.sourceKey(), ignored -> new ArrayList<>())
            .add(new InventoryEntry(snapshot, rs.getString("backend"), rs.getBoolean("is_current")));
      }
    }
    return rows;
  }

  /** Retrieval attempts only. Legacy observations and re-extractions do not prove a retrieval. */
  public record Retrieval(String sourceSystem, String acronym, String status, String completedAt,
                          @Nullable String errorType) {
    public Retrieval {
      sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    }

    public Retrieval(String acronym, String status, String completedAt, @Nullable String errorType) {
      this(SourceKey.DEFAULT_SYSTEM, acronym, status, completedAt, errorType);
    }

    public SourceKey sourceKey() {
      return SourceKey.of(sourceSystem, acronym);
    }
  }

  // Instant emits UTC with variable precision. A trailing Z sorts after the decimal point,
  // which would put a whole-second completion ahead of a later fractional second.
  public List<Retrieval> retrievals() throws SQLException {
    List<Retrieval> events = new ArrayList<>();
    boolean scoped = tableHasColumn("ingest_event", "source_system");
    String sql = scoped
        ? """
          SELECT source_system, acronym, status, completed_at, error_type FROM ingest_event
          WHERE kind='ingest' AND completed_at IS NOT NULL ORDER BY rtrim(completed_at, 'Z') DESC, rowid DESC"""
        : """
          SELECT 'bioportal', acronym, status, completed_at, error_type FROM ingest_event
          WHERE kind='ingest' AND completed_at IS NOT NULL ORDER BY rtrim(completed_at, 'Z') DESC, rowid DESC""";
    try (Statement st = connection().createStatement();
         ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        events.add(new Retrieval(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
      }
    }
    return events;
  }

  public List<OntologyInfo> listOntologies() throws SQLException {
    boolean scoped = hasSourceSystemSchema();
    String sql = scoped
        ? "SELECT source_system, acronym, name, source_iri, default_format FROM ontology_source ORDER BY source_system, acronym"
        : "SELECT 'bioportal', acronym, name, source_iri, default_format FROM ontology_source ORDER BY acronym";
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(sql)) {
      List<OntologyInfo> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new OntologyInfo(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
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
   * source). When the ontology is held under several sources (ingested from more than one authority),
   * the newest {@code latest} snapshot among them wins (by release date, then ingest order, then
   * version id, deterministically). This is the resolution the iri re-key enables: identity is the
   * iri, so a lookup spans sources rather than a single source-acronym. Empty when no source of the
   * iri has a current snapshot.
   */
  public Optional<SnapshotInfo> resolveLatestByIri(String iri) throws SQLException {
    boolean scoped = hasSourceSystemSchema();
    String sql = scoped
        ? """
          SELECT s.* FROM version_tag t
          JOIN snapshot s ON s.version_id = t.version_id AND s.source_system = t.source_system AND s.acronym = t.acronym
          JOIN ontology_source os ON os.source_system = t.source_system AND os.acronym = t.acronym
          WHERE os.iri = ? AND t.tag = ?
          ORDER BY s.released_at DESC, s.ingested_at DESC, s.version_id DESC
          LIMIT 1"""
        : """
          SELECT s.* FROM version_tag t
          JOIN snapshot s ON s.version_id = t.version_id AND s.acronym = t.acronym
          JOIN ontology_source os ON os.acronym = t.acronym
          WHERE os.iri = ? AND t.tag = ?
          ORDER BY s.released_at DESC, s.ingested_at DESC, s.version_id DESC
          LIMIT 1""";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, iri);
      ps.setString(2, TAG_LATEST);
      return firstSnapshot(ps);
    }
  }

  public List<SnapshotInfo> listSnapshots(String acronym) throws SQLException {
    return listSnapshots(SourceKey.DEFAULT_SYSTEM, acronym);
  }

  /** Source-explicit counterpart of {@link #listSnapshots(String)}. */
  public List<SnapshotInfo> listSnapshots(@Nullable String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return List.of();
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
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT * FROM snapshot WHERE source_system = ? AND acronym = ? ORDER BY released_at")) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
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
   * A BioPortal ontology's releases, one a release, each at its newest extraction.
   */
  public List<SnapshotInfo> listCurrentSnapshots(String acronym) throws SQLException {
    return listCurrentSnapshots(SourceKey.DEFAULT_SYSTEM, acronym);
  }

  /** Source-explicit counterpart of {@link #listCurrentSnapshots(String)}. */
  public List<SnapshotInfo> listCurrentSnapshots(@Nullable String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return List.of();
      try (PreparedStatement ps = connection().prepareStatement("""
          SELECT * FROM snapshot s
          WHERE s.acronym = ?
            AND NOT EXISTS (
              SELECT 1 FROM snapshot o
              WHERE o.acronym = s.acronym AND o.file_hash = s.file_hash
                AND (o.ingested_at > s.ingested_at
                  OR (o.ingested_at = s.ingested_at AND o.version_id > s.version_id)))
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
    boolean hasCutover = tableExists("snapshot_content_cutover");
    String sql = hasCutover
        ? """
          SELECT * FROM snapshot s
          WHERE s.source_system = ? AND s.acronym = ?
            AND NOT EXISTS (
              SELECT 1 FROM snapshot_content_cutover c
              WHERE c.source_system = s.source_system AND c.acronym = s.acronym AND c.old_version = s.version_id)
            AND NOT EXISTS (
              SELECT 1 FROM snapshot o
              WHERE o.source_system = s.source_system AND o.acronym = s.acronym AND o.file_hash = s.file_hash
                AND NOT EXISTS (
                  SELECT 1 FROM snapshot_content_cutover c2
                  WHERE c2.source_system = o.source_system AND c2.acronym = o.acronym AND c2.old_version = o.version_id)
                AND (o.ingested_at > s.ingested_at
                  OR (o.ingested_at = s.ingested_at AND o.version_id > s.version_id)))
          ORDER BY s.released_at, s.submission_id, s.version_id"""
        : """
          SELECT * FROM snapshot s
          WHERE s.source_system = ? AND s.acronym = ?
            AND NOT EXISTS (
              SELECT 1 FROM snapshot o
              WHERE o.source_system = s.source_system AND o.acronym = s.acronym AND o.file_hash = s.file_hash
                AND (o.ingested_at > s.ingested_at
                  OR (o.ingested_at = s.ingested_at AND o.version_id > s.version_id)))
          ORDER BY s.released_at, s.submission_id, s.version_id""";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, sys);
      ps.setString(2, acronym);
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
   * Whether a BioPortal snapshot has been superseded by a later extraction of the same bytes.
   */
  public boolean isSuperseded(String versionId, String acronym) throws SQLException {
    return isSuperseded(versionId, SourceKey.DEFAULT_SYSTEM, acronym);
  }

  /** Source-explicit counterpart of {@link #isSuperseded(String, String)}. */
  public boolean isSuperseded(String versionId, @Nullable String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return false;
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
    if (contentCutoverTarget(sys, acronym, versionId).isPresent()) {
      return true;
    }
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT EXISTS (
          SELECT 1 FROM snapshot s JOIN snapshot o
            ON o.source_system = s.source_system AND o.acronym = s.acronym AND o.file_hash = s.file_hash
          WHERE s.version_id = ? AND s.source_system = ? AND s.acronym = ?
            AND (o.ingested_at > s.ingested_at
              OR (o.ingested_at = s.ingested_at AND o.version_id > s.version_id)))""")) {
      ps.setString(1, versionId);
      ps.setString(2, sys);
      ps.setString(3, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Ranking signals, authoritative prefixes, and materialized priors
   * ------------------------------------------------------------------------------------------ */

  /** One raw observation for an ontology, kept unmodified so weights can evolve offline. */
  public record OntologySignal(String sourceSystem, String acronym, String authority, String signalKind,
      String period, double value, String fetchedAt) {
    public OntologySignal {
      sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    }

    public OntologySignal(String acronym, String authority, String signalKind, String period,
        double value, String fetchedAt) {
      this(SourceKey.DEFAULT_SYSTEM, acronym, authority, signalKind, period, value, fetchedAt);
    }

    public SourceKey sourceKey() {
      return SourceKey.of(sourceSystem, acronym);
    }
  }

  /** One term-IRI prefix owned by an ontology source, used to distinguish native from imported terms. */
  public record OntologyBasePrefix(String sourceSystem, String acronym, String prefix, String source,
      String updatedAt) {
    public OntologyBasePrefix {
      sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    }

    public OntologyBasePrefix(String acronym, String prefix, String source, String updatedAt) {
      this(SourceKey.DEFAULT_SYSTEM, acronym, prefix, source, updatedAt);
    }

    public SourceKey sourceKey() {
      return SourceKey.of(sourceSystem, acronym);
    }
  }

  /** Materialized query-time prior in {@code [0.0, 1.0]} with an explainable component breakdown. */
  public record OntologyPrior(String sourceSystem, String acronym, double priorScore, boolean retired,
      String componentsJson, String formulaVersion, String computedAt) {
    public OntologyPrior {
      sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    }

    public OntologyPrior(String acronym, double priorScore, boolean retired,
        String componentsJson, String formulaVersion, String computedAt) {
      this(SourceKey.DEFAULT_SYSTEM, acronym, priorScore, retired, componentsJson, formulaVersion, computedAt);
    }

    public SourceKey sourceKey() {
      return SourceKey.of(sourceSystem, acronym);
    }
  }

  /** One collector execution record. Stores only the error class/code, never URLs or keys. */
  public record SignalFetchRun(String id, String authority, String collector, String status,
      int rowsWritten, String startedAt, String completedAt, @Nullable String errorType) {}

  /** Catalog summary per ontology source for offline signal collection and prior computation. */
  public record OntologyRankingMetadata(String sourceSystem, String acronym, @Nullable String iri,
      @Nullable String rawNamespace, String kind, @Nullable String backend, @Nullable Integer classCount,
      @Nullable String releasedAt) {
    public OntologyRankingMetadata {
      sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    }

    public OntologyRankingMetadata(String acronym, @Nullable String iri, @Nullable String rawNamespace,
        String kind, @Nullable String backend, @Nullable Integer classCount, @Nullable String releasedAt) {
      this(SourceKey.DEFAULT_SYSTEM, acronym, iri, rawNamespace, kind, backend, classCount, releasedAt);
    }

    public SourceKey sourceKey() {
      return SourceKey.of(sourceSystem, acronym);
    }
  }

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

    public Optional<OntologyPrior> priorOf(SourceKey key) {
      return Optional.ofNullable(priors.get(key.format()));
    }

    public java.util.Set<String> basePrefixesOf(SourceKey key) {
      return basePrefixes.getOrDefault(key.format(), java.util.Set.of());
    }

    public @Nullable OntologySizeStats sizeStatsOf(SourceKey key) {
      return sizeStats.get(key.format());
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
          INSERT INTO ontology_signal(source_system, acronym, authority, signal_kind, period, value, fetched_at)
          VALUES (?, ?, ?, ?, ?, ?, ?)
          ON CONFLICT(source_system, acronym, authority, signal_kind, period) DO UPDATE SET
            value = excluded.value,
            fetched_at = excluded.fetched_at""")) {
        for (OntologySignal s : signals) {
          ps.setString(1, s.sourceSystem());
          ps.setString(2, s.acronym());
          ps.setString(3, s.authority());
          ps.setString(4, s.signalKind());
          ps.setString(5, s.period());
          ps.setDouble(6, s.value());
          ps.setString(7, s.fetchedAt());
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
    boolean scoped = tableHasColumn("ontology_signal", "source_system");
    StringBuilder sql = new StringBuilder(scoped
        ? "SELECT source_system, acronym, authority, signal_kind, period, value, fetched_at FROM ontology_signal WHERE 1=1"
        : "SELECT 'bioportal', acronym, authority, signal_kind, period, value, fetched_at FROM ontology_signal WHERE 1=1");
    List<String> params = new ArrayList<>();
    if (authority != null) {
      sql.append(" AND authority = ?");
      params.add(authority);
    }
    if (signalKind != null) {
      sql.append(" AND signal_kind = ?");
      params.add(signalKind);
    }
    sql.append(scoped
        ? " ORDER BY source_system, acronym, authority, signal_kind, period"
        : " ORDER BY acronym, authority, signal_kind, period");
    try (PreparedStatement ps = connection().prepareStatement(sql.toString())) {
      for (int i = 0; i < params.size(); i++) {
        ps.setString(i + 1, params.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        List<OntologySignal> out = new ArrayList<>();
        while (rs.next()) {
          out.add(new OntologySignal(rs.getString(1), rs.getString(2), rs.getString(3),
              rs.getString(4), rs.getString(5), rs.getDouble(6), rs.getString(7)));
        }
        return out;
      }
    }
  }

  /** Current evidence from one publisher, excluding inferred snapshot prefixes. */
  public List<OntologyBasePrefix> loadBasePrefixes(String source) throws SQLException {
    boolean scoped = tableHasColumn("ontology_base_prefix", "source_system");
    String sql = scoped
        ? "SELECT source_system, acronym, prefix, updated_at FROM ontology_base_prefix WHERE source = ?"
        : "SELECT 'bioportal', acronym, prefix, updated_at FROM ontology_base_prefix WHERE source = ?";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, source);
      try (ResultSet rs = ps.executeQuery()) {
        List<OntologyBasePrefix> rows = new ArrayList<>();
        while (rs.next()) {
          rows.add(new OntologyBasePrefix(rs.getString(1), rs.getString(2), rs.getString(3), source, rs.getString(4)));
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
            INSERT INTO ontology_base_prefix(source_system, acronym, prefix, source, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(source_system, acronym, prefix) DO UPDATE SET
              source = excluded.source,
              updated_at = excluded.updated_at""")) {
          for (OntologyBasePrefix p : prefixes) {
            ins.setString(1, p.sourceSystem());
            ins.setString(2, p.acronym());
            ins.setString(3, p.prefix());
            ins.setString(4, source);
            ins.setString(5, p.updatedAt());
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
          INSERT INTO ontology_prior(source_system, acronym, prior_score, retired, components_json, formula_version, computed_at)
          VALUES (?, ?, ?, ?, ?, ?, ?)
          ON CONFLICT(source_system, acronym) DO UPDATE SET
            prior_score = excluded.prior_score,
            retired = excluded.retired,
            components_json = excluded.components_json,
            formula_version = excluded.formula_version,
            computed_at = excluded.computed_at""")) {
        for (OntologyPrior p : priors) {
          ps.setString(1, p.sourceSystem());
          ps.setString(2, p.acronym());
          ps.setDouble(3, p.priorScore());
          ps.setInt(4, p.retired() ? 1 : 0);
          ps.setString(5, p.componentsJson());
          ps.setString(6, p.formulaVersion());
          ps.setString(7, p.computedAt());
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
      boolean priorScoped = tableHasColumn("ontology_prior", "source_system");
      String sql = priorScoped
          ? """
            SELECT source_system, acronym, prior_score, retired, components_json, formula_version, computed_at
            FROM ontology_prior ORDER BY source_system, acronym"""
          : """
            SELECT 'bioportal', acronym, prior_score, retired, components_json, formula_version, computed_at
            FROM ontology_prior ORDER BY acronym""";
      try (Statement s = connection().createStatement();
           ResultSet rs = s.executeQuery(sql)) {
        while (rs.next()) {
          OntologyPrior p = new OntologyPrior(rs.getString(1), rs.getString(2), rs.getDouble(3),
              rs.getInt(4) != 0, rs.getString(5), rs.getString(6), rs.getString(7));
          priors.put(p.sourceKey().format(), p);
          if (latestComputedAt == null || p.computedAt().compareTo(latestComputedAt) > 0) {
            latestComputedAt = p.computedAt();
            formulaVersion = p.formulaVersion();
          }
        }
      }
    }
    java.util.Map<String, java.util.Set<String>> prefixes = new java.util.LinkedHashMap<>();
    if (hasPrefixes) {
      boolean prefScoped = tableHasColumn("ontology_base_prefix", "source_system");
      String sql = prefScoped
          ? "SELECT source_system, acronym, prefix FROM ontology_base_prefix ORDER BY source_system, acronym, prefix"
          : "SELECT 'bioportal', acronym, prefix FROM ontology_base_prefix ORDER BY acronym, prefix";
      try (Statement s = connection().createStatement();
           ResultSet rs = s.executeQuery(sql)) {
        while (rs.next()) {
          String key = SourceKey.of(rs.getString(1), rs.getString(2)).format();
          prefixes.computeIfAbsent(key, k -> new java.util.LinkedHashSet<>()).add(rs.getString(3));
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
      boolean sigScoped = tableHasColumn("ontology_signal", "source_system");
      String sql = sigScoped
          ? """
            SELECT source_system, acronym, signal_kind, value
            FROM ontology_signal
            WHERE authority = 'local' AND period = ''
              AND signal_kind IN ('snapshot_class_count', 'snapshot_native_count')"""
          : """
            SELECT 'bioportal', acronym, signal_kind, value
            FROM ontology_signal
            WHERE authority = 'local' AND period = ''
              AND signal_kind IN ('snapshot_class_count', 'snapshot_native_count')""";
      java.util.Map<String, Integer> classCounts = new java.util.LinkedHashMap<>();
      java.util.Map<String, Integer> nativeCounts = new java.util.LinkedHashMap<>();
      try (Statement s = connection().createStatement();
           ResultSet rs = s.executeQuery(sql)) {
        while (rs.next()) {
          String key = SourceKey.of(rs.getString(1), rs.getString(2)).format();
          String kind = rs.getString(3);
          int val = (int) Math.round(rs.getDouble(4));
          if ("snapshot_class_count".equals(kind)) {
            classCounts.put(key, val);
          } else {
            nativeCounts.put(key, val);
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
    boolean scoped = hasSourceSystemSchema();
    String sql = scoped
        ? """
          SELECT os.source_system, os.acronym, os.iri, os.raw_namespace, os.kind, s.backend, s.class_count, s.released_at
          FROM ontology_source os
          LEFT JOIN version_tag vt ON vt.source_system = os.source_system AND vt.acronym = os.acronym AND vt.tag = 'latest'
          LEFT JOIN snapshot s ON s.source_system = vt.source_system AND s.acronym = vt.acronym AND s.version_id = vt.version_id
          ORDER BY os.source_system, os.acronym"""
        : """
          SELECT 'bioportal', os.acronym, os.iri, os.raw_namespace, os.kind, s.backend, s.class_count, s.released_at
          FROM ontology_source os
          LEFT JOIN version_tag vt ON vt.acronym = os.acronym AND vt.tag = 'latest'
          LEFT JOIN snapshot s ON s.acronym = vt.acronym AND s.version_id = vt.version_id
          ORDER BY os.acronym""";
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(sql)) {
      List<OntologyRankingMetadata> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new OntologyRankingMetadata(rs.getString(1), rs.getString(2), rs.getString(3),
            rs.getString(4), rs.getString(5), rs.getString(6), getNullableInt(rs, "class_count"), rs.getString(8)));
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
    String sourceSystem = hasSourceSystemSchema() ? rs.getString("source_system") : SourceKey.DEFAULT_SYSTEM;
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
        rs.getString("license_tier"),
        sourceSystem);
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
