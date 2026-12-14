package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.ServingContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Immutable manifest records binding a partitioned build job and every private shard artifact to
 * the exact serving context, visibility allowlist, input digest, normalization rules, ranking
 * configuration, bounds, partition plan, and compiler version.
 */
final class PartitionedJobManifest {

  static final String JOB_MANIFEST_FILE = "job-manifest.json";
  static final String WRITER_LOCK_FILE = "writer.lock";
  static final String KEYS_DIR = "keys";
  static final String SHARDS_DIR = "shards";
  static final String SPILL_DIR = "spill";

  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

  private static final DefaultPrettyPrinter CANONICAL_PRINTER = new DefaultPrettyPrinter()
      .withObjectIndenter(new DefaultIndenter("  ", "\n"));

  private PartitionedJobManifest() {}

  /** Deterministic partition range descriptor with key-list digest. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  record PartitionDescriptor(
      int partitionIndex,
      int globalStartIndex,
      int globalEndIndex,
      int keyCount,
      String firstKey,
      String lastKey,
      String keysFile,
      String keysSha256) {}

  /** Full logical and storage binding shared by the job manifest and every committed shard. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  record JobBinding(
      int jobManifestSchemaVersion,
      int compilerVersion,
      int schemaVersion,
      String format,
      int semanticsVersion,
      String normalizationVersion,
      String allowedOntologiesDigest,
      String inputListSha256,
      int rawLines,
      int blankLines,
      int duplicateInputs,
      int excludedInvalid,
      int uniqueQueryCount,
      int partitionCount,
      String partitionPlanDigest,
      BuildBounds bounds,
      ServingContext servingContext,
      String jobDigest) {}

  /** Job checkpoint manifest persisted under {@code <workDir>/job-manifest.json}. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  record JobManifest(
      JobBinding binding,
      List<PartitionDescriptor> partitions) {}

  /** Per-shard work and avoidance telemetry persisted in each shard manifest for resume accuracy. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  record ShardWorkStats(
      long directIndexSearchCalls,
      long candidateCaptureQueries,
      long fallbackReferenceCalls,
      long avoidedWindow10Calls,
      long avoidedCaseVariantCalls,
      long avoidedEmptyPrefixCalls,
      long avoidedPrefixSubsetCalls,
      long diskSpilledGroupings,
      long candidateStackSpills,
      long peakWorkingBytes) {}

  /** Committed shard manifest persisted alongside {@code shard-XXXXX.sqlite}. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  record ShardManifest(
      int shardSchemaVersion,
      int compilerVersion,
      String jobDigest,
      String contextDigest,
      String allowedOntologiesDigest,
      String inputListSha256,
      String normalizationVersion,
      RankingConfig rankingConfig,
      BuildBounds bounds,
      int partitionIndex,
      int partitionCount,
      int globalStartIndex,
      int globalEndIndex,
      int keyCount,
      String firstKey,
      String lastKey,
      String keysSha256,
      String shardFile,
      long shardBytes,
      String shardSha256,
      String shardPayloadDigest,
      int evaluatedQueries,
      int candidateReadyQueries,
      int unsupportedQueries,
      ShardWorkStats workStats) {}

  static String normalizationVersion(BuildBounds bounds) {
    return "trim-utf16-v1;min=" + GroupedSuggestionsContract.MIN_QUERY_LENGTH
        + ";max=" + bounds.maxQueryLength();
  }

  static String digestAllowedOntologies(Set<String> allowedOntologies) {
    MessageDigest md = ServingContextFingerprint.sha256();
    TreeSet<String> sorted = new TreeSet<>(allowedOntologies);
    ServingContextFingerprint.updateField(md, Integer.toString(sorted.size()));
    for (String acronym : sorted) {
      ServingContextFingerprint.updateField(md, acronym);
    }
    return ServingContextFingerprint.hex(md);
  }

  static String digestPartitionPlan(List<PartitionDescriptor> partitions) {
    MessageDigest md = ServingContextFingerprint.sha256();
    ServingContextFingerprint.updateField(md, Integer.toString(partitions.size()));
    for (PartitionDescriptor p : partitions) {
      ServingContextFingerprint.updateField(md, Integer.toString(p.partitionIndex()));
      ServingContextFingerprint.updateField(md, Integer.toString(p.globalStartIndex()));
      ServingContextFingerprint.updateField(md, Integer.toString(p.globalEndIndex()));
      ServingContextFingerprint.updateField(md, Integer.toString(p.keyCount()));
      ServingContextFingerprint.updateField(md, p.firstKey());
      ServingContextFingerprint.updateField(md, p.lastKey());
      ServingContextFingerprint.updateField(md, p.keysFile());
      ServingContextFingerprint.updateField(md, p.keysSha256());
    }
    return ServingContextFingerprint.hex(md);
  }

  static JobBinding createJobBinding(ServingContext servingContext,
                                     Set<String> allowedOntologies,
                                     ExternalQueryPlanner.PlanSummary plan,
                                     BuildBounds bounds) {
    String normVersion = normalizationVersion(bounds);
    String allowedDigest = digestAllowedOntologies(allowedOntologies);
    String planDigest = digestPartitionPlan(plan.partitions());
    String jobDigest = computeJobDigest(
        PartitionedSuggestionsConfig.JOB_MANIFEST_SCHEMA_VERSION,
        PartitionedSuggestionsConfig.COMPILER_VERSION,
        GroupedSuggestionsContract.SCHEMA_VERSION,
        GroupedSuggestionsContract.FORMAT,
        GroupedSuggestionsContract.SEMANTICS_VERSION,
        normVersion,
        allowedDigest,
        plan.inputListSha256(),
        plan.rawLines(),
        plan.blankLines(),
        plan.duplicateInputs(),
        plan.excludedInvalid(),
        plan.uniqueQueryCount(),
        plan.partitions().size(),
        planDigest,
        bounds,
        servingContext);
    return new JobBinding(
        PartitionedSuggestionsConfig.JOB_MANIFEST_SCHEMA_VERSION,
        PartitionedSuggestionsConfig.COMPILER_VERSION,
        GroupedSuggestionsContract.SCHEMA_VERSION,
        GroupedSuggestionsContract.FORMAT,
        GroupedSuggestionsContract.SEMANTICS_VERSION,
        normVersion,
        allowedDigest,
        plan.inputListSha256(),
        plan.rawLines(),
        plan.blankLines(),
        plan.duplicateInputs(),
        plan.excludedInvalid(),
        plan.uniqueQueryCount(),
        plan.partitions().size(),
        planDigest,
        bounds,
        servingContext,
        jobDigest);
  }

  static String computeJobDigest(int jobManifestSchemaVersion,
                                 int compilerVersion,
                                 int schemaVersion,
                                 String format,
                                 int semanticsVersion,
                                 String normalizationVersion,
                                 String allowedOntologiesDigest,
                                 String inputListSha256,
                                 int rawLines,
                                 int blankLines,
                                 int duplicateInputs,
                                 int excludedInvalid,
                                 int uniqueQueryCount,
                                 int partitionCount,
                                 String partitionPlanDigest,
                                 BuildBounds bounds,
                                 ServingContext servingContext) {
    MessageDigest md = ServingContextFingerprint.sha256();
    ServingContextFingerprint.updateField(md, Integer.toString(jobManifestSchemaVersion));
    ServingContextFingerprint.updateField(md, Integer.toString(compilerVersion));
    ServingContextFingerprint.updateField(md, Integer.toString(schemaVersion));
    ServingContextFingerprint.updateField(md, format);
    ServingContextFingerprint.updateField(md, Integer.toString(semanticsVersion));
    ServingContextFingerprint.updateField(md, normalizationVersion);
    ServingContextFingerprint.updateField(md, allowedOntologiesDigest);
    ServingContextFingerprint.updateField(md, inputListSha256);
    ServingContextFingerprint.updateField(md, Integer.toString(rawLines));
    ServingContextFingerprint.updateField(md, Integer.toString(blankLines));
    ServingContextFingerprint.updateField(md, Integer.toString(duplicateInputs));
    ServingContextFingerprint.updateField(md, Integer.toString(excludedInvalid));
    ServingContextFingerprint.updateField(md, Integer.toString(uniqueQueryCount));
    ServingContextFingerprint.updateField(md, Integer.toString(partitionCount));
    ServingContextFingerprint.updateField(md, partitionPlanDigest);
    ServingContextFingerprint.updateField(md, bounds.toString());
    ServingContextFingerprint.updateField(md, servingContext.contextDigest());
    ServingContextFingerprint.updateField(md, servingContext.rankingConfig().toString());
    ServingContextFingerprint.updateField(md, servingContext.servedReleasesDigest());
    ServingContextFingerprint.updateField(md, servingContext.indexInventoryDigest());
    return ServingContextFingerprint.hex(md);
  }

  static String partitionKeysFileName(int partitionIndex) {
    return String.format(java.util.Locale.ROOT, "part-%05d.keys", partitionIndex);
  }

  static String shardSqliteFileName(int partitionIndex) {
    return String.format(java.util.Locale.ROOT, "shard-%05d.sqlite", partitionIndex);
  }

  static String shardManifestFileName(int partitionIndex) {
    return String.format(java.util.Locale.ROOT, "shard-%05d.manifest.json", partitionIndex);
  }

  static byte[] toCanonicalJson(Object value) throws IOException {
    return (JSON.writer(CANONICAL_PRINTER).writeValueAsString(value) + "\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  static JobManifest readJobManifest(byte[] bytes) throws IOException {
    return JSON.readValue(bytes, JobManifest.class);
  }

  static ShardManifest readShardManifest(byte[] bytes) throws IOException {
    return JSON.readValue(bytes, ShardManifest.class);
  }
}
