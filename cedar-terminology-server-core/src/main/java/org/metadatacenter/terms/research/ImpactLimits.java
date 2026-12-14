package org.metadatacenter.terms.research;

import org.jspecify.annotations.Nullable;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Configurable resource limits, cooperative cancellation, and typed exceptions for
 * bounded-memory large branch, value-set, and whole-ontology release-impact comparisons.
 */
public record ImpactLimits(
    long maxMembers,
    int maxPathDepth,
    long maxTempBytes,
    long timeoutMillis,
    int batchSize,
    int sqliteCacheKib,
    int maxCycleWarnings,
    int maxWholeOntologyConcepts,
    long inlineMemberLimit,
    boolean allowLargeOntologies
) {
  public static final long DEFAULT_MAX_MEMBERS = 2_000_000L;
  public static final int DEFAULT_MAX_PATH_DEPTH = 256;
  public static final long DEFAULT_MAX_TEMP_BYTES = 2L * 1024L * 1024L * 1024L;
  public static final long DEFAULT_TIMEOUT_MILLIS = 600_000L;
  public static final int DEFAULT_BATCH_SIZE = 2048;
  public static final int DEFAULT_SQLITE_CACHE_KIB = 16_384;
  public static final int DEFAULT_MAX_CYCLE_WARNINGS = 100;
  public static final int DEFAULT_MAX_WHOLE_ONTOLOGY_CONCEPTS = 25_000;
  public static final long DEFAULT_INLINE_MEMBER_LIMIT = 100_000L;
  public static final boolean DEFAULT_ALLOW_LARGE_ONTOLOGIES = false;

  /** Backward-compatible constructor keeping large-ontology opt-in disabled by default. */
  public ImpactLimits(
      long maxMembers,
      int maxPathDepth,
      long maxTempBytes,
      long timeoutMillis,
      int batchSize,
      int sqliteCacheKib,
      int maxCycleWarnings,
      int maxWholeOntologyConcepts,
      long inlineMemberLimit
  ) {
    this(maxMembers, maxPathDepth, maxTempBytes, timeoutMillis, batchSize, sqliteCacheKib,
        maxCycleWarnings, maxWholeOntologyConcepts, inlineMemberLimit, DEFAULT_ALLOW_LARGE_ONTOLOGIES);
  }

  public ImpactLimits {
    if (maxMembers < 1L) throw new IllegalArgumentException("maxMembers must be positive");
    if (maxPathDepth < 1) throw new IllegalArgumentException("maxPathDepth must be positive");
    if (maxTempBytes < 65_536L) throw new IllegalArgumentException("maxTempBytes must be at least 65536");
    if (timeoutMillis < 1L) throw new IllegalArgumentException("timeoutMillis must be positive");
    if (batchSize < 1 || batchSize > 65_536) throw new IllegalArgumentException("batchSize must be in [1, 65536]");
    if (sqliteCacheKib < 256) throw new IllegalArgumentException("sqliteCacheKib must be at least 256");
    if (maxCycleWarnings < 0) throw new IllegalArgumentException("maxCycleWarnings must be non-negative");
    if (maxWholeOntologyConcepts < 0) throw new IllegalArgumentException("maxWholeOntologyConcepts must be non-negative");
    if (inlineMemberLimit < 0L) throw new IllegalArgumentException("inlineMemberLimit must be non-negative");
  }

  public static ImpactLimits defaults() {
    return new ImpactLimits(
        DEFAULT_MAX_MEMBERS,
        DEFAULT_MAX_PATH_DEPTH,
        DEFAULT_MAX_TEMP_BYTES,
        DEFAULT_TIMEOUT_MILLIS,
        DEFAULT_BATCH_SIZE,
        DEFAULT_SQLITE_CACHE_KIB,
        DEFAULT_MAX_CYCLE_WARNINGS,
        DEFAULT_MAX_WHOLE_ONTOLOGY_CONCEPTS,
        DEFAULT_INLINE_MEMBER_LIMIT,
        DEFAULT_ALLOW_LARGE_ONTOLOGIES
    );
  }

  public ImpactLimits withMaxMembers(long value) {
    return new ImpactLimits(value, maxPathDepth, maxTempBytes, timeoutMillis, batchSize, sqliteCacheKib,
        maxCycleWarnings, maxWholeOntologyConcepts, inlineMemberLimit, allowLargeOntologies);
  }

  public ImpactLimits withMaxPathDepth(int value) {
    return new ImpactLimits(maxMembers, value, maxTempBytes, timeoutMillis, batchSize, sqliteCacheKib,
        maxCycleWarnings, maxWholeOntologyConcepts, inlineMemberLimit, allowLargeOntologies);
  }

  public ImpactLimits withMaxTempBytes(long value) {
    return new ImpactLimits(maxMembers, maxPathDepth, value, timeoutMillis, batchSize, sqliteCacheKib,
        maxCycleWarnings, maxWholeOntologyConcepts, inlineMemberLimit, allowLargeOntologies);
  }

  public ImpactLimits withTimeoutMillis(long value) {
    return new ImpactLimits(maxMembers, maxPathDepth, maxTempBytes, value, batchSize, sqliteCacheKib,
        maxCycleWarnings, maxWholeOntologyConcepts, inlineMemberLimit, allowLargeOntologies);
  }

  public ImpactLimits withBatchSize(int value) {
    return new ImpactLimits(maxMembers, maxPathDepth, maxTempBytes, timeoutMillis, value, sqliteCacheKib,
        maxCycleWarnings, maxWholeOntologyConcepts, inlineMemberLimit, allowLargeOntologies);
  }

  public ImpactLimits withInlineMemberLimit(long value) {
    return new ImpactLimits(maxMembers, maxPathDepth, maxTempBytes, timeoutMillis, batchSize, sqliteCacheKib,
        maxCycleWarnings, maxWholeOntologyConcepts, value, allowLargeOntologies);
  }

  public ImpactLimits withSqliteCacheKib(int value) {
    return new ImpactLimits(maxMembers, maxPathDepth, maxTempBytes, timeoutMillis, batchSize, value,
        maxCycleWarnings, maxWholeOntologyConcepts, inlineMemberLimit, allowLargeOntologies);
  }

  public ImpactLimits withMaxWholeOntologyConcepts(int value) {
    return new ImpactLimits(maxMembers, maxPathDepth, maxTempBytes, timeoutMillis, batchSize, sqliteCacheKib,
        maxCycleWarnings, value, inlineMemberLimit, allowLargeOntologies);
  }

  public ImpactLimits withAllowLargeOntologies(boolean value) {
    return new ImpactLimits(maxMembers, maxPathDepth, maxTempBytes, timeoutMillis, batchSize, sqliteCacheKib,
        maxCycleWarnings, maxWholeOntologyConcepts, inlineMemberLimit, value);
  }

  public String mode() {
    return allowLargeOntologies ? "large-branches+large-ontologies" : "large-branches";
  }

  public long effectiveWholeOntologyConceptLimit() {
    return allowLargeOntologies ? maxMembers : maxWholeOntologyConcepts;
  }

  public int wholeOntologyPageSize() {
    return Math.min(16_384, Math.max(batchSize * 4, 512));
  }

  /** Cooperative cancellation token that can also cancel an active SQLite JDBC statement. */
  public static final class CancellationToken {
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicReference<@Nullable Statement> activeStatement = new AtomicReference<>();

    public void cancel() {
      cancelled.set(true);
      Statement stmt = activeStatement.get();
      if (stmt != null) {
        try {
          stmt.cancel();
        } catch (SQLException ignored) {
          // Best-effort cancellation
        }
      }
    }

    public boolean isCancelled() {
      return cancelled.get() || Thread.currentThread().isInterrupted();
    }

    public void checkCancelled() {
      if (isCancelled()) {
        throw new CancelledException("Comparison cancelled");
      }
    }

    void registerStatement(Statement stmt) {
      activeStatement.set(stmt);
      if (isCancelled()) {
        try {
          stmt.cancel();
        } catch (SQLException ignored) {
          // Best-effort cancellation
        }
        throw new CancelledException("Comparison cancelled");
      }
    }

    void clearStatement(Statement stmt) {
      activeStatement.compareAndSet(stmt, null);
    }
  }

  public abstract static class ImpactException extends RuntimeException {
    private final int exitCode;

    protected ImpactException(int exitCode, String message) {
      super(message);
      this.exitCode = exitCode;
    }

    protected ImpactException(int exitCode, String message, Throwable cause) {
      super(message, cause);
      this.exitCode = exitCode;
    }

    public int exitCode() {
      return exitCode;
    }
  }

  public static final class InvalidInputException extends ImpactException {
    public InvalidInputException(String message) { super(2, message); }
    public InvalidInputException(String message, Throwable cause) { super(2, message, cause); }
  }

  public static final class ResourceLimitException extends ImpactException {
    private final String limitName;

    public ResourceLimitException(String limitName, String message) {
      super(3, message);
      this.limitName = limitName;
    }

    public String limitName() {
      return limitName;
    }
  }

  public static final class CancelledException extends ImpactException {
    public CancelledException(String message) { super(4, message); }
    public CancelledException(String message, Throwable cause) { super(4, message, cause); }
  }

  public static final class OperationalFailureException extends ImpactException {
    public OperationalFailureException(String message) { super(5, message); }
    public OperationalFailureException(String message, Throwable cause) { super(5, message, cause); }
  }
}
