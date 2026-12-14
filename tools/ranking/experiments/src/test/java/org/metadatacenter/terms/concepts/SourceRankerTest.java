package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.concepts.SourceRanker.Member;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SourceRankerTest {
  private static Member def(String src, String iri, List<String> ancLabels, String definition) {
    return new Member(src, iri, true, false, false, ancLabels, definition);
  }

  private static Member imp(String src, String iri, List<String> ancLabels, String definition) {
    return new Member(src, iri, false, false, false, ancLabels, definition);
  }

  private static List<String> sourcesInOrder(List<Member> ordered, List<Integer> perm) {
    assertEquals(ordered.size(), perm.size());
    assertEquals(ordered.size(), perm.stream().distinct().count(), "Result must be an exact permutation");
    return perm.stream().map(i -> ordered.get(i).source() + ":" + ordered.get(i).iri()).toList();
  }

  @Test void repeatedSiblingSourceAffinityPromotesOntologyWhileSingleOrTiedVotesAbstain() {
    var members = List.of(
        def("SRC_A", "a:1", List.of("entity"), "Generic description one."),
        def("SRC_B", "b:1", List.of("entity"), "Generic description two."),
        def("SRC_C", "c:1", List.of("entity"), "Generic description three."));

    // 1. Single unrepeated vote is weak -> exact baseline fallback
    assertEquals(List.of(0, 1, 2),
        SourceRanker.rank("heart", "heart", members, "", "", List.of(), List.of("SRC_C")));

    // 2. Repeated votes (>=2 distinct siblings) promote SRC_C to first place
    var promoted = SourceRanker.rank("heart", "heart", members, "", "",
        List.of(), List.of("SRC_C", "SRC_C"));
    assertEquals(List.of(2, 0, 1), promoted);
    assertEquals(List.of("SRC_C:c:1", "SRC_A:a:1", "SRC_B:b:1"), sourcesInOrder(members, promoted));

    // 3. Tied repeated votes keep SRC_A ahead of SRC_C (never flip leader), while lifting SRC_C above unvoted SRC_B
    assertEquals(List.of(0, 2, 1),
        SourceRanker.rank("heart", "heart", members, "", "",
            List.of(), List.of("SRC_A", "SRC_A", "SRC_C", "SRC_C")));

    // 4. All sources equally voted -> ambiguous -> exact baseline fallback
    assertEquals(List.of(0, 1, 2),
        SourceRanker.rank("heart", "heart", members, "", "",
            List.of(), List.of("SRC_A", "SRC_A", "SRC_B", "SRC_B", "SRC_C", "SRC_C")));

    // 5. Close margin (3 vs 2) keeps baseline leader SRC_A first; clear majority (4 vs 2) promotes SRC_C to first
    assertEquals(List.of(0, 2, 1),
        SourceRanker.rank("heart", "heart", members, "", "",
            List.of(), List.of("SRC_A", "SRC_A", "SRC_C", "SRC_C", "SRC_C")));
    assertEquals(List.of(2, 0, 1),
        SourceRanker.rank("heart", "heart", members, "", "",
            List.of(), List.of("SRC_A", "SRC_A", "SRC_C", "SRC_C", "SRC_C", "SRC_C")));
  }

  @Test void contextTextOverlapPromotesMatchingSenseAndSuppressesBoilerplateAndQueryRepeats() {
    var members = List.of(
        def("SRC_COLOR", "c:1", List.of("chromatic quality"), "Lightness appearance of reflective surface."),
        def("SRC_POP", "p:1", List.of("ancestry category"), "Demographic ancestry reporting group."));

    // Field clue matches SRC_POP via parent/definition (sources ablated via List.of())
    var byField = SourceRanker.rank("white", "white", members,
        "Demographic ancestry", "", List.of(), List.of());
    assertEquals(List.of(1, 0), byField);

    // Sibling field names ablated independently (field/template blank, sources empty)
    var byNeighbors = SourceRanker.rank("white", "white", members,
        "", "", List.of("Ancestry group", "Demographic stratum"), List.of());
    assertEquals(List.of(1, 0), byNeighbors);

    // Boilerplate-only and query/label-repeat context fall back to exact baseline
    assertEquals(List.of(0, 1), SourceRanker.rank("white", "white", members,
        "Select controlled metadata value for white label", "General template white",
        List.of("White field name"), List.of()));
  }

  @Test void preservesIdentifiersObsoleteDefiningVsImportedBoundariesAndSameSourceOrder() {
    var members = List.of(
        new Member("ID_SRC", "id:0", true, false, true, List.of(), "Exact identifier hit."),
        def("SRC_A", "a:1", List.of("generic"), "First row of SRC_A."),
        def("SRC_B", "b:1", List.of("cardiac muscle"), "Pumping cardiovascular chamber."),
        def("SRC_A", "a:2", List.of("cardiac muscle"), "Second row of SRC_A."),
        imp("SRC_C", "c:1", List.of("cardiac muscle"), "Imported cardiovascular chamber."),
        imp("SRC_D", "d:1", List.of("cardiac muscle"), "Imported pumping cardiovascular chamber."),
        new Member("SRC_OBS", "obs:1", true, true, false, List.of("cardiac muscle"), "Obsolete cardiac term."));

    // Strong votes for SRC_B, SRC_D, SRC_OBS + field text "cardiac cardiovascular":
    // - idx 0 (identifier) stays pinned at 0
    // - idx 2 (SRC_B) promotes ahead of idx 1 (SRC_A:a:1) inside defining band; a:1 stays before a:2!
    // - idx 5 (SRC_D) promotes ahead of idx 4 (SRC_C) ONLY within imported band (never crosses defining!)
    // - idx 6 (obsolete) stays pinned at 6
    var perm = SourceRanker.rank("heart", "heart", members,
        "Cardiac cardiovascular", "", List.of(),
        List.of("SRC_B", "SRC_B", "SRC_D", "SRC_D", "SRC_OBS", "SRC_OBS"));
    assertEquals(List.of(0, 2, 1, 3, 5, 4, 6), perm);
    assertTrue(perm.indexOf(1) < perm.indexOf(3), "Relative order of rows from same source must be preserved");
  }

  @Test void capsTextInfluenceAndHandlesOpposingContextAndGenericTerms() {
    // 1. Text influence is capped (MAX_TEXT_LIFT = 12 -> max 3 slots): row at index 5 cannot jump to 0 on text alone
    var deep = List.of(
        def("S0", "0", List.of(), "Alpha."),
        def("S1", "1", List.of(), "Beta."),
        def("S2", "2", List.of(), "Gamma."),
        def("S3", "3", List.of(), "Delta."),
        def("S4", "4", List.of(), "Epsilon."),
        def("S5", "5", List.of("hematology coagulation"), "Platelet coagulation hematology plasma fibrin cascade."));
    var deepPerm = SourceRanker.rank("factor", "factor", deep,
        "Hematology coagulation platelet fibrin plasma cascade", "", List.of(), List.of());
    assertNotEquals(5, deepPerm.get(0), "Capped text influence must not jump 5 positions to rank 0");
    assertTrue(deepPerm.indexOf(5) > 0 && deepPerm.indexOf(5) < 5, "Bounded promotion expected");

    // 2. Opposing field vs template text: active field match outweighs opposing template-only match
    var opposing = List.of(
        def("S_ENV", "e:1", List.of("atmospheric meteorology"), "Ambient weather temperature climate."),
        def("S_CLIN", "c:1", List.of("clinical vital"), "Body fever thermometer measurement."));
    var oppPerm = SourceRanker.rank("temperature", "temperature", opposing,
        "Body fever thermometer", "Atmospheric weather climate survey", List.of(), List.of());
    assertEquals(List.of(1, 0), oppPerm);

    // 3. Generic term shared by all sources fails specificity -> exact baseline fallback
    var generic = List.of(
        def("G1", "1", List.of("biological entity"), "Biological entity process."),
        def("G2", "2", List.of("biological entity"), "Biological entity structure."),
        def("G3", "3", List.of("biological entity"), "Biological entity system."),
        def("G4", "4", List.of("biological entity"), "Biological entity component."));
    assertEquals(List.of(0, 1, 2, 3),
        SourceRanker.rank("cell", "cell", generic, "Biological entity", "", List.of(), List.of()));
  }

  @Test void handlesEmptySingleAndInvalidInputsDeterministically() {
    assertThrows(IllegalArgumentException.class,
        () -> SourceRanker.rank("  ", "label", List.of(), "", "", List.of(), List.of()));
    assertEquals(List.of(), SourceRanker.rank("cell", "cell", List.of(), "field", "tpl", List.of(), List.of()));
    assertEquals(List.of(0), SourceRanker.rank("cell", "cell",
        List.of(def("CL", "cl:1", List.of(), "Living unit.")), "field", "tpl", List.of(), List.of()));
  }
}
