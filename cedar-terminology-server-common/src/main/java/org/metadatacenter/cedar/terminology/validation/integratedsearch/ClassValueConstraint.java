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
  // Optional release. A mapping pins one release by its id, resolved exactly; a legacy bare string is read as a
  // selector (see ConstraintVersion). Absent means the current release.
  @JsonDeserialize(using = ConstraintVersion.Deserializer.class)
  private @Nullable ConstraintVersion version;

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
    entry.version = ConstraintVersion.pinned(version);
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

  public @Nullable String getVersion() { return version == null ? null : version.spec().id(); }

  public @Nullable VersionSpec versionSpec() { return version == null ? null : version.spec(); }

  /**
   * Whether the release was written as a legacy bare string, which is read as a selector, rather than as a mapping
   * whose id pins one release exactly.
   */
  public boolean versionIsSelectorText() { return version != null && version.selectorText(); }

}
