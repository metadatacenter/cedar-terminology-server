package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.ArrayList;
import java.util.List;

/**
 * The terms every listed atomic operand admits. It lists at least two operands and never nests another
 * intersection, so an intersection is never read as a union of its operands or flattened into its parent.
 */
@JsonDeserialize(using = JsonDeserializer.None.class)
@Schema(name = "CodedIntersectionOperand", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
    description = "The terms every listed operand admits. Lists at least two class, branch, ontology or reference "
        + "operands; a nested intersection is refused with 400 unsupported-operator.")
public final class IntersectionOperand extends AbstractCodedOperand implements CodedOperand {

  @Valid
  @NotNull
  @Size(min = 2)
  @ArraySchema(minItems = 2, schema = @Schema(implementation = CodedOperand.class),
      arraySchema = @Schema(description = "The operands, each of which must admit a term.",
          requiredMode = Schema.RequiredMode.REQUIRED))
  private List<AtomicCodedOperand> of;

  public IntersectionOperand() { }

  @Override
  @JsonProperty("type")
  @Schema(allowableValues = INTERSECTION, requiredMode = Schema.RequiredMode.REQUIRED)
  public String getType() { return INTERSECTION; }

  public List<AtomicCodedOperand> getOf() { return of; }

  @Override
  public List<AtomicCodedOperand> atoms() { return of; }

  /** Reads the operands, refusing fewer than two and any nested intersection. */
  @JsonSetter(value = "of", nulls = Nulls.FAIL)
  private void readOf(List<CodedOperand> operands) {
    if (operands.size() < 2) {
      throw CodedCompositionException.invalidRule("An intersection lists at least two operands");
    }
    List<AtomicCodedOperand> atoms = new ArrayList<>(operands.size());
    for (CodedOperand operand : operands) {
      if (!(operand instanceof AtomicCodedOperand atom)) {
        throw CodedCompositionException.unsupportedOperator(
            "An intersection lists class, branch, ontology or reference operands, never another intersection");
      }
      atoms.add(atom);
    }
    of = List.copyOf(atoms);
  }
}
