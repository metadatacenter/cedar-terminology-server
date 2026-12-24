package org.metadatacenter.terms.domainObjects;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import org.jspecify.annotations.Nullable;

@JsonPropertyOrder({"id", "@id", "@type", "type", "prefLabel", "notation", "definition", "source", "sourceSystem",
    "matchType", "matchedSynonyms", "sourceIri", "version"})
public class SearchResult {
  private @Nullable String id;
  @JsonProperty("@id")
  private @Nullable String ldId;
  @JsonProperty("@type")
  private @Nullable String ldType;
  private @Nullable String type;
  private @Nullable String prefLabel;
  @Schema(nullable = true)
  private @Nullable String notation;
  @Schema(nullable = true)
  private @Nullable String definition;
  private @Nullable String source;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  @Schema(nullable = true)
  private @Nullable String sourceSystem;
  @Schema(nullable = true)
  private @Nullable String matchType;
  private @Nullable List<String> matchedSynonyms;
  /**
   * The canonical IRI of the vocabulary the hit came from. Written after every older key, and only when known, so
   * a caller that reads the older keys sees the document it always saw.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private @Nullable String sourceIri;
  /** The release of the local snapshot that answered. A hit proxied from BioPortal has none. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private @Nullable TermVersion version;

  // Local ordering metadata for merging constrained searches. Keep the legacy response unchanged.
  @JsonIgnore
  private boolean obsolete;

  public boolean isObsolete() {
    return obsolete;
  }

  public void setObsolete(boolean obsolete) {
    this.obsolete = obsolete;
  }

  // The default constructor is used by Jackson for deserialization
  public SearchResult() {
  }

  public SearchResult(@Nullable String id, @Nullable String ldId, @Nullable String ldType, @Nullable String type, @Nullable String prefLabel, @Nullable String notation,
                      @Nullable String definition, @Nullable String source, @Nullable String matchType, @Nullable List<String> matchedSynonyms) {
    this.id = id;
    this.ldId = ldId;
    this.ldType = ldType;
    this.type = type;
    this.prefLabel = prefLabel;
    this.notation = notation;
    this.definition = definition;
    this.source = source;
    this.matchType = matchType;
    this.matchedSynonyms = matchedSynonyms;
  }

  public @Nullable String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public @Nullable String getLdId() {
    return ldId;
  }

  public void setLdId(String ldId) {
    this.ldId = ldId;
  }

  public @Nullable String getLdType() {
    return ldType;
  }

  public void setLdType(String ldType) {
    this.ldType = ldType;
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

  public void setNotation(@Nullable String notation) {
    this.notation = notation;
  }

  public @Nullable String getDefinition() {
    return definition;
  }

  public void setDefinition(@Nullable String definition) {
    this.definition = definition;
  }

  public @Nullable String getSource() {
    return source;
  }

  public void setSource(String source) {
    this.source = source;
  }

  @JsonProperty("mode")
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String mode() {
    return org.metadatacenter.terms.store.UnversionedSource.current(sourceSystem) ? "unversioned" : null;
  }

  @JsonProperty("warning")
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String warning() {
    if (mode() == null || source == null) {
      return null;
    }
    // A listed class carries its source as an ontology URL. Read the acronym as routing reads it.
    String acronym = org.metadatacenter.terms.util.Util.getShortIdentifier(source);
    return org.metadatacenter.terms.store.UnversionedSource.approved(acronym)
        ? org.metadatacenter.terms.store.UnversionedSource.warning(acronym) : null;
  }

  public @Nullable String getSourceSystem() {
    return sourceSystem;
  }

  public void setSourceSystem(@Nullable String sourceSystem) {
    this.sourceSystem = sourceSystem;
  }

  public @Nullable String getMatchType() { return matchType; }

  public void setMatchType(String matchType) { this.matchType = matchType; }

  public @Nullable List<String> getMatchedSynonyms() { return matchedSynonyms; }

  public void setMatchedSynonyms(List<String> matchedSynonyms) { this.matchedSynonyms = matchedSynonyms; }

  public @Nullable String getSourceIri() { return sourceIri; }

  public void setSourceIri(@Nullable String sourceIri) { this.sourceIri = sourceIri; }

  public @Nullable TermVersion getVersion() { return version; }

  public void setVersion(@Nullable TermVersion version) { this.version = version; }
}
