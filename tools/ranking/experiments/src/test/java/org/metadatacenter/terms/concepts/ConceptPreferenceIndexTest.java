package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.concepts.ConceptPreferenceIndex.Evidence;
import org.metadatacenter.terms.concepts.ConceptPreferenceIndex.Result;
import org.metadatacenter.terms.concepts.PreferenceRanker.Candidate;
import org.metadatacenter.terms.concepts.PreferenceRanker.Observation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class ConceptPreferenceIndexTest {
  private static Candidate def(String src, String iri, String ver) {
    return new Candidate(src, iri, ver, true, false, false, "exact");
  }

  private static Candidate imp(String src, String iri, String ver) {
    return new Candidate(src, iri, ver, false, false, false, "exact");
  }

  private static Evidence emptyEv() {
    return new Evidence(List.of(), List.of());
  }

  @Test void exactChannelRunsUnchangedAndNeverFallsThroughOnTieOrBlocked() {
    var index = ConceptPreferenceIndex.fit(List.of(
        new Observation("f1", "heart", "SRC_A", "a:1", ""),
        new Observation("f2", "heart", "SRC_B", "b:1", ""),
        // Extra same-source renamed evidence for SRC_B must NOT resolve the exact tie!
        new Observation("f3", "cardiac organ", "SRC_B", "b:1", "")));
    var rows = List.of(def("SRC_A", "a:1", "v1"), def("SRC_B", "b:1", "v1"));
    var ev = List.of(emptyEv(), new Evidence(List.of("cardiac organ"), List.of("b:old")));

    Result r = index.rank("heart", rows, ev);
    assertEquals("exact", r.channel());
    assertEquals("tie", r.decision().reason());
    assertEquals(List.of(0, 1), r.decision().order());
    assertEquals("", r.decision().winner());

    // Exact promotion works directly with minSupport=1, maxRows=5
    var single = ConceptPreferenceIndex.fit(List.of(new Observation("f1", "heart", "SRC_B", "b:1", "")));
    Result promoted = single.rank("heart", rows, ev);
    assertEquals("exact", promoted.channel());
    assertEquals("promoted", promoted.decision().reason());
    assertEquals(List.of(1, 0), promoted.decision().order());
    assertEquals("SRC_B", promoted.decision().winner());
  }

  @Test void iriChannelHandlesSameSourceRenamedLabelAndEnforcesCaseSensitiveIriAndPin() {
    var index = ConceptPreferenceIndex.fit(List.of(
        new Observation("f1", "seizures", "HP", "obo:HP_0001250", "v2"),
        new Observation("f2", "seizures", "HP", "obo:HP_0001250", "")));

    // Exact label changed ("seizures" -> "seizure"), same (HP, obo:HP_0001250), version v2 -> promoted via "iri"
    var rows = List.of(def("NCIT", "ncit:C2962", "v2"), def("HP", "obo:HP_0001250", "v2"));
    Result ok = index.rank("seizure", rows, List.of(emptyEv(), emptyEv()));
    assertEquals("iri", ok.channel());
    assertEquals("promoted", ok.decision().reason());
    assertEquals(List.of(1, 0), ok.decision().order());
    assertEquals(2, ok.decision().supporters());
    assertEquals("HP", ok.decision().winner());

    // Case-sensitive IRI check: "obo:hp_0001250" does NOT match "obo:HP_0001250"
    var wrongCase = List.of(def("NCIT", "ncit:C2962", "v2"), def("HP", "obo:hp_0001250", "v2"));
    Result missCase = index.rank("seizure", wrongCase, List.of(emptyEv(), emptyEv()));
    assertEquals("none", missCase.channel());
    assertEquals("no-evidence", missCase.decision().reason());

    // Pinned version mismatch: f1 (v2) is excluded on v1, leaving only unpinned f2 (1 supporter)
    var rowsV1 = List.of(def("NCIT", "ncit:C2962", "v1"), def("HP", "obo:HP_0001250", "v1"));
    Result v1 = index.rank("seizure", rowsV1, List.of(emptyEv(), emptyEv()));
    assertEquals("iri", v1.channel());
    assertEquals(1, v1.decision().supporters());
  }

  @Test void mappingChannelPromotesUnambiguousSameSourceEquivalentAndNeverTransfersAcrossSources() {
    var index = ConceptPreferenceIndex.fit(List.of(
        new Observation("f1", "old name", "SRC_B", "b:old", ""),
        new Observation("f2", "old name", "SRC_C", "c:old", "")));

    // 1. Valid unambiguous one-hop equivalent within SRC_B promotes SRC_B via "mapping"
    var rows = List.of(def("SRC_A", "a:1", "v1"), def("SRC_B", "b:new", "v1"));
    var ev = List.of(emptyEv(), new Evidence(List.of(), List.of("b:old")));
    Result ok = index.rank("new name", rows, ev);
    assertEquals("mapping", ok.channel());
    assertEquals("promoted", ok.decision().reason());
    assertEquals(List.of(1, 0), ok.decision().order());
    assertEquals("SRC_B", ok.decision().winner());

    // 2. NEVER transfer votes across sources: SRC_A listing SRC_C's IRI "c:old" gets zero credit!
    var crossEv = List.of(new Evidence(List.of(), List.of("c:old")), emptyEv());
    Result noCross = index.rank("new name", rows, crossEv);
    assertEquals("none", noCross.channel());
    assertEquals("no-evidence", noCross.decision().reason());

    // 3. Ambiguous mapping: two distinct active candidates of SRC_B claim "b:old" -> rejected!
    var ambigRows = List.of(def("SRC_A", "a:1", "v1"), def("SRC_B", "b:new1", "v1"), def("SRC_B", "b:new2", "v1"));
    var ambigEv = List.of(emptyEv(), new Evidence(List.of(), List.of("b:old")), new Evidence(List.of(), List.of("b:old")));
    Result ambig = index.rank("new name", ambigRows, ambigEv);
    assertEquals("none", ambig.channel());
    assertEquals("no-evidence", ambig.decision().reason());
  }

  @Test void synonymChannelRequiresExactAliasAndRejectsSubstringsAmbiguityAndConflictingActiveIri() {
    var index = ConceptPreferenceIndex.fit(List.of(
        new Observation("f1", "nerve cell", "CL", "cl:old", ""),
        new Observation("f1", "neurone", "CL", "cl:old", ""),
        // Ambiguous historical alias in SRC_AMB pointing to two different IRIs
        new Observation("f2", "ambig alias", "SRC_AMB", "amb:1", ""),
        new Observation("f3", "ambig alias", "SRC_AMB", "amb:2", "")));

    // 1. Unambiguous exact alias matches same source; f1 matched via 2 aliases still counts ONCE (no double count!)
    var rows = List.of(def("NCIT", "ncit:1", "v1"), def("CL", "cl:new", "v1"));
    var ev = List.of(emptyEv(), new Evidence(List.of("nerve cell", "neurone"), List.of()));
    Result ok = index.rank("neuron", rows, ev);
    assertEquals("synonym", ok.channel());
    assertEquals("promoted", ok.decision().reason());
    assertEquals(List.of(1, 0), ok.decision().order());
    assertEquals(1, ok.decision().families());
    assertEquals(1, ok.decision().supporters());

    // 2. Never infer identity from substring ("nerve" != "nerve cell")
    var subEv = List.of(emptyEv(), new Evidence(List.of("nerve"), List.of()));
    assertEquals("none", index.rank("neuron", rows, subEv).channel());

    // 3. Reject conflicting active IRI: "cl:old" is already an active candidate in rows!
    var conflictRows = List.of(def("NCIT", "ncit:1", "v1"), def("CL", "cl:new", "v1"), def("OTHER", "cl:old", "v1"));
    var conflictEv = List.of(emptyEv(), new Evidence(List.of("nerve cell"), List.of()), emptyEv());
    assertEquals("none", index.rank("neuron", conflictRows, conflictEv).channel());

    // 4. Reject ambiguous historical alias (two historical IRIs in SRC_AMB)
    var ambRows = List.of(def("NCIT", "ncit:1", "v1"), def("SRC_AMB", "amb:new", "v1"));
    var ambEv = List.of(emptyEv(), new Evidence(List.of("ambig alias"), List.of()));
    assertEquals("none", index.rank("current", ambRows, ambEv).channel());

    // 5. Reject alias claimed by two distinct active candidate IRIs of the same source in rows
    var dupAliasRows = List.of(def("NCIT", "ncit:1", "v1"), def("CL", "cl:new1", "v1"), def("CL", "cl:new2", "v1"));
    var dupAliasEv = List.of(emptyEv(), new Evidence(List.of("nerve cell"), List.of()), new Evidence(List.of("nerve cell"), List.of()));
    assertEquals("none", index.rank("neuron", dupAliasRows, dupAliasEv).channel());
  }

  @Test void preservesGuardrailsDeterminismAndChannelPrecedence() {
    var obsList = new ArrayList<>(List.of(
        new Observation("f1", "old label", "SRC_B", "b:1", ""),
        new Observation("f2", "synonym label", "SRC_A", "a:old", "")));
    var idx1 = ConceptPreferenceIndex.fit(obsList);
    Collections.shuffle(obsList, new Random(17));
    var idx2 = ConceptPreferenceIndex.fit(obsList);

    // Channel precedence: "iri" fires for SRC_B before "synonym" could fire for SRC_A; deterministic!
    var rows = List.of(def("SRC_A", "a:new", "v1"), def("SRC_B", "b:1", "v1"));
    var ev = List.of(new Evidence(List.of("synonym label"), List.of()), emptyEv());
    Result r1 = idx1.rank("current label", rows, ev);
    Result r2 = idx2.rank("current label", rows, ev);
    assertEquals(r1, r2);
    assertEquals("iri", r1.channel());
    assertEquals(List.of(1, 0), r1.decision().order());

    // Structural guardrails (identifier, missing-release, mixed-match, import boundary) always hold
    var idRows = List.of(
        new Candidate("SRC_A", "a:1", "v1", true, false, true, "identifier"),
        new Candidate("SRC_B", "b:1", "v1", true, false, false, "identifier"));
    Result idRes = idx1.rank("current label", idRows, ev);
    assertEquals("none", idRes.channel());
    assertEquals("identifier", idRes.decision().reason());

    var impRows = List.of(def("SRC_A", "a:new", "v1"), imp("SRC_B", "b:1", "v1"));
    Result impRes = idx1.rank("current label", impRows, ev);
    assertEquals("iri", impRes.channel());
    assertEquals("outside-prefix", impRes.decision().reason());
    assertEquals(List.of(0, 1), impRes.decision().order());
    assertEquals("SRC_B", impRes.decision().winner());

    // Misaligned evidence list rejected
    assertThrows(IllegalArgumentException.class, () -> idx1.rank("current label", rows, List.of(emptyEv())));
  }
}
