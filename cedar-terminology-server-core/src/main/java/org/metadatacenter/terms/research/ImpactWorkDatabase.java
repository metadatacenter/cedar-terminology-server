package org.metadatacenter.terms.research;

import org.jspecify.annotations.Nullable;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Manages the disk-backed staging {@code evidence.sqlite} and transient {@code scratch.sqlite}
 * databases under bounded memory, disk, timeout, and cancellation controls.
 */
final class ImpactWorkDatabase implements AutoCloseable {
  static final int EVIDENCE_SCHEMA_VERSION = 1;
  static final String ENGINE_VERSION = "1.0.0";

  private final Path stageDir;
  private final Path scratchDir;
  private final Path evidencePath;
  private final ImpactLimits limits;
  private final ImpactLimits.CancellationToken cancellation;
  private final long deadlineNanos;

  private final Connection evidenceConn;
  private final Connection scratchConn;

  private final PreparedStatement insertTermStmt;
  private final PreparedStatement selectTermIdStmt;
  private final PreparedStatement selectTermIriStmt;
  private final PreparedStatement insertWitnessStmt;

  private final LinkedHashMap<String, Long> termLru;
  private final MessageDigest pathDigest = ResearchJson.newSha256();

  private long peakTempBytes = 0L;
  private int pendingEvidenceOps = 0;
  private boolean attachedSnapshot = false;

  private ImpactWorkDatabase(
      Path stageDir,
      Path scratchDir,
      Path evidencePath,
      ImpactLimits limits,
      ImpactLimits.CancellationToken cancellation,
      Connection evidenceConn,
      Connection scratchConn
  ) throws SQLException {
    this.stageDir = stageDir;
    this.scratchDir = scratchDir;
    this.evidencePath = evidencePath;
    this.limits = limits;
    this.cancellation = cancellation;
    this.deadlineNanos = System.nanoTime() + Math.min(limits.timeoutMillis(), Long.MAX_VALUE / 2_000_000L) * 1_000_000L;
    this.evidenceConn = evidenceConn;
    this.scratchConn = scratchConn;

    final int lruCap = 4096;
    this.termLru = new LinkedHashMap<>(lruCap + 1, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
        return size() > lruCap;
      }
    };

    initEvidenceSchema(evidenceConn);
    initScratchSchema(scratchConn);

    this.evidenceConn.setAutoCommit(false);
    this.scratchConn.setAutoCommit(false);

    this.insertTermStmt = evidenceConn.prepareStatement("INSERT OR IGNORE INTO term_dict(iri) VALUES (?)");
    this.selectTermIdStmt = evidenceConn.prepareStatement("SELECT tid FROM term_dict WHERE iri = ?");
    this.selectTermIriStmt = evidenceConn.prepareStatement("SELECT iri FROM term_dict WHERE tid = ?");
    this.insertWitnessStmt = evidenceConn.prepareStatement(
        "INSERT OR REPLACE INTO witness("
            + "side, source_id, tid, parent_tid, depth, included, masked_by_delete, "
            + "pref_label, obsolete, replaced_by, path_hash) "
            + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?)");
  }

  static ImpactWorkDatabase create(
      Path stageDir,
      Path scratchDir,
      ImpactLimits limits,
      ImpactLimits.CancellationToken cancellation
  ) throws IOException, SQLException {
    Files.createDirectories(stageDir);
    Files.createDirectories(scratchDir);
    ResearchJson.setOwnerOnlyDir(stageDir);
    ResearchJson.setOwnerOnlyDir(scratchDir);

    Path evidencePath = stageDir.resolve("evidence.sqlite");
    Path scratchPath = scratchDir.resolve("scratch.sqlite");

    Connection ev = openWritable(evidencePath, limits.sqliteCacheKib());
    Connection sc = null;
    try {
      sc = openWritable(scratchPath, limits.sqliteCacheKib());
      return new ImpactWorkDatabase(stageDir, scratchDir, evidencePath, limits, cancellation, ev, sc);
    } catch (SQLException | RuntimeException e) {
      if (sc != null) try { sc.close(); } catch (SQLException ignored) {}
      try { ev.close(); } catch (SQLException ignored) {}
      throw e;
    }
  }

  private static Connection openWritable(Path dbPath, int cacheKib) throws SQLException {
    SQLiteConfig cfg = new SQLiteConfig();
    cfg.setOpenMode(SQLiteOpenMode.READWRITE);
    cfg.setOpenMode(SQLiteOpenMode.CREATE);
    cfg.setOpenMode(SQLiteOpenMode.OPEN_URI);
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath().normalize(), cfg.toProperties());
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA journal_mode = OFF");
      st.execute("PRAGMA synchronous = OFF");
      st.execute("PRAGMA locking_mode = EXCLUSIVE");
      st.execute("PRAGMA temp_store = FILE");
      st.execute("PRAGMA cache_size = -" + cacheKib);
    }
    return conn;
  }

  private static void initEvidenceSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.executeUpdate("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)");
      st.executeUpdate("""
          CREATE TABLE source_spec (
            side TEXT NOT NULL,
            source_id INTEGER NOT NULL,
            kind TEXT NOT NULL,
            ordinal INTEGER NOT NULL,
            acronym TEXT NOT NULL,
            declared TEXT,
            binding TEXT NOT NULL,
            resolved TEXT,
            target TEXT NOT NULL,
            max_depth INTEGER NOT NULL,
            status TEXT NOT NULL,
            member_count INTEGER,
            sqlite_sha256 TEXT,
            source_file_hash TEXT,
            PRIMARY KEY (side, source_id)
          ) WITHOUT ROWID""");
      st.executeUpdate("""
          CREATE TABLE side_diagnostic (
            side TEXT NOT NULL,
            seq INTEGER NOT NULL,
            severity TEXT NOT NULL,
            message TEXT NOT NULL,
            PRIMARY KEY (side, seq)
          ) WITHOUT ROWID""");
      st.executeUpdate("""
          CREATE TABLE term_dict (
            tid INTEGER PRIMARY KEY,
            iri TEXT NOT NULL UNIQUE
          )""");
      st.executeUpdate("""
          CREATE TABLE witness (
            side TEXT NOT NULL,
            source_id INTEGER NOT NULL,
            tid INTEGER NOT NULL,
            parent_tid INTEGER,
            depth INTEGER NOT NULL,
            included INTEGER NOT NULL,
            masked_by_delete INTEGER NOT NULL DEFAULT 0,
            pref_label TEXT,
            obsolete INTEGER NOT NULL DEFAULT 0,
            replaced_by TEXT,
            path_hash BLOB NOT NULL,
            PRIMARY KEY (side, source_id, tid)
          ) WITHOUT ROWID""");
      st.executeUpdate("""
          CREATE TABLE source_root (
            side TEXT NOT NULL,
            source_id INTEGER NOT NULL,
            tid INTEGER NOT NULL,
            kind TEXT NOT NULL,
            excluded_by_policy INTEGER NOT NULL,
            PRIMARY KEY (side, source_id)
          ) WITHOUT ROWID""");
      st.executeUpdate("""
          CREATE TABLE action_effect (
            side TEXT NOT NULL,
            tid INTEGER NOT NULL,
            effective_action TEXT NOT NULL,
            action_index INTEGER NOT NULL,
            source_acronym TEXT NOT NULL,
            masked_witness_count INTEGER NOT NULL DEFAULT 0,
            moved_absent INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (side, tid)
          ) WITHOUT ROWID""");
      st.executeUpdate("""
          CREATE TABLE member_diff (
            tid INTEGER PRIMARY KEY,
            membership TEXT NOT NULL,
            cause TEXT NOT NULL,
            label_changed INTEGER NOT NULL DEFAULT 0,
            path_changed INTEGER NOT NULL DEFAULT 0,
            metadata_changed INTEGER NOT NULL DEFAULT 0,
            retained_alt_source INTEGER NOT NULL DEFAULT 0,
            before_label TEXT,
            after_label TEXT,
            before_obsolete INTEGER,
            after_obsolete INTEGER,
            before_replaced_by TEXT,
            after_replaced_by TEXT,
            opposite_presence_json TEXT,
            route_detail_json TEXT
          )""");
      st.executeUpdate("""
          CREATE TABLE diff_category (
            category TEXT NOT NULL,
            iri TEXT NOT NULL,
            tid INTEGER NOT NULL,
            PRIMARY KEY (category, iri)
          ) WITHOUT ROWID""");
      st.executeUpdate("""
          CREATE TABLE probe_result (
            iri TEXT PRIMARY KEY,
            before_decision TEXT,
            before_reason TEXT,
            before_verification_json TEXT,
            after_decision TEXT,
            after_reason TEXT,
            after_verification_json TEXT,
            is_default INTEGER NOT NULL DEFAULT 0
          )""");
      st.executeUpdate("""
          CREATE TABLE obs_code_summary (
            field_key TEXT NOT NULL,
            iri TEXT NOT NULL,
            state TEXT NOT NULL,
            occurrences INTEGER NOT NULL,
            distinct_records INTEGER NOT NULL,
            PRIMARY KEY (field_key, iri, state)
          ) WITHOUT ROWID""");
      st.executeUpdate("""
          CREATE TABLE obs_field_summary (
            field_key TEXT PRIMARY KEY,
            summary_json TEXT NOT NULL
          )""");
    }
  }

  private static void initScratchSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.executeUpdate("""
          CREATE TABLE bfs_seen (
            concept_id INTEGER PRIMARY KEY,
            tid INTEGER NOT NULL,
            parent_cid INTEGER,
            depth INTEGER NOT NULL,
            discover_seq INTEGER NOT NULL,
            path_hash BLOB NOT NULL
          )""");
      st.executeUpdate("""
          CREATE TABLE bfs_f0 (
            discover_seq INTEGER PRIMARY KEY,
            concept_id INTEGER NOT NULL,
            tid INTEGER NOT NULL,
            path_hash BLOB NOT NULL
          )""");
      st.executeUpdate("""
          CREATE TABLE bfs_f1 (
            discover_seq INTEGER PRIMARY KEY,
            concept_id INTEGER NOT NULL,
            tid INTEGER NOT NULL,
            path_hash BLOB NOT NULL
          )""");
    }
  }

  Connection evidenceConn() { return evidenceConn; }
  Connection scratchConn() { return scratchConn; }
  Path evidencePath() { return evidencePath; }
  ImpactLimits limits() { return limits; }
  ImpactLimits.CancellationToken cancellation() { return cancellation; }
  long peakTempBytes() { return peakTempBytes; }

  void checkSafeguards() {
    cancellation.checkCancelled();
    if (System.nanoTime() > deadlineNanos) {
      throw new ImpactLimits.ResourceLimitException("timeout",
          "Comparison exceeded configured timeout (" + limits.timeoutMillis() + " ms)");
    }
  }

  void checkDiskBudget() {
    checkDiskBudget(0);
  }

  void checkDiskBudget(long extraBytes) {
    checkSafeguards();
    long bytes = measureDirBytes(stageDir) + measureDirBytes(scratchDir) + extraBytes;
    if (bytes > peakTempBytes) {
      peakTempBytes = bytes;
    }
    if (bytes > limits.maxTempBytes()) {
      throw new ImpactLimits.ResourceLimitException("maxTempBytes",
          "Temporary and evidence disk usage exceeded limit (" + limits.maxTempBytes() + " bytes)");
    }
  }

  private static long measureDirBytes(Path dir) {
    if (!Files.exists(dir)) return 0L;
    long total = 0L;
    try (var stream = Files.list(dir)) {
      for (Path p : stream.toList()) {
        if (Files.isRegularFile(p)) {
          total += Files.size(p);
        }
      }
    } catch (IOException e) {
      throw new ImpactLimits.OperationalFailureException("Cannot verify comparison disk budget", e);
    }
    return total;
  }

  void attachReadOnlySnapshot(Path snapshotPath) throws SQLException {
    detachSnapshot();
    scratchConn.commit();
    scratchConn.setAutoCommit(true);
    String uri = ResearchJson.readOnlySqliteUri(snapshotPath);
    try (PreparedStatement ps = scratchConn.prepareStatement("ATTACH DATABASE ? AS snap")) {
      ps.setString(1, uri);
      ps.execute();
    }
    attachedSnapshot = true;
    scratchConn.setAutoCommit(false);
  }

  void detachSnapshot() throws SQLException {
    if (!attachedSnapshot) return;
    scratchConn.commit();
    scratchConn.setAutoCommit(true);
    try (Statement st = scratchConn.createStatement()) {
      st.execute("DETACH DATABASE snap");
    } finally {
      attachedSnapshot = false;
      scratchConn.setAutoCommit(false);
    }
  }

  void resetBfsTables() throws SQLException {
    try (Statement st = scratchConn.createStatement()) {
      st.executeUpdate("DELETE FROM bfs_seen");
      st.executeUpdate("DELETE FROM bfs_f0");
      st.executeUpdate("DELETE FROM bfs_f1");
    }
    scratchConn.commit();
  }

  long internTerm(String iri) throws SQLException {
    Long cached = termLru.get(iri);
    if (cached != null) return cached;
    insertTermStmt.setString(1, iri);
    insertTermStmt.executeUpdate();
    selectTermIdStmt.setString(1, iri);
    try (ResultSet rs = selectTermIdStmt.executeQuery()) {
      if (!rs.next()) throw new SQLException("Failed to intern IRI in term_dict");
      long tid = rs.getLong(1);
      termLru.put(iri, tid);
      return tid;
    }
  }

  @Nullable Long lookupTermId(String iri) throws SQLException {
    Long cached = termLru.get(iri);
    if (cached != null) return cached;
    selectTermIdStmt.setString(1, iri);
    try (ResultSet rs = selectTermIdStmt.executeQuery()) {
      if (!rs.next()) return null;
      long tid = rs.getLong(1);
      termLru.put(iri, tid);
      return tid;
    }
  }

  String lookupTermIri(long tid) throws SQLException {
    selectTermIriStmt.setLong(1, tid);
    try (ResultSet rs = selectTermIriStmt.executeQuery()) {
      if (!rs.next()) throw new SQLException("Missing term_dict row for tid=" + tid);
      return rs.getString(1);
    }
  }

  void putWitness(
      String side,
      int sourceId,
      long tid,
      @Nullable Long parentTid,
      int depth,
      boolean included,
      @Nullable String prefLabel,
      boolean obsolete,
      @Nullable String replacedBy,
      byte[] pathHash
  ) throws SQLException {
    insertWitnessStmt.setString(1, side);
    insertWitnessStmt.setInt(2, sourceId);
    insertWitnessStmt.setLong(3, tid);
    if (parentTid == null) insertWitnessStmt.setNull(4, java.sql.Types.BIGINT);
    else insertWitnessStmt.setLong(4, parentTid);
    insertWitnessStmt.setInt(5, depth);
    insertWitnessStmt.setInt(6, included ? 1 : 0);
    if (prefLabel == null) insertWitnessStmt.setNull(7, java.sql.Types.VARCHAR);
    else insertWitnessStmt.setString(7, prefLabel);
    insertWitnessStmt.setInt(8, obsolete ? 1 : 0);
    if (replacedBy == null) insertWitnessStmt.setNull(9, java.sql.Types.VARCHAR);
    else insertWitnessStmt.setString(9, replacedBy);
    insertWitnessStmt.setBytes(10, pathHash);
    insertWitnessStmt.executeUpdate();
    if (++pendingEvidenceOps >= limits.batchSize()) {
      commitEvidence();
      checkDiskBudget();
    }
  }

  void commitEvidence() throws SQLException {
    evidenceConn.commit();
    pendingEvidenceOps = 0;
  }

  byte[] chainedPathHash(byte @Nullable [] parentHash, String iri) {
    pathDigest.reset();
    if (parentHash != null) {
      pathDigest.update((byte) 1);
      pathDigest.update(parentHash);
    } else {
      pathDigest.update((byte) 0);
    }
    byte[] utf8 = iri.getBytes(StandardCharsets.UTF_8);
    pathDigest.update(ByteBuffer.allocate(4).putInt(utf8.length).array());
    pathDigest.update(utf8);
    return pathDigest.digest();
  }

  void putMeta(String key, String value) throws SQLException {
    try (PreparedStatement ps = evidenceConn.prepareStatement(
        "INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)")) {
      ps.setString(1, key);
      ps.setString(2, value);
      ps.executeUpdate();
    }
  }

  void createDiffIndexes() throws SQLException {
    evidenceConn.commit();
    try (Statement st = evidenceConn.createStatement()) {
      st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_witness_tid_side ON witness(tid, side, source_id)");
      st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_witness_active ON witness(tid, side, source_id) WHERE included = 1 AND masked_by_delete = 0");
      st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_source_root_tid ON source_root(tid, side)");
      st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_obs_code_iri ON obs_code_summary(iri, field_key)");
    }
    evidenceConn.commit();
  }

  void finalizeEvidence() throws SQLException, IOException {
    commitEvidence();
    try (Statement st = evidenceConn.createStatement()) {
      st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_member_diff_membership ON member_diff(membership, tid)");
      st.executeUpdate("ANALYZE");
    }
    evidenceConn.commit();
    evidenceConn.setAutoCommit(true);
    try (Statement st = evidenceConn.createStatement()) {
      st.execute("PRAGMA locking_mode = NORMAL");
      st.execute("PRAGMA journal_mode = DELETE");
      st.execute("PRAGMA synchronous = NORMAL");
      try (ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
        if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
          throw new ImpactLimits.OperationalFailureException("Evidence database failed SQLite integrity check");
        }
      }
    }
    checkDiskBudget();
  }

  /** Reconstructs the deterministic shortest witness path on demand from compact parent pointers. */
  List<String> reconstructPath(PreparedStatement lookupStmt, String side, int sourceId, long tid) throws SQLException {
    List<String> reversed = new ArrayList<>();
    Long cur = tid;
    int guard = limits.maxPathDepth() + 16;
    while (cur != null && guard-- > 0) {
      lookupStmt.setString(1, side);
      lookupStmt.setInt(2, sourceId);
      lookupStmt.setLong(3, cur);
      try (ResultSet rs = lookupStmt.executeQuery()) {
        if (!rs.next()) break;
        reversed.add(rs.getString(1));
        long p = rs.getLong(2);
        cur = rs.wasNull() ? null : p;
      }
    }
    Collections.reverse(reversed);
    return reversed;
  }

  @Override
  public void close() {
    try { detachSnapshot(); } catch (SQLException ignored) {}
    try { insertTermStmt.close(); } catch (SQLException ignored) {}
    try { selectTermIdStmt.close(); } catch (SQLException ignored) {}
    try { selectTermIriStmt.close(); } catch (SQLException ignored) {}
    try { insertWitnessStmt.close(); } catch (SQLException ignored) {}
    try { scratchConn.close(); } catch (SQLException ignored) {}
    try { evidenceConn.close(); } catch (SQLException ignored) {}
  }

  /**
   * Run-scoped disk-backed cache storing completed per-source witness trees keyed by
   * {@code sha256(sqliteSha256, kind, target, maxDepth, includeRoot, maxPathDepth)}.
   * Scoped strictly to a single replay session and deleted on close so nothing leaks across runs.
   */
  static final class SharedSourceCache implements AutoCloseable {
    private final Path dbPath;
    private final Connection conn;
    private long hits = 0L;
    private long misses = 0L;

    private SharedSourceCache(Path dbPath, Connection conn) {
      this.dbPath = dbPath;
      this.conn = conn;
    }

    static SharedSourceCache create(Path dbPath, int cacheKib) throws SQLException, IOException {
      Connection c = openWritable(dbPath, cacheKib);
      try (Statement st = c.createStatement()) {
        st.executeUpdate("CREATE TABLE cache_entry (cache_key TEXT PRIMARY KEY)");
        st.executeUpdate("""
            CREATE TABLE cache_witness (
              cache_key TEXT NOT NULL,
              seq INTEGER NOT NULL,
              iri TEXT NOT NULL,
              parent_iri TEXT,
              depth INTEGER NOT NULL,
              included INTEGER NOT NULL,
              pref_label TEXT,
              obsolete INTEGER NOT NULL,
              replaced_by TEXT,
              path_hash BLOB NOT NULL,
              PRIMARY KEY (cache_key, seq)
            ) WITHOUT ROWID""");
        st.executeUpdate("""
            CREATE TABLE cache_warning (
              cache_key TEXT NOT NULL,
              seq INTEGER NOT NULL,
              message TEXT NOT NULL,
              PRIMARY KEY (cache_key, seq)
            ) WITHOUT ROWID""");
      }
      c.setAutoCommit(false);
      ResearchJson.setOwnerOnlyFile(dbPath);
      return new SharedSourceCache(dbPath, c);
    }

    long hits() { return hits; }
    long misses() { return misses; }

    /** Replays a previously verified complete traversal into {@code work}; returns null on cache miss. */
    @Nullable Long tryReplay(
        String cacheKey,
        ImpactWorkDatabase work,
        String side,
        int sourceId,
        List<String> warnings,
        long[] witnessCounter
    ) throws SQLException {
      try (PreparedStatement check = conn.prepareStatement("SELECT 1 FROM cache_entry WHERE cache_key = ?")) {
        check.setString(1, cacheKey);
        try (ResultSet rs = check.executeQuery()) {
          if (!rs.next()) {
            misses++;
            return null;
          }
        }
      }
      hits++;
      long sourceMembers = 0L;
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT iri, parent_iri, depth, included, pref_label, obsolete, replaced_by, path_hash "
              + "FROM cache_witness WHERE cache_key = ? ORDER BY seq ASC")) {
        ps.setString(1, cacheKey);
        try (ResultSet rs = ps.executeQuery()) {
          long tick = 0L;
          while (rs.next()) {
            if ((tick++ & 511L) == 0L) work.checkSafeguards();
            String iri = rs.getString(1);
            String parentIri = rs.getString(2);
            int depth = rs.getInt(3);
            boolean included = rs.getInt(4) != 0;
            String label = rs.getString(5);
            boolean obsolete = rs.getInt(6) != 0;
            String replacedBy = rs.getString(7);
            byte[] hash = rs.getBytes(8);
            if (included) {
              if (++witnessCounter[0] > work.limits().maxMembers()) {
                throw new LargeBranchImpactEngine.ExpansionBoundReached(
                    "Expansion limit reached: maxMembers (" + work.limits().maxMembers() + ")");
              }
              sourceMembers++;
            }
            long tid = work.internTerm(iri);
            Long parentTid = parentIri == null ? null : work.internTerm(parentIri);
            work.putWitness(side, sourceId, tid, parentTid, depth, included, label, obsolete, replacedBy, hash);
          }
        }
      }
      try (PreparedStatement wps = conn.prepareStatement(
          "SELECT message FROM cache_warning WHERE cache_key = ? ORDER BY seq ASC")) {
        wps.setString(1, cacheKey);
        try (ResultSet rs = wps.executeQuery()) {
          while (rs.next() && warnings.size() < work.limits().maxCycleWarnings()) {
            warnings.add(rs.getString(1));
          }
        }
      }
      return sourceMembers;
    }

    /** Records a completed source traversal (never partial or limit-hit). */
    void recordFromWork(
        String cacheKey,
        ImpactWorkDatabase work,
        String side,
        int sourceId,
        List<String> cycleWarnings
    ) throws SQLException {
      try (PreparedStatement insEntry = conn.prepareStatement("INSERT OR IGNORE INTO cache_entry(cache_key) VALUES (?)");
           PreparedStatement insW = conn.prepareStatement(
               "INSERT INTO cache_witness(cache_key, seq, iri, parent_iri, depth, included, pref_label, obsolete, replaced_by, path_hash) "
                   + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
           PreparedStatement insWarn = conn.prepareStatement(
               "INSERT INTO cache_warning(cache_key, seq, message) VALUES (?, ?, ?)");
           PreparedStatement readWork = work.evidenceConn().prepareStatement("""
               SELECT t.iri, p.iri, w.depth, w.included, w.pref_label, w.obsolete, w.replaced_by, w.path_hash
               FROM witness w
               JOIN term_dict t ON t.tid = w.tid
               LEFT JOIN term_dict p ON p.tid = w.parent_tid
               WHERE w.side = ? AND w.source_id = ?
               ORDER BY w.depth ASC, t.iri COLLATE BINARY ASC""")) {
        insEntry.setString(1, cacheKey);
        if (insEntry.executeUpdate() == 0) return;

        readWork.setString(1, side);
        readWork.setInt(2, sourceId);
        long seq = 0L;
        try (ResultSet rs = readWork.executeQuery()) {
          while (rs.next()) {
            insW.setString(1, cacheKey);
            insW.setLong(2, seq++);
            insW.setString(3, rs.getString(1));
            insW.setString(4, rs.getString(2));
            insW.setInt(5, rs.getInt(3));
            insW.setInt(6, rs.getInt(4));
            insW.setString(7, rs.getString(5));
            insW.setInt(8, rs.getInt(6));
            insW.setString(9, rs.getString(7));
            insW.setBytes(10, rs.getBytes(8));
            insW.executeUpdate();
            if (seq % work.limits().batchSize() == 0) {
              work.checkSafeguards();
              if (dbPath.toFile().length() > work.limits().maxTempBytes()) {
                // The cache is optional. Drop an oversized entry, never replay a partial tree.
                conn.rollback();
                return;
              }
            }
          }
        }
        int wSeq = 0;
        for (String msg : cycleWarnings) {
          insWarn.setString(1, cacheKey);
          insWarn.setInt(2, wSeq++);
          insWarn.setString(3, msg);
          insWarn.executeUpdate();
        }
        conn.commit();
      }
    }

    @Override
    public void close() {
      try { conn.close(); } catch (SQLException ignored) {}
      try { Files.deleteIfExists(dbPath); } catch (IOException ignored) {}
    }
  }
}
