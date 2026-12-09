package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;

/** A declared branch/value-set root is absent, rather than a valid source with no members. */
public final class UnresolvedConstraintException extends RuntimeException {
  public UnresolvedConstraintException(@Nullable String ontology, @Nullable String iri) {
    super("The constraint root " + iri + " does not exist in the requested snapshot of " + ontology + ".");
  }
}
