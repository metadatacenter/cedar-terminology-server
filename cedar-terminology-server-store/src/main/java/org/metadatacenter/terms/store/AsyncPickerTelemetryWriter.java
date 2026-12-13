package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.PickerTelemetryStore.SelectionEvent;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Non-blocking bounded-queue writer for {@link PickerTelemetryStore}.
 *
 * <p>Request threads call {@link #enqueue} which returns immediately and drops under backpressure
 * rather than slowing down or failing search/picker calls. A single daemon thread drains events in
 * batches and flushes remaining buffered items on {@link #close()}.
 */
public final class AsyncPickerTelemetryWriter implements AutoCloseable {

  public static final int DEFAULT_CAPACITY = 4096;
  private static final int MAX_BATCH_SIZE = 128;

  private final PickerTelemetryStore store;
  private final ArrayBlockingQueue<SelectionEvent> queue;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private final AtomicLong droppedCount = new AtomicLong();
  private final AtomicLong writtenCount = new AtomicLong();
  private final AtomicLong errorCount = new AtomicLong();
  private final Thread worker;

  public AsyncPickerTelemetryWriter(PickerTelemetryStore store) {
    this(store, DEFAULT_CAPACITY);
  }

  public AsyncPickerTelemetryWriter(PickerTelemetryStore store, int capacity) {
    this.store = store;
    this.queue = new ArrayBlockingQueue<>(Math.max(capacity, 1));
    this.worker = new Thread(this::drainLoop, "picker-telemetry-writer");
    this.worker.setDaemon(true);
    this.worker.start();
  }

  /** Non-blocking enqueue; returns {@code false} and increments {@link #droppedCount()} if full or closed. */
  public boolean enqueue(@Nullable SelectionEvent event) {
    if (!running.get() || event == null) {
      droppedCount.incrementAndGet();
      return false;
    }
    boolean offered = queue.offer(event);
    if (!offered) {
      droppedCount.incrementAndGet();
    }
    return offered;
  }

  public long droppedCount() {
    return droppedCount.get();
  }

  public long writtenCount() {
    return writtenCount.get();
  }

  public long errorCount() {
    return errorCount.get();
  }

  private void drainLoop() {
    List<SelectionEvent> batch = new ArrayList<>(MAX_BATCH_SIZE);
    while (running.get() || !queue.isEmpty()) {
      try {
        SelectionEvent first = queue.poll(250, TimeUnit.MILLISECONDS);
        if (first == null) {
          continue;
        }
        batch.add(first);
        queue.drainTo(batch, MAX_BATCH_SIZE - 1);
        flushBatch(batch);
      } catch (InterruptedException e) {
        if (!running.get()) {
          break;
        }
      }
    }
    // Final drain after shutdown signal.
    queue.drainTo(batch);
    if (!batch.isEmpty()) {
      flushBatch(batch);
    }
  }

  private void flushBatch(List<SelectionEvent> batch) {
    try {
      store.recordBatch(batch);
      writtenCount.addAndGet(batch.size());
    } catch (SQLException e) {
      errorCount.incrementAndGet();
    } finally {
      batch.clear();
    }
  }

  @Override
  public void close() throws SQLException {
    if (running.compareAndSet(true, false)) {
      worker.interrupt();
      try {
        worker.join(5_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    store.close();
  }
}
