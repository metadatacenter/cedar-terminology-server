package org.metadatacenter.terms.bioportal.domainObjects;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;

public class BpProvisionalRelation
{
  @JsonProperty("@id")
  @Nullable String id;
  private @Nullable String source;
  private @Nullable String relationType;
  private @Nullable String targetClassId;
  private @Nullable String targetClassOntology;
  private @Nullable String created;
  private @Nullable String creator;

  public BpProvisionalRelation() {}

  public BpProvisionalRelation(String id, String source, String relationType, String targetClassId, String
      targetClassOntology, String created, String creator) {
    this.id = id;
    this.source = source;
    this.relationType = relationType;
    this.targetClassId = targetClassId;
    this.targetClassOntology = targetClassOntology;
    this.created = created;
    this.creator = creator;
  }

  public String getId() {
    return BpFields.required(id, "@id", this);
  }

  public void setId(String id) {
    this.id = id;
  }

  public @Nullable String getSource() {
    return source;
  }

  public void setSource(String source) {
    this.source = source;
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
