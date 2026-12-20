package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.util.Set;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;
import org.hibernate.validator.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;

public class OntologyValueConstraint extends RejectUnknownFields {

  private Set<String> exclusions = Set.of();

  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public Set<String> getExclusions() { return exclusions; }

  @JsonSetter(value = "exclusions", nulls = Nulls.FAIL)
  private void readExclusions(JsonNode entries) {
    exclusions = SourceExclusions.parse(entries);
  }

  @JsonDeserialize(using = ConstraintLinksDeserializer.class)
  private org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links;
  public org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks getLinks() { return links; }



  private @Nullable String uri;
  @NotEmpty
  private String acronym;
  private @Nullable String name;
  private @Nullable Integer numTerms;
  private @Nullable String iri;
  // Optional release. A mapping pins one release by its id, resolved exactly; a legacy bare string is read as a
  // selector (see ConstraintVersion). Absent means the current release.
  @JsonDeserialize(using = ConstraintVersion.Deserializer.class)
  private @Nullable ConstraintVersion version;
  // Optional source system the terms come from; absent/blank means BioPortal. A non-BioPortal source is
  // served from the local store or not at all — it is never proxied to BioPortal.
  private @Nullable String sourceSystem;

  public OntologyValueConstraint() { }

  /** An ontology entry built from a composed ontology operand's keys. It excludes no term. */
  static OntologyValueConstraint of(@Nullable String uri, String acronym, @Nullable String name,
                                    @Nullable Integer numTerms, @Nullable String iri, @Nullable VersionSpec version,
                                    @Nullable String sourceSystem,
                                    org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
    OntologyValueConstraint entry = new OntologyValueConstraint();
    entry.uri = uri;
    entry.acronym = acronym;
    entry.name = name;
    entry.numTerms = numTerms;
    entry.iri = iri;
    entry.version = ConstraintVersion.pinned(version);
    entry.sourceSystem = sourceSystem;
    entry.links = links;
    return entry;
  }

  public @Nullable String getVersion() {
    return version == null ? null : version.spec().id();
  }

  public @Nullable VersionSpec versionSpec() { return version == null ? null : version.spec(); }

  /**
   * Whether the release was written as a legacy bare string, which is read as a selector, rather than as a mapping
   * whose id pins one release exactly.
   */
  public boolean versionIsSelectorText() { return version != null && version.selectorText(); }

  public @Nullable String getUri() { return uri; }

  public String getAcronym() {
    return acronym;
  }

  public @Nullable String getName() { return name; }

  public @Nullable Integer getNumTerms() { return numTerms; }

  public @Nullable String getIri() { return iri; }

  public @Nullable String getSourceSystem() {
    return sourceSystem;
  }

}
