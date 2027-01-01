package org.metadatacenter.terms.search;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SearchRequest.SourceSelector;
import org.metadatacenter.terms.search.SearchRequest.VersionSelector;
import org.metadatacenter.terms.search.SearchResponse.BranchHit;
import org.metadatacenter.terms.search.SearchResponse.ClassHit;
import org.metadatacenter.terms.search.SearchResponse.MatchedLabel;
import org.metadatacenter.terms.search.SearchResponse.OntologyHit;
import org.metadatacenter.terms.search.SearchResponse.SourceBlock;
import org.metadatacenter.terms.search.SearchResponse.TermRef;
import org.metadatacenter.terms.search.SearchResponse.TypeResults;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rules a search answer is held to that no fixture of one small ontology can show: the order of
 * hits drawn from several sources, the count cap, a pinned release that a later extraction has
 * superseded, the version history, the ranking of the ontology results, the bound on a path, and the
 * names a hit lists.
 */
public class VersionAwareSearchRulesTest {

  /** Builds the contents of one snapshot. */
  @FunctionalInterface
  private interface Content {
    void into(SnapshotStore store) throws Exception;
  }

  private Path tempDir;
  private CatalogStore catalog;
  private final Set<String> served = new HashSet<>();
  private @Nullable CatalogSnapshotProvider provider;

  @BeforeEach
  public void setUp() throws Exception {
    tempDir = Files.createTempDirectory("version-aware-search-rules");
    catalog = CatalogStore.openFile(tempDir.resolve("catalog.sqlite").toString());
    catalog.initSchema();
  }

  @AfterEach
  public void tearDown() throws Exception {
    if (provider != null) {
      provider.close();
    } else {
      catalog.close();
    }
    try (var paths = Files.walk(tempDir)) {
      paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().setWritable(true));
    }
    try (var paths = Files.walk(tempDir)) {
      paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }

  /** Writes a snapshot, catalogues it as the ontology's current release and serves the ontology. */
  private Path ontology(String acronym, String name, String versionId, Content content) throws Exception {
    Path file = snapshotFile(acronym, versionId, content);
    catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, name, null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(versionId, acronym, "1.0", "2025-01-01",
        "2025-01-02T00:00:00Z", "OWL", "subsumption", 1, 0, file.toString(), "bytes-" + versionId, "open"));
    catalog.setTag(acronym, CatalogStore.TAG_LATEST, versionId);
    served.add(acronym);
    return file;
  }

  private Path snapshotFile(String acronym, String versionId, Content content) throws Exception {
    Path file = tempDir.resolve(acronym + "_" + versionId + ".sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      content.into(store);
      store.materialize();
    }
    return file;
  }

  private VersionAwareSearchService service() {
    provider = new CatalogSnapshotProvider(catalog, served);
    return new VersionAwareSearchService(provider);
  }

  private VersionAwareSearchService service(SearchIndexStore index) {
    provider = new CatalogSnapshotProvider(catalog, served);
    return new VersionAwareSearchService(provider, index);
  }

  private static SourceSelector source(String acronym) {
    return new SourceSelector(null, acronym, null);
  }

  private static SourceSelector source(String acronym, String versionId) {
    return new SourceSelector(null, acronym, new VersionSelector(versionId));
  }

  private static SearchRequest request(String query, String type, List<SourceSelector> sources) {
    return new SearchRequest(query, List.of(type), sources, null);
  }

  @SuppressWarnings("unchecked")
  private static <T> List<T> hits(SearchResponse response, String type) {
    return (List<T>) requireNonNull(response.results().get(type)).collection();
  }

  /** One concept with a child labelled so that it never matches the query, which makes it a branch. */
  private static void parent(SnapshotStore store, String iri, String label, boolean obsolete) throws Exception {
    store.addConcept(iri, label, obsolete, null);
    store.addConcept(iri + "/kitten", "Kitten");
    store.addEdge(iri + "/kitten", iri, "rdfs:subClassOf");
  }

  /* Ordering */

  @Test
  public void hitsFromSeveralSourcesLeadWithAnExactLabelThenAWholeWordThenAPrefixAndEndWithObsoleteTerms()
      throws Exception {
    ontology("ORDA", "Ordering A", "hash-a", store -> {
      parent(store, "http://a/cat", "Cat", true);
      parent(store, "http://a/tomcat", "Tomcat", false);
      parent(store, "http://a/catfood", "Cat food", false);
      parent(store, "http://a/catalog", "Catalog", false);
    });
    ontology("ORDB", "Ordering B", "hash-b", store -> {
      parent(store, "http://b/cat", "Cat", false);
      parent(store, "http://b/bobcat", "Bobcat", false);
      parent(store, "http://b/wildcat", "Wildcat", false);
      parent(store, "http://b/catfood", "Cat food", false);
    });
    VersionAwareSearchService service = service();
    List<SourceSelector> both = List.of(source("ORDA"), source("ORDB"));

    // Each source answers in its own order and the answers are joined, so only the service's own
    // ordering can interleave them: the exact live label, then the labels holding the query as a whole
    // word by IRI, then the label that only starts with it, then the labels that merely contain it by
    // length and then alphabetically, and the obsolete exact label last of all.
    List<String> expected = List.of("http://b/cat", "http://a/catfood", "http://b/catfood", "http://a/catalog",
        "http://b/bobcat", "http://a/tomcat", "http://b/wildcat", "http://a/cat");

    List<ClassHit> classes = hits(service.search(request("cat", SearchRequest.TYPE_CLASS, both)),
        SearchRequest.TYPE_CLASS);
    assertEquals(expected, classes.stream().map(ClassHit::termIri).toList());

    List<BranchHit> branches = hits(service.search(request("cat", SearchRequest.TYPE_BRANCH, both)),
        SearchRequest.TYPE_BRANCH);
    assertEquals(expected, branches.stream().map(BranchHit::termBaseIri).toList());
  }

  /* Counting */

  @Test
  public void aSourceThatFillsTheCountCapIsReportedAsCappedAndOneBelowItIsNot() throws Exception {
    ontology("FULL", "Full", "hash-full", store -> {
      for (int i = 0; i < VersionAwareSearchService.COUNT_CAP; i++) {
        store.addConcept("http://full/" + i, "Item " + i);
      }
    });
    ontology("SHORT", "Short", "hash-short", store -> {
      for (int i = 0; i < VersionAwareSearchService.COUNT_CAP - 1; i++) {
        store.addConcept("http://short/" + i, "Item " + i);
      }
    });
    VersionAwareSearchService service = service();

    TypeResults full = service.search(SearchRequest.paged("item", List.of(SearchRequest.TYPE_CLASS),
        List.of(source("FULL")), null, 10, 0)).results().get(SearchRequest.TYPE_CLASS);
    assertEquals(VersionAwareSearchService.COUNT_CAP, requireNonNull(full).totalCount());
    assertTrue(full.countCapped(), "a source answering with as many hits as the cap may hold more");

    TypeResults partial = service.search(SearchRequest.paged("item", List.of(SearchRequest.TYPE_CLASS),
        List.of(source("SHORT")), null, 10, 0)).results().get(SearchRequest.TYPE_CLASS);
    assertEquals(VersionAwareSearchService.COUNT_CAP - 1, requireNonNull(partial).totalCount());
    assertFalse(partial.countCapped(), "a source answering with fewer hits than the cap has been counted");
  }

  @Test
  public void pinnedBranchesBeyondTheClassWindowKeepTheirOwnLookaheadAndPage() throws Exception {
    int cap = VersionAwareSearchService.COUNT_CAP;
    ontology("EX", "Example", "hash-pin", store -> {
      for (int i = 0; i < cap; i++) {
        store.addConcept("http://ex/leaf/" + i, "Item " + i);
        parent(store, "http://ex/parent/" + i, "Item parent " + i, false);
      }
      parent(store, "http://ex/extra", "Item extended", false);
    });
    var service = service();
    var sources = List.of(source("EX", "hash-pin"));
    var types = List.of(SearchRequest.TYPE_CLASS, SearchRequest.TYPE_BRANCH);
    for (String query : List.of("item", "item parent")) {
      var paired = service.search(SearchRequest.paged(query, types, sources, "en", 5, cap - 2));
      for (String type : types) {
        var single = service.search(SearchRequest.paged(query, List.of(type), sources, "en", 5, cap - 2));
        assertEquals(single.results().get(type), paired.results().get(type), query + " " + type);
      }
      var branches = requireNonNull(paired.results().get(SearchRequest.TYPE_BRANCH));
      assertEquals(cap, branches.totalCount());
      assertEquals(2, branches.collection().size());
      assertEquals(query.equals("item"), branches.countCapped());
    }
  }

  /* Versions */

  @Test
  public void aPinnedExtractionThatALaterOneSupersedesSaysSoAndTheCurrentExtractionDoesNot() throws Exception {
    Path file = ontology("EX", "Example", "hash-first", store -> store.addConcept("http://ex/cat", "Cat"));
    // The same bytes extracted again later, as a fix to an extractor produces: a second version id
    // for a release that did not change.
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-again", "EX", "1.0", "2025-01-01",
        "2025-03-01T00:00:00Z", "OWL", "subsumption", 1, 0, file.toString(), "bytes-hash-first", "open"));
    catalog.setTag("EX", CatalogStore.TAG_LATEST, "hash-again");
    VersionAwareSearchService service = service();

    SourceBlock old = service.search(request("cat", SearchRequest.TYPE_CLASS, List.of(source("EX", "hash-first"))))
        .sources().get(0);
    assertEquals("hash-first", requireNonNull(old.version()).id());
    assertEquals(Boolean.TRUE, old.version().superseded());

    SourceBlock current = service.search(request("cat", SearchRequest.TYPE_CLASS,
        List.of(source("EX", "hash-again")))).sources().get(0);
    assertEquals("hash-again", requireNonNull(current.version()).id());
    assertNull(current.version().superseded(), "nothing supersedes the newest extraction");

    SourceBlock unpinned = service.search(request("cat", SearchRequest.TYPE_CLASS, List.of(source("EX"))))
        .sources().get(0);
    assertEquals("hash-again", requireNonNull(unpinned.version()).id());
    assertNull(unpinned.version().superseded());
  }

  @Test
  public void theVersionHistoryIsListedNewestFirstOnlyWhenTheRequestAsksForIt() throws Exception {
    ontology("EX", "Example", "hash-old", store -> store.addConcept("http://ex/cat", "Cat"));
    Path newer = snapshotFile("EX", "hash-new", store -> store.addConcept("http://ex/cat", "Cat"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-new", "EX", "2.0", "2025-06-01",
        "2025-06-02T00:00:00Z", "OWL", "subsumption", 1, 0, newer.toString(), "bytes-hash-new", "open"));
    catalog.setTag("EX", CatalogStore.TAG_LATEST, "hash-new");
    VersionAwareSearchService service = service();

    SearchRequest asking = new SearchRequest("cat", List.of(SearchRequest.TYPE_CLASS), List.of(source("EX")),
        null, true, null, null, null);
    SourceBlock listed = service.search(asking).sources().get(0);
    assertEquals(List.of("hash-new", "hash-old"),
        requireNonNull(listed.versions()).stream().map(SearchResponse.VersionInfo::id).toList());
    assertEquals(2, listed.versionCount());

    SourceBlock counted = service.search(request("cat", SearchRequest.TYPE_CLASS, List.of(source("EX"))))
        .sources().get(0);
    assertNull(counted.versions(), "the list is sent only to a request that asks for it");
    assertEquals(2, counted.versionCount(), "the count is always sent");
  }

  /* Ontology results */

  private VersionAwareSearchService mammalVocabularies() throws Exception {
    ontology("MAMMALS", "Mammals", "hash-m", store -> store.addConcept("http://m/1", "One"));
    ontology("ZOO", "Mammal Zoo", "hash-z", store -> store.addConcept("http://z/1", "One"));
    ontology("EX", "Example Mammal Ontology", "hash-e", store -> store.addConcept("http://e/1", "One"));
    return service();
  }

  @Test
  public void aVocabularyNamedAfterTheQueryRanksAboveOneWhoseNameMerelyContainsIt() throws Exception {
    VersionAwareSearchService service = mammalVocabularies();

    List<OntologyHit> byRelevance = hits(service.search(request("mammal", SearchRequest.TYPE_ONTOLOGY, List.of())),
        SearchRequest.TYPE_ONTOLOGY);
    assertEquals(List.of("MAMMALS", "ZOO", "EX"), byRelevance.stream().map(OntologyHit::sourceAcronym).toList(),
        "an acronym or a name that starts with the query is strong; EX only contains it");
    assertEquals(List.of(SearchResponse.MATCH_SOURCE_ACRONYM, SearchResponse.MATCH_SOURCE_NAME,
        SearchResponse.MATCH_SOURCE_NAME), byRelevance.stream().map(OntologyHit::matchType).toList());

    // Ordering by matches ignores names. With no index no vocabulary has a match count, so the
    // acronym alone orders them.
    SearchRequest byMatches = new SearchRequest("mammal", List.of(SearchRequest.TYPE_ONTOLOGY), List.of(), null,
        null, SearchRequest.ORDER_BY_MATCHES, null, null);
    List<OntologyHit> counted = hits(service.search(byMatches), SearchRequest.TYPE_ONTOLOGY);
    assertEquals(List.of("EX", "MAMMALS", "ZOO"), counted.stream().map(OntologyHit::sourceAcronym).toList());
  }

  @Test
  public void namedSourcesNarrowTheOntologyResultsToTheOnesThatWereSearched() throws Exception {
    VersionAwareSearchService service = mammalVocabularies();

    List<OntologyHit> narrowed = hits(service.search(request("mammal", SearchRequest.TYPE_ONTOLOGY,
        List.of(source("EX")))), SearchRequest.TYPE_ONTOLOGY);
    assertEquals(List.of("EX"), narrowed.stream().map(OntologyHit::sourceAcronym).toList());

    // ZOO is served, but not at a release it does not hold, so it was not searched and is not offered.
    SearchResponse unheld = service.search(request("mammal", SearchRequest.TYPE_ONTOLOGY,
        List.of(source("ZOO", "hash-never"))));
    assertEquals(SourceBlock.SERVED_UNAVAILABLE, unheld.sources().get(0).served());
    assertEquals(List.of(), hits(unheld, SearchRequest.TYPE_ONTOLOGY));
  }

  @Test
  public void aVocabularyWhoseSnapshotCannotBeReadIsNotOffered() throws Exception {
    ontology("MAMMALS", "Mammals", "hash-m", store -> store.addConcept("http://m/1", "One"));
    Path gone = ontology("MAMMOTH", "Mammoths", "hash-gone", store -> store.addConcept("http://g/1", "One"));
    Path locked = ontology("MAMMALIA", "Mammalia", "hash-locked", store -> store.addConcept("http://l/1", "One"));
    Files.delete(gone);
    assertTrue(locked.toFile().setReadable(false));
    try {
      VersionAwareSearchService service = service();
      List<OntologyHit> offered = hits(service.search(request("mamm", SearchRequest.TYPE_ONTOLOGY, List.of())),
          SearchRequest.TYPE_ONTOLOGY);
      assertEquals(List.of("MAMMALS"), offered.stream().map(OntologyHit::sourceAcronym).toList());
    } finally {
      locked.toFile().setReadable(true);
    }
  }

  /* Hit detail */

  @Test
  public void scopedIdentifiersReturnAllDirectParentsFromTheSelectedRelease() throws Exception {
    ontology("EX", "Example", "old", store -> {
      for (String name : List.of("animal", "mammal", "pet", "cat")) {
        store.addConcept("http://ex/" + name, name);
      }
      store.addEdge("http://ex/cat", "http://ex/mammal", "rdfs:subClassOf");
      store.addEdge("http://ex/cat", "http://ex/pet", "rdfs:subClassOf");
      store.addEdge("http://ex/mammal", "http://ex/animal", "rdfs:subClassOf");
    });
    ontology("EX", "Example", "hash-e", store -> store.addConcept("http://ex/cat", "Cat"));
    try (SearchIndexStore index = mammalIndex(0)) {
      VersionAwareSearchService service = service(index);
      ClassHit pinned = this.<ClassHit>hits(service.search(request("http://ex/cat", SearchRequest.TYPE_CLASS,
          List.of(source("EX", "old")))), SearchRequest.TYPE_CLASS).get(0);
      assertEquals(List.of(new TermRef("http://ex/mammal", "mammal"), new TermRef("http://ex/pet", "pet")),
          pinned.parents());
      assertEquals(List.of("animal", "mammal"), requireNonNull(pinned.path()).stream().map(TermRef::termLabel).toList());
      ClassHit latest = this.<ClassHit>hits(service.search(request("http://ex/cat", SearchRequest.TYPE_CLASS,
          List.of(source("EX")))), SearchRequest.TYPE_CLASS).get(0);
      assertEquals(List.of(), latest.parents());
    }
  }

  @Test
  public void aPathEndsAtThirtyTwoStepsAndWhereAHierarchyCyclesBackOnItself() throws Exception {
    ontology("DEEP", "Deep", "hash-deep", store -> {
      for (int i = 0; i <= 40; i++) {
        store.addConcept("http://deep/" + i, "Step " + i);
        if (i > 0) {
          store.addEdge("http://deep/" + i, "http://deep/" + (i - 1), "rdfs:subClassOf");
        }
      }
    });
    ontology("LOOP", "Loop", "hash-loop", store -> {
      store.addConcept("http://loop/x", "Loop x");
      store.addConcept("http://loop/y", "Loop y");
      store.addEdge("http://loop/x", "http://loop/y", "skos:broader");
      store.addEdge("http://loop/y", "http://loop/x", "skos:broader");
    });
    VersionAwareSearchService service = service();

    ClassHit deepest = this.<ClassHit>hits(service.search(request("step 40", SearchRequest.TYPE_CLASS,
        List.of(source("DEEP")))), SearchRequest.TYPE_CLASS).get(0);
    List<String> steps = requireNonNull(deepest.path()).stream().map(TermRef::termLabel).toList();
    assertEquals(32, steps.size());
    assertEquals("Step 8", steps.get(0), "root first, so the bound keeps the nearest 32 ancestors");
    assertEquals("Step 39", steps.get(31));

    ClassHit looped = this.<ClassHit>hits(service.search(request("loop x", SearchRequest.TYPE_CLASS,
        List.of(source("LOOP")))), SearchRequest.TYPE_CLASS).get(0);
    List<String> walked = requireNonNull(looped.path()).stream().map(TermRef::termIri).toList();
    assertEquals(walked.size(), Set.copyOf(walked).size(), "a cycle ends the path rather than repeating it");
    assertTrue(walked.size() <= 2, "the path holds each of the two terms at most once: " + walked);
  }

  @Test
  public void aHitListsEachOtherNameOnceAndNeverTheLabelItShows() throws Exception {
    ontology("EX", "Example", "hash-e", store -> {
      store.addConcept("http://ex/cat", "Cat");
      store.addConcept("http://ex/dog", "Dog");
      store.addLabels(List.of(
          new SnapshotStore.LabelRow("http://ex/cat", "rdfs:label", "en", "cat"),
          new SnapshotStore.LabelRow("http://ex/cat", "rdfs:label", "fr", "chat domestique"),
          new SnapshotStore.LabelRow("http://ex/cat", "oboInOwl:hasExactSynonym", "en", "housecat"),
          new SnapshotStore.LabelRow("http://ex/cat", "oboInOwl:hasRelatedSynonym", "en", "housecat")));
    });
    VersionAwareSearchService service = service();

    ClassHit cat = this.<ClassHit>hits(service.search(request("cat", SearchRequest.TYPE_CLASS,
        List.of(source("EX")))), SearchRequest.TYPE_CLASS).get(0);
    assertEquals("Cat", cat.termLabel());
    assertEquals(Set.of("chat domestique", "housecat"),
        Set.copyOf(requireNonNull(cat.names()).stream().map(MatchedLabel::label).toList()));
    assertEquals(2, cat.names().size(), "a name recorded under two properties is listed once");

    ClassHit dog = this.<ClassHit>hits(service.search(request("dog", SearchRequest.TYPE_CLASS,
        List.of(source("EX")))), SearchRequest.TYPE_CLASS).get(0);
    assertNull(dog.names(), "a term with no other name lists none");
  }

  @Test
  public void aBranchReachedThroughASynonymSaysWhichNameMatched() throws Exception {
    ontology("EX", "Example", "hash-e", store -> {
      parent(store, "http://ex/mammal", "Mammal", false);
      store.addLabels(List.of(
          new SnapshotStore.LabelRow("http://ex/mammal", "oboInOwl:hasExactSynonym", "en", "beast")));
    });
    VersionAwareSearchService service = service();

    BranchHit bySynonym = this.<BranchHit>hits(service.search(request("beast", SearchRequest.TYPE_BRANCH,
        List.of(source("EX")))), SearchRequest.TYPE_BRANCH).get(0);
    assertEquals(SearchResponse.MATCH_SYNONYM, bySynonym.matchType());
    assertEquals(List.of("beast"), requireNonNull(bySynonym.matchedLabels()).stream().map(MatchedLabel::label).toList());

    BranchHit byLabel = this.<BranchHit>hits(service.search(request("mammal", SearchRequest.TYPE_BRANCH,
        List.of(source("EX")))), SearchRequest.TYPE_BRANCH).get(0);
    assertEquals(SearchResponse.MATCH_TERM_LABEL, byLabel.matchType());
    assertNull(byLabel.matchedLabels());
  }

  private static SnapshotStore.LabelRow synonym(String iri, String value) {
    return new SnapshotStore.LabelRow(iri, "oboInOwl:hasExactSynonym", "en", value);
  }

  private static @Nullable List<String> matchedNames(ClassHit hit) {
    return hit.matchedLabels() == null ? null : hit.matchedLabels().stream().map(MatchedLabel::label).toList();
  }

  @Test
  public void separatedWordsAreExplainedAlikeByTheIndexAndAPinnedRelease() throws Exception {
    ontology("EX", "Example", "hash-e", store -> {
      store.addConcept("http://ex/idc", "IDC");
      store.addConcept("http://ex/ductal", "Breast Ductal Carcinoma");
      store.addLabels(List.of(synonym("http://ex/idc", "Breast ductal carcinoma"),
          synonym("http://ex/idc", "Canalicular tumour"),
          synonym("http://ex/ductal", "Ductal breast carcinoma")));
    });
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      index.replaceOntology("EX", "hash-e", "2026-08-13T00:00:00Z", List.of(
          new SearchIndexStore.IndexedTerm("EX", "http://ex/idc", "IDC", false, null, false, 0),
          new SearchIndexStore.IndexedTerm("EX", "http://ex/ductal", "Breast Ductal Carcinoma", false, null, false, 0)),
          Map.of("http://ex/idc", List.of(
                  new SearchIndexStore.IndexedName("synonym", "en", "Breast ductal carcinoma"),
                  new SearchIndexStore.IndexedName("synonym", "en", "Canalicular tumour")),
              "http://ex/ductal", List.of(
                  new SearchIndexStore.IndexedName("synonym", "en", "Ductal breast carcinoma"))));
      index.rebuildFullText();
      VersionAwareSearchService service = service(index);

      for (SourceSelector source : List.of(source("EX"), source("EX", "hash-e"))) {
        List<ClassHit> found = hits(service.search(request("breast carcinoma", SearchRequest.TYPE_CLASS,
            List.of(source))), SearchRequest.TYPE_CLASS);
        assertEquals(List.of("http://ex/ductal", "http://ex/idc"), found.stream().map(ClassHit::termIri).toList());
        // The label shown holds both words, so a synonym holding them side by side explains nothing.
        assertEquals(SearchResponse.MATCH_TERM_LABEL, found.get(0).matchType());
        assertNull(matchedNames(found.get(0)));
        assertEquals(SearchResponse.MATCH_SYNONYM, found.get(1).matchType());
        assertEquals(List.of("Breast ductal carcinoma"), matchedNames(found.get(1)));
      }
    }
  }

  @Test
  public void aSynonymHoldingTheQueryDoesNotDemoteATermWhoseLabelHoldsItsWords() throws Exception {
    ontology("APLAIN", "Plain", "hash-a", store -> store.addConcept("http://a/ductal", "Breast Ductal Carcinoma"));
    ontology("BNAMED", "Named", "hash-b", store -> {
      store.addConcept("http://b/ductal", "Breast Ductal Carcinoma");
      store.addLabels(List.of(synonym("http://b/ductal", "Ductal breast carcinoma")));
      store.addDefinitions(List.of(
          new SnapshotStore.DefinitionRow("http://b/ductal", "IAO:0000115", "en", "A carcinoma of the ducts.")));
    });

    List<ClassHit> found = hits(service().search(request("breast carcinoma", SearchRequest.TYPE_CLASS,
        List.of(source("APLAIN"), source("BNAMED", "hash-b")))), SearchRequest.TYPE_CLASS);
    // Both labels match alike, so the definition decides.
    assertEquals(List.of("http://b/ductal", "http://a/ductal"), found.stream().map(ClassHit::termIri).toList());
    assertTrue(found.stream().allMatch(hit -> SearchResponse.MATCH_TERM_LABEL.equals(hit.matchType())));
  }

  @Test
  public void aSynonymHoldingTheWordsApartIsNotRankedAsALabelMatch() throws Exception {
    ontology("APART", "Apart", "hash-a", store -> {
      store.addConcept("http://a/idc", "IDC");
      store.addLabels(List.of(synonym("http://a/idc", "Breast ductal carcinoma")));
    });
    ontology("BESIDE", "Beside", "hash-b", store -> {
      store.addConcept("http://b/idc", "IDC");
      store.addLabels(List.of(synonym("http://b/idc", "Breast carcinoma of the ducts")));
      store.addDefinitions(List.of(
          new SnapshotStore.DefinitionRow("http://b/idc", "IAO:0000115", "en", "A carcinoma of the ducts.")));
    });

    List<ClassHit> found = hits(service().search(request("breast carcinoma", SearchRequest.TYPE_CLASS,
        List.of(source("APART", "hash-a"), source("BESIDE")))), SearchRequest.TYPE_CLASS);
    // Both are synonym matches, so the definition decides.
    assertEquals(List.of("http://b/idc", "http://a/idc"), found.stream().map(ClassHit::termIri).toList());
    assertTrue(found.stream().allMatch(hit -> SearchResponse.MATCH_SYNONYM.equals(hit.matchType())));
  }

  @Test
  public void theLabelShownIsNeverListedAsTheNameThatMatched() throws Exception {
    // Capital sigma lowers differently at the end of a word, so Java does not find the query in the
    // label although SQLite does, and the label's own captured row matches.
    String label = "\u039F\u0394\u039F\u03A3\u0391\u039D";
    ontology("EX", "Example", "hash-e", store -> {
      store.addConcept("http://ex/term", label);
      store.addLabels(List.of(new SnapshotStore.LabelRow("http://ex/term", "rdfs:label", "el", label)));
    });

    List<ClassHit> found = hits(service().search(request("\u0394\u039F\u03A3", SearchRequest.TYPE_CLASS,
        List.of(source("EX")))), SearchRequest.TYPE_CLASS);
    assertEquals(1, found.size());
    assertEquals(SearchResponse.MATCH_TERM_LABEL, found.get(0).matchType());
    assertNull(matchedNames(found.get(0)));
  }

  @Test
  public void aSourceBlockNamesTheAuthorityItsReleaseCameFrom() throws Exception {
    ontology("EX", "Example", "hash-e", store -> store.addConcept("http://ex/cat", "Cat"));
    SourceBlock block = service().search(request("cat", SearchRequest.TYPE_CLASS, List.of(source("EX"))))
        .sources().get(0);
    assertEquals("bioportal", block.authority());
    assertEquals("BioPortal", block.authorityLabel());
  }

  /* Hierarchy */

  @Test
  public void aHierarchySaysWhichOfItsChildrenHaveChildrenOfTheirOwn() throws Exception {
    ontology("EX", "Example", "hash-e", store -> {
      store.addConcept("http://ex/animal", "Animal");
      store.addConcept("http://ex/mammal", "Mammal");
      store.addConcept("http://ex/reptile", "Reptile");
      store.addConcept("http://ex/cat", "Cat");
      store.addEdge("http://ex/mammal", "http://ex/animal", "rdfs:subClassOf");
      store.addEdge("http://ex/reptile", "http://ex/animal", "rdfs:subClassOf");
      store.addEdge("http://ex/cat", "http://ex/mammal", "rdfs:subClassOf");
    });
    HierarchyResponse tree = assertInstanceOf(HierarchyLookup.Found.class,
        service().hierarchy("EX", "http://ex/animal", null, 0)).hierarchy();
    Map<String, Boolean> hasChildren = new java.util.LinkedHashMap<>();
    for (HierarchyResponse.Child child : requireNonNull(tree.children())) {
      hasChildren.put(child.termLabel(), child.hasChildren());
    }
    assertEquals(Map.of("Mammal", true, "Reptile", false), hasChildren);
  }

  /* The index */

  private SearchIndexStore mammalIndex(int extraTerms) throws Exception {
    SearchIndexStore index = SearchIndexStore.openInMemory();
    index.initSchema();
    List<SearchIndexStore.IndexedTerm> terms = new ArrayList<>(List.of(
        new SearchIndexStore.IndexedTerm("EX", "http://ex/animal", "Animal", false, null, true, 2,
            null, null, null),
        new SearchIndexStore.IndexedTerm("EX", "http://ex/mammal", "Mammal", false, null, true, 1,
            "http://ex/animal", "Animal", null),
        new SearchIndexStore.IndexedTerm("EX", "http://ex/cat", "Cat", false, null, false, 0,
            "http://ex/mammal", "Mammal", null),
        new SearchIndexStore.IndexedTerm("EX", "http://ex/oldcat", "Old cat", true, "http://ex/cat", false, 0,
            "http://ex/mammal", "Mammal", null)));
    for (int i = 0; i < extraTerms; i++) {
      terms.add(new SearchIndexStore.IndexedTerm("EX", "http://ex/item/" + i, "Item " + i, false, null, false, 0));
    }
    index.replaceOntology("EX", "hash-e", "2026-08-13T00:00:00Z", terms,
        Map.of("http://ex/cat", List.of(new SearchIndexStore.IndexedName("rdfs:label", "fr", "chat"))));
    index.replaceOntology("OTHER", "hash-o", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("OTHER", "http://other/cat", "Cat", false, null, false, 0)),
        Map.of());
    index.rebuildFullText();
    return index;
  }

  private void indexedOntologies() throws Exception {
    ontology("EX", "Example", "hash-e", store -> store.addConcept("http://ex/animal", "Animal"));
    ontology("OTHER", "Other", "hash-o", store -> store.addConcept("http://other/cat", "Cat"));
  }

  @Test
  public void anIndexedHitNamedFromOneSourceCarriesItsWholeChainAndOneFromTheCorpusItsParent() throws Exception {
    indexedOntologies();
    try (SearchIndexStore index = mammalIndex(0)) {
      VersionAwareSearchService service = service(index);

      List<ClassHit> corpus = hits(service.search(request("cat", SearchRequest.TYPE_CLASS, List.of())),
          SearchRequest.TYPE_CLASS);
      ClassHit exCat = corpus.stream().filter(h -> h.termIri().equals("http://ex/cat")).findFirst().orElseThrow();
      assertEquals(List.of("http://ex/mammal"), requireNonNull(exCat.path()).stream().map(TermRef::termIri).toList(),
          "across the corpus a hit carries the one step the index holds");
      ClassHit otherCat = corpus.stream().filter(h -> h.termIri().equals("http://other/cat")).findFirst().orElseThrow();
      assertNull(otherCat.path(), "a term the index records no parent for has no path");
      assertNull(otherCat.names(), "a term with no other name lists none");
      assertEquals(List.of("chat"), requireNonNull(exCat.names()).stream().map(MatchedLabel::label).toList());

      ClassHit scoped = this.<ClassHit>hits(service.search(request("cat", SearchRequest.TYPE_CLASS,
          List.of(source("EX")))), SearchRequest.TYPE_CLASS).stream()
          .filter(h -> h.termIri().equals("http://ex/cat")).findFirst().orElseThrow();
      assertEquals(List.of("http://ex/animal", "http://ex/mammal"),
          requireNonNull(scoped.path()).stream().map(TermRef::termIri).toList(), "named alone, a source gives the chain from a root");

      ClassHit root = this.<ClassHit>hits(service.search(request("animal", SearchRequest.TYPE_CLASS,
          List.of(source("EX")))), SearchRequest.TYPE_CLASS).get(0);
      assertNull(root.path(), "a root has no chain above it");
    }
  }

  @Test
  public void anIndexedObsoleteHitNamesItsReplacementAndABranchHitItsParent() throws Exception {
    indexedOntologies();
    try (SearchIndexStore index = mammalIndex(0)) {
      VersionAwareSearchService service = service(index);

      ClassHit old = this.<ClassHit>hits(service.search(request("old cat", SearchRequest.TYPE_CLASS, List.of())),
          SearchRequest.TYPE_CLASS).get(0);
      assertTrue(old.obsolete());
      assertEquals("http://ex/cat", requireNonNull(old.replacedBy()).termIri());
      ClassHit live = this.<ClassHit>hits(service.search(request("cat", SearchRequest.TYPE_CLASS,
          List.of(source("OTHER")))), SearchRequest.TYPE_CLASS).get(0);
      assertNull(live.replacedBy());

      List<BranchHit> branches = hits(service.search(request("mammal", SearchRequest.TYPE_BRANCH, List.of())),
          SearchRequest.TYPE_BRANCH);
      assertEquals(List.of("http://ex/mammal"), branches.stream().map(BranchHit::termBaseIri).toList());
      assertEquals(List.of("http://ex/animal"), requireNonNull(branches.get(0).path()).stream().map(TermRef::termIri).toList());
      assertNull(branches.get(0).names(), "a branch with no other name lists none");
    }
  }

  @Test
  public void aCorpusCountThatReachesTheFacetCapIsReportedAsCapped() throws Exception {
    indexedOntologies();
    try (SearchIndexStore index = mammalIndex(VersionAwareSearchService.FACET_CAP)) {
      VersionAwareSearchService service = service(index);
      TypeResults items = service.search(SearchRequest.paged("item", List.of(SearchRequest.TYPE_CLASS),
          List.of(), null, 5, 0)).results().get(SearchRequest.TYPE_CLASS);
      assertEquals(VersionAwareSearchService.FACET_CAP, requireNonNull(items).totalCount());
      assertTrue(items.countCapped());
      assertEquals(VersionAwareSearchService.FACET_CAP, items.distinctLabelCount());
      assertEquals(true, items.distinctLabelCountCapped());

      TypeResults cats = service.search(SearchRequest.paged("cat", List.of(SearchRequest.TYPE_CLASS),
          List.of(), null, 5, 0)).results().get(SearchRequest.TYPE_CLASS);
      assertFalse(requireNonNull(cats).countCapped());
      assertEquals(false, cats.distinctLabelCountCapped());
    }
  }

  @Test
  public void aQueryLongerThanTheLimitIsRejectedAsBadRequest() {
    SearchRequest request = new SearchRequest("a".repeat(org.metadatacenter.terms.paging.QueryLimits.MAX_QUERY_LENGTH + 1),
        List.of(), List.of(), null);
    var refused = org.junit.jupiter.api.Assertions.assertThrows(
        VersionAwareSearchService.BadSearchRequestException.class, () -> service().search(request));
    org.junit.jupiter.api.Assertions.assertEquals("A query can hold at most 8192 characters.", refused.getMessage());
  }

  @Test
  public void aNullSearchTypeOrNullSourceIsRejectedAsBadRequest() {
    VersionAwareSearchService service = service();
    SearchRequest badType = new SearchRequest("cat", java.util.Arrays.asList((String) null), List.of(), null);
    org.junit.jupiter.api.Assertions.assertThrows(
        VersionAwareSearchService.BadSearchRequestException.class, () -> service.search(badType));
    SearchRequest badSource = new SearchRequest("cat", List.of(),
        java.util.Arrays.asList((SourceSelector) null), null);
    org.junit.jupiter.api.Assertions.assertThrows(
        VersionAwareSearchService.BadSearchRequestException.class, () -> service.search(badSource));
  }
}
