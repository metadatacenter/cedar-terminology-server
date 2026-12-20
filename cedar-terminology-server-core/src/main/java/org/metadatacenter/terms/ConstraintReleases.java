package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.AtomicCodedOperand;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.BranchValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ClassValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.OntologyValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueSetValueConstraint;
import org.metadatacenter.terms.store.ReleaseSelector;

/**
 * The release a constraint names, as a {@link ReleaseSelector}.
 *
 * <p>A version mapping pins one release by its id and resolves exactly: a missing release is unavailable, never
 * replaced by a tag, a date, a declared version or the latest release. A grouped entry may instead carry a legacy
 * bare string, which is read as a selector: text with the form of a content identity is still exact, and other text
 * is a discovery request.
 */
public final class ConstraintReleases {

  private ConstraintReleases() { }

  public static ReleaseSelector of(OntologyValueConstraint c) {
    return of(c.getVersion(), c.versionIsSelectorText());
  }

  public static ReleaseSelector of(BranchValueConstraint c) {
    return of(c.getVersion(), c.versionIsSelectorText());
  }

  public static ReleaseSelector of(ValueSetValueConstraint c) {
    return of(c.getVersion(), c.versionIsSelectorText());
  }

  public static ReleaseSelector of(ClassValueConstraint c) {
    return of(c.getVersion(), c.versionIsSelectorText());
  }

  /** A composed operand's release; only a mapping pins one, so its id is always exact. */
  public static ReleaseSelector of(AtomicCodedOperand atom) {
    return ReleaseSelector.pin(ComposedRule.version(atom));
  }

  /** The selector for an id read from a mapping ({@code selectorText} false) or from a bare string. */
  public static ReleaseSelector of(@Nullable String id, boolean selectorText) {
    return selectorText ? ReleaseSelector.parse(id) : ReleaseSelector.pin(id);
  }
}
