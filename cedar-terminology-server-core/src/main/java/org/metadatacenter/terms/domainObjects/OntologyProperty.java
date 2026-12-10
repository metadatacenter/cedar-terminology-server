package org.metadatacenter.terms.domainObjects;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import org.jspecify.annotations.Nullable;

@JsonPropertyOrder({"id", "@id", "@type", "type", "prefLabel", "labels", "definitions", "ontology", "hasChildren"})
public class OntologyProperty {
  private @Nullable String id;
  @JsonProperty("@id")
  private @Nullable String ldId;
  @JsonProperty("@type")
  private @Nullable String ldType;
  private @Nullable String type;
  private @Nullable String prefLabel;
  private @Nullable List<String> labels;
  private @Nullable List<String> definitions;
  @Schema(nullable = true)
  private @Nullable String ontology;
  @Schema(nullable = true)
  private @Nullable Boolean hasChildren;

  // The default constructor is used by Jackson for deserialization
  public OntologyProperty() {}

  public OntologyProperty(@Nullable String id, @Nullable String ldId, @Nullable String ldType, @Nullable String type, @Nullable String prefLabel, List<String> labels,
                          List<String> definitions, @Nullable String ontology, Boolean hasChildren) {
    this.id = id;
    this.ldId = ldId;
    this.ldType = ldType;
    this.type = type;
    this.prefLabel = prefLabel;
    this.labels = labels;
    this.definitions = definitions;
    this.ontology = ontology;
    this.hasChildren = hasChildren;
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

  public @Nullable List<String> getLabels() {
    return labels;
  }

  public void setLabels(List<String> labels) {
    this.labels = labels;
  }

  public @Nullable List<String> getDefinitions() {
    return definitions;
  }

  public void setDefinitions(List<String> definitions) {
    this.definitions = definitions;
  }

  public @Nullable String getOntology() {
    return ontology;
  }

  public void setOntology(String ontology) {
    this.ontology = ontology;
  }

  public @Nullable Boolean getHasChildren() {
    return hasChildren;
  }

  public void setHasChildren(Boolean hasChildren) {
    this.hasChildren = hasChildren;
  }

  @Override
  public String toString() {
    return "OntologyProperty{" +
        "id='" + id + '\'' +
        ", ldId='" + ldId + '\'' +
        ", ldType='" + ldType + '\'' +
        ", type='" + type + '\'' +
        ", prefLabel='" + prefLabel + '\'' +
        ", labels=" + labels +
        ", definitions=" + definitions +
        ", ontology='" + ontology + '\'' +
        ", hasChildren=" + hasChildren +
        '}';
  }
}
