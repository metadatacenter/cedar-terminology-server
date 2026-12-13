package org.metadatacenter.terms.search;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.PickerTelemetryStore.SelectionEvent;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;

/**
 * Request body for {@code POST /search/selections}: one shadow-logged ontology/term pick together with
 * its shown position so future ranking calibration can adjust for position bias. Carries no PII.
 *
 * <p>Uses the same field vocabulary as {@link SearchRequest} and {@link SearchResponse}:
 * {@code sourceAcronym}, {@code authority}, {@code termIri}, and 0-based {@code offset}.
 */
@JsonIgnoreProperties(ignoreUnknown = false)
@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public record SelectionEventRequest(
    @Schema(description = "Search query text (trimmed and lowercased on storage; max 256 characters).",
        requiredMode = Schema.RequiredMode.REQUIRED)
    String query,
    @Schema(description = "Picker surface where the selection occurred.",
        allowableValues = {"termFold", "branchFold", "ontologyTab", "narrowingPanel"},
        requiredMode = Schema.RequiredMode.REQUIRED)
    String surface,
    @Schema(description = "Ingestion repository authority if known (e.g. bioportal, obofoundry).")
    @Nullable String authority,
    @Schema(description = "Selected ontology source acronym.", requiredMode = Schema.RequiredMode.REQUIRED)
    String sourceAcronym,
    @Schema(description = "Selected term or branch IRI when applicable.")
    @Nullable String termIri,
    @Schema(description = "Whether the ontology defines the term IRI natively; computed server-side when omitted.")
    @Nullable Boolean isDefining,
    @Schema(description = "Zero-based display position inside the fold or ontology list.", minimum = "0",
        requiredMode = Schema.RequiredMode.REQUIRED)
    Integer shownRank,
    @Schema(description = "Total rows in the fold or visible candidate list (>= 1).", minimum = "1",
        requiredMode = Schema.RequiredMode.REQUIRED)
    Integer foldSize,
    @Schema(description = "Zero-based search result offset of the window where the item appeared. Defaults to 0.",
        minimum = "0", defaultValue = "0")
    @Nullable Integer offset,
    @Schema(description = "True when the search was pre-narrowed to specific sources. Defaults to false.",
        defaultValue = "false")
    @Nullable Boolean narrowed,
    @Schema(description = "Ranking formula version active when rendered; filled server-side when omitted.")
    @Nullable String formulaVersion,
    @Schema(description = "Optional ephemeral per-picker-instance UUID for deduplicating repeated clicks (no user identity).")
    @Nullable String sessionId) {

  public static final Set<String> VALID_SURFACES = Set.of(
      "termFold", "branchFold", "ontologyTab", "narrowingPanel");

  private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC);

  public SelectionEvent toValidatedEvent(Instant nowUtc, @Nullable Boolean serverDefining,
      @Nullable String serverFormulaVersion) {
    if (query == null) {
      throw new VersionAwareSearchService.BadSearchRequestException("query is required.");
    }
    if (surface == null || !VALID_SURFACES.contains(surface)) {
      throw new VersionAwareSearchService.BadSearchRequestException(
          "surface must be one of termFold, branchFold, ontologyTab, narrowingPanel.");
    }
    if (sourceAcronym == null || sourceAcronym.isBlank()) {
      throw new VersionAwareSearchService.BadSearchRequestException("sourceAcronym is required.");
    }
    if (shownRank == null || shownRank < 0) {
      throw new VersionAwareSearchService.BadSearchRequestException("shownRank must be >= 0.");
    }
    if (foldSize == null || foldSize < 1) {
      throw new VersionAwareSearchService.BadSearchRequestException("foldSize must be >= 1.");
    }
    int resolvedOffset = offset == null ? 0 : offset;
    if (resolvedOffset < 0) {
      throw new VersionAwareSearchService.BadSearchRequestException("offset must be >= 0.");
    }

    String cleanQuery = truncate(query.trim().toLowerCase(Locale.ROOT), 256);
    String cleanAcronym = truncate(sourceAcronym.trim(), 128);
    String cleanAuthority = blankToNull(truncateNullable(authority, 64));
    String cleanIri = blankToNull(truncateNullable(termIri, 1024));
    String cleanSession = blankToNull(truncateNullable(sessionId, 64));
    String cleanFormula = blankToNull(truncateNullable(
        formulaVersion != null && !formulaVersion.isBlank() ? formulaVersion : serverFormulaVersion, 64));
    Boolean effectiveDefining = isDefining != null ? isDefining : serverDefining;

    return new SelectionEvent(
        nowUtc.toString(),
        PERIOD_FMT.format(nowUtc),
        cleanQuery,
        surface,
        cleanAuthority,
        cleanAcronym,
        cleanIri,
        effectiveDefining,
        shownRank,
        foldSize,
        resolvedOffset,
        Boolean.TRUE.equals(narrowed),
        cleanFormula,
        cleanSession);
  }

  private static String truncate(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
  }

  private static @Nullable String truncateNullable(@Nullable String s, int max) {
    if (s == null) return null;
    String t = s.trim();
    return t.length() <= max ? t : t.substring(0, max);
  }

  private static @Nullable String blankToNull(@Nullable String s) {
    return (s == null || s.isBlank()) ? null : s;
  }
}
