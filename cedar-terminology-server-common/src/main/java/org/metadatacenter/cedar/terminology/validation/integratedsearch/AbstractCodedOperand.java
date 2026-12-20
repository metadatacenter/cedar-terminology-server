package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * The part every operand class shares: it accepts its own {@code type} and refuses every other key it does not
 * declare.
 */
abstract class AbstractCodedOperand extends RejectUnknownFields {

  /** The type this class reads. */
  public abstract String getType();

  /**
   * Accepts the operand's own type. {@link CodedOperandDeserializer} has already chosen this class from it, so
   * another value reaches here only when the class is read directly.
   */
  @JsonSetter(value = "type", nulls = Nulls.FAIL)
  protected final void readType(JsonNode value) {
    if (!value.isTextual() || !getType().equals(value.textValue())) {
      throw CodedCompositionException.unsupportedOperator(
          "A " + getType() + " operand states its type as \"" + getType() + "\"");
    }
  }
}
