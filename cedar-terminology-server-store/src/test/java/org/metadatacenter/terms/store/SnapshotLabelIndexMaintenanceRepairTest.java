package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.ExpectedIdentity;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.IndexStatus;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.RepairHooks;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.RepairResult;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenanceFixtures.Release;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.terms.store.SnapshotLabelIndexMaintenanceFixtures.*;

/**
 * Repair refusals, identity rechecks at each repair boundary, and rollback after a failed
 * publication in {@link SnapshotLabelIndexMaintenance#repairRelease}.
 */
class SnapshotLabelIndexMaintenanceRepairTest {

  private interface Action {
    void run() throws IOException, SQLException;
  }

  private static RepairHooks afterLock(Action action) {
    return new RepairHooks() {
      @Override
      public void afterLockAcquired(Path stagingDir) throws IOException {
        perform(action);
      }
    };
  }

  private static RepairHooks beforePromotion(Action action) {
    return new RepairHooks() {
      @Override
      public void beforePromotion(Path stagingFile, Path stagingManifest) throws IOException {
        perform(action);
      }
    };
  }

  private static RepairHooks afterPublication(Action action) {
    return new RepairHooks() {
      @Override
      public void afterPublicationBeforeVerify(Path targetIndex, Path targetManifest) throws IOException {
        perform(action);
      }
    };
  }

  private static void perform(Action action) throws IOException {
    try {
      action.run();
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  private static RepairResult repair(Path catalog, Release rel, RepairHooks hooks) throws Exception {
    return SnapshotLabelIndexMaintenance.repairRelease(
        catalog, rel.acronym(), rel.versionId(), rel.expected(), true, false, hooks);
  }

  private static void assertRefused(RepairResult result, String detail) {
    assertEquals("refused", result.outcome(), result.detail());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, result.exitCode());
    assertFalse(result.repaired());
    assertEquals(detail, result.detail());
  }

  /** A historical release with a stale but otherwise valid prior companion pair. */
  private static Release stalePair(Path dir, Path catalog, String acronym) throws Exception {
    Release rel = rich(dir, acronym, "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    SnapshotLabelIndex.build(rel.file());
    try (SnapshotStore db = SnapshotStore.openFile(rel.file().toString())) {
      db.setMeta("enrichment", "1");
    }
    return rel;
  }

  @Test
  void refusesWhenTheCompanionDirectoryIsARegularFile(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "DIRF", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    Files.writeString(rel.indexDir(), "not a directory");

    var inspected = inspect(catalog, rel);
    assertEquals(IndexStatus.UNSAFE_PATH, inspected.status());
    assertFalse(inspected.repairable());
    assertEquals("Companion directory path exists but is not a directory.", inspected.detail());
    var inventory = SnapshotLabelIndexMaintenance.inspectInventory(catalog, List.of("DIRF"), 10, true);
    assertEquals(List.of(IndexStatus.UNSAFE_PATH),
        inventory.releases().stream().map(r -> r.status()).toList());
    assertTrue(inventory.orphanArtifacts().isEmpty());

    for (boolean apply : List.of(false, true)) {
      RepairResult refused = SnapshotLabelIndexMaintenance.repairRelease(
          catalog, rel.acronym(), rel.versionId(), rel.expected(), apply, false, RepairHooks.NOOP);
      assertRefused(refused, "Refusing repair because fresh inspection reported unsafe_path: "
          + "Companion directory path exists but is not a directory.");
    }
    assertEquals("not a directory", Files.readString(rel.indexDir()));
    assertFalse(Files.exists(SnapshotLabelIndexMaintenance.lockFileFor(rel.companion())));
  }

  @Test
  void refusesWhenTheLockPathIsNotARegularFile(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "LOCKD", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    Path lock = SnapshotLabelIndexMaintenance.lockFileFor(rel.companion());
    Files.createDirectories(lock);

    assertEquals(IndexStatus.MISSING_PAIR, inspect(catalog, rel).status());
    RepairResult result = repair(catalog, rel, RepairHooks.NOOP);
    assertRefused(result, "Lock path is not a regular file; refusing to proceed.");
    assertTrue(Files.isDirectory(lock));
    assertFalse(Files.exists(rel.companion()));
  }

  @Test
  void refusesEveryStatusThatIsNotSafelyRepairable(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "REF", "v1.sqlite", false, "1");
    register(catalog, rel, 120_000, "raw-ref", false);
    addRow(catalog, "REF", "unsafe", "../elsewhere.sqlite");
    addRow(catalog, "REF", "gone", "snapshots/REF/gone.sqlite");

    for (String version : List.of("absent", "unsafe", "gone")) {
      RepairResult result = SnapshotLabelIndexMaintenance.repairRelease(
          catalog, "REF", version, ExpectedIdentity.NONE, false, true);
      assertEquals("refused", result.outcome(), version);
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, result.exitCode(), version);
      assertTrue(result.dryRun());
      assertTrue(String.valueOf(result.detail()).startsWith("Refusing repair because fresh inspection reported"), result.detail());
    }

    RepairResult wrongFile = SnapshotLabelIndexMaintenance.repairRelease(
        catalog, "REF", rel.versionId(), new ExpectedIdentity(null, null, null, "other"), false, false);
    assertEquals("refused", wrongFile.outcome());
    assertEquals(IndexStatus.IDENTITY_MISMATCH, wrongFile.beforeInspection().status());

    Files.writeString(Path.of(rel.file() + "-wal"), "wal");
    RepairResult busy = SnapshotLabelIndexMaintenance.repairRelease(
        catalog, "REF", rel.versionId(), ExpectedIdentity.NONE, false, false);
    assertEquals("refused", busy.outcome());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_BUSY, busy.exitCode());
    assertTrue(String.valueOf(busy.detail()).startsWith("Refusing repair because input is busy"), busy.detail());
  }

  @Test
  void acceptsAnUppercaseExpectedSourceDigest(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "UPPER", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);

    RepairResult result = SnapshotLabelIndexMaintenance.repairRelease(catalog, rel.acronym(), rel.versionId(),
        new ExpectedIdentity(rel.sha().toUpperCase(Locale.ROOT), null, null, null), true, false);
    assertEquals("repaired", result.outcome(), result.detail());
    assertEquals(IndexStatus.HEALTHY_COMPANION, inspect(catalog, rel).status());

    RepairResult dryRun = SnapshotLabelIndexMaintenance.repairRelease(
        catalog, rel.acronym(), rel.versionId(), ExpectedIdentity.NONE, false, false);
    assertEquals("already_healthy", dryRun.outcome());
    assertTrue(dryRun.dryRun());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, dryRun.exitCode());
  }

  @Test
  void stopsWithAnErrorWhenTheCompanionPathIsADirectory(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "CDIR", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    Files.createDirectories(rel.companion());

    assertEquals(IndexStatus.ORPHAN_INDEX, inspect(catalog, rel).status());
    IOException failure = assertThrows(IOException.class, () -> repair(catalog, rel, RepairHooks.NOOP));
    assertTrue(String.valueOf(failure.getMessage()).startsWith("Unexpected file type"), failure.getMessage());
    assertTrue(Files.isDirectory(rel.companion()));
  }

  @Test
  void rechecksPathsSidecarsAndCatalogBindingUnderTheLock(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "RECHK", "v1.sqlite", false, "1");
    Release other = rich(dir, "RECHK", "other.sqlite", false, "2");
    registerHistorical(catalog, rel);
    Path decoy = Files.writeString(dir.resolve("decoy"), "decoy");

    assertRefused(repair(catalog, rel, afterLock(() -> Files.createSymbolicLink(rel.companion(), decoy))),
        "Target or snapshot path became a symbolic link.");
    Files.delete(rel.companion());

    assertRefused(repair(catalog, rel, afterLock(() -> Files.createSymbolicLink(rel.manifest(), decoy))),
        "Target or snapshot path became a symbolic link.");
    Files.delete(rel.manifest());

    Path moved = dir.resolve("moved.sqlite");
    RepairResult linked = repair(catalog, rel, afterLock(() -> {
      Files.move(rel.file(), moved);
      Files.createSymbolicLink(rel.file(), moved);
    }));
    Files.delete(rel.file());
    Files.move(moved, rel.file());
    assertRefused(linked, "Target or snapshot path became a symbolic link.");

    Path companionJournal = Path.of(rel.companion() + "-journal");
    assertRefused(repair(catalog, rel, afterLock(() -> Files.writeString(companionJournal, "hot"))),
        "SQLite -wal, -journal, or -shm sidecar appeared before build.");
    Files.delete(companionJournal);

    assertRefused(repair(catalog, rel, afterLock(() -> setFilePath(catalog, rel, "../outside.sqlite"))),
        "Catalog resolution changed after fresh inspection.");
    setFilePath(catalog, rel, rel.relativePath());
    assertRefused(repair(catalog, rel, afterLock(() -> setFilePath(catalog, rel, other.relativePath()))),
        "Catalog resolution changed after fresh inspection.");
    setFilePath(catalog, rel, rel.relativePath());

    assertEquals(IndexStatus.MISSING_PAIR, inspect(catalog, rel).status());
    assertFalse(Files.exists(rel.companion()));
  }

  @Test
  void detectsChangedSnapshotBytesBehindAnUnchangedStamp(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "STAMP", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    byte[] original = Files.readAllBytes(rel.file());
    FileTime modified = Files.getLastModifiedTime(rel.file());

    RepairResult result = repair(catalog, rel, afterLock(() -> {
      try (FileChannel ch = FileChannel.open(rel.file(), StandardOpenOption.WRITE)) {
        byte last = original[original.length - 1];
        ch.write(ByteBuffer.wrap(new byte[] {(byte) (last ^ 0x5a)}), original.length - 1);
      }
      Files.setLastModifiedTime(rel.file(), modified);
    }));
    assertRefused(result, "Snapshot byte digest changed before build.");
    assertFalse(Files.exists(rel.companion()));
  }

  @Test
  void refusesForgedStagedManifestsBeforePromotion(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "FORGE", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    String sourceSha = rel.sha();
    String zeros = "0".repeat(64);

    for (boolean forgeSource : List.of(true, false)) {
      RepairResult result = SnapshotLabelIndexMaintenance.repairRelease(
          catalog, rel.acronym(), rel.versionId(), rel.expected(), true, false, new RepairHooks() {
            @Override
            public void beforePromotion(Path stagingFile, Path stagingManifest) throws IOException {
              String candidateSha = SnapshotLabelIndex.hash(stagingFile);
              Files.writeString(stagingManifest, forgeSource
                  ? SnapshotLabelIndex.formatManifest(zeros, candidateSha)
                  : SnapshotLabelIndex.formatManifest(sourceSha, zeros));
            }
          });
      assertEquals("refused_changed_before_promotion", result.outcome());
      assertEquals("Staged manifest digests no longer match candidate or snapshot.", result.detail());
      assertNotNull(result.parity());
      assertTrue(result.parity().passed());
      assertFalse(Files.exists(rel.companion()));
    }
  }

  @Test
  void refusesPromotionWhenTheCatalogOrPriorCompanionChanges(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = stalePair(dir, catalog, "PROMO");
    byte[] priorIndex = Files.readAllBytes(rel.companion());

    RepairResult catalogTouched = repair(catalog, rel, beforePromotion(() ->
        Files.setLastModifiedTime(catalog, FileTime.fromMillis(Files.getLastModifiedTime(catalog).toMillis() - 60_000))));
    assertEquals("refused_changed_before_promotion", catalogTouched.outcome());
    assertEquals("Catalog or companion changed during repair.", catalogTouched.detail());

    RepairResult companionTouched = repair(catalog, rel, beforePromotion(() ->
        Files.setLastModifiedTime(rel.companion(), FileTime.fromMillis(0))));
    assertEquals("refused_changed_before_promotion", companionTouched.outcome());
    assertEquals("Catalog or companion changed during repair.", companionTouched.detail());
    assertArrayEquals(priorIndex, Files.readAllBytes(rel.companion()));
  }

  @Test
  void rollsBackWhenTheCatalogChangesAfterPublication(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = stalePair(dir, catalog, "POSTCAT");
    byte[] priorIndex = Files.readAllBytes(rel.companion());
    byte[] priorManifest = Files.readAllBytes(rel.manifest());

    RepairResult result = repair(catalog, rel, afterPublication(() ->
        Files.setLastModifiedTime(catalog, FileTime.fromMillis(Files.getLastModifiedTime(catalog).toMillis() - 60_000))));
    assertEquals("publication_failed", result.outcome());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_REPAIR_FAILED, result.exitCode());
    assertTrue(result.recovered());
    assertEquals("restored_prior_pair", result.recoveryStatus());
    assertTrue(String.valueOf(result.detail()).contains("Post-publication catalog or inspection changed: healthy_companion"),
        result.detail());
    assertNotNull(result.afterInspection());
    assertEquals(IndexStatus.STALE_SOURCE_DIGEST, result.afterInspection().status());
    assertArrayEquals(priorIndex, Files.readAllBytes(rel.companion()));
    assertArrayEquals(priorManifest, Files.readAllBytes(rel.manifest()));
  }

  @Test
  void rollsBackWhenTheFinalInspectionIsNotHealthy(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = stalePair(dir, catalog, "POSTBUSY");
    byte[] priorIndex = Files.readAllBytes(rel.companion());
    Path shm = Path.of(rel.companion() + "-shm");

    RepairResult result = repair(catalog, rel, afterPublication(() -> Files.writeString(shm, "shm")));
    assertEquals("publication_failed", result.outcome());
    assertTrue(String.valueOf(result.detail()).contains("in_progress_or_busy"), result.detail());
    assertTrue(result.recovered());
    assertArrayEquals(priorIndex, Files.readAllBytes(rel.companion()));
    Files.delete(shm);
  }

  @Test
  void retainsTheStagingDirectoryWhenAutomaticRecoveryFails(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = stalePair(dir, catalog, "NORECOVER");

    RepairResult result = repair(catalog, rel, new RepairHooks() {
      @Override
      public void beforeManifestMove(Path targetIndex, Path targetManifest) throws IOException {
        Files.delete(stagingRunDirectory(rel.indexDir()).resolve("prior").resolve("prior.fts5"));
        throw new IOException("Injected fault after the backup disappeared");
      }
    });
    assertEquals("publication_failed", result.outcome());
    assertFalse(result.recovered());
    assertEquals("recovery_failed_prior_retained", result.recoveryStatus());
    assertFalse(result.cleanedRunArtifacts());
    assertTrue(result.warnings().stream().anyMatch(w -> w.startsWith("automatic_recovery_failed")),
        result.warnings().toString());
    Path staging = stagingRunDirectory(rel.indexDir());
    assertEquals("snapshots/NORECOVER/.label-index/" + staging.getFileName() + "/prior",
        result.retainedRecoveryPath());
    assertTrue(Files.isRegularFile(staging.resolve("prior").resolve("prior.fts5.sha256")));
  }

  @Test
  void restoresThePriorPairEvenWhenTheDirectoryCannotBeSynced(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = stalePair(dir, catalog, "NOSYNC");
    byte[] priorIndex = Files.readAllBytes(rel.companion());
    byte[] priorManifest = Files.readAllBytes(rel.manifest());

    RepairResult result;
    try {
      result = repair(catalog, rel, new RepairHooks() {
        @Override
        public void beforeManifestMove(Path targetIndex, Path targetManifest) throws IOException {
          chmod(rel.indexDir(), "-wx------");
          throw new IOException("Injected fault with an unlistable companion directory");
        }
      });
    } finally {
      chmod(rel.indexDir(), "rwxr-xr-x");
    }
    assertEquals("publication_failed", result.outcome());
    assertTrue(result.recovered());
    assertEquals("restored_prior_pair", result.recoveryStatus());
    assertArrayEquals(priorIndex, Files.readAllBytes(rel.companion()));
    assertArrayEquals(priorManifest, Files.readAllBytes(rel.manifest()));
  }

  @Test
  void reportsACleanupThatLeavesTheRunDirectoryBehind(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release keep = rich(dir, "KEEP", "v1.sqlite", false, "1");
    Release locked = rich(dir, "WALK", "v1.sqlite", false, "2");
    Release hidden = rich(dir, "HIDE", "v1.sqlite", false, "3");
    registerHistorical(catalog, keep);
    registerHistorical(catalog, locked);
    registerHistorical(catalog, hidden);
    Path[] staging = new Path[3];

    try {
      RepairResult partial = repair(catalog, keep, new RepairHooks() {
        @Override
        public void afterLockAcquired(Path stagingDir) throws IOException {
          staging[0] = stagingDir;
          Path sealed = Files.createDirectory(stagingDir.resolve("sealed"));
          Files.writeString(sealed.resolve("note"), "cannot be removed");
          chmod(sealed, "r-x------");
        }
      });
      assertEquals("repaired", partial.outcome(), partial.detail());
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, partial.exitCode());
      assertFalse(partial.cleanedRunArtifacts());
      assertTrue(Files.exists(staging[0].resolve("sealed").resolve("note")));
      assertEquals(List.of("run_artifacts_not_removed: " + relativeTo(dir, staging[0])), partial.warnings());

      RepairResult unwalkable = repair(catalog, locked, new RepairHooks() {
        @Override
        public void afterPublicationBeforeVerify(Path targetIndex, Path targetManifest) throws IOException {
          staging[1] = stagingRunDirectory(locked.indexDir());
          chmod(staging[1], "---------");
        }
      });
      assertEquals("repaired", unwalkable.outcome(), unwalkable.detail());
      assertFalse(unwalkable.cleanedRunArtifacts());
      assertTrue(Files.isDirectory(staging[1]));
      assertEquals(List.of("run_artifacts_not_removed: " + relativeTo(dir, staging[1])), unwalkable.warnings());

      // A subdirectory the walk cannot enter fails the walk part way; that too is reported, not thrown.
      RepairResult unlistable = repair(catalog, hidden, new RepairHooks() {
        @Override
        public void afterLockAcquired(Path stagingDir) throws IOException {
          staging[2] = stagingDir;
          chmod(Files.createDirectory(stagingDir.resolve("closed")), "---------");
        }
      });
      assertEquals("repaired", unlistable.outcome(), unlistable.detail());
      assertFalse(unlistable.cleanedRunArtifacts());
      assertTrue(Files.isDirectory(staging[2].resolve("closed")));
      assertEquals(List.of("run_artifacts_not_removed: " + relativeTo(dir, staging[2])), unlistable.warnings());
    } finally {
      for (Path p : List.of(staging[0] == null ? dir : staging[0].resolve("sealed"), staging[1] == null ? dir : staging[1],
          staging[2] == null ? dir : staging[2].resolve("closed"))) {
        chmod(p, "rwx------");
      }
    }
    for (Release rel : List.of(keep, locked, hidden)) {
      var after = inspect(catalog, rel);
      assertEquals(IndexStatus.HEALTHY_COMPANION, after.status());
      assertEquals(1, after.strayArtifacts().size(), after.strayArtifacts().toString());
      assertTrue(after.strayArtifacts().get(0).contains("/.label-index/.repair-run-"));
    }
  }

  private static String relativeTo(Path root, Path path) throws IOException {
    return root.toRealPath().relativize(path.toRealPath()).toString().replace('\\', '/');
  }

  @Test
  void restoresAManifestOnlyPriorAndThenRepairsTheOrphan(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = stalePair(dir, catalog, "ORPHAN");
    Files.delete(rel.companion());
    byte[] priorManifest = Files.readAllBytes(rel.manifest());
    assertEquals(IndexStatus.ORPHAN_MANIFEST, inspect(catalog, rel).status());

    RepairResult failed = repair(catalog, rel, new RepairHooks() {
      @Override
      public void beforeManifestMove(Path targetIndex, Path targetManifest) throws IOException {
        throw new IOException("Injected fault between the two moves");
      }
    });
    assertEquals("restored_prior_pair", failed.recoveryStatus());
    assertFalse(Files.exists(rel.companion()));
    assertArrayEquals(priorManifest, Files.readAllBytes(rel.manifest()));

    RepairResult repaired = repair(catalog, rel, RepairHooks.NOOP);
    assertEquals("repaired", repaired.outcome(), repaired.detail());
    assertEquals(IndexStatus.HEALTHY_COMPANION, inspect(catalog, rel).status());
  }

  @Test
  void reportsParityFailureWhenTheStagedCandidateCannotBeOpenedOrVerified(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "PARSET", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);

    RepairResult unopened = repair(catalog, rel, new RepairHooks() {
      @Override
      public void afterStagingBuilt(Path stagingFile, Path stagingManifest) throws IOException {
        Files.writeString(Path.of(stagingFile + "-journal"), "hot");
      }
    });
    assertEquals("parity_mismatch", unopened.outcome());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_REPAIR_FAILED, unopened.exitCode());
    assertNotNull(unopened.parity());
    assertEquals("Could not initialize staged companion reader.", unopened.parity().failureReason());

    RepairResult rejected = repair(catalog, rel, new RepairHooks() {
      @Override
      public void afterStagingBuilt(Path stagingFile, Path stagingManifest) throws IOException {
        Files.writeString(stagingManifest, SnapshotLabelIndex.formatManifest(rel.sha(), "0".repeat(64)));
      }
    });
    assertEquals("parity_mismatch", rejected.outcome());
    assertNotNull(rejected.parity());
    assertEquals("Staged candidate companion was rejected by SnapshotLabelIndex.", rejected.parity().failureReason());
    assertFalse(Files.exists(rel.companion()));
  }
}
