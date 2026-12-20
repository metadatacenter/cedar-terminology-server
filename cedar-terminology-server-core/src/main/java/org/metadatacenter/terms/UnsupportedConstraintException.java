package org.metadatacenter.terms;

/**
 * Thrown when the only backend able to answer a value constraint cannot apply what it states.
 *
 * BioPortal has no query for the leaves of a branch, so a {@code descendant-leaf} branch that only
 * BioPortal can answer is refused rather than answered with every descendant, leaves or not. The
 * request is well formed and names a real source, so the routes answer 422 rather than 400.
 *
 * <p>This is an {@link UnsupportedOperationException}, so the membership check reports the constraint
 * as unverifiable rather than as failed. The router falls back to BioPortal only on an exception from
 * the local backend, which never throws this one, so it reaches the route.
 */
public class UnsupportedConstraintException extends UnsupportedOperationException {

  public UnsupportedConstraintException(String message) {
    super(message);
  }
}
