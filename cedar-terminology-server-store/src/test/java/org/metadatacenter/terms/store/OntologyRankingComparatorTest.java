package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.CatalogStore.OntologyPrior;
import org.metadatacenter.terms.store.CatalogStore.OntologySizeStats;
import org.metadatacenter.terms.store.CatalogStore.RankingSnapshot;
import org.metadatacenter.terms.store.OntologyRankingComparator.Candidate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The ordering of Ontologies-tab discovery results: the three name tiers, and within each tier the
 * retirement, prior, match-count, size, native-ratio and title tie-breaks, ending in the acronym.
 */
public class OntologyRankingComparatorTest {

  private static OntologyPrior prior(String acronym, double score, boolean retired) {
    return new OntologyPrior(acronym, score, retired, "{}", "v1", "2026-12-01T00:00:00Z");
  }

  private static RankingSnapshot snapshot(Map<String, OntologyPrior> priors) {
    return snapshot(priors, Map.of(), 0.0);
  }

  private static RankingSnapshot snapshot(Map<String, OntologyPrior> priors, Map<String, OntologySizeStats> stats,
                                          double averageClassCount) {
    return new RankingSnapshot(priors, Map.of(), "v1", "2026-12-01T00:00:00Z", stats, averageClassCount);
  }

  /**
   * Sorts the candidates from both the given and the reversed order, checking that every pair compares
   * antisymmetrically and that the two sorts agree, and returns the acronyms in sorted order.
   */
  private static List<String> order(OntologyRankingComparator comparator, Candidate... candidates) {
    for (Candidate a : candidates) {
      assertEquals(0, comparator.compare(a, a), a + " does not compare equal to itself");
      for (Candidate b : candidates) {
        assertEquals(Integer.signum(comparator.compare(a, b)), -Integer.signum(comparator.compare(b, a)),
            a + " and " + b + " compare asymmetrically");
      }
    }
    List<Candidate> forward = new ArrayList<>(List.of(candidates));
    forward.sort(comparator);
    List<Candidate> backward = new ArrayList<>(List.of(candidates));
    Collections.reverse(backward);
    backward.sort(comparator);
    assertEquals(forward, backward, "the order depends on the input order");
    return forward.stream().map(Candidate::acronym).toList();
  }

  @Test
  public void exactAcronymsOrderByPriorThenMatchCountThenAcronym() {
    var comparator = new OntologyRankingComparator(snapshot(Map.of(
        "Go", prior("Go", 0.9, false),
        "go", prior("go", 0.5004, false),
        "GO", prior("GO", 0.5, false),
        "gO", prior("gO", 0.5, false),
        "GO-PLUS", prior("GO-PLUS", 1.0, false))), "go");

    assertEquals(List.of("Go", "go", "GO", "gO", "GO-PLUS", "XGO"), order(comparator,
        new Candidate("XGO", "Gene go", 9_000),
        new Candidate("GO-PLUS", "Gene Ontology Plus", 9_000),
        new Candidate("gO", "Gene Ontology", 10),
        new Candidate("GO", "Gene Ontology", 10),
        // Priors equal to three decimal places tie, so the match count decides.
        new Candidate("go", "Gene Ontology", 20),
        new Candidate("Go", "Gene Ontology", 1)));
  }

  @Test
  public void anActiveExactMatchPrecedesARetiredOne() {
    var comparator = new OntologyRankingComparator(snapshot(Map.of(
        "GO", prior("GO", 1.0, true),
        "go", prior("go", 0.1, false))), "go");

    assertEquals(List.of("go", "GO"), order(comparator,
        new Candidate("GO", "Gene Ontology", 50_000),
        new Candidate("go", "Gene Ontology", 1)));
  }

  @Test
  public void prefixMatchesPutMatchedTermsFirstThenOrderByPriorAndMatchCount() {
    var comparator = new OntologyRankingComparator(snapshot(Map.of(
        "CL", prior("CL", 0.9, false),
        "CELLO", prior("CELLO", 0.2, false),
        "CELLX", prior("CELLX", 1.0, false),
        "CELLR", prior("CELLR", 1.0, true))), "cell");

    assertEquals(List.of("CL", "CELLO", "CELLA", "CELLB", "CELLC", "CELLX", "CELLR", "BIO", "ABC"), order(comparator,
        new Candidate("ABC", null, 0),
        new Candidate("BIO", "Biology of the cell", 0),
        new Candidate("CELLR", "Retired cells", 1_000),
        new Candidate("CELLX", "No terms matched", 0),
        new Candidate("CELLC", null, 100),
        new Candidate("CELLB", null, 100),
        // 100 and 101 matches add the same quantized log bonus, so the raw count decides.
        new Candidate("CELLA", null, 101),
        new Candidate("CELLO", "Cell Line Ontology", 500),
        // The name, not the acronym, puts CL in the prefix tier.
        new Candidate("CL", "Cell Ontology", 5)));
  }

  @Test
  public void largeOntologiesAreDampenedByTheirSizeRelativeToTheAverage() {
    Map<String, OntologySizeStats> stats = Map.of(
        "ZSMALL", new OntologySizeStats(100, 100),
        "ABIG", new OntologySizeStats(10_000, 10_000),
        "MZERO", new OntologySizeStats(0, 0));
    Candidate[] candidates = {
        new Candidate("ABIG", null, 10),
        new Candidate("MZERO", null, 10),
        new Candidate("NONE", null, 10),
        new Candidate("ZSMALL", null, 10)};

    assertEquals(List.of("ZSMALL", "MZERO", "NONE", "ABIG"),
        order(new OntologyRankingComparator(snapshot(Map.of(), stats, 1_000.0), "anatomy"), candidates));
    // Without an average class count there is nothing to normalize against, so the four tie on fit.
    assertEquals(List.of("ABIG", "MZERO", "NONE", "ZSMALL"),
        order(new OntologyRankingComparator(snapshot(Map.of(), stats, 0.0), "anatomy"), candidates));
  }

  @Test
  public void matchesCountLessInAnOntologyOfMostlyImportedTerms() {
    var comparator = new OntologyRankingComparator(snapshot(Map.of(), Map.of(
        "ZNATIVE", new OntologySizeStats(1_000, 1_000),
        "AIMPORT", new OntologySizeStats(1_000, 0)), 1_000.0), "anatomy");

    assertEquals(List.of("ZNATIVE", "AIMPORT"), order(comparator,
        new Candidate("AIMPORT", null, 10),
        new Candidate("ZNATIVE", null, 10)));
  }

  @Test
  public void containsMatchesOrderByPriorWeightedFitThenMatchCount() {
    var comparator = new OntologyRankingComparator(snapshot(Map.of(
        "ZFLAG", prior("ZFLAG", 0.9, false),
        "AFOCUS", prior("AFOCUS", 0.1, false),
        "ARET", prior("ARET", 1.0, true))), "anatomy");

    assertEquals(List.of("ZHUGE", "AHUGE", "ZFLAG", "AFOCUS", "ARET"), order(comparator,
        new Candidate("ARET", null, 1_000),
        new Candidate("AHUGE", null, 1_000_000),
        // Both fits saturate to the same quantized score, so the raw count decides.
        new Candidate("ZHUGE", null, 1_000_001),
        new Candidate("AFOCUS", null, 10),
        new Candidate("ZFLAG", null, 10)));
  }

  @Test
  public void aWholeWordInTheTitleLiftsAnOntologyWithFewMatchingTerms() {
    Candidate[] candidates = {
        new Candidate("AA", "Neuroanatomy Ontology", 0),
        new Candidate("BB", "Plain", 10),
        new Candidate("CC", "   ", 0),
        new Candidate("DD", null, 0),
        new Candidate("MM", "Mouse anatomy", 10),
        new Candidate("ZZ", "Uber-Anatomy (Ontology)", 0)};

    List<String> expected = List.of("MM", "ZZ", "BB", "AA", "CC", "DD");
    assertEquals(expected, order(new OntologyRankingComparator(RankingSnapshot.EMPTY, "anatomy"), candidates));
    // Punctuation and case in the query are ignored when matching title words.
    assertEquals(expected, order(new OntologyRankingComparator(RankingSnapshot.EMPTY, " Anatomy. "), candidates));
    // A query of punctuation alone has no word to find in a title.
    assertEquals(List.of("BB", "MM", "AA", "CC", "DD", "ZZ"),
        order(new OntologyRankingComparator(RankingSnapshot.EMPTY, "--"), candidates));
  }

  @Test
  public void aBlankQueryRanksEverythingByFitAlone() {
    Candidate[] candidates = {
        new Candidate("A", "a", 1),
        new Candidate("B", "b", 5),
        new Candidate("C", "c", 5)};

    assertEquals(List.of("B", "C", "A"), order(new OntologyRankingComparator(RankingSnapshot.EMPTY, "   "), candidates));
  }

  @Test
  @SuppressWarnings("NullAway")
  public void aMissingSnapshotOrQueryIsTreatedAsEmpty() {
    Candidate[] candidates = {
        new Candidate("A", "a", 1),
        new Candidate("B", "b", 5),
        new Candidate("C", "c", 5)};

    assertEquals(List.of("B", "C", "A"), order(new OntologyRankingComparator(null, null), candidates));
  }
}
