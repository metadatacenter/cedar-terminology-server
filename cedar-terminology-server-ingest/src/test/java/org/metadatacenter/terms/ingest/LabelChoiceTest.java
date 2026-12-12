package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotProperties;
import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.OWLOntology;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A concept and a property are served under a label chosen by one rule.
 *
 * The property extractor preferred {@code skos:prefLabel} to {@code rdfs:label} within a language,
 * and let language decide before the property, while a concept takes {@code rdfs:label} over
 * {@code skos:prefLabel} whatever their languages. The same two labels then named a concept one way
 * and a property the other.
 */
class LabelChoiceTest {

  private static final String RDFS = LabelChoice.RDFS_LABEL;
  private static final String SKOS = LabelChoice.SKOS_PREF_LABEL;

  @TempDir Path dir;

  @Test
  void rdfsLabelWinsOverSkosPrefLabelWhateverTheirLanguages() {
    assertTrue(LabelChoice.rank(RDFS, "fr", "Libellé") > LabelChoice.rank(SKOS, "en", "Preferred"));
    assertTrue(LabelChoice.rank(RDFS, "de", "Kinds\nof thing") > LabelChoice.rank(SKOS, "en", "Thing"));
  }

  @Test
  void englishThenUntaggedThenAnyOtherLanguage() {
    assertTrue(LabelChoice.rank(RDFS, "en", "a") > LabelChoice.rank(RDFS, "", "a"));
    assertTrue(LabelChoice.rank(RDFS, null, "a") > LabelChoice.rank(RDFS, "fr", "a"));
    assertEquals(LabelChoice.rank(RDFS, "en", "a"), LabelChoice.rank(RDFS, "en-GB", "a"),
        "a regional English is English");
    assertEquals(LabelChoice.rank(RDFS, "en", "a"), LabelChoice.rank(RDFS, "EN", "a"));
    assertEquals(LabelChoice.rank(RDFS, "fr", "a"), LabelChoice.rank(RDFS, "eng", "a"),
        "a tag that only begins with en is another language");
  }

  @Test
  void aNameIsPreferredToAListAmongEquallyGoodLanguages() {
    assertTrue(LabelChoice.rank(RDFS, "en", "Meningitis") > LabelChoice.rank(RDFS, "en", "Kinds\nof meningitis"));
    assertTrue(LabelChoice.rank(RDFS, "en", "Kinds\nof meningitis") > LabelChoice.rank(RDFS, "", "Meningitis"),
        "language decides before the line break");
  }

  @Test
  void aLiteralOfferingNoNameOrAssertedByAnotherPropertyIsNoLabel() {
    assertEquals(-1, LabelChoice.rank(RDFS, "en", "  "));
    assertEquals(-1, LabelChoice.rank(RDFS, "en", "\n \n"));
    assertEquals(-1, LabelChoice.rank(RDFS, "en", null));
    assertEquals(-1, LabelChoice.rank("http://www.w3.org/2000/01/rdf-schema#comment", "en", "A comment"));
    assertEquals(-1, LabelChoice.rank("http://www.w3.org/2004/02/skos/core#altLabel", "en", "Other"));
  }

  @Test
  void aConceptAndAPropertyWithTheSameLabelsAreServedUnderTheSameOne() throws Exception {
    // Each pair names a concept and a property with the same two labels. Under the old property
    // rule the first four chose the other label for the property.
    Map<String, String> pairs = Map.of(
        "crossLanguage", "rdfs:label \"Libellé\"@fr; skos:prefLabel \"Preferred\"@en",
        "sameLanguage", "rdfs:label \"Label\"@en; skos:prefLabel \"Preferred\"@en",
        "regionalEnglish", "rdfs:label \"Rot\"@de, \"Scarlet\"@en-GB",
        "listAndName", "rdfs:label \"Kinds\\nof meningitis\"@en, \"Meningitis\"@en",
        "padded", "rdfs:label \"  Padded  \"@en",
        "skosOnly", "skos:prefLabel \"Preferred\"@fr, \"Preferred plain\"");
    StringBuilder turtle = new StringBuilder("""
        @prefix : <urn:test:> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
        """);
    for (Map.Entry<String, String> pair : pairs.entrySet()) {
      turtle.append(":").append(pair.getKey()).append("Class a owl:Class; ").append(pair.getValue()).append(" .\n");
      turtle.append(":").append(pair.getKey()).append("Property a owl:ObjectProperty; ")
          .append(pair.getValue()).append(" .\n");
    }
    Path file = dir.resolve("labels.ttl");
    Files.writeString(file, turtle);

    OWLOntology ontology = OWLManager.createOWLOntologyManager().loadOntologyFromOntologyDocument(file.toFile());
    Map<String, String> propertyLabels = new PropertyExtractor().extract(file).stream()
        .collect(Collectors.toMap(SnapshotProperties.Property::iri, SnapshotProperties.Property::label));
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      new OwlHierarchyExtractor().extract(ontology, store);
      for (String name : pairs.keySet()) {
        assertEquals(store.prefLabel("urn:test:" + name + "Class").orElseThrow(),
            propertyLabels.get("urn:test:" + name + "Property"), name);
      }
    }
    Map<String, String> expected = Map.of(
        "crossLanguage", "Libellé",
        "sameLanguage", "Label",
        "regionalEnglish", "Scarlet",
        "listAndName", "Meningitis",
        "padded", "Padded",
        "skosOnly", "Preferred plain");
    expected.forEach((name, label) ->
        assertEquals(label, propertyLabels.get("urn:test:" + name + "Property"), name));
  }

  @Test
  void ofEquallyRankedLabelsAPropertyTakesTheFirstInTheSource() throws Exception {
    Path file = dir.resolve("ties.ttl");
    Files.writeString(file, """
        @prefix : <urn:test:> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :p a owl:ObjectProperty; rdfs:label "Zeta"@en, "Alpha"@en, "Mu"@en .
        """);
    Map<String, SnapshotProperties.Property> properties = new PropertyExtractor().extract(file).stream()
        .collect(Collectors.toMap(SnapshotProperties.Property::iri, Function.identity()));
    assertEquals("Zeta", requireNonNull(properties.get("urn:test:p")).label());
    assertEquals(List.of("Alpha", "Mu", "Zeta"),
        properties.get("urn:test:p").literals().stream().map(SnapshotProperties.Literal::value).sorted().toList(),
        "every literal is kept beside the label chosen");
  }

  @Test
  void equallyRankedNamesAreOrderedByUnicodeCodePoint() {
    assertTrue(LabelChoice.NAME_ORDER.compare("Beta", "alpha") < 0, "upper case before lower case");
    assertTrue(LabelChoice.NAME_ORDER.compare("Alpha", "Alphabet") < 0, "a prefix before what extends it");
    assertEquals(0, LabelChoice.NAME_ORDER.compare("Alpha", "Alpha"));
    // U+FF21 against U+1D400: code-point order puts the first first, where UTF-16 code-unit order,
    // String.compareTo, puts the surrogate pair first.
    String fullwidthA = "\uFF21";
    String mathematicalA = "\uD835\uDC00";
    assertTrue(fullwidthA.compareTo(mathematicalA) > 0);
    assertTrue(LabelChoice.NAME_ORDER.compare(fullwidthA, mathematicalA) < 0);
  }

  @Test
  void ofEquallyRankedLabelsTheFirstInTheSourceIsChosenInEitherOrder() {
    // Positions 3, 1 and 2: "Mu" comes first in the source although "Alpha" is the smaller name.
    // The list ranks below the names, so its earlier position does not compete.
    List<Object[]> ties = List.of(
        new Object[]{RDFS, "en", " Zeta", 3L}, new Object[]{RDFS, "en-GB", "Alpha", 2L},
        new Object[]{RDFS, "en", "\nAardvark\nZebra", 0L}, new Object[]{RDFS, "en", "Mu", 1L});
    for (boolean reversed : List.of(false, true)) {
      LabelChoice.Best best = new LabelChoice.Best();
      for (int i = 0; i < ties.size(); i++) {
        Object[] l = ties.get(reversed ? ties.size() - 1 - i : i);
        best.offer((String) l[0], (String) l[1], (String) l[2], (Long) l[3]);
      }
      assertEquals("Mu", best.name(), reversed ? "reversed" : "as listed");
    }
    LabelChoice.Best none = new LabelChoice.Best();
    none.offer(RDFS, "en", " ", 0L);
    assertNull(none.name());
  }

  @Test
  void withoutAPositionEquallyRankedLabelsFallBackToCodePointOrder() {
    for (boolean reversed : List.of(false, true)) {
      LabelChoice.Best best = new LabelChoice.Best();
      List<String> names = reversed ? List.of("Zeta", "Alpha") : List.of("Alpha", "Zeta");
      for (String name : names) {
        best.offer(RDFS, "en", name, SourceOrder.UNKNOWN);
      }
      assertEquals("Alpha", best.name(), reversed ? "reversed" : "as listed");
    }
    // A known position comes before an unknown one.
    LabelChoice.Best best = new LabelChoice.Best();
    best.offer(RDFS, "en", "Alpha", SourceOrder.UNKNOWN);
    best.offer(RDFS, "en", "Zeta", 7L);
    assertEquals("Zeta", best.name());
  }
}
