package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.swagger.v3.oas.annotations.media.Schema;
import org.metadatacenter.artifacts.model.core.fields.constraints.BranchOperator;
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
  // Optional release. A mapping pins one release by its id, resolved exactly; a legacy bare string is read as a
  // selector (see ConstraintVersion). Absent means the current release.
  @JsonDeserialize(using = ConstraintVersion.Deserializer.class)
  private @Nullable ConstraintVersion version;
  // Optional source system; absent/blank means BioPortal (see OntologyValueConstraint).
  private @Nullable String sourceSystem;
  /**
   * Which terms of the subtree the branch admits. Absent means {@code is-a}, so a constraint written
   * before the operator existed keeps its meaning. A stated operator is kept as stated.
   */
  @Schema(allowableValues = {"is-a", "descendant-of", "descendant-leaf"},
      description = "Which terms of the subtree the branch admits: is-a admits the branch class and every "
          + "class below it, descendant-of admits every class below it, and descendant-leaf admits the classes "
          + "below it that have no subclasses. Absent means is-a.")
  private @Nullable String operator;

  public BranchValueConstraint() { }

  /** A branch entry built from a composed branch operand's keys. */
  static BranchValueConstraint of(String uri, String acronym, @Nullable String source, @Nullable String name,
                                  @Nullable Integer maxDepth, @Nullable String iri, @Nullable VersionSpec version,
                                  @Nullable String sourceSystem, @Nullable String operator,
                                  org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
    BranchValueConstraint entry = new BranchValueConstraint();
    entry.uri = uri;
    entry.acronym = acronym;
    entry.source = source;
    entry.name = name;
    entry.maxDepth = maxDepth;
    entry.iri = iri;
    entry.version = ConstraintVersion.pinned(version);
    entry.sourceSystem = sourceSystem;
    entry.operator = operator;
    entry.links = links;
    return entry;
  }

  public String getUri() {
    return uri;
  }

  public String getAcronym() {
    return acronym;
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

  public @Nullable String getSource() { return source; }

  public @Nullable String getName() { return name; }

  public @Nullable Integer getMaxDepth() { return maxDepth; }

  public @Nullable String getIri() { return iri; }

  public @Nullable String getSourceSystem() {
    return sourceSystem;
  }

  /** The operator as the constraint states it, or null when it states none. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getOperator() { return operator; }

  /**
   * The operator this branch applies: the stated one, or {@code is-a} when none is stated.
   *
   * @return one of {@code is-a}, {@code descendant-of} and {@code descendant-leaf}
   */
  public String effectiveOperator() {
    return operator == null ? BranchOperator.IS_A.getText() : operator;
  }

  /**
   * Reads the operator, refusing anything but one of the three tokens.
   *
   * The token is matched exactly, as the artifact library reads it, so a misspelling such as
   * {@code descendent-of} is refused rather than read as the default and silently widening the branch.
   */
  @JsonSetter(value = "operator", nulls = Nulls.FAIL)
  private void readOperator(JsonNode value) {
    if (!value.isTextual() || BranchOperator.fromText(value.textValue()).isEmpty()) {
      throw new IllegalArgumentException("A branch operator must be one of is-a, descendant-of or descendant-leaf");
    }
    operator = value.textValue();
  }

}
