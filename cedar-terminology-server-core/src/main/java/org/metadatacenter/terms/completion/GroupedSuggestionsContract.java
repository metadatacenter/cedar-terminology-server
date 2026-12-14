package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.paging.PageLimits;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.VersionAwareSearchService;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shared constants, manifest records, and strict HTTP wire contracts for opt-in grouped search
 * completion suggestions.
 *
 * <p>Suggestions are explicitly provisional and never fabricate complete {@code POST /search}
 * responses, facet counts, pagination links, or final selections.
 */
public final class GroupedSuggestionsContract {

  public static final int SCHEMA_VERSION = 1;
  public static final String FORMAT = "cedar.terminology.grouped-suggestions.v1";
  public static final int SEMANTICS_VERSION = 2;
  public static final String RESPONSE_MODE = "provisionalGroupedSuggestions";

  public static final String ARTIFACT_FILE = "suggestions.sqlite";
  public static final String MANIFEST_FILE = "manifest.json";
  public static final String CURRENT_POINTER_FILE = "CURRENT";
  public static final String GENERATIONS_DIR = "generations";
  public static final String STAGING_DIR = ".staging";

  public static final int MIN_QUERY_LENGTH = 2;
  public static final int MAX_QUERY_LENGTH = 500;
  public static final int LIMIT_SMALL = 10;
  public static final int LIMIT_LARGE = 25;
  public static final List<Integer> ALLOWED_LIMITS = List.of(LIMIT_SMALL, LIMIT_LARGE);
  public static final Set<Integer> ALLOWED_LIMIT_SET = Set.of(LIMIT_SMALL, LIMIT_LARGE);
  public static final int MAX_GROUP_DEPTH = LIMIT_LARGE;
  public static final List<String> SUPPORTED_TYPES = List.of(SearchRequest.TYPE_CLASS, SearchRequest.TYPE_BRANCH);

  public static final String STATUS_READY = "READY";
  public static final String STATUS_UNSUPPORTED = "UNSUPPORTED";
  public static final String REASON_GROUP_MEMBER_LIMIT = "GROUP_MEMBER_LIMIT";
  public static final String REASON_GROUP_BYTE_LIMIT = "GROUP_BYTE_LIMIT";
  public static final String REASON_QUERY_BUDGET_LIMIT = "QUERY_BUDGET_LIMIT";
  public static final String REASON_STORAGE_BUDGET_LIMIT = "STORAGE_BUDGET_LIMIT";

  private static final Pattern SAFE_GENERATION_ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

  private GroupedSuggestionsContract() {}

  /**
   * ASCII-only lowercasing mirroring SQLite {@code LOWER(pref_label)} in {@code SearchIndexStore}.
   * Preserves distinct non-ASCII case folds rather than silently merging them.
   */
  public static String labelKey(String label) {
    StringBuilder out = new StringBuilder(label.length());
    for (int i = 0; i < label.length(); i++) {
      char ch = label.charAt(i);
      out.append(ch >= 'A' && ch <= 'Z' ? (char) (ch + 32) : ch);
    }
    return out.toString();
  }

  /** Rejects path separators, parent-directory references, and control characters in generation IDs. */
  public static boolean isSafeGenerationId(@Nullable String id) {
    if (id == null || !SAFE_GENERATION_ID.matcher(id).matches()) {
      return false;
    }
    return !id.equals(".") && !id.equals("..") && !id.contains("..");
  }

  /** Relevant ranking parameters that affect intra-group order in {@link VersionAwareSearchService}. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  public record RankingConfig(
      boolean rankingEnabled,
      boolean definitionBeforePrior,
      double definitionBonus,
      double branchDefinitionBonus,
      double branchBreadthBonus) {

    public RankingConfig {
      definitionBonus = sanitizeBonus(definitionBonus);
      branchDefinitionBonus = sanitizeBonus(branchDefinitionBonus);
      branchBreadthBonus = sanitizeBonus(branchBreadthBonus);
    }

    public static RankingConfig defaults() {
      return new RankingConfig(
          true,
          false,
          VersionAwareSearchService.DEFAULT_DEFINITION_BONUS,
          VersionAwareSearchService.DEFAULT_BRANCH_DEFINITION_BONUS,
          VersionAwareSearchService.DEFAULT_BRANCH_BREADTH_BONUS);
    }

    private static double sanitizeBonus(double value) {
      if (!Double.isFinite(value)) {
        throw new IllegalArgumentException("Ranking bonus must be finite: " + value);
      }
      double clamped = Math.max(0.0, value);
      return clamped == 0.0 ? 0.0 : clamped;
    }
  }

  /** Explicit build-time resource, storage, and work bounds recorded in the versioned manifest. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  public record BuildBounds(
      int maxInputs,
      int maxQueryLength,
      int maxMembersPerGroup,
      int maxGroupBytes,
      int maxTotalMembersPerQuery,
      int maxQueryBytes,
      long maxTotalPayloadBytes,
      long maxWorkMillis) {

    public static final int DEFAULT_MAX_INPUTS = 10_000;
    public static final int HARD_MAX_INPUTS = 50_000;
    public static final int DEFAULT_MAX_MEMBERS_PER_GROUP = 256;
    public static final int HARD_MAX_MEMBERS_PER_GROUP = 4_096;
    public static final int DEFAULT_MAX_GROUP_BYTES = 256 * 1024;
    public static final int DEFAULT_MAX_TOTAL_MEMBERS_PER_QUERY = 2_000;
    public static final int DEFAULT_MAX_QUERY_BYTES = 1024 * 1024;
    public static final long DEFAULT_MAX_TOTAL_PAYLOAD_BYTES = 256L * 1024L * 1024L;
    public static final long DEFAULT_MAX_WORK_MILLIS = 0L;

    public BuildBounds {
      if (maxInputs < 1 || maxInputs > HARD_MAX_INPUTS) {
        throw new IllegalArgumentException("maxInputs must be between 1 and " + HARD_MAX_INPUTS);
      }
      if (maxQueryLength < MIN_QUERY_LENGTH || maxQueryLength > MAX_QUERY_LENGTH) {
        throw new IllegalArgumentException(
            "maxQueryLength must be between " + MIN_QUERY_LENGTH + " and " + MAX_QUERY_LENGTH);
      }
      if (maxMembersPerGroup < 1 || maxMembersPerGroup > HARD_MAX_MEMBERS_PER_GROUP) {
        throw new IllegalArgumentException(
            "maxMembersPerGroup must be between 1 and " + HARD_MAX_MEMBERS_PER_GROUP);
      }
      if (maxGroupBytes < 256 || maxGroupBytes > 16 * 1024 * 1024) {
        throw new IllegalArgumentException("maxGroupBytes out of range: " + maxGroupBytes);
      }
      if (maxTotalMembersPerQuery < maxMembersPerGroup) {
        throw new IllegalArgumentException("maxTotalMembersPerQuery must be >= maxMembersPerGroup");
      }
      if (maxQueryBytes < maxGroupBytes) {
        throw new IllegalArgumentException("maxQueryBytes must be >= maxGroupBytes");
      }
      if (maxTotalPayloadBytes < maxGroupBytes) {
        throw new IllegalArgumentException("maxTotalPayloadBytes must be >= maxGroupBytes");
      }
      if (maxWorkMillis < 0) {
        throw new IllegalArgumentException("maxWorkMillis must be >= 0");
      }
    }

    public static BuildBounds defaults() {
      return new BuildBounds(
          DEFAULT_MAX_INPUTS,
          MAX_QUERY_LENGTH,
          DEFAULT_MAX_MEMBERS_PER_GROUP,
          DEFAULT_MAX_GROUP_BYTES,
          DEFAULT_MAX_TOTAL_MEMBERS_PER_QUERY,
          DEFAULT_MAX_QUERY_BYTES,
          DEFAULT_MAX_TOTAL_PAYLOAD_BYTES,
          DEFAULT_MAX_WORK_MILLIS);
    }
  }

  /** Coverage and exclusion counters recorded for every build. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  public record BuildCounters(
      int rawLines,
      int blankLines,
      int duplicateInputs,
      int excludedInvalid,
      int evaluatedQueries,
      int materializedQueries,
      int emptyMaterializedQueries,
      int unsupportedQueries,
      int unsupportedOversizedGroup,
      int unsupportedQueryBudget,
      int unsupportedStorageBudget,
      long totalClassGroups,
      long totalBranchGroups,
      long totalMembers) {}

  /**
   * SQLite file-header change counters (offsets 16, 24, 28, 40, 92 in the documented SQLite 3
   * database header) paired with file length. Changes on every committed rollback-journal write
   * even when file size and mtime collide.
   */
  @JsonIgnoreProperties(ignoreUnknown = false)
  public record SqliteHeaderToken(
      long fileChangeCounter,
      long pageCount,
      long schemaCookie,
      long versionValidFor,
      int pageSize,
      long fileSize) {}

  /** Exact logical and storage generation context that a built completion artifact is bound to. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  public record ServingContext(
      String contextDigest,
      int semanticsVersion,
      RankingConfig rankingConfig,
      String rankingDataDigest,
      @Nullable String rankingFormulaVersion,
      @Nullable String rankingComputedAt,
      int servedReleaseCount,
      String servedReleasesDigest,
      int indexOntologyCount,
      long indexTermCount,
      boolean indexMaintainsLabelOrder,
      String indexInventoryDigest,
      SqliteHeaderToken catalogHeaderToken,
      SqliteHeaderToken indexHeaderToken) {}

  /** Versioned, reproducible generation manifest published alongside {@code suggestions.sqlite}. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  public record Manifest(
      int schemaVersion,
      String format,
      String generationId,
      String artifactFile,
      long artifactBytes,
      String artifactSha256,
      String payloadDigest,
      String inputListSha256,
      List<Integer> allowedLimits,
      int maxGroupDepth,
      BuildBounds bounds,
      BuildCounters counters,
      ServingContext servingContext) {}

  /** One ordered member inside a grouped suggestion fold, bound to its exact local release. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  @JsonIgnoreProperties(ignoreUnknown = false)
  @Schema(description = "One ordered suggestion member bound to its exact local source release.")
  public record SuggestionMember(
      @Schema(description = "Constraint kind: class or branch.", allowableValues = {"class", "branch"},
          requiredMode = Schema.RequiredMode.REQUIRED)
      String type,
      @Schema(description = "Source addressing system (for example bioportal or agroportal).",
          requiredMode = Schema.RequiredMode.REQUIRED)
      String sourceSystem,
      @Schema(description = "Source ontology acronym.", requiredMode = Schema.RequiredMode.REQUIRED)
      String sourceAcronym,
      @Schema(description = "Ingestion authority that supplied the release bytes, when recorded.")
      @Nullable String authority,
      @Schema(description = "Exact local snapshot content-hash version ID that answered this member.",
          requiredMode = Schema.RequiredMode.REQUIRED)
      String versionId,
      @Schema(description = "Release effective date (YYYY-MM-DD) recorded in the catalog.")
      @Nullable String effectiveDate,
      @Schema(description = "Source-declared version label, when recorded.")
      @Nullable String declaredVersion,
      @Schema(description = "True when a later extraction of the same source bytes exists.")
      @Nullable Boolean superseded,
      @Schema(description = "Exact raw term or branch base IRI.", requiredMode = Schema.RequiredMode.REQUIRED)
      String termIri,
      @Schema(description = "Served preferred label.", requiredMode = Schema.RequiredMode.REQUIRED)
      String termLabel,
      @Schema(description = "Match evidence kind: identifier, termLabel, or synonym.",
          allowableValues = {"identifier", "termLabel", "synonym"},
          requiredMode = Schema.RequiredMode.REQUIRED)
      String matchType,
      @Schema(description = "Matched synonyms or alternate labels when the served preferred label did not directly explain the match.")
      @Nullable List<SearchResponse.MatchedLabel> matchedLabels,
      @Schema(description = "Whether the concept is marked obsolete in its release.",
          requiredMode = Schema.RequiredMode.REQUIRED)
      boolean obsolete,
      @Schema(description = "True when the term IRI is known to be imported from another ontology; absent when native or unknown.")
      @Nullable Boolean imported,
      @Schema(description = "Whether the concept has descendants in its release.",
          requiredMode = Schema.RequiredMode.REQUIRED)
      boolean hasChildren,
      @Schema(description = "Descendant count in the indexed release.",
          requiredMode = Schema.RequiredMode.REQUIRED)
      int descendantCount) {}

  /** One ordered label group with complete, untruncated membership. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  @JsonIgnoreProperties(ignoreUnknown = false)
  @Schema(description = "One ordered folded label group containing complete member entries.")
  public record SuggestionGroup(
      @Schema(description = "ASCII-folded preferred label key grouping equivalent labels.",
          requiredMode = Schema.RequiredMode.REQUIRED)
      String labelKey,
      @Schema(description = "Complete ordered members of this label group.",
          requiredMode = Schema.RequiredMode.REQUIRED)
      List<SuggestionMember> members) {}

  /**
   * Wire model for {@code POST /search/suggestions}. Uses the same vocabulary as
   * {@link SearchRequest} and rejects unknown properties.
   */
  @JsonIgnoreProperties(ignoreUnknown = false)
  @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
      description = "Strictly validated first-page grouped suggestion request for class and branch "
          + "suggestions at 10 or 25 groups without scope, pins, version history, alternate order, or locale.")
  public record SearchSuggestionsRequest(
      @Schema(description = "Exact literal query string (at least 2 non-whitespace characters, at most 500).",
          requiredMode = Schema.RequiredMode.REQUIRED)
      String query,
      @Schema(description = "Requested constraint types. Only the exact pair [\"class\", \"branch\"] "
          + "(in either order) is supported for fast suggestions; other valid values return 204.")
      @Nullable List<String> types,
      @Schema(description = "Optional source scopes or version pins. Any non-empty list is unsupported "
          + "and returns 204 so restricted requests are never widened.")
      @Nullable List<SearchRequest.SourceSelector> sources,
      @Schema(description = "Optional display locale. Any locale is unsupported and returns 204.")
      @Nullable String lang,
      @Schema(description = "Whether to include version history. True is unsupported and returns 204.")
      @Nullable Boolean includeVersions,
      @Schema(description = "Optional ontology ordering. Any explicit order is unsupported and returns 204.")
      @Nullable String ontologyOrder,
      @Schema(description = "Maximum group window size. Only 10 or 25 is supported for fast suggestions; "
          + "other values in 1.." + PageLimits.MAX_LIMIT + " return 204.",
          minimum = "1", maximum = "500")
      @Nullable Integer limit,
      @Schema(description = "Zero-based group offset. Only 0 (or omitted) is supported; positive offsets return 204.",
          minimum = "0", defaultValue = "0")
      @Nullable Integer offset) {}

  /**
   * Provisional grouped suggestion response returned by {@code POST /search/suggestions} on a
   * verified hit. Deliberately omits facet counts, links, pagination envelopes, and final selection state.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  @JsonIgnoreProperties(ignoreUnknown = false)
  @Schema(description = "Provisional grouped class and branch suggestions served from a verified immutable "
      + "offline generation. Omits facet counts, links, pagination envelopes, and final selection state.")
  public record SearchSuggestionsResponse(
      @Schema(description = "Always true: identifies these results as provisional suggestions rather than a full /search response.",
          requiredMode = Schema.RequiredMode.REQUIRED)
      boolean provisional,
      @Schema(description = "Response discriminator identifying provisional grouped suggestions.",
          requiredMode = Schema.RequiredMode.REQUIRED)
      String mode,
      @Schema(description = "Immutable content-addressed generation identifier that answered this request.",
          requiredMode = Schema.RequiredMode.REQUIRED)
      String generationId,
      @Schema(description = "Trimmed literal query string that matched.",
          requiredMode = Schema.RequiredMode.REQUIRED)
      String query,
      @Schema(description = "Requested group window (10 or 25).", allowableValues = {"10", "25"},
          requiredMode = Schema.RequiredMode.REQUIRED)
      int limit,
      @Schema(description = "Ordered class suggestion groups (at most limit groups, with complete group membership).",
          requiredMode = Schema.RequiredMode.REQUIRED)
      List<SuggestionGroup> classes,
      @Schema(description = "Ordered branch suggestion groups (at most limit groups, independently ranked and branch-eligible).",
          requiredMode = Schema.RequiredMode.REQUIRED)
      List<SuggestionGroup> branches) {}
}
