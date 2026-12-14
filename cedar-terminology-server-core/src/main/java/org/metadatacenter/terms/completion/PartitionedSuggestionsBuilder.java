package org.metadatacenter.terms.completion;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.ExactCandidateEvaluator.BuildEvaluationContext;
import org.metadatacenter.terms.completion.ExactCandidateEvaluator.QueryEvaluation;
import org.metadatacenter.terms.completion.ExactCandidateEvaluator.WorkerSession;
import org.metadatacenter.terms.completion.ExternalQueryPlanner.PartitionKeyStream;
import org.metadatacenter.terms.completion.ExternalQueryPlanner.PlanSummary;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildResult;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.Manifest;
import org.metadatacenter.terms.completion.PartitionedJobManifest.JobBinding;
import org.metadatacenter.terms.completion.PartitionedJobManifest.JobManifest;
import org.metadatacenter.terms.completion.PartitionedJobManifest.PartitionDescriptor;
import org.metadatacenter.terms.completion.PartitionedJobManifest.ShardManifest;
import org.metadatacenter.terms.completion.PartitionedJobManifest.ShardWorkStats;
import org.metadatacenter.terms.completion.PartitionedShardMerger.MergeResult;
import org.metadatacenter.terms.completion.PartitionedShardStore.InvalidShardException;
import org.metadatacenter.terms.completion.PartitionedShardStore.ShardWriter;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.CancellationSignal;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionOptions;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionedBuildMetrics;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionedBuildResult;
import org.metadatacenter.terms.completion.ServingContextFingerprint.LiveContext;
import org.metadatacenter.terms.completion.ServingContextFingerprint.SnapshotWatch;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Scalable, restartable, manifest-bound partitioned producer for grouped completion suggestions.
 *
 * <p>Keeps the existing serial {@link GroupedSuggestionsBuilder} untouched as the correctness
 * oracle while executing normalized, globally ordered key partitions across bounded worker threads
 * into isolated private shard artifacts, then deterministically merging them into the exact same
 * immutable {@code suggestions.sqlite} / {@code manifest.json} / {@code CURRENT} artifact that
 * {@link GroupedSuggestionsReader} serves.
 */
public final class PartitionedSuggestionsBuilder {

  private PartitionedSuggestionsBuilder() {}

  /** Package-private lifecycle hook for deterministic interruption, mutation, and failure tests. */
  interface LifecycleHook {
    LifecycleHook NOOP = new LifecycleHook() {};

    default void afterShardCommitted(int partitionIndex, Path shardsDir) throws IOException {}

    default void beforeMerge(Path workDir, Path shardsDir) throws IOException {}

    default void beforePromotion(Path stagingDir) throws IOException {}
  }

  public static PartitionedBuildResult build(BuildConfig config, PartitionOptions options)
      throws IOException, SQLException {
    return build(config, options, new CancellationSignal());
  }

  public static PartitionedBuildResult build(BuildConfig config,
                                             PartitionOptions options,
                                             CancellationSignal cancellation)
      throws IOException, SQLException {
    return build(config, options, cancellation, LifecycleHook.NOOP);
  }

  static PartitionedBuildResult build(BuildConfig config,
                                      PartitionOptions options,
                                      CancellationSignal cancellation,
                                      LifecycleHook hook)
      throws IOException, SQLException {
    Objects.requireNonNull(config, "config");
    Objects.requireNonNull(options, "options");
    Objects.requireNonNull(cancellation, "cancellation");
    Objects.requireNonNull(hook, "hook");

    long startedNanos = System.nanoTime();
    Path catalogPath = config.catalogPath().toAbsolutePath().normalize();
    Path indexPath = config.indexPath().toAbsolutePath().normalize();
    Path outputDir = config.outputDir().toAbsolutePath().normalize();
    Path queryListPath = config.queryListPath() == null
        ? null : config.queryListPath().toAbsolutePath().normalize();
    Path explicitSpillDir = options.spillDir() == null
        ? null : options.spillDir().toAbsolutePath().normalize();

    if (!Files.isRegularFile(catalogPath) || !Files.isReadable(catalogPath)) {
      throw new IllegalArgumentException("Catalog file is missing or unreadable: " + catalogPath);
    }
    if (!Files.isRegularFile(indexPath) || !Files.isReadable(indexPath)) {
      throw new IllegalArgumentException("Search index file is missing or unreadable: " + indexPath);
    }
    if (queryListPath != null && (!Files.isRegularFile(queryListPath) || !Files.isReadable(queryListPath))) {
      throw new IllegalArgumentException("Query list file is missing or unreadable: " + queryListPath);
    }

    GroupedSuggestionsBuilder.rejectUnsafeOutputOverlap(
        outputDir, catalogPath, indexPath, queryListPath, List.of());
    if (explicitSpillDir != null) {
      rejectUnsafeSpillOverlap(explicitSpillDir, outputDir, catalogPath, indexPath, queryListPath, List.of());
    }

    // Open catalog and search index strictly read-only so inputs are never mutated.
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         SearchIndexStore index = SearchIndexStore.openForRead(indexPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, config.allowedOntologies())) {

      // Freshness Gate 1 (before work): capture full serving context and verify snapshot overlaps.
      LiveContext before = ServingContextFingerprint.capture(
          catalogPath, indexPath, provider, index, config.rankingConfig());
      GroupedSuggestionsBuilder.rejectUnsafeOutputOverlap(
          outputDir, catalogPath, indexPath, queryListPath, before.allSnapshots());
      if (explicitSpillDir != null) {
        rejectUnsafeSpillOverlap(
            explicitSpillDir, outputDir, catalogPath, indexPath, queryListPath, before.allSnapshots());
      }

      Path stagingRoot = outputDir.resolve(GroupedSuggestionsContract.STAGING_DIR);
      Path generationsRoot = outputDir.resolve(GroupedSuggestionsContract.GENERATIONS_DIR);
      if (Files.isSymbolicLink(outputDir)
          || Files.isSymbolicLink(stagingRoot)
          || Files.isSymbolicLink(generationsRoot)) {
        throw new IOException("Refusing linked suggestions output or staging directories");
      }
      Files.createDirectories(stagingRoot);
      Files.createDirectories(generationsRoot);

      Path workDir = explicitSpillDir != null
          ? explicitSpillDir
          : Files.createDirectory(stagingRoot.resolve("partitioned-" + UUID.randomUUID()));
      if (Files.isSymbolicLink(workDir)) {
        throw new IOException("Refusing symbolic link as spill/work directory: " + workDir);
      }
      Files.createDirectories(workDir);
      Path realWorkDir = workDir.toRealPath();

      boolean succeeded = false;
      final boolean privateWorkDir = explicitSpillDir == null;
      try (WriterLock ignoredLock = WriterLock.acquire(realWorkDir)) {

        SpillBudget spillBudget = new SpillBudget(options.maxSpillBytes());
        Path keysDir = realWorkDir.resolve(PartitionedJobManifest.KEYS_DIR);
        Path shardsDir = realWorkDir.resolve(PartitionedJobManifest.SHARDS_DIR);

        Path jobManifestPath = realWorkDir.resolve(PartitionedJobManifest.JOB_MANIFEST_FILE);

        rejectLinkedSubpath(keysDir);
        rejectLinkedSubpath(shardsDir);

        rejectLinkedSubpath(jobManifestPath);
        // The caller owns --spill-dir. Never treat an arbitrary existing directory as scratch.
        boolean resuming = options.resume() && Files.isRegularFile(jobManifestPath);
        if (!resuming) {
          try (DirectoryStream<Path> contents = Files.newDirectoryStream(realWorkDir)) {
            for (Path entry : contents) {
              if (!entry.getFileName().toString().equals(PartitionedJobManifest.WRITER_LOCK_FILE)) {
                throw new IllegalArgumentException("Nonempty spill directory: use --resume with a valid "
                    + "checkpoint or specify a fresh --spill-dir");
              }
            }
          }
        }
        Path spillSubDir = Files.createTempDirectory(realWorkDir, "spill-");

        // Plan normalized, deduplicated, globally sorted partitions in bounded memory.
        Path planStageKeysDir = Files.createDirectories(
            spillSubDir.resolve("plan-keys-" + UUID.randomUUID()));
        List<PartitionDescriptor> ownedPartitions = List.of();
        PlanSummary plan;
        try {
          plan = ExternalQueryPlanner.plan(
              queryListPath,
              config.literalQueries(),
              config.bounds(),
              options,
              planStageKeysDir,
              spillSubDir,
              spillBudget,
              cancellation,
              startedNanos);

          JobBinding expectedBinding = PartitionedJobManifest.createJobBinding(
              before.servingContext(), config.allowedOntologies(), plan, config.bounds());

          Map<Integer, ShardManifest> resumedShardMap = new HashMap<>();
          if (resuming) {
            verifyAndPrepareResume(
                realWorkDir, jobManifestPath, keysDir, shardsDir,
                expectedBinding, plan.partitions(), spillBudget, resumedShardMap);
          } else {
            prepareFreshWorkspace(
                jobManifestPath, keysDir, shardsDir, planStageKeysDir,
                expectedBinding, plan.partitions(), options.resume());
          }
          ownedPartitions = plan.partitions();

          // Reclaim any temporary planned keys if resume reused existing verified keys/.
          GroupedSuggestionsBuilder.deleteRecursivelyQuietly(planStageKeysDir);

          List<PartitionDescriptor> pending = new ArrayList<>();
          for (PartitionDescriptor descriptor : plan.partitions()) {
            if (!resumedShardMap.containsKey(descriptor.partitionIndex())) {
              pending.add(descriptor);
            }
          }

          // Capture shared immutable evaluation context ONCE across the quiescent serving generation.
          BuildEvaluationContext evalCtx = BuildEvaluationContext.capture(
              indexPath, provider, index, config.rankingConfig());
          VersionAwareSearchService referenceSearch = new VersionAwareSearchService(
              provider,
              index,
              config.rankingConfig().rankingEnabled(),
              config.rankingConfig().definitionBeforePrior(),
              config.rankingConfig().definitionBonus(),
              config.rankingConfig().branchDefinitionBonus(),
              config.rankingConfig().branchBreadthBonus());

          int workersToUse = pending.isEmpty() ? 1 : Math.min(options.workers(), pending.size());
          long perWorkerWorkingBytes = Math.max(
              PartitionedSuggestionsConfig.MIN_WORKING_BYTES / 2L,
              options.workingBytes() / Math.max(1, workersToUse));

          if (!pending.isEmpty()) {
            executePendingPartitions(
                pending, workersToUse, perWorkerWorkingBytes,
                catalogPath, indexPath, before,
                evalCtx, index, referenceSearch,
                config, options, expectedBinding,
                keysDir, shardsDir, spillSubDir, spillBudget,
                cancellation, startedNanos, hook);
          }

          // Freshness Gate 2 (after shard work, before merge): reject any mutation during build.
          LiveContext afterWork = ServingContextFingerprint.capture(
              catalogPath, indexPath, provider, index, config.rankingConfig());
          if (!before.equals(afterWork)) {
            throw new IOException(
                "Catalog, search index, or served snapshots changed during shard work; aborting merge");
          }

          ExternalQueryPlanner.checkBudget(cancellation, config.bounds(), startedNanos);
          hook.beforeMerge(realWorkDir, shardsDir);

          // Deterministically merge verified shards into staged serving artifact.
          Path stagingDir = Files.createDirectory(stagingRoot.resolve("build-" + UUID.randomUUID()));
          boolean moved = false;
          try {
            MergeResult mergeResult = PartitionedShardMerger.merge(
                shardsDir, keysDir, stagingDir, expectedBinding, plan.partitions(),
                cancellation, startedNanos);

            hook.beforePromotion(stagingDir);

            // Freshness Gate 3 (before promotion): confirm inputs are still identical before touching CURRENT.
            LiveContext beforePromotion = ServingContextFingerprint.capture(
                catalogPath, indexPath, provider, index, config.rankingConfig());
            if (!before.equals(beforePromotion)) {
              throw new IOException(
                  "Catalog, search index, or served snapshots changed before promotion; aborting publication");
            }

            Manifest manifest = mergeResult.manifest();
            Path targetGenDir = generationsRoot.resolve(manifest.generationId());
            if (Files.isSymbolicLink(targetGenDir)) {
              throw new IOException("Refusing linked generation directory");
            }
            if (Files.exists(targetGenDir)) {
              GroupedSuggestionsBuilder.verifyExistingGenerationMatches(
                  targetGenDir, manifest, mergeResult.manifestBytes());
            } else {
              GroupedSuggestionsBuilder.moveDirectoryAtomically(stagingDir, targetGenDir);
              moved = true;
            }

            Path currentPointer = outputDir.resolve(GroupedSuggestionsContract.CURRENT_POINTER_FILE);
            if (Files.isSymbolicLink(currentPointer)) {
              throw new IOException("Refusing linked CURRENT pointer");
            }
            GroupedSuggestionsBuilder.publishPointerAtomically(stagingRoot, currentPointer, manifest.generationId());

            succeeded = true;
            long elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L;
            PartitionedBuildMetrics metrics = aggregateMetrics(
                plan, mergeResult, workersToUse, resumedShardMap.size(), pending.size(),
                spillBudget.peakBytes(), elapsedMillis);
            return new PartitionedBuildResult(
                new BuildResult(manifest, targetGenDir, currentPointer),
                metrics);
          } finally {
            if (!moved) {
              GroupedSuggestionsBuilder.deleteRecursivelyQuietly(stagingDir);
            }
          }
        } finally {
          GroupedSuggestionsBuilder.deleteRecursivelyQuietly(planStageKeysDir);
          // Always clean transient per-run spill scratch; retain committed checkpoints when resumable.
          GroupedSuggestionsBuilder.deleteRecursivelyQuietly(spillSubDir);
          if (!privateWorkDir && !ownedPartitions.isEmpty()
              && (succeeded ? options.cleanupWorkOnSuccess() : !options.resume())) {
            cleanupCheckpoint(realWorkDir, ownedPartitions);
          }
        }
      } finally {
        if (privateWorkDir && (!succeeded || options.cleanupWorkOnSuccess())) {
          GroupedSuggestionsBuilder.deleteRecursivelyQuietly(realWorkDir);
        }
      }
    }
  }

  private static void executePendingPartitions(List<PartitionDescriptor> pending,
                                               int workersToUse,
                                               long perWorkerWorkingBytes,
                                               Path catalogPath,
                                               Path indexPath,
                                               LiveContext baseline,
                                               BuildEvaluationContext evalCtx,
                                               SearchIndexStore index,
                                               VersionAwareSearchService referenceSearch,
                                               BuildConfig config,
                                               PartitionOptions options,
                                               JobBinding jobBinding,
                                               Path keysDir,
                                               Path shardsDir,
                                               Path spillSubDir,
                                               SpillBudget spillBudget,
                                               CancellationSignal cancellation,
                                               long startedNanos,
                                               LifecycleHook hook)
      throws IOException, SQLException {
    AtomicInteger workerCounter = new AtomicInteger(0);
    ExecutorService pool = Executors.newFixedThreadPool(workersToUse, runnable -> {
      Thread t = new Thread(runnable, "grouped-suggestions-worker-" + workerCounter.incrementAndGet());
      t.setDaemon(true);
      return t;
    });
    CancellationSignal runCancel = CancellationSignal.childOf(cancellation);
    try {
      List<Future<ShardManifest>> futures = new ArrayList<>(pending.size());
      for (PartitionDescriptor descriptor : pending) {
        Callable<ShardManifest> task = () -> executeOnePartition(
            descriptor, perWorkerWorkingBytes, catalogPath, indexPath, baseline,
            evalCtx, index, referenceSearch, config, options, jobBinding,
            keysDir, shardsDir, spillSubDir, spillBudget,
            runCancel, startedNanos, hook);
        futures.add(pool.submit(task));
      }

      Throwable firstFailure = null;
      for (Future<ShardManifest> future : futures) {
        try {
          future.get();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          runCancel.cancel("Interrupted");
          if (firstFailure == null) {
            firstFailure = new IOException("Partitioned build interrupted", e);
          }
          cancelAll(futures);
        } catch (ExecutionException e) {
          Throwable cause = e.getCause() == null ? e : e.getCause();
          runCancel.cancel(cause.getMessage());
          if (firstFailure == null) {
            firstFailure = cause;
          }
          cancelAll(futures);
        } catch (RuntimeException e) {
          runCancel.cancel(e.getMessage());
          if (firstFailure == null) {
            firstFailure = e;
          }
          cancelAll(futures);
        }
      }

      if (firstFailure != null) {
        if (firstFailure instanceof IOException io) {
          throw io;
        }
        if (firstFailure instanceof SQLException sql) {
          throw sql;
        }
        if (firstFailure instanceof RuntimeException rt) {
          throw rt;
        }
        if (firstFailure instanceof Error err) {
          throw err;
        }
        throw new IOException("Partitioned worker failed", firstFailure);
      }
    } finally {
      pool.shutdownNow();
      try {
        pool.awaitTermination(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static ShardManifest executeOnePartition(PartitionDescriptor descriptor,
                                                   long perWorkerWorkingBytes,
                                                   Path catalogPath,
                                                   Path indexPath,
                                                   LiveContext baseline,
                                                   BuildEvaluationContext evalCtx,
                                                   SearchIndexStore index,
                                                   VersionAwareSearchService referenceSearch,
                                                   BuildConfig config,
                                                   PartitionOptions options,
                                                   JobBinding jobBinding,
                                                   Path keysDir,
                                                   Path shardsDir,
                                                   Path spillSubDir,
                                                   SpillBudget spillBudget,
                                                   CancellationSignal combinedCancel,
                                                   long startedNanos,
                                                   LifecycleHook hook)
      throws IOException, SQLException {
    ExternalQueryPlanner.checkBudget(combinedCancel, config.bounds(), startedNanos);
    verifyFastFreshness(baseline, catalogPath, indexPath);

    Path workerSpill = Files.createDirectories(
        spillSubDir.resolve("worker-p" + descriptor.partitionIndex() + "-" + UUID.randomUUID()));
    Path keyFile = keysDir.resolve(descriptor.keysFile());

    try (WorkerSession session = new WorkerSession(
             evalCtx, index, referenceSearch, config.bounds(),
             options.allowEquivalenceReuse(), perWorkerWorkingBytes,
             workerSpill, spillBudget, combinedCancel, startedNanos);
         PartitionKeyStream keyStream = new PartitionKeyStream(keyFile);
         ShardWriter writer = new ShardWriter(shardsDir, jobBinding, descriptor, spillBudget)) {

      while (keyStream.hasNext()) {
        ExternalQueryPlanner.checkBudget(combinedCancel, config.bounds(), startedNanos);
        String query = keyStream.next();
        String nextQuery = keyStream.peek();
        QueryEvaluation eval = session.evaluate(query, nextQuery);
        writer.writeQuery(query, eval);
      }

      ExternalQueryPlanner.checkBudget(combinedCancel, config.bounds(), startedNanos);
      ShardManifest committed = writer.commit(session.stats(),
          () -> verifyFastFreshness(baseline, catalogPath, indexPath));
      hook.afterShardCommitted(descriptor.partitionIndex(), shardsDir);
      return committed;
    } finally {
      GroupedSuggestionsBuilder.deleteRecursivelyQuietly(workerSpill);
    }
  }

  private static void verifyFastFreshness(LiveContext baseline, Path catalogPath, Path indexPath)
      throws IOException {
    if (!ServingContextFingerprint.isFastCheckValid(baseline, catalogPath, indexPath)
        || !ServingContextFingerprint.areSnapshotsUnchanged(baseline.allSnapshots())) {
      throw new IOException(
          "Catalog, search index, or served snapshots changed during partition execution; aborting");
    }
  }

  private static void prepareFreshWorkspace(Path jobManifestPath,
                                            Path keysDir,
                                            Path shardsDir,
                                            Path planStageKeysDir,
                                            JobBinding binding,
                                            List<PartitionDescriptor> partitions,
                                            boolean resumeMode) throws IOException {
    if (!resumeMode && (Files.exists(jobManifestPath) || isNonEmptyDir(keysDir) || isNonEmptyDir(shardsDir))) {
      throw new IllegalArgumentException(
          "Spill directory already contains workspace state; use --resume or specify an empty --spill-dir");
    }
    if (Files.exists(shardsDir) && isNonEmptyDir(shardsDir)) {
      throw new InvalidShardException("Orphan shard artifacts exist without a job manifest in " + shardsDir);
    }
    if (Files.exists(keysDir)) {
      GroupedSuggestionsBuilder.deleteRecursivelyQuietly(keysDir);
    }
    GroupedSuggestionsBuilder.moveDirectoryAtomically(planStageKeysDir, keysDir);
    Files.createDirectories(shardsDir);

    JobManifest jobManifest = new JobManifest(binding, partitions);
    byte[] bytes = PartitionedJobManifest.toCanonicalJson(jobManifest);
    Path manifestParent = Objects.requireNonNull(jobManifestPath.getParent(), "jobManifestPath parent");
    Path tmpManifest = manifestParent.resolve(
        PartitionedJobManifest.JOB_MANIFEST_FILE + ".tmp." + UUID.randomUUID());
    try {
      PartitionedShardStore.writeFsyncedFile(tmpManifest, bytes);
      PartitionedShardStore.moveFileAtomically(tmpManifest, jobManifestPath);
    } finally {
      Files.deleteIfExists(tmpManifest);
    }
  }

  private static void verifyAndPrepareResume(Path realWorkDir,
                                             Path jobManifestPath,
                                             Path keysDir,
                                             Path shardsDir,
                                             JobBinding expectedBinding,
                                             List<PartitionDescriptor> expectedPartitions,
                                             SpillBudget spillBudget,
                                             Map<Integer, ShardManifest> resumedOut)
      throws IOException, SQLException {
    if (!Files.isRegularFile(jobManifestPath) || Files.isSymbolicLink(jobManifestPath)) {
      throw new InvalidShardException("Missing or linked job manifest for resume: " + jobManifestPath);
    }
    if (!realWorkDir.equals(jobManifestPath.toRealPath().getParent())) {
      throw new InvalidShardException("Job manifest escapes work directory");
    }
    JobManifest existing;
    try {
      existing = PartitionedJobManifest.readJobManifest(Files.readAllBytes(jobManifestPath));
    } catch (IOException e) {
      throw new InvalidShardException("Corrupt job manifest cannot be resumed", e);
    }

    if (!expectedBinding.equals(existing.binding())
        || !expectedPartitions.equals(existing.partitions())) {
      throw new InvalidShardException(
          "Cannot resume: checkpoint job manifest does not match current serving context, visibility, "
              + "ranking, input list, bounds, partition plan, or compiler version");
    }

    // Verify every persisted partition key file matches its expected SHA-256 digest.
    if (!Files.isDirectory(keysDir) || Files.isSymbolicLink(keysDir)) {
      throw new InvalidShardException("Missing or linked keys directory for resume");
    }
    for (PartitionDescriptor p : expectedPartitions) {
      Path keyFile = keysDir.resolve(p.keysFile());
      if (Files.isSymbolicLink(keyFile) || !Files.isRegularFile(keyFile)) {
        throw new InvalidShardException("Missing or linked partition key file on resume: " + p.keysFile());
      }
      String actualKeySha = digestPartitionKeyFile(keyFile, p.keyCount());
      if (!p.keysSha256().equals(actualKeySha)) {
        throw new InvalidShardException("Tampered partition key file on resume: " + p.keysFile());
      }
    }

    Files.createDirectories(shardsDir);
    if (Files.isSymbolicLink(shardsDir)) {
      throw new InvalidShardException("Refusing linked shards directory on resume");
    }

    // Remove uncommitted temporary shard files from a prior interrupted attempt,
    // while rejecting any unexpected, extra, or symlinked committed files.
    Set<String> validDbNames = new HashSet<>(expectedPartitions.size());
    Set<String> validManifestNames = new HashSet<>(expectedPartitions.size());
    for (PartitionDescriptor p : expectedPartitions) {
      validDbNames.add(PartitionedJobManifest.shardSqliteFileName(p.partitionIndex()));
      validManifestNames.add(PartitionedJobManifest.shardManifestFileName(p.partitionIndex()));
    }

    try (DirectoryStream<Path> stream = Files.newDirectoryStream(shardsDir)) {
      for (Path entry : stream) {
        if (Files.isSymbolicLink(entry)) {
          throw new InvalidShardException("Refusing linked file in shards directory: " + entry.getFileName());
        }
        String name = entry.getFileName().toString();
        if (isTemporaryShard(name, validDbNames, validManifestNames)) {
          Files.deleteIfExists(entry);
          continue;
        }
        if (!validDbNames.contains(name) && !validManifestNames.contains(name)) {
          throw new InvalidShardException("Unexpected or duplicate shard file in checkpoint directory: " + name);
        }
      }
    }

    for (PartitionDescriptor p : expectedPartitions) {
      Path dbPath = shardsDir.resolve(PartitionedJobManifest.shardSqliteFileName(p.partitionIndex()));
      Path manifestPath = shardsDir.resolve(PartitionedJobManifest.shardManifestFileName(p.partitionIndex()));
      boolean hasDb = Files.exists(dbPath);
      boolean hasManifest = Files.exists(manifestPath);
      if (!hasDb && !hasManifest) {
        continue; // Clean pending partition to execute.
      }
      if (hasDb != hasManifest) {
        throw new InvalidShardException(
            "Incomplete committed shard pair for partition " + p.partitionIndex()
                + " (db=" + hasDb + ", manifest=" + hasManifest + ")");
      }
      ShardManifest validated = PartitionedShardStore.validateCommittedShard(
          shardsDir, keysDir, expectedBinding, p);
      spillBudget.reserve(validated.shardBytes(), validated.shardFile());
      spillBudget.reserve(Files.size(manifestPath), manifestPath.getFileName().toString());
      resumedOut.put(p.partitionIndex(), validated);
    }
  }

  private static String digestPartitionKeyFile(Path keyFile, int expectedCount) throws IOException {
    MessageDigest md = ServingContextFingerprint.sha256();
    int count = 0;
    try (PartitionKeyStream stream = new PartitionKeyStream(keyFile)) {
      while (stream.hasNext()) {
        ServingContextFingerprint.updateField(md, stream.next());
        count++;
      }
    }
    if (count != expectedCount) {
      throw new InvalidShardException("Partition key count mismatch in " + keyFile.getFileName());
    }
    return ServingContextFingerprint.hex(md);
  }

  private static PartitionedBuildMetrics aggregateMetrics(PlanSummary plan,
                                                          MergeResult mergeResult,
                                                          int workersUsed,
                                                          int resumedShards,
                                                          int executedShards,
                                                          long peakSpillBytes,
                                                          long elapsedMillis) {
    long directCalls = 0L;
    long captureCalls = 0L;
    long fallbackCalls = 0L;
    long avoidedWindow10 = 0L;
    long avoidedCase = 0L;
    long avoidedEmpty = 0L;
    long avoidedPrefix = 0L;
    long diskGroupSpills = 0L;
    long stackSpills = 0L;
    long peakWorking = plan.peakWorkingBytes();

    for (ShardManifest shard : mergeResult.verifiedShards()) {
      ShardWorkStats s = shard.workStats();
      directCalls += s.directIndexSearchCalls();
      captureCalls += s.candidateCaptureQueries();
      fallbackCalls += s.fallbackReferenceCalls();
      avoidedWindow10 += s.avoidedWindow10Calls();
      avoidedCase += s.avoidedCaseVariantCalls();
      avoidedEmpty += s.avoidedEmptyPrefixCalls();
      avoidedPrefix += s.avoidedPrefixSubsetCalls();
      diskGroupSpills += s.diskSpilledGroupings();
      stackSpills += s.candidateStackSpills();
      if (s.peakWorkingBytes() > peakWorking) {
        peakWorking = s.peakWorkingBytes();
      }
    }

    long evaluated = mergeResult.manifest().counters().evaluatedQueries();
    return new PartitionedBuildMetrics(
        plan.partitions().size(),
        workersUsed,
        resumedShards,
        executedShards,
        evaluated,
        evaluated * 2L,
        directCalls,
        captureCalls,
        fallbackCalls,
        avoidedWindow10,
        avoidedCase,
        avoidedEmpty,
        avoidedPrefix,
        plan.externalSortSpillRuns(),
        diskGroupSpills,
        stackSpills,
        peakWorking,
        peakSpillBytes,
        mergeResult.totalShardBytes(),
        elapsedMillis);
  }

  static void rejectUnsafeSpillOverlap(Path spillDir, Path outputDir, Path catalogPath, Path indexPath,
                                       @Nullable Path queryListPath,
                                       List<SnapshotWatch> snapshots) throws IOException {
    if (Files.isSymbolicLink(spillDir)) {
      throw new IllegalArgumentException("Refusing symbolic link as spill directory: " + spillDir);
    }
    if (Files.exists(spillDir) && !Files.isDirectory(spillDir)) {
      throw new IllegalArgumentException("Spill path exists and is not a directory: " + spillDir);
    }
    Path resolvedSpill = GroupedSuggestionsBuilder.resolveRealOrNormalized(spillDir);
    Path resolvedOutput = GroupedSuggestionsBuilder.resolveRealOrNormalized(outputDir);
    Path resolvedCatalog = GroupedSuggestionsBuilder.resolveRealOrNormalized(catalogPath);
    Path resolvedIndex = GroupedSuggestionsBuilder.resolveRealOrNormalized(indexPath);

    GroupedSuggestionsBuilder.rejectFileOverlap(resolvedSpill, resolvedCatalog, "catalog file");
    GroupedSuggestionsBuilder.rejectFileOverlap(resolvedSpill, resolvedIndex, "search index file");
    if (resolvedCatalog.getParent() != null && resolvedSpill.equals(resolvedCatalog.getParent())) {
      throw new IllegalArgumentException("Spill directory must be separate from catalog directory: " + spillDir);
    }
    if (resolvedIndex.getParent() != null && resolvedSpill.equals(resolvedIndex.getParent())) {
      throw new IllegalArgumentException("Spill directory must be separate from search index directory: " + spillDir);
    }
    if (queryListPath != null) {
      GroupedSuggestionsBuilder.rejectFileOverlap(
          resolvedSpill, GroupedSuggestionsBuilder.resolveRealOrNormalized(queryListPath), "query list file");
    }
    for (SnapshotWatch snap : snapshots) {
      GroupedSuggestionsBuilder.rejectFileOverlap(
          resolvedSpill, GroupedSuggestionsBuilder.resolveRealOrNormalized(snap.path()),
          "snapshot file for " + snap.acronym());
    }
    // Reject spillDir overlapping published output root, CURRENT, or generations/.
    if (resolvedSpill.equals(resolvedOutput) || resolvedOutput.startsWith(resolvedSpill)) {
      throw new IllegalArgumentException("Spill directory must not equal or enclose output directory: " + spillDir);
    }
    Path gens = resolvedOutput.resolve(GroupedSuggestionsContract.GENERATIONS_DIR);
    Path cur = resolvedOutput.resolve(GroupedSuggestionsContract.CURRENT_POINTER_FILE);
    GroupedSuggestionsBuilder.rejectFileOverlap(resolvedSpill, gens, "generations directory");
    GroupedSuggestionsBuilder.rejectFileOverlap(resolvedSpill, cur, "CURRENT pointer");
    if (Files.exists(resolvedSpill.resolve("catalog.sqlite"))
        || Files.exists(resolvedSpill.resolve("search-index.sqlite"))) {
      throw new IllegalArgumentException("Spill directory contains catalog.sqlite or search-index.sqlite: " + spillDir);
    }
  }

  private static void rejectLinkedSubpath(Path path) throws IOException {
    if (Files.isSymbolicLink(path)) {
      throw new IOException("Refusing symbolic link inside workspace: " + path);
    }
  }

  private static boolean isNonEmptyDir(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) {
      return false;
    }
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
      return stream.iterator().hasNext();
    }
  }

  private static boolean isTemporaryShard(String name, Set<String> databases, Set<String> manifests) {
    int split = name.indexOf(".tmp.");
    if (split < 0) {
      return false;
    }
    String target = name.substring(0, split);
    return (databases.contains(target) || manifests.contains(target))
        && name.substring(split + 5).matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
  }

  // Only retire files from this verified partition plan, under the writer lock. A nonempty
  // directory, unrelated file or unexpected link must survive both failure and success.
  private static void cleanupCheckpoint(Path root, List<PartitionDescriptor> partitions) {
    Path keys = root.resolve(PartitionedJobManifest.KEYS_DIR);
    Path shards = root.resolve(PartitionedJobManifest.SHARDS_DIR);
    try {
      rejectLinkedSubpath(keys);
      rejectLinkedSubpath(shards);
      for (PartitionDescriptor p : partitions) {
        Files.deleteIfExists(keys.resolve(p.keysFile()));
        Files.deleteIfExists(shards.resolve(PartitionedJobManifest.shardSqliteFileName(p.partitionIndex())));
        Files.deleteIfExists(shards.resolve(PartitionedJobManifest.shardManifestFileName(p.partitionIndex())));
      }
      Files.deleteIfExists(root.resolve(PartitionedJobManifest.JOB_MANIFEST_FILE));
      Files.deleteIfExists(keys);
      Files.deleteIfExists(shards);
      Files.deleteIfExists(root.resolve(PartitionedJobManifest.WRITER_LOCK_FILE));
      Files.deleteIfExists(root);
    } catch (IOException ignored) {
      // Never recursively delete a user-selected directory, even when it was empty at startup.
    }
  }

  private static void cancelAll(List<Future<ShardManifest>> futures) {
    for (Future<ShardManifest> f : futures) {
      f.cancel(true);
    }
  }

  /** Exclusive single-writer lock on {@code <workDir>/writer.lock}. */
  private static final class WriterLock implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;

    private WriterLock(FileChannel channel, FileLock lock) {
      this.channel = channel;
      this.lock = lock;
    }

    static WriterLock acquire(Path realWorkDir) throws IOException {
      Path lockPath = realWorkDir.resolve(PartitionedJobManifest.WRITER_LOCK_FILE);
      if (Files.isSymbolicLink(lockPath)) {
        throw new IOException("Refusing linked writer lock file: " + lockPath);
      }
      FileChannel ch = FileChannel.open(lockPath,
          StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      try {
        FileLock lock = ch.tryLock();
        if (lock == null) {
          ch.close();
          throw new IOException("Another partitioned builder holds the writer lock on: " + realWorkDir);
        }
        return new WriterLock(ch, lock);
      } catch (OverlappingFileLockException e) {
        ch.close();
        throw new IOException("Another partitioned builder in this JVM holds the writer lock on: " + realWorkDir, e);
      } catch (IOException | RuntimeException e) {
        try {
          ch.close();
        } catch (IOException ignored) {
          // Best-effort cleanup.
        }
        throw e;
      }
    }

    @Override
    public void close() {
      try {
        lock.release();
      } catch (IOException ignored) {
        // Best-effort release.
      }
      try {
        channel.close();
      } catch (IOException ignored) {
        // Best-effort close.
      }
    }
  }
}
