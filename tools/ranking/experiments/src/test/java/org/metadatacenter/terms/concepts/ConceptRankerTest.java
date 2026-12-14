package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.concepts.ConceptRanker.Group;
import org.metadatacenter.terms.concepts.ConceptRanker.Score;
import org.metadatacenter.terms.concepts.ConceptRanker.Variant;
import org.metadatacenter.terms.search.SearchResponse.ClassHit;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ConceptRankerTest {
  private static Group live(String name) { return new Group(name, false, false, true, 1, 1); }

  private static List<Group> order(String query, List<Group> groups, Variant variant) {
    return ConceptRanker.rank(query, groups, variant).stream().map(Score::group).toList();
  }

  @Test void preservesRetiredIdentifierAndLiveExactLabelBeforeAdjustments() {
    var id = new Group("Retired", true, true, false, 0, 1);
    var retired = new Group("Asthma", false, true, true, 40, 70);
    var exact = live("ASTHMA");
    var related = live("Allergic asthma");
    for (Variant v : Variant.values()) {
      assertEquals(List.of(id, exact, related, retired),
          order("asthma", List.of(retired, related, exact, id), v));
    }
  }

  @Test void qualifierPenaltyDependsOnIntent() {
    var input = List.of(live("Melanoma"), live("Melanoma Pathway"),
        live("NCI CTEP SDC Melanoma Sub-Category Terminology"), live("Malignant melanoma"));
    for (var v : List.of(Variant.QUALIFIERS, Variant.SUPPORT)) {
      assertEquals(List.of(input.get(0), input.get(3)), order("melanoma", input, v).subList(0, 2));
      var explicit = ConceptRanker.rank("melanoma pathway", List.of(
          live("A melanoma pathway in mice"), live("Melanoma Pathway")), v);
      assertEquals("Melanoma Pathway", explicit.get(0).group().label());
      assertEquals(0, explicit.get(1).qualifier());
      assertEquals(0, ConceptRanker.rank("cell", List.of(live("cellular pathway")), v).get(0).qualifier());
    }
  }

  @Test void guardedRequiresCorroboratedAliasAndOnlyCrossesAdjacentExtraCategories() {
    Group disease = new Group("Malignant melanoma", false, false, true, 2, 7);
    Group first = live("Melanoma"), pathway = live("Melanoma Pathway"), list = live("Melanoma terminology");
    assertEquals(List.of(first, disease, pathway, list),
        order("melanoma", List.of(first, pathway, list, disease), Variant.GUARDED));
    for (var pair : List.of(List.of(live("Metre"), live("pH Meter")),
        List.of(pathway, live("Malignant melanoma")),
        List.of(pathway, new Group("Ocular melanoma", false, false, false, 10, 20)),
        List.of(pathway, live("Unrelated"), disease))) {
      assertEquals(pair, order("melanoma", pair, Variant.GUARDED));
    }
    var meter = List.of(live("Meter"), live("Metre"), new Group("pH Meter", false, false, false, 3, 4));
    assertEquals(meter, order("meter", meter, Variant.GUARDED));
  }

  @Test void modifiersAndOwnerSupportAreAblatedAndBounded() {
    var g = new Group("B-cell panel", false, false, true, 100, 500);
    var lexical = ConceptRanker.rank("b cell", List.of(g), Variant.LEXICAL).get(0);
    var qualified = ConceptRanker.rank("b cell", List.of(g), Variant.QUALIFIERS).get(0);
    var supported = ConceptRanker.rank("b cell", List.of(g), Variant.SUPPORT).get(0);
    assertEquals(20, qualified.cost() - lexical.cost());
    assertEquals(-4, supported.cost() - qualified.cost());
    assertEquals(0, ConceptRanker.rank("β", List.of(live("β2 panel")), Variant.SUPPORT).get(0).qualifier());
    assertEquals(20, ConceptRanker.rank("β", List.of(live("β panel")), Variant.SUPPORT).get(0).qualifier());
  }

  private static ClassHit hit(String source, String iri, String label, boolean obsolete, boolean imported) {
    return new ClassHit("class", "bioportal", source, iri, "class", label, "termLabel",
        null, obsolete, null, false, 0, null, null, null).withImported(imported);
  }

  @Test void repeatedImportsHiddenLabelsAndObsoleteSynonymsDoNotInflateSupport() {
    String iri = "http://purl.obolibrary.org/obo/CL_0000001";
    var hits = List.of(hit("CL", iri, "Cell", false, false),
        hit("WRAPPER", iri, "CELL", false, true), hit("OLD", "old", "cell", true, false),
        hit("UNKNOWN", "unknown", "cell", false, false));
    var names = Map.of(
        SearchIndexStore.nameKey("CL", iri), List.of(new IndexedName("skos:hiddenLabel", null, "X")),
        SearchIndexStore.nameKey("OLD", "old"), List.of(new IndexedName("skos:altLabel", null, "X")));
    assertEquals(List.of(new Group("Cell", false, false, false, 1, 4)),
        ConceptReplay.groups("x", hits, Map.of(), names));
    assertTrue(ConceptReplay.groups("x", hits, Map.of(), Map.of(
        SearchIndexStore.nameKey("CL", iri), List.of(new IndexedName("skos:altLabel", null, "X"))))
        .get(0).exactAlias());
  }

  @Test void noGroupIsDroppedOrDuplicatedAndTiesKeepBaseline() {
    assertTrue(order("unseen", List.of(), Variant.SUPPORT).isEmpty());
    var groups = new ArrayList<Group>();
    for (int i = 0; i < 100; i++) groups.add(live("type " + i + " cell"));
    Collections.shuffle(groups, new Random(42));
    for (Variant v : Variant.values()) {
      assertEquals(groups, order("cell", groups, v));
      assertEquals(groups, order("++", groups, v));
    }
  }

  @Test void archivedLexicalControlRecoversBaselineAndRejectsAlteredRanks() {
    var task = new ConceptReplay.Task("id", "cell");
    var groups = List.of(live("Cell count"), live("Blood cell"), live("Cell"));
    var scores = ConceptRanker.rank(task.query(), groups, Variant.LEXICAL);
    var trace = new ConceptReplay.Trace("id", "cell", 3, 3, false, scores);
    assertNotEquals(groups, scores.stream().map(Score::group).toList());
    assertEquals(groups, ConceptReplay.recover(task, trace));
    assertThrows(IllegalArgumentException.class,
        () -> ConceptReplay.recover(new ConceptReplay.Task("id", "heart"), trace));
    var damaged = new ArrayList<>(scores);
    Collections.swap(damaged, 1, 2);
    assertThrows(IllegalArgumentException.class,
        () -> ConceptReplay.recover(task, new ConceptReplay.Trace("id", "cell", 3, 3, false, damaged)));
  }

  @Test void readsOnlyQueryAndCaseIdentityAndRejectsAmbiguousInput(@TempDir Path dir) throws Exception {
    Path corpus = dir.resolve("cases");
    String valid = "{\"id\":\"1\",\"query\":\"blood\",\"preferred\":[\"ignored\"]}";
    Files.writeString(corpus, valid);
    assertEquals(List.of(new ConceptReplay.Task("1", "blood")), ConceptReplay.tasks(corpus));
    for (String bad : List.of("", valid + "\n" + valid, valid + " {}", "{}",
        "{\"id\":\"1\",\"query\":\"q\",\"query\":\"r\"}")) {
      Files.writeString(corpus, bad);
      assertThrows(Exception.class, () -> ConceptReplay.tasks(corpus));
    }
  }
}
