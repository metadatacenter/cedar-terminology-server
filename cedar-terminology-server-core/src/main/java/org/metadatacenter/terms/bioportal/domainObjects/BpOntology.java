package org.metadatacenter.terms.bioportal.domainObjects;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;

import java.util.List;

public class BpOntology {

  @JsonProperty("@id")
  private @Nullable String id;
  @JsonProperty("@type")
  private @Nullable String ldType;
  @JsonProperty("ontologyType")
  private @Nullable String type;
  private @Nullable String acronym;
  private @Nullable String name;
  @JsonProperty("flat")
  private boolean isFlat;
  // BioPortal marks metadata-only ontologies (no parsed submission, not browsable) as summaryOnly=true.
  private boolean summaryOnly;
  // The identifiers of the ontology's categories, which BioPortal calls its domains.
  private @Nullable List<String> hasDomain;

  public BpOntology() {}

  public BpOntology(String id, String ldType, String type, String acronym, String name, boolean isFlat) {
    this.id = id;
    this.ldType = ldType;
    this.type = type;
    this.acronym = acronym;
    this.name = name;
    this.isFlat = isFlat;
  }

  public String getId() {
    return BpFields.required(id, "@id", this);
  }

  public void setId(String id) {
    this.id = id;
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

  public String getAcronym() {
    return BpFields.required(acronym, "acronym", this);
  }

  public void setAcronym(String acronym) {
    this.acronym = acronym;
  }

  public @Nullable String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public boolean getIsFlat() {
    return isFlat;
  }

  public void setIsFlat(boolean isFlat) {
    this.isFlat = isFlat;
  }

  public boolean getSummaryOnly() {
    return summaryOnly;
  }

  public void setSummaryOnly(boolean summaryOnly) {
    this.summaryOnly = summaryOnly;
  }

  public List<String> getHasDomain() {
    return hasDomain == null ? List.of() : hasDomain;
  }

  public void setHasDomain(@Nullable List<String> hasDomain) {
    this.hasDomain = hasDomain;
  }
}
