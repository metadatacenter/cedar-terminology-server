package org.metadatacenter.terms.domainObjects;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
//import com.wordnik.swagger.annotations.ApiModel;

import static org.metadatacenter.cedar.terminology.util.Constants.*;

import java.io.Serializable;
import org.jspecify.annotations.Nullable;

//@ApiModel
@JsonPropertyOrder({"id", "@id", "@type", "type", "name", "flat", "details"})
public class Ontology implements Serializable {
  private @Nullable String id;
  @JsonProperty("@id")
  private @Nullable String ldId;
  @JsonProperty("@type")
  private String ldType = BP_TYPE_BASE + BP_TYPE_ONTOLOGY;
  private String type = BP_TYPE_ONTOLOGY;
  private @Nullable String name;
  @JsonProperty("flat")
  private boolean isFlat;
  private @Nullable OntologyDetails details;

  public Ontology() {
  }

  public Ontology(@Nullable String id, @Nullable String ldId, @Nullable String name, boolean isFlat, @Nullable OntologyDetails details) {
    this.id = id;
    this.ldId = ldId;
    this.name = name;
    this.isFlat = isFlat;
    this.details = details;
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

  public String getLdType() {
    return ldType;
  }

  public void setLdType(String ldType) {
    this.ldType = ldType;
  }

  public String getType() {
    return type;
  }

  public void setType(String type) {
    this.type = type;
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

  public @Nullable OntologyDetails getDetails() {
    return details;
  }

  public void setDetails(@Nullable OntologyDetails details) {
    this.details = details;
  }

  @Override
  public String toString() {
    return "Ontology{" +
        "id='" + id + '\'' +
        ", ldId='" + ldId + '\'' +
        ", ldType='" + ldType + '\'' +
        ", type='" + type + '\'' +
        ", name='" + name + '\'' +
        ", isFlat=" + isFlat +
        ", details=" + details +
        '}';
  }
}