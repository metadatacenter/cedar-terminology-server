package org.metadatacenter.terms.search;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SearchRequest.SourceSelector;
import org.metadatacenter.terms.search.SearchRequest.VersionSelector;
import org.metadatacenter.terms.search.SearchResponse.BranchHit;
import org.metadatacenter.terms.search.SearchResponse.ClassHit;
import org.metadatacenter.terms.search.SearchResponse.Hit;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The order of label, synonym, whole-word and prefix matches, over the same terms read through the
 * cross-snapshot index, one pinned release and several releases together.
 */
class MatchOrderTest {
  private static final String EXACT_SYNONYM = "oboInOwl:hasExactSynonym";
  private static final String BIOPORTAL = SearchRequest.BIOPORTAL;

  private record Name(String property, @Nullable String lang, String value) {}

  /** A term that is a branch, through a child whose label no query here matches. */
  private record Term(String iri, String label, boolean obsolete, List<Name> names) {
    Term(String iri, String label, Name... names) {
      this(iri, label, false, List.of(names));
    }
  }

  @TempDir Path dir;
  private CatalogStore catalog;
  private SearchIndexStore index;
  private @Nullable CatalogSnapshotProvider provider;
  private final Set<String> served = new HashSet<>();

  @BeforeEach
  void open() throws Exception {
    catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
    catalog.initSchema();
    index = SearchIndexStore.openInMemory();
    index.initSchema();
  }

  @AfterEach
  void close() throws Exception {
    index.close();
    if (provider != null) provider.close();
    else catalog.close();
  }

  /** Holds the terms as the source's current release, in a snapshot and in the index. */
  private void publish(String system, String acronym, List<Term> terms) throws Exception {
    String version = version(system, acronym);
    Path file = dir.resolve(version + ".sqlite");
    List<SearchIndexStore.IndexedTerm> indexed = new ArrayList<>();
    Map<String, List<SearchIndexStore.IndexedName>> names = new LinkedHashMap<>();
    try (var store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      List<SnapshotStore.LabelRow> rows = new ArrayList<>();
      for (Term term : terms) {
        String child = term.iri() + "/child";
        store.addConcept(term.iri(), term.label(), term.obsolete(), null);
        store.addConcept(child, "Leaf");
        store.addEdge(child, term.iri(), "rdfs:subClassOf");
        indexed.add(new SearchIndexStore.IndexedTerm(acronym, term.iri(), term.label(), term.obsolete(), null, true, 1));
        indexed.add(new SearchIndexStore.IndexedTerm(acronym, child, "Leaf", false, null, false, 0));
        for (Name name : term.names()) {
          rows.add(new SnapshotStore.LabelRow(term.iri(), name.property(), name.lang(), name.value()));
          names.computeIfAbsent(term.iri(), k -> new ArrayList<>())
              .add(new SearchIndexStore.IndexedName(name.property(), name.lang(), name.value()));
        }
      }
      store.addLabels(rows);
      store.materialize();
    }
    catalog.upsertOntology(new CatalogStore.OntologyInfo(system, acronym, acronym + " source", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(version, acronym, "1.0", "2026-01-01", "2026-01-02T00:00:00Z",
        "OWL", "subsumption", terms.size() * 2, terms.size(), file.toString(), "bytes-" + version, "open", system));
    catalog.setTag(system, acronym, CatalogStore.TAG_LATEST, version);
    index.replaceOntology(SourceKey.of(system, acronym), version, "now", indexed, names);
    served.add(BIOPORTAL.equals(system) ? acronym : system + ":" + acronym);
  }

  private static String version(String system, String acronym) {
    return "hash-" + system + "-" + acronym;
  }

  private static SourceSelector pinned(String system, String acronym) {
    return new SourceSelector(system, acronym, new VersionSelector(version(system, acronym)));
  }

  private static SourceSelector current(String system, String acronym) {
    return new SourceSelector(system, acronym, null);
  }

  private VersionAwareSearchService service(boolean ranking) {
    CatalogSnapshotProvider open = provider;
    if (open == null) {
      open = new CatalogSnapshotProvider(catalog, served);
      provider = open;
    }
    return new VersionAwareSearchService(open, index, ranking, false);
  }

  private static List<? extends Hit> page(VersionAwareSearchService service, String query, List<String> types, String type,
                                          List<SourceSelector> sources, @Nullable String lang, int limit, int offset)
      throws Exception {
    return requireNonNull(service.search(SearchRequest.paged(query, types, sources, lang, limit, offset))
        .results().get(type)).collection();
  }

  private static String label(Hit hit) {
    return hit instanceof BranchHit branch ? branch.termBaseLabel() : ((ClassHit) hit).termLabel();
  }

  /** The labels in order, read whole and then one row at a time, alone and beside the other type. */
  private static List<String> snapshotOrder(VersionAwareSearchService service, String query, String type,
                                            List<SourceSelector> sources) throws Exception {
    List<String> whole = page(service, query, List.of(type), type, sources, null, 100, 0).stream()
        .map(MatchOrderTest::label).toList();
    for (List<String> types : List.of(List.of(type), List.of(SearchRequest.TYPE_CLASS, SearchRequest.TYPE_BRANCH))) {
      List<String> paged = new ArrayList<>();
      for (int offset = 0; offset < whole.size(); offset++) {
        page(service, query, types, type, sources, null, 1, offset).forEach(hit -> paged.add(label(hit)));
      }
      assertEquals(whole, paged, type + " pages of " + types);
    }
    return whole;
  }

  private static final List<Term> CELL_TERMS = List.of(
      new Term("urn:t:retired", "Retired corpuscle", true, List.of(new Name(EXACT_SYNONYM, "en", "cell"))),
      new Term("urn:t:zygote", "Zygote", new Name(EXACT_SYNONYM, "en", "cell precursor")),
      new Term("urn:t:unicellular", "Unicellular"),
      new Term("urn:t:cellularity", "Blood cellularity"),
      new Term("urn:t:cellular", "Cellular"),
      new Term("urn:t:stem", "Human stem cell"),
      new Term("urn:t:cytomere", "Living corpuscle", new Name(EXACT_SYNONYM, "en", "cell")),
      new Term("urn:t:cell", "Cell"));

  @Test
  void aPinnedSearchOrdersEveryKindOfMatchAcrossPagesAndTypes() throws Exception {
    publish(BIOPORTAL, "ONE", CELL_TERMS);
    // An exact label, an exact synonym, a whole word, a prefix, the start of a later word, the inside
    // of a word, a synonym that only holds the word, and the retired exact synonym after them all.
    List<String> expected = List.of("Cell", "Living corpuscle", "Human stem cell", "Cellular", "Blood cellularity",
        "Unicellular", "Zygote", "Retired corpuscle");
    for (boolean ranking : List.of(true, false)) {
      for (String type : List.of(SearchRequest.TYPE_CLASS, SearchRequest.TYPE_BRANCH)) {
        assertEquals(expected, snapshotOrder(service(ranking), "cell", type, List.of(pinned(BIOPORTAL, "ONE"))),
            type + " ranking=" + ranking);
      }
    }
  }

  @Test
  void theIndexAndAPinAgreeWhereBothMatchThePreferredLabelOrAnExactSynonym() throws Exception {
    publish(BIOPORTAL, "ONE", CELL_TERMS);
    var service = service(true);
    List<String> indexed = page(service, "cell", List.of("class"), "class", List.of(current(BIOPORTAL, "ONE")), null, 100, 0)
        .stream().map(MatchOrderTest::label).toList();
    // The index reads word prefixes, so the inside of a word is no match, and it places a whole word
    // of a synonym ahead of a preferred label that only starts with the query.
    assertEquals(List.of("Cell", "Living corpuscle", "Human stem cell", "Zygote", "Cellular", "Blood cellularity",
        "Retired corpuscle"), indexed);
    List<String> pinned = new ArrayList<>(snapshotOrder(service, "cell", "class", List.of(pinned(BIOPORTAL, "ONE"))));
    pinned.removeAll(List.of("Unicellular", "Zygote"));
    assertEquals(indexed.stream().filter(label -> !label.equals("Zygote")).toList(), pinned);
  }

  @Test
  void severalSourcesInterleaveByMatchBeforeLabelLength() throws Exception {
    publish(BIOPORTAL, "ONE", List.of(new Term("urn:a:1", "Breast carcinomatosis"),
        new Term("urn:a:2", "Invasive carcinoma of the left breast")));
    publish(BIOPORTAL, "TWO", List.of(new Term("urn:b:1", "Mammary cancer", new Name(EXACT_SYNONYM, "en", "breast carcinoma")),
        new Term("urn:b:2", "Breast carcinoma"), new Term("urn:b:3", "Breasts, carcinomas")));
    var sources = List.of(pinned(BIOPORTAL, "ONE"), current(BIOPORTAL, "TWO"));
    assertEquals(List.of("Breast carcinoma", "Mammary cancer", "Invasive carcinoma of the left breast",
            "Breast carcinomatosis", "Breasts, carcinomas"),
        snapshotOrder(service(true), "breast carcinoma", "class", sources));
  }

  @Test
  void aShortQueryLeadsWithTheWholeWord() throws Exception {
    publish(BIOPORTAL, "ONE", List.of(new Term("urn:s:1", "Tau"), new Term("urn:s:2", "Regulatory T-cell"),
        new Term("urn:s:3", "Cat"), new Term("urn:s:4", "Lymphocyte", new Name(EXACT_SYNONYM, "en", "T"))));
    assertEquals(List.of("Lymphocyte", "Regulatory T-cell", "Tau", "Cat"),
        snapshotOrder(service(true), "T", "class", List.of(pinned(BIOPORTAL, "ONE"))));
  }

  @Test
  void anExactSynonymKeepsTheRowsOfOneLabelTogether() throws Exception {
    publish(BIOPORTAL, "ONE", List.of(new Term("urn:a:n", "Malignant neoplasm", new Name(EXACT_SYNONYM, "en", "cancer"))));
    publish(BIOPORTAL, "TWO", List.of(new Term("urn:b:n", "MALIGNANT NEOPLASM", new Name(EXACT_SYNONYM, "en", "cancers")),
        new Term("urn:b:l", "Lung cancer")));
    assertEquals(List.of("Malignant neoplasm", "MALIGNANT NEOPLASM", "Lung cancer"),
        snapshotOrder(service(true), "cancer", "class", List.of(pinned(BIOPORTAL, "ONE"), pinned(BIOPORTAL, "TWO"))));
  }

  @Test
  void aRequestedLanguageIsOrderedByTheLabelItShows() throws Exception {
    publish(BIOPORTAL, "ONE", List.of(
        new Term("urn:f:1", "Aortic valve", new Name("rdfs:label", "fr", "Coeurs")),
        new Term("urn:f:2", "Heart", new Name("rdfs:label", "fr", "Coeur")),
        new Term("urn:f:3", "Coeur", new Name("rdfs:label", "fr", "Organe")),
        new Term("urn:f:4", "Right heart", new Name("rdfs:label", "fr", "Partie droite du coeur"))));
    List<String> shown = page(service(true), "coeur", List.of("class"), "class", List.of(pinned(BIOPORTAL, "ONE")), "fr", 100, 0)
        .stream().map(MatchOrderTest::label).toList();
    assertEquals(List.of("Coeur", "Organe", "Partie droite du coeur", "Coeurs"), shown);
  }

  @Test
  void sourcesSharingAnAcronymAndATermHaveOneOrder() throws Exception {
    var shared = List.of(new Term("urn:shared", "Cell"));
    publish(BIOPORTAL, "ONE", shared);
    publish("agroportal", "ONE", shared);
    for (boolean ranking : List.of(true, false)) {
      for (String type : List.of("class", "branch")) {
        for (var sources : List.of(List.of(pinned(BIOPORTAL, "ONE"), pinned("agroportal", "ONE")),
            List.of(pinned("agroportal", "ONE"), pinned(BIOPORTAL, "ONE")),
            List.of(current(BIOPORTAL, "ONE"), current("agroportal", "ONE")), List.<SourceSelector>of())) {
          assertEquals(List.of("agroportal", BIOPORTAL),
              page(service(ranking), "cell", List.of(type), type, sources, null, 100, 0).stream()
                  .map(Hit::sourceSystem).toList(), type + " ranking=" + ranking + " " + sources);
        }
      }
    }
  }
}
