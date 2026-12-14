package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.concepts.ConceptRanker.Group;
import org.metadatacenter.terms.concepts.ConceptRanker.Score;
import org.metadatacenter.terms.concepts.ConceptRanker.Variant;
import org.metadatacenter.terms.concepts.SemanticRanker.Decision;
import org.metadatacenter.terms.concepts.SemanticRanker.Evidence;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SemanticRankerTest {
  private static Group group(String label, boolean exactAlias, int owners, int members) {
    return new Group(label, false, false, exactAlias, owners, members);
  }

  private static Evidence def(String source, String iri, List<String> anc, List<String> ancLabels, String definition) {
    return new Evidence(source, iri, true, anc, ancLabels, definition);
  }

  private static Evidence imp(String source, String iri, List<String> anc, List<String> ancLabels, String definition) {
    return new Evidence(source, iri, false, anc, ancLabels, definition);
  }

  private static List<String> applyAndSort(
      String query, List<Group> groups, Map<Integer, List<Evidence>> evidence) {
    List<Score> refined = ConceptRanker.rank(query, groups, Variant.REFINED);
    Map<Integer, Decision> decisions = SemanticRanker.decide(query, refined, evidence);
    for (Decision d : decisions.values()) {
      assertNotEquals(0, d.adjustment(), "Only nonzero adjustments may be returned");
      assertNotNull(d.reason());
      assertFalse(d.reason().isBlank());
    }
    return refined.stream()
        .sorted(Comparator.comparingInt(Score::tier)
            .thenComparingInt(s -> s.cost() + decisions.getOrDefault(s.position(), new Decision(0, "")).adjustment())
            .thenComparingInt(Score::position))
        .map(s -> s.group().label())
        .toList();
  }

  @Test void cellPromotesCorroboratedBiologicalCellOverCellularTelephone() {
    var groups = List.of(
        group("Cell", false, 8, 20),
        group("Cellular Telephone", true, 1, 1),
        group("Eukaryotic cell", false, 2, 6));
    var evidence = Map.of(
        1, List.of(
            def("CL", "obo:CL_0000000", List.of("obo:CARO_0000003"), List.of("anatomical structure"),
                "A membrane-enclosed compartment of protoplasm forming a living structural unit."),
            def("NCIT", "ncit:C12508", List.of("ncit:C12219"), List.of("Anatomic Structure"),
                "The smallest units of living protoplasm enclosed by a plasma membrane.")),
        2, List.of(
            def("NCIT", "ncit:C50000", List.of("ncit:C16833"), List.of("Medical Device"),
                "A portable wireless cellular telephone device for voice communication.")),
        3, List.of(
            def("CL", "obo:CL_0000255", List.of("obo:CL_0000000"), List.of("cell"),
                "Any membrane-enclosed compartment containing a nucleus and protoplasm."),
            def("GO", "obo:CL_0000255", List.of("obo:CL_0000000"), List.of("cell"),
                "A eukaryotic organismal unit with a membrane-bound nucleus.")));

    var refined = ConceptRanker.rank("cell", groups, Variant.REFINED);
    var decisions = SemanticRanker.decide("cell", refined, evidence);
    assertTrue(decisions.containsKey(3));
    assertTrue(decisions.get(3).adjustment() < 0);
    assertFalse(decisions.containsKey(1));
    assertEquals(List.of("Cell", "Eukaryotic cell", "Cellular Telephone"),
        applyAndSort("cell", groups, evidence));
  }

  @Test void cancerPromotesContextCorroboratedNeoplasmOverUnrelatedSense() {
    var groups = List.of(
        group("Cancer", false, 6, 15),
        group("Tropic of Cancer", true, 1, 1),
        group("Malignant Neoplasm", true, 3, 10));
    var evidence = Map.of(
        1, List.of(
            def("DOID", "obo:DOID_162", List.of("obo:DOID_14566"), List.of("disease of cellular proliferation"),
                "A malignant neoplasm characterized by abnormal uncontrolled proliferation and invasive tumor growth."),
            def("NCIT", "ncit:C9305", List.of("ncit:C3262"), List.of("Neoplasm"),
                "A tumor composed of atypical malignant neoplastic tissue showing uncontrolled proliferation.")),
        2, List.of(
            def("ENVO", "obo:ENVO_999", List.of("obo:ENVO_100"), List.of("geographic line"),
                "The northernmost circle of latitude on Earth where the sun appears directly overhead.")),
        3, List.of(
            def("MONDO", "obo:MONDO_0004992", List.of("obo:MONDO_0005070"), List.of("neoplasm"),
                "An abnormal malignant tumor marked by uncontrolled proliferation of invasive tissue."),
            def("MESH", "mesh:D009369", List.of("mesh:D009369_P"), List.of("Neoplasms"),
                "Malignant tumor exhibiting uncontrolled proliferation and metastasis.")));

    assertEquals(List.of("Cancer", "Malignant Neoplasm", "Tropic of Cancer"),
        applyAndSort("cancer", groups, evidence));
  }

  @Test void heartPromotesSameDefiningIriSynonymOverWeakShapeAlias() {
    var groups = List.of(
        group("Heart", false, 7, 18),
        group("Heart-shaped", true, 1, 1),
        group("Cardiac organ", true, 2, 5));
    var evidence = Map.of(
        1, List.of(
            def("UBERON", "obo:UBERON_0000948", List.of("obo:UBERON_0000062"), List.of("organ"),
                "A hollow muscular organ that pumps blood through vessels."),
            def("FMA", "fma:7088", List.of("fma:67498"), List.of("Organ"),
                "Muscular cardiovascular organ responsible for pumping blood.")),
        2, List.of(
            def("PATO", "obo:PATO_0001873", List.of("obo:PATO_0000052"), List.of("shape"),
                "A shape quality inhering in a bearer resembling a stylized valentine outline.")),
        3, List.of(
            def("UBERON", "obo:UBERON_0000948", List.of("obo:UBERON_0000062"), List.of("organ"),
                "Hollow muscular organ pumping blood.")));

    var refined = ConceptRanker.rank("heart", groups, Variant.REFINED);
    var decisions = SemanticRanker.decide("heart", refined, evidence);
    assertTrue(decisions.get(3).reason().startsWith("same-iri"));
    assertEquals(List.of("Heart", "Cardiac organ", "Heart-shaped"),
        applyAndSort("heart", groups, evidence));
  }

  @Test void negativeControlWeakAndMissingEvidenceAbstains() {
    // 1. Missing evidence on predecessor -> abstain (do not demote uninspected hit)
    var groups = List.of(
        group("Heart", false, 6, 12),
        group("Uninspected synonym", true, 1, 1),
        group("Cardiac organ", true, 2, 5));
    var missingPrev = Map.of(
        1, List.of(def("UBERON", "obo:UBERON_0000948", List.of(), List.of(), "Hollow muscular organ.")),
        3, List.of(def("UBERON", "obo:UBERON_0000948", List.of(), List.of(), "Hollow muscular organ.")));
    assertTrue(SemanticRanker.decide("heart", ConceptRanker.rank("heart", groups, Variant.REFINED), missingPrev).isEmpty());

    // 2. No exact active tier-1 anchor -> abstain
    var noAnchor = List.of(group("Cardiac organ", true, 2, 5), group("Myocardium", true, 2, 5));
    assertTrue(SemanticRanker.decide("heart", ConceptRanker.rank("heart", noAnchor, Variant.REFINED), missingPrev).isEmpty());

    // 3. Single-source anchor with child only (no same-iri) -> abstain
    var weakAnchor = Map.of(
        1, List.of(def("CL", "obo:CL_0000000", List.of(), List.of(), "Living unit.")),
        2, List.of(def("NCIT", "ncit:C50000", List.of("ncit:C16833"), List.of("Device"), "Telephone.")),
        3, List.of(def("CL", "obo:CL_0000255", List.of("obo:CL_0000000"), List.of("cell"), "Eukaryote.")));
    var cellGroups = List.of(group("Cell", false, 1, 1), group("Cellular Telephone", true, 1, 1), group("Eukaryotic cell", false, 2, 4));
    assertTrue(SemanticRanker.decide("cell", ConceptRanker.rank("cell", cellGroups, Variant.REFINED), weakAnchor).isEmpty());
  }

  @Test void negativeControlDuplicateImportsNeverInflateSupport() {
    var groups = List.of(
        group("Cell", false, 6, 12),
        group("Cellular Telephone", true, 1, 1),
        group("Imported Leaf", false, 0, 5));
    // Anchor has ONLY imported entries -> no defining IRIs -> must abstain!
    var importedAnchor = Map.of(
        1, List.of(
            imp("W1", "obo:CL_0000000", List.of(), List.of(), "Membrane protoplasm compartment."),
            imp("W2", "obo:CL_0000000", List.of(), List.of(), "Membrane protoplasm compartment.")),
        2, List.of(def("NCIT", "ncit:C50000", List.of(), List.of(), "Wireless phone.")),
        3, List.of(def("CL", "obo:CL_0000000", List.of(), List.of(), "Membrane protoplasm compartment.")));
    assertTrue(SemanticRanker.decide("cell", ConceptRanker.rank("cell", groups, Variant.REFINED), importedAnchor).isEmpty());

    // Defining anchor, but candidate has only duplicate imports of a child IRI (defining=false) -> abstain!
    var importedCandidate = Map.of(
        1, List.of(
            def("CL", "obo:CL_0000000", List.of(), List.of(), "Membrane protoplasm compartment."),
            def("NCIT", "ncit:C12508", List.of(), List.of(), "Living protoplasm membrane unit.")),
        2, List.of(def("NCIT", "ncit:C50000", List.of(), List.of(), "Wireless phone.")),
        3, List.of(
            imp("W1", "obo:CL_0000255", List.of("obo:CL_0000000"), List.of("cell"), "Membrane protoplasm compartment."),
            imp("W2", "obo:CL_0000255", List.of("obo:CL_0000000"), List.of("cell"), "Membrane protoplasm compartment."),
            imp("W3", "obo:CL_0000255", List.of("obo:CL_0000000"), List.of("cell"), "Membrane protoplasm compartment.")));
    assertTrue(SemanticRanker.decide("cell", ConceptRanker.rank("cell", groups, Variant.REFINED), importedCandidate).isEmpty());
  }

  @Test void negativeControlSharedGenericAncestorsNeverPromoteUnrelatedSiblings() {
    var groups = List.of(
        group("Heart", false, 6, 15),
        group("Heart-shaped", true, 1, 1),
        group("Liver", false, 4, 10));
    // Heart and Liver share multi-word generic parents ("anatomical organ", "material anatomical entity"),
    // even across distinct parent IRIs, NOT Heart's defining IRI. Must abstain!
    var sharedAnc = Map.of(
        1, List.of(
            def("UBERON", "obo:UBERON_0000948", List.of("obo:UBERON_0000062", "obo:BFO_0000040"),
                List.of("anatomical organ", "material anatomical entity"), "Muscular pumping cardiovascular structure."),
            def("FMA", "fma:7088", List.of("fma:67498", "obo:BFO_0000040"),
                List.of("Anatomical Organ", "material anatomical entity"), "Cardiovascular muscular pumping chamber.")),
        2, List.of(
            def("PATO", "obo:PATO_0001873", List.of("obo:PATO_0000052"), List.of("shape"),
                "Outlined shape quality.")),
        3, List.of(
            def("UBERON", "obo:UBERON_0002107", List.of("obo:UBERON_0000062", "obo:BFO_0000040"),
                List.of("anatomical organ", "material anatomical entity"), "Bile-secreting hepatic metabolic gland."),
            def("FMA", "fma:7197", List.of("fma:67498", "obo:BFO_0000040"),
                List.of("Anatomical Organ", "material anatomical entity"), "Hepatic digestive gland producing bile.")));
    assertTrue(SemanticRanker.decide("heart", ConceptRanker.rank("heart", groups, Variant.REFINED), sharedAnc).isEmpty());
  }

  @Test void negativeControlStrongLexicalFalsePositiveAndSubtypeGuard() {
    // 1. Lexical false positive repeating query stem ("cellular", "cells") must NOT trigger context overlap
    var fpGroups = List.of(
        group("Cell", false, 6, 15),
        group("Room", true, 1, 1),
        group("Cellular Telephone", true, 2, 4));
    var fpEvidence = Map.of(
        1, List.of(
            def("CL", "obo:CL_0000000", List.of(), List.of(), "Cellular membrane protoplasm compartment."),
            def("NCIT", "ncit:C12508", List.of(), List.of(), "Cells forming living protoplasm membrane.")),
        2, List.of(def("ENVO", "envo:1", List.of(), List.of(), "Small enclosed architectural chamber.")),
        3, List.of(
            def("NCIT", "ncit:C50000", List.of(), List.of(), "Cellular radio transceiver across cellular network cells."),
            def("SNOMED", "snomed:99", List.of(), List.of(), "Mobile cellular handset connecting network cells.")));
    assertTrue(SemanticRanker.decide("cell", ConceptRanker.rank("cell", fpGroups, Variant.REFINED), fpEvidence).isEmpty());

    // 2. Direct child must NOT leapfrog a corroborated multi-owner synonym (no arbitrary subtype bonus)
    var subtypeGroups = List.of(
        group("Lung cancer", false, 6, 15),
        group("Lung Carcinoma", true, 4, 18),
        group("Small Cell Lung Cancer", true, 7, 10));
    var subtypeEv = Map.of(
        1, List.of(
            def("DOID", "obo:DOID_1324", List.of(), List.of(), "Malignant pulmonary neoplasm."),
            def("NCIT", "ncit:C4878", List.of(), List.of(), "Pulmonary malignant neoplasm.")),
        2, List.of(
            def("MONDO", "obo:MONDO_9999", List.of(), List.of(), "Carcinoma arising in pulmonary tissue.")),
        3, List.of(
            def("DOID", "obo:DOID_5409", List.of("obo:DOID_1324"), List.of("lung cancer"),
                "Neuroendocrine malignant pulmonary neoplasm."),
            def("NCIT", "ncit:C4917", List.of("ncit:C4878"), List.of("Lung Neoplasm"),
                "Aggressive pulmonary malignant neoplasm.")));
    assertTrue(SemanticRanker.decide("lung cancer",
        ConceptRanker.rank("lung cancer", subtypeGroups, Variant.REFINED), subtypeEv).isEmpty());
  }

  @Test void respectsProtectedTiersAndQualifierPenalties() {
    var id = new Group("CL:0000000", true, true, false, 0, 1);
    var exact = group("Cell", false, 6, 15);
    var weak = group("Cellular Telephone", true, 1, 1);
    var pathway = group("Cell Pathway", true, 3, 8);
    var obsolete = new Group("Biological cell", false, true, true, 5, 10);
    var groups = List.of(obsolete, pathway, weak, exact, id);

    // Even if pathway and obsolete carry anchor's defining IRI, neither may be promoted!
    var evidence = Map.of(
        1, List.of(def("CL", "obo:CL_0000000", List.of(), List.of(), "Living protoplasm membrane.")),
        2, List.of(def("CL", "obo:CL_0000000", List.of(), List.of(), "Living protoplasm membrane.")),
        3, List.of(def("NCIT", "ncit:C50000", List.of(), List.of(), "Wireless phone.")),
        4, List.of(
            def("CL", "obo:CL_0000000", List.of(), List.of(), "Living protoplasm membrane."),
            def("NCIT", "ncit:C12508", List.of(), List.of(), "Living protoplasm membrane.")));

    var refined = ConceptRanker.rank("cell", groups, Variant.REFINED);
    assertTrue(SemanticRanker.decide("cell", refined, evidence).isEmpty());
    assertEquals(List.of("CL:0000000", "Cell", "Cellular Telephone", "Cell Pathway", "Biological cell"),
        applyAndSort("cell", groups, evidence));
  }

  @Test void crossesContiguousWeakAliasesAndHandlesEmptyInputsSafely() {
    var groups = List.of(
        group("Cell", false, 8, 20),
        group("Cellular Telephone", true, 1, 1),
        group("Prison cell", true, 1, 1),
        group("Biological cell", true, 3, 9));
    var evidence = Map.of(
        1, List.of(
            def("CL", "obo:CL_0000000", List.of(""), List.of(""), "Membrane-enclosed protoplasm unit."),
            def("NCIT", "ncit:C12508", List.of(), List.of(), "Living protoplasm compartment.")),
        2, List.of(def("NCIT", "ncit:C50000", List.of("ncit:C16833"), List.of("Device"), "Wireless handset.")),
        3, List.of(def("ENVO", "envo:555", List.of("envo:100"), List.of("Room"), "Detention enclosure.")),
        4, List.of(def("CL", "obo:CL_0000000", List.of(), List.of(), "")));
    assertEquals(List.of("Cell", "Biological cell", "Cellular Telephone", "Prison cell"),
        applyAndSort("cell", groups, evidence));

    assertThrows(IllegalArgumentException.class, () -> SemanticRanker.decide("  ", List.of(), Map.of()));
    assertTrue(SemanticRanker.decide("cell", List.of(), evidence).isEmpty());
    assertTrue(SemanticRanker.decide("cell", ConceptRanker.rank("cell", groups, Variant.REFINED), Map.of()).isEmpty());
  }
}
