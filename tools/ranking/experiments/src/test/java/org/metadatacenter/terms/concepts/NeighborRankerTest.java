package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.concepts.ConceptRanker.Group;
import org.metadatacenter.terms.concepts.ConceptRanker.Score;
import org.metadatacenter.terms.concepts.ConceptRanker.Variant;
import org.metadatacenter.terms.concepts.SemanticRanker.Decision;
import org.metadatacenter.terms.concepts.SemanticRanker.Evidence;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class NeighborRankerTest {
  private static Group group(String label, boolean exactAlias, int owners, int members) {
    return new Group(label, false, false, exactAlias, owners, members);
  }

  private static Evidence def(String source, String iri, List<String> anc, List<String> ancLabels, String definition) {
    return new Evidence(source, iri, true, anc, ancLabels, definition);
  }

  private static Evidence imp(String source, String iri, List<String> anc, List<String> ancLabels, String definition) {
    return new Evidence(source, iri, false, anc, ancLabels, definition);
  }

  private static void assertOpaqueReasons(Map<Integer, Decision> decisions, String... forbidden) {
    for (Decision d : decisions.values()) {
      assertNotEquals(0, d.adjustment());
      assertFalse(d.reason().isBlank());
      String low = d.reason().toLowerCase();
      for (String secret : forbidden) {
        assertFalse(low.contains(secret.toLowerCase()), "Reason leaked context/neighbor/source: " + d.reason());
      }
    }
  }

  @Test void exactReproductionOfContextRankerWhenNeighborsAndSourcesUninformative() {
    var groups = List.of(
        group("Culture", false, 5, 10),
        group("Cultural group", true, 2, 4),
        group("Bacterial culture", true, 2, 5));
    var evidence = Map.of(
        2, List.of(def("S1", "iri:1", List.of("iri:p1"), List.of("sociology concept"), "Demographic community.")),
        3, List.of(def("S2", "iri:2", List.of("iri:p2"), List.of("microbiology specimen"), "Bacterial colony growth.")));
    var refined = ConceptRanker.rank("culture", groups, Variant.REFINED);

    var expected = ContextRanker.decide("culture", refined, evidence, "Microbiology specimen", "Survey");
    assertFalse(expected.isEmpty());

    // Null, empty, boilerplate-only, query-only, and direct-context-duplicate neighbors reproduce ContextRanker EXACTLY
    assertEquals(expected, NeighborRanker.decide("culture", refined, evidence, "Microbiology specimen", "Survey", null, null));
    assertEquals(expected, NeighborRanker.decide("culture", refined, evidence, "Microbiology specimen", "Survey", List.of(), List.of()));
    assertEquals(expected, NeighborRanker.decide("culture", refined, evidence, "Microbiology specimen", "Survey",
        List.of("Select metadata field", "Culture value", "Microbiology specimen"), List.of("   ")));
  }

  @Test void siblingFieldTextAblationDisambiguatesWithoutLeakingTerms() {
    var groups = List.of(
        group("Plasma", false, 6, 12),
        group("Ionized plasma", true, 1, 2),
        group("Blood plasma", true, 2, 5));
    var evidence = Map.of(
        2, List.of(def("P1", "iri:ion", List.of("iri:phys"), List.of("ionized gas"), "Electrically charged gas.")),
        3, List.of(def("P2", "iri:bld", List.of("iri:hem"), List.of("hematology fluid"),
            "Liquid circulation fraction carrying coagulation proteins.")));
    var refined = ConceptRanker.rank("plasma", groups, Variant.REFINED);

    // Context alone is empty -> ContextRanker returns empty
    assertTrue(ContextRanker.decide("plasma", refined, evidence, "", "").isEmpty());

    // Sibling field names only (sources ablated via List.of())
    var dec = NeighborRanker.decide("plasma", refined, evidence, "", "",
        List.of("Hematology assay", "Coagulation factor"), List.of());
    assertTrue(dec.containsKey(3));
    assertEquals("neighbor-text", dec.get(3).reason());
    assertOpaqueReasons(dec, "hematology", "coagulation", "blood", "plasma");
    assertEquals(List.of("Plasma", "Blood plasma", "Ionized plasma"), SemanticReplay.apply(refined, dec));
  }

  @Test void siblingSourceAffinityAblationPromotesSpecificDefiningSourceAndRejectsImportsAndUbiquitous() {
    var groups = List.of(
        group("Scale", false, 5, 10),
        group("Fish scale", true, 1, 1),
        group("Musical scale", true, 1, 1),
        group("Weighing scale", true, 1, 1),
        group("Map scale", true, 1, 1));
    var refined = ConceptRanker.rank("scale", groups, Variant.REFINED);

    // UMBRELLA defines 3/4 eligible groups (ubiquitous >50%); SPECIAL defines only Musical scale (1/4);
    // Fish scale only has an IMPORTED (defining=false) entry from SPECIAL -> must NOT benefit!
    var evidence = Map.of(
        2, List.of(
            def("UMBRELLA", "u:2", List.of(), List.of(), "Aquatic plate."),
            imp("SPECIAL", "s:2", List.of(), List.of(), "Imported entry.")),
        3, List.of(
            def("UMBRELLA", "u:3", List.of(), List.of(), "Tonal sequence."),
            def("SPECIAL", "s:3", List.of(), List.of(), "Tonal sequence.")),
        4, List.of(def("UMBRELLA", "u:4", List.of(), List.of(), "Balance instrument.")),
        5, List.of(def("OTHER", "o:5", List.of(), List.of(), "Cartographic ratio.")));

    // Ubiquitous source UMBRELLA alone -> must abstain (no indiscriminate boost!)
    assertTrue(NeighborRanker.decide("scale", refined, evidence, "", "",
        List.of(), List.of("UMBRELLA", "UMBRELLA", "UMBRELLA")).isEmpty());

    // Specialist source SPECIAL promotes Musical scale over Fish scale (ignoring Fish scale's import!)
    var dec = NeighborRanker.decide("scale", refined, evidence, "", "",
        List.of(), List.of("SPECIAL", "UMBRELLA"));
    assertEquals(1, dec.size());
    assertTrue(dec.containsKey(3));
    assertEquals("neighbor-source", dec.get(3).reason());
    assertOpaqueReasons(dec, "special", "umbrella", "musical");
    assertEquals(List.of("Scale", "Musical scale", "Fish scale", "Weighing scale", "Map scale"),
        SemanticReplay.apply(refined, dec));
  }

  @Test void combinedSignalsAndDirectContextPrecedenceAreRespected() {
    var groups = List.of(
        group("Lead", false, 6, 12),
        group("Lead pipe", true, 1, 1),
        group("Lead electrode", true, 2, 4),
        group("Lead isotope", true, 2, 4));
    var evidence = Map.of(
        2, List.of(def("PLUMB", "p:2", List.of(), List.of(), "Water conduit.")),
        3, List.of(def("CARDIO", "c:3", List.of("c:0"), List.of("ECG sensor"), "Electrocardiogram sensor.")),
        4, List.of(def("CHEM", "ch:4", List.of("ch:0"), List.of("chemical isotope"), "Atomic element isotope.")));
    var refined = ConceptRanker.rank("lead", groups, Variant.REFINED);

    // Direct field "ECG" promotes Lead electrode via ContextRanker; opposing sibling CHEM + "Isotope mass"
    // may lift Lead isotope over Lead pipe, but MUST NEVER cross ContextRanker's direct-field Lead electrode!
    var dec = NeighborRanker.decide("lead", refined, evidence, "ECG", "",
        List.of("Isotope mass", "Chemical purity"), List.of("CHEM", "CHEM"));
    assertTrue(dec.containsKey(3));
    assertTrue(dec.containsKey(4));
    assertEquals("context-field", dec.get(3).reason());
    assertEquals("neighbor-text+source", dec.get(4).reason());
    assertOpaqueReasons(dec, "ecg", "chem", "isotope", "chemical");
    assertEquals(List.of("Lead", "Lead electrode", "Lead isotope", "Lead pipe"),
        SemanticReplay.apply(refined, dec));
  }

  @Test void protectsTierTwoWinnerIdentifiersObsoleteQualifiersAndBoundsLift() {
    // 1. Tier-2 winner stays #1 even when a lower candidate matches both neighbor text and sibling source
    var noExact = List.of(
        group("Alpha vessel", true, 2, 4),
        group("Beta vessel", true, 1, 1),
        group("Marine vessel", true, 1, 1));
    var refinedNoExact = ConceptRanker.rank("vessel", noExact, Variant.REFINED);
    assertEquals(2, refinedNoExact.get(0).tier());
    var evNoExact = Map.of(
        1, List.of(def("GEN", "g:1", List.of(), List.of(), "Container.")),
        2, List.of(def("GEN", "g:2", List.of(), List.of(), "Jar.")),
        3, List.of(def("NAUT", "n:3", List.of("n:0"), List.of("nautical craft"), "Oceanic marine ship.")));
    var decNoExact = NeighborRanker.decide("vessel", refinedNoExact, evNoExact, "", "",
        List.of("Nautical route", "Marine port"), List.of("NAUT"));
    assertFalse(decNoExact.containsKey(1));
    assertEquals(List.of("Alpha vessel", "Marine vessel", "Beta vessel"),
        SemanticReplay.apply(refinedNoExact, decNoExact));

    // 2. Protected tiers (0, 1, 3) and qualifier-penalized hits are never touched
    var id = new Group("ID:1", true, true, false, 0, 1);
    var exact = group("Lead", false, 5, 10);
    var normal = group("Lead rod", true, 1, 1);
    var pathway = group("Lead Pathway", true, 2, 4);
    var obsolete = new Group("Cardiac lead", false, true, true, 5, 10);
    var guarded = List.of(obsolete, pathway, normal, exact, id);
    var guardedRefined = ConceptRanker.rank("lead", guarded, Variant.REFINED);
    var guardedEv = Map.of(
        1, List.of(def("SPEC", "s:1", List.of(), List.of(), "Cardiac monitor sensor.")),
        2, List.of(def("SPEC", "s:2", List.of(), List.of(), "Cardiac monitor sensor.")),
        3, List.of(def("OTHER", "o:3", List.of(), List.of(), "Metallic rod.")));
    var guardedDec = NeighborRanker.decide("lead", guardedRefined, guardedEv, "", "",
        List.of("Cardiac monitor"), List.of("SPEC", "SPEC"));
    assertTrue(guardedDec.isEmpty());
    assertEquals(List.of("ID:1", "Lead", "Lead rod", "Lead Pathway", "Cardiac lead"),
        SemanticReplay.apply(guardedRefined, guardedDec));

    // 3. Bounded lift for deep-tail neighbor match (pos 10 cannot jump all the way to #2)
    var tail = List.of(
        group("Base", false, 6, 12),
        group("Base item 2", false, 1, 1),
        group("Base item 3", false, 1, 1),
        group("Base item 4", false, 1, 1),
        group("Base item 5", false, 1, 1),
        group("Base item 6", false, 1, 1),
        group("Base item 7", false, 1, 1),
        group("Base item 8", false, 1, 1),
        group("Base item 9", false, 1, 1),
        group("Alkaline chemical base", false, 2, 4));
    var tailEv = Map.of(10, List.of(def("CHEM", "c:10", List.of("c:0"), List.of("alkaline compound"), "Reagent.")));
    var tailRefined = ConceptRanker.rank("base", tail, Variant.REFINED);
    var tailDec = NeighborRanker.decide("base", tailRefined, tailEv, "", "",
        List.of("Alkaline reagent", "Chemical molarity"), List.of("CHEM", "CHEM"));
    assertTrue(tailDec.containsKey(10));
    assertTrue(tailDec.get(10).adjustment() >= -16, "Combined neighbor lift must stay bounded");
    var ordered = SemanticReplay.apply(tailRefined, tailDec);
    assertEquals("Base", ordered.get(0));
    int idx = ordered.indexOf("Alkaline chemical base");
    assertTrue(idx > 1 && idx < 9, "Deep tail hit should move up monotonically within bound, got " + idx);
  }

  @Test void avoidsDoubleCountingAndNeverOvertakesLaterPositionContextPromotion() {
    // 1. Multiple defining IRIs from the same source on one group count once (no source inflation),
    //    and a neighbor hit at pos=4 cannot overtake a ContextRanker-promoted hit from pos=5 on cost tie.
    var groups = List.of(
        group("Lead", false, 6, 12),
        group("Lead pipe", true, 1, 1),
        group("Lead weight", true, 1, 1),
        group("Lead isotope", true, 2, 4),
        group("Lead electrode", true, 2, 4));
    var evidence = Map.of(
        2, List.of(def("PLUMB", "p:2", List.of(), List.of(), "Water conduit.")),
        3, List.of(def("WEIGHT", "w:3", List.of(), List.of(), "Fishing sinker.")),
        4, List.of(
            def("CHEM", "ch:4a", List.of("ch:0"), List.of("chemical isotope"), "Atomic element isotope."),
            def("CHEM", "ch:4b", List.of("ch:0"), List.of("chemical isotope"), "Duplicate source entry.")),
        5, List.of(def("CARDIO", "c:5", List.of("c:0"), List.of("ECG sensor"), "Electrocardiogram sensor.")));
    var refined = ConceptRanker.rank("lead", groups, Variant.REFINED);

    // ContextRanker lifts Lead electrode (pos 5, cost 20 -> cost 7) above pos 2 (cost 8).
    // NeighborRanker evaluates Lead isotope (pos 4): crossing pos 2 would tie cost 7 with pos 5 (and 4 < 5!),
    // so the boundary check stops Lead isotope cleanly at cost 11 (ahead of pos 3, behind pos 5 and pos 2)
    // and never overtakes ContextRanker's direct-field Lead electrode!
    var dec = NeighborRanker.decide("lead", refined, evidence, "ECG", "",
        List.of("Isotope mass", "Chemical purity"), List.of("CHEM"));
    var ordered = SemanticReplay.apply(refined, dec);
    assertEquals("Lead", ordered.get(0));
    assertEquals("Lead electrode", ordered.get(1));
    assertTrue(ordered.indexOf("Lead isotope") < ordered.indexOf("Lead weight"));
    assertOpaqueReasons(dec, "ecg", "chem", "isotope", "chemical");
  }
}
