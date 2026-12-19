package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import org.hibernate.validator.constraints.NotEmpty;

import java.util.List;

/**
 * The rules of a referenced coded value constraint, as a bound field's snapshot carries them: the union of
 * {@code values}, less every term {@code exclude} admits, and whether inactive terms are admitted.
 *
 * <p>The flag applies to these rules alone. A referring constraint that admits inactive terms does not widen
 * rules that do not, and one that does not admit them removes inactive terms these rules admit.
 */
@Schema(name = "CodedResolvedRules", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
    description = "A referenced revision's rules: the union of values, less every term exclude admits. "
        + "includeInactive applies to these rules alone.")
public final class ResolvedRules extends RejectUnknownFields {

  @Valid
  @NotEmpty
  @ArraySchema(minItems = 1, schema = @Schema(implementation = CodedOperand.class),
      arraySchema = @Schema(requiredMode = Schema.RequiredMode.REQUIRED))
  private List<CodedOperand> values;
  @Valid
  @ArraySchema(minItems = 1, schema = @Schema(implementation = CodedOperand.class))
  private List<CodedOperand> exclude = List.of();
  @Schema(description = "Whether these rules admit inactive terms. Absent means false.", defaultValue = "false")
  private boolean includeInactive;

  public ResolvedRules() { }

  public List<CodedOperand> getValues() { return values; }

  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public List<CodedOperand> getExclude() { return exclude; }

  public boolean isIncludeInactive() { return includeInactive; }

  @JsonSetter(value = "values", nulls = Nulls.FAIL)
  private void readValues(List<CodedOperand> operands) {
    values = Composition.operands(operands, "values");
  }

  @JsonSetter(value = "exclude", nulls = Nulls.FAIL)
  private void readExclude(List<CodedOperand> operands) {
    exclude = Composition.operands(operands, "exclude");
  }

  /** Reads the flag, refusing anything but a JSON Boolean, as a field's own flag is read. */
  @JsonSetter(value = "includeInactive", nulls = Nulls.FAIL)
  private void readIncludeInactive(JsonNode value) {
    if (!value.isBoolean()) {
      throw new IllegalArgumentException("includeInactive must be a Boolean");
    }
    includeInactive = value.booleanValue();
  }
}
