package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.PickerTelemetryStore.SelectionEvent;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The background telemetry writer: dropping rather than blocking when its queue is full or it is
 * closed, writing everything it accepted before close returns, counting failed writes, and closing
 * from an interrupted thread.
 */
public class AsyncPickerTelemetryWriterTest {

  private static SelectionEvent event(String acronym) {
    return new SelectionEvent("2026-12-11T12:00:00Z", "2026-12", "cell", "termFold", "bioportal", acronym,
        null, null, 0, 1, 0, false, "v1", null);
  }

  @Test
  public void aFullQueueDropsAndEverythingAcceptedIsWrittenOnClose(@TempDir Path dir) throws Exception {
    Path db = dir.resolve("telemetry.sqlite");
    PickerTelemetryStore store = PickerTelemetryStore.openFile(db.toString());
    store.initSchema();
    AsyncPickerTelemetryWriter writer;
    long accepted;
    // Another connection holds the write lock, so the worker waits on the first batch it takes.
    try (Connection lock = DriverManager.getConnection("jdbc:sqlite:" + db);
         Statement sql = lock.createStatement()) {
      sql.execute("BEGIN IMMEDIATE");
      writer = new AsyncPickerTelemetryWriter(store, 1);
      assertTrue(writer.enqueue(event("A")));
      // The one-slot queue accepts B only once the worker has taken A.
      while (!writer.enqueue(event("B"))) {
        Thread.onSpinWait();
      }
      accepted = 2;
      // The worker now drains the queue at most once more before it waits on the lock, so at most
      // two more events fit and the rest are dropped.
      long droppedBefore = writer.droppedCount();
      int acceptedNow = 0;
      for (int i = 0; i < 10; i++) {
        if (writer.enqueue(event("C" + i))) {
          acceptedNow++;
        }
      }
      assertTrue(acceptedNow <= 2, "a full queue accepted " + acceptedNow + " events");
      assertEquals(droppedBefore + 10 - acceptedNow, writer.droppedCount());
      accepted += acceptedNow;

      // Close while the worker still waits, with an event left in the queue, then release the lock.
      AsyncPickerTelemetryWriter closing = writer;
      Thread closer = new Thread(() -> {
        try {
          closing.close();
        } catch (SQLException e) {
          throw new IllegalStateException(e);
        }
      });
      closer.start();
      while (closer.getState() != Thread.State.TIMED_WAITING && closer.isAlive()) {
        Thread.onSpinWait();
      }
      sql.execute("COMMIT");
      closer.join();
    }

    assertEquals(accepted, writer.writtenCount());
    assertEquals(0L, writer.errorCount());
    try (PickerTelemetryStore reader = PickerTelemetryStore.openFile(db.toString())) {
      assertEquals(accepted, reader.totalEvents());
    }
  }

  @Test
  public void aClosedWriterRefusesEventsAndClosingAgainDoesNothing() throws Exception {
    PickerTelemetryStore store = PickerTelemetryStore.openInMemory();
    store.initSchema();
    AsyncPickerTelemetryWriter writer = new AsyncPickerTelemetryWriter(store);
    writer.close();

    assertFalse(writer.enqueue(event("A")));
    assertEquals(1L, writer.droppedCount());
    assertEquals(0L, writer.writtenCount());
    writer.close();
    assertEquals(0L, writer.errorCount());
  }

  @Test
  public void aBatchTheStoreRefusesIsCountedAsAnError() throws Exception {
    // Without its schema the store refuses every batch.
    PickerTelemetryStore store = PickerTelemetryStore.openInMemory();
    AsyncPickerTelemetryWriter writer = new AsyncPickerTelemetryWriter(store, 8);
    assertTrue(writer.enqueue(event("A")));
    writer.close();

    assertEquals(1L, writer.errorCount());
    assertEquals(0L, writer.writtenCount());
    assertEquals(0L, writer.droppedCount());
  }

  @Test
  public void closingFromAnInterruptedThreadKeepsTheInterrupt() throws Exception {
    PickerTelemetryStore store = PickerTelemetryStore.openInMemory();
    store.initSchema();
    AsyncPickerTelemetryWriter writer = new AsyncPickerTelemetryWriter(store, 8);
    Thread.currentThread().interrupt();
    try {
      writer.close();
      assertTrue(Thread.currentThread().isInterrupted(), "close cleared the caller's interrupt");
    } finally {
      Thread.interrupted();
    }
    assertFalse(writer.enqueue(event("A")));
  }
}
