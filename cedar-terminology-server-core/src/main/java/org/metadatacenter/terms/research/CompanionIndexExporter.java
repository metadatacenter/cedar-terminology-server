package org.metadatacenter.terms.research;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import org.jspecify.annotations.Nullable;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Bounded-memory, disk-backed streaming adapter that verifies companion {@code evidence.sqlite}
 * directories and materializes their definitions directly into a version-1 CEDAR Research SQLite
 * staging index without loading all members into JVM heap or writing an intermediate JSON file.
 *
 * <p>Opens every source companion database strictly read-only and never mutates source runs.
 */
public final class CompanionIndexExporter implements AutoCloseable {
  public static final String EXPORTER_VERSION = "1.0.0";
  private static final int STREAM_BATCH_SIZE = 2048;
  private static final int PARENT_LRU_CAP = 4096;
  private static final Set<String> REQUIRED_TARGET_TABLES = Set.of(
      "evaluations", "evaluation_sides", "member_evidence"
  );
  private static final List<String> DIFF_COUNT_KEYS = List.of(
      "added", "removed", "shared", "labelsChanged", "metadataChanged", "pathsChanged"
  );

  public record ExpectedSnapshot(
      String acronym,
      String version,
      String sqlite,
      @Nullable String source
  ) {}

  public record ExportRequest(
      String evidenceDir,
      String fingerprint,
      String expectedManifestSha256,
      String expectedSummarySha256,
      String expectedEvidenceSha256,
      @Nullable String expectedAddedSha256,
      @Nullable String expectedRemovedSha256,
      @Nullable String expectedCorpus,
      @Nullable String expectedScope,
      @Nullable String expectedPolicy,
      @Nullable String expectedMode,
      @Nullable Boolean expectedLargeOntologies,
      @Nullable Map<String, String> expectedBefore,
      @Nullable Map<String, String> expectedAfter,
      @Nullable String expectedUpgradePinsFor,
      @Nullable String expectedCatalogSha256,
      @Nullable List<ExpectedSnapshot> expectedSnapshots,
      @Nullable Boolean verifyJsonl,
      @Nullable Long timeoutMillis
  ) {}

  public record ExportResult(
      String fingerprint,
      String status,
      String beforeStatus,
      String afterStatus,
      String engineVersion,
      int schemaVersion,
      String mode,
      String manifestSha256,
      String summarySha256,
      String evidenceSha256,
      @Nullable String addedSha256,
      @Nullable String removedSha256,
      @Nullable String orderedInputsSha256,
      long beforeMemberCount,
      long afterMemberCount,
      long beforeWitnessCount,
      long afterWitnessCount,
      String exporterClass,
      String exporterVersion,
      long elapsedMillis
  ) {}

  private record SourceSpecRow(
      int sourceId,
      String kind,
      int ordinal,
      String acronym,
      @Nullable String declared,
      String binding,
      @Nullable String resolved,
      String target,
      int maxDepth,
      String status,
      @Nullable Long memberCount,
      @Nullable String sqliteSha256,
      @Nullable String sourceFileHash
  ) {}

  private record ParentNode(String iri, @Nullable Long parentTid) {}

  private record ActionCounts(long deletedCount, long movedCount, long movedAbsentCount) {}

  private record StreamSideResult(long distinctMembers, long witnesses) {}

  private final Path targetDbPath;
  private final Connection targetConn;
  private final long maxTempBytes;
  private final long defaultTimeoutMillis;
  private final ImpactLimits.CancellationToken cancellation;
  private final PreparedStatement insertEvalStmt;
  private final PreparedStatement insertSideStmt;
  private final PreparedStatement updateSideCountStmt;
  private final PreparedStatement insertMemberStmt;

  private CompanionIndexExporter(
      Path targetDbPath,
      Connection targetConn,
      long maxTempBytes,
      long defaultTimeoutMillis,
      ImpactLimits.CancellationToken cancellation
  ) throws SQLException {
    this.targetDbPath = targetDbPath;
    this.targetConn = targetConn;
    this.maxTempBytes = maxTempBytes;
    this.defaultTimeoutMillis = defaultTimeoutMillis;
    this.cancellation = cancellation;
    this.insertEvalStmt = targetConn.prepareStatement(
        "INSERT INTO evaluations (fingerprint, difference_status, changes_json) VALUES (?, ?, ?)"
    );
    this.insertSideStmt = targetConn.prepareStatement(
        "INSERT INTO evaluation_sides (fingerprint, side, status, member_count, metadata_json) "
            + "VALUES (?, ?, ?, ?, ?)"
    );
    this.updateSideCountStmt = targetConn.prepareStatement(
        "UPDATE evaluation_sides SET member_count = ? WHERE fingerprint = ? AND side = ?"
    );
    this.insertMemberStmt = targetConn.prepareStatement(
        "INSERT INTO member_evidence (fingerprint, side, iri, evidence_json) VALUES (?, ?, ?, ?)"
    );
  }

  public static CompanionIndexExporter open(
      Path targetDbPath,
      long maxTempBytes,
      int sqliteCacheKib,
      long defaultTimeoutMillis,
      ImpactLimits.CancellationToken cancellation
  ) {
    Objects.requireNonNull(targetDbPath, "targetDbPath");
    Objects.requireNonNull(cancellation, "cancellation");
    if (maxTempBytes < 65_536L) {
      throw new ImpactLimits.InvalidInputException("maxTempBytes must be at least 65536");
    }
    if (sqliteCacheKib < 256) {
      throw new ImpactLimits.InvalidInputException("sqliteCacheKib must be at least 256");
    }
    if (defaultTimeoutMillis < 1L) {
      throw new ImpactLimits.InvalidInputException("timeoutMillis must be positive");
    }
    Path normalized = targetDbPath.toAbsolutePath().normalize();
    if (Files.isSymbolicLink(normalized) || !Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
      throw new ImpactLimits.InvalidInputException("Target staging database must be an existing regular file");
    }

    Connection conn = null;
    try {
      SQLiteConfig cfg = new SQLiteConfig();
      cfg.resetOpenMode(SQLiteOpenMode.CREATE);
      cfg.setOpenMode(SQLiteOpenMode.READWRITE);
      cfg.setOpenMode(SQLiteOpenMode.OPEN_URI);
      String uri = "jdbc:sqlite:" + normalized.toUri().toASCIIString();
      conn = DriverManager.getConnection(uri, cfg.toProperties());
      try (Statement st = conn.createStatement()) {
        st.execute("PRAGMA journal_mode = DELETE");
        st.execute("PRAGMA synchronous = NORMAL");
        st.execute("PRAGMA locking_mode = EXCLUSIVE");
        st.execute("PRAGMA temp_store = FILE");
        st.execute("PRAGMA cache_size = -" + sqliteCacheKib);
        st.execute("PRAGMA foreign_keys = ON");
      }
      verifyTargetSchema(conn);
      conn.setAutoCommit(false);
      return new CompanionIndexExporter(normalized, conn, maxTempBytes, defaultTimeoutMillis, cancellation);
    } catch (ImpactLimits.ImpactException e) {
      closeQuietly(conn);
      throw e;
    } catch (SQLException e) {
      closeQuietly(conn);
      throw new ImpactLimits.OperationalFailureException("Failed to open target staging database: " + e.getMessage(), e);
    }
  }

  /**
   * Persistent NDJSON CLI entry point invoked via {@code ResearchReplay --companion-export}.
   * Reads one {@link ExportRequest} JSON object per line from stdin and writes one {@link ExportResult}
   * JSON line to stdout.
   */
  public static int runCli(String[] args) {
    Path targetDb = null;
    long maxTempBytes = ImpactLimits.DEFAULT_MAX_TEMP_BYTES;
    int sqliteCacheKib = ImpactLimits.DEFAULT_SQLITE_CACHE_KIB;
    long timeoutMillis = ImpactLimits.DEFAULT_TIMEOUT_MILLIS;

    try {
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--target-db" -> targetDb = Path.of(requireArg(args, ++i, "--target-db"));
          case "--max-temp-bytes" -> maxTempBytes = Long.parseLong(requireArg(args, ++i, "--max-temp-bytes"));
          case "--sqlite-cache-kib" -> sqliteCacheKib = Integer.parseInt(requireArg(args, ++i, "--sqlite-cache-kib"));
          case "--timeout-millis" -> timeoutMillis = Long.parseLong(requireArg(args, ++i, "--timeout-millis"));
          default -> throw new ImpactLimits.InvalidInputException("Unknown flag: " + args[i]);
        }
      }
      if (targetDb == null) {
        throw new ImpactLimits.InvalidInputException("--target-db is required");
      }
    } catch (ImpactLimits.ImpactException e) {
      System.err.println("error: " + e.getMessage());
      return e.exitCode();
    } catch (NumberFormatException e) {
      System.err.println("error: invalid numeric argument");
      return 2;
    }

    ImpactLimits.CancellationToken cancellation = new ImpactLimits.CancellationToken();
    Thread shutdownHook = new Thread(cancellation::cancel, "cedar-companion-export-cleanup");
    Runtime.getRuntime().addShutdownHook(shutdownHook);

    int exitCode = 0;
    try (CompanionIndexExporter exporter = open(targetDb, maxTempBytes, sqliteCacheKib, timeoutMillis, cancellation);
         BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      var mapper = ResearchJson.mapper();
      for (String line; (line = reader.readLine()) != null; ) {
        cancellation.checkCancelled();
        if (line.isBlank()) {
          continue;
        }
        JsonNode node = ResearchJson.readTreeStrict(line);
        if (!node.isObject()) {
          throw new ImpactLimits.InvalidInputException("Export request must be a JSON object");
        }
        ExportRequest req = mapper.treeToValue(node, ExportRequest.class);
        ExportResult result = exporter.exportDefinition(req);
        System.out.println(ResearchJson.toCompactJson(result));
        if (System.out.checkError()) {
          throw new IOException("Export output stream closed");
        }
      }
    } catch (ImpactLimits.ImpactException e) {
      System.err.println("error: " + e.getMessage());
      exitCode = e.exitCode();
    } catch (Exception e) {
      System.err.println("error: " + e.getMessage());
      exitCode = 5;
    } finally {
      try {
        Runtime.getRuntime().removeShutdownHook(shutdownHook);
      } catch (IllegalStateException ignored) {
        // JVM shutting down
      }
    }
    return exitCode;
  }

  public ExportResult exportDefinition(ExportRequest req) {
    long startNanos = System.nanoTime();
    Objects.requireNonNull(req, "request");
    long timeoutMs = req.timeoutMillis() != null ? req.timeoutMillis() : defaultTimeoutMillis;
    if (timeoutMs < 1L) {
      throw new ImpactLimits.InvalidInputException("timeoutMillis must be positive");
    }
    long deadlineNanos = startNanos + Math.min(timeoutMs, Long.MAX_VALUE / 2_000_000L) * 1_000_000L;
    checkSafeguards(deadlineNanos);

    validateRequestFields(req);
    Path evidenceDir = Path.of(req.evidenceDir()).toAbsolutePath().normalize();
    if (Files.isSymbolicLink(evidenceDir) || !Files.isDirectory(evidenceDir, LinkOption.NOFOLLOW_LINKS)) {
      throw new ImpactLimits.InvalidInputException("Companion evidence directory is missing or linked");
    }

    Path manifestPath = requireRegularNoSymlink(evidenceDir, "manifest.json");
    Path summaryPath = requireRegularNoSymlink(evidenceDir, "summary.json");
    Path sqlitePath = requireRegularNoSymlink(evidenceDir, "evidence.sqlite");
    Path addedPath = evidenceDir.resolve("added.jsonl");
    Path removedPath = evidenceDir.resolve("removed.jsonl");
    if (Files.exists(addedPath, LinkOption.NOFOLLOW_LINKS)) {
      requireRegularNoSymlink(evidenceDir, "added.jsonl");
    }
    if (Files.exists(removedPath, LinkOption.NOFOLLOW_LINKS)) {
      requireRegularNoSymlink(evidenceDir, "removed.jsonl");
    }

    String manifestShaBefore;
    String summaryShaBefore;
    String evidenceShaBefore;
    String addedShaBefore = null;
    String removedShaBefore = null;
    try {
      manifestShaBefore = ResearchJson.sha256File(manifestPath);
      summaryShaBefore = ResearchJson.sha256File(summaryPath);
      evidenceShaBefore = ResearchJson.sha256File(sqlitePath);
      if (Files.exists(addedPath, LinkOption.NOFOLLOW_LINKS)) {
        addedShaBefore = ResearchJson.sha256File(addedPath);
      }
      if (Files.exists(removedPath, LinkOption.NOFOLLOW_LINKS)) {
        removedShaBefore = ResearchJson.sha256File(removedPath);
      }
    } catch (IOException e) {
      throw new ImpactLimits.OperationalFailureException("Failed hashing companion evidence artifacts", e);
    }

    requireDigestMatch(manifestShaBefore, req.expectedManifestSha256(), "manifest.json");
    requireDigestMatch(summaryShaBefore, req.expectedSummarySha256(), "summary.json");
    requireDigestMatch(evidenceShaBefore, req.expectedEvidenceSha256(), "evidence.sqlite");

    boolean verifyJsonl = req.verifyJsonl() == null || req.verifyJsonl();
    ImpactEvidenceReader.VerificationReport report = ImpactEvidenceReader.verify(evidenceDir, null, verifyJsonl);
    if (!report.valid()) {
      throw new ImpactLimits.OperationalFailureException(
          "Companion evidence verification failed: " + String.join("; ", report.errors())
      );
    }

    try (ImpactEvidenceReader reader = ImpactEvidenceReader.openVerified(evidenceDir)) {
      Connection evConn = reader.connection();
      JsonNode manifest = reader.manifest();
      JsonNode summary = reader.summary();

      String overallStatus = summary.path("status").asText("");
      if ("complete".equals(overallStatus)) {
        if (addedShaBefore == null || removedShaBefore == null) {
          throw new ImpactLimits.OperationalFailureException("Complete companion evidence is missing delta files");
        }
        if (req.expectedAddedSha256() != null) {
          requireDigestMatch(addedShaBefore, req.expectedAddedSha256(), "added.jsonl");
        }
        if (req.expectedRemovedSha256() != null) {
          requireDigestMatch(removedShaBefore, req.expectedRemovedSha256(), "removed.jsonl");
        }
      } else if ("unavailable".equals(overallStatus)) {
        if (addedShaBefore != null || removedShaBefore != null) {
          throw new ImpactLimits.OperationalFailureException("Unavailable companion evidence must not contain delta files");
        }
        if (req.expectedAddedSha256() != null || req.expectedRemovedSha256() != null) {
          throw new ImpactLimits.InvalidInputException("Unavailable companion evidence cannot expect delta digests");
        }
      } else {
        throw new ImpactLimits.OperationalFailureException("Unsupported companion comparison status: " + overallStatus);
      }

      String engineVersion = manifest.path("engineVersion").asText("");
      int schemaVersion = manifest.path("schemaVersion").asInt(-1);
      boolean legacyV100 = "1.0.0".equals(engineVersion);
      String effectiveMode = legacyV100 ? "large-branches" : manifest.path("mode").asText("");
      boolean largeOntologies = !legacyV100 && "large-branches+large-ontologies".equals(effectiveMode);
      int maxPathDepth = manifest.path("limits").path("maxPathDepth").asInt(ImpactLimits.DEFAULT_MAX_PATH_DEPTH);
      if (maxPathDepth < 1) {
        throw new ImpactLimits.OperationalFailureException("Invalid companion maxPathDepth");
      }

      verifyCrossBindings(req, manifest, summary, evConn, legacyV100, effectiveMode, largeOntologies);

      JsonNode beforeSideSummary = summary.path("sides").path("before");
      JsonNode afterSideSummary = summary.path("sides").path("after");
      if (!beforeSideSummary.isObject() || !afterSideSummary.isObject()) {
        throw new ImpactLimits.OperationalFailureException("Companion summary.json must include before and after sides");
      }
      String beforeStatus = requireSideStatus(beforeSideSummary.path("status").asText(""), "before");
      String afterStatus = requireSideStatus(afterSideSummary.path("status").asText(""), "after");

      if ("complete".equals(overallStatus)) {
        if (!"complete".equals(beforeStatus) || !"complete".equals(afterStatus)) {
          throw new ImpactLimits.OperationalFailureException("Complete comparison requires complete before and after sides");
        }
      } else {
        if ("complete".equals(beforeStatus) && "complete".equals(afterStatus)) {
          throw new ImpactLimits.OperationalFailureException(
              "Unavailable comparison cannot have both sides marked complete"
          );
        }
      }

      Map<Integer, SourceSpecRow> beforeSources = loadSourceSpecs(evConn, "before");
      Map<Integer, SourceSpecRow> afterSources = loadSourceSpecs(evConn, "after");
      verifySourceSpecsAgainstSummaryAndSnapshots(beforeSources, beforeSideSummary, manifest, "before");
      verifySourceSpecsAgainstSummaryAndSnapshots(afterSources, afterSideSummary, manifest, "after");

      List<String> beforeDiags = loadSideDiagnostics(evConn, "before");
      List<String> afterDiags = loadSideDiagnostics(evConn, "after");
      verifyDiagnosticsMatchSummary(beforeDiags, beforeSideSummary, "before");
      verifyDiagnosticsMatchSummary(afterDiags, afterSideSummary, "after");

      verifyProbesAgainstSqlite(evConn, summary);

      ActionCounts beforeActions = loadActionCounts(evConn, "before");
      ActionCounts afterActions = loadActionCounts(evConn, "after");

      String orderedInputsSha = legacyV100
          ? null
          : manifest.path("inputs").path("orderedInputsSha256").asText(null);

      String diffStatus = "complete".equals(overallStatus) ? "complete" : "unavailable";
      String changesJson = buildChangesJson(summary, diffStatus);

      String beforeMetaJson = buildSideMetadataJson(
          beforeStatus, beforeSources, beforeDiags, summary, "before",
          overallStatus, req.fingerprint(), engineVersion, schemaVersion, effectiveMode,
          manifestShaBefore, summaryShaBefore, evidenceShaBefore, addedShaBefore, removedShaBefore,
          orderedInputsSha, beforeActions
      );
      String afterMetaJson = buildSideMetadataJson(
          afterStatus, afterSources, afterDiags, summary, "after",
          overallStatus, req.fingerprint(), engineVersion, schemaVersion, effectiveMode,
          manifestShaBefore, summaryShaBefore, evidenceShaBefore, addedShaBefore, removedShaBefore,
          orderedInputsSha, afterActions
      );

      boolean hasWitnessIdx = hasIndex(evConn, "idx_witness_tid_side");
      StreamSideResult beforeStream;
      StreamSideResult afterStream;
      try {
        checkDiskBudget(deadlineNanos);

        insertEvalStmt.setString(1, req.fingerprint());
        insertEvalStmt.setString(2, diffStatus);
        insertEvalStmt.setString(3, changesJson);
        insertEvalStmt.executeUpdate();

        insertSideRow(req.fingerprint(), "before", beforeStatus, beforeMetaJson);
        insertSideRow(req.fingerprint(), "after", afterStatus, afterMetaJson);

        beforeStream = streamSideMembers(
            evConn, req.fingerprint(), "before", beforeSources, maxPathDepth, hasWitnessIdx, deadlineNanos
        );
        verifySideCounts("before", beforeStatus, beforeSideSummary, summary.get("before"), beforeStream.distinctMembers());
        updateSideCount(req.fingerprint(), "before", beforeStream.distinctMembers());

        afterStream = streamSideMembers(
            evConn, req.fingerprint(), "after", afterSources, maxPathDepth, hasWitnessIdx, deadlineNanos
        );
        verifySideCounts("after", afterStatus, afterSideSummary, summary.get("after"), afterStream.distinctMembers());
        updateSideCount(req.fingerprint(), "after", afterStream.distinctMembers());

        if ("complete".equals(overallStatus)) {
          verifyCompleteDiffInvariants(
              evConn, req.fingerprint(), summary, beforeStream.distinctMembers(), afterStream.distinctMembers(), deadlineNanos
          );
        }

        targetConn.commit();
        checkDiskBudget(deadlineNanos);
      } catch (SQLException | IOException | RuntimeException e) {
        try {
          targetConn.rollback();
        } catch (SQLException ignored) {
          // Best-effort rollback
        }
        if (e instanceof ImpactLimits.ImpactException ie) {
          throw ie;
        }
        if (cancellation.isCancelled()) {
          throw new ImpactLimits.CancelledException("Companion export cancelled", e);
        }
        throw new ImpactLimits.OperationalFailureException("Failed streaming companion definition: " + e.getMessage(), e);
      }

      // Post-export stability check: ensure no source companion file mutated while streaming.
      verifyPostExportStability(
          manifestPath, manifestShaBefore,
          summaryPath, summaryShaBefore,
          sqlitePath, evidenceShaBefore,
          addedPath, addedShaBefore,
          removedPath, removedShaBefore
      );

      long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
      return new ExportResult(
          req.fingerprint(),
          overallStatus,
          beforeStatus,
          afterStatus,
          engineVersion,
          schemaVersion,
          effectiveMode,
          manifestShaBefore,
          summaryShaBefore,
          evidenceShaBefore,
          addedShaBefore,
          removedShaBefore,
          orderedInputsSha,
          beforeStream.distinctMembers(),
          afterStream.distinctMembers(),
          beforeStream.witnesses(),
          afterStream.witnesses(),
          CompanionIndexExporter.class.getName(),
          EXPORTER_VERSION,
          elapsedMillis
      );
    } catch (SQLException e) {
      if (cancellation.isCancelled()) {
        throw new ImpactLimits.CancelledException("Companion export cancelled during SQLite read", e);
      }
      throw new ImpactLimits.OperationalFailureException("Failed reading companion evidence: " + e.getMessage(), e);
    }
  }

  private void insertSideRow(String fingerprint, String side, String status, String metadataJson) throws SQLException {
    insertSideStmt.setString(1, fingerprint);
    insertSideStmt.setString(2, side);
    insertSideStmt.setString(3, status);
    insertSideStmt.setLong(4, 0L);
    insertSideStmt.setString(5, metadataJson);
    insertSideStmt.executeUpdate();
  }

  private void updateSideCount(String fingerprint, String side, long memberCount) throws SQLException {
    updateSideCountStmt.setLong(1, memberCount);
    updateSideCountStmt.setString(2, fingerprint);
    updateSideCountStmt.setString(3, side);
    updateSideCountStmt.executeUpdate();
  }

  private StreamSideResult streamSideMembers(
      Connection evConn,
      String fingerprint,
      String side,
      Map<Integer, SourceSpecRow> sourceSpecs,
      int maxPathDepth,
      boolean hasWitnessIdx,
      long deadlineNanos
  ) throws SQLException, IOException {
    String sql = hasWitnessIdx
        ? "SELECT t.tid, t.iri, w.source_id, w.parent_tid, w.pref_label, w.obsolete, w.replaced_by "
            + "FROM term_dict t "
            + "CROSS JOIN witness w INDEXED BY idx_witness_tid_side "
            + "  ON w.tid = t.tid AND w.side = ? AND w.included = 1 AND w.masked_by_delete = 0 "
            + "ORDER BY t.iri COLLATE BINARY ASC, w.source_id ASC"
        : "SELECT t.tid, t.iri, w.source_id, w.parent_tid, w.pref_label, w.obsolete, w.replaced_by "
            + "FROM term_dict t "
            + "JOIN witness w "
            + "  ON w.tid = t.tid AND w.side = ? AND w.included = 1 AND w.masked_by_delete = 0 "
            + "ORDER BY t.iri COLLATE BINARY ASC, w.source_id ASC";

    Map<String, ParentNode> parentCache = new LinkedHashMap<>(PARENT_LRU_CAP + 1, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<String, ParentNode> eldest) {
        return size() > PARENT_LRU_CAP;
      }
    };

    long distinctMembers = 0L;
    long totalWitnesses = 0L;
    int pendingBatch = 0;

    ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
    var jsonFactory = ResearchJson.mapper().getFactory();
    JsonGenerator gen = null;
    String currentIri = null;
    String previousCommittedIri = null;

    try (PreparedStatement ps = evConn.prepareStatement(sql);
         PreparedStatement parentPs = evConn.prepareStatement(
             "SELECT t.iri, w.parent_tid FROM witness w JOIN term_dict t ON t.tid = w.tid "
                 + "WHERE w.side = ? AND w.source_id = ? AND w.tid = ?")) {
      ps.setString(1, side);
      cancellation.registerStatement(ps);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if ((totalWitnesses & 1023L) == 0L) {
            checkSafeguards(deadlineNanos);
          }
          String iri = rs.getString(2);
          int sourceId = rs.getInt(3);
          long rawParentTid = rs.getLong(4);
          Long parentTid = rs.wasNull() ? null : rawParentTid;
          String prefLabel = rs.getString(5);
          boolean obsolete = rs.getInt(6) != 0;
          String replacedBy = rs.getString(7);

          if (currentIri == null || !currentIri.equals(iri)) {
            if (currentIri != null && gen != null) {
              gen.writeEndArray();
              gen.close();
              gen = null;
              queueMemberInsert(fingerprint, side, currentIri, buf.toString(StandardCharsets.UTF_8));
              previousCommittedIri = currentIri;
              distinctMembers++;
              if (++pendingBatch >= STREAM_BATCH_SIZE) {
                executeMemberBatch(deadlineNanos);
                pendingBatch = 0;
              }
            }
            if (previousCommittedIri != null
                && ResearchJson.UTF8_UNSIGNED_ORDER.compare(previousCommittedIri, iri) >= 0) {
              throw new ImpactLimits.OperationalFailureException(
                  "Witness stream for side '" + side + "' is not strictly sorted in binary UTF-8 order"
              );
            }
            currentIri = iri;
            buf.reset();
            gen = jsonFactory.createGenerator(buf, JsonEncoding.UTF8);
            gen.writeStartArray();
          }

          SourceSpecRow spec = sourceSpecs.get(sourceId);
          if (spec == null) {
            throw new ImpactLimits.OperationalFailureException(
                "Witness references missing source_spec row: side=" + side + " source_id=" + sourceId
            );
          }

          List<String> path = reconstructPathFast(
              parentPs, parentCache, side, sourceId, iri, parentTid, maxPathDepth
          );

          writeWitnessEntry(Objects.requireNonNull(gen), spec, path, prefLabel, obsolete, replacedBy);
          totalWitnesses++;
        }
      } finally {
        cancellation.clearStatement(ps);
      }

      if (currentIri != null && gen != null) {
        gen.writeEndArray();
        gen.close();
        gen = null;
        queueMemberInsert(fingerprint, side, currentIri, buf.toString(StandardCharsets.UTF_8));
        distinctMembers++;
        pendingBatch++;
      }
      if (pendingBatch > 0) {
        executeMemberBatch(deadlineNanos);
      }
    } finally {
      if (gen != null) {
        try {
          gen.close();
        } catch (IOException ignored) {
          // Best-effort cleanup
        }
      }
    }

    return new StreamSideResult(distinctMembers, totalWitnesses);
  }

  private void queueMemberInsert(String fingerprint, String side, String iri, String evidenceJson) throws SQLException {
    insertMemberStmt.setString(1, fingerprint);
    insertMemberStmt.setString(2, side);
    insertMemberStmt.setString(3, iri);
    insertMemberStmt.setString(4, evidenceJson);
    insertMemberStmt.addBatch();
  }

  private void executeMemberBatch(long deadlineNanos) throws SQLException {
    checkSafeguards(deadlineNanos);
    cancellation.registerStatement(insertMemberStmt);
    try {
      insertMemberStmt.executeBatch();
    } finally {
      cancellation.clearStatement(insertMemberStmt);
    }
    checkDiskBudget(deadlineNanos);
  }

  private static List<String> reconstructPathFast(
      PreparedStatement parentPs,
      Map<String, ParentNode> parentCache,
      String side,
      int sourceId,
      String iri,
      @Nullable Long parentTid,
      int maxPathDepth
  ) throws SQLException {
    if (parentTid == null) {
      return List.of(iri);
    }
    List<String> reversed = new ArrayList<>(4);
    reversed.add(iri);
    Long cur = parentTid;
    int maxSteps = maxPathDepth + 16;
    Set<Long> visited = null;
    while (cur != null) {
      if (reversed.size() > maxSteps) {
        throw new ImpactLimits.OperationalFailureException(
            "Corrupt witness parent chain exceeded maxPathDepth for side=" + side + " source_id=" + sourceId
        );
      }
      if (visited != null) {
        if (!visited.add(cur)) {
          throw new ImpactLimits.OperationalFailureException(
              "Cycle detected in witness parent chain for side=" + side + " source_id=" + sourceId
          );
        }
      } else if (reversed.size() > 8) {
        visited = new HashSet<>();
        visited.add(cur);
      }

      String key = sourceId + ":" + cur;
      ParentNode node = parentCache.get(key);
      if (node == null) {
        parentPs.setString(1, side);
        parentPs.setInt(2, sourceId);
        parentPs.setLong(3, cur);
        try (ResultSet rs = parentPs.executeQuery()) {
          if (!rs.next()) {
            throw new ImpactLimits.OperationalFailureException(
                "Broken witness parent pointer in evidence.sqlite for side=" + side + " source_id=" + sourceId
            );
          }
          String parentIri = rs.getString(1);
          long nextRaw = rs.getLong(2);
          Long nextParent = rs.wasNull() ? null : nextRaw;
          node = new ParentNode(parentIri, nextParent);
          parentCache.put(key, node);
        }
      }
      reversed.add(node.iri());
      cur = node.parentTid();
    }
    Collections.reverse(reversed);
    return reversed;
  }

  private static void writeWitnessEntry(
      JsonGenerator gen,
      SourceSpecRow spec,
      List<String> path,
      @Nullable String prefLabel,
      boolean obsolete,
      @Nullable String replacedBy
  ) throws IOException {
    gen.writeStartObject();
    gen.writeObjectFieldStart("source");
    gen.writeStringField("kind", spec.kind());
    gen.writeNumberField("ordinal", spec.ordinal());
    gen.writeStringField("acronym", spec.acronym());
    writeNullableString(gen, "declared", spec.declared());
    writeNullableString(gen, "resolved", spec.resolved());
    gen.writeStringField("target", spec.target());
    gen.writeNumberField("maxDepth", spec.maxDepth());
    gen.writeEndObject();
    gen.writeArrayFieldStart("path");
    for (String step : path) {
      gen.writeString(step);
    }
    gen.writeEndArray();
    writeNullableString(gen, "label", prefLabel);
    gen.writeBooleanField("obsolete", obsolete);
    writeNullableString(gen, "replacedBy", replacedBy);
    gen.writeEndObject();
  }

  private static void writeNullableString(JsonGenerator gen, String field, @Nullable String value) throws IOException {
    if (value == null) {
      gen.writeNullField(field);
    } else {
      gen.writeStringField(field, value);
    }
  }

  private void verifyCrossBindings(
      ExportRequest req,
      JsonNode manifest,
      JsonNode summary,
      Connection evConn,
      boolean legacyV100,
      String effectiveMode,
      boolean largeOntologies
  ) throws SQLException {
    if (!req.fingerprint().equals(manifest.path("fingerprint").asText(""))) {
      throw new ImpactLimits.OperationalFailureException("Companion manifest fingerprint mismatch");
    }
    if (!req.fingerprint().equals(summary.path("fingerprint").asText(""))) {
      throw new ImpactLimits.OperationalFailureException("Companion summary fingerprint mismatch");
    }

    if (req.expectedCorpus() != null) {
      String actualCorpus = textOrNull(manifest.get("corpus"));
      String summaryCorpus = textOrNull(summary.get("corpus"));
      if (!req.expectedCorpus().equals(actualCorpus) || !req.expectedCorpus().equals(summaryCorpus)) {
        throw new ImpactLimits.OperationalFailureException("Companion corpus mismatch");
      }
    }
    if (req.expectedScope() != null) {
      String actualScope = textOrNull(manifest.get("scope"));
      String summaryScope = textOrNull(summary.get("scope"));
      if (!req.expectedScope().equals(actualScope) || !req.expectedScope().equals(summaryScope)) {
        throw new ImpactLimits.OperationalFailureException("Companion scope mismatch");
      }
    }

    JsonNode reqNode = manifest.path("request");
    if (!reqNode.isObject()) {
      throw new ImpactLimits.OperationalFailureException("Companion manifest is missing request object");
    }
    if (req.expectedPolicy() != null) {
      String actualPolicy = reqNode.path("policy").asText("");
      String summaryPolicy = summary.path("policy").asText("");
      if (!req.expectedPolicy().equals(actualPolicy) || !req.expectedPolicy().equals(summaryPolicy)) {
        throw new ImpactLimits.OperationalFailureException("Companion policy mismatch");
      }
    }
    if (req.expectedMode() != null && !req.expectedMode().equals(effectiveMode)) {
      throw new ImpactLimits.OperationalFailureException(
          "Companion mode mismatch: expected " + req.expectedMode() + ", got " + effectiveMode
      );
    }
    if (req.expectedLargeOntologies() != null && req.expectedLargeOntologies().booleanValue() != largeOntologies) {
      throw new ImpactLimits.OperationalFailureException("Companion largeOntologies mismatch");
    }
    if (req.expectedBefore() != null) {
      Map<String, String> actualBefore = readStringMap(reqNode.get("before"), "manifest.request.before");
      if (!req.expectedBefore().equals(actualBefore)) {
        throw new ImpactLimits.OperationalFailureException("Companion before release map mismatch");
      }
    }
    if (req.expectedAfter() != null) {
      Map<String, String> actualAfter = readStringMap(reqNode.get("after"), "manifest.request.after");
      if (!req.expectedAfter().equals(actualAfter)) {
        throw new ImpactLimits.OperationalFailureException("Companion after release map mismatch");
      }
    }
    String actualUpgrade = textOrNull(reqNode.get("upgradePinsFor"));
    String summaryUpgrade = textOrNull(summary.get("upgradePinsFor"));
    if (!Objects.equals(req.expectedUpgradePinsFor(), actualUpgrade)
        || !Objects.equals(req.expectedUpgradePinsFor(), summaryUpgrade)) {
      throw new ImpactLimits.OperationalFailureException("Companion upgradePinsFor mismatch");
    }

    JsonNode inputs = manifest.path("inputs");
    if (!inputs.isObject()) {
      throw new ImpactLimits.OperationalFailureException("Companion manifest is missing inputs object");
    }
    if (req.expectedCatalogSha256() != null) {
      String actualCatalogSha = textOrNull(inputs.get("catalogSha256"));
      if (!req.expectedCatalogSha256().equals(actualCatalogSha)) {
        throw new ImpactLimits.OperationalFailureException("Companion catalogSha256 mismatch");
      }
    }

    // Verify constraintsSha256 and evidence.sqlite meta table
    JsonNode constraints = reqNode.get("constraints");
    if (constraints == null || !constraints.isObject()) {
      throw new ImpactLimits.OperationalFailureException("Companion manifest missing request.constraints");
    }
    String canonicalConstraints = ResearchJson.toCanonicalJson(constraints);
    String expectedConstraintsSha = ResearchJson.sha256Hex(canonicalConstraints);
    if (!expectedConstraintsSha.equals(reqNode.path("constraintsSha256").asText(""))) {
      throw new ImpactLimits.OperationalFailureException("Companion manifest constraintsSha256 mismatch");
    }

    Map<String, String> meta = loadAllMeta(evConn);
    if (!canonicalConstraints.equals(meta.get("constraints_json"))) {
      throw new ImpactLimits.OperationalFailureException("evidence.sqlite constraints_json mismatch");
    }
    String canonicalSummary = ResearchJson.toCanonicalJson(summary);
    if (!canonicalSummary.equals(meta.get("summary_json"))) {
      throw new ImpactLimits.OperationalFailureException("evidence.sqlite summary_json does not match summary.json");
    }
    if (req.expectedPolicy() != null && !req.expectedPolicy().equals(meta.get("policy"))) {
      throw new ImpactLimits.OperationalFailureException("evidence.sqlite policy mismatch");
    }
    if (req.expectedCorpus() != null && !req.expectedCorpus().equals(meta.get("corpus"))) {
      throw new ImpactLimits.OperationalFailureException("evidence.sqlite corpus mismatch");
    }
    if (req.expectedScope() != null && !req.expectedScope().equals(meta.get("scope"))) {
      throw new ImpactLimits.OperationalFailureException("evidence.sqlite scope mismatch");
    }

    // For 1.1.0+, recompute orderedInputsSha256 from manifest.request and manifest.inputs
    if (!legacyV100) {
      String recomputed = recomputeOrderedInputsSha256(reqNode, inputs);
      String declared = inputs.path("orderedInputsSha256").asText("");
      if (!recomputed.equals(declared) || !recomputed.equals(meta.get("ordered_inputs_sha256"))) {
        throw new ImpactLimits.OperationalFailureException("Companion orderedInputsSha256 verification failed");
      }
    }

    // Verify manifest snapshots against run-level expectedSnapshots
    if (req.expectedSnapshots() != null) {
      Map<String, ExpectedSnapshot> byKey = new HashMap<>();
      for (ExpectedSnapshot snap : req.expectedSnapshots()) {
        byKey.put(snap.acronym() + "\0" + snap.version(), snap);
      }
      JsonNode snaps = inputs.get("snapshots");
      if (snaps == null || !snaps.isArray()) {
        throw new ImpactLimits.OperationalFailureException("Companion manifest inputs.snapshots must be an array");
      }
      for (JsonNode s : snaps) {
        String ac = s.path("acronym").asText("");
        String ver = s.path("versionId").asText("");
        String sqliteSha = s.path("sqliteSha256").asText("");
        String srcHash = textOrNull(s.get("sourceFileHash"));
        ExpectedSnapshot expected = byKey.get(ac + "\0" + ver);
        if (expected == null) {
          throw new ImpactLimits.OperationalFailureException(
              "Companion snapshot not registered in run manifest: " + ac + "@" + ver
          );
        }
        if (!expected.sqlite().equals(sqliteSha)) {
          throw new ImpactLimits.OperationalFailureException(
              "Companion snapshot SQLite digest mismatch for " + ac + "@" + ver
          );
        }
        if (!Objects.equals(expected.source(), srcHash)) {
          throw new ImpactLimits.OperationalFailureException(
              "Companion snapshot sourceFileHash mismatch for " + ac + "@" + ver
          );
        }
      }
    }
  }

  private static String recomputeOrderedInputsSha256(JsonNode reqNode, JsonNode inputs) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("constraints", reqNode.get("constraints"));
    payload.put("before", new TreeMap<>(readStringMap(reqNode.get("before"), "request.before")));
    JsonNode afterNode = reqNode.get("after");
    payload.put("after", (afterNode == null || afterNode.isNull())
        ? null
        : new TreeMap<>(readStringMap(afterNode, "request.after")));
    payload.put("policy", reqNode.path("policy").asText(""));
    payload.put("upgradePinsFor", textOrNull(reqNode.get("upgradePinsFor")));
    payload.put("allowedAcronyms", readSortedStringList(reqNode.get("allowedAcronyms")));
    payload.put("probes", readSortedStringList(reqNode.get("probes")));
    payload.put("catalogSha256", textOrNull(inputs.get("catalogSha256")));
    payload.put("observationsSha256", textOrNull(inputs.get("observationsSha256")));
    payload.put("snapshots", inputs.get("snapshots"));
    payload.put("orderedSources", inputs.get("orderedSources"));
    return ResearchJson.sha256Hex(ResearchJson.toCanonicalJson(payload));
  }

  private static List<String> readSortedStringList(@Nullable JsonNode node) {
    if (node == null || !node.isArray()) {
      return List.of();
    }
    List<String> list = new ArrayList<>(node.size());
    for (JsonNode elem : node) {
      if (elem != null && elem.isTextual()) {
        list.add(elem.asText());
      }
    }
    list.sort(ResearchJson.UTF8_UNSIGNED_ORDER);
    return list;
  }

  private static Map<String, String> readStringMap(@Nullable JsonNode node, String label) {
    if (node == null || !node.isObject()) {
      throw new ImpactLimits.OperationalFailureException("Expected object for " + label);
    }
    Map<String, String> map = new LinkedHashMap<>();
    for (Map.Entry<String, JsonNode> e : node.properties()) {
      if (!e.getValue().isTextual()) {
        throw new ImpactLimits.OperationalFailureException("Expected string value in " + label + "." + e.getKey());
      }
      map.put(e.getKey(), e.getValue().asText());
    }
    return map;
  }

  private static Map<String, String> loadAllMeta(Connection evConn) throws SQLException {
    Map<String, String> meta = new HashMap<>();
    try (Statement st = evConn.createStatement();
         ResultSet rs = st.executeQuery("SELECT key, value FROM meta")) {
      while (rs.next()) {
        meta.put(rs.getString(1), rs.getString(2));
      }
    }
    return meta;
  }

  private static Map<Integer, SourceSpecRow> loadSourceSpecs(Connection evConn, String side) throws SQLException {
    Map<Integer, SourceSpecRow> map = new LinkedHashMap<>();
    try (PreparedStatement ps = evConn.prepareStatement(
        "SELECT source_id, kind, ordinal, acronym, declared, binding, resolved, target, max_depth, "
            + "status, member_count, sqlite_sha256, source_file_hash "
            + "FROM source_spec WHERE side = ? ORDER BY source_id ASC")) {
      ps.setString(1, side);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long rawCount = rs.getLong(11);
          Long memberCount = rs.wasNull() ? null : rawCount;
          SourceSpecRow row = new SourceSpecRow(
              rs.getInt(1),
              rs.getString(2),
              rs.getInt(3),
              rs.getString(4),
              rs.getString(5),
              rs.getString(6),
              rs.getString(7),
              rs.getString(8),
              rs.getInt(9),
              rs.getString(10),
              memberCount,
              rs.getString(12),
              rs.getString(13)
          );
          map.put(row.sourceId(), row);
        }
      }
    }
    return map;
  }

  private static void verifySourceSpecsAgainstSummaryAndSnapshots(
      Map<Integer, SourceSpecRow> sourceSpecs,
      JsonNode sideSummary,
      JsonNode manifest,
      String side
  ) {
    JsonNode summarySources = sideSummary.get("sources");
    if (summarySources == null || !summarySources.isArray()) {
      throw new ImpactLimits.OperationalFailureException("Companion summary missing sources for side " + side);
    }

    Map<String, String> snapSqliteByKey = new HashMap<>();
    Map<String, @Nullable String> snapSourceHashByKey = new HashMap<>();
    JsonNode snaps = manifest.path("inputs").get("snapshots");
    if (snaps != null && snaps.isArray()) {
      for (JsonNode s : snaps) {
        String key = s.path("acronym").asText("") + "\0" + s.path("versionId").asText("");
        snapSqliteByKey.put(key, s.path("sqliteSha256").asText(""));
        snapSourceHashByKey.put(key, textOrNull(s.get("sourceFileHash")));
      }
    }

    List<SourceSpecRow> nonMove = new ArrayList<>();
    for (SourceSpecRow row : sourceSpecs.values()) {
      if (row.sqliteSha256() != null && row.resolved() != null) {
        String key = row.acronym() + "\0" + row.resolved();
        String expectedSha = snapSqliteByKey.get(key);
        if (expectedSha == null || !expectedSha.equals(row.sqliteSha256())) {
          throw new ImpactLimits.OperationalFailureException(
              "source_spec sqlite_sha256 does not match manifest snapshots for " + row.acronym() + "@" + row.resolved()
          );
        }
        if (!Objects.equals(snapSourceHashByKey.get(key), row.sourceFileHash())) {
          throw new ImpactLimits.OperationalFailureException(
              "source_spec source_file_hash does not match manifest snapshots for " + row.acronym() + "@" + row.resolved()
          );
        }
      } else if ("complete".equals(row.status()) && row.resolved() != null) {
        throw new ImpactLimits.OperationalFailureException(
            "Complete source_spec is missing sqlite_sha256 for " + row.acronym() + "@" + row.resolved()
        );
      }
      if (!"move".equals(row.kind())) {
        nonMove.add(row);
      }
    }

    if (nonMove.size() != summarySources.size()) {
      throw new ImpactLimits.OperationalFailureException(
          "source_spec count does not match summary sources for side " + side
      );
    }
    for (int i = 0; i < nonMove.size(); i++) {
      SourceSpecRow row = nonMove.get(i);
      JsonNode s = summarySources.get(i);
      if (!row.kind().equals(s.path("kind").asText(""))
          || row.ordinal() != s.path("ordinal").asInt(-1)
          || !row.acronym().equals(s.path("acronym").asText(""))
          || !Objects.equals(row.declared(), textOrNull(s.get("declared")))
          || !Objects.equals(row.resolved(), textOrNull(s.get("resolved")))
          || !row.target().equals(s.path("target").asText(""))
          || row.maxDepth() != s.path("maxDepth").asInt(-1)) {
        throw new ImpactLimits.OperationalFailureException(
            "source_spec row " + i + " does not match summary.json for side " + side
        );
      }
    }
  }

  private static List<String> loadSideDiagnostics(Connection evConn, String side) throws SQLException {
    List<String> diags = new ArrayList<>();
    try (PreparedStatement ps = evConn.prepareStatement(
        "SELECT message FROM side_diagnostic WHERE side = ? ORDER BY seq ASC")) {
      ps.setString(1, side);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          diags.add(rs.getString(1));
        }
      }
    }
    return diags;
  }

  private static void verifyDiagnosticsMatchSummary(List<String> dbDiags, JsonNode sideSummary, String side) {
    JsonNode summaryDiags = sideSummary.get("diagnostics");
    if (summaryDiags == null || !summaryDiags.isArray()) {
      throw new ImpactLimits.OperationalFailureException("Companion summary missing diagnostics array for side " + side);
    }
    List<String> expected = new ArrayList<>(summaryDiags.size());
    for (JsonNode d : summaryDiags) {
      if (!d.isTextual()) {
        throw new ImpactLimits.OperationalFailureException("Non-string diagnostic in summary for side " + side);
      }
      expected.add(d.asText());
    }
    if (!dbDiags.equals(expected)) {
      throw new ImpactLimits.OperationalFailureException(
          "evidence.sqlite side_diagnostic rows do not match summary.json for side " + side
      );
    }
  }

  private static void verifyProbesAgainstSqlite(Connection evConn, JsonNode summary) throws SQLException {
    Map<String, Map<String, Object>> dbBefore = new HashMap<>();
    Map<String, Map<String, Object>> dbAfter = new HashMap<>();
    try (Statement st = evConn.createStatement();
         ResultSet rs = st.executeQuery(
             "SELECT iri, before_decision, before_reason, before_verification_json, "
                 + "after_decision, after_reason, after_verification_json FROM probe_result")) {
      while (rs.next()) {
        String iri = rs.getString(1);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("decision", rs.getString(2));
        b.put("reason", rs.getString(3));
        b.put("verification", ResearchJson.readTreeStrict(rs.getString(4)));
        dbBefore.put(iri, b);
        String afterDecision = rs.getString(5);
        if (afterDecision != null) {
          Map<String, Object> a = new LinkedHashMap<>();
          a.put("decision", afterDecision);
          a.put("reason", rs.getString(6));
          a.put("verification", ResearchJson.readTreeStrict(rs.getString(7)));
          dbAfter.put(iri, a);
        }
      }
    }

    JsonNode probesNode = summary.get("probes");
    if (probesNode != null && !probesNode.isNull()) {
      if (!probesNode.isObject()) {
        throw new ImpactLimits.OperationalFailureException("summary.probes must be an object");
      }
      verifyProbeSide(probesNode.get("before"), dbBefore, "before");
      verifyProbeSide(probesNode.get("after"), dbAfter, "after");
    }
  }

  private static void verifyProbeSide(
      @Nullable JsonNode summarySideProbes,
      Map<String, Map<String, Object>> dbProbes,
      String side
  ) {
    if (summarySideProbes == null || summarySideProbes.isNull()) {
      return;
    }
    if (!summarySideProbes.isObject()) {
      throw new ImpactLimits.OperationalFailureException("summary.probes." + side + " must be an object");
    }
    for (Map.Entry<String, JsonNode> entry : summarySideProbes.properties()) {
      Map<String, Object> dbRow = dbProbes.get(entry.getKey());
      if (dbRow == null) {
        throw new ImpactLimits.OperationalFailureException(
            "summary.probes." + side + " contains IRI absent from probe_result: " + entry.getKey()
        );
      }
      if (!ResearchJson.toCanonicalJson(entry.getValue()).equals(ResearchJson.toCanonicalJson(dbRow))) {
        throw new ImpactLimits.OperationalFailureException(
            "summary.probes." + side + " disagrees with probe_result for " + entry.getKey()
        );
      }
    }
  }

  private static ActionCounts loadActionCounts(Connection evConn, String side) throws SQLException {
    long deleted = 0L;
    long moved = 0L;
    long movedAbsent = 0L;
    try (PreparedStatement ps = evConn.prepareStatement(
        "SELECT effective_action, moved_absent FROM action_effect WHERE side = ?")) {
      ps.setString(1, side);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String action = rs.getString(1);
          boolean absent = rs.getInt(2) != 0;
          if ("delete".equals(action)) {
            deleted++;
          } else if ("move".equals(action)) {
            moved++;
            if (absent) {
              movedAbsent++;
            }
          }
        }
      }
    }
    return new ActionCounts(deleted, moved, movedAbsent);
  }

  private static String buildChangesJson(JsonNode summary, String diffStatus) {
    Map<String, @Nullable Object> changes = new LinkedHashMap<>();
    for (String key : DIFF_COUNT_KEYS) {
      JsonNode val = summary.get(key);
      if ("complete".equals(diffStatus)) {
        if (val == null || !val.isIntegralNumber() || val.asLong() < 0L) {
          throw new ImpactLimits.OperationalFailureException(
              "Complete companion summary missing non-negative integer for '" + key + "'"
          );
        }
        changes.put(key, val.asLong());
      } else {
        if (val != null && !val.isNull()) {
          throw new ImpactLimits.OperationalFailureException(
              "Unavailable companion summary must report null for '" + key + "'"
          );
        }
        changes.put(key, null);
      }
    }
    return ResearchJson.toCompactJson(changes);
  }

  private static String buildSideMetadataJson(
      String sideStatus,
      Map<Integer, SourceSpecRow> sourceSpecs,
      List<String> diagnostics,
      JsonNode summary,
      String side,
      String overallStatus,
      String fingerprint,
      String engineVersion,
      int schemaVersion,
      String mode,
      String manifestSha,
      String summarySha,
      String evidenceSha,
      @Nullable String addedSha,
      @Nullable String removedSha,
      @Nullable String orderedInputsSha,
      ActionCounts actions
  ) {
    List<Map<String, @Nullable Object>> sourcesOut = new ArrayList<>();
    for (SourceSpecRow row : sourceSpecs.values()) {
      if ("move".equals(row.kind())) {
        continue;
      }
      Map<String, @Nullable Object> s = new LinkedHashMap<>();
      s.put("kind", row.kind());
      s.put("ordinal", row.ordinal());
      s.put("acronym", row.acronym());
      s.put("declared", row.declared());
      s.put("resolved", row.resolved());
      s.put("target", row.target());
      s.put("maxDepth", row.maxDepth());
      sourcesOut.add(s);
    }

    JsonNode probesNode = summary.path("probes").get(side);
    Object checksOut = (probesNode != null && probesNode.isObject()) ? probesNode : Map.of();

    JsonNode coverageNode = summary.path("inlineCoverage").get(side);
    Object coverageOut = (coverageNode != null && !coverageNode.isNull()) ? coverageNode : null;

    Map<String, @Nullable Object> companionMeta = new LinkedHashMap<>();
    companionMeta.put("imported", true);
    companionMeta.put("status", overallStatus);
    companionMeta.put("sideStatus", sideStatus);
    companionMeta.put("fingerprint", fingerprint);
    companionMeta.put("engineVersion", engineVersion);
    companionMeta.put("schemaVersion", schemaVersion);
    companionMeta.put("mode", mode);
    companionMeta.put("manifestSha256", manifestSha);
    companionMeta.put("summarySha256", summarySha);
    companionMeta.put("evidenceSha256", evidenceSha);
    companionMeta.put("addedSha256", addedSha);
    companionMeta.put("removedSha256", removedSha);
    companionMeta.put("orderedInputsSha256", orderedInputsSha);
    JsonNode breakdown = summary.get("changeBreakdown");
    companionMeta.put("changeBreakdown", (breakdown != null && !breakdown.isNull()) ? breakdown : null);
    JsonNode defaultCheck = summary.get("defaultCheck");
    companionMeta.put("defaultCheck", (defaultCheck != null && !defaultCheck.isNull()) ? defaultCheck : null);
    Map<String, Object> actionMeta = new LinkedHashMap<>();
    actionMeta.put("deletedCount", actions.deletedCount());
    actionMeta.put("movedCount", actions.movedCount());
    actionMeta.put("movedAbsentCount", actions.movedAbsentCount());
    companionMeta.put("actions", actionMeta);

    Map<String, @Nullable Object> meta = new LinkedHashMap<>();
    meta.put("status", sideStatus);
    meta.put("sources", sourcesOut);
    meta.put("diagnostics", diagnostics);
    meta.put("checks", checksOut);
    meta.put("coverage", coverageOut);
    meta.put("companionEvidence", companionMeta);
    return ResearchJson.toCompactJson(meta);
  }

  private static void verifySideCounts(
      String side,
      String sideStatus,
      JsonNode sideSummary,
      @Nullable JsonNode topSideCount,
      long actualStreamedMembers
  ) {
    JsonNode declaredMemberCount = sideSummary.get("memberCount");
    if ("complete".equals(sideStatus)) {
      if (declaredMemberCount == null || !declaredMemberCount.isIntegralNumber()) {
        throw new ImpactLimits.OperationalFailureException(
            "Complete side '" + side + "' missing integer memberCount in summary.json"
        );
      }
      long expected = declaredMemberCount.asLong();
      if (expected < 0L || actualStreamedMembers != expected) {
        throw new ImpactLimits.OperationalFailureException(
            "Member count mismatch on side '" + side + "': expected " + expected + ", streamed " + actualStreamedMembers
        );
      }
      if (topSideCount == null || !topSideCount.isIntegralNumber() || topSideCount.asLong() != expected) {
        throw new ImpactLimits.OperationalFailureException(
            "Top-level summary count mismatch on side '" + side + "'"
        );
      }
    } else if ("partial".equals(sideStatus)) {
      if (declaredMemberCount != null && !declaredMemberCount.isNull()) {
        throw new ImpactLimits.OperationalFailureException(
            "Partial side '" + side + "' must have null memberCount in summary.json"
        );
      }
      if (actualStreamedMembers <= 0L) {
        throw new ImpactLimits.OperationalFailureException(
            "Partial side '" + side + "' has zero active witnesses in evidence.sqlite"
        );
      }
    } else if ("unavailable".equals(sideStatus)) {
      if (declaredMemberCount != null && !declaredMemberCount.isNull()) {
        throw new ImpactLimits.OperationalFailureException(
            "Unavailable side '" + side + "' must have null memberCount in summary.json"
        );
      }
      if (actualStreamedMembers != 0L) {
        throw new ImpactLimits.OperationalFailureException(
            "Unavailable side '" + side + "' unexpectedly contains active witnesses in evidence.sqlite"
        );
      }
    }
  }

  private void verifyCompleteDiffInvariants(
      Connection evConn,
      String fingerprint,
      JsonNode summary,
      long beforeMembers,
      long afterMembers,
      long deadlineNanos
  ) throws SQLException {
    checkSafeguards(deadlineNanos);
    long expectedAdded = summary.path("added").asLong(-1L);
    long expectedRemoved = summary.path("removed").asLong(-1L);
    long expectedShared = summary.path("shared").asLong(-1L);
    long expectedLabels = summary.path("labelsChanged").asLong(-1L);
    long expectedMeta = summary.path("metadataChanged").asLong(-1L);
    long expectedPaths = summary.path("pathsChanged").asLong(-1L);

    if (beforeMembers != expectedRemoved + expectedShared) {
      throw new ImpactLimits.OperationalFailureException("Before count invariant failed against summary");
    }
    if (afterMembers != expectedAdded + expectedShared) {
      throw new ImpactLimits.OperationalFailureException("After count invariant failed against summary");
    }

    // Verify evidence.sqlite diff tables match summary.json
    long dbTotalDiff = querySingleLong(evConn, "SELECT COUNT(*) FROM member_diff");
    if (dbTotalDiff != expectedAdded + expectedRemoved + expectedShared) {
      throw new ImpactLimits.OperationalFailureException("evidence.sqlite member_diff total count mismatch");
    }
    long dbShared = querySingleLong(evConn, "SELECT COUNT(*) FROM member_diff WHERE membership = 'shared'");
    if (dbShared != expectedShared) {
      throw new ImpactLimits.OperationalFailureException("evidence.sqlite shared count mismatch");
    }
    verifyCategoryCount(evConn, "added", expectedAdded);
    verifyCategoryCount(evConn, "removed", expectedRemoved);
    verifyCategoryCount(evConn, "labelsChanged", expectedLabels);
    verifyCategoryCount(evConn, "metadataChanged", expectedMeta);
    verifyCategoryCount(evConn, "pathsChanged", expectedPaths);

    // Cross-verify the actual streamed target member_evidence intersection against summary.shared.
    // Together with beforeMembers == removed + shared and afterMembers == added + shared,
    // this proves exact set-theoretic equality of added, removed, and shared in member_evidence.
    long actualShared;
    try (PreparedStatement ps = targetConn.prepareStatement(
        "SELECT COUNT(*) FROM member_evidence b "
            + "JOIN member_evidence a ON a.fingerprint = b.fingerprint AND a.side = 'after' AND a.iri = b.iri "
            + "WHERE b.fingerprint = ? AND b.side = 'before'")) {
      ps.setString(1, fingerprint);
      cancellation.registerStatement(ps);
      try (ResultSet rs = ps.executeQuery()) {
        actualShared = rs.next() ? rs.getLong(1) : -1L;
      } finally {
        cancellation.clearStatement(ps);
      }
    }
    if (actualShared != expectedShared) {
      throw new ImpactLimits.OperationalFailureException(
          "Streamed member_evidence intersection (" + actualShared + ") does not match summary.shared (" + expectedShared + ")"
      );
    }
  }

  private static void verifyCategoryCount(Connection evConn, String category, long expected) throws SQLException {
    try (PreparedStatement ps = evConn.prepareStatement("SELECT COUNT(*) FROM diff_category WHERE category = ?")) {
      ps.setString(1, category);
      try (ResultSet rs = ps.executeQuery()) {
        long actual = rs.next() ? rs.getLong(1) : -1L;
        if (actual != expected) {
          throw new ImpactLimits.OperationalFailureException(
              "evidence.sqlite diff_category count mismatch for " + category + ": expected " + expected + ", got " + actual
          );
        }
      }
    }
  }

  private static void verifyPostExportStability(
      Path manifestPath,
      String manifestShaBefore,
      Path summaryPath,
      String summaryShaBefore,
      Path sqlitePath,
      String evidenceShaBefore,
      Path addedPath,
      @Nullable String addedShaBefore,
      Path removedPath,
      @Nullable String removedShaBefore
  ) {
    try {
      if (!manifestShaBefore.equals(ResearchJson.sha256File(manifestPath))
          || !summaryShaBefore.equals(ResearchJson.sha256File(summaryPath))
          || !evidenceShaBefore.equals(ResearchJson.sha256File(sqlitePath))) {
        throw new ImpactLimits.OperationalFailureException("Companion evidence mutated during export");
      }
      if (addedShaBefore != null) {
        if (!Files.isRegularFile(addedPath, LinkOption.NOFOLLOW_LINKS)
            || !addedShaBefore.equals(ResearchJson.sha256File(addedPath))) {
          throw new ImpactLimits.OperationalFailureException("Companion added.jsonl mutated during export");
        }
      } else if (Files.exists(addedPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new ImpactLimits.OperationalFailureException("Unexpected added.jsonl appeared during export");
      }
      if (removedShaBefore != null) {
        if (!Files.isRegularFile(removedPath, LinkOption.NOFOLLOW_LINKS)
            || !removedShaBefore.equals(ResearchJson.sha256File(removedPath))) {
          throw new ImpactLimits.OperationalFailureException("Companion removed.jsonl mutated during export");
        }
      } else if (Files.exists(removedPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new ImpactLimits.OperationalFailureException("Unexpected removed.jsonl appeared during export");
      }
    } catch (IOException e) {
      throw new ImpactLimits.OperationalFailureException("Companion evidence became unreadable during export", e);
    }
  }

  private void checkSafeguards(long deadlineNanos) {
    cancellation.checkCancelled();
    if (System.nanoTime() > deadlineNanos) {
      throw new ImpactLimits.ResourceLimitException(
          "timeout",
          "Companion export exceeded configured timeout"
      );
    }
  }

  private void checkDiskBudget(long deadlineNanos) {
    checkSafeguards(deadlineNanos);
    long total = fileSizeOrZero(targetDbPath)
        + fileSizeOrZero(Path.of(targetDbPath + "-journal"))
        + fileSizeOrZero(Path.of(targetDbPath + "-wal"))
        + fileSizeOrZero(Path.of(targetDbPath + "-shm"));
    if (total > maxTempBytes) {
      throw new ImpactLimits.ResourceLimitException(
          "maxTempBytes",
          "Staging index disk usage (" + total + " bytes) exceeded limit (" + maxTempBytes + " bytes)"
      );
    }
  }

  private static long fileSizeOrZero(Path path) {
    try {
      return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ? Files.size(path) : 0L;
    } catch (IOException e) {
      throw new ImpactLimits.OperationalFailureException("Cannot measure staging database disk usage", e);
    }
  }

  private static void verifyTargetSchema(Connection conn) throws SQLException {
    Set<String> tables = new HashSet<>();
    try (Statement st = conn.createStatement();
         ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'")) {
      while (rs.next()) {
        tables.add(rs.getString(1));
      }
    }
    if (!tables.containsAll(REQUIRED_TARGET_TABLES)) {
      throw new ImpactLimits.InvalidInputException("Target staging database is missing required v1 tables");
    }
  }

  private static boolean hasIndex(Connection conn, String indexName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?")) {
      ps.setString(1, indexName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long querySingleLong(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void validateRequestFields(ExportRequest req) {
    if (req.evidenceDir() == null || req.evidenceDir().isBlank()) {
      throw new ImpactLimits.InvalidInputException("evidenceDir is required");
    }
    if (!isSha256Hex(req.fingerprint())) {
      throw new ImpactLimits.InvalidInputException("fingerprint must be a lowercase 64-hex SHA-256");
    }
    if (!isSha256Hex(req.expectedManifestSha256())
        || !isSha256Hex(req.expectedSummarySha256())
        || !isSha256Hex(req.expectedEvidenceSha256())) {
      throw new ImpactLimits.InvalidInputException("Expected companion digests must be lowercase 64-hex SHA-256");
    }
    if (req.expectedAddedSha256() != null && !isSha256Hex(req.expectedAddedSha256())) {
      throw new ImpactLimits.InvalidInputException("expectedAddedSha256 must be a lowercase 64-hex SHA-256");
    }
    if (req.expectedRemovedSha256() != null && !isSha256Hex(req.expectedRemovedSha256())) {
      throw new ImpactLimits.InvalidInputException("expectedRemovedSha256 must be a lowercase 64-hex SHA-256");
    }
  }

  private static Path requireRegularNoSymlink(Path dir, String fileName) {
    Path resolved = dir.resolve(fileName).normalize();
    if (!resolved.startsWith(dir) || !fileName.equals(resolved.getFileName().toString())) {
      throw new ImpactLimits.InvalidInputException("Unsafe companion artifact path: " + fileName);
    }
    if (Files.isSymbolicLink(resolved) || !Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
      throw new ImpactLimits.InvalidInputException("Companion artifact is missing or linked: " + fileName);
    }
    return resolved;
  }

  private static String requireSideStatus(String status, String side) {
    if (!Set.of("complete", "partial", "unavailable").contains(status)) {
      throw new ImpactLimits.OperationalFailureException("Invalid side status for " + side + ": " + status);
    }
    return status;
  }

  private static void requireDigestMatch(String actual, String expected, String label) {
    if (!actual.equals(expected)) {
      throw new ImpactLimits.OperationalFailureException("SHA-256 digest mismatch for companion " + label);
    }
  }

  private static boolean isSha256Hex(@Nullable String value) {
    if (value == null || value.length() != 64) {
      return false;
    }
    for (int i = 0; i < 64; i++) {
      char c = value.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
        return false;
      }
    }
    return true;
  }

  private static @Nullable String textOrNull(@Nullable JsonNode node) {
    if (node == null || node.isNull() || node.isMissingNode()) {
      return null;
    }
    return node.isTextual() ? node.asText() : null;
  }

  private static String requireArg(String[] args, int index, String flag) {
    if (index >= args.length) {
      throw new ImpactLimits.InvalidInputException("Missing value for " + flag);
    }
    return args[index];
  }

  private static void closeQuietly(@Nullable Connection conn) {
    if (conn != null) {
      try {
        conn.close();
      } catch (SQLException ignored) {
        // Best-effort cleanup
      }
    }
  }

  @Override
  public void close() {
    try {
      insertEvalStmt.close();
    } catch (SQLException ignored) {
      // Best-effort close; closing the connection below releases it.
    }
    try {
      insertSideStmt.close();
    } catch (SQLException ignored) {
      // Best-effort close; closing the connection below releases it.
    }
    try {
      updateSideCountStmt.close();
    } catch (SQLException ignored) {
      // Best-effort close; closing the connection below releases it.
    }
    try {
      insertMemberStmt.close();
    } catch (SQLException ignored) {
      // Best-effort close; closing the connection below releases it.
    }
    try {
      if (!targetConn.getAutoCommit()) {
        try {
          targetConn.rollback();
        } catch (SQLException ignored) {
          // Best-effort rollback before autocommit is restored.
        }
        targetConn.setAutoCommit(true);
      }
      try (Statement st = targetConn.createStatement()) {
        st.execute("PRAGMA locking_mode = NORMAL");
      }
    } catch (SQLException ignored) {
      // Best-effort restore of normal locking before the connection closes.
    }
    closeQuietly(targetConn);
  }
}
