package org.metadatacenter.terms.bioportal.domainObjects;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public class BpClass {
  @JsonProperty("@id")
  private @Nullable String id;
  @JsonProperty("@type")
  private @Nullable String type;
  private @Nullable String prefLabel;
  // Here we use List<Object> instead of List<String> because some BioPortal classes have objects in their definition
  // field, not just string. An example is the Thing class from schema.org. Using List<String> causes a
  // deserialization problem
  private @Nullable List<Object> definition;
  private @Nullable List<String> synonym;
  private boolean provisional;
  private @Nullable BpLinks links;
  private boolean hasChildren;
  private @Nullable Map<String, List<String>> properties;
  private @Nullable String matchType;
  // BioPortal's own flag for a class its ontology marks obsolete; absent from an answer that did not ask for it.
  private boolean obsolete;

  public BpClass() {
  }

  public BpClass(String id, String type, String prefLabel, @Nullable List<Object> definition, @Nullable List<String> synonym,
                 boolean provisional, BpLinks links, boolean hasChildren, @Nullable Map<String, List<String>> properties,
                 @Nullable String matchType) {
    this.id = id;
    this.type = type;
    this.prefLabel = prefLabel;
    this.definition = definition;
    this.synonym = synonym;
    this.provisional = provisional;
    this.links = links;
    this.hasChildren = hasChildren;
    this.properties = properties;
    this.matchType = matchType;
  }

  public String getId() {
    return BpFields.required(id, "@id", this);
  }

  public void setId(String id) {
    this.id = id;
  }

  public String getType() {
    return BpFields.required(type, "@type", this);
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

  public @Nullable List<Object> getDefinition() {
    return definition;
  }

  public void setDefinition(@Nullable List<Object> definition) {
    this.definition = definition;
  }

  public @Nullable List<String> getSynonym() {
    return synonym;
  }

  public void setSynonym(List<String> synonym) {
    this.synonym = synonym;
  }

  public boolean isProvisional() {
    return provisional;
  }

  public void setProvisional(boolean provisional) {
    this.provisional = provisional;
  }

  public @Nullable BpLinks getLinks() {
    return links;
  }

  public void setLinks(BpLinks links) {
    this.links = links;
  }

  public boolean getHasChildren() {
    return hasChildren;
  }

  public void setHasChildren(boolean hasChildren) {
    this.hasChildren = hasChildren;
  }

  public @Nullable Map<String, List<String>> getProperties() {
    return properties;
  }

  public void setProperties(Map<String, List<String>> properties) {
    this.properties = properties;
  }

  public @Nullable String getMatchType() { return matchType; }

  public void setMatchType(String matchType) { this.matchType = matchType; }

  public boolean isObsolete() { return obsolete; }

  public void setObsolete(boolean obsolete) { this.obsolete = obsolete; }

  @Override
  public String toString() {
    return "BpClass{" +
        "id='" + id + '\'' +
        ", type='" + type + '\'' +
        ", prefLabel='" + prefLabel + '\'' +
        ", definition=" + definition +
        ", synonym=" + synonym +
        ", provisional=" + provisional +
        ", links=" + links +
        ", hasChildren=" + hasChildren +
        ", properties=" + properties +
        ", matchType='" + matchType +
        '}';
  }
}
