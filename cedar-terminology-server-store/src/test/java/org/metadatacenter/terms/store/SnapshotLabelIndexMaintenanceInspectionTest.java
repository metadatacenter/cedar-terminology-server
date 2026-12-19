package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.ExpectedIdentity;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.IndexStatus;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.ReleaseInspection;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenanceFixtures.Release;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.metadatacenter.terms.store.SnapshotLabelIndexMaintenanceFixtures.*;

/**
 * Read-only inspection of catalog files, stored snapshot paths, snapshot and companion files, and
 * embedded indexes that are malformed, unreadable or unusual, by {@link SnapshotLabelIndexMaintenance}.
 */
class SnapshotLabelIndexMaintenanceInspectionTest {

  private static final String STANDARD_FTS =
      "CREATE VIRTUAL TABLE label_trigram USING fts5(body, tokenize='trigram', content='', detail=none, columnsize=0)";

  @Test
  void rejectsCatalogFilesThatAreNotUsableCatalogs(@TempDir Path dir) throws Exception {
    Path missing = dir.resolve("missing.sqlite");
    IOException absent = assertThrows(IOException.class,
        () -> SnapshotLabelIndexMaintenance.inspectRelease(missing, "A", "v", ExpectedIdentity.NONE));
    assertTrue(String.valueOf(absent.getMessage()).contains("does not exist"));

    Path folder = Files.createDirectory(dir.resolve("folder.sqlite"));
    IOException notFile = assertThrows(IOException.class,
        () -> SnapshotLabelIndexMaintenance.repairRelease(folder, "A", "v", ExpectedIdentity.NONE, false, false));
    assertTrue(String.valueOf(notFile.getMessage()).contains("not a regular file"));

    Path garbage = Files.writeString(dir.resolve("garbage.sqlite"), "this is not a SQLite database at all");
    assertThrows(SQLException.class,
        () -> SnapshotLabelIndexMaintenance.inspectRelease(garbage, "A", "v", ExpectedIdentity.NONE));

    Path noTables = dir.resolve("plain.sqlite");
    sql(noTables, "CREATE TABLE unrelated (id INTEGER)");
    IOException notCatalog = assertThrows(IOException.class,
        () -> SnapshotLabelIndexMaintenance.inspectInventory(noTables, List.of(), 5, false));
    assertTrue(String.valueOf(notCatalog.getMessage()).contains("not a valid CEDAR terminology catalog"));

    Path journalled = newCatalog(Files.createDirectory(dir.resolve("journalled")));
    Files.writeString(Path.of(journalled + "-journal"), "hot");
    IOException journal = assertThrows(IOException.class,
        () -> SnapshotLabelIndexMaintenance.inspectRelease(journalled, "A", "v", ExpectedIdentity.NONE));
    assertTrue(String.valueOf(journal.getMessage()).contains("rollback journal"));

    Path locked = newCatalog(Files.createDirectory(dir.resolve("locked")));
    chmod(locked, "---------");
    try {
      assumeFalse(Files.isReadable(locked), "running with privileges that ignore file permissions");
      IOException unreadable = assertThrows(IOException.class,
          () -> SnapshotLabelIndexMaintenance.inspectRelease(locked, "A", "v", ExpectedIdentity.NONE));
      assertTrue(String.valueOf(unreadable.getMessage()).contains("not readable"));
    } finally {
      chmod(locked, "rw-r--r--");
    }
  }

  @Test
  void refusesStoredPathsThatAreBlankRootOrContainNul(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "PATHS", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    addRow(catalog, "PATHS", "blank", "  ");
    addRow(catalog, "PATHS", "root", ".");
    addRow(catalog, "PATHS", "nul", "snapshots/PATHS/v1\0.sqlite");

    ReleaseInspection blank = SnapshotLabelIndexMaintenance.inspectRelease(
        catalog, "PATHS", "blank", ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.UNSAFE_PATH, blank.status());
    assertEquals("Catalog snapshot file_path is null or blank.", blank.detail());

    ReleaseInspection root = SnapshotLabelIndexMaintenance.inspectRelease(
        catalog, "PATHS", "root", ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.UNSAFE_PATH, root.status());
    assertEquals("Snapshot path resolves to the catalog root directory itself.", root.detail());

    // The catalog cannot read a row whose path holds a NUL byte; inspection reports it, not throws.
    var nulReport = SnapshotLabelIndexMaintenance.inspectRelease(catalog, "PATHS", "nul", ExpectedIdentity.NONE);
    ReleaseInspection nul = nulReport.releases().get(0);
    assertEquals(IndexStatus.UNSAFE_PATH, nul.status());
    assertFalse(nul.repairable());
    assertEquals("Catalog snapshot file_path is not a valid filesystem path: Nul character not allowed.",
        nul.detail());
    assertEquals(List.of("unsafe_path"), nul.fallbackReasons());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, nulReport.exitCode());
    var refused = SnapshotLabelIndexMaintenance.repairRelease(catalog, "PATHS", "nul",
        new ExpectedIdentity("a".repeat(64), null, null, null), true, true);
    assertEquals("refused", refused.outcome());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, refused.exitCode());

    // The well-formed sibling is unaffected by its malformed neighbours.
    assertEquals(IndexStatus.MISSING_PAIR, inspect(catalog, rel).status());

    // An inventory reports the unreadable row alongside the rest instead of aborting.
    Map<String, IndexStatus> expected = Map.of("blank", IndexStatus.UNSAFE_PATH, "root", IndexStatus.UNSAFE_PATH,
        "nul", IndexStatus.UNSAFE_PATH, rel.versionId(), IndexStatus.MISSING_PAIR);
    for (boolean includeIneligible : List.of(true, false)) {
      Map<String, IndexStatus> statuses = new TreeMap<>();
      SnapshotLabelIndexMaintenance.inspectInventory(catalog, List.of("PATHS"), 10, includeIneligible)
          .releases().forEach(r -> statuses.put(r.versionId(), r.status()));
      assertEquals(expected, statuses, "includeIneligible=" + includeIneligible);
    }

    // When the unreadable row is the latest, a sibling's eligibility cannot be read and is reported so.
    sql(catalog, "INSERT INTO version_tag (acronym, tag, version_id) VALUES ('PATHS', 'latest', 'nul')");
    ReleaseInspection sibling = inspect(catalog, rel);
    assertEquals(IndexStatus.UNSAFE_PATH, sibling.status());
    assertTrue(String.valueOf(sibling.detail()).startsWith("Another catalog release of PATHS has a file_path"),
        sibling.detail());
  }

  @Test
  void resolvesAbsolutePathsUnderTheRealCatalogDirectoryWhenOpenedThroughALink(@TempDir Path dir)
      throws Exception {
    Path real = Files.createDirectory(dir.resolve("real"));
    Path link = Files.createSymbolicLink(dir.resolve("link"), real);
    newCatalog(real);
    Release rel = rich(real, "VIA", "v1.sqlite", false, "1");
    register(real.resolve("catalog.sqlite"), rel, 120_000, "raw", false);
    setFilePath(real.resolve("catalog.sqlite"), rel, rel.file().toRealPath().toString());

    ReleaseInspection viaLink = inspect(link.resolve("catalog.sqlite"), rel);
    assertEquals(IndexStatus.MISSING_PAIR, viaLink.status());
    assertEquals("snapshots/VIA/v1.sqlite", viaLink.snapshotPath());
    assertEquals("snapshots/VIA/.label-index/v1.sqlite.fts5", viaLink.companionPath());
  }

  @Test
  void refusesACaseVariantPathThatResolvesToTheCatalogItself(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    assumeTrue(Files.exists(dir.resolve("CATALOG.sqlite")), "file system is case-sensitive");
    Release rel = rich(dir, "CASE", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    addRow(catalog, "CASE", "upper", "CATALOG.sqlite");

    ReleaseInspection upper = SnapshotLabelIndexMaintenance.inspectRelease(
        catalog, "CASE", "upper", ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.UNSAFE_PATH, upper.status());
    assertEquals("Resolved snapshot real path escapes catalog root.", upper.detail());
  }

  @Test
  void refusesSymbolicLinksAtTheCompanionOrManifestPath(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "LINK", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    Path decoy = Files.writeString(dir.resolve("decoy"), "decoy");
    Files.createDirectories(rel.indexDir());

    Files.createSymbolicLink(rel.companion(), decoy);
    ReleaseInspection companionLink = inspect(catalog, rel);
    assertEquals(IndexStatus.UNSAFE_PATH, companionLink.status());
    assertEquals("Companion directory or companion file is a symbolic link.", companionLink.detail());
    Files.delete(rel.companion());

    Files.createSymbolicLink(rel.manifest(), decoy);
    assertEquals(IndexStatus.UNSAFE_PATH, inspect(catalog, rel).status());
    assertEquals("decoy", Files.readString(decoy));
  }

  @Test
  void reportsCatalogRowsWhoseFileIsAnotherReleasesCompanionOrManifest(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release first = rich(dir, "COLA", "v1.sqlite", false, "1");
    Release second = rich(dir, "COLB", "v1.sqlite", false, "2");
    registerHistorical(catalog, first);
    registerHistorical(catalog, second);
    addRow(catalog, "COLA", "onto-companion", "snapshots/COLA/.label-index/v1.sqlite.fts5");
    addRow(catalog, "COLB", "onto-manifest", "snapshots/COLB/.label-index/v1.sqlite.fts5.sha256");

    ReleaseInspection companionClash = inspect(catalog, first);
    assertEquals(IndexStatus.UNCERTAIN_CATALOG_BINDING, companionClash.status());
    assertEquals("resolve_companion_path_collision", companionClash.recommendedAction());
    assertTrue(String.valueOf(companionClash.detail()).contains("COLA@onto-companion"), companionClash.detail());

    ReleaseInspection manifestClash = inspect(catalog, second);
    assertEquals(IndexStatus.UNCERTAIN_CATALOG_BINDING, manifestClash.status());
    assertEquals("resolve_companion_path_collision", manifestClash.recommendedAction());
  }

  @Test
  void acceptsSnapshotIdentitiesWithoutARawNamespace(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release noNamespace = rich(dir, "IDN", "a.sqlite", false, "1");
    Release blankNamespace = rich(dir, "IDN", "b.sqlite", false, "2");
    registerHistorical(catalog, noNamespace);
    registerHistorical(catalog, blankNamespace);
    try (CatalogStore c = CatalogStore.openFile(catalog.toString())) {
      c.recordSnapshotIdentity("IDN", noNamespace.versionId(),
          new CatalogStore.SnapshotIdentity("No namespace", "http://example.org/idn", null));
      c.recordSnapshotIdentity("IDN", blankNamespace.versionId(),
          new CatalogStore.SnapshotIdentity("Blank namespace", "http://example.org/idn", "  "));
    }
    for (Release rel : List.of(noNamespace, blankNamespace)) {
      ReleaseInspection r = inspect(catalog, rel);
      assertEquals(IndexStatus.MISSING_PAIR, r.status());
      assertEquals("http://example.org/idn", r.ontologyIri());
    }
  }

  @Test
  void matchesExpectedIdentityGivenOnlyOneCatalogGuard(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "HASH", "v1.sqlite", false, "1");
    register(catalog, rel, 120_000, "raw-file", false);

    ReleaseInspection matched = inspect(catalog, rel, new ExpectedIdentity(null, null, null, "RAW-FILE"));
    assertEquals(true, matched.expectedIdentityMatched());
    assertEquals(IndexStatus.MISSING_PAIR, matched.status());

    ReleaseInspection mismatched = inspect(catalog, rel, new ExpectedIdentity(null, null, null, "other"));
    assertEquals(IndexStatus.IDENTITY_MISMATCH, mismatched.status());
    assertEquals("Expected raw file hash did not match catalog file_hash.", mismatched.detail());

    String iri = OntologyIri.canonical(OBO + "HASH_");
    assertEquals(true, inspect(catalog, rel, new ExpectedIdentity(null, iri, null, null)).expectedIdentityMatched());
    assertEquals(true,
        inspect(catalog, rel, new ExpectedIdentity(null, null, "bioportal", null)).expectedIdentityMatched());
  }

  @Test
  void treatsAMissingClassCountAsOutsideEligibility(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "NOCOUNT", "v1.sqlite", false, "1");
    register(catalog, rel, null, "raw", false);

    ReleaseInspection r = inspect(catalog, rel);
    assertEquals(IndexStatus.MISSING_PAIR, r.status());
    assertEquals("none_outside_eligibility", r.recommendedAction());
    assertNotNull(r.eligibility());
    assertFalse(r.eligibility().eligible());
    assertEquals(List.of("missing_class_count"), r.eligibility().reasons());
    assertNull(r.eligibility().catalogClassCount());
  }

  @Test
  void treatsASharedMemorySidecarAsBusy(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "SHM", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    Files.writeString(Path.of(rel.file() + "-shm"), "shm");

    ReleaseInspection r = inspect(catalog, rel);
    assertEquals(IndexStatus.IN_PROGRESS_OR_BUSY, r.status());
    assertEquals("Snapshot file has active SQLite -wal, -journal, or -shm sidecar files.", r.detail());
  }

  @Test
  void acceptsAnAllNamesHashMarkerOnASnapshotWithAStandardLabelTable(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release plain = rich(dir, "ALLN", "v1.sqlite", false, "1");
    Release rel;
    try (SnapshotStore db = SnapshotStore.openFile(plain.file().toString())) {
      db.setMeta(SnapshotStore.HASH_ALL_NAMES, "true");
      rel = new Release(plain.acronym(), db.normalizedContentHash(true), plain.file(), plain.relativePath());
    }
    registerHistorical(catalog, rel);

    ReleaseInspection r = inspect(catalog, rel);
    assertEquals(IndexStatus.MISSING_PAIR, r.status());
    assertEquals("multi_name", r.labelProfile());
    assertEquals(true, r.normalizedHashMatches());
  }

  @Test
  void reportsACompanionBesideASnapshotWithoutALabelTableAsUnsupported(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "NOLAB", "v1.sqlite", true, "1");
    SnapshotLabelIndex.build(rel.file());
    sql(rel.file(), "DROP TABLE label");
    Release noLabels;
    try (SnapshotStore db = SnapshotStore.openForReadWithCompanion(rel.file().toString(), null)) {
      noLabels = new Release(rel.acronym(), db.normalizedContentHash(true), rel.file(), rel.relativePath());
    }
    registerHistorical(catalog, noLabels);

    ReleaseInspection r = inspect(catalog, noLabels);
    assertEquals(IndexStatus.UNSUPPORTED_LABEL_PROFILE, r.status());
    assertEquals("no_label_table", r.labelProfile());
    assertNull(r.companionContentValid());
    assertTrue(r.fallbackReasons().contains("no_label_table_skips_label_index"));
  }

  @Test
  void reportsTheManifestDefectWhenTheCompanionIsAlsoInvalid(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "BOTH", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    Files.createDirectories(rel.indexDir());
    Files.writeString(rel.companion(), "not a sqlite database");
    Files.writeString(rel.manifest(), "short");

    ReleaseInspection r = inspect(catalog, rel);
    assertEquals(IndexStatus.INVALID_MANIFEST, r.status());
    assertEquals(false, r.companionContentValid());
    assertTrue(String.valueOf(r.detail()).startsWith("Companion manifest is malformed"), r.detail());
  }

  @Test
  void acceptsAHealthyCompanionForAPreferredOnlySnapshot(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "PREF", "v1.sqlite", true, "1");
    registerHistorical(catalog, rel);
    SnapshotLabelIndex.build(rel.file());

    ReleaseInspection r = inspect(catalog, rel);
    assertEquals(IndexStatus.HEALTHY_COMPANION, r.status());
    assertEquals(true, r.companionPreferredOnly());
    assertTrue(r.fallbackReasons().contains("preferred_only_skips_label_subquery_even_on_short_queries"));
  }

  @Test
  void rejectsCompanionsWhosePostingsTableOmitsAStandardOption(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "OPTS", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    for (String variant : List.of(
        "CREATE VIRTUAL TABLE label_trigram USING fts5(body, content='', detail=none, columnsize=0)",
        "CREATE VIRTUAL TABLE label_trigram USING fts5(body, tokenize='trigram', detail=none, columnsize=0)",
        "CREATE VIRTUAL TABLE label_trigram USING fts5(body, tokenize='trigram', content='', columnsize=0)",
        "CREATE VIRTUAL TABLE label_trigram USING fts5(body, tokenize='trigram', content='', detail=none)")) {
      replaceCompanion(rel, variant);
      ReleaseInspection r = inspect(catalog, rel);
      assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, r.status(), variant);
      assertTrue(String.valueOf(r.detail()).startsWith("Companion is missing standard label_trigram FTS5 table"), r.detail());
    }
  }

  @Test
  void rejectsCompanionsWithMalformedLabelIndexInfoRows(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "INFO", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    String table = "CREATE TABLE label_index_info (id INTEGER, preferred_only INTEGER)";
    for (String rows : List.of("INSERT INTO label_index_info VALUES (1, 0), (1, 0)",
        "INSERT INTO label_index_info VALUES (1, 2)")) {
      replaceCompanion(rel, STANDARD_FTS, table, rows);
      ReleaseInspection r = inspect(catalog, rel);
      assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, r.status(), rows);
      assertEquals("Companion label_index_info table has invalid schema or row.", r.detail());
    }
  }

  @Test
  void verifiesEmbeddedIndexesAndWarnsAboutShadowedCompanions(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release preferred = rich(dir, "EMB", "preferred.sqlite", true, "1");
    try (SnapshotStore db = SnapshotStore.openFile(preferred.file().toString())) {
      db.buildLabelIndex();
    }
    Files.createDirectories(preferred.indexDir());
    Files.writeString(preferred.manifest(), "left over");
    Release legacy = rich(dir, "EMB", "legacy.sqlite", false, "2");
    try (SnapshotStore db = SnapshotStore.openFile(legacy.file().toString())) {
      db.buildLabelIndex();
    }
    sql(legacy.file(), "DROP TABLE label_index_info");
    Files.createDirectories(legacy.indexDir());
    Files.writeString(legacy.companion(), "left over");
    registerHistorical(catalog, preferred);
    registerHistorical(catalog, legacy);

    ReleaseInspection shadowed = inspect(catalog, preferred);
    assertEquals(IndexStatus.EMBEDDED_VERIFIED, shadowed.status());
    assertEquals("ready", shadowed.embeddedIndexState());
    assertTrue(shadowed.warnings().contains("redundant_companion_shadowed_by_embedded_index"));
    assertTrue(shadowed.fallbackReasons().contains("preferred_only_skips_label_subquery_even_on_short_queries"));

    ReleaseInspection older = inspect(catalog, legacy);
    assertEquals(IndexStatus.EMBEDDED_VERIFIED, older.status());
    assertEquals(false, older.companionContentValid());
    assertEquals(List.of("redundant_companion_shadowed_by_embedded_index"), older.warnings());
  }

  @Test
  void rejectsEmbeddedIndexesThatOverclaimOrCannotBeQueried(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release overclaim = rich(dir, "EMBX", "overclaim.sqlite", false, "1");
    try (SnapshotStore db = SnapshotStore.openFile(overclaim.file().toString())) {
      db.buildLabelIndex();
    }
    sql(overclaim.file(), "UPDATE label_index_info SET preferred_only = 1");
    Release disguised = rich(dir, "EMBX", "disguised.sqlite", false, "2");
    sql(disguised.file(),
        "CREATE TABLE label_trigram (body TEXT /* using fts5( tokenize='trigram' content='' detail=none columnsize=0 */)",
        "INSERT OR REPLACE INTO meta(key, value) VALUES ('label_trigram_ready', '1')");
    registerHistorical(catalog, overclaim);
    registerHistorical(catalog, disguised);

    ReleaseInspection over = inspect(catalog, overclaim);
    assertEquals(IndexStatus.INCOMPATIBLE_EMBEDDED_INDEX, over.status());
    assertTrue(String.valueOf(over.detail()).contains("claims preferred_only=1"), over.detail());

    ReleaseInspection broken = inspect(catalog, disguised);
    assertEquals(IndexStatus.INCOMPATIBLE_EMBEDDED_INDEX, broken.status());
    assertTrue(String.valueOf(broken.detail()).contains("Embedded label index probe failed"), broken.detail());
  }

  @Test
  void acceptsACompanionForASnapshotWithoutConcepts(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release empty = snapshot(dir, "EMPTY", "v1.sqlite", db -> { });
    registerHistorical(catalog, empty);
    SnapshotLabelIndex.build(empty.file());

    ReleaseInspection r = inspect(catalog, empty);
    assertEquals(IndexStatus.HEALTHY_COMPANION, r.status());
    assertEquals(0L, r.snapshotConceptCount());
    assertEquals(true, r.companionContentValid());
  }

  @Test
  void rejectsACompanionThatFailsTheSqliteIntegrityCheck(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "INTEG", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    replaceCompanion(rel, STANDARD_FTS,
        "CREATE TABLE a (x)", "CREATE INDEX ia ON a (x)", "CREATE TABLE b (x)", "CREATE INDEX ib ON b (x)",
        "INSERT INTO a VALUES (1), (2), (3)", "INSERT INTO b VALUES (7), (8)",
        "PRAGMA writable_schema = ON",
        "UPDATE sqlite_master SET rootpage = (SELECT rootpage FROM sqlite_master WHERE name = 'ib') WHERE name = 'ia'");

    ReleaseInspection r = inspect(catalog, rel);
    assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, r.status());
    assertEquals("Companion failed SQLite PRAGMA integrity_check.", r.detail());
  }

  @Test
  void treatsALockHeldElsewhereInThisProcessAsActiveMaintenance(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "HELD", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    Path lock = SnapshotLabelIndexMaintenance.lockFileFor(rel.companion());
    Files.createDirectories(rel.indexDir());
    try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
         FileLock held = channel.lock()) {
      assertTrue(held.isValid());
      ReleaseInspection r = inspect(catalog, rel);
      assertEquals(IndexStatus.IN_PROGRESS_OR_BUSY, r.status());
      assertEquals("Concurrent maintenance lock is actively held by another process.", r.detail());

      var inventory = SnapshotLabelIndexMaintenance.inspectInventory(catalog, List.of("HELD"), 5, false);
      assertEquals(List.of("active_maintenance_lock"),
          inventory.orphanArtifacts().stream().map(SnapshotLabelIndexMaintenance.OrphanArtifact::kind).toList());
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_BUSY, inventory.exitCode());

      var refused = SnapshotLabelIndexMaintenance.repairRelease(
          catalog, rel.acronym(), rel.versionId(), rel.expected(), true, false);
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_BUSY, refused.exitCode());
    }
    assertEquals(IndexStatus.MISSING_PAIR, inspect(catalog, rel).status());
  }

  @Test
  void reportsUnreadableSnapshotCompanionManifestAndIndexDirectory(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "PERM", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);
    SnapshotLabelIndex.build(rel.file());

    chmod(rel.file(), "---------");
    try {
      assumeFalse(Files.isReadable(rel.file()), "running with privileges that ignore file permissions");
      ReleaseInspection source = inspect(catalog, rel);
      assertEquals(IndexStatus.INACCESSIBLE_SNAPSHOT, source.status());
      assertEquals("Snapshot file is not readable.", source.detail());
    } finally {
      chmod(rel.file(), "rw-r--r--");
    }

    chmod(rel.companion(), "---------");
    try {
      ReleaseInspection companion = inspect(catalog, rel);
      assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, companion.status());
      assertTrue(String.valueOf(companion.detail()).startsWith("Companion index file is unreadable"), companion.detail());
    } finally {
      chmod(rel.companion(), "rw-r--r--");
    }

    chmod(rel.manifest(), "---------");
    try {
      ReleaseInspection manifest = inspect(catalog, rel);
      assertEquals(IndexStatus.INVALID_MANIFEST, manifest.status());
      assertTrue(String.valueOf(manifest.detail()).startsWith("Companion manifest is unreadable"), manifest.detail());
    } finally {
      chmod(rel.manifest(), "rw-r--r--");
    }

    Path lock = SnapshotLabelIndexMaintenance.lockFileFor(rel.companion());
    Files.writeString(lock, "stale");
    chmod(lock, "---------");
    try {
      ReleaseInspection staleLock = inspect(catalog, rel);
      assertEquals(IndexStatus.HEALTHY_COMPANION, staleLock.status());
      assertEquals(List.of("snapshots/PERM/.label-index/.v1.sqlite.fts5.repair.lock"), staleLock.strayArtifacts());
    } finally {
      chmod(lock, "rw-r--r--");
      Files.delete(lock);
    }

    chmod(rel.indexDir(), "---------");
    try {
      ReleaseInspection hidden = inspect(catalog, rel);
      assertEquals(IndexStatus.MISSING_PAIR, hidden.status());
      assertTrue(hidden.strayArtifacts().isEmpty());
      var inventory = SnapshotLabelIndexMaintenance.inspectInventory(catalog, List.of("PERM"), 5, false);
      assertTrue(inventory.orphanArtifacts().isEmpty());
    } finally {
      chmod(rel.indexDir(), "rwxr-xr-x");
    }
    assertEquals(IndexStatus.HEALTHY_COMPANION, inspect(catalog, rel).status());
  }
}
