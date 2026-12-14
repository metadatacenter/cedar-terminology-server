package org.metadatacenter.terms.pinnedlab;

/**
 * Baseline paths and short-query acceleration alternatives evaluated on immutable pinned snapshots.
 */
public enum StrategyKind {
  /** Unmodified SnapshotStore without any auxiliary index (full table scan + cedar_short_rank). */
  BASELINE_SCAN("baseline_scan", false),
  /** Unmodified SnapshotStore + SnapshotLabelIndex FTS5 trigram companion. */
  BASELINE_TRIGRAM("baseline_trigram", false),
  /** Alternative 1: External local-identifier index + selectivity-capped 1/2-gram label postings + trigram controls. */
  NARROW_GRAM_POSTINGS("narrow_gram_postings", true),
  /** Alternative 2: External local-identifier index + compact 16-codepoint prefix B-tree (prefix-only) + trigram controls. */
  COMPACT_PREFIX("compact_prefix", true),
  /** Alternative 3: External hybrid combining prefix B-tree, tiered rank-ordered early exit, narrow 1/2-gram postings, and trigram controls. */
  HYBRID_TIERED("hybrid_tiered", true);

  private final String id;
  private final boolean usesCustomAux;

  StrategyKind(String id, boolean usesCustomAux) {
    this.id = id;
    this.usesCustomAux = usesCustomAux;
  }

  public String id() {
    return id;
  }

  public boolean usesCustomAux() {
    return usesCustomAux;
  }

  public static StrategyKind fromId(String id) {
    for (StrategyKind kind : values()) {
      if (kind.id.equalsIgnoreCase(id)) return kind;
    }
    throw new IllegalArgumentException("Unknown strategy: " + id);
  }
}
