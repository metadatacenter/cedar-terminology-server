package org.metadatacenter.terms.pinnedlab;

/**
 * Bounded build and selectivity parameters for external short-query auxiliary indexes.
 */
public record AuxBuildConfig(
    double maxPostingFraction,
    double maxCandidateFraction,
    int maxCandidateCount,
    int prefixKeyCodePoints,
    boolean includeTrigram
) {
  public static final AuxBuildConfig DEFAULT = new AuxBuildConfig(0.20, 0.15, 25_000, 16, true);

  public AuxBuildConfig {
    if (maxPostingFraction <= 0.0 || maxPostingFraction > 1.0) {
      throw new IllegalArgumentException("maxPostingFraction must be in (0, 1]");
    }
    if (maxCandidateFraction <= 0.0 || maxCandidateFraction > 1.0) {
      throw new IllegalArgumentException("maxCandidateFraction must be in (0, 1]");
    }
    if (maxCandidateCount < 100) {
      throw new IllegalArgumentException("maxCandidateCount must be >= 100");
    }
    if (prefixKeyCodePoints < 4 || prefixKeyCodePoints > 64) {
      throw new IllegalArgumentException("prefixKeyCodePoints must be in [4, 64]");
    }
  }

  public int maxPostingCount(long totalConcepts) {
    return (int) Math.max(256L, Math.min(Integer.MAX_VALUE, Math.round(totalConcepts * maxPostingFraction)));
  }

  public int maxCandidates(long totalConcepts) {
    long scaled = Math.max(500L, Math.round(totalConcepts * maxCandidateFraction));
    return (int) Math.min(maxCandidateCount, scaled);
  }
}
