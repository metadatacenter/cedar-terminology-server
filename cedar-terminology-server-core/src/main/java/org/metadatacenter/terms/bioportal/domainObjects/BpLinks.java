package org.metadatacenter.terms.bioportal.domainObjects;

import org.jspecify.annotations.Nullable;


public class BpLinks
{

  private @Nullable String self;
  private @Nullable String ontology;
  private @Nullable String children;
  private @Nullable String parents;
  private @Nullable String descendants;
  private @Nullable String ancestors;
  private @Nullable String instances;
  private @Nullable String tree;
  private @Nullable String notes;
  private @Nullable String mappings;
  private @Nullable String ui;

  public BpLinks() {}

  public BpLinks(@Nullable String self, @Nullable String ontology, @Nullable String children, @Nullable String parents,
    @Nullable String descendants, @Nullable String ancestors,
    @Nullable String instances, @Nullable String tree, @Nullable String notes,
    @Nullable String mappings, @Nullable String ui)
  {
    this.self = self;
    this.ontology = ontology;
    this.children = children;
    this.parents = parents;
    this.descendants = descendants;
    this.ancestors = ancestors;
    this.instances = instances;
    this.tree = tree;
    this.notes = notes;
    this.mappings = mappings;
    this.ui = ui;
  }

  public @Nullable String getSelf()
  {
    return self;
  }

  public void setSelf(String self)
  {
    this.self = self;
  }

  public @Nullable String getOntology()
  {
    return ontology;
  }

  public void setOntology(String ontology)
  {
    this.ontology = ontology;
  }

  public @Nullable String getChildren()
  {
    return children;
  }

  public void setChildren(String children)
  {
    this.children = children;
  }

  public @Nullable String getParents()
  {
    return parents;
  }

  public void setParents(String parents)
  {
    this.parents = parents;
  }

  public @Nullable String getDescendants()
  {
    return descendants;
  }

  public void setDescendants(String descendants)
  {
    this.descendants = descendants;
  }

  public @Nullable String getAncestors()
  {
    return ancestors;
  }

  public void setAncestors(String ancestors)
  {
    this.ancestors = ancestors;
  }

  public @Nullable String getInstances()
  {
    return instances;
  }

  public void setInstances(String instances)
  {
    this.instances = instances;
  }

  public @Nullable String getTree()
  {
    return tree;
  }

  public void setTree(String tree)
  {
    this.tree = tree;
  }

  public @Nullable String getNotes()
  {
    return notes;
  }

  public void setNotes(String notes)
  {
    this.notes = notes;
  }

  public @Nullable String getMappings()
  {
    return mappings;
  }

  public void setMappings(String mappings)
  {
    this.mappings = mappings;
  }

  public @Nullable String getUi()
  {
    return ui;
  }

  public void setUi(String ui)
  {
    this.ui = ui;
  }
}
