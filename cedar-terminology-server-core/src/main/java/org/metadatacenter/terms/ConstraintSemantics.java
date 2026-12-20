package org.metadatacenter.terms;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.BranchValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.store.BranchOperator;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What a branch's operator and depth and a field's {@code includeInactive} mean, read the same way by
 * search, retrieval and the membership check.
 *
 * <p>Each answers which terms a constraint admits. When they read a constraint differently, a field
 * offers a term its own check refuses, or refuses one it never offered.
 */
public final class ConstraintSemantics {

  private ConstraintSemantics() {
  }

  /** The operator a branch applies: the one it states, or {@code is-a}. */
  public static BranchOperator operator(BranchValueConstraint branch) {
    String text = branch.effectiveOperator();
    return BranchOperator.fromText(text)
        .orElseThrow(() -> new IllegalArgumentException("Unknown branch operator: " + text));
  }

  /** How many levels below its base term a branch reaches; zero for every level. */
  public static int maxDepth(BranchValueConstraint branch) {
    Integer depth = branch.getMaxDepth();
    return depth == null || depth < 0 ? 0 : depth;
  }

  /** Whether any branch a field names states {@code descendant-leaf}, which BioPortal cannot answer. */
  public static boolean needsLeaves(@Nullable ValueConstraints constraints) {
    if (constraints == null || constraints.getBranches() == null) {
      return false;
    }
    return constraints.getBranches().stream().anyMatch(b -> operator(b) == BranchOperator.DESCENDANT_LEAF);
  }

  /**
   * The refusal for a {@code descendant-leaf} branch only BioPortal can answer.
   *
   * BioPortal has no query for a branch's leaves. Answering with every descendant would offer terms
   * the membership check refuses, so the request is refused instead.
   */
  public static UnsupportedConstraintException leavesUnsupported(BranchValueConstraint branch) {
    return new UnsupportedConstraintException("The branch " + branch.getUri() + " in " + branch.getAcronym()
        + " states the descendant-leaf operator, which only a locally served snapshot can apply, and "
        + branch.getAcronym() + " is not served locally.");
  }

  /** The results a field admits: all of them, or the active ones when it admits no inactive term. */
  public static List<SearchResult> admitted(List<SearchResult> results, boolean includeInactive) {
    return includeInactive ? results : results.stream().filter(r -> !r.isObsolete()).toList();
  }
}
