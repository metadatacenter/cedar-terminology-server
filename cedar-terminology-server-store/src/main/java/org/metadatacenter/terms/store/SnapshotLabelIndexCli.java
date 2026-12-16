package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Operator-facing CLI for targeted read-only inspection and explicit opt-in repair of standard
 * {@link SnapshotLabelIndex} companions. Callable directly from the shaded application JAR via
 * {@code java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndexCli ...} or via
 * {@code java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndex inspect|repair ...}.
 */
public final class SnapshotLabelIndexCli {

  public enum OutputFormat {
    JSON, JSONL, TEXT
  }

  private SnapshotLabelIndexCli() {}

  public static void main(String[] args) {
    int code = run(args, System.out, System.err);
    if (code != 0) {
      System.exit(code);
    }
  }

  public static int run(String[] args, PrintStream out, PrintStream err) {
    if (args.length == 0 || isHelpFlag(args[0]) || "help".equals(args[0])) {
      printUsage(out);
      return SnapshotLabelIndexMaintenance.EXIT_OK;
    }
    String command = args[0];
    if ("inspect".equals(command)) {
      return runInspect(args, out, err);
    }
    if ("repair".equals(command)) {
      return runRepair(args, out, err);
    }
    err.println("Unknown command: " + command);
    err.println("Run with --help for usage.");
    return SnapshotLabelIndexMaintenance.EXIT_USAGE;
  }

  private static int runInspect(String[] args, PrintStream out, PrintStream err) {
    Path catalog = null;
    List<String> acronyms = new ArrayList<>();
    String version = null;
    boolean inventory = false;
    int limit = SnapshotLabelIndexMaintenance.DEFAULT_INVENTORY_LIMIT;
    boolean includeIneligible = false;
    String expectedSourceSha = null;
    String expectedIri = null;
    String expectedBackend = null;
    String expectedFileHash = null;
    OutputFormat format = OutputFormat.JSON;

    try {
      for (int i = 1; i < args.length; i++) {
        String arg = args[i];
        if (isHelpFlag(arg)) {
          printUsage(out);
          return SnapshotLabelIndexMaintenance.EXIT_OK;
        }
        switch (arg) {
          case "--catalog" -> catalog = Path.of(requireValue(args, ++i, "--catalog"));
          case "--acronym" -> acronyms.add(requireValue(args, ++i, "--acronym"));
          case "--version" -> version = requireValue(args, ++i, "--version");
          case "--inventory" -> inventory = true;
          case "--limit" -> limit = parsePositiveInt(requireValue(args, ++i, "--limit"), "--limit");
          case "--include-ineligible" -> includeIneligible = true;
          case "--expected-source-sha256" -> expectedSourceSha = parseHex64(requireValue(args, ++i, "--expected-source-sha256"), "--expected-source-sha256");
          case "--expected-ontology-iri" -> expectedIri = requireValue(args, ++i, "--expected-ontology-iri");
          case "--expected-backend" -> expectedBackend = requireValue(args, ++i, "--expected-backend");
          case "--expected-file-hash" -> expectedFileHash = requireValue(args, ++i, "--expected-file-hash");
          case "--format" -> format = parseFormat(requireValue(args, ++i, "--format"));
          default -> throw new IllegalArgumentException("Unknown option for inspect: " + arg);
        }
      }
      if (catalog == null) {
        throw new IllegalArgumentException("inspect requires --catalog <PATH>");
      }
      if (inventory) {
        if (version != null) {
          throw new IllegalArgumentException("--inventory cannot be combined with --version");
        }
        if (expectedSourceSha != null || expectedIri != null || expectedBackend != null || expectedFileHash != null) {
          throw new IllegalArgumentException("--expected-* identity guards apply only to exact release inspection");
        }
        SnapshotLabelIndexMaintenance.InspectionReport report =
            SnapshotLabelIndexMaintenance.inspectInventory(catalog, acronyms, limit, includeIneligible);
        writeInspectionReport(report, format, out);
        return report.exitCode();
      }

      if (acronyms.isEmpty()) {
        throw new IllegalArgumentException("inspect requires either --acronym <ACR> --version <VERSION_ID> or --inventory");
      }
      if (acronyms.size() > 1) {
        throw new IllegalArgumentException("Exact release inspection accepts a single --acronym; use --inventory for multiple acronyms");
      }
      if (version == null || version.isBlank()) {
        throw new IllegalArgumentException(
            "Missing --version <VERSION_ID> for exact inspection (never substitutes latest); pass --version or use --inventory");
      }
      if (CatalogStore.TAG_LATEST.equalsIgnoreCase(version.trim())) {
        throw new IllegalArgumentException(
            "Refusing '--version latest': exact version_id is required and latest substitution is never permitted");
      }
      SnapshotLabelIndexMaintenance.ExpectedIdentity expected =
          new SnapshotLabelIndexMaintenance.ExpectedIdentity(expectedSourceSha, expectedIri, expectedBackend, expectedFileHash);
      SnapshotLabelIndexMaintenance.InspectionReport report =
          SnapshotLabelIndexMaintenance.inspectRelease(catalog, acronyms.get(0), version, expected);
      writeInspectionReport(report, format, out);
      return report.exitCode();
    } catch (IllegalArgumentException usageError) {
      err.println("Usage error: " + usageError.getMessage());
      return SnapshotLabelIndexMaintenance.EXIT_USAGE;
    } catch (IOException | SQLException ioError) {
      err.println("Catalog or I/O error: " + ioError.getMessage());
      return SnapshotLabelIndexMaintenance.EXIT_USAGE;
    }
  }

  private static int runRepair(String[] args, PrintStream out, PrintStream err) {
    Path catalog = null;
    String acronym = null;
    String version = null;
    boolean apply = false;
    boolean allowIneligible = false;
    String expectedSourceSha = null;
    String expectedIri = null;
    String expectedBackend = null;
    String expectedFileHash = null;
    OutputFormat format = OutputFormat.JSON;

    try {
      for (int i = 1; i < args.length; i++) {
        String arg = args[i];
        if (isHelpFlag(arg)) {
          printUsage(out);
          return SnapshotLabelIndexMaintenance.EXIT_OK;
        }
        switch (arg) {
          case "--catalog" -> catalog = Path.of(requireValue(args, ++i, "--catalog"));
          case "--acronym" -> {
            if (acronym != null) {
              throw new IllegalArgumentException("repair operates on one exact release only; duplicate --acronym");
            }
            acronym = requireValue(args, ++i, "--acronym");
          }
          case "--version" -> version = requireValue(args, ++i, "--version");
          case "--apply" -> apply = true;
          case "--allow-ineligible" -> allowIneligible = true;
          case "--expected-source-sha256" -> expectedSourceSha = parseHex64(requireValue(args, ++i, "--expected-source-sha256"), "--expected-source-sha256");
          case "--expected-ontology-iri" -> expectedIri = requireValue(args, ++i, "--expected-ontology-iri");
          case "--expected-backend" -> expectedBackend = requireValue(args, ++i, "--expected-backend");
          case "--expected-file-hash" -> expectedFileHash = requireValue(args, ++i, "--expected-file-hash");
          case "--format" -> format = parseFormat(requireValue(args, ++i, "--format"));
          default -> throw new IllegalArgumentException("Unknown option for repair: " + arg);
        }
      }
      if (catalog == null) {
        throw new IllegalArgumentException("repair requires --catalog <PATH>");
      }
      if (acronym == null || acronym.isBlank()) {
        throw new IllegalArgumentException("repair requires --acronym <ACRONYM>");
      }
      if (version == null || version.isBlank()) {
        throw new IllegalArgumentException(
            "repair requires exact --version <VERSION_ID> (never substitutes latest)");
      }
      if (CatalogStore.TAG_LATEST.equalsIgnoreCase(version.trim())) {
        throw new IllegalArgumentException(
            "Refusing '--version latest': repair operates on an exact version_id only");
      }
      if (apply && expectedSourceSha == null) {
        throw new IllegalArgumentException(
            "repair --apply requires --expected-source-sha256 <64-hex> from a fresh inspect run");
      }
      SnapshotLabelIndexMaintenance.ExpectedIdentity expected =
          new SnapshotLabelIndexMaintenance.ExpectedIdentity(expectedSourceSha, expectedIri, expectedBackend, expectedFileHash);
      SnapshotLabelIndexMaintenance.RepairResult result =
          SnapshotLabelIndexMaintenance.repairRelease(catalog, acronym, version, expected, apply, allowIneligible);
      writeRepairResult(result, format, out);
      return result.exitCode();
    } catch (IllegalArgumentException usageError) {
      err.println("Usage error: " + usageError.getMessage());
      return SnapshotLabelIndexMaintenance.EXIT_USAGE;
    } catch (IOException | SQLException ioError) {
      err.println("Catalog or I/O error: " + ioError.getMessage());
      return SnapshotLabelIndexMaintenance.EXIT_USAGE;
    }
  }

  private static boolean isHelpFlag(String arg) {
    return "--help".equals(arg) || "-h".equals(arg);
  }

  private static String requireValue(String[] args, int index, String flag) {
    if (index >= args.length) {
      throw new IllegalArgumentException("Missing value for " + flag);
    }
    return args[index];
  }

  private static int parsePositiveInt(String value, String flag) {
    try {
      int parsed = Integer.parseInt(value);
      if (parsed < 1) {
        throw new IllegalArgumentException(flag + " must be >= 1");
      }
      return parsed;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Invalid integer for " + flag + ": " + value);
    }
  }

  private static String parseHex64(String value, String flag) {
    String lower = value.trim().toLowerCase(Locale.ROOT);
    if (!SnapshotLabelIndex.isLowerHex64(lower)) {
      throw new IllegalArgumentException(flag + " must be a 64-character hex SHA-256 digest");
    }
    return lower;
  }

  private static OutputFormat parseFormat(String value) {
    return switch (value.toLowerCase(Locale.ROOT)) {
      case "json" -> OutputFormat.JSON;
      case "jsonl" -> OutputFormat.JSONL;
      case "text" -> OutputFormat.TEXT;
      default -> throw new IllegalArgumentException("Unsupported --format '" + value + "' (expected json, jsonl, or text)");
    };
  }

  public static void printUsage(PrintStream out) {
    out.println("""
        CEDAR Snapshot Label-Index Maintenance CLI (schema: cedar.snapshot-label-index.v1)

        Inspect and safely repair standard SnapshotLabelIndex companions (.label-index/*.fts5 + .sha256)
        without modifying immutable snapshot bytes, catalog.sqlite, release IDs, or active latest tags.

        Entry points (callable from the shaded application JAR):
          java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndexCli <command> [options]
          java -cp "$JAR" org.metadatacenter.terms.store.SnapshotLabelIndex <command> [options]

        Commands:
          inspect --catalog <PATH> --acronym <ACR> --version <VERSION_ID> [guards] [--format json|jsonl|text]
              Read-only inspection of one exact catalogued release (never substitutes latest).
              Guards: --expected-source-sha256 <HEX> --expected-ontology-iri <IRI>
                      --expected-backend <BACKEND> --expected-file-hash <HEX>

          inspect --catalog <PATH> --inventory [--acronym <ACR> ...] [--limit <N>]
                  [--include-ineligible] [--format json|jsonl|text]
              Bounded read-only inventory using existing historical eligibility rules
              (non-latest, non-superseded ontology releases with >= 100,000 classes; default --limit 200).
              Inspecting one bad release never aborts remaining releases.

          repair --catalog <PATH> --acronym <ACR> --version <VERSION_ID>
                 [--apply --expected-source-sha256 <HEX>] [guards] [--allow-ineligible]
                 [--format json|jsonl|text]
              Explicit opt-in repair of one exact release. Defaults to read-only dry-run without --apply.
              With --apply, requires --expected-source-sha256 from a fresh inspect run, verifies normalized
              content hash, builds into isolated staging, proves FTS5 integrity and ordered search parity
              with a scan before atomic publication, preserves a recoverable prior pair, and verifies
              acceptance via the ordinary SnapshotStore.openForRead reader.

          help | --help | -h
              Print this usage message.

        Legacy SnapshotLabelIndex commands (preserved verbatim):
          SnapshotLabelIndex --history <CATALOG> [--apply] <ACRONYM> ...
          SnapshotLabelIndex <SNAPSHOT_PATH> [<SNAPSHOT_PATH> ...]

        Exit codes:
          0  Healthy (inspect), already healthy, or repaired successfully (repair --apply)
          2  Invalid CLI usage or unreadable/invalid catalog
          3  Repairable companion findings detected (inspect or dry-run repair)
          4  Refused, unsupported, identity/content-hash mismatch, unsafe path, or actionable failure
          5  In-progress or busy input / concurrent maintenance lock detected
          6  Repair build, publication, or post-publication verification failure (check recoveryStatus)""");
  }

  /* --------------------------------------------------------------------------------------------
   * Deterministic JSON, JSONL, and text serializers (zero external dependencies)
   * ------------------------------------------------------------------------------------------ */

  static void writeInspectionReport(
      SnapshotLabelIndexMaintenance.InspectionReport report, OutputFormat format, PrintStream out) {
    switch (format) {
      case JSON -> {
        JsonWriter j = new JsonWriter(true);
        writeInspectionObject(j, report);
        out.println(j.toString());
      }
      case JSONL -> {
        for (var release : report.releases()) {
          JsonWriter j = new JsonWriter(false);
          j.beginObject();
          j.field("schemaVersion", report.schemaVersion());
          j.field("recordType", "release");
          j.field("command", report.command());
          j.field("mode", report.mode());
          writeReleaseFields(j, release);
          j.endObject();
          out.println(j.toString());
        }
        for (var orphan : report.orphanArtifacts()) {
          JsonWriter j = new JsonWriter(false);
          j.beginObject();
          j.field("schemaVersion", report.schemaVersion());
          j.field("recordType", "orphan_artifact");
          writeOrphanFields(j, orphan);
          j.endObject();
          out.println(j.toString());
        }
        JsonWriter summary = new JsonWriter(false);
        summary.beginObject();
        summary.field("schemaVersion", report.schemaVersion());
        summary.field("recordType", "summary");
        summary.field("command", report.command());
        summary.field("mode", report.mode());
        summary.field("readOnly", report.readOnly());
        summary.field("catalog", report.catalog());
        summary.key("summary");
        writeSummaryObject(summary, report.summary());
        summary.field("exitCode", report.exitCode());
        summary.endObject();
        out.println(summary.toString());
      }
      case TEXT -> writeInspectionText(report, out);
    }
  }

  static void writeRepairResult(
      SnapshotLabelIndexMaintenance.RepairResult result, OutputFormat format, PrintStream out) {
    switch (format) {
      case JSON -> {
        JsonWriter j = new JsonWriter(true);
        writeRepairObject(j, result, false);
        out.println(j.toString());
      }
      case JSONL -> {
        JsonWriter r = new JsonWriter(false);
        writeRepairObject(r, result, true);
        out.println(r.toString());
        JsonWriter s = new JsonWriter(false);
        s.beginObject();
        s.field("schemaVersion", result.schemaVersion());
        s.field("recordType", "summary");
        s.field("command", result.command());
        s.field("dryRun", result.dryRun());
        s.field("acronym", result.acronym());
        s.field("versionId", result.versionId());
        s.field("outcome", result.outcome());
        s.field("repaired", result.repaired());
        s.field("recoveryStatus", result.recoveryStatus());
        s.field("recovered", result.recovered());
        s.field("exitCode", result.exitCode());
        s.endObject();
        out.println(s.toString());
      }
      case TEXT -> writeRepairText(result, out);
    }
  }

  private static void writeInspectionObject(JsonWriter j, SnapshotLabelIndexMaintenance.InspectionReport report) {
    j.beginObject();
    j.field("schemaVersion", report.schemaVersion());
    j.field("command", report.command());
    j.field("mode", report.mode());
    j.field("readOnly", report.readOnly());
    j.field("catalog", report.catalog());
    j.key("eligibilityRule");
    j.beginObject();
    j.field("minClasses", report.minClasses());
    j.field("excludeLatest", true);
    j.field("excludeSuperseded", true);
    j.field("includeIneligible", report.includeIneligible());
    j.fieldNullableInt("limit", report.limit());
    j.endObject();
    j.key("releases");
    j.beginArray();
    for (var release : report.releases()) {
      j.nextElement();
      j.beginObject();
      writeReleaseFields(j, release);
      j.endObject();
    }
    j.endArray();
    j.key("orphanArtifacts");
    j.beginArray();
    for (var orphan : report.orphanArtifacts()) {
      j.nextElement();
      j.beginObject();
      writeOrphanFields(j, orphan);
      j.endObject();
    }
    j.endArray();
    j.key("summary");
    writeSummaryObject(j, report.summary());
    j.field("exitCode", report.exitCode());
    j.endObject();
  }

  private static void writeRepairObject(
      JsonWriter j, SnapshotLabelIndexMaintenance.RepairResult result, boolean includeRecordType) {
    j.beginObject();
    j.field("schemaVersion", result.schemaVersion());
    if (includeRecordType) {
      j.field("recordType", "repair");
    }
    j.field("command", result.command());
    j.field("dryRun", result.dryRun());
    j.field("catalog", result.catalog());
    j.field("acronym", result.acronym());
    j.field("versionId", result.versionId());
    j.field("outcome", result.outcome());
    j.field("repaired", result.repaired());
    j.field("recoveryStatus", result.recoveryStatus());
    j.field("recovered", result.recovered());
    j.field("cleanedRunArtifacts", result.cleanedRunArtifacts());
    j.fieldNullableString("retainedRecoveryPath", result.retainedRecoveryPath());
    j.key("beforeInspection");
    j.beginObject();
    writeReleaseFields(j, result.beforeInspection());
    j.endObject();
    j.key("afterInspection");
    if (result.afterInspection() == null) {
      j.nullValue();
    } else {
      j.beginObject();
      writeReleaseFields(j, result.afterInspection());
      j.endObject();
    }
    j.key("parity");
    if (result.parity() == null) {
      j.nullValue();
    } else {
      var p = result.parity();
      j.beginObject();
      j.field("passed", p.passed());
      j.field("queriesChecked", p.queriesChecked());
      j.field("classWindowChecks", p.classWindowChecks());
      j.field("branchWindowChecks", p.branchWindowChecks());
      j.field("prefixChecks", p.prefixChecks());
      j.field("identifierProbes", p.identifierProbes());
      j.field("synonymProbes", p.synonymProbes());
      j.field("trigramActiveProbes", p.trigramActiveProbes());
      j.fieldNullableString("failureReason", p.failureReason());
      j.endObject();
    }
    j.key("publicationSemantics");
    var sem = result.publicationSemantics();
    j.beginObject();
    j.field("twoFileWindow", sem.twoFileWindow());
    j.field("openReaders", sem.openReaders());
    j.field("filesystemRequirements", sem.filesystemRequirements());
    j.field("reopenRequiredForOpenReaders", sem.reopenRequiredForOpenReaders());
    j.field("snapshotAndCatalogPreserved", sem.snapshotAndCatalogPreserved());
    j.endObject();
    j.stringListField("warnings", result.warnings());
    j.fieldNullableString("detail", result.detail());
    j.field("exitCode", result.exitCode());
    j.endObject();
  }

  private static void writeReleaseFields(JsonWriter j, SnapshotLabelIndexMaintenance.ReleaseInspection r) {
    j.field("acronym", r.acronym());
    j.field("versionId", r.versionId());
    j.field("status", r.status().wireName());
    j.field("healthy", r.healthy());
    j.field("repairable", r.repairable());
    j.field("actionable", r.actionable());
    j.field("recommendedAction", r.recommendedAction());
    j.fieldNullableString("ontologyName", r.ontologyName());
    j.fieldNullableString("ontologyIri", r.ontologyIri());
    j.fieldNullableString("backend", r.backend());
    j.fieldNullableString("declaredVersion", r.declaredVersion());
    j.fieldNullableString("releasedAt", r.releasedAt());
    j.fieldNullableString("catalogFileHash", r.catalogFileHash());
    j.fieldNullableString("snapshotPath", r.snapshotPath());
    j.fieldNullableString("companionPath", r.companionPath());
    j.fieldNullableString("manifestPath", r.manifestPath());
    j.key("eligibility");
    if (r.eligibility() == null) {
      j.nullValue();
    } else {
      var e = r.eligibility();
      j.beginObject();
      j.field("eligible", e.eligible());
      j.field("isLatest", e.isLatest());
      j.field("superseded", e.superseded());
      j.field("valueSetCollection", e.valueSetCollection());
      j.fieldNullableInt("catalogClassCount", e.catalogClassCount());
      j.field("minClasses", e.minClasses());
      j.stringListField("reasons", e.reasons());
      j.endObject();
    }
    j.fieldNullableLong("snapshotConceptCount", r.snapshotConceptCount());
    j.fieldNullableString("labelProfile", r.labelProfile());
    j.field("embeddedIndexState", r.embeddedIndexState());
    j.fieldNullableBoolean("expectedPreferredOnly", r.expectedPreferredOnly());
    j.fieldNullableBoolean("companionPreferredOnly", r.companionPreferredOnly());
    j.fieldNullableString("normalizedContentHash", r.normalizedContentHash());
    j.fieldNullableBoolean("normalizedHashMatches", r.normalizedHashMatches());
    j.fieldNullableString("sourceSha256", r.sourceSha256());
    j.fieldNullableString("manifestSourceSha256", r.manifestSourceSha256());
    j.fieldNullableBoolean("sourceDigestMatches", r.sourceDigestMatches());
    j.fieldNullableString("companionSha256", r.companionSha256());
    j.fieldNullableString("manifestCompanionSha256", r.manifestCompanionSha256());
    j.fieldNullableBoolean("companionDigestMatches", r.companionDigestMatches());
    j.fieldNullableBoolean("companionContentValid", r.companionContentValid());
    j.fieldNullableBoolean("expectedIdentityMatched", r.expectedIdentityMatched());
    j.stringListField("fallbackReasons", r.fallbackReasons());
    j.stringListField("warnings", r.warnings());
    j.stringListField("strayArtifacts", r.strayArtifacts());
    j.key("verification");
    var v = r.verification();
    j.beginObject();
    j.fieldNullableLong("sourceBytes", v.sourceBytes());
    j.field("sourceBytesHashed", v.sourceBytesHashed());
    j.fieldNullableLong("companionBytes", v.companionBytes());
    j.field("companionBytesHashed", v.companionBytesHashed());
    j.fieldNullableLong("manifestBytes", v.manifestBytes());
    j.field("totalBytesHashed", v.totalBytesHashed());
    j.field("sourceHashMs", v.sourceHashMs());
    j.field("companionHashMs", v.companionHashMs());
    j.field("contentHashMs", v.contentHashMs());
    j.field("totalInspectMs", v.totalInspectMs());
    j.endObject();
    j.fieldNullableString("detail", r.detail());
  }

  private static void writeOrphanFields(JsonWriter j, SnapshotLabelIndexMaintenance.OrphanArtifact o) {
    j.field("path", o.path());
    j.field("kind", o.kind());
    j.field("bytes", o.bytes());
    j.fieldNullableString("acronym", o.acronym());
    j.fieldNullableString("versionId", o.versionId());
    j.stringListField("details", o.details());
  }

  private static void writeSummaryObject(JsonWriter j, SnapshotLabelIndexMaintenance.InspectionSummary s) {
    j.beginObject();
    j.field("total", s.total());
    j.field("healthy", s.healthy());
    j.field("embeddedVerified", s.embeddedVerified());
    j.field("healthyCompanion", s.healthyCompanion());
    j.field("repairable", s.repairable());
    j.field("unsupported", s.unsupported());
    j.field("inProgressOrBusy", s.inProgressOrBusy());
    j.field("actionableFailures", s.actionableFailures());
    j.field("orphanArtifacts", s.orphanArtifacts());
    j.field("totalEligibleBeforeLimit", s.totalEligibleBeforeLimit());
    j.field("truncated", s.truncated());
    j.key("byStatus");
    j.beginObject();
    for (Map.Entry<String, Integer> e : s.byStatus().entrySet()) {
      j.field(e.getKey(), e.getValue());
    }
    j.endObject();
    j.field("totalSourceBytesHashed", s.totalSourceBytesHashed());
    j.field("totalCompanionBytesHashed", s.totalCompanionBytesHashed());
    j.field("totalBytesHashed", s.totalBytesHashed());
    j.field("totalDurationMs", s.totalDurationMs());
    j.endObject();
  }

  private static void writeInspectionText(SnapshotLabelIndexMaintenance.InspectionReport report, PrintStream out) {
    out.printf(Locale.ROOT, "inspect (%s) catalog=%s exit=%d%n",
        report.mode(), report.catalog(), report.exitCode());
    for (var r : report.releases()) {
      out.printf(Locale.ROOT, "  %s@%s status=%s action=%s sourceSha256=%s bytesHashed=%d%n",
          r.acronym(), r.versionId(), r.status().wireName(), r.recommendedAction(),
          r.sourceSha256() == null ? "-" : r.sourceSha256(),
          r.verification().totalBytesHashed());
      if (r.detail() != null) {
        out.println("    detail: " + r.detail());
      }
    }
    for (var o : report.orphanArtifacts()) {
      out.printf(Locale.ROOT, "  artifact path=%s kind=%s bytes=%d%n", o.path(), o.kind(), o.bytes());
    }
    var s = report.summary();
    out.printf(Locale.ROOT,
        "summary: total=%d healthy=%d repairable=%d busy=%d actionable=%d orphans=%d bytesHashed=%d durationMs=%d%n",
        s.total(), s.healthy(), s.repairable(), s.inProgressOrBusy(), s.actionableFailures(),
        s.orphanArtifacts(), s.totalBytesHashed(), s.totalDurationMs());
  }

  private static void writeRepairText(SnapshotLabelIndexMaintenance.RepairResult result, PrintStream out) {
    out.printf(Locale.ROOT, "repair %s@%s dryRun=%s outcome=%s repaired=%s recovery=%s exit=%d%n",
        result.acronym(), result.versionId(), result.dryRun(), result.outcome(),
        result.repaired(), result.recoveryStatus(), result.exitCode());
    if (result.parity() != null) {
      var p = result.parity();
      out.printf(Locale.ROOT, "  parity: passed=%s queries=%d classWindows=%d branchWindows=%d prefixes=%d ids=%d synonyms=%d%n",
          p.passed(), p.queriesChecked(), p.classWindowChecks(), p.branchWindowChecks(),
          p.prefixChecks(), p.identifierProbes(), p.synonymProbes());
    }
    if (result.detail() != null) {
      out.println("  detail: " + result.detail());
    }
  }

  private static final class JsonWriter {
    private final boolean pretty;
    private final StringBuilder sb = new StringBuilder(512);
    private final List<Boolean> firstInContainer = new ArrayList<>();
    private int depth = 0;

    JsonWriter(boolean pretty) {
      this.pretty = pretty;
    }

    void beginObject() {
      sb.append('{');
      firstInContainer.add(Boolean.TRUE);
      depth++;
    }

    void endObject() {
      boolean empty = Boolean.TRUE.equals(firstInContainer.remove(firstInContainer.size() - 1));
      depth--;
      if (pretty && !empty) {
        newline();
      }
      sb.append('}');
    }

    void beginArray() {
      sb.append('[');
      firstInContainer.add(Boolean.TRUE);
      depth++;
    }

    void endArray() {
      boolean empty = Boolean.TRUE.equals(firstInContainer.remove(firstInContainer.size() - 1));
      depth--;
      if (pretty && !empty) {
        newline();
      }
      sb.append(']');
    }

    void nextElement() {
      int top = firstInContainer.size() - 1;
      if (Boolean.TRUE.equals(firstInContainer.get(top))) {
        firstInContainer.set(top, Boolean.FALSE);
      } else {
        sb.append(',');
      }
      if (pretty) {
        newline();
      }
    }

    void key(String name) {
      nextElement();
      stringValue(name);
      sb.append(pretty ? ": " : ":");
    }

    void field(String name, String value) {
      key(name);
      stringValue(value);
    }

    void fieldNullableString(String name, @Nullable String value) {
      key(name);
      if (value == null) nullValue();
      else stringValue(value);
    }

    void field(String name, boolean value) {
      key(name);
      sb.append(value ? "true" : "false");
    }

    void fieldNullableBoolean(String name, @Nullable Boolean value) {
      key(name);
      if (value == null) nullValue();
      else sb.append(value ? "true" : "false");
    }

    void field(String name, int value) {
      key(name);
      sb.append(value);
    }

    void fieldNullableInt(String name, @Nullable Integer value) {
      key(name);
      if (value == null) nullValue();
      else sb.append(value.intValue());
    }

    void field(String name, long value) {
      key(name);
      sb.append(value);
    }

    void fieldNullableLong(String name, @Nullable Long value) {
      key(name);
      if (value == null) nullValue();
      else sb.append(value.longValue());
    }

    void stringListField(String name, List<String> values) {
      key(name);
      beginArray();
      for (String v : values) {
        nextElement();
        stringValue(v);
      }
      endArray();
    }

    void nullValue() {
      sb.append("null");
    }

    private void stringValue(String s) {
      sb.append('"');
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        switch (c) {
          case '"' -> sb.append("\\\"");
          case '\\' -> sb.append("\\\\");
          case '\b' -> sb.append("\\b");
          case '\f' -> sb.append("\\f");
          case '\n' -> sb.append("\\n");
          case '\r' -> sb.append("\\r");
          case '\t' -> sb.append("\\t");
          default -> {
            if (c < 0x20) {
              sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            } else {
              sb.append(c);
            }
          }
        }
      }
      sb.append('"');
    }

    private void newline() {
      sb.append('\n');
      for (int i = 0; i < depth; i++) {
        sb.append("  ");
      }
    }

    @Override
    public String toString() {
      return sb.toString();
    }
  }
}
