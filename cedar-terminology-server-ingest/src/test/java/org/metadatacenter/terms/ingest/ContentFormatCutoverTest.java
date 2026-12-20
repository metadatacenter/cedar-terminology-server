package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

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
    // and moves latest to it.
    String original = release("bioportal", "GAZ", "Gazetteer", SnapshotStore.CONTENT_FORMAT_V1, true);
    String reingested = release("bioportal", "GAZ", "Gazetteer", SnapshotStore.CONTENT_FORMAT_V2, true);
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
    assertEquals(1, refused.failed());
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
}
