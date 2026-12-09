package org.metadatacenter.terms.bioportal.domainObjects;

import org.jspecify.annotations.Nullable;


public class BpOntologyCategory {

  private @Nullable String id;
  private @Nullable String acronym;
  private @Nullable String name;
  private @Nullable String description;
  private @Nullable String created;
  private @Nullable String parentCategory;

  public BpOntologyCategory() {}

  public BpOntologyCategory(String id, String acronym, String name, String description, String created, String
      parentCategory) {
    this.id = id;
    this.acronym = acronym;
    this.name = name;
    this.description = description;
    this.created = created;
    this.parentCategory = parentCategory;
  }

  public String getId() {
    return BpFields.required(id, "@id", this);
  }

  public void setId(String id) {
    this.id = id;
  }

  public @Nullable String getAcronym() {
    return acronym;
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

  public @Nullable String getDescription() {
    return description;
  }

  public void setDescription(@Nullable String description) {
    this.description = description;
  }

  public @Nullable String getCreated() {
    return created;
  }

  public void setCreated(String created) {
    this.created = created;
  }

  public @Nullable String getParentCategory() {
    return parentCategory;
  }

  public void setParentCategory(String parentCategory) {
    this.parentCategory = parentCategory;
  }
}
