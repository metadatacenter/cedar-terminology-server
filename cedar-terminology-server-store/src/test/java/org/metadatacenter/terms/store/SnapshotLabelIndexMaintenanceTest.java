package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.ExpectedIdentity;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.IndexStatus;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.InspectionReport;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.ReleaseInspection;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.RepairHooks;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.RepairResult;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive regression, concurrency, fault-injection, and recovery tests for
 * {@link SnapshotLabelIndexMaintenance}. Uses real SQLite schemas and synthetic temporary stores.
 */
class SnapshotLabelIndexMaintenanceTest {

  private static final String OBO = "http://purl.obolibrary.org/obo/";

  /** Helper main class launched in a child JVM to hold an OS FileLock across processes. */
  public static final class CrossProcessLockHolder {
    public static void main(String[] args) throws Exception {
      Path lockPath = Path.of(args[0]);
      Files.createDirectories(lockPath.getParent());
      try (FileChannel ch = FileChannel.open(lockPath,
          StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
           FileLock lock = ch.lock()) {
        System.out.println("LOCKED");
        System.out.flush();
        // Wait until parent closes stdin.
        System.in.read();
      }
    }
  }

  private record FixtureRelease(String acronym, String versionId, Path file, String relativePath) {}

  private static FixtureRelease createRichSnapshot(
      Path storeRoot, String acronym, String fileName, boolean withProperties, boolean preferredOnlyLabels)
      throws SQLException, IOException {
    Path rel = Path.of("snapshots", acronym, fileName);
    Path file = storeRoot.resolve(rel);
    Files.createDirectories(file.getParent());
    String versionId;
    try (SnapshotStore db = SnapshotStore.openFile(file.toString())) {
      db.initSchema();
      db.addConcept(OBO + acronym + "_000100", "Disease");
      db.addConcept(OBO + acronym + "_000101", "Cardiovascular disease");
      db.addConcept(OBO + acronym + "_000102", "Myocardial infarction");
      db.addConcept(OBO + acronym + "_000103", "Blood cell disorder");
      db.addConcept(OBO + acronym + "_000104", "Cellular carcinoma", true, OBO + acronym + "_000100");
      db.addConcept("http://example.org/ont#C42", "Cellular assay");
      db.addEdge(OBO + acronym + "_000101", OBO + acronym + "_000100", "rdfs:subClassOf");
      db.addEdge(OBO + acronym + "_000102", OBO + acronym + "_000101", "rdfs:subClassOf");
      db.addEdge(OBO + acronym + "_000103", OBO + acronym + "_000100", "rdfs:subClassOf");
      db.addEdge(OBO + acronym + "_000104", OBO + acronym + "_000100", "rdfs:subClassOf");
      db.addEdge("http://example.org/ont#C42", OBO + acronym + "_000103", "rdfs:subClassOf");
      db.addRelation(OBO + acronym + "_000102", "located_in", OBO + acronym + "_000101");

      List<SnapshotStore.LabelRow> labels = new ArrayList<>();
      labels.add(new SnapshotStore.LabelRow(OBO + acronym + "_000100", "rdfs:label", "en", "Disease"));
      labels.add(new SnapshotStore.LabelRow(OBO + acronym + "_000101", "rdfs:label", "en", "Cardiovascular disease"));
      if (!preferredOnlyLabels) {
        labels.add(new SnapshotStore.LabelRow(OBO + acronym + "_000102", "oboInOwl:hasExactSynonym", "en", "Heart attack"));
        labels.add(new SnapshotStore.LabelRow(OBO + acronym + "_000102", "skos:altLabel", "en", "Cardiac infarct"));
        labels.add(new SnapshotStore.LabelRow(OBO + acronym + "_000103", "skos:altLabel", "es", "trastorno celular"));
        labels.add(new SnapshotStore.LabelRow(OBO + acronym + "_000103", "skos:altLabel", "es", "célula"));
        labels.add(new SnapshotStore.LabelRow("http://example.org/ont#C42", "oboInOwl:hasExactSynonym", "en", "Malignant neoplasm screen"));
      }
      db.addLabels(labels);
      if (withProperties) {
        db.properties().write(List.of(
            new SnapshotProperties.Property(
                "http://example.org/prop#has_site", "object", "has site", false,
                List.of(new SnapshotProperties.Literal("http://www.w3.org/2000/01/rdf-schema#label", "en", "has site")),
                List.of())));
      }
      db.materialize();
      versionId = db.normalizedContentHash(true);
    }
    return new FixtureRelease(acronym, versionId, file, rel.toString().replace('\\', '/'));
  }

  private static void registerRelease(
      CatalogStore catalog, FixtureRelease rel, int classCount, String declaredVersion,
      String releasedAt, String ingestedAt, String rawHash, String backend, boolean setLatest)
      throws SQLException {
    catalog.upsertOntology(new CatalogStore.OntologyInfo(rel.acronym(), rel.acronym() + " Ontology", null, "OWL"));
    catalog.setOntologyIri(rel.acronym(),
        java.util.Objects.requireNonNull(OntologyIri.canonical(OBO + rel.acronym() + "_")),
        OBO + rel.acronym() + "_");
    catalog.addSnapshot(
        new CatalogStore.SnapshotInfo(
            rel.versionId(), rel.acronym(), declaredVersion, releasedAt, ingestedAt,
            "OWL", "subsumption", classCount, 5, rel.relativePath(), rawHash, "public"),
        new CatalogStore.SnapshotProvenance(backend, 1, releasedAt.substring(0, 10)));
    if (setLatest) {
      catalog.setTag(rel.acronym(), CatalogStore.TAG_LATEST, rel.versionId());
    }
  }

  private static Map<String, byte[]> snapshotDirectoryTree(Path root) throws IOException {
    Map<String, byte[]> files = new TreeMap<>();
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted().toList()) {
        String key = root.relativize(p).toString();
        if (Files.isDirectory(p)) {
          files.put("D:" + key, new byte[0]);
        } else {
          files.put("F:" + key, Files.readAllBytes(p));
        }
      }
    }
    return files;
  }

  private static void assertDirectoryTreeEquals(Map<String, byte[]> expected, Map<String, byte[]> actual) {
    assertEquals(expected.keySet(), actual.keySet(), "Directory entries changed");
    for (String key : expected.keySet()) {
      assertArrayEquals(expected.get(key), actual.get(key), "Bytes changed for " + key);
    }
  }

  @Test
  void reproducesMetadataOnlyBackfillStaleDigestAndRepairsWithExactParityAndOrdinaryReaderAcceptance(
      @TempDir Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");
    FixtureRelease v1 = createRichSnapshot(dir, "HIST", "v1.sqlite", true, false);
    FixtureRelease v2 = createRichSnapshot(dir, "HIST", "v2.sqlite", false, false);
    // Make v2 distinct content so latest != v1.
    try (SnapshotStore db = SnapshotStore.openFile(v2.file().toString())) {
      db.addConcept(OBO + "HIST_999999", "Latest extra concept");
      db.materialize();
      v2 = new FixtureRelease("HIST", db.normalizedContentHash(true), v2.file(), v2.relativePath());
    }
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerRelease(catalog, v1, 150_000, "2025-01-01", "2025-01-01T00:00:00Z",
          "2025-01-02T00:00:00Z", "raw-v1", "bioportal", false);
      registerRelease(catalog, v2, 160_000, "2026-01-01", "2026-01-01T00:00:00Z",
          "2026-01-02T00:00:00Z", "raw-v2", "bioportal", true);
    }

    // Build initial valid companion for historical v1.
    SnapshotLabelIndex.build(v1.file());
    try (SnapshotStore reader = SnapshotStore.openForRead(v1.file().toString())) {
      assertTrue(reader.hasLabelIndex(), "initial companion should be accepted");
    }

    // Reproduce the real-world metadata-only enrichment (definitions + SourcePresentation meta).
    try (SnapshotStore enrich = SnapshotStore.openFile(v1.file().toString())) {
      enrich.addDefinitions(List.of(new SnapshotStore.DefinitionRow(
          OBO + "HIST_000102", "IAO:0000115", "en", "Necrosis of myocardium due to ischemia.")));
      enrich.setMeta(SourcePresentation.META_KEY,
          "{\"sourceSystem\":\"bioportal\",\"authorityLabel\":\"BioPortal\",\"links\":{},\"resourceLinks\":{}}");
      assertEquals(v1.versionId(), enrich.normalizedContentHash(true),
          "metadata enrichment must preserve normalized release identity");
    }

    // Ordinary CEDAR reader now rejects the stale pair and falls back to scanning.
    try (SnapshotStore reader = SnapshotStore.openForRead(v1.file().toString())) {
      assertFalse(reader.hasLabelIndex(), "stale companion must be rejected after metadata backfill");
    }

    byte[] v1BytesBefore = Files.readAllBytes(v1.file());
    byte[] v2BytesBefore = Files.readAllBytes(v2.file());
    byte[] catalogBytesBefore = Files.readAllBytes(catalogPath);
    Map<String, byte[]> treeBeforeInspect = snapshotDirectoryTree(dir);

    // 1. Fresh read-only inspection diagnoses stale_source_digest with cost accounting.
    InspectionReport inspect = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "HIST", v1.versionId(), ExpectedIdentity.NONE);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_REPAIRABLE, inspect.exitCode());
    assertEquals(1, inspect.releases().size());
    ReleaseInspection r = inspect.releases().get(0);
    assertEquals(IndexStatus.STALE_SOURCE_DIGEST, r.status());
    assertEquals(Boolean.TRUE, r.normalizedHashMatches());
    assertEquals(Boolean.FALSE, r.sourceDigestMatches());
    assertEquals(Boolean.TRUE, r.companionDigestMatches());
    assertEquals("multi_name", r.labelProfile());
    assertEquals(Boolean.FALSE, r.expectedPreferredOnly());
    assertTrue(r.verification().sourceBytesHashed() > 0);
    assertTrue(r.verification().companionBytesHashed() > 0);
    assertEquals(r.verification().sourceBytesHashed() + r.verification().companionBytesHashed(),
        r.verification().totalBytesHashed());
    assertTrue(r.fallbackReasons().contains("index_unavailable:stale_source_digest"));
    assertNotNull(r.sourceSha256());
    assertDirectoryTreeEquals(treeBeforeInspect, snapshotDirectoryTree(dir));

    // 2. Dry-run repair makes zero changes and reports dry_run_repairable.
    RepairResult dryRun = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "HIST", v1.versionId(), ExpectedIdentity.NONE, false, false);
    assertTrue(dryRun.dryRun());
    assertEquals("dry_run_repairable", dryRun.outcome());
    assertFalse(dryRun.repaired());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_REPAIRABLE, dryRun.exitCode());
    assertDirectoryTreeEquals(treeBeforeInspect, snapshotDirectoryTree(dir));

    // 3. Explicit opt-in repair with matching expected source SHA-256 rebuilds, proves parity, publishes, verifies.
    ExpectedIdentity expected = new ExpectedIdentity(
        r.sourceSha256(), OntologyIri.canonical(OBO + "HIST_"), "bioportal", "raw-v1");
    RepairResult repaired = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "HIST", v1.versionId(), expected, true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, repaired.exitCode(), repaired.detail());
    assertEquals("repaired", repaired.outcome());
    assertTrue(repaired.repaired());
    assertTrue(repaired.cleanedRunArtifacts());
    assertNotNull(repaired.parity());
    assertTrue(repaired.parity().passed());
    assertTrue(repaired.parity().identifierProbes() > 0);
    assertTrue(repaired.parity().synonymProbes() > 0);
    assertTrue(repaired.parity().trigramActiveProbes() > 0);
    assertNotNull(repaired.afterInspection());
    assertEquals(IndexStatus.HEALTHY_COMPANION, repaired.afterInspection().status());
    assertTrue(repaired.publicationSemantics().snapshotAndCatalogPreserved());
    assertTrue(repaired.publicationSemantics().reopenRequiredForOpenReaders());

    // 4. Immutable snapshot bytes, sibling release, catalog bytes, release IDs, and latest selection preserved.
    assertArrayEquals(v1BytesBefore, Files.readAllBytes(v1.file()));
    assertArrayEquals(v2BytesBefore, Files.readAllBytes(v2.file()));
    assertArrayEquals(catalogBytesBefore, Files.readAllBytes(catalogPath));
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString())) {
      assertEquals(v2.versionId(), catalog.resolveLatest("HIST").orElseThrow().versionId());
      assertTrue(catalog.resolveVersion("HIST", v1.versionId()).isPresent());
    }

    // 5. Ordinary server reader now accepts the repaired companion and matches pure scan across all query forms.
    List<String> queries = List.of(
        "disease", "cardiovascular disease", "cell", "ce",
        OBO + "HIST_000102", "HIST_000102", "HIST:000102", "C42",
        "Heart attack", "cardiac infarct", "malignant neoplasm", "célula", "trastorno", "no_such_term_xyz");
    try (SnapshotStore ordinary = SnapshotStore.openForRead(v1.file().toString());
         SnapshotStore scan = SnapshotStore.openForReadWithCompanion(v1.file().toString(), null)) {
      assertTrue(ordinary.hasLabelIndex(), "ordinary server reader must accept the repaired pair");
      assertFalse(scan.hasLabelIndex());
      for (String q : queries) {
        assertEquals(scan.searchClassAndBranchLabels(q, 20, 20),
            ordinary.searchClassAndBranchLabels(q, 20, 20), "combined window mismatch for " + q);
        assertEquals(scan.searchClassAndBranchLabels(q, 2, 2),
            ordinary.searchClassAndBranchLabels(q, 2, 2), "tight window mismatch for " + q);
        assertEquals(scan.searchByLabel(q, true, 20),
            ordinary.searchByLabel(q, true, 20), "prefix mismatch for " + q);
        assertEquals(scan.searchBranchesByLabel(q, false, 20),
            ordinary.searchBranchesByLabel(q, false, 20), "branch mismatch for " + q);
      }
      // Verify exact expected identifier and synonym hits.
      assertEquals(List.of(OBO + "HIST_000102"),
          ordinary.searchByLabel("HIST:000102", false, 5).stream().map(SnapshotStore.Concept::iri).toList());
      assertEquals(List.of(OBO + "HIST_000102"),
          ordinary.searchByLabel("Heart attack", false, 5).stream().map(SnapshotStore.Concept::iri).toList());
      assertEquals(List.of("http://example.org/ont#C42"),
          ordinary.searchByLabel("Malignant neoplasm", false, 5).stream().map(SnapshotStore.Concept::iri).toList());
    }

    // 6. Idempotence: second repair performs zero writes and leaves companion bytes and mtime untouched.
    Path companion = SnapshotLabelIndex.fileFor(v1.file());
    Path manifest = SnapshotLabelIndex.manifestFor(companion);
    var indexMtimeBefore = Files.getLastModifiedTime(companion);
    var manifestMtimeBefore = Files.getLastModifiedTime(manifest);
    byte[] indexBytesBefore = Files.readAllBytes(companion);
    byte[] manifestBytesBefore = Files.readAllBytes(manifest);

    RepairResult second = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "HIST", v1.versionId(), expected, true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, second.exitCode());
    assertEquals("already_healthy", second.outcome());
    assertFalse(second.repaired());
    assertEquals(indexMtimeBefore, Files.getLastModifiedTime(companion));
    assertEquals(manifestMtimeBefore, Files.getLastModifiedTime(manifest));
    assertArrayEquals(indexBytesBefore, Files.readAllBytes(companion));
    assertArrayEquals(manifestBytesBefore, Files.readAllBytes(manifest));
  }

  @Test
  void dryRunAndInspectionPreserveExactDirectoryAndByteInvariants(@TempDir Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");
    FixtureRelease v1 = createRichSnapshot(dir, "INV", "v1.sqlite", false, true);
    FixtureRelease v2 = createRichSnapshot(dir, "INV", "v2.sqlite", false, true);
    try (SnapshotStore db = SnapshotStore.openFile(v2.file().toString())) {
      db.addConcept(OBO + "INV_900", "Latest term");
      db.materialize();
      v2 = new FixtureRelease("INV", db.normalizedContentHash(true), v2.file(), v2.relativePath());
    }
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, v1, 120_000, "1.0", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "r1", "bioportal", false);
      registerRelease(c, v2, 120_000, "2.0", "2025-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "r2", "bioportal", true);
    }

    Map<String, byte[]> before = snapshotDirectoryTree(dir);
    var catMtime = Files.getLastModifiedTime(catalogPath);
    var v1Mtime = Files.getLastModifiedTime(v1.file());

    InspectionReport exact = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "INV", v1.versionId(), ExpectedIdentity.NONE);
    assertEquals(IndexStatus.MISSING_PAIR, exact.releases().get(0).status());
    assertEquals("preferred_only", exact.releases().get(0).labelProfile());
    assertEquals(Boolean.TRUE, exact.releases().get(0).expectedPreferredOnly());

    InspectionReport inv = SnapshotLabelIndexMaintenance.inspectInventory(
        catalogPath, List.of("INV"), 10, false);
    assertEquals(1, inv.releases().size());
    assertEquals(v1.versionId(), inv.releases().get(0).versionId());

    RepairResult dryRun = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "INV", v1.versionId(), ExpectedIdentity.NONE, false, false);
    assertEquals("dry_run_repairable", dryRun.outcome());

    assertFalse(Files.exists(v1.file().resolveSibling(".label-index")),
        "read-only inspection and dry-run must never create .label-index directory");
    assertEquals(catMtime, Files.getLastModifiedTime(catalogPath));
    assertEquals(v1Mtime, Files.getLastModifiedTime(v1.file()));
    assertDirectoryTreeEquals(before, snapshotDirectoryTree(dir));
  }

  @Test
  void twoReleasesUnderOneAcronymIsolateSelectionAndReusedAcronymIdentity(@TempDir Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");
    FixtureRelease v1 = createRichSnapshot(dir, "DUAL", "v1.sqlite", false, false);
    FixtureRelease v2 = createRichSnapshot(dir, "DUAL", "v2.sqlite", false, false);
    try (SnapshotStore db = SnapshotStore.openFile(v2.file().toString())) {
      db.addConcept(OBO + "DUAL_200", "Second historical release");
      db.materialize();
      v2 = new FixtureRelease("DUAL", db.normalizedContentHash(true), v2.file(), v2.relativePath());
    }
    FixtureRelease v3 = createRichSnapshot(dir, "DUAL", "v3.sqlite", false, false);
    try (SnapshotStore db = SnapshotStore.openFile(v3.file().toString())) {
      db.addConcept(OBO + "DUAL_300", "Current latest release");
      db.materialize();
      v3 = new FixtureRelease("DUAL", db.normalizedContentHash(true), v3.file(), v3.relativePath());
    }
    FixtureRelease small = createRichSnapshot(dir, "DUAL", "small.sqlite", false, false);
    try (SnapshotStore db = SnapshotStore.openFile(small.file().toString())) {
      db.addConcept(OBO + "DUAL_400", "Small release");
      db.materialize();
      small = new FixtureRelease("DUAL", db.normalizedContentHash(true), small.file(), small.relativePath());
    }

    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, v1, 110_000, "1.0", "2023-01-01T00:00:00Z", "2023-01-02T00:00:00Z", "raw-1", "bioportal", false);
      registerRelease(c, v2, 120_000, "2.0", "2024-01-01T00:00:00Z", "2024-01-02T00:00:00Z", "raw-2", "ols", false);
      registerRelease(c, v3, 130_000, "3.0", "2025-01-01T00:00:00Z", "2025-01-02T00:00:00Z", "raw-3", "ols", true);
      registerRelease(c, small, 50_000, "0.5", "2022-01-01T00:00:00Z", "2022-01-02T00:00:00Z", "raw-s", "bioportal", false);
      // Record distinct per-version reviewed identities for reused acronym.
      c.recordSnapshotIdentity("DUAL", v1.versionId(),
          new CatalogStore.SnapshotIdentity("Old Dual", "http://purl.obolibrary.org/obo/olddual", "http://purl.obolibrary.org/obo/OLDDUAL_"));
      c.recordSnapshotIdentity("DUAL", v2.versionId(),
          new CatalogStore.SnapshotIdentity("New Dual", "http://purl.obolibrary.org/obo/newdual", "http://purl.obolibrary.org/obo/NEWDUAL_"));
    }

    // Build companion for v3 (latest - outside eligibility) to check artifact outside eligibility discovery.
    SnapshotLabelIndex.build(v3.file());
    // Also place an unreferenced orphan artifact inside .label-index/.
    Path orphan = v1.file().resolveSibling(".label-index").resolve("deleted-old.sqlite.fts5");
    Files.writeString(orphan, "stray");

    // Bounded inventory with limit=1 selects only eligible releases (v1, v2) and reports truncation + artifacts.
    InspectionReport bounded = SnapshotLabelIndexMaintenance.inspectInventory(catalogPath, List.of("DUAL"), 1, false);
    assertEquals(1, bounded.releases().size());
    assertEquals(2, bounded.summary().totalEligibleBeforeLimit());
    assertTrue(bounded.summary().truncated());
    assertTrue(bounded.orphanArtifacts().stream().anyMatch(a -> "unreferenced_artifact".equals(a.kind())));
    String v3VersionId = v3.versionId();
    assertTrue(bounded.orphanArtifacts().stream().anyMatch(a -> "artifact_outside_eligibility".equals(a.kind())
        && v3VersionId.equals(a.versionId())));

    // Missing version NEVER substitutes latest.
    InspectionReport absent = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "DUAL", "0000000000000000000000000000000000000000000000000000000000000000", ExpectedIdentity.NONE);
    assertEquals(IndexStatus.NOT_FOUND_IN_CATALOG, absent.releases().get(0).status());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, absent.exitCode());

    // Repair v1 only, checking its distinct identity; v2 stays missing_pair and v3 stays untouched.
    String v1Sha = SnapshotLabelIndex.hash(v1.file());
    RepairResult rep1 = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "DUAL", v1.versionId(),
        new ExpectedIdentity(v1Sha, "http://purl.obolibrary.org/obo/olddual", "bioportal", null),
        true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, rep1.exitCode());
    assertTrue(rep1.repaired());

    InspectionReport checkV2 = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "DUAL", v2.versionId(), ExpectedIdentity.NONE);
    assertEquals(IndexStatus.MISSING_PAIR, checkV2.releases().get(0).status());
    assertEquals("http://purl.obolibrary.org/obo/newdual", checkV2.releases().get(0).ontologyIri());

    // Repairing v3 (latest) is refused by default as outside historical eligibility.
    RepairResult refuseLatest = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "DUAL", v3.versionId(),
        new ExpectedIdentity(SnapshotLabelIndex.hash(v3.file()), null, null, null), true, false);
    assertEquals("refused", refuseLatest.outcome());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, refuseLatest.exitCode());
  }

  @Test
  void safePathResolutionAndAuthorityAndCatalogBindingMismatches(@TempDir Path dir) throws Exception {
    Path store = Files.createDirectory(dir.resolve("store"));
    Path outside = Files.createDirectory(dir.resolve("outside"));
    Path outsideSnap = outside.resolve("escaped.sqlite");
    try (SnapshotStore db = SnapshotStore.openFile(outsideSnap.toString())) {
      db.initSchema();
      db.addConcept("urn:out", "Outside");
      db.materialize();
    }

    Path catalogPath = store.resolve("catalog.sqlite");
    FixtureRelease specialName = createRichSnapshot(store, "SAFE", "release #1.sqlite", false, false);
    FixtureRelease shared = createRichSnapshot(store, "SHARE1", "shared.sqlite", false, false);
    Path symlinkSnap = store.resolve("snapshots/SAFE/link.sqlite");
    Files.createSymbolicLink(symlinkSnap, specialName.file());

    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, specialName, 120_000, "1.0", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "r1", "bioportal", false);
      // Add a traversal path, an absolute outside path, a symlink path, and a self-catalog path.
      c.addSnapshot(new CatalogStore.SnapshotInfo("trav", "SAFE", "1", "2024-01-01", "2024-01-01T00:00:00Z",
          "OWL", "subsumption", 120_000, 1, "../outside/escaped.sqlite", "r-trav", "public"));
      c.addSnapshot(new CatalogStore.SnapshotInfo("absout", "SAFE", "1", "2024-01-01", "2024-01-01T00:00:00Z",
          "OWL", "subsumption", 120_000, 1, outsideSnap.toAbsolutePath().toString(), "r-abs", "public"));
      c.addSnapshot(new CatalogStore.SnapshotInfo("symlnk", "SAFE", "1", "2024-01-01", "2024-01-01T00:00:00Z",
          "OWL", "subsumption", 120_000, 1, "snapshots/SAFE/link.sqlite", "r-sym", "public"));
      c.addSnapshot(new CatalogStore.SnapshotInfo("selfcat", "SAFE", "1", "2024-01-01", "2024-01-01T00:00:00Z",
          "OWL", "subsumption", 120_000, 1, "catalog.sqlite", "r-cat", "public"));

      // Two distinct catalog rows pointing to the exact same snapshot file.
      registerRelease(c, shared, 120_000, "1.0", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "rs1", "bioportal", false);
      c.upsertOntology(new CatalogStore.OntologyInfo("SHARE2", "Share 2", null, "OWL"));
      c.addSnapshot(new CatalogStore.SnapshotInfo(shared.versionId(), "SHARE2", "1.0", "2024-01-01",
          "2024-01-01T00:00:00Z", "OWL", "subsumption", 120_000, 5, shared.relativePath(), "rs2", "public"));
    }

    // Spaces and '#' in safe relative path work cleanly end-to-end!
    String safeSha = SnapshotLabelIndex.hash(specialName.file());
    RepairResult safeRepair = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "SAFE", specialName.versionId(),
        new ExpectedIdentity(safeSha, null, "bioportal", "r1"), true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, safeRepair.exitCode());
    assertTrue(safeRepair.repaired());

    // Unsafe paths are all rejected.
    for (String badVer : List.of("trav", "absout", "symlnk", "selfcat")) {
      InspectionReport rep = SnapshotLabelIndexMaintenance.inspectRelease(
          catalogPath, "SAFE", badVer, ExpectedIdentity.NONE);
      assertEquals(IndexStatus.UNSAFE_PATH, rep.releases().get(0).status(), "expected unsafe_path for " + badVer);
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, rep.exitCode());
    }

    // Duplicate physical file binding -> uncertain_catalog_binding; repair refused.
    InspectionReport dup = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "SHARE1", shared.versionId(), ExpectedIdentity.NONE);
    assertEquals(IndexStatus.UNCERTAIN_CATALOG_BINDING, dup.releases().get(0).status());
    RepairResult dupRepair = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "SHARE1", shared.versionId(),
        new ExpectedIdentity(SnapshotLabelIndex.hash(shared.file()), null, null, null), true, false);
    assertEquals("refused", dupRepair.outcome());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, dupRepair.exitCode());

    // Authority / ontology IRI / raw file hash / source SHA-256 mismatches -> identity_mismatch and refused.
    InspectionReport wrongBackend = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "SAFE", specialName.versionId(),
        new ExpectedIdentity(safeSha, null, "ols", null));
    assertEquals(IndexStatus.IDENTITY_MISMATCH, wrongBackend.releases().get(0).status());

    InspectionReport wrongIri = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "SAFE", specialName.versionId(),
        new ExpectedIdentity(safeSha, "http://purl.obolibrary.org/obo/other", null, null));
    assertEquals(IndexStatus.IDENTITY_MISMATCH, wrongIri.releases().get(0).status());

    RepairResult wrongShaRepair = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "SAFE", specialName.versionId(),
        new ExpectedIdentity("a".repeat(64), null, null, null), true, false);
    assertEquals("refused", wrongShaRepair.outcome());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, wrongShaRepair.exitCode());

    // Symlinked .label-index directory -> unsafe_path.
    Path symIndexDir = shared.file().resolveSibling(".label-index");
    Files.createSymbolicLink(symIndexDir, outside);
    FixtureRelease symDirTarget = createRichSnapshot(store, "SHARE1", "other.sqlite", false, false);
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      registerRelease(c, symDirTarget, 120_000, "2.0", "2024-02-01T00:00:00Z", "2024-02-01T00:00:00Z", "ro", "bioportal", false);
    }
    InspectionReport symDirReport = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "SHARE1", symDirTarget.versionId(), ExpectedIdentity.NONE);
    assertEquals(IndexStatus.UNSAFE_PATH, symDirReport.releases().get(0).status());
  }

  @Test
  void distinguishesAllCompanionDefectsCorruptionMissingPartialAndTamperedManifest(@TempDir Path dir)
      throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");
    FixtureRelease rel = createRichSnapshot(dir, "DEF", "v1.sqlite", false, false);
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, rel, 120_000, "1.0", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "r1", "bioportal", false);
    }
    Path companion = SnapshotLabelIndex.fileFor(rel.file());
    Path manifest = SnapshotLabelIndex.manifestFor(companion);
    String srcSha = SnapshotLabelIndex.hash(rel.file());

    // 1. missing_pair
    assertEquals(IndexStatus.MISSING_PAIR,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE)
            .releases().get(0).status());

    // Build healthy baseline.
    SnapshotLabelIndex.build(rel.file());
    assertEquals(IndexStatus.HEALTHY_COMPANION,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE)
            .releases().get(0).status());

    // 2. orphan_index (manifest deleted)
    byte[] validManifest = Files.readAllBytes(manifest);
    Files.delete(manifest);
    assertEquals(IndexStatus.ORPHAN_INDEX,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE)
            .releases().get(0).status());

    // 3. orphan_manifest (index deleted, manifest restored)
    byte[] validIndex = Files.readAllBytes(companion);
    Files.write(manifest, validManifest);
    Files.delete(companion);
    assertEquals(IndexStatus.ORPHAN_MANIFEST,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE)
            .releases().get(0).status());

    // 4. invalid_manifest (malformed length/format; secret-like bytes must not leak in detail)
    Files.write(companion, validIndex);
    Files.writeString(manifest, "SECRET_TOKEN_SHOULD_NOT_APPEAR\n");
    ReleaseInspection badManifest = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.INVALID_MANIFEST, badManifest.status());
    assertFalse(String.valueOf(badManifest.detail()).contains("SECRET_TOKEN"));

    // 5. incorrect_index_digest (source matches, companion modified)
    Files.write(manifest, validManifest);
    Files.writeString(companion, "corrupted bytes");
    ReleaseInspection badIdxDigest = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.INCORRECT_INDEX_DIGEST, badIdxDigest.status());
    assertEquals(Boolean.TRUE, badIdxDigest.sourceDigestMatches());
    assertEquals(Boolean.FALSE, badIdxDigest.companionDigestMatches());

    // 6. source_and_index_digest_mismatch (both wrong)
    Files.writeString(manifest, "0".repeat(64) + "\n" + "1".repeat(64) + "\n");
    ReleaseInspection bothBad = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.SOURCE_AND_INDEX_DIGEST_MISMATCH, bothBad.status());

    // 7a. incompatible_companion: corrupt non-SQLite bytes with matching SHA-256!
    Files.writeString(companion, "not a sqlite file at all");
    Files.writeString(manifest, srcSha + "\n" + SnapshotLabelIndex.hash(companion) + "\n");
    ReleaseInspection corruptMatching = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, corruptMatching.status());
    assertEquals(Boolean.TRUE, corruptMatching.sourceDigestMatches());
    assertEquals(Boolean.TRUE, corruptMatching.companionDigestMatches());
    assertEquals(Boolean.FALSE, corruptMatching.companionContentValid());

    // 7b. incompatible_companion: experimental extra table with matching SHA-256!
    Files.write(companion, validIndex);
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + companion);
         Statement s = db.createStatement()) {
      s.executeUpdate("CREATE TABLE experimental_short_prefix(k TEXT PRIMARY KEY)");
    }
    Files.writeString(manifest, srcSha + "\n" + SnapshotLabelIndex.hash(companion) + "\n");
    ReleaseInspection experimental = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, experimental.status());

    // 7c. incompatible_companion: wrong preferred_only=1 on multi-name snapshot with matching SHA-256!
    Files.write(companion, validIndex);
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + companion);
         Statement s = db.createStatement()) {
      s.executeUpdate("UPDATE label_index_info SET preferred_only = 1 WHERE id = 1");
    }
    Files.writeString(manifest, srcSha + "\n" + SnapshotLabelIndex.hash(companion) + "\n");
    ReleaseInspection badPrefOnly = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, badPrefOnly.status());

    // 7d. incompatible_companion: hand-edited .sha256 pairing an empty/foreign companion with matching digests!
    Files.delete(companion);
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + companion);
         Statement s = db.createStatement()) {
      s.executeUpdate("CREATE VIRTUAL TABLE label_trigram USING fts5(body, tokenize='trigram', content='', detail=none, columnsize=0)");
      s.executeUpdate("CREATE TABLE label_index_info (id INTEGER PRIMARY KEY CHECK(id = 1), preferred_only INTEGER NOT NULL)");
      s.executeUpdate("INSERT INTO label_index_info VALUES (1, 0)");
    }
    Files.writeString(manifest, srcSha + "\n" + SnapshotLabelIndex.hash(companion) + "\n");
    ReleaseInspection tampered = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "DEF", rel.versionId(), ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, tampered.status());

    // Repair cleanly fixes incompatible_companion back to healthy_companion!
    RepairResult fixed = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "DEF", rel.versionId(), new ExpectedIdentity(srcSha, null, null, null), true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, fixed.exitCode());
    assertNotNull(fixed.afterInspection());
    assertEquals(IndexStatus.HEALTHY_COMPANION, fixed.afterInspection().status());
  }

  private static FixtureRelease addDistinctConcept(FixtureRelease rel, String suffix) throws SQLException {
    try (SnapshotStore db = SnapshotStore.openFile(rel.file().toString())) {
      db.addConcept(OBO + rel.acronym() + "_" + suffix, "Distinct concept " + suffix);
      db.materialize();
      return new FixtureRelease(rel.acronym(), db.normalizedContentHash(true), rel.file(), rel.relativePath());
    }
  }

  @Test
  void refusesChangedNormalizedContentUnsupportedProfilesEmbeddedAndIsolatesInventoryFaults(@TempDir Path dir)
      throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");

    // 1. Changed normalized content
    FixtureRelease mutated = addDistinctConcept(createRichSnapshot(dir, "CASE", "mutated.sqlite", false, false), "M1");
    // 2. No label table (unsupported label profile)
    FixtureRelease noLabels = addDistinctConcept(createRichSnapshot(dir, "CASE", "nolabels.sqlite", false, true), "NL1");
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + noLabels.file());
         Statement s = db.createStatement()) {
      s.executeUpdate("DROP TABLE label");
    }
    // 3. Embedded verified index
    FixtureRelease embedded = addDistinctConcept(createRichSnapshot(dir, "CASE", "embedded.sqlite", false, false), "E1");
    try (SnapshotStore db = SnapshotStore.openFile(embedded.file().toString())) {
      db.buildLabelIndex();
    }
    // 4. Invalidated embedded index (label added after buildLabelIndex -> falls through to companion!)
    FixtureRelease invEmbedded = addDistinctConcept(createRichSnapshot(dir, "CASE", "inv_embedded.sqlite", false, true), "IE1");
    try (SnapshotStore db = SnapshotStore.openFile(invEmbedded.file().toString())) {
      db.buildLabelIndex();
      db.addLabels(List.of(new SnapshotStore.LabelRow(OBO + "CASE_000100", "skos:altLabel", "en", "Malady")));
      assertFalse(db.hasLabelIndex());
    }
    // 5. Missing file & corrupt file
    Path corruptFile = dir.resolve("snapshots/CASE/corrupt.sqlite");
    Files.writeString(corruptFile, "broken-sqlite-header");
    // 6. Value-set collection
    FixtureRelease vs = createRichSnapshot(dir, "VSCOL", "vs.sqlite", false, false);
    // 7. Superseded historical pin
    FixtureRelease supersededOld = createRichSnapshot(dir, "SUP", "old.sqlite", false, false);
    FixtureRelease supersededNew = createRichSnapshot(dir, "SUP", "new.sqlite", true, false);
    // 8. Healthy release in same inventory to prove fault isolation
    FixtureRelease healthy = createRichSnapshot(dir, "GOOD", "good.sqlite", false, false);
    SnapshotLabelIndex.build(healthy.file());

    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, mutated, 120_000, "m", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "rm", "bioportal", false);
      registerRelease(c, noLabels, 120_000, "nl", "2024-01-02T00:00:00Z", "2024-01-02T00:00:00Z", "rnl", "bioportal", false);
      registerRelease(c, embedded, 120_000, "e", "2024-01-03T00:00:00Z", "2024-01-03T00:00:00Z", "re", "bioportal", false);
      registerRelease(c, invEmbedded, 120_000, "ie", "2024-01-04T00:00:00Z", "2024-01-04T00:00:00Z", "rie", "bioportal", false);
      c.addSnapshot(new CatalogStore.SnapshotInfo("missing-v", "CASE", "ms", "2024-01-05", "2024-01-05T00:00:00Z",
          "OWL", "subsumption", 120_000, 1, "snapshots/CASE/does_not_exist.sqlite", "rms", "public"));
      c.addSnapshot(new CatalogStore.SnapshotInfo("corrupt-v", "CASE", "cr", "2024-01-06", "2024-01-06T00:00:00Z",
          "OWL", "subsumption", 120_000, 1, "snapshots/CASE/corrupt.sqlite", "rcr", "public"));
      registerRelease(c, vs, 120_000, "1", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "rvs", "bioportal", false);
      c.setOntologyKind("VSCOL", CatalogStore.KIND_VALUE_SET_COLLECTION);
      // Same raw file_hash "rsup" -> supersededOld is superseded by supersededNew.
      registerRelease(c, supersededOld, 120_000, "1", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "rsup", "bioportal", false);
      registerRelease(c, supersededNew, 120_000, "1", "2024-01-01T00:00:00Z", "2024-01-05T00:00:00Z", "rsup", "bioportal", true);
      registerRelease(c, healthy, 120_000, "1", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "rg", "bioportal", false);
    }

    // Now mutate normalized content of `mutated` AFTER registration.
    try (SnapshotStore db = SnapshotStore.openFile(mutated.file().toString())) {
      db.addConcept(OBO + "CASE_TAMPERED", "Tampered concept");
      db.materialize();
    }

    // Verify each diagnostic status and repair refusal.
    assertEquals(IndexStatus.NORMALIZED_HASH_MISMATCH,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "CASE", mutated.versionId(), ExpectedIdentity.NONE)
            .releases().get(0).status());
    assertEquals("refused", SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "CASE", mutated.versionId(),
        new ExpectedIdentity(SnapshotLabelIndex.hash(mutated.file()), null, null, null), true, false).outcome());

    assertEquals(IndexStatus.UNSUPPORTED_LABEL_PROFILE,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "CASE", noLabels.versionId(), ExpectedIdentity.NONE)
            .releases().get(0).status());
    assertEquals("refused", SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "CASE", noLabels.versionId(),
        new ExpectedIdentity(SnapshotLabelIndex.hash(noLabels.file()), null, null, null), true, false).outcome());

    byte[] embeddedBytes = Files.readAllBytes(embedded.file());
    assertEquals(IndexStatus.EMBEDDED_VERIFIED,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "CASE", embedded.versionId(), ExpectedIdentity.NONE)
            .releases().get(0).status());
    assertEquals("refused", SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "CASE", embedded.versionId(),
        new ExpectedIdentity(SnapshotLabelIndex.hash(embedded.file()), null, null, null), true, false).outcome());
    assertArrayEquals(embeddedBytes, Files.readAllBytes(embedded.file()));

    // Invalidated embedded index falls through to companion and CAN be repaired!
    ReleaseInspection invEmbInspect = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "CASE", invEmbedded.versionId(), ExpectedIdentity.NONE).releases().get(0);
    assertEquals("invalidated", invEmbInspect.embeddedIndexState());
    assertEquals(IndexStatus.MISSING_PAIR, invEmbInspect.status());
    RepairResult invEmbRepair = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "CASE", invEmbedded.versionId(),
        new ExpectedIdentity(invEmbInspect.sourceSha256(), null, null, null), true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, invEmbRepair.exitCode());
    try (SnapshotStore reader = SnapshotStore.openForRead(invEmbedded.file().toString())) {
      assertTrue(reader.hasLabelIndex());
      assertEquals(List.of(OBO + "CASE_000100"),
          reader.searchByLabel("Malady", false, 5).stream().map(SnapshotStore.Concept::iri).toList());
    }

    // Missing and corrupt snapshots are inaccessible_snapshot.
    assertEquals(IndexStatus.INACCESSIBLE_SNAPSHOT,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "CASE", "missing-v", ExpectedIdentity.NONE)
            .releases().get(0).status());
    assertEquals(IndexStatus.INACCESSIBLE_SNAPSHOT,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "CASE", "corrupt-v", ExpectedIdentity.NONE)
            .releases().get(0).status());

    // Value-set collection refused even with allowIneligible=true.
    assertEquals("refused", SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "VSCOL", vs.versionId(),
        new ExpectedIdentity(SnapshotLabelIndex.hash(vs.file()), null, null, null), true, true).outcome());

    // Superseded pin refused by default, allowed with allowIneligible=true.
    String supSha = SnapshotLabelIndex.hash(supersededOld.file());
    assertEquals("refused", SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "SUP", supersededOld.versionId(),
        new ExpectedIdentity(supSha, null, null, null), true, false).outcome());
    RepairResult supRepaired = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "SUP", supersededOld.versionId(),
        new ExpectedIdentity(supSha, null, null, null), true, true);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, supRepaired.exitCode());

    // Fault isolation: inventory over CASE + GOOD inspects all eligible releases without aborting on bad ones!
    InspectionReport inv = SnapshotLabelIndexMaintenance.inspectInventory(
        catalogPath, List.of("CASE", "GOOD"), 50, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, inv.exitCode());
    assertTrue(inv.releases().stream().anyMatch(r -> "GOOD".equals(r.acronym()) && r.status() == IndexStatus.HEALTHY_COMPANION));
    assertTrue(inv.releases().stream().anyMatch(r -> "missing-v".equals(r.versionId()) && r.status() == IndexStatus.INACCESSIBLE_SNAPSHOT));
    assertTrue(inv.releases().stream().anyMatch(r -> "corrupt-v".equals(r.versionId()) && r.status() == IndexStatus.INACCESSIBLE_SNAPSHOT));
  }

  @Test
  void detectsInProgressSidecarsAndCleansOnlyRunOwnedFiles(@TempDir Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");
    FixtureRelease rel = createRichSnapshot(dir, "BUSY", "v1.sqlite", false, false);
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, rel, 120_000, "1.0", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "rb", "bioportal", false);
    }

    // Snapshot -wal sidecar -> in_progress_or_busy (exit 5).
    Path wal = Path.of(rel.file() + "-wal");
    Files.writeString(wal, "active-wal");
    InspectionReport busySnap = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "BUSY", rel.versionId(), ExpectedIdentity.NONE);
    assertEquals(IndexStatus.IN_PROGRESS_OR_BUSY, busySnap.releases().get(0).status());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_BUSY, busySnap.exitCode());
    Files.delete(wal);

    // Companion -journal sidecar -> in_progress_or_busy (exit 5).
    Path companion = SnapshotLabelIndex.fileFor(rel.file());
    Files.createDirectories(companion.getParent());
    Path cmpJournal = Path.of(companion + "-journal");
    Files.writeString(cmpJournal, "hot-journal");
    InspectionReport busyCmp = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "BUSY", rel.versionId(), ExpectedIdentity.NONE);
    assertEquals(IndexStatus.IN_PROGRESS_OR_BUSY, busyCmp.releases().get(0).status());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_BUSY, busyCmp.exitCode());
    Files.delete(cmpJournal);

    // Foreign pre-existing file and leftover staging dir from another run must NOT be deleted by our run.
    Path indexDir = java.util.Objects.requireNonNull(companion.getParent());
    Path foreignFile = indexDir.resolve("operator-note.txt");
    Path foreignStaging = Files.createDirectory(indexDir.resolve(".repair-run-foreign-0000"));
    Files.writeString(foreignFile, "keep me");
    Files.writeString(foreignStaging.resolve("leftover.tmp"), "foreign");

    RepairResult repaired = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "BUSY", rel.versionId(),
        new ExpectedIdentity(SnapshotLabelIndex.hash(rel.file()), null, null, null), true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, repaired.exitCode());
    assertTrue(Files.exists(foreignFile), "repair must never delete unrelated files");
    assertTrue(Files.exists(foreignStaging.resolve("leftover.tmp")), "repair must only clean its own run files");
    assertEquals(0L, Files.size(SnapshotLabelIndexMaintenance.lockFileFor(companion)),
        "the empty per-target lock must keep a stable inode for other writers");
  }

  @Test
  void concurrentReadersStayHealthyDuringRepairAndReopenAdoptsNewCompanion(@TempDir Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");
    FixtureRelease rel = createRichSnapshot(dir, "READ", "v1.sqlite", false, false);
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, rel, 120_000, "1.0", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "rr", "bioportal", false);
    }
    SnapshotLabelIndex.build(rel.file());
    // Enrich metadata to make existing companion stale.
    try (SnapshotStore enrich = SnapshotStore.openFile(rel.file().toString())) {
      enrich.setMeta("enrichment_note", "v1");
    }
    String expectedSha = SnapshotLabelIndex.hash(rel.file());

    SnapshotStore.LabelMatches expectedDisease;
    SnapshotStore.LabelMatches expectedSynonym;
    try (SnapshotStore baseline = SnapshotStore.openForReadWithCompanion(rel.file().toString(), null)) {
      expectedDisease = baseline.searchClassAndBranchLabels("disease", 10, 10);
      expectedSynonym = baseline.searchClassAndBranchLabels("Heart attack", 10, 10);
    }

    AtomicBoolean stop = new AtomicBoolean(false);
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try (SnapshotStore alreadyOpen = SnapshotStore.openForRead(rel.file().toString())) {
      assertFalse(alreadyOpen.hasLabelIndex());
      List<Future<Integer>> readerFutures = new ArrayList<>();
      for (int t = 0; t < 2; t++) {
        readerFutures.add(pool.submit(() -> {
          int ops = 0;
          while (!stop.get()) {
            assertEquals(expectedDisease, alreadyOpen.searchClassAndBranchLabels("disease", 10, 10));
            assertEquals(expectedSynonym, alreadyOpen.searchClassAndBranchLabels("Heart attack", 10, 10));
            ops++;
          }
          return ops;
        }));
      }
      for (int t = 0; t < 2; t++) {
        readerFutures.add(pool.submit(() -> {
          int ops = 0;
          while (!stop.get()) {
            try (SnapshotStore fresh = SnapshotStore.openForRead(rel.file().toString())) {
              assertEquals(expectedDisease, fresh.searchClassAndBranchLabels("disease", 10, 10));
              assertEquals(expectedSynonym, fresh.searchClassAndBranchLabels("Heart attack", 10, 10));
            }
            ops++;
          }
          return ops;
        }));
      }

      RepairResult result = SnapshotLabelIndexMaintenance.repairRelease(
          catalogPath, "READ", rel.versionId(), new ExpectedIdentity(expectedSha, null, null, null), true, false);
      stop.set(true);
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, result.exitCode());
      for (Future<Integer> f : readerFutures) {
        assertTrue(f.get(15, TimeUnit.SECONDS) > 0);
      }
      // Already-open reader still serves accurately via scan (never adopts replaced pair without reopen).
      assertFalse(alreadyOpen.hasLabelIndex());
      assertEquals(expectedDisease, alreadyOpen.searchClassAndBranchLabels("disease", 10, 10));
    } finally {
      stop.set(true);
      pool.shutdownNow();
    }

    // Reopened ordinary reader adopts the newly published verified companion immediately.
    try (SnapshotStore reopened = SnapshotStore.openForRead(rel.file().toString())) {
      assertTrue(reopened.hasLabelIndex());
      assertEquals(expectedDisease, reopened.searchClassAndBranchLabels("disease", 10, 10));
      assertEquals(expectedSynonym, reopened.searchClassAndBranchLabels("Heart attack", 10, 10));
    }
  }

  @Test
  void concurrentTwoWritersDetectContentionInSameJvmAndAcrossProcesses(@TempDir Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");
    FixtureRelease rel = createRichSnapshot(dir, "LOCK", "v1.sqlite", false, false);
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, rel, 120_000, "1.0", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "rl", "bioportal", false);
    }
    String srcSha = SnapshotLabelIndex.hash(rel.file());
    ExpectedIdentity expected = new ExpectedIdentity(srcSha, null, null, null);

    // Part A: Same-JVM concurrent writers synchronized deterministically via latches.
    CountDownLatch writer1HoldingLock = new CountDownLatch(1);
    CountDownLatch allowWriter1Continue = new CountDownLatch(1);
    ExecutorService exec = Executors.newSingleThreadExecutor();
    try {
      Future<RepairResult> writer1 = exec.submit(() -> SnapshotLabelIndexMaintenance.repairRelease(
          catalogPath, "LOCK", rel.versionId(), expected, true, false,
          new RepairHooks() {
            @Override
            public void afterLockAcquired(Path stagingDir) throws IOException {
              writer1HoldingLock.countDown();
              try {
                if (!allowWriter1Continue.await(15, TimeUnit.SECONDS)) {
                  throw new IOException("Timed out waiting in test hook");
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
              }
            }
          }));

      assertTrue(writer1HoldingLock.await(15, TimeUnit.SECONDS));

      // Writer 2 attempts inspection and repair while Writer 1 holds the lock.
      InspectionReport whileLocked = SnapshotLabelIndexMaintenance.inspectRelease(
          catalogPath, "LOCK", rel.versionId(), ExpectedIdentity.NONE);
      assertEquals(IndexStatus.IN_PROGRESS_OR_BUSY, whileLocked.releases().get(0).status());
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_BUSY, whileLocked.exitCode());

      RepairResult writer2 = SnapshotLabelIndexMaintenance.repairRelease(
          catalogPath, "LOCK", rel.versionId(), expected, true, false);
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_BUSY, writer2.exitCode());
      assertFalse(writer2.repaired());

      allowWriter1Continue.countDown();
      RepairResult w1Result = writer1.get(15, TimeUnit.SECONDS);
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, w1Result.exitCode());
      assertTrue(w1Result.repaired());
    } finally {
      allowWriter1Continue.countDown();
      exec.shutdownNow();
    }

    // Part B: Cross-process OS advisory lock contention via real child JVM.
    FixtureRelease rel2 = createRichSnapshot(dir, "LOCK", "v2.sqlite", false, false);
    try (SnapshotStore db = SnapshotStore.openFile(rel2.file().toString())) {
      db.addConcept(OBO + "LOCK_999", "Second locked release");
      db.materialize();
      rel2 = new FixtureRelease("LOCK", db.normalizedContentHash(true), rel2.file(), rel2.relativePath());
    }
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      registerRelease(c, rel2, 120_000, "2.0", "2024-02-01T00:00:00Z", "2024-02-01T00:00:00Z", "rl2", "bioportal", false);
    }
    Path lockPath = SnapshotLabelIndexMaintenance.lockFileFor(SnapshotLabelIndex.fileFor(rel2.file()));
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    Process child = new ProcessBuilder(
        javaBin, "-cp", System.getProperty("java.class.path"),
        CrossProcessLockHolder.class.getName(), lockPath.toString())
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .start();
    try {
      try (BufferedReader br = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
        assertEquals("LOCKED", br.readLine());
      }
      InspectionReport crossInspect = SnapshotLabelIndexMaintenance.inspectRelease(
          catalogPath, "LOCK", rel2.versionId(), ExpectedIdentity.NONE);
      assertEquals(IndexStatus.IN_PROGRESS_OR_BUSY, crossInspect.releases().get(0).status());
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_BUSY, crossInspect.exitCode());

      RepairResult crossRepair = SnapshotLabelIndexMaintenance.repairRelease(
          catalogPath, "LOCK", rel2.versionId(),
          new ExpectedIdentity(SnapshotLabelIndex.hash(rel2.file()), null, null, null), true, false);
      assertEquals(SnapshotLabelIndexMaintenance.EXIT_BUSY, crossRepair.exitCode());
      assertFalse(crossRepair.repaired());
    } finally {
      child.getOutputStream().close();
      assertTrue(child.waitFor(10, TimeUnit.SECONDS));
    }

    // After child JVM releases OS lock, retry succeeds even if the stale lock file remained on disk!
    RepairResult afterRelease = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "LOCK", rel2.versionId(),
        new ExpectedIdentity(SnapshotLabelIndex.hash(rel2.file()), null, null, null), true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, afterRelease.exitCode());
    assertTrue(afterRelease.repaired());
  }

  @Test
  void interruptedBuildAndChangedSourceBeforePromotionLeavePriorPairIntact(@TempDir Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");
    FixtureRelease rel = createRichSnapshot(dir, "INT", "v1.sqlite", false, false);
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, rel, 120_000, "1.0", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "ri", "bioportal", false);
    }
    SnapshotLabelIndex.build(rel.file());
    try (SnapshotStore enrich = SnapshotStore.openFile(rel.file().toString())) {
      enrich.setMeta("backfill", "1");
    }
    Path companion = SnapshotLabelIndex.fileFor(rel.file());
    Path manifest = SnapshotLabelIndex.manifestFor(companion);
    byte[] priorIndexBytes = Files.readAllBytes(companion);
    byte[] priorManifestBytes = Files.readAllBytes(manifest);
    String sha1 = SnapshotLabelIndex.hash(rel.file());

    // 1. Interrupted build (IOException thrown in hook after staging build, before publication).
    assertThrows(IOException.class, () -> SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "INT", rel.versionId(), new ExpectedIdentity(sha1, null, null, null), true, false,
        new RepairHooks() {
          @Override
          public void afterStagingBuilt(Path stagingFile, Path stagingManifest) throws IOException {
            throw new IOException("Simulated crash after staging build");
          }
        }));
    assertArrayEquals(priorIndexBytes, Files.readAllBytes(companion));
    assertArrayEquals(priorManifestBytes, Files.readAllBytes(manifest));
    // Verify staging cleaned up and lock released for reuse.
    try (var entries = Files.list(companion.getParent())) {
      assertEquals(2, entries.filter(p -> !p.equals(SnapshotLabelIndexMaintenance.lockFileFor(companion))).count());
    }

    // 2. Source modified right before promotion -> pre-promotion recheck refuses!
    RepairResult changedBeforePromote = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "INT", rel.versionId(), new ExpectedIdentity(sha1, null, null, null), true, false,
        new RepairHooks() {
          @Override
          public void beforePromotion(Path stagingFile, Path stagingManifest) throws IOException {
            try (SnapshotStore mut = SnapshotStore.openFile(rel.file().toString())) {
              mut.setMeta("concurrent_edit", "2");
            } catch (SQLException e) {
              throw new IOException(e);
            }
          }
        });
    assertEquals("refused_changed_before_promotion", changedBeforePromote.outcome());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_ACTIONABLE, changedBeforePromote.exitCode());
    assertFalse(changedBeforePromote.repaired());
    assertArrayEquals(priorIndexBytes, Files.readAllBytes(companion));
    assertArrayEquals(priorManifestBytes, Files.readAllBytes(manifest));

    // 3. Fresh inspection + retry succeeds cleanly with new source SHA-256!
    String sha2 = SnapshotLabelIndex.hash(rel.file());
    assertNotEquals(sha1, sha2);
    RepairResult retry = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "INT", rel.versionId(), new ExpectedIdentity(sha2, null, null, null), true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, retry.exitCode());
    assertTrue(retry.repaired());
    try (SnapshotStore reader = SnapshotStore.openForRead(rel.file().toString())) {
      assertTrue(reader.hasLabelIndex());
    }
  }

  @Test
  void injectedFailureAtPublicationWindowAndPostVerifyRecoversPriorPairAndAllowsCleanRetry(@TempDir Path dir)
      throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");
    FixtureRelease relWithPrior = createRichSnapshot(dir, "PUB", "with_prior.sqlite", false, false);
    FixtureRelease relNoPrior = createRichSnapshot(dir, "PUB", "no_prior.sqlite", false, false);
    try (SnapshotStore db = SnapshotStore.openFile(relNoPrior.file().toString())) {
      db.addConcept(OBO + "PUB_888", "Distinct release");
      db.materialize();
      relNoPrior = new FixtureRelease("PUB", db.normalizedContentHash(true), relNoPrior.file(), relNoPrior.relativePath());
    }
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, relWithPrior, 120_000, "1.0", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "rp1", "bioportal", false);
      registerRelease(c, relNoPrior, 120_000, "2.0", "2024-02-01T00:00:00Z", "2024-02-01T00:00:00Z", "rp2", "bioportal", false);
    }

    // Prepare stale prior pair for relWithPrior.
    SnapshotLabelIndex.build(relWithPrior.file());
    try (SnapshotStore enrich = SnapshotStore.openFile(relWithPrior.file().toString())) {
      enrich.setMeta("meta_update", "1");
    }
    Path comp1 = SnapshotLabelIndex.fileFor(relWithPrior.file());
    Path sum1 = SnapshotLabelIndex.manifestFor(comp1);
    byte[] priorIndexBytes = Files.readAllBytes(comp1);
    byte[] priorManifestBytes = Files.readAllBytes(sum1);
    String sha1 = SnapshotLabelIndex.hash(relWithPrior.file());

    Path lock = SnapshotLabelIndexMaintenance.lockFileFor(comp1);
    Files.createLink(lock, relWithPrior.file());
    RepairResult aliased = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "PUB", relWithPrior.versionId(), new ExpectedIdentity(sha1, null, null, null), true, false);
    assertEquals("refused", aliased.outcome());
    assertTrue(Files.isSameFile(lock, relWithPrior.file()));
    assertEquals(sha1, SnapshotLabelIndex.hash(relWithPrior.file()));
    Files.delete(lock);

    // 1. Injected fault RIGHT BETWEEN Move 1 (targetIndex) and Move 2 (targetManifest).
    RepairResult midWindowFail = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "PUB", relWithPrior.versionId(), new ExpectedIdentity(sha1, null, null, null), true, false,
        new RepairHooks() {
          @Override
          public void beforeManifestMove(Path targetIndex, Path targetManifest) throws IOException {
            throw new IOException("Injected publication fault between .fts5 and .sha256 moves");
          }
        });
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_REPAIR_FAILED, midWindowFail.exitCode());
    assertEquals("publication_failed", midWindowFail.outcome());
    assertFalse(midWindowFail.repaired());
    assertTrue(midWindowFail.recovered());
    assertEquals("restored_prior_pair", midWindowFail.recoveryStatus());
    assertTrue(midWindowFail.cleanedRunArtifacts());
    assertArrayEquals(priorIndexBytes, Files.readAllBytes(comp1), "prior .fts5 must be restored byte-for-byte");
    assertArrayEquals(priorManifestBytes, Files.readAllBytes(sum1), "prior .sha256 must be restored byte-for-byte");

    // 2. Injected fault AFTER Move 2 before final reader verification (simulating corrupt published companion).
    RepairResult postVerifyFail = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "PUB", relWithPrior.versionId(), new ExpectedIdentity(sha1, null, null, null), true, false,
        new RepairHooks() {
          @Override
          public void afterPublicationBeforeVerify(Path targetIndex, Path targetManifest) throws IOException {
            Files.writeString(targetIndex, "corrupted_after_move");
          }
        });
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_REPAIR_FAILED, postVerifyFail.exitCode());
    assertTrue(postVerifyFail.recovered());
    assertEquals("restored_prior_pair", postVerifyFail.recoveryStatus());
    assertArrayEquals(priorIndexBytes, Files.readAllBytes(comp1));
    assertArrayEquals(priorManifestBytes, Files.readAllBytes(sum1));

    // Losing the catalog after publication must restore both files, even if inspection throws.
    Path saved = dir.resolve("saved-catalog");
    RepairResult unavailable = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "PUB", relWithPrior.versionId(), new ExpectedIdentity(sha1, null, null, null), true, false,
        new RepairHooks() {
          @Override
          public void afterPublicationBeforeVerify(Path targetIndex, Path targetManifest) throws IOException {
            Files.move(catalogPath, saved);
          }
        });
    assertEquals("restored_prior_pair", unavailable.recoveryStatus());
    assertArrayEquals(priorIndexBytes, Files.readAllBytes(comp1));
    assertArrayEquals(priorManifestBytes, Files.readAllBytes(sum1));
    Files.move(saved, catalogPath);

    RepairResult concurrent = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "PUB", relWithPrior.versionId(), new ExpectedIdentity(sha1, null, null, null), true, false,
        new RepairHooks() {
          @Override
          public void beforePromotion(Path stagingFile, Path stagingManifest) throws IOException {
            Files.writeString(sum1, "external change");
          }
        });
    assertEquals("refused_changed_before_promotion", concurrent.outcome());
    assertEquals("external change", Files.readString(sum1));
    Files.write(sum1, priorManifestBytes);

    // 3. Clean retry succeeds and the ordinary reader accepts it.
    RepairResult retry1 = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "PUB", relWithPrior.versionId(), new ExpectedIdentity(sha1, null, null, null), true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, retry1.exitCode());
    assertTrue(retry1.repaired());
    try (SnapshotStore reader = SnapshotStore.openForRead(relWithPrior.file().toString())) {
      assertTrue(reader.hasLabelIndex());
    }

    // 4. Injected fault in publication window when NO prior pair existed removes partial new file cleanly!
    Path comp2 = SnapshotLabelIndex.fileFor(relNoPrior.file());
    Path sum2 = SnapshotLabelIndex.manifestFor(comp2);
    String sha2 = SnapshotLabelIndex.hash(relNoPrior.file());
    RepairResult noPriorFail = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "PUB", relNoPrior.versionId(), new ExpectedIdentity(sha2, null, null, null), true, false,
        new RepairHooks() {
          @Override
          public void beforeManifestMove(Path targetIndex, Path targetManifest) throws IOException {
            throw new IOException("Injected fault with no prior pair");
          }
        });
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_REPAIR_FAILED, noPriorFail.exitCode());
    assertTrue(noPriorFail.recovered());
    assertEquals("removed_partial_new_pair", noPriorFail.recoveryStatus());
    assertFalse(Files.exists(comp2), "partial new .fts5 must be removed on rollback");
    assertFalse(Files.exists(sum2), "partial new .sha256 must not exist");

    // 5. Retry succeeds cleanly.
    RepairResult retry2 = SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "PUB", relNoPrior.versionId(), new ExpectedIdentity(sha2, null, null, null), true, false);
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_OK, retry2.exitCode());
    assertTrue(retry2.repaired());
    try (SnapshotStore reader = SnapshotStore.openForRead(relNoPrior.file().toString())) {
      assertTrue(reader.hasLabelIndex());
    }
  }

  @Test
  void acceptsOlderCompanionWithoutLabelIndexInfoAndDetectsCorruptEmbeddedMalformedLabelAndBrokenCatalog(
      @TempDir Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");

    // 1. Older valid companion without label_index_info table (must remain healthy_companion).
    FixtureRelease legacyComp = addDistinctConcept(createRichSnapshot(dir, "EDGE", "legacy_comp.sqlite", false, false), "LC1");
    // 2. Corrupt embedded index (label_trigram_ready set, but label_trigram is a plain bogus table).
    FixtureRelease corruptEmb = addDistinctConcept(createRichSnapshot(dir, "EDGE", "corrupt_emb.sqlite", false, false), "CE1");
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + corruptEmb.file());
         Statement s = db.createStatement()) {
      s.executeUpdate("CREATE TABLE label_trigram (body TEXT)");
      s.executeUpdate("INSERT OR REPLACE INTO meta(key, value) VALUES ('label_trigram_ready', '1')");
    }
    // 3. Malformed label table (missing value column -> unsupported_label_profile).
    FixtureRelease badLabel = addDistinctConcept(createRichSnapshot(dir, "EDGE", "bad_label.sqlite", false, true), "BL1");
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + badLabel.file());
         Statement s = db.createStatement()) {
      s.executeUpdate("DROP TABLE label");
      s.executeUpdate("CREATE TABLE label (concept_id INTEGER, property TEXT)");
    }
    // 4. Snapshot with inconsistent snapshot_identity in catalog -> uncertain_catalog_binding.
    FixtureRelease badIdentity = addDistinctConcept(createRichSnapshot(dir, "EDGE", "bad_id.sqlite", false, false), "BI1");
    // 5. Snapshot row whose ontology_source row is missing -> uncertain_catalog_binding.
    FixtureRelease orphanSource = addDistinctConcept(createRichSnapshot(dir, "NOSRC", "nosrc.sqlite", false, false), "NS1");

    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
      registerRelease(c, legacyComp, 120_000, "1", "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "rlc", "bioportal", false);
      registerRelease(c, corruptEmb, 120_000, "2", "2024-01-02T00:00:00Z", "2024-01-02T00:00:00Z", "rce", "bioportal", false);
      registerRelease(c, badLabel, 120_000, "3", "2024-01-03T00:00:00Z", "2024-01-03T00:00:00Z", "rbl", "bioportal", false);
      registerRelease(c, badIdentity, 120_000, "4", "2024-01-04T00:00:00Z", "2024-01-04T00:00:00Z", "rbi", "bioportal", false);
      c.recordSnapshotIdentity("EDGE", badIdentity.versionId(),
          new CatalogStore.SnapshotIdentity("Mismatched", "http://purl.obolibrary.org/obo/wrong", "http://purl.obolibrary.org/obo/RIGHT_"));
    }
    // Insert snapshot row without ontology_source using raw SQL (FK off) to simulate broken catalog.
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + catalogPath);
         Statement s = db.createStatement()) {
      s.executeUpdate("PRAGMA foreign_keys=OFF");
      s.executeUpdate("INSERT INTO snapshot (version_id, acronym, declared_version, released_at, ingested_at, "
          + "format, hierarchy_status, class_count, edge_count, file_path, file_hash, license_tier) VALUES ('"
          + orphanSource.versionId() + "','NOSRC','1','2024-01-01','2024-01-01T00:00:00Z','OWL','subsumption',"
          + "120000,5,'" + orphanSource.relativePath() + "','rns','public')");
    }

    // Build standard companion for legacyComp, then drop label_index_info and re-hash manifest as an older build would.
    Path comp = SnapshotLabelIndex.build(legacyComp.file());
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + comp);
         Statement s = db.createStatement()) {
      s.executeUpdate("DROP TABLE label_index_info");
    }
    Files.writeString(SnapshotLabelIndex.manifestFor(comp),
        SnapshotLabelIndex.formatManifest(SnapshotLabelIndex.hash(legacyComp.file()), SnapshotLabelIndex.hash(comp)));

    ReleaseInspection legacyInspect = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "EDGE", legacyComp.versionId(), ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.HEALTHY_COMPANION, legacyInspect.status());
    assertNull(legacyInspect.companionPreferredOnly());

    ReleaseInspection corruptEmbInspect = SnapshotLabelIndexMaintenance.inspectRelease(
        catalogPath, "EDGE", corruptEmb.versionId(), ExpectedIdentity.NONE).releases().get(0);
    assertEquals(IndexStatus.INCOMPATIBLE_EMBEDDED_INDEX, corruptEmbInspect.status());
    assertEquals("refused", SnapshotLabelIndexMaintenance.repairRelease(
        catalogPath, "EDGE", corruptEmb.versionId(),
        new ExpectedIdentity(SnapshotLabelIndex.hash(corruptEmb.file()), null, null, null), true, false).outcome());

    assertEquals(IndexStatus.UNSUPPORTED_LABEL_PROFILE,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "EDGE", badLabel.versionId(), ExpectedIdentity.NONE)
            .releases().get(0).status());

    assertEquals(IndexStatus.UNCERTAIN_CATALOG_BINDING,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "EDGE", badIdentity.versionId(), ExpectedIdentity.NONE)
            .releases().get(0).status());

    assertEquals(IndexStatus.UNCERTAIN_CATALOG_BINDING,
        SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, "NOSRC", orphanSource.versionId(), ExpectedIdentity.NONE)
            .releases().get(0).status());
  }

  private static FixtureRelease historical(Path dir) throws Exception {
    var rel = createRichSnapshot(dir, "HIST", "one.sqlite", false, false);
    try (var db = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      db.initSchema();
      registerRelease(db, rel, 130_000, "one", "2025-01-01T00:00:00Z", "2025-01-01T01:00:00Z",
          "raw", "bioportal", false);
    }
    return rel;
  }

  private static IndexStatus inspect(Path catalog, FixtureRelease release) throws Exception {
    return SnapshotLabelIndexMaintenance.inspectRelease(catalog, release.acronym(), release.versionId(),
        ExpectedIdentity.NONE).releases().get(0).status();
  }

  @Test
  void distinguishesUnreadableSourcesAndNeverBuildsOverThem(@TempDir Path dir) throws Exception {
    var rel = historical(dir);
    Path catalog = dir.resolve("catalog.sqlite");
    byte[] bytes = Files.readAllBytes(rel.file());
    for (String invalid : List.of("", "not sqlite", "DROP TABLE edge", "ALTER TABLE concept RENAME COLUMN iri TO gone",
        "ALTER TABLE relation RENAME COLUMN subject_id TO missing", "DROP TABLE label")) {
      Files.write(rel.file(), bytes);
      if (invalid.isEmpty() || invalid.startsWith("not")) {
        Files.writeString(rel.file(), invalid);
      } else {
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + rel.file()); var sql = db.createStatement()) {
          if (invalid.equals("DROP TABLE label")) {
            sql.execute("INSERT OR REPLACE INTO meta(key,value) VALUES ('" + SnapshotStore.HASH_ALL_NAMES + "','true')");
          }
          sql.execute(invalid);
        }
      }
      assertEquals(invalid.equals("DROP TABLE label") ? IndexStatus.UNSUPPORTED_LABEL_PROFILE
          : IndexStatus.INACCESSIBLE_SNAPSHOT, inspect(catalog, rel), invalid);
      assertEquals(4, SnapshotLabelIndexMaintenance.repairRelease(catalog, rel.acronym(), rel.versionId(),
          ExpectedIdentity.NONE, true, true).exitCode());
      assertFalse(Files.exists(SnapshotLabelIndex.fileFor(rel.file())));
    }
    Files.delete(rel.file());
    Files.createDirectory(rel.file());
    assertEquals(IndexStatus.INACCESSIBLE_SNAPSHOT, inspect(catalog, rel));
    assertThrows(IllegalArgumentException.class,
        () -> SnapshotLabelIndexMaintenance.inspectInventory(catalog, List.of(), 0, true));
    for (Path malformed : List.of(dir, Files.createFile(dir.resolve("empty.db")))) {
      assertThrows(IOException.class, () -> SnapshotLabelIndexMaintenance.inspectInventory(malformed, List.of(), 1, true));
    }
  }

  @Test
  void refusesInvalidCompanionTypesAndUnknownPostingSchemasEvenWithMatchingHashes(@TempDir Path dir)
      throws Exception {
    var rel = historical(dir);
    var catalog = dir.resolve("catalog.sqlite");
    SnapshotLabelIndex.build(rel.file());
    Path index = SnapshotLabelIndex.fileFor(rel.file());
    Path manifest = SnapshotLabelIndex.manifestFor(index);
    byte[] original = Files.readAllBytes(index);
    String sha = SnapshotLabelIndex.hash(rel.file());
    for (String sql : List.of("DROP TABLE label_trigram", "CREATE TABLE unrelated (id INTEGER)",
        "DELETE FROM label_index_info", "DROP TABLE label_index_info",
        "ALTER TABLE label_index_info RENAME COLUMN preferred_only TO unknown")) {
      Files.write(index, original);
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + index); var cmd = db.createStatement()) {
        cmd.execute(sql);
        if (sql.equals("DROP TABLE label_index_info")) {
          cmd.execute("CREATE TABLE label_index_info (id INTEGER, preferred_only INTEGER)");
          cmd.execute("INSERT INTO label_index_info VALUES(2,1)");
        }
      }
      Files.writeString(manifest, SnapshotLabelIndex.formatManifest(sha, SnapshotLabelIndex.hash(index)));
      assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, inspect(catalog, rel), sql);
    }
    Files.write(index, new byte[0]);
    assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, inspect(catalog, rel));
    Files.delete(index);
    Files.createDirectory(index);
    assertEquals(IndexStatus.INCOMPATIBLE_COMPANION, inspect(catalog, rel));
    Files.delete(index);
    Files.write(index, original);
    Files.delete(manifest);
    Files.createDirectory(manifest);
    assertEquals(IndexStatus.INVALID_MANIFEST, inspect(catalog, rel));
    assertEquals(sha, SnapshotLabelIndex.hash(rel.file()));
  }

  @Test
  void validatesIdentityAgainAtEachRepairBoundary(@TempDir Path dir) throws Exception {
    var rel = historical(dir);
    Path catalog = dir.resolve("catalog.sqlite");
    String sha = SnapshotLabelIndex.hash(rel.file());
    var expected = new ExpectedIdentity(sha, null, null, "raw");
    Path sidecar = rel.file().resolveSibling(rel.file().getFileName() + "-journal");
    Path index = SnapshotLabelIndex.fileFor(rel.file());
    for (var missing : List.of(ExpectedIdentity.NONE, new ExpectedIdentity("short", null, null, null))) {
      assertEquals(4, SnapshotLabelIndexMaintenance.repairRelease(
          catalog, rel.acronym(), rel.versionId(), missing, true, false).exitCode());
    }
    for (String point : List.of("lock", "build", "schema", "source", "digest", "sums", "published")) {
      RepairHooks race = new RepairHooks() {
        @Override public void afterLockAcquired(Path stage) throws IOException {
          if (point.equals("lock")) Files.createFile(sidecar);
          if (point.equals("build")) Files.createDirectory(stage.resolve("candidate.fts5"));
        }
        @Override public void afterStagingBuilt(Path file, Path sums) throws IOException {
          if (point.equals("schema")) Files.writeString(file, "damaged");
          if (point.equals("source")) Files.createFile(sidecar);
        }
        @Override public void beforePromotion(Path file, Path sums) throws IOException {
          if (point.equals("digest")) Files.writeString(file, "changed");
          if (point.equals("sums")) Files.writeString(sums, "changed");
        }
        @Override public void afterPublicationBeforeVerify(Path file, Path sums) throws IOException {
          if (point.equals("published")) Files.writeString(rel.file(), "changed", StandardOpenOption.APPEND);
        }
      };
      var result = SnapshotLabelIndexMaintenance.repairRelease(
          catalog, rel.acronym(), rel.versionId(), expected, true, false, race);
      Files.deleteIfExists(sidecar);
      assertEquals(List.of("lock", "source", "digest", "sums").contains(point) ? 4 : 6,
          result.exitCode(), point + " " + result.detail());
      assertFalse(Files.exists(index), point);
      assertFalse(Files.exists(SnapshotLabelIndex.manifestFor(index)), point);
    }
  }
}
