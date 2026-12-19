package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.CatalogStore.OntologyPrior;
import org.metadatacenter.terms.store.CatalogStore.RankingSnapshot;
import org.metadatacenter.terms.store.SearchIndexStore.IndexHit;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedName;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedTerm;
import org.metadatacenter.terms.store.TermFoldComparator.Candidate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ordering of hits that share a folded label: obsolescence, retirement, defining ontology, match
 * strength, prior with its definition and branch-breadth bonuses, descendant count, acronym and IRI.
 * Also covers how an index hit becomes a candidate and how its match strength is ranked.
 */
public class TermFoldComparatorTest {

  private static final String OBO = "http://purl.obolibrary.org/obo/";

  private static OntologyPrior prior(String acronym, double score, boolean retired) {
    return new OntologyPrior(acronym, score, retired, "{}", "v1", "2026-12-01T00:00:00Z");
  }

  private static RankingSnapshot snapshot(Map<String, OntologyPrior> priors, Map<String, Set<String>> prefixes) {
    return new RankingSnapshot(priors, prefixes, "v1", "2026-12-01T00:00:00Z");
  }

  private static RankingSnapshot priors(OntologyPrior... priors) {
    Map<String, OntologyPrior> byAcronym = new java.util.HashMap<>();
    for (OntologyPrior p : priors) {
      byAcronym.put(p.acronym(), p);
    }
    return snapshot(byAcronym, Map.of());
  }

  private static Candidate candidate(String acronym, String iri) {
    return new Candidate(acronym, iri, false, 0, false);
  }

  /**
   * Sorts the candidates from both the given and the reversed order, checking antisymmetry and that the
   * two sorts agree, and returns them in sorted order.
   */
  private static <T> List<T> order(Comparator<T> comparator, List<T> items) {
    for (T a : items) {
      assertEquals(0, comparator.compare(a, a), a + " does not compare equal to itself");
      for (T b : items) {
        assertEquals(Integer.signum(comparator.compare(a, b)), -Integer.signum(comparator.compare(b, a)),
            a + " and " + b + " compare asymmetrically");
      }
    }
    List<T> forward = new ArrayList<>(items);
    forward.sort(comparator);
    List<T> backward = new ArrayList<>(items);
    Collections.reverse(backward);
    backward.sort(comparator);
    assertEquals(forward, backward, "the order depends on the input order");
    return forward;
  }

  private static List<String> iris(Comparator<Candidate> comparator, Candidate... candidates) {
    return order(comparator, List.of(candidates)).stream().map(Candidate::iri).toList();
  }

  @Test
  public void aLiveTermPrecedesAnObsoleteOneWhateverElseFavoursIt() {
    var comparator = new TermFoldComparator(priors(prior("A", 1.0, false), prior("B", 0.0, true)), false, 0.5);

    assertEquals(List.of("http://ex.org/live", "http://ex.org/obsolete"), iris(comparator,
        new Candidate("A", "http://ex.org/obsolete", true, 0, true),
        new Candidate("B", "http://ex.org/live", false, 4, false)));
  }

  @Test
  public void anActiveOntologyPrecedesARetiredOne() {
    var comparator = new TermFoldComparator(priors(prior("OLD", 1.0, true), prior("NEW", 0.1, false)));

    assertEquals(List.of("http://ex.org/new", "http://ex.org/unranked", "http://ex.org/old"), iris(comparator,
        new Candidate("OLD", "http://ex.org/old", false, 0, true),
        // An ontology without a prior is active, and ranks below one with a higher prior.
        new Candidate("UNRANKED", "http://ex.org/unranked", false, 0, false),
        new Candidate("NEW", "http://ex.org/new", false, 0, false)));
  }

  @Test
  public void theDefiningOntologyPrecedesAnImporter() {
    var snapshot = snapshot(
        Map.of("GO-PLUS", prior("GO-PLUS", 1.0, false), "XYZ", prior("XYZ", 1.0, false)),
        Map.of("EFO", Set.of("http://www.ebi.ac.uk/efo/")));
    var comparator = new TermFoldComparator(snapshot);

    var go = new Candidate("GO", OBO + "GO_0005739", false, 2, false);
    var goPlus = new Candidate("GO-PLUS", OBO + "GO_0005739", false, 0, true);
    assertEquals(List.of(go, goPlus), order(comparator, List.of(goPlus, go)));

    var efo = new Candidate("EFO", "http://www.ebi.ac.uk/efo/EFO_0000311", false, 3, false);
    var xyz = new Candidate("XYZ", "http://www.ebi.ac.uk/efo/EFO_0000311", false, 0, true);
    assertEquals(List.of(efo, xyz), order(comparator, List.of(xyz, efo)));
  }

  @Test
  public void aStrongerMatchPrecedesAHigherPrior() {
    var comparator = new TermFoldComparator(priors(prior("A", 0.1, false), prior("B", 0.9, false)));

    assertEquals(List.of("http://ex.org/a", "http://ex.org/b"), iris(comparator,
        new Candidate("B", "http://ex.org/b", false, 2, true),
        new Candidate("A", "http://ex.org/a", false, 1, false)));
  }

  @Test
  public void byDefaultThePriorWithItsDefinitionBonusDecidesBeforeTheDefinitionItself() {
    var snapshot = priors(prior("HIGH", 0.6, false), prior("LOW", 0.5, false), prior("SAME", 0.5, false),
        prior("TWIN", 0.5, false));
    Candidate high = new Candidate("HIGH", "http://ex.org/high", false, 0, false);
    Candidate low = new Candidate("LOW", "http://ex.org/low", false, 0, true);
    Candidate same = new Candidate("SAME", "http://ex.org/same", false, 0, false);
    Candidate twin = new Candidate("TWIN", "http://ex.org/twin", false, 0, true);
    Candidate twinAgain = new Candidate("TWIN", "http://ex.org/twin-again", false, 0, true);
    List<Candidate> all = List.of(twinAgain, same, high, twin, low);

    // Without a bonus a definition only breaks a tie in prior; acronym and then IRI break the rest.
    assertEquals(List.of(high, low, twin, twinAgain, same), order(new TermFoldComparator(snapshot), all));
    // A bonus large enough lifts the defined terms above a slightly higher prior.
    assertEquals(List.of(low, twin, twinAgain, high, same),
        order(new TermFoldComparator(snapshot, false, 0.2), all));
    // A negative bonus counts as none rather than penalizing a definition.
    assertEquals(List.of(high, low, twin, twinAgain, same),
        order(new TermFoldComparator(snapshot, false, -1.0), all));
  }

  @Test
  public void definitionFirstPutsEveryDefinedTermAheadOfAnyPrior() {
    var snapshot = priors(prior("HIGH", 0.9, false), prior("LOW", 0.1, false), prior("MID", 0.5, false));
    Candidate high = new Candidate("HIGH", "http://ex.org/high", false, 0, false);
    Candidate low = new Candidate("LOW", "http://ex.org/low", false, 0, true);
    Candidate mid = new Candidate("MID", "http://ex.org/mid", false, 0, true);
    Candidate midAgain = new Candidate("MID", "http://ex.org/mid-again", false, 0, true);

    assertEquals(List.of(mid, midAgain, low, high),
        order(new TermFoldComparator(snapshot, true), List.of(low, high, midAgain, mid)));
  }

  @Test
  public void branchBreadthRewardsDescendantsUpToItsCapThenTheCountDecides() {
    List<Candidate> branches = new ArrayList<>();
    for (int count : new int[] {0, 1, 10, 100, 1_000, 5_000}) {
      branches.add(new Candidate("X", "http://ex.org/d" + count, false, 0, false, count));
    }

    assertEquals(List.of("http://ex.org/d5000", "http://ex.org/d1000", "http://ex.org/d100", "http://ex.org/d10",
            "http://ex.org/d1", "http://ex.org/d0"),
        order(new TermFoldComparator(RankingSnapshot.EMPTY, false, 0.0, 0.15), branches).stream()
            .map(Candidate::iri).toList());
    assertEquals(List.of("http://ex.org/d5000", "http://ex.org/d1000", "http://ex.org/d100", "http://ex.org/d10",
            "http://ex.org/d1", "http://ex.org/d0"),
        order(new TermFoldComparator(RankingSnapshot.EMPTY, true, 0.0, 0.15), branches).stream()
            .map(Candidate::iri).toList());

    // Without a breadth bonus, or with a negative one, descendant counts play no part.
    List<String> byIri = List.of("http://ex.org/d0", "http://ex.org/d1", "http://ex.org/d10", "http://ex.org/d100",
        "http://ex.org/d1000", "http://ex.org/d5000");
    assertEquals(byIri, order(new TermFoldComparator(RankingSnapshot.EMPTY, false, 0.0, 0.0), branches).stream()
        .map(Candidate::iri).toList());
    assertEquals(byIri, order(new TermFoldComparator(RankingSnapshot.EMPTY, false, 0.0, -0.5), branches).stream()
        .map(Candidate::iri).toList());
  }

  @Test
  public void theBreadthBonusAddsToThePrior() {
    var snapshot = priors(prior("NARROW", 0.55, false), prior("BROAD", 0.5, false));
    Candidate narrow = new Candidate("NARROW", "http://ex.org/narrow", false, 0, false, 2);
    Candidate broad = new Candidate("BROAD", "http://ex.org/broad", false, 0, false, 1_000);

    assertEquals(List.of(narrow, broad), order(new TermFoldComparator(snapshot), List.of(broad, narrow)));
    assertEquals(List.of(broad, narrow),
        order(new TermFoldComparator(snapshot, false, 0.0, 0.15), List.of(narrow, broad)));
  }

  @Test
  @SuppressWarnings("NullAway")
  public void aMissingSnapshotIsTreatedAsEmpty() {
    var comparator = new TermFoldComparator(null);

    assertEquals(List.of("http://ex.org/a", "http://ex.org/b"), iris(comparator,
        candidate("B", "http://ex.org/b"),
        candidate("A", "http://ex.org/a")));
  }

  @Test
  public void anIndexHitBecomesACandidateCarryingItsDefinitionAndBreadth() {
    var defined = new IndexHit(new IndexedTerm("DOID", OBO + "DOID_1909", "melanoma", false, null, true, 42, null,
        null, "A malignant neoplasm."), List.of(new IndexedName("prefLabel", "en", "Melanoma")));
    var blank = new IndexHit(new IndexedTerm("NCIT", "http://ex.org/C3224", "Melanoma", true, null, false, 0, null,
        null, "   "), List.of(new IndexedName("synonym", null, "melanoma")));
    var undefined = new IndexHit(new IndexedTerm("MESH", "http://ex.org/D008545", "Melanoma", false, null, false, 0),
        List.of());

    assertEquals(new Candidate("DOID", OBO + "DOID_1909", false, 0, true, 42),
        TermFoldComparator.toCandidate(defined, "melanoma"));
    assertEquals(new Candidate("NCIT", "http://ex.org/C3224", true, 2, false, 0),
        TermFoldComparator.toCandidate(blank, "melanoma"));
    assertEquals(new Candidate("MESH", "http://ex.org/D008545", false, 4, false, 0),
        TermFoldComparator.toCandidate(undefined, "melanoma"));
  }

  @Test
  @SuppressWarnings("NullAway")
  public void indexHitsAreOrderedByTheTrimmedLowercasedQuery() {
    var preferred = new IndexHit(new IndexedTerm("ZZZ", "http://ex.org/z", "Melanoma", false, null, false, 0),
        List.of(new IndexedName("prefLabel", "en", "Melanoma")));
    var synonym = new IndexHit(new IndexedTerm("AAA", "http://ex.org/a", "Melanoma", false, null, false, 0),
        List.of(new IndexedName("synonym", "en", "melanoma")));
    var comparator = new TermFoldComparator(RankingSnapshot.EMPTY);

    assertEquals(List.of(preferred, synonym),
        order(comparator.forIndexHits("  MELANOMA "), List.of(synonym, preferred)));
    // With no query nothing matches exactly, and a preferred label still outranks a synonym.
    assertEquals(List.of(preferred, synonym), order(comparator.forIndexHits(null), List.of(synonym, preferred)));
    assertEquals(List.of(preferred, synonym), order(comparator.forIndexHits(""), List.of(synonym, preferred)));
  }

  @Test
  public void matchStrengthRanksExactPreferredLabelThenLabelThenSynonymThenAnyPreferredLabel() {
    assertEquals(0, TermFoldComparator.bestMatchRank(List.of(new IndexedName("prefLabel", "en", " MELANOMA ")),
        "melanoma"));
    assertEquals(1, TermFoldComparator.bestMatchRank(List.of(new IndexedName("label", "fr", "Melanoma")),
        "melanoma"));
    assertEquals(2, TermFoldComparator.bestMatchRank(List.of(new IndexedName("synonym", null, "melanoma")),
        "melanoma"));
    assertEquals(3, TermFoldComparator.bestMatchRank(List.of(new IndexedName("prefLabel", "en", "skin melanoma")),
        "melanoma"));
    assertEquals(4, TermFoldComparator.bestMatchRank(List.of(new IndexedName("synonym", null, "skin melanoma")),
        "melanoma"));
    assertEquals(4, TermFoldComparator.bestMatchRank(List.of(new IndexedName("altLabel", null, "melanoma")),
        "melanoma"));
    assertEquals(4, TermFoldComparator.bestMatchRank(List.of(), "melanoma"));

    // The strongest of several names counts.
    assertEquals(1, TermFoldComparator.bestMatchRank(List.of(
        new IndexedName("synonym", null, "melanoma"),
        new IndexedName("prefLabel", "en", "malignant melanoma"),
        new IndexedName("label", "en", "melanoma")), "melanoma"));
  }

  @Test
  @SuppressWarnings("NullAway")
  public void matchStrengthToleratesMissingNamesPropertiesValuesAndQueries() {
    assertEquals(4, TermFoldComparator.bestMatchRank(null, "melanoma"));
    assertEquals(3, TermFoldComparator.bestMatchRank(List.of(new IndexedName("prefLabel", "en", "melanoma")), null));
    assertEquals(4, TermFoldComparator.bestMatchRank(List.of(new IndexedName("label", "en", "melanoma")), null));
    assertEquals(4, TermFoldComparator.bestMatchRank(List.of(new IndexedName("label", "en", "melanoma")), ""));
    assertEquals(4, TermFoldComparator.bestMatchRank(List.of(new IndexedName(null, "en", "melanoma")), "melanoma"));
    assertEquals(3, TermFoldComparator.bestMatchRank(List.of(new IndexedName("prefLabel", "en", null)), "melanoma"));
  }

  @Test
  public void theBreadthCapSaturatesAtOneThousandDescendants() {
    assertEquals(3.0, TermFoldComparator.BRANCH_BREADTH_CAP_LOG10);
    var comparator = new TermFoldComparator(RankingSnapshot.EMPTY, false, 0.0, 0.3);
    Candidate thousand = new Candidate("A", "http://ex.org/a", false, 0, false, 1_000);
    Candidate million = new Candidate("B", "http://ex.org/b", false, 0, false, 1_000_000);
    // Saturated breadth ties, so the larger count wins only through the descendant tie-break.
    assertTrue(comparator.compare(million, thousand) < 0);
    assertFalse(new TermFoldComparator(RankingSnapshot.EMPTY).compare(million, thousand) < 0);
  }
}
