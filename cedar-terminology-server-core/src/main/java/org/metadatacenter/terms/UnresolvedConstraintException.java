package org.metadatacenter.terms;

/** A declared branch/value-set root is absent, rather than a valid source with no members. */
public final class UnresolvedConstraintException extends RuntimeException {
  public UnresolvedConstraintException(String ontology, String iri) {
    super("The constraint root " + iri + " does not exist in the requested snapshot of " + ontology + ".");
  }
}
