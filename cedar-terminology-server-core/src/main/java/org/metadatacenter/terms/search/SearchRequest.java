package org.metadatacenter.terms.search;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.media.Schema;
import org.metadatacenter.terms.paging.PageLimits;
import org.metadatacenter.terms.paging.QueryLimits;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The body of {@code POST /search}: a query, the constraint types to answer, and the sources to
 * search with the version each is searched at.
 *
 * Keys are the versioned value-constraint specification's, so a result can become a constraint
 * entry without translation. The design, including what a response carries, is in
 * {@code cedar-development/ops/VERSIONING-ROADMAP.md}, "The Search API".
 */
@JsonIgnoreProperties(ignoreUnknown = false)
@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public record SearchRequest(
    @Schema(description = "Text to match. Empty or omitted browses explicitly named sources using the snapshot "
        + "pagination contract, whether or not their current release is indexed. Empty corpus-wide searches are refused. "
        + "A query longer than " + QueryLimits.MAX_QUERY_LENGTH + " characters is refused with 400. When a release's "
        + "snapshot answers, a query of more than " + QueryLimits.MAX_MATCHED_WORDS + " words matches only names that "
        + "hold it as typed.",
        maxLength = QueryLimits.MAX_QUERY_LENGTH)
    String query,
    @Nullable List<String> types,
    @Nullable List<SourceSelector> sources,
    @Nullable String lang,
    @Nullable Boolean includeVersions,
    /**
     * How to order the ontology results: {@code relevance} (the default) or {@code matches}.
     *
     * Two orders because there are two questions. Relevance leads with a vocabulary named after the
     * query, which is what an author browsing for one wants. Matches ignores names entirely and
     * ranks by how many terms each vocabulary matched, which is what an author narrowing a search
     * wants — the useful thing to narrow to is where the terms are, and for "melanoma" that is NCIT
     * with 950 rather than MELO with 38, however aptly MELO is named.
     */
    @Nullable String ontologyOrder,
    /** How many results a block returns. */
    @Schema(description = "How many results a block returns, from 1 to " + PageLimits.MAX_LIMIT + ". Defaults to "
        + PageLimits.DEFAULT_LIMIT + "; a larger limit is refused with 400.",
        minimum = "1", maximum = "500", defaultValue = "100")
    @Nullable Integer limit,
    /** How many results a block skips. */
    @Schema(description = "How many results a block skips. Defaults to 0. The response carries no paging links: "
        + "ask for the next page by sending the offset.",
        minimum = "0", defaultValue = "0")
    @Nullable Integer offset) {

  /** A request for the first page at the default limit, without version histories. */
  public SearchRequest(String query, @Nullable List<String> types, @Nullable List<SourceSelector> sources, @Nullable String lang) {
    this(query, types, sources, lang, null, null, null, null);
  }

  /** A request paged by {@code limit} and {@code offset}, without version histories. */
  public static SearchRequest paged(String query, List<String> types, List<SourceSelector> sources, @Nullable String lang,
                                    Integer limit, Integer offset) {
    return new SearchRequest(query, types, sources, lang, null, null, limit, offset);
  }

  public static final String ORDER_BY_MATCHES = "matches";

  /** Whether the ontology results should ignore names and rank purely by matching terms. */
  public boolean ordersOntologiesByMatches() {
    return ORDER_BY_MATCHES.equalsIgnoreCase(ontologyOrder);
  }

  /**
   * Whether each source block should carry the versions it can be pinned to.
   *
   * Off by default, and deliberately: a corpus-wide query touches a hundred sources, and a client
   * needs the list only for the one row an author is stepping through. The count is always there,
   * which is what tells a row a stepper is worth showing at all.
   */
  public boolean wantsVersions() {
    return Boolean.TRUE.equals(includeVersions);
  }

  /** A source to search, and the version to search it at. */
  public record SourceSelector(@Nullable String sourceSystem, String sourceAcronym, @Nullable VersionSelector version) {

    /** The system, defaulted. Absent or blank means BioPortal, as the constraint spec defines it. */
    public String systemOrDefault() {
      return sourceSystem == null || sourceSystem.isBlank() ? SearchRequest.BIOPORTAL : sourceSystem.trim();
    }
  }

  /**
   * A pinned version, or null for latest.
   *
   * Written either as an object carrying the content hash — {@code {"id": "63ef…"}} — or as the
   * string {@code "latest"}, which is how the constraint spec spells an unpinned entry. Both reach
   * one delegating creator because the alternative, two creators on one type, is where Jackson
   * starts choosing for you.
   */
  @Schema(description = "A pinned version, written either as this object carrying the content hash or as "
      + "the string \"latest\", which is how the constraint spec spells an unpinned entry. Null, an empty "
      + "id and \"latest\" all mean the current version.")
  public record VersionSelector(String id) {

    @JsonCreator
    public static @Nullable VersionSelector of(JsonNode node) {
      if (node == null || node.isNull()) {
        return null;
      }
      String id = node.isTextual() ? node.asText() : text(node.get("id"));
      if (id == null || id.isBlank() || LATEST.equalsIgnoreCase(id.trim())) {
        return null;
      }
      return new VersionSelector(id.trim());
    }

    private static @Nullable String text(JsonNode node) {
      return node == null || node.isNull() ? null : node.asText();
    }
  }

  public static final String LATEST = "latest";
  public static final String BIOPORTAL = "bioportal";

  public static final String TYPE_ONTOLOGY = "ontology";
  public static final String TYPE_BRANCH = "branch";
  public static final String TYPE_CLASS = "class";

  /** The three constraint types, in the order a response reports them. */
  public static final List<String> ALL_TYPES = List.of(TYPE_ONTOLOGY, TYPE_BRANCH, TYPE_CLASS);

  public String queryOrEmpty() {
    return query == null ? "" : query.trim();
  }

  /** The requested types, or all four when none are named. */
  public List<String> typesOrAll() {
    return types == null || types.isEmpty() ? ALL_TYPES : types;
  }

  public List<SourceSelector> sourcesOrEmpty() {
    return sources == null ? List.of() : sources;
  }
}
