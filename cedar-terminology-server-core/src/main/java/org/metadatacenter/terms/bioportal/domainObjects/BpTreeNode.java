package org.metadatacenter.terms.bioportal.domainObjects;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import org.metadatacenter.terms.bioportal.domainObjects.jackson.BpTreeNodeDeserializer;

import java.util.List;
import org.jspecify.annotations.Nullable;

@JsonDeserialize(using = BpTreeNodeDeserializer.class)
public class BpTreeNode {

  private @Nullable String id;
  private @Nullable String type;
  private @Nullable String prefLabel;
  private boolean hasChildren;
  private @Nullable List<BpTreeNode> children;
  private @Nullable BpLinks links;
  private boolean obsolete;

  public BpTreeNode() {}

  public BpTreeNode(@Nullable String id, @Nullable String type, @Nullable String prefLabel, boolean hasChildren, List<BpTreeNode> children, @Nullable BpLinks
      links, boolean obsolete) {
    this.id = id;
    this.type = type;
    this.prefLabel = prefLabel;
    this.hasChildren = hasChildren;
    this.children = children;
    this.links = links;
    this.obsolete = obsolete;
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

  public @Nullable String getPrefLabel() {
    return prefLabel;
  }

  public void setPrefLabel(String prefLabel) {
    this.prefLabel = prefLabel;
  }

  public boolean getHasChildren() {
    return hasChildren;
  }

  public void setHasChildren(boolean hasChildren) {
    this.hasChildren = hasChildren;
  }

  public @Nullable List<BpTreeNode> getChildren() {
    return children;
  }

  public void setChildren(List<BpTreeNode> children) {
    this.children = children;
  }

  public @Nullable BpLinks getLinks() {
    return links;
  }

  public void setLinks(BpLinks links) {
    this.links = links;
  }

  public boolean isObsolete() {
    return obsolete;
  }

  public void setObsolete(boolean obsolete) {
    this.obsolete = obsolete;
  }

  @Override
  public String toString() {
    return "BpTreeNode{" +
        "id='" + id + '\'' +
        ", type='" + type + '\'' +
        ", prefLabel='" + prefLabel + '\'' +
        ", hasChildren=" + hasChildren +
        ", children=" + children +
        ", links=" + links +
        ", obsolete=" + obsolete +
        '}';
  }
}
