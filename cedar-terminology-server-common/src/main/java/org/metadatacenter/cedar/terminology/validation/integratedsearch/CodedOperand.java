package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.swagger.v3.oas.annotations.media.DiscriminatorMapping;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.Set;

/**
 * One operand of a composed coded value constraint, as a bound field's snapshot states it.
 *
 * <p>A composed constraint admits the union of its {@code values}, less every term its {@code exclude}
 * operands admit. An operand is atomic or a one-level intersection of atomic operands. An atomic operand is a
 * class, a branch, an ontology or a reference to a published coded value constraint. A reference carries the
 * referenced constraint's rules under {@code resolved} once a projection has resolved it.
 *
 * <p>The {@code type} key selects the operand. A type this server does not evaluate is refused rather than
 * read as a union or ignored, since either reading would admit terms the constraint does not.
 */
@JsonDeserialize(using = CodedOperandDeserializer.class)
@Schema(name = "CodedOperand",
    description = "One operand of a composed coded value constraint, selected by its type: class, branch, "
        + "ontology, intersection or reference. Any other type is refused with 400 unsupported-operator.",
    oneOf = {ClassOperand.class, BranchOperand.class, OntologyOperand.class, IntersectionOperand.class,
        ReferenceOperand.class},
    discriminatorProperty = "type",
    discriminatorMapping = {
        @DiscriminatorMapping(value = CodedOperand.CLASS, schema = ClassOperand.class),
        @DiscriminatorMapping(value = CodedOperand.BRANCH, schema = BranchOperand.class),
        @DiscriminatorMapping(value = CodedOperand.ONTOLOGY, schema = OntologyOperand.class),
        @DiscriminatorMapping(value = CodedOperand.INTERSECTION, schema = IntersectionOperand.class),
        @DiscriminatorMapping(value = CodedOperand.REFERENCE, schema = ReferenceOperand.class)})
public sealed interface CodedOperand permits AtomicCodedOperand, IntersectionOperand {

  String CLASS = "class";
  String BRANCH = "branch";
  String ONTOLOGY = "ontology";
  String INTERSECTION = "intersection";
  String REFERENCE = "reference";

  /** Every operand type this server evaluates. */
  Set<String> TYPES = Set.of(CLASS, BRANCH, ONTOLOGY, INTERSECTION, REFERENCE);

  /** The operand's type, as the wire form states it. */
  String getType();

  /** The atomic operands this operand consists of: itself, or an intersection's operands in order. */
  List<AtomicCodedOperand> atoms();
}
