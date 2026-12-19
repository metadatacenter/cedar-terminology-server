package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.metadatacenter.terms.store.SnapshotLabelIndexCliTest.assertValidJsonObject;

/**
 * Covers the report writers of {@link SnapshotLabelIndexCli} on reports built directly: orphan
 * artifacts in every format, optional fields present and absent in the text form, control characters
 * in JSON strings, and an empty status breakdown. Also covers the options that only the argument
 * parser sees before a catalog is opened.
 */
class SnapshotLabelIndexCliOutputTest {

  private static final String SHA = "ab".repeat(32);

  private static SnapshotLabelIndexMaintenance.VerificationStats stats(long hashed) {
    return new SnapshotLabelIndexMaintenance.VerificationStats(
        null, 0, null, 0, null, hashed, 0, 0, 0, 1);
  }

  private static SnapshotLabelIndexMaintenance.ReleaseInspection release(
      String version, SnapshotLabelIndexMaintenance.IndexStatus status, @Nullable String sourceSha,
      @Nullable String detail, long hashed) {
    return new SnapshotLabelIndexMaintenance.ReleaseInspection(
        "ONTO", version, status, status.isHealthy(), status.isRepairable(), status.isActionableFailure(),
        "none", null, null, null, null, null, null, null, null, null,
        null, null, null, "absent", null, null, null, null,
        sourceSha, null, null, null, null, null, null, null,
        List.of(), List.of(), List.of(), stats(hashed), detail);
  }

  private static SnapshotLabelIndexMaintenance.InspectionReport report(
      List<SnapshotLabelIndexMaintenance.ReleaseInspection> releases,
      List<SnapshotLabelIndexMaintenance.OrphanArtifact> orphans, Map<String, Integer> byStatus) {
    var summary = new SnapshotLabelIndexMaintenance.InspectionSummary(
        releases.size(), 1, 0, 1, 1, 0, 0, 0, orphans.size(), releases.size(), false, byStatus,
        10, 20, 30, 7);
    return new SnapshotLabelIndexMaintenance.InspectionReport(
        "cedar.snapshot-label-index.v1", "inspect", "inventory", true, "/tmp/catalog.sqlite",
        SnapshotLabelIndex.MIN_CLASSES, 200, false, releases, orphans, summary, 3);
  }

  private static final List<SnapshotLabelIndexMaintenance.OrphanArtifact> ORPHANS = List.of(
      new SnapshotLabelIndexMaintenance.OrphanArtifact(".label-index/labels-1.tmp", "temp_or_lock_artifact",
          12, null, null, List.of("leftover_maintenance_artifact")),
      new SnapshotLabelIndexMaintenance.OrphanArtifact(".label-index/v1.sqlite.fts5", "artifact_outside_eligibility",
          4096, "ONTO", "v1", List.of("is_latest", "below_min_classes")));

  private static final List<SnapshotLabelIndexMaintenance.ReleaseInspection> RELEASES = List.of(
      release("v2", SnapshotLabelIndexMaintenance.IndexStatus.HEALTHY_COMPANION, SHA, null, 100),
      release("v3", SnapshotLabelIndexMaintenance.IndexStatus.MISSING_PAIR, null,
          "back\bspace form\ffeed carriage\rreturn bell\u0007 \"quoted\"", 0));

  private static String inspection(SnapshotLabelIndexMaintenance.InspectionReport report,
                                   SnapshotLabelIndexCli.OutputFormat format) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    SnapshotLabelIndexCli.writeInspectionReport(report, format, new PrintStream(bytes, true, StandardCharsets.UTF_8));
    return bytes.toString(StandardCharsets.UTF_8);
  }

  private static String repair(SnapshotLabelIndexMaintenance.RepairResult result,
                               SnapshotLabelIndexCli.OutputFormat format) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    SnapshotLabelIndexCli.writeRepairResult(result, format, new PrintStream(bytes, true, StandardCharsets.UTF_8));
    return bytes.toString(StandardCharsets.UTF_8);
  }

  @Test
  void jsonListsOrphanArtifactsAndEscapesControlCharacters() {
    String json = inspection(report(RELEASES, ORPHANS, Map.of()), SnapshotLabelIndexCli.OutputFormat.JSON);
    assertValidJsonObject(json);
    assertTrue(json.contains("\"path\": \".label-index/labels-1.tmp\""));
    assertTrue(json.contains("\"kind\": \"artifact_outside_eligibility\""));
    assertTrue(json.contains("\"bytes\": 4096"));
    assertTrue(json.contains("\"acronym\": null"));
    assertTrue(json.contains("\"versionId\": \"v1\""));
    assertTrue(json.contains("\"details\": [\n"));
    assertTrue(json.contains(
        "\"detail\": \"back\\bspace form\\ffeed carriage\\rreturn bell\\u0007 \\\"quoted\\\"\""));
    // An empty breakdown closes on the same line rather than leaving a blank line inside.
    assertTrue(json.contains("\"byStatus\": {}"));
    assertTrue(json.indexOf("labels-1.tmp") < json.indexOf("v1.sqlite.fts5"));
  }

  @Test
  void jsonlWritesOneRecordPerOrphanArtifactBetweenReleasesAndSummary() {
    String jsonl = inspection(report(RELEASES, ORPHANS, Map.of("healthy_companion", 1)),
        SnapshotLabelIndexCli.OutputFormat.JSONL);
    List<String> lines = jsonl.lines().toList();
    assertEquals(5, lines.size());
    lines.forEach(SnapshotLabelIndexCliTest::assertValidJsonObject);
    assertTrue(lines.get(0).contains("\"recordType\":\"release\""));
    assertTrue(lines.get(1).contains("\"recordType\":\"release\""));
    assertEquals("{\"schemaVersion\":\"cedar.snapshot-label-index.v1\",\"recordType\":\"orphan_artifact\","
        + "\"path\":\".label-index/labels-1.tmp\",\"kind\":\"temp_or_lock_artifact\",\"bytes\":12,"
        + "\"acronym\":null,\"versionId\":null,\"details\":[\"leftover_maintenance_artifact\"]}", lines.get(2));
    assertEquals("{\"schemaVersion\":\"cedar.snapshot-label-index.v1\",\"recordType\":\"orphan_artifact\","
        + "\"path\":\".label-index/v1.sqlite.fts5\",\"kind\":\"artifact_outside_eligibility\",\"bytes\":4096,"
        + "\"acronym\":\"ONTO\",\"versionId\":\"v1\",\"details\":[\"is_latest\",\"below_min_classes\"]}",
        lines.get(3));
    assertTrue(lines.get(4).contains("\"recordType\":\"summary\""));
    assertTrue(lines.get(4).contains("\"byStatus\":{\"healthy_companion\":1}"));
  }

  @Test
  void textShowsDigestsDetailsAndOrphansOnlyWhenPresent() {
    String text = inspection(report(RELEASES, ORPHANS, Map.of()), SnapshotLabelIndexCli.OutputFormat.TEXT);
    assertEquals(List.of(
        "inspect (inventory) catalog=/tmp/catalog.sqlite exit=3",
        "  ONTO@v2 status=healthy_companion action=none sourceSha256=" + SHA + " bytesHashed=100",
        "  ONTO@v3 status=missing_pair action=none sourceSha256=- bytesHashed=0",
        "    detail: back\bspace form\ffeed carriage",
        "return bell\u0007 \"quoted\"",
        "  artifact path=.label-index/labels-1.tmp kind=temp_or_lock_artifact bytes=12",
        "  artifact path=.label-index/v1.sqlite.fts5 kind=artifact_outside_eligibility bytes=4096",
        "summary: total=2 healthy=1 repairable=1 busy=0 actionable=0 orphans=2 bytesHashed=30 durationMs=7"),
        text.lines().toList());

    String quiet = inspection(report(List.of(RELEASES.get(0)), List.of(), Map.of()),
        SnapshotLabelIndexCli.OutputFormat.TEXT);
    assertFalse(quiet.contains("detail:"));
    assertFalse(quiet.contains("artifact path="));
  }

  private static SnapshotLabelIndexMaintenance.RepairResult repairResult(
      SnapshotLabelIndexMaintenance.@Nullable ParityReport parity, @Nullable String detail) {
    var before = release("v2", SnapshotLabelIndexMaintenance.IndexStatus.MISSING_PAIR, SHA, null, 0);
    var after = release("v2", SnapshotLabelIndexMaintenance.IndexStatus.HEALTHY_COMPANION, SHA, null, 0);
    return new SnapshotLabelIndexMaintenance.RepairResult(
        "cedar.snapshot-label-index.v1", "repair", false, "ONTO", "v2", "/tmp/catalog.sqlite",
        "repaired", true, "not_needed", false, before, parity == null ? null : after, parity,
        SnapshotLabelIndexMaintenance.PublicationSemantics.standard(), true, null, List.of(), detail, 0);
  }

  @Test
  void repairTextReportsParityAndDetailOnlyWhenPresent() {
    var parity = new SnapshotLabelIndexMaintenance.ParityReport(true, 12, 3, 2, 4, 1, 2, 5, null);
    assertEquals(List.of(
        "repair ONTO@v2 dryRun=false outcome=repaired repaired=true recovery=not_needed exit=0",
        "  parity: passed=true queries=12 classWindows=3 branchWindows=2 prefixes=4 ids=1 synonyms=2",
        "  detail: published after parity"),
        repair(repairResult(parity, "published after parity"), SnapshotLabelIndexCli.OutputFormat.TEXT)
            .lines().toList());

    assertEquals(List.of(
        "repair ONTO@v2 dryRun=false outcome=repaired repaired=true recovery=not_needed exit=0"),
        repair(repairResult(null, null), SnapshotLabelIndexCli.OutputFormat.TEXT).lines().toList());
  }

  @Test
  void repairJsonAndJsonlStayValidWithAndWithoutParity() {
    var parity = new SnapshotLabelIndexMaintenance.ParityReport(false, 1, 0, 0, 0, 0, 0, 0, "order\tdiffers");
    for (var result : List.of(repairResult(parity, "detail"), repairResult(null, null))) {
      String json = repair(result, SnapshotLabelIndexCli.OutputFormat.JSON);
      assertValidJsonObject(json);
      List<String> lines = repair(result, SnapshotLabelIndexCli.OutputFormat.JSONL).lines().toList();
      assertEquals(2, lines.size());
      lines.forEach(SnapshotLabelIndexCliTest::assertValidJsonObject);
      assertTrue(lines.get(0).contains("\"recordType\":\"repair\""));
    }
    assertTrue(repair(repairResult(parity, "detail"), SnapshotLabelIndexCli.OutputFormat.JSON)
        .contains("\"failureReason\": \"order\\tdiffers\""));
    assertTrue(repair(repairResult(null, null), SnapshotLabelIndexCli.OutputFormat.JSON)
        .contains("\"parity\": null"));
  }

  private record CliOutput(int exitCode, String stdout, String stderr) {}

  private static CliOutput exec(String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code = SnapshotLabelIndexCli.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(err, true, StandardCharsets.UTF_8));
    return new CliOutput(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  @Test
  void optionsAreParsedBeforeTheCatalogIsRequired() {
    CliOutput limited = exec("inspect", "--inventory", "--limit", "5", "--include-ineligible");
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_USAGE, limited.exitCode());
    assertEquals("Usage error: inspect requires --catalog <PATH>", limited.stderr().trim());

    CliOutput notANumber = exec("inspect", "--limit", "five");
    assertEquals("Usage error: Invalid integer for --limit: five", notANumber.stderr().trim());

    CliOutput repairOptions = exec("repair", "--allow-ineligible", "--expected-backend", "sqlite",
        "--expected-ontology-iri", "http://ex/onto", "--expected-file-hash", "raw", "--format", "TEXT");
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_USAGE, repairOptions.exitCode());
    assertEquals("Usage error: repair requires --catalog <PATH>", repairOptions.stderr().trim());

    CliOutput blankAcronym = exec("repair", "--catalog", "/nonexistent/catalog.sqlite", "--acronym", " ",
        "--version", "v1");
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_USAGE, blankAcronym.exitCode());
    assertEquals("Usage error: repair requires --acronym <ACRONYM>", blankAcronym.stderr().trim());

    CliOutput missingValue = exec("repair", "--catalog");
    assertEquals("Usage error: Missing value for --catalog", missingValue.stderr().trim());
  }
}
