package org.metadatacenter.terms.domainObjects;

import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
//import com.wordnik.swagger.annotations.ApiModel;
//import com.wordnik.swagger.annotations.ApiModelProperty;

import static org.metadatacenter.cedar.terminology.util.Constants.*;

import java.io.Serializable;
import java.util.List;
import org.jspecify.annotations.Nullable;

//@ApiModel
@JsonPropertyOrder({"id", "@id", "@type", "type", "type", "prefLabel", "creator", "ontology", "definitions", "synonyms", "subclassOf",
    "relations", "provisional", "created"})
public class ValueSet implements Serializable
{
  //@ApiModelProperty(hidden = true)
  private @Nullable String id;
  //@ApiModelProperty(hidden = true)
  @JsonProperty("@id")
  private @Nullable String ldId;
  @JsonProperty("@type")
  private String ldType = BP_TYPE_BASE + BP_TYPE_VS;
  private String type = BP_TYPE_VS;
  //@ApiModelProperty(required = true)
  private @Nullable String prefLabel;
  //@ApiModelProperty(required = true)
  @Schema(nullable = true)
  private @Nullable String creator;
  //@ApiModelProperty(required = true)
  private @Nullable String vsCollection;
  //@ApiModelProperty(required = false)
  @ArraySchema(arraySchema = @Schema(nullable = true))
  private @Nullable List<String> definitions;
  //@ApiModelProperty(required = false)
  @ArraySchema(arraySchema = @Schema(nullable = true))
  private @Nullable List<String> synonyms;
  //@ApiModelProperty(required = false)
  @ArraySchema(arraySchema = @Schema(nullable = true))
  private @Nullable List<Relation> relations;
  //@ApiModelProperty(hidden = true)
  private boolean provisional;
  //@ApiModelProperty(hidden = true)
  @Schema(nullable = true)
  private @Nullable String created;

  // The default constructor is used by Jackson for deserialization
  public ValueSet() {}

  public ValueSet(@Nullable String id, @Nullable String ldId, @Nullable String prefLabel, @Nullable String creator, @Nullable String vsCollection, @Nullable List<String>
      definitions, @Nullable List<String> synonyms, @Nullable List<Relation> relations, boolean provisional, @Nullable String created) {
    this.id = id;
    this.ldId = ldId;
    this.prefLabel = prefLabel;
    this.creator = creator;
    this.vsCollection = vsCollection;
    this.definitions = definitions;
    this.synonyms = synonyms;
    this.relations = relations;
    this.provisional = provisional;
    this.created = created;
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

  public @Nullable String getPrefLabel() {
    return prefLabel;
  }

  public void setPrefLabel(String prefLabel) {
    this.prefLabel = prefLabel;
  }

  public @Nullable String getCreator() {
    return creator;
  }

  public void setCreator(String creator) {
    this.creator = creator;
  }

  public @Nullable String getVsCollection() {
    return vsCollection;
  }

  public void setVsCollection(String vsCollection) {
    this.vsCollection = vsCollection;
  }

  public @Nullable List<String> getDefinitions() {
    return definitions;
  }

  public void setDefinitions(List<String> definitions) {
    this.definitions = definitions;
  }

  public @Nullable List<String> getSynonyms() {
    return synonyms;
  }

  public void setSynonyms(List<String> synonyms) {
    this.synonyms = synonyms;
  }

  public @Nullable List<Relation> getRelations() {
    return relations;
  }

  public void setRelations(List<Relation> relations) {
    this.relations = relations;
  }

  public boolean isProvisional() {
    return provisional;
  }

  public void setProvisional(boolean provisional) {
    this.provisional = provisional;
  }

  public @Nullable String getCreated() {
    return created;
  }

  public void setCreated(String created) {
    this.created = created;
  }
}
