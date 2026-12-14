package org.metadatacenter.terms;

import static java.util.Objects.requireNonNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TerminologyMonitorTest {
  private static final String DATE = "2026-01-01T00:00:00Z";
  private static final String FAILED = "2026-02-01T00:00:00Z";
  private static final String REEXTRACTED = "2026-03-01T00:00:00Z";

  private static class TestClock extends Clock {
    Instant now = Instant.parse(REEXTRACTED);
    public ZoneId getZone() { return ZoneOffset.UTC; }
    public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    public Instant instant() { return now; }
  }

  @Test
  void reportsReleasesRoutingStorageAndFailedAttemptsSeparately(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("catalog.sqlite");
    Path folder = Files.createDirectories(dir.resolve("snapshots/TEST"));
    Path raw = Files.createDirectories(folder.resolve("raw"));
    Files.write(raw.resolve("source.gz"), new byte[11]);
    Files.write(raw.resolve("source.gz.expanded"), new byte[12]);
    Files.write(folder.resolve("0".repeat(64) + ".sqlite"), new byte[13]);
    Files.write(folder.resolve("labels.db"), new byte[14]);
    Files.write(dir.resolve("backup.sqlite"), new byte[15]);
    Path held = Files.write(folder.resolve("one.sqlite"), new byte[16]);
    try (var c = CatalogStore.openFile(file.toString())) {
      c.initSchema();
      c.upsertOntology(new CatalogStore.OntologyInfo("TEST", "Test source", null, "OWL"));
      c.addSnapshot(new CatalogStore.SnapshotInfo("one", "TEST", "1", null, DATE,
          "OWL", "flat", 1, 0, "snapshots/TEST/one.sqlite", "same-bytes", "open"));
      c.addSnapshot(new CatalogStore.SnapshotInfo("two", "TEST", "1", null, REEXTRACTED,
          "OWL", "flat", 2, 0, "snapshots/TEST/two.sqlite", "same-bytes", "open"));
      c.setTag("TEST", "latest", "two");
      c.recordIngestEvent(event("ingest", "succeeded", DATE));
      c.recordIngestEvent(event("ingest", "failed", FAILED));
      c.recordIngestEvent(event("reextract", "succeeded", REEXTRACTED));
    }
    try (var c = CatalogStore.openForRead(file.toString()); var i = SearchIndexStore.openInMemory()) {
      i.initSchema();
      i.replaceOntology("TEST", "one", DATE, List.of(), Map.of());
      i.replaceOntology("OTHER", "version", DATE, List.of(), Map.of());
      var clock = new TestClock();
      var monitor = new TerminologyMonitor(c, i, Set.of("TEST"), Set.of("ABSENT"), file, null,
          dir.resolve("telemetry.sqlite"), clock);
      var report = monitor.report();
      var source = report.sources().get(0);
      assertTrue(source.search());
      assertFalse(source.browse());
      assertEquals(List.of("ABSENT"), report.uncataloguedRoutes());
      assertEquals(List.of("OTHER"), report.indexOnly());
      assertEquals("one", source.indexedId());
      assertEquals("two", source.currentId());
      assertEquals(2, source.snapshots());
      assertEquals(1, source.releases());
      assertEquals(1, source.missingFiles());
      assertEquals(DATE, source.lastSuccess());
      assertEquals(DATE, report.lastSuccess());
      assertEquals(FAILED, report.failedIngests().get(0).completedAt());
      assertEquals(REEXTRACTED, source.lastSnapshot());
      assertEquals(3, requireNonNull(monitor.history("TEST")).events().size());
      assertNull(requireNonNull(monitor.history("TEST")).snapshots().get(0).bytes());
      assertEquals(16, report.storage().snapshots());
      assertEquals(11, report.storage().downloads());
      assertEquals(12, report.storage().workingCopies());
      assertEquals(13, report.storage().unreferenced());
      assertEquals(14, report.storage().other());
      assertFalse(Files.exists(dir.resolve("telemetry.sqlite")));
      assertEquals(16, Files.size(held));
      Files.write(folder.resolve("two.sqlite"), new byte[17]);
      clock.now = clock.now.plusSeconds(299);
      assertSame(report, monitor.report());
      clock.now = clock.now.plusSeconds(1);
      assertEquals(33, monitor.report().storage().snapshots());
      assertEquals(0, monitor.report().sources().get(0).missingFiles());
    }
  }

  @Test
  void onePhysicalSnapshotIsCountedOnceAcrossPathAliases(@TempDir Path dir) throws Exception {
    Path folder = Files.createDirectories(dir.resolve("snapshots/TEST"));
    Path file = Files.write(folder.resolve("a".repeat(64) + ".sqlite"), new byte[123]);
    Path alias = Files.createSymbolicLink(dir.resolve("alias"), folder).resolve(file.getFileName());
    var collector = new TerminologyStorage.Collector();
    assertEquals(123L, collector.snapshot(alias.toString()));
    var storage = collector.measure(dir.resolve("catalog.sqlite"), null, dir.resolve("telemetry.sqlite"));
    assertEquals(123L, storage.snapshots());
    assertEquals(0L, storage.unreferenced());
  }

  @Test
  void repeatedSuccessAdvancesLastIngestWithoutChangingTheSnapshotDate(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("catalog.sqlite");
    try (var c = CatalogStore.openFile(file.toString())) {
      c.initSchema();
      c.upsertOntology(new CatalogStore.OntologyInfo("TEST", "Test", null, "OWL"));
      c.addSnapshot(new CatalogStore.SnapshotInfo("one", "TEST", "1", null, DATE,
          "OWL", "flat", 1, 0, "one.sqlite", "hash", "open"));
      c.setTag("TEST", "latest", "one");
      var clock = new TestClock();
      var monitor = new TerminologyMonitor(c, null, Set.of(), Set.of(), file, null,
          dir.resolve("telemetry.sqlite"), clock);
      c.recordIngestEvent(event("ingest", "succeeded", DATE));
      assertEquals(DATE, monitor.report().lastSuccess());
      String later = "2026-01-01T00:00:00.123456789Z";
      c.recordIngestEvent(event("ingest", "succeeded", later));
      clock.now = clock.now.plusSeconds(300);
      var source = monitor.report().sources().get(0);
      assertEquals(later, source.lastSuccess());
      assertEquals(later, monitor.report().lastSuccess());
      assertEquals(later, requireNonNull(monitor.history("TEST")).events().get(1).completedAt());
      assertEquals(DATE, source.lastSnapshot());
      assertEquals(1, source.snapshots());
    }
  }

  private static CatalogStore.IngestEvent event(String kind, String status, String time) {
    return new CatalogStore.IngestEvent(time, "TEST", "failed".equals(status) ? null : "one",
        kind, status, "bioportal", null, "1", null, null, time, null, time, null, null, null);
  }
}
