package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The report measures raw identity by the bytes of each download, not by the version id, which is the content hash
 * itself. Two downloads with the same content are one snapshot row and two ingest events; they count as two
 * downloads that content identity merges.
 */
class ContentHashReportTest {

  @Test
  void downloadsAreCountedByTheirBytes(@TempDir Path dir) throws Exception {
    Path snapshots = Files.createDirectories(dir.resolve("snapshots").resolve("EX"));
    Path first = snapshots.resolve("a.sqlite");
    Path second = snapshots.resolve("b.sqlite");
    String one = snapshot(first, "One");
    String two = snapshot(second, "Two");
    Path catalogFile = dir.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogFile.toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(one, "EX", "1", "2025-01-01", "2025-01-01T00:00:00Z", "OWL",
          "flat", 1, 0, "snapshots/EX/a.sqlite", "raw-1", "open"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(two, "EX", "2", "2025-02-01", "2025-02-01T00:00:00Z", "OWL",
          "flat", 1, 0, "snapshots/EX/b.sqlite", "raw-2", "open"));
      catalog.setTag("EX", CatalogStore.TAG_LATEST, two);
      // A later download, byte-different, re-serializes release one.
      catalog.recordIngestEvent(new CatalogStore.IngestEvent("e1", "EX", one, "ingest", "succeeded", "bioportal",
          null, "1", null, null, "2025-01-01T00:00:00Z", null, "2025-01-01T00:00:00Z", null, "raw-1", null,
          "bioportal"));
      catalog.recordIngestEvent(new CatalogStore.IngestEvent("e2", "EX", one, "ingest", "succeeded", "bioportal",
          null, "1b", null, null, "2025-03-01T00:00:00Z", null, "2025-03-01T00:00:00Z", null, "raw-1b", null,
          "bioportal"));
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream previous = System.out;
    System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
    try {
      ContentHashReport.main(new String[]{catalogFile.toString(), "EX"});
    } finally {
      System.setOut(previous);
    }
    String report = out.toString(StandardCharsets.UTF_8);
    // vers raw stored struct full merge drift: the two releases differ only in a label
    assertTrue(report.matches("(?s).*\\nEX\\s+2\\s+3\\s+2\\s+1\\s+2\\s+1\\s+0\\s.*"), report);
    assertTrue(report.contains("1 downloads that normalized (full) identity merges"), report);
  }

  private static String snapshot(Path file, String label) throws Exception {
    try (SnapshotStore store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      store.addConcept("http://ex.org/1", label);
      store.materialize();
      return store.normalizedContentHash(true);
    }
  }
}
