package org.metadatacenter.terms.store;

import java.util.Comparator;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CatalogStore.OntologyPrior;
import org.metadatacenter.terms.store.CatalogStore.OntologySizeStats;
import org.metadatacenter.terms.store.CatalogStore.RankingSnapshot;

/**
 * Deterministic, size-dampened ordering for Ontologies-tab discovery results ({@code byMatches = false}).
 *
 * <p>Preserves CEDAR's strong-name tiers while preventing megavocabularies from drowning out focused
 * domain ontologies and preventing retired or obscure prefix matches from eclipsing flagship standards:
 * <ol>
 *   <li><b>Tier 0 — Exact acronym match</b> (e.g. {@code "go"} -> {@code GO} ahead of {@code GO-PLUS}):
 *       active before retired, higher prior, higher match count, alphabetical acronym.</li>
 *   <li><b>Tier 1 — Acronym prefix or name-prefix match</b> (e.g. {@code "cell"} -> {@code CL} ahead of {@code CLO}):
 *       active before retired, matched terms ({@code matchCount > 0}) before 0 matches,
 *       {@code prior + 0.04 * log10(1 + matchCount)}, match count, alphabetical acronym.</li>
 *   <li><b>Tier 2 — Name-contains and term-facet matches</b>:
 *       active before retired, native-adjusted BM25 length-normalized coverage ({@code k1 = 30}, {@code b = 0.75})
 *       combined with a bounded whole-word ontology-title boost (so domain-named standards like
 *       <em>Uber Anatomy Ontology</em> or <em>Human Disease Ontology</em> surface even when their term labels
 *       do not repeat the domain noun), multiplied by {@code 0.25 + 0.75 * prior} so high-prior megavocabularies
 *       only rise when term or title fit is genuinely strong.</li>
 * </ol>
 */
public final class OntologyRankingComparator implements Comparator<OntologyRankingComparator.Candidate> {

  private static final double BM25_K1 = 30.0;
  private static final double BM25_B = 0.75;
  private static final double NATIVE_FLOOR = 0.40;
  private static final double NATIVE_WEIGHT = 0.60;
  private static final double TITLE_WORD_FLOOR = 0.45;
  private static final double TITLE_WORD_BONUS = 0.25;
  private static final double PRIOR_FLOOR = 0.25;
  private static final double PRIOR_WEIGHT = 0.75;
  private static final double TIER1_MATCH_LOG_WEIGHT = 0.04;

  public record Candidate(String acronym, @Nullable String name, int matchCount) {}

  private final RankingSnapshot snapshot;
  private final String needle;
  private final String normalizedNeedleWords;

  public OntologyRankingComparator(@Nullable RankingSnapshot snapshot, String query) {
    this.snapshot = snapshot == null ? RankingSnapshot.EMPTY : snapshot;
    this.needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    this.normalizedNeedleWords = normalizeWords(this.needle);
  }

  @Override
  public int compare(Candidate a, Candidate b) {
    int tierA = tierOf(a);
    int tierB = tierOf(b);
    int c = Integer.compare(tierA, tierB);
    if (c != 0) return c;

    OntologyPrior pa = snapshot.priors().get(a.acronym());
    OntologyPrior pb = snapshot.priors().get(b.acronym());
    boolean retA = pa != null && pa.retired();
    boolean retB = pb != null && pb.retired();
    c = Boolean.compare(retA, retB);
    if (c != 0) return c;

    double priorA = pa == null ? 0.0 : pa.priorScore();
    double priorB = pb == null ? 0.0 : pb.priorScore();

    if (tierA == 0) {
      c = Long.compare(quantize(priorB, 1000.0), quantize(priorA, 1000.0));
      if (c != 0) return c;
      c = Integer.compare(b.matchCount(), a.matchCount());
      if (c != 0) return c;
      return a.acronym().compareTo(b.acronym());
    }

    if (tierA == 1) {
      c = Boolean.compare(a.matchCount() <= 0, b.matchCount() <= 0);
      if (c != 0) return c;
      double sA = priorA + TIER1_MATCH_LOG_WEIGHT * Math.log10(1.0 + Math.max(0, a.matchCount()));
      double sB = priorB + TIER1_MATCH_LOG_WEIGHT * Math.log10(1.0 + Math.max(0, b.matchCount()));
      c = Long.compare(quantize(sB, 1000.0), quantize(sA, 1000.0));
      if (c != 0) return c;
      c = Integer.compare(b.matchCount(), a.matchCount());
      if (c != 0) return c;
      return a.acronym().compareTo(b.acronym());
    }

    double scoreA = tier2Score(a, priorA);
    double scoreB = tier2Score(b, priorB);
    c = Long.compare(quantize(scoreB, 10_000.0), quantize(scoreA, 10_000.0));
    if (c != 0) return c;
    c = Integer.compare(b.matchCount(), a.matchCount());
    if (c != 0) return c;
    return a.acronym().compareTo(b.acronym());
  }

  private int tierOf(Candidate candidate) {
    if (needle.isEmpty()) {
      return 2;
    }
    String acr = candidate.acronym().toLowerCase(Locale.ROOT);
    if (acr.equals(needle)) {
      return 0;
    }
    if (acr.startsWith(needle)) {
      return 1;
    }
    String name = candidate.name();
    if (name != null && name.toLowerCase(Locale.ROOT).startsWith(needle)) {
      return 1;
    }
    return 2;
  }

  private double tier2Score(Candidate candidate, double prior) {
    int m = Math.max(0, candidate.matchCount());
    OntologySizeStats stats = snapshot.sizeStats().get(candidate.acronym());
    double natRatio = stats == null ? 1.0 : stats.nativeRatio();
    double mEff = m * (NATIVE_FLOOR + NATIVE_WEIGHT * natRatio);

    double normLen = 1.0;
    if (stats != null && stats.classCount() > 0 && snapshot.averageClassCount() > 0.0) {
      normLen = (1.0 - BM25_B) + BM25_B * (stats.classCount() / snapshot.averageClassCount());
    }
    double fit = mEff > 0.0 ? mEff / (mEff + BM25_K1 * normLen) : 0.0;

    if (hasWholeWordMatch(candidate.name())) {
      fit = Math.max(fit, TITLE_WORD_FLOOR) + TITLE_WORD_BONUS * fit;
    }
    return fit * (PRIOR_FLOOR + PRIOR_WEIGHT * prior);
  }

  private boolean hasWholeWordMatch(@Nullable String name) {
    if (name == null || name.isBlank() || normalizedNeedleWords.isEmpty()) {
      return false;
    }
    String haystack = " " + normalizeWords(name) + " ";
    return haystack.contains(" " + normalizedNeedleWords + " ");
  }

  private static String normalizeWords(String text) {
    StringBuilder sb = new StringBuilder(text.length());
    boolean prevSpace = true;
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (Character.isLetterOrDigit(ch)) {
        sb.append(Character.toLowerCase(ch));
        prevSpace = false;
      } else if (!prevSpace) {
        sb.append(' ');
        prevSpace = true;
      }
    }
    int len = sb.length();
    if (len > 0 && sb.charAt(len - 1) == ' ') {
      sb.setLength(len - 1);
    }
    return sb.toString();
  }

  private static long quantize(double value, double scale) {
    return Math.round(value * scale);
  }
}
