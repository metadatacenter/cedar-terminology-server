package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.concepts.ConceptRanker.Group;
import org.metadatacenter.terms.concepts.ConceptRanker.Score;
import org.metadatacenter.terms.concepts.ConceptRanker.Variant;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class RefinedRankerTest {
  private static Group live(String label) {
    return new Group(label, false, false, false, 1, 1);
  }

  private static Group alias(String label, int owners, int members) {
    return new Group(label, false, false, true, owners, members);
  }

  private static List<String> labels(String query, List<Group> groups, Variant variant) {
    return ConceptRanker.rank(query, groups, variant).stream().map(s -> s.group().label()).toList();
  }

  @Test void preservesIdentifierExactAndObsoleteGuardrailsAndCostInvariant() {
    var id = new Group("12345", true, true, false, 0, 1);
    var exact = live("MELANOMA");
    var related = alias("Malignant melanoma", 2, 5);
    var pathway = live("Melanoma Pathway");
    var obsolete = new Group("Melanoma", false, true, true, 10, 20);
    var input = List.of(obsolete, pathway, related, exact, id);

    var scores = ConceptRanker.rank("melanoma", input, Variant.REFINED);
    assertEquals(List.of("12345", "MELANOMA", "Malignant melanoma", "Melanoma Pathway", "Melanoma"),
        scores.stream().map(s -> s.group().label()).toList());
    for (Score s : scores) {
      assertEquals(4 * s.position() + s.lexical() + s.qualifier() + s.support(), s.cost());
    }
    assertEquals(0, scores.get(0).tier());
    assertEquals(1, scores.get(1).tier());
    assertEquals(3, scores.get(4).tier());
  }

  @Test void keepsMelanomaMovementAndHonorsExplicitIntent() {
    var melanoma = List.of(
        live("Melanoma"),
        live("Melanoma Pathway"),
        live("NCI CTEP SDC Melanoma Sub-Category Terminology"),
        alias("Malignant melanoma", 2, 6));
    assertEquals(
        List.of("Melanoma", "Malignant melanoma", "Melanoma Pathway",
            "NCI CTEP SDC Melanoma Sub-Category Terminology"),
        labels("melanoma", melanoma, Variant.REFINED));

    // Explicit singular/plural pathway intent is never penalized
    var explicitPathway = ConceptRanker.rank("melanoma pathway",
        List.of(live("Melanoma Pathways"), live("Melanoma Pathway")), Variant.REFINED);
    assertEquals("Melanoma Pathway", explicitPathway.get(0).group().label());
    assertEquals(0, explicitPathway.get(1).qualifier());

    // Explicit measurement and terminology intents are never penalized
    assertEquals(0, ConceptRanker.rank("blood pressure measurement",
        List.of(live("Systolic blood pressure measurement")), Variant.REFINED).get(0).qualifier());
    assertEquals(0, ConceptRanker.rank("specimen type terminology",
        List.of(live("CDISC SDTM Specimen Type Terminology")), Variant.REFINED).get(0).qualifier());

    // Word boundary check: "cellular pathway" does not contain whole word "cell"
    assertEquals(0, ConceptRanker.rank("cell",
        List.of(live("cellular pathway")), Variant.REFINED).get(0).qualifier());
  }

  @Test void preventsSuffixOnlyPromotionOfNarrowSubtypesOverBroaderSynonyms() {
    // Broad synonym vs. narrower suffix-matching compound
    var lung = List.of(
        live("Lung cancer"),
        alias("Lung Carcinoma", 4, 18),
        alias("Small Cell Lung Cancer", 7, 10));
    assertEquals(List.of("Lung cancer", "Lung Carcinoma", "Small Cell Lung Cancer"),
        labels("lung cancer", lung, Variant.REFINED));

    var mega = List.of(
        live("Megakaryocyte"),
        alias("Megakaryocytes", 8, 15),
        alias("blood megakaryocyte", 1, 1));
    assertEquals(List.of("Megakaryocyte", "Megakaryocytes", "blood megakaryocyte"),
        labels("megakaryocyte", mega, Variant.REFINED));

    var vwd = List.of(
        live("von Willebrand disease"),
        alias("von Willebrand disease (hereditary or acquired)", 1, 4),
        alias("hereditary von Willebrand disease", 1, 4));
    assertEquals(
        List.of("von Willebrand disease", "von Willebrand disease (hereditary or acquired)",
            "hereditary von Willebrand disease"),
        labels("von Willebrand disease", vwd, Variant.REFINED));

    var urinalysis = List.of(live("Urinalysis"), live("Urinalysis, NOS"), live("Bland urinalysis"));
    assertEquals(List.of("Urinalysis", "Urinalysis, NOS", "Bland urinalysis"),
        labels("urinalysis", urinalysis, Variant.REFINED));
  }

  @Test void penalizesNumericOnlyOpaqueLabelsWithoutBreakingNumericQueries() {
    var aml = List.of(
        live("acute myeloid leukemia"),
        alias("acute myeloid leukemia by FAB classification", 1, 4),
        alias("7343", 1, 1),
        alias("acute myelogenous leukemia", 4, 8));
    var ranked = labels("acute myeloid leukemia", aml, Variant.REFINED);
    assertEquals("acute myeloid leukemia", ranked.get(0));
    assertEquals("acute myelogenous leukemia", ranked.get(1));
    assertTrue(ranked.indexOf("acute myeloid leukemia by FAB classification") < ranked.indexOf("7343"));

    // A purely numeric query does not penalize numeric labels
    var numericQuery = ConceptRanker.rank("7343", List.of(live("73430"), live("7343")), Variant.REFINED);
    assertEquals("7343", numericQuery.get(0).group().label());
    assertEquals(0, numericQuery.get(1).qualifier());
  }

  @Test void penalizesUnrequestedNegationsWhileHonoringExplicitNegationIntent() {
    var poly = List.of(live("Polydactyly"), live("polydactyly AE"), live("No polydactyly"));
    assertEquals(List.of("Polydactyly", "polydactyly AE", "No polydactyly"),
        labels("polydactyly", poly, Variant.REFINED));

    var trailingNeg = List.of(live("BRAF V600E Negative"), live("BRAF V600E mutant protein"));
    assertEquals(List.of("BRAF V600E mutant protein", "BRAF V600E Negative"),
        labels("BRAF V600E", trailingNeg, Variant.REFINED));

    // Explicit negation query is not penalized
    assertEquals(0, ConceptRanker.rank("no polydactyly",
        List.of(live("No polydactyly observed")), Variant.REFINED).get(0).qualifier());
    assertEquals(0, ConceptRanker.rank("HER2 negative",
        List.of(live("HER2/Neu Negative")), Variant.REFINED).get(0).qualifier());

    // Internal modifier "negative" in biological phrasing is not falsely treated as trailing negation
    assertEquals(0, ConceptRanker.rank("bacteria",
        List.of(live("Gram-negative bacteria")), Variant.REFINED).get(0).qualifier());
  }

  @Test void preservesExactNormalizedTokenMatchAndDoesNotDemoteCanonicalAssayLabels() {
    // Punctuation-wrapped exact token sequence rises ahead of one preceding non-exact hit
    var quoted = List.of(live("Furosemide poisoning"), live("'Furosemide'"));
    assertEquals(List.of("'Furosemide'", "Furosemide poisoning"),
        labels("furosemide", quoted, Variant.REFINED));

    // Canonical method labels appending "assay" are not demoted by REFINED
    var pcr = List.of(
        live("polymerase chain reaction"),
        live("polymerase chain reaction assay"),
        live("nested polymerase chain reaction"));
    assertEquals(List.of("polymerase chain reaction", "polymerase chain reaction assay",
            "nested polymerase chain reaction"),
        labels("polymerase chain reaction", pcr, Variant.REFINED));
    assertEquals(0, ConceptRanker.rank("RNA-seq",
        List.of(live("RNA-seq assay")), Variant.REFINED).get(0).qualifier());
  }

  @Test void preferSupportedDirectFormsWithoutLiftingSuffixSubtypes() {
    var exact = alias("Cell", 6, 20);
    var weak = alias("Cell Device", 1, 200);
    var strong = alias("Cell Line", 4, 12);
    var plural = alias("Cells", 3, 5);
    var suffix = alias("Blood cell", 8, 20);
    assertEquals(List.of("Cell", "Cells", "Cell Line", "Cell Device", "Blood cell"),
        labels("cell", List.of(exact, weak, strong, plural, suffix), Variant.REFINED));
    var synonym = alias("Biological unit", 2, 3);
    var anchored = List.of(exact, synonym, strong);
    assertEquals(anchored.stream().map(Group::label).toList(), labels("cell", anchored, Variant.REFINED));
    assertEquals(List.of("Cell Device", "Cell Line"),
        labels("cell", List.of(weak, strong), Variant.REFINED));
    assertEquals(List.of("Cell", "Cell Device", "Cell Line"),
        labels("cell", List.of(exact, weak, alias("Cell Line", 1, 500)), Variant.REFINED));
  }

  @Test void administrativeLabelsRequireIntentAndPunctuationDoesNotCrowdOutSynonyms() {
    var cancer = List.of(alias("Cancer", 8, 12), alias("Cancer Service Type", 1, 1),
        alias("Has disease", 0, 1), live("Carcinoma"));
    assertEquals(List.of("Cancer", "Carcinoma", "Cancer Service Type", "Has disease"),
        labels("cancer", cancer, Variant.REFINED));
    var service = ConceptRanker.rank("service type", cancer, Variant.REFINED);
    assertTrue(service.stream().allMatch(s -> s.qualifier() == 0));
    var process = List.of(live("Biosynthetic Process"), live("Anabolism"), live("'biosynthetic process'"));
    assertEquals(process.stream().map(Group::label).toList(),
        labels("biosynthetic process", process, Variant.REFINED));
    assertEquals(List.of("Prefix Measurement", "Other"),
        labels("prefix", List.of(live("Prefix Measurement"), live("Other")), Variant.REFINED));
    assertEquals(List.of("Malignant", "Malignant cell", "Non-Malignant"),
        labels("malignant", List.of(live("Malignant"), live("Non-Malignant"), live("Malignant cell")),
            Variant.REFINED));
  }

  @Test void legacyVariantsRemainUnchangedAndTiesPreserveBaseline() {
    // Verify legacy QUALIFIERS still applies its original -5 suffix and +20 assay/panel rules
    var qPanel = ConceptRanker.rank("b cell", List.of(alias("B-cell panel", 10, 20)), Variant.QUALIFIERS).get(0);
    assertEquals(20, qPanel.qualifier());
    assertEquals(-3, qPanel.lexical());
    var sPanel = ConceptRanker.rank("b cell", List.of(alias("B-cell panel", 10, 20)), Variant.SUPPORT).get(0);
    assertEquals(-4, sPanel.support());
    assertEquals(20, ConceptRanker.rank("RNA-seq", List.of(live("RNA-seq assay")), Variant.QUALIFIERS).get(0).qualifier());

    // Ties preserve baseline order for REFINED and non-word queries leave order untouched
    var neutral = new ArrayList<Group>();
    for (int i = 0; i < 40; i++) neutral.add(live("type " + i + " cell"));
    Collections.shuffle(neutral, new Random(7));
    assertEquals(neutral, ConceptRanker.rank("cell", neutral, Variant.REFINED).stream().map(Score::group).toList());
    assertEquals(neutral, ConceptRanker.rank("++", neutral, Variant.REFINED).stream().map(Score::group).toList());
    assertThrows(IllegalArgumentException.class, () -> ConceptRanker.rank("   ", neutral, Variant.REFINED));
  }
}
