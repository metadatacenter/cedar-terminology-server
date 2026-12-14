package org.metadatacenter.terms.completion;

import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildCounters;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.Manifest;
import org.metadatacenter.terms.completion.PartitionedJobManifest.JobBinding;
import org.metadatacenter.terms.completion.PartitionedJobManifest.PartitionDescriptor;
import org.metadatacenter.terms.completion.PartitionedJobManifest.ShardManifest;
import org.metadatacenter.terms.completion.PartitionedShardStore.InvalidShardException;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.CancellationSignal;
import org.metadatacenter.terms.search.SearchRequest;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Deterministic ordered shard merger producing the exact immutable {@code suggestions.sqlite} and
 * {@code manifest.json} artifact consumed by {@link GroupedSuggestionsReader}.
 *
 * <p>Validates the full shard set before reading any rows (rejecting missing, duplicate, extra,
 * linked, stale, swapped, or corrupt shards), streams partitions strictly in order
 * {@code 0 .. P-1} with one read-only shard connection at a time, and enforces global
 * {@code maxTotalPayloadBytes} budget semantics independent of worker thread completion order.
 */
final class PartitionedShardMerger {

  private PartitionedShardMerger() {}

  /** Staged merge result ready for final freshness check and atomic promotion. */
  record MergeResult(
      Manifest manifest,
      byte[] manifestBytes,
      List<ShardManifest> verifiedShards,
      long totalShardBytes) {}

  static MergeResult merge(Path shardsDir,
                           Path keysDir,
                           Path stagingDir,
                           JobBinding jobBinding,
                           List<PartitionDescriptor> partitions,
                           CancellationSignal cancel,
                           long startedNanos) throws IOException, SQLException {
    if (Files.isSymbolicLink(shardsDir) || Files.isSymbolicLink(keysDir) || Files.isSymbolicLink(stagingDir)) {
      throw new InvalidShardException("Refusing linked directory during shard merge");
    }
    ExternalQueryPlanner.checkBudget(cancel, jobBinding.bounds(), startedNanos);

    // 1. Verify exact shard inventory: reject missing, extra, duplicate, temporary, or linked files.
    Set<String> expectedFiles = new HashSet<>(partitions.size() * 2);
    for (PartitionDescriptor p : partitions) {
      expectedFiles.add(PartitionedJobManifest.shardSqliteFileName(p.partitionIndex()));
      expectedFiles.add(PartitionedJobManifest.shardManifestFileName(p.partitionIndex()));
    }
    Set<String> actualFiles = new HashSet<>();
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(shardsDir)) {
      for (Path entry : stream) {
        if (Files.isSymbolicLink(entry)) {
          throw new InvalidShardException("Refusing symbolic link in shards directory: " + entry.getFileName());
        }
        String name = entry.getFileName().toString();
        if (!expectedFiles.contains(name)) {
          throw new InvalidShardException("Unexpected, duplicate, or uncommitted file in shards directory: " + name);
        }
        if (!Files.isRegularFile(entry)) {
          throw new InvalidShardException("Non-regular file in shards directory: " + name);
        }
        actualFiles.add(name);
      }
    }
    if (actualFiles.size() != expectedFiles.size()) {
      for (String req : expectedFiles) {
        if (!actualFiles.contains(req)) {
          throw new InvalidShardException("Missing required shard artifact before merge: " + req);
        }
      }
      throw new InvalidShardException("Incomplete shard inventory before merge");
    }

    // 2. Validate every committed shard in partition order before writing final artifact.
    List<ShardManifest> verifiedShards = new ArrayList<>(partitions.size());
    long totalShardBytes = 0L;
    for (PartitionDescriptor descriptor : partitions) {
      ExternalQueryPlanner.checkBudget(cancel, jobBinding.bounds(), startedNanos);
      ShardManifest shardManifest = PartitionedShardStore.validateCommittedShard(
          shardsDir, keysDir, jobBinding, descriptor);
      verifiedShards.add(shardManifest);
      totalShardBytes += shardManifest.shardBytes();
    }

    // 3. Stream verified shards in global sorted order into the exact serving SQLite schema.
    Path stagedDb = stagingDir.resolve(GroupedSuggestionsContract.ARTIFACT_FILE);
    Path stagedManifest = stagingDir.resolve(GroupedSuggestionsContract.MANIFEST_FILE);
    Files.createFile(stagedDb);

    BuildBounds bounds = jobBinding.bounds();
    int evaluated = 0;
    int materialized = 0;
    int emptyMaterialized = 0;
    int unsupported = 0;
    int unsupportedOversizedGroup = 0;
    int unsupportedQueryBudget = 0;
    int unsupportedStorageBudget = 0;
    long totalClassGroups = 0L;
    long totalBranchGroups = 0L;
    long totalMembers = 0L;
    long cumulativePayloadBytes = 0L;
    String prevGlobalQuery = null;

    String payloadDigest;
    String generationId;

    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + stagedDb)) {
      try (Statement st = db.createStatement()) {
        st.execute("PRAGMA page_size = 4096");
        st.execute("PRAGMA journal_mode = DELETE");
        st.execute("PRAGMA synchronous = FULL");
        st.execute("PRAGMA temp_store = MEMORY");
      }
      db.setAutoCommit(false);
      try (Statement st = db.createStatement()) {
        st.execute("""
            CREATE TABLE meta (
              key   TEXT PRIMARY KEY,
              value TEXT NOT NULL
            ) WITHOUT ROWID""");
        st.execute("""
            CREATE TABLE query_entry (
              q              TEXT PRIMARY KEY,
              status         TEXT NOT NULL,
              reason         TEXT,
              class_groups   INTEGER NOT NULL,
              branch_groups  INTEGER NOT NULL,
              has_window_10  INTEGER NOT NULL DEFAULT 0
            ) WITHOUT ROWID""");
        st.execute("""
            CREATE TABLE head (
              q        TEXT NOT NULL,
              kind     TEXT NOT NULL,
              window   INTEGER NOT NULL,
              pos      INTEGER NOT NULL,
              members  BLOB NOT NULL,
              PRIMARY KEY (q, kind, window, pos)
            ) WITHOUT ROWID""");
      }

      try (PreparedStatement insQuery = db.prepareStatement(
               "INSERT INTO query_entry(q, status, reason, class_groups, branch_groups, has_window_10) VALUES (?,?,?,?,?,?)");
           PreparedStatement insHead = db.prepareStatement(
               "INSERT INTO head(q, kind, window, pos, members) VALUES (?,?,?,?,?)")) {

        for (int p = 0; p < partitions.size(); p++) {
          ExternalQueryPlanner.checkBudget(cancel, bounds, startedNanos);
          PartitionDescriptor descriptor = partitions.get(p);
          Path shardPath = shardsDir.resolve(PartitionedJobManifest.shardSqliteFileName(descriptor.partitionIndex()));

          try (Connection shardConn = PartitionedShardStore.openReadOnlyShard(shardPath);
               PreparedStatement selEntries = shardConn.prepareStatement(
                   "SELECT seq, q, status, reason, class_groups, branch_groups, has_window_10, "
                       + "primary_members, total_blob_bytes FROM shard_entry ORDER BY seq");
               PreparedStatement selHeads = shardConn.prepareStatement(
                   "SELECT pos, members FROM shard_head WHERE seq = ? AND kind = ? AND window = ? ORDER BY pos");
               ResultSet rs = selEntries.executeQuery()) {

            while (rs.next()) {
              ExternalQueryPlanner.checkBudget(cancel, bounds, startedNanos);
              int seq = rs.getInt(1);
              String query = rs.getString(2);
              String status = rs.getString(3);
              String reason = rs.getString(4);
              int classGroups = rs.getInt(5);
              int branchGroups = rs.getInt(6);
              int hasWindow10 = rs.getInt(7);
              long primaryMembers = rs.getLong(8);
              long totalBlobBytes = rs.getLong(9);

              if (prevGlobalQuery != null && query.compareTo(prevGlobalQuery) <= 0) {
                throw new InvalidShardException(
                    "Duplicate or out-of-order key across shard boundary at partition " + p + ": " + query);
              }
              prevGlobalQuery = query;
              evaluated++;

              if (GroupedSuggestionsContract.STATUS_UNSUPPORTED.equals(status)) {
                insQuery.setString(1, query);
                insQuery.setString(2, GroupedSuggestionsContract.STATUS_UNSUPPORTED);
                insQuery.setString(3, reason);
                insQuery.setInt(4, 0);
                insQuery.setInt(5, 0);
                insQuery.setInt(6, 0);
                insQuery.executeUpdate();
                unsupported++;
                if (reason != null) {
                  switch (reason) {
                    case GroupedSuggestionsContract.REASON_GROUP_MEMBER_LIMIT,
                         GroupedSuggestionsContract.REASON_GROUP_BYTE_LIMIT -> unsupportedOversizedGroup++;
                    case GroupedSuggestionsContract.REASON_QUERY_BUDGET_LIMIT -> unsupportedQueryBudget++;
                    case GroupedSuggestionsContract.REASON_STORAGE_BUDGET_LIMIT -> unsupportedStorageBudget++;
                    default -> { }
                  }
                }
                continue;
              }

              // Enforce global storage budget strictly in canonical sorted query order,
              // matching GroupedSuggestionsBuilder.serializeAndCheckBounds identically.
              if (cumulativePayloadBytes + totalBlobBytes > bounds.maxTotalPayloadBytes()) {
                insQuery.setString(1, query);
                insQuery.setString(2, GroupedSuggestionsContract.STATUS_UNSUPPORTED);
                insQuery.setString(3, GroupedSuggestionsContract.REASON_STORAGE_BUDGET_LIMIT);
                insQuery.setInt(4, 0);
                insQuery.setInt(5, 0);
                insQuery.setInt(6, 0);
                insQuery.executeUpdate();
                unsupported++;
                unsupportedStorageBudget++;
                continue;
              }

              insQuery.setString(1, query);
              insQuery.setString(2, GroupedSuggestionsContract.STATUS_READY);
              insQuery.setNull(3, java.sql.Types.VARCHAR);
              insQuery.setInt(4, classGroups);
              insQuery.setInt(5, branchGroups);
              insQuery.setInt(6, hasWindow10);
              insQuery.executeUpdate();

              long copiedBytes = 0L;
              copiedBytes += copyHeads(selHeads, insHead, seq, query, SearchRequest.TYPE_CLASS,
                  GroupedSuggestionsContract.LIMIT_LARGE, classGroups);
              copiedBytes += copyHeads(selHeads, insHead, seq, query, SearchRequest.TYPE_BRANCH,
                  GroupedSuggestionsContract.LIMIT_LARGE, branchGroups);
              if (hasWindow10 == 1) {
                copiedBytes += copyHeads(selHeads, insHead, seq, query, SearchRequest.TYPE_CLASS,
                    GroupedSuggestionsContract.LIMIT_SMALL,
                    Math.min(classGroups, GroupedSuggestionsContract.LIMIT_SMALL));
                copiedBytes += copyHeads(selHeads, insHead, seq, query, SearchRequest.TYPE_BRANCH,
                    GroupedSuggestionsContract.LIMIT_SMALL,
                    Math.min(branchGroups, GroupedSuggestionsContract.LIMIT_SMALL));
              }
              if (copiedBytes != totalBlobBytes) {
                throw new InvalidShardException("Merged head blob bytes disagreed with shard entry for query: " + query);
              }

              materialized++;
              if (classGroups == 0 && branchGroups == 0) {
                emptyMaterialized++;
              }
              totalClassGroups += classGroups;
              totalBranchGroups += branchGroups;
              totalMembers += primaryMembers;
              cumulativePayloadBytes += totalBlobBytes;
            }
          }
        }
      }

      if (evaluated != jobBinding.uniqueQueryCount()) {
        throw new InvalidShardException(
            "Merged query count " + evaluated + " disagrees with job uniqueQueryCount " + jobBinding.uniqueQueryCount());
      }

      payloadDigest = GroupedSuggestionsBuilder.computePayloadDigestFromDb(db);
      generationId = GroupedSuggestionsBuilder.computeGenerationId(
          jobBinding.servingContext().contextDigest(),
          payloadDigest,
          jobBinding.inputListSha256(),
          bounds,
          jobBinding.blankLines(),
          jobBinding.duplicateInputs(),
          jobBinding.excludedInvalid());

      try (PreparedStatement insMeta = db.prepareStatement("INSERT INTO meta(key, value) VALUES (?,?)")) {
        GroupedSuggestionsBuilder.insertMeta(insMeta, GroupedSuggestionsStore.META_SCHEMA_VERSION,
            Integer.toString(GroupedSuggestionsContract.SCHEMA_VERSION));
        GroupedSuggestionsBuilder.insertMeta(insMeta, GroupedSuggestionsStore.META_FORMAT,
            GroupedSuggestionsContract.FORMAT);
        GroupedSuggestionsBuilder.insertMeta(insMeta, GroupedSuggestionsStore.META_GENERATION_ID, generationId);
        GroupedSuggestionsBuilder.insertMeta(insMeta, GroupedSuggestionsStore.META_CONTEXT_DIGEST,
            jobBinding.servingContext().contextDigest());
        GroupedSuggestionsBuilder.insertMeta(insMeta, GroupedSuggestionsStore.META_PAYLOAD_DIGEST, payloadDigest);
        GroupedSuggestionsBuilder.insertMeta(insMeta, GroupedSuggestionsStore.META_MATERIALIZED_QUERIES,
            Integer.toString(materialized));
        GroupedSuggestionsBuilder.insertMeta(insMeta, GroupedSuggestionsStore.META_UNSUPPORTED_QUERIES,
            Integer.toString(unsupported));
      }
      db.commit();
    }

    BuildCounters counters = new BuildCounters(
        jobBinding.rawLines(),
        jobBinding.blankLines(),
        jobBinding.duplicateInputs(),
        jobBinding.excludedInvalid(),
        evaluated,
        materialized,
        emptyMaterialized,
        unsupported,
        unsupportedOversizedGroup,
        unsupportedQueryBudget,
        unsupportedStorageBudget,
        totalClassGroups,
        totalBranchGroups,
        totalMembers);

    long artifactBytes = Files.size(stagedDb);
    String artifactSha256 = ServingContextFingerprint.sha256File(stagedDb);
    Manifest manifest = new Manifest(
        GroupedSuggestionsContract.SCHEMA_VERSION,
        GroupedSuggestionsContract.FORMAT,
        generationId,
        GroupedSuggestionsContract.ARTIFACT_FILE,
        artifactBytes,
        artifactSha256,
        payloadDigest,
        jobBinding.inputListSha256(),
        GroupedSuggestionsContract.ALLOWED_LIMITS,
        GroupedSuggestionsContract.MAX_GROUP_DEPTH,
        bounds,
        counters,
        jobBinding.servingContext());

    byte[] manifestBytes = GroupedSuggestionsBuilder.writeCanonicalManifest(manifest);
    Files.write(stagedManifest, manifestBytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);

    // Full staging integrity validation using the exact serving store validator (including every blob).
    try (GroupedSuggestionsStore validator = GroupedSuggestionsStore.openReadOnly(stagedDb, 1)) {
      validator.verifyIntegrity(manifest, true);
    }

    return new MergeResult(manifest, manifestBytes, List.copyOf(verifiedShards), totalShardBytes);
  }

  private static long copyHeads(PreparedStatement selHeads,
                                PreparedStatement insHead,
                                int seq,
                                String query,
                                String kind,
                                int window,
                                int expectedRows) throws SQLException, InvalidShardException {
    if (expectedRows == 0) {
      return 0L;
    }
    selHeads.setInt(1, seq);
    selHeads.setString(2, kind);
    selHeads.setInt(3, window);
    int copied = 0;
    long bytes = 0L;
    try (ResultSet rs = selHeads.executeQuery()) {
      while (rs.next()) {
        int pos = rs.getInt(1);
        byte[] blob = rs.getBytes(2);
        if (pos != copied || blob == null || blob.length == 0) {
          throw new InvalidShardException("Corrupt head row during merge for query " + query
              + " (" + kind + "/" + window + ")");
        }
        insHead.setString(1, query);
        insHead.setString(2, kind);
        insHead.setInt(3, window);
        insHead.setInt(4, pos);
        insHead.setBytes(5, blob);
        insHead.executeUpdate();
        bytes += blob.length;
        copied++;
      }
    }
    if (copied != expectedRows) {
      throw new InvalidShardException("Incomplete head rows during merge for query " + query
          + ": expected " + expectedRows + ", got " + copied);
    }
    return bytes;
  }
}
