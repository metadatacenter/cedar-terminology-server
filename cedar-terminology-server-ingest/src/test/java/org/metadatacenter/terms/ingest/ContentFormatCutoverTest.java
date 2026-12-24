package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The content-format cutover registers each release identified in the original canonical form again under its
 * identity in the current form, keeps the original, and writes the same mapping however often it runs.
 */
class ContentFormatCutoverTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String EX = "http://example.org/cut#";

  @TempDir Path dir;
  private CatalogStore catalog;
  private Path snapshots;

  @BeforeEach
  void setUp() throws Exception {
    catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
    catalog.initSchema();
    snapshots = dir.resolve("snapshots");
  }

  @AfterEach
  void tearDown() throws Exception {
    catalog.close();
  }

  /**
   * Writes a release identified in {@code format}, registers it and returns its version id. The labels hold the
   * values the original form frames ambiguously: a tab (GAZ), a line feed (TCDO) and a NUL (DUO).
   */
  private String release(String system, String acronym, String label, String format, boolean latest)
      throws Exception {
    Path ontologyDir = IngestJob.ontologyDirectory(snapshots, system, acronym);
    Files.createDirectories(ontologyDir);
    Path temp = Files.createTempFile(ontologyDir, "release-", ".sqlite.tmp");
    String versionId;
    try (SnapshotStore store = SnapshotStore.openFile(temp.toString())) {
      store.initSchema();
      store.addConcept(EX + "root", "Root");
      store.addConcept(EX + "tab", label + "\tplace");
      store.addConcept(EX + "lf", "term\n" + label);
      store.addConcept(EX + "nul", "\u0000");
      store.addEdge(EX + "tab", EX + "root", "rdfs:subClassOf");
      store.addLabels(List.of(new SnapshotStore.LabelRow(EX + "tab", "skos:altLabel", "en", label + "\u0000alt")));
      store.materialize();
      store.selectContentFormat(format);
      versionId = store.normalizedContentHash(true);
    }
    Path file = ontologyDir.resolve(versionId + ".sqlite");
    Files.move(temp, file);
    catalog.upsertOntology(new CatalogStore.OntologyInfo(system, acronym, acronym + " name", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(versionId, acronym, "v-" + label, "2026-01-01",
        "2026-01-02T00:00:00Z", "OWL", "subsumption", 4, 1, dir.relativize(file).toString(),
        IngestJob.sha256(file), "public", system), new CatalogStore.SnapshotProvenance("bioportal", 7, null));
    if (latest) {
      catalog.setTag(system, acronym, CatalogStore.TAG_LATEST, versionId);
    }
    return versionId;
  }

  private ContentFormatCutover.Report run(boolean allReleases, boolean apply, Path mapping) throws Exception {
    return new ContentFormatCutover(catalog, snapshots).run(Set.of(), allReleases, apply, mapping);
  }

  private static Map<String, String> listing(Path root) throws Exception {
    Map<String, String> out = new TreeMap<>();
    try (var files = Files.walk(root)) {
      for (Path f : files.filter(Files::isRegularFile).toList()) {
        out.put(root.relativize(f).toString(), IngestJob.sha256(f));
      }
    }
    return out;
  }

  @Test
  void aDryRunWritesTheMappingAndNothingElse() throws Exception {
    String gaz = release("bioportal", "GAZ", "Gazetteer", SnapshotStore.CONTENT_FORMAT_V1, true);
    String duo = release("obofoundry", "DUO", "Data use", SnapshotStore.CONTENT_FORMAT_V1, true);
    catalog.close();
    Map<String, String> before = listing(dir);
    catalog = CatalogStore.openForRead(dir.resolve("catalog.sqlite").toString());

    Path mapping = dir.resolve("out").resolve("mapping.json");
    ContentFormatCutover.Report report = run(false, false, mapping);
    assertEquals(2, report.considered());
    assertEquals(2, report.converted());
    assertEquals(0, report.latestMoved());
    assertEquals(0, report.failed());
    assertTrue(!report.applied());
    catalog.close();
    Map<String, String> after = listing(dir);
    after.remove("out/mapping.json");
    assertEquals(before, after, "the catalog and every snapshot are untouched");
    catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());

    JsonNode json = JSON.readTree(mapping.toFile());
    assertEquals(ContentFormatCutover.MAPPING_FORMAT, json.path("format").asText());
    assertEquals(SnapshotStore.CONTENT_FORMAT_V1, json.path("fromFormat").asText());
    assertEquals(SnapshotStore.CONTENT_FORMAT_V2, json.path("toFormat").asText());
    JsonNode first = json.path("entries").get(0);
    assertEquals("bioportal", first.path("sourceSystem").asText());
    assertEquals("GAZ", first.path("acronym").asText());
    assertEquals(gaz, first.path("oldVersionId").asText());
    assertEquals("v-Gazetteer", first.path("declaredVersion").asText());
    assertEquals(duo, json.path("entries").get(1).path("oldVersionId").asText());
    assertNotEquals(gaz, first.path("newVersionId").asText());
  }

  @Test
  void anApplyingRunRegistersVerifiedCopiesMovesLatestAndKeepsEveryOriginal() throws Exception {
    String older = release("bioportal", "TCDO", "Older", SnapshotStore.CONTENT_FORMAT_V1, false);
    String latest = release("bioportal", "TCDO", "Latest", SnapshotStore.CONTENT_FORMAT_V1, true);
    catalog.recordSnapshotIdentity("bioportal", "TCDO", latest,
        new CatalogStore.SnapshotIdentity("TCDO as published", "http://example.org/tcdo", "TCDO"));
    String latestFileHash = catalog.resolveVersion("bioportal", "TCDO", latest).orElseThrow().fileHash();
    Path dryMapping = dir.resolve("dry.json");
    run(false, false, dryMapping);

    Path mapping = dir.resolve("mapping.json");
    ContentFormatCutover.Report report = run(false, true, mapping);
    assertEquals(1, report.considered(), "only the release latest names");
    assertEquals(1, report.converted());
    assertEquals(1, report.latestMoved());
    assertEquals(0, report.failed());
    assertArrayEquals(Files.readAllBytes(dryMapping), Files.readAllBytes(mapping), "the dry run planned exactly this");

    ContentFormatCutover.Entry entry = report.mapping().get(0);
    assertEquals(latest, entry.oldVersionId());
    assertEquals(latestFileHash, entry.fileHash());
    CatalogStore.SnapshotInfo copy = catalog.resolveLatest("bioportal", "TCDO").orElseThrow();
    assertEquals(entry.newVersionId(), copy.versionId());
    assertEquals(latestFileHash, copy.fileHash());
    var moves = catalog.tagHistory(SourceKey.bioPortal("TCDO"), CatalogStore.TAG_LATEST);
    assertEquals(2, moves.size(), "the fixture's activation, then the cutover's move");
    assertEquals(latest, moves.get(1).previousVersionId());
    assertEquals(copy.versionId(), moves.get(1).versionId());
    assertEquals("content-format-cutover", moves.get(1).reason());
    assertEquals("v-Latest", copy.declaredVersion());
    assertEquals(7, catalog.snapshotProvenance(copy.versionId(), "bioportal", "TCDO").orElseThrow().submissionId());
    try (SnapshotStore s = SnapshotStore.openForRead(dir.resolve(copy.requireFilePath()).toString())) {
      assertEquals(SnapshotStore.CONTENT_FORMAT_V2, s.contentFormat());
      assertEquals(copy.versionId(), s.normalizedContentHash(true));
      assertEquals(latest, s.normalizedContentHashV1(true), "the same content");
      assertEquals(latest, s.getMeta(ContentFormatCutover.META_FROM).orElseThrow());
    }
    // The original still resolves, from a file nobody rewrote, as does the release latest never named.
    CatalogStore.SnapshotInfo original = catalog.resolveVersion("bioportal", "TCDO", latest).orElseThrow();
    assertEquals(latestFileHash, IngestJob.sha256(dir.resolve(original.requireFilePath())));
    assertTrue(catalog.resolveVersion("bioportal", "TCDO", older).isPresent());
    assertEquals(3, catalog.listSnapshots("bioportal", "TCDO").size());
    // A pin of either version names the ontology the original pin named.
    assertEquals(catalog.snapshotIdentity("bioportal", "TCDO", latest),
        catalog.snapshotIdentity("bioportal", "TCDO", copy.versionId()));
    assertEquals(ContentFormatCutover.EVENT_KIND, catalog.ingestHistory("bioportal", "TCDO").stream()
        .filter(e -> copy.versionId().equals(e.versionId())).findFirst().orElseThrow().kind());
  }

  @Test
  void aSecondRunChangesNothingAndWritesTheSameMapping() throws Exception {
    release("bioportal", "GAZ", "Gazetteer", SnapshotStore.CONTENT_FORMAT_V1, false);
    release("bioportal", "GAZ", "Gazetteer two", SnapshotStore.CONTENT_FORMAT_V1, true);
    release("bioportal", "DUO", "Data use", SnapshotStore.CONTENT_FORMAT_V1, true);
    Path first = dir.resolve("first.json");
    ContentFormatCutover.Report applied = run(true, true, first);
    assertEquals(3, applied.converted());
    assertEquals(2, applied.latestMoved());
    catalog.close();
    Map<String, String> before = listing(dir);
    catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());

    for (boolean allReleases : List.of(true, false)) {
      Path again = dir.resolve("again-" + allReleases + ".json");
      ContentFormatCutover.Report rerun = run(allReleases, true, again);
      assertEquals(0, rerun.converted(), String.valueOf(allReleases));
      assertEquals(0, rerun.latestMoved());
      assertEquals(0, rerun.failed());
      assertEquals(allReleases ? 6 : 2, rerun.considered());
      if (allReleases) {
        assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(again), "every release, mapped as before");
      } else {
        assertEquals(2, rerun.mapping().size(), "the releases latest names, rebuilt from their copies");
        assertTrue(applied.mapping().containsAll(rerun.mapping()));
      }
    }
    catalog.close();
    Map<String, String> after = listing(dir);
    after.keySet().removeIf(k -> k.startsWith("again-"));
    assertEquals(before, after, "no catalog row, tag or file changed");
    catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
  }

  @Test
  void aReleaseMintedInTheCurrentFormIsLeftAloneAndAStaleOneIsRefused() throws Exception {
    release("bioportal", "NEW", "New", SnapshotStore.CONTENT_FORMAT_V2, true);
    String stale = release("bioportal", "BAD", "Bad", SnapshotStore.CONTENT_FORMAT_V1, true);
    // The stored file no longer hashes to the identity it is served under.
    Path file = dir.resolve(catalog.resolveVersion("bioportal", "BAD", stale).orElseThrow().requireFilePath());
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.addConcept(EX + "extra", "Extra");
      s.materialize();
    }
    ContentFormatCutover.Report report = run(false, true, dir.resolve("mapping.json"));
    assertEquals(1, report.alreadyCurrent());
    assertEquals(1, report.failed());
    assertEquals(0, report.converted());
    assertTrue(report.mapping().isEmpty());
    assertEquals(stale, catalog.resolveLatest("bioportal", "BAD").orElseThrow().versionId());
    assertEquals(1, catalog.listSnapshots("bioportal", "BAD").size());
  }

  @Test
  void aReleaseAnIngestMintedAgainInTheCurrentFormIsPairedWithThatSnapshotAndNotCopied() throws Exception {
    // A re-ingest of an unchanged download, run before the cutover, registers the same content in the current form
    // with the same download fileHash and moves latest to it.
    String original = releaseIn(catalog, dir, snapshots, "bioportal", "GAZ", "Gazetteer", "v-Gazetteer",
        "2026-01-01", "2026-01-02T00:00:00Z", "fh-gaz-unchanged", SnapshotStore.CONTENT_FORMAT_V1, true);
    String reingested = releaseIn(catalog, dir, snapshots, "bioportal", "GAZ", "Gazetteer", "v-Gazetteer",
        "2026-01-01", "2026-01-02T00:00:00Z", "fh-gaz-unchanged", SnapshotStore.CONTENT_FORMAT_V2, true);
    Path first = dir.resolve("first.json");
    ContentFormatCutover.Report report = run(true, true, first);
    assertEquals(2, report.considered());
    assertEquals(1, report.alreadyCurrent(), "the re-ingested snapshot");
    assertEquals(1, report.reused(), "the original, paired with it");
    assertEquals(0, report.converted());
    assertEquals(0, report.latestMoved());
    assertEquals(0, report.failed());
    assertEquals(List.of(new ContentFormatCutover.Entry("bioportal", "GAZ", original, reingested,
        catalog.resolveVersion("bioportal", "GAZ", original).orElseThrow().fileHash(), "v-Gazetteer")),
        report.mapping());
    assertEquals(2, catalog.listSnapshots("bioportal", "GAZ").size(), "no copy was registered");
    Path again = dir.resolve("again.json");
    run(true, true, again);
    assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(again));

    // Once that snapshot no longer holds the content its identity names, it pairs with nothing.
    Path file = dir.resolve(catalog.resolveVersion("bioportal", "GAZ", reingested).orElseThrow().requireFilePath());
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.addConcept(EX + "extra", "Extra");
      s.materialize();
    }
    ContentFormatCutover.Report refused = run(true, true, dir.resolve("refused.json"));
    assertEquals(2, refused.failed(), "both the corrupted v2 snapshot and the v1 release pairing with it must fail");
    assertEquals(0, refused.alreadyCurrent());
    assertTrue(refused.mapping().isEmpty());
    assertEquals(2, catalog.listSnapshots("bioportal", "GAZ").size());
  }

  @Test
  void theMappingRecordsANullDeclaredVersionAsNull() throws Exception {
    Path mapping = dir.resolve("m.json");
    ContentFormatCutover.writeMapping(List.of(
        new ContentFormatCutover.Entry("b", "Z", "2", "y", "h", null),
        new ContentFormatCutover.Entry("a", "Z", "1", "x", "h", "1.0")), mapping);
    JsonNode json = JSON.readTree(mapping.toFile());
    assertEquals("a", json.path("entries").get(0).path("sourceSystem").asText(), "sorted");
    assertTrue(json.path("entries").get(1).path("declaredVersion").isNull());
  }

  @Test
  void damagedNotationMapFailsInDryApplyAndRepeatWithoutMovingLatestOrRegisteringCopy() throws Exception {
    String id = release("bioportal", "DMG", "Damaged", SnapshotStore.CONTENT_FORMAT_V1, true);
    Path file = dir.resolve(catalog.resolveVersion("bioportal", "DMG", id).orElseThrow().requireFilePath());
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.replaceNotations(List.of(new SnapshotStore.NotationRow(EX + "tab", "skos:notation", "A")),
          "captured", null, "2025");
    }
    try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
         var st = conn.createStatement()) {
      st.executeUpdate("UPDATE notation SET value = 'B'");
    }

    for (boolean allReleases : List.of(false, true)) {
      for (String mode : List.of("dry", "apply", "repeat")) {
        boolean apply = !"dry".equals(mode);
        ContentFormatCutover.Report report = run(allReleases, apply, dir.resolve("dmg-" + allReleases + "-" + mode + ".json"));
        assertEquals(1, report.failed(), allReleases + "/" + mode);
        assertEquals(0, report.converted(), allReleases + "/" + mode);
        assertEquals(0, report.reused(), allReleases + "/" + mode);
        assertEquals(0, report.latestMoved(), allReleases + "/" + mode);
        assertTrue(report.mapping().isEmpty(), allReleases + "/" + mode);
        assertEquals(id, catalog.resolveLatest("bioportal", "DMG").orElseThrow().versionId(), allReleases + "/" + mode);
        assertEquals(1, catalog.listSnapshots("bioportal", "DMG").size(), allReleases + "/" + mode);
      }
    }
  }

  @Test
  void corruptReusedCopyWithMatchingOriginMetaIsRefusedInDryApplyAndRepeat() throws Exception {
    String older = release("bioportal", "REUSE", "Older", SnapshotStore.CONTENT_FORMAT_V1, false);
    String latest = release("bioportal", "REUSE", "Latest", SnapshotStore.CONTENT_FORMAT_V1, true);
    ContentFormatCutover.Report first = run(true, true, dir.resolve("first.json"));
    assertEquals(2, first.converted());
    String copyId = first.mapping().stream()
        .filter(e -> latest.equals(e.oldVersionId())).findFirst().orElseThrow().newVersionId();
    // Roll latest back to original and corrupt the registered v2 copy while preserving its META_FROM metadata.
    catalog.setTag("bioportal", "REUSE", CatalogStore.TAG_LATEST, latest);
    Path copyFile = dir.resolve(catalog.resolveVersion("bioportal", "REUSE", copyId).orElseThrow().requireFilePath());
    try (SnapshotStore s = SnapshotStore.openFile(copyFile.toString())) {
      s.replaceNotations(List.of(new SnapshotStore.NotationRow(EX + "tab", "skos:notation", "A")),
          "captured", null, "2025");
    }
    try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + copyFile);
         var st = conn.createStatement()) {
      st.executeUpdate("UPDATE notation SET value = 'CORRUPT'");
    }

    for (boolean allReleases : List.of(false, true)) {
      for (boolean apply : List.of(false, true)) {
        ContentFormatCutover.Report report = run(allReleases, apply, dir.resolve("corrupt-" + allReleases + "-" + apply + ".json"));
        assertTrue(report.failed() >= 1, "damaged copy must fail: " + allReleases + "/" + apply);
        assertEquals(0, report.latestMoved(), "must not move latest to damaged copy");
        assertEquals(latest, catalog.resolveLatest("bioportal", "REUSE").orElseThrow().versionId());
        assertTrue(report.mapping().stream().noneMatch(e -> latest.equals(e.oldVersionId())),
            "damaged copy must not appear in mapping");
      }
    }
    assertTrue(catalog.resolveVersion("bioportal", "REUSE", older).isPresent());
  }

  @Test
  void interruptedApplyRecoversValidUnregisteredTargetAndRefusesCorruptTarget() throws Exception {
    String goodId = release("bioportal", "REC", "Recover", SnapshotStore.CONTENT_FORMAT_V1, true);
    ContentFormatCutover.Report plan = run(false, false, dir.resolve("plan.json"));
    String targetId = plan.mapping().get(0).newVersionId();
    Path origFile = dir.resolve(catalog.resolveVersion("bioportal", "REC", goodId).orElseThrow().requireFilePath());
    Path targetFile = origFile.getParent().resolve(targetId + ".sqlite");

    // 1. Corrupt file sitting at the target path from a broken attempt must be refused without touching catalog.
    Files.writeString(targetFile, "not a sqlite database");
    assertEquals(1, run(false, false, dir.resolve("corrupt-dry.json")).failed());
    ContentFormatCutover.Report bad = run(false, true, dir.resolve("bad-target.json"));
    assertEquals(1, bad.failed());
    assertEquals(0, bad.converted());
    assertEquals(0, bad.latestMoved());
    assertTrue(bad.mapping().isEmpty());
    assertEquals(goodId, catalog.resolveLatest("bioportal", "REC").orElseThrow().versionId());
    assertEquals(1, catalog.listSnapshots("bioportal", "REC").size());

    // 2. Valid pre-moved file sitting at target (interrupted right before catalog commit) recovers cleanly.
    Files.copy(origFile, targetFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    try (SnapshotStore s = SnapshotStore.openFile(targetFile.toString())) {
      s.selectContentFormat(SnapshotStore.CONTENT_FORMAT_V2);
      s.setMeta(ContentFormatCutover.META_FROM, goodId);
    }
    ContentFormatCutover.Report recovered = run(false, true, dir.resolve("recovered.json"));
    assertEquals(0, recovered.failed());
    assertEquals(1, recovered.converted());
    assertEquals(1, recovered.latestMoved());
    assertEquals(targetId, catalog.resolveLatest("bioportal", "REC").orElseThrow().versionId());
    assertEquals(2, catalog.listSnapshots("bioportal", "REC").size());
  }

  @Test
  void preservesHistoricalAsOfOrderingEffectiveDateAndAvoidsDoubleCountingAcrossBothOrders() throws Exception {
    for (boolean latestFirst : List.of(true, false)) {
      Path sub = Files.createTempDirectory(dir, latestFirst ? "latest-first-" : "all-first-");
      Path subSnaps = sub.resolve("snapshots");
      try (CatalogStore cat = CatalogStore.openFile(sub.resolve("catalog.sqlite").toString())) {
        cat.initSchema();
        // Two releases with the same released_at and different ingested_at (mirroring BFO/DUO/TCDO).
        String olderRep = releaseIn(cat, sub, subSnaps, "bioportal", "HIST", "OlderRep", "0.05",
            "2021-05-30T00:00:00Z", "2026-08-16T00:00:00Z", "fh-hist-1", SnapshotStore.CONTENT_FORMAT_V1, false);
        String newerRep = releaseIn(cat, sub, subSnaps, "bioportal", "HIST", "NewerRep", "0.05",
            "2021-05-30T00:00:00Z", "2026-12-13T00:00:00Z", "fh-hist-2", SnapshotStore.CONTENT_FORMAT_V1, true);

        // Undated release whose effectiveDate comes from ingested_at, plus a historical event alias.
        String undated = releaseIn(cat, sub, subSnaps, "bioportal", "UND", "Undated", "1.0",
            null, "2025-01-01T00:00:00Z", "fh-und-1", SnapshotStore.CONTENT_FORMAT_V1, true);
        cat.recordIngestEvent(new CatalogStore.IngestEvent("e-alias", "UND", undated, "ingest", "succeeded",
            "bioportal", 2, "alias-v1", null, null, "2025-02-01T00:00:00Z", null, "2025-02-01T00:00:00Z",
            null, "fh-und-1", null, "bioportal"));

        ContentFormatCutover cutover = new ContentFormatCutover(cat, subSnaps);
        ContentFormatCutover.Report allReport;
        if (latestFirst) {
          cutover.run(Set.of(), false, true, sub.resolve("step1.json"));
          Thread.sleep(25);
          allReport = cutover.run(Set.of(), true, true, sub.resolve("step2.json"));
        } else {
          allReport = cutover.run(Set.of(), true, true, sub.resolve("step1.json"));
          Thread.sleep(25);
          cutover.run(Set.of(), false, true, sub.resolve("step2.json"));
        }
        assertEquals(0, allReport.failed());
        Map<String, String> oldByNew = new TreeMap<>();
        String newerV2 = null;
        String undatedV2 = null;
        for (ContentFormatCutover.Entry e : allReport.mapping()) {
          oldByNew.put(e.newVersionId(), e.oldVersionId());
          if (newerRep.equals(e.oldVersionId())) newerV2 = e.newVersionId();
          if (undated.equals(e.oldVersionId())) undatedV2 = e.newVersionId();
        }
        assertTrue(newerV2 != null && undatedV2 != null);

        // 1. CatalogStore.resolveAsOfDate selects newerRep's v2 copy in BOTH orders (never olderRep!).
        var asOf = cat.resolveAsOfDate("bioportal", "HIST", "2021-05-30").orElseThrow();
        assertEquals(newerV2, asOf.versionId(), "latestFirst=" + latestFirst);
        assertEquals("2026-12-13T00:00:00Z", asOf.ingestedAt(), "ingested_at preserved");

        // 2. Raw compare.py SQL also selects newerRep (or its v2 copy), never olderRep!
        try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + sub.resolve("catalog.sqlite"));
             var ps = conn.prepareStatement("SELECT version_id FROM snapshot WHERE source_system='bioportal' "
                 + "AND acronym='HIST' AND substr(released_at,1,10)<='2021-05-30' "
                 + "ORDER BY released_at DESC, ingested_at DESC, version_id DESC LIMIT 1");
             var rs = ps.executeQuery()) {
          assertTrue(rs.next());
          String rawPicked = rs.getString(1);
          assertEquals(newerRep, oldByNew.getOrDefault(rawPicked, rawPicked),
              "compare.py SQL must resolve to newerRep in order latestFirst=" + latestFirst);
        }

        // 3. Undated effectiveDate is preserved (2025-01-01), conversion time stored separately in meta.
        var undLatest = cat.resolveLatest("bioportal", "UND").orElseThrow();
        assertEquals(undatedV2, undLatest.versionId());
        assertEquals("2025-01-01", undLatest.effectiveDate(), "undated effectiveDate must not move to cutover day");
        assertEquals("2025-01-01T00:00:00Z", undLatest.ingestedAt());
        try (SnapshotStore s = SnapshotStore.openForRead(sub.resolve(undLatest.requireFilePath()).toString())) {
          assertTrue(s.getMeta(ContentFormatCutover.META_CUTOVER_AT).isPresent());
        }

        // 4. Cutover does not double-count the same release in current listing or declared-version resolution.
        var currentUnd = cat.listCurrentSnapshots("bioportal", "UND");
        assertEquals(1, currentUnd.size(), "v1 and its v2 cutover copy count as one logical release");
        assertEquals(undatedV2, currentUnd.get(0).versionId());

        var declaredUnd = cat.resolveRelease("bioportal", "UND",
            new org.metadatacenter.terms.store.ReleaseSelector.Declared("1.0")).orElseThrow();
        assertEquals(1, declaredUnd.candidates(), "declared version must not become ambiguous after cutover");
        assertEquals(undatedV2, declaredUnd.snapshot().versionId());

        var aliasUnd = cat.resolveRelease("bioportal", "UND",
            new org.metadatacenter.terms.store.ReleaseSelector.Declared("alias-v1")).orElseThrow();
        assertEquals(1, aliasUnd.candidates(), "event alias on v1 stays discoverable without double counting");
        assertEquals(undatedV2, aliasUnd.snapshot().versionId());
        assertTrue(cat.resolveVersion("bioportal", "HIST", olderRep).isPresent());
      }
    }
  }

  @Test
  void separatesFormatEquivalentsFromWorkstationFileIrisAndReingestedIdentifierChanges() throws Exception {
    release("bioportal", "CLEAN", "Clean", SnapshotStore.CONTENT_FORMAT_V1, true);

    // COGAT-like v1 snapshot with workstation file:/Users/... IRIs
    Path cogatDir = IngestJob.ontologyDirectory(snapshots, "bioportal", "COGAT");
    Files.createDirectories(cogatDir);
    Path cogatV1File = cogatDir.resolve("cogat-v1.sqlite");
    String cogatV1;
    try (SnapshotStore s = SnapshotStore.openFile(cogatV1File.toString())) {
      s.initSchema();
      s.addConcept("file:/Users/dev/tmp/cogat.owl#C1", "Concept One");
      s.materialize();
      s.selectContentFormat(SnapshotStore.CONTENT_FORMAT_V1);
      cogatV1 = s.normalizedContentHash(true);
    }
    catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "COGAT", "Cognitive Atlas", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(cogatV1, "COGAT", "8", "2020-01-01",
        "2025-01-01T00:00:00Z", "OWL", "flat", 1, 0, dir.relativize(cogatV1File).toString(),
        "cogat-raw-hash", "public", "bioportal"));
    catalog.setTag("bioportal", "COGAT", CatalogStore.TAG_LATEST, cogatV1);

    // Before re-ingest: CLEAN is format_equivalent; COGAT is review_required (workstation_file_iris).
    Path beforeMap = dir.resolve("before.json");
    ContentFormatCutover.Report before = run(true, false, beforeMap);
    var cleanEntry = before.mapping().stream().filter(e -> "CLEAN".equals(e.acronym())).findFirst().orElseThrow();
    assertEquals(ContentFormatCutover.POLICY_FORMAT_EQUIVALENT, cleanEntry.rewritePolicy());
    assertEquals(0L, cleanEntry.workstationFileIris());
    assertTrue(cleanEntry.reviewReason() == null && cleanEntry.reingestedVersionId() == null);

    var cogatBefore = before.mapping().stream().filter(e -> "COGAT".equals(e.acronym())).findFirst().orElseThrow();
    assertEquals(ContentFormatCutover.POLICY_REVIEW_REQUIRED, cogatBefore.rewritePolicy());
    assertEquals("workstation_file_iris", cogatBefore.reviewReason());
    assertEquals(1L, cogatBefore.workstationFileIris());

    run(true, true, dir.resolve("initial.json"));
    assertEquals(1, verificationCount("COGAT"));
    assertEquals(1, verificationCount("CLEAN"));

    // After re-ingest of COGAT sub 8 under deterministic BioPortal repository base (file:/srv/ncbo/repository/...):
    Path cogatReingestFile = cogatDir.resolve("cogat-reingest.sqlite");
    String cogatReingestV2;
    try (SnapshotStore s = SnapshotStore.openFile(cogatReingestFile.toString())) {
      s.initSchema();
      s.addConcept("file:/srv/ncbo/repository/COGAT/8/cogat.owl#C1", "Concept One");
      s.materialize();
      s.selectContentFormat(SnapshotStore.CONTENT_FORMAT_V2);
      cogatReingestV2 = s.normalizedContentHash(true);
    }
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(cogatReingestV2, "COGAT", "8", "2020-01-01",
        "2026-12-20T00:00:00Z", "OWL", "flat", 1, 0, dir.relativize(cogatReingestFile).toString(),
        "cogat-raw-hash", "public", "bioportal"));
    catalog.setTag("bioportal", "COGAT", CatalogStore.TAG_LATEST, cogatReingestV2);

    assertEquals(0, verificationCount("COGAT"), "Re-ingest requires fresh classification");
    assertEquals(1, verificationCount("CLEAN"));
    Path afterMap = dir.resolve("after.json");
    ContentFormatCutover.Report after = run(true, true, afterMap);
    assertEquals(1, verificationCount("COGAT"));
    var cogatAfter = after.mapping().stream().filter(e -> "COGAT".equals(e.acronym())).findFirst().orElseThrow();
    assertEquals(ContentFormatCutover.POLICY_REVIEW_REQUIRED, cogatAfter.rewritePolicy());
    assertEquals("workstation_file_iris_and_reingested_release", cogatAfter.reviewReason());
    assertEquals(1L, cogatAfter.workstationFileIris());
    assertEquals(cogatReingestV2, cogatAfter.reingestedVersionId());
    assertEquals(cogatReingestV2, catalog.resolveLatest("bioportal", "COGAT").orElseThrow().versionId(),
        "latest must stay on the clean re-ingested release");

    JsonNode json = JSON.readTree(afterMap.toFile());
    JsonNode cogatNode = null;
    for (JsonNode n : json.path("entries")) {
      if ("COGAT".equals(n.path("acronym").asText())) cogatNode = n;
    }
    assertTrue(cogatNode != null);
    assertEquals(ContentFormatCutover.POLICY_REVIEW_REQUIRED, cogatNode.path("rewritePolicy").asText());
    assertEquals(cogatReingestV2, cogatNode.path("reingestedVersionId").asText());
  }

  @Test
  void reusedDestinationWithDifferentFileHashOrNotationMapIsMarkedReviewRequired() throws Exception {
    String v1 = releaseIn(catalog, dir, snapshots, "bioportal", "REMAP", "Same", "1.0",
        "2025-01-01", "2025-01-02T00:00:00Z", "fh-orig", SnapshotStore.CONTENT_FORMAT_V1, false);
    String v2 = releaseIn(catalog, dir, snapshots, "bioportal", "REMAP", "Same", "1.0",
        "2025-01-01", "2025-01-03T00:00:00Z", "fh-different-download", SnapshotStore.CONTENT_FORMAT_V2, true);
    // Give the reused v2 snapshot a captured notation map that v1 lacks.
    Path v2File = dir.resolve(catalog.resolveVersion("bioportal", "REMAP", v2).orElseThrow().requireFilePath());
    try (SnapshotStore s = SnapshotStore.openFile(v2File.toString())) {
      s.replaceNotations(List.of(new SnapshotStore.NotationRow(EX + "tab", "skos:notation", "CODE-1")),
          "captured", null, "2025");
    }

    ContentFormatCutover.Report report = run(true, true, dir.resolve("reused-diff.json"));
    assertEquals(0, report.failed());
    assertEquals(1, report.reused());
    assertEquals(1, report.mapping().size());
    ContentFormatCutover.Entry entry = report.mapping().get(0);
    assertEquals(v1, entry.oldVersionId());
    assertEquals(v2, entry.newVersionId());
    assertEquals(ContentFormatCutover.POLICY_REVIEW_REQUIRED, entry.rewritePolicy());
    assertEquals("reused_destination_differs", entry.reviewReason());
    assertEquals(0, report.latestMoved(), "a changed map needs review before tag promotion");
    assertEquals(report.mapping(), run(false, true, dir.resolve("again.json")).mapping());
  }

  private String releaseIn(CatalogStore cat, Path baseDir, Path snapsRoot, String system, String acronym,
                           String label, String declared, String releasedAt, String ingestedAt,
                           String fileHash, String format, boolean latest) throws Exception {
    Path ontologyDir = IngestJob.ontologyDirectory(snapsRoot, system, acronym);
    Files.createDirectories(ontologyDir);
    Path temp = Files.createTempFile(ontologyDir, "release-", ".sqlite.tmp");
    String versionId;
    try (SnapshotStore store = SnapshotStore.openFile(temp.toString())) {
      store.initSchema();
      store.addConcept(EX + "root", "Root");
      store.addConcept(EX + "tab", label + "\tplace");
      store.addEdge(EX + "tab", EX + "root", "rdfs:subClassOf");
      store.materialize();
      store.selectContentFormat(format);
      versionId = store.normalizedContentHash(true);
    }
    Path file = ontologyDir.resolve(versionId + ".sqlite");
    Files.move(temp, file);
    cat.upsertOntology(new CatalogStore.OntologyInfo(system, acronym, acronym + " name", null, "OWL"));
    cat.addSnapshot(new CatalogStore.SnapshotInfo(versionId, acronym, declared, releasedAt,
        ingestedAt, "OWL", "subsumption", 2, 1, baseDir.relativize(file).toString(),
        fileHash, "public", system), new CatalogStore.SnapshotProvenance("bioportal", 7, null));
    if (latest) {
      cat.setTag(system, acronym, CatalogStore.TAG_LATEST, versionId);
    }
    return versionId;
  }

  @Test
  void aRegisteredCopyNeverOverridesFailureOfItsOrigin() throws Exception {
    String old = release("bioportal", "PAIR", "Original", SnapshotStore.CONTENT_FORMAT_V1, true);
    var converted = run(true, true, dir.resolve("first.json")).mapping().get(0);
    var dest = catalog.resolveVersion("PAIR", converted.newVersionId()).orElseThrow();
    try (var db = SnapshotStore.openFile(dest.requireFilePath())) {
      db.replaceNotations(List.of(new SnapshotStore.NotationRow(EX + "tab", "skos:notation", "NEW")),
          "captured", true, "2026");
    }
    assertEquals("review_required", run(false, false, dir.resolve("review.json")).mapping().get(0).rewritePolicy());
    catalog.setTag("PAIR", "latest", old);
    Files.writeString(Path.of(catalog.resolveVersion("PAIR", old).orElseThrow().requireFilePath()), "broken");
    for (boolean apply : List.of(false, true)) {
      var result = run(true, apply, dir.resolve("failed.json"));
      assertTrue(result.failed() > 0);
      assertTrue(result.mapping().isEmpty());
      assertEquals(0, result.latestMoved());
      assertEquals(old, catalog.resolveLatest("PAIR").orElseThrow().versionId());
    }
  }

  @Test
  void timestampTiesKeepTheOriginalWinnerForDateAndDeclaredSelectors() throws Exception {
    for (int k = 0; k < 8; k++) {
      releaseIn(catalog, dir, snapshots, "bioportal", "TIE", "Name " + k, "same",
          "2023-01-01", "2025-01-01", "a".repeat(63) + k, SnapshotStore.CONTENT_FORMAT_V1, k == 0);
    }
    String winner = catalog.resolveAsOfDate("TIE", "2026-01-01").orElseThrow().versionId();
    run(true, true, dir.resolve("tie.json"));
    String mapped = catalog.contentCutoverTarget("bioportal", "TIE", winner).orElseThrow();
    assertEquals(mapped, catalog.resolveAsOfDate("TIE", "2026-01-01").orElseThrow().versionId());
    assertEquals(mapped, catalog.releasesDeclaredAs("bioportal", "TIE", "same").get(0).versionId());
  }

  @Test
  void aValidButDifferentAuxiliaryLabelRequiresReview() throws Exception {
    String old = release("bioportal", "AUX", "Original", SnapshotStore.CONTENT_FORMAT_V1, true);
    var converted = run(true, true, dir.resolve("first.json")).mapping().get(0);
    var dest = catalog.resolveVersion("AUX", converted.newVersionId()).orElseThrow();
    try (var db = SnapshotStore.openFile(dest.requireFilePath())) {
      db.addLabels(List.of(new SnapshotStore.LabelRow(EX + "root", "skos:altLabel", "en", "Other")));
    }
    catalog.setTag("AUX", "latest", old);
    var reviewed = run(true, true, dir.resolve("review.json"));
    assertEquals("review_required", reviewed.mapping().get(0).rewritePolicy());
    assertEquals(0, reviewed.latestMoved());
  }

  private int verificationCount(String acronym) throws Exception {
    try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("catalog.sqlite"));
         var ps = conn.prepareStatement("SELECT count(*) FROM snapshot_cutover_verification WHERE acronym=?")) {
      ps.setString(1, acronym);
      try (var rows = ps.executeQuery()) {
        return rows.getInt(1);
      }
    }
  }

  @Test
  void convertingMultipleReleasesFromOneRawFileKeepsEveryReceipt() throws Exception {
    release("bioportal", "EX", "first", SnapshotStore.CONTENT_FORMAT_V1, false);
    release("bioportal", "EX", "second", SnapshotStore.CONTENT_FORMAT_V1, true);
    try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("catalog.sqlite"));
         var update = conn.createStatement()) {
      update.executeUpdate("UPDATE snapshot SET file_hash='same-download' WHERE acronym='EX'");
    }
    var result = run(true, true, dir.resolve("shared.json"));
    assertEquals(0, result.failed());
    assertEquals(2, verificationCount("EX"));
  }
}
