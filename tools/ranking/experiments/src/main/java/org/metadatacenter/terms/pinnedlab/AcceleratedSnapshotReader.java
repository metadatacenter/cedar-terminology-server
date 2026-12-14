package org.metadatacenter.terms.pinnedlab;

import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.StoreOracleBridge;
import org.sqlite.SQLiteOpenMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Thread-safe, strictly read-only snapshot reader that executes one of the three external
 * short-query acceleration strategies ({@link StrategyKind#NARROW_GRAM_POSTINGS},
 * {@link StrategyKind#COMPACT_PREFIX}, {@link StrategyKind#HYBRID_TIERED}) with exact baseline SQL
 * rechecks and automatic safe fallback to unmodified snapshot scans whenever the auxiliary index is
 * missing, unverified, stale, corrupted, mismatched, or non-selective.
 */
public final class AcceleratedSnapshotReader implements AutoCloseable {

  private static final Pattern ASCII_RUN = Pattern.compile("[A-Za-z0-9]{3,}");
  private static final Pattern SHORT_ASCII_WORD = Pattern.compile("[A-Za-z0-9]{1,2}");
  private static final int READ_CONNECTION_LIMIT = 16;

  private static final String DIRECT_EDGE =
      "(e.source_pred IS NOT '" + SnapshotStore.GENUS_PREDICATE + "' OR NOT EXISTS ("
          + "SELECT 1 FROM edge o "
          + "JOIN closure up ON up.descendant_id = o.parent_id AND up.ancestor_id = e.parent_id "
          + "WHERE o.child_id = e.child_id AND o.parent_id <> e.parent_id "
          + "AND NOT EXISTS (SELECT 1 FROM closure cy "
          + "WHERE cy.ancestor_id = e.child_id AND cy.descendant_id = o.parent_id)))";

  private static final Executor VERIFIER = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
      new LinkedBlockingQueue<>(), job -> {
        Thread t = new Thread(job, "pinned-aux-verifier");
        t.setDaemon(true);
        return t;
      });

  public record ExecutionTrace(
      StrategyKind strategy,
      String planPath,
      boolean auxVerified,
      String auxStatus,
      boolean preferredOnly,
      int candidatesEvaluated,
      long totalConcepts,
      List<String> explainPlan
  ) {}

  public record SearchExecution(SnapshotStore.LabelMatches matches, ExecutionTrace trace) {}

  private final Path snapshotFile;
  private final Path auxFile;
  private final AuxIdentity expectedIdentity;
  private final AuxBuildConfig config;
  private final String readOnlyUrl;

  private final Connection sharedConnection;
  private final AtomicInteger createdConnections = new AtomicInteger(1);
  private final List<Connection> openedConnections = new CopyOnWriteArrayList<>();
  private final ThreadLocal<Connection> perThread = new ThreadLocal<>();
  private final Map<Connection, Thread> owners = new ConcurrentHashMap<>();
  private volatile boolean closed;

  // Auxiliary verification & per-connection ATTACH state (mirrors SnapshotLabelIndex safety model)
  private final Map<Connection, Integer> attachedDataVersions = new HashMap<>();
  private CompletableFuture<PinnedAuxIndex.VerificationResult> verificationFuture;
  private PinnedAuxIndex.VerificationResult verified;
  private boolean auxDisabled;
  private String auxStatus = "pending";
  private volatile Boolean cachedHasLabelTable;
  private volatile long cachedConceptCount = -1;

  private AcceleratedSnapshotReader(Path snapshotFile, Path auxFile, AuxIdentity expectedIdentity,
                                    AuxBuildConfig config, boolean verifyAsync) throws SQLException {
    this.snapshotFile = snapshotFile;
    this.auxFile = auxFile;
    this.expectedIdentity = expectedIdentity;
    this.config = config;
    if (!Files.isRegularFile(snapshotFile) || fileSize(snapshotFile) == 0) {
      throw new SQLException("Snapshot file missing or empty: " + snapshotFile);
    }
    this.readOnlyUrl = "jdbc:sqlite:" + snapshotFile + "?open_mode=" + SQLiteOpenMode.READONLY.flag;
    this.sharedConnection = openReadConnection(readOnlyUrl);
    this.openedConnections.add(sharedConnection);
    if (auxFile == null || !expectedIdentity.algorithm().usesCustomAux()) {
      this.auxDisabled = true;
      this.auxStatus = "no_aux_configured";
    } else if (!verifyAsync) {
      PinnedAuxIndex.VerificationResult res = PinnedAuxIndex.verify(snapshotFile, auxFile, expectedIdentity);
      this.verified = res;
      this.auxStatus = res.reason();
      if (!res.valid()) this.auxDisabled = true;
    }
  }

  public static AcceleratedSnapshotReader open(Path snapshotFile, Path auxDir, AuxIdentity expectedIdentity,
                                               AuxBuildConfig config, boolean verifyAsync) throws SQLException {
    Path auxFile = auxDir == null ? null : PinnedAuxIndex.auxFileFor(auxDir, expectedIdentity);
    return new AcceleratedSnapshotReader(snapshotFile, auxFile, expectedIdentity, config, verifyAsync);
  }

  public static AcceleratedSnapshotReader openWithAuxFile(Path snapshotFile, Path auxFile, AuxIdentity expectedIdentity,
                                                          AuxBuildConfig config, boolean verifyAsync) throws SQLException {
    return new AcceleratedSnapshotReader(snapshotFile, auxFile, expectedIdentity, config, verifyAsync);
  }

  private static long fileSize(Path p) {
    try {
      return Files.size(p);
    } catch (IOException e) {
      return 0;
    }
  }

  private static Connection openReadConnection(String url) throws SQLException {
    Connection db = DriverManager.getConnection(url);
    try {
      StoreOracleBridge.registerShortRank(db);
      return db;
    } catch (SQLException | RuntimeException e) {
      try {
        db.close();
      } catch (SQLException closing) {
        e.addSuppressed(closing);
      }
      throw e;
    }
  }

  private Connection connection() throws SQLException {
    if (closed) throw new IllegalStateException("Reader is closed: " + snapshotFile);
    Connection mine = perThread.get();
    if (mine != null) return mine;
    if (createdConnections.get() >= READ_CONNECTION_LIMIT) return inherited();
    if (createdConnections.incrementAndGet() > READ_CONNECTION_LIMIT) {
      createdConnections.decrementAndGet();
      return inherited();
    }
    Connection fresh = null;
    try {
      fresh = openReadConnection(readOnlyUrl);
    } catch (SQLException | RuntimeException e) {
      createdConnections.decrementAndGet();
      throw e;
    }
    synchronized (this) {
      if (closed) {
        createdConnections.decrementAndGet();
        fresh.close();
        throw new IllegalStateException("Reader is closed: " + snapshotFile);
      }
      openedConnections.add(fresh);
      owners.put(fresh, Thread.currentThread());
    }
    perThread.set(fresh);
    return fresh;
  }

  private Connection inherited() {
    Thread current = Thread.currentThread();
    for (var entry : owners.entrySet()) {
      Thread owner = entry.getValue();
      if (!owner.isAlive() && owners.replace(entry.getKey(), owner, current)) {
        perThread.set(entry.getKey());
        return entry.getKey();
      }
    }
    return sharedConnection;
  }

  /** Blocks until async verification completes (used in tests and explicit warm checks). */
  public boolean awaitVerification() throws SQLException {
    return ensureAuxAttached(connection(), true);
  }

  public String auxStatus() {
    return auxStatus;
  }

  public StrategyKind strategy() {
    return expectedIdentity.algorithm();
  }

  private synchronized boolean ensureAuxAttached(Connection db, boolean waitForVerification) {
    if (auxDisabled) return false;
    if (verified == null) {
      if (verificationFuture == null) {
        Path snap = this.snapshotFile;
        Path aux = this.auxFile;
        AuxIdentity id = this.expectedIdentity;
        verificationFuture = CompletableFuture.supplyAsync(() -> PinnedAuxIndex.verify(snap, aux, id), VERIFIER)
            .exceptionally(ex -> PinnedAuxIndex.VerificationResult.invalid("async_error"));
      }
      if (!waitForVerification && !verificationFuture.isDone()) {
        auxStatus = "verifying_async";
        return false;
      }
      verified = verificationFuture.join();
      auxStatus = verified.reason();
      if (!verified.valid()) {
        auxDisabled = true;
        return false;
      }
    }
    try {
      int dataVersion = readDataVersion(db);
      Integer original = attachedDataVersions.get(db);
      if (original == null) {
        try (PreparedStatement attach = db.prepareStatement("ATTACH DATABASE ? AS aux")) {
          attach.setString(1, auxFile.toUri().toASCIIString() + "?mode=ro&immutable=1");
          attach.execute();
        }
        attachedDataVersions.put(db, dataVersion);
      } else if (original != dataVersion) {
        auxStatus = "snapshot_data_version_changed";
        auxDisabled = true;
        return false;
      }
      if (!verified.snapshotStamp().equals(PinnedAuxIndex.FileStamp.of(snapshotFile))
          || !verified.auxStamp().equals(PinnedAuxIndex.FileStamp.of(auxFile))) {
        auxStatus = "file_stamp_changed";
        auxDisabled = true;
        return false;
      }
      auxStatus = "ok";
      return true;
    } catch (IOException | SQLException e) {
      auxStatus = "attach_or_stamp_failed";
      auxDisabled = true;
      return false;
    }
  }

  private static int readDataVersion(Connection db) throws SQLException {
    try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery("PRAGMA main.data_version")) {
      if (!rs.next()) throw new SQLException("Missing PRAGMA main.data_version");
      return rs.getInt(1);
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Public search API matching SnapshotStore verbatim
   * ------------------------------------------------------------------------------------------ */

  public List<SnapshotStore.Concept> searchByLabel(String query, boolean prefixOnly, int limit) throws SQLException {
    return searchWithTrace(null, query, prefixOnly, limit == 0 ? -1 : limit, 0, 0, false).matches().classes();
  }

  public List<SnapshotStore.Concept> searchBranchesByLabel(String query, boolean prefixOnly, int limit) throws SQLException {
    return searchWithTrace(null, query, prefixOnly, 0, limit == 0 ? -1 : limit, 0, false).matches().branches();
  }

  public SnapshotStore.LabelMatches searchClassAndBranchLabels(String query, int classLimit, int branchLimit) throws SQLException {
    if (classLimit <= 0 || branchLimit <= 0) throw new IllegalArgumentException("Both limits must be positive");
    return searchWithTrace(null, query, false, classLimit, branchLimit, 0, false).matches();
  }

  public List<SnapshotStore.Concept> searchByLabelUnderRoot(String rootIri, String query, boolean prefixOnly, int limit)
      throws SQLException {
    return searchWithTrace(rootIri, query, prefixOnly, limit == 0 ? -1 : limit, 0, 0, false).matches().classes();
  }

  public List<SnapshotStore.Concept> searchByLabelUnderRoot(String rootIri, String query, boolean prefixOnly, int limit,
                                                            int maxDepth) throws SQLException {
    return searchWithTrace(rootIri, query, prefixOnly, limit == 0 ? -1 : limit, 0, maxDepth, false).matches().classes();
  }

  /**
   * Executes search and returns both exact results and execution trace (planner branch, candidate work,
   * and optional {@code EXPLAIN QUERY PLAN}).
   */
  public SearchExecution searchWithTrace(String rootIri, String query, boolean prefixOnly,
                                         int classLimit, int branchLimit, int maxDepth,
                                         boolean captureExplain) throws SQLException {
    Connection db = connection();
    long totalConcepts = totalConcepts(db);
    boolean hasLabelTable = hasLabelTable(db);
    boolean auxReady = rootIri == null && query != null && !query.isEmpty() && query.indexOf(0) < 0
        && ensureAuxAttached(db, false);
    boolean preferredOnly = auxReady && verified.manifest().preferredOnly();
    boolean searchNames = query != null && !query.isEmpty() && hasLabelTable && !preferredOnly;

    // 0. Rooted, empty, null, NUL-bearing, or unverified aux -> exact baseline SQL.
    if (rootIri != null) {
      return executeBaselineSql(db, rootIri, query, prefixOnly, classLimit, branchLimit, maxDepth,
          searchNames, null, null, "rooted_baseline", false, auxStatus, false,
          (int) totalConcepts, totalConcepts, captureExplain);
    }
    if (query == null || query.isEmpty() || query.indexOf(0) >= 0 || !auxReady) {
      return executeBaselineSql(db, null, query, prefixOnly, classLimit, branchLimit, 0,
          searchNames, null, null, "fallback_scan", auxReady, auxStatus, preferredOnly,
          (int) totalConcepts, totalConcepts, captureExplain);
    }

    StrategyKind kind = expectedIdentity.algorithm();
    PinnedAuxIndex.Manifest manifest = verified.manifest();

    // 1. Prefix-only mode (`prefixOnly = true`)
    if (prefixOnly) {
      if (kind == StrategyKind.COMPACT_PREFIX || kind == StrategyKind.HYBRID_TIERED) {
        long[] candidates = prefixCandidates(db, query, searchNames, manifest.prefixKeyCodePoints());
        if (candidates != null) {
          if (candidates.length == 0) {
            return emptyResult(kind, "empty_fast_exit", preferredOnly, 0, totalConcepts);
          }
          int prefixCap = Math.max(config.maxCandidates(totalConcepts), (int) Math.min(40_000L, Math.round(totalConcepts * 0.30)));
          if (candidates.length <= prefixCap) {
            return executeBaselineSql(db, null, query, true, classLimit, branchLimit, 0,
                searchNames, null, candidates, "prefix_btree", true, auxStatus, preferredOnly,
                candidates.length, totalConcepts, captureExplain);
          }
        }
        return executeBaselineSql(db, null, query, true, classLimit, branchLimit, 0,
            searchNames, null, null, "fallback_scan", true, auxStatus, preferredOnly,
            (int) totalConcepts, totalConcepts, captureExplain);
      }
      // For NARROW_GRAM_POSTINGS with prefixOnly=true, fall through to trigram / narrow gram postings!
    }

    // 2. Control queries with usable FTS5 trigrams (>=3 ASCII chars not in commonIriPrefix)
    String trigrams = manifest.includeTrigram() && ASCII_RUN.matcher(query).find()
        ? StoreOracleBridge.candidateTrigrams(query, verified.commonIriPrefix()) : "";
    if (!trigrams.isEmpty()) {
      int estCandidates = captureExplain ? estimateTrigramCandidates(db, trigrams) : -1;
      return executeBaselineSql(db, null, query, prefixOnly, classLimit, branchLimit, 0,
          searchNames, trigrams, null, "trigram", true, auxStatus, preferredOnly,
          estCandidates, totalConcepts, captureExplain);
    }

    // 3. COMPACT_PREFIX cannot narrow arbitrary substring (`prefixOnly = false`) queries without missing mid-word matches.
    if (kind == StrategyKind.COMPACT_PREFIX) {
      return executeBaselineSql(db, null, query, prefixOnly, classLimit, branchLimit, 0,
          searchNames, null, null, "fallback_scan", true, auxStatus, preferredOnly,
          (int) totalConcepts, totalConcepts, captureExplain);
    }

    // 4. HYBRID_TIERED: Rank-ordered Tiered Early-Exit for bounded 1–2 char ASCII substring queries!
    if (kind == StrategyKind.HYBRID_TIERED && !prefixOnly
        && SHORT_ASCII_WORD.matcher(query).matches()
        && isBounded(classLimit, branchLimit)) {
      long[] tiered = tryTieredEarlyExit(db, query, searchNames, classLimit, branchLimit, totalConcepts);
      if (tiered != null) {
        if (tiered.length == 0) {
          return emptyResult(kind, "empty_fast_exit", preferredOnly, 0, totalConcepts);
        }
        return executeBaselineSql(db, null, query, false, classLimit, branchLimit, 0,
            searchNames, null, tiered, "tiered_early_exit", true, auxStatus, preferredOnly,
            tiered.length, totalConcepts, captureExplain);
      }
    }

    // 5. NARROW_GRAM_POSTINGS and HYBRID_TIERED fallback: selectivity-gated narrow 1/2-gram substring postings
    NarrowPostingPlan plan = computeNarrowGramCandidates(db, query, prefixOnly, totalConcepts);
    if (plan.definiteEmpty()) {
      return emptyResult(kind, "empty_fast_exit", preferredOnly, 0, totalConcepts);
    }
    if (plan.candidates() != null) {
      return executeBaselineSql(db, null, query, prefixOnly, classLimit, branchLimit, 0,
          searchNames, null, plan.candidates(), "gram_postings", true, auxStatus, preferredOnly,
          plan.candidates().length, totalConcepts, captureExplain);
    }

    // 6. High-frequency / non-selective safe fallback
    return executeBaselineSql(db, null, query, prefixOnly, classLimit, branchLimit, 0,
        searchNames, null, null, "fallback_scan", true, auxStatus, preferredOnly,
        (int) totalConcepts, totalConcepts, captureExplain);
  }

  private SearchExecution emptyResult(StrategyKind kind, String path, boolean preferredOnly,
                                      int evaluated, long totalConcepts) {
    return new SearchExecution(
        new SnapshotStore.LabelMatches(List.of(), List.of()),
        new ExecutionTrace(kind, path, true, auxStatus, preferredOnly, evaluated, totalConcepts, List.of()));
  }

  private static boolean isBounded(int classLimit, int branchLimit) {
    boolean classActive = classLimit != 0;
    boolean branchActive = branchLimit != 0;
    if (classActive && classLimit < 0) return false;
    if (branchActive && branchLimit < 0) return false;
    return classActive || branchActive;
  }

  /* --------------------------------------------------------------------------------------------
   * Strategy helper: Exact O(log N) identifierMatch candidates via concept(iri) + aux.iri_local
   * Returns null if local contains '/' or '#', signaling safe fallback to baseline SQL.
   * ------------------------------------------------------------------------------------------ */

  private long[] identifierMatchIds(Connection db, String query) throws SQLException {
    if (query == null || query.isBlank()) return new long[0];
    String local = query.matches("[A-Za-z][A-Za-z0-9]*:[^/\\s]+") ? query.replace(':', '_') : query;
    if (local.indexOf('/') >= 0 || local.indexOf('#') >= 0) {
      return null;
    }
    Set<Long> ids = new HashSet<>();
    // 1. Exact full IRI via UNIQUE index on concept(iri)
    try (PreparedStatement ps = db.prepareStatement("SELECT id FROM concept WHERE iri = ?")) {
      ps.setString(1, query);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) ids.add(rs.getLong(1));
      }
    }
    // 2. Exact suffix after last '/' (sep=0) or '#' (sep=1) via compact aux.iri_local point lookup
    String localLower = TextFolding.asciiLower(local);
    try (PreparedStatement ps = db.prepareStatement(
        "SELECT concept_id FROM aux.iri_local WHERE sep IN (0, 1) AND local_lower = ?")) {
      ps.setString(1, localLower);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) ids.add(rs.getLong(1));
      }
    }
    return toSortedArray(ids);
  }

  /* --------------------------------------------------------------------------------------------
   * Strategy helper: Compact prefix B-tree candidates (`prefixOnly = true`)
   * ------------------------------------------------------------------------------------------ */

  private long[] prefixCandidates(Connection db, String query, boolean searchNames, int prefixKeyLen)
      throws SQLException {
    long[] idMatches = query.isBlank() ? new long[0] : identifierMatchIds(db, query);
    if (idMatches == null) return null;
    String qLower = TextFolding.asciiLower(query);
    String qPfx = TextFolding.truncateCodePoints(qLower, prefixKeyLen);
    String qUpper = TextFolding.nextUtf8PrefixBound(qPfx);

    Set<Long> ids = new HashSet<>();
    queryPrefixTable(db, "aux.pref_prefix", qPfx, qUpper, ids);
    if (searchNames) {
      queryPrefixTable(db, "aux.alt_prefix", qPfx, qUpper, ids);
    }
    for (long id : idMatches) ids.add(id);
    return toSortedArray(ids);
  }

  private static void queryPrefixTable(Connection db, String table, String pfx, String upper, Set<Long> out)
      throws SQLException {
    String sql = upper != null
        ? "SELECT concept_id FROM " + table + " WHERE key_lower >= ? AND key_lower < ?"
        : "SELECT concept_id FROM " + table + " WHERE key_lower >= ?";
    try (PreparedStatement ps = db.prepareStatement(sql)) {
      ps.setString(1, pfx);
      if (upper != null) ps.setString(2, upper);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) out.add(rs.getLong(1));
      }
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Strategy helper: Rank-ordered Tiered Early-Exit (HYBRID_TIERED) for bounded [A-Za-z0-9]{1,2}
   * ------------------------------------------------------------------------------------------ */

  private long[] tryTieredEarlyExit(Connection db, String query, boolean searchNames,
                                    int classLimit, int branchLimit, long totalConcepts) throws SQLException {
    String qLower = query.toLowerCase(Locale.ROOT);
    int needClasses = Math.max(0, classLimit);
    int needBranches = Math.max(0, branchLimit);
    boolean branchesOnly = classLimit == 0 && branchLimit > 0;
    int maxCand = config.maxCandidates(totalConcepts);

    Set<Long> tierMinus2To1 = new HashSet<>();
    // Tier -2: exact identifiers
    long[] idMatches = identifierMatchIds(db, query);
    if (idMatches == null) return null;
    for (long id : idMatches) tierMinus2To1.add(id);
    // Tier -1: exact pref_label
    try (PreparedStatement ps = db.prepareStatement(
        "SELECT concept_id FROM aux.pref_prefix WHERE key_lower = ? AND exact_len = ?")) {
      ps.setString(1, qLower);
      ps.setInt(2, qLower.length());
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) tierMinus2To1.add(rs.getLong(1));
      }
    }
    // Tier 0: exact captured label
    if (searchNames) {
      try (PreparedStatement ps = db.prepareStatement(
          "SELECT concept_id FROM aux.alt_prefix WHERE key_lower = ? AND exact_len = ?")) {
        ps.setString(1, qLower);
        ps.setInt(2, qLower.length());
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) tierMinus2To1.add(rs.getLong(1));
        }
      }
    }
    // Tier 1: whole word in pref_label
    try (PreparedStatement ps = db.prepareStatement("SELECT df, postings FROM aux.word12 WHERE word = ?")) {
      ps.setString(1, qLower);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          byte[] blob = rs.getBytes(2);
          if (blob != null) {
            for (long id : DeltaVarintCodec.decode(blob, rs.getInt(1))) {
              tierMinus2To1.add(id);
            }
          }
        }
      }
    }

    if (tierMinus2To1.size() > maxCand) return null;

    // Only live matches prove that weaker text tiers cannot change the requested page.
    // Counting identifiers conservatively can trigger a fallback but never drops a hit.
    LiveCounts found = liveCounts(db, tierMinus2To1);
    int classesFound = found.classes();
    int branchesFound = found.branches();
    if ((needClasses == 0 || classesFound >= needClasses) && (needBranches == 0 || branchesFound >= needBranches)) {
      return toSortedArray(tierMinus2To1);
    }

    // Tier 2: pref_label starts with qLower
    if (qLower.length() == 1) {
      List<Long> tier2Ids = new ArrayList<>();
      String sql = branchesOnly
          ? "SELECT concept_id, obsolete, pref_len, has_children FROM aux.pref_tier2 "
              + "WHERE ch1 = ? AND has_children = 1 ORDER BY obsolete, pref_len"
          : "SELECT concept_id, obsolete, pref_len, has_children FROM aux.pref_tier2 "
              + "WHERE ch1 = ? ORDER BY obsolete, pref_len";
      try (PreparedStatement ps = db.prepareStatement(sql)) {
        ps.setString(1, qLower);
        try (ResultSet rs = ps.executeQuery()) {
          int prevObs = -1;
          int prevLen = -1;
          while (rs.next()) {
            long cid = rs.getLong(1);
            int obs = rs.getInt(2);
            int plen = rs.getInt(3);
            int hc = rs.getInt(4);
            // Only terminate at bucket boundaries so ALL tied rows at (prevObs, prevLen) enter final sort!
            if (obs != prevObs || plen != prevLen) {
              if (prevObs != -1
                  && (needClasses == 0 || classesFound >= needClasses)
                  && (needBranches == 0 || branchesFound >= needBranches)) {
                break;
              }
              prevObs = obs;
              prevLen = plen;
            }
            if (obs != 0) return null;
            if (!tierMinus2To1.contains(cid)) {
              tier2Ids.add(cid);
              classesFound++;
              if (hc != 0) branchesFound++;
              if (tierMinus2To1.size() + tier2Ids.size() > maxCand) {
                return null;
              }
            }
          }
        }
      }
      if ((needClasses == 0 || classesFound >= needClasses) && (needBranches == 0 || branchesFound >= needBranches)) {
        tierMinus2To1.addAll(tier2Ids);
        return toSortedArray(tierMinus2To1);
      }
      return null;
    }

    // 2-character prefix Tier 2 via aux.pref_prefix
    Set<Long> tier2Unseen = new HashSet<>();
    String upper = TextFolding.nextUtf8PrefixBound(qLower);
    queryPrefixTable(db, "aux.pref_prefix", qLower, upper, tier2Unseen);
    tier2Unseen.removeAll(tierMinus2To1);
    if (tierMinus2To1.size() + tier2Unseen.size() > maxCand) return null;
    LiveCounts additional = liveCounts(db, tier2Unseen);
    classesFound += additional.classes();
    branchesFound += additional.branches();
    if ((needClasses == 0 || classesFound >= needClasses) && (needBranches == 0 || branchesFound >= needBranches)) {
      tierMinus2To1.addAll(tier2Unseen);
      return toSortedArray(tierMinus2To1);
    }
    return null;
  }

  private record LiveCounts(int classes, int branches) {}

  private static LiveCounts liveCounts(Connection db, Set<Long> ids) throws SQLException {
    if (ids.isEmpty()) return new LiveCounts(0, 0);
    try (PreparedStatement ps = db.prepareStatement(
        "SELECT COUNT(*), COUNT(*) FILTER (WHERE EXISTS(SELECT 1 FROM edge e WHERE e.parent_id = c.id)) "
            + "FROM concept c WHERE c.obsolete = 0 AND c.id IN (SELECT value FROM json_each(?))")) {
      ps.setString(1, toJsonIntArray(toSortedArray(ids)));
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return new LiveCounts(rs.getInt(1), rs.getInt(2));
      }
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Strategy helper: Selectivity-gated narrow 1-gram / 2-gram substring postings
   * ------------------------------------------------------------------------------------------ */

  private record NarrowPostingPlan(long[] candidates, boolean definiteEmpty) {}

  private record GramLookup(String gram, int gramLen, int df, byte[] blob) {}

  private NarrowPostingPlan computeNarrowGramCandidates(Connection db, String query, boolean prefixOnly,
                                                        long totalConcepts) throws SQLException {
    List<String> words = prefixOnly ? List.of() : StoreOracleBridge.searchWords(query);
    List<String> clauses = words.size() > 1 ? words : List.of(TextFolding.asciiLower(query));

    Set<String> req1 = new LinkedHashSet<>();
    Set<String> req2 = new LinkedHashSet<>();
    for (String clause : clauses) {
      if (clause.isEmpty()) continue;
      int[] cps = clause.codePoints().toArray();
      if (cps.length == 1) {
        req1.add(new String(Character.toChars(cps[0])));
      } else {
        for (int i = 0; i + 1 < cps.length; i++) {
          req2.add(new String(cps, i, 2));
        }
      }
    }
    if (req1.isEmpty() && req2.isEmpty()) {
      return new NarrowPostingPlan(null, false);
    }

    List<GramLookup> available = new ArrayList<>();
    boolean labelImpossible = false;
    for (String g : req1) {
      GramLookup row = fetchGram(db, "aux.gram1", g, 1);
      if (row == null || row.df() == 0) {
        labelImpossible = true;
        break;
      }
      if (row.blob() != null) available.add(row);
    }
    if (!labelImpossible) {
      for (String g : req2) {
        GramLookup row = fetchGram(db, "aux.gram2", g, 2);
        if (row == null || row.df() == 0) {
          labelImpossible = true;
          break;
        }
        if (row.blob() != null) available.add(row);
      }
    }

    if (labelImpossible) {
      long[] idMatches = identifierMatchIds(db, query);
      if (idMatches == null) return new NarrowPostingPlan(null, false);
      return idMatches.length == 0
          ? new NarrowPostingPlan(new long[0], true)
          : new NarrowPostingPlan(idMatches, false);
    }

    if (available.isEmpty()) {
      // Every required gram exceeded maxPostingFraction (e.g., "a", "e", "in"): safe fallback!
      return new NarrowPostingPlan(null, false);
    }

    // Intersect starting from the rarest gram
    available.sort(Comparator.comparingInt(GramLookup::df));
    long[] current = DeltaVarintCodec.decode(available.get(0).blob(), available.get(0).df());
    int maxIntersections = Math.min(available.size(), 4);
    for (int i = 1; i < maxIntersections && current.length > 32; i++) {
      GramLookup next = available.get(i);
      current = DeltaVarintCodec.intersect(current, DeltaVarintCodec.decode(next.blob(), next.df()));
    }

    int maxAllowed = config.maxCandidates(totalConcepts);
    if (current.length > maxAllowed) {
      return new NarrowPostingPlan(null, false);
    }

    long[] idMatches = identifierMatchIds(db, query);
    if (idMatches == null) return new NarrowPostingPlan(null, false);
    long[] union = DeltaVarintCodec.union(current, idMatches);
    if (union.length == 0) {
      return new NarrowPostingPlan(new long[0], true);
    }
    return new NarrowPostingPlan(union, false);
  }

  private static GramLookup fetchGram(Connection db, String table, String gram, int len) throws SQLException {
    try (PreparedStatement ps = db.prepareStatement("SELECT df, postings FROM " + table + " WHERE gram = ?")) {
      ps.setString(1, gram);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) return null;
        return new GramLookup(gram, len, rs.getInt(1), rs.getBytes(2));
      }
    }
  }

  private static int estimateTrigramCandidates(Connection db, String trigrams) {
    try (PreparedStatement ps = db.prepareStatement(
        "SELECT COUNT(*) FROM aux.label_trigram WHERE label_trigram MATCH ?")) {
      ps.setString(1, trigrams);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    } catch (SQLException e) {
      return -1;
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Exact baseline SQL execution (recheck + exact ranking + exact tie-breaking + exact paging)
   * ------------------------------------------------------------------------------------------ */

  private SearchExecution executeBaselineSql(
      Connection db,
      String rootIri,
      String query,
      boolean prefixOnly,
      int classLimit,
      int branchLimit,
      int maxDepth,
      boolean searchNames,
      String trigramMatch,
      long[] candidateIds,
      String planPath,
      boolean auxVerified,
      String status,
      boolean preferredOnly,
      int candidatesEvaluated,
      long totalConcepts,
      boolean captureExplain
  ) throws SQLException {
    boolean branchesOnly = classLimit == 0;
    String escaped = escapeLike(query == null ? "" : query);
    List<String> words = prefixOnly || query == null ? List.of() : StoreOracleBridge.searchWords(query);
    String pattern = prefixOnly ? escaped + "%" : "%" + escaped + "%";
    boolean bounded = rootIri != null && maxDepth > 0;
    List<Object> params = new ArrayList<>();

    StringBuilder sql = new StringBuilder();
    if (bounded) {
      sql.append("WITH RECURSIVE down(id, depth) AS (\n")
          .append("    SELECT e.child_id, 1 FROM edge e JOIN concept r ON r.id = e.parent_id\n")
          .append("    WHERE r.iri = ? AND ").append(DIRECT_EDGE).append("\n")
          .append("  UNION\n")
          .append("    SELECT e.child_id, d.depth + 1 FROM down d JOIN edge e ON e.parent_id = d.id\n")
          .append("    WHERE d.depth < ? AND ").append(DIRECT_EDGE).append(")\n");
      params.add(rootIri);
      params.add(maxDepth);
    }
    sql.append("SELECT c.iri, c.pref_label, c.obsolete,\n")
        .append("       EXISTS(SELECT 1 FROM edge e2 WHERE e2.parent_id = c.id) AS has_children\n")
        .append("FROM concept c\n");
    if (rootIri != null) {
      sql.append(bounded
              ? "WHERE c.id IN (SELECT id FROM down)\n"
              : "WHERE c.id IN (SELECT cl.descendant_id FROM closure cl JOIN concept a ON a.id = cl.ancestor_id WHERE a.iri = ?)\n")
          .append("  AND c.iri <> ?\n  AND ");
      if (!bounded) params.add(rootIri);
      params.add(rootIri);
    } else {
      sql.append("WHERE ");
    }

    if (trigramMatch != null && !trigramMatch.isEmpty()) {
      sql.append("c.id IN (SELECT rowid FROM aux.label_trigram WHERE label_trigram MATCH ?) AND ");
      params.add(trigramMatch);
    } else if (candidateIds != null) {
      sql.append("c.id IN (SELECT value FROM json_each(?)) AND ");
      params.add(toJsonIntArray(candidateIds));
    }

    sql.append('(');
    if (query != null && !query.isBlank()) {
      sql.append(identifierMatchSql(query, params)).append(" OR ");
    }
    sql.append(allLike("COALESCE(c.pref_label, '')", words, pattern, params));
    if (searchNames) {
      sql.append(" OR EXISTS(SELECT 1 FROM label l WHERE l.concept_id = c.id AND ")
          .append(allLike("l.value", words, pattern, params)).append(')');
    }
    sql.append(")\n");
    if (branchesOnly) {
      sql.append(" AND EXISTS(SELECT 1 FROM edge e2 WHERE e2.parent_id = c.id)\n");
    }

    if (query != null && !query.isEmpty()) {
      List<String> rankWords = words.isEmpty() ? StoreOracleBridge.searchWords(query) : words;
      sql.append("ORDER BY CASE WHEN ").append(identifierMatchSql(query, params)).append(" THEN 0 ELSE 1 END, c.obsolete, CASE\n")
          .append(" WHEN lower(c.pref_label) = lower(?) THEN -1\n");
      params.add(query);
      if (searchNames) {
        sql.append(" WHEN EXISTS(SELECT 1 FROM label exact_name WHERE exact_name.concept_id=c.id AND lower(exact_name.value)=lower(?)) THEN 0\n");
        params.add(query);
      }
      if (!prefixOnly && query.matches("[A-Za-z0-9]{1,3}")) {
        sql.append(" ELSE cedar_short_rank(c.pref_label, ?)");
        params.add(query.toLowerCase(Locale.ROOT));
      } else {
        if (!rankWords.isEmpty()) {
          sql.append(" WHEN ").append(StoreOracleBridge.rankWords(rankWords, true, params)).append(" THEN 1\n");
        }
        sql.append(" WHEN c.pref_label LIKE ? ESCAPE '\\' THEN 2\n");
        params.add(escaped + "%");
        if (!rankWords.isEmpty()) {
          sql.append(" WHEN ").append(StoreOracleBridge.rankWords(rankWords, false, params)).append(" THEN 3\n");
        }
        sql.append(" WHEN ").append(allLike("c.pref_label", words, pattern, params)).append(" THEN 4\n")
            .append(" ELSE 5");
      }
      sql.append(" END, length(c.pref_label), c.pref_label, c.iri");
    } else {
      sql.append("ORDER BY c.obsolete, length(c.pref_label), c.pref_label, c.iri");
    }

    if (branchesOnly && branchLimit > 0) sql.append(" LIMIT ").append(branchLimit);
    if (branchLimit == 0 && classLimit > 0) sql.append(" LIMIT ").append(classLimit);

    String finalSql = sql.toString();
    List<String> explainPlan = captureExplain ? QueryPlanInspector.explain(db, finalSql, params) : List.of();

    try (PreparedStatement ps = db.prepareStatement(finalSql)) {
      for (int i = 0; i < params.size(); i++) {
        ps.setObject(i + 1, params.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        List<SnapshotStore.Concept> classes = new ArrayList<>();
        List<SnapshotStore.Concept> branches = new ArrayList<>();
        while (rs.next()) {
          boolean hasChildren = rs.getInt(4) != 0;
          boolean takeClass = classes.size() != classLimit;
          boolean takeBranch = hasChildren && branches.size() != branchLimit;
          if (!takeClass && !takeBranch) continue;
          var concept = new SnapshotStore.Concept(rs.getString(1), rs.getString(2), rs.getInt(3) != 0, hasChildren);
          if (takeClass) classes.add(concept);
          if (takeBranch) branches.add(concept);
          if (classes.size() == classLimit && branches.size() == branchLimit) break;
        }
        ExecutionTrace trace = new ExecutionTrace(expectedIdentity.algorithm(), planPath,
            auxVerified, status, preferredOnly, candidatesEvaluated, totalConcepts, explainPlan);
        return new SearchExecution(new SnapshotStore.LabelMatches(classes, branches), trace);
      }
    }
  }

  private boolean hasLabelTable(Connection db) throws SQLException {
    Boolean cached = cachedHasLabelTable;
    if (cached != null) return cached;
    try (Statement s = db.createStatement();
         ResultSet rs = s.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='label'")) {
      boolean present = rs.next();
      cachedHasLabelTable = present;
      return present;
    }
  }

  private long totalConcepts(Connection db) throws SQLException {
    long cached = cachedConceptCount;
    if (cached >= 0) return cached;
    try (Statement s = db.createStatement();
         ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM concept")) {
      long n = rs.next() ? rs.getLong(1) : 0;
      cachedConceptCount = n;
      return n;
    }
  }

  private static String identifierMatchSql(String query, List<Object> params) {
    params.add(query);
    String local = query.matches("[A-Za-z][A-Za-z0-9]*:[^/\\s]+") ? query.replace(':', '_') : query;
    params.add("%/" + escapeLike(local));
    params.add("%#" + escapeLike(local));
    return "(c.iri = ? OR c.iri LIKE ? ESCAPE '\\' OR c.iri LIKE ? ESCAPE '\\')";
  }

  private static String allLike(String column, List<String> words, String pattern, List<Object> params) {
    if (words.size() <= 1) {
      params.add(pattern);
      return column + " LIKE ? ESCAPE '\\'";
    }
    StringBuilder out = new StringBuilder("(");
    for (String w : words) {
      if (out.length() > 1) out.append(" AND ");
      out.append(column).append(" LIKE ? ESCAPE '\\'");
      params.add("%" + escapeLike(w) + "%");
    }
    return out.append(')').toString();
  }

  private static String escapeLike(String s) {
    return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  private static long[] toSortedArray(Set<Long> set) {
    if (set.isEmpty()) return new long[0];
    long[] out = new long[set.size()];
    int i = 0;
    for (long v : set) out[i++] = v;
    Arrays.sort(out);
    return out;
  }

  private static String toJsonIntArray(long[] ids) {
    StringBuilder sb = new StringBuilder(ids.length * 7 + 2);
    sb.append('[');
    for (int i = 0; i < ids.length; i++) {
      if (i > 0) sb.append(',');
      sb.append(ids[i]);
    }
    sb.append(']');
    return sb.toString();
  }

  @Override
  public synchronized void close() throws SQLException {
    closed = true;
    SQLException first = null;
    for (Connection c : openedConnections) {
      try {
        c.close();
      } catch (SQLException e) {
        if (first == null) first = e;
      }
    }
    openedConnections.clear();
    owners.clear();
    attachedDataVersions.clear();
    if (first != null) throw first;
  }
}
