package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;
import org.hibernate.validator.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;

public class ClassValueConstraint extends RejectUnknownFields {

  @JsonDeserialize(using = ConstraintLinksDeserializer.class)
  private org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links;
  public org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks getLinks() { return links; }



  @NotEmpty
  private String uri;
  @NotEmpty
  private String prefLabel;
  @NotEmpty
  private String type;
  private @Nullable String label; // Optional
  @NotEmpty
  private String source;
  private @Nullable String iri;
  private @Nullable String sourceSystem;
  @JsonDeserialize(using = ConstraintVersionDeserializer.class)
  private @Nullable VersionSpec version;

  public ClassValueConstraint() { }

  /** A class entry built from a composed class operand's keys. */
  static ClassValueConstraint of(String uri, String prefLabel, String type, @Nullable String label, String source,
                                 @Nullable String iri, @Nullable String sourceSystem, @Nullable VersionSpec version,
                                 org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
    ClassValueConstraint entry = new ClassValueConstraint();
    entry.uri = uri;
    entry.prefLabel = prefLabel;
    entry.type = type;
    entry.label = label;
    entry.source = source;
    entry.iri = iri;
    entry.sourceSystem = sourceSystem;
    entry.version = version;
    entry.links = links;
    return entry;
  }

  public String getUri() {
    return uri;
  }

  public String getPrefLabel() {
    return prefLabel;
  }

  public String getType() {
    return type;
  }

  public @Nullable String getLabel() {
    return label;
  }

  public String getSource() {
    return source;
  }

  public @Nullable String getIri() { return iri; }

  public @Nullable String getSourceSystem() { return sourceSystem; }

  public @Nullable String getVersion() { return version == null ? null : version.id(); }

  public @Nullable VersionSpec versionSpec() { return version; }

}
