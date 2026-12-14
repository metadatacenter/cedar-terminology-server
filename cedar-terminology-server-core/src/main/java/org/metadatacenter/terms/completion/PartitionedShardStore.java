package org.metadatacenter.terms.completion;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.completion.ExactCandidateEvaluator.QueryEvaluation;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.EvaluatedQuery;
import org.metadatacenter.terms.completion.PartitionedJobManifest.JobBinding;
import org.metadatacenter.terms.completion.PartitionedJobManifest.PartitionDescriptor;
import org.metadatacenter.terms.completion.PartitionedJobManifest.ShardManifest;
import org.metadatacenter.terms.completion.PartitionedJobManifest.ShardWorkStats;
import org.metadatacenter.terms.completion.ServingContextFingerprint.DatabaseStamp;
import org.metadatacenter.terms.search.SearchRequest;
import org.sqlite.SQLiteOpenMode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Isolated private shard SQLite writer, strict read-only validator, and streaming reader.
 *
 * <p>Every shard is written to private temporary files, fsynced, verified against its manifest and
 * canonical payload digest, and atomically committed only after its SQLite database is complete.
 * Validation rejects symbolic links, path escapes, active SQLite sidecars, stale or mismatched
 * context/input/ranking/bounds/compiler bindings, corrupt SQLite pages, tampered rows, swapped
 * partitions, and missing/duplicate/reordered keys.
 */
final class PartitionedShardStore {

  static final String META_SHARD_SCHEMA_VERSION = "shard_schema_version";
  static final String META_COMPILER_VERSION = "compiler_version";
  static final String META_JOB_DIGEST = "job_digest";
  static final String META_CONTEXT_DIGEST = "context_digest";
  static final String META_INPUT_LIST_SHA256 = "input_list_sha256";
  static final String META_PARTITION_INDEX = "partition_index";
  static final String META_PARTITION_COUNT = "partition_count";
  static final String META_KEYS_SHA256 = "keys_sha256";
  static final String META_SHARD_PAYLOAD_DIGEST = "shard_payload_digest";

  private PartitionedShardStore() {}

  /** Raised when a private shard or shard manifest fails binding, checksum, or structural validation. */
  static final class InvalidShardException extends IOException {
    InvalidShardException(String message) {
      super(message);
    }

    InvalidShardException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Checked freshness verification callback run immediately before committing a shard. */
  @FunctionalInterface
  interface FreshnessCheck {
    void verify() throws IOException, SQLException;
  }

  /** Private isolated writer for a single partition shard. */
  static final class ShardWriter implements AutoCloseable {
    private final Path shardsDir;
    private final Path finalDbPath;
    private final Path finalManifestPath;
    private final Path tmpDbPath;
    private final Path tmpManifestPath;
    private final JobBinding jobBinding;
    private final PartitionDescriptor descriptor;
    private final SpillBudget spillBudget;

    private final Connection db;
    private final PreparedStatement insEntry;
    private final PreparedStatement insHead;
    private final MessageDigest keysDigest = ServingContextFingerprint.sha256();
    private final MessageDigest entryDigest = ServingContextFingerprint.sha256();

    private int seq = 0;
    private int candidateReady = 0;
    private int unsupported = 0;
    private @Nullable String firstKey;
    private @Nullable String lastKey;
    private boolean committed = false;
    private boolean closed = false;

    ShardWriter(Path shardsDir, JobBinding jobBinding, PartitionDescriptor descriptor,
                SpillBudget spillBudget) throws IOException, SQLException {
      if (Files.isSymbolicLink(shardsDir)) {
        throw new InvalidShardException("Refusing linked shards directory: " + shardsDir);
      }
      Files.createDirectories(shardsDir);
      this.shardsDir = shardsDir.toRealPath();
      this.finalDbPath = this.shardsDir.resolve(PartitionedJobManifest.shardSqliteFileName(descriptor.partitionIndex()));
      this.finalManifestPath = this.shardsDir.resolve(PartitionedJobManifest.shardManifestFileName(descriptor.partitionIndex()));
      if (Files.isSymbolicLink(finalDbPath) || Files.isSymbolicLink(finalManifestPath)) {
        throw new InvalidShardException("Refusing linked shard target in " + shardsDir);
      }
      String nonce = UUID.randomUUID().toString();
      this.tmpDbPath = this.shardsDir.resolve(finalDbPath.getFileName() + ".tmp." + nonce);
      this.tmpManifestPath = this.shardsDir.resolve(finalManifestPath.getFileName() + ".tmp." + nonce);
      this.jobBinding = jobBinding;
      this.descriptor = descriptor;
      this.spillBudget = spillBudget;

      Files.createFile(tmpDbPath);
      Connection conn = null;
      PreparedStatement psEntry = null;
      PreparedStatement psHead = null;
      try {
        conn = DriverManager.getConnection("jdbc:sqlite:" + tmpDbPath);
        try (Statement st = conn.createStatement()) {
          st.execute("PRAGMA page_size = 4096");
          st.execute("PRAGMA journal_mode = DELETE");
          st.execute("PRAGMA synchronous = FULL");
          st.execute("PRAGMA temp_store = MEMORY");
        }
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
          st.execute("""
              CREATE TABLE shard_meta (
                key   TEXT PRIMARY KEY,
                value TEXT NOT NULL
              ) WITHOUT ROWID""");
          st.execute("""
              CREATE TABLE shard_entry (
                seq              INTEGER PRIMARY KEY,
                q                TEXT NOT NULL UNIQUE,
                status           TEXT NOT NULL,
                reason           TEXT,
                class_groups     INTEGER NOT NULL,
                branch_groups    INTEGER NOT NULL,
                has_window_10    INTEGER NOT NULL,
                primary_members  INTEGER NOT NULL,
                total_blob_bytes INTEGER NOT NULL
              )""");
          st.execute("""
              CREATE TABLE shard_head (
                seq     INTEGER NOT NULL,
                kind    TEXT NOT NULL,
                window  INTEGER NOT NULL,
                pos     INTEGER NOT NULL,
                members BLOB NOT NULL,
                PRIMARY KEY (seq, kind, window, pos)
              ) WITHOUT ROWID""");
        }
        psEntry = conn.prepareStatement(
            "INSERT INTO shard_entry(seq, q, status, reason, class_groups, branch_groups, "
                + "has_window_10, primary_members, total_blob_bytes) VALUES (?,?,?,?,?,?,?,?,?)");
        psHead = conn.prepareStatement(
            "INSERT INTO shard_head(seq, kind, window, pos, members) VALUES (?,?,?,?,?)");
        this.db = conn;
        this.insEntry = psEntry;
        this.insHead = psHead;
      } catch (SQLException | RuntimeException e) {
        closeQuietly(psHead);
        closeQuietly(psEntry);
        closeQuietly(conn);
        deleteQuietly(tmpDbPath);
        throw e;
      }
    }

    void writeQuery(String query, QueryEvaluation eval) throws SQLException, IOException {
      if (closed || committed) {
        throw new IllegalStateException("ShardWriter is closed or committed");
      }
      if (firstKey == null) {
        firstKey = query;
      }
      if (lastKey != null && query.compareTo(lastKey) <= 0) {
        throw new IOException("Shard keys out of strict ascending order at seq=" + seq);
      }
      lastKey = query;
      ServingContextFingerprint.updateField(keysDigest, query);

      EvaluatedQuery eq = eval.evaluated();
      if (eq.unsupportedReason() != null) {
        insEntry.setInt(1, seq);
        insEntry.setString(2, query);
        insEntry.setString(3, GroupedSuggestionsContract.STATUS_UNSUPPORTED);
        insEntry.setString(4, eq.unsupportedReason());
        insEntry.setInt(5, 0);
        insEntry.setInt(6, 0);
        insEntry.setInt(7, 0);
        insEntry.setLong(8, 0L);
        insEntry.setLong(9, 0L);
        insEntry.executeUpdate();
        updateShardEntryDigest(entryDigest, seq, query, GroupedSuggestionsContract.STATUS_UNSUPPORTED,
            eq.unsupportedReason(), 0, 0, 0, 0L, 0L);
        unsupported++;
      } else {
        int hw10 = eval.hasWindow10() ? 1 : 0;
        insEntry.setInt(1, seq);
        insEntry.setString(2, query);
        insEntry.setString(3, GroupedSuggestionsContract.STATUS_READY);
        insEntry.setNull(4, java.sql.Types.VARCHAR);
        insEntry.setInt(5, eval.classGroupCount());
        insEntry.setInt(6, eval.branchGroupCount());
        insEntry.setInt(7, hw10);
        insEntry.setLong(8, eq.primaryMembers());
        insEntry.setLong(9, eq.totalBlobBytes());
        insEntry.executeUpdate();
        updateShardEntryDigest(entryDigest, seq, query, GroupedSuggestionsContract.STATUS_READY,
            null, eval.classGroupCount(), eval.branchGroupCount(), hw10,
            eq.primaryMembers(), eq.totalBlobBytes());

        writeShardHeads(seq, SearchRequest.TYPE_CLASS, GroupedSuggestionsContract.LIMIT_LARGE, eq.classBlobs25());
        writeShardHeads(seq, SearchRequest.TYPE_BRANCH, GroupedSuggestionsContract.LIMIT_LARGE, eq.branchBlobs25());
        if (eval.hasWindow10()) {
          writeShardHeads(seq, SearchRequest.TYPE_CLASS, GroupedSuggestionsContract.LIMIT_SMALL, eq.classBlobs10());
          writeShardHeads(seq, SearchRequest.TYPE_BRANCH, GroupedSuggestionsContract.LIMIT_SMALL, eq.branchBlobs10());
        }
        candidateReady++;
      }
      seq++;
    }

    ShardManifest commit(ShardWorkStats workStats, FreshnessCheck freshnessGateBeforeCommit)
        throws IOException, SQLException {
      if (closed || committed) {
        throw new IllegalStateException("ShardWriter already closed or committed");
      }
      if (seq != descriptor.keyCount()) {
        throw new IOException("Shard " + descriptor.partitionIndex() + " wrote " + seq
            + " queries, expected " + descriptor.keyCount());
      }
      String actualKeysSha = ServingContextFingerprint.hex(keysDigest);
      if (!descriptor.keysSha256().equals(actualKeysSha)
          || !Objects.equals(descriptor.firstKey(), firstKey)
          || !Objects.equals(descriptor.lastKey(), lastKey)) {
        throw new IOException("Shard " + descriptor.partitionIndex() + " key sequence disagrees with partition plan");
      }

      // Compute canonical shard payload digest over shard_entry + shard_head in deterministic order.
      String shardPayloadDigest = computeShardPayloadDigest(db);
      try (PreparedStatement insMeta = db.prepareStatement("INSERT INTO shard_meta(key, value) VALUES (?,?)")) {
        insertMeta(insMeta, META_SHARD_SCHEMA_VERSION, Integer.toString(PartitionedSuggestionsConfig.SHARD_SCHEMA_VERSION));
        insertMeta(insMeta, META_COMPILER_VERSION, Integer.toString(jobBinding.compilerVersion()));
        insertMeta(insMeta, META_JOB_DIGEST, jobBinding.jobDigest());
        insertMeta(insMeta, META_CONTEXT_DIGEST, jobBinding.servingContext().contextDigest());
        insertMeta(insMeta, META_INPUT_LIST_SHA256, jobBinding.inputListSha256());
        insertMeta(insMeta, META_PARTITION_INDEX, Integer.toString(descriptor.partitionIndex()));
        insertMeta(insMeta, META_PARTITION_COUNT, Integer.toString(jobBinding.partitionCount()));
        insertMeta(insMeta, META_KEYS_SHA256, descriptor.keysSha256());
        insertMeta(insMeta, META_SHARD_PAYLOAD_DIGEST, shardPayloadDigest);
      }
      db.commit();

      insHead.close();
      insEntry.close();
      db.close();
      closed = true;

      long shardBytes = Files.size(tmpDbPath);
      spillBudget.reserve(shardBytes, finalDbPath.getFileName().toString());
      String shardSha256 = ServingContextFingerprint.sha256File(tmpDbPath);

      ShardManifest manifest = new ShardManifest(
          PartitionedSuggestionsConfig.SHARD_SCHEMA_VERSION,
          jobBinding.compilerVersion(),
          jobBinding.jobDigest(),
          jobBinding.servingContext().contextDigest(),
          jobBinding.allowedOntologiesDigest(),
          jobBinding.inputListSha256(),
          jobBinding.normalizationVersion(),
          jobBinding.servingContext().rankingConfig(),
          jobBinding.bounds(),
          descriptor.partitionIndex(),
          jobBinding.partitionCount(),
          descriptor.globalStartIndex(),
          descriptor.globalEndIndex(),
          descriptor.keyCount(),
          descriptor.firstKey(),
          descriptor.lastKey(),
          descriptor.keysSha256(),
          finalDbPath.getFileName().toString(),
          shardBytes,
          shardSha256,
          shardPayloadDigest,
          seq,
          candidateReady,
          unsupported,
          workStats);

      byte[] manifestBytes = PartitionedJobManifest.toCanonicalJson(manifest);
      spillBudget.reserve(manifestBytes.length, finalManifestPath.getFileName().toString());
      writeFsyncedFile(tmpManifestPath, manifestBytes);

      // Freshness check right before committing shard artifacts so stale work is never checkpointed.
      freshnessGateBeforeCommit.verify();

      // Commit SQLite file first, then manifest file (manifest presence is the atomic commit marker).
      moveFileAtomically(tmpDbPath, finalDbPath);
      moveFileAtomically(tmpManifestPath, finalManifestPath);
      committed = true;
      return manifest;
    }

    @Override
    public void close() {
      if (!closed) {
        closed = true;
        closeQuietly(insHead);
        closeQuietly(insEntry);
        closeQuietly(db);
      }
      if (!committed) {
        deleteQuietly(tmpDbPath);
        deleteQuietly(tmpManifestPath);
      }
    }

    private void writeShardHeads(int entrySeq, String kind, int window, List<byte[]> blobs) throws SQLException {
      int pos = 0;
      for (byte[] blob : blobs) {
        insHead.setInt(1, entrySeq);
        insHead.setString(2, kind);
        insHead.setInt(3, window);
        insHead.setInt(4, pos++);
        insHead.setBytes(5, blob);
        insHead.executeUpdate();
      }
    }
  }

  /**
   * Fully validates a committed shard manifest and its SQLite database against the active
   * {@link JobBinding}, {@link PartitionDescriptor}, and expected partition key stream.
   */
  static ShardManifest validateCommittedShard(Path shardsDir,
                                              Path keysDir,
                                              JobBinding expectedBinding,
                                              PartitionDescriptor descriptor)
      throws IOException, SQLException {
    if (Files.isSymbolicLink(shardsDir) || Files.isSymbolicLink(keysDir)) {
      throw new InvalidShardException("Refusing linked shards or keys directory");
    }
    Path realShardsDir = shardsDir.toRealPath();
    String expectedDbName = PartitionedJobManifest.shardSqliteFileName(descriptor.partitionIndex());
    String expectedManifestName = PartitionedJobManifest.shardManifestFileName(descriptor.partitionIndex());
    Path dbPath = realShardsDir.resolve(expectedDbName);
    Path manifestPath = realShardsDir.resolve(expectedManifestName);

    if (Files.isSymbolicLink(manifestPath) || Files.isSymbolicLink(dbPath)) {
      throw new InvalidShardException("Refusing symbolic link for shard " + descriptor.partitionIndex());
    }
    if (!Files.isRegularFile(manifestPath) || !Files.isRegularFile(dbPath)) {
      throw new InvalidShardException("Missing shard database or manifest for partition " + descriptor.partitionIndex());
    }
    if (!realShardsDir.equals(manifestPath.toRealPath().getParent())
        || !realShardsDir.equals(dbPath.toRealPath().getParent())) {
      throw new InvalidShardException("Shard path escapes shards directory for partition " + descriptor.partitionIndex());
    }
    if (Files.size(manifestPath) > 65536) {
      throw new InvalidShardException("Shard manifest exceeds size ceiling for partition " + descriptor.partitionIndex());
    }

    ShardManifest manifest;
    try {
      manifest = PartitionedJobManifest.readShardManifest(Files.readAllBytes(manifestPath));
    } catch (IOException e) {
      throw new InvalidShardException("Malformed shard manifest for partition " + descriptor.partitionIndex(), e);
    }

    verifyManifestBinding(manifest, expectedBinding, descriptor, expectedDbName);

    DatabaseStamp stampBefore = ServingContextFingerprint.captureDatabaseStamp(dbPath)
        .orElseThrow(() -> new InvalidShardException(
            "Shard SQLite missing, non-SQLite, or has active WAL/journal sidecar: " + dbPath));
    if (stampBefore.size() != manifest.shardBytes()) {
      throw new InvalidShardException("Shard byte length mismatch for partition " + descriptor.partitionIndex()
          + ": expected " + manifest.shardBytes() + ", got " + stampBefore.size());
    }
    String actualSha256 = ServingContextFingerprint.sha256File(dbPath);
    if (!manifest.shardSha256().equals(actualSha256)) {
      throw new InvalidShardException("Shard SHA-256 mismatch for partition " + descriptor.partitionIndex());
    }

    Path keyFile = keysDir.resolve(descriptor.keysFile());
    if (Files.isSymbolicLink(keyFile) || !Files.isRegularFile(keyFile)) {
      throw new InvalidShardException("Missing or linked partition key file: " + keyFile);
    }

    try (Connection conn = openReadOnlyShard(dbPath)) {
      try (Statement st = conn.createStatement();
           ResultSet rs = st.executeQuery("PRAGMA quick_check")) {
        if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1)) || rs.next()) {
          throw new InvalidShardException("SQLite PRAGMA quick_check failed for shard " + descriptor.partitionIndex());
        }
      }

      Map<String, String> meta = readShardMeta(conn);
      requireMeta(meta, META_SHARD_SCHEMA_VERSION, Integer.toString(PartitionedSuggestionsConfig.SHARD_SCHEMA_VERSION));
      requireMeta(meta, META_COMPILER_VERSION, Integer.toString(expectedBinding.compilerVersion()));
      requireMeta(meta, META_JOB_DIGEST, expectedBinding.jobDigest());
      requireMeta(meta, META_CONTEXT_DIGEST, expectedBinding.servingContext().contextDigest());
      requireMeta(meta, META_INPUT_LIST_SHA256, expectedBinding.inputListSha256());
      requireMeta(meta, META_PARTITION_INDEX, Integer.toString(descriptor.partitionIndex()));
      requireMeta(meta, META_PARTITION_COUNT, Integer.toString(expectedBinding.partitionCount()));
      requireMeta(meta, META_KEYS_SHA256, descriptor.keysSha256());
      requireMeta(meta, META_SHARD_PAYLOAD_DIGEST, manifest.shardPayloadDigest());

      // Verify every entry matches the expected key stream 1-to-1 and recompute canonical payload digest.
      MessageDigest md = ServingContextFingerprint.sha256();
      Map<Integer, EntryShape> shapes = new HashMap<>();
      int readyCount = 0;
      int unsupportedCount = 0;
      int expectedSeq = 0;
      try (ExternalQueryPlanner.PartitionKeyStream expectedKeys = new ExternalQueryPlanner.PartitionKeyStream(keyFile);
           Statement st = conn.createStatement();
           ResultSet rs = st.executeQuery(
               "SELECT seq, q, status, reason, class_groups, branch_groups, has_window_10, "
                   + "primary_members, total_blob_bytes FROM shard_entry ORDER BY seq")) {
        while (rs.next()) {
          int seq = rs.getInt(1);
          String q = rs.getString(2);
          String status = rs.getString(3);
          String reason = rs.getString(4);
          int classGroups = rs.getInt(5);
          int branchGroups = rs.getInt(6);
          int hasWindow10 = rs.getInt(7);
          long primaryMembers = rs.getLong(8);
          long totalBlobBytes = rs.getLong(9);

          if (!expectedKeys.hasNext()) {
            throw new InvalidShardException("Shard " + descriptor.partitionIndex() + " contains extra entries");
          }
          String expectedKey = expectedKeys.next();
          if (seq != expectedSeq || !expectedKey.equals(q)) {
            throw new InvalidShardException("Shard " + descriptor.partitionIndex()
                + " entry mismatch at seq=" + expectedSeq);
          }
          if (GroupedSuggestionsContract.STATUS_READY.equals(status)) {
            if (classGroups < 0 || classGroups > GroupedSuggestionsContract.MAX_GROUP_DEPTH
                || branchGroups < 0 || branchGroups > GroupedSuggestionsContract.MAX_GROUP_DEPTH
                || (hasWindow10 != 0 && hasWindow10 != 1)
                || primaryMembers < 0 || totalBlobBytes < 0) {
              throw new InvalidShardException("Out-of-range shard_entry counts at seq=" + seq);
            }
            readyCount++;
          } else if (GroupedSuggestionsContract.STATUS_UNSUPPORTED.equals(status)) {
            if (reason == null || classGroups != 0 || branchGroups != 0
                || hasWindow10 != 0 || primaryMembers != 0 || totalBlobBytes != 0) {
              throw new InvalidShardException("Invalid UNSUPPORTED shard_entry at seq=" + seq);
            }
            unsupportedCount++;
          } else {
            throw new InvalidShardException("Unknown shard_entry status: " + status);
          }
          shapes.put(seq, new EntryShape(status, classGroups, branchGroups, hasWindow10 == 1, totalBlobBytes));
          updateShardEntryDigest(md, seq, q, status, reason, classGroups, branchGroups, hasWindow10,
              primaryMembers, totalBlobBytes);
          expectedSeq++;
        }
        if (expectedKeys.hasNext() || expectedSeq != descriptor.keyCount()) {
          throw new InvalidShardException("Shard " + descriptor.partitionIndex()
              + " missing entries: saw " + expectedSeq + ", expected " + descriptor.keyCount());
        }
      }

      if (readyCount != manifest.candidateReadyQueries() || unsupportedCount != manifest.unsupportedQueries()) {
        throw new InvalidShardException("Shard entry status counts disagree with shard manifest");
      }

      Map<String, Integer> headCounts = new HashMap<>();
      Map<Integer, Long> blobBytesBySeq = new HashMap<>();
      try (Statement st = conn.createStatement();
           ResultSet rs = st.executeQuery(
               "SELECT seq, kind, window, pos, members FROM shard_head ORDER BY seq, kind, window, pos")) {
        while (rs.next()) {
          int seq = rs.getInt(1);
          String kind = rs.getString(2);
          int window = rs.getInt(3);
          int pos = rs.getInt(4);
          byte[] blob = rs.getBytes(5);
          EntryShape shape = shapes.get(seq);
          if (shape == null || !GroupedSuggestionsContract.STATUS_READY.equals(shape.status())) {
            throw new InvalidShardException("Orphan or unsupported shard_head row at seq=" + seq);
          }
          if (!SearchRequest.TYPE_CLASS.equals(kind) && !SearchRequest.TYPE_BRANCH.equals(kind)) {
            throw new InvalidShardException("Invalid shard_head kind: " + kind);
          }
          if (window != GroupedSuggestionsContract.LIMIT_LARGE
              && !(window == GroupedSuggestionsContract.LIMIT_SMALL && shape.hasWindow10())) {
            throw new InvalidShardException("Unexpected shard_head window " + window + " at seq=" + seq);
          }
          if (blob == null || blob.length == 0) {
            throw new InvalidShardException("Empty shard_head blob at seq=" + seq);
          }
          String countKey = seq + "\0" + kind + "\0" + window;
          int expectedPos = headCounts.getOrDefault(countKey, 0);
          if (pos != expectedPos) {
            throw new InvalidShardException("Non-contiguous shard_head pos at seq=" + seq);
          }
          headCounts.put(countKey, expectedPos + 1);
          blobBytesBySeq.merge(seq, (long) blob.length, Long::sum);
          updateShardHeadDigest(md, seq, kind, window, pos, blob);
        }
      }

      for (var entry : shapes.entrySet()) {
        int seq = entry.getKey();
        EntryShape shape = entry.getValue();
        if (!GroupedSuggestionsContract.STATUS_READY.equals(shape.status())) {
          continue;
        }
        int c25 = headCounts.getOrDefault(seq + "\0" + SearchRequest.TYPE_CLASS + "\0" + GroupedSuggestionsContract.LIMIT_LARGE, 0);
        int b25 = headCounts.getOrDefault(seq + "\0" + SearchRequest.TYPE_BRANCH + "\0" + GroupedSuggestionsContract.LIMIT_LARGE, 0);
        if (c25 != shape.classGroups() || b25 != shape.branchGroups()) {
          throw new InvalidShardException("Incomplete shard_head rows at seq=" + seq);
        }
        if (shape.hasWindow10()) {
          int c10 = headCounts.getOrDefault(seq + "\0" + SearchRequest.TYPE_CLASS + "\0" + GroupedSuggestionsContract.LIMIT_SMALL, 0);
          int b10 = headCounts.getOrDefault(seq + "\0" + SearchRequest.TYPE_BRANCH + "\0" + GroupedSuggestionsContract.LIMIT_SMALL, 0);
          if (c10 != Math.min(shape.classGroups(), GroupedSuggestionsContract.LIMIT_SMALL)
              || b10 != Math.min(shape.branchGroups(), GroupedSuggestionsContract.LIMIT_SMALL)) {
            throw new InvalidShardException("Incomplete window-10 shard_head rows at seq=" + seq);
          }
        }
        long observedBytes = blobBytesBySeq.getOrDefault(seq, 0L);
        if (observedBytes != shape.totalBlobBytes()) {
          throw new InvalidShardException("Shard blob byte total mismatch at seq=" + seq);
        }
      }

      String actualPayloadDigest = ServingContextFingerprint.hex(md);
      if (!manifest.shardPayloadDigest().equals(actualPayloadDigest)) {
        throw new InvalidShardException("Shard payload digest mismatch for partition " + descriptor.partitionIndex());
      }
    }

    DatabaseStamp stampAfter = ServingContextFingerprint.captureDatabaseStamp(dbPath)
        .orElseThrow(() -> new InvalidShardException("Shard changed during validation: " + dbPath));
    if (!stampBefore.equals(stampAfter)) {
      throw new InvalidShardException("Shard file changed during validation: " + dbPath);
    }
    return manifest;
  }

  static Connection openReadOnlyShard(Path dbPath) throws SQLException {
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath().normalize()
        + "?open_mode=" + SQLiteOpenMode.READONLY.flag;
    Connection conn = DriverManager.getConnection(url);
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA query_only = ON");
    } catch (SQLException | RuntimeException e) {
      closeQuietly(conn);
      throw e;
    }
    return conn;
  }

  private static void verifyManifestBinding(ShardManifest manifest,
                                            JobBinding expected,
                                            PartitionDescriptor desc,
                                            String expectedDbName) throws InvalidShardException {
    if (manifest.shardSchemaVersion() != PartitionedSuggestionsConfig.SHARD_SCHEMA_VERSION) {
      throw new InvalidShardException("Unsupported shardSchemaVersion: " + manifest.shardSchemaVersion());
    }
    if (manifest.compilerVersion() != expected.compilerVersion()) {
      throw new InvalidShardException("Compiler version mismatch in shard " + desc.partitionIndex()
          + ": expected " + expected.compilerVersion() + ", got " + manifest.compilerVersion());
    }
    if (!expected.jobDigest().equals(manifest.jobDigest())) {
      throw new InvalidShardException("Stale or mismatched jobDigest in shard " + desc.partitionIndex());
    }
    if (!expected.servingContext().contextDigest().equals(manifest.contextDigest())) {
      throw new InvalidShardException("Stale serving context digest in shard " + desc.partitionIndex());
    }
    if (!expected.allowedOntologiesDigest().equals(manifest.allowedOntologiesDigest())) {
      throw new InvalidShardException("Visibility allowlist mismatch in shard " + desc.partitionIndex());
    }
    if (!expected.inputListSha256().equals(manifest.inputListSha256())) {
      throw new InvalidShardException("Input list digest mismatch in shard " + desc.partitionIndex());
    }
    if (!expected.normalizationVersion().equals(manifest.normalizationVersion())) {
      throw new InvalidShardException("Normalization version mismatch in shard " + desc.partitionIndex());
    }
    if (!expected.servingContext().rankingConfig().equals(manifest.rankingConfig())) {
      throw new InvalidShardException("Ranking configuration mismatch in shard " + desc.partitionIndex());
    }
    if (!expected.bounds().equals(manifest.bounds())) {
      throw new InvalidShardException("BuildBounds mismatch in shard " + desc.partitionIndex());
    }
    if (manifest.partitionIndex() != desc.partitionIndex()
        || manifest.partitionCount() != expected.partitionCount()
        || manifest.globalStartIndex() != desc.globalStartIndex()
        || manifest.globalEndIndex() != desc.globalEndIndex()
        || manifest.keyCount() != desc.keyCount()
        || !desc.firstKey().equals(manifest.firstKey())
        || !desc.lastKey().equals(manifest.lastKey())
        || !desc.keysSha256().equals(manifest.keysSha256())) {
      throw new InvalidShardException("Partition range or key digest mismatch (possible swapped shard) for partition "
          + desc.partitionIndex());
    }
    if (!expectedDbName.equals(manifest.shardFile())) {
      throw new InvalidShardException("Unexpected shardFile name: " + manifest.shardFile());
    }
    if (manifest.evaluatedQueries() != desc.keyCount()
        || manifest.candidateReadyQueries() + manifest.unsupportedQueries() != desc.keyCount()) {
      throw new InvalidShardException("Inconsistent shard query counts in partition " + desc.partitionIndex());
    }
  }

  private static String computeShardPayloadDigest(Connection db) throws SQLException {
    MessageDigest md = ServingContextFingerprint.sha256();
    try (Statement st = db.createStatement();
         ResultSet rs = st.executeQuery(
             "SELECT seq, q, status, reason, class_groups, branch_groups, has_window_10, "
                 + "primary_members, total_blob_bytes FROM shard_entry ORDER BY seq")) {
      while (rs.next()) {
        updateShardEntryDigest(md,
            rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4),
            rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getLong(8), rs.getLong(9));
      }
    }
    try (Statement st = db.createStatement();
         ResultSet rs = st.executeQuery(
             "SELECT seq, kind, window, pos, members FROM shard_head ORDER BY seq, kind, window, pos")) {
      while (rs.next()) {
        updateShardHeadDigest(md, rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getBytes(5));
      }
    }
    return ServingContextFingerprint.hex(md);
  }

  private static void updateShardEntryDigest(MessageDigest md, int seq, String q, String status,
                                             @Nullable String reason, int classGroups, int branchGroups,
                                             int hasWindow10, long primaryMembers, long totalBlobBytes) {
    ServingContextFingerprint.updateField(md, "SE");
    ServingContextFingerprint.updateField(md, Integer.toString(seq));
    ServingContextFingerprint.updateField(md, q);
    ServingContextFingerprint.updateField(md, status);
    ServingContextFingerprint.updateField(md, reason);
    ServingContextFingerprint.updateField(md, Integer.toString(classGroups));
    ServingContextFingerprint.updateField(md, Integer.toString(branchGroups));
    ServingContextFingerprint.updateField(md, Integer.toString(hasWindow10));
    ServingContextFingerprint.updateField(md, Long.toString(primaryMembers));
    ServingContextFingerprint.updateField(md, Long.toString(totalBlobBytes));
  }

  private static void updateShardHeadDigest(MessageDigest md, int seq, String kind, int window, int pos, byte[] blob) {
    ServingContextFingerprint.updateField(md, "SH");
    ServingContextFingerprint.updateField(md, Integer.toString(seq));
    ServingContextFingerprint.updateField(md, kind);
    ServingContextFingerprint.updateField(md, Integer.toString(window));
    ServingContextFingerprint.updateField(md, Integer.toString(pos));
    ServingContextFingerprint.updateBytes(md, blob);
  }

  private static Map<String, String> readShardMeta(Connection conn) throws SQLException {
    Map<String, String> meta = new HashMap<>();
    try (Statement st = conn.createStatement();
         ResultSet rs = st.executeQuery("SELECT key, value FROM shard_meta")) {
      while (rs.next()) {
        meta.put(rs.getString(1), rs.getString(2));
      }
    }
    return meta;
  }

  private static void requireMeta(Map<String, String> meta, String key, String expected) throws InvalidShardException {
    String actual = meta.get(key);
    if (!expected.equals(actual)) {
      throw new InvalidShardException("Shard meta mismatch for '" + key + "': expected '"
          + expected + "', got '" + actual + "'");
    }
  }

  private static void insertMeta(PreparedStatement ps, String key, String value) throws SQLException {
    ps.setString(1, key);
    ps.setString(2, value);
    ps.executeUpdate();
  }

  static void writeFsyncedFile(Path file, byte[] bytes) throws IOException {
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      ByteBuffer buf = ByteBuffer.wrap(bytes);
      while (buf.hasRemaining()) {
        ch.write(buf);
      }
      ch.force(true);
    }
  }

  static void moveFileAtomically(Path source, Path target) throws IOException {
    try {
      Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void closeQuietly(@Nullable AutoCloseable closeable) {
    if (closeable == null) {
      return;
    }
    try {
      closeable.close();
    } catch (Exception ignored) {
      // Best-effort cleanup.
    }
  }

  private static void deleteQuietly(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException ignored) {
      // Best-effort cleanup.
    }
  }

  private record EntryShape(String status, int classGroups, int branchGroups, boolean hasWindow10,
                            long totalBlobBytes) {}
}
