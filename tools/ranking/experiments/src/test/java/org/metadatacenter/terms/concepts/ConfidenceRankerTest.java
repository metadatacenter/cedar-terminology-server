package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.concepts.ConfidenceRanker.Result;
import org.metadatacenter.terms.concepts.PreferenceRanker.Candidate;
import org.metadatacenter.terms.concepts.PreferenceRanker.Decision;
import org.metadatacenter.terms.concepts.PreferenceRanker.Observation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ConfidenceRankerTest {

  private static final Set<String> VALID_CONFIDENCE = Set.of("HIGH", "MEDIUM", "LOW", "NONE");

  private static Candidate def(String src, String iri, String ver) {
    return new Candidate(src, iri, ver, true, false, false, "exact");
  }

  private static Candidate imp(String src, String iri, String ver) {
    return new Candidate(src, iri, ver, false, false, false, "exact");
  }

  private static Candidate obs(String src, String iri, String ver) {
    return new Candidate(src, iri, ver, true, true, false, "exact");
  }

  private static Decision historyFrom(String label, List<Observation> training, List<Candidate> rows) {
    return PreferenceRanker.fit(training).rank(label, rows, 1, 5);
  }

  private static Decision noHistory(List<Candidate> rows) {
    List<Integer> base = IntStream.range(0, rows.size()).boxed().toList();
    return new Decision(base, "no-evidence", 0, 0, "");
  }

  @Test
  void enforcesIdentifierMissingReleaseMixedMatchAndEmptyGuardrails() {
    var baseRows = List.of(def("S0", "s0:1", "v1"), def("S1", "s1:1", "v1"));
    var strongHist = historyFrom(
        "term",
        List.of(
            new Observation("f1", "term", "S1", "s1:1", ""),
            new Observation("f2", "term", "S1", "s1:1", ""),
            new Observation("f3", "term", "S1", "s1:1", "")),
        baseRows);
    var strongSibs = List.of("S1", "S1", "S1");

    // Empty rows
    Result empty = ConfidenceRanker.rank(List.of(), null, "none", List.of(), List.of());
    assertEquals(List.of(), empty.order());
    assertEquals("empty", empty.reason());
    assertEquals("NONE", empty.confidence());

    // Identifier flag
    var idFlag = List.of(
        new Candidate("S0", "s0:1", "v1", true, false, true, "exact"),
        def("S1", "s1:1", "v1"));
    Result rIdFlag = ConfidenceRanker.rank(idFlag, strongHist, "exact", strongSibs, List.of(10.0, 10.0));
    assertEquals(List.of(0, 1), rIdFlag.order());
    assertEquals("identifier", rIdFlag.reason());
    assertEquals("NONE", rIdFlag.confidence());

    // Identifier match string
    var idMatch = List.of(
        new Candidate("S0", "s0:1", "v1", true, false, false, "identifier"),
        new Candidate("S1", "s1:1", "v1", true, false, false, "identifier"));
    Result rIdMatch = ConfidenceRanker.rank(idMatch, strongHist, "exact", strongSibs, List.of(10.0, 10.0));
    assertEquals(List.of(0, 1), rIdMatch.order());
    assertEquals("identifier", rIdMatch.reason());
    assertEquals("NONE", rIdMatch.confidence());

    // Missing release version
    var missingRel = List.of(def("S0", "s0:1", "v1"), def("S1", "s1:1", "  "));
    Result rRel = ConfidenceRanker.rank(missingRel, strongHist, "exact", strongSibs, List.of(10.0, 10.0));
    assertEquals(List.of(0, 1), rRel.order());
    assertEquals("missing-release", rRel.reason());
    assertEquals("NONE", rRel.confidence());

    // Mixed match types
    var mixed = List.of(
        new Candidate("S0", "s0:1", "v1", true, false, false, "exact"),
        new Candidate("S1", "s1:1", "v1", true, false, false, "synonym"));
    Result rMix = ConfidenceRanker.rank(mixed, strongHist, "exact", strongSibs, List.of(10.0, 10.0));
    assertEquals(List.of(0, 1), rMix.order());
    assertEquals("mixed-match", rMix.reason());
    assertEquals("NONE", rMix.confidence());

    // Blank match string
    var blankMatch = List.of(
        new Candidate("S0", "s0:1", "v1", true, false, false, ""),
        def("S1", "s1:1", "v1"));
    Result rBlank = ConfidenceRanker.rank(blankMatch, strongHist, "exact", strongSibs, List.of());
    assertEquals("mixed-match", rBlank.reason());
    assertEquals("NONE", rBlank.confidence());

    // Input validation
    assertThrows(NullPointerException.class,
        () -> ConfidenceRanker.rank(null, null, "none", List.of(), List.of()));
    assertThrows(IllegalArgumentException.class,
        () -> ConfidenceRanker.rank(baseRows, null, "none", List.of(), List.of(1.0)));
  }

  @Test
  void neverCrossesUnknownImportedObsoleteOrBeyondFirstFiveAndMovesOnlyFirstSourceRow() {
    var sibsTarget = List.of("WIN", "WIN", "WIN");
    var staleHist = new Decision(List.of(2, 0, 1), "promoted", 3, 3, "WIN");

    // Behind imported row
    var afterImport = List.of(def("S0", "s0", "v1"), imp("IMP", "imp", "v1"), def("WIN", "w", "v1"));
    Result rImp = ConfidenceRanker.rank(afterImport, staleHist, "exact", sibsTarget, List.of());
    assertEquals(List.of(0, 1, 2), rImp.order());
    assertEquals("outside-prefix", rImp.reason());
    assertEquals("NONE", rImp.confidence());

    // Behind obsolete row
    var afterObs = List.of(def("S0", "s0", "v1"), obs("OBS", "o", "v1"), def("WIN", "w", "v1"));
    Result rObs = ConfidenceRanker.rank(afterObs, staleHist, "exact", sibsTarget, List.of());
    assertEquals(List.of(0, 1, 2), rObs.order());
    assertEquals("outside-prefix", rObs.reason());
    assertEquals("NONE", rObs.confidence());

    // Behind unknown source (blank source) and unknown IRI (blank IRI)
    var afterUnknownSrc = List.of(def("S0", "s0", "v1"), def(" ", "u", "v1"), def("WIN", "w", "v1"));
    Result rUnkSrc = ConfidenceRanker.rank(afterUnknownSrc, staleHist, "exact", sibsTarget, List.of());
    assertEquals(List.of(0, 1, 2), rUnkSrc.order());
    assertEquals("outside-prefix", rUnkSrc.reason());

    var afterUnknownIri = List.of(def("S0", "s0", "v1"), def("U", "", "v1"), def("WIN", "w", "v1"));
    Result rUnkIri = ConfidenceRanker.rank(afterUnknownIri, staleHist, "exact", sibsTarget, List.of());
    assertEquals(List.of(0, 1, 2), rUnkIri.order());
    assertEquals("outside-prefix", rUnkIri.reason());

    // Row 0 itself is imported
    var leadingImp = List.of(imp("IMP", "imp", "v1"), def("WIN", "w", "v1"));
    Result rLeadImp = ConfidenceRanker.rank(leadingImp, staleHist, "exact", sibsTarget, List.of());
    assertEquals(List.of(0, 1), rLeadImp.order());
    assertEquals("outside-prefix", rLeadImp.reason());

    // Index 4 is inside first five -> allowed; index 5 is beyond first five -> blocked
    var sixRows = List.of(
        def("S0", "0", "v1"), def("S1", "1", "v1"), def("S2", "2", "v1"),
        def("S3", "3", "v1"), def("S4", "4", "v1"), def("S5", "5", "v1"));
    Result atFour = ConfidenceRanker.rank(sixRows, noHistory(sixRows), "none", List.of("S4", "S4", "S4"), List.of());
    assertEquals(List.of(4, 0, 1, 2, 3, 5), atFour.order());
    assertEquals("promoted-sibling", atFour.reason());
    assertEquals("HIGH", atFour.confidence());

    Result atFive = ConfidenceRanker.rank(sixRows, noHistory(sixRows), "none", List.of("S5", "S5", "S5"), List.of());
    assertEquals(List.of(0, 1, 2, 3, 4, 5), atFive.order());
    assertEquals("beyond-max-rows", atFive.reason());
    assertEquals("NONE", atFive.confidence());

    // Moves only FIRST row of winning source and keeps all other rows stable + immutable result
    var withDups = List.of(
        def("S0", "s0", "v1"),
        def("WIN", "w1", "v1"),
        def("WIN", "w2", "v1"),
        def("S3", "s3", "v1"),
        imp("WRAP", "w1", "v1"));
    var hist = historyFrom(
        "t",
        List.of(
            new Observation("f1", "t", "WIN", "w2", ""),
            new Observation("f2", "t", "WIN", "w2", "")),
        withDups);
    Result dupRes = ConfidenceRanker.rank(withDups, hist, "exact", List.of(), List.of(10.0, 10.0, 10.0, 9.0, 8.0));
    assertEquals(List.of(1, 0, 2, 3, 4), dupRes.order());
    assertEquals("promoted-history", dupRes.reason());
    assertThrows(UnsupportedOperationException.class, () -> dupRes.order().add(99));
  }

  @Test
  void distinguishesStrongModerateAndWeakServerRelevanceGaps() {
    var rows = List.of(def("S0", "s0", "v1"), def("S1", "s1", "v1"), def("S2", "s2", "v1"));
    var hist3 = historyFrom(
        "heart",
        List.of(
            new Observation("f1", "heart", "S1", "s1", ""),
            new Observation("f2", "heart", "S1", "s1", ""),
            new Observation("f3", "heart", "S1", "s1", "")),
        rows);
    var sib3 = List.of("S1", "S1", "S1");

    // Tied relevance (gap = 0): single strong history promotes HIGH
    Result tied = ConfidenceRanker.rank(rows, hist3, "exact", List.of(), List.of(10.0, 10.0, 8.0));
    assertEquals(List.of(1, 0, 2), tied.order());
    assertEquals("promoted-history", tied.reason());
    assertEquals("HIGH", tied.confidence());

    // Small relevance gap (5% <= 12.5%): promotes HIGH; scale-invariant
    Result small = ConfidenceRanker.rank(rows, hist3, "exact", List.of(), List.of(1000.0, 950.0, 500.0));
    Result smallScaled = ConfidenceRanker.rank(rows, hist3, "exact", List.of(), List.of(1.0, 0.95, 0.5));
    assertEquals(small, smallScaled);
    assertEquals(List.of(1, 0, 2), small.order());
    assertEquals("HIGH", small.confidence());

    // Moderate relevance gap (30%): strong single signal promotes with stepped-down confidence
    Result modHist = ConfidenceRanker.rank(rows, hist3, "exact", List.of(), List.of(10.0, 7.0, 5.0));
    assertEquals(List.of(1, 0, 2), modHist.order());
    assertEquals("promoted-history", modHist.reason());
    assertEquals("MEDIUM", modHist.confidence());

    // Moderate relevance gap blocks focused single-sibling (LOW)
    Result modFocused = ConfidenceRanker.rank(rows, noHistory(rows), "none", List.of("S1"), List.of(10.0, 7.0, 5.0));
    assertEquals(List.of(0, 1, 2), modFocused.order());
    assertEquals("server-gap", modFocused.reason());
    assertEquals("LOW", modFocused.confidence());

    // Large relevance gap (2.5x: 10.0 vs 4.0): blocks single-signal history and single-signal sibling
    Result largeHist = ConfidenceRanker.rank(rows, hist3, "exact", List.of(), List.of(10.0, 4.0, 2.0));
    assertEquals(List.of(0, 1, 2), largeHist.order());
    assertEquals("server-gap", largeHist.reason());
    assertEquals("LOW", largeHist.confidence());

    Result largeSib = ConfidenceRanker.rank(rows, noHistory(rows), "none", sib3, List.of(10.0, 4.0, 2.0));
    assertEquals(List.of(0, 1, 2), largeSib.order());
    assertEquals("server-gap", largeSib.reason());
    assertEquals("LOW", largeSib.confidence());

    // Large relevance gap (2.5x): strong direct agreed history + sibling overcomes with MEDIUM
    Result largeAgreed = ConfidenceRanker.rank(rows, hist3, "exact", sib3, List.of(10.0, 4.0, 2.0));
    assertEquals(List.of(1, 0, 2), largeAgreed.order());
    assertEquals("promoted-agreed", largeAgreed.reason());
    assertEquals("MEDIUM", largeAgreed.confidence());

    // Large relevance gap: weak-channel mapping + sibling does NOT overcome 2.5x gap
    Result largeWeakAgreed = ConfidenceRanker.rank(rows, hist3, "mapping", sib3, List.of(10.0, 4.0, 2.0));
    assertEquals(List.of(0, 1, 2), largeWeakAgreed.order());
    assertEquals("server-gap", largeWeakAgreed.reason());

    // Extreme relevance gap (5x: 10.0 vs 2.0, or 10.0 vs 0.0): blocks even strong agreed evidence
    Result extremeAgreed = ConfidenceRanker.rank(rows, hist3, "exact", sib3, List.of(10.0, 2.0, 1.0));
    assertEquals(List.of(0, 1, 2), extremeAgreed.order());
    assertEquals("server-gap", extremeAgreed.reason());
    assertEquals("LOW", extremeAgreed.confidence());

    Result zeroCandidate = ConfidenceRanker.rank(rows, hist3, "exact", sib3, List.of(10.0, 0.0, 0.0));
    assertEquals(List.of(0, 1, 2), zeroCandidate.order());
    assertEquals("server-gap", zeroCandidate.reason());

    // Zero-zero scores and candidate scoring higher than row 0 -> zero gap (no div-by-zero)
    Result allZero = ConfidenceRanker.rank(rows, hist3, "exact", List.of(), List.of(0.0, 0.0, 0.0));
    assertEquals(List.of(1, 0, 2), allZero.order());
    assertEquals("HIGH", allZero.confidence());

    Result higherCand = ConfidenceRanker.rank(rows, hist3, "exact", List.of(), List.of(5.0, 9.0, 1.0));
    assertEquals(List.of(1, 0, 2), higherCand.order());
    assertEquals("HIGH", higherCand.confidence());
  }

  @Test
  void appliesWeakerTrustToMappingAndSynonymChannelsAndHandlesSingleFamilySupport() {
    var rows = List.of(def("S0", "s0", "v1"), def("S1", "s1", "v1"), def("S2", "s2", "v1"));
    var hist1 = historyFrom(
        "cell",
        List.of(new Observation("f1", "cell", "S1", "s1", "")),
        rows);
    var hist2 = historyFrom(
        "cell",
        List.of(
            new Observation("f1", "cell", "S1", "s1", ""),
            new Observation("f2", "cell", "S1", "s1", "")),
        rows);
    var hist3 = historyFrom(
        "cell",
        List.of(
            new Observation("f1", "cell", "S1", "s1", ""),
            new Observation("f2", "cell", "S1", "s1", ""),
            new Observation("f3", "cell", "S1", "s1", "")),
        rows);
    var histSplit = historyFrom(
        "cell",
        List.of(
            new Observation("f1", "cell", "S1", "s1", ""),
            new Observation("f2", "cell", "S1", "s1", ""),
            new Observation("f3", "cell", "S0", "s0", ""),
            new Observation("f4", "cell", "S2", "s2", "")),
        rows);

    // exact & iri with 2/2 promote solo; mapping & synonym with 2/2 abstain solo
    assertEquals(List.of(1, 0, 2),
        ConfidenceRanker.rank(rows, hist2, "exact", List.of(), List.of(10.0, 10.0, 9.0)).order());
    assertEquals(List.of(1, 0, 2),
        ConfidenceRanker.rank(rows, hist2, "iri", List.of(), List.of(10.0, 10.0, 9.0)).order());

    Result map2 = ConfidenceRanker.rank(rows, hist2, "mapping", List.of(), List.of(10.0, 10.0, 9.0));
    assertEquals(List.of(0, 1, 2), map2.order());
    assertEquals("weak-evidence", map2.reason());
    assertEquals("LOW", map2.confidence());

    Result syn2 = ConfidenceRanker.rank(rows, hist2, "synonym", List.of(), List.of(10.0, 10.0, 9.0));
    assertEquals(List.of(0, 1, 2), syn2.order());
    assertEquals("weak-evidence", syn2.reason());

    // mapping & synonym with 3/3 promote on small/no gap (MEDIUM), abstain on moderate gap
    Result syn3Small = ConfidenceRanker.rank(rows, hist3, "synonym", List.of(), List.of(10.0, 9.5, 8.0));
    assertEquals(List.of(1, 0, 2), syn3Small.order());
    assertEquals("promoted-history", syn3Small.reason());
    assertEquals("MEDIUM", syn3Small.confidence());

    Result syn3Mod = ConfidenceRanker.rank(rows, hist3, "synonym", List.of(), List.of(10.0, 7.0, 5.0));
    assertEquals(List.of(0, 1, 2), syn3Mod.order());
    assertEquals("server-gap", syn3Mod.reason());

    // Single-family exact (1/1) abstains solo, but promotes when corroborated by sibling
    Result solo1 = ConfidenceRanker.rank(rows, hist1, "exact", List.of(), List.of(10.0, 10.0, 10.0));
    assertEquals(List.of(0, 1, 2), solo1.order());
    assertEquals("weak-evidence", solo1.reason());
    assertEquals("LOW", solo1.confidence());

    Result agreed1 = ConfidenceRanker.rank(rows, hist1, "exact", List.of("S1"), List.of(10.0, 10.0, 10.0));
    assertEquals(List.of(1, 0, 2), agreed1.order());
    assertEquals("promoted-agreed", agreed1.reason());
    assertEquals("MEDIUM", agreed1.confidence());

    // Non-majority plurality history (2/4 families -> 2*2 <= 4) abstains solo
    Result split = ConfidenceRanker.rank(rows, histSplit, "exact", List.of(), List.of(10.0, 10.0, 10.0));
    assertEquals(List.of(0, 1, 2), split.order());
    assertEquals("weak-evidence", split.reason());

    // channel "none" ignores history even when Decision has a winner
    Result chanNone = ConfidenceRanker.rank(rows, hist3, "none", List.of(), List.of(10.0, 10.0, 10.0));
    assertEquals(List.of(0, 1, 2), chanNone.order());
    assertEquals("no-evidence", chanNone.reason());
    assertEquals("NONE", chanNone.confidence());
  }

  @Test
  void preservesStrongSiblingOnlyEvidenceAndHandlesAgreementConflictAndFallbacks() {
    var rows = List.of(
        def("S0", "s0", "v1"),
        def("S1", "s1", "v1"),
        def("S2", "s2", "v1"),
        def("S3", "s3", "v1"));

    // Strong sibling-only (FOCUSED_NEAR) promotes deep in top-5 even with unrelated template ontologies
    Result strongSib = ConfidenceRanker.rank(
        rows, noHistory(rows), "none", List.of("S3", "S3", "UO", "OBI", "NCBITAXON"), List.of());
    assertEquals(List.of(3, 0, 1, 2), strongSib.order());
    assertEquals("promoted-sibling", strongSib.reason());
    assertEquals("MEDIUM", strongSib.confidence());

    Result veryStrongSib = ConfidenceRanker.rank(
        rows, noHistory(rows), "none", List.of("S3", "S3", "S3", "S1"), List.of());
    assertEquals(List.of(3, 0, 1, 2), veryStrongSib.order());
    assertEquals("promoted-sibling", veryStrongSib.reason());
    assertEquals("HIGH", veryStrongSib.confidence());

    // Focused single-sibling (total <= 2): promotes adjacent pick=1 when relevance missing, or pick=3 on tie
    Result focusedAdj = ConfidenceRanker.rank(rows, noHistory(rows), "none", List.of("S1", "UO"), List.of());
    assertEquals(List.of(1, 0, 2, 3), focusedAdj.order());
    assertEquals("promoted-sibling", focusedAdj.reason());
    assertEquals("LOW", focusedAdj.confidence());

    Result focusedDeepMissing = ConfidenceRanker.rank(rows, noHistory(rows), "none", List.of("S3"), List.of());
    assertEquals(List.of(0, 1, 2, 3), focusedDeepMissing.order());
    assertEquals("server-gap", focusedDeepMissing.reason());

    Result focusedDeepTied = ConfidenceRanker.rank(
        rows, noHistory(rows), "none", List.of("S3"), List.of(10.0, 10.0, 10.0, 10.0));
    assertEquals(List.of(3, 0, 1, 2), focusedDeepTied.order());
    assertEquals("promoted-sibling", focusedDeepTied.reason());
    assertEquals("LOW", focusedDeepTied.confidence());

    // Diluted 1-of-3 sibling vote abstains solo and does NOT veto strong history
    Result diluted = ConfidenceRanker.rank(rows, noHistory(rows), "none", List.of("S1", "UO", "OBI"), List.of());
    assertEquals(List.of(0, 1, 2, 3), diluted.order());
    assertEquals("weak-evidence", diluted.reason());

    var histS2 = historyFrom(
        "organ",
        List.of(
            new Observation("f1", "organ", "S2", "s2", ""),
            new Observation("f2", "organ", "S2", "s2", ""),
            new Observation("f3", "organ", "S2", "s2", "")),
        rows);
    Result notVetoed = ConfidenceRanker.rank(rows, histS2, "exact", List.of("S1", "UO", "OBI"), List.of());
    assertEquals(List.of(2, 0, 1, 3), notVetoed.order());
    assertEquals("promoted-history", notVetoed.reason());

    // Contested 3 vs 2 siblings abstain solo; tied 2 vs 2 siblings abstain and allow history fallback
    Result splitSib = ConfidenceRanker.rank(
        rows, noHistory(rows), "none", List.of("S1", "S1", "S1", "S0", "S0"), List.of());
    assertEquals(List.of(0, 1, 2, 3), splitSib.order());
    assertEquals("weak-evidence", splitSib.reason());

    Result tiedSib = ConfidenceRanker.rank(rows, noHistory(rows), "none", List.of("S1", "S2"), List.of());
    assertEquals(List.of(0, 1, 2, 3), tiedSib.order());
    assertEquals("sibling-tie", tiedSib.reason());
    assertEquals("NONE", tiedSib.confidence());

    // History tie falls back cleanly to strong siblings
    var tiedHist = historyFrom(
        "organ",
        List.of(
            new Observation("f1", "organ", "S1", "s1", ""),
            new Observation("f2", "organ", "S2", "s2", "")),
        rows);
    Result histTieAlone = ConfidenceRanker.rank(rows, tiedHist, "exact", List.of(), List.of());
    assertEquals("history-tie", histTieAlone.reason());
    assertEquals("NONE", histTieAlone.confidence());

    Result histTieFallback = ConfidenceRanker.rank(rows, tiedHist, "exact", List.of("S2", "S2"), List.of());
    assertEquals(List.of(2, 0, 1, 3), histTieFallback.order());
    assertEquals("promoted-sibling", histTieFallback.reason());
    assertEquals("MEDIUM", histTieFallback.confidence());

    // Agreement boosts confidence; conflict (including already-first defense) abstains
    Result agreed = ConfidenceRanker.rank(rows, histS2, "exact", List.of("S2", "S2"), List.of(10.0, 9.5, 9.5, 9.0));
    assertEquals(List.of(2, 0, 1, 3), agreed.order());
    assertEquals("promoted-agreed", agreed.reason());
    assertEquals("HIGH", agreed.confidence());

    Result conflict = ConfidenceRanker.rank(rows, histS2, "exact", List.of("S1", "S1"), List.of(10.0, 10.0, 10.0, 10.0));
    assertEquals(List.of(0, 1, 2, 3), conflict.order());
    assertEquals("conflict", conflict.reason());
    assertEquals("NONE", conflict.confidence());

    var histS0 = historyFrom(
        "organ",
        List.of(
            new Observation("f1", "organ", "S0", "s0", ""),
            new Observation("f2", "organ", "S0", "s0", "")),
        rows);
    Result alreadyFirstConflict = ConfidenceRanker.rank(rows, histS0, "exact", List.of("S1", "S1"), List.of());
    assertEquals(List.of(0, 1, 2, 3), alreadyFirstConflict.order());
    assertEquals("conflict", alreadyFirstConflict.reason());

    Result alreadyFirstAgreed = ConfidenceRanker.rank(rows, histS0, "exact", List.of("S0", "S0"), List.of());
    assertEquals(List.of(0, 1, 2, 3), alreadyFirstAgreed.order());
    assertEquals("already-first", alreadyFirstAgreed.reason());
    assertEquals("HIGH", alreadyFirstAgreed.confidence());
  }

  @Test
  void handlesNonfiniteNegativeNullAndExtremeRelevanceValuesSafely() {
    var rows = List.of(def("S0", "s0", "v1"), def("S1", "s1", "v1"), def("S2", "s2", "v1"));
    var hist = historyFrom(
        "tissue",
        List.of(
            new Observation("f1", "tissue", "S1", "s1", ""),
            new Observation("f2", "tissue", "S1", "s1", "")),
        rows);
    Result posBaseline = ConfidenceRanker.rank(rows, hist, "exact", List.of(), List.of());
    assertEquals(List.of(1, 0, 2), posBaseline.order());
    assertEquals("MEDIUM", posBaseline.confidence());

    List<List<Double>> badRelevances = List.of(
        List.of(Double.NaN, 5.0, 1.0),
        List.of(10.0, Double.NaN, 1.0),
        List.of(Double.POSITIVE_INFINITY, 5.0, 1.0),
        List.of(10.0, Double.NEGATIVE_INFINITY, 1.0),
        List.of(10.0, -1.0, 1.0),
        Arrays.asList(10.0, null, 1.0));
    for (List<Double> bad : badRelevances) {
      Result r = ConfidenceRanker.rank(rows, hist, "exact", List.of(), bad);
      assertEquals(posBaseline, r, "Invalid relevance should fall back cleanly to position: " + bad);
    }

    // Focused 1-sibling at pick=2 must NOT leak NaN into bypassing server-gap check
    Result nanDeep = ConfidenceRanker.rank(
        rows, noHistory(rows), "none", List.of("S2"), List.of(Double.NaN, 1.0, 1.0));
    assertEquals(List.of(0, 1, 2), nanDeep.order());
    assertEquals("server-gap", nanDeep.reason());

    // -0.0 treated identically to 0.0; extreme finite values do not overflow
    Result negZero = ConfidenceRanker.rank(rows, hist, "exact", List.of(), List.of(-0.0, 0.0, 0.0));
    assertEquals(List.of(1, 0, 2), negZero.order());
    assertEquals("MEDIUM", negZero.confidence());

    Result maxFinite = ConfidenceRanker.rank(
        rows, hist, "exact", List.of(), List.of(Double.MAX_VALUE, Double.MAX_VALUE * 0.9, Double.MIN_VALUE));
    assertEquals(List.of(1, 0, 2), maxFinite.order());

    Result maxGap = ConfidenceRanker.rank(
        rows, hist, "exact", List.of(), List.of(Double.MAX_VALUE, Double.MIN_VALUE, 0.0));
    assertEquals(List.of(0, 1, 2), maxGap.order());
    assertEquals("server-gap", maxGap.reason());
  }

  @Test
  void handlesMissingSignalsGracefully() {
    var rows = List.of(def("S0", "s0", "v1"), def("S1", "s1", "v1"));

    Result allMissing = ConfidenceRanker.rank(rows, null, null, null, null);
    assertEquals(List.of(0, 1), allMissing.order());
    assertEquals("no-evidence", allMissing.reason());
    assertEquals("NONE", allMissing.confidence());

    Result blankSibs = ConfidenceRanker.rank(
        rows, null, "unknown-channel", Arrays.asList(null, "", "   "), List.of());
    assertEquals(List.of(0, 1), blankSibs.order());
    assertEquals("no-evidence", blankSibs.reason());
    assertEquals("NONE", blankSibs.confidence());

    // Missing history + valid siblings + missing relevance
    Result sibOnly = ConfidenceRanker.rank(rows, null, null, List.of(" s1 ", "S1"), null);
    assertEquals(List.of(1, 0), sibOnly.order());
    assertEquals("promoted-sibling", sibOnly.reason());
    assertEquals("MEDIUM", sibOnly.confidence());
  }

  @Test
  void isDeterministicAcrossInputPermutationsAndPreservesAllInvariants() {
    var rows = List.of(
        def(" S0 ", "s0", "v1"),
        def("s1", "s1", "v1"),
        def("S2", "s2", "v1"),
        def("S3", "s3", "v1"),
        def("S4", "s4", "v1"),
        imp("IMP", "imp", "v1"),
        obs("OBS", "obs", "v1"));
    var hist = historyFrom(
        "probe",
        List.of(
            new Observation("f1", "probe", "S2", "s2", ""),
            new Observation("f2", "probe", "S2", "s2", "")),
        rows);
    var votes = new ArrayList<>(List.of("s2", "S2", "UO", "S0", "OBI"));
    var relevance = List.of(12.0, 11.5, 11.0, 8.0, 7.0, 6.0, 1.0);

    Result expected = ConfidenceRanker.rank(rows, hist, " EXACT ", votes, relevance);
    Random rng = new Random(42L);
    for (int i = 0; i < 30; i++) {
      Collections.shuffle(votes, rng);
      Result actual = ConfidenceRanker.rank(rows, hist, "exact", votes, relevance);
      assertEquals(expected, actual);
    }

    // Randomized synthetic invariant sweep: valid permutation, at most one first-source move in [0, min(prefix, 5))
    String[] channels = {"exact", "iri", "mapping", "synonym", "none", null};
    String[] srcs = {"S0", "S1", "S2", "S3", "S4", "S5", "IMP", "OBS", "EXT"};
    for (int trial = 0; trial < 200; trial++) {
      int n = 1 + rng.nextInt(8);
      int prefix = rng.nextInt(n + 1);
      var synRows = new ArrayList<Candidate>(n);
      for (int i = 0; i < n; i++) {
        String s = srcs[rng.nextInt(6)];
        if (i < prefix) {
          synRows.add(def(s, s + ":" + i, "v1"));
        } else if (i % 2 == 0) {
          synRows.add(imp(s, s + ":" + i, "v1"));
        } else {
          synRows.add(obs(s, s + ":" + i, "v1"));
        }
      }
      var synVotes = new ArrayList<String>();
      int vCount = rng.nextInt(6);
      for (int i = 0; i < vCount; i++) {
        synVotes.add(srcs[rng.nextInt(srcs.length)]);
      }
      List<Double> synRel;
      int relMode = rng.nextInt(4);
      if (relMode == 0) {
        synRel = List.of();
      } else {
        synRel = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
          synRel.add(relMode == 3 && i == 0 ? Double.NaN : rng.nextDouble() * 100.0);
        }
      }
      Decision synHist = rng.nextBoolean()
          ? new Decision(IntStream.range(0, n).boxed().toList(), "promoted", 3, 1 + rng.nextInt(3), srcs[rng.nextInt(6)])
          : noHistory(synRows);
      String ch = channels[rng.nextInt(channels.length)];

      Result r1 = ConfidenceRanker.rank(synRows, synHist, ch, synVotes, synRel);
      Result r2 = ConfidenceRanker.rank(synRows, synHist, ch, synVotes, synRel);
      assertEquals(r1, r2);
      assertTrue(VALID_CONFIDENCE.contains(r1.confidence()), "Invalid confidence: " + r1.confidence());
      assertEquals(n, r1.order().size());
      assertEquals(n, new HashSet<>(r1.order()).size());

      int movedIdx = r1.order().get(0);
      List<Integer> expectedOrder = new ArrayList<>();
      expectedOrder.add(movedIdx);
      for (int i = 0; i < n; i++) {
        if (i != movedIdx) expectedOrder.add(i);
      }
      assertEquals(expectedOrder, r1.order(), "Must move at most one row and keep all others stable");
      if (movedIdx != 0) {
        assertTrue(movedIdx < Math.min(prefix, 5), "Moved row must be in first five contiguous active defining prefix");
        String movedSrc = synRows.get(movedIdx).source();
        for (int i = 0; i < movedIdx; i++) {
          assertNotEquals(movedSrc, synRows.get(i).source(), "Must move only the first row of its source");
        }
      }
    }
  }
}
