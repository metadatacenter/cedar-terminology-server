package org.metadatacenter.terms.domainObjects;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.jspecify.annotations.Nullable;

@JsonPropertyOrder({"id", "@id", "@type", "type", "prefLabel", "ontology", "hasChildren", "children", "obsolete"})
public class TreeNode {
  private @Nullable String id;
  @JsonProperty("@id")
  private @Nullable String ldId;
  @JsonProperty("@type")
  private @Nullable String ldtype;
  private @Nullable String type;
  private @Nullable String prefLabel;
  @Schema(nullable = true)
  private @Nullable String ontology;
  private boolean hasChildren;
  private @Nullable List<TreeNode> children;
  private boolean obsolete;

  // The default constructor is used by Jackson for deserialization
  public TreeNode() {
  }

  public TreeNode(@Nullable String id, @Nullable String ldId, @Nullable String ldtype, @Nullable String type, @Nullable String prefLabel, @Nullable String ontology, boolean hasChildren,
                  @Nullable List<TreeNode> children, boolean obsolete) {
    this.id = id;
    this.ldId = ldId;
    this.ldtype = ldtype;
    this.type = type;
    this.prefLabel = prefLabel;
    this.ontology = ontology;
    this.hasChildren = hasChildren;
    this.children = children;
    this.obsolete = obsolete;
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

  public @Nullable String getLdtype() {
    return ldtype;
  }

  public void setLdtype(String ldtype) {
    this.ldtype = ldtype;
  }

  public @Nullable String getType() {
    return type;
  }

  public @Nullable String getPrefLabel() {
    return prefLabel;
  }

  public void setPrefLabel(String prefLabel) {
    this.prefLabel = prefLabel;
  }

  public @Nullable String getOntology() {
    return ontology;
  }

  public void setOntology(String ontology) {
    this.ontology = ontology;
  }

  public boolean getHasChildren() {
    return hasChildren;
  }

  public void setHasChildren(boolean hasChildren) {
    this.hasChildren = hasChildren;
  }

  public @Nullable List<TreeNode> getChildren() {
    return children;
  }

  public void setChildren(List<TreeNode> children) {
    this.children = children;
  }

  public boolean isObsolete() {
    return obsolete;
  }

  public void setObsolete(boolean obsolete) {
    this.obsolete = obsolete;
  }
}
