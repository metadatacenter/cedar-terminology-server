package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import java.util.List;

/** An operand that is not an intersection: a class, a branch, an ontology or a reference. */
public sealed interface AtomicCodedOperand extends CodedOperand
    permits ClassOperand, BranchOperand, OntologyOperand, ReferenceOperand {

  @Override
  default List<AtomicCodedOperand> atoms() {
    return List.of(this);
  }
}
