package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;

/**
 * Reads a composed operand, choosing its class from {@code type}.
 *
 * <p>A missing type or one this server does not evaluate is refused with
 * {@link org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintFailure#UNSUPPORTED_OPERATOR}. A
 * polymorphic reader that fell back to a default type, or skipped what it did not know, would silently turn an
 * exclusion or an intersection into something that admits more terms.
 */
public class CodedOperandDeserializer extends JsonDeserializer<CodedOperand> {

  private static final String EXPECTED = "class, branch, ontology, intersection or reference";

  @Override
  public CodedOperand deserialize(JsonParser parser, DeserializationContext context) throws IOException {
    JsonNode node = context.readTree(parser);
    if (!node.isObject()) {
      throw CodedCompositionException.invalidRule("A coded operand is an object");
    }
    JsonNode type = node.get("type");
    if (type == null || !type.isTextual()) {
      throw CodedCompositionException.unsupportedOperator("A coded operand states its type: " + EXPECTED);
    }
    Class<? extends CodedOperand> target = switch (type.textValue()) {
      case CodedOperand.CLASS -> ClassOperand.class;
      case CodedOperand.BRANCH -> BranchOperand.class;
      case CodedOperand.ONTOLOGY -> OntologyOperand.class;
      case CodedOperand.INTERSECTION -> IntersectionOperand.class;
      case CodedOperand.REFERENCE -> ReferenceOperand.class;
      default -> throw CodedCompositionException.unsupportedOperator(
          "Unsupported coded operand type \"" + type.textValue() + "\"; should be " + EXPECTED);
    };
    return context.readTreeAsValue(node, target);
  }

  @Override
  public CodedOperand getNullValue(DeserializationContext context) throws JsonMappingException {
    throw JsonMappingException.from(context, "A coded operand is an object, not null");
  }
}
