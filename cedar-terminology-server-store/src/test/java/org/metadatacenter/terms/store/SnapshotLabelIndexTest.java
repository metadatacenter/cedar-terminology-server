package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the offline label-index companion of a snapshot: when a companion is found or refused,
 * how a manifest is parsed, when an open store stops trusting a companion whose files changed or
 * whose manifest is missing, the historical planning report, and the help routes of the entry point.
 */
class SnapshotLabelIndexTest {

  private static final String HEX_A = "a".repeat(64);
  private static final String HEX_B = "0123456789abcdef".repeat(4);

  private static Path writeSnapshot(Path file) throws Exception {
    Files.createDirectories(file.getParent());
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      s.addConcept("http://ex/root", "Root");
      s.addConcept("http://ex/heart", "Heart");
      s.addEdge("http://ex/heart", "http://ex/root", "rdfs:subClassOf");
      s.addLabels(List.of(new SnapshotStore.LabelRow("http://ex/heart", "skos:altLabel", "en", "cardiac organ")));
      s.materialize();
    }
    return file;
  }

  @Test
  void aCompanionNeedsAClosedStandaloneSnapshot(@TempDir Path dir) throws Exception {
    Path source = writeSnapshot(dir.resolve("onto.sqlite"));
    assertNull(SnapshotLabelIndex.find(source));
    assertNull(SnapshotLabelIndex.forCandidate(source, dir.resolve("absent.fts5")));

    Path index = SnapshotLabelIndex.build(source);
    assertEquals(SnapshotLabelIndex.fileFor(source), index);
    assertNotNull(SnapshotLabelIndex.find(source));
    assertNotNull(SnapshotLabelIndex.forCandidate(source, index));

    // A write-ahead log beside the snapshot means it may still be changing.
    Path wal = Path.of(source + "-wal");
    Files.writeString(wal, "pending");
    assertNull(SnapshotLabelIndex.find(source));
    assertNull(SnapshotLabelIndex.forCandidate(source, index));
    Files.delete(wal);

    // An empty candidate is not a SQLite file.
    Path empty = Files.createFile(dir.resolve("empty.fts5"));
    assertNull(SnapshotLabelIndex.forCandidate(source, empty));
  }

  @Test
  void aManifestIsTwoLowerCaseDigestsOnTheirOwnLines(@TempDir Path dir) throws Exception {
    Path sums = dir.resolve("index.sha256");

    Files.writeString(sums, SnapshotLabelIndex.formatManifest(HEX_A, HEX_B), StandardCharsets.US_ASCII);
    SnapshotLabelIndex.ManifestDigests digests = SnapshotLabelIndex.parseManifest(sums);
    assertNotNull(digests);
    assertEquals(HEX_A, digests.sourceSha256());
    assertEquals(HEX_B, digests.indexSha256());

    assertNull(SnapshotLabelIndex.parseManifest(dir.resolve("absent.sha256")));

    Files.writeString(sums, HEX_A + "\n", StandardCharsets.US_ASCII);
    assertNull(SnapshotLabelIndex.parseManifest(sums), "one digest is too short");

    Files.writeString(sums, HEX_A + "\n" + HEX_B + " ", StandardCharsets.US_ASCII);
    assertNull(SnapshotLabelIndex.parseManifest(sums), "the second line must end in a newline");

    Files.writeString(sums, HEX_A + " " + HEX_B + "\n", StandardCharsets.US_ASCII);
    assertNull(SnapshotLabelIndex.parseManifest(sums), "the digests must be on separate lines");

    Files.writeString(sums, HEX_A.toUpperCase() + "\n" + HEX_B + "\n", StandardCharsets.US_ASCII);
    assertNull(SnapshotLabelIndex.parseManifest(sums), "upper-case hex is not the canonical form");

    Files.writeString(sums, HEX_A + "\n" + "g".repeat(64) + "\n", StandardCharsets.US_ASCII);
    assertNull(SnapshotLabelIndex.parseManifest(sums), "every character must be a hex digit");

    assertFalse(SnapshotLabelIndex.isLowerHex64(null));
    assertFalse(SnapshotLabelIndex.isLowerHex64(HEX_A.substring(1)));
    assertTrue(SnapshotLabelIndex.isLowerHex64(HEX_B));
  }

  @Test
  void aCompanionWithoutItsManifestIsNeverUsed(@TempDir Path dir) throws Exception {
    Path source = writeSnapshot(dir.resolve("onto.sqlite"));
    Path index = SnapshotLabelIndex.build(source);
    Files.delete(SnapshotLabelIndex.manifestFor(index));

    SnapshotLabelIndex companion = SnapshotLabelIndex.forCandidate(source, index);
    assertNotNull(companion);
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + source)) {
      assertFalse(companion.available(db, true));
      // Once refused, the companion stays refused even if the manifest returns.
      Files.writeString(SnapshotLabelIndex.manifestFor(index),
          SnapshotLabelIndex.formatManifest(SnapshotLabelIndex.hash(source), SnapshotLabelIndex.hash(index)));
      assertFalse(companion.available(db, true));
    }
    assertNotNull(SnapshotLabelIndex.forCandidate(source, index));
  }

  @Test
  void aManifestOfTheWrongLengthIsRefused(@TempDir Path dir) throws Exception {
    Path source = writeSnapshot(dir.resolve("onto.sqlite"));
    Path index = SnapshotLabelIndex.build(source);
    Path sums = SnapshotLabelIndex.manifestFor(index);
    Files.writeString(sums, Files.readString(sums) + "\n");

    SnapshotLabelIndex companion = SnapshotLabelIndex.forCandidate(source, index);
    assertNotNull(companion);
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + source)) {
      assertFalse(companion.available(db, true));
    }
  }

  @Test
  void aVerifiedCompanionIsDroppedWhenItsFileIsTouched(@TempDir Path dir) throws Exception {
    Path source = writeSnapshot(dir.resolve("onto.sqlite"));
    Path index = SnapshotLabelIndex.build(source);
    SnapshotLabelIndex companion = SnapshotLabelIndex.forCandidate(source, index);
    assertNotNull(companion);

    // The digests still match, but the file is not the one this store verified at open.
    Files.setLastModifiedTime(index, FileTime.fromMillis(Files.getLastModifiedTime(index).toMillis() - 60_000));
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + source)) {
      assertFalse(companion.available(db, true));
    }

    SnapshotLabelIndex reopened = SnapshotLabelIndex.forCandidate(source, index);
    assertNotNull(reopened);
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + source)) {
      assertTrue(reopened.available(db, true));
    }

    // The same holds for the snapshot itself.
    SnapshotLabelIndex beforeSourceTouched = SnapshotLabelIndex.forCandidate(source, index);
    assertNotNull(beforeSourceTouched);
    Files.setLastModifiedTime(source, FileTime.fromMillis(Files.getLastModifiedTime(source).toMillis() - 60_000));
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + source)) {
      assertFalse(beforeSourceTouched.available(db, true));
    }
  }

  @Test
  void aSnapshotThatGainsAWriteAheadLogStopsUsingItsCompanion(@TempDir Path dir) throws Exception {
    Path source = writeSnapshot(dir.resolve("onto.sqlite"));
    Path index = SnapshotLabelIndex.build(source);
    SnapshotLabelIndex companion = SnapshotLabelIndex.forCandidate(source, index);
    assertNotNull(companion);

    Path wal = Path.of(source + "-wal");
    Files.writeString(wal, "pending");
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + source)) {
      assertFalse(companion.available(db, true));
    } finally {
      Files.deleteIfExists(wal);
    }
  }

  @Test
  void historyPlansOnlyLargeSupersededReleasesItCanIndex(@TempDir Path dir) throws Exception {
    Path snapshots = dir.resolve("snapshots/HIST");
    writeSnapshot(snapshots.resolve("labelled.sqlite"));
    Path unlabelled = writeSnapshot(snapshots.resolve("unlabelled.sqlite"));
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + unlabelled);
         Statement s = c.createStatement()) {
      s.executeUpdate("DROP TABLE label");
    }
    Path partial = writeSnapshot(snapshots.resolve("partial.sqlite"));
    Files.createDirectories(SnapshotLabelIndex.fileFor(partial).getParent());
    Files.writeString(SnapshotLabelIndex.manifestFor(SnapshotLabelIndex.fileFor(partial)), "left behind");
    writeSnapshot(snapshots.resolve("latest.sqlite"));

    Path catalog = dir.resolve("catalog.sqlite");
    int big = SnapshotLabelIndex.MIN_CLASSES;
    try (CatalogStore c = CatalogStore.openFile(catalog.toString())) {
      c.initSchema();
      c.upsertOntology(new CatalogStore.OntologyInfo("HIST", "History", null, "OWL"));
      c.addSnapshot(release("small", "2020-01-01", big - 1, "snapshots/HIST/labelled.sqlite"));
      c.addSnapshot(release("uncounted", "2020-02-01", null, "snapshots/HIST/labelled.sqlite"));
      c.addSnapshot(release("missing", "2020-04-01", big, "snapshots/HIST/missing.sqlite"));
      c.addSnapshot(release("unlabelled", "2020-05-01", big, "snapshots/HIST/unlabelled.sqlite"));
      c.addSnapshot(release("partial", "2020-06-01", big, "snapshots/HIST/partial.sqlite"));
      c.addSnapshot(release("labelled", "2020-07-01", big + 1, "snapshots/HIST/labelled.sqlite"));
      c.addSnapshot(release("latest", "2020-08-01", big, "snapshots/HIST/latest.sqlite"));
      c.setTag("HIST", CatalogStore.TAG_LATEST, "latest");
    }

    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    SnapshotLabelIndex.history(catalog.toString(), List.of("HIST", "HIST"), false,
        new PrintStream(bytes, true, StandardCharsets.UTF_8));

    assertEquals(List.of(
        "missing snapshot HIST@missing",
        "no label table HIST@unlabelled",
        "check existing files HIST@partial",
        "planned HIST@labelled " + (big + 1) + " classes"),
        bytes.toString(StandardCharsets.UTF_8).lines().toList());
    assertFalse(Files.exists(SnapshotLabelIndex.fileFor(partial)));
  }

  private static CatalogStore.SnapshotInfo release(String id, String releasedAt, @Nullable Integer classCount,
                                                  String path) {
    return new CatalogStore.SnapshotInfo(id, "HIST", id, releasedAt, releasedAt + "T00:00:00Z", "OWL",
        "subsumption", classCount, 1, path, "raw-" + id, "public");
  }

  @Test
  void theEntryPointRoutesHelpToTheMaintenanceUsage() throws Exception {
    for (String[] args : List.of(new String[] {"help"}, new String[] {"--help"}, new String[] {"-h"},
        new String[] {"inspect", "--help"}, new String[] {"repair", "-h"})) {
      String output = captureOut(() -> SnapshotLabelIndex.main(args));
      assertTrue(output.startsWith("CEDAR Snapshot Label-Index Maintenance CLI"), String.join(" ", args));
    }
    assertTrue(captureOut(() -> SnapshotLabelIndexCli.main(new String[] {"help"}))
        .contains("Exit codes:"));
  }

  private interface Action {
    void run() throws Exception;
  }

  private static String captureOut(Action action) throws Exception {
    PrintStream original = System.out;
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (PrintStream capture = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setOut(capture);
      action.run();
    } finally {
      System.setOut(original);
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }
}
