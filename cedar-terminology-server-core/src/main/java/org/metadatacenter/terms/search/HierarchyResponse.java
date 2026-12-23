package org.metadatacenter.terms.search;

import org.metadatacenter.util.http.LinkHeaderUtil;
import org.metadatacenter.util.http.PagedListResponse;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Where a term sits in its ontology: the chain above it, and what hangs directly below.
 *
 * A search result names a term. Whether it is the right term is a question about its neighbourhood,
 * and a label alone cannot answer it — "Disease" under "Clinical finding" and "Disease" under
 * "disposition" are different concepts that read identically on a row.
 *
 * Keyed to the same names the search response uses, so a client reads one vocabulary throughout.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(requiredProperties = {"sourceSystem", "sourceAcronym", "source", "termIri", "descendantCount", "request", "totalCount", "currentOffset"})
public record HierarchyResponse(
    String sourceSystem,
    String sourceAcronym,
    SearchResponse.SourceBlock source,
    /** Root first, ending at the term's parent. Absent where the term is a root. */
    @Schema(description = "Ancestors from the root to the parent. Omitted for a root term.")
    @Nullable List<SearchResponse.TermRef> path,
    String termIri,
    @Nullable String termLabel,
    /** Directly below, alphabetical, paged — {@code totalCount} says how many there are in all. */
    @Nullable List<Child> children,
    int descendantCount,
    /**
     * What the source says the term itself means, where it says anything.
     *
     * The children carry theirs, and without this the one term the response is about was the one
     * term in the tree with nothing said about it.
     */
    @Nullable String definition,
    /** The page of children asked for, as CEDAR's paging states it. */
    PagedListResponse.@Nullable PageRequest request,
    /** How many children there are in all. */
    Long totalCount,
    /** Where the returned children start. */
    Long currentOffset,
    /** Links to the first, previous, next and last pages of children, keyed by relation. */
    @Nullable Map<String, String> paging,
    org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links,
    /** Declared local code ({@code skos:notation}, then {@code oboInOwl:id}, then source-specific codes). */
    @Nullable String notation) {
  public HierarchyResponse(String sourceSystem, String sourceAcronym, SearchResponse.SourceBlock source, @Nullable List<SearchResponse.TermRef> path, String termIri, @Nullable String termLabel, @Nullable List<Child> children, int descendantCount, @Nullable String definition, PagedListResponse.@Nullable PageRequest request, Long totalCount, Long currentOffset, @Nullable Map<String, String> paging) {
    this(sourceSystem, sourceAcronym, source, path, termIri, termLabel, children, descendantCount, definition, request, totalCount, currentOffset, paging, null, null);
  }
  public HierarchyResponse(String sourceSystem, String sourceAcronym, SearchResponse.SourceBlock source, @Nullable List<SearchResponse.TermRef> path, String termIri, @Nullable String termLabel, @Nullable List<Child> children, int descendantCount, @Nullable String definition, PagedListResponse.@Nullable PageRequest request, Long totalCount, Long currentOffset, @Nullable Map<String, String> paging, org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
    this(sourceSystem, sourceAcronym, source, path, termIri, termLabel, children, descendantCount, definition, request, totalCount, currentOffset, paging, links, null);
  }
  public HierarchyResponse withLinks(org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
    return new HierarchyResponse(sourceSystem, sourceAcronym, source, path, termIri, termLabel, children, descendantCount, definition, request, totalCount, currentOffset, paging, links, notation);
  }
  public HierarchyResponse withNotation(@Nullable String notation) {
    return new HierarchyResponse(sourceSystem, sourceAcronym, source, path, termIri, termLabel, children, descendantCount, definition, request, totalCount, currentOffset, paging, links, notation);
  }


  /** The response with its children's page stated as CEDAR's paging states one. */
  public HierarchyResponse paged(int limit, @Nullable String requestUrl) {
    long total = totalCount == null ? 0L : totalCount;
    int offset = currentOffset == null ? 0 : Math.toIntExact(currentOffset);
    Map<String, String> pageLinks = requestUrl == null ? null
        : LinkHeaderUtil.getPagingLinkHeaders(requestUrl, total, limit, offset);
    return new HierarchyResponse(sourceSystem, sourceAcronym, source, path, termIri, termLabel, children,
        descendantCount, definition, new PagedListResponse.PageRequest(limit, offset),
        total, (long) offset, pageLinks, links, notation);
  }

  /** A step below the term, carrying enough to say whether it is worth opening in turn. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Child(String termIri, String termLabel, boolean hasChildren, int descendantCount,
                      /** What the source says it means, so a tree says which term it is offering. */
                      @Nullable String definition,
                      org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links,
                      /** Declared local code ({@code skos:notation}, then {@code oboInOwl:id}, then source-specific codes). */
                      @Nullable String notation) {
  public Child(String termIri, String termLabel, boolean hasChildren, int descendantCount, @Nullable String definition) {
    this(termIri, termLabel, hasChildren, descendantCount, definition, null, null);
  }
  public Child(String termIri, String termLabel, boolean hasChildren, int descendantCount, @Nullable String definition, org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
    this(termIri, termLabel, hasChildren, descendantCount, definition, links, null);
  }
  public Child withLinks(org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
    return new Child(termIri, termLabel, hasChildren, descendantCount, definition, links, notation);
  }
  public Child withNotation(@Nullable String notation) {
    return new Child(termIri, termLabel, hasChildren, descendantCount, definition, links, notation);
  }
}
}
