package org.metadatacenter.terms.store;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CatalogStore.OntologyPrior;
import org.metadatacenter.terms.store.CatalogStore.RankingSnapshot;
import org.metadatacenter.terms.store.SearchIndexStore.IndexHit;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedName;

/**
 * Deterministic ordering of ontology hits that share the same folded label.
 *
 * <p>Precedence:
 * <ol>
 *   <li>Live term before obsolete term.</li>
 *   <li>Active ontology before retired ontology.</li>
 *   <li>Defining (native) ontology before importing/aggregating ontology.</li>
 *   <li>Per-hit match strength (exact {@code prefLabel} before {@code label} before {@code synonym}).</li>
 *   <li>Materialized ontology prior (quantized to 3 decimal places), paired with non-blank concept
 *       definition bonus and (for branch folds) a capped logarithmic branch-breadth bonus that
 *       saturates at 1,000 descendants.</li>
 *   <li>For branch folds ({@code branchBreadthBonus > 0}), higher {@code descendantCount} first
 *       (also orders polyhierarchy duplicates within the same ontology).</li>
 *   <li>Alphabetical {@code acronym}, then {@code iri}.</li>
 * </ol>
 */
public final class TermFoldComparator implements Comparator<TermFoldComparator.Candidate> {

  /** Saturation point ({@code log10(1000) = 3.0}) for the branch-breadth bonus. */
  public static final double BRANCH_BREADTH_CAP_LOG10 = 3.0;

  public record Candidate(
      String acronym,
      String iri,
      boolean obsolete,
      int bestMatchRank,
      boolean hasDefinition,
      int descendantCount) {

    public Candidate(String acronym, String iri, boolean obsolete, int bestMatchRank, boolean hasDefinition) {
      this(acronym, iri, obsolete, bestMatchRank, hasDefinition, 0);
    }
  }

  private final RankingSnapshot snapshot;
  private final boolean definitionBeforePrior;
  private final double definitionBonus;
  private final double branchBreadthBonus;

  public TermFoldComparator(RankingSnapshot snapshot) {
    this(snapshot, false, 0.0, 0.0);
  }

  public TermFoldComparator(RankingSnapshot snapshot, boolean definitionBeforePrior) {
    this(snapshot, definitionBeforePrior, 0.0, 0.0);
  }

  public TermFoldComparator(RankingSnapshot snapshot, boolean definitionBeforePrior, double definitionBonus) {
    this(snapshot, definitionBeforePrior, definitionBonus, 0.0);
  }

  public TermFoldComparator(RankingSnapshot snapshot, boolean definitionBeforePrior, double definitionBonus,
                            double branchBreadthBonus) {
    this.snapshot = snapshot == null ? RankingSnapshot.EMPTY : snapshot;
    this.definitionBeforePrior = definitionBeforePrior;
    this.definitionBonus = Math.max(0.0, definitionBonus);
    this.branchBreadthBonus = Math.max(0.0, branchBreadthBonus);
  }

  @Override
  public int compare(Candidate a, Candidate b) {
    int c = Boolean.compare(a.obsolete(), b.obsolete());
    if (c != 0) return c;

    OntologyPrior pa = snapshot.priors().get(a.acronym());
    OntologyPrior pb = snapshot.priors().get(b.acronym());
    boolean retiredA = pa != null && pa.retired();
    boolean retiredB = pb != null && pb.retired();
    c = Boolean.compare(retiredA, retiredB);
    if (c != 0) return c;

    boolean defOntA = DefiningOntologyMatcher.isDefining(a.acronym(), a.iri(), snapshot.basePrefixes());
    boolean defOntB = DefiningOntologyMatcher.isDefining(b.acronym(), b.iri(), snapshot.basePrefixes());
    c = Boolean.compare(!defOntA, !defOntB);
    if (c != 0) return c;

    c = Integer.compare(a.bestMatchRank(), b.bestMatchRank());
    if (c != 0) return c;

    double baseA = pa == null ? 0.0 : pa.priorScore();
    double baseB = pb == null ? 0.0 : pb.priorScore();
    double breadthA = breadthBoost(a.descendantCount());
    double breadthB = breadthBoost(b.descendantCount());
    if (definitionBeforePrior) {
      c = Boolean.compare(!a.hasDefinition(), !b.hasDefinition());
      if (c != 0) return c;
      c = Long.compare(quantize(baseB + breadthB), quantize(baseA + breadthA));
      if (c != 0) return c;
    } else {
      long scoreA = quantize(baseA + (a.hasDefinition() ? definitionBonus : 0.0) + breadthA);
      long scoreB = quantize(baseB + (b.hasDefinition() ? definitionBonus : 0.0) + breadthB);
      c = Long.compare(scoreB, scoreA);
      if (c != 0) return c;
      c = Boolean.compare(!a.hasDefinition(), !b.hasDefinition());
      if (c != 0) return c;
    }

    if (branchBreadthBonus > 0.0) {
      c = Integer.compare(b.descendantCount(), a.descendantCount());
      if (c != 0) return c;
    }

    c = a.acronym().compareTo(b.acronym());
    if (c != 0) return c;
    return a.iri().compareTo(b.iri());
  }

  private double breadthBoost(int descendantCount) {
    if (branchBreadthBonus <= 0.0 || descendantCount <= 1) {
      return 0.0;
    }
    return branchBreadthBonus * Math.min(1.0, Math.log10(descendantCount) / BRANCH_BREADTH_CAP_LOG10);
  }

  /** Adapts this comparator for {@link IndexHit} rows sharing the same folded preferred label. */
  public Comparator<IndexHit> forIndexHits(String query) {
    String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    return Comparator.comparing(hit -> toCandidate(hit, needle), this);
  }

  public static Candidate toCandidate(IndexHit hit, String lowerQuery) {
    var term = hit.term();
    boolean hasDef = term.definition() != null && !term.definition().isBlank();
    int matchRank = bestMatchRank(hit.matched(), lowerQuery);
    return new Candidate(term.acronym(), term.iri(), term.obsolete(), matchRank, hasDef, term.descendantCount());
  }

  /**
   * Per-hit match strength across the names that matched {@code lowerQuery} (lower is stronger).
   */
  public static int bestMatchRank(List<IndexedName> matched, @Nullable String lowerQuery) {
    if (matched == null || matched.isEmpty()) {
      return 4;
    }
    String q = lowerQuery == null ? "" : lowerQuery;
    int best = 4;
    for (IndexedName name : matched) {
      String prop = name.property() == null ? "" : name.property();
      boolean exact = !q.isEmpty() && name.value() != null
          && name.value().trim().toLowerCase(Locale.ROOT).equals(q);
      int rank;
      if (exact && "prefLabel".equals(prop)) {
        rank = 0;
      } else if (exact && "label".equals(prop)) {
        rank = 1;
      } else if (exact && "synonym".equals(prop)) {
        rank = 2;
      } else if ("prefLabel".equals(prop)) {
        rank = 3;
      } else {
        rank = 4;
      }
      if (rank < best) {
        best = rank;
      }
    }
    return best;
  }

  private static long quantize(double score) {
    return Math.round(score * 1000.0);
  }
}
