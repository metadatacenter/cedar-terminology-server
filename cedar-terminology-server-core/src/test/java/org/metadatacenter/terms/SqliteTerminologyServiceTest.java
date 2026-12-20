package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.OntologyClass;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.domainObjects.VersionTriple;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.util.ValueSetIds;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The adapter over a hand-populated in-memory snapshot (the same DAG used by the store tests),
 * exposed under the ontology acronym "EX".
 */
public class SqliteTerminologyServiceTest {
  private static final String UNUSED_API_KEY = "unused";

  private static final String EX = "EX";
  private SnapshotStore store;
  private SqliteTerminologyService service;

  private static String iri(String s) {
    return "http://ex/" + s;
  }

  @BeforeEach
  public void setUp() throws Exception {
    store = SnapshotStore.openInMemory();
    store.initSchema();
    for (String[] c : new String[][]{
        {"thing", "Thing"}, {"animal", "Animal"}, {"mammal", "Mammal"},
        {"cat", "Cat"}, {"dog", "Dog"}, {"pet", "Pet"}}) {
      store.addConcept(iri(c[0]), c[1]);
    }
    store.addEdge(iri("animal"), iri("thing"), "rdfs:subClassOf");
    store.addEdge(iri("mammal"), iri("animal"), "rdfs:subClassOf");
    store.addEdge(iri("cat"), iri("mammal"), "rdfs:subClassOf");
    store.addEdge(iri("dog"), iri("mammal"), "rdfs:subClassOf");
    store.addEdge(iri("pet"), iri("thing"), "rdfs:subClassOf");
    store.addEdge(iri("dog"), iri("pet"), "rdfs:subClassOf");
    store.materialize();

    SqliteTerminologyService.SnapshotProvider provider =
        ontology -> EX.equals(ontology) ? Optional.of(store) : Optional.empty();
    service = new SqliteTerminologyService(provider);
  }

  @AfterEach
  public void tearDown() throws Exception {
    store.close();
  }

  private static List<String> ids(List<OntologyClass> classes) {
    return classes.stream().map(OntologyClass::getId).collect(Collectors.toList());
  }

  @Test
  public void missingConstraintRootsFailWhileKnownLeavesStayEmpty() throws Exception {
    for (String query : List.of("", "Dog")) {
      assertThrows(UnresolvedConstraintException.class, () -> integrated(Optional.of(query),
          "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"http://ex/missing\"}]}"));
      // A leaf has nothing below it, so only is-a, which admits the leaf itself, offers anything.
      assertEquals(0, integrated(Optional.of(query),
          "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"http://ex/dog\",\"operator\":\"descendant-of\"}]}")
          .getTotalCount());
      assertEquals(1, integrated(Optional.of(query),
          "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"http://ex/dog\"}]}").getTotalCount());
    }
  }

  @Test
  public void legacySearchKeepsSnapshotDefinitionsAndMatchingSynonyms() throws Exception {
    store.addLabels(List.of(new SnapshotStore.LabelRow(iri("dog"), "ncit:FULL_SYN", "en", "canine")));
    store.addDefinitions(List.of(new SnapshotStore.DefinitionRow(iri("dog"), "skos:definition", "en", "A domesticated canine.")));
    var result = service.search("canine", List.of("classes"), List.of(EX), false, null, null, 0,
        1, 10, false, false, UNUSED_API_KEY, ValueSetIds.NONE).getCollection().get(0);
    assertEquals(iri("dog"), result.getLdId());
    assertEquals("A domesticated canine.", result.getDefinition());
    assertEquals(List.of("canine"), result.getMatchedSynonyms());
    assertEquals(List.of("A domesticated canine."), requireNonNull(service.findClass(iri("dog"), EX, UNUSED_API_KEY)).getDefinitions());
    assertEquals(List.of("canine"), requireNonNull(service.findClass(iri("dog"), EX, UNUSED_API_KEY)).getSynonyms());
  }

  @Test
  public void isAvailable_reflectsProvider() {
    assertTrue(service.isAvailable(EX));
    assertFalse(service.isAvailable("NOPE"));
    assertFalse(service.isAvailable(null));
  }

  @Test
  public void findClass_mapsIdIriLabelAndHasChildren() throws Exception {
    OntologyClass dog = service.findClass(iri("dog"), EX, UNUSED_API_KEY);
    assertEquals("dog", requireNonNull(dog).getId());
    assertEquals(iri("dog"), dog.getLdId());
    assertEquals("Dog", dog.getPrefLabel());
    assertEquals(EX, dog.getOntology());
    assertEquals(false, dog.getHasChildren());

    OntologyClass mammal = service.findClass(iri("mammal"), EX, UNUSED_API_KEY);
    assertEquals(true, requireNonNull(mammal).getHasChildren());
  }

  @Test
  public void findClass_unknownConceptIsNull() throws Exception {
    assertNull(service.findClass(iri("unicorn"), EX, UNUSED_API_KEY));
  }

  @Test
  public void getRootClasses_returnsTop() throws Exception {
    assertEquals(List.of("thing"), ids(service.getRootClasses(EX, false, UNUSED_API_KEY)));
  }

  @Test
  public void getClassChildren_arePagedDirectChildren() throws Exception {
    PagedResults<OntologyClass> kids = service.getClassChildren(iri("mammal"), EX, 1, 50, UNUSED_API_KEY);
    assertEquals(Integer.valueOf(2), kids.getTotalCount());
    assertEquals(List.of("cat", "dog"), ids(kids.getCollection()));
  }

  @Test
  public void getClassDescendants_areTransitive() throws Exception {
    PagedResults<OntologyClass> desc = service.getClassDescendants(iri("thing"), EX, 1, 50, UNUSED_API_KEY);
    assertEquals(List.of("animal", "cat", "dog", "mammal", "pet"), ids(desc.getCollection()));
  }

  @Test
  public void getClassParents_includeMultipleInheritance() throws Exception {
    assertEquals(List.of("mammal", "pet"), ids(service.getClassParents(iri("dog"), EX, UNUSED_API_KEY)));
  }

  @Test
  public void unavailableOntologyThrows() {
    assertThrows(UnsupportedOperationException.class, () -> service.findClass(iri("dog"), "NOPE", UNUSED_API_KEY));
  }

  @Test
  public void unsupportedOperationsThrow() {
    assertThrows(UnsupportedOperationException.class, () -> service.getClassTree(iri("dog"), EX, false, UNUSED_API_KEY));
    assertThrows(UnsupportedOperationException.class, () -> service.findProperty(iri("dog"), EX, UNUSED_API_KEY));
  }

  @Test
  public void getClassChildren_paginates() throws Exception {
    // mammal has two children: cat, dog (ordered by iri)
    PagedResults<OntologyClass> page1 = service.getClassChildren(iri("mammal"), EX, 1, 1, UNUSED_API_KEY);
    assertEquals(Integer.valueOf(2), page1.getTotalCount());
    assertTrue(page1.hasNextPage());
    assertEquals(List.of("cat"), ids(page1.getCollection()));

    PagedResults<OntologyClass> page2 = service.getClassChildren(iri("mammal"), EX, 2, 1, UNUSED_API_KEY);
    assertEquals(List.of("dog"), ids(page2.getCollection()));
  }

  /* search + enumeration */

  private static List<String> ldIds(List<SearchResult> results) {
    return results.stream().map(SearchResult::getLdId).collect(Collectors.toList());
  }

  private PagedResults<SearchResult> classSearch(String q, int page, int pageSize) throws Exception {
    return service.search(q, List.of("classes"), List.of(EX), false, null, null, 0, page, pageSize,
        false, false, UNUSED_API_KEY, ValueSetIds.NONE);
  }

  @Test
  public void search_matchesLabelsInOntologyRanked() throws Exception {
    // Labels containing "a": Animal starts with it, then Cat and Mammal, shorter first. Results carry the
    // class IRI as @id.
    assertEquals(List.of(iri("animal"), iri("cat"), iri("mammal")), ldIds(classSearch("a", 1, 50).getCollection()));
    // Result fields match the BioPortal SearchResult shaping.
    SearchResult first = classSearch("a", 1, 50).getCollection().get(0);
    assertEquals("animal", first.getId());
    assertEquals("Animal", first.getPrefLabel());
    assertEquals("OntologyClass", first.getType());
  }

  @Test
  public void search_paginatesWithBioPortalSemantics() throws Exception {
    PagedResults<SearchResult> p1 = classSearch("a", 1, 1);
    assertEquals(List.of(iri("animal")), ldIds(p1.getCollection()));
    assertEquals(Integer.valueOf(3), p1.getTotalCount());
    assertTrue(p1.hasNextPage());

    PagedResults<SearchResult> p2 = classSearch("a", 2, 1);
    assertEquals(List.of(iri("cat")), ldIds(p2.getCollection()));
    assertTrue(p2.hasNextPage());

    PagedResults<SearchResult> p3 = classSearch("a", 3, 1);
    assertEquals(List.of(iri("mammal")), ldIds(p3.getCollection()));
    assertFalse(p3.hasNextPage());
  }

  @Test
  public void search_emptyMatchUsesBioPortalEmptyContract() throws Exception {
    PagedResults<SearchResult> r = classSearch("zzz", 1, 50);
    assertTrue(r.getCollection().isEmpty());
    assertEquals(Integer.valueOf(0), r.getTotalCount());
    assertFalse(r.hasNextPage());
  }

  @Test
  public void search_branchScopedRestrictsToSubtree() throws Exception {
    // Within the mammal branch (descendants cat + dog; the root mammal is excluded), labels
    // containing "a": Cat.
    PagedResults<SearchResult> r = service.search("a", List.of("classes"), List.of(), false, EX, iri("mammal"),
        0, 1, 50, false, false, UNUSED_API_KEY, ValueSetIds.NONE);
    assertEquals(List.of(iri("cat")), ldIds(r.getCollection()));
  }

  @Test
  public void search_nonClassScopeIsNotServedLocally() {
    assertThrows(UnsupportedOperationException.class, () -> service.search("a", List.of("value_sets"),
        List.of(EX), false, null, null, 0, 1, 50, false, false, UNUSED_API_KEY, ValueSetIds.NONE));
    // "all" would also need value sets, so it is not served locally either.
    assertThrows(UnsupportedOperationException.class, () -> service.search("a", List.of("all"),
        List.of(EX), false, null, null, 0, 1, 50, false, false, UNUSED_API_KEY, ValueSetIds.NONE));
  }

  @Test
  public void search_multiSourceIsNotServedLocally() {
    assertThrows(UnsupportedOperationException.class, () -> service.search("a", List.of("classes"),
        List.of(EX, "OTHER"), false, null, null, 0, 1, 50, false, false, UNUSED_API_KEY, ValueSetIds.NONE));
  }

  @Test
  public void findAllClassesInOntology_enumeratesEveryClassOrderedByIri() throws Exception {
    PagedResults<OntologyClass> all = service.findAllClassesInOntology(EX, 1, 50, UNUSED_API_KEY);
    assertEquals(Integer.valueOf(6), all.getTotalCount());
    assertEquals(List.of("animal", "cat", "dog", "mammal", "pet", "thing"), ids(all.getCollection()));
  }

  @Test
  public void findAllClassesInOntology_unavailableOntologyThrows() {
    assertThrows(UnsupportedOperationException.class, () -> service.findAllClassesInOntology("NOPE", 1, 50, UNUSED_API_KEY));
  }

  /* integratedSearch — the CEE's single call. valueConstraints built via a field-visible mapper. */

  private static final ObjectMapper VC_MAPPER = new ObjectMapper()
      .setVisibility(new ObjectMapper().getVisibilityChecker().withFieldVisibility(JsonAutoDetect.Visibility.ANY));

  private PagedResults<SearchResult> integrated(Optional<String> q, String vcJson) throws Exception {
    return service.integratedSearch(q, VC_MAPPER.readValue(vcJson, ValueConstraints.class), 1, 50, UNUSED_API_KEY);
  }


  @Test
  public void retiredTextMatchesStayLastWhenValueSetsAndCombinedSourcesReorderResults() throws Exception {
    String old = iri("retired");
    String live = iri("current");
    store.addConcept(old, "Melanoma", true, null);
    store.addConcept(live, "Z melanoma " + old);
    for (String id : List.of(old, live)) store.addEdge(id, iri("mammal"), "rdfs:subClassOf");
    store.materialize();
    String set = "\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"http://ex/mammal\"}]";
    String ontology = "\"ontologies\":[{\"acronym\":\"EX\"}]";
    for (String part : List.of(set, ontology, set + "," + ontology)) {
      // A field admitting inactive terms ranks a retired one after every live one.
      String vc = "{" + part + ",\"includeInactive\":true}";
      var text = integrated(Optional.of("melanoma"), vc).getCollection();
      assertEquals(List.of(live, old), ldIds(text), vc);
      assertFalse(VC_MAPPER.valueToTree(text.get(1)).has("obsolete"));
      assertEquals(List.of(old, live), ldIds(integrated(Optional.of(old), vc).getCollection()), vc);
      // By default a retired term is not offered at all, even when its identifier is typed.
      String active = "{" + part + "}";
      assertEquals(List.of(live), ldIds(integrated(Optional.of("melanoma"), active).getCollection()), active);
      assertEquals(List.of(live), ldIds(integrated(Optional.of(old), active).getCollection()), active);
    }
  }

  @Test
  public void escapedQuoteQueriesFindReadableLabelsAcrossSnapshotSearchShapes() throws Exception {
    String label = "11'-[2-amino-3-(4\"-O-methyl-alpha-ribopyranosyloxy)phenyl]undecanoic acid";
    store.addConcept(iri("quoted"), label);
    store.addEdge(iri("quoted"), iri("mammal"), "rdfs:subClassOf");
    store.materialize();
    String escaped = label.replace("\"", "\\\"");
    for (String query : List.of(label, escaped)) {
      assertEquals(List.of(iri("quoted")), ldIds(classSearch(query, 1, 50).getCollection()));
      assertEquals(List.of(iri("quoted")), ldIds(service.search(query, List.of("classes"), List.of(), false,
          EX, iri("mammal"), 0, 1, 50, false, false, UNUSED_API_KEY, ValueSetIds.NONE).getCollection()));
      for (String constraints : List.of(
          "{\"ontologies\":[{\"acronym\":\"EX\"}]}",
          "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"http://ex/mammal\",\"maxDepth\":1}]}",
          "{\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"http://ex/mammal\"}]}")) {
        var result = integrated(Optional.of(query), constraints).getCollection();
        assertEquals(List.of(iri("quoted")), ldIds(result), constraints);
        assertEquals(label, result.get(0).getPrefLabel());
      }
    }
  }

  @Test
  public void escapedQuoteQueryUsesIndexAndPinnedSnapshotConsistently() throws Exception {
    String label = "4\"-O-methyl";
    store.addConcept(iri("quoted"), label);
    try (SearchIndexStore index = indexOf(EX, "v1")) {
      index.replaceOntology(EX, "v1", "2026-08-26T00:00:00Z",
          List.of(new SearchIndexStore.IndexedTerm(EX, iri("quoted"), label, false, null, false, 0)), Map.of());
      index.rebuildFullText();
      var routed = routing(index, "v1", 1);
      for (String pin : List.of("", ",\"version\":{\"id\":\"v1\"}")) {
        var constraints = VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\"" + pin + "}]}", ValueConstraints.class);
        assertEquals(List.of(iri("quoted")), ldIds(routed.integratedSearch(Optional.of("4\\\"-O-methyl"),
            constraints, 1, 50, UNUSED_API_KEY).getCollection()));
      }
      // This term exists only in the snapshot, proving the unpinned query really uses the index.
      assertEquals(0, routed.integratedSearch(Optional.of("Mammal"),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\"}]}", ValueConstraints.class),
          1, 50, UNUSED_API_KEY).getTotalCount());
    }
  }

  @Test
  public void quoteNormalizationPreservesIdentifiersAndOtherBackslashes() throws Exception {
    for (String identifier : List.of("http://ex/A+B%20\\\"C", "urn:ex:A+B%20\\\"C", "CHEBI:123\\\"4")) {
      assertEquals(identifier, SqliteTerminologyService.normalizeSearchText(identifier));
      store.addConcept(identifier, "Identifier label");
      assertTrue(ldIds(classSearch(identifier, 1, 50).getCollection()).contains(identifier));
    }
    for (String literal : List.of("a\\nb", "a\\tb", "a\\\\\"b", "A+B%20C")) {
      assertEquals(literal, SqliteTerminologyService.normalizeSearchText(literal));
    }
    assertEquals("4\"-O-methyl", SqliteTerminologyService.normalizeSearchText(" 4\\\"-O-methyl "));
  }

  /* Answering from the index rather than the snapshot: when it happens, and what it must preserve. */

  /** The same six concepts, in an index, so the two paths can be asked the same question. */
  private SearchIndexStore indexOf(String acronym, String versionId) throws Exception {
    SearchIndexStore index = SearchIndexStore.openInMemory();
    index.initSchema();
    index.replaceOntology(acronym, versionId, "2026-08-26T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm(acronym, iri("cat"), "Cat", false, null, false, 0),
            new SearchIndexStore.IndexedTerm(acronym, iri("dog"), "Dog", false, null, false, 0)),
        Map.of());
    index.rebuildFullText();
    return index;
  }

  private SqliteTerminologyService routing(SearchIndexStore index, String servedVersion, long above) {
    SqliteTerminologyService.SnapshotProvider provider = new SqliteTerminologyService.SnapshotProvider() {
      @Override
      public Optional<SnapshotStore> forOntology(@Nullable String ontology) {
        return EX.equals(ontology) ? Optional.of(store) : Optional.empty();
      }

      @Override
      public Optional<VersionTriple> currentVersion(String ontology) {
        return EX.equals(ontology) ? Optional.of(new VersionTriple(servedVersion, null, null))
            : Optional.empty();
      }
    };
    return new SqliteTerminologyService(provider, index, above);
  }

  @Test
  public void anOntologyLargeEnoughIsAnsweredFromTheIndex() throws Exception {
    // The index holds two of the six concepts, so which store answered is visible in the answer.
    try (SearchIndexStore index = indexOf(EX, "v1")) {
      SqliteTerminologyService routed = routing(index, "v1", 1);
      // Mammal is in the snapshot and not in the index, so an empty answer proves the index answered.
      PagedResults<SearchResult> mammal = routed.integratedSearch(Optional.of("Mammal"),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\"}],\"branches\":[],"
              + "\"valueSets\":[],\"classes\":[]}", ValueConstraints.class), 1, 50, UNUSED_API_KEY);
      assertEquals(0, mammal.getCollection().size(), "the index has no Mammal, and it answered");
      PagedResults<SearchResult> r = routed.integratedSearch(Optional.of("Cat"),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\"}],\"branches\":[],"
              + "\"valueSets\":[],\"classes\":[]}", ValueConstraints.class), 1, 50, UNUSED_API_KEY);
      assertEquals("Cat", r.getCollection().get(0).getPrefLabel());
    }
  }

  @Test
  public void anOntologyBelowTheSizeKeepsItsSnapshot() throws Exception {
    // Below the line the snapshot is quicker, so it must still be the one asked.
    try (SearchIndexStore index = indexOf(EX, "v1")) {
      SqliteTerminologyService routed = routing(index, "v1", 1_000_000);
      PagedResults<SearchResult> r = routed.integratedSearch(Optional.empty(),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\"}],\"branches\":[],"
              + "\"valueSets\":[],\"classes\":[]}", ValueConstraints.class), 1, 50, UNUSED_API_KEY);
      assertEquals(Integer.valueOf(6), r.getTotalCount(), "all six, so the snapshot answered");
    }
  }

  @Test
  public void indexedSearchRetainsTheNameThatMatched() throws Exception {
    try (SearchIndexStore index = indexOf(EX, "v1")) {
      index.replaceOntology(EX, "v1", "2026-08-26T00:00:00Z",
          List.of(new SearchIndexStore.IndexedTerm(EX, iri("cat"), "Cat", false, null, false, 0)),
          Map.of(iri("cat"), List.of(new SearchIndexStore.IndexedName("skos:altLabel", "en", "Feline"))));
      index.rebuildFullText();
      SearchResult result = routing(index, "v1", 1).integratedSearch(Optional.of("feline"),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\"}]}", ValueConstraints.class),
          1, 50, UNUSED_API_KEY).getCollection().get(0);
      assertEquals("Cat", result.getPrefLabel());
      assertEquals(List.of("Feline"), result.getMatchedSynonyms());
    }
  }

  @Test
  public void anIndexHoldingAnotherReleaseIsNotAsked() throws Exception {
    // A re-ingest can move the served version before the index catches up. Answering from the older
    // one would attribute terms to a release that did not produce them.
    try (SearchIndexStore index = indexOf(EX, "v1")) {
      SqliteTerminologyService routed = routing(index, "v2", 1);
      PagedResults<SearchResult> r = routed.integratedSearch(Optional.empty(),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\"}],\"branches\":[],"
              + "\"valueSets\":[],\"classes\":[]}", ValueConstraints.class), 1, 50, UNUSED_API_KEY);
      assertEquals(Integer.valueOf(6), r.getTotalCount(), "the snapshot answered, not the stale index");
    }
  }

  @Test
  public void aRequestNamingALanguageKeepsTheSnapshot() throws Exception {
    // The index keeps one label a term. Answering a lang request from it would return the default
    // label and say nothing about having done so, which is the multilingual path silently absent.
    try (SearchIndexStore index = indexOf(EX, "v1")) {
      SqliteTerminologyService routed = routing(index, "v1", 1);
      // Mammal is in the snapshot and not in the index, so finding it proves which store answered.
      PagedResults<SearchResult> r = routed.integratedSearch(Optional.of("Mammal"),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\"}],\"branches\":[],"
              + "\"valueSets\":[],\"classes\":[]}", ValueConstraints.class), 1, 50, UNUSED_API_KEY, "fr");
      assertEquals(1, r.getCollection().size(), "answered where the languages are");
      assertEquals("Mammal", r.getCollection().get(0).getPrefLabel());
    }
  }

  @Test
  public void aRoutedPageHoldsNoMoreThanItWasAskedFor() throws Exception {
    // The index pages by distinct label and returns every term carrying them, which is more rows
    // than a caller asked for and more than its own page count describes.
    try (SearchIndexStore index = indexOf(EX, "v1")) {
      SqliteTerminologyService routed = routing(index, "v1", 1);
      PagedResults<SearchResult> r = routed.integratedSearch(Optional.of("o"),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\"}],\"branches\":[],"
              + "\"valueSets\":[],\"classes\":[]}", ValueConstraints.class), 1, 1, UNUSED_API_KEY);
      assertTrue(r.getCollection().size() <= 1, "a page of one holds at most one");
    }
  }

  @Test
  public void aConstraintNamingAReleaseKeepsTheSnapshotAndOneNamingLatestDoesNot() throws Exception {
    // The index keeps one version an ontology, so only a constraint that takes whichever is current
    // may be answered from it. Naming the very release the index holds is still a pin, and a pin is
    // the snapshot's to answer. "latest", in any case, names no release at all.
    try (SearchIndexStore index = indexOf(EX, "v1")) {
      SqliteTerminologyService routed = routing(index, "v1", 1);
      // Mammal is in the snapshot and not in the index, so finding it proves which store answered.
      PagedResults<SearchResult> pinned = routed.integratedSearch(Optional.of("Mammal"),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\",\"version\":\"v1\"}]}",
              ValueConstraints.class), 1, 50, UNUSED_API_KEY);
      assertEquals(1, pinned.getCollection().size(), "a pinned release was answered from the index");
      for (String latest : new String[]{"latest", " LATEST "}) {
        PagedResults<SearchResult> current = routed.integratedSearch(Optional.of("Mammal"),
            VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\",\"version\":\"" + latest + "\"}]}",
                ValueConstraints.class), 1, 50, UNUSED_API_KEY);
        assertEquals(0, current.getCollection().size(), "'" + latest + "' was taken for a pin");
      }
    }
  }

  @Test
  public void integratedSearch_singleOntologyEmptyTextEnumerates() throws Exception {
    PagedResults<SearchResult> r = integrated(Optional.empty(),
        "{\"ontologies\":[{\"acronym\":\"EX\"}],\"branches\":[],\"valueSets\":[],\"classes\":[]}");
    assertEquals(Integer.valueOf(6), r.getTotalCount());
    assertEquals(6, r.getCollection().size());
  }

  @Test
  public void integratedSearch_singleOntologyWithTextSearches() throws Exception {
    PagedResults<SearchResult> r = integrated(Optional.of("a"), "{\"ontologies\":[{\"acronym\":\"EX\"}]}");
    assertEquals(List.of(iri("animal"), iri("cat"), iri("mammal")), ldIds(r.getCollection()));
  }

  @Test
  public void integratedSearch_singleBranchRestrictsToSubtree() throws Exception {
    // An is-a branch is the root and its descendants (mammal, cat, dog); "a" matches Cat and Mammal.
    PagedResults<SearchResult> r = integrated(Optional.of("a"),
        "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + iri("mammal") + "\"}]}");
    assertEquals(List.of(iri("cat"), iri("mammal")), ldIds(r.getCollection()));
    // descendant-of leaves the root out.
    PagedResults<SearchResult> below = integrated(Optional.of("a"),
        "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + iri("mammal") + "\",\"operator\":\"descendant-of\"}]}");
    assertEquals(List.of(iri("cat")), ldIds(below.getCollection()));
  }

  @Test
  public void integratedSearch_decodesPercentEncodedBranchUri() throws Exception {
    // Some ontologies (e.g. GDMT) store the branch root percent-encoded; it must be decoded to match.
    String encoded = java.net.URLEncoder.encode(iri("mammal"), java.nio.charset.StandardCharsets.UTF_8);
    PagedResults<SearchResult> r = integrated(Optional.of("a"),
        "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + encoded + "\"}]}");
    assertEquals(List.of(iri("cat"), iri("mammal")), ldIds(r.getCollection()));
  }

  @Test
  public void integratedSearch_enumeratedClassesFilteredAndSortedByLabel() throws Exception {
    String json = "{\"classes\":["
        + "{\"uri\":\"" + iri("zebra") + "\",\"prefLabel\":\"Zebra\",\"type\":\"OntologyClass\",\"source\":\"EX\"},"
        + "{\"uri\":\"" + iri("ant") + "\",\"prefLabel\":\"Ant\",\"type\":\"OntologyClass\",\"source\":\"EX\"}]}";
    assertEquals(List.of(iri("ant"), iri("zebra")), ldIds(integrated(Optional.empty(), json).getCollection()));
    assertEquals(List.of(iri("ant")), ldIds(integrated(Optional.of("ant"), json).getCollection()));
  }

  @Test
  public void enumeratedClassIdentifiersAreExactAndRankAheadOfLabelMatches() throws Exception {
    String target = iri("A+B%20c");
    String json = """
        {"classes":[
          {"uri":"http://ex/A+B%20c","prefLabel":"Zebra","type":"OntologyClass","source":"EX"},
          {"uri":"http://ex/other","prefLabel":"A http://ex/A+B%20c","type":"OntologyClass","source":"EX"}
        ]}""";
    List<String> ids = List.of(target, iri("other"));
    assertEquals(ids, ldIds(integrated(Optional.of(" " + target + " "), json).getCollection()));
    assertEquals(List.of(iri("other")), ldIds(integrated(Optional.of(iri("a+b%20c")), json).getCollection()));
    assertEquals(List.of(), ldIds(integrated(Optional.of(iri("A+B c")), json).getCollection()));
    var remoteOffers = org.metadatacenter.terms.util.Util.filterByQuery(target,
        integrated(Optional.empty(), json).getCollection());
    assertEquals(ids, ldIds(org.metadatacenter.terms.util.Util.sortByClosestMatch(target, remoteOffers)));
  }

  @Test
  public void integratedSearch_valueSetEnumeratesChildrenOfTheValueSetClass() throws Exception {
    // A value set's values are the children of the value-set class in its collection snapshot (EX
    // stands in as the collection here). mammal's children are cat and dog, sorted by preferred label.
    PagedResults<SearchResult> r = integrated(Optional.empty(),
        "{\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"" + iri("mammal") + "\"}]}");
    assertEquals(List.of(iri("cat"), iri("dog")), ldIds(r.getCollection()));
    // With a query, values are filtered by preferred-label substring.
    PagedResults<SearchResult> filtered = integrated(Optional.of("Cat"),
        "{\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"" + iri("mammal") + "\"}]}");
    assertEquals(List.of(iri("cat")), ldIds(filtered.getCollection()));
  }

  @Test
  public void valueSetSearchFindsAliasesButNeverOtherSetsOrNestedMembers() throws Exception {
    store.addLabels(List.of(
        new SnapshotStore.LabelRow(iri("cat"), "skos:altLabel", "", "335-67-1"),
        new SnapshotStore.LabelRow(iri("animal"), "skos:altLabel", "", "335-67-1"),
        new SnapshotStore.LabelRow(iri("dog"), "skos:altLabel", "", "PFOA")));
    String constraint = "{\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"" + iri("mammal") + "\"}]}";
    assertEquals(List.of(iri("cat")), ldIds(integrated(Optional.of("335-67-1"), constraint).getCollection()));
    assertEquals(List.of(iri("dog")), ldIds(integrated(Optional.of("PFOA"), constraint).getCollection()));
    String parentSet = "{\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"" + iri("thing") + "\"}]}";
    assertTrue(integrated(Optional.of("PFOA"), parentSet).getCollection().isEmpty());
  }

  @Test
  public void everySnapshotConstraintRetainsAliasEvidenceWithoutChangingThePreferredLabel() throws Exception {
    store.addLabels(List.of(
        new SnapshotStore.LabelRow(iri("cat"), "skos:altLabel", "en", "Feline"),
        new SnapshotStore.LabelRow(iri("cat"), "skos:altLabel", "", "335-67-1"),
        new SnapshotStore.LabelRow(iri("cat"), "skos:altLabel", "", "DTXSID8031865"),
        new SnapshotStore.LabelRow(iri("dog"), "skos:altLabel", "", "Canine")));
    for (String constraint : List.of(
        "{\"ontologies\":[{\"acronym\":\"EX\"}]}",
        "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"http://ex/mammal\"}]}",
        "{\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"http://ex/mammal\",\"version\":\"v1\"}]}",
        "{\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"http://ex/mammal\"},"
            + "{\"vsCollection\":\"EX\",\"uri\":\"http://ex/pet\"}]}")) {
      for (String alias : List.of("Feline", "335-67-1", "DTXSID8031865")) {
        List<SearchResult> results = integrated(Optional.of(alias.toLowerCase(java.util.Locale.ROOT)),
            constraint).getCollection();
        assertEquals(1, results.size(), constraint);
        assertEquals("Cat", results.get(0).getPrefLabel());
        assertEquals(List.of(alias), results.get(0).getMatchedSynonyms());
      }
    }
  }

  @Test
  public void integratedSearch_ontologyServedAtPinnedVersion() throws Exception {
    // A provider with two versions of EX: latest has 6 concepts, "v-old" has only mammal. The
    // constraint's version selects which the enumeration serves — reproducible regardless of latest.
    SnapshotStore old = SnapshotStore.openInMemory();
    old.initSchema();
    old.addConcept(iri("mammal"), "Mammal");
    old.materialize();
    try {
      SqliteTerminologyService.SnapshotProvider versioned = new SqliteTerminologyService.SnapshotProvider() {
        @Override
        public Optional<SnapshotStore> forOntology(@Nullable String o) {
          return EX.equals(o) ? Optional.of(store) : Optional.empty();
        }

        @Override
        public Optional<SnapshotStore> forOntology(@Nullable String o, @Nullable String v) {
          if (!EX.equals(o)) {
            return Optional.empty();
          }
          return "v-old".equals(v) ? Optional.of(old) : Optional.of(store);
        }
      };
      SqliteTerminologyService svc = new SqliteTerminologyService(versioned);
      assertEquals(Integer.valueOf(6), svc.integratedSearch(Optional.empty(),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\"}]}", ValueConstraints.class),
          1, 50, UNUSED_API_KEY).getTotalCount());
      assertEquals(Integer.valueOf(1), svc.integratedSearch(Optional.empty(),
          VC_MAPPER.readValue("{\"ontologies\":[{\"acronym\":\"EX\",\"version\":\"v-old\"}]}", ValueConstraints.class),
          1, 50, UNUSED_API_KEY).getTotalCount());
    } finally {
      old.close();
    }
  }

  @Test
  public void integratedSearch_valueSetFromUnavailableCollectionThrows() {
    // A collection not served locally throws, so the router falls back to BioPortal.
    assertThrows(UnsupportedOperationException.class,
        () -> integrated(Optional.empty(), "{\"valueSets\":[{\"vsCollection\":\"MISSING\",\"uri\":\"x\"}]}"));
  }

  @Test
  public void integratedSearch_singleBranchReachesNoDeeperThanItsDepth() throws Exception {
    // thing's direct subtypes are animal and pet; mammal, cat and dog lie deeper. is-a adds thing itself.
    PagedResults<SearchResult> shallow = integrated(Optional.empty(),
        "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + iri("thing") + "\",\"maxDepth\":1}]}");
    assertEquals(List.of(iri("animal"), iri("pet"), iri("thing")),
        ldIds(shallow.getCollection()).stream().sorted().toList());
    PagedResults<SearchResult> every = integrated(Optional.empty(),
        "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + iri("thing") + "\",\"maxDepth\":0}]}");
    assertEquals(Integer.valueOf(6), every.getTotalCount());
  }

  @Test
  public void integratedSearch_mixedConstraintsAreTheUnionOfTheirParts() throws Exception {
    // A depth-1 is-a branch at mammal (mammal, cat, dog), a value set under pet (dog) and an enumerated
    // class (Zebra). Dog is reached twice and offered once; the whole is ordered by label for a browse.
    String json = "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + iri("mammal") + "\",\"maxDepth\":1}],"
        + "\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"" + iri("pet") + "\"}],"
        + "\"classes\":[{\"uri\":\"" + iri("zebra") + "\",\"prefLabel\":\"Zebra\",\"type\":\"OntologyClass\","
        + "\"source\":\"EX\"}]}";
    PagedResults<SearchResult> browse = integrated(Optional.empty(), json);
    assertEquals(List.of(iri("cat"), iri("dog"), iri("mammal"), iri("zebra")), ldIds(browse.getCollection()));
    assertEquals(Integer.valueOf(4), browse.getTotalCount());
    assertEquals(List.of(iri("dog")), ldIds(integrated(Optional.of("do"), json).getCollection()));
  }

  @Test
  public void integratedSearch_mixedConstraintsHonourADepthAcrossParts() throws Exception {
    // thing at depth 1 offers thing, animal and pet, and the class part adds cat, three levels down. A
    // depth limits what its own branch contributes, never what another part allows.
    String json = "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + iri("thing") + "\",\"maxDepth\":1}],"
        + "\"classes\":[{\"uri\":\"" + iri("cat") + "\",\"prefLabel\":\"Cat\",\"type\":\"OntologyClass\","
        + "\"source\":\"EX\"}]}";
    assertEquals(List.of(iri("animal"), iri("cat"), iri("pet"), iri("thing")),
        ldIds(integrated(Optional.empty(), json).getCollection()));
    assertEquals(List.of(iri("cat")), ldIds(integrated(Optional.of(iri("cat")), json).getCollection()));
  }

  @Test
  public void integratedSearch_multiOntologyNotServedLocally() {
    assertThrows(UnsupportedOperationException.class,
        () -> integrated(Optional.of("x"), "{\"ontologies\":[{\"acronym\":\"EX\"},{\"acronym\":\"OTHER\"}]}"));
  }

  /* Paging by page number, which every local read serves to the offset paging above it. */

  @Test
  public void searchPagesOfTwoHoldTwoAndTheLastPageSaysItIsTheLast() throws Exception {
    PagedResults<SearchResult> p1 = classSearch("a", 1, 2);
    assertEquals(List.of(iri("animal"), iri("cat")), ldIds(p1.getCollection()));
    assertEquals(Integer.valueOf(3), p1.getTotalCount());
    assertTrue(p1.hasNextPage());

    PagedResults<SearchResult> p2 = classSearch("a", 2, 2);
    assertEquals(List.of(iri("mammal")), ldIds(p2.getCollection()));
    assertFalse(p2.hasNextPage());
  }

  @Test
  public void aSearchWithNoPageSizeIsOnePageOfEveryMatch() throws Exception {
    PagedResults<SearchResult> all = classSearch("a", 1, 0);
    assertEquals(List.of(iri("animal"), iri("cat"), iri("mammal")), ldIds(all.getCollection()));
    assertFalse(all.hasNextPage());
  }

  @Test
  public void descendantPagesOfTwoHoldTwoAndTheLastPageSaysItIsTheLast() throws Exception {
    // thing has five descendants: animal, cat, dog, mammal, pet.
    PagedResults<OntologyClass> p1 = service.getClassDescendants(iri("thing"), EX, 1, 2, UNUSED_API_KEY);
    PagedResults<OntologyClass> p2 = service.getClassDescendants(iri("thing"), EX, 2, 2, UNUSED_API_KEY);
    PagedResults<OntologyClass> p3 = service.getClassDescendants(iri("thing"), EX, 3, 2, UNUSED_API_KEY);
    assertEquals(Integer.valueOf(5), p1.getTotalCount());
    assertEquals(2, p1.getCollection().size());
    assertEquals(2, p2.getCollection().size());
    assertEquals(1, p3.getCollection().size());
    assertTrue(p1.hasNextPage());
    assertTrue(p2.hasNextPage());
    assertFalse(p3.hasNextPage());
    List<String> walked = new java.util.ArrayList<>();
    for (PagedResults<OntologyClass> page : List.of(p1, p2, p3)) {
      walked.addAll(ids(page.getCollection()));
    }
    assertEquals(List.of("animal", "cat", "dog", "mammal", "pet"), walked.stream().sorted().toList());
    assertEquals(5, Set.copyOf(walked).size(), "each descendant is on exactly one page");
  }

  @Test
  public void descendantsWithNoPageSizeAreOnePageOfAll() throws Exception {
    PagedResults<OntologyClass> all = service.getClassDescendants(iri("thing"), EX, 1, 0, UNUSED_API_KEY);
    assertEquals(5, all.getCollection().size());
    assertFalse(all.hasNextPage());
  }

  @Test
  public void enumeratedClassPagesOfTwoHoldTwoAndTheLastPageSaysItIsTheLast() throws Exception {
    String json = "{\"classes\":["
        + "{\"uri\":\"" + iri("c") + "\",\"prefLabel\":\"Cobra\",\"type\":\"OntologyClass\",\"source\":\"EX\"},"
        + "{\"uri\":\"" + iri("b") + "\",\"prefLabel\":\"Boa\",\"type\":\"OntologyClass\",\"source\":\"EX\"},"
        + "{\"uri\":\"" + iri("a") + "\",\"prefLabel\":\"Adder\",\"type\":\"OntologyClass\",\"source\":\"EX\"}]}";
    ValueConstraints constraints = VC_MAPPER.readValue(json, ValueConstraints.class);
    PagedResults<SearchResult> p1 = service.integratedSearch(Optional.empty(), constraints, 1, 2, UNUSED_API_KEY);
    PagedResults<SearchResult> p2 = service.integratedSearch(Optional.empty(), constraints, 2, 2, UNUSED_API_KEY);
    assertEquals(List.of(iri("a"), iri("b")), ldIds(p1.getCollection()));
    assertTrue(p1.hasNextPage());
    assertEquals(List.of(iri("c")), ldIds(p2.getCollection()));
    assertFalse(p2.hasNextPage());
    assertEquals(Integer.valueOf(3), p2.getTotalCount());
  }

  @Test
  public void valueSetValuesAreOrderedByLabelIgnoringCase() throws Exception {
    store.addConcept(iri("zz-aardvark"), "aardvark");
    store.addEdge(iri("zz-aardvark"), iri("mammal"), "rdfs:subClassOf");
    store.materialize();
    PagedResults<SearchResult> values = integrated(Optional.empty(),
        "{\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"" + iri("mammal") + "\"}]}");
    assertEquals(List.of(iri("zz-aardvark"), iri("cat"), iri("dog")), ldIds(values.getCollection()));
  }

  @Test
  public void aValueSetCollectionNamedByItsRegistryUrlIsReadFromTheSnapshotOfItsAcronym() throws Exception {
    PagedResults<SearchResult> values = integrated(Optional.empty(),
        "{\"valueSets\":[{\"vsCollection\":\"http://data.bioontology.org/ontologies/EX\",\"uri\":\""
            + iri("mammal") + "\"}]}");
    assertEquals(List.of(iri("cat"), iri("dog")), ldIds(values.getCollection()));
  }

  @Test
  public void anUnservedOntologyAtLatestOrBlankFallsBackRatherThanFailingAsAPin() {
    for (String version : List.of("\"latest\"", "\"LATEST\"")) {
      String json = "{\"ontologies\":[{\"acronym\":\"NOPE\",\"version\":" + version + "}]}";
      RuntimeException refused = assertThrows(RuntimeException.class, () -> integrated(Optional.empty(), json));
      assertTrue(refused instanceof UnsupportedOperationException,
          "an unpinned request may fall back to the remote service: " + version + " gave " + refused);
    }
    RuntimeException pinned = assertThrows(RuntimeException.class, () -> integrated(Optional.empty(),
        "{\"ontologies\":[{\"acronym\":\"NOPE\",\"version\":{\"id\":\"abc\"}}]}"));
    assertTrue(pinned instanceof PinnedVersionUnavailableException, "a pin fails loud: " + pinned);
  }

  @Test
  public void classDetailListsSynonymsOnlyWhereTheConceptHasThem() throws Exception {
    store.addLabels(List.of(new SnapshotStore.LabelRow(iri("cat"), "skos:altLabel", "en", "Feline")));
    assertEquals(List.of("Feline"), requireNonNull(service.findClass(iri("cat"), EX, UNUSED_API_KEY)).getSynonyms());
    assertNull(requireNonNull(service.findClass(iri("dog"), EX, UNUSED_API_KEY)).getSynonyms());
  }

  /** Three cats, so a page of two from the index has a page after it. */
  private SearchIndexStore catIndex() throws Exception {
    SearchIndexStore index = SearchIndexStore.openInMemory();
    index.initSchema();
    index.replaceOntology(EX, "v1", "2026-08-26T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm(EX, iri("cat"), "Cat", false, null, false, 0),
            new SearchIndexStore.IndexedTerm(EX, iri("catfish"), "Cat fish", false, null, false, 0),
            new SearchIndexStore.IndexedTerm(EX, iri("cattoy"), "Cat toy", false, null, false, 0)),
        Map.of());
    index.rebuildFullText();
    return index;
  }

  private static final String WHOLE_EX = "{\"ontologies\":[{\"acronym\":\"EX\"}],\"branches\":[],"
      + "\"valueSets\":[],\"classes\":[]}";

  @Test
  public void anOntologyExactlyAtTheRoutingSizeIsAnsweredFromTheIndex() throws Exception {
    try (SearchIndexStore index = indexOf(EX, "v1")) {
      SqliteTerminologyService routed = routing(index, "v1", 2);
      PagedResults<SearchResult> mammal = routed.integratedSearch(Optional.of("Mammal"),
          VC_MAPPER.readValue(WHOLE_EX, ValueConstraints.class), 1, 50, UNUSED_API_KEY);
      assertEquals(0, mammal.getCollection().size(), "the index holds two terms, and it answered");
    }
  }

  @Test
  public void indexPagesHoldWhatWasAskedForAndTheLastPageSaysItIsTheLast() throws Exception {
    try (SearchIndexStore index = catIndex()) {
      SqliteTerminologyService routed = routing(index, "v1", 1);
      ValueConstraints constraints = VC_MAPPER.readValue(WHOLE_EX, ValueConstraints.class);
      PagedResults<SearchResult> p1 = routed.integratedSearch(Optional.of("cat"), constraints, 1, 2, UNUSED_API_KEY);
      PagedResults<SearchResult> p2 = routed.integratedSearch(Optional.of("cat"), constraints, 2, 2, UNUSED_API_KEY);
      assertEquals(2, p1.getCollection().size());
      assertTrue(p1.hasNextPage());
      assertEquals(Integer.valueOf(3), p1.getTotalCount());
      assertEquals(1, p2.getCollection().size());
      assertFalse(p2.hasNextPage());
      assertEquals(List.of(), p1.getCollection().get(0).getMatchedSynonyms(),
          "a term found by its own label reports no synonym");
      PagedResults<SearchResult> none = routed.integratedSearch(Optional.of("zebra"), constraints, 1, 2, UNUSED_API_KEY);
      assertEquals(Integer.valueOf(0), none.getTotalCount());
      assertFalse(none.hasNextPage());
    }
  }

  @Test
  void entryExclusionsAreAppliedBeforePaginationAndBeforeMergingSources() throws Exception {
    String set = "\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"http://ex/mammal\","
        + "\"exclusions\":[\"http://ex/cat\"]}]";
    String ontology = "\"ontologies\":[{\"acronym\":\"EX\",\"exclusions\":[\"http://ex/dog\"]}]";
    var query = VC_MAPPER.readValue("{" + set + "}", ValueConstraints.class);
    var first = service.integratedRetrieve(query, 1, 1, UNUSED_API_KEY);
    assertEquals(1, first.requireTotalCount());
    assertEquals(List.of(iri("dog")), ldIds(first.getCollection()));
    assertFalse(first.hasNextPage());
    assertEquals(0, integrated(Optional.of("cat"), "{" + set + "}").requireTotalCount());
    assertEquals(0, integrated(Optional.of("dog"), "{" + ontology + "}").requireTotalCount());
    assertEquals(5, service.integratedRetrieve(VC_MAPPER.readValue("{" + ontology + "}", ValueConstraints.class),
        1, 1, UNUSED_API_KEY).requireTotalCount());
    var both = integrated(Optional.empty(), "{" + set + "," + ontology + "}");
    assertEquals(6, both.requireTotalCount());
    assertTrue(ldIds(both.getCollection()).containsAll(List.of(iri("cat"), iri("dog"))));
  }
}
