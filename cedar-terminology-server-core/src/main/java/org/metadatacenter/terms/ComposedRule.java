package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.AtomicCodedOperand;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.BranchOperand;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ClassOperand;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.CodedOperand;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.OntologyOperand;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ReferenceOperand;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ResolvedRules;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;

import java.util.ArrayList;
import java.util.List;

/**
 * A composed coded rule as search, retrieval, verification and evaluation read it.
 *
 * <p>The rule admits {@code (⋃ values) \ (⋃ exclude)}, where an intersection admits what every one of its operands
 * admits. Each rule decides on its own whether it admits inactive terms. A reference's resolved rules are a rule
 * of their own: they are evaluated with their own flag, so a referring rule that admits inactive terms never widens
 * them, and the referring rule then removes every inactive term they admit unless it admits inactive terms itself.
 *
 * @param values          the operands whose union the rule admits
 * @param exclude         the operands whose terms the rule removes
 * @param includeInactive whether the rule admits a term its source marks inactive
 */
public record ComposedRule(List<CodedOperand> values, List<CodedOperand> exclude, boolean includeInactive) {

  public ComposedRule {
    values = List.copyOf(values);
    exclude = List.copyOf(exclude);
  }

  /** The rule a field's composed value constraints state. */
  public static ComposedRule of(ValueConstraints constraints) {
    return new ComposedRule(constraints.getValues(), constraints.getExclude(), constraints.isIncludeInactive());
  }

  /** The rule a reference's resolved rules state. */
  public static ComposedRule of(ResolvedRules rules) {
    return new ComposedRule(rules.getValues(), rules.getExclude(), rules.isIncludeInactive());
  }

  /** The rule a resolved reference carries, or null when the reference is unresolved. */
  public static @Nullable ComposedRule resolved(ReferenceOperand reference) {
    ResolvedRules rules = reference.getResolved();
    return rules == null ? null : of(rules);
  }

  /**
   * Every class, branch and ontology operand at any depth, in document order: values before exclusions, each
   * intersection's operands in order, and each resolved reference's operands in its place. An unresolved reference
   * contributes none; {@link #unresolved()} lists it.
   */
  public List<AtomicCodedOperand> sources() {
    List<AtomicCodedOperand> found = new ArrayList<>();
    collect(this, found, new ArrayList<>());
    return found;
  }

  /** Every reference at any depth that carries no resolved rules, in document order. */
  public List<ReferenceOperand> unresolved() {
    List<ReferenceOperand> found = new ArrayList<>();
    collect(this, new ArrayList<>(), found);
    return found;
  }

  private static void collect(ComposedRule rule, List<AtomicCodedOperand> sources, List<ReferenceOperand> unresolved) {
    for (List<CodedOperand> operands : List.of(rule.values(), rule.exclude())) {
      for (CodedOperand operand : operands) {
        for (AtomicCodedOperand atom : operand.atoms()) {
          if (atom instanceof ReferenceOperand reference) {
            ComposedRule nested = resolved(reference);
            if (nested == null) {
              unresolved.add(reference);
            } else {
              collect(nested, sources, unresolved);
            }
          } else {
            sources.add(atom);
          }
        }
      }
    }
  }

  /**
   * A class, branch or ontology operand as the grouped constraints every backend already answers, admitting
   * inactive terms exactly when {@code includeInactive}.
   */
  public static ValueConstraints part(AtomicCodedOperand atom, boolean includeInactive) {
    return switch (atom) {
      case ClassOperand c ->
          ValueConstraints.part(List.of(), List.of(), List.of(), List.of(c.asConstraint()), includeInactive);
      case BranchOperand b ->
          ValueConstraints.part(List.of(), List.of(b.asConstraint()), List.of(), List.of(), includeInactive);
      case OntologyOperand o ->
          ValueConstraints.part(List.of(o.asConstraint()), List.of(), List.of(), List.of(), includeInactive);
      case ReferenceOperand ignored ->
          throw new IllegalArgumentException("A reference has no grouped form; evaluate its resolved rules instead");
    };
  }

  /** The vocabulary acronym an operand names. */
  public static String acronym(AtomicCodedOperand atom) {
    return switch (atom) {
      case ClassOperand c -> c.getSourceAcronym();
      case BranchOperand b -> b.getSourceAcronym();
      case OntologyOperand o -> o.getSourceAcronym();
      case ReferenceOperand ignored -> throw new IllegalArgumentException("A reference names no vocabulary");
    };
  }

  /** The source system an operand names, or null for BioPortal. */
  public static @Nullable String sourceSystem(AtomicCodedOperand atom) {
    return switch (atom) {
      case ClassOperand c -> c.getSourceSystem();
      case BranchOperand b -> b.getSourceSystem();
      case OntologyOperand o -> o.getSourceSystem();
      case ReferenceOperand ignored -> throw new IllegalArgumentException("A reference names no source system");
    };
  }

  /** The release an operand pins, or null when it reads the latest. */
  public static @Nullable String version(AtomicCodedOperand atom) {
    var spec = switch (atom) {
      case ClassOperand c -> c.getVersion();
      case BranchOperand b -> b.getVersion();
      case OntologyOperand o -> o.getVersion();
      case ReferenceOperand ignored -> null;
    };
    return spec == null ? null : spec.id();
  }

  /** The refusal for a reference a stateless terminology call cannot evaluate. */
  public static String unresolvedMessage(ReferenceOperand reference) {
    return "The referenced value constraint " + reference.label() + " carries no resolved rules. A terminology call "
        + "cannot read the referenced revision, so the terms it admits or removes cannot be evaluated.";
  }
}
