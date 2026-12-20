package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which snapshot files other catalogs beside the store still reference: the files discovery reads
 * and the ones it skips, relocated backups, an in-memory active catalog, and the scans it refuses.
 */
public class SnapshotReferencesTest {

  @Test
  public void otherCatalogsAndRelocatedBackupsProtectTheSnapshotsTheyReference(@TempDir Path temp) throws Exception {
    Path dir = temp.toRealPath();
    Path v1 = touch(dir.resolve("snapshots/A/v1.sqlite"));
    Path v2 = touch(dir.resolve("snapshots/A/v2.sqlite"));
    Path relocatedV2 = touch(dir.resolve("backups/snapshots/A/v2.sqlite"));
    Path elsewhere = touch(dir.resolve("elsewhere/v3.sqlite"));
    Path unreferenced = touch(dir.resolve("snapshots/A/v4.sqlite"));
    historicalCatalog(dir.resolve("catalog-2026.bak"), "snapshots/A/v1.sqlite", elsewhere.toString());
    historicalCatalog(dir.resolve("backups/catalog-old.sqlite"), "snapshots/A/v2.sqlite");
    otherDatabase(dir.resolve("telemetry.db"));
    // Files discovery must skip: were any of them read, the scan would fail on its contents.
    Files.writeString(dir.resolve("notes.bak"), "not a database");
    Files.writeString(dir.resolve("catalog-readme.txt"), "not a database");
    Files.writeString(dir.resolve("catalog.sqlite-wal"), "not a database");

    try (CatalogStore catalog = CatalogStore.openInMemory(); SnapshotReferences refs = new SnapshotReferences()) {
      catalog.initSchema();
      refs.collect(catalog, dir.resolve("snapshots"), List.of(), false);

      assertEquals(2, refs.otherCatalogs());
      assertTrue(refs.shared(v1));
      assertTrue(refs.shared(elsewhere));
      // A backup's relative path is resolved beside the backup and beside the original store.
      assertTrue(refs.shared(relocatedV2));
      assertTrue(refs.shared(v2));
      assertFalse(refs.shared(unreferenced));
      assertFalse(refs.active(v1), "an empty in-memory catalog references nothing");
      refs.checkCatalogsUnchanged();
    }
  }

  @Test
  public void aDatabaseNamedAsACatalogWithoutSnapshotsStopsTheScan(@TempDir Path temp) throws Exception {
    Path dir = temp.toRealPath();
    otherDatabase(dir.resolve("catalog-scratch.db"));

    try (CatalogStore catalog = CatalogStore.openInMemory(); SnapshotReferences refs = new SnapshotReferences()) {
      catalog.initSchema();
      SQLException e = assertThrows(SQLException.class,
          () -> refs.collect(catalog, dir.resolve("snapshots"), List.of(), false));
      assertTrue(String.valueOf(e.getMessage()).startsWith("Cannot check snapshot references in "), e.getMessage());
    }
  }

  @Test
  public void aScanOfTheFilesystemRootIsRefused(@TempDir Path temp) throws Exception {
    Path root = temp.toAbsolutePath().getRoot();
    try (CatalogStore catalog = CatalogStore.openInMemory(); SnapshotReferences refs = new SnapshotReferences()) {
      catalog.initSchema();
      assertThrows(IOException.class, () -> refs.collect(catalog, root, List.of(), false));
      assertEquals(0, refs.otherCatalogs());
    }
  }

  @Test
  public void aRoutineRefreshDirectoryIsIgnoredWithoutDisablingCatalogProtection(@TempDir Path temp) throws Exception {
    Path dir = temp.toRealPath();
    Path v1 = touch(dir.resolve("snapshots/A/v1.sqlite"));
    historicalCatalog(dir.resolve("catalog-backup.bak"), "snapshots/A/v1.sqlite");
    // Routine refresh staging directory beside catalog.sqlite (created by RefreshManager).
    Path refreshDir = Files.createDirectories(dir.resolve("catalog.sqlite.refresh/candidates/abcd"));
    otherDatabase(dir.resolve("catalog.sqlite.refresh/state.sqlite"));
    historicalCatalog(refreshDir.resolve("catalog.sqlite"), "snapshots/A/v2.sqlite");

    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
         SnapshotReferences refs = new SnapshotReferences()) {
      catalog.initSchema();
      refs.collect(catalog, dir.resolve("snapshots"), List.of(), false);
      assertEquals(1, refs.otherCatalogs(), "backup catalog is still discovered and protected");
      assertTrue(refs.shared(v1));
      refs.checkCatalogsUnchanged();
    }

    // Passing a directory explicitly via --protect-catalog still fails closed.
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
         SnapshotReferences refs = new SnapshotReferences()) {
      assertThrows(IOException.class, () -> refs.collect(catalog, dir.resolve("snapshots"),
          List.of(dir.resolve("catalog.sqlite.refresh")), false));
    }

    // An unexpected non-.refresh directory bearing a catalog filename still fails closed.
    Files.createDirectories(dir.resolve("catalog-bogus.sqlite"));
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
         SnapshotReferences refs = new SnapshotReferences()) {
      assertThrows(IOException.class, () -> refs.collect(catalog, dir.resolve("snapshots"), List.of(), false));
    }
  }

  private static Path touch(Path file) throws IOException {
    Files.createDirectories(file.getParent());
    return Files.createFile(file);
  }

  private static void historicalCatalog(Path file, String... references) throws Exception {
    Files.createDirectories(file.getParent());
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
      sql.execute("CREATE TABLE snapshot(file_path TEXT)");
      try (var insert = db.prepareStatement("INSERT INTO snapshot VALUES(?)")) {
        for (String reference : references) {
          insert.setString(1, reference);
          insert.executeUpdate();
        }
      }
    }
  }

  private static void otherDatabase(Path file) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
      sql.execute("CREATE TABLE event(id INTEGER)");
    }
  }
}
