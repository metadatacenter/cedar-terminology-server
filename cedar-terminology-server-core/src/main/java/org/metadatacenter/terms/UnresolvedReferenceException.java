package org.metadatacenter.terms;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.ReferenceOperand;

/**
 * Thrown when a composed constraint refers to a value constraint without carrying its resolved rules.
 *
 * <p>A terminology call is stateless and cannot read the referenced revision. Treating the reference as admitting
 * nothing would drop an exclusion or empty an intersection, and treating it as admitting everything would do the
 * opposite, so search and retrieval refuse the request instead. The routes answer 422 with the
 * {@code unresolved-reference} reason.
 */
public final class UnresolvedReferenceException extends UnsupportedConstraintException {

  public UnresolvedReferenceException(ReferenceOperand reference) {
    super(ComposedRule.unresolvedMessage(reference));
  }
}
