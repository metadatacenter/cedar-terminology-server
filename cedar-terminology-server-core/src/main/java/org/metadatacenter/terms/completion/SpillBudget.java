package org.metadatacenter.terms.completion;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe disk spill and private shard byte ceiling tracker.
 *
 * <p>Prevents a partitioned build from exhausting local disk across external sort runs, key slices,
 * candidate spill files, fold-grouper spill runs, and committed shard SQLite artifacts.
 */
final class SpillBudget {

  private final long maxBytes;
  private final AtomicLong currentBytes = new AtomicLong(0L);
  private final AtomicLong peakBytes = new AtomicLong(0L);

  SpillBudget(long maxBytes) {
    if (maxBytes <= 0) {
      throw new IllegalArgumentException("maxBytes must be positive: " + maxBytes);
    }
    this.maxBytes = maxBytes;
  }

  void reserve(long bytes, String label) throws IOException {
    if (bytes <= 0) {
      return;
    }
    while (true) {
      long cur = currentBytes.get();
      long next;
      try {
        next = Math.addExact(cur, bytes);
      } catch (ArithmeticException overflow) {
        throw exceeded(bytes, label, cur);
      }
      if (next > maxBytes) {
        throw exceeded(bytes, label, cur);
      }
      if (currentBytes.compareAndSet(cur, next)) {
        peakBytes.accumulateAndGet(next, Math::max);
        return;
      }
    }
  }

  void release(long bytes) {
    if (bytes <= 0) {
      return;
    }
    currentBytes.accumulateAndGet(bytes, (cur, delta) -> Math.max(0L, cur - delta));
  }

  long currentBytes() {
    return currentBytes.get();
  }

  long peakBytes() {
    return peakBytes.get();
  }

  long maxBytes() {
    return maxBytes;
  }

  private IOException exceeded(long requested, String label, long current) {
    return new IOException("Partitioned build exceeded maxSpillBytes limit (" + maxBytes
        + " bytes) while allocating " + requested + " bytes for " + label
        + " (current=" + current + " bytes)");
  }
}
