package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.ExpectedIdentity;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.IndexStatus;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.InspectionReport;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.OrphanArtifact;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.ReleaseInspection;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenanceFixtures.Release;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.terms.store.SnapshotLabelIndexMaintenanceFixtures.*;

/**
 * Bounded inventory inspection by {@link SnapshotLabelIndexMaintenance#inspectInventory}: which
 * releases it selects, how it isolates a release that cannot be inspected, and which label-index
 * artifacts it reports.
 */
class SnapshotLabelIndexMaintenanceInventoryTest {

  @Test
  void selectsOnlyEligibleHistoricalReleasesAndBoundsMissingAcronyms(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release historical = rich(dir, "HIST", "v1.sqlite", false, "1");
    Release latest = rich(dir, "HIST", "v2.sqlite", false, "2");
    Release untagged = rich(dir, "NOTAG", "v1.sqlite", false, "3");
    Release valueSet = rich(dir, "VSET", "v1.sqlite", false, "4");
    register(catalog, historical, 120_000, "raw-h1", false);
    register(catalog, latest, 120_000, "raw-h2", true);
    register(catalog, untagged, 120_000, "raw-n", false);
    register(catalog, valueSet, 120_000, "raw-v", false);
    try (CatalogStore c = CatalogStore.openFile(catalog.toString())) {
      c.setOntologyKind("VSET", CatalogStore.KIND_VALUE_SET_COLLECTION);
    }

    InspectionReport selected = SnapshotLabelIndexMaintenance.inspectInventory(
        catalog, List.of("VSET", "NOTAG", "HIST", "NOTAG"), 10, false);
    assertEquals(List.of(historical.versionId(), untagged.versionId()),
        selected.releases().stream().map(ReleaseInspection::versionId).toList());
    assertTrue(selected.releases().stream().allMatch(r -> r.status() == IndexStatus.MISSING_PAIR));
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_REPAIRABLE, selected.exitCode());

    InspectionReport bounded = SnapshotLabelIndexMaintenance.inspectInventory(
        catalog, List.of("NOPE1", "NOPE2", "HIST"), 1, false);
    assertEquals(1, bounded.releases().size());
    assertEquals("NOPE1", bounded.releases().get(0).acronym());
    assertEquals(IndexStatus.NOT_FOUND_IN_CATALOG, bounded.releases().get(0).status());
    assertEquals(3, bounded.summary().totalEligibleBeforeLimit());
    assertTrue(bounded.summary().truncated());
    assertTrue(bounded.orphanArtifacts().isEmpty());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, bounded.exitCode());
  }

  @Test
  void recordsAnInspectionErrorForOneReleaseWithoutAbortingTheInventory(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "BROKEN", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    sql(catalog, "CREATE TABLE snapshot_identity (acronym TEXT, version_id TEXT)");

    InspectionReport report = SnapshotLabelIndexMaintenance.inspectInventory(catalog, List.of("BROKEN"), 5, false);
    assertEquals(1, report.releases().size());
    ReleaseInspection r = report.releases().get(0);
    assertEquals(IndexStatus.INSPECTION_ERROR, r.status());
    assertEquals("inspect_error_and_retry", r.recommendedAction());
    assertTrue(String.valueOf(r.detail()).startsWith("SQLiteException: "), r.detail());
    assertEquals(1, report.summary().actionableFailures());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, report.exitCode());

    assertThrows(SQLException.class, () -> SnapshotLabelIndexMaintenance.inspectRelease(
        catalog, rel.acronym(), rel.versionId(), ExpectedIdentity.NONE));
  }

  @Test
  void artifactScanSkipsUnsafeRowsSharedCompanionsAndIdleEmptyLocks(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "SCAN", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    addRow(catalog, "SCAN", "unsafe", "../outside.sqlite");
    addRow(catalog, "SCAN", "shared", rel.relativePath());
    SnapshotLabelIndex.build(rel.file());
    Path lock = SnapshotLabelIndexMaintenance.lockFileFor(rel.companion());
    Files.createFile(lock);

    InspectionReport idle = SnapshotLabelIndexMaintenance.inspectInventory(catalog, List.of("SCAN"), 10, true);
    assertTrue(idle.orphanArtifacts().isEmpty(), idle.orphanArtifacts().toString());

    Files.writeString(lock, "left by a crashed run");
    InspectionReport stale = SnapshotLabelIndexMaintenance.inspectInventory(catalog, List.of("SCAN"), 10, true);
    assertEquals(List.of(new OrphanArtifact("snapshots/SCAN/.label-index/.v1.sqlite.fts5.repair.lock",
            "temp_or_lock_artifact", 21, null, null, List.of("leftover_maintenance_artifact"))),
        stale.orphanArtifacts());
  }

  @Test
  void artifactScanToleratesAMalformedVersionTagTable(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "TAGS", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    SnapshotLabelIndex.build(rel.file());
    sql(catalog, "DROP TABLE version_tag", "CREATE TABLE version_tag (unrelated TEXT)");

    InspectionReport report = SnapshotLabelIndexMaintenance.inspectInventory(catalog, List.of("ABSENT"), 10, false);
    assertEquals(1, report.releases().size());
    assertEquals(IndexStatus.NOT_FOUND_IN_CATALOG, report.releases().get(0).status());
    assertTrue(report.orphanArtifacts().isEmpty());
  }
}
