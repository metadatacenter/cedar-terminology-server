package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotReferences;
import org.metadatacenter.terms.store.SnapshotStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IngestJobVerifyTest {

  @TempDir
  Path dir;

  private static CatalogStore.SnapshotInfo snap(String vid, String path) {
    return new CatalogStore.SnapshotInfo(vid, "DOID", "1", "2025-01-01", "2025-01-01T00:00:00Z",
        "OWL", "subsumption", 1, 0, path, "rawhash-" + vid, "open");
  }

  private static Path emptySnapshotFile(Path p) throws Exception {
    Files.createDirectories(p.getParent());
    try (SnapshotStore s = SnapshotStore.openFile(p.toString())) {
      s.initSchema();
    }
    return p;
  }

  private static void addConcept(Path snapshotFile) throws Exception {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + snapshotFile);
         Statement st = c.createStatement()) {
      st.executeUpdate("INSERT INTO concept (iri, pref_label) VALUES ('http://ex.org/1', 'One')");
    }
  }

  private Path register(CatalogStore catalog, String system, String acronym, boolean latest) throws Exception {
    String relative = "snapshots/" + system + "/" + acronym + "/release.sqlite";
    Path file = emptySnapshotFile(dir.resolve(relative));
    addConcept(file);
    String id;
    try (SnapshotStore store = SnapshotStore.openForRead(file.toString())) {
      id = store.normalizedContentHash(true);
    }
    catalog.upsertOntology(new CatalogStore.OntologyInfo(system, acronym, acronym, null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(id, acronym, null, null, "2026-01-01T00:00:00Z",
        "OWL", "subsumption", 1, 0, relative, "raw", "public", system));
    if (latest) catalog.setTag(system, acronym, CatalogStore.TAG_LATEST, id);
    return file;
  }

  @Test
  void verifyCommandDoesNotCreateOrMigrateAStore() throws Exception {
    Path file = dir.resolve("catalog.sqlite");
    Path snapshots = dir.resolve("snapshots");
    String[] args = {file.toString(), snapshots.toString(), "--verify", "--deep"};
    assertThrows(IOException.class, () -> IngestJob.main(args));
    assertFalse(Files.exists(file));
    assertFalse(Files.exists(snapshots));
    try (CatalogStore cat = CatalogStore.openFile(file.toString())) {
      cat.initSchema();
      register(cat, "bioportal", "GAZ", false);
      register(cat, "bioportal-current", "GAZ", true);
    }
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file);
         Statement st = db.createStatement()) {
      st.executeUpdate("DROP INDEX idx_snapshot_source");
    }
    byte[] before = Files.readAllBytes(file);
    IngestJob.main(args);
    assertThrows(IllegalArgumentException.class, () -> IngestJob.main(
        new String[]{file.toString(), snapshots.toString(), "--verify", "--backfill-source-systems", "--apply"}));
    org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(file));
  }

  @Test
  void retainedHistoryIsVerifiedWithoutRestoringAnOrdinaryLatest() throws Exception {
    Path catalog = dir.resolve("catalog.sqlite");
    Path snapshots = dir.resolve("snapshots");
    IngestJob job = new IngestJob(null);
    Path history;
    try (CatalogStore cat = CatalogStore.openFile(catalog.toString())) {
      cat.initSchema();
      history = register(cat, "bioportal", "GAZ", false);
      register(cat, "bioportal-current", "GAZ", true);
      register(cat, "bioportal", "HHEARVS", false);
      register(cat, "bioportal-current", "HHEARVS", true);
    }
    try (CatalogStore cat = CatalogStore.openForRead(catalog.toString())) {
      for (boolean deep : new boolean[]{false, true}) {
        IngestJob.VerifySummary result = job.verifyStore(cat, snapshots, deep);
        assertTrue(result.clean(), result::toString);
        assertEquals(4, result.ok());
        assertTrue(cat.resolveLatest("GAZ").isEmpty());
        assertTrue(cat.resolveLatest("HHEARVS").isEmpty());
      }
      Files.delete(history);
      assertEquals(1, job.verifyStore(cat, snapshots, false).missingFile());
    }
  }

  @Test
  void exceptionRequiresMatchingApprovedProviderAndRealHistory() throws Exception {
    try (CatalogStore cat = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      cat.initSchema();
      register(cat, "bioportal", "DOID", false);
      register(cat, "bioportal-current", "DOID", true);
      register(cat, "other", "GAZ", false);
      register(cat, "bioportal-current", "GAZ", true);
      cat.upsertOntology(new CatalogStore.OntologyInfo("GAZ", "No retained releases", null, "OWL"));
      register(cat, "bioportal", "HHEARVS", false);
      register(cat, "other", "HHEARVS", true);
      assertEquals(4, new IngestJob(null).verifyStore(cat, dir.resolve("snapshots"), true).unresolvableLatest());
    }
  }

  @Test
  void danglingOrdinaryTagIsNeverRetainedHistory() throws Exception {
    Path catalog = dir.resolve("catalog.sqlite");
    try (CatalogStore cat = CatalogStore.openFile(catalog.toString())) {
      cat.initSchema();
      register(cat, "bioportal", "GAZ", true);
      register(cat, "bioportal-current", "GAZ", true);
    }
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + catalog);
         Statement st = db.createStatement()) {
      st.execute("PRAGMA foreign_keys=OFF");
      assertEquals(1, st.executeUpdate("UPDATE version_tag SET version_id='missing' WHERE source_system='bioportal'"));
    }
    try (CatalogStore cat = CatalogStore.openForRead(catalog.toString())) {
      assertEquals(1, new IngestJob(null).verifyStore(cat, dir.resolve("snapshots"), false).unresolvableLatest());
    }
  }

  @Test
  void earlierUsableDistributionCannotStandInForAPropertyOnlyLatest() throws Exception {
    Path snapshots = dir.resolve("snapshots");
    try (CatalogStore cat = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      cat.initSchema();
      register(cat, "bioportal", "GAZ", false);
      register(cat, "bioportal-current", "GAZ", false);
      Path properties = emptySnapshotFile(snapshots.resolve("bioportal-current/GAZ/properties.sqlite"));
      String id;
      try (SnapshotStore store = SnapshotStore.openFile(properties.toString())) {
        store.properties().write(java.util.List.of(new org.metadatacenter.terms.store.SnapshotProperties.Property(
            "http://ex.org/p", "object", "has part", false, java.util.List.of(), java.util.List.of())));
        id = store.normalizedContentHash(true);
      }
      cat.addSnapshot(new CatalogStore.SnapshotInfo(id, "GAZ", null, null, "2026-01-02T00:00:00Z",
          "OWL", "flat", 0, 0, properties.toString(), "props", "public", "bioportal-current"));
      cat.setTag("bioportal-current", "GAZ", CatalogStore.TAG_LATEST, id);
      IngestJob.VerifySummary result = new IngestJob(null).verifyStore(cat, snapshots, true);
      assertEquals(3, result.ok());
      assertEquals(1, result.propertyOnly());
      assertEquals(1, result.unresolvableLatest());
    }
  }

  @Test
  void invalidReplacementCannotJustifyMissingLatest() throws Exception {
    Path snapshots = dir.resolve("snapshots");
    IngestJob job = new IngestJob(null);
    try (CatalogStore cat = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      cat.initSchema();
      register(cat, "bioportal", "GAZ", false);
      Path replacement = register(cat, "bioportal-current", "GAZ", false);
      assertEquals(2, job.verifyStore(cat, snapshots, false).unresolvableLatest());
      String id = cat.listSnapshots("bioportal-current", "GAZ").get(0).versionId();
      cat.setTag("bioportal-current", "GAZ", CatalogStore.TAG_LATEST, id);
      try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + replacement);
           Statement st = db.createStatement()) {
        st.executeUpdate("UPDATE concept SET pref_label='changed'");
      }
      IngestJob.VerifySummary corrupt = job.verifyStore(cat, snapshots, true);
      assertEquals(1, corrupt.hashMismatch());
      assertEquals(1, corrupt.unresolvableLatest());
      Files.delete(replacement);
      IngestJob.VerifySummary missing = job.verifyStore(cat, snapshots, false);
      assertEquals(1, missing.missingFile());
      assertEquals(2, missing.unresolvableLatest());
    }
  }

  @Test
  void verify_passesAValidStoreAndFlagsMissingEmptyAndOrphan() throws Exception {
    Path catFile = dir.resolve("catalog.sqlite");
    Path snapshots = dir.resolve("snapshots");
    Path good = snapshots.resolve("DOID/v1.sqlite");
    addConcept(emptySnapshotFile(good)); // schema + one concept -> a valid snapshot

    IngestJob job = new IngestJob(null); // verify needs no source
    try (CatalogStore cat = CatalogStore.openFile(catFile.toString())) {
      cat.initSchema();
      cat.upsertOntology(new CatalogStore.OntologyInfo("DOID", "Human Disease Ontology",
          "http://purl.obolibrary.org/obo/doid.owl", "OWL"));
      cat.addSnapshot(snap("v1", "snapshots/DOID/v1.sqlite"));
      cat.setTag("DOID", CatalogStore.TAG_LATEST, "v1");

      // A present, non-empty, referenced snapshot with a resolvable latest is clean.
      IngestJob.VerifySummary clean = job.verifyStore(cat, snapshots, false);
      assertTrue(clean.clean(), "valid store should be clean");
      assertEquals(1, clean.ok());

      // An extra .sqlite on disk that no catalog row references is an orphan.
      Files.copy(good, snapshots.resolve("DOID/orphan.sqlite"));
      assertEquals(1, job.verifyStore(cat, snapshots, false).orphanFiles());

      // A registered snapshot whose file has the schema but no concepts is empty.
      emptySnapshotFile(snapshots.resolve("DOID/v2.sqlite"));
      cat.addSnapshot(snap("v2", "snapshots/DOID/v2.sqlite"));
      assertEquals(1, job.verifyStore(cat, snapshots, false).emptyConcepts());

      // A registered snapshot whose file is gone is missing (and makes latest unresolvable).
      Files.delete(good);
      IngestJob.VerifySummary broken = job.verifyStore(cat, snapshots, false);
      assertEquals(1, broken.missingFile());
      assertEquals(1, broken.unresolvableLatest());
      assertFalse(broken.clean());
    }
  }

  /**
   * The integrity check applies the definition ingest applies: a release with properties and no concept is not
   * empty. A deep check recomputes its identity like any other's, and checks every notation map against its digest.
   */
  @Test
  void verify_checksPropertyOnlyReleasesAndNotationMapsLikeAnyOther() throws Exception {
    Path catFile = dir.resolve("catalog.sqlite");
    Path snapshots = dir.resolve("snapshots");
    Path propertyOnly = emptySnapshotFile(snapshots.resolve("PROPS/p.sqlite"));
    String identity;
    try (SnapshotStore s = SnapshotStore.openFile(propertyOnly.toString())) {
      s.properties().write(java.util.List.of(new org.metadatacenter.terms.store.SnapshotProperties.Property(
          "http://ex.org/p", "object", "has part", false, java.util.List.of(), java.util.List.of())));
      identity = s.normalizedContentHash(true);
    }
    Path coded = emptySnapshotFile(snapshots.resolve("CODED/c.sqlite"));
    addConcept(coded);
    String codedIdentity;
    try (SnapshotStore s = SnapshotStore.openFile(coded.toString())) {
      s.replaceNotations(java.util.List.of(new SnapshotStore.NotationRow("http://ex.org/1", "skos:notation", "A")),
          "test", null, "2026-01-01T00:00:00Z");
      s.replaceNotations(java.util.List.of(new SnapshotStore.NotationRow("http://ex.org/1", "skos:notation", "B")),
          "test", null, "2026-01-02T00:00:00Z");
      codedIdentity = s.normalizedContentHash(true);
    }
    IngestJob job = new IngestJob(null);
    try (CatalogStore cat = CatalogStore.openFile(catFile.toString())) {
      cat.initSchema();
      cat.upsertOntology(new CatalogStore.OntologyInfo("PROPS", "Properties", null, "OWL"));
      cat.addSnapshot(new CatalogStore.SnapshotInfo(identity, "PROPS", "1", "2025-01-01", "2025-01-01T00:00:00Z",
          "OWL", "flat", 0, 0, "snapshots/PROPS/p.sqlite", "raw-p", "open"));
      cat.setTag("PROPS", CatalogStore.TAG_LATEST, identity);
      cat.upsertOntology(new CatalogStore.OntologyInfo("CODED", "Coded", null, "OWL"));
      cat.addSnapshot(new CatalogStore.SnapshotInfo(codedIdentity, "CODED", "1", "2025-01-01",
          "2025-01-01T00:00:00Z", "OWL", "flat", 1, 0, "snapshots/CODED/c.sqlite", "raw-c", "open"));
      cat.setTag("CODED", CatalogStore.TAG_LATEST, codedIdentity);

      IngestJob.VerifySummary shallow = job.verifyStore(cat, snapshots, false);
      assertTrue(shallow.clean(), shallow.toString());
      assertEquals(1, shallow.propertyOnly());
      assertEquals(0, shallow.emptyConcepts());

      IngestJob.VerifySummary deep = job.verifyStore(cat, snapshots, true);
      assertTrue(deep.clean(), deep.toString());
      assertEquals(2, deep.hashChecked(), "the property-only release is recomputed too");

      // An archived notation map whose rows were altered no longer gives its digest.
      try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + coded);
           Statement st = c.createStatement()) {
        st.executeUpdate("UPDATE notation_map_entry SET value = 'Z'");
      }
      IngestJob.VerifySummary damaged = job.verifyStore(cat, snapshots, true);
      assertEquals(1, damaged.notationMapMismatch(), damaged.toString());
      assertFalse(damaged.clean());
    }
    // A property-only release whose recorded identity is wrong is caught.
    try (CatalogStore cat = CatalogStore.openFile(dir.resolve("other.sqlite").toString())) {
      cat.initSchema();
      cat.upsertOntology(new CatalogStore.OntologyInfo("PROPS", "Properties", null, "OWL"));
      cat.addSnapshot(new CatalogStore.SnapshotInfo("not-its-identity", "PROPS", "1", "2025-01-01",
          "2025-01-01T00:00:00Z", "OWL", "flat", 0, 0, propertyOnly.toString(), "raw-p", "open"));
      cat.setTag("PROPS", CatalogStore.TAG_LATEST, "not-its-identity");
      assertEquals(1, job.verifyStore(cat, snapshots, true).hashMismatch());
    }
  }

  @Test
  void pruneOrphans_reportsThenDeletesUnreferencedSnapshotsButNeverReferencedOnes() throws Exception {
    Path catFile = dir.resolve("catalog.sqlite");
    Path snapshots = dir.resolve("snapshots");
    Path good = snapshots.resolve("DOID/v1.sqlite");
    addConcept(emptySnapshotFile(good));
    Path orphan = snapshots.resolve("DOID/orphan.sqlite");
    Files.copy(good, orphan);

    IngestJob job = new IngestJob(null);
    try (CatalogStore cat = CatalogStore.openFile(catFile.toString())) {
      cat.initSchema();
      cat.upsertOntology(new CatalogStore.OntologyInfo("DOID", "Human Disease Ontology",
          "http://purl.obolibrary.org/obo/doid.owl", "OWL"));
      cat.addSnapshot(snap("v1", "snapshots/DOID/v1.sqlite"));
      cat.setTag("DOID", CatalogStore.TAG_LATEST, "v1");

      // Dry-run: reports the orphan, deletes nothing.
      IngestJob.PruneSummary dry = job.pruneOrphans(cat, snapshots, false);
      assertEquals(1, dry.orphans());
      assertFalse(dry.applied());
      assertTrue(Files.exists(orphan), "dry-run must not delete");
      assertTrue(Files.exists(good));

      // Apply: deletes the orphan, leaves the referenced snapshot untouched.
      IngestJob.PruneSummary applied = job.pruneOrphans(cat, snapshots, true);
      assertEquals(1, applied.orphans());
      assertTrue(applied.applied());
      assertFalse(Files.exists(orphan), "orphan deleted");
      assertTrue(Files.exists(good), "referenced snapshot never deleted");
    }
  }

  private static void historicalCatalog(Path file, String reference) throws Exception {
    Files.createDirectories(file.getParent());
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
      sql.execute("CREATE TABLE snapshot(file_path TEXT)");
      try (var insert = db.prepareStatement("INSERT INTO snapshot VALUES(?)")) {
        insert.setString(1, reference);
        insert.executeUpdate();
      }
    }
  }

  private void seed(CatalogStore active) throws Exception {
    active.initSchema();
    active.upsertOntology(new CatalogStore.OntologyInfo("DOID", "Disease", null, "OWL"));
    addConcept(emptySnapshotFile(dir.resolve("snapshots/DOID/v1.sqlite")));
    active.addSnapshot(snap("v1", "snapshots/DOID/v1.sqlite"));
    active.setTag("DOID", CatalogStore.TAG_LATEST, "v1");
  }

  @Test
  void verifyAndPruneProtectOtherCatalogsIncludingRelocatedBackups() throws Exception {
    var job = new IngestJob(null);
    Path snapshots = dir.resolve("snapshots");
    try (var active = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      seed(active);
      Path source = snapshots.resolve("DOID/v1.sqlite");
      Path candidate = Files.copy(source, snapshots.resolve("DOID/new.sqlite"));
      Path archived = Files.copy(source, snapshots.resolve("DOID/old.sqlite"));
      Path relocated = Files.copy(source, snapshots.resolve("DOID/backup.sqlite"));
      historicalCatalog(dir.resolve("candidate.sqlite"), candidate.toString());
      historicalCatalog(dir.resolve("catalog.sqlite.bak-before"), "snapshots/DOID/old.sqlite");
      historicalCatalog(dir.resolve("backups/catalog-before.sqlite"), "snapshots/DOID/backup.sqlite");
      Files.createSymbolicLink(dir.resolve("catalog-alias.sqlite"), dir.resolve("catalog.sqlite"));
      Files.createFile(dir.resolve("index.sqlite"));
      Path raw = Files.copy(source, Files.createDirectories(snapshots.resolve("DOID/raw")).resolve("raw.sqlite"));
      assertTrue(job.verifyStore(active, snapshots, false).clean());
      Path orphan = Files.copy(source, snapshots.resolve("DOID/orphan.sqlite"));
      var dry = job.pruneOrphans(active, snapshots, false);
      assertEquals(1, dry.orphans());
      assertEquals(1, dry.referencedPresent());
      assertEquals(3, dry.otherCatalogs());
      assertEquals(3, dry.protectedFiles());
      assertEquals(3 * Files.size(source), dry.protectedBytes());
      assertTrue(Files.exists(orphan));
      assertEquals(1, job.pruneOrphans(active, snapshots, true).orphans());
      assertFalse(Files.exists(orphan));
      for (Path kept : new Path[]{source, candidate, archived, relocated, raw}) assertTrue(Files.exists(kept));
      assertEquals(0, job.pruneOrphans(active, snapshots, false).orphans());
    }
  }

  @Test
  void aBusyOrUnreadableCandidatePreventsAnyDeletion() throws Exception {
    Path snapshots = dir.resolve("snapshots");
    var job = new IngestJob(null);
    try (var active = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      seed(active);
      Path orphan = Files.copy(snapshots.resolve("DOID/v1.sqlite"), snapshots.resolve("DOID/new.sqlite"));
      Path candidate = dir.resolve("catalog-work.sqlite");
      historicalCatalog(candidate, "snapshots/DOID/v1.sqlite");
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + candidate); var sql = db.createStatement()) {
        sql.execute("BEGIN IMMEDIATE");
        sql.execute("INSERT INTO snapshot VALUES('snapshots/DOID/new.sqlite')");
        SQLException busy = assertThrows(SQLException.class, () -> job.pruneOrphans(active, snapshots, true));
        assertTrue(busy.toString().contains("SQLITE_BUSY"), busy.toString());
        assertTrue(Files.exists(orphan));
        sql.execute("COMMIT");
      }
      assertEquals(1, job.pruneOrphans(active, snapshots, true).protectedFiles());
      Files.writeString(candidate, "corrupt");
      assertThrows(SQLException.class, () -> job.pruneOrphans(active, snapshots, false));
      assertThrows(SQLException.class, () -> job.pruneOrphans(active, snapshots, true));
      assertTrue(Files.exists(orphan));
    }
  }

  @Test
  void aMisplacedDatabaseStopsTheWholePrune() throws Exception {
    try (var active = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      seed(active);
      Path snapshots = dir.resolve("snapshots");
      Path extra = Files.copy(snapshots.resolve("DOID/v1.sqlite"), snapshots.resolve("DOID/older.sqlite"));
      Path misplaced = snapshots.resolve("DOID/catalog.sqlite");
      historicalCatalog(misplaced, extra.toString());
      assertThrows(IOException.class, () -> new IngestJob(null).pruneOrphans(active, snapshots, true));
      assertTrue(Files.exists(extra));
      assertTrue(Files.exists(misplaced));
    }
  }

  @Test
  void discoveryRejectsNewOrReplacedCatalogsBeforeDeletion() throws Exception {
    try (var active = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      seed(active);
      Path sibling = dir.resolve("catalog-work.sqlite");
      try (var refs = new SnapshotReferences()) {
        refs.collect(active, dir.resolve("snapshots"), java.util.List.of(), false);
        historicalCatalog(sibling, "snapshots/DOID/v1.sqlite");
        assertThrows(IOException.class, refs::checkCatalogsUnchanged);
      }
      try (var refs = new SnapshotReferences()) {
        refs.collect(active, dir.resolve("snapshots"), java.util.List.of(), false);
        Files.move(sibling, dir.resolve("previous"));
        historicalCatalog(sibling, "snapshots/DOID/v2.sqlite");
        assertThrows(IOException.class, refs::checkCatalogsUnchanged);
      }
    }
  }

  @Test
  void explicitlyProtectedCatalogIsRequiredAndDryRunCannotInitializeAStore() throws Exception {
    Path catalog = dir.resolve("catalog.sqlite");
    Path snapshots = dir.resolve("snapshots");
    String[] args = {catalog.toString(), snapshots.toString(), "--prune-orphans"};
    assertThrows(IOException.class, () -> IngestJob.main(args));
    assertFalse(Files.exists(catalog));
    assertFalse(Files.exists(snapshots));
    try (var active = CatalogStore.openFile(catalog.toString())) { seed(active); }
    Path keep = Files.copy(snapshots.resolve("DOID/v1.sqlite"), snapshots.resolve("DOID/elsewhere.sqlite"));
    Path extra = dir.resolve("elsewhere/private.db");
    String[] apply = {catalog.toString(), snapshots.toString(), "--prune-orphans", "--apply",
        "--protect-catalog", extra.toString()};
    assertThrows(IOException.class, () -> IngestJob.main(apply));
    assertTrue(Files.exists(keep));
    historicalCatalog(extra, "../snapshots/DOID/elsewhere.sqlite");
    IngestJob.main(apply);
    assertTrue(Files.exists(keep));
  }
}
