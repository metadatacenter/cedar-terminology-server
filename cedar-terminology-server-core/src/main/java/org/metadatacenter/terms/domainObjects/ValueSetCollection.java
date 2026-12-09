package org.metadatacenter.terms.domainObjects;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
//import com.wordnik.swagger.annotations.ApiModel;

import static org.metadatacenter.cedar.terminology.util.Constants.*;
import org.jspecify.annotations.Nullable;

//@ApiModel
@JsonPropertyOrder({"id", "@id", "@type", "type", "name", "details"})
public class ValueSetCollection {
  private @Nullable String id;
  @JsonProperty("@id")
  private @Nullable String ldId;
  @JsonProperty("@type")
  private String ldType = BP_TYPE_BASE + BP_TYPE_VS_COLLECTION;
  private String type = BP_TYPE_VS_COLLECTION;
  private @Nullable String name;
  private @Nullable ValueSetCollectionDetails details;

  public ValueSetCollection() {
  }

  public ValueSetCollection(@Nullable String id, @Nullable String ldId, @Nullable String name, @Nullable ValueSetCollectionDetails details) {
    this.id = id;
    this.ldId = ldId;
    this.name = name;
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

  public @Nullable ValueSetCollectionDetails getDetails() {
    return details;
  }

  public void setDetails(@Nullable ValueSetCollectionDetails details) {
    this.details = details;
  }
}