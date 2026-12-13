package org.metadatacenter.terms.bioportal.domainObjects;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import org.jspecify.annotations.Nullable;

public class BpProvisionalClass
{
  @JsonProperty("@id")
  private @Nullable String id;
  @JsonProperty("@type")
  private @Nullable String type;
  private @Nullable String label;
  private @Nullable String creator;
  private @Nullable String ontology;
  private @Nullable List<String> definition;
  private @Nullable List<String> synonym;
  private @Nullable String subclassOf;
  private @Nullable List<BpProvisionalRelation> relations;
  private boolean provisional;
  private @Nullable String created;

  public BpProvisionalClass() {}

  public BpProvisionalClass(String id, String type, String label, String creator, String ontology,
    List<String> definition, List<String> synonym, @Nullable String subclassOf, List<BpProvisionalRelation> relations, boolean provisional,
    String created)
  {
    this.id = id;
    this.type = type;
    this.label = label;
    this.creator = creator;
    this.ontology = ontology;
    this.definition = definition;
    this.synonym = synonym;
    this.subclassOf = subclassOf;
    this.relations = relations;
    this.provisional = provisional;
    this.created = created;
  }

  public String getId()
  {
    return BpFields.required(id, "@id", this);
  }

  public void setId(String id)
  {
    this.id = id;
  }

  public String getType()
  {
    return BpFields.required(type, "@type", this);
  }

  public void setType(String type)
  {
    this.type = type;
  }

  public @Nullable String getLabel()
  {
    return label;
  }

  public void setLabel(String label)
  {
    this.label = label;
  }

  public @Nullable String getCreator()
  {
    return creator;
  }

  public void setCreator(String creator)
  {
    this.creator = creator;
  }

  public @Nullable String getOntology()
  {
    return ontology;
  }

  public void setOntology(String ontology)
  {
    this.ontology = ontology;
  }

  public @Nullable List<String> getDefinition()
  {
    return definition;
  }

  public void setDefinition(@Nullable List<String> definition)
  {
    this.definition = definition;
  }

  public @Nullable List<String> getSynonym()
  {
    return synonym;
  }

  public void setSynonym(List<String> synonym)
  {
    this.synonym = synonym;
  }

  public @Nullable String getSubclassOf()
  {
    return subclassOf;
  }

  public void setSubclassOf(String subclassOf)
  {
    this.subclassOf = subclassOf;
  }

  public @Nullable List<BpProvisionalRelation> getRelations()
  {
    return relations;
  }

  public void setRelations(List<BpProvisionalRelation> relations)
  {
    this.relations = relations;
  }

  public boolean isProvisional()
  {
    return provisional;
  }

  public void setProvisional(boolean provisional)
  {
    this.provisional = provisional;
  }

  public @Nullable String getCreated()
  {
    return created;
  }

  public void setCreated(String created)
  {
    this.created = created;
  }

}
