package org.metadatacenter.cedar.terminology.resources.bioportal.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import org.metadatacenter.terms.domainObjects.TermVersion;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for one page of results from the integrated-search endpoint.
 */
@Schema(name = "IntegratedSearchResults", description = "One page of integrated-search results.")
public class IntegratedSearchResults {

  @Schema(description = "Total number of results.", requiredMode = Schema.RequiredMode.REQUIRED)
  private @Nullable Integer totalCount;

  @Schema(description = "The results contained in this page.", requiredMode = Schema.RequiredMode.REQUIRED)
  private @Nullable List<Result> collection;

  @Schema(description = "The page that was served, as a limit and an offset, after defaults were applied. The "
      + "answer carries no paging links: ask for the next page by sending the next offset.")
  private @Nullable PageRequest request;

  @Schema(description = "The offset of the first result on this page.")
  private @Nullable Long currentOffset;

  /** The limit and offset a page was served with. */
  @Schema(name = "TerminologyPageRequest")
  public record PageRequest(int limit, int offset) {
  }

  @Schema(description = "Present and true when a reordered search read only the first 1,000 results of some "
      + "source, so totalCount counts what was read rather than everything that matches.")
  private @Nullable Boolean countCapped;

  public @Nullable Integer getTotalCount() {
    return totalCount;
  }

  public void setTotalCount(Integer totalCount) {
    this.totalCount = totalCount;
  }

  public @Nullable List<Result> getCollection() {
    return collection;
  }

  public @Nullable PageRequest getRequest() {
    return request;
  }

  public @Nullable Long getCurrentOffset() {
    return currentOffset;
  }

  public @Nullable Boolean getCountCapped() {
    return countCapped;
  }

  public void setCollection(List<Result> collection) {
    this.collection = collection;
  }

  @Schema(name = "IntegratedSearchResult")
  public static class Result {

    @Schema(description = "Result identifier.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String id;

    @Schema(name = "@id", description = "Unique URL identifier of the result.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String atId;

    @Schema(name = "@type", description = "Type of the result.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String atType;

    @Schema(description = "Type of the result.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String type;

    @Schema(description = "Preferred label of the result.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String prefLabel;

    @Schema(description = "Notation of the result.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String notation;

    @Schema(description = "Definition of the result.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String definition;

    @Schema(description = "The system the result's vocabulary is addressed in, in lower case, such as bioportal. "
        + "Absent when unknown.")
    private @Nullable String sourceSystem;

    @Schema(description = "The canonical IRI of the result's vocabulary. Absent when the server's catalog does not "
        + "record one.")
    private @Nullable String sourceIri;

    @Schema(description = "The release of the local snapshot that answered. Absent from a result proxied from "
        + "BioPortal, which identifies no release, and from an enumerated class whose release no served snapshot "
        + "holds.")
    private @Nullable TermVersion version;

    public @Nullable String getId() {
      return id;
    }

    public void setId(String id) {
      this.id = id;
    }

    public @Nullable String getAtId() {
      return atId;
    }

    public void setAtId(String atId) {
      this.atId = atId;
    }

    public @Nullable String getAtType() {
      return atType;
    }

    public void setAtType(String atType) {
      this.atType = atType;
    }

    public @Nullable String getType() {
      return type;
    }

    public void setType(String type) {
      this.type = type;
    }

    public @Nullable String getPrefLabel() {
      return prefLabel;
    }

    public void setPrefLabel(String prefLabel) {
      this.prefLabel = prefLabel;
    }

    public @Nullable String getNotation() {
      return notation;
    }

    public void setNotation(String notation) {
      this.notation = notation;
    }

    public @Nullable String getDefinition() {
      return definition;
    }

    public void setDefinition(@Nullable String definition) {
      this.definition = definition;
    }

    public @Nullable String getSourceSystem() {
      return sourceSystem;
    }

    public @Nullable String getSourceIri() {
      return sourceIri;
    }

    public @Nullable TermVersion getVersion() {
      return version;
    }
  }
}
