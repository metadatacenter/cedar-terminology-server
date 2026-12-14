package org.metadatacenter.terms.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Strictly read-only verifier and query reader for companion large-branch evidence directories.
 *
 * <p>Requires zero access to original catalogs or snapshots for {@code summary}, {@code changes},
 * {@code explain}, and {@code observations} queries. Optionally accepts a read-only catalog for
 * provenance verification or for separating {@code outsideBoth} vs {@code absentFromBothSources}
 * when scoring observations against saved evidence without fabricating presence for unchecked codes.
 */
public final class ImpactEvidenceReader implements AutoCloseable {
  public static final int MAX_PAGE_LIMIT = 1000;
  public static final String WITNESS_NOTE =
      "Path witnesses represent the deterministic shortest BFS path per source (using SnapshotStore direct-edge "
          + "filtering and unsigned UTF-8 child order), not an exhaustive enumeration of all possible paths in a DAG.";

  private static final Set<String> VALID_CATEGORIES = Set.of(
      "added", "removed", "shared", "labelsChanged", "pathsChanged", "metadataChanged", "all"
  );
  private static final Set<String> STREAM_RECORD_FIELDS = Set.of(
      "recordKey", "fieldKey", "parentContext", "ordinal", "status", "code"
  );

  public record VerificationReport(
      boolean valid,
      String status,
      String fingerprint,
      int schemaVersion,
      String engineVersion,
      Map<String, String> verifiedOutputs,
      boolean sourceInputsChecked,
      List<String> errors
  ) {}

  private final Connection connection;
  private final VerificationReport verification;
  private final JsonNode summaryJson;
  private final JsonNode manifestJson;

  private ImpactEvidenceReader(
      Connection connection,
      VerificationReport verification,
      JsonNode summaryJson,
      JsonNode manifestJson
  ) {
    this.connection = connection;
    this.verification = verification;
    this.summaryJson = summaryJson;
    this.manifestJson = manifestJson;
  }

  public static VerificationReport verify(Path evidenceDir) {
    return verify(evidenceDir, null, false);
  }

  public static VerificationReport verify(Path evidenceDir, @Nullable Path catalogPath, boolean verifyJsonlOrdering) {
    Path dir = evidenceDir.toAbsolutePath().normalize();
    List<String> errors = new ArrayList<>();
    Map<String, String> verifiedOutputs = new LinkedHashMap<>();

    if (!Files.isDirectory(dir)) {
      throw new ImpactLimits.OperationalFailureException("Evidence directory does not exist");
    }
    Path manifestPath = dir.resolve("manifest.json");
    if (!Files.isRegularFile(manifestPath)) {
      throw new ImpactLimits.OperationalFailureException("Evidence directory is missing manifest.json");
    }

    JsonNode manifest = ResearchJson.readTreeStrict(manifestPath);
    if (!manifest.isObject()) {
      throw new ImpactLimits.OperationalFailureException("manifest.json must be a JSON object");
    }

    int schemaVersion = manifest.path("schemaVersion").asInt(-1);
    String engineVersion = manifest.path("engineVersion").asText("");
    String status = manifest.path("status").asText("");
    String fingerprint = manifest.path("fingerprint").asText("");

    if (schemaVersion != ImpactWorkDatabase.EVIDENCE_SCHEMA_VERSION) {
      errors.add("Unsupported evidence schemaVersion: " + schemaVersion);
    }
    boolean supportedEngine = ImpactWorkDatabase.SUPPORTED_ENGINE_VERSIONS.contains(engineVersion);
    if (!supportedEngine) {
      errors.add("Unsupported engine version: " + engineVersion);
    }
    if (!Set.of("complete", "unavailable").contains(status)) errors.add("Invalid comparison status");
    if (fingerprint.isBlank()) {
      errors.add("Missing manifest fingerprint");
    }

    boolean legacyV100 = "1.0.0".equals(engineVersion);
    String mode = manifest.has("mode") && manifest.get("mode").isTextual() ? manifest.get("mode").asText() : "";
    boolean allowLargeOntologies = false;
    int maxWholeConcepts = manifest.path("limits").path("maxWholeOntologyConcepts")
        .asInt(ImpactLimits.DEFAULT_MAX_WHOLE_ONTOLOGY_CONCEPTS);
    if (legacyV100) {
      if (!mode.isEmpty() && !"large-branches".equals(mode)) {
        errors.add("Incompatible mode for legacy 1.0.0 evidence: " + mode);
      }
      if (manifest.path("limits").path("allowLargeOntologies").asBoolean(false)
          || manifest.path("request").path("largeOntologies").asBoolean(false)) {
        errors.add("Legacy 1.0.0 evidence cannot declare largeOntologies enabled");
      }
      mode = "large-branches";
    } else if (supportedEngine) {
      if (!ImpactWorkDatabase.SUPPORTED_MODES.contains(mode)) {
        errors.add("Unsupported or missing comparison mode: " + mode);
      } else {
        allowLargeOntologies = "large-branches+large-ontologies".equals(mode);
      }
      JsonNode reqLargeOnt = manifest.path("request").get("largeOntologies");
      JsonNode limLargeOnt = manifest.path("limits").get("allowLargeOntologies");
      if (reqLargeOnt == null || !reqLargeOnt.isBoolean() || reqLargeOnt.asBoolean() != allowLargeOntologies) {
        errors.add("Manifest request.largeOntologies is missing or does not match mode");
      }
      if (limLargeOnt == null || !limLargeOnt.isBoolean() || limLargeOnt.asBoolean() != allowLargeOntologies) {
        errors.add("Manifest limits.allowLargeOntologies is missing or does not match mode");
      }
      JsonNode limObj = manifest.path("limits");
      long expectedEffWhole = allowLargeOntologies
          ? limObj.path("maxMembers").asLong(-1L)
          : limObj.path("maxWholeOntologyConcepts").asLong(-1L);
      if (!limObj.has("effectiveWholeOntologyConceptLimit")
          || limObj.path("effectiveWholeOntologyConceptLimit").asLong(-2L) != expectedEffWhole) {
        errors.add("Manifest limits.effectiveWholeOntologyConceptLimit does not match effective budget");
      }
      JsonNode workerNode = manifest.path("worker");
      if (!workerNode.isObject()
          || !engineVersion.equals(workerNode.path("engineVersion").asText(""))
          || workerNode.path("schemaVersion").asInt(-1) != schemaVersion
          || workerNode.path("mainClass").asText("").isBlank()) {
        errors.add("Missing or inconsistent worker identity in manifest.json");
      }
      String orderedInputsSha = manifest.path("inputs").path("orderedInputsSha256").asText("");
      if (!orderedInputsSha.matches("[0-9a-f]{64}") || !manifest.path("inputs").path("orderedSources").isObject()) {
        errors.add("Missing or invalid ordered inputs provenance in manifest.json");
      }
    }

    JsonNode outputs = manifest.path("outputs");
    if (!outputs.has("evidence.sqlite") || !outputs.has("summary.json")) {
      errors.add("Evidence database and summary digests are required");
    }
    if (!outputs.isObject()) {
      errors.add("Missing manifest outputs section");
    } else {
      for (var e : outputs.properties()) {
        String fileName = e.getKey();
        String expectedSha = e.getValue().asText("");
        Path file = dir.resolve(fileName);
        if (fileName.contains("/") || fileName.contains("..") || Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
          errors.add("Missing output artifact: " + fileName);
          continue;
        }
        try {
          String actualSha = ResearchJson.sha256File(file);
          if (!expectedSha.equals(actualSha)) errors.add("Digest mismatch for " + fileName);
          else verifiedOutputs.put(fileName, actualSha);
        } catch (IOException io) {
          errors.add("Unreadable output artifact: " + fileName);
        }
      }
    }

    Path summaryPath = dir.resolve("summary.json");
    if (Files.isRegularFile(summaryPath)) {
      try {
        JsonNode summary = ResearchJson.readTreeStrict(summaryPath);
        if (!fingerprint.equals(summary.path("fingerprint").asText(""))) {
          errors.add("summary.json fingerprint does not match manifest.json");
        }
        if (!status.equals(summary.path("status").asText(""))) {
          errors.add("summary.json status does not match manifest.json status");
        }
        if (!legacyV100 && supportedEngine) {
          if (!mode.equals(summary.path("mode").asText(""))) {
            errors.add("summary.json mode does not match manifest.json mode");
          }
          JsonNode sumLargeOnt = summary.get("largeOntologies");
          if (sumLargeOnt == null || !sumLargeOnt.isBoolean() || sumLargeOnt.asBoolean() != allowLargeOntologies) {
            errors.add("summary.json largeOntologies does not match manifest.json");
          }
        }
        if ("complete".equals(status)) {
          long before = summary.path("before").asLong(-1);
          long after = summary.path("after").asLong(-1);
          long added = summary.path("added").asLong(-1);
          long removed = summary.path("removed").asLong(-1);
          long shared = summary.path("shared").asLong(-1);
          if (before < 0 || after < 0 || added < 0 || removed < 0 || shared < 0) {
            errors.add("Negative or missing count in complete summary.json");
          } else {
            if (before != removed + shared) errors.add("Count invariant failed: before != removed + shared");
            if (after != added + shared) errors.add("Count invariant failed: after != added + shared");
          }
          if (!outputs.has("added.jsonl") || !outputs.has("removed.jsonl")) {
            errors.add("Complete comparison must record added.jsonl and removed.jsonl digests");
          }
          if (verifyJsonlOrdering) {
            verifyDeltaJsonl(dir.resolve("added.jsonl"), added, "added.jsonl", errors);
            verifyDeltaJsonl(dir.resolve("removed.jsonl"), removed, "removed.jsonl", errors);
          }
        } else if ("unavailable".equals(status)) {
          if (Files.exists(dir.resolve("added.jsonl")) || Files.exists(dir.resolve("removed.jsonl"))) {
            errors.add("Unavailable comparison must not publish authoritative delta files");
          }
          if (!summary.path("added").isNull() || !summary.path("removed").isNull() || !summary.path("shared").isNull()) {
            errors.add("Unavailable comparison must report null difference totals");
          }
        }
      } catch (ImpactLimits.ImpactException e) {
        errors.add("Invalid summary.json: " + e.getMessage());
      }
    } else {
      errors.add("Missing summary.json");
    }

    Path dbPath = dir.resolve("evidence.sqlite");
    if (Files.isRegularFile(dbPath)) {
      verifySqliteReadOnly(
          dbPath, manifest, fingerprint, status, schemaVersion, engineVersion,
          legacyV100, mode, allowLargeOntologies, maxWholeConcepts, errors
      );
    } else {
      errors.add("Missing evidence.sqlite");
    }

    boolean inputsChecked = false;
    if (catalogPath != null) {
      inputsChecked = true;
      verifyCatalogInputs(manifest, catalogPath, errors);
    }

    return new VerificationReport(
        errors.isEmpty(), status, fingerprint, schemaVersion, engineVersion,
        verifiedOutputs, inputsChecked, List.copyOf(errors)
    );
  }

  public static VerificationReport requireValid(Path evidenceDir, @Nullable Path catalogPath) {
    VerificationReport report = verify(evidenceDir, catalogPath, false);
    if (!report.valid()) {
      throw new ImpactLimits.OperationalFailureException(
          "Evidence verification failed: " + String.join("; ", report.errors()));
    }
    return report;
  }

  public static ImpactEvidenceReader openVerified(Path evidenceDir) {
    return openVerified(evidenceDir, null);
  }

  static ImpactEvidenceReader openVerified(Path evidenceDir, @Nullable Path catalog) {
    Path dir = evidenceDir.toAbsolutePath().normalize();
    VerificationReport report = requireValid(dir, catalog);
    JsonNode summary = ResearchJson.readTreeStrict(dir.resolve("summary.json"));
    JsonNode manifest = ResearchJson.readTreeStrict(dir.resolve("manifest.json"));
    Path dbPath = dir.resolve("evidence.sqlite");
    try {
      Connection conn = openReadOnlySqlite(dbPath);
      try (Statement st = conn.createStatement()) {
        st.execute("PRAGMA query_only = ON");
        st.execute("PRAGMA cache_size = -8192");
        st.execute("PRAGMA busy_timeout = 5000");
      }
      return new ImpactEvidenceReader(conn, report, summary, manifest);
    } catch (SQLException e) {
      throw new ImpactLimits.OperationalFailureException("Failed to open evidence.sqlite read-only", e);
    }
  }

  private static Connection openReadOnlySqlite(Path dbPath) throws SQLException {
    SQLiteConfig cfg = new SQLiteConfig();
    cfg.setReadOnly(true);
    cfg.resetOpenMode(SQLiteOpenMode.READWRITE);
    cfg.resetOpenMode(SQLiteOpenMode.CREATE);
    cfg.setOpenMode(SQLiteOpenMode.READONLY);
    cfg.setOpenMode(SQLiteOpenMode.OPEN_URI);
    return DriverManager.getConnection("jdbc:sqlite:" + ResearchJson.readOnlySqliteUri(dbPath), cfg.toProperties());
  }

  Connection connection() { return connection; }
  public VerificationReport verification() { return verification; }
  public JsonNode summary() { return summaryJson; }
  public JsonNode manifest() { return manifestJson; }

  public Map<String, Object> pageChanges(String category, @Nullable String afterIri, int offset, int limit) {
    if (!VALID_CATEGORIES.contains(category)) {
      throw new ImpactLimits.InvalidInputException("Unsupported category: " + category);
    }
    if (limit < 1 || limit > MAX_PAGE_LIMIT) {
      throw new ImpactLimits.InvalidInputException("limit must be between 1 and " + MAX_PAGE_LIMIT);
    }
    if (offset < 0) {
      throw new ImpactLimits.InvalidInputException("offset must be non-negative");
    }
    if (afterIri != null && offset > 0) {
      throw new ImpactLimits.InvalidInputException("Specify either afterIri or offset, not both");
    }

    String status = summaryJson.path("status").asText("unavailable");
    if (!"complete".equals(status)) {
      Map<String, Object> empty = new LinkedHashMap<>();
      empty.put("status", status);
      empty.put("category", category);
      empty.put("total", null);
      empty.put("limit", limit);
      empty.put("offset", afterIri == null ? offset : null);
      empty.put("afterIri", afterIri);
      empty.put("nextAfterIri", null);
      empty.put("hasMore", false);
      empty.put("items", List.of());
      return empty;
    }

    try {
      long total = countCategory(category);
      List<Map<String, Object>> items = new ArrayList<>();
      boolean hasMore = false;

      if (Set.of("added", "removed", "labelsChanged", "pathsChanged", "metadataChanged").contains(category)) {
        String sql = afterIri != null
            ? """
                SELECT c.iri, d.membership, d.cause, d.label_changed, d.path_changed, d.metadata_changed,
                       d.retained_alt_source, d.before_label, d.after_label,
                       d.before_obsolete, d.after_obsolete, d.before_replaced_by, d.after_replaced_by
                FROM diff_category c
                JOIN member_diff d ON d.tid = c.tid
                WHERE c.category = ? AND c.iri > ?
                ORDER BY c.iri COLLATE BINARY ASC
                LIMIT ?"""
            : """
                SELECT c.iri, d.membership, d.cause, d.label_changed, d.path_changed, d.metadata_changed,
                       d.retained_alt_source, d.before_label, d.after_label,
                       d.before_obsolete, d.after_obsolete, d.before_replaced_by, d.after_replaced_by
                FROM diff_category c
                JOIN member_diff d ON d.tid = c.tid
                WHERE c.category = ?
                ORDER BY c.iri COLLATE BINARY ASC
                LIMIT ? OFFSET ?""";

        try (PreparedStatement ps = connection.prepareStatement(sql)) {
          ps.setString(1, category);
          if (afterIri != null) {
            ps.setString(2, afterIri);
            ps.setInt(3, limit + 1);
          } else {
            ps.setInt(2, limit + 1);
            ps.setInt(3, offset);
          }
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              if (items.size() == limit) { hasMore = true; break; }
              items.add(readChangeItem(rs));
            }
          }
        }
      } else {
        String whereMembership = "shared".equals(category) ? "AND d.membership = 'shared' " : "";
        String sql = afterIri != null
            ? "SELECT t.iri, d.membership, d.cause, d.label_changed, d.path_changed, d.metadata_changed, "
                + "d.retained_alt_source, d.before_label, d.after_label, "
                + "d.before_obsolete, d.after_obsolete, d.before_replaced_by, d.after_replaced_by "
                + "FROM term_dict t JOIN member_diff d ON d.tid = t.tid "
                + "WHERE t.iri > ? " + whereMembership
                + "ORDER BY t.iri COLLATE BINARY ASC LIMIT ?"
            : "SELECT t.iri, d.membership, d.cause, d.label_changed, d.path_changed, d.metadata_changed, "
                + "d.retained_alt_source, d.before_label, d.after_label, "
                + "d.before_obsolete, d.after_obsolete, d.before_replaced_by, d.after_replaced_by "
                + "FROM term_dict t JOIN member_diff d ON d.tid = t.tid "
                + ("shared".equals(category) ? "WHERE d.membership = 'shared' " : "")
                + "ORDER BY t.iri COLLATE BINARY ASC LIMIT ? OFFSET ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
          if (afterIri != null) {
            ps.setString(1, afterIri);
            ps.setInt(2, limit + 1);
          } else {
            ps.setInt(1, limit + 1);
            ps.setInt(2, offset);
          }
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              if (items.size() == limit) { hasMore = true; break; }
              items.add(readChangeItem(rs));
            }
          }
        }
      }

      String nextCursor = (hasMore && !items.isEmpty()) ? (String) items.get(items.size() - 1).get("iri") : null;
      Map<String, Object> page = new LinkedHashMap<>();
      page.put("status", status);
      page.put("category", category);
      page.put("total", total);
      page.put("limit", limit);
      page.put("offset", afterIri == null ? offset : null);
      page.put("afterIri", afterIri);
      page.put("nextAfterIri", nextCursor);
      page.put("hasMore", hasMore);
      page.put("items", items);
      return page;
    } catch (SQLException e) {
      throw new ImpactLimits.OperationalFailureException("Failed paging changes from evidence.sqlite", e);
    }
  }

  public Map<String, Object> explainTerm(String iri) {
    if (iri == null || iri.isBlank()) {
      throw new ImpactLimits.InvalidInputException("IRI must be non-blank");
    }
    try {
      String compStatus = summaryJson.path("status").asText("unavailable");
      String beforeStatus = summaryJson.path("sides").path("before").path("status").asText("unavailable");
      String afterStatus = summaryJson.path("sides").has("after")
          ? summaryJson.path("sides").path("after").path("status").asText("unavailable") : null;

      Long tid = lookupTid(iri);
      Map<String, Object> beforeSide = buildSideExplanation("before", beforeStatus, tid);
      Map<String, Object> afterSide = afterStatus == null ? null : buildSideExplanation("after", afterStatus, tid);
      Map<String, Object> diffRow = tid == null ? null : lookupMemberDiff(tid);

      String membership;
      if (!"complete".equals(compStatus)) membership = "unresolved";
      else if (diffRow != null) membership = (String) java.util.Objects.requireNonNull(diffRow.get("membership"));
      else membership = "excluded";

      Map<String, Object> changeAnalysis = buildChangeAnalysis(membership, diffRow, beforeSide, afterSide);
      Map<String, Object> probeInfo = lookupProbe(iri);
      List<Map<String, Object>> obsInfo = lookupObservationsForIri(iri);

      boolean isDefault = probeInfo != null && Boolean.TRUE.equals(probeInfo.get("isDefault"));
      Map<String, Object> defaultDep = new LinkedHashMap<>();
      defaultDep.put("isFieldDefault", isDefault);
      if (isDefault) defaultDep.put("defaultCheck", summaryJson.path("defaultCheck"));

      Map<String, Object> out = new LinkedHashMap<>();
      out.put("iri", iri);
      out.put("comparisonStatus", compStatus);
      out.put("policy", summaryJson.path("policy").asText());
      out.put("membership", membership);
      out.put("before", beforeSide);
      if (afterSide != null) out.put("after", afterSide);
      out.put("changeAnalysis", changeAnalysis);
      out.put("defaultDependency", defaultDep);
      if (probeInfo != null) out.put("probeResult", probeInfo);
      out.put("observationImpact", obsInfo.isEmpty() ? null : obsInfo);
      out.put("witnessNote", WITNESS_NOTE);
      out.put("epistemicNotice", LargeBranchImpactEngine.EPISTEMIC_NOTICE);
      return out;
    } catch (SQLException e) {
      throw new ImpactLimits.OperationalFailureException("Failed explaining term from evidence.sqlite", e);
    }
  }

  public Map<String, Object> pageObservations(@Nullable String fieldKey, @Nullable String state, int offset, int limit) {
    if (limit < 1 || limit > MAX_PAGE_LIMIT) {
      throw new ImpactLimits.InvalidInputException("limit must be between 1 and " + MAX_PAGE_LIMIT);
    }
    if (offset < 0) {
      throw new ImpactLimits.InvalidInputException("offset must be non-negative");
    }
    try {
      StringBuilder where = new StringBuilder("WHERE 1=1");
      List<Object> params = new ArrayList<>();
      if (fieldKey != null && !fieldKey.isBlank()) {
        where.append(" AND field_key = ?");
        params.add(fieldKey);
      }
      if (state != null && !state.isBlank()) {
        where.append(" AND state = ?");
        params.add(state);
      }

      long total;
      try (PreparedStatement cps = connection.prepareStatement("SELECT COUNT(*) FROM obs_code_summary " + where)) {
        for (int i = 0; i < params.size(); i++) cps.setObject(i + 1, params.get(i));
        try (ResultSet rs = cps.executeQuery()) { total = rs.next() ? rs.getLong(1) : 0L; }
      }

      List<Map<String, Object>> items = new ArrayList<>();
      try (PreparedStatement ps = connection.prepareStatement(
          "SELECT field_key, iri, state, occurrences, distinct_records FROM obs_code_summary "
              + where + " ORDER BY field_key, iri COLLATE BINARY ASC, state LIMIT ? OFFSET ?")) {
        int idx = 1;
        for (Object p : params) ps.setObject(idx++, p);
        ps.setInt(idx++, limit);
        ps.setInt(idx, offset);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("fieldKey", rs.getString(1));
            row.put("iri", rs.getString(2));
            row.put("state", rs.getString(3));
            row.put("occurrences", rs.getLong(4));
            row.put("distinctRecords", rs.getLong(5));
            items.add(row);
          }
        }
      }

      Map<String, Object> out = new LinkedHashMap<>();
      out.put("fieldKey", fieldKey);
      out.put("state", state);
      out.put("total", total);
      out.put("offset", offset);
      out.put("limit", limit);
      out.put("hasMore", offset + items.size() < total);
      out.put("items", items);
      return out;
    } catch (SQLException e) {
      throw new ImpactLimits.OperationalFailureException("Failed paging observation codes", e);
    }
  }

  /**
   * Evaluates a streaming NDJSON observation file against verified companion evidence directories.
   *
   * <p>Resolves the standalone batch limitation where codes absent from both vocabularies were
   * collapsed into {@code outsideBoth}:
   * - When {@code catalogPath} is supplied, verifies all participating snapshots against each
   *   definition's manifest digests and checks resolved snapshots to separate {@code outsideBoth}
   *   from {@code absentFromBothSources}.
   * - When {@code catalogPath} is null, never collapses unchecked codes into {@code outsideBoth};
   *   reports explicit {@code outsideExpansionVocabularyPresenceUnknown} instead.
   */
  public static Map<String, Object> evaluateBatchObservations(
      Map<String, Path> fieldKeyToEvidenceDir,
      Path observationsFile,
      @Nullable Path catalogPath
  ) throws IOException, SQLException {
    if (!Files.isRegularFile(observationsFile)) {
      throw new ImpactLimits.InvalidInputException("Observations file does not exist");
    }

    // Keep a bounded number of SQLite handles even on corpora with many definitions.
    Map<Path, ImpactEvidenceReader> readersByDir = new LinkedHashMap<>(16, 0.75f, true) {
      @Override protected boolean removeEldestEntry(Map.Entry<Path, ImpactEvidenceReader> eldest) {
        if (size() <= 16) return false;
        eldest.getValue().close();
        return true;
      }
    };
    Map<Path, List<SnapshotStore>> snapshotsByDir = new HashMap<>();
    CatalogStore catalog = null;
    CatalogSnapshotProvider provider = null;
    Path tempDb = Files.createTempFile(".cedar-batch-obs-", ".sqlite");
    ResearchJson.setOwnerOnlyFile(tempDb);

    try {
      Map<Path, JsonNode> snapshots = new LinkedHashMap<>();
      Set<String> allAllowed = new HashSet<>();
      List<JsonNode> scenario = null;
      for (Path rawDir : fieldKeyToEvidenceDir.values()) {
        Path dir = rawDir.toAbsolutePath().normalize();
        if (snapshots.containsKey(dir)) continue;
        ImpactEvidenceReader reader = openVerified(dir, catalogPath);
        readersByDir.put(dir, reader);
        JsonNode manifest = reader.manifest();
        JsonNode request = manifest.path("request");
        String effectiveMode = manifest.has("mode") && manifest.get("mode").isTextual()
            ? manifest.get("mode").asText() : "large-branches";
        var binding = List.of(manifest.path("scope"), manifest.path("corpus"),
            ResearchJson.mapper().valueToTree(effectiveMode),
            manifest.path("inputs").path("catalogSha256"), request.path("before"),
            request.path("after"), request.path("policy"), request.path("upgradePinsFor"),
            request.path("allowedAcronyms"));
        if (scenario != null && !scenario.equals(binding)) {
          throw new ImpactLimits.InvalidInputException("Observation batch mixes scopes, modes, or release scenarios");
        }
        scenario = binding;
        snapshots.put(dir, manifest.path("inputs").path("snapshots"));
        for (JsonNode a : request.path("allowedAcronyms")) allAllowed.add(a.asText());
      }

      if (catalogPath != null) {
        catalog = CatalogStore.openForRead(catalogPath.toAbsolutePath().normalize().toString());
        provider = new CatalogSnapshotProvider(catalog, allAllowed);
        for (var entry : snapshots.entrySet()) {
          List<SnapshotStore> stores = new ArrayList<>();
          for (JsonNode snap : entry.getValue()) {
            String acronym = snap.path("acronym").asText("");
            String version = snap.path("versionId").asText("");
            stores.add(provider.forOntology(acronym, version).orElseThrow(() ->
                new ImpactLimits.InvalidInputException("Cannot verify observed code against selected release")));
          }
          snapshotsByDir.put(entry.getKey(), stores);
        }
      }

      try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + tempDb)) {
        try (Statement st = conn.createStatement()) {
          st.execute("PRAGMA journal_mode = OFF");
          st.execute("PRAGMA synchronous = OFF");
          st.execute("PRAGMA temp_store = FILE");
          st.execute("PRAGMA cache_size = -8192");
          st.executeUpdate("CREATE TABLE obs_slots(record_key TEXT, field_key TEXT, parent_context TEXT, ordinal INTEGER, PRIMARY KEY(record_key, field_key, parent_context, ordinal)) WITHOUT ROWID");
          st.executeUpdate("CREATE TABLE rec_state(record_key TEXT, state TEXT, PRIMARY KEY(record_key, state)) WITHOUT ROWID");
          st.executeUpdate("CREATE TABLE field_state(field_key TEXT, state TEXT, cnt INTEGER, PRIMARY KEY(field_key, state)) WITHOUT ROWID");
          st.executeUpdate("CREATE TABLE field_rec_state(field_key TEXT, record_key TEXT, state TEXT, PRIMARY KEY(field_key, record_key, state)) WITHOUT ROWID");
        }
        conn.setAutoCommit(false);

        long unknownFieldSlots = 0L;
        long totalSlots = 0L;
        Map<String, String> classificationCache = new LinkedHashMap<>(4097, 0.75f, true) {
          @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 4096; }
        };

        try (BufferedReader br = Files.newBufferedReader(observationsFile, StandardCharsets.UTF_8);
             PreparedStatement insSlot = conn.prepareStatement("INSERT INTO obs_slots VALUES (?, ?, ?, ?)");
             PreparedStatement insRec = conn.prepareStatement("INSERT OR IGNORE INTO rec_state VALUES (?, ?)");
             PreparedStatement insFieldRec = conn.prepareStatement("INSERT OR IGNORE INTO field_rec_state VALUES (?, ?, ?)");
             PreparedStatement insField = conn.prepareStatement(
                 "INSERT INTO field_state(field_key, state, cnt) VALUES (?, ?, 1) "
                     + "ON CONFLICT(field_key, state) DO UPDATE SET cnt = cnt + 1")) {
          long lineNum = 0L;
          for (String line; (line = br.readLine()) != null; ) {
            lineNum++;
            if (line.isBlank()) continue;
            JsonNode node = ResearchJson.readTreeStrict(line);
            if (!(node instanceof ObjectNode obj)) {
              throw new ImpactLimits.InvalidInputException("Observation line " + lineNum + " must be a JSON object");
            }
            for (Iterator<String> it = obj.fieldNames(); it.hasNext(); ) {
              String k = it.next();
              if (!STREAM_RECORD_FIELDS.contains(k)) {
                throw new ImpactLimits.InvalidInputException("Unknown observation field at line " + lineNum + ": " + k);
              }
            }
            String rk = obj.path("recordKey").textValue();
            String fk = obj.path("fieldKey").textValue();
            if (rk == null || rk.isBlank() || fk == null || fk.isBlank()) {
              throw new ImpactLimits.InvalidInputException("Missing recordKey or fieldKey at line " + lineNum);
            }
            String parentCtx = obj.has("parentContext") && !obj.get("parentContext").isNull()
                ? (obj.get("parentContext").isTextual() ? obj.get("parentContext").asText() : ResearchJson.toCompactJson(obj.get("parentContext")))
                : "[]";
            if (obj.has("ordinal") && (!obj.path("ordinal").isIntegralNumber() || !obj.path("ordinal").canConvertToInt())) {
              throw new ImpactLimits.InvalidInputException("Invalid ordinal at line " + lineNum);
            }
            int ordinal = obj.path("ordinal").asInt(0);
            if (ordinal < 0) {
              throw new ImpactLimits.InvalidInputException("Negative ordinal at line " + lineNum);
            }

            Path dir = fieldKeyToEvidenceDir.get(fk);
            if (dir == null) {
              unknownFieldSlots++;
              continue;
            }
            dir = dir.toAbsolutePath().normalize();
            try {
              insSlot.setString(1, rk); insSlot.setString(2, fk); insSlot.setString(3, parentCtx); insSlot.setInt(4, ordinal);
              insSlot.executeUpdate();
            } catch (SQLException dup) {
              throw new ImpactLimits.InvalidInputException("Duplicate observation slot at line " + lineNum, dup);
            }

            String status = obj.path("status").isTextual() ? obj.path("status").asText() : "";
            String code = obj.path("code").isTextual() ? obj.path("code").asText() : null;
            if (status.isBlank()) status = (code == null || code.isBlank()) ? "missing" : "coded";
            if (!Set.of("coded", "missing", "uncoded", "malformed").contains(status)) {
              throw new ImpactLimits.InvalidInputException("Unsupported observation status at line " + lineNum + ": " + status);
            }

            String classified;
            if (!"coded".equals(status)) {
              classified = status;
            } else if (code == null || code.isBlank()) {
              classified = "malformed";
            } else {
              ImpactEvidenceReader reader = readersByDir.computeIfAbsent(dir, ImpactEvidenceReader::openVerified);
              if (!"complete".equals(reader.summary().path("status").asText())
                  || "limit_exceeded".equals(reader.summary().path("inlineMode").asText(""))) {
                classified = "unresolved";
              } else {
                String cacheKey = dir + "\0" + code;
                classified = classificationCache.get(cacheKey);
                if (classified == null) {
                  classified = reader.classifyCode(code, snapshotsByDir.get(dir));
                  classificationCache.put(cacheKey, classified);
                }
              }
            }

            insRec.setString(1, rk); insRec.setString(2, classified); insRec.executeUpdate();
            insFieldRec.setString(1, fk); insFieldRec.setString(2, rk); insFieldRec.setString(3, classified); insFieldRec.executeUpdate();
            insField.setString(1, fk); insField.setString(2, classified); insField.executeUpdate();
            totalSlots++;
          }
        }
        conn.commit();

        Map<String, Long> occ = new TreeMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT state, SUM(cnt) FROM field_state GROUP BY state ORDER BY state")) {
          while (rs.next()) occ.put(rs.getString(1), rs.getLong(2));
        }
        Map<String, Long> recByCat = new TreeMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT state, COUNT(*) FROM rec_state GROUP BY state ORDER BY state")) {
          while (rs.next()) recByCat.put(rs.getString(1), rs.getLong(2));
        }
        long distinctObs = queryLong(conn, "SELECT COUNT(DISTINCT record_key) FROM rec_state");
        long confirmedAff = queryLong(conn, "SELECT COUNT(DISTINCT record_key) FROM rec_state WHERE state IN ('lost', 'gained')");
        long affectedFields = queryLong(conn, "SELECT COUNT(DISTINCT field_key) FROM field_state WHERE state IN ('lost', 'gained')");
        boolean hasUnres = unknownFieldSlots > 0 || occ.getOrDefault("unresolved", 0L) > 0L;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", hasUnres ? "unresolved" : "measured");
        out.put("vocabularyPresenceChecked", catalogPath != null);
        out.put("totalSlots", totalSlots);
        out.put("unknownFieldSlots", unknownFieldSlots);
        out.put("distinctObservedRecords", distinctObs);
        out.put("occurrenceCounts", occ);
        out.put("recordCountsByCategory", recByCat);
        out.put("confirmedLosingRecords", recByCat.getOrDefault("lost", 0L));
        out.put("distinctLosingRecords", hasUnres ? null : recByCat.getOrDefault("lost", 0L));
        out.put("confirmedGainingRecords", recByCat.getOrDefault("gained", 0L));
        out.put("distinctGainingRecords", hasUnres ? null : recByCat.getOrDefault("gained", 0L));
        out.put("confirmedAffectedRecords", confirmedAff);
        out.put("distinctAffectedRecords", hasUnres ? null : confirmedAff);
        out.put("affectedFields", affectedFields);
        out.put("epistemicNotice", LargeBranchImpactEngine.EPISTEMIC_NOTICE);
        return out;
      }
    } finally {
      for (ImpactEvidenceReader r : readersByDir.values()) r.close();
      if (provider != null) provider.close();
      else if (catalog != null) try { catalog.close(); } catch (SQLException ignored) {}
      Files.deleteIfExists(tempDb);
    }
  }

  private String classifyCode(String code, @Nullable List<SnapshotStore> resolvedStores) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(
        "SELECT d.membership FROM term_dict t JOIN member_diff d ON d.tid = t.tid WHERE t.iri = ?")) {
      ps.setString(1, code);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return switch (rs.getString(1)) {
            case "shared" -> "retained";
            case "removed" -> "lost";
            case "added" -> "gained";
            default -> "outsideBoth";
          };
        }
      }
    }
    if (resolvedStores == null || resolvedStores.isEmpty()) {
      return "outsideExpansionVocabularyPresenceUnknown";
    }
    for (SnapshotStore store : resolvedStores) {
      if (store.contains(code)) return "outsideBoth";
    }
    return "absentFromBothSources";
  }

  private Map<String, Object> buildSideExplanation(String side, String sideStatus, @Nullable Long tid) throws SQLException {
    List<Map<String, Object>> activeWitnesses = new ArrayList<>();
    List<Map<String, Object>> maskedWitnesses = new ArrayList<>();
    List<Map<String, Object>> rootAnchors = new ArrayList<>();
    Map<String, Object> actionEffect = null;

    if (tid != null) {
      try (PreparedStatement ps = connection.prepareStatement("""
              SELECT w.source_id, w.parent_tid, w.depth, w.included, w.masked_by_delete,
                     w.pref_label, w.obsolete, w.replaced_by,
                     s.kind, s.ordinal, s.acronym, s.declared, s.binding, s.resolved, s.target, s.max_depth
              FROM witness w
              JOIN source_spec s ON s.side = w.side AND s.source_id = w.source_id
              WHERE w.side = ? AND w.tid = ?
              ORDER BY w.source_id ASC""")) {
        ps.setString(1, side);
        ps.setLong(2, tid);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            int sourceId = rs.getInt(1);
            boolean included = rs.getInt(4) != 0;
            boolean masked = rs.getInt(5) != 0;
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("sourceId", sourceId);
            w.put("kind", rs.getString(9));
            w.put("ordinal", rs.getInt(10));
            w.put("acronym", rs.getString(11));
            w.put("declared", rs.getString(12));
            w.put("binding", rs.getString(13));
            w.put("resolved", rs.getString(14));
            w.put("target", rs.getString(15));
            w.put("maxDepth", rs.getInt(16));
            w.put("depth", rs.getInt(3));
            w.put("path", reconstructPath(side, sourceId, tid));
            w.put("label", rs.getString(6));
            w.put("obsolete", rs.getInt(7) != 0);
            w.put("replacedBy", rs.getString(8));

            if (included && !masked) activeWitnesses.add(w);
            else if (included) maskedWitnesses.add(w);
            else rootAnchors.add(w);
          }
        }
      }

      try (PreparedStatement aps = connection.prepareStatement(
          "SELECT effective_action, action_index, source_acronym, masked_witness_count, moved_absent "
              + "FROM action_effect WHERE side = ? AND tid = ?")) {
        aps.setString(1, side);
        aps.setLong(2, tid);
        try (ResultSet rs = aps.executeQuery()) {
          if (rs.next()) {
            actionEffect = new LinkedHashMap<>();
            actionEffect.put("action", rs.getString(1));
            actionEffect.put("actionIndex", rs.getInt(2));
            actionEffect.put("sourceAcronym", rs.getString(3));
            actionEffect.put("maskedWitnessCount", rs.getInt(4));
            actionEffect.put("movedAbsent", rs.getInt(5) != 0);
          }
        }
      }
    }

    String decision = !"complete".equals(sideStatus) ? "unresolved" : (!activeWitnesses.isEmpty() ? "included" : "excluded");
    String reason;
    if (actionEffect != null) {
      reason = (String) actionEffect.get("action");
    } else if ("included".equals(decision)) {
      reason = "See membership paths";
    } else if ("excluded".equals(decision)) {
      if (!rootAnchors.isEmpty()) {
        boolean isValueSet = rootAnchors.stream().allMatch(r -> "valueSets".equals(r.get("kind")));
        reason = isValueSet ? "Value-set root always excluded" : "Branch root excluded by policy";
      } else {
        reason = "Outside evaluated sources or depth";
      }
    } else {
      reason = "See diagnostics";
    }

    Map<String, Object> sideOut = new LinkedHashMap<>();
    sideOut.put("sideStatus", sideStatus);
    sideOut.put("decision", decision);
    sideOut.put("reason", reason);
    sideOut.put("witnesses", activeWitnesses);
    if (!maskedWitnesses.isEmpty()) sideOut.put("maskedByDeleteWitnesses", maskedWitnesses);
    if (!rootAnchors.isEmpty()) sideOut.put("excludedRootAnchors", rootAnchors);
    if (actionEffect != null) sideOut.put("actionEffect", actionEffect);
    return sideOut;
  }

  private Map<String, Object> buildChangeAnalysis(
      String membership,
      @Nullable Map<String, Object> diffRow,
      Map<String, Object> beforeSide,
      @Nullable Map<String, Object> afterSide
  ) {
    Map<String, Object> analysis = new LinkedHashMap<>();
    analysis.put("membership", membership);
    if ("unresolved".equals(membership)) {
      analysis.put("cause", "comparison_incomplete");
      return analysis;
    }
    if (diffRow != null) {
      analysis.put("cause", diffRow.get("cause"));
      if ("shared".equals(membership)) {
        analysis.put("labelChanged", diffRow.get("labelChanged"));
        analysis.put("pathChanged", diffRow.get("pathChanged"));
        analysis.put("metadataChanged", diffRow.get("metadataChanged"));
        analysis.put("retainedViaAlternativeSource", diffRow.get("retainedViaAlternativeSource"));
        if (diffRow.get("routeDetail") != null) analysis.put("sourceTransition", diffRow.get("routeDetail"));
      } else if ("removed".equals(membership)) {
        analysis.put("afterVocabularyPresence", diffRow.get("oppositePresence"));
      } else if ("added".equals(membership)) {
        analysis.put("beforeVocabularyPresence", diffRow.get("oppositePresence"));
      }
      return analysis;
    }

    boolean maskedBefore = beforeSide.containsKey("actionEffect")
        && "delete".equals(((Map<?, ?>) beforeSide.get("actionEffect")).get("action"));
    boolean maskedAfter = afterSide != null && afterSide.containsKey("actionEffect")
        && "delete".equals(((Map<?, ?>) afterSide.get("actionEffect")).get("action"));
    boolean rootBefore = beforeSide.containsKey("excludedRootAnchors");
    boolean rootAfter = afterSide != null && afterSide.containsKey("excludedRootAnchors");

    if (maskedBefore || maskedAfter) {
      analysis.put("cause", "masked_by_action");
    } else if (rootBefore || rootAfter) {
      boolean vsOnly = isOnlyValueSetAnchor(beforeSide) && (afterSide == null || isOnlyValueSetAnchor(afterSide));
      analysis.put("cause", vsOnly ? "value_set_root_excluded" : "root_excluded_by_policy");
    } else {
      analysis.put("cause", "outside_evaluated_sources_or_depth");
      // Derived evidence never fabricates vocabulary presence for unchecked IRIs.
      analysis.put("vocabularyPresence", "unknown");
    }
    return analysis;
  }

  private static boolean isOnlyValueSetAnchor(Map<String, Object> side) {
    Object anchors = side.get("excludedRootAnchors");
    if (!(anchors instanceof List<?> list) || list.isEmpty()) return false;
    for (Object item : list) {
      if (item instanceof Map<?, ?> m && !"valueSets".equals(m.get("kind"))) return false;
    }
    return true;
  }

  private List<String> reconstructPath(String side, int sourceId, long tid) throws SQLException {
    List<String> reversed = new ArrayList<>();
    Long cur = tid;
    int guard = 1024;
    try (PreparedStatement ps = connection.prepareStatement(
        "SELECT t.iri, w.parent_tid FROM witness w JOIN term_dict t ON t.tid = w.tid "
            + "WHERE w.side = ? AND w.source_id = ? AND w.tid = ?")) {
      while (cur != null && guard-- > 0) {
        ps.setString(1, side); ps.setInt(2, sourceId); ps.setLong(3, cur);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) break;
          reversed.add(rs.getString(1));
          long parent = rs.getLong(2);
          cur = rs.wasNull() ? null : parent;
        }
      }
    }
    Collections.reverse(reversed);
    return reversed;
  }

  private @Nullable Long lookupTid(String iri) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement("SELECT tid FROM term_dict WHERE iri = ?")) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : null; }
    }
  }

  private @Nullable Map<String, Object> lookupMemberDiff(long tid) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement("""
            SELECT membership, cause, label_changed, path_changed, metadata_changed, retained_alt_source,
                   before_label, after_label, before_obsolete, after_obsolete,
                   before_replaced_by, after_replaced_by, opposite_presence_json, route_detail_json
            FROM member_diff WHERE tid = ?""")) {
      ps.setLong(1, tid);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("membership", rs.getString(1));
        m.put("cause", rs.getString(2));
        m.put("labelChanged", rs.getInt(3) != 0);
        m.put("pathChanged", rs.getInt(4) != 0);
        m.put("metadataChanged", rs.getInt(5) != 0);
        m.put("retainedViaAlternativeSource", rs.getInt(6) != 0);
        m.put("beforeLabel", rs.getString(7));
        m.put("afterLabel", rs.getString(8));
        m.put("beforeObsolete", rs.getObject(9) == null ? null : rs.getInt(9) != 0);
        m.put("afterObsolete", rs.getObject(10) == null ? null : rs.getInt(10) != 0);
        m.put("beforeReplacedBy", rs.getString(11));
        m.put("afterReplacedBy", rs.getString(12));
        String opp = rs.getString(13);
        m.put("oppositePresence", opp == null ? List.of() : ResearchJson.readTreeStrict(opp));
        String rd = rs.getString(14);
        m.put("routeDetail", rd == null ? null : ResearchJson.readTreeStrict(rd));
        return m;
      }
    }
  }

  private @Nullable Map<String, Object> lookupProbe(String iri) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement("""
            SELECT before_decision, before_reason, before_verification_json,
                   after_decision, after_reason, after_verification_json, is_default
            FROM probe_result WHERE iri = ?""")) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("decision", rs.getString(1));
        b.put("reason", rs.getString(2));
        b.put("verification", ResearchJson.readTreeStrict(rs.getString(3)));
        m.put("before", b);
        if (rs.getString(4) != null) {
          Map<String, Object> a = new LinkedHashMap<>();
          a.put("decision", rs.getString(4));
          a.put("reason", rs.getString(5));
          a.put("verification", ResearchJson.readTreeStrict(rs.getString(6)));
          m.put("after", a);
        }
        m.put("isDefault", rs.getInt(7) != 0);
        return m;
      }
    }
  }

  private List<Map<String, Object>> lookupObservationsForIri(String iri) throws SQLException {
    List<Map<String, Object>> out = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(
        "SELECT field_key, state, occurrences, distinct_records FROM obs_code_summary WHERE iri = ? ORDER BY field_key, state")) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          Map<String, Object> row = new LinkedHashMap<>();
          row.put("fieldKey", rs.getString(1));
          row.put("state", rs.getString(2));
          row.put("occurrences", rs.getLong(3));
          row.put("distinctRecords", rs.getLong(4));
          out.add(row);
        }
      }
    }
    return out;
  }

  private long countCategory(String category) throws SQLException {
    if ("all".equals(category)) return queryLong(connection, "SELECT COUNT(*) FROM member_diff");
    if ("shared".equals(category)) return queryLong(connection, "SELECT COUNT(*) FROM member_diff WHERE membership = 'shared'");
    try (PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*) FROM diff_category WHERE category = ?")) {
      ps.setString(1, category);
      try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : 0L; }
    }
  }

  private static Map<String, Object> readChangeItem(ResultSet rs) throws SQLException {
    Map<String, Object> item = new LinkedHashMap<>();
    item.put("iri", rs.getString(1));
    item.put("membership", rs.getString(2));
    item.put("cause", rs.getString(3));
    item.put("labelChanged", rs.getInt(4) != 0);
    item.put("pathChanged", rs.getInt(5) != 0);
    item.put("metadataChanged", rs.getInt(6) != 0);
    item.put("retainedViaAlternativeSource", rs.getInt(7) != 0);
    item.put("beforeLabel", rs.getString(8));
    item.put("afterLabel", rs.getString(9));
    item.put("beforeObsolete", rs.getObject(10) == null ? null : rs.getInt(10) != 0);
    item.put("afterObsolete", rs.getObject(11) == null ? null : rs.getInt(11) != 0);
    item.put("beforeReplacedBy", rs.getString(12));
    item.put("afterReplacedBy", rs.getString(13));
    return item;
  }

  private static void verifyDeltaJsonl(Path file, long expectedCount, String name, List<String> errors) {
    if (!Files.isRegularFile(file)) { errors.add("Missing " + name); return; }
    long count = 0L;
    String prev = null;
    try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      for (String line; (line = br.readLine()) != null; ) {
        JsonNode node = ResearchJson.readTreeStrict(line);
        if (!node.isTextual()) { errors.add(name + " line " + (count + 1) + " is not a JSON string"); return; }
        String iri = node.asText();
        if (prev != null && ResearchJson.UTF8_UNSIGNED_ORDER.compare(prev, iri) >= 0) {
          errors.add(name + " is not strictly sorted unique unsigned UTF-8 at line " + (count + 1));
          return;
        }
        prev = iri;
        count++;
      }
      if (count != expectedCount) errors.add(name + " line count " + count + " does not match summary count " + expectedCount);
    } catch (IOException | ImpactLimits.ImpactException e) {
      errors.add("Failed reading " + name + ": " + e.getMessage());
    }
  }

  private static void verifySqliteReadOnly(
      Path dbPath,
      JsonNode manifest,
      String expectedFingerprint,
      String expectedStatus,
      int expectedSchemaVersion,
      String expectedEngineVersion,
      boolean legacyV100,
      String expectedMode,
      boolean allowLargeOntologies,
      int maxWholeConcepts,
      List<String> errors
  ) {
    try (Connection conn = openReadOnlySqlite(dbPath); Statement st = conn.createStatement()) {
      st.execute("PRAGMA query_only = ON");
      try (ResultSet rs = st.executeQuery("PRAGMA quick_check")) {
        if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
          errors.add("evidence.sqlite failed SQLite quick_check");
          return;
        }
      }
      Set<String> tables = new HashSet<>();
      try (ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'")) {
        while (rs.next()) tables.add(rs.getString(1));
      }
      for (String required : List.of("meta", "source_spec", "term_dict", "witness", "member_diff", "diff_category")) {
        if (!tables.contains(required)) {
          errors.add("evidence.sqlite missing required table: " + required);
          return;
        }
      }
      Map<String, String> meta = new LinkedHashMap<>();
      try (ResultSet rs = st.executeQuery(
          "SELECT key, value FROM meta WHERE key IN ("
              + "'fingerprint','status','schema_version','engine_version','mode',"
              + "'allow_large_ontologies','worker_identity_json','effective_limits_json','ordered_inputs_sha256')")) {
        while (rs.next()) meta.put(rs.getString(1), rs.getString(2));
      }
      if (!expectedFingerprint.equals(meta.get("fingerprint"))) errors.add("evidence.sqlite fingerprint does not match manifest");
      if (!expectedStatus.equals(meta.get("status"))) errors.add("evidence.sqlite status does not match manifest");
      if (meta.containsKey("schema_version") && !String.valueOf(expectedSchemaVersion).equals(meta.get("schema_version"))) {
        errors.add("evidence.sqlite schema_version does not match manifest");
      }
      if (meta.containsKey("engine_version") && !expectedEngineVersion.equals(meta.get("engine_version"))) {
        errors.add("evidence.sqlite engine_version does not match manifest");
      }
      if (!legacyV100 && ImpactWorkDatabase.SUPPORTED_ENGINE_VERSIONS.contains(expectedEngineVersion)) {
        if (!expectedMode.equals(meta.get("mode"))) {
          errors.add("evidence.sqlite mode does not match manifest");
        }
        if (!String.valueOf(allowLargeOntologies).equals(meta.get("allow_large_ontologies"))) {
          errors.add("evidence.sqlite allow_large_ontologies does not match manifest");
        }
        String expectedWorker = manifest.has("worker") ? ResearchJson.toCanonicalJson(manifest.get("worker")) : "";
        if (!expectedWorker.equals(meta.get("worker_identity_json"))) {
          errors.add("evidence.sqlite worker_identity_json does not match manifest");
        }
        String expectedLimits = manifest.has("limits") ? ResearchJson.toCanonicalJson(manifest.get("limits")) : "";
        if (!expectedLimits.equals(meta.get("effective_limits_json"))) {
          errors.add("evidence.sqlite effective_limits_json does not match manifest");
        }
        String expectedInputsSha = manifest.path("inputs").path("orderedInputsSha256").asText("");
        if (!expectedInputsSha.equals(meta.get("ordered_inputs_sha256"))) {
          errors.add("evidence.sqlite ordered_inputs_sha256 does not match manifest");
        }
      }
      if (!allowLargeOntologies) {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT acronym, member_count FROM source_spec "
                + "WHERE kind = 'ontologies' AND status = 'complete' AND member_count > ? LIMIT 1")) {
          ps.setInt(1, maxWholeConcepts);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              errors.add("Whole-ontology source " + rs.getString(1) + " (" + rs.getLong(2)
                  + " concepts) exceeds non-opt-in limit without large-ontologies mode");
            }
          }
        }
      }
    } catch (SQLException e) {
      errors.add("Corrupted or unreadable evidence.sqlite");
    }
  }

  private static void verifyCatalogInputs(JsonNode manifest, Path catalogPath, List<String> errors) {
    JsonNode inputs = manifest.path("inputs");
    String expectedCatalogSha = inputs.path("catalogSha256").asText("");
    if (!expectedCatalogSha.isBlank()) {
      try {
        if (!expectedCatalogSha.equals(ResearchJson.sha256File(catalogPath))) {
          errors.add("Catalog file digest has changed since evidence was generated");
        }
      } catch (IOException e) {
        errors.add("Cannot read catalog file for provenance check");
        return;
      }
    }
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toAbsolutePath().normalize().toString())) {
      JsonNode snaps = inputs.path("snapshots");
      if (snaps.isArray()) {
        for (JsonNode s : snaps) {
          String acronym = s.path("acronym").asText("");
          String versionId = s.path("versionId").asText("");
          String expectedSqliteSha = s.path("sqliteSha256").asText("");
          String expectedSourceHash = s.path("sourceFileHash").isNull() ? null : s.path("sourceFileHash").asText();
          Optional<CatalogStore.SnapshotInfo> infoOpt = catalog.resolveVersion(acronym, versionId);
          if (infoOpt.isEmpty()) {
            errors.add("Snapshot no longer present in catalog: " + acronym + "@" + versionId);
            continue;
          }
          CatalogStore.SnapshotInfo info = infoOpt.get();
          if (expectedSourceHash != null && !expectedSourceHash.equals(info.fileHash())) {
            errors.add("Catalog sourceFileHash changed for " + acronym + "@" + versionId);
          }
          try {
            String actualSha = ResearchJson.sha256File(Path.of(info.requireFilePath()));
            if (!expectedSqliteSha.equals(actualSha)) {
              errors.add("Snapshot SQLite file bytes changed for " + acronym + "@" + versionId);
            }
          } catch (IOException | IllegalStateException e) {
            errors.add("Snapshot SQLite file missing or unreadable for " + acronym + "@" + versionId);
          }
        }
      }
    } catch (SQLException e) {
      errors.add("Failed opening catalog for provenance check: " + e.getMessage());
    }
  }

  private static long queryLong(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  @Override
  public void close() {
    try { connection.close(); } catch (SQLException ignored) {}
  }
}
