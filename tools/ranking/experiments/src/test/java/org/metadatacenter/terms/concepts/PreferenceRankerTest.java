package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.concepts.PreferenceRanker.Candidate;
import org.metadatacenter.terms.concepts.PreferenceRanker.Decision;
import org.metadatacenter.terms.concepts.PreferenceRanker.Observation;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PreferenceRankerTest {
  private static Candidate def(String src, String iri, String ver) {
    return new Candidate(src, iri, ver, true, false, false, "exact");
  }

  private static Candidate imp(String src, String iri, String ver) {
    return new Candidate(src, iri, ver, false, false, false, "exact");
  }

  private static Candidate obs(String src, String iri, String ver) {
    return new Candidate(src, iri, ver, true, true, false, "exact");
  }

  @Test void promotesUniqueSupportedLeaderAndPreservesAllOtherRowOrder() {
    var training = new ArrayList<>(List.of(
        new Observation("fam1", "heart", "UBERON", "obo:UBERON_0000948", ""),
        new Observation("fam2", "heart", "UBERON", "obo:UBERON_0000948", "v2"),
        new Observation("fam3", "heart", "FMA", "fma:7088", "")));
    var ranker = PreferenceRanker.fit(training);
    // Mutating caller list after fit must not affect frozen model
    training.clear();

    var rows = List.of(
        def("NCIT", "ncit:C12727", "v1"),
        def("FMA", "fma:7088", "v1"),
        def("UBERON", "obo:UBERON_0000948", "v2"),
        def("UBERON", "obo:UBERON_0000948_alt", "v2"),
        imp("WRAPPER", "obo:UBERON_0000948", "v1"));

    Decision d = ranker.rank("heart", rows, 2, 5);
    assertEquals(List.of(2, 0, 1, 3, 4), d.order());
    assertEquals("promoted", d.reason());
    assertEquals(3, d.families());
    assertEquals(2, d.supporters());
    assertEquals("UBERON", d.winner());
    assertThrows(UnsupportedOperationException.class, () -> d.order().add(99));
  }

  @Test void deduplicatesRepeatedFamilyVotesAndSplitsAcrossDistinctEligibleSources() {
    // Repeated choices from fam1 contribute only one vote.
    // fam2 splits its vote equally. With fam3 voting A, both finish on 3/2.
    var ranker = PreferenceRanker.fit(List.of(
        new Observation("fam1", "cell", "SRC_B", "b:1", ""),
        new Observation("fam1", "cell", "SRC_B", "b:1", ""),
        new Observation("fam1", "cell", "SRC_B", "b:2", ""),
        new Observation("fam2", "cell", "SRC_A", "a:1", ""),
        new Observation("fam2", "cell", "SRC_B", "b:1", ""),
        new Observation("fam3", "cell", "SRC_A", "a:1", "")));

    var rows = List.of(def("SRC_A", "a:1", "v1"), def("SRC_B", "b:1", "v1"), def("SRC_B", "b:2", "v1"));
    Decision tie = ranker.rank("cell", rows, 2, 5);
    assertEquals(List.of(0, 1, 2), tie.order());
    assertEquals("tie", tie.reason());
    assertEquals(3, tie.families());
    assertEquals(0, tie.supporters());
    assertEquals("", tie.winner());

    // Exact 3-way vs 2-way fraction tie: 1/3 + 1/3 + 1/3 == 1/2 + 1/2 (no floating drift!)
    var fracRanker = PreferenceRanker.fit(List.of(
        new Observation("f1", "x", "S1", "s1", ""), new Observation("f1", "x", "S3", "s3", ""), new Observation("f1", "x", "S4", "s4", ""),
        new Observation("f2", "x", "S1", "s1", ""), new Observation("f2", "x", "S3", "s3", ""), new Observation("f2", "x", "S4", "s4", ""),
        new Observation("f3", "x", "S1", "s1", ""), new Observation("f3", "x", "S3", "s3", ""), new Observation("f3", "x", "S4", "s4", ""),
        new Observation("f4", "x", "S2", "s2", ""), new Observation("f4", "x", "S5", "s5", ""),
        new Observation("f5", "x", "S2", "s2", ""), new Observation("f5", "x", "S5", "s5", "")));
    var fracRows = List.of(
        def("S1", "s1", "v1"), def("S2", "s2", "v1"), def("S3", "s3", "v1"),
        def("S4", "s4", "v1"), def("S5", "s5", "v1"));
    Decision fracTie = fracRanker.rank("x", fracRows, 1, 5);
    assertEquals(List.of(0, 1, 2, 3, 4), fracTie.order());
    assertEquals("tie", fracTie.reason());
    assertEquals(5, fracTie.families());
    assertEquals("", fracTie.winner());
  }

  @Test void enforcesIriAndPinnedVersionSafeguardsAndIgnoresObsoleteMatches() {
    var ranker = PreferenceRanker.fit(List.of(
        // Wrong IRI for SRC_B
        new Observation("f1", "melanoma", "SRC_B", "b:WRONG", ""),
        // Pinned to v1, but active candidate is v2
        new Observation("f2", "melanoma", "SRC_B", "b:1", "v1"),
        // Matches obsolete row only -> must be ignored
        new Observation("f3", "melanoma", "SRC_OBS", "o:1", ""),
        // Pinned to v2 -> matches active SRC_B v2!
        new Observation("f4", "melanoma", "SRC_B", "b:1", "v2"),
        // Unpinned -> matches active SRC_B v2!
        new Observation("f5", "melanoma", "SRC_B", "b:1", "")));

    var rows = List.of(
        def("SRC_A", "a:1", "v2"),
        def("SRC_B", "b:1", "v2"),
        obs("SRC_OBS", "o:1", "v2"));

    // Only f4 and f5 are eligible (2 families, 2 supporters)
    Decision d = ranker.rank("melanoma", rows, 2, 5);
    assertEquals(List.of(1, 0, 2), d.order());
    assertEquals("promoted", d.reason());
    assertEquals(2, d.families());
    assertEquals(2, d.supporters());
    assertEquals("SRC_B", d.winner());

    // A blocked decision still reports its leading source and support.
    Decision blocked = ranker.rank("melanoma", rows, 3, 5);
    assertEquals(List.of(0, 1, 2), blocked.order());
    assertEquals("below-support", blocked.reason());
    assertEquals(2, blocked.families());
    assertEquals(2, blocked.supporters());
    assertEquals("SRC_B", blocked.winner());
  }

  @Test void respectsContiguousDefiningPrefixMaxRowsAndAlreadyFirstReportingLeader() {
    var ranker = PreferenceRanker.fit(List.of(
        new Observation("f1", "lung", "SRC_WIN", "w:1", ""),
        new Observation("f2", "lung", "SRC_WIN", "w:1", "")));

    // 1. Already first
    var first = List.of(def("SRC_WIN", "w:1", "v1"), def("SRC_A", "a:1", "v1"));
    Decision dFirst = ranker.rank("lung", first, 2, 5);
    assertEquals(List.of(0, 1), dFirst.order());
    assertEquals("already-first", dFirst.reason());
    assertEquals(2, dFirst.supporters());
    assertEquals("SRC_WIN", dFirst.winner());

    // 2. Beyond maxRows (index 3 >= maxRows 3)
    var deep = List.of(
        def("S0", "0", "v1"), def("S1", "1", "v1"), def("S2", "2", "v1"), def("SRC_WIN", "w:1", "v1"));
    Decision dDeep = ranker.rank("lung", deep, 2, 3);
    assertEquals(List.of(0, 1, 2, 3), dDeep.order());
    assertEquals("beyond-max-rows", dDeep.reason());
    assertEquals(2, dDeep.supporters());
    assertEquals("SRC_WIN", dDeep.winner());

    // 3. Behind an imported row -> outside contiguous defining prefix -> never crosses import!
    var afterImport = List.of(
        def("S0", "0", "v1"), imp("IMP", "i:1", "v1"), def("SRC_WIN", "w:1", "v1"));
    Decision dImp = ranker.rank("lung", afterImport, 2, 5);
    assertEquals(List.of(0, 1, 2), dImp.order());
    assertEquals("outside-prefix", dImp.reason());
    assertEquals(2, dImp.supporters());
    assertEquals("SRC_WIN", dImp.winner());

    // 4. Winner itself is imported (defining=false) -> outside-prefix, still reports leader/support
    var winIsImp = List.of(def("S0", "0", "v1"), imp("SRC_WIN", "w:1", "v1"));
    Decision dWinImp = ranker.rank("lung", winIsImp, 2, 5);
    assertEquals(List.of(0, 1), dWinImp.order());
    assertEquals("outside-prefix", dWinImp.reason());
    assertEquals("SRC_WIN", dWinImp.winner());
  }

  @Test void abstainsForIdentifierMissingReleaseMixedMatchAndNoEvidence() {
    var ranker = PreferenceRanker.fit(List.of(
        new Observation("f1", "liver", "SRC_B", "b:1", ""),
        new Observation("f2", "liver", "SRC_B", "b:1", "")));

    // Identifier lookup
    var idRows = List.of(
        new Candidate("SRC_A", "a:1", "v1", true, false, true, "identifier"),
        new Candidate("SRC_B", "b:1", "v1", true, false, false, "identifier"));
    Decision dId = ranker.rank("liver", idRows, 2, 5);
    assertEquals(List.of(0, 1), dId.order());
    assertEquals("identifier", dId.reason());
    assertEquals("", dId.winner());

    // Missing release version
    var missRel = List.of(def("SRC_A", "a:1", ""), def("SRC_B", "b:1", "v1"));
    Decision dRel = ranker.rank("liver", missRel, 2, 5);
    assertEquals(List.of(0, 1), dRel.order());
    assertEquals("missing-release", dRel.reason());

    // Mixed match types
    var mixed = List.of(
        new Candidate("SRC_A", "a:1", "v1", true, false, false, "exact"),
        new Candidate("SRC_B", "b:1", "v1", true, false, false, "synonym"));
    Decision dMix = ranker.rank("liver", mixed, 2, 5);
    assertEquals(List.of(0, 1), dMix.order());
    assertEquals("mixed-match", dMix.reason());

    // Unknown label / empty rows / invalid bounds
    Decision dNone = ranker.rank("unseen", List.of(def("SRC_A", "a:1", "v1"), def("SRC_B", "b:1", "v1")), 2, 5);
    assertEquals("no-evidence", dNone.reason());
    assertEquals("", dNone.winner());
    assertEquals(List.of(), ranker.rank("liver", List.of(), 2, 5).order());
    assertThrows(IllegalArgumentException.class, () -> ranker.rank("liver", List.of(), 0, 5));
    assertThrows(IllegalArgumentException.class, () -> ranker.rank("liver", List.of(), 2, 0));
  }

  @Test void siblingFallbackCannotOverrideAnAlreadyFirstWinnerOrAnIdentifier() {
    var ranker = PreferenceRanker.fit(List.of(new Observation("f", "term", "A", "a", "")));
    var rows = List.of(def("A", "a", "v"), def("B", "b", "v"));
    var sibling = List.of(1, 0);
    assertEquals(List.of(0, 1), ranker.rank("term", rows, 1, 5).withSiblingFallback(sibling));
    assertEquals(sibling, ranker.rank("other", rows, 1, 5).withSiblingFallback(sibling));
    var id = new Candidate("B", "b", "v", true, false, false, "identifier");
    assertEquals(List.of(0, 1), ranker.rank("other", List.of(id, rows.get(0)), 1, 5)
        .withSiblingFallback(sibling));
  }
}
