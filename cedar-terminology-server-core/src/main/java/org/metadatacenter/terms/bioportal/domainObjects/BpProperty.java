package org.metadatacenter.terms.bioportal.domainObjects;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import org.metadatacenter.terms.bioportal.domainObjects.jackson.BpPropertyDeserializer;

import java.util.List;
import org.jspecify.annotations.Nullable;

@JsonDeserialize(using = BpPropertyDeserializer.class)
public class BpProperty {
  private @Nullable String id;
  private @Nullable String type;
  private @Nullable String propertyType;
  private @Nullable String ontologyType;
  private @Nullable String prefLabel;
  private @Nullable List<String> label;
  private @Nullable List<String> definition;
  private @Nullable BpLinks links;
  private boolean hasChildren;

  public BpProperty() {
  }

  public BpProperty(@Nullable String id, @Nullable String type, @Nullable String propertyType, @Nullable String ontologyType, @Nullable String prefLabel, List<String>
      label, List<String> definition, @Nullable BpLinks links, boolean hasChildren) {
    this.id = id;
    this.type = type;
    this.propertyType = propertyType;
    this.ontologyType = ontologyType;
    this.prefLabel = prefLabel;
    this.label = label;
    this.definition = definition;
    this.links = links;
    this.hasChildren = hasChildren;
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

  public @Nullable String getPropertyType() {
    return propertyType;
  }

  public void setPropertyType(String propertyType) {
    this.propertyType = propertyType;
  }

  public @Nullable String getOntologyType() {
    return ontologyType;
  }

  public void setOntologyType(String ontologyType) {
    this.ontologyType = ontologyType;
  }

  public @Nullable String getPrefLabel() {
    return prefLabel;
  }

  public void setPrefLabel(String prefLabel) {
    this.prefLabel = prefLabel;
  }

  public @Nullable List<String> getLabel() {
    return label;
  }

  public void setLabel(List<String> label) {
    this.label = label;
  }

  public @Nullable List<String> getDefinition() {
    return definition;
  }

  public void setDefinition(@Nullable List<String> definition) {
    this.definition = definition;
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

  @Override
  public String toString() {
    return "BpProperty{" +
        "id='" + id + '\'' +
        ", type='" + type + '\'' +
        ", propertyType='" + propertyType + '\'' +
        ", ontologyType='" + ontologyType + '\'' +
        ", prefLabel='" + prefLabel + '\'' +
        ", label=" + label +
        ", definition=" + definition +
        ", links=" + links +
        ", hasChildren=" + hasChildren +
        '}';
  }
}
