package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.util.StdConverter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A controlled-term field's value constraints, as a caller posts its {@code _valueConstraints}.
 *
 * <p>A field states its rule in one of two forms. The grouped form lists ontologies, branches, value sets and
 * classes, each admitting its terms, with optional result actions. A bound field's snapshot of a composed rule
 * states {@code values}, whose union it admits, less every term {@code exclude} admits; each operand is a class,
 * branch, ontology, reference or one-level intersection. The two forms never share one object: a composed rule
 * holds no grouped entry and no action, and reading either form alone would drop the other's terms.
 */
@JsonDeserialize(converter = ValueConstraints.Completion.class)
public class ValueConstraints extends RejectUnknownFields {

  @Valid
  @NotNull
  @ArraySchema(arraySchema = @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, description = "Required in a "
      + "grouped rule. A composed rule, which states values, leaves it out or states it empty."))
  private List<OntologyValueConstraint> ontologies;
  @Valid
  @NotNull
  @ArraySchema(arraySchema = @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, description = "Required in a "
      + "grouped rule. A composed rule, which states values, leaves it out or states it empty."))
  private List<BranchValueConstraint> branches;
  @Valid
  @NotNull
  @ArraySchema(arraySchema = @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, description = "Required in a "
      + "grouped rule. A composed rule, which states values, leaves it out or states it empty."))
  private List<ValueSetValueConstraint> valueSets;
  @Valid
  @NotNull
  @ArraySchema(arraySchema = @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, description = "Required in a "
      + "grouped rule. A composed rule, which states values, leaves it out or states it empty."))
  private List<ClassValueConstraint> classes;
  @Valid
  private @Nullable List<Action> actions;
  /** The operands whose union a composed rule admits, or null for a grouped rule. */
  @Valid
  @ArraySchema(minItems = 1, schema = @Schema(implementation = CodedOperand.class),
      arraySchema = @Schema(description = "The operands whose union a composed rule admits. A composed rule "
          + "states no grouped ontologies, branches, valueSets, classes or actions. Stating both is refused with 400."))
  private @Nullable List<CodedOperand> values;
  /** The operands whose terms a composed rule removes from the union of {@link #values}, or null. */
  @Valid
  @ArraySchema(minItems = 1, schema = @Schema(implementation = CodedOperand.class),
      arraySchema = @Schema(description = "The operands whose terms a composed rule removes from the union of "
          + "values. An operand that cannot be evaluated is never skipped. The request fails, or verification answers "
          + "unavailable."))
  private @Nullable List<CodedOperand> exclude;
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

  /** The grouped ontology entries; empty for a composed rule. */
  public List<OntologyValueConstraint> getOntologies() {
    return orEmpty(ontologies);
  }

  /** The grouped branch entries; empty for a composed rule. */
  public List<BranchValueConstraint> getBranches() {
    return orEmpty(branches);
  }

  /** The grouped value-set entries; empty for a composed rule. */
  public List<ValueSetValueConstraint> getValueSets() { return orEmpty(valueSets); }

  /** The grouped class entries; empty for a composed rule. */
  public List<ClassValueConstraint> getClasses() { return orEmpty(classes); }

  /** The operands whose union a composed rule admits; empty for a grouped rule. */
  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public List<CodedOperand> getValues() { return orEmpty(values); }

  /** The operands whose terms a composed rule removes; empty when it removes none, and for a grouped rule. */
  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public List<CodedOperand> getExclude() { return orEmpty(exclude); }

  /** Whether the field states a composed rule rather than grouped entries. */
  @JsonIgnore
  public boolean isComposed() { return values != null; }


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

  @JsonSetter(value = "values", nulls = Nulls.FAIL)
  private void readValues(List<CodedOperand> operands) {
    values = Composition.operands(operands, "values");
  }

  @JsonSetter(value = "exclude", nulls = Nulls.FAIL)
  private void readExclude(List<CodedOperand> operands) {
    exclude = Composition.operands(operands, "exclude");
  }

  /** Whether the field states any grouped entry or action, which a composed rule may not. */
  private boolean grouped() {
    return !orEmpty(ontologies).isEmpty() || !orEmpty(branches).isEmpty() || !orEmpty(valueSets).isEmpty()
        || !orEmpty(classes).isEmpty() || !orEmpty(actions).isEmpty();
  }

  private static <T> List<T> orEmpty(@Nullable List<T> list) {
    return list == null ? List.of() : list;
  }

  /**
   * Checks the whole object once Jackson has read every key, which no single key's setter can do: keys arrive in
   * any order, so only the complete object shows whether composed operands sit beside grouped entries.
   *
   * <p>A grouped rule names all four grouped lists, empty or not, and bean validation tells a caller which one it
   * left out. A composed rule states none of them, so they are read as empty.
   */
  public static final class Completion extends StdConverter<ValueConstraints, ValueConstraints> {
    @Override
    public ValueConstraints convert(ValueConstraints constraints) {
      Composition.check(constraints.values, constraints.exclude, constraints.grouped());
      if (constraints.values != null) {
        constraints.ontologies = constraints.getOntologies();
        constraints.branches = constraints.getBranches();
        constraints.valueSets = constraints.getValueSets();
        constraints.classes = constraints.getClasses();
      }
      return constraints;
    }
  }
}
