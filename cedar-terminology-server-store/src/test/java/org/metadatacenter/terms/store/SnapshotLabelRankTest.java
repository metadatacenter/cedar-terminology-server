package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The rank a label is given in Java and the rank the snapshot query orders by are one rule. */
class SnapshotLabelRankTest {
  private static final List<String> LABELS = List.of("Cell", "CELLS", "Stem cell", "Stem-cell line", "Cell (biology)",
      "Blood cellularity", "Unicellular", "T-cell", "Tau", "Cat", "T", "Regulatory T cell", "Breast carcinoma",
      "Carcinoma of the breast", "Breast carcinomatosis", "Breasts, carcinomas", "Abreast precarcinoma",
      "HIV_1 cell", "100% cell", "a/b", "b a", "Cell\tline", "it's", "[cell]");

  @Test
  void aLabelRanksAsTheQueryOrdersIt() throws Exception {
    try (var store = SnapshotStore.openInMemory()) {
      store.initSchema();
      for (int i = 0; i < LABELS.size(); i++) store.addConcept("urn:label:" + i, LABELS.get(i));
      store.materialize();
      for (String query : List.of("cell", "CELL", "t", "T", "ce", "stem cell", "cell stem", "breast carcinoma",
          "hiv_1", "100%", "a/b", "it's", "[cell]", "-", "cell line", "t cell")) {
        var found = store.searchByLabel(query, false, 0);
        assertFalse(found.isEmpty(), query);
        // SQL breaks a tied rank by length, label and IRI, so any other rank would move a row.
        var ranked = found.stream().sorted(Comparator
            .comparingInt((SnapshotStore.Concept c) -> SnapshotStore.labelRank(c.prefLabel(), query))
            .thenComparingInt(c -> c.prefLabel().length())
            .thenComparing(SnapshotStore.Concept::prefLabel)
            .thenComparing(SnapshotStore.Concept::iri)).toList();
        assertEquals(found, ranked, query);
      }
    }
  }

  @Test
  void aNameIsReportedAsMatchingExactlyWhenTheSearchFindsTheConceptByIt() throws Exception {
    try (var store = SnapshotStore.openInMemory()) {
      store.initSchema();
      // Each name labels one concept and is another name of a second.
      for (int i = 0; i < LABELS.size(); i++) {
        store.addConcept("urn:label:" + i, LABELS.get(i));
        store.addConcept("urn:named:" + i, "Zz");
        store.addLabels(List.of(
            new SnapshotStore.LabelRow("urn:named:" + i, "oboInOwl:hasExactSynonym", "en", LABELS.get(i))));
      }
      store.materialize();
      for (String query : List.of("cell", "T", "stem cell", "cell stem", "breast carcinoma", "Carcinoma, Breast",
          "hiv_1 cell", "100% cell", "100%", "a/b", "it's", "[cell]", "-", "cell line", "t cell", "breast cell")) {
        Set<String> found = store.searchByLabel(query, false, 0).stream().map(SnapshotStore.Concept::iri)
            .collect(java.util.stream.Collectors.toSet());
        for (int i = 0; i < LABELS.size(); i++) {
          String context = query + " / " + LABELS.get(i);
          assertEquals(found.contains("urn:label:" + i), SnapshotStore.labelHolds(LABELS.get(i), query), context);
          assertEquals(found.contains("urn:named:" + i) ? List.of(LABELS.get(i)) : List.of(),
              store.matchingLabels("urn:named:" + i, query).stream().map(SnapshotStore.LabelEntry::value).toList(),
              context);
        }
      }
      assertFalse(SnapshotStore.labelHolds(null, "cell"));
    }
  }

  @Test
  void eachWindowReportsTheNamesEqualToTheQuery() throws Exception {
    try (var store = SnapshotStore.openInMemory()) {
      store.initSchema();
      store.addConcept("urn:exact", "Cell");
      store.addConcept("urn:synonym", "Cytomere");
      store.addConcept("urn:partial", "Zygote");
      store.addConcept("urn:leaf", "Leaf");
      for (String parent : List.of("urn:exact", "urn:synonym", "urn:partial")) {
        store.addEdge("urn:leaf", parent, "rdfs:subClassOf");
      }
      store.addLabels(List.of(new SnapshotStore.LabelRow("urn:synonym", "oboInOwl:hasExactSynonym", "en", "CELL"),
          new SnapshotStore.LabelRow("urn:partial", "oboInOwl:hasExactSynonym", "en", "cell precursor")));
      store.materialize();

      var both = store.searchClassAndBranchLabels("cell", 10, 10);
      assertEquals(List.of("urn:exact", "urn:synonym", "urn:partial"),
          both.classes().stream().map(SnapshotStore.Concept::iri).toList());
      assertEquals(Set.of("urn:exact", "urn:synonym"), both.exactNames());
      var classes = store.searchLabels("cell", false, 10);
      assertEquals(new SnapshotStore.LabelMatches(both.classes(), List.of(), both.exactNames()), classes);
      var branches = store.searchLabels("cell", true, 10);
      assertEquals(new SnapshotStore.LabelMatches(List.of(), both.branches(), both.exactNames()), branches);
      assertEquals(Set.of("urn:exact"), store.searchLabels("cell", false, 1).exactNames());
      assertEquals(Set.of(), store.searchLabels("", false, 10).exactNames());
      assertThrows(IllegalArgumentException.class, () -> store.searchLabels("cell", false, 0));
    }
  }
}
