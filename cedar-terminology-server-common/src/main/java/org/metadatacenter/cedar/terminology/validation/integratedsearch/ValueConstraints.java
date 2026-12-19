package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.jspecify.annotations.Nullable;

public class ValueConstraints extends RejectUnknownFields {

  @Valid
  @NotNull
  private List<OntologyValueConstraint> ontologies;
  @Valid
  @NotNull
  private List<BranchValueConstraint> branches;
  @Valid
  @NotNull
  private List<ValueSetValueConstraint> valueSets;
  @Valid
  @NotNull
  private List<ClassValueConstraint> classes;
  @Valid
  private @Nullable List<Action> actions;
  /**
   * The field's default value, kept as a tree because this server never reads it.
   *
   * A caller posts the whole {@code _valueConstraints} object, and refusing a key it carries is not
   * this endpoint's job; a tree node accepts one shape as readily as another. For the documented
   * schema that means naming the shape a controlled-term field's default value takes, since a
   * Jackson tree introspects into an object with no properties and describes nothing.
   */
  @Schema(implementation = ControlledTermDefaultValue.class)
  private @Nullable JsonNode defaultValue;
  private boolean requiredValue;
  private boolean recommendedValue;
  private boolean multipleChoice;
  /**
   * Whether the field admits inactive terms: those a vocabulary marks obsolete, deprecated or retired.
   * Absent means false, so a term a vocabulary has withdrawn is not offered and does not verify.
   */
  @Schema(description = "Whether the field admits inactive terms, such as obsolete or deprecated ones. "
      + "Absent means false.", defaultValue = "false")
  private boolean includeInactive;

  public ValueConstraints() { }

  /**
   * Part of a field's constraints, for a backend that answers each part on its own and combines the
   * answers. Carries no actions, which apply to the combined answer rather than to a part, and admits
   * no inactive term.
   */
  public static ValueConstraints part(List<OntologyValueConstraint> ontologies, List<BranchValueConstraint> branches,
                                      List<ValueSetValueConstraint> valueSets, List<ClassValueConstraint> classes) {
    return part(ontologies, branches, valueSets, classes, false);
  }

  /**
   * As {@link #part(List, List, List, List)}, with the field's {@code includeInactive}. A part answers
   * for the field it came from, so it must admit inactive terms exactly when the field does.
   */
  public static ValueConstraints part(List<OntologyValueConstraint> ontologies, List<BranchValueConstraint> branches,
                                      List<ValueSetValueConstraint> valueSets, List<ClassValueConstraint> classes,
                                      boolean includeInactive) {
    ValueConstraints part = new ValueConstraints();
    part.ontologies = ontologies;
    part.branches = branches;
    part.valueSets = valueSets;
    part.classes = classes;
    part.includeInactive = includeInactive;
    return part;
  }

  public List<OntologyValueConstraint> getOntologies() {
    return ontologies;
  }

  public List<BranchValueConstraint> getBranches() {
    return branches;
  }

  public List<ValueSetValueConstraint> getValueSets() { return valueSets; }

  public List<ClassValueConstraint> getClasses() { return classes; }

  public @Nullable List<Action> getActions() { return actions; }

  public @Nullable JsonNode getDefaultValue() { return defaultValue; }

  public boolean isRequiredValue() { return requiredValue; }

  public boolean isRecommendedValue() { return recommendedValue; }

  public boolean isMultipleChoice() { return multipleChoice; }

  @JsonInclude(JsonInclude.Include.NON_DEFAULT)
  public boolean isIncludeInactive() { return includeInactive; }

  /**
   * Reads the flag, refusing anything but a JSON Boolean.
   *
   * A mapper that coerces scalars would read the string {@code "false"} or the number 1 as a Boolean,
   * and a mapper that does not would refuse them; the flag decides which terms a field admits, so it is
   * read the same way whatever the mapper, as the artifact library reads it.
   */
  @JsonSetter(value = "includeInactive", nulls = Nulls.FAIL)
  private void readIncludeInactive(JsonNode value) {
    if (!value.isBoolean()) {
      throw new IllegalArgumentException("includeInactive must be a Boolean");
    }
    includeInactive = value.booleanValue();
  }
}
