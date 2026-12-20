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

public class ValueSetValueConstraint extends RejectUnknownFields {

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



  @NotEmpty
  private String uri;

  // Any value-set collection may be constrained against. The historical CEDARVS/NLMVS/CADSR-VS
  // allow-list was removed — a value set from any collection resolves like any other snapshot.
  @NotEmpty
  private String vsCollection;
  private @Nullable String name;
  private @Nullable Integer numTerms;
  private @Nullable String iri;
  // Optional release. A mapping pins one release by its id, resolved exactly; a legacy bare string is read as a
  // selector (see ConstraintVersion). Absent means the current release.
  @JsonDeserialize(using = ConstraintVersion.Deserializer.class)
  private @Nullable ConstraintVersion version;
  // Optional source system; absent/blank means BioPortal (see OntologyValueConstraint).
  private @Nullable String sourceSystem;

  public ValueSetValueConstraint() { }

  public String getUri() {
    return uri;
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

  public String getVsCollection() {
    return vsCollection;
  }

  public @Nullable String getName() { return name; }

  public @Nullable Integer getNumTerms() { return numTerms; }

  public @Nullable String getIri() { return iri; }

  public @Nullable String getSourceSystem() {
    return sourceSystem;
  }

}
