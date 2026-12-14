package org.metadatacenter.terms.completion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildResult;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilderAndParityTest.SyntheticFixture;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SearchSuggestionsResponse;
import org.metadatacenter.terms.completion.PartitionedShardStore.InvalidShardException;
import org.metadatacenter.terms.completion.PartitionedSuggestionsBuilder.LifecycleHook;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.CancellationSignal;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionOptions;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionedBuildResult;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checkpointing, safe resume, shard tamper/swap/symlink/duplicate/missing rejection, writer
 * isolation, freshness gates, failure cleanup, resource limits, and concurrent reader tests for
 * {@link PartitionedSuggestionsBuilder}.
 */
class PartitionedSuggestionsResilienceTest {

  @TempDir
  Path tempDir;

  private static List<String> sampleQueries() {
    return List.of(
        "aquifere", "cell", "cellular", "CL:0000066", "ecole", "epitheliocyte",
        "GO_0005634", "homonym", "melanome", "protein", "protein k", "protein kinase",
        "win", "win branch", "細胞");
  }

  @Test
  void interruptedBuildResumesSafelyAndProducesByteIdenticalOutputWhilePreservingPriorCurrent() throws Exception {
    SyntheticFixture fx = PartitionedSuggestionsDifferentialTest.createExtendedFixture(tempDir);
    Path outDir = tempDir.resolve("published");
    Path spillDir = tempDir.resolve("work-resume");

    // 1. Publish initial generation G1 so we prove prior CURRENT remains readable across failures.
    BuildResult g1 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), List.of("cell"),
        outDir, RankingConfig.defaults(), BuildBounds.defaults()));
    String g1Pointer = Files.readString(g1.currentPointerFile(), StandardCharsets.UTF_8);

    // Build serial oracle for G2 (15 queries).
    List<String> g2Queries = sampleQueries();
    BuildResult serialG2 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), g2Queries,
        tempDir.resolve("serial-g2"), RankingConfig.defaults(), BuildBounds.defaults()));

    // 2. Run partitioned build (5 partitions, 1 worker) and cancel cleanly after 2 shards commit!
    CancellationSignal cancel = new CancellationSignal();
    AtomicInteger committedCount = new AtomicInteger(0);
    LifecycleHook cancelAfterTwo = new LifecycleHook() {
      @Override
      public void afterShardCommitted(int partitionIndex, Path shardsDir) {
        if (committedCount.incrementAndGet() >= 2) {
          cancel.cancel("Simulated interruption after 2 shards");
        }
      }
    };

    BuildConfig g2Config = BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), g2Queries,
        outDir, RankingConfig.defaults(), BuildBounds.defaults());
    PartitionOptions resumeOpts = PartitionOptions.defaults(BuildBounds.defaults())
        .withPartitions(5)
        .withWorkers(1)
        .withSpillDir(spillDir)
        .withResume(true);

    IOException cancelledEx = assertThrows(IOException.class,
        () -> PartitionedSuggestionsBuilder.build(g2Config, resumeOpts, cancel, cancelAfterTwo));
    assertTrue(Objects.requireNonNull(cancelledEx.getMessage()).contains("cancelled"), cancelledEx.getMessage());

    // Prior CURRENT pointer is untouched and still readable!
    assertEquals(g1Pointer, Files.readString(g1.currentPointerFile(), StandardCharsets.UTF_8));
    // Leave an uncommitted .tmp. file behind to verify resume cleans stray temp artifacts.
    Path strayTmp = spillDir.resolve("shards/shard-00000.sqlite.tmp.01234567-1234-1234-1234-0123456789ab");
    Files.writeString(strayTmp, "half-written-bytes", StandardCharsets.UTF_8);

    // 3. Resume the interrupted build -> reuses 2 verified shards, runs 3 pending, promotes G2!
    PartitionedBuildResult resumed = PartitionedSuggestionsBuilder.build(
        g2Config, resumeOpts.withWorkers(3), new CancellationSignal(), LifecycleHook.NOOP);
    assertEquals(2, resumed.metrics().resumedShards());
    assertEquals(3, resumed.metrics().executedShards());
    assertEquals(serialG2.manifest(), resumed.buildResult().manifest());
    assertArrayEquals(
        Files.readAllBytes(serialG2.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)),
        Files.readAllBytes(resumed.buildResult().generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));
    assertFalse(Files.exists(spillDir), "Work dir cleaned up after resumed promotion");
  }

  @Test
  void rejectsStaleCheckpointsOnCatalogIndexSnapshotVisibilityRankingInputBoundsAndCompilerChanges() throws Exception {
    SyntheticFixture fx = PartitionedSuggestionsDifferentialTest.createExtendedFixture(tempDir);
    Path outDir = tempDir.resolve("out");
    List<String> queries = sampleQueries();

    // Helper: create a valid partially-completed checkpoint directory (2 of 4 shards committed).
    Path baseWork = tempDir.resolve("checkpoint-base");
    createPartialCheckpoint(fx, queries, outDir, baseWork, 4, 2);

    BuildConfig baseConfig = BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
        outDir, RankingConfig.defaults(), BuildBounds.defaults());
    PartitionOptions baseResume = PartitionOptions.defaults(BuildBounds.defaults())
        .withPartitions(4).withWorkers(2).withSpillDir(baseWork).withResume(true);

    // 1. Visibility allowlist change (narrowed) -> MUST reject resume!
    Path visWork = copyDir(baseWork, tempDir.resolve("work-vis"));
    assertThrows(InvalidShardException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), Set.of("CL", "GO"), queries,
            outDir, RankingConfig.defaults(), BuildBounds.defaults()),
        baseResume.withSpillDir(visWork)));

    // 2. Ranking config change -> MUST reject resume!
    Path rankWork = copyDir(baseWork, tempDir.resolve("work-rank"));
    assertThrows(InvalidShardException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            outDir, new RankingConfig(false, false, 0.12, 0.06, 0.15), BuildBounds.defaults()),
        baseResume.withSpillDir(rankWork)));

    // 3. Altered input list -> MUST reject resume!
    Path inputWork = copyDir(baseWork, tempDir.resolve("work-input"));
    List<String> alteredQueries = new ArrayList<>(queries);
    alteredQueries.add("extra-altered-key");
    assertThrows(InvalidShardException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), alteredQueries,
            outDir, RankingConfig.defaults(), BuildBounds.defaults()),
        baseResume.withSpillDir(inputWork)));

    // 4. Altered BuildBounds -> MUST reject resume!
    Path boundsWork = copyDir(baseWork, tempDir.resolve("work-bounds"));
    BuildBounds otherBounds = new BuildBounds(10_000, 500, 128, BuildBounds.DEFAULT_MAX_GROUP_BYTES,
        BuildBounds.DEFAULT_MAX_TOTAL_MEMBERS_PER_QUERY, BuildBounds.DEFAULT_MAX_QUERY_BYTES,
        BuildBounds.DEFAULT_MAX_TOTAL_PAYLOAD_BYTES, 0);
    assertThrows(InvalidShardException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            outDir, RankingConfig.defaults(), otherBounds),
        baseResume.withSpillDir(boundsWork)));

    // 5. Altered compilerVersion in job-manifest.json -> MUST reject resume!
    Path compilerWork = copyDir(baseWork, tempDir.resolve("work-compiler"));
    Path jobManPath = compilerWork.resolve("job-manifest.json");
    String jobJson = Files.readString(jobManPath, StandardCharsets.UTF_8)
        .replace("\"compilerVersion\" : 1", "\"compilerVersion\" : 99");
    Files.writeString(jobManPath, jobJson, StandardCharsets.UTF_8);
    assertThrows(InvalidShardException.class, () -> PartitionedSuggestionsBuilder.build(
        baseConfig, baseResume.withSpillDir(compilerWork)));

    // 6. Catalog mutation (ranking prior updated) -> MUST reject resume!
    Path catalogWork = copyDir(baseWork, tempDir.resolve("work-catalog"));
    try (CatalogStore writer = CatalogStore.openFile(fx.catalogPath().toString())) {
      writer.upsertPriors(List.of(
          new CatalogStore.OntologyPrior("GO", 0.99, false, "{}", "v1", "2026-12-09T00:00:00Z")));
    }
    assertThrows(InvalidShardException.class, () -> PartitionedSuggestionsBuilder.build(
        baseConfig, baseResume.withSpillDir(catalogWork)));

    // 7. Snapshot replacement (same bytes, new inode) -> MUST reject resume!
    SyntheticFixture fxSnap = PartitionedSuggestionsDifferentialTest.createExtendedFixture(tempDir.resolve("snap-fx"));
    Path snapWork = tempDir.resolve("work-snap");
    createPartialCheckpoint(fxSnap, queries, tempDir.resolve("out-snap"), snapWork, 4, 2);
    Path agroSnap = fxSnap.snapshots().get("AGRO");
    Path swappedSnap = tempDir.resolve("agro-replaced.sqlite");
    Files.copy(agroSnap, swappedSnap, StandardCopyOption.COPY_ATTRIBUTES);
    Files.move(swappedSnap, agroSnap, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    assertThrows(InvalidShardException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fxSnap.catalogPath(), fxSnap.indexPath(), fxSnap.authorized(), queries,
            tempDir.resolve("out-snap"), RankingConfig.defaults(), BuildBounds.defaults()),
        baseResume.withSpillDir(snapWork)));
  }

  @Test
  void rejectsSwappedLinkedCorruptTamperedDuplicateAndMissingShardsAndPreservesPriorPointer() throws Exception {
    SyntheticFixture fx = PartitionedSuggestionsDifferentialTest.createExtendedFixture(tempDir);
    Path outDir = tempDir.resolve("pub-tamper");
    List<String> queries = sampleQueries();

    // Publish healthy G1 first.
    BuildResult g1 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), List.of("cell"),
        outDir, RankingConfig.defaults(), BuildBounds.defaults()));
    String g1Pointer = Files.readString(g1.currentPointerFile(), StandardCharsets.UTF_8);

    // Create a complete checkpoint with all 4 shards retained (--keep-work / cleanupWorkOnSuccess=false).
    Path completeWork = tempDir.resolve("complete-work");
    PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            tempDir.resolve("seed-out"), RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults())
            .withPartitions(4).withWorkers(2).withSpillDir(completeWork).withCleanupWorkOnSuccess(false));

    BuildConfig targetConfig = BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
        outDir, RankingConfig.defaults(), BuildBounds.defaults());
    PartitionOptions resumeOpts = PartitionOptions.defaults(BuildBounds.defaults())
        .withPartitions(4).withWorkers(2).withSpillDir(completeWork).withResume(true);

    // Case 1: Swapped shards (swap shard-00000 and shard-00001 files + manifests)
    Path swappedWork = copyDir(completeWork, tempDir.resolve("tamper-swapped"));
    swapFiles(swappedWork.resolve("shards/shard-00000.sqlite"), swappedWork.resolve("shards/shard-00001.sqlite"));
    swapFiles(swappedWork.resolve("shards/shard-00000.manifest.json"), swappedWork.resolve("shards/shard-00001.manifest.json"));
    assertThrows(InvalidShardException.class,
        () -> PartitionedSuggestionsBuilder.build(targetConfig, resumeOpts.withSpillDir(swappedWork)));

    // Case 2: Symlinked shard file
    Path linkedWork = copyDir(completeWork, tempDir.resolve("tamper-linked"));
    Path externalCopy = tempDir.resolve("external-shard.sqlite");
    Files.copy(linkedWork.resolve("shards/shard-00000.sqlite"), externalCopy);
    Files.delete(linkedWork.resolve("shards/shard-00000.sqlite"));
    Files.createSymbolicLink(linkedWork.resolve("shards/shard-00000.sqlite"), externalCopy);
    assertThrows(InvalidShardException.class,
        () -> PartitionedSuggestionsBuilder.build(targetConfig, resumeOpts.withSpillDir(linkedWork)));

    // Case 3: Corrupt byte in shard SQLite (SHA-256 mismatch)
    Path corruptWork = copyDir(completeWork, tempDir.resolve("tamper-corrupt"));
    Path corruptDb = corruptWork.resolve("shards/shard-00002.sqlite");
    try (RandomAccessFile raf = new RandomAccessFile(corruptDb.toFile(), "rw")) {
      long pos = Math.max(200, raf.length() - 16);
      raf.seek(pos);
      int b = raf.read();
      raf.seek(pos);
      raf.write(b ^ 0xFF);
    }
    assertThrows(InvalidShardException.class,
        () -> PartitionedSuggestionsBuilder.build(targetConfig, resumeOpts.withSpillDir(corruptWork)));

    // Case 4: Tampered shard row WITH re-signed shardSha256 & shardBytes (caught by shardPayloadDigest!)
    Path payloadTamperWork = copyDir(completeWork, tempDir.resolve("tamper-payload"));
    Path tamperDb = payloadTamperWork.resolve("shards/shard-00001.sqlite");
    Path tamperMan = payloadTamperWork.resolve("shards/shard-00001.manifest.json");
    var origShardManifest = PartitionedJobManifest.readShardManifest(Files.readAllBytes(tamperMan));
    try (var conn = DriverManager.getConnection("jdbc:sqlite:" + tamperDb);
         var st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM shard_head WHERE seq = 0");
    }
    String newSha = ServingContextFingerprint.sha256File(tamperDb);
    long newBytes = Files.size(tamperDb);
    String resignedJson = Files.readString(tamperMan, StandardCharsets.UTF_8)
        .replace(origShardManifest.shardSha256(), newSha)
        .replace("\"shardBytes\" : " + origShardManifest.shardBytes(), "\"shardBytes\" : " + newBytes);
    Files.writeString(tamperMan, resignedJson, StandardCharsets.UTF_8);
    assertThrows(InvalidShardException.class,
        () -> PartitionedSuggestionsBuilder.build(targetConfig, resumeOpts.withSpillDir(payloadTamperWork)));

    // Case 5: Duplicate / extra shard file present in shards/
    Path dupWork = copyDir(completeWork, tempDir.resolve("tamper-dup"));
    Files.copy(dupWork.resolve("shards/shard-00000.sqlite"), dupWork.resolve("shards/shard-00099.sqlite"));
    assertThrows(InvalidShardException.class,
        () -> PartitionedSuggestionsBuilder.build(targetConfig, resumeOpts.withSpillDir(dupWork)));

    // Case 6: Missing shard deleted right before merge!
    Path missingWork = copyDir(completeWork, tempDir.resolve("tamper-missing"));
    LifecycleHook deleteBeforeMerge = new LifecycleHook() {
      @Override
      public void beforeMerge(Path workDir, Path shardsDir) throws IOException {
        Files.delete(shardsDir.resolve("shard-00003.sqlite"));
      }
    };
    assertThrows(InvalidShardException.class,
        () -> PartitionedSuggestionsBuilder.build(
            targetConfig, resumeOpts.withSpillDir(missingWork), new CancellationSignal(), deleteBeforeMerge));

    // Case 7: Incomplete committed pair (manifest missing while sqlite exists)
    Path partialPairWork = copyDir(completeWork, tempDir.resolve("tamper-partial-pair"));
    Files.delete(partialPairWork.resolve("shards/shard-00002.manifest.json"));
    assertThrows(InvalidShardException.class,
        () -> PartitionedSuggestionsBuilder.build(targetConfig, resumeOpts.withSpillDir(partialPairWork)));

    // After ALL seven attack/failure cases, G1 CURRENT pointer is still intact and readable!
    assertEquals(g1Pointer, Files.readString(g1.currentPointerFile(), StandardCharsets.UTF_8));
  }

  @Test
  void protectsOperatorFilesAndRefusedCheckpoints() throws Exception {
    SyntheticFixture fx = PartitionedSuggestionsDifferentialTest.createExtendedFixture(tempDir);
    BuildConfig cfg = BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(),
        sampleQueries(), tempDir.resolve("out"), RankingConfig.defaults(), BuildBounds.defaults());
    Path shared = Files.createDirectory(tempDir.resolve("operator"));
    Path notes = Files.writeString(shared.resolve("notes"), "keep");
    Path scratch = Files.writeString(Files.createDirectory(shared.resolve("spill")).resolve("other"), "other");
    PartitionOptions options = PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(2);
    for (boolean resume : List.of(false, true)) {
      assertThrows(IllegalArgumentException.class, () -> PartitionedSuggestionsBuilder.build(
          cfg, options.withSpillDir(shared).withResume(resume)));
      assertEquals("keep", Files.readString(notes));
      assertEquals("other", Files.readString(scratch));
    }
    Path checkpoint = tempDir.resolve("checkpoint");
    PartitionOptions retained = options.withSpillDir(checkpoint).withCleanupWorkOnSuccess(false);
    PartitionedSuggestionsBuilder.build(cfg, retained);
    String manifest = Files.readString(checkpoint.resolve("job-manifest.json"));
    assertThrows(IllegalArgumentException.class, () -> PartitionedSuggestionsBuilder.build(cfg, retained));
    assertEquals(manifest, Files.readString(checkpoint.resolve("job-manifest.json")));
    Path extra = Files.writeString(checkpoint.resolve("keep.tmp.notes"), "preserve");
    PartitionedSuggestionsBuilder.build(cfg, options.withSpillDir(checkpoint).withResume(true));
    assertEquals("preserve", Files.readString(extra));
  }

  @Test
  void enforcesWriterIsolationFreshnessGatesLimitsFailedMergeCleanupAndConcurrentReaders() throws Exception {
    SyntheticFixture fx = PartitionedSuggestionsDifferentialTest.createExtendedFixture(tempDir);
    Path outDir = tempDir.resolve("pub-live");
    List<String> queries = sampleQueries();

    // Publish initial G1.
    BuildResult g1 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), List.of("cell", "melanome"),
        outDir, RankingConfig.defaults(), BuildBounds.defaults()));
    String g1Id = g1.manifest().generationId();

    // 1. Writer isolation: concurrent second builder on same spillDir fails fast on writer.lock!
    Path lockedSpill = tempDir.resolve("locked-spill");
    CountDownLatch firstHoldingLock = new CountDownLatch(1);
    CountDownLatch allowFirstToProceed = new CountDownLatch(1);
    LifecycleHook holdLockHook = new LifecycleHook() {
      @Override
      public void beforeMerge(Path workDir, Path shardsDir) {
        firstHoldingLock.countDown();
        try {
          allowFirstToProceed.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    };
    ExecutorService bg = Executors.newSingleThreadExecutor();
    try {
      Future<PartitionedBuildResult> firstFuture = bg.submit(() -> PartitionedSuggestionsBuilder.build(
          BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
              tempDir.resolve("lock-out-1"), RankingConfig.defaults(), BuildBounds.defaults()),
          PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(2).withWorkers(1).withSpillDir(lockedSpill),
          new CancellationSignal(), holdLockHook));
      assertTrue(firstHoldingLock.await(10, TimeUnit.SECONDS));

      IOException lockErr = assertThrows(IOException.class, () -> PartitionedSuggestionsBuilder.build(
          BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
              tempDir.resolve("lock-out-2"), RankingConfig.defaults(), BuildBounds.defaults()),
          PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(2).withWorkers(1).withSpillDir(lockedSpill)));
      assertTrue(Objects.requireNonNull(lockErr.getMessage()).contains("writer lock"), lockErr.getMessage());

      allowFirstToProceed.countDown();
      firstFuture.get(30, TimeUnit.SECONDS);
    } finally {
      bg.shutdownNow();
    }

    // 2. Unsafe spillDir overlaps & symlinked spillDir rejected before touching anything.
    Path linkedSpill = tempDir.resolve("linked-spill");
    Files.createSymbolicLink(linkedSpill, tempDir.resolve("real-target"));
    assertThrows(IllegalArgumentException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            outDir, RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(2).withSpillDir(linkedSpill)));
    assertThrows(IllegalArgumentException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            outDir, RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(2).withSpillDir(outDir)));
    assertThrows(IllegalArgumentException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            outDir, RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(2).withSpillDir(fx.storeDir())));

    // 3. Global maxWorkMillis and maxSpillBytes limits enforced cleanly.
    BuildBounds tinyTime = new BuildBounds(100, 500, 256, BuildBounds.DEFAULT_MAX_GROUP_BYTES,
        BuildBounds.DEFAULT_MAX_TOTAL_MEMBERS_PER_QUERY, BuildBounds.DEFAULT_MAX_QUERY_BYTES,
        BuildBounds.DEFAULT_MAX_TOTAL_PAYLOAD_BYTES, 1L);
    // Use a hook pause to guarantee deterministic 1 ms expiry.
    LifecycleHook slowHook = new LifecycleHook() {
      @Override
      public void afterShardCommitted(int partitionIndex, Path shardsDir) {
        try {
          Thread.sleep(10L);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    };
    IOException timeoutEx = assertThrows(IOException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            outDir, RankingConfig.defaults(), tinyTime),
        PartitionOptions.defaults(tinyTime).withPartitions(3).withWorkers(1),
        new CancellationSignal(), slowHook));
    assertTrue(Objects.requireNonNull(timeoutEx.getMessage()).contains("maxWorkMillis"), timeoutEx.getMessage());

    // maxSpillBytes ceiling enforced cleanly (build many shards exceeding 1 MiB ceiling).
    List<String> spillHeavyQueries = new ArrayList<>();
    for (int i = 0; i < 400; i++) {
      spillHeavyQueries.add("cell");
      spillHeavyQueries.add(String.format(java.util.Locale.ROOT, "win %03d", i));
      spillHeavyQueries.add(String.format(java.util.Locale.ROOT, "protein kinase %02d", i % 40));
    }
    // 100 partitions of tiny SQLite files (>= 12 KB each -> > 1.2 MiB) exceeds MIN_SPILL_BYTES (1 MiB).
    IOException spillEx = assertThrows(IOException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), spillHeavyQueries,
            outDir, RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults())
            .withPartitions(120)
            .withWorkers(2)
            .withMaxSpillBytes(PartitionedSuggestionsConfig.MIN_SPILL_BYTES)));
    assertTrue(Objects.requireNonNull(spillEx.getMessage()).contains("maxSpillBytes"), spillEx.getMessage());

    // 4. Failed merge + concurrent readers hammering active G1, then clean promotion to G2!
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized());
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults(), 6)) {
      assertTrue(reader.reloadNow());
      assertEquals(g1Id, reader.activeGenerationId().orElseThrow());

      AtomicBoolean stopReaders = new AtomicBoolean(false);
      int readerCount = 6;
      CountDownLatch servingInitial = new CountDownLatch(readerCount);
      CompletableFuture<String> firstReplacement = new CompletableFuture<>();
      ExecutorService readerPool = Executors.newFixedThreadPool(readerCount);
      List<Future<Integer>> readerFutures = new ArrayList<>();
      for (int t = 0; t < readerCount; t++) {
        readerFutures.add(readerPool.submit(() -> {
          int hits = 0;
          while (!stopReaders.get()) {
            Optional<SearchSuggestionsResponse> r = reader.lookup("cell", 10);
            if (r.isPresent()) {
              assertEquals("cell", r.get().query());
              assertFalse(r.get().classes().isEmpty());
              if (hits == 0) {
                assertEquals(g1Id, r.get().generationId());
                servingInitial.countDown();
              }
              if (!g1Id.equals(r.get().generationId())) {
                firstReplacement.complete(r.get().generationId());
              }
              hits++;
            }
          }
          return hits;
        }));
      }
      try {
        assertTrue(servingInitial.await(5, TimeUnit.SECONDS), "All readers must see G1 before the merge");
        // Trigger a failed merge while readers hammer G1.
        LifecycleHook failMerge = new LifecycleHook() {
          @Override
          public void beforeMerge(Path workDir, Path shardsDir) throws IOException {
            throw new IOException("Simulated merge failure");
          }
        };
        assertThrows(IOException.class, () -> PartitionedSuggestionsBuilder.build(
            BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
                outDir, RankingConfig.defaults(), BuildBounds.defaults()),
            PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(3).withWorkers(2),
            new CancellationSignal(), failMerge));
        // G1 pointer still active!
        assertEquals(g1Id, Files.readString(g1.currentPointerFile(), StandardCharsets.UTF_8).trim());

        // Now promote G2 cleanly while readers keep hammering!
        PartitionedBuildResult g2 = PartitionedSuggestionsBuilder.build(
            BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
                outDir, RankingConfig.defaults(), BuildBounds.defaults()),
            PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(4).withWorkers(3));
        String g2Id = g2.buildResult().manifest().generationId();
        assertNotEquals(g1Id, g2Id);

        // Another reader can invalidate G1 before it enqueues verification. A barrier
        // on the executor could run first. Observe an actual hit across the switch.
        assertEquals(g2Id, firstReplacement.get(5, TimeUnit.SECONDS));
        assertEquals(g2Id, reader.activeGenerationId().orElseThrow());
        assertEquals(g2Id, reader.lookup("protein", 10).orElseThrow().generationId());
      } finally {
        stopReaders.set(true);
        try {
          for (Future<Integer> f : readerFutures) {
            assertTrue(f.get(15, TimeUnit.SECONDS) > 0);
          }
        } finally {
          readerPool.shutdownNow();
        }
      }
    }

    // 5. Freshness Gate 3 (mutation right before promotion) aborts cleanly and keeps CURRENT unchanged!
    SyntheticFixture fxMut = PartitionedSuggestionsDifferentialTest.createExtendedFixture(tempDir.resolve("gate3-fx"));
    Path gate3Out = tempDir.resolve("gate3-out");
    BuildResult beforeMut = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fxMut.catalogPath(), fxMut.indexPath(), fxMut.authorized(), List.of("cell"),
        gate3Out, RankingConfig.defaults(), BuildBounds.defaults()));
    String pointerBeforeMut = Files.readString(beforeMut.currentPointerFile(), StandardCharsets.UTF_8);

    LifecycleHook mutateBeforePromotion = new LifecycleHook() {
      @Override
      public void beforePromotion(Path stagingDir) throws IOException {
        try (CatalogStore writer = CatalogStore.openFile(fxMut.catalogPath().toString())) {
          writer.upsertPriors(List.of(
              new CatalogStore.OntologyPrior("CL", 0.11, false, "{}", "v1", "2026-12-10T00:00:00Z")));
        } catch (Exception e) {
          throw new IOException(e);
        }
      }
    };
    IOException gate3Ex = assertThrows(IOException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fxMut.catalogPath(), fxMut.indexPath(), fxMut.authorized(), queries,
            gate3Out, RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(2).withWorkers(2),
        new CancellationSignal(), mutateBeforePromotion));
    assertTrue(Objects.requireNonNull(gate3Ex.getMessage()).contains("changed before promotion"), gate3Ex.getMessage());
    assertEquals(pointerBeforeMut, Files.readString(beforeMut.currentPointerFile(), StandardCharsets.UTF_8));

    // 6. Freshness Gate 2 (mutation during shard work) aborts before merge & preserves CURRENT!
    SyntheticFixture fxGate2 = PartitionedSuggestionsDifferentialTest.createExtendedFixture(tempDir.resolve("gate2-fx"));
    Path gate2Out = tempDir.resolve("gate2-out");
    BuildResult beforeGate2 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fxGate2.catalogPath(), fxGate2.indexPath(), fxGate2.authorized(), List.of("cell"),
        gate2Out, RankingConfig.defaults(), BuildBounds.defaults()));
    String pointerBeforeGate2 = Files.readString(beforeGate2.currentPointerFile(), StandardCharsets.UTF_8);

    AtomicBoolean mutated = new AtomicBoolean(false);
    LifecycleHook mutateDuringWork = new LifecycleHook() {
      @Override
      public void afterShardCommitted(int partitionIndex, Path shardsDir) throws IOException {
        if (mutated.compareAndSet(false, true)) {
          try (CatalogStore writer = CatalogStore.openFile(fxGate2.catalogPath().toString())) {
            writer.upsertPriors(List.of(
                new CatalogStore.OntologyPrior("GO", 0.22, false, "{}", "v1", "2026-12-11T00:00:00Z")));
          } catch (Exception e) {
            throw new IOException(e);
          }
        }
      }
    };
    IOException gate2Ex = assertThrows(IOException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fxGate2.catalogPath(), fxGate2.indexPath(), fxGate2.authorized(), queries,
            gate2Out, RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(3).withWorkers(1),
        new CancellationSignal(), mutateDuringWork));
    assertTrue(Objects.requireNonNull(gate2Ex.getMessage()).contains("changed during"), gate2Ex.getMessage());
    assertEquals(pointerBeforeGate2, Files.readString(beforeGate2.currentPointerFile(), StandardCharsets.UTF_8));

    // 7. Resume after a merge failure reuses ALL shards (0 re-executed) and promotes cleanly!
    Path mergeResumeSpill = tempDir.resolve("merge-resume-spill");
    Path mergeResumeOut = tempDir.resolve("merge-resume-out");
    assertThrows(IOException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            mergeResumeOut, RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults())
            .withPartitions(4).withWorkers(2).withSpillDir(mergeResumeSpill).withResume(true),
        new CancellationSignal(),
        new LifecycleHook() {
          @Override
          public void beforeMerge(Path workDir, Path shardsDir) throws IOException {
            throw new IOException("Crash right before merge");
          }
        }));
    PartitionedBuildResult afterMergeCrash = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            mergeResumeOut, RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults())
            .withPartitions(4).withWorkers(2).withSpillDir(mergeResumeSpill).withResume(true));
    assertEquals(4, afterMergeCrash.metrics().resumedShards());
    assertEquals(0, afterMergeCrash.metrics().executedShards());
  }

  private static void createPartialCheckpoint(SyntheticFixture fx, List<String> queries,
                                              Path outDir, Path workDir,
                                              int partitions, int stopAfterShards) {
    CancellationSignal cancel = new CancellationSignal();
    AtomicInteger count = new AtomicInteger(0);
    LifecycleHook stopHook = new LifecycleHook() {
      @Override
      public void afterShardCommitted(int partitionIndex, Path shardsDir) {
        if (count.incrementAndGet() >= stopAfterShards) {
          cancel.cancel("Stop after " + stopAfterShards);
        }
      }
    };
    assertThrows(IOException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            outDir, RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults())
            .withPartitions(partitions).withWorkers(1).withSpillDir(workDir).withResume(true),
        cancel, stopHook));
  }

  private static Path copyDir(Path src, Path dst) throws IOException {
    try (var walk = Files.walk(src)) {
      for (Path p : walk.toList()) {
        Path rel = src.relativize(p);
        Path target = dst.resolve(rel);
        if (Files.isDirectory(p)) {
          Files.createDirectories(target);
        } else if (!p.getFileName().toString().equals(PartitionedJobManifest.WRITER_LOCK_FILE)) {
          Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES);
        }
      }
    }
    return dst;
  }

  private static void swapFiles(Path a, Path b) throws IOException {
    Path tmp = a.resolveSibling(a.getFileName() + ".swap");
    Files.move(a, tmp, StandardCopyOption.REPLACE_EXISTING);
    Files.move(b, a, StandardCopyOption.REPLACE_EXISTING);
    Files.move(tmp, b, StandardCopyOption.REPLACE_EXISTING);
  }

  @Test
  void rejectsCheckpointDriftAndCorruptRowsEvenWhenDatabaseChecksumIsUpdated() throws Exception {
    var fixture = PartitionedSuggestionsDifferentialTest.createExtendedFixture(tempDir);
    Path work = tempDir.resolve("checkpoint");
    var bounds = BuildBounds.defaults();
    var config = BuildConfig.fromQueries(fixture.catalogPath(), fixture.indexPath(), fixture.authorized(),
        sampleQueries(), tempDir.resolve("out"), RankingConfig.defaults(), bounds);
    PartitionedSuggestionsBuilder.build(config, PartitionOptions.defaults(bounds)
        .withPartitions(2).withWorkers(1).withSpillDir(work).withCleanupWorkOnSuccess(false));
    var job = PartitionedJobManifest.readJobManifest(Files.readAllBytes(
        work.resolve(PartitionedJobManifest.JOB_MANIFEST_FILE)));
    var part = job.partitions().get(0);
    Path shards = work.resolve(PartitionedJobManifest.SHARDS_DIR);
    Path keys = work.resolve(PartitionedJobManifest.KEYS_DIR);
    Path manifest = shards.resolve(PartitionedJobManifest.shardManifestFileName(part.partitionIndex()));
    Path database = shards.resolve(PartitionedJobManifest.shardSqliteFileName(part.partitionIndex()));
    byte[] original = Files.readAllBytes(manifest);
    byte[] data = Files.readAllBytes(database);
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    var valid = PartitionedShardStore.validateCommittedShard(shards, keys, job.binding(), part);
    assertTrue(valid.candidateReadyQueries() > 0);
    for (String field : List.of("shardSchemaVersion", "compilerVersion", "jobDigest", "contextDigest",
        "allowedOntologiesDigest", "inputListSha256", "normalizationVersion", "rankingConfig", "bounds",
        "partitionIndex", "partitionCount", "globalStartIndex", "globalEndIndex", "keyCount", "firstKey",
        "lastKey", "keysSha256", "shardFile", "shardBytes", "shardSha256", "shardPayloadDigest",
        "evaluatedQueries", "unsupportedQueries")) {
      var changed = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(original);
      assertTrue(changed.has(field), field);
      if (changed.path(field).isIntegralNumber()) changed.put(field, -1);
      else if (changed.path(field).isObject()) changed.putNull(field);
      else changed.put(field, "stale");
      Files.write(manifest, json.writeValueAsBytes(changed));
      assertThrows(InvalidShardException.class,
          () -> PartitionedShardStore.validateCommittedShard(shards, keys, job.binding(), part), field);
    }
    for (String sql : List.of("UPDATE shard_entry SET q='changed' WHERE seq=0",
        "DELETE FROM shard_entry WHERE seq=0", "UPDATE shard_entry SET status='unknown'",
        "UPDATE shard_entry SET class_groups=-1", "UPDATE shard_entry SET class_groups=99999",
        "UPDATE shard_entry SET branch_groups=-1", "UPDATE shard_entry SET branch_groups=99999",
        "UPDATE shard_entry SET has_window_10=4", "UPDATE shard_entry SET primary_members=-1",
        "UPDATE shard_entry SET total_blob_bytes=-1", "UPDATE shard_entry SET total_blob_bytes=total_blob_bytes+1",
        "UPDATE shard_entry SET status='UNSUPPORTED', reason=NULL", "UPDATE shard_head SET pos=pos+1000",
        "UPDATE shard_head SET members=x''", "UPDATE shard_head SET seq=seq+10000",
        "UPDATE shard_head SET kind='unsupported' WHERE kind=(SELECT kind FROM shard_head LIMIT 1)",
        "UPDATE shard_head SET window=42 WHERE window=(SELECT window FROM shard_head LIMIT 1)")) {
      Files.write(database, data);
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + database); var update = db.createStatement()) {
        assertTrue(update.executeUpdate(sql) > 0, sql);
      }
      var changed = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(original);
      changed.put("shardBytes", Files.size(database));
      changed.put("shardSha256", ServingContextFingerprint.sha256File(database));
      Files.write(manifest, json.writeValueAsBytes(changed));
      assertThrows(InvalidShardException.class,
          () -> PartitionedShardStore.validateCommittedShard(shards, keys, job.binding(), part), sql);
    }
    Files.write(database, data);
    for (String text : List.of("{", "x".repeat(65537))) {
      Files.writeString(manifest, text);
      assertThrows(InvalidShardException.class,
          () -> PartitionedShardStore.validateCommittedShard(shards, keys, job.binding(), part));
    }
    Files.write(manifest, original);
    Path alias = Files.createSymbolicLink(tempDir.resolve("alias"), keys);
    assertThrows(InvalidShardException.class,
        () -> PartitionedShardStore.validateCommittedShard(shards, alias, job.binding(), part));
    assertEquals(valid, PartitionedShardStore.validateCommittedShard(shards, keys, job.binding(), part));
  }
}
