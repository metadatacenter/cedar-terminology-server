package org.metadatacenter.terms.research;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.Action;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.TermMembershipVerifier;
import org.metadatacenter.terms.TermVerification;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Bounded-memory, disk-backed release-impact engine for large branches and direct-child value sets
 * integrated into CEDAR's terminology research package.
 *
 * <p>Reuses {@link CatalogStore}, {@link CatalogSnapshotProvider}, {@link SnapshotStore},
 * {@link ValueConstraints}, and {@link TermMembershipVerifier} directly for exact version binding,
 * allowlist enforcement, source identity verification, and ranking-independent probe verification.
 * All source catalogs and snapshots are accessed strictly read-only.
 */
public final class LargeBranchImpactEngine {
  public static final String EPISTEMIC_NOTICE =
      "Paired transition counts describe exact-identifier membership changes between the selected baseline and "
          + "candidate releases only. They do not establish historical release coverage for unpinned fields, "
          + "do not equate to exact TermMembershipVerifier checks or what a picker displayed, and make no "
          + "semantic-equivalence or scientific-suitability claims.";

  private static final List<String> KINDS = List.of("branches", "classes", "valueSets", "ontologies");
  private static final String NULL_SENTINEL = "\u0000__NULL__\u0000";
  private static final Set<String> STREAM_RECORD_FIELDS = Set.of(
      "recordKey", "fieldKey", "parentContext", "ordinal", "status", "code"
  );

  private final CatalogSnapshotProvider provider;
  private final TermMembershipVerifier verifier;
  private final Set<String> allowedAcronyms;

  public LargeBranchImpactEngine(CatalogSnapshotProvider provider, Set<String> allowedAcronyms) {
    if (!provider.supportsVersionPins()) {
      throw new IllegalArgumentException("Provider must support exact version pins");
    }
    this.provider = provider;
    this.verifier = new TermMembershipVerifier(provider, null);
    this.allowedAcronyms = Set.copyOf(allowedAcronyms);
  }

  public record Request(
      JsonNode constraints,
      Map<String, String> before,
      @Nullable Map<String, String> after,
      ConstraintEvaluator.RootPolicy policy,
      List<String> probes,
      @Nullable List<List<String>> inlineObservations,
      @Nullable String upgradePinsFor,
      @Nullable String fingerprint,
      @Nullable String scope,
      @Nullable String corpus,
      @Nullable Path observationsFile,
      @Nullable String fieldKey,
      @Nullable Path evidenceDir,
      @Nullable Path exportPath,
      boolean publishCompanion
  ) {}

  public record Outcome(
      String status,
      String inlineMode,
      String fingerprint,
      Map<String, Object> summary,
      @Nullable Map<String, Object> manifest,
      @Nullable Path evidenceDir,
      @Nullable Path exportPath,
      long elapsedMillis,
      long peakTempBytes
  ) {}

  static final class ExpansionBoundReached extends RuntimeException {
    ExpansionBoundReached(String message) { super(message); }
  }

  private record BoundSource(
      int sourceId,
      String kind,
      int ordinal,
      String acronym,
      @Nullable String declared,
      String binding,
      @Nullable String resolved,
      String target,
      int maxDepth,
      @Nullable String iri,
      @Nullable String sourceSystem
  ) {
    ConstraintEvaluator.Source toEvaluatorSource() {
      return new ConstraintEvaluator.Source(kind, ordinal, acronym, declared, resolved, target, maxDepth);
    }
  }

  private record VerifiedSnapshot(
      CatalogStore.SnapshotInfo info,
      Path filePath,
      String sqliteSha256,
      long sqliteByteSize,
      CatalogStore.@Nullable SnapshotIdentity identity,
      CatalogStore.@Nullable SnapshotProvenance provenance
  ) {}

  private record SideExpansion(
      String side,
      String status,
      boolean unresolved,
      @Nullable Long distinctMemberCount,
      long observedActiveWitnesses,
      int totalSourceSpecs,
      List<BoundSource> sources,
      List<String> diagnostics,
      List<String> problems,
      List<String> warnings,
      @Nullable ValueConstraints boundConstraints,
      Map<String, VerifiedSnapshot> verifiedSnapshots,
      Map<String, SnapshotStore> openStores
  ) {}

  private record ExpandedWholeRef(String side, int sourceId) {}
  private record ActionApplyResult(boolean unresolved, int totalSourceSpecs) {}

  private record DiffCounts(
      long before,
      long after,
      long added,
      long removed,
      long shared,
      long labelsChanged,
      long pathsChanged,
      long metadataChanged,
      long removedLostFromVocabulary,
      long removedPresentOutsideBranch,
      long removedMaskedByAction,
      long addedNewInVocabulary,
      long addedMovedIntoScope,
      long addedByMoveAction,
      long sharedRetainedAlternativeSource
  ) {}

  private record WitnessRow(
      String side,
      int sourceId,
      String kind,
      int ordinal,
      String acronym,
      String target,
      int depth,
      @Nullable String label,
      boolean obsolete,
      @Nullable String replacedBy,
      byte[] pathHash
  ) {}

  private record RouteKey(String kind, String acronym, int depth, int cachedHash, byte[] pathHash) {
    static RouteKey of(String kind, String acronym, int depth, byte[] pathHash) {
      int h = Objects.hash(kind, acronym, depth) * 31 + Arrays.hashCode(pathHash);
      return new RouteKey(kind, acronym, depth, h, pathHash);
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof RouteKey other)) return false;
      return depth == other.depth && kind.equals(other.kind)
          && acronym.equals(other.acronym) && Arrays.equals(pathHash, other.pathHash);
    }

    @Override
    public int hashCode() { return cachedHash; }
  }

  private record MetaPair(boolean obsolete, String replacedByKey) {}
  private record SourceKey(String kind, int ordinal, String acronym, String target) {}
  private record PendingBoundaryItem(
      long tid, String iri, String membership,
      @Nullable String label, boolean obsolete, @Nullable String replacedBy,
      boolean onlyMoveAction
  ) {}
  private record DefaultValueSpec(boolean present, @Nullable String termUri, boolean validShape) {}
  private record CodeClassification(String state, boolean retainedViaAltSource) {}

  public Outcome evaluate(
      Request request,
      ImpactLimits limits,
      ImpactLimits.CancellationToken cancellation
  ) {
    return evaluate(request, limits, cancellation, null);
  }

  Outcome evaluate(
      Request request,
      ImpactLimits limits,
      ImpactLimits.CancellationToken cancellation,
      ImpactWorkDatabase.@Nullable SharedSourceCache sourceCache
  ) {
    long startNanos = System.nanoTime();
    Objects.requireNonNull(request);
    Objects.requireNonNull(request.policy());
    Objects.requireNonNull(limits);
    Objects.requireNonNull(cancellation);
    cancellation.checkCancelled();

    ConstraintEvaluator.PinUpgrade pinUpgrade = null;
    if (request.upgradePinsFor() != null) {
      String baseline = request.before().get(request.upgradePinsFor());
      String candidate = request.after() == null ? null : request.after().get(request.upgradePinsFor());
      if (request.after() == null || baseline == null) {
        throw new ImpactLimits.InvalidInputException("Pin simulations require both releases");
      }
      if (candidate == null || candidate.isBlank() || candidate.equalsIgnoreCase("latest")
          || baseline.isBlank() || baseline.equalsIgnoreCase("latest")
          || candidate.equals(baseline)) {
        throw new ImpactLimits.InvalidInputException("Specify distinct, fixed baseline and candidate IDs");
      }
      pinUpgrade = new ConstraintEvaluator.PinUpgrade(request.upgradePinsFor(), baseline);
    }

    Path targetEvidenceDir = request.evidenceDir() == null ? null : request.evidenceDir().toAbsolutePath().normalize();
    Path targetExportPath = request.exportPath() == null ? null : request.exportPath().toAbsolutePath().normalize();
    requireFreshOutput(targetEvidenceDir);
    requireFreshOutput(targetExportPath);
    if (targetEvidenceDir != null && targetExportPath != null
        && (targetExportPath.startsWith(targetEvidenceDir) || targetEvidenceDir.startsWith(targetExportPath))) {
      throw new ImpactLimits.InvalidInputException("Evidence and export paths must be separate");
    }
    if (request.after() == null) {
      throw new ImpactLimits.InvalidInputException("Large-branch comparison requires both scenarios");
    }

    Path stageBaseParent = resolveStageParent(targetEvidenceDir, targetExportPath);
    Path stageParent;
    Path stageDir;
    Path scratchDir;
    try {
      Files.createDirectories(stageBaseParent);
      stageParent = Files.createTempDirectory(stageBaseParent, ".cedar-impact-stage-");
      ResearchJson.setOwnerOnlyDir(stageParent);
      stageDir = stageParent.resolve("out");
      scratchDir = stageParent.resolve("scratch");
    } catch (IOException e) {
      throw new ImpactLimits.OperationalFailureException("Failed to create private staging directory", e);
    }

    Map<String, VerifiedSnapshot> verifiedPool = new LinkedHashMap<>();
    Map<String, ExpandedWholeRef> expandedWholeBySha = new HashMap<>();

    try (ImpactWorkDatabase work = ImpactWorkDatabase.create(stageDir, scratchDir, limits, cancellation)) {
      Optional<Path> catalogFile = provider.catalog().databaseFile();
      String catalogShaBefore = catalogFile.isPresent() ? ResearchJson.sha256File(catalogFile.get()) : null;
      String obsShaBefore = request.observationsFile() != null
          ? ResearchJson.sha256File(request.observationsFile()) : null;

      SideExpansion beforeSide = expandSide(
          "before", request.constraints(), request.before(), request.policy(), null,
          work, verifiedPool, expandedWholeBySha, sourceCache
      );

      SideExpansion afterSide = expandSide(
          "after", request.constraints(), request.after(), request.policy(), pinUpgrade,
          work, verifiedPool, expandedWholeBySha, sourceCache
      );
      boolean bothComplete = "complete".equals(beforeSide.status()) && "complete".equals(afterSide.status());

      DiffCounts diffCounts = null;
      Path addedPath = stageDir.resolve("added.jsonl");
      Path removedPath = stageDir.resolve("removed.jsonl");

      if (bothComplete) {
        diffCounts = computeAndWriteDiff(work, beforeSide, afterSide, addedPath, removedPath, sourceCache);
      } else {
        work.createDiffIndexes();
      }

      DefaultValueSpec defaultSpec = parseDefaultValue(
          request.constraints() != null ? request.constraints().get("defaultValue") : null
      );
      ProbeEvaluation probeEval = evaluateProbesAndDefault(
          request, defaultSpec, beforeSide, afterSide, work
      );

      ConstraintEvaluator.Coverage beforeCoverage = null;
      ConstraintEvaluator.Coverage afterCoverage = null;
      if (request.inlineObservations() != null) {
        beforeCoverage = computeInlineSideCoverage(request.inlineObservations(), "before", beforeSide, work);
        if (afterSide != null) {
          afterCoverage = computeInlineSideCoverage(request.inlineObservations(), "after", afterSide, work);
        }
      }

      String defaultFieldKey = request.fieldKey() != null ? request.fieldKey() : "default";
      Map<String, Object> observationImpact = analyzePairedObservations(
          request.observationsFile(), request.inlineObservations(),
          request.fieldKey(), defaultFieldKey,
          beforeSide, afterSide, work
      );

      verifyInputStability(catalogFile.orElse(null), catalogShaBefore, verifiedPool, request.observationsFile(), obsShaBefore);

      String fingerprint = request.fingerprint() != null && !request.fingerprint().isBlank()
          ? request.fingerprint()
          : computeDefinitionFingerprint(request, limits);

      String overallStatus = afterSide == null ? beforeSide.status()
          : (bothComplete ? "complete" : "unavailable");

      long maxSideMembers = Math.max(
          beforeSide.distinctMemberCount() != null ? beforeSide.distinctMemberCount() : beforeSide.observedActiveWitnesses(),
          afterSide == null ? 0L : (afterSide.distinctMemberCount() != null ? afterSide.distinctMemberCount() : afterSide.observedActiveWitnesses())
      );
      boolean companionPublished = targetEvidenceDir != null && request.publishCompanion();
      boolean exceedsInlineLimit = maxSideMembers > limits.inlineMemberLimit();
      String inlineMode;
      if (!exceedsInlineLimit) {
        inlineMode = "inline";
      } else if (companionPublished) {
        inlineMode = "companion";
      } else {
        inlineMode = "limit_exceeded";
      }

      Map<String, Object> summary = buildSummary(
          request, limits, fingerprint, overallStatus, inlineMode, beforeSide, afterSide, diffCounts,
          probeEval, beforeCoverage, afterCoverage, observationImpact
      );
      Map<String, Object> workerMeta = workerIdentity();
      Map<String, Object> limitsMeta = buildLimitsMap(limits);
      List<Map<String, Object>> snapshotsMeta = buildSnapshotsList(verifiedPool);
      Map<String, Object> orderedSources = buildOrderedSources(beforeSide, afterSide);
      String orderedInputsSha = computeOrderedInputsSha256(
          request, catalogShaBefore, obsShaBefore, snapshotsMeta, orderedSources
      );

      work.putMeta("schema_version", String.valueOf(ImpactWorkDatabase.EVIDENCE_SCHEMA_VERSION));
      work.putMeta("engine_version", ImpactWorkDatabase.ENGINE_VERSION);
      work.putMeta("mode", limits.mode());
      work.putMeta("allow_large_ontologies", String.valueOf(limits.allowLargeOntologies()));
      work.putMeta("worker_identity_json", ResearchJson.toCanonicalJson(workerMeta));
      work.putMeta("effective_limits_json", ResearchJson.toCanonicalJson(limitsMeta));
      work.putMeta("ordered_inputs_sha256", orderedInputsSha);
      work.putMeta("status", overallStatus);
      work.putMeta("policy", request.policy().name());
      work.putMeta("fingerprint", fingerprint);
      if (request.scope() != null) work.putMeta("scope", request.scope());
      if (request.corpus() != null) work.putMeta("corpus", request.corpus());
      work.putMeta("constraints_json", ResearchJson.toCanonicalJson(request.constraints()));
      work.putMeta("summary_json", ResearchJson.toCanonicalJson(summary));
      work.finalizeEvidence();

      String evidenceSha = ResearchJson.sha256File(work.evidencePath());

      Path summaryPath = stageDir.resolve("summary.json");
      Files.writeString(summaryPath, ResearchJson.toPrettyJson(summary), StandardCharsets.UTF_8);
      ResearchJson.setOwnerOnlyFile(summaryPath);

      Map<String, String> outputHashes = new LinkedHashMap<>();
      outputHashes.put("summary.json", ResearchJson.sha256File(summaryPath));
      outputHashes.put("evidence.sqlite", evidenceSha);
      if (bothComplete) {
        outputHashes.put("added.jsonl", ResearchJson.sha256File(addedPath));
        outputHashes.put("removed.jsonl", ResearchJson.sha256File(removedPath));
      }

      Map<String, Object> invariants = new LinkedHashMap<>();
      if (diffCounts != null) {
        invariants.put("beforeEqualsRemovedPlusShared", diffCounts.before() == diffCounts.removed() + diffCounts.shared());
        invariants.put("afterEqualsAddedPlusShared", diffCounts.after() == diffCounts.added() + diffCounts.shared());
      } else {
        invariants.put("authoritativeDeltaFilesOmitted", !Files.exists(addedPath) && !Files.exists(removedPath));
      }

      Map<String, Object> manifest = buildManifest(
          request, fingerprint, overallStatus, catalogShaBefore, obsShaBefore,
          snapshotsMeta, orderedSources, orderedInputsSha, workerMeta, outputHashes, invariants, limits, limitsMeta
      );
      Path manifestPath = stageDir.resolve("manifest.json");
      Files.writeString(manifestPath, ResearchJson.toPrettyJson(manifest), StandardCharsets.UTF_8);
      ResearchJson.setOwnerOnlyFile(manifestPath);
      String manifestSha = ResearchJson.sha256File(manifestPath);

      Path stagedExport = null;
      if (targetExportPath != null) {
        stagedExport = stageParent.resolve("evaluation.jsonl");
        exportEvaluationRecord(
            stagedExport, fingerprint, inlineMode, work, beforeSide, afterSide,
            diffCounts, probeEval, beforeCoverage, afterCoverage,
            companionPublished ? manifestSha : null,
            companionPublished ? evidenceSha : null,
            summary
        );
        ResearchJson.setOwnerOnlyFile(stagedExport);
      }

      long extraBytes = stagedExport == null ? 0L : Files.size(stagedExport);
      work.checkDiskBudget(extraBytes);
      long peakTempBytes = work.peakTempBytes();
      work.close();

      // This worker only writes to fresh paths in the caller's private staging area.
      // The replay driver publishes the complete run in one rename.
      if (targetExportPath != null && stagedExport != null) {
        Files.createDirectories(targetExportPath.getParent());
        Files.move(stagedExport, targetExportPath);
      }
      if (targetEvidenceDir != null) {
        Files.move(stageDir, targetEvidenceDir);
      }

      long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
      return new Outcome(
          overallStatus, inlineMode, fingerprint, summary,
          targetEvidenceDir != null ? manifest : null,
          targetEvidenceDir, targetExportPath, elapsedMillis, peakTempBytes
      );
    } catch (SQLException e) {
      if (cancellation.isCancelled()) {
        throw new ImpactLimits.CancelledException("Comparison cancelled during SQLite operation", e);
      }
      throw new ImpactLimits.OperationalFailureException("SQLite execution failure: " + e.getMessage(), e);
    } catch (IOException e) {
      throw new ImpactLimits.OperationalFailureException("I/O error during comparison: " + e.getMessage(), e);
    } finally {
      deleteRecursively(stageParent);
    }
  }

  private SideExpansion expandSide(
      String side,
      JsonNode definition,
      Map<String, String> versions,
      ConstraintEvaluator.RootPolicy policy,
      ConstraintEvaluator.@Nullable PinUpgrade upgrade,
      ImpactWorkDatabase work,
      Map<String, VerifiedSnapshot> verifiedPool,
      Map<String, ExpandedWholeRef> expandedWholeBySha,
      ImpactWorkDatabase.@Nullable SharedSourceCache sourceCache
  ) throws SQLException, IOException {
    work.checkSafeguards();

    List<String> warnings = new ArrayList<>();
    List<String> problems = new ArrayList<>();
    List<BoundSource> sources = new ArrayList<>();
    Map<String, VerifiedSnapshot> sideVerified = new LinkedHashMap<>();
    Map<String, SnapshotStore> sideStores = new LinkedHashMap<>();
    boolean unresolved = false;
    ValueConstraints constraints = null;
    long[] totalWitnessCount = new long[]{0L};
    int totalSourceSpecs = 0;

    try {
      if (!(definition instanceof ObjectNode object)) {
        throw new IllegalArgumentException("Constraints must be a JSON object");
      }
      ObjectNode copy = object.deepCopy();
      int nextSourceId = 0;
      for (String kind : KINDS) {
        JsonNode entries = copy.path(kind);
        if (entries.isMissingNode() || entries.isNull()) continue;
        if (!entries.isArray()) throw new IllegalArgumentException(kind + " must be an array");
        for (int i = 0; i < entries.size(); i++) {
          if (!(entries.get(i) instanceof ObjectNode entry)) {
            throw new IllegalArgumentException(kind + "[" + i + "] must be an object");
          }
          String name = requiredText(entry, switch (kind) {
            case "classes" -> "source";
            case "valueSets" -> "vsCollection";
            default -> "acronym";
          });
          name = extractAcronym(name);
          if (name.isBlank()) throw new IllegalArgumentException("Blank acronym");
          String target = kind.equals("ontologies") ? "" : requiredText(entry, "uri");
          JsonNode pin = entry.path("version");
          String declared;
          String binding;
          if (pin.isMissingNode() || pin.isNull()) {
            declared = null;
            binding = "unpinned";
          } else if (pin.isTextual()) {
            declared = pin.textValue();
            binding = declared.isBlank() ? "unpinned" : (declared.equalsIgnoreCase("latest") ? "floating" : "declared");
          } else if (pin.isObject()) {
            for (Iterator<String> f = pin.fieldNames(); f.hasNext(); ) {
              String key = f.next();
              if (!Set.of("id", "effectiveDate", "declaredVersion").contains(key)) {
                throw new IllegalArgumentException("Unknown version field: " + key);
              }
            }
            declared = requiredText(pin, "id");
            binding = declared.equalsIgnoreCase("latest") ? "floating" : "declared";
          } else {
            throw new IllegalArgumentException("Invalid version shape");
          }

          String resolved = declared;
          boolean upgradePin = upgrade != null && name.equals(upgrade.acronym()) && upgrade.baseline().equals(declared);
          if (upgradePin || declared == null || declared.isBlank() || declared.equalsIgnoreCase("latest")) {
            resolved = versions.get(name);
            if (upgradePin) binding = "upgraded_pin";
            if (resolved == null || resolved.isBlank() || resolved.equalsIgnoreCase("latest")) {
              problems.add("No explicit simulation release for " + name);
              resolved = null;
            } else {
              entry.put("version", resolved);
            }
          }

          JsonNode depth = entry.path("maxDepth");
          if (!depth.isMissingNode() && !depth.isNull()
              && (!depth.isIntegralNumber() || !depth.canConvertToInt() || depth.asInt() < 0)) {
            throw new IllegalArgumentException("Invalid maxDepth");
          }
          int maxDepth = kind.equals("valueSets") ? 1 : depth.asInt(0);
          String iri = entry.path("iri").isTextual() ? entry.path("iri").textValue() : null;
          String sourceSystem = entry.path("sourceSystem").isTextual() ? entry.path("sourceSystem").textValue() : null;
          sources.add(new BoundSource(
              nextSourceId++, kind, i, name, declared, binding, resolved, target, maxDepth, iri, sourceSystem
          ));
        }
      }

      constraints = ResearchJson.mapper().treeToValue(copy, ValueConstraints.class);
      if (constraints.getActions() != null) {
        for (Action action : constraints.getActions()) {
          if (action == null || !Set.of("move", "delete").contains(Objects.toString(action.getAction(), ""))
              || action.getTermUri() == null || action.getTermUri().isBlank()
              || action.getSource() == null || action.getSource().isBlank()) {
            throw new IllegalArgumentException("Invalid action");
          }
        }
      }
      if (sources.isEmpty()) {
        problems.add("No supported terminology constraint");
      }

      for (BoundSource source : sources) {
        work.checkSafeguards();
        if (source.resolved() == null) {
          recordSourceSpec(work, side, source, "unresolved", null, null, null);
          continue;
        }
        Optional<CatalogStore.SnapshotInfo> infoOpt = provider.snapshotInfo(source.acronym(), source.resolved());
        if (infoOpt.isEmpty() || !infoOpt.get().versionId().equals(source.resolved())) {
          unresolved = true;
          problems.add("Unknown or non-exact release: " + source.acronym() + "@" + source.resolved());
          recordSourceSpec(work, side, source, "unknown_release", null, null, null);
          continue;
        }
        CatalogStore.SnapshotInfo info = infoOpt.get();
        String system = source.sourceSystem() == null ? "" : source.sourceSystem();
        Optional<CatalogStore.SnapshotIdentity> identity = provider.sourceIdentity(source.acronym(), source.resolved());
        String sourceIri = source.iri();
        if (sourceIri != null
            ? identity.filter(id -> sourceIri.equals(id.iri())).isEmpty()
            : !system.isBlank() && !system.equalsIgnoreCase("bioportal")) {
          unresolved = true;
          problems.add("Unverified source identity: " + source.acronym());
          recordSourceSpec(work, side, source, "unverified_identity", null, null, info.fileHash());
          continue;
        }

        Optional<SnapshotStore> storeOpt = provider.forOntology(source.acronym(), source.resolved());
        if (storeOpt.isEmpty()) {
          unresolved = true;
          problems.add("Unavailable snapshot: " + source.acronym() + "@" + source.resolved());
          recordSourceSpec(work, side, source, "unavailable_snapshot", null, null, info.fileHash());
          continue;
        }
        SnapshotStore store = storeOpt.get();
        String snapKey = source.acronym() + "\0" + source.resolved();
        VerifiedSnapshot verified = verifiedPool.get(snapKey);
        if (verified == null) {
          Path snapPath = Path.of(info.requireFilePath()).toAbsolutePath().normalize();
          if (!Files.isRegularFile(snapPath) || Files.size(snapPath) == 0L) {
            unresolved = true;
            problems.add("Unavailable snapshot: " + source.acronym() + "@" + source.resolved());
            recordSourceSpec(work, side, source, "unavailable_snapshot", null, null, info.fileHash());
            continue;
          }
          String sha = ResearchJson.sha256File(snapPath);
          Optional<CatalogStore.SnapshotProvenance> prov =
              provider.catalog().snapshotProvenance(info.versionId(), info.acronym());
          verified = new VerifiedSnapshot(
              info, snapPath, sha, Files.size(snapPath), identity.orElse(null), prov.orElse(null)
          );
          verifiedPool.put(snapKey, verified);
        }
        sideVerified.put(snapKey, verified);
        sideStores.put(snapKey, store);

        if (source.kind().equals("ontologies")) {
          long concepts = resolveConceptCount(store, verified, sourceCache);
          if (!work.limits().allowLargeOntologies() && concepts > work.limits().maxWholeOntologyConcepts()) {
            unresolved = true;
            problems.add("Unsupported large whole-ontology source: " + source.acronym()
                + " (" + concepts + " concepts exceeds " + work.limits().maxWholeOntologyConcepts() + ")");
            recordSourceSpec(work, side, source, "unsupported_large_ontology", null, verified.sqliteSha256(), info.fileHash());
            continue;
          }
          if (concepts > work.limits().maxMembers() - totalWitnessCount[0]) {
            throw new ExpansionBoundReached(
                "Expansion limit reached: maxMembers (" + work.limits().maxMembers() + ")");
          }
          long count = expandWholeOntology(side, source, verified, concepts, work, totalWitnessCount, expandedWholeBySha);
          recordSourceSpec(work, side, source, "complete", count, verified.sqliteSha256(), info.fileHash());
        } else {
          Optional<SnapshotStore.ConceptMeta> targetMeta = store.conceptMeta(source.target());
          if (targetMeta.isEmpty()) {
            problems.add("Missing target: " + source.target());
            recordSourceSpec(work, side, source, "missing_target", 0L, verified.sqliteSha256(), info.fileHash());
            continue;
          }
          String targetLabel = store.prefLabel(source.target()).orElse(null);
          if (source.kind().equals("classes")) {
            incrementWitnessCount(totalWitnessCount, work);
            long tid = work.internTerm(source.target());
            byte[] hash = work.chainedPathHash(null, source.target());
            work.putWitness(side, source.sourceId(), tid, null, 0, true,
                targetLabel, targetMeta.get().obsolete(), targetMeta.get().replacedBy(), hash);
            recordSourceSpec(work, side, source, "complete", 1L, verified.sqliteSha256(), info.fileHash());
          } else {
            boolean includeRoot = policy == ConstraintEvaluator.RootPolicy.INCLUSIVE && source.kind().equals("branches");
            long count = expandHierarchy(
                side, source, verified, targetLabel, targetMeta.get(), includeRoot,
                work, warnings, totalWitnessCount, sourceCache
            );
            recordSourceSpec(work, side, source, "complete", count, verified.sqliteSha256(), info.fileHash());
          }
        }
      }

      totalSourceSpecs = sources.size();
      ActionApplyResult actionRes = applyActions(
          side, constraints, sources, unresolved, problems, warnings,
          work, verifiedPool, sideVerified, sideStores, totalWitnessCount
      );
      unresolved = actionRes.unresolved();
      totalSourceSpecs = actionRes.totalSourceSpecs();
    } catch (IllegalArgumentException | JsonProcessingException e) {
      problems.add("Malformed or unsupported constraint");
      constraints = null;
    } catch (ExpansionBoundReached e) {
      unresolved = true;
      problems.add(e.getMessage());
      constraints = null;
    }

    work.commitEvidence();
    long activeDistinct = countDistinctActiveMembers(work, side, totalSourceSpecs);
    String status = problems.isEmpty() ? "complete" : (activeDistinct == 0L ? "unavailable" : "partial");

    List<String> allDiagnostics = new ArrayList<>(warnings.size() + problems.size());
    allDiagnostics.addAll(warnings);
    allDiagnostics.addAll(problems);
    recordDiagnostics(work, side, warnings, problems);
    work.commitEvidence();

    return new SideExpansion(
        side, status, unresolved,
        "complete".equals(status) ? activeDistinct : null,
        totalWitnessCount[0],
        totalSourceSpecs,
        List.copyOf(sources), List.copyOf(allDiagnostics), List.copyOf(problems), List.copyOf(warnings),
        constraints, sideVerified, sideStores
    );
  }

  private static long resolveConceptCount(
      SnapshotStore store,
      VerifiedSnapshot verified,
      ImpactWorkDatabase.@Nullable SharedSourceCache sourceCache
  ) throws SQLException {
    if (sourceCache != null) {
      Long cached = sourceCache.lookupConceptCount(verified.sqliteSha256());
      if (cached != null) return cached;
      long count = store.conceptCount();
      sourceCache.recordConceptCount(verified.sqliteSha256(), count);
      return count;
    }
    return store.conceptCount();
  }

  /**
   * Set-based, paged binary-IRI expansion for whole-ontology sources.
   * Avoids per-concept JVM objects, point lookups, and duplicate copies into the shared source cache.
   */
  private static long expandWholeOntology(
      String side,
      BoundSource source,
      VerifiedSnapshot verified,
      long expectedConcepts,
      ImpactWorkDatabase work,
      long[] totalWitnessCount,
      Map<String, ExpandedWholeRef> expandedWholeBySha
  ) throws SQLException {
    if (expectedConcepts == 0L) {
      return 0L;
    }
    int pageSize = work.limits().wholeOntologyPageSize();
    long maxMembers = work.limits().maxMembers();
    ExpandedWholeRef prior = expandedWholeBySha.get(verified.sqliteSha256());
    if (prior != null) {
      long copied = copyExpandedWholeWitnesses(
          prior.side(), prior.sourceId(), side, source.sourceId(), pageSize, maxMembers, work, totalWitnessCount
      );
      if (copied != expectedConcepts) {
        throw new ImpactLimits.OperationalFailureException(
            "Whole-ontology witness copy mismatch for " + source.acronym() + ": expected "
                + expectedConcepts + " got " + copied);
      }
      return copied;
    }

    Connection ev = work.evidenceConn();
    work.attachReadOnlySnapshotToEvidence(verified.filePath());
    long count = 0L;
    String cursor = null;
    try (PreparedStatement firstBound = ev.prepareStatement(
            "SELECT MAX(iri), COUNT(*) FROM (SELECT iri FROM snap.concept ORDER BY iri COLLATE BINARY ASC LIMIT ?)");
         PreparedStatement nextBound = ev.prepareStatement(
            "SELECT MAX(iri), COUNT(*) FROM (SELECT iri FROM snap.concept WHERE iri > ? ORDER BY iri COLLATE BINARY ASC LIMIT ?)");
         PreparedStatement firstTerms = ev.prepareStatement(
            "INSERT OR IGNORE INTO term_dict(iri) "
                + "SELECT iri FROM snap.concept WHERE iri <= ? ORDER BY iri COLLATE BINARY ASC");
         PreparedStatement nextTerms = ev.prepareStatement(
            "INSERT OR IGNORE INTO term_dict(iri) "
                + "SELECT iri FROM snap.concept WHERE iri > ? AND iri <= ? ORDER BY iri COLLATE BINARY ASC");
         PreparedStatement firstWitness = ev.prepareStatement(
            "INSERT OR REPLACE INTO witness("
                + "side, source_id, tid, parent_tid, depth, included, masked_by_delete, "
                + "pref_label, obsolete, replaced_by, path_hash) "
                + "SELECT ?, ?, t.tid, NULL, 0, 1, 0, c.pref_label, c.obsolete, c.replaced_by, X'' "
                + "FROM snap.concept c JOIN term_dict t ON t.iri = c.iri WHERE c.iri <= ?");
         PreparedStatement nextWitness = ev.prepareStatement(
            "INSERT OR REPLACE INTO witness("
                + "side, source_id, tid, parent_tid, depth, included, masked_by_delete, "
                + "pref_label, obsolete, replaced_by, path_hash) "
                + "SELECT ?, ?, t.tid, NULL, 0, 1, 0, c.pref_label, c.obsolete, c.replaced_by, X'' "
                + "FROM snap.concept c JOIN term_dict t ON t.iri = c.iri WHERE c.iri > ? AND c.iri <= ?")) {
      while (true) {
        work.checkSafeguards();
        String hiIri;
        long chunkRows;
        PreparedStatement boundPs = cursor == null ? firstBound : nextBound;
        if (cursor == null) {
          boundPs.setInt(1, pageSize);
        } else {
          boundPs.setString(1, cursor);
          boundPs.setInt(2, pageSize);
        }
        work.cancellation().registerStatement(boundPs);
        try (ResultSet rs = boundPs.executeQuery()) {
          if (!rs.next()) break;
          hiIri = rs.getString(1);
          chunkRows = rs.getLong(2);
        } finally {
          work.cancellation().clearStatement(boundPs);
        }
        if (chunkRows == 0L || hiIri == null) break;
        if (chunkRows > maxMembers - totalWitnessCount[0]) {
          throw new ExpansionBoundReached(
              "Expansion limit reached: maxMembers (" + maxMembers + ")");
        }

        PreparedStatement termsPs = cursor == null ? firstTerms : nextTerms;
        if (cursor == null) {
          termsPs.setString(1, hiIri);
        } else {
          termsPs.setString(1, cursor);
          termsPs.setString(2, hiIri);
        }
        work.cancellation().registerStatement(termsPs);
        try {
          termsPs.executeUpdate();
        } finally {
          work.cancellation().clearStatement(termsPs);
        }

        PreparedStatement witnessPs = cursor == null ? firstWitness : nextWitness;
        witnessPs.setString(1, side);
        witnessPs.setInt(2, source.sourceId());
        if (cursor == null) {
          witnessPs.setString(3, hiIri);
        } else {
          witnessPs.setString(3, cursor);
          witnessPs.setString(4, hiIri);
        }
        work.cancellation().registerStatement(witnessPs);
        int inserted;
        try {
          inserted = witnessPs.executeUpdate();
        } finally {
          work.cancellation().clearStatement(witnessPs);
        }
        if (inserted != chunkRows) {
          throw new ImpactLimits.OperationalFailureException(
              "Whole-ontology page mismatch for " + source.acronym() + ": expected " + chunkRows + " got " + inserted);
        }
        totalWitnessCount[0] += inserted;
        count += inserted;
        work.commitEvidence();
        work.checkDiskBudget();
        cursor = hiIri;
        if (chunkRows < pageSize) break;
      }
    } finally {
      work.detachEvidenceSnapshot();
    }
    if (count != expectedConcepts) {
      throw new ImpactLimits.OperationalFailureException(
          "Snapshot concept count changed during expansion for " + source.acronym()
              + ": expected " + expectedConcepts + " got " + count);
    }
    expandedWholeBySha.put(verified.sqliteSha256(), new ExpandedWholeRef(side, source.sourceId()));
    return count;
  }

  private static long copyExpandedWholeWitnesses(
      String srcSide,
      int srcSourceId,
      String dstSide,
      int dstSourceId,
      int pageSize,
      long maxMembers,
      ImpactWorkDatabase work,
      long[] totalWitnessCount
  ) throws SQLException {
    Connection ev = work.evidenceConn();
    long copied = 0L;
    long cursorTid = -1L;
    try (PreparedStatement boundPs = ev.prepareStatement(
            "SELECT MAX(tid), COUNT(*) FROM ("
                + "SELECT tid FROM witness WHERE side = ? AND source_id = ? AND tid > ? ORDER BY tid ASC LIMIT ?)");
         PreparedStatement copyPs = ev.prepareStatement(
            "INSERT OR REPLACE INTO witness("
                + "side, source_id, tid, parent_tid, depth, included, masked_by_delete, "
                + "pref_label, obsolete, replaced_by, path_hash) "
                + "SELECT ?, ?, tid, NULL, 0, 1, 0, pref_label, obsolete, replaced_by, path_hash "
                + "FROM witness WHERE side = ? AND source_id = ? AND tid > ? AND tid <= ?")) {
      while (true) {
        work.checkSafeguards();
        boundPs.setString(1, srcSide);
        boundPs.setInt(2, srcSourceId);
        boundPs.setLong(3, cursorTid);
        boundPs.setInt(4, pageSize);
        long hiTid;
        long chunkRows;
        work.cancellation().registerStatement(boundPs);
        try (ResultSet rs = boundPs.executeQuery()) {
          if (!rs.next()) break;
          hiTid = rs.getLong(1);
          chunkRows = rs.getLong(2);
        } finally {
          work.cancellation().clearStatement(boundPs);
        }
        if (chunkRows == 0L) break;
        if (chunkRows > maxMembers - totalWitnessCount[0]) {
          throw new ExpansionBoundReached(
              "Expansion limit reached: maxMembers (" + maxMembers + ")");
        }

        copyPs.setString(1, dstSide);
        copyPs.setInt(2, dstSourceId);
        copyPs.setString(3, srcSide);
        copyPs.setInt(4, srcSourceId);
        copyPs.setLong(5, cursorTid);
        copyPs.setLong(6, hiTid);
        work.cancellation().registerStatement(copyPs);
        int inserted;
        try {
          inserted = copyPs.executeUpdate();
        } finally {
          work.cancellation().clearStatement(copyPs);
        }
        totalWitnessCount[0] += inserted;
        copied += inserted;
        work.commitEvidence();
        work.checkDiskBudget();
        cursorTid = hiTid;
        if (chunkRows < pageSize) break;
      }
    }
    return copied;
  }

  private static long expandHierarchy(
      String side,
      BoundSource source,
      VerifiedSnapshot verified,
      @Nullable String rootLabel,
      SnapshotStore.ConceptMeta rootMeta,
      boolean includeRoot,
      ImpactWorkDatabase work,
      List<String> warnings,
      long[] totalWitnessCount,
      ImpactWorkDatabase.@Nullable SharedSourceCache sourceCache
  ) throws SQLException {
    long rootTid = work.internTerm(source.target());
    recordSourceRoot(work, side, source.sourceId(), rootTid, source.kind(), !includeRoot);

    String cacheKey = sourceCache == null ? null : ResearchJson.sha256Hex(
        verified.sqliteSha256() + "\0" + source.kind() + "\0" + source.target()
            + "\0" + source.maxDepth() + "\0" + (includeRoot ? "1" : "0")
            + "\0" + work.limits().maxPathDepth()
    );
    if (sourceCache != null && cacheKey != null) {
      Long replayed = sourceCache.tryReplay(cacheKey, work, side, source.sourceId(), warnings, totalWitnessCount);
      if (replayed != null) {
        work.commitEvidence();
        return replayed;
      }
    }

    List<String> localCycleWarnings = new ArrayList<>();
    long sourceMembers = 0L;
    byte[] rootHash = work.chainedPathHash(null, source.target());
    if (includeRoot) {
      incrementWitnessCount(totalWitnessCount, work);
      sourceMembers++;
    }
    work.putWitness(side, source.sourceId(), rootTid, null, 0, includeRoot,
        rootLabel, rootMeta.obsolete(), rootMeta.replacedBy(), rootHash);

    work.attachReadOnlySnapshot(verified.filePath());
    try {
      long rootConceptId = lookupSnapConceptId(work.scratchConn(), source.target());
      if (source.maxDepth() == 1) {
        sourceMembers += expandDirectChildrenStreaming(
            side, source, rootConceptId, rootTid, rootHash, work, warnings, localCycleWarnings, totalWitnessCount
        );
      } else {
        sourceMembers += expandMultiDepthBfs(
            side, source, rootConceptId, rootTid, rootHash, work, warnings, localCycleWarnings, totalWitnessCount
        );
      }
    } finally {
      work.detachSnapshot();
    }

    work.commitEvidence();
    if (sourceCache != null && cacheKey != null) {
      sourceCache.recordFromWork(cacheKey, work, side, source.sourceId(), localCycleWarnings);
    }
    return sourceMembers;
  }

  private static long lookupSnapConceptId(Connection sc, String iri) throws SQLException {
    try (PreparedStatement ps = sc.prepareStatement("SELECT id FROM snap.concept WHERE iri = ?")) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) throw new SQLException("Target concept vanished from snapshot: " + iri);
        return rs.getLong(1);
      }
    }
  }

  private static long expandDirectChildrenStreaming(
      String side,
      BoundSource source,
      long rootCid,
      long rootTid,
      byte[] rootHash,
      ImpactWorkDatabase work,
      List<String> warnings,
      List<String> localCycleWarnings,
      long[] totalWitnessCount
  ) throws SQLException {
    String sql = "SELECT c.id, c.iri, c.pref_label, c.obsolete, c.replaced_by "
        + "FROM snap.edge e "
        + "JOIN snap.concept c ON c.id = e.child_id "
        + "WHERE e.parent_id = ? AND " + ResearchJson.directEdgePredicate("snap.", "e")
        + " ORDER BY c.iri ASC";

    long added = 0L;
    long seenRows = 0L;
    try (PreparedStatement ps = work.scratchConn().prepareStatement(sql)) {
      ps.setLong(1, rootCid);
      work.cancellation().registerStatement(ps);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if ((seenRows++ & 511L) == 0L) work.checkSafeguards();
          long childCid = rs.getLong(1);
          String childIri = rs.getString(2);
          if (childCid == rootCid) {
            String msg = "Cycle: " + source.target() + " -> " + childIri;
            if (localCycleWarnings.size() < work.limits().maxCycleWarnings()) localCycleWarnings.add(msg);
            if (warnings.size() < work.limits().maxCycleWarnings()) warnings.add(msg);
            continue;
          }
          if (1 > work.limits().maxPathDepth()) {
            throw new ExpansionBoundReached("Traversal depth limit reached: maxPathDepth (" + work.limits().maxPathDepth() + ")");
          }
          incrementWitnessCount(totalWitnessCount, work);
          long childTid = work.internTerm(childIri);
          byte[] childHash = work.chainedPathHash(rootHash, childIri);
          work.putWitness(side, source.sourceId(), childTid, rootTid, 1, true,
              rs.getString(3), rs.getInt(4) != 0, rs.getString(5), childHash);
          added++;
        }
      } finally {
        work.cancellation().clearStatement(ps);
      }
    }
    return added;
  }

  private static long expandMultiDepthBfs(
      String side,
      BoundSource source,
      long rootCid,
      long rootTid,
      byte[] rootHash,
      ImpactWorkDatabase work,
      List<String> warnings,
      List<String> localCycleWarnings,
      long[] totalWitnessCount
  ) throws SQLException {
    Connection sc = work.scratchConn();
    work.resetBfsTables();

    try (PreparedStatement insSeen = sc.prepareStatement(
            "INSERT INTO bfs_seen(concept_id, tid, parent_cid, depth, discover_seq, path_hash) VALUES (?, ?, ?, ?, ?, ?)");
         PreparedStatement checkSeen = sc.prepareStatement("SELECT 1 FROM bfs_seen WHERE concept_id = ?");
         PreparedStatement parentLookup = sc.prepareStatement("SELECT parent_cid FROM bfs_seen WHERE concept_id = ?");
         PreparedStatement closureCheck = sc.prepareStatement(
             "SELECT 1 FROM snap.closure WHERE ancestor_id = ? AND descendant_id = ? LIMIT 1")) {

      insSeen.setLong(1, rootCid);
      insSeen.setLong(2, rootTid);
      insSeen.setNull(3, java.sql.Types.BIGINT);
      insSeen.setInt(4, 0);
      insSeen.setLong(5, 0L);
      insSeen.setBytes(6, rootHash);
      insSeen.executeUpdate();

      try (PreparedStatement seedF = sc.prepareStatement(
          "INSERT INTO bfs_f0(discover_seq, concept_id, tid, path_hash) VALUES (0, ?, ?, ?)")) {
        seedF.setLong(1, rootCid);
        seedF.setLong(2, rootTid);
        seedF.setBytes(3, rootHash);
        seedF.executeUpdate();
      }
      sc.commit();

      long nextSeq = 1L;
      long added = 0L;
      boolean useF0 = true;
      final int parentChunkSize = 512;
      final int maxDepth = source.maxDepth();
      final int maxAllowedDepth = work.limits().maxPathDepth();

      for (int depth = 0; ; depth++) {
        work.checkSafeguards();
        if (maxDepth > 0 && depth >= maxDepth) break;

        String curTable = useF0 ? "bfs_f0" : "bfs_f1";
        String nextTable = useF0 ? "bfs_f1" : "bfs_f0";
        boolean needNextFrontier = (maxDepth == 0) || (depth + 1 < maxDepth);

        long lastSeq = -1L;
        boolean anyFrontierRows = false;
        boolean anyChildrenAtNextDepth = false;

        try (PreparedStatement insNext = sc.prepareStatement(
                "INSERT INTO " + nextTable + "(discover_seq, concept_id, tid, path_hash) VALUES (?, ?, ?, ?)");
             PreparedStatement chunkBounds = sc.prepareStatement(
                 "SELECT MIN(discover_seq), MAX(discover_seq) FROM ("
                     + "SELECT discover_seq FROM " + curTable + " WHERE discover_seq > ? ORDER BY discover_seq LIMIT ?)");
             PreparedStatement expandChunk = sc.prepareStatement(
                 "SELECT f.concept_id, f.tid, f.path_hash, c.id, c.iri, c.pref_label, c.obsolete, c.replaced_by "
                     + "FROM " + curTable + " f "
                     + "JOIN snap.edge e ON e.parent_id = f.concept_id "
                     + "JOIN snap.concept c ON c.id = e.child_id "
                     + "WHERE f.discover_seq BETWEEN ? AND ? "
                     + "AND " + ResearchJson.directEdgePredicate("snap.", "e")
                     + " ORDER BY f.discover_seq ASC, c.iri ASC")) {

          while (true) {
            work.checkSafeguards();
            chunkBounds.setLong(1, lastSeq);
            chunkBounds.setInt(2, parentChunkSize);
            long minSeq;
            long maxSeq;
            try (ResultSet brs = chunkBounds.executeQuery()) {
              if (!brs.next() || brs.getObject(1) == null) break;
              minSeq = brs.getLong(1);
              maxSeq = brs.getLong(2);
            }
            anyFrontierRows = true;
            lastSeq = maxSeq;

            expandChunk.setLong(1, minSeq);
            expandChunk.setLong(2, maxSeq);
            work.cancellation().registerStatement(expandChunk);
            long rowTick = 0L;
            try (ResultSet rs = expandChunk.executeQuery()) {
              while (rs.next()) {
                if ((rowTick++ & 511L) == 0L) work.checkSafeguards();
                long parentCid = rs.getLong(1);
                long parentTid = rs.getLong(2);
                byte[] parentHash = rs.getBytes(3);
                long childCid = rs.getLong(4);
                String childIri = rs.getString(5);

                checkSeen.setLong(1, childCid);
                boolean alreadySeen;
                try (ResultSet srs = checkSeen.executeQuery()) {
                  alreadySeen = srs.next();
                }

                if (alreadySeen) {
                  if (warnings.size() < work.limits().maxCycleWarnings()
                      || localCycleWarnings.size() < work.limits().maxCycleWarnings()) {
                    boolean isCycle = (childCid == parentCid)
                        || isOnAncestorPath(parentLookup, parentCid, childCid, maxAllowedDepth + 16)
                        || closureHas(closureCheck, childCid, parentCid);
                    if (isCycle) {
                      String parentIri = work.lookupTermIri(parentTid);
                      String msg = "Cycle: " + parentIri + " -> " + childIri;
                      if (localCycleWarnings.size() < work.limits().maxCycleWarnings()) localCycleWarnings.add(msg);
                      if (warnings.size() < work.limits().maxCycleWarnings()) warnings.add(msg);
                    }
                  }
                  continue;
                }

                if (depth + 1 > maxAllowedDepth) {
                  throw new ExpansionBoundReached(
                      "Traversal depth limit reached: maxPathDepth (" + maxAllowedDepth + ")");
                }

                incrementWitnessCount(totalWitnessCount, work);
                long childTid = work.internTerm(childIri);
                byte[] childHash = work.chainedPathHash(parentHash, childIri);
                long seq = nextSeq++;

                insSeen.setLong(1, childCid);
                insSeen.setLong(2, childTid);
                insSeen.setLong(3, parentCid);
                insSeen.setInt(4, depth + 1);
                insSeen.setLong(5, seq);
                insSeen.setBytes(6, childHash);
                insSeen.executeUpdate();

                if (needNextFrontier) {
                  insNext.setLong(1, seq);
                  insNext.setLong(2, childCid);
                  insNext.setLong(3, childTid);
                  insNext.setBytes(4, childHash);
                  insNext.executeUpdate();
                  anyChildrenAtNextDepth = true;
                }

                work.putWitness(side, source.sourceId(), childTid, parentTid, depth + 1, true,
                    rs.getString(6), rs.getInt(7) != 0, rs.getString(8), childHash);
                added++;
              }
            } finally {
              work.cancellation().clearStatement(expandChunk);
            }
            sc.commit();
            work.checkDiskBudget();
          }
        }

        try (Statement st = sc.createStatement()) {
          st.executeUpdate("DELETE FROM " + curTable);
        }
        sc.commit();

        if (!anyFrontierRows || !anyChildrenAtNextDepth) break;
        useF0 = !useF0;
      }
      return added;
    }
  }

  private ActionApplyResult applyActions(
      String side,
      ValueConstraints constraints,
      List<BoundSource> sources,
      boolean unresolved,
      List<String> problems,
      List<String> warnings,
      ImpactWorkDatabase work,
      Map<String, VerifiedSnapshot> verifiedPool,
      Map<String, VerifiedSnapshot> sideVerified,
      Map<String, SnapshotStore> sideStores,
      long[] totalWitnessCount
  ) throws SQLException, IOException {
    if (constraints.getActions() == null || constraints.getActions().isEmpty()) {
      return new ActionApplyResult(unresolved, sources.size());
    }

    record ActionRecord(String effectiveAction, int actionIndex, String acronym, boolean movedAbsent) {}
    Map<String, ActionRecord> effectiveActions = new LinkedHashMap<>();
    int nextSourceId = sources.size();
    List<Action> actions = constraints.getActions();

    for (int idx = 0; idx < actions.size(); idx++) {
      work.checkSafeguards();
      Action action = actions.get(idx);
      String iri = Objects.requireNonNull(action.getTermUri());
      String acronym = extractAcronym(Objects.requireNonNull(action.getSource()));
      if ("delete".equals(action.getAction())) {
        effectiveActions.putIfAbsent(iri, new ActionRecord("delete", idx, acronym, false));
        continue;
      }
      ActionRecord prev = effectiveActions.put(iri, new ActionRecord("move", idx, acronym, false));
      if (prev != null && "move".equals(prev.effectiveAction())) continue;
      if (hasActiveWitnessByPk(work, side, iri, nextSourceId)) continue;

      List<@Nullable String> releases = sources.stream()
          .filter(s -> s.acronym().equals(acronym))
          .map(BoundSource::resolved)
          .distinct()
          .toList();
      if (releases.size() != 1 || releases.get(0) == null || unresolved) {
        unresolved = true;
        problems.add("Ambiguous or missing move source: " + acronym);
        continue;
      }

      String resolved = releases.get(0);
      String snapKey = acronym + "\0" + resolved;
      SnapshotStore store = sideStores.get(snapKey);
      VerifiedSnapshot verified = sideVerified.get(snapKey);
      if (store == null) {
        Optional<SnapshotStore> opt = provider.forOntology(acronym, resolved);
        Optional<CatalogStore.SnapshotInfo> infoOpt = provider.snapshotInfo(acronym, resolved);
        if (opt.isPresent() && infoOpt.isPresent()) {
          store = opt.get();
          verified = verifiedPool.get(snapKey);
          if (verified == null) {
            Path p = Path.of(infoOpt.get().requireFilePath()).toAbsolutePath().normalize();
            verified = new VerifiedSnapshot(
                infoOpt.get(), p, ResearchJson.sha256File(p), Files.size(p),
                provider.sourceIdentity(acronym, resolved).orElse(null),
                provider.catalog().snapshotProvenance(infoOpt.get().versionId(), acronym).orElse(null)
            );
            verifiedPool.put(snapKey, verified);
          }
          sideStores.put(snapKey, store);
          sideVerified.put(snapKey, verified);
        }
      }

      Optional<SnapshotStore.ConceptMeta> movedMeta = store == null ? Optional.empty() : store.conceptMeta(iri);
      if (store != null && movedMeta.isPresent()) {
        int moveSourceId = nextSourceId++;
        BoundSource moveSource = new BoundSource(
            moveSourceId, "move", idx, acronym, null, "inherited", resolved, iri, 0, null, null
        );
        recordSourceSpec(work, side, moveSource, "complete", 1L,
            verified != null ? verified.sqliteSha256() : null,
            verified != null ? verified.info().fileHash() : null);
        incrementWitnessCount(totalWitnessCount, work);
        long tid = work.internTerm(iri);
        byte[] hash = work.chainedPathHash(null, iri);
        work.putWitness(side, moveSourceId, tid, null, 0, true,
            store.prefLabel(iri).orElse(null), movedMeta.get().obsolete(), movedMeta.get().replacedBy(), hash);
      } else {
        warnings.add("Moved identifier absent: " + iri);
        effectiveActions.put(iri, new ActionRecord("move", idx, acronym, true));
      }
    }

    work.commitEvidence();

    try (PreparedStatement maskStmt = work.evidenceConn().prepareStatement(
            "UPDATE witness SET masked_by_delete = 1 WHERE side = ? AND source_id = ? AND tid = ? AND included = 1");
         PreparedStatement insEffect = work.evidenceConn().prepareStatement(
             "INSERT OR REPLACE INTO action_effect("
                 + "side, tid, effective_action, action_index, source_acronym, masked_witness_count, moved_absent) "
                 + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
      for (Map.Entry<String, ActionRecord> e : effectiveActions.entrySet()) {
        long tid = work.internTerm(e.getKey());
        ActionRecord rec = e.getValue();
        int masked = 0;
        if ("delete".equals(rec.effectiveAction())) {
          for (int srcId = 0; srcId < nextSourceId; srcId++) {
            maskStmt.setString(1, side);
            maskStmt.setInt(2, srcId);
            maskStmt.setLong(3, tid);
            masked += maskStmt.executeUpdate();
          }
        }
        insEffect.setString(1, side);
        insEffect.setLong(2, tid);
        insEffect.setString(3, rec.effectiveAction());
        insEffect.setInt(4, rec.actionIndex());
        insEffect.setString(5, rec.acronym());
        insEffect.setInt(6, masked);
        insEffect.setInt(7, rec.movedAbsent() ? 1 : 0);
        insEffect.executeUpdate();
      }
    }
    work.commitEvidence();
    return new ActionApplyResult(unresolved, nextSourceId);
  }

  private static DiffCounts computeAndWriteDiff(
      ImpactWorkDatabase work,
      SideExpansion beforeSide,
      SideExpansion afterSide,
      Path addedJsonlPath,
      Path removedJsonlPath,
      ImpactWorkDatabase.@Nullable SharedSourceCache sourceCache
  ) throws SQLException, IOException {
    work.createDiffIndexes();

    long added = 0L, removed = 0L, shared = 0L;
    long labelsChanged = 0L, pathsChanged = 0L, metadataChanged = 0L, sharedAltSource = 0L;
    long[] boundaryStats = new long[6];

    long maxTid = queryLong(work.evidenceConn(), "SELECT COALESCE(MAX(tid), 0) FROM term_dict");
    if (maxTid > 0L) {
      shared += populateUnchangedSharedDiffs(work, beforeSide, afterSide, maxTid, sourceCache);
    }

    Set<String> afterWholeSnapKeys = completeWholeSnapshotKeys(afterSide);
    Set<String> beforeWholeSnapKeys = completeWholeSnapshotKeys(beforeSide);

    List<PendingBoundaryItem> removedBatch = new ArrayList<>(400);
    List<PendingBoundaryItem> addedBatch = new ArrayList<>(400);

    String streamSql = """
        SELECT t.tid, t.iri, w.side, w.source_id, s.kind, s.ordinal, s.acronym, s.target,
               w.depth, w.pref_label, w.obsolete, w.replaced_by, w.path_hash
        FROM term_dict t
        CROSS JOIN witness w INDEXED BY idx_witness_tid_side
          ON w.tid = t.tid AND w.included = 1 AND w.masked_by_delete = 0
        CROSS JOIN source_spec s ON s.side = w.side AND s.source_id = w.source_id
        WHERE NOT EXISTS (SELECT 1 FROM member_diff md WHERE md.tid = t.tid)
        ORDER BY t.iri COLLATE BINARY ASC
        """;

    try (BufferedWriter addedWriter = Files.newBufferedWriter(addedJsonlPath, StandardCharsets.UTF_8);
         BufferedWriter removedWriter = Files.newBufferedWriter(removedJsonlPath, StandardCharsets.UTF_8);
         PreparedStatement insDiff = work.evidenceConn().prepareStatement(
             "INSERT OR REPLACE INTO member_diff("
                 + "tid, membership, cause, label_changed, path_changed, metadata_changed, retained_alt_source, "
                 + "before_label, after_label, before_obsolete, after_obsolete, before_replaced_by, after_replaced_by, "
                 + "opposite_presence_json, route_detail_json) "
                 + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
         PreparedStatement insCat = work.evidenceConn().prepareStatement(
             "INSERT OR IGNORE INTO diff_category(category, iri, tid) VALUES (?, ?, ?)");
         PreparedStatement checkDeleteAction = work.evidenceConn().prepareStatement(
             "SELECT 1 FROM action_effect WHERE side = ? AND tid = ? AND effective_action = 'delete' LIMIT 1");
         PreparedStatement streamPs = work.evidenceConn().prepareStatement(streamSql)) {

      work.cancellation().registerStatement(streamPs);
      long processedTerms = 0L;
      long currentTid = -1L;
      String currentIri = null;
      List<WitnessRow> beforeRows = new ArrayList<>(4);
      List<WitnessRow> afterRows = new ArrayList<>(4);

      try (ResultSet rs = streamPs.executeQuery()) {
        while (rs.next()) {
          long tid = rs.getLong(1);
          String iri = rs.getString(2);
          if (currentIri != null && tid != currentTid) {
            beforeRows.sort(Comparator.comparingInt(WitnessRow::sourceId));
            afterRows.sort(Comparator.comparingInt(WitnessRow::sourceId));
            long[] d = processTermGroup(
                currentTid, currentIri, beforeRows, afterRows,
                addedWriter, removedWriter, insDiff, insCat, removedBatch, addedBatch
            );
            added += d[0]; removed += d[1]; shared += d[2];
            labelsChanged += d[3]; pathsChanged += d[4]; metadataChanged += d[5]; sharedAltSource += d[6];
            beforeRows.clear();
            afterRows.clear();

            if (removedBatch.size() >= 400) {
              flushBoundaryBatch(
                  removedBatch, "after", afterSide.openStores(), afterSide.verifiedSnapshots(),
                  afterWholeSnapKeys, checkDeleteAction, insDiff, boundaryStats, work
              );
            }
            if (addedBatch.size() >= 400) {
              flushBoundaryBatch(
                  addedBatch, "before", beforeSide.openStores(), beforeSide.verifiedSnapshots(),
                  beforeWholeSnapKeys, checkDeleteAction, insDiff, boundaryStats, work
              );
            }
            if ((++processedTerms & 2047L) == 0L) {
              work.commitEvidence();
              work.checkDiskBudget();
            }
          }
          currentTid = tid;
          currentIri = iri;
          WitnessRow row = new WitnessRow(
              rs.getString(3), rs.getInt(4), rs.getString(5), rs.getInt(6), rs.getString(7),
              rs.getString(8), rs.getInt(9), rs.getString(10), rs.getInt(11) != 0,
              rs.getString(12), rs.getBytes(13)
          );
          if ("before".equals(row.side())) beforeRows.add(row);
          else afterRows.add(row);
        }
      } finally {
        work.cancellation().clearStatement(streamPs);
      }

      if (currentTid != -1L && currentIri != null) {
        beforeRows.sort(Comparator.comparingInt(WitnessRow::sourceId));
        afterRows.sort(Comparator.comparingInt(WitnessRow::sourceId));
        long[] d = processTermGroup(
            currentTid, currentIri, beforeRows, afterRows,
            addedWriter, removedWriter, insDiff, insCat, removedBatch, addedBatch
        );
        added += d[0]; removed += d[1]; shared += d[2];
        labelsChanged += d[3]; pathsChanged += d[4]; metadataChanged += d[5]; sharedAltSource += d[6];
      }

      if (!removedBatch.isEmpty()) {
        flushBoundaryBatch(
            removedBatch, "after", afterSide.openStores(), afterSide.verifiedSnapshots(),
            afterWholeSnapKeys, checkDeleteAction, insDiff, boundaryStats, work
        );
      }
      if (!addedBatch.isEmpty()) {
        flushBoundaryBatch(
            addedBatch, "before", beforeSide.openStores(), beforeSide.verifiedSnapshots(),
            beforeWholeSnapKeys, checkDeleteAction, insDiff, boundaryStats, work
        );
      }
      addedWriter.flush();
      removedWriter.flush();
    }

    work.commitEvidence();
    ResearchJson.setOwnerOnlyFile(addedJsonlPath);
    ResearchJson.setOwnerOnlyFile(removedJsonlPath);

    long beforeCount = removed + shared;
    long afterCount = added + shared;
    if (beforeSide.distinctMemberCount() != null && beforeSide.distinctMemberCount() != beforeCount) {
      throw new ImpactLimits.OperationalFailureException(
          "Count invariant violation on before side: expected " + beforeSide.distinctMemberCount() + " got " + beforeCount);
    }
    if (afterSide.distinctMemberCount() != null && afterSide.distinctMemberCount() != afterCount) {
      throw new ImpactLimits.OperationalFailureException(
          "Count invariant violation on after side: expected " + afterSide.distinctMemberCount() + " got " + afterCount);
    }

    return new DiffCounts(
        beforeCount, afterCount, added, removed, shared,
        labelsChanged, pathsChanged, metadataChanged,
        boundaryStats[0], boundaryStats[1], boundaryStats[2],
        boundaryStats[3], boundaryStats[4], boundaryStats[5],
        sharedAltSource
    );
  }

  /**
   * Set-based SQLite fast path that inserts unchanged shared members directly into {@code member_diff}
   * without instantiating per-concept JVM objects. Uses cached immutable whole-ontology pair deltas
   * across fields when available, falling back to a chunked set-based witness comparison otherwise.
   */
  private static long populateUnchangedSharedDiffs(
      ImpactWorkDatabase work,
      SideExpansion beforeSide,
      SideExpansion afterSide,
      long maxTid,
      ImpactWorkDatabase.@Nullable SharedSourceCache sourceCache
  ) throws SQLException {
    int declaredSourceCount = beforeSide.sources().size();
    boolean hasWholeOntology = false;
    boolean allPairsCached = sourceCache != null && declaredSourceCount == afterSide.sources().size();
    Set<String> changingPairKeys = new LinkedHashSet<>();

    if (declaredSourceCount == afterSide.sources().size()) {
      for (int i = 0; i < declaredSourceCount; i++) {
        BoundSource bs = beforeSide.sources().get(i);
        BoundSource as = afterSide.sources().get(i);
        if ("ontologies".equals(bs.kind()) && "ontologies".equals(as.kind())) {
          hasWholeOntology = true;
          if (allPairsCached && sourceCache != null && bs.resolved() != null && as.resolved() != null) {
            VerifiedSnapshot bv = beforeSide.verifiedSnapshots().get(bs.acronym() + "\0" + bs.resolved());
            VerifiedSnapshot av = afterSide.verifiedSnapshots().get(as.acronym() + "\0" + as.resolved());
            if (bv == null || av == null) {
              allPairsCached = false;
            } else if (!bv.sqliteSha256().equals(av.sqliteSha256())) {
              boolean ok = sourceCache.ensureWholePairDelta(
                  bv.sqliteSha256(), bv.filePath(), av.sqliteSha256(), av.filePath(), work);
              if (ok) {
                changingPairKeys.add(
                    ImpactWorkDatabase.SharedSourceCache.wholePairKey(bv.sqliteSha256(), av.sqliteSha256()));
              } else {
                allPairsCached = false;
              }
            }
          }
        }
      }
    } else {
      allPairsCached = false;
    }

    Connection ev = work.evidenceConn();
    int chunkSize = work.limits().wholeOntologyPageSize();
    long unchangedShared = 0L;

    if (hasWholeOntology && allPairsCached && sourceCache != null) {
      try (Statement st = ev.createStatement()) {
        st.executeUpdate("DROP TABLE IF EXISTS temp.temp_changed_tid");
        st.executeUpdate("CREATE TEMP TABLE temp_changed_tid (tid INTEGER PRIMARY KEY)");
      }
      try {
        for (String pairKey : changingPairKeys) {
          sourceCache.populateChangedTidsForPair(pairKey, work);
        }
        try (Statement st = ev.createStatement()) {
          work.cancellation().registerStatement(st);
          try {
            st.executeUpdate("""
                INSERT OR IGNORE INTO temp_changed_tid(tid)
                SELECT DISTINCT w.tid
                FROM witness w
                JOIN source_spec s ON s.side = w.side AND s.source_id = w.source_id
                WHERE s.kind <> 'ontologies'
                """);
            st.executeUpdate("INSERT OR IGNORE INTO temp_changed_tid(tid) SELECT DISTINCT tid FROM action_effect");
          } finally {
            work.cancellation().clearStatement(st);
          }
        }

        String fastSql = """
            WITH first_b AS (
              SELECT b.tid, MIN(b.source_id) AS min_src
              FROM witness b INDEXED BY idx_witness_tid_side
              WHERE b.tid > ? AND b.tid <= ?
                AND b.side = 'before' AND b.included = 1 AND b.masked_by_delete = 0
                AND NOT EXISTS (SELECT 1 FROM temp_changed_tid c WHERE c.tid = b.tid)
              GROUP BY b.tid
            )
            INSERT OR REPLACE INTO member_diff(
              tid, membership, cause, label_changed, path_changed, metadata_changed, retained_alt_source,
              before_label, after_label, before_obsolete, after_obsolete, before_replaced_by, after_replaced_by,
              opposite_presence_json, route_detail_json
            )
            SELECT
              fb.tid, 'shared', 'retained_unchanged', 0, 0, 0, 0,
              wb.pref_label, wb.pref_label, wb.obsolete, wb.obsolete, wb.replaced_by, wb.replaced_by,
              NULL, NULL
            FROM first_b fb
            CROSS JOIN witness wb ON wb.side = 'before' AND wb.source_id = fb.min_src AND wb.tid = fb.tid
            """;
        try (PreparedStatement ps = ev.prepareStatement(fastSql)) {
          for (long lo = 0L; lo < maxTid; lo += chunkSize) {
            work.checkSafeguards();
            long hi = Math.min(maxTid, lo + chunkSize);
            ps.setLong(1, lo);
            ps.setLong(2, hi);
            work.cancellation().registerStatement(ps);
            try {
              unchangedShared += ps.executeUpdate();
            } finally {
              work.cancellation().clearStatement(ps);
            }
            work.commitEvidence();
            work.checkDiskBudget();
          }
        }
      } finally {
        try (Statement st = ev.createStatement()) {
          st.executeUpdate("DROP TABLE IF EXISTS temp.temp_changed_tid");
        }
        work.commitEvidence();
      }
      return unchangedShared;
    }

    String generalSql = """
        WITH active_b AS (
          SELECT b.tid, b.source_id,
                 CASE WHEN a.tid IS NOT NULL
                      AND a.included = 1 AND a.masked_by_delete = 0
                      AND a.depth = b.depth
                      AND a.pref_label IS b.pref_label
                      AND a.obsolete = b.obsolete
                      AND a.replaced_by IS b.replaced_by
                      AND a.path_hash = b.path_hash
                 THEN 1 ELSE 0 END AS matched
          FROM witness b INDEXED BY idx_witness_tid_side
          LEFT JOIN witness a ON a.side = 'after' AND a.source_id = b.source_id AND a.tid = b.tid
          WHERE b.tid > ? AND b.tid <= ?
            AND b.side = 'before' AND b.included = 1 AND b.masked_by_delete = 0
        ),
        b_ok AS (
          SELECT tid, MIN(source_id) AS min_src, COUNT(*) AS b_cnt
          FROM active_b
          GROUP BY tid
          HAVING SUM(matched) = COUNT(*) AND MAX(source_id) < ?
        ),
        a_cnt AS (
          SELECT a.tid, COUNT(*) AS cnt
          FROM witness a INDEXED BY idx_witness_tid_side
          WHERE a.tid > ? AND a.tid <= ?
            AND a.side = 'after' AND a.included = 1 AND a.masked_by_delete = 0
          GROUP BY a.tid
        )
        INSERT OR REPLACE INTO member_diff(
          tid, membership, cause, label_changed, path_changed, metadata_changed, retained_alt_source,
          before_label, after_label, before_obsolete, after_obsolete, before_replaced_by, after_replaced_by,
          opposite_presence_json, route_detail_json
        )
        SELECT
          ok.tid, 'shared', 'retained_unchanged', 0, 0, 0, 0,
          wb.pref_label, wb.pref_label, wb.obsolete, wb.obsolete, wb.replaced_by, wb.replaced_by,
          NULL, NULL
        FROM b_ok ok
        JOIN a_cnt ac ON ac.tid = ok.tid AND ac.cnt = ok.b_cnt
        CROSS JOIN witness wb ON wb.side = 'before' AND wb.source_id = ok.min_src AND wb.tid = ok.tid
        """;
    try (PreparedStatement ps = ev.prepareStatement(generalSql)) {
      for (long lo = 0L; lo < maxTid; lo += chunkSize) {
        work.checkSafeguards();
        long hi = Math.min(maxTid, lo + chunkSize);
        ps.setLong(1, lo);
        ps.setLong(2, hi);
        ps.setInt(3, declaredSourceCount);
        ps.setLong(4, lo);
        ps.setLong(5, hi);
        work.cancellation().registerStatement(ps);
        try {
          unchangedShared += ps.executeUpdate();
        } finally {
          work.cancellation().clearStatement(ps);
        }
        work.commitEvidence();
        work.checkDiskBudget();
      }
    }
    return unchangedShared;
  }

  private static Set<String> completeWholeSnapshotKeys(SideExpansion side) {
    Set<String> keys = new HashSet<>();
    if (!"complete".equals(side.status())) return keys;
    for (BoundSource s : side.sources()) {
      if ("ontologies".equals(s.kind()) && s.resolved() != null) {
        keys.add(s.acronym() + "\0" + s.resolved());
      }
    }
    return keys;
  }

  private static long[] processTermGroup(
      long tid,
      String iri,
      List<WitnessRow> beforeRows,
      List<WitnessRow> afterRows,
      BufferedWriter addedWriter,
      BufferedWriter removedWriter,
      PreparedStatement insDiff,
      PreparedStatement insCat,
      List<PendingBoundaryItem> removedBatch,
      List<PendingBoundaryItem> addedBatch
  ) throws SQLException, IOException {
    boolean inBefore = !beforeRows.isEmpty();
    boolean inAfter = !afterRows.isEmpty();

    if (inBefore && !inAfter) {
      removedWriter.write(ResearchJson.toCompactJson(iri));
      removedWriter.write('\n');
      insertCategory(insCat, "removed", iri, tid);
      WitnessRow first = beforeRows.get(0);
      removedBatch.add(new PendingBoundaryItem(
          tid, iri, "removed", first.label(), first.obsolete(), first.replacedBy(), false));
      return new long[]{0, 1, 0, 0, 0, 0, 0};
    }

    if (!inBefore && inAfter) {
      addedWriter.write(ResearchJson.toCompactJson(iri));
      addedWriter.write('\n');
      insertCategory(insCat, "added", iri, tid);
      WitnessRow first = afterRows.get(0);
      boolean onlyMove = afterRows.stream().allMatch(r -> "move".equals(r.kind()));
      addedBatch.add(new PendingBoundaryItem(
          tid, iri, "added", first.label(), first.obsolete(), first.replacedBy(), onlyMove));
      return new long[]{1, 0, 0, 0, 0, 0, 0};
    }

    Set<String> beforeLabels = new HashSet<>(), afterLabels = new HashSet<>();
    Set<MetaPair> beforeMeta = new HashSet<>(), afterMeta = new HashSet<>();
    Set<RouteKey> beforeRoutes = new HashSet<>(), afterRoutes = new HashSet<>();
    Set<SourceKey> beforeSources = new HashSet<>(), afterSources = new HashSet<>();

    for (WitnessRow r : beforeRows) {
      beforeLabels.add(r.label() == null ? NULL_SENTINEL : r.label());
      beforeMeta.add(new MetaPair(r.obsolete(), r.replacedBy() == null ? NULL_SENTINEL : r.replacedBy()));
      beforeRoutes.add(RouteKey.of(r.kind(), r.acronym(), r.depth(), r.pathHash()));
      beforeSources.add(new SourceKey(r.kind(), r.ordinal(), r.acronym(), r.target()));
    }
    for (WitnessRow r : afterRows) {
      afterLabels.add(r.label() == null ? NULL_SENTINEL : r.label());
      afterMeta.add(new MetaPair(r.obsolete(), r.replacedBy() == null ? NULL_SENTINEL : r.replacedBy()));
      afterRoutes.add(RouteKey.of(r.kind(), r.acronym(), r.depth(), r.pathHash()));
      afterSources.add(new SourceKey(r.kind(), r.ordinal(), r.acronym(), r.target()));
    }

    boolean labelChanged = !beforeLabels.equals(afterLabels);
    boolean metadataChanged = !beforeMeta.equals(afterMeta);
    boolean pathChanged = !beforeRoutes.equals(afterRoutes);

    List<Map<String, Object>> droppedSources = new ArrayList<>();
    for (SourceKey sk : beforeSources) {
      if (!afterSources.contains(sk)) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", sk.kind());
        m.put("ordinal", sk.ordinal());
        m.put("acronym", sk.acronym());
        m.put("target", sk.target());
        droppedSources.add(m);
      }
    }
    boolean retainedAltSource = !droppedSources.isEmpty();

    String cause = retainedAltSource ? "retained_via_alternative_source"
        : pathChanged ? "retained_with_witness_change"
        : (labelChanged || metadataChanged) ? "retained_with_attribute_change"
        : "retained_unchanged";

    String routeDetailJson = null;
    if (retainedAltSource) {
      List<Map<String, Object>> retaining = new ArrayList<>();
      for (SourceKey sk : afterSources) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", sk.kind());
        m.put("ordinal", sk.ordinal());
        m.put("acronym", sk.acronym());
        m.put("target", sk.target());
        retaining.add(m);
      }
      Map<String, Object> detail = new LinkedHashMap<>();
      detail.put("droppedSources", droppedSources);
      detail.put("retainingSources", retaining);
      routeDetailJson = ResearchJson.toCompactJson(detail);
    }

    WitnessRow b0 = beforeRows.get(0);
    WitnessRow a0 = afterRows.get(0);
    insertDiffRow(insDiff, tid, "shared", cause,
        labelChanged, pathChanged, metadataChanged, retainedAltSource,
        b0.label(), a0.label(), b0.obsolete(), a0.obsolete(),
        b0.replacedBy(), a0.replacedBy(), null, routeDetailJson);

    if (labelChanged) insertCategory(insCat, "labelsChanged", iri, tid);
    if (pathChanged) insertCategory(insCat, "pathsChanged", iri, tid);
    if (metadataChanged) insertCategory(insCat, "metadataChanged", iri, tid);

    return new long[]{0, 0, 1, labelChanged ? 1 : 0, pathChanged ? 1 : 0, metadataChanged ? 1 : 0, retainedAltSource ? 1 : 0};
  }

  private static void flushBoundaryBatch(
      List<PendingBoundaryItem> batch,
      String oppositeSideName,
      Map<String, SnapshotStore> oppositeStores,
      Map<String, VerifiedSnapshot> oppositeVerified,
      Set<String> oppositeWholeSnapKeys,
      PreparedStatement checkDeleteAction,
      PreparedStatement insDiff,
      long[] stats,
      ImpactWorkDatabase work
  ) throws SQLException {
    work.checkSafeguards();
    boolean[] maskedOnOpposite = new boolean[batch.size()];
    List<String> allIris = new ArrayList<>(batch.size());
    List<String> maskedIris = new ArrayList<>();
    for (int i = 0; i < batch.size(); i++) {
      PendingBoundaryItem item = batch.get(i);
      allIris.add(item.iri());
      checkDeleteAction.setString(1, oppositeSideName);
      checkDeleteAction.setLong(2, item.tid());
      try (ResultSet drs = checkDeleteAction.executeQuery()) {
        if (drs.next()) {
          maskedOnOpposite[i] = true;
          maskedIris.add(item.iri());
        }
      }
    }

    Map<String, List<Map<String, Object>>> presenceByIri = new HashMap<>();
    for (Map.Entry<String, SnapshotStore> e : oppositeStores.entrySet()) {
      String snapKey = e.getKey();
      // A complete whole-ontology store on the opposite side cannot contain a boundary IRI
      // unless that IRI was masked by a delete action on the opposite side.
      List<String> irisToQuery = oppositeWholeSnapKeys.contains(snapKey) ? maskedIris : allIris;
      if (irisToQuery.isEmpty()) continue;

      String[] parts = snapKey.split("\0", 2);
      String acronym = parts[0];
      String versionId = parts.length > 1 ? parts[1] : "";
      VerifiedSnapshot verified = oppositeVerified.get(snapKey);
      if (verified != null) {
        queryConceptPresenceBatch(work, verified.filePath(), irisToQuery, acronym, versionId, presenceByIri);
      } else {
        SnapshotStore store = e.getValue();
        for (String iri : irisToQuery) {
          Optional<SnapshotStore.ConceptMeta> meta = store.conceptMeta(iri);
          if (meta.isPresent()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("acronym", acronym);
            entry.put("versionId", versionId);
            entry.put("label", store.prefLabel(iri).orElse(null));
            entry.put("obsolete", meta.get().obsolete());
            entry.put("replacedBy", meta.get().replacedBy());
            presenceByIri.computeIfAbsent(iri, ignored -> new ArrayList<>()).add(entry);
          }
        }
      }
    }

    for (int i = 0; i < batch.size(); i++) {
      PendingBoundaryItem item = batch.get(i);
      List<Map<String, Object>> oppositeHits = presenceByIri.getOrDefault(item.iri(), List.of());
      String oppositeJson = oppositeHits.isEmpty() ? null : ResearchJson.toCompactJson(oppositeHits);

      if ("removed".equals(item.membership())) {
        boolean maskedByDelete = maskedOnOpposite[i];
        String cause;
        if (maskedByDelete) {
          cause = "masked_by_action";
          stats[2]++;
        } else if (!oppositeHits.isEmpty()) {
          cause = "present_outside_branch";
          stats[1]++;
        } else {
          cause = "lost_from_vocabulary";
          stats[0]++;
        }
        Map<String, Object> firstAfter = oppositeHits.isEmpty() ? null : oppositeHits.get(0);
        insertDiffRow(insDiff, item.tid(), "removed", cause, false, false, false, false,
            item.label(), firstAfter == null ? null : (String) firstAfter.get("label"),
            item.obsolete(), firstAfter == null ? null : (Boolean) firstAfter.get("obsolete"),
            item.replacedBy(), firstAfter == null ? null : (String) firstAfter.get("replacedBy"),
            oppositeJson, null);
      } else {
        String cause;
        if (item.onlyMoveAction()) {
          cause = "added_by_move_action";
          stats[5]++;
        } else if (!oppositeHits.isEmpty()) {
          cause = "moved_into_scope";
          stats[4]++;
        } else {
          cause = "new_in_vocabulary";
          stats[3]++;
        }
        Map<String, Object> firstBefore = oppositeHits.isEmpty() ? null : oppositeHits.get(0);
        insertDiffRow(insDiff, item.tid(), "added", cause, false, false, false, false,
            firstBefore == null ? null : (String) firstBefore.get("label"), item.label(),
            firstBefore == null ? null : (Boolean) firstBefore.get("obsolete"), item.obsolete(),
            firstBefore == null ? null : (String) firstBefore.get("replacedBy"), item.replacedBy(),
            oppositeJson, null);
      }
    }
    batch.clear();
  }

  private static void queryConceptPresenceBatch(
      ImpactWorkDatabase work,
      Path snapshotFile,
      List<String> iris,
      String acronym,
      String versionId,
      Map<String, List<Map<String, Object>>> presenceByIri
  ) throws SQLException {
    StringBuilder sql = new StringBuilder(
        "SELECT iri, pref_label, obsolete, replaced_by FROM snap.concept WHERE iri IN (");
    for (int i = 0; i < iris.size(); i++) {
      if (i > 0) sql.append(',');
      sql.append('?');
    }
    sql.append(')');

    work.attachReadOnlySnapshot(snapshotFile);
    try (PreparedStatement ps = work.scratchConn().prepareStatement(sql.toString())) {
      for (int i = 0; i < iris.size(); i++) {
        ps.setString(i + 1, iris.get(i));
      }
      work.cancellation().registerStatement(ps);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String iri = rs.getString(1);
          Map<String, Object> entry = new LinkedHashMap<>();
          entry.put("acronym", acronym);
          entry.put("versionId", versionId);
          entry.put("label", rs.getString(2));
          entry.put("obsolete", rs.getInt(3) != 0);
          entry.put("replacedBy", rs.getString(4));
          presenceByIri.computeIfAbsent(iri, ignored -> new ArrayList<>()).add(entry);
        }
      } finally {
        work.cancellation().clearStatement(ps);
      }
    } finally {
      work.detachSnapshot();
    }
  }

  private record ProbeEvaluation(
      Map<String, ConstraintEvaluator.Check> beforeChecks,
      Map<String, ConstraintEvaluator.Check> afterChecks,
      Map<String, Object> defaultCheck
  ) {}

  private ProbeEvaluation evaluateProbesAndDefault(
      Request request,
      DefaultValueSpec def,
      SideExpansion beforeSide,
      @Nullable SideExpansion afterSide,
      ImpactWorkDatabase work
  ) throws SQLException {
    Set<String> allProbes = new LinkedHashSet<>(request.probes());
    if (def.present() && def.termUri() != null) {
      allProbes.add(def.termUri());
    }

    Map<String, ConstraintEvaluator.Check> allBefore = new TreeMap<>(ResearchJson.UTF8_UNSIGNED_ORDER);
    Map<String, ConstraintEvaluator.Check> allAfter = new TreeMap<>(ResearchJson.UTF8_UNSIGNED_ORDER);

    try (PreparedStatement insProbe = work.evidenceConn().prepareStatement(
        "INSERT OR REPLACE INTO probe_result("
            + "iri, before_decision, before_reason, before_verification_json, "
            + "after_decision, after_reason, after_verification_json, is_default) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (String iri : allProbes) {
        if (iri == null) continue;
        ConstraintEvaluator.Check bCheck = evaluateSingleProbe(iri, "before", beforeSide, work);
        allBefore.put(iri, bCheck);
        ConstraintEvaluator.Check aCheck = afterSide == null ? null : evaluateSingleProbe(iri, "after", afterSide, work);
        if (aCheck != null) allAfter.put(iri, aCheck);

        boolean isDef = def.present() && iri.equals(def.termUri());
        insProbe.setString(1, iri);
        insProbe.setString(2, bCheck.decision());
        insProbe.setString(3, bCheck.reason());
        insProbe.setString(4, ResearchJson.toCompactJson(bCheck.verification()));
        if (aCheck == null) {
          insProbe.setNull(5, java.sql.Types.VARCHAR);
          insProbe.setNull(6, java.sql.Types.VARCHAR);
          insProbe.setNull(7, java.sql.Types.VARCHAR);
        } else {
          insProbe.setString(5, aCheck.decision());
          insProbe.setString(6, aCheck.reason());
          insProbe.setString(7, ResearchJson.toCompactJson(aCheck.verification()));
        }
        insProbe.setInt(8, isDef ? 1 : 0);
        insProbe.executeUpdate();
      }
    }
    work.commitEvidence();

    Map<String, Object> defaultCheck = new LinkedHashMap<>();
    if (!def.present()) {
      defaultCheck.put("status", "none");
      defaultCheck.put("termUri", null);
    } else if (!def.validShape() || def.termUri() == null) {
      defaultCheck.put("status", "unresolved");
      defaultCheck.put("termUri", null);
      defaultCheck.put("reason", "defaultValue lacks a non-blank string termUri");
    } else {
      String uri = def.termUri();
      ConstraintEvaluator.Check b = Objects.requireNonNull(allBefore.get(uri), "Missing default probe");
      ConstraintEvaluator.Check a = allAfter.get(uri);
      defaultCheck.put("status", a == null ? b.decision() : (b.decision() + " -> " + a.decision()));
      defaultCheck.put("termUri", uri);
      defaultCheck.put("before", b);
      if (a != null && afterSide != null) {
        defaultCheck.put("after", a);
        boolean rootsSurvived = "complete".equals(beforeSide.status())
            && "complete".equals(afterSide.status())
            && beforeSide.sources().stream().anyMatch(s -> s.kind().equals("branches") || s.kind().equals("valueSets"));
        defaultCheck.put("allBranchTargetsSurvived", rootsSurvived);
        defaultCheck.put("defaultLostUnderSurvivingRoot",
            rootsSurvived && "included".equals(b.decision()) && "excluded".equals(a.decision()));
        defaultCheck.put("defaultOutsideSurvivingRootAfter",
            rootsSurvived && "excluded".equals(a.decision()));
      }
    }

    Map<String, ConstraintEvaluator.Check> requestedBefore = new TreeMap<>();
    Map<String, ConstraintEvaluator.Check> requestedAfter = new TreeMap<>();
    for (String iri : request.probes()) {
      if (iri == null) continue;
      requestedBefore.put(iri, allBefore.get(iri));
      if (afterSide != null) requestedAfter.put(iri, allAfter.get(iri));
    }
    return new ProbeEvaluation(requestedBefore, requestedAfter, defaultCheck);
  }

  private ConstraintEvaluator.Check evaluateSingleProbe(
      String iri,
      String side,
      SideExpansion sideExpansion,
      ImpactWorkDatabase work
  ) throws SQLException {
    String decision;
    if (iri.isBlank()) {
      decision = "missing";
    } else if (!"complete".equals(sideExpansion.status())) {
      decision = "unresolved";
    } else {
      decision = hasActiveWitness(work, side, iri) ? "included" : "excluded";
    }

    TermVerification original = sideExpansion.boundConstraints() == null
        || sideExpansion.unresolved()
        || sideExpansion.sources().stream().anyMatch(s -> s.resolved() == null)
        ? TermVerification.unavailable(iri, "Cannot bind every source to an exact release.")
        : verifier.verify(iri, sideExpansion.boundConstraints(), "");

    String actionReason = lookupActionReason(work, side, iri);
    String reason = actionReason != null ? actionReason : switch (decision) {
      case "included" -> "See membership paths";
      case "excluded" -> isSourceRoot(work, side, iri) ? "Branch root excluded by policy" : "Outside evaluated sources or depth";
      default -> "See diagnostics";
    };
    return new ConstraintEvaluator.Check(decision, reason, original);
  }

  private static ConstraintEvaluator.Coverage computeInlineSideCoverage(
      List<List<String>> observations,
      String side,
      SideExpansion sideExpansion,
      ImpactWorkDatabase work
  ) throws SQLException {
    boolean complete = "complete".equals(sideExpansion.status());
    Set<String> unknown = new HashSet<>();
    Map<String, Boolean> memberCache = new HashMap<>();

    if (complete) {
      Set<String> checked = new HashSet<>();
      for (List<String> record : observations) {
        for (String iri : record) {
          if (iri == null || iri.isBlank()) continue;
          boolean inMembers = memberCache.computeIfAbsent(iri, k -> {
            try { return hasActiveWitness(work, side, k); }
            catch (SQLException e) { throw new ImpactLimits.OperationalFailureException("Member lookup failed", e); }
          });
          if (inMembers || !checked.add(iri)) continue;
          boolean found = false;
          for (SnapshotStore store : sideExpansion.openStores().values()) {
            if (store.contains(iri)) { found = true; break; }
          }
          if (!found) unknown.add(iri);
        }
      }
    }

    Map<String, Integer> records = new TreeMap<>(), occurrences = new TreeMap<>();
    for (List<String> record : observations) {
      Set<String> outcomes = new HashSet<>();
      for (String iri : record) {
        String outcome;
        if (iri == null || iri.isBlank()) outcome = "missing";
        else if (!complete || unknown.contains(iri)) outcome = "unresolved";
        else outcome = Boolean.TRUE.equals(memberCache.get(iri)) ? "included" : "excluded";
        occurrences.merge(outcome, 1, Integer::sum);
        outcomes.add(outcome);
      }
      String recOutcome = outcomes.contains("excluded") ? "excluded"
          : outcomes.contains("unresolved") ? "unresolved"
          : (outcomes.contains("missing") || outcomes.isEmpty()) ? "missing" : "included";
      records.merge(recOutcome, 1, Integer::sum);
    }
    return new ConstraintEvaluator.Coverage(records, occurrences);
  }

  private static Map<String, Object> analyzePairedObservations(
      @Nullable Path observationsFile,
      @Nullable List<List<String>> inlineObservations,
      @Nullable String filterFieldKey,
      String defaultFieldKey,
      SideExpansion beforeSide,
      @Nullable SideExpansion afterSide,
      ImpactWorkDatabase work
  ) throws SQLException, IOException {
    if (observationsFile == null && inlineObservations == null) {
      Map<String, Object> unmeasured = new LinkedHashMap<>();
      unmeasured.put("status", "unmeasured");
      unmeasured.put("epistemicNotice", EPISTEMIC_NOTICE);
      return unmeasured;
    }

    boolean pairedComplete = afterSide != null
        && "complete".equals(beforeSide.status())
        && "complete".equals(afterSide.status());

    Connection sc = work.scratchConn();
    initObsScratchTables(sc);

    final int cacheSize = 4096;
    LinkedHashMap<String, CodeClassification> codeCache = new LinkedHashMap<>(cacheSize + 1, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<String, CodeClassification> eldest) {
        return size() > cacheSize;
      }
    };

    long skippedOtherFields = 0L;
    long totalSlots = 0L;
    long altSourceOccurrences = 0L;

    try (PreparedStatement insSlot = sc.prepareStatement(
            "INSERT INTO obs_slots(record_key, field_key, parent_context, ordinal) VALUES (?, ?, ?, ?)");
         PreparedStatement insFieldOcc = sc.prepareStatement(
             "INSERT INTO obs_field_occ(field_key, state, occurrences) VALUES (?, ?, 1) "
                 + "ON CONFLICT(field_key, state) DO UPDATE SET occurrences = occurrences + 1");
         PreparedStatement insRecCat = sc.prepareStatement(
             "INSERT OR IGNORE INTO obs_rec_cat(field_key, record_key, state) VALUES (?, ?, ?)");
         PreparedStatement insGlobalRec = sc.prepareStatement(
             "INSERT OR IGNORE INTO obs_global_rec(record_key, state) VALUES (?, ?)");
         PreparedStatement insCodeAgg = sc.prepareStatement(
             "INSERT INTO obs_code_agg(field_key, iri, state, occurrences) VALUES (?, ?, ?, 1) "
                 + "ON CONFLICT(field_key, iri, state) DO UPDATE SET occurrences = occurrences + 1");
         PreparedStatement insCodeRec = sc.prepareStatement(
             "INSERT OR IGNORE INTO obs_code_rec(field_key, iri, state, record_key) VALUES (?, ?, ?, ?)");
         PreparedStatement insAltSourceRec = sc.prepareStatement(
             "INSERT OR IGNORE INTO obs_alt_source_rec(record_key) VALUES (?)")) {

      if (observationsFile != null) {
        if (!Files.isRegularFile(observationsFile)) {
          throw new ImpactLimits.InvalidInputException("Observations file does not exist");
        }
        try (BufferedReader br = Files.newBufferedReader(observationsFile, StandardCharsets.UTF_8)) {
          long lineNum = 0L;
          for (String line; (line = br.readLine()) != null; ) {
            lineNum++;
            if (line.isBlank()) continue;
            if ((totalSlots & 511L) == 0L) work.checkSafeguards();
            ParsedSlot slot = parseStreamLine(line, lineNum);
            if (filterFieldKey != null && !filterFieldKey.equals(slot.fieldKey())) {
              skippedOtherFields++;
              continue;
            }
            try {
              insSlot.setString(1, slot.recordKey());
              insSlot.setString(2, slot.fieldKey());
              insSlot.setString(3, slot.parentContext());
              insSlot.setInt(4, slot.ordinal());
              insSlot.executeUpdate();
            } catch (SQLException dup) {
              throw new ImpactLimits.InvalidInputException(
                  "Duplicate observation slot at line " + lineNum + " for (recordKey, fieldKey, parentContext, ordinal)", dup);
            }
            CodeClassification cls = classifySlot(
                slot.status(), slot.code(), pairedComplete, beforeSide, afterSide, work, codeCache);
            recordSlotAggregation(slot.recordKey(), slot.fieldKey(), slot.code(), cls,
                insFieldOcc, insRecCat, insGlobalRec, insCodeAgg, insCodeRec, insAltSourceRec);
            if (cls.retainedViaAltSource()) altSourceOccurrences++;
            if ((++totalSlots % work.limits().batchSize()) == 0L) {
              sc.commit();
              work.checkDiskBudget();
            }
          }
        }
      } else if (inlineObservations != null) {
        String fKey = filterFieldKey != null ? filterFieldKey : defaultFieldKey;
        for (int rIdx = 0; rIdx < inlineObservations.size(); rIdx++) {
          List<String> rec = inlineObservations.get(rIdx);
          String rKey = "inline:" + rIdx;
          if (rec.isEmpty()) {
            recordSlotAggregation(rKey, fKey, null, new CodeClassification("missing", false),
                insFieldOcc, insRecCat, insGlobalRec, insCodeAgg, insCodeRec, insAltSourceRec);
            totalSlots++;
            continue;
          }
          for (int ord = 0; ord < rec.size(); ord++) {
            String iri = rec.get(ord);
            String st = (iri == null || iri.isBlank()) ? "missing" : "coded";
            CodeClassification cls = classifySlot(
                st, "coded".equals(st) ? iri : null, pairedComplete, beforeSide, afterSide, work, codeCache);
            recordSlotAggregation(rKey, fKey, "coded".equals(st) ? iri : null, cls,
                insFieldOcc, insRecCat, insGlobalRec, insCodeAgg, insCodeRec, insAltSourceRec);
            if (cls.retainedViaAltSource()) altSourceOccurrences++;
            totalSlots++;
          }
        }
      }
      sc.commit();
      work.checkDiskBudget();
      return buildObservationSummaryAndPersist(sc, work, pairedComplete, totalSlots, skippedOtherFields, altSourceOccurrences);
    }
  }

  record ParsedSlot(String recordKey, String fieldKey, String parentContext, int ordinal,
                            String status, @Nullable String code) {}

  static ParsedSlot parseStreamLine(String line, long lineNum) {
    JsonNode node = ResearchJson.readTreeStrict(line);
    if (!(node instanceof ObjectNode obj)) {
      throw new ImpactLimits.InvalidInputException("Observation line " + lineNum + " must be a JSON object");
    }
    for (Iterator<String> names = obj.fieldNames(); names.hasNext(); ) {
      String f = names.next();
      if (!STREAM_RECORD_FIELDS.contains(f)) {
        throw new ImpactLimits.InvalidInputException("Unknown observation field at line " + lineNum + ": " + f);
      }
    }
    JsonNode rkNode = obj.get("recordKey");
    if (rkNode == null || !rkNode.isTextual() || rkNode.asText().isBlank()) {
      throw new ImpactLimits.InvalidInputException("Missing or blank recordKey at line " + lineNum);
    }
    JsonNode fkNode = obj.get("fieldKey");
    if (fkNode == null || !fkNode.isTextual() || fkNode.asText().isBlank()) {
      throw new ImpactLimits.InvalidInputException("Missing or blank fieldKey at line " + lineNum);
    }
    String parentContext = "[]";
    if (obj.has("parentContext") && !obj.get("parentContext").isNull()) {
      JsonNode pc = obj.get("parentContext");
      if (pc.isTextual()) parentContext = pc.asText();
      else if (pc.isArray()) parentContext = ResearchJson.toCompactJson(pc);
      else throw new ImpactLimits.InvalidInputException("parentContext must be a string or array at line " + lineNum);
    }
    int ordinal = 0;
    JsonNode ordNode = obj.get("ordinal");
    if (ordNode != null && !ordNode.isNull()) {
      if (!ordNode.isIntegralNumber() || !ordNode.canConvertToInt() || ordNode.asInt() < 0) {
        throw new ImpactLimits.InvalidInputException("ordinal must be a non-negative integer at line " + lineNum);
      }
      ordinal = ordNode.asInt();
    }
    JsonNode statusNode = obj.get("status");
    JsonNode codeNode = obj.get("code");
    String status;
    String code = null;
    if (statusNode != null && !statusNode.isNull()) {
      if (!statusNode.isTextual()) {
        throw new ImpactLimits.InvalidInputException("status must be a string at line " + lineNum);
      }
      status = statusNode.asText();
      if (!Set.of("coded", "missing", "uncoded", "malformed").contains(status)) {
        throw new ImpactLimits.InvalidInputException("Unsupported observation status at line " + lineNum + ": " + status);
      }
      if ("coded".equals(status)) {
        if (codeNode == null || !codeNode.isTextual() || codeNode.asText().isBlank()) status = "malformed";
        else code = codeNode.asText();
      }
    } else if (codeNode == null || codeNode.isNull()) {
      status = "missing";
    } else if (codeNode.isTextual()) {
      String text = codeNode.asText();
      if (text.isBlank()) status = "missing";
      else { status = "coded"; code = text; }
    } else {
      status = "malformed";
    }
    return new ParsedSlot(rkNode.asText(), fkNode.asText(), parentContext, ordinal, status, code);
  }

  private static CodeClassification classifySlot(
      String slotStatus,
      @Nullable String code,
      boolean pairedComplete,
      SideExpansion beforeSide,
      @Nullable SideExpansion afterSide,
      ImpactWorkDatabase work,
      Map<String, CodeClassification> codeCache
  ) throws SQLException {
    if (!"coded".equals(slotStatus)) return new CodeClassification(slotStatus, false);
    if (!pairedComplete || code == null) return new CodeClassification("unresolved", false);
    CodeClassification cached = codeCache.get(code);
    if (cached != null) return cached;

    CodeClassification computed = classifyCodeUncached(code, beforeSide, afterSide, work);
    codeCache.put(code, computed);
    return computed;
  }

  private static CodeClassification classifyCodeUncached(
      String code,
      SideExpansion beforeSide,
      @Nullable SideExpansion afterSide,
      ImpactWorkDatabase work
  ) throws SQLException {
    Long tid = work.lookupTermId(code);
    if (tid != null) {
      try (PreparedStatement ps = work.evidenceConn().prepareStatement(
          "SELECT membership, retained_alt_source FROM member_diff WHERE tid = ?")) {
        ps.setLong(1, tid);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            String membership = rs.getString(1);
            boolean alt = rs.getInt(2) != 0;
            return switch (membership) {
              case "shared" -> new CodeClassification("retained", alt);
              case "removed" -> new CodeClassification("lost", false);
              case "added" -> new CodeClassification("gained", false);
              default -> new CodeClassification("outsideBoth", false);
            };
          }
        }
      }
    }
    boolean inAnySource = false;
    for (SnapshotStore s : beforeSide.openStores().values()) {
      if (s.contains(code)) { inAnySource = true; break; }
    }
    if (!inAnySource && afterSide != null) {
      for (SnapshotStore s : afterSide.openStores().values()) {
        if (s.contains(code)) { inAnySource = true; break; }
      }
    }
    return new CodeClassification(inAnySource ? "outsideBoth" : "absentFromBothSources", false);
  }

  private static void recordSlotAggregation(
      String recordKey,
      String fieldKey,
      @Nullable String code,
      CodeClassification cls,
      PreparedStatement insFieldOcc,
      PreparedStatement insRecCat,
      PreparedStatement insGlobalRec,
      PreparedStatement insCodeAgg,
      PreparedStatement insCodeRec,
      PreparedStatement insAltSourceRec
  ) throws SQLException {
    String state = cls.state();
    insFieldOcc.setString(1, fieldKey); insFieldOcc.setString(2, state); insFieldOcc.executeUpdate();
    insRecCat.setString(1, fieldKey); insRecCat.setString(2, recordKey); insRecCat.setString(3, state); insRecCat.executeUpdate();
    insGlobalRec.setString(1, recordKey); insGlobalRec.setString(2, state); insGlobalRec.executeUpdate();
    if (code != null) {
      insCodeAgg.setString(1, fieldKey); insCodeAgg.setString(2, code); insCodeAgg.setString(3, state); insCodeAgg.executeUpdate();
      insCodeRec.setString(1, fieldKey); insCodeRec.setString(2, code); insCodeRec.setString(3, state); insCodeRec.setString(4, recordKey); insCodeRec.executeUpdate();
    }
    if (cls.retainedViaAltSource()) {
      insAltSourceRec.setString(1, recordKey);
      insAltSourceRec.executeUpdate();
    }
  }

  private static Map<String, Object> buildObservationSummaryAndPersist(
      Connection sc,
      ImpactWorkDatabase work,
      boolean pairedComplete,
      long totalSlots,
      long skippedOtherFields,
      long altSourceOccurrences
  ) throws SQLException {
    Map<String, Long> occurrenceCounts = queryLongMap(sc, "SELECT state, SUM(occurrences) FROM obs_field_occ GROUP BY state ORDER BY state");
    Map<String, Long> distinctCodeCounts = queryLongMap(sc, "SELECT state, COUNT(DISTINCT iri) FROM obs_code_agg GROUP BY state ORDER BY state");
    Map<String, Long> recordCountsByCategory = queryLongMap(sc, "SELECT state, COUNT(*) FROM obs_global_rec GROUP BY state ORDER BY state");

    long distinctObservedRecords = queryLong(sc, "SELECT COUNT(DISTINCT record_key) FROM obs_global_rec");
    long confirmedLosingRecords = recordCountsByCategory.getOrDefault("lost", 0L);
    long confirmedGainingRecords = recordCountsByCategory.getOrDefault("gained", 0L);
    long confirmedAffectedRecords = queryLong(sc,
        "SELECT COUNT(DISTINCT record_key) FROM obs_global_rec WHERE state IN ('lost', 'gained')");
    long distinctUnresolvedRecords = recordCountsByCategory.getOrDefault("unresolved", 0L);
    long distinctRetainedAltRecords = queryLong(sc, "SELECT COUNT(*) FROM obs_alt_source_rec");
    boolean hasUnresolved = !pairedComplete || occurrenceCounts.getOrDefault("unresolved", 0L) > 0L;

    try (PreparedStatement selCodes = sc.prepareStatement("""
            SELECT a.field_key, a.iri, a.state, a.occurrences,
                   (SELECT COUNT(*) FROM obs_code_rec r
                    WHERE r.field_key = a.field_key AND r.iri = a.iri AND r.state = a.state) AS rec_cnt
            FROM obs_code_agg a
            ORDER BY a.field_key, a.iri, a.state""");
         PreparedStatement insEvCode = work.evidenceConn().prepareStatement(
             "INSERT OR REPLACE INTO obs_code_summary(field_key, iri, state, occurrences, distinct_records) "
                 + "VALUES (?, ?, ?, ?, ?)")) {
      int n = 0;
      try (ResultSet rs = selCodes.executeQuery()) {
        while (rs.next()) {
          insEvCode.setString(1, rs.getString(1));
          insEvCode.setString(2, rs.getString(2));
          insEvCode.setString(3, rs.getString(3));
          insEvCode.setLong(4, rs.getLong(4));
          insEvCode.setLong(5, rs.getLong(5));
          insEvCode.executeUpdate();
          if ((++n % work.limits().batchSize()) == 0) work.commitEvidence();
        }
      }
    }

    List<String> fieldKeys = new ArrayList<>();
    try (Statement st = sc.createStatement();
         ResultSet rs = st.executeQuery("SELECT DISTINCT field_key FROM obs_field_occ ORDER BY field_key")) {
      while (rs.next()) fieldKeys.add(rs.getString(1));
    }

    long fieldsWithRecords = 0L, fieldsWithLost = 0L, fieldsWithGained = 0L, fieldsAffected = 0L;
    List<Map<String, Object>> fieldSummaries = new ArrayList<>();
    try (PreparedStatement fieldOccPs = sc.prepareStatement("SELECT state, occurrences FROM obs_field_occ WHERE field_key = ? ORDER BY state");
         PreparedStatement fieldRecCatPs = sc.prepareStatement("SELECT state, COUNT(*) FROM obs_rec_cat WHERE field_key = ? GROUP BY state ORDER BY state");
         PreparedStatement fieldObsRecPs = sc.prepareStatement("SELECT COUNT(DISTINCT record_key) FROM obs_rec_cat WHERE field_key = ?");
         PreparedStatement fieldAffRecPs = sc.prepareStatement("SELECT COUNT(DISTINCT record_key) FROM obs_rec_cat WHERE field_key = ? AND state IN ('lost', 'gained')");
         PreparedStatement fieldCodesPs = sc.prepareStatement("SELECT state, COUNT(DISTINCT iri) FROM obs_code_agg WHERE field_key = ? GROUP BY state ORDER BY state");
         PreparedStatement insFieldEv = work.evidenceConn().prepareStatement("INSERT OR REPLACE INTO obs_field_summary(field_key, summary_json) VALUES (?, ?)")) {
      for (String fk : fieldKeys) {
        Map<String, Long> fOcc = queryLongMapPs(fieldOccPs, fk);
        Map<String, Long> fRecCat = queryLongMapPs(fieldRecCatPs, fk);
        Map<String, Long> fCodes = queryLongMapPs(fieldCodesPs, fk);
        fieldObsRecPs.setString(1, fk); long fObsRec = queryLongPs(fieldObsRecPs);
        fieldAffRecPs.setString(1, fk); long fAffRec = queryLongPs(fieldAffRecPs);
        long fLostOcc = fOcc.getOrDefault("lost", 0L);
        long fGainedOcc = fOcc.getOrDefault("gained", 0L);
        boolean fUnres = !pairedComplete || fOcc.getOrDefault("unresolved", 0L) > 0L;
        if (fObsRec > 0) fieldsWithRecords++;
        if (fLostOcc > 0) fieldsWithLost++;
        if (fGainedOcc > 0) fieldsWithGained++;
        if (fLostOcc > 0 || fGainedOcc > 0) fieldsAffected++;

        Map<String, Object> fs = new LinkedHashMap<>();
        fs.put("fieldKey", fk);
        fs.put("observedRecords", fObsRec);
        fs.put("occurrenceCounts", fOcc);
        fs.put("distinctCodeCounts", fCodes);
        fs.put("recordCountsByCategory", fRecCat);
        fs.put("confirmedLosingRecords", fRecCat.getOrDefault("lost", 0L));
        fs.put("distinctLosingRecords", fUnres ? null : fRecCat.getOrDefault("lost", 0L));
        fs.put("confirmedGainingRecords", fRecCat.getOrDefault("gained", 0L));
        fs.put("distinctGainingRecords", fUnres ? null : fRecCat.getOrDefault("gained", 0L));
        fs.put("confirmedAffectedRecords", fAffRec);
        fs.put("distinctAffectedRecords", fUnres ? null : fAffRec);
        insFieldEv.setString(1, fk);
        insFieldEv.setString(2, ResearchJson.toCompactJson(fs));
        insFieldEv.executeUpdate();
        if (fieldSummaries.size() < 200) fieldSummaries.add(fs);
      }
    }
    work.commitEvidence();

    Map<String, Object> result = new LinkedHashMap<>();
    result.put("status", hasUnresolved ? "unresolved" : "measured");
    result.put("totalSlots", totalSlots);
    if (skippedOtherFields > 0L) result.put("skippedOtherFieldSlots", skippedOtherFields);
    result.put("distinctObservedRecords", distinctObservedRecords);
    result.put("occurrenceCounts", occurrenceCounts);
    result.put("distinctCodeCounts", distinctCodeCounts);
    result.put("recordCountsByCategory", recordCountsByCategory);
    result.put("confirmedLosingRecords", confirmedLosingRecords);
    result.put("distinctLosingRecords", hasUnresolved ? null : confirmedLosingRecords);
    result.put("confirmedGainingRecords", confirmedGainingRecords);
    result.put("distinctGainingRecords", hasUnresolved ? null : confirmedGainingRecords);
    result.put("confirmedAffectedRecords", confirmedAffectedRecords);
    result.put("distinctAffectedRecords", hasUnresolved ? null : confirmedAffectedRecords);
    result.put("distinctUnresolvedRecords", distinctUnresolvedRecords);
    result.put("retainedViaAlternativeSourceOccurrences", altSourceOccurrences);
    result.put("distinctRecordsRetainedViaAlternativeSource", distinctRetainedAltRecords);
    Map<String, Object> fieldsMeta = new LinkedHashMap<>();
    fieldsMeta.put("totalObservedFields", fieldsWithRecords);
    fieldsMeta.put("fieldsWithLosingAnswers", fieldsWithLost);
    fieldsMeta.put("fieldsWithGainingAnswers", fieldsWithGained);
    fieldsMeta.put("affectedFields", fieldsAffected);
    result.put("affectedFields", fieldsMeta);
    result.put("fields", fieldSummaries);
    result.put("epistemicNotice", EPISTEMIC_NOTICE);
    return result;
  }

  /**
   * Streams one standard {@code evaluations.jsonl} JSON object directly to {@code exportPath}
   * using Jackson's {@link JsonGenerator} so JVM memory stays O(1) even for large branches.
   */
  private static void exportEvaluationRecord(
      Path exportPath,
      String fingerprint,
      String inlineMode,
      ImpactWorkDatabase work,
      SideExpansion beforeSide,
      @Nullable SideExpansion afterSide,
      @Nullable DiffCounts diffCounts,
      ProbeEvaluation probeEval,
      ConstraintEvaluator.@Nullable Coverage beforeCoverage,
      ConstraintEvaluator.@Nullable Coverage afterCoverage,
      @Nullable String manifestSha,
      @Nullable String evidenceSha,
      Map<String, Object> summary
  ) throws IOException, SQLException {
    try (var out = new BufferedOutputStream(Files.newOutputStream(exportPath), 65_536);
         JsonGenerator gen = ResearchJson.mapper().getFactory().createGenerator(out, JsonEncoding.UTF8)) {
      gen.writeStartObject();
      gen.writeStringField("fingerprint", fingerprint);

      if ("inline".equals(inlineMode)) {
        gen.writeFieldName("before");
        streamInlineSide(gen, work, beforeSide, probeEval.beforeChecks(), beforeCoverage, manifestSha, evidenceSha, summary);
        if (afterSide != null) {
          gen.writeFieldName("after");
          streamInlineSide(gen, work, afterSide, probeEval.afterChecks(), afterCoverage, manifestSha, evidenceSha, summary);
          gen.writeFieldName("difference");
          streamInlineDifference(gen, work, diffCounts);
        }
      } else if ("companion".equals(inlineMode)) {
        // Bounded companion stub: preserves exact companion metadata while keeping inline status "partial"
        // and difference arrays null so legacy readers never mistake omitted members for an empty set.
        gen.writeFieldName("before");
        writeCompanionStubSide(gen, beforeSide, probeEval.beforeChecks(), beforeCoverage, manifestSha, evidenceSha, summary);
        if (afterSide != null) {
          gen.writeFieldName("after");
          writeCompanionStubSide(gen, afterSide, probeEval.afterChecks(), afterCoverage, manifestSha, evidenceSha, summary);
          gen.writeFieldName("difference");
          writeNullDifference(gen, diffCounts != null ? "partial" : "unavailable");
        }
      } else {
        // Exceeded inline member limit without companion evidence: explicitly unavailable, never empty complete.
        String limitMsg = "Inline evaluation member limit exceeded (" + work.limits().inlineMemberLimit()
            + "); rerun with --companion-evidence or raise --inline-member-limit";
        gen.writeFieldName("before");
        writeUnavailableLimitSide(gen, beforeSide, probeEval.beforeChecks(), limitMsg);
        if (afterSide != null) {
          gen.writeFieldName("after");
          writeUnavailableLimitSide(gen, afterSide, probeEval.afterChecks(), limitMsg);
          gen.writeFieldName("difference");
          writeNullDifference(gen, "unavailable");
        }
      }

      gen.writeEndObject();
      gen.flush();
      out.write('\n');
      out.flush();
    }
  }

  private static void streamInlineSide(
      JsonGenerator gen,
      ImpactWorkDatabase work,
      SideExpansion side,
      Map<String, ConstraintEvaluator.Check> checks,
      ConstraintEvaluator.@Nullable Coverage coverage,
      @Nullable String manifestSha,
      @Nullable String evidenceSha,
      Map<String, Object> summary
  ) throws IOException, SQLException {
    gen.writeStartObject();
    gen.writeStringField("status", side.status());
    gen.writeFieldName("sources");
    ResearchJson.mapper().writeValue(gen, side.sources().stream().map(BoundSource::toEvaluatorSource).toList());

    gen.writeObjectFieldStart("members");
    String sql = """
        SELECT t.tid, t.iri, w.source_id, s.kind, s.ordinal, s.acronym, s.declared, s.resolved, s.target, s.max_depth,
               w.pref_label, w.obsolete, w.replaced_by
        FROM term_dict t
        JOIN witness w ON w.tid = t.tid AND w.side = ? AND w.included = 1 AND w.masked_by_delete = 0
        JOIN source_spec s ON s.side = w.side AND s.source_id = w.source_id
        ORDER BY t.iri COLLATE BINARY ASC, w.source_id ASC
        """;
    try (PreparedStatement ps = work.evidenceConn().prepareStatement(sql);
         PreparedStatement pathPs = work.evidenceConn().prepareStatement(
             "SELECT t.iri, w.parent_tid FROM witness w JOIN term_dict t ON t.tid = w.tid "
                 + "WHERE w.side = ? AND w.source_id = ? AND w.tid = ?")) {
      ps.setString(1, side.side());
      try (ResultSet rs = ps.executeQuery()) {
        String currentIri = null;
        long tick = 0L;
        while (rs.next()) {
          if ((tick++ & 511L) == 0L) work.checkSafeguards();
          long tid = rs.getLong(1);
          String iri = rs.getString(2);
          int sourceId = rs.getInt(3);
          if (!iri.equals(currentIri)) {
            if (currentIri != null) gen.writeEndArray();
            gen.writeArrayFieldStart(iri);
            currentIri = iri;
          }
          List<String> path = work.reconstructPath(pathPs, side.side(), sourceId, tid);
          gen.writeStartObject();
          gen.writeObjectFieldStart("source");
          gen.writeStringField("kind", rs.getString(4));
          gen.writeNumberField("ordinal", rs.getInt(5));
          gen.writeStringField("acronym", rs.getString(6));
          writeNullableString(gen, "declared", rs.getString(7));
          writeNullableString(gen, "resolved", rs.getString(8));
          gen.writeStringField("target", rs.getString(9));
          gen.writeNumberField("maxDepth", rs.getInt(10));
          gen.writeEndObject();
          gen.writeArrayFieldStart("path");
          for (String node : path) gen.writeString(node);
          gen.writeEndArray();
          writeNullableString(gen, "label", rs.getString(11));
          gen.writeBooleanField("obsolete", rs.getInt(12) != 0);
          writeNullableString(gen, "replacedBy", rs.getString(13));
          gen.writeEndObject();
        }
        if (currentIri != null) gen.writeEndArray();
      }
    }
    gen.writeEndObject();

    gen.writeFieldName("diagnostics");
    ResearchJson.mapper().writeValue(gen, side.diagnostics());
    gen.writeFieldName("checks");
    ResearchJson.mapper().writeValue(gen, checks);
    gen.writeFieldName("coverage");
    ResearchJson.mapper().writeValue(gen, coverage);

    if (manifestSha != null && evidenceSha != null) {
      gen.writeObjectFieldStart("companionEvidence");
      gen.writeStringField("status", String.valueOf(summary.get("status")));
      gen.writeStringField("fingerprint", String.valueOf(summary.get("fingerprint")));
      gen.writeStringField("manifestSha256", manifestSha);
      gen.writeStringField("evidenceSha256", evidenceSha);
      gen.writeFieldName("changeBreakdown");
      ResearchJson.mapper().writeValue(gen, summary.get("changeBreakdown"));
      gen.writeEndObject();
    }
    gen.writeEndObject();
  }

  private static void streamInlineDifference(
      JsonGenerator gen,
      ImpactWorkDatabase work,
      @Nullable DiffCounts diffCounts
  ) throws IOException, SQLException {
    if (diffCounts == null) {
      writeNullDifference(gen, "unavailable");
      return;
    }
    gen.writeStartObject();
    gen.writeStringField("status", "complete");
    streamCategoryArray(gen, work, "added", "SELECT iri FROM diff_category WHERE category = 'added' ORDER BY iri COLLATE BINARY ASC");
    streamCategoryArray(gen, work, "removed", "SELECT iri FROM diff_category WHERE category = 'removed' ORDER BY iri COLLATE BINARY ASC");
    streamCategoryArray(gen, work, "shared",
        "SELECT t.iri FROM term_dict t JOIN member_diff d ON d.tid = t.tid WHERE d.membership = 'shared' ORDER BY t.iri COLLATE BINARY ASC");
    streamCategoryArray(gen, work, "labelsChanged", "SELECT iri FROM diff_category WHERE category = 'labelsChanged' ORDER BY iri COLLATE BINARY ASC");
    streamCategoryArray(gen, work, "pathsChanged", "SELECT iri FROM diff_category WHERE category = 'pathsChanged' ORDER BY iri COLLATE BINARY ASC");
    streamCategoryArray(gen, work, "metadataChanged", "SELECT iri FROM diff_category WHERE category = 'metadataChanged' ORDER BY iri COLLATE BINARY ASC");
    gen.writeEndObject();
  }

  private static void streamCategoryArray(JsonGenerator gen, ImpactWorkDatabase work, String fieldName, String sql)
      throws IOException, SQLException {
    gen.writeArrayFieldStart(fieldName);
    try (Statement st = work.evidenceConn().createStatement(); ResultSet rs = st.executeQuery(sql)) {
      long tick = 0L;
      while (rs.next()) {
        if ((tick++ & 1023L) == 0L) work.checkSafeguards();
        gen.writeString(rs.getString(1));
      }
    }
    gen.writeEndArray();
  }

  private static void writeCompanionStubSide(
      JsonGenerator gen,
      SideExpansion side,
      Map<String, ConstraintEvaluator.Check> checks,
      ConstraintEvaluator.@Nullable Coverage coverage,
      @Nullable String manifestSha,
      @Nullable String evidenceSha,
      Map<String, Object> summary
  ) throws IOException {
    gen.writeStartObject();
    gen.writeStringField("status", "complete".equals(side.status()) ? "partial" : side.status());
    gen.writeFieldName("sources");
    ResearchJson.mapper().writeValue(gen, side.sources().stream().map(BoundSource::toEvaluatorSource).toList());
    gen.writeObjectFieldStart("members");
    gen.writeEndObject();
    List<String> diags = new ArrayList<>(side.diagnostics());
    diags.add("Detailed members stored in companion evidence artifact (" + side.status() + ")");
    gen.writeFieldName("diagnostics");
    ResearchJson.mapper().writeValue(gen, diags);
    gen.writeFieldName("checks");
    ResearchJson.mapper().writeValue(gen, checks);
    gen.writeFieldName("coverage");
    ResearchJson.mapper().writeValue(gen, coverage);
    gen.writeObjectFieldStart("companionEvidence");
    gen.writeStringField("sideStatus", side.status());
    if (side.distinctMemberCount() == null) gen.writeNullField("memberCount");
    else gen.writeNumberField("memberCount", side.distinctMemberCount());
    gen.writeStringField("comparisonStatus", String.valueOf(summary.get("status")));
    gen.writeStringField("fingerprint", String.valueOf(summary.get("fingerprint")));
    writeNullableString(gen, "manifestSha256", manifestSha);
    writeNullableString(gen, "evidenceSha256", evidenceSha);
    gen.writeFieldName("counts");
    Map<String, Object> counts = new LinkedHashMap<>();
    for (String k : List.of("before", "after", "added", "removed", "shared", "labelsChanged", "pathsChanged", "metadataChanged")) {
      counts.put(k, summary.get(k));
    }
    ResearchJson.mapper().writeValue(gen, counts);
    gen.writeFieldName("changeBreakdown");
    ResearchJson.mapper().writeValue(gen, summary.get("changeBreakdown"));
    gen.writeEndObject();
    gen.writeEndObject();
  }

  private static void writeUnavailableLimitSide(
      JsonGenerator gen,
      SideExpansion side,
      Map<String, ConstraintEvaluator.Check> checks,
      String limitMsg
  ) throws IOException {
    gen.writeStartObject();
    gen.writeStringField("status", "unavailable");
    gen.writeFieldName("sources");
    ResearchJson.mapper().writeValue(gen, side.sources().stream().map(BoundSource::toEvaluatorSource).toList());
    gen.writeObjectFieldStart("members");
    gen.writeEndObject();
    List<String> diags = new ArrayList<>(side.diagnostics());
    diags.add(limitMsg);
    gen.writeFieldName("diagnostics");
    ResearchJson.mapper().writeValue(gen, diags);
    Map<String, ConstraintEvaluator.Check> unresolvedChecks = new TreeMap<>();
    for (Map.Entry<String, ConstraintEvaluator.Check> e : checks.entrySet()) {
      unresolvedChecks.put(e.getKey(), new ConstraintEvaluator.Check(
          "unresolved", "See diagnostics", e.getValue().verification()));
    }
    gen.writeFieldName("checks");
    ResearchJson.mapper().writeValue(gen, unresolvedChecks);
    gen.writeNullField("coverage");
    gen.writeEndObject();
  }

  private static void writeNullDifference(JsonGenerator gen, String status) throws IOException {
    gen.writeStartObject();
    gen.writeStringField("status", status);
    gen.writeNullField("added");
    gen.writeNullField("removed");
    gen.writeNullField("shared");
    gen.writeNullField("labelsChanged");
    gen.writeNullField("pathsChanged");
    gen.writeNullField("metadataChanged");
    gen.writeEndObject();
  }

  private static void writeNullableString(JsonGenerator gen, String field, @Nullable String value) throws IOException {
    if (value == null) gen.writeNullField(field);
    else gen.writeStringField(field, value);
  }

  static Map<String, Object> workerIdentity() {
    Map<String, Object> worker = new LinkedHashMap<>();
    worker.put("mainClass", ResearchReplay.class.getName());
    worker.put("engineClass", LargeBranchImpactEngine.class.getName());
    worker.put("engineVersion", ImpactWorkDatabase.ENGINE_VERSION);
    worker.put("schemaVersion", ImpactWorkDatabase.EVIDENCE_SCHEMA_VERSION);
    worker.put("codeSourceSha256", ResearchJson.codeSourceSha256(ResearchReplay.class));
    return worker;
  }

  private static Map<String, Object> buildLimitsMap(ImpactLimits limits) {
    Map<String, Object> limitsMap = new LinkedHashMap<>();
    limitsMap.put("allowLargeOntologies", limits.allowLargeOntologies());
    limitsMap.put("maxMembers", limits.maxMembers());
    limitsMap.put("maxPathDepth", limits.maxPathDepth());
    limitsMap.put("maxTempBytes", limits.maxTempBytes());
    limitsMap.put("timeoutMillis", limits.timeoutMillis());
    limitsMap.put("batchSize", limits.batchSize());
    limitsMap.put("sqliteCacheKib", limits.sqliteCacheKib());
    limitsMap.put("maxCycleWarnings", limits.maxCycleWarnings());
    limitsMap.put("maxWholeOntologyConcepts", limits.maxWholeOntologyConcepts());
    limitsMap.put("effectiveWholeOntologyConceptLimit", limits.effectiveWholeOntologyConceptLimit());
    limitsMap.put("wholeOntologyPageSize", limits.wholeOntologyPageSize());
    limitsMap.put("inlineMemberLimit", limits.inlineMemberLimit());
    return limitsMap;
  }

  private static List<Map<String, Object>> buildSnapshotsList(Map<String, VerifiedSnapshot> verifiedPool) {
    List<Map<String, Object>> snapshots = new ArrayList<>();
    verifiedPool.values().stream()
        .sorted(Comparator.comparing((VerifiedSnapshot v) -> v.info().acronym(), ResearchJson.UTF8_UNSIGNED_ORDER)
            .thenComparing(v -> v.info().versionId(), ResearchJson.UTF8_UNSIGNED_ORDER))
        .forEach(vs -> {
          CatalogStore.SnapshotInfo info = vs.info();
          Map<String, Object> row = new LinkedHashMap<>();
          row.put("acronym", info.acronym());
          row.put("versionId", info.versionId());
          row.put("sqliteSha256", vs.sqliteSha256());
          row.put("sqliteByteSize", vs.sqliteByteSize());
          row.put("sourceFileHash", info.fileHash());
          row.put("declaredVersion", info.declaredVersion());
          row.put("releasedAt", info.releasedAt());
          row.put("ingestedAt", info.ingestedAt());
          if (vs.provenance() != null) {
            row.put("backend", vs.provenance().backend());
            row.put("submissionId", vs.provenance().submissionId());
            row.put("sourceDate", vs.provenance().sourceDate());
          }
          if (vs.identity() != null) {
            Map<String, Object> id = new LinkedHashMap<>();
            id.put("name", vs.identity().name());
            id.put("iri", vs.identity().iri());
            id.put("rawNamespace", vs.identity().rawNamespace());
            row.put("sourceIdentity", id);
          } else {
            row.put("sourceIdentity", null);
          }
          snapshots.add(row);
        });
    return snapshots;
  }

  private static Map<String, Object> buildOrderedSources(SideExpansion beforeSide, @Nullable SideExpansion afterSide) {
    Map<String, Object> ordered = new LinkedHashMap<>();
    ordered.put("before", buildOrderedSourceList(beforeSide.sources()));
    if (afterSide != null) {
      ordered.put("after", buildOrderedSourceList(afterSide.sources()));
    }
    return ordered;
  }

  private static List<Map<String, Object>> buildOrderedSourceList(List<BoundSource> sources) {
    List<Map<String, Object>> list = new ArrayList<>(sources.size());
    for (BoundSource s : sources) {
      Map<String, Object> sm = new LinkedHashMap<>();
      sm.put("sourceId", s.sourceId());
      sm.put("kind", s.kind());
      sm.put("ordinal", s.ordinal());
      sm.put("acronym", s.acronym());
      sm.put("declared", s.declared());
      sm.put("binding", s.binding());
      sm.put("resolved", s.resolved());
      sm.put("target", s.target());
      sm.put("maxDepth", s.maxDepth());
      list.add(sm);
    }
    return list;
  }

  private String computeOrderedInputsSha256(
      Request request,
      @Nullable String catalogSha256,
      @Nullable String obsSha256,
      List<Map<String, Object>> snapshots,
      Map<String, Object> orderedSources
  ) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("constraints", request.constraints());
    payload.put("before", new TreeMap<>(request.before()));
    payload.put("after", request.after() == null ? null : new TreeMap<>(request.after()));
    payload.put("policy", request.policy().name());
    payload.put("upgradePinsFor", request.upgradePinsFor());
    payload.put("allowedAcronyms", allowedAcronyms.stream().sorted(ResearchJson.UTF8_UNSIGNED_ORDER).toList());
    payload.put("probes", request.probes().stream().filter(Objects::nonNull).distinct().sorted(ResearchJson.UTF8_UNSIGNED_ORDER).toList());
    payload.put("catalogSha256", catalogSha256);
    payload.put("observationsSha256", obsSha256);
    payload.put("snapshots", snapshots);
    payload.put("orderedSources", orderedSources);
    return ResearchJson.sha256Hex(ResearchJson.toCanonicalJson(payload));
  }

  private Map<String, Object> buildSummary(
      Request request,
      ImpactLimits limits,
      String fingerprint,
      String overallStatus,
      String inlineMode,
      SideExpansion beforeSide,
      @Nullable SideExpansion afterSide,
      @Nullable DiffCounts diffCounts,
      ProbeEvaluation probeEval,
      ConstraintEvaluator.@Nullable Coverage beforeCoverage,
      ConstraintEvaluator.@Nullable Coverage afterCoverage,
      Map<String, Object> observationImpact
  ) {
    Map<String, Object> summary = new LinkedHashMap<>();
    summary.put("status", overallStatus);
    summary.put("mode", limits.mode());
    summary.put("largeOntologies", limits.allowLargeOntologies());
    summary.put("inlineMode", inlineMode);
    summary.put("before", beforeSide.distinctMemberCount());
    summary.put("after", afterSide == null ? null : afterSide.distinctMemberCount());
    summary.put("added", diffCounts == null ? null : diffCounts.added());
    summary.put("removed", diffCounts == null ? null : diffCounts.removed());
    summary.put("shared", diffCounts == null ? null : diffCounts.shared());
    summary.put("labelsChanged", diffCounts == null ? null : diffCounts.labelsChanged());
    summary.put("pathsChanged", diffCounts == null ? null : diffCounts.pathsChanged());
    summary.put("metadataChanged", diffCounts == null ? null : diffCounts.metadataChanged());
    summary.put("policy", request.policy().name());
    summary.put("fingerprint", fingerprint);
    if (request.scope() != null) summary.put("scope", request.scope());
    if (request.corpus() != null) summary.put("corpus", request.corpus());
    if (request.upgradePinsFor() != null) {
      summary.put("upgradePinsFor", request.upgradePinsFor());
      summary.put("scenario", "simulate floating sources and upgrade exact baseline pins for " + request.upgradePinsFor());
    } else {
      summary.put("scenario", "simulate unpinned and floating sources, preserve declared releases");
    }

    if (diffCounts != null) {
      Map<String, Object> breakdown = new LinkedHashMap<>();
      breakdown.put("removedLostFromVocabulary", diffCounts.removedLostFromVocabulary());
      breakdown.put("removedPresentOutsideBranch", diffCounts.removedPresentOutsideBranch());
      breakdown.put("removedMaskedByAction", diffCounts.removedMaskedByAction());
      breakdown.put("addedNewInVocabulary", diffCounts.addedNewInVocabulary());
      breakdown.put("addedMovedIntoScope", diffCounts.addedMovedIntoScope());
      breakdown.put("addedByMoveAction", diffCounts.addedByMoveAction());
      breakdown.put("sharedRetainedAlternativeSource", diffCounts.sharedRetainedAlternativeSource());
      summary.put("changeBreakdown", breakdown);
    } else {
      summary.put("changeBreakdown", null);
    }

    Map<String, Object> sides = new LinkedHashMap<>();
    sides.put("before", buildSideSummary(beforeSide));
    if (afterSide != null) sides.put("after", buildSideSummary(afterSide));
    summary.put("sides", sides);
    summary.put("defaultCheck", probeEval.defaultCheck());

    if (!request.probes().isEmpty()) {
      Map<String, Object> probesOut = new LinkedHashMap<>();
      probesOut.put("before", probeEval.beforeChecks());
      if (afterSide != null) probesOut.put("after", probeEval.afterChecks());
      summary.put("probes", probesOut);
    }
    if (beforeCoverage != null) {
      Map<String, Object> cov = new LinkedHashMap<>();
      cov.put("before", beforeCoverage);
      if (afterCoverage != null) cov.put("after", afterCoverage);
      summary.put("inlineCoverage", cov);
    }
    summary.put("observations", observationImpact);
    summary.put("epistemicNotice", EPISTEMIC_NOTICE);
    return summary;
  }

  private static Map<String, Object> buildSideSummary(SideExpansion side) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("status", side.status());
    m.put("memberCount", side.distinctMemberCount());
    if (!"complete".equals(side.status())) {
      m.put("observedPartialWitnessCount", side.observedActiveWitnesses());
    }
    List<Map<String, Object>> srcs = new ArrayList<>();
    for (BoundSource s : side.sources()) {
      Map<String, Object> sm = new LinkedHashMap<>();
      sm.put("kind", s.kind());
      sm.put("ordinal", s.ordinal());
      sm.put("acronym", s.acronym());
      sm.put("declared", s.declared());
      sm.put("binding", s.binding());
      sm.put("resolved", s.resolved());
      sm.put("target", s.target());
      sm.put("maxDepth", s.maxDepth());
      srcs.add(sm);
    }
    m.put("sources", srcs);
    m.put("diagnostics", side.diagnostics());
    m.put("problems", side.problems());
    m.put("warnings", side.warnings());
    return m;
  }

  private Map<String, Object> buildManifest(
      Request request,
      String fingerprint,
      String status,
      @Nullable String catalogSha256,
      @Nullable String obsSha256,
      List<Map<String, Object>> snapshots,
      Map<String, Object> orderedSources,
      String orderedInputsSha256,
      Map<String, Object> workerMeta,
      Map<String, String> outputHashes,
      Map<String, Object> invariants,
      ImpactLimits limits,
      Map<String, Object> limitsMap
  ) {
    Map<String, Object> manifest = new LinkedHashMap<>();
    manifest.put("engineVersion", ImpactWorkDatabase.ENGINE_VERSION);
    manifest.put("schemaVersion", ImpactWorkDatabase.EVIDENCE_SCHEMA_VERSION);
    manifest.put("mode", limits.mode());
    manifest.put("worker", workerMeta);
    manifest.put("fingerprint", fingerprint);
    manifest.put("status", status);
    if (request.scope() != null) manifest.put("scope", request.scope());
    if (request.corpus() != null) manifest.put("corpus", request.corpus());

    Map<String, Object> reqMeta = new LinkedHashMap<>();
    reqMeta.put("policy", request.policy().name());
    reqMeta.put("largeOntologies", limits.allowLargeOntologies());
    reqMeta.put("before", new TreeMap<>(request.before()));
    reqMeta.put("after", request.after() == null ? null : new TreeMap<>(request.after()));
    reqMeta.put("upgradePinsFor", request.upgradePinsFor());
    reqMeta.put("allowedAcronyms", allowedAcronyms.stream().sorted(ResearchJson.UTF8_UNSIGNED_ORDER).toList());
    reqMeta.put("probes", request.probes().stream().filter(Objects::nonNull).distinct().sorted(ResearchJson.UTF8_UNSIGNED_ORDER).toList());
    reqMeta.put("constraintsSha256", ResearchJson.sha256Hex(ResearchJson.toCanonicalJson(request.constraints())));
    reqMeta.put("constraints", request.constraints());
    manifest.put("request", reqMeta);

    Map<String, Object> inputs = new LinkedHashMap<>();
    if (catalogSha256 != null) inputs.put("catalogSha256", catalogSha256);
    if (obsSha256 != null) inputs.put("observationsSha256", obsSha256);
    inputs.put("snapshots", snapshots);
    inputs.put("orderedSources", orderedSources);
    inputs.put("orderedInputsSha256", orderedInputsSha256);
    manifest.put("inputs", inputs);
    manifest.put("outputs", outputHashes);
    manifest.put("invariants", invariants);
    manifest.put("limits", limitsMap);
    return manifest;
  }

  public String computeDefinitionFingerprint(Request request) {
    return computeDefinitionFingerprint(request, ImpactLimits.defaults());
  }

  public String computeDefinitionFingerprint(Request request, ImpactLimits limits) {
    Map<String, Object> key = new LinkedHashMap<>();
    key.put("engineVersion", ImpactWorkDatabase.ENGINE_VERSION);
    key.put("schemaVersion", ImpactWorkDatabase.EVIDENCE_SCHEMA_VERSION);
    key.put("mode", limits.mode());
    key.put("allowLargeOntologies", limits.allowLargeOntologies());
    key.put("effectiveLimits", buildLimitsMap(limits));
    key.put("constraints", request.constraints());
    key.put("before", new TreeMap<>(request.before()));
    key.put("after", request.after() == null ? null : new TreeMap<>(request.after()));
    key.put("policy", request.policy().name());
    key.put("upgradePinsFor", request.upgradePinsFor());
    key.put("allowedAcronyms", allowedAcronyms.stream().sorted(ResearchJson.UTF8_UNSIGNED_ORDER).toList());
    key.put("scope", request.scope());
    key.put("corpus", request.corpus());
    return ResearchJson.sha256Hex(ResearchJson.toCanonicalJson(key));
  }

  private static void verifyInputStability(
      @Nullable Path catalogPath,
      @Nullable String catalogShaBefore,
      Map<String, VerifiedSnapshot> verifiedPool,
      @Nullable Path obsFile,
      @Nullable String obsShaBefore
  ) throws IOException {
    if (catalogPath != null && catalogShaBefore != null) {
      if (!Files.isRegularFile(catalogPath) || !catalogShaBefore.equals(ResearchJson.sha256File(catalogPath))) {
        throw new ImpactLimits.OperationalFailureException("Catalog file changed during comparison");
      }
    }
    for (VerifiedSnapshot vs : verifiedPool.values()) {
      if (!Files.isRegularFile(vs.filePath()) || !vs.sqliteSha256().equals(ResearchJson.sha256File(vs.filePath()))) {
        throw new ImpactLimits.OperationalFailureException(
            "Snapshot file changed during comparison: " + vs.info().acronym() + "@" + vs.info().versionId());
      }
    }
    if (obsFile != null && obsShaBefore != null) {
      if (!Files.isRegularFile(obsFile) || !obsShaBefore.equals(ResearchJson.sha256File(obsFile))) {
        throw new ImpactLimits.OperationalFailureException("Observations file changed during comparison");
      }
    }
  }

  private static void requireFreshOutput(@Nullable Path target) {
    if (target != null && (target.getParent() == null || !Files.notExists(target, LinkOption.NOFOLLOW_LINKS))) {
      throw new ImpactLimits.InvalidInputException("Expected an unused output path");
    }
  }

  private static Path resolveStageParent(@Nullable Path targetEvidenceDir, @Nullable Path targetExportPath) {
    if (targetEvidenceDir != null && targetEvidenceDir.getParent() != null) return targetEvidenceDir.getParent();
    if (targetExportPath != null && targetExportPath.getParent() != null) return targetExportPath.getParent();
    return Path.of(System.getProperty("java.io.tmpdir"));
  }

  static void deleteRecursively(@Nullable Path root) {
    if (root == null || !Files.exists(root)) return;
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try { Files.deleteIfExists(p); } catch (IOException ignored) { /* Best-effort cleanup. */ }
      });
    } catch (IOException ignored) { /* Best-effort cleanup. */ }
  }

  private static void incrementWitnessCount(long[] counter, ImpactWorkDatabase work) {
    if (++counter[0] > work.limits().maxMembers()) {
      throw new ExpansionBoundReached(
          "Expansion limit reached: maxMembers (" + work.limits().maxMembers() + ")");
    }
  }

  private static String requiredText(JsonNode entry, String key) {
    String value = entry.path(key).textValue();
    if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing required text: " + key);
    return value;
  }

  private static String extractAcronym(String raw) {
    int slash = raw.lastIndexOf('/');
    return slash < 0 ? raw : raw.substring(slash + 1);
  }

  private static DefaultValueSpec parseDefaultValue(@Nullable JsonNode node) {
    if (node == null || node.isMissingNode() || node.isNull()) {
      return new DefaultValueSpec(false, null, true);
    }
    if (node.isObject()) {
      JsonNode uri = node.get("termUri");
      if (uri != null && uri.isTextual() && !uri.asText().isBlank()) {
        return new DefaultValueSpec(true, uri.asText(), true);
      }
    }
    return new DefaultValueSpec(true, null, false);
  }

  private static boolean hasActiveWitnessByPk(ImpactWorkDatabase work, String side, String iri, int sourceCount)
      throws SQLException {
    if (sourceCount <= 0) return false;
    Long tid = work.lookupTermId(iri);
    if (tid == null) return false;
    try (PreparedStatement ps = work.evidenceConn().prepareStatement(
        "SELECT 1 FROM witness WHERE side = ? AND source_id = ? AND tid = ? AND included = 1 AND masked_by_delete = 0 LIMIT 1")) {
      ps.setString(1, side);
      ps.setLong(3, tid);
      for (int srcId = 0; srcId < sourceCount; srcId++) {
        ps.setInt(2, srcId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) return true;
        }
      }
      return false;
    }
  }

  private static boolean hasActiveWitness(ImpactWorkDatabase work, String side, String iri) throws SQLException {
    Long tid = work.lookupTermId(iri);
    if (tid == null) return false;
    try (PreparedStatement ps = work.evidenceConn().prepareStatement(
        "SELECT 1 FROM witness WHERE side = ? AND tid = ? AND included = 1 AND masked_by_delete = 0 LIMIT 1")) {
      ps.setString(1, side);
      ps.setLong(2, tid);
      try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
    }
  }

  private static @Nullable String lookupActionReason(ImpactWorkDatabase work, String side, String iri) throws SQLException {
    Long tid = work.lookupTermId(iri);
    if (tid == null) return null;
    try (PreparedStatement ps = work.evidenceConn().prepareStatement(
        "SELECT effective_action FROM action_effect WHERE side = ? AND tid = ?")) {
      ps.setString(1, side);
      ps.setLong(2, tid);
      try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
    }
  }

  private static boolean isSourceRoot(ImpactWorkDatabase work, String side, String iri) throws SQLException {
    Long tid = work.lookupTermId(iri);
    if (tid == null) return false;
    try (PreparedStatement ps = work.evidenceConn().prepareStatement(
        "SELECT 1 FROM source_root WHERE side = ? AND tid = ? LIMIT 1")) {
      ps.setString(1, side);
      ps.setLong(2, tid);
      try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
    }
  }

  private static long countDistinctActiveMembers(ImpactWorkDatabase work, String side, int totalSourceSpecs)
      throws SQLException {
    if (totalSourceSpecs <= 0) return 0L;
    String sql = totalSourceSpecs == 1
        ? "SELECT COUNT(*) FROM witness WHERE side = ? AND source_id = 0 AND included = 1 AND masked_by_delete = 0"
        : "SELECT COUNT(DISTINCT tid) FROM witness WHERE side = ? AND included = 1 AND masked_by_delete = 0";
    try (PreparedStatement ps = work.evidenceConn().prepareStatement(sql)) {
      ps.setString(1, side);
      try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : 0L; }
    }
  }

  private static boolean isOnAncestorPath(PreparedStatement parentLookup, long startCid, long targetCid, int guard)
      throws SQLException {
    long cur = startCid;
    while (guard-- > 0) {
      if (cur == targetCid) return true;
      parentLookup.setLong(1, cur);
      try (ResultSet rs = parentLookup.executeQuery()) {
        if (!rs.next()) return false;
        long next = rs.getLong(1);
        if (rs.wasNull()) return false;
        cur = next;
      }
    }
    return false;
  }

  private static boolean closureHas(PreparedStatement closureCheck, long ancestorCid, long descendantCid) throws SQLException {
    closureCheck.setLong(1, ancestorCid);
    closureCheck.setLong(2, descendantCid);
    try (ResultSet rs = closureCheck.executeQuery()) { return rs.next(); }
  }

  private static void recordSourceSpec(
      ImpactWorkDatabase work, String side, BoundSource source, String status,
      @Nullable Long memberCount, @Nullable String sqliteSha256, @Nullable String sourceFileHash
  ) throws SQLException {
    try (PreparedStatement ps = work.evidenceConn().prepareStatement(
        "INSERT OR REPLACE INTO source_spec("
            + "side, source_id, kind, ordinal, acronym, declared, binding, resolved, target, max_depth, "
            + "status, member_count, sqlite_sha256, source_file_hash) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      ps.setString(1, side);
      ps.setInt(2, source.sourceId());
      ps.setString(3, source.kind());
      ps.setInt(4, source.ordinal());
      ps.setString(5, source.acronym());
      ps.setString(6, source.declared());
      ps.setString(7, source.binding().toLowerCase(Locale.ROOT));
      ps.setString(8, source.resolved());
      ps.setString(9, source.target());
      ps.setInt(10, source.maxDepth());
      ps.setString(11, status);
      if (memberCount == null) ps.setNull(12, java.sql.Types.BIGINT);
      else ps.setLong(12, memberCount);
      ps.setString(13, sqliteSha256);
      ps.setString(14, sourceFileHash);
      ps.executeUpdate();
    }
  }

  private static void recordSourceRoot(ImpactWorkDatabase work, String side, int sourceId, long tid, String kind, boolean excludedByPolicy)
      throws SQLException {
    try (PreparedStatement ps = work.evidenceConn().prepareStatement(
        "INSERT OR REPLACE INTO source_root(side, source_id, tid, kind, excluded_by_policy) VALUES (?, ?, ?, ?, ?)")) {
      ps.setString(1, side);
      ps.setInt(2, sourceId);
      ps.setLong(3, tid);
      ps.setString(4, kind);
      ps.setInt(5, excludedByPolicy ? 1 : 0);
      ps.executeUpdate();
    }
  }

  private static void recordDiagnostics(ImpactWorkDatabase work, String side, List<String> warnings, List<String> problems)
      throws SQLException {
    try (PreparedStatement ps = work.evidenceConn().prepareStatement(
        "INSERT OR REPLACE INTO side_diagnostic(side, seq, severity, message) VALUES (?, ?, ?, ?)")) {
      int seq = 0;
      for (String w : warnings) {
        ps.setString(1, side); ps.setInt(2, seq++); ps.setString(3, "warning"); ps.setString(4, w); ps.executeUpdate();
      }
      for (String p : problems) {
        ps.setString(1, side); ps.setInt(2, seq++); ps.setString(3, "problem"); ps.setString(4, p); ps.executeUpdate();
      }
    }
  }

  private static void insertDiffRow(
      PreparedStatement ps, long tid, String membership, String cause,
      boolean labelChanged, boolean pathChanged, boolean metadataChanged, boolean retainedAltSource,
      @Nullable String beforeLabel, @Nullable String afterLabel,
      @Nullable Boolean beforeObsolete, @Nullable Boolean afterObsolete,
      @Nullable String beforeReplacedBy, @Nullable String afterReplacedBy,
      @Nullable String oppositePresenceJson, @Nullable String routeDetailJson
  ) throws SQLException {
    ps.setLong(1, tid);
    ps.setString(2, membership);
    ps.setString(3, cause);
    ps.setInt(4, labelChanged ? 1 : 0);
    ps.setInt(5, pathChanged ? 1 : 0);
    ps.setInt(6, metadataChanged ? 1 : 0);
    ps.setInt(7, retainedAltSource ? 1 : 0);
    ps.setString(8, beforeLabel);
    ps.setString(9, afterLabel);
    if (beforeObsolete == null) ps.setNull(10, java.sql.Types.INTEGER);
    else ps.setInt(10, beforeObsolete ? 1 : 0);
    if (afterObsolete == null) ps.setNull(11, java.sql.Types.INTEGER);
    else ps.setInt(11, afterObsolete ? 1 : 0);
    ps.setString(12, beforeReplacedBy);
    ps.setString(13, afterReplacedBy);
    ps.setString(14, oppositePresenceJson);
    ps.setString(15, routeDetailJson);
    ps.executeUpdate();
  }

  private static void insertCategory(PreparedStatement ps, String category, String iri, long tid) throws SQLException {
    ps.setString(1, category);
    ps.setString(2, iri);
    ps.setLong(3, tid);
    ps.executeUpdate();
  }

  private static void initObsScratchTables(Connection sc) throws SQLException {
    try (Statement st = sc.createStatement()) {
      for (String t : List.of("obs_slots", "obs_field_occ", "obs_rec_cat", "obs_global_rec", "obs_code_agg", "obs_code_rec", "obs_alt_source_rec")) {
        st.executeUpdate("DROP TABLE IF EXISTS " + t);
      }
      st.executeUpdate("CREATE TABLE obs_slots(record_key TEXT NOT NULL, field_key TEXT NOT NULL, parent_context TEXT NOT NULL, ordinal INTEGER NOT NULL, PRIMARY KEY(record_key, field_key, parent_context, ordinal)) WITHOUT ROWID");
      st.executeUpdate("CREATE TABLE obs_field_occ(field_key TEXT NOT NULL, state TEXT NOT NULL, occurrences INTEGER NOT NULL, PRIMARY KEY(field_key, state)) WITHOUT ROWID");
      st.executeUpdate("CREATE TABLE obs_rec_cat(field_key TEXT NOT NULL, record_key TEXT NOT NULL, state TEXT NOT NULL, PRIMARY KEY(field_key, record_key, state)) WITHOUT ROWID");
      st.executeUpdate("CREATE TABLE obs_global_rec(record_key TEXT NOT NULL, state TEXT NOT NULL, PRIMARY KEY(record_key, state)) WITHOUT ROWID");
      st.executeUpdate("CREATE TABLE obs_code_agg(field_key TEXT NOT NULL, iri TEXT NOT NULL, state TEXT NOT NULL, occurrences INTEGER NOT NULL, PRIMARY KEY(field_key, iri, state)) WITHOUT ROWID");
      st.executeUpdate("CREATE TABLE obs_code_rec(field_key TEXT NOT NULL, iri TEXT NOT NULL, state TEXT NOT NULL, record_key TEXT NOT NULL, PRIMARY KEY(field_key, iri, state, record_key)) WITHOUT ROWID");
      st.executeUpdate("CREATE TABLE obs_alt_source_rec(record_key TEXT PRIMARY KEY) WITHOUT ROWID");
    }
    sc.commit();
  }

  private static Map<String, Long> queryLongMap(Connection sc, String sql) throws SQLException {
    Map<String, Long> out = new TreeMap<>();
    try (Statement st = sc.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) out.put(rs.getString(1), rs.getLong(2));
    }
    return out;
  }

  private static Map<String, Long> queryLongMapPs(PreparedStatement ps, String param) throws SQLException {
    Map<String, Long> out = new TreeMap<>();
    ps.setString(1, param);
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) out.put(rs.getString(1), rs.getLong(2));
    }
    return out;
  }

  private static long queryLong(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static long queryLongPs(PreparedStatement ps) throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }
}
