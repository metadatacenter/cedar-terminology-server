package org.metadatacenter.terms.domainObjects;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.io.Serializable;

import static org.metadatacenter.cedar.terminology.util.Constants.*;
import org.jspecify.annotations.Nullable;

@JsonPropertyOrder({"id", "@id", "@type", "type", "sourceClassId", "relationType", "targetClassId", "targetClassOntology", "created"})
public class Relation implements Serializable
{
  @Nullable String id;
  @JsonProperty("@id")
  private @Nullable String ldId;
  @JsonProperty("@type")
  private String ldType = BP_TYPE_BASE + BP_TYPE_RELATION;
  private String type = BP_TYPE_RELATION;
  private @Nullable String sourceClassId;
  private @Nullable String relationType;
  private @Nullable String targetClassId;
  private @Nullable String targetClassOntology;
  private @Nullable String created;
  private @Nullable String creator;

  // The default constructor is used by Jackson for deserialization
  public Relation() {}

  public Relation(@Nullable String id, @Nullable String ldId, @Nullable String sourceClassId, @Nullable String relationType,
                  @Nullable String targetClassId, @Nullable String targetClassOntology, @Nullable String created, @Nullable String creator) {
    this.id = id;
    this.ldId = ldId;
    this.sourceClassId = sourceClassId;
    this.relationType = relationType;
    this.targetClassId = targetClassId;
    this.targetClassOntology = targetClassOntology;
    this.created = created;
    this.creator = creator;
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

  public String getLdType() {
    return ldType;
  }

  public String getType() {
    return type;
  }

  public void setType(String type) {
    this.type = type;
  }

  public @Nullable String getSourceClassId() {
    return sourceClassId;
  }

  public void setSourceClassId(String sourceClassId) {
    this.sourceClassId = sourceClassId;
  }

  public @Nullable String getRelationType() {
    return relationType;
  }

  public void setRelationType(String relationType) {
    this.relationType = relationType;
  }

  public @Nullable String getTargetClassId() {
    return targetClassId;
  }

  public void setTargetClassId(String targetClassId) {
    this.targetClassId = targetClassId;
  }

  public @Nullable String getTargetClassOntology() {
    return targetClassOntology;
  }

  public void setTargetClassOntology(String targetClassOntology) {
    this.targetClassOntology = targetClassOntology;
  }

  public @Nullable String getCreated() {
    return created;
  }

  public void setCreated(String created) {
    this.created = created;
  }

  public @Nullable String getCreator() {
    return creator;
  }

  public void setCreator(String creator) {
    this.creator = creator;
  }
}
