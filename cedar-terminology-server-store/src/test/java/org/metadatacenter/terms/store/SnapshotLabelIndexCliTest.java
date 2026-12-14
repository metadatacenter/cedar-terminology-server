package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CLI contract, versioned JSON/JSONL output, exit-code, legacy compatibility, and subprocess
 * tests for {@link SnapshotLabelIndexCli} and {@link SnapshotLabelIndex}.
 */
class SnapshotLabelIndexCliTest {

  private record CliOutput(int exitCode, String stdout, String stderr) {}

  private static CliOutput exec(String... args) {
    ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    int code = SnapshotLabelIndexCli.run(
        args,
        new PrintStream(outBytes, true, StandardCharsets.UTF_8),
        new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    return new CliOutput(code,
        outBytes.toString(StandardCharsets.UTF_8),
        errBytes.toString(StandardCharsets.UTF_8));
  }

  private record StoreFixture(Path catalog, String v1, Path v1File, String v2, Path v2File, String latest, Path latestFile) {}

  private static StoreFixture buildFixture(Path dir) throws Exception {
    Path catalog = dir.resolve("catalog.sqlite");
    Path snapDir = Files.createDirectories(dir.resolve("snapshots/ONTO"));
    Path f1 = snapDir.resolve("v1.sqlite");
    Path f2 = snapDir.resolve("v2.sqlite");
    Path f3 = snapDir.resolve("v3.sqlite");

    String v1 = writeSnap(f1, "ONTO_1", "Alpha cell", "Alpha synonym");
    String v2 = writeSnap(f2, "ONTO_2", "Beta cell", "Beta synonym");
    String v3 = writeSnap(f3, "ONTO_3", "Gamma cell", "Gamma synonym");

    try (CatalogStore c = CatalogStore.openFile(catalog.toString())) {
      c.initSchema();
      c.upsertOntology(new CatalogStore.OntologyInfo("ONTO", "Test Ontology", null, "OWL"));
      c.setOntologyIri("ONTO", "http://purl.obolibrary.org/obo/onto", "http://purl.obolibrary.org/obo/ONTO_");
      c.addSnapshot(new CatalogStore.SnapshotInfo(v1, "ONTO", "1.0", "2024-01-01", "2024-01-02T00:00:00Z",
          "OWL", "subsumption", 120_000, 1, "snapshots/ONTO/v1.sqlite", "raw1", "public"));
      c.addSnapshot(new CatalogStore.SnapshotInfo(v2, "ONTO", "2.0", "2025-01-01", "2025-01-02T00:00:00Z",
          "OWL", "subsumption", 130_000, 1, "snapshots/ONTO/v2.sqlite", "raw2", "public"));
      c.addSnapshot(new CatalogStore.SnapshotInfo(v3, "ONTO", "3.0", "2026-01-01", "2026-01-02T00:00:00Z",
          "OWL", "subsumption", 140_000, 1, "snapshots/ONTO/v3.sqlite", "raw3", "public"));
      c.setTag("ONTO", CatalogStore.TAG_LATEST, v3);
    }
    return new StoreFixture(catalog, v1, f1, v2, f2, v3, f3);
  }

  private static String writeSnap(Path file, String localId, String prefLabel, String synonym) throws Exception {
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      String root = "http://purl.obolibrary.org/obo/" + localId + "_ROOT";
      String child = "http://purl.obolibrary.org/obo/" + localId;
      s.addConcept(root, prefLabel + " root");
      s.addConcept(child, prefLabel);
      s.addEdge(child, root, "rdfs:subClassOf");
      s.addLabels(List.of(
          new SnapshotStore.LabelRow(child, "rdfs:label", "en", prefLabel),
          new SnapshotStore.LabelRow(child, "oboInOwl:hasExactSynonym", "en", synonym)));
      s.materialize();
      return s.normalizedContentHash(true);
    }
  }

  @Test
  void usageAndArgumentValidationEnforceStrictContract(@TempDir Path dir) throws Exception {
    StoreFixture f = buildFixture(dir);

    // Help exits 0 with human-readable usage.
    for (String flag : List.of("--help", "-h", "help")) {
      CliOutput help = exec(flag);
      assertEquals(0, help.exitCode());
      assertTrue(help.stdout().contains("SnapshotLabelIndexCli"));
      assertTrue(help.stdout().contains("inspect"));
      assertTrue(help.stdout().contains("repair"));
    }
    assertEquals(0, exec().exitCode());
    assertEquals(0, exec("inspect", "--help").exitCode());
    assertEquals(0, exec("repair", "--help").exitCode());

    // Unknown command and flags exit 2.
    assertEquals(2, exec("unknown").exitCode());
    assertEquals(2, exec("inspect", "--catalog", f.catalog().toString(), "--bogus").exitCode());
    assertEquals(2, exec("inspect", "--catalog", f.catalog().toString(), "--inventory", "--format", "xml").exitCode());
    assertEquals(2, exec("inspect", "--catalog", f.catalog().toString(), "--inventory", "--limit", "0").exitCode());

    // Missing --version with --acronym refuses to substitute latest!
    CliOutput noVer = exec("inspect", "--catalog", f.catalog().toString(), "--acronym", "ONTO");
    assertEquals(2, noVer.exitCode());
    assertTrue(noVer.stderr().contains("never substitutes latest"));

    // Explicit --version latest is refused!
    assertEquals(2, exec("inspect", "--catalog", f.catalog().toString(), "--acronym", "ONTO", "--version", "latest").exitCode());
    assertEquals(2, exec("repair", "--catalog", f.catalog().toString(), "--acronym", "ONTO", "--version", "latest").exitCode());

    // repair --apply without --expected-source-sha256 is refused (exit 2).
    CliOutput noSha = exec("repair", "--catalog", f.catalog().toString(),
        "--acronym", "ONTO", "--version", f.v1(), "--apply");
    assertEquals(2, noSha.exitCode());
    assertTrue(noSha.stderr().contains("--expected-source-sha256"));

    // Non-catalog SQLite (passing a snapshot file as --catalog) exits 2 cleanly.
    CliOutput badCatalog = exec("inspect", "--catalog", f.v1File().toString(), "--inventory");
    assertEquals(2, badCatalog.exitCode());
    assertTrue(badCatalog.stderr().contains("catalog"));

    // Non-existent catalog exits 2.
    assertEquals(2, exec("inspect", "--catalog", dir.resolve("missing.sqlite").toString(), "--inventory").exitCode());

    // Catalog with active rollback journal exits 2 cleanly.
    Path catJournal = Path.of(f.catalog() + "-journal");
    Files.writeString(catJournal, "hot-journal");
    try {
      assertEquals(2, exec("inspect", "--catalog", f.catalog().toString(), "--inventory").exitCode());
    } finally {
      Files.deleteIfExists(catJournal);
    }

    // Inventory with unknown acronym reports not_found_in_catalog (exit 4) without crashing.
    CliOutput unknownAcr = exec("inspect", "--catalog", f.catalog().toString(),
        "--inventory", "--acronym", "UNKNOWN", "--acronym", "ONTO", "--include-ineligible", "--format", "jsonl");
    assertEquals(4, unknownAcr.exitCode());
    assertTrue(unknownAcr.stdout().contains("\"status\":\"not_found_in_catalog\""));
    for (String line : unknownAcr.stdout().lines().filter(l -> !l.isBlank()).toList()) {
      assertValidJsonObject(line);
    }
  }

  @Test
  void escapesSpecialCharactersInJsonAndJsonlMetadata(@TempDir Path dir) throws Exception {
    Path catalog = dir.resolve("catalog.sqlite");
    Path snapDir = Files.createDirectories(dir.resolve("snapshots/ESC"));
    Path f1 = snapDir.resolve("v1.sqlite");
    String v1 = writeSnap(f1, "ESC_1", "Plain label", "Plain syn");
    try (CatalogStore c = CatalogStore.openFile(catalog.toString())) {
      c.initSchema();
      c.upsertOntology(new CatalogStore.OntologyInfo("ESC", "Quote \"Name\" \\ Line\nTab\t\u0007", null, "OWL"));
      c.addSnapshot(new CatalogStore.SnapshotInfo(v1, "ESC", "v1\"\\beta\t1", "2024-01-01", "2024-01-02T00:00:00Z",
          "OWL", "subsumption", 120_000, 1, "snapshots/ESC/v1.sqlite", "raw1", "public"));
    }
    CliOutput json = exec("inspect", "--catalog", catalog.toString(), "--acronym", "ESC", "--version", v1, "--format", "json");
    assertEquals(3, json.exitCode());
    assertValidJsonObject(json.stdout());
    CliOutput jsonl = exec("inspect", "--catalog", catalog.toString(), "--acronym", "ESC", "--version", v1, "--format", "jsonl");
    assertEquals(3, jsonl.exitCode());
    List<String> lines = jsonl.stdout().lines().filter(l -> !l.isBlank()).toList();
    assertEquals(2, lines.size());
    for (String line : lines) {
      assertValidJsonObject(line);
    }
  }

  @Test
  void inspectAndRepairEmitDeterministicVersionedJsonJsonlAndTextWithoutLeakingLabelData(@TempDir Path dir)
      throws Exception {
    StoreFixture f = buildFixture(dir);
    // Build companion for v1 and make it stale via metadata enrichment; leave v2 missing.
    SnapshotLabelIndex.build(f.v1File());
    try (SnapshotStore db = SnapshotStore.openFile(f.v1File().toString())) {
      db.addDefinitions(List.of(new SnapshotStore.DefinitionRow(
          "http://purl.obolibrary.org/obo/ONTO_1", "IAO:0000115", "en", "PRIVATE_DEFINITION_TEXT_DO_NOT_LEAK")));
    }

    // 1. JSON inventory (deterministic order v1 vs v2 by versionId ascending).
    CliOutput invJson = exec("inspect", "--catalog", f.catalog().toString(), "--inventory", "--format", "json");
    assertEquals(3, invJson.exitCode(), invJson.stderr());
    assertTrue(invJson.stdout().contains("\"schemaVersion\": \"cedar.snapshot-label-index.v1\""));
    assertTrue(invJson.stdout().contains("\"status\": \"stale_source_digest\""));
    assertTrue(invJson.stdout().contains("\"status\": \"missing_pair\""));
    assertFalse(invJson.stdout().contains("PRIVATE_DEFINITION_TEXT_DO_NOT_LEAK"));
    assertFalse(invJson.stdout().contains("Alpha synonym"));
    assertValidJsonObject(invJson.stdout());

    // Deterministic order check: lexicographically smaller versionId appears before larger versionId.
    String smaller = f.v1().compareTo(f.v2()) < 0 ? f.v1() : f.v2();
    String larger = f.v1().compareTo(f.v2()) < 0 ? f.v2() : f.v1();
    assertTrue(invJson.stdout().indexOf(smaller) < invJson.stdout().indexOf(larger),
        "inventory releases must be deterministically ordered by (acronym, versionId)");

    // 2. JSONL inventory emits one valid compact JSON object per line (2 releases + 1 summary = 3 lines).
    CliOutput invJsonl = exec("inspect", "--catalog", f.catalog().toString(), "--inventory", "--format", "jsonl");
    assertEquals(3, invJsonl.exitCode());
    List<String> lines = invJsonl.stdout().lines().filter(l -> !l.isBlank()).toList();
    assertEquals(3, lines.size());
    for (String line : lines) {
      assertValidJsonObject(line);
      assertTrue(line.contains("\"schemaVersion\":\"cedar.snapshot-label-index.v1\""));
    }
    assertTrue(lines.get(0).contains("\"recordType\":\"release\""));
    assertTrue(lines.get(1).contains("\"recordType\":\"release\""));
    assertTrue(lines.get(2).contains("\"recordType\":\"summary\""));

    // 3. Text format output works cleanly.
    CliOutput invText = exec("inspect", "--catalog", f.catalog().toString(), "--inventory", "--format", "text");
    assertEquals(3, invText.exitCode());
    assertTrue(invText.stdout().contains("stale_source_digest"));
    assertTrue(invText.stdout().contains("summary:"));

    // 4. Exact repair dry-run (exit 3), apply (exit 0), JSONL + text + idempotent repeat (exit 0).
    String v1Sha = SnapshotLabelIndex.hash(f.v1File());
    CliOutput dryRun = exec("repair", "--catalog", f.catalog().toString(),
        "--acronym", "ONTO", "--version", f.v1(), "--format", "json");
    assertEquals(3, dryRun.exitCode());
    assertTrue(dryRun.stdout().contains("\"outcome\": \"dry_run_repairable\""));
    assertValidJsonObject(dryRun.stdout());

    CliOutput applied = exec("repair", "--catalog", f.catalog().toString(),
        "--acronym", "ONTO", "--version", f.v1(), "--apply",
        "--expected-source-sha256", v1Sha, "--format", "jsonl");
    assertEquals(0, applied.exitCode(), applied.stderr());
    List<String> repairLines = applied.stdout().lines().filter(l -> !l.isBlank()).toList();
    assertEquals(2, repairLines.size());
    for (String line : repairLines) assertValidJsonObject(line);
    assertTrue(repairLines.get(0).contains("\"outcome\":\"repaired\""));
    assertTrue(repairLines.get(1).contains("\"recordType\":\"summary\""));

    CliOutput repeatText = exec("repair", "--catalog", f.catalog().toString(),
        "--acronym", "ONTO", "--version", f.v1(), "--apply",
        "--expected-source-sha256", v1Sha, "--format", "text");
    assertEquals(0, repeatText.exitCode());
    assertTrue(repeatText.stdout().contains("already_healthy"));
  }

  @Test
  void preservesLegacySnapshotLabelIndexCommandsAndSubprocessEntryPoints(@TempDir Path dir) throws Exception {
    StoreFixture f = buildFixture(dir);

    // 1. Legacy SnapshotLabelIndex --history plan & apply still emit exact original text lines.
    ByteArrayOutputStream histLog = new ByteArrayOutputStream();
    SnapshotLabelIndex.history(f.catalog().toString(), List.of("ONTO"), false,
        new PrintStream(histLog, true, StandardCharsets.UTF_8));
    List<String> planned = histLog.toString(StandardCharsets.UTF_8).lines().toList();
    assertEquals(2, planned.size());
    assertTrue(planned.get(0).startsWith("planned ONTO@"));
    assertTrue(planned.get(1).startsWith("planned ONTO@"));

    // 2. Legacy bare-path SnapshotLabelIndex.main still builds a companion and prints its path.
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String cp = System.getProperty("java.class.path");

    Process legacyProc = new ProcessBuilder(
        javaBin, "-cp", cp, SnapshotLabelIndex.class.getName(), f.v2File().toString())
        .redirectErrorStream(true).start();
    String legacyOut = new String(legacyProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(legacyProc.waitFor(20, TimeUnit.SECONDS));
    assertEquals(0, legacyProc.exitValue(), legacyOut);
    assertTrue(legacyOut.trim().endsWith("v2.sqlite.fts5"));

    // 3. New subcommand routed through SnapshotLabelIndex.main returns exact OS exit codes.
    Process inspectProc = new ProcessBuilder(
        javaBin, "-cp", cp, SnapshotLabelIndex.class.getName(),
        "inspect", "--catalog", f.catalog().toString(), "--acronym", "ONTO", "--version", f.v1())
        .redirectErrorStream(false).start();
    String inspectOut = new String(inspectProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(inspectProc.waitFor(20, TimeUnit.SECONDS));
    assertEquals(3, inspectProc.exitValue(), "missing_pair must exit with code 3");
    assertValidJsonObject(inspectOut);
    assertTrue(inspectOut.contains("\"status\": \"missing_pair\""));

    // 4. Dedicated SnapshotLabelIndexCli.main repairs v1 and exits 0.
    String v1Sha = SnapshotLabelIndex.hash(f.v1File());
    Process repairProc = new ProcessBuilder(
        javaBin, "-cp", cp, SnapshotLabelIndexCli.class.getName(),
        "repair", "--catalog", f.catalog().toString(),
        "--acronym", "ONTO", "--version", f.v1(), "--apply", "--expected-source-sha256", v1Sha)
        .redirectErrorStream(false).start();
    String repairOut = new String(repairProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(repairProc.waitFor(20, TimeUnit.SECONDS));
    assertEquals(0, repairProc.exitValue(), repairOut);
    assertValidJsonObject(repairOut);
    assertTrue(repairOut.contains("\"outcome\": \"repaired\""));

    // 5. Inspecting full inventory now exits 0 (both v1 and v2 healthy!).
    Process healthyProc = new ProcessBuilder(
        javaBin, "-cp", cp, SnapshotLabelIndexCli.class.getName(),
        "inspect", "--catalog", f.catalog().toString(), "--inventory")
        .redirectErrorStream(false).start();
    String healthyOut = new String(healthyProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(healthyProc.waitFor(20, TimeUnit.SECONDS));
    assertEquals(0, healthyProc.exitValue(), healthyOut);
    assertValidJsonObject(healthyOut);
    assertTrue(healthyOut.contains("\"healthyCompanion\": 2"));
  }

  /** Strict recursive-descent RFC 8259 JSON validator (zero external dependencies). */
  private static void assertValidJsonObject(String json) {
    String trimmed = json.trim();
    assertFalse(trimmed.isEmpty(), "JSON output must not be empty");
    assertEquals('{', trimmed.charAt(0), "Expected JSON object: " + trimmed);
    int[] pos = {0};
    parseValue(trimmed, pos);
    skipWs(trimmed, pos);
    assertEquals(trimmed.length(), pos[0], "Trailing content in JSON: " + trimmed.substring(pos[0]));
  }

  private static void skipWs(String s, int[] p) {
    while (p[0] < s.length() && Character.isWhitespace(s.charAt(p[0]))) p[0]++;
  }

  private static void parseValue(String s, int[] p) {
    skipWs(s, p);
    assertTrue(p[0] < s.length(), "Unexpected end of JSON");
    char c = s.charAt(p[0]);
    if (c == '{') parseObject(s, p);
    else if (c == '[') parseArray(s, p);
    else if (c == '"') parseString(s, p);
    else if (c == 't') expectLiteral(s, p, "true");
    else if (c == 'f') expectLiteral(s, p, "false");
    else if (c == 'n') expectLiteral(s, p, "null");
    else if (c == '-' || (c >= '0' && c <= '9')) parseNumber(s, p);
    else fail("Unexpected JSON character '" + c + "' at " + p[0]);
  }

  private static void parseObject(String s, int[] p) {
    p[0]++; // '{'
    skipWs(s, p);
    if (p[0] < s.length() && s.charAt(p[0]) == '}') {
      p[0]++;
      return;
    }
    while (true) {
      skipWs(s, p);
      parseString(s, p);
      skipWs(s, p);
      assertTrue(p[0] < s.length() && s.charAt(p[0]) == ':', "Expected ':' at " + p[0]);
      p[0]++;
      parseValue(s, p);
      skipWs(s, p);
      assertTrue(p[0] < s.length(), "Unterminated object");
      char next = s.charAt(p[0]++);
      if (next == '}') return;
      assertEquals(',', next, "Expected ',' or '}' at " + (p[0] - 1));
    }
  }

  private static void parseArray(String s, int[] p) {
    p[0]++; // '['
    skipWs(s, p);
    if (p[0] < s.length() && s.charAt(p[0]) == ']') {
      p[0]++;
      return;
    }
    while (true) {
      parseValue(s, p);
      skipWs(s, p);
      assertTrue(p[0] < s.length(), "Unterminated array");
      char next = s.charAt(p[0]++);
      if (next == ']') return;
      assertEquals(',', next, "Expected ',' or ']' at " + (p[0] - 1));
    }
  }

  private static void parseString(String s, int[] p) {
    assertTrue(p[0] < s.length() && s.charAt(p[0]) == '"', "Expected '\"' at " + p[0]);
    p[0]++;
    while (p[0] < s.length()) {
      char c = s.charAt(p[0]++);
      if (c == '"') return;
      assertTrue(c >= 0x20, "Unescaped control char in JSON string");
      if (c == '\\') {
        assertTrue(p[0] < s.length(), "Unterminated escape");
        char esc = s.charAt(p[0]++);
        if (esc == 'u') {
          assertTrue(p[0] + 4 <= s.length(), "Incomplete \\u escape");
          p[0] += 4;
        } else {
          assertTrue("\"\\/bfnrt".indexOf(esc) >= 0, "Invalid escape \\" + esc);
        }
      }
    }
    fail("Unterminated JSON string");
  }

  private static void parseNumber(String s, int[] p) {
    if (s.charAt(p[0]) == '-') p[0]++;
    int start = p[0];
    while (p[0] < s.length() && s.charAt(p[0]) >= '0' && s.charAt(p[0]) <= '9') p[0]++;
    assertTrue(p[0] > start, "Invalid JSON number");
  }

  private static void expectLiteral(String s, int[] p, String lit) {
    assertTrue(s.startsWith(lit, p[0]), "Expected literal " + lit + " at " + p[0]);
    p[0] += lit.length();
  }
}
