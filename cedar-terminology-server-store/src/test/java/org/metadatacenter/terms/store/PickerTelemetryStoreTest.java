package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.PickerTelemetryStore.MonthlyPickCount;
import org.metadatacenter.terms.store.PickerTelemetryStore.SelectionEvent;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Recording picker selections: batches, the stored defining flag, failed batches, and the monthly
 * counts that leave out narrowed searches and repeated picks within a session.
 */
public class PickerTelemetryStoreTest {

  private static SelectionEvent event(String acr, String period, String query, boolean narrowed, @Nullable String session) {
    return new SelectionEvent("2026-12-11T12:00:00Z", period, query, "termFold",
        "bioportal", acr, "http://purl.obolibrary.org/obo/" + acr + "_1", true,
        0, 12, 0, narrowed, "v1", session);
  }

  @Test
  public void monthlyPickCountsDeduplicateSessionsAndExcludeNarrowed(@TempDir Path dir) throws Exception {
    Path db = dir.resolve("telemetry.sqlite");
    try (PickerTelemetryStore store = PickerTelemetryStore.openFile(db.toString())) {
      store.initSchema();
      store.recordBatch(List.of());
      store.recordBatch(List.of(
          event("DOID", "2026-12", "melanoma", false, "sess-1"),
          // Duplicate pick in same session -> collapses to 1
          event("DOID", "2026-12", "melanoma", false, "sess-1"),
          // Different session -> counts as 2nd pick
          event("DOID", "2026-12", "melanoma", false, "sess-2"),
          // No session id -> counts independently
          event("DOID", "2026-12", "melanoma", false, null),
          // Pre-narrowed search -> excluded from cross-ontology pick counts
          event("DOID", "2026-12", "melanoma", true, "sess-3"),
          event("NCIT", "2026-11", "cancer", false, "sess-4")
      ));

      assertEquals(6L, store.totalEvents());
      List<MonthlyPickCount> counts = store.monthlyPickCounts();
      assertEquals(List.of(
          new MonthlyPickCount("DOID", "2026-12", 3L),
          new MonthlyPickCount("NCIT", "2026-11", 1L)), counts);
    }
  }

  @Test
  public void asyncWriterFlushesQueuedEventsAndHandlesClose(@TempDir Path dir) throws Exception {
    Path db = dir.resolve("async-telemetry.sqlite");
    PickerTelemetryStore store = PickerTelemetryStore.openFile(db.toString());
    store.initSchema();
    try (AsyncPickerTelemetryWriter writer = new AsyncPickerTelemetryWriter(store, 16)) {
      assertTrue(writer.enqueue(event("GO", "2026-12", "mitochondrion", false, "s1")));
      assertTrue(writer.enqueue(event("CL", "2026-12", "cell", false, "s2")));
      assertFalse(writer.enqueue(null));
      assertEquals(1L, writer.droppedCount());
    }
    // After close() joins the worker, every queued event must be persisted on disk.
    try (PickerTelemetryStore reader = PickerTelemetryStore.openFile(db.toString())) {
      assertEquals(2L, reader.totalEvents());
    }
  }

  @Test
  public void theDefiningFlagIsStoredAsOneZeroOrNull(@TempDir Path dir) throws Exception {
    Path db = dir.resolve("telemetry.sqlite");
    try (PickerTelemetryStore store = PickerTelemetryStore.openFile(db.toString())) {
      store.initSchema();
      store.recordBatch(List.of(
          definingEvent("A", Boolean.TRUE),
          definingEvent("B", Boolean.FALSE),
          definingEvent("C", null)));
    }
    List<String> stored = new ArrayList<>();
    try (Connection read = DriverManager.getConnection("jdbc:sqlite:" + db);
         Statement s = read.createStatement();
         ResultSet rs = s.executeQuery("SELECT acronym, is_defining FROM picker_selection ORDER BY acronym")) {
      while (rs.next()) {
        stored.add(rs.getString(1) + "=" + rs.getString(2));
      }
    }
    assertEquals(List.of("A=1", "B=0", "C=null"), stored);
  }

  @Test
  public void anInMemoryStoreCountsWhatItRecords() throws Exception {
    try (PickerTelemetryStore store = PickerTelemetryStore.openInMemory()) {
      store.initSchema();
      assertEquals(0L, store.totalEvents());
      assertEquals(List.of(), store.monthlyPickCounts());
      store.recordBatch(List.of(event("GO", "2026-12", "cell", false, null)));
      assertEquals(1L, store.totalEvents());
    }
  }

  @Test
  public void aBatchThatFailsWritesNothingAndLeavesTheStoreUsable() throws Exception {
    try (PickerTelemetryStore store = PickerTelemetryStore.openInMemory()) {
      // Without its table the batch cannot even be prepared.
      assertThrows(SQLException.class, () -> store.recordBatch(List.of(event("GO", "2026-12", "cell", false, null))));

      store.initSchema();
      assertThrows(SQLException.class, () -> store.recordBatch(List.of(
          event("GO", "2026-12", "cell", false, null),
          eventWithoutQuery())));
      assertEquals(0L, store.totalEvents(), "part of a failed batch was written");

      store.recordBatch(List.of(event("GO", "2026-12", "cell", false, null)));
      assertEquals(1L, store.totalEvents(), "a later batch was not committed");
    }
  }

  private static SelectionEvent definingEvent(String acronym, @Nullable Boolean defining) {
    return new SelectionEvent("2026-12-11T12:00:00Z", "2026-12", "q", "termFold", null, acronym, null, defining,
        0, 1, 0, false, null, null);
  }

  /** An event the schema refuses, since a query is required. */
  @SuppressWarnings("NullAway")
  private static SelectionEvent eventWithoutQuery() {
    return new SelectionEvent("2026-12-11T12:00:00Z", "2026-12", null, "termFold", null, "GO", null, null,
        0, 1, 0, false, null, null);
  }
}
