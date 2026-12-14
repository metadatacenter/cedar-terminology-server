package org.metadatacenter.terms.completion;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildResult;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Configuration, cancellation, and telemetry contracts for the partitioned offline grouped
 * suggestions builder.
 */
public final class PartitionedSuggestionsConfig {

  public static final int COMPILER_VERSION = 1;
  public static final int SHARD_SCHEMA_VERSION = 1;
  public static final int JOB_MANIFEST_SCHEMA_VERSION = 1;

  public static final int DEFAULT_PARTITIONS = 4;
  public static final int MAX_PARTITIONS = 1_024;
  public static final int MAX_WORKERS = 32;
  public static final long MIN_WORKING_BYTES = 64L * 1024L;
  public static final long DEFAULT_WORKING_BYTES = 16L * 1024L * 1024L;
  public static final long MAX_WORKING_BYTES = 1024L * 1024L * 1024L;
  public static final long MIN_SPILL_BYTES = 1024L * 1024L;
  public static final long DEFAULT_MIN_SPILL_BYTES = 512L * 1024L * 1024L;

  private PartitionedSuggestionsConfig() {}

  /** Cooperative cancellation handle checked across planning, worker shards, and merge. */
  public static final class CancellationSignal {
    private final @Nullable CancellationSignal parent;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile @Nullable String reason;

    public CancellationSignal() {
      this(null);
    }

    private CancellationSignal(@Nullable CancellationSignal parent) {
      this.parent = parent;
    }

    static CancellationSignal childOf(CancellationSignal parent) {
      return new CancellationSignal(parent);
    }

    public void cancel() {
      cancel("Cancelled by caller");
    }

    public void cancel(@Nullable String reason) {
      this.reason = reason;
      cancelled.set(true);
    }

    public boolean isCancelled() {
      return cancelled.get()
          || (parent != null && parent.isCancelled())
          || Thread.currentThread().isInterrupted();
    }

    public @Nullable String reason() {
      if (parent != null && parent.reason() != null) {
        return parent.reason();
      }
      return reason;
    }
  }

  /**
   * Explicit partitioned execution controls: partition count or size, bounded worker count,
   * spill/checkpoint workspace, working memory budget, disk ceiling, sorted-stream mode, and
   * resume behavior.
   */
  public record PartitionOptions(
      int partitions,
      int partitionSize,
      int workers,
      @Nullable Path spillDir,
      long workingBytes,
      long maxSpillBytes,
      boolean resume,
      boolean sortedInput,
      boolean cleanupWorkOnSuccess,
      boolean allowEquivalenceReuse) {

    public PartitionOptions {
      if (partitions < 0 || partitions > MAX_PARTITIONS) {
        throw new IllegalArgumentException("partitions must be between 0 and " + MAX_PARTITIONS);
      }
      if (partitionSize < 0 || partitionSize > BuildBounds.HARD_MAX_INPUTS) {
        throw new IllegalArgumentException("partitionSize must be between 0 and " + BuildBounds.HARD_MAX_INPUTS);
      }
      if (partitions > 0 && partitionSize > 0) {
        throw new IllegalArgumentException("Specify either partitions or partitionSize, not both");
      }
      if (partitions == 0 && partitionSize == 0) {
        partitions = DEFAULT_PARTITIONS;
      }
      if (workers < 1 || workers > MAX_WORKERS) {
        throw new IllegalArgumentException("workers must be between 1 and " + MAX_WORKERS);
      }
      if (workingBytes < MIN_WORKING_BYTES || workingBytes > MAX_WORKING_BYTES) {
        throw new IllegalArgumentException(
            "workingBytes must be between " + MIN_WORKING_BYTES + " and " + MAX_WORKING_BYTES);
      }
      if (maxSpillBytes < MIN_SPILL_BYTES) {
        throw new IllegalArgumentException("maxSpillBytes must be >= " + MIN_SPILL_BYTES);
      }
      if (resume && spillDir == null) {
        throw new IllegalArgumentException("resume requires an explicit spillDir");
      }
    }

    public static int defaultWorkers() {
      return Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors()));
    }

    public static long defaultMaxSpillBytes(BuildBounds bounds) {
      long scaled;
      try {
        scaled = Math.multiplyExact(bounds.maxTotalPayloadBytes(), 4L);
      } catch (ArithmeticException overflow) {
        scaled = Long.MAX_VALUE / 2;
      }
      return Math.max(DEFAULT_MIN_SPILL_BYTES, scaled);
    }

    public static PartitionOptions defaults(BuildBounds bounds) {
      return new PartitionOptions(
          DEFAULT_PARTITIONS,
          0,
          defaultWorkers(),
          null,
          DEFAULT_WORKING_BYTES,
          defaultMaxSpillBytes(bounds),
          false,
          false,
          true,
          true);
    }

    public PartitionOptions withPartitions(int partitions) {
      return new PartitionOptions(
          partitions, 0, workers, spillDir, workingBytes, maxSpillBytes,
          resume, sortedInput, cleanupWorkOnSuccess, allowEquivalenceReuse);
    }

    public PartitionOptions withPartitionSize(int partitionSize) {
      return new PartitionOptions(
          0, partitionSize, workers, spillDir, workingBytes, maxSpillBytes,
          resume, sortedInput, cleanupWorkOnSuccess, allowEquivalenceReuse);
    }

    public PartitionOptions withWorkers(int workers) {
      return new PartitionOptions(
          partitions, partitionSize, workers, spillDir, workingBytes, maxSpillBytes,
          resume, sortedInput, cleanupWorkOnSuccess, allowEquivalenceReuse);
    }

    public PartitionOptions withSpillDir(@Nullable Path spillDir) {
      return new PartitionOptions(
          partitions, partitionSize, workers, spillDir, workingBytes, maxSpillBytes,
          resume, sortedInput, cleanupWorkOnSuccess, allowEquivalenceReuse);
    }

    public PartitionOptions withWorkingBytes(long workingBytes) {
      return new PartitionOptions(
          partitions, partitionSize, workers, spillDir, workingBytes, maxSpillBytes,
          resume, sortedInput, cleanupWorkOnSuccess, allowEquivalenceReuse);
    }

    public PartitionOptions withMaxSpillBytes(long maxSpillBytes) {
      return new PartitionOptions(
          partitions, partitionSize, workers, spillDir, workingBytes, maxSpillBytes,
          resume, sortedInput, cleanupWorkOnSuccess, allowEquivalenceReuse);
    }

    public PartitionOptions withResume(boolean resume) {
      return new PartitionOptions(
          partitions, partitionSize, workers, spillDir, workingBytes, maxSpillBytes,
          resume, sortedInput, cleanupWorkOnSuccess, allowEquivalenceReuse);
    }

    public PartitionOptions withSortedInput(boolean sortedInput) {
      return new PartitionOptions(
          partitions, partitionSize, workers, spillDir, workingBytes, maxSpillBytes,
          resume, sortedInput, cleanupWorkOnSuccess, allowEquivalenceReuse);
    }

    public PartitionOptions withCleanupWorkOnSuccess(boolean cleanupWorkOnSuccess) {
      return new PartitionOptions(
          partitions, partitionSize, workers, spillDir, workingBytes, maxSpillBytes,
          resume, sortedInput, cleanupWorkOnSuccess, allowEquivalenceReuse);
    }

    public PartitionOptions withAllowEquivalenceReuse(boolean allowEquivalenceReuse) {
      return new PartitionOptions(
          partitions, partitionSize, workers, spillDir, workingBytes, maxSpillBytes,
          resume, sortedInput, cleanupWorkOnSuccess, allowEquivalenceReuse);
    }
  }

  /** Measured work, avoidance, spill, and resource statistics for one partitioned build. */
  public record PartitionedBuildMetrics(
      int partitionCount,
      int workersUsed,
      int resumedShards,
      int executedShards,
      long evaluatedQueries,
      long serialEquivalentSearchCalls,
      long directIndexSearchCalls,
      long candidateCaptureQueries,
      long fallbackReferenceCalls,
      long avoidedWindow10Calls,
      long avoidedCaseVariantCalls,
      long avoidedEmptyPrefixCalls,
      long avoidedPrefixSubsetCalls,
      long externalSortSpillRuns,
      long diskSpilledGroupings,
      long candidateStackSpills,
      long peakWorkingBytes,
      long peakSpillBytes,
      long totalShardBytes,
      long elapsedMillis) {

    public long totalActualIndexCalls() {
      return directIndexSearchCalls + candidateCaptureQueries + fallbackReferenceCalls;
    }

    public long totalAvoidedSearchCalls() {
      return Math.max(0L, serialEquivalentSearchCalls - totalActualIndexCalls());
    }
  }

  /** Combined publication result and measured build telemetry. */
  public record PartitionedBuildResult(BuildResult buildResult, PartitionedBuildMetrics metrics) {}
}
