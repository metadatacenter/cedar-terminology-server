package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;
import org.hibernate.validator.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;

public class BranchValueConstraint extends RejectUnknownFields {

  @JsonDeserialize(using = ConstraintLinksDeserializer.class)
  private org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links;
  public org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks getLinks() { return links; }



  @NotEmpty
  private String uri;
  @NotEmpty
  private String acronym;
  private @Nullable String source;
  private @Nullable String name;
  private @Nullable Integer maxDepth;
  private @Nullable String iri;
  // Optional pinned version (a version_id or tag such as "latest"). Absent means the current version,
  // so existing constraints are unchanged; when set, the local store serves that version reproducibly.
  @JsonDeserialize(using = ConstraintVersionDeserializer.class)
  private @Nullable VersionSpec version;
  // Optional source system; absent/blank means BioPortal (see OntologyValueConstraint).
  private @Nullable String sourceSystem;

  public BranchValueConstraint() { }

  public String getUri() {
    return uri;
  }

  public String getAcronym() {
    return acronym;
  }

  public @Nullable String getVersion() {
    return version == null ? null : version.id();
  }

  public @Nullable VersionSpec versionSpec() { return version; }

  public @Nullable String getSource() { return source; }

  public @Nullable String getName() { return name; }

  public @Nullable Integer getMaxDepth() { return maxDepth; }

  public @Nullable String getIri() { return iri; }

  public @Nullable String getSourceSystem() {
    return sourceSystem;
  }

}
