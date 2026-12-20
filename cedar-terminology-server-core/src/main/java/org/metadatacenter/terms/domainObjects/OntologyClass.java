package org.metadatacenter.terms.domainObjects;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

import static org.metadatacenter.cedar.terminology.util.Constants.*;
import org.jspecify.annotations.Nullable;

@JsonPropertyOrder({"id", "@id", "@type", "type", "prefLabel", "notation", "creator", "ontology", "definitions",
    "synonyms", "subclassOf", "relations", "provisional", "created", "hasChildren"})
public class OntologyClass {

  private @Nullable String id;

  @JsonProperty("@id")
  private @Nullable String ldId;
  @JsonProperty("@type")
  private String ldType = BP_TYPE_BASE + BP_TYPE_CLASS;
  private String type = BP_TYPE_CLASS;
  private @Nullable String prefLabel;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private @Nullable String notation;
  private @Nullable String creator;
  private @Nullable String ontology;
  private @Nullable List<String> definitions;
  private @Nullable List<String> synonyms;
  @Schema(nullable = true)
  private @Nullable String subclassOf;
  private @Nullable List<Relation> relations;
  private boolean provisional;
  @Schema(nullable = true)
  private @Nullable String created;
  @Schema(nullable = true)
  private @Nullable Boolean hasChildren;
  /**
   * Whether the source marks the class obsolete. Read by the server to decide whether a constraint
   * that admits no inactive term admits the class; it is not part of any answer.
   */
  @JsonIgnore
  @Schema(hidden = true)
  private boolean obsolete;

  // The default constructor is used by Jackson for deserialization
  public OntologyClass() {
  }

  public OntologyClass(@Nullable String id, @Nullable String ldId, @Nullable String prefLabel, @Nullable String creator, @Nullable String ontology,
                       @Nullable List<String> definitions, @Nullable List<String> synonyms, @Nullable String subclassOf, @Nullable List<Relation> relations, boolean provisional, @Nullable String created, @Nullable Boolean hasChildren) {
    this(id, ldId, prefLabel, null, creator, ontology, definitions, synonyms, subclassOf, relations, provisional, created, hasChildren);
  }

  public OntologyClass(@Nullable String id, @Nullable String ldId, @Nullable String prefLabel, @Nullable String notation, @Nullable String creator, @Nullable String ontology,
                       @Nullable List<String> definitions, @Nullable List<String> synonyms, @Nullable String subclassOf, @Nullable List<Relation> relations, boolean provisional, @Nullable String created, @Nullable Boolean hasChildren) {
    this.id = id;
    this.ldId = ldId;
    this.prefLabel = prefLabel;
    this.notation = notation;
    this.creator = creator;
    this.ontology = ontology;
    this.definitions = definitions;
    this.synonyms = synonyms;
    this.subclassOf = subclassOf;
    this.relations = relations;
    this.provisional = provisional;
    this.created = created;
    this.hasChildren = hasChildren;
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

  public @Nullable String getNotation() {
    return notation;
  }

  public void setNotation(@Nullable String notation) {
    this.notation = notation;
  }

  public @Nullable String getCreator() {
    return creator;
  }

  public void setCreator(String creator) {
    this.creator = creator;
  }

  public @Nullable String getOntology() {
    return ontology;
  }

  public void setOntology(String ontology) {
    this.ontology = ontology;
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

  public @Nullable String getSubclassOf() {
    return subclassOf;
  }

  public void setSubclassOf(String subclassOf) {
    this.subclassOf = subclassOf;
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

  public @Nullable Boolean getHasChildren() {
    return hasChildren;
  }

  public void setHasChildren(Boolean hasChildren) {
    this.hasChildren = hasChildren;
  }

  @JsonIgnore
  public boolean isObsolete() {
    return obsolete;
  }

  @JsonIgnore
  public void setObsolete(boolean obsolete) {
    this.obsolete = obsolete;
  }
}
