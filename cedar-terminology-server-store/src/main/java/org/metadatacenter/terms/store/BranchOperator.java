package org.metadatacenter.terms.store;

import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Which terms of the subtree below a branch's base term the branch admits.
 *
 * <ul>
 *   <li>{@link #IS_A} admits the base term and every term below it. A branch that states no operator
 *       means this.</li>
 *   <li>{@link #DESCENDANT_OF} admits every term below the base term, but not the base term itself.</li>
 *   <li>{@link #DESCENDANT_LEAF} admits the terms below the base term that have no children.</li>
 * </ul>
 *
 * "Below" is counted over the direct edges {@link SnapshotStore#children} reads, and a leaf is a term
 * {@link SnapshotStore#children} gives no child for, so a search and a membership check agree on both.
 */
public enum BranchOperator {
  IS_A("is-a"),
  DESCENDANT_OF("descendant-of"),
  DESCENDANT_LEAF("descendant-leaf");

  private final String text;

  BranchOperator(String text) {
    this.text = text;
  }

  /** The operator's wire token, such as {@code descendant-of}. */
  public String text() {
    return text;
  }

  /** Whether the base term itself is admitted. */
  public boolean admitsBase() {
    return this == IS_A;
  }

  /** The operator the token spells exactly, or empty for any other string, null included. */
  public static Optional<BranchOperator> fromText(@Nullable String text) {
    for (BranchOperator operator : values()) {
      if (operator.text.equals(text)) {
        return Optional.of(operator);
      }
    }
    return Optional.empty();
  }

  @Override
  public String toString() {
    return text;
  }
}
