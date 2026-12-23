package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import org.jspecify.annotations.Nullable;

import java.util.List;

/** The structural rules of a composed coded constraint, checked as it is read. */
final class Composition {

  private Composition() { }

  /** A stated list of operands, which holds at least one. */
  static List<CodedOperand> operands(List<CodedOperand> operands, String key) {
    if (operands.isEmpty()) {
      throw CodedCompositionException.invalidRule("values".equals(key)
          ? "A composed coded constraint needs at least one operand in values"
          : "exclude lists at least one operand; omit it to exclude nothing");
    }
    return List.copyOf(operands);
  }

  /**
   * Refuses a composed constraint that also states grouped entries or actions, or that excludes from nothing, and
   * every resolved reference, at any depth, that states no values.
   *
   * <p>Grouped entries and composed operands are two forms of one rule. A constraint that states both has no single
   * meaning: reading either form alone drops the other's terms or exclusions.
   */
  static void check(@Nullable List<CodedOperand> values, @Nullable List<CodedOperand> exclude, boolean grouped) {
    if (values == null && exclude == null) {
      return;
    }
    if (grouped) {
      throw CodedCompositionException.malformedSnapshot("A composed coded constraint states values and exclude in "
          + "place of grouped ontologies, branches, valueSets, classes and actions; it cannot state both");
    }
    if (values == null) {
      throw CodedCompositionException.malformedSnapshot("Excluded operands need values to exclude from");
    }
    resolved(values);
    if (exclude != null) {
      resolved(exclude);
    }
  }

  private static void resolved(@Nullable List<CodedOperand> operands) {
    if (operands == null) {
      return;
    }
    for (CodedOperand operand : operands) {
      List<AtomicCodedOperand> atoms = operand.atoms();
      if (atoms == null) {
        throw CodedCompositionException.invalidRule("An intersection lists at least two operands");
      }
      for (AtomicCodedOperand atom : atoms) {
        ResolvedRules rules = atom instanceof ReferenceOperand reference ? reference.getResolved() : null;
        if (rules != null) {
          if (rules.getValues() == null) {
            throw CodedCompositionException.malformedSnapshot(
                "The resolved rules of " + ((ReferenceOperand) atom).label() + " state no values");
          }
          resolved(rules.getValues());
          resolved(rules.getExclude());
        }
      }
    }
  }
}
