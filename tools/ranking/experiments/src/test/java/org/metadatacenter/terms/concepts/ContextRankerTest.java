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

class ContextRankerTest {
  private static Group group(String label, boolean exactAlias, int owners, int members) {
    return new Group(label, false, false, exactAlias, owners, members);
  }

  private static Evidence def(String source, String iri, List<String> anc, List<String> ancLabels, String definition) {
    return new Evidence(source, iri, true, anc, ancLabels, definition);
  }

  private static Evidence imp(String source, String iri, List<String> anc, List<String> ancLabels, String definition) {
    return new Evidence(source, iri, false, anc, ancLabels, definition);
  }

  private static void assertOpaqueReason(Map<Integer, Decision> decisions, String... forbiddenSubstrings) {
    for (Decision d : decisions.values()) {
      assertNotEquals(0, d.adjustment());
      assertFalse(d.reason().isBlank());
      String lower = d.reason().toLowerCase();
      for (String secret : forbiddenSubstrings) {
        assertFalse(lower.contains(secret.toLowerCase()),
            "Reason code must never disclose context text: " + d.reason());
      }
    }
  }

  @Test void singleWordFieldClueDisambiguatesViaLabelAndEvidenceWithoutLeakingContext() {
    var groups = List.of(
        group("Lead", false, 6, 12),
        group("Lead pipe", true, 1, 1),
        group("Lead electrode", true, 2, 4));
    var evidence = Map.of(
        2, List.of(def("ENVO", "envo:1", List.of("envo:0"), List.of("plumbing conduit"), "Metallic water pipe.")),
        3, List.of(def("NCIT", "ncit:1", List.of("ncit:0"), List.of("ECG sensor"), "Electrocardiogram recording lead.")));

    var refined = ConceptRanker.rank("lead", groups, Variant.REFINED);
    var decisions = ContextRanker.decide("lead", refined, evidence, "ECG", "");
    assertTrue(decisions.containsKey(3));
    assertTrue(decisions.get(3).adjustment() < 0);
    assertOpaqueReason(decisions, "ecg", "electrocardiogram", "lead");
    assertEquals(List.of("Lead", "Lead electrode", "Lead pipe"),
        SemanticReplay.apply(refined, decisions));
  }

  @Test void fieldOutweighsOpposingTemplateContext() {
    var groups = List.of(
        group("Culture", false, 5, 10),
        group("Cultural group", true, 2, 4),
        group("Bacterial culture", true, 2, 5));
    var evidence = Map.of(
        2, List.of(def("S1", "iri:1", List.of("iri:p1"), List.of("sociology concept"),
            "Demographic community studied in anthropology.")),
        3, List.of(def("S2", "iri:2", List.of("iri:p2"), List.of("microbiology specimen"),
            "Growth of bacterial colonies on nutrient medium.")));

    var refined = ConceptRanker.rank("culture", groups, Variant.REFINED);
    var decisions = ContextRanker.decide(
        "culture", refined, evidence,
        "Microbiology specimen",
        "Sociology and anthropology demographic survey template");
    assertTrue(decisions.containsKey(3));
    assertFalse(decisions.containsKey(2), "Opposing template-only match must not beat active field match");
    assertOpaqueReason(decisions, "microbiology", "specimen", "sociology", "anthropology");
    assertEquals(List.of("Culture", "Bacterial culture", "Cultural group"),
        SemanticReplay.apply(refined, decisions));
  }

  @Test void templateContextWorksConservativelyWhenFieldIsBoilerplateOnly() {
    var groups = List.of(
        group("Plasma", false, 6, 12),
        group("Ionized plasma", true, 1, 2),
        group("Blood plasma", true, 2, 5));
    var evidence = Map.of(
        2, List.of(def("P1", "iri:ion", List.of("iri:phys"), List.of("ionized gas"), "Electrically charged gas.")),
        3, List.of(def("P2", "iri:bld", List.of("iri:hem"), List.of("hematology fluid"),
            "Liquid component of whole circulation containing coagulation proteins.")));

    var refined = ConceptRanker.rank("plasma", groups, Variant.REFINED);
    var decisions = ContextRanker.decide(
        "plasma", refined, evidence,
        "Select controlled vocabulary value for this metadata field",
        "Hematology coagulation specimen collection template");
    assertTrue(decisions.containsKey(3));
    assertEquals("context-template", decisions.get(3).reason());
    assertOpaqueReason(decisions, "hematology", "coagulation", "specimen");
    assertEquals(List.of("Plasma", "Blood plasma", "Ionized plasma"),
        SemanticReplay.apply(refined, decisions));
  }

  @Test void exactFallbackOnEmptyBoilerplateOrQueryOnlyContext() {
    var groups = List.of(
        group("Cell", false, 8, 20),
        group("Cellular Telephone", true, 1, 1),
        group("Biological cell", true, 3, 9));
    var evidence = Map.of(
        2, List.of(def("S1", "iri:phone", List.of(), List.of(), "Portable wireless handset.")),
        3, List.of(def("S2", "iri:bio", List.of(), List.of(), "Membrane-enclosed living compartment.")));
    var refined = ConceptRanker.rank("cell", groups, Variant.REFINED);

    assertTrue(ContextRanker.decide("cell", refined, evidence, null, null).isEmpty());
    assertTrue(ContextRanker.decide("cell", refined, evidence, "  ", "").isEmpty());
    assertTrue(ContextRanker.decide("cell", refined, evidence,
        "Select controlled term value", "General metadata template description").isEmpty());
    // Query-only / query-stem repetition must yield exact fallback
    assertTrue(ContextRanker.decide("cell", refined, evidence,
        "Cell cellular cells field", "Cells template").isEmpty());
  }

  @Test void ignoresImportsDuplicateEvidenceAndUbiquitousPoolTerms() {
    var groups = List.of(
        group("Scale", false, 5, 10),
        group("Fish scale", true, 1, 1),
        group("Weighing scale", true, 1, 1),
        group("Musical scale", true, 1, 1),
        group("Map scale", true, 1, 1));

    // Candidate 3 has ONLY imported (defining=false) evidence mentioning "acoustic", plus duplicates -> must abstain!
    var importOnly = Map.of(
        2, List.of(def("A", "iri:2", List.of(), List.of(), "Standardized object for study.")),
        3, List.of(
            imp("W1", "iri:3", List.of("iri:p"), List.of("acoustic device"), "Acoustic pitch reference."),
            imp("W2", "iri:3", List.of("iri:p"), List.of("acoustic device"), "Acoustic pitch reference.")),
        4, List.of(def("B", "iri:4", List.of(), List.of(), "Standardized object for study.")),
        5, List.of(def("C", "iri:5", List.of(), List.of(), "Standardized object for study.")));
    var refined = ConceptRanker.rank("scale", groups, Variant.REFINED);
    assertTrue(ContextRanker.decide("scale", refined, importOnly, "Acoustic pitch", "").isEmpty());

    // Ubiquitous token ("standardized" in 4/4 eligible groups) fails specificity filter -> must abstain!
    var ubiquitous = Map.of(
        2, List.of(def("A", "iri:2", List.of(), List.of(), "Standardized aquatic plate.")),
        3, List.of(def("B", "iri:3", List.of(), List.of(), "Standardized balance instrument.")),
        4, List.of(def("C", "iri:4", List.of(), List.of(), "Standardized tonal sequence.")),
        5, List.of(def("D", "iri:5", List.of(), List.of(), "Standardized cartographic ratio.")));
    assertTrue(ContextRanker.decide("scale", refined, ubiquitous, "Standardized", "").isEmpty());
  }

  @Test void protectsWinnerEvenInTierTwoAndProtectsIdentifiersObsoleteAndQualifiers() {
    // Case 1: No exact tier-1 match, so winner is itself tier 2 -> winner MUST stay rank 1 under SemanticReplay.apply!
    var tier2Winner = List.of(
        group("Alpha vessel", true, 2, 4),
        group("Beta vessel", true, 1, 1),
        group("Gamma marine vessel", true, 1, 1));
    var refinedNoExact = ConceptRanker.rank("vessel", tier2Winner, Variant.REFINED);
    assertEquals(2, refinedNoExact.get(0).tier());
    var evNoExact = Map.of(
        1, List.of(def("A", "iri:1", List.of(), List.of(), "General container.")),
        2, List.of(def("B", "iri:2", List.of(), List.of(), "Storage jar.")),
        3, List.of(def("C", "iri:3", List.of("iri:m"), List.of("nautical craft"), "Oceanic marine ship.")));
    var decNoExact = ContextRanker.decide("vessel", refinedNoExact, evNoExact, "Marine nautical ship", "");
    assertFalse(decNoExact.containsKey(1));
    // Winner stays rank 1 while Gamma marine vessel promotes to rank 2 ahead of Beta vessel!
    assertEquals(List.of("Alpha vessel", "Gamma marine vessel", "Beta vessel"),
        SemanticReplay.apply(refinedNoExact, decNoExact));

    // Case 2: Identifier (tier 0), exact (tier 1), qualifier-penalized (qual > 0), and obsolete (tier 3) untouched
    var id = new Group("ID:1", true, true, false, 0, 1);
    var exact = group("Lead", false, 5, 10);
    var normal = group("Lead rod", true, 1, 1);
    var pathway = group("Lead Pathway", true, 2, 4);
    var obsolete = new Group("Electrocardiogram lead", false, true, true, 5, 10);
    var guardedGroups = List.of(obsolete, pathway, normal, exact, id);
    var guardedRefined = ConceptRanker.rank("lead", guardedGroups, Variant.REFINED);
    var guardedEv = Map.of(
        1, List.of(def("A", "iri:obs", List.of(), List.of(), "Electrocardiogram cardiac sensor.")),
        2, List.of(def("B", "iri:pw", List.of(), List.of(), "Electrocardiogram cardiac sensor.")),
        3, List.of(def("C", "iri:rod", List.of(), List.of(), "Metallic bar.")));
    var guardedDec = ContextRanker.decide("lead", guardedRefined, guardedEv, "Electrocardiogram cardiac", "");
    assertTrue(guardedDec.isEmpty());
    assertEquals(List.of("ID:1", "Lead", "Lead rod", "Lead Pathway", "Electrocardiogram lead"),
        SemanticReplay.apply(guardedRefined, guardedDec));
  }

  @Test void promotionIsBoundedForDeepTailCandidates() {
    // Candidate 9 slots down (cost 40 vs pos 2 cost 8 -> delta 32 > MAX_FIELD_LIFT 20) moves up bounded, not to #2
    var groups = List.of(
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
    var evMap = Map.of(
        10, List.of(def("CHEBI", "chebi:1", List.of("chebi:0"), List.of("alkaline compound"),
            "Proton acceptor alkaline chemical reagent.")));
    var refined = ConceptRanker.rank("base", groups, Variant.REFINED);
    var dec = ContextRanker.decide("base", refined, evMap, "Alkaline chemical reagent", "");
    assertTrue(dec.containsKey(10));
    assertTrue(dec.get(10).adjustment() >= -20, "Promotion must stay bounded");
    var ordered = SemanticReplay.apply(refined, dec);
    assertEquals("Base", ordered.get(0));
    int newIdx = ordered.indexOf("Alkaline chemical base");
    assertTrue(newIdx > 1 && newIdx < 9, "Should rise monotonically within bounded window, got index " + newIdx);
  }
}
