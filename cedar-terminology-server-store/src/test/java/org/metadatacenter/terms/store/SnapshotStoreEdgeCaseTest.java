package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.paging.QueryLimits;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the boundary inputs of {@link SnapshotStore}: blank or absent queries and codes, property
 * ranks for served notations and definitions, ID-space resolution when the acronym matches nothing,
 * root pruning that would empty the tree, IRI-derived labels, search windows and query shapes that
 * carry no words, and the identifier helpers used by the offline label index.
 */
class SnapshotStoreEdgeCaseTest {

  private static SnapshotStore store() throws Exception {
    SnapshotStore s = SnapshotStore.openInMemory();
    s.initSchema();
    return s;
  }

  private static List<String> iris(List<SnapshotStore.Concept> concepts) {
    return concepts.stream().map(SnapshotStore.Concept::iri).toList();
  }

  @Test
  void blankNotationsAreNotCapturedAndBlankCodesMatchNothing() throws Exception {
    try (SnapshotStore s = store()) {
      s.addConcept("http://ex/parent", "Parent", true, null);
      s.addConcept("http://ex/child", "Child");
      s.addEdge("http://ex/child", "http://ex/parent", "rdfs:subClassOf");
      s.addNotations(List.of(
          new SnapshotStore.NotationRow("http://ex/parent", "skos:notation", "   "),
          new SnapshotStore.NotationRow("http://ex/parent", "skos:notation", " P-1 ")));
      s.materialize();

      assertEquals(List.of(new SnapshotStore.NotationEntry("skos:notation", "P-1")),
          s.notations("http://ex/parent"));
      assertFalse(s.matchesNotation("http://ex/parent", null));
      assertFalse(s.matchesNotation("http://ex/parent", "  "));
      assertTrue(s.matchesNotation("http://ex/parent", "p-1"));
      assertTrue(s.findByNotation(null).isEmpty());
      assertTrue(s.findByNotation(" ").isEmpty());
      // The concept found by its code reports that it is obsolete and has a child.
      assertEquals(List.of(new SnapshotStore.Concept("http://ex/parent", "Parent", true, true)),
          s.findByNotation("P-1"));
    }
  }

  @Test
  void servedNotationsAndDefinitionsFollowThePropertyRanks() {
    assertEquals("b", SnapshotStore.servedNotation(List.of(
        new SnapshotStore.NotationEntry("ex:code", "a"),
        new SnapshotStore.NotationEntry("oboInOwl:id", "b"))));
    assertEquals("a", SnapshotStore.servedNotation(List.of(
        new SnapshotStore.NotationEntry("ex:code", "b"),
        new SnapshotStore.NotationEntry("ex:other", "a"))));
    assertNull(SnapshotStore.servedNotation(List.of()));

    List<String> ranked = List.of("NCIT:DEFINITION", "dcterms:description", "dc:description", "rdfs:comment");
    for (int i = 0; i < ranked.size() - 1; i++) {
      String better = ranked.get(i);
      String worse = ranked.get(i + 1);
      assertEquals(better, SnapshotStore.servedDefinition(List.of(
          new SnapshotStore.DefinitionEntry(worse, "en", worse),
          new SnapshotStore.DefinitionEntry(better, "en", better))));
    }
    assertEquals("same rank, earlier text", SnapshotStore.servedDefinition(List.of(
        new SnapshotStore.DefinitionEntry("ex:note", "en", "same rank, later text"),
        new SnapshotStore.DefinitionEntry("rdfs:comment", "en", "same rank, earlier text"))));
  }

  /** A condition for each word of a pasted page would nest deeper than SQLite allows. */
  @Test
  void aQueryOfVeryManyWordsMatchesOnlyANameHoldingItAsTyped() throws Exception {
    String most = words(QueryLimits.MAX_MATCHED_WORDS);
    String more = words(QueryLimits.MAX_MATCHED_WORDS + 1);
    String longest = "a ".repeat(QueryLimits.MAX_QUERY_LENGTH / 2);
    try (SnapshotStore s = store()) {
      s.addConcept("http://ex/long", "Panel: " + more + ".");
      s.addConcept("http://ex/reordered", "end " + more.replaceFirst("w0 ", "") + " w0");
      s.addConcept("http://ex/root", "Root");
      s.addEdge("http://ex/long", "http://ex/root", "rdfs:subClassOf");
      s.addLabels(List.of(new SnapshotStore.LabelRow("http://ex/root", "synonym", "en", more)));
      s.materialize();

      assertEquals(List.of("http://ex/long", "http://ex/reordered", "http://ex/root"),
          iris(s.searchByLabel(most, false, 10)).stream().sorted().toList());
      assertEquals(List.of("http://ex/root", "http://ex/long"), iris(s.searchByLabel(more, false, 10)));
      assertEquals(List.of("http://ex/long"), iris(s.searchByLabelUnderRoot("http://ex/root", more, false, 10)));
      assertEquals(more, s.matchingLabels("http://ex/root", more).get(0).value());
      assertTrue(SnapshotStore.labelHolds("Panel: " + more, more));
      assertFalse(SnapshotStore.labelHolds("end " + more.replaceFirst("w0 ", "") + " w0", more));
      for (String query : List.of(longest, "%".repeat(QueryLimits.MAX_QUERY_LENGTH), "\u4e2d".repeat(QueryLimits.MAX_QUERY_LENGTH))) {
        assertTrue(s.searchByLabel(query, false, 10).isEmpty());
        assertTrue(s.searchByLabel(query, true, 10).isEmpty());
      }
    }
  }

  private static String words(int count) {
    return IntStream.range(0, count).mapToObj(i -> "w" + i).collect(Collectors.joining(" "));
  }

  @Test
  void aBlankLanguageOrQueryAsksForNoLabel() throws Exception {
    try (SnapshotStore s = store()) {
      s.addConcept("http://ex/heart", "Heart");
      s.addLabels(List.of(new SnapshotStore.LabelRow("http://ex/heart", "rdfs:label", "fr", "coeur")));
      assertEquals(Optional.empty(), s.labelInLang("http://ex/heart", " "));
      assertEquals(Optional.of("coeur"), s.labelInLang("http://ex/heart", "fr"));
      assertTrue(s.matchingLabels("http://ex/heart", "").isEmpty());
      assertEquals("coeur", s.matchingLabels("http://ex/heart", "oe").get(0).value());
    }
  }

  @Test
  void matchingLabelsHoldEveryWordOfTheQueryInOneNameShortestFirst() throws Exception {
    try (SnapshotStore s = store()) {
      s.addConcept("http://ex/idc", "IDC");
      s.addLabels(java.util.stream.Stream.of("Breast ductal carcinoma", "Carcinoma of breast", "Breast lump",
              "Carcinoma", "Breast, 50% dense", "Breast, 50 dense")
          .map(name -> new SnapshotStore.LabelRow("http://ex/idc", "skos:altLabel", "en", name)).toList());
      assertEquals(List.of("Carcinoma of breast", "Breast ductal carcinoma"), values(s, "breast carcinoma"));
      assertEquals(List.of("Breast, 50% dense"), values(s, "50% breast"), "% is matched literally in each word");
      assertTrue(values(s, "lump carcinoma").isEmpty(), "two names cannot supply one match");
    }
  }

  private static List<String> values(SnapshotStore store, String query) throws Exception {
    return store.matchingLabels("http://ex/idc", query).stream().map(SnapshotStore.LabelEntry::value).toList();
  }

  @Test
  void anUnmatchedAcronymFallsBackToTheLargestNamespaceThatIsNotAnImport() throws Exception {
    try (SnapshotStore s = store()) {
      for (int i = 0; i < 5; i++) {
        s.addConcept("http://www.w3.org/2004/02/skos/core#c" + i, "Skos " + i);
        s.addConcept("http://purl.obolibrary.org/obo/GO_000" + i, "Go " + i);
      }
      for (int i = 0; i < 3; i++) {
        s.addConcept("http://purl.obolibrary.org/obo/FOO_000" + i, "Foo " + i);
      }
      s.addConcept("http://example.org/vocab/term", "Term");
      s.addConcept("http://example.org/vocab/other", "Other");
      // Neither "ZQ" (too short to match a namespace) nor an empty leading token matches anything.
      assertEquals(Optional.of("http://purl.obolibrary.org/obo/FOO_"), s.dominantOwnIdspace("-ZQ"));
      assertEquals(Optional.of("http://purl.obolibrary.org/obo/GO_"), s.dominantOwnIdspace("GO"));
    }
  }

  @Test
  void equallyFrequentNamespacesResolveToTheSmallestWhateverTheOrderOfTheConcepts() throws Exception {
    List<String> fallback = List.of("http://example.org/b/1", "http://example.org/b/2",
        "http://example.org/a/1", "http://example.org/a/2");
    List<String> own = List.of("http://purl.obolibrary.org/obo/FOO_1", "http://purl.obolibrary.org/obo/FOO_2",
        "http://purl.obolibrary.org/obo/BAR_1", "http://purl.obolibrary.org/obo/BAR_2");
    for (List<String> order : List.of(fallback, reversed(fallback), own, reversed(own))) {
      try (SnapshotStore s = store()) {
        for (String iri : order) {
          s.addConcept(iri, iri);
        }
        String expected = order.get(0).contains("/obo/")
            ? "http://purl.obolibrary.org/obo/BAR_" : "http://example.org/a/";
        // "ZQ" matches no namespace, so the fallback decides; "FOO-BAR" owns both OBO spaces.
        assertEquals(Optional.of(expected), s.dominantOwnIdspace(order.get(0).contains("/obo/") ? "FOO-BAR" : "ZQ"));
      }
    }
  }

  private static List<String> reversed(List<String> list) {
    List<String> copy = new java.util.ArrayList<>(list);
    java.util.Collections.reverse(copy);
    return copy;
  }

  @Test
  void anOntologyOfOnlyImportsKeepsItsDominantNamespace() throws Exception {
    try (SnapshotStore s = store()) {
      for (int i = 0; i < 3; i++) {
        s.addConcept("http://www.w3.org/2002/07/owl#c" + i, "Owl " + i);
      }
      s.addConcept("http://purl.obolibrary.org/obo/BFO_0000001", "entity");
      assertEquals(Optional.of("http://www.w3.org/2002/07/owl#"), s.dominantOwnIdspace("NOPE"));
    }
    try (SnapshotStore empty = store()) {
      assertEquals(Optional.empty(), empty.dominantOwnIdspace("NOPE"));
    }
  }

  @Test
  void pruningNeverRemovesEveryRoot() throws Exception {
    try (SnapshotStore s = store()) {
      // A label-less ontology: its own term hangs from a foreign, unlabeled root.
      s.addConcept("http://foreign.org/f/1", null);
      s.addConcept("http://ex.org/OWN/1", null);
      s.addEdge("http://ex.org/OWN/1", "http://foreign.org/f/1", "rdfs:subClassOf");
      s.materialize();
      assertEquals(List.of("http://foreign.org/f/1"), s.roots());

      assertEquals(0, s.pruneDeadEndImportRoots("OWN"));
      assertEquals(List.of("http://foreign.org/f/1"), s.roots());
    }
  }

  @Test
  void anIriWithNoNonEmptyPartGivesNoLabel() throws Exception {
    assertNull(SnapshotStore.labelFromIri("/"));
    assertNull(SnapshotStore.labelFromIri(""));
    assertNull(SnapshotStore.labelFromIri("###"));
    assertEquals("Term", SnapshotStore.labelFromIri("http://ex/Term/"));

    try (SnapshotStore s = store()) {
      s.addConcept("/", null);
      s.addConcept("http://ex/Named_Thing", "");
      assertEquals(1, s.fillMissingLabelsFromIri());
      assertEquals(Optional.of("Named_Thing"), s.prefLabel("http://ex/Named_Thing"));
      assertEquals(Optional.empty(), s.get("/").map(SnapshotStore.Concept::prefLabel));
    }
  }

  @Test
  void zeroLimitsMeanUncappedAndCombinedWindowsMustBePositive() throws Exception {
    try (SnapshotStore s = store()) {
      s.addConcept("http://ex/root", "Organ");
      s.addConcept("http://ex/heart", "Organ heart");
      s.addConcept("http://ex/lung", "Organ lung", true, null);
      s.addEdge("http://ex/heart", "http://ex/root", "rdfs:subClassOf");
      s.addEdge("http://ex/lung", "http://ex/root", "rdfs:subClassOf");
      s.materialize();

      assertEquals(List.of("http://ex/root", "http://ex/heart"), iris(s.searchByLabel("organ", false, 0, false)));
      assertEquals(3, s.searchByLabel("organ", false, 0, true).size());
      assertEquals(List.of("http://ex/root"), iris(s.searchByLabel("organ", false, 1, true)));
      assertEquals(List.of("http://ex/heart"), iris(s.searchBranchByLabel("http://ex/root", "organ", false, 0, 0,
          BranchOperator.DESCENDANT_OF, false)));
      assertEquals(List.of("http://ex/heart"), iris(s.searchBranchByLabel("http://ex/root", "organ", false, 1, 0,
          BranchOperator.DESCENDANT_OF, true)));
      assertEquals(List.of("http://ex/heart", "http://ex/lung"),
          iris(s.branchMembers("http://ex/root", 0, BranchOperator.DESCENDANT_OF, true)));

      IllegalArgumentException noClasses = assertThrows(IllegalArgumentException.class,
          () -> s.searchClassAndBranchLabels("organ", 0, 1));
      assertEquals("Both limits must be positive", noClasses.getMessage());
      assertThrows(IllegalArgumentException.class, () -> s.searchClassAndBranchLabels("organ", 1, 0));
    }
  }

  @Test
  void queriesWithoutWordsStillMatchLiterally() throws Exception {
    try (SnapshotStore s = store()) {
      s.addConcept("http://ex/dash", "x----y");
      s.addConcept("http://ex/plain", "plain");
      s.addConcept("http://ex/space", "a  b");
      assertEquals(List.of("http://ex/dash"), iris(s.searchByLabel("----", false, 0)));
      // A blank query is not an identifier; it matches labels that contain it.
      assertEquals(List.of("http://ex/space"), iris(s.searchByLabel("  ", false, 0)));
    }
  }

  @Test
  void aShortQueryRanksAnUnlabelledIdentifierMatch() throws Exception {
    try (SnapshotStore s = store()) {
      s.addConcept("http://ex/ab", null);
      s.addConcept("http://ex/cab", "cab");
      s.addConcept("http://ex/abc", "ab c");
      assertEquals(List.of("http://ex/ab", "http://ex/abc", "http://ex/cab"), iris(s.searchByLabel("ab", false, 0)));
    }
  }

  @Test
  void aFileDocumentBaseIsReturnedOnlyWhenUnique() throws Exception {
    try (SnapshotStore s = store()) {
      assertEquals(Optional.empty(), s.uniqueFileDocumentIri());
      s.addConcept("file:/tmp/onto.owl#A", "A");
      s.addConcept("file:/tmp/onto.owl#B", "B");
      assertEquals(Optional.of("file:/tmp/onto.owl"), s.uniqueFileDocumentIri());
      s.addConcept("file:/tmp/other.owl#C", "C");
      assertEquals(Optional.empty(), s.uniqueFileDocumentIri());
    }
  }

  @Test
  void conceptPagesAreBounded() throws Exception {
    try (SnapshotStore s = store()) {
      s.addConcept("http://ex/a", "A");
      s.addConcept("http://ex/b", "B");
      for (int size : new int[] {0, 1001}) {
        assertEquals("Invalid page size",
            assertThrows(IllegalArgumentException.class, () -> s.conceptStatesAfter(null, size)).getMessage());
      }
      assertEquals(List.of("http://ex/a", "http://ex/b"),
          s.conceptStatesAfter(null, 1000).stream().map(SnapshotStore.ConceptState::iri).toList());
      assertEquals(List.of("http://ex/b"),
          s.conceptStatesAfter("http://ex/a", 1).stream().map(SnapshotStore.ConceptState::iri).toList());
    }
  }

  @Test
  void theCommonIriPrefixBoundsEveryIdentifier() throws Exception {
    try (SnapshotStore s = store()) {
      assertEquals("", s.commonIriPrefixForIndex());
      s.addConcept("http://EX/a", "A");
      assertEquals("http://ex/a", s.commonIriPrefixForIndex());
      s.addConcept("http://EX/ab", "AB");
      assertEquals("http://ex/a", s.commonIriPrefixForIndex());
      s.addConcept("http://EX/b", "B");
      assertEquals("http://ex/", s.commonIriPrefixForIndex());
    }
  }

  @Test
  void candidateTrigramsAreBoundedAndSkipThePrefixAndNul() {
    assertEquals("", SnapshotStore.candidateTrigrams("heart\0valve", ""));
    assertEquals("\"hea\" AND \"art\"", SnapshotStore.candidateTrigrams("heart", ""));
    // Trigrams inside the shared prefix admit every concept and are left out.
    assertEquals("\"art\"", SnapshotStore.candidateTrigrams("heart", "http://ex/hea"));

    String grams = SnapshotStore.candidateTrigrams("alpha bravo charlie delta echo foxtrot", "");
    assertEquals(List.of("\"alp\"", "\"pha\"", "\"bra\"", "\"avo\"", "\"cha\"", "\"lie\"", "\"del\"", "\"lta\""),
        List.of(grams.split(" AND ")));
    // The eighth term can be the first trigram of a run, so its last trigram is never added.
    String odd = SnapshotStore.candidateTrigrams("abcd efgh ijkl mno pqrs", "");
    assertEquals(8, odd.split(" AND ").length);
    assertTrue(odd.endsWith("\"mno\" AND \"pqr\""));
  }
}
