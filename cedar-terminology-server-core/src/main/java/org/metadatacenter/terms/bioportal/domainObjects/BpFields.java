package org.metadatacenter.terms.bioportal.domainObjects;

import org.jspecify.annotations.Nullable;

/** Reads the members BioPortal sends with every resource of a kind. */
final class BpFields {

  private BpFields() {
  }

  /**
   * A member BioPortal sends with every resource of this kind, such as {@code @id}. A resource that
   * lacks one is refused with a message naming the member, rather than failing later where the
   * value is first used.
   */
  static String required(@Nullable String value, String member, Object resource) {
    if (value == null)
      throw new IllegalStateException("BioPortal returned a " + resource.getClass().getSimpleName() + " without " + member);
    return value;
  }
}
