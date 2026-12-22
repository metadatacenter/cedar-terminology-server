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
import org.metadatacenter.terms.search.SearchResponse.OntologyHit;
import org.metadatacenter.terms.search.SearchResponse.SourceBlock;
import org.metadatacenter.terms.search.SearchResponse.TypeResults;
import org.metadatacenter.terms.search.SearchResponse.ValueSetHit;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Version-aware search over a catalog holding two versions of an ontology and one value-set
 * collection.
 *
 * The fixture is deliberately small enough to assert exact results: what a source block says about
 * the version that answered is as much the subject of these tests as the hits are.
 */
public class VersionAwareSearchServiceTest {

  private static final String BASE = "http://ex/";
  private static final String VS = "http://vs/";

  @Test
  public void snapshotsWithoutLinkMetadataRemainSearchableWithoutGuessedLinks() throws Exception {
    var response = service.search(request("cat", List.of("class"),
        List.of(new SourceSelector("bioportal", "EX", new VersionSelector("hash-v1")))));
    assertEquals(SourceBlock.SERVED_LOCAL, response.sources().get(0).served());
    assertEquals("hash-v1", requireNonNull(response.sources().get(0).version()).id());
    assertNull(response.sources().get(0).links());
    assertEquals(1, requireNonNull(response.results().get("class")).totalCount());
    assertNull(assertInstanceOf(ClassHit.class, response.results().get("class").collection().get(0)).links());
  }

  @Test
  public void reviewedCurrentDistributionsNeverDiscloseOrAcceptPrivateReleaseIds() throws Exception {
    String system = "bioportal-current";
    var path = catalog.resolveVersion("EX", "hash-v1").orElseThrow().filePath();
    for (String name : List.of("GAZ", "HHEARVS", "EX")) {
      catalog.upsertOntology(new CatalogStore.OntologyInfo(system, name, name, null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("private-" + name, name, null, null, "2026-12-01", "OWL",
          "subsumption", 6, 4, path, "f1", "open", system));
      catalog.setTag(system, name, CatalogStore.TAG_LATEST, "private-" + name);
    }
    try (var held = new CatalogSnapshotProvider(catalog,
        Set.of("bioportal-current:GAZ", "bioportal-current:HHEARVS", "bioportal-current:EX", "EX"))) {
      var search = new VersionAwareSearchService(held, null);
      assertFalse(held.serves(system, "EX"));
      assertTrue(held.currentVersion(system, "GAZ").isEmpty());
      assertTrue(held.versions(system, "GAZ").isEmpty());
      assertTrue(held.forOntology(system, "GAZ", "private-GAZ").isEmpty());
      for (String name : List.of("GAZ", "HHEARVS")) {
        for (String sys : List.of(system, "bioportal")) {
          var response = search.search(request("cat", List.of("class"), List.of(new SourceSelector(sys, name, null))));
          var block = response.sources().get(0);
          assertEquals("unversioned", block.mode());
          assertEquals(system, block.sourceSystem());
          assertFalse(block.pinnable());
          assertNull(block.version());
          assertNull(block.sourceIri());
          assertEquals(1, requireNonNull(response.results().get("class")).totalCount());
          assertFalse(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(response).contains("private-"));
          var pinned = search.search(request("cat", List.of("class"),
              List.of(new SourceSelector(sys, name, new VersionSelector("private-" + name)))));
          assertEquals(SourceBlock.SERVED_UNAVAILABLE, pinned.sources().get(0).served());
        }
      }
    }
  }

  @Test
  public void existingAlternativeAuthoritySelectorsKeepTheirResolutionBehavior() throws Exception {
    // A BioPortal-only EX must NOT silently answer an agroportal request.
    var wrongAuthority = service.search(request("cat", List.of("class"),
        List.of(new SourceSelector("agroportal", "EX", new VersionSelector("hash-v1")))));
    assertEquals(SourceBlock.SERVED_UNAVAILABLE, wrongAuthority.sources().get(0).served());

    // Registering agroportal:EX alongside bioportal:EX serves each authority independently.
    var v1Path = catalog.resolveVersion("EX", "hash-v1").orElseThrow().filePath();
    catalog.upsertOntology(new CatalogStore.OntologyInfo("agroportal", "EX", "Agro Example Ontology", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-v1", "EX", "1.0", "2025-01-01",
        "2025-01-02T00:00:00Z", "OWL", "subsumption", 6, 4, v1Path, "f1", "open", "agroportal"));
    catalog.setTag("agroportal", "EX", CatalogStore.TAG_LATEST, "hash-v1");
    catalog.setOntologyIri("agroportal", "EX", "http://agro.ex", BASE);
    try (var agroProvider = new CatalogSnapshotProvider(catalog, Set.of("EX", "agroportal:EX", "VSC"));
         var agroIndex = SearchIndexStore.openInMemory()) {
      agroIndex.initSchema();
      agroIndex.replaceOntology(org.metadatacenter.terms.store.SourceKey.of("agroportal", "EX"), "hash-v1", "now",
          List.of(new SearchIndexStore.IndexedTerm("EX", BASE + "mammal", "Mammal", false, null, true, 2,
              null, null, null, null, "agroportal")), java.util.Map.of());
      var agroService = new VersionAwareSearchService(agroProvider, agroIndex);
      var response = agroService.search(request("cat", List.of("class"),
          List.of(new SourceSelector("agroportal", "EX", new VersionSelector("hash-v1")))));
      assertEquals(SourceBlock.SERVED_LOCAL, response.sources().get(0).served());
      assertEquals("agroportal", response.sources().get(0).sourceSystem());
      assertEquals(null, response.sources().get(0).links());
      assertEquals(1, requireNonNull(response.results().get("class")).totalCount());
      var scoped = agroService.search(request(BASE + "mammal", List.of("class", "branch"),
          List.of(new SourceSelector("agroportal", "EX", null))));
      assertEquals("agroportal", scoped.sources().get(0).sourceSystem());
      for (var page : scoped.results().values()) {
        assertEquals("agroportal", page.collection().get(0).sourceSystem());
      }
    }
  }

  @Test
  public void epaCollectionsKeepTheirOwnSourceIdentityInDiscoverySelectionAndHierarchy() throws Exception {
    var old = catalog.resolveVersion("VSC", "hash-vs1").orElseThrow();
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-epa", "VSC", null, "2026-10-27",
        "2026-10-27T00:00:00Z", "EPA-PFAS-JSON", "membership", 4, 3, old.filePath(), "epa-raw", "public"));
    catalog.setTag("VSC", CatalogStore.TAG_LATEST, "hash-epa");
    catalog.setSnapshotBackend("hash-epa", "VSC", "epa");
    try (var store = SnapshotStore.openFile(requireNonNull(old.filePath()))) {
      store.setMeta(org.metadatacenter.terms.store.SourcePresentation.META_KEY,
          "{\"sourceSystem\":\"epa\",\"authorityLabel\":\"EPA\",\"links\":{},\"resourceLinks\":{}}");
    }
    var response = withIndex().search(request("analyte", List.of("valueSet"), List.of()));
    List<ValueSetHit> sets = hits(response, "valueSet");
    assertEquals("epa", sets.get(0).sourceSystem());
    var scoped = service.search(request("protein", List.of("valueSet"),
        List.of(new SourceSelector("epa", "VSC", new VersionSelector("hash-epa")))));
    assertEquals("epa", scoped.sources().get(0).sourceSystem());
    assertEquals("epa", scoped.sources().get(0).authority());
    assertEquals("hash-epa", requireNonNull(scoped.sources().get(0).version()).id());
    var tree = assertInstanceOf(HierarchyLookup.Found.class, service.hierarchy("VSC", VS + "analyte-class", "hash-epa", 0));
    assertEquals("epa", tree.hierarchy().sourceSystem());
    var wrong = withIndex().search(request("analyte", List.of("valueSet"), List.of(new SourceSelector("bioportal", "VSC", null))));
    assertEquals(SourceBlock.SERVED_UNAVAILABLE, wrong.sources().get(0).served());
  }

  private Path tempDir;
  private CatalogStore catalog;
  private CatalogSnapshotProvider provider;
  private VersionAwareSearchService service;

  @BeforeEach
  public void setUp() throws Exception {
    tempDir = Files.createTempDirectory("version-aware-search-test");

    // v1: a small mammal tree. "Cat" carries a French label and a synonym, so a search can be shown
    // reaching a concept through a name that is not the one displayed.
    Path v1 = tempDir.resolve("EX_v1.sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(v1.toString())) {
      store.initSchema();
      store.addConcept(BASE + "thing", "Thing");
      store.addConcept(BASE + "animal", "Animal");
      store.addConcept(BASE + "mammal", "Mammal");
      store.addConcept(BASE + "cat", "Cat");
      store.addConcept(BASE + "dog", "Dog");
      store.addConcept(BASE + "hound", "Hound", true, BASE + "dog");
      store.addEdge(BASE + "animal", BASE + "thing", "rdfs:subClassOf");
      store.addEdge(BASE + "mammal", BASE + "animal", "rdfs:subClassOf");
      store.addEdge(BASE + "cat", BASE + "mammal", "rdfs:subClassOf");
      store.addEdge(BASE + "dog", BASE + "mammal", "rdfs:subClassOf");
      store.addLabels(List.of(
          new SnapshotStore.LabelRow(BASE + "cat", "rdfs:label", "fr", "chat domestique"),
          new SnapshotStore.LabelRow(BASE + "cat", "oboInOwl:hasExactSynonym", "en", "housecat")));
      store.addDefinitions(List.of(
          new SnapshotStore.DefinitionRow(BASE + "mammal", "IAO:0000115", "en", "A warm-blooded animal."),
          new SnapshotStore.DefinitionRow(BASE + "cat", "IAO:0000115", "en", "A small domesticated feline.")));
      store.materialize();
    }

    // v2 adds a wolf under mammal, so the two versions answer the same query differently.
    Path v2 = tempDir.resolve("EX_v2.sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(v2.toString())) {
      store.initSchema();
      store.addConcept(BASE + "thing", "Thing");
      store.addConcept(BASE + "animal", "Animal");
      store.addConcept(BASE + "mammal", "Mammal");
      store.addConcept(BASE + "cat", "Cat");
      store.addConcept(BASE + "dog", "Dog");
      store.addConcept(BASE + "wolf", "Wolf");
      store.addEdge(BASE + "animal", BASE + "thing", "rdfs:subClassOf");
      store.addEdge(BASE + "mammal", BASE + "animal", "rdfs:subClassOf");
      store.addEdge(BASE + "cat", BASE + "mammal", "rdfs:subClassOf");
      store.addEdge(BASE + "dog", BASE + "mammal", "rdfs:subClassOf");
      store.addEdge(BASE + "wolf", BASE + "mammal", "rdfs:subClassOf");
      store.materialize();
    }

    // A value-set collection: one value set with three values beneath it.
    Path vs = tempDir.resolve("VSC_v1.sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(vs.toString())) {
      store.initSchema();
      store.addConcept(VS + "analyte-class", "Analyte class");
      store.addConcept(VS + "protein", "Protein");
      store.addConcept(VS + "lipid", "Lipid");
      store.addConcept(VS + "nucleic-acid", "Nucleic acid");
      store.addEdge(VS + "protein", VS + "analyte-class", "skos:broader");
      store.addEdge(VS + "lipid", VS + "analyte-class", "skos:broader");
      store.addEdge(VS + "nucleic-acid", VS + "analyte-class", "skos:broader");
      store.materialize();
    }

    catalog = CatalogStore.openFile(tempDir.resolve("catalog.sqlite").toString());
    catalog.initSchema();
    catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example Mammal Ontology", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-v1", "EX", "1.0", "2025-01-01",
        "2025-01-02T00:00:00Z", "OWL", "subsumption", 6, 4, v1.toString(), "f1", "open"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-v2", "EX", "2.0", "2025-06-01",
        "2025-06-02T00:00:00Z", "OWL", "subsumption", 6, 5, v2.toString(), "f2", "open"));
    catalog.setTag("EX", CatalogStore.TAG_LATEST, "hash-v2");
    catalog.setOntologyIri("EX", "http://ex", BASE);

    catalog.upsertOntology(new CatalogStore.OntologyInfo("VSC", "Example Value Sets", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-vs1", "VSC", "1.0", "2025-03-01",
        "2025-03-02T00:00:00Z", "OWL", "subsumption", 4, 3, vs.toString(), "f3", "open"));
    catalog.setTag("VSC", CatalogStore.TAG_LATEST, "hash-vs1");
    catalog.setOntologyKind("VSC", CatalogStore.KIND_VALUE_SET_COLLECTION);

    // NOTSERVED is in the catalog but not the allowlist; UNKNOWN is in neither.
    catalog.upsertOntology(new CatalogStore.OntologyInfo("NOTSERVED", "Absent Ontology", null, "OWL"));

    Path other = tempDir.resolve("OTHER.sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(other.toString())) {
      store.initSchema();
      store.addConcept("http://other/cat", "Cat");
      store.materialize();
    }
    catalog.upsertOntology(new CatalogStore.OntologyInfo("OTHER", "Other Ontology", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-o1", "OTHER", "1.0", "2025-03-01",
        "2025-03-02T00:00:00Z", "OWL", "subsumption", 1, 0, other.toString(), "other", "open"));
    catalog.setTag("OTHER", CatalogStore.TAG_LATEST, "hash-o1");

    provider = new CatalogSnapshotProvider(catalog, Set.of("EX", "VSC", "OTHER"));
    service = new VersionAwareSearchService(provider);
  }

  @AfterEach
  public void tearDown() throws Exception {
    provider.close();
    if (tempDir != null) {
      try (var paths = Files.walk(tempDir)) {
        paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static SearchRequest request(String query, List<String> types, List<SourceSelector> sources) {
    return new SearchRequest(query, types, sources, null);
  }

  private static SourceSelector ex(@Nullable String versionId) {
    return new SourceSelector(null, "EX", versionId == null ? null : new VersionSelector(versionId));
  }

  @SuppressWarnings("unchecked")
  private static <T> List<T> hits(SearchResponse response, String type) {
    return (List<T>) requireNonNull(response.results().get(type)).collection();
  }

  @Test
  public void latestAnswersUnlessAVersionIsPinned() throws Exception {
    SearchResponse latest = service.search(request("wolf", List.of("class"), List.of(ex(null))));
    assertEquals(1, requireNonNull(latest.results().get("class")).totalCount(), "v2 is latest and holds the wolf");

    SearchResponse pinned = service.search(request("wolf", List.of("class"), List.of(ex("hash-v1"))));
    assertEquals(0, requireNonNull(pinned.results().get("class")).totalCount(), "v1 predates the wolf");

    // The point of the endpoint: searching latest while pinning v1 would offer a term the pinned
    // version does not contain.
    assertEquals("hash-v1", requireNonNull(pinned.sources().get(0).version()).id());
    assertEquals("hash-v2", requireNonNull(latest.sources().get(0).version()).id());
  }

  @Test
  public void aServedSourceReportsTheSnapshotThatAnswered() throws Exception {
    SearchResponse response = service.search(request("cat", List.of("class"), List.of(ex(null))));
    SourceBlock block = response.sources().get(0);
    assertEquals("bioportal", block.sourceSystem(), "an absent sourceSystem means BioPortal");
    assertEquals("EX", block.sourceAcronym());
    assertEquals("Example Mammal Ontology", block.sourceName());
    assertEquals("http://ex", block.sourceIri());
    assertEquals(SourceBlock.SERVED_LOCAL, block.served());
    assertTrue(block.pinnable());
    assertEquals("hash-v2", requireNonNull(block.version()).id());
    assertEquals("2.0", block.version().declaredVersion());
    assertNull(block.reason());
  }

  @Test
  public void aPinThatTheStoreDoesNotHoldIsReportedWithoutFailingTheSearch() throws Exception {
    SearchResponse response = service.search(request("cat", List.of("class"),
        List.of(ex("hash-v1"), new SourceSelector(null, "VSC", new VersionSelector("no-such-hash")))));

    SourceBlock missing = response.sources().get(1);
    assertEquals(SourceBlock.SERVED_UNAVAILABLE, missing.served());
    assertFalse(missing.pinnable());
    assertEquals(SourceBlock.REASON_VERSION_NOT_HELD, missing.reason());
    assertEquals("no-such-hash", requireNonNull(missing.requestedVersion()).id());
    // The other source still answered: a search across sources has a partial answer worth returning.
    assertEquals(1, requireNonNull(response.results().get("class")).totalCount());
  }

  @Test
  public void aSourceMayBeNamedOnlyOnce() {
    // Two versions of one acronym would leave every hit from it unable to say which it came from,
    // because a hit carries the addressing pair and no version of its own.
    assertThrows(VersionAwareSearchService.BadSearchRequestException.class,
        () -> service.search(request("cat", List.of("class"),
            List.of(ex("hash-v1"), ex("hash-v2")))));
  }

  @Test
  public void anUnservedSourceIsReportedRatherThanSilentlyOmitted() throws Exception {
    SearchResponse response = service.search(request("cat", List.of("class"),
        List.of(ex(null), new SourceSelector(null, "NOTSERVED", null),
            new SourceSelector("agroportal", "UNKNOWN", null))));

    assertEquals(SourceBlock.REASON_SOURCE_NOT_SERVED, response.sources().get(1).reason());
    assertEquals(SourceBlock.REASON_SOURCE_UNKNOWN, response.sources().get(2).reason());
    // Never proxied to BioPortal, whatever the system: the results say nothing about these two, which
    // is exactly why they appear.
    assertEquals(SourceBlock.SERVED_UNAVAILABLE, response.sources().get(2).served());
    assertEquals("agroportal", response.sources().get(2).sourceSystem());
  }

  @Test
  public void aHitFoundThroughAnotherNameSaysWhatMatched() throws Exception {
    SearchResponse response = service.search(new SearchRequest("chat", List.of("class"),
        List.of(ex("hash-v1")), null));

    List<ClassHit> hits = hits(response, "class");
    assertEquals(1, hits.size());
    ClassHit cat = hits.get(0);
    assertEquals("Cat", cat.termLabel(), "the served label, not the one that matched");
    assertEquals(SearchResponse.MATCH_SYNONYM, cat.matchType());
    assertEquals("chat domestique", requireNonNull(cat.matchedLabels()).get(0).label());
    assertEquals("fr", cat.matchedLabels().get(0).language());
  }

  @Test
  public void aHitOnTheLabelItselfNeedsNoExplanation() throws Exception {
    List<ClassHit> hits = hits(service.search(request("Cat", List.of("class"), List.of(ex("hash-v1")))), "class");
    assertEquals(SearchResponse.MATCH_TERM_LABEL, hits.get(0).matchType());
    assertNull(hits.get(0).matchedLabels());
  }

  @Test
  public void langChoosesTheLabelShown() throws Exception {
    SearchResponse response = service.search(new SearchRequest("cat", List.of("class"),
        List.of(ex("hash-v1")), "fr"));
    assertEquals("chat domestique", ((ClassHit) requireNonNull(response.results().get("class")).collection().get(0)).termLabel());
  }

  @Test
  public void anObsoleteTermIsShownMarkedAndDemoted() throws Exception {
    // "hound" is obsolete and replaced by "dog"; both match "ound"/"og" poorly, so query them together.
    List<ClassHit> hits = hits(service.search(request("o", List.of("class"), List.of(ex("hash-v1")))), "class");
    ClassHit hound = hits.stream().filter(h -> h.termIri().endsWith("hound")).findFirst().orElseThrow();
    assertTrue(hound.obsolete());
    assertEquals(BASE + "dog", requireNonNull(hound.replacedBy()).termIri());
    assertEquals("Dog", hound.replacedBy().termLabel());
    // Demoted: every live hit precedes it.
    assertEquals(hits.size() - 1, hits.indexOf(hound));
  }

  /**
   * Hits are listed in the order an author reads them. An exact label leads, then a label that starts
   * with the query, then one that only contains it. Within each, the shorter label comes first, then
   * the label alphabetically. The IRI settles any tie left, so two sources holding the same label are
   * listed the same way whichever was named first.
   */
  @Test
  public void hitsRankByHowCloselyTheLabelMatchesAndTheIriSettlesATie() throws Exception {
    Path tieFile = tempDir.resolve("TIE_v1.sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(tieFile.toString())) {
      store.initSchema();
      for (String label : List.of("Wildcat", "Catalase", "Ocicat", "Cat", "Bobcat", "Cattle")) {
        store.addConcept("http://tie/" + label.toLowerCase(), label);
      }
      store.materialize();
    }
    catalog.upsertOntology(new CatalogStore.OntologyInfo("TIE", "Tie Ontology", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-t1", "TIE", "1.0", "2025-01-01",
        "2025-01-02T00:00:00Z", "OWL", "subsumption", 6, 0, tieFile.toString(), "f4", "open"));
    catalog.setTag("TIE", CatalogStore.TAG_LATEST, "hash-t1");
    VersionAwareSearchService both = new VersionAwareSearchService(
        new CatalogSnapshotProvider(catalog, Set.of("EX", "TIE")));

    List<ClassHit> hits = hits(both.search(request("cat", List.of("class"),
        List.of(new SourceSelector(null, "TIE", null), ex(null)))), "class");

    assertEquals(List.of(BASE + "cat", "http://tie/cat", "http://tie/cattle", "http://tie/catalase",
            "http://tie/bobcat", "http://tie/ocicat", "http://tie/wildcat"),
        hits.stream().map(ClassHit::termIri).toList());
  }

  @Test
  public void pinnedPagesBreakTiesBeforeSlicingAndRetainSelectedDetails() throws Exception {
    var sources = List.of(new SourceSelector(null, "OTHER", new VersionSelector("hash-o1")), ex("hash-v1"));
    for (boolean ranking : List.of(true, false)) {
      var search = new VersionAwareSearchService(provider, null, ranking, false);
      for (String type : List.of("class", "branch")) {
        var whole = requireNonNull(search.search(SearchRequest.paged("", List.of(type), sources, "en", 100, 0))
            .results().get(type));
        for (int offset = 0; offset <= whole.totalCount(); offset++) {
          var page = requireNonNull(search.search(SearchRequest.paged("", List.of(type), sources, "en", 1, offset))
              .results().get(type));
          assertEquals(whole.totalCount(), page.totalCount());
          assertEquals(whole.countCapped(), page.countCapped());
          assertEquals(whole.collection().stream().skip(offset).limit(1).toList(), page.collection());
        }
      }
      var first = search.search(SearchRequest.paged("cat", List.of("class"), sources, "en", 1, 0));
      ClassHit hit = (ClassHit) hits(first, "class").get(0);
      assertEquals(BASE + "cat", hit.termIri());
      assertEquals("A small domesticated feline.", hit.definition());
      assertTrue(hit.path() != null && !hit.path().isEmpty());
    }
  }

  @Test
  public void branchesAreTheHitsThatHaveDescendants() throws Exception {
    SearchResponse response = service.search(request("a", List.of("class", "branch"), List.of(ex("hash-v1"))));
    List<BranchHit> branches = hits(response, "branch");

    assertTrue(requireNonNull(response.results().get("class")).totalCount() > branches.size(),
        "a branch is a class hit with something beneath it, so there are fewer");
    assertTrue(branches.stream().allMatch(b -> b.descendantCount() > 0));

    BranchHit mammal = branches.stream().filter(b -> b.termBaseIri().endsWith("mammal")).findFirst().orElseThrow();
    assertEquals(2, mammal.descendantCount(), "Cat and Dog");
    // The path is what separates one "mammal" from another, and runs root-first.
    assertEquals(List.of(BASE + "thing", BASE + "animal"),
        requireNonNull(mammal.path()).stream().map(SearchResponse.TermRef::termIri).toList());
    assertEquals(2, requireNonNull(mammal.examples()).size());
  }

  @Test
  public void ontologiesMatchOnNameAndAcronymRatherThanOnTheirContent() throws Exception {
    // Named for what it is: no ontology is called "cat", so the tab is empty even though terms match.
    assertEquals(0, requireNonNull(service.search(request("cat", List.of("ontology"), List.of())).results()
        .get("ontology")).totalCount());

    List<OntologyHit> byName = hits(service.search(request("mammal", List.of("ontology"), List.of())), "ontology");
    assertEquals(1, byName.size());
    assertEquals("EX", byName.get(0).sourceAcronym());
    assertEquals(SearchResponse.MATCH_SOURCE_NAME, byName.get(0).matchType());

    List<OntologyHit> byAcronym = hits(service.search(request("ex", List.of("ontology"), List.of())), "ontology");
    assertEquals(SearchResponse.MATCH_SOURCE_ACRONYM, byAcronym.get(0).matchType());
  }

  @Test
  public void anOntologyHitBringsItsSourceBlockWithIt() throws Exception {
    // The hit carries only the addressing pair, so without a block for it a caller that named no
    // sources is handed an acronym and no way to learn the ontology's name, IRI or version.
    SearchResponse response = service.search(request("mammal", List.of("ontology"), List.of()));
    assertEquals(1, requireNonNull(response.results().get("ontology")).totalCount());
    assertEquals(1, response.sources().size());
    SourceBlock block = response.sources().get(0);
    assertEquals("EX", block.sourceAcronym());
    assertEquals("Example Mammal Ontology", block.sourceName());
    assertEquals("hash-v2", requireNonNull(block.version()).id());
  }

  @Test
  public void theOntologyResultsCanIgnoreNamesAndRankByMatchesInstead() throws Exception {
    // Browsing and narrowing want different orders. A vocabulary named after the query leads when an
    // author is looking for one, and is the wrong thing to narrow to when it holds few of the terms.
    SearchRequest byMatches = new SearchRequest("mammal", List.of("ontology"), List.of(), null,
        null, SearchRequest.ORDER_BY_MATCHES, null, null);
    assertNotNull(withIndex().search(byMatches).results().get("ontology"));
    assertTrue(new SearchRequest("x", null, null, null, null,
        SearchRequest.ORDER_BY_MATCHES, null, null).ordersOntologiesByMatches());
    assertFalse(new SearchRequest("x", null, null, null).ordersOntologiesByMatches());
  }

  @Test
  public void ontologyDiscoveryPagesAllSourcesPastBothFormerCutoffsWithExactCounts() throws Exception {
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      var many = java.util.stream.IntStream.range(0, 10_001)
          .mapToObj(i -> new SearchIndexStore.IndexedTerm("EX", BASE + "organ/" + i,
              "organ " + i, false, null, false, 0)).toList();
      index.replaceOntology("EX", "hash-v2", "now", many, java.util.Map.of());
      var allowed = new java.util.HashSet<>(Set.of("EX"));
      for (int i = 0; i < 1001; i++) {
        String acronym = String.format("SOURCE%04d", i);
        allowed.add(acronym);
        catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, acronym, null, "OWL"));
        catalog.addSnapshot(new CatalogStore.SnapshotInfo("v1", acronym, "1", null, "now", "OWL",
            "subsumption", 1, 0, tempDir.resolve("OTHER.sqlite").toString(), "other", "open"));
        catalog.setTag(acronym, CatalogStore.TAG_LATEST, "v1");
        index.replaceOntology(acronym, "v1", "now", List.of(
            new SearchIndexStore.IndexedTerm(acronym, "http://source/" + i, "organ", false, null, false, 0)),
            java.util.Map.of());
      }
      var discoveryProvider = new CatalogSnapshotProvider(catalog, allowed);
      var indexed = new VersionAwareSearchService(discoveryProvider, index);
      SearchRequest first = new SearchRequest("organ", List.of("ontology"), List.of(), null,
          null, SearchRequest.ORDER_BY_MATCHES, 200, 0);
      TypeResults head = indexed.search(first).results().get("ontology");
      assertEquals(1002, requireNonNull(head).totalCount());
      assertFalse(head.countCapped(), "a complete ontology count is exact even above 1000");
      assertEquals(200, head.collection().size());
      OntologyHit leading = assertInstanceOf(OntologyHit.class, head.collection().get(0));
      assertEquals("EX", leading.sourceAcronym());
      assertEquals(10_001, leading.matchCount());

      SearchRequest last = new SearchRequest("organ", List.of("ontology"), List.of(), null,
          null, SearchRequest.ORDER_BY_MATCHES, 200, 1000);
      TypeResults tail = indexed.search(last).results().get("ontology");
      assertEquals(1002, requireNonNull(tail).totalCount());
      assertFalse(tail.countCapped());
      assertEquals(List.of("SOURCE0999", "SOURCE1000"),
          tail.collection().stream().map(hit -> hit.sourceAcronym()).toList());
      assertEquals(1, assertInstanceOf(OntologyHit.class, tail.collection().get(1)).matchCount());
    }
  }

  @Test
  public void ontologySearchNeedsNoSourceButEveryOtherTypeDoes() throws Exception {
    assertNotNull(service.search(request("mammal", List.of("ontology"), List.of())));
    assertThrows(VersionAwareSearchService.BadSearchRequestException.class,
        () -> service.search(request("cat", List.of("class"), List.of())));
  }

  @Test
  public void aValueSetIsFoundByItsOwnNameOrByOneOfItsValues() throws Exception {
    SourceSelector vsc = new SourceSelector(null, "VSC", null);

    List<ValueSetHit> byName = hits(service.search(request("analyte", List.of("valueSet"), List.of(vsc))), "valueSet");
    assertEquals(1, byName.size());
    assertEquals("Analyte class", byName.get(0).termBaseLabel());
    assertEquals(3, byName.get(0).termCount());
    assertEquals(SearchResponse.MATCH_TERM_BASE_LABEL, byName.get(0).matchType());

    List<ValueSetHit> byValue = hits(service.search(request("protein", List.of("valueSet"), List.of(vsc))), "valueSet");
    assertEquals(1, byValue.size(), "a matched value surfaces the value set that holds it");
    assertEquals(VS + "analyte-class", byValue.get(0).termBaseIri());
    assertEquals(SearchResponse.MATCH_MEMBER, byValue.get(0).matchType());
    assertEquals(VS + "protein", requireNonNull(byValue.get(0).matchedTerms()).get(0).termIri());
  }

  @Test
  public void everyRequestedTypeIsAnsweredAndTheOthersAreAbsent() throws Exception {
    SearchResponse response = service.search(request("a", List.of("class", "branch"), List.of(ex(null))));
    assertEquals(Set.of("branch", "class"), response.results().keySet());
    // Reported in the order the constraint spec lists the types, not the order they were asked for.
    assertEquals(List.of("branch", "class"), List.copyOf(response.results().keySet()));
  }

  /* ------------------------------------------------------------------------------------------------
   * Corpus-wide search, through the cross-snapshot index.
   * --------------------------------------------------------------------------------------------- */

  private VersionAwareSearchService withIndex() throws Exception {
    SearchIndexStore index = SearchIndexStore.openInMemory();
    index.initSchema();
    index.replaceOntology("EX", "hash-v2", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("EX", BASE + "mammal", "Mammal", false, null, true, 3,
                null, null, "A warm-blooded animal."),
            new SearchIndexStore.IndexedTerm("EX", BASE + "cat", "Cat", false, null, false, 0, null, null,
                "A small domesticated feline.")),
        java.util.Map.of(BASE + "cat",
            List.of(new SearchIndexStore.IndexedName("rdfs:label", "fr", "chat domestique"))));
    index.replaceOntology("OTHER", "hash-o1", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("OTHER", "http://other/cat", "Cat", false, null, false, 0)),
        java.util.Map.of());
    index.rebuildFullText();
    return new VersionAwareSearchService(provider, index);
  }

  @Test
  public void indexedAndPinnedIrisExplainTheMatchAndPreserveTheRequestedRelease() throws Exception {
    var indexed = withIndex();
    for (String version : java.util.Arrays.asList(null, "hash-v1", "hash-v2")) {
      var response = indexed.search(request("  " + BASE + "mammal  ", List.of("class", "branch"), List.of(ex(version))));
      assertEquals(version == null ? "hash-v2" : version, requireNonNull(response.sources().get(0).version()).id());
      List<ClassHit> classes = hits(response, "class");
      List<BranchHit> branches = hits(response, "branch");
      assertEquals(List.of(BASE + "mammal"), classes.stream().map(ClassHit::termIri).toList());
      assertEquals(List.of(BASE + "mammal"), branches.stream().map(BranchHit::termBaseIri).toList());
      assertEquals("identifier", classes.get(0).matchType());
      assertEquals("identifier", branches.get(0).matchType());
      assertNull(classes.get(0).matchedLabels());
      assertNull(branches.get(0).matchedLabels());
    }
    var wide = indexed.search(request(BASE + "cat", List.of("class", "branch", "ontology"), List.of()));
    assertEquals(1, requireNonNull(wide.results().get("class")).distinctLabelCount());
    assertTrue(hits(wide, "branch").isEmpty());
    List<OntologyHit> sources = hits(wide, "ontology");
    assertEquals(List.of("EX"), sources.stream().map(OntologyHit::sourceAcronym).toList());
    assertEquals(1, sources.get(0).matchCount());
    assertEquals(sources, hits(indexed.search(request(BASE + "cat", List.of("ontology"), List.of())), "ontology"));
    var unheld = indexed.search(request(BASE + "cat", List.of("class"), List.of(ex("hash-unknown"))));
    assertTrue(hits(unheld, "class").isEmpty());
    assertEquals(SourceBlock.SERVED_UNAVAILABLE, unheld.sources().get(0).served());
    var pinned = indexed.search(request(BASE + "hound", List.of("class"), List.of(ex("hash-v1"))));
    assertTrue(assertInstanceOf(ClassHit.class, hits(pinned, "class").get(0)).obsolete());
    assertTrue(hits(indexed.search(request(BASE + "hound", List.of("class"), List.of(ex(null)))), "class").isEmpty());
  }

  @Test
  public void aPinnedExactIdentifierPrecedesEvenAnExactLabelAcrossPages() throws Exception {
    String iri = "http://purl.obolibrary.org/obo/CL_0000066";
    try (var store = SnapshotStore.openFile(tempDir.resolve("EX_v1.sqlite").toString())) {
      store.addConcept(iri, "Epithelial cell");
      store.addConcept("urn:decoy", "CL:0000066");
      store.materialize();
    }
    for (boolean ranked : List.of(false, true)) {
      var pinned = new VersionAwareSearchService(provider, null, ranked, false);
      for (int offset : List.of(0, 1)) {
        var response = pinned.search(SearchRequest.paged("CL:0000066", List.of("class"),
            List.of(ex("hash-v1")), null, 1, offset));
        assertEquals(2, requireNonNull(response.results().get("class")).totalCount());
        ClassHit hit = assertInstanceOf(ClassHit.class, hits(response, "class").get(0));
        assertEquals(offset == 0 ? iri : "urn:decoy", hit.termIri());
        assertEquals(offset == 0 ? "identifier" : "termLabel", hit.matchType());
      }
    }
  }

  @Test
  public void anIdentifierKeepsSourceCopiesAndCannotRevealUnservedOntologies() throws Exception {
    String iri = "http://purl.obolibrary.org/obo/CL_0000066";
    try (var index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      for (String source : List.of("EX", "OTHER", "NOTSERVED")) {
        index.replaceOntology(source, source.equals("EX") ? "hash-v2" : "hash-o1", "now",
            List.of(new SearchIndexStore.IndexedTerm(source, iri, "Epithelial cell", false, null,
                source.equals("EX"), source.equals("EX") ? 12 : 0)), java.util.Map.of());
      }
      for (boolean ranked : List.of(false, true)) {
        var indexed = new VersionAwareSearchService(provider, index, ranked, false);
        var types = List.of("class", "branch", "ontology");
        var response = indexed.search(SearchRequest.paged("CL:0000066", types, List.of(), null, 1, 0));
        List<ClassHit> classes = hits(response, "class");
        List<BranchHit> branches = hits(response, "branch");
        assertEquals(List.of("EX", "OTHER"), classes.stream().map(ClassHit::sourceAcronym).toList());
        assertEquals(List.of("EX"), branches.stream().map(BranchHit::sourceAcronym).toList());
        assertEquals(2, requireNonNull(response.results().get("ontology")).totalCount());
        assertEquals(1, requireNonNull(response.results().get("class")).distinctLabelCount());
        assertEquals(2, response.results().get("class").totalCount());
        assertEquals(Set.of("hash-v2", "hash-o1"), response.sources().stream().map(s -> requireNonNull(s.version()).id())
            .collect(java.util.stream.Collectors.toSet()));
        var second = indexed.search(SearchRequest.paged("CL:0000066", types, List.of(), null, 1, 1));
        assertTrue(hits(second, "class").isEmpty());
        assertEquals(2, requireNonNull(second.results().get("class")).totalCount());
        assertEquals(1, hits(second, "ontology").size());
        var scoped = indexed.search(request("CL_0000066", types, List.of(ex(null))));
        assertEquals(1, hits(scoped, "class").size());
        assertEquals(1, hits(scoped, "branch").size());
        assertEquals("EX", assertInstanceOf(ClassHit.class, hits(scoped, "class").get(0)).sourceAcronym());
      }
    }
  }

  @Test
  public void scopedDiscoverySkipsUnrelatedSnapshotsAndKeepsAPinnedSource() throws Exception {
    var v1Path = catalog.resolveVersion("EX", "hash-v1").orElseThrow().filePath();
    catalog.upsertOntology(new CatalogStore.OntologyInfo("agroportal", "EX", "Example Mammal Ontology", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-v1", "EX", "1.0", "2025-01-01",
        "2025-01-02T00:00:00Z", "OWL", "subsumption", 6, 4, v1Path, "f1", "open", "agroportal"));
    catalog.setTag("agroportal", "EX", CatalogStore.TAG_LATEST, "hash-v1");
    catalog.setOntologyIri("agroportal", "EX", "http://agro.ex", BASE);
    var reads = new java.util.ArrayList<String>();
    try (var observed = new CatalogSnapshotProvider(catalog, Set.of("agroportal:EX", "EX", "OTHER", "VSC")) {
      @Override
      public java.util.Optional<CatalogStore.SnapshotInfo> snapshotInfo(@Nullable String sourceSystem, String acronym,
                                                                        @Nullable String version)
          throws java.sql.SQLException {
        reads.add(acronym);
        return super.snapshotInfo(sourceSystem, acronym, version);
      }
    }) {
      var scoped = new VersionAwareSearchService(observed);
      var response = scoped.search(request("mammal", List.of("ontology"),
          List.of(new SourceSelector("agroportal", "EX", new VersionSelector("hash-v1")))));
      assertEquals(1, requireNonNull(response.results().get("ontology")).totalCount());
      assertEquals("agroportal", response.sources().get(0).sourceSystem());
      assertEquals("hash-v1", requireNonNull(response.sources().get(0).version()).id());
      assertEquals(Set.of("EX"), Set.copyOf(reads));
    }
  }

  @Test
  public void indexedHitsReuseTheDefaultSystemOnlyWithinOneRequestAndKeepTheIndexedRelease() throws Exception {
    var lookups = new java.util.ArrayList<String>();
    try (var observed = new CatalogSnapshotProvider(catalog, Set.of("EX")) {
      @Override
      public java.util.Optional<SnapshotStore> forOntology(@Nullable String acronym) {
        lookups.add(acronym);
        return super.forOntology(acronym);
      }
    }; var index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      index.replaceOntology("EX", "hash-v1", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", BASE + "animal", "Mammal group", false, null, true, 3),
          new SearchIndexStore.IndexedTerm("EX", BASE + "mammal", "Mammal", false, null, true, 2)), java.util.Map.of());
      var indexed = new VersionAwareSearchService(observed, index);
      for (int i = 1; i <= 2; i++) {
        var answer = indexed.search(request("mammal", List.of("ontology", "class", "branch"), List.of()));
        assertEquals("hash-v1", requireNonNull(answer.sources().get(0).version()).id());
        assertEquals(2, requireNonNull(answer.results().get("branch")).totalCount());
        assertEquals(2, requireNonNull(answer.results().get("class")).totalCount());
        assertEquals(i, lookups.size());
      }
    }
  }

  @Test
  public void combinedIndexPagesKeepIndependentBranchRanksCountsAndCompleteClassFolds() throws Exception {
    try (var index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      // The leaf's exact synonym wins the class page for the shared label. It must not
      // improve the branch's rank, enter its fold, or contribute to its counts.
      index.replaceOntology("EX", "hash-v2", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", BASE + "leaf", "Alpha", false, null, false, 0),
          new SearchIndexStore.IndexedTerm("EX", BASE + "wide", "Blood cell", false, null, true, 90),
          new SearchIndexStore.IndexedTerm("EX", BASE + "narrow", "T cell", false, null, true, 5)),
          java.util.Map.of(BASE + "leaf", List.of(
              new SearchIndexStore.IndexedName("synonym", "en", "cell"),
              new SearchIndexStore.IndexedName("synonym", "en", "special cell"),
              new SearchIndexStore.IndexedName("synonym", "en", "unrelated"))));
      index.replaceOntology("OTHER", "hash-o1", "now", List.of(
          new SearchIndexStore.IndexedTerm("OTHER", "http://other/root", "ALPHA", false, null, true, 500)),
          java.util.Map.of("http://other/root", List.of(
              new SearchIndexStore.IndexedName("synonym", "en", "cellular"))));
      var indexed = new VersionAwareSearchService(provider, index);
      var classPages = List.of(List.of(BASE + "leaf", "http://other/root"),
          List.of(BASE + "narrow"), List.of(BASE + "wide"), List.<String>of());
      var branchPages = List.of(List.of(BASE + "wide"), List.of(BASE + "narrow"),
          List.of("http://other/root"), List.<String>of());
      for (int offset = 0; offset < classPages.size(); offset++) {
        var response = indexed.search(SearchRequest.paged("cell", SearchRequest.ALL_TYPES, List.of(), null, 1, offset));
        var classes = response.results().get("class");
        var branches = response.results().get("branch");
        assertEquals(4, requireNonNull(classes).totalCount());
        assertEquals(3, requireNonNull(branches).totalCount());
        for (var page : List.of(classes, branches)) {
          assertEquals(3, page.distinctLabelCount());
          assertFalse(page.countCapped());
          assertEquals(false, page.distinctLabelCountCapped());
          assertEquals(offset, page.currentOffset());
        }
        List<ClassHit> terms = hits(response, "class");
        List<BranchHit> roots = hits(response, "branch");
        assertEquals(classPages.get(offset), terms.stream().map(ClassHit::termIri).toList());
        assertEquals(branchPages.get(offset), roots.stream().map(BranchHit::termBaseIri).toList());
        if (offset == 0) {
          assertEquals(List.of("cell", "special cell"), requireNonNull(terms.get(0).matchedLabels()).stream()
              .map(SearchResponse.MatchedLabel::label).toList());
        }
        for (String type : List.of("class", "branch", "ontology")) {
          var single = indexed.search(SearchRequest.paged("cell", List.of(type), List.of(), null, 1, offset));
          assertEquals(single.results().get(type), response.results().get(type));
        }
      }
    }
  }

  @Test
  public void labelAndTermFacetsCapIndependentlyEvenPastTheLastPage() throws Exception {
    int cap = VersionAwareSearchService.FACET_CAP;
    try (var index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      // One repeated branch label, plus enough different leaves to reach the class label cap.
      var terms = java.util.stream.IntStream.range(0, cap * 2)
          .mapToObj(i -> new SearchIndexStore.IndexedTerm("EX", BASE + i,
              i < cap ? "Cell" : "Cell " + i, false, null, i < cap, i < cap ? 1 : 0)).toList();
      index.replaceOntology("EX", "hash-v2", "now", terms, java.util.Map.of());
      var indexed = new VersionAwareSearchService(provider, index);
      var response = indexed.search(SearchRequest.paged("cell", List.of("class", "branch"),
          List.of(ex(null)), null, 1, cap + 1));
      var classes = response.results().get("class");
      var branches = response.results().get("branch");
      for (var page : List.of(classes, branches)) {
        assertTrue(page.collection().isEmpty());
        assertEquals(cap, page.totalCount());
        assertTrue(page.countCapped());
      }
      assertEquals(cap, requireNonNull(classes).distinctLabelCount());
      assertEquals(true, classes.distinctLabelCountCapped());
      assertEquals(1, requireNonNull(branches).distinctLabelCount());
      assertEquals(false, branches.distinctLabelCountCapped());
    }
  }

  @Test
  public void withAnIndexASearchNeedsNoSource() throws Exception {
    SearchResponse response = withIndex().search(request("cat", List.of("class"), List.of()));
    assertEquals(2, requireNonNull(response.results().get("class")).totalCount(), "across every served, indexed ontology");
    assertEquals(null, response.sources().stream()
        .filter(s -> s.sourceAcronym().equals("OTHER")).findFirst().orElseThrow().links());
    assertEquals(List.of("EX", "OTHER"),
        response.sources().stream().map(SourceBlock::sourceAcronym).sorted().toList());
  }

  @Test
  public void excludedIndexedSourcesCannotChangeCountsLabelGroupsPagingOrOntologyDiscovery() throws Exception {
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      for (String acronym : List.of("EX", "NOTSERVED", "UNKNOWN")) {
        index.replaceOntology(acronym, acronym.equals("EX") ? "hash-v2" : "missing", "now",
            List.of(new SearchIndexStore.IndexedTerm(acronym, "http://" + acronym + "/cat", "Cat", false, null, true, 3),
                new SearchIndexStore.IndexedTerm(acronym, "http://" + acronym + "/catalog", "Catalog", false, null, true, 2)),
            java.util.Map.of());
      }
      // This label would take the first page if filtering happened after paging.
      index.replaceOntology("OTHER", "not-held", "now",
          List.of(new SearchIndexStore.IndexedTerm("OTHER", "http://other/cat", "Ca", false, null, true, 1)),
          java.util.Map.of());
      index.rebuildFullText();
      var indexed = new VersionAwareSearchService(provider, index);
      for (String type : List.of("class", "branch")) {
        for (int page = 1; page <= 2; page++) {
          var response = indexed.search(SearchRequest.paged("ca", List.of(type), List.of(), null, 1, page - 1));
          var result = response.results().get(type);
          assertEquals(2, requireNonNull(result).totalCount());
          assertEquals(2, result.distinctLabelCount());
          assertEquals(1, result.collection().size());
          assertEquals("EX", result.collection().get(0).sourceAcronym());
          assertEquals("hash-v2", requireNonNull(response.sources().get(0).version()).id());
          assertTrue(response.sources().get(0).pinnable());
          assertEquals(page == 1 ? "Cat" : "Catalog", type.equals("class")
              ? ((ClassHit) result.collection().get(0)).termLabel()
              : ((BranchHit) result.collection().get(0)).termBaseLabel());
        }
      }
      var discovery = indexed.search(request("ca", List.of("ontology"), List.of()));
      assertEquals(List.of("EX"), requireNonNull(discovery.results().get("ontology")).collection().stream()
          .map(SearchResponse.Hit::sourceAcronym).toList());
      assertEquals(2, ((OntologyHit) discovery.results().get("ontology").collection().get(0)).matchCount());
      var narrowedIndexed = indexed.search(request("ca", List.of("class", "branch", "ontology"), List.of(ex(null))));
      assertEquals(2, ((OntologyHit) requireNonNull(narrowedIndexed.results().get("ontology")).collection().get(0))
          .matchCount());
      var narrowedZero = indexed.search(request("example", List.of("class", "branch", "ontology"), List.of(ex(null))));
      assertEquals(0, ((OntologyHit) requireNonNull(narrowedZero.results().get("ontology")).collection().get(0))
          .matchCount());
      var narrowedPinned = indexed.search(request("example", List.of("ontology"), List.of(ex("hash-v1"))));
      assertNull(((OntologyHit) requireNonNull(narrowedPinned.results().get("ontology")).collection().get(0))
          .matchCount());
      for (String acronym : List.of("NOTSERVED", "UNKNOWN")) {
        var response = indexed.search(request("cat", List.of("class", "branch", "ontology"),
            List.of(new SourceSelector(null, acronym, null))));
        assertEquals(SourceBlock.SERVED_UNAVAILABLE, response.sources().get(0).served());
        assertFalse(response.sources().get(0).pinnable());
        response.results().values().forEach(r -> assertEquals(0, r.totalCount()));
      }
      var mixed = indexed.search(request("cat", List.of("class"),
          List.of(ex(null), new SourceSelector(null, "NOTSERVED", null))));
      assertEquals(1, requireNonNull(mixed.results().get("class")).totalCount());
      assertEquals("EX", mixed.results().get("class").collection().get(0).sourceAcronym());
    }
  }

  @Test
  public void anEmptyServedIndexDoesNotMeanSearchEverything() throws Exception {
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      index.replaceOntology("NOTSERVED", "missing", "now",
          List.of(new SearchIndexStore.IndexedTerm("NOTSERVED", "http://absent/cat", "Cat", false, null, true, 1)),
          java.util.Map.of());
      // Also allowlisted and catalogued, but its file has disappeared.
      index.replaceOntology("OTHER", "hash-o1", "now",
          List.of(new SearchIndexStore.IndexedTerm("OTHER", "http://other/cat", "Cat", false, null, true, 1)),
          java.util.Map.of());
      index.rebuildFullText();
      Files.delete(tempDir.resolve("OTHER.sqlite"));
      var indexed = new VersionAwareSearchService(provider, index);
      var response = indexed.search(request("cat", List.of("class", "branch", "ontology"), List.of()));
      assertTrue(response.sources().isEmpty());
      response.results().values().forEach(r -> assertEquals(0, r.totalCount()));
      assertEquals(0, requireNonNull(indexed.search(request("Other", List.of("ontology"), List.of()))
          .results().get("ontology")).totalCount(), "name discovery also needs a held snapshot");
    }
  }

  @Test
  public void aCorpusWideResultReportsTheVersionTheIndexHolds() throws Exception {
    // Not the catalog's latest. An ontology re-ingested since the index was built was searched at the
    // older snapshot, and saying otherwise would credit results to a version that did not produce them.
    SearchIndexStore stale = SearchIndexStore.openInMemory();
    stale.initSchema();
    stale.replaceOntology("EX", "hash-v1", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("EX", BASE + "cat", "Cat", false, null, false, 0)),
        java.util.Map.of());
    stale.rebuildFullText();

    SearchResponse response = new VersionAwareSearchService(provider, stale)
        .search(request("cat", List.of("class"), List.of()));
    assertEquals("hash-v1", requireNonNull(response.sources().get(0).version()).id());
    assertEquals("1.0", response.sources().get(0).version().declaredVersion());
  }

  @Test
  public void aCorpusWideBranchCarriesItsCountButNotItsPath() throws Exception {
    List<BranchHit> branches = hits(withIndex().search(request("mammal", List.of("branch"), List.of())), "branch");
    assertEquals(1, branches.size());
    assertEquals(3, branches.get(0).descendantCount());
    // Absent rather than wrong: the path needs the snapshot, and narrowing to the source returns it.
    assertNull(branches.get(0).path());
    assertNull(branches.get(0).examples());
  }

  @Test
  public void aCorpusWideHitStillSaysWhatMatched() throws Exception {
    List<ClassHit> hits = hits(withIndex().search(request("chat", List.of("class"), List.of())), "class");
    assertEquals(1, hits.size());
    assertEquals("Cat", hits.get(0).termLabel());
    assertEquals(SearchResponse.MATCH_SYNONYM, hits.get(0).matchType());
    assertEquals("fr", requireNonNull(hits.get(0).matchedLabels()).get(0).language());
  }

  @Test
  public void valueSetsAreSearchedAcrossEveryCollectionTheCatalogKnows() throws Exception {
    // The index does not record which value set holds a value, so a corpus-wide request searches the
    // collections instead — a bounded set the author should not have to name.
    SearchResponse response = withIndex().search(request("analyte", List.of("valueSet"), List.of()));
    List<ValueSetHit> hits = hits(response, "valueSet");
    assertEquals(1, hits.size());
    assertEquals("Analyte class", hits.get(0).termBaseLabel());
    assertEquals("VSC", hits.get(0).sourceAcronym());
  }

  @Test
  public void narrowingToASourceKeepsTheIndexRatherThanChangingTheSearch() throws Exception {
    // Narrowing is the same search over less. It keeps the index's matching and paging, so an author
    // who names an ontology does not get subtly different results from the ones they just saw.
    SearchResponse narrowed = withIndex().search(
        request("cat", List.of("class"), List.of(new SourceSelector(null, "EX", null))));
    assertEquals(1, requireNonNull(narrowed.results().get("class")).totalCount());
    assertNotNull(narrowed.results().get("class").distinctLabelCount(),
        "the collapsed count comes from the index, so narrowing keeps it");
  }

  @Test
  public void aNamedSourceBehindTheIndexIsAnsweredFromItsSnapshot() throws Exception {
    // The index still holds v1 while the catalog serves v2. Answering the named source from the
    // index would credit v1's hits to the v2 block resolveSource built — the mis-attribution the
    // corpus-wide path handles by reporting the indexed version. A named source has the escape the
    // corpus does not: its snapshot.
    SearchIndexStore stale = SearchIndexStore.openInMemory();
    stale.initSchema();
    stale.replaceOntology("EX", "hash-v1", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("EX", BASE + "cat", "Cat", false, null, false, 0)),
        java.util.Map.of());
    stale.rebuildFullText();

    SearchResponse response = new VersionAwareSearchService(provider, stale)
        .search(request("wolf", List.of("class"), List.of(ex(null))));
    assertEquals(1, requireNonNull(response.results().get("class")).totalCount(),
        "the catalog serves v2, which holds the wolf; the stale index does not");
    assertEquals("hash-v2", requireNonNull(response.sources().get(0).version()).id(),
        "the block names the version that answered");
    assertNull(response.results().get("class").distinctLabelCount(),
        "the snapshot path counts hits, not labels");
  }

  @Test
  public void aNamedSourceAbsentFromTheIndexIsAnsweredFromItsSnapshot() throws Exception {
    // Served but never indexed. The index would return zero hits under a block saying the source
    // was searched at its current version — the silent wrong answer the blocks exist to prevent.
    SearchIndexStore other = SearchIndexStore.openInMemory();
    other.initSchema();
    other.replaceOntology("OTHER", "hash-o1", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("OTHER", "http://other/cat", "Cat", false, null, false, 0)),
        java.util.Map.of());
    other.rebuildFullText();

    SearchResponse response = new VersionAwareSearchService(provider, other)
        .search(request("cat", List.of("class"), List.of(ex(null))));
    assertEquals(1, requireNonNull(response.results().get("class")).totalCount(), "the snapshot holds the cat");
    assertEquals("hash-v2", requireNonNull(response.sources().get(0).version()).id());
  }

  @Test
  public void pinningAVersionLeavesTheIndexForTheSnapshot() throws Exception {
    // The index holds current versions and no others, so a pinned search has to read the snapshot.
    SearchResponse pinned = withIndex().search(
        request("wolf", List.of("class"), List.of(ex("hash-v1"))));
    assertEquals(0, requireNonNull(pinned.results().get("class")).totalCount(), "v1 predates the wolf");
    assertNull(pinned.results().get("class").distinctLabelCount(),
        "the snapshot path counts hits, not labels");
  }

  @Test
  public void aCorpusWideSearchNeedsSomethingToSearchFor() throws Exception {
    VersionAwareSearchService service = withIndex();
    assertThrows(VersionAwareSearchService.BadSearchRequestException.class,
        () -> service.search(request("", List.of("class"), List.of())));
  }

  @Test
  public void anUnknownTypeIsRefusedRatherThanIgnored() {
    assertThrows(VersionAwareSearchService.BadSearchRequestException.class,
        () -> service.search(request("cat", List.of("nonsense"), List.of(ex(null)))));
  }

  @Test
  public void pagingSlicesTheResultsAndReportsTheWholeCount() throws Exception {
    SearchRequest first = SearchRequest.paged("a", List.of("class"), List.of(ex(null)), null, 2, 0);
    TypeResults page1 = service.search(first).results().get("class");
    TypeResults page2 = service.search(SearchRequest.paged("a", List.of("class"), List.of(ex(null)), null, 2, 2))
        .results().get("class");

    assertEquals(2, requireNonNull(page1).collection().size());
    assertEquals(page1.totalCount(), requireNonNull(page2).totalCount());
    assertFalse(page1.countCapped(), "a small result set is counted, not capped");
    assertTrue(page1.totalCount() > 2);
  }

  @Test
  public void versionLatestMeansUnpinned() {
    assertNull(VersionSelector.of(new com.fasterxml.jackson.databind.ObjectMapper().valueToTree("latest")));
    assertNull(VersionSelector.of(new com.fasterxml.jackson.databind.ObjectMapper().valueToTree("")));
    assertEquals("abc", requireNonNull(VersionSelector.of(
        new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(java.util.Map.of("id", "abc")))).id());
  }

  /* ---------------------------------------------------------------------------------------------
   * Paging by limit and offset.
   * --------------------------------------------------------------------------------------------- */

  private static SearchRequest byOffset(String query, List<String> types, List<SourceSelector> sources,
                                        Integer limit, Integer offset) {
    return SearchRequest.paged(query, types, sources, null, limit, offset);
  }

  @Test
  public void anOffsetServesTheSameRowsAsThePagesItFallsBetween() throws Exception {
    List<? extends SearchResponse.Hit> whole = requireNonNull(service.search(request("a", List.of("class"), List.of(ex(null))))
        .results().get("class")).collection();
    assertTrue(whole.size() >= 3, "the fixture needs at least three matches for 'a': " + whole);

    TypeResults window = service.search(byOffset("a", List.of("class"), List.of(ex(null)), 2, 1))
        .results().get("class");

    assertEquals(whole.subList(1, 3), requireNonNull(window).collection());
    assertEquals(new org.metadatacenter.util.http.PagedListResponse.PageRequest(2, 1), window.request());
    assertEquals(1, window.currentOffset());
    assertEquals(whole.size(), window.totalCount());
  }

  @Test
  public void noLimitIsTheDefaultOfAHundred() throws Exception {
    TypeResults page = service.search(request("a", List.of("class"), List.of(ex(null)))).results().get("class");

    assertEquals(new org.metadatacenter.util.http.PagedListResponse.PageRequest(100, 0), requireNonNull(page).request());
    assertEquals(0, page.currentOffset());
  }

  @Test
  public void aLimitOutOfRangeIsRefusedRatherThanClamped() throws Exception {
    assertEquals(500, requireNonNull(service.search(byOffset("a", List.of("class"), List.of(ex(null)), 500, 0))
        .results().get("class")).request().limit());
    assertThrows(VersionAwareSearchService.BadSearchRequestException.class,
        () -> service.search(byOffset("a", List.of("class"), List.of(ex(null)), 0, 0)));
    assertThrows(VersionAwareSearchService.BadSearchRequestException.class,
        () -> service.search(byOffset("a", List.of("class"), List.of(ex(null)), 501, 0)));
    assertThrows(VersionAwareSearchService.BadSearchRequestException.class,
        () -> service.search(byOffset("a", List.of("class"), List.of(ex(null)), 10, -1)));
  }

  @Test
  public void aHierarchyPagesItsChildrenByLimitAndStatesThePage() throws Exception {
    HierarchyResponse first = treeOf(service.hierarchy("EX", BASE + "mammal", "hash-v2", 0, 2));
    HierarchyResponse rest = treeOf(service.hierarchy("EX", BASE + "mammal", "hash-v2", 2, 2));

    assertEquals(2, requireNonNull(first.children()).size());
    assertEquals(3, first.totalCount(), "the second release has cat, dog and wolf under mammal");
    assertEquals(0L, first.currentOffset());
    assertEquals(new org.metadatacenter.util.http.PagedListResponse.PageRequest(2, 0), first.request());
    assertEquals(1, requireNonNull(rest.children()).size());
    assertEquals("Wolf", rest.children().get(0).termLabel());
  }

  @Test
  public void aHierarchyWithoutALimitHasTheHundredChildDefault() throws Exception {
    HierarchyResponse tree = treeOf(withIndex().hierarchy("EX", BASE + "mammal", null, 0));

    assertEquals(100, requireNonNull(tree.request()).limit());
  }

  /* ---------------------------------------------------------------------------------------------
   * Where a term sits, and what it means.
   * --------------------------------------------------------------------------------------------- */

  /** The tree, or a failure the assertion names rather than an unhelpful empty. */
  private static HierarchyResponse treeOf(HierarchyLookup lookup) {
    if (lookup instanceof HierarchyLookup.Found found) {
      return found.hierarchy();
    }
    throw new AssertionError("expected a hierarchy, got " + lookup);
  }

  /**
   * An unpinned request is answered from the snapshot of the release the index holds, never from the
   * index's own rows. The index keeps one parent a term, so a tree drawn from it lost every term
   * whose kept parent was another: here it files Wolf under Thing, and the release files it under
   * Mammal.
   */
  @Test
  public void anUnpinnedHierarchyReadsTheIndexedReleaseAndNotTheIndex() throws Exception {
    SearchIndexStore index = SearchIndexStore.openInMemory();
    index.initSchema();
    index.replaceOntology("EX", "hash-v2", "2026-08-13T00:00:00Z", List.of(
        new SearchIndexStore.IndexedTerm("EX", BASE + "thing", "Thing", false, null, true, 5, null, null, null),
        new SearchIndexStore.IndexedTerm("EX", BASE + "mammal", "Mammal", false, null, true, 3,
            BASE + "thing", "Thing", null),
        new SearchIndexStore.IndexedTerm("EX", BASE + "wolf", "Wolf", false, null, false, 0,
            BASE + "thing", "Thing", null)),
        java.util.Map.of());
    VersionAwareSearchService indexed = new VersionAwareSearchService(provider, index);

    HierarchyResponse first = treeOf(indexed.hierarchy("EX", BASE + "mammal", null, 0, 2));
    assertEquals(List.of("Thing", "Animal"),
        requireNonNull(first.path()).stream().map(SearchResponse.TermRef::termLabel).toList());
    assertEquals(List.of("Cat", "Dog"), requireNonNull(first.children()).stream().map(HierarchyResponse.Child::termLabel).toList());
    assertEquals(3L, first.totalCount(), "the count is of every child, not of the page");
    assertEquals("hash-v2", requireNonNull(first.source().version()).id(), "the release the index holds answered");

    HierarchyResponse rest = treeOf(indexed.hierarchy("EX", BASE + "mammal", null, 2, 2));
    assertEquals(List.of("Wolf"), requireNonNull(rest.children()).stream().map(HierarchyResponse.Child::termLabel).toList());
    assertEquals(2L, rest.currentOffset());

    HierarchyResponse root = treeOf(indexed.hierarchy("EX", BASE + "thing", null, 0));
    assertNull(root.path(), "a root has no path above it");
    assertEquals(List.of("Animal"), requireNonNull(root.children()).stream().map(HierarchyResponse.Child::termLabel).toList());
  }

  /** The index may hold an older release than the catalog's current one, and its search rows came from it. */
  @Test
  public void anUnpinnedHierarchyFollowsTheIndexWhereItLagsTheCatalog() throws Exception {
    SearchIndexStore index = SearchIndexStore.openInMemory();
    index.initSchema();
    index.replaceOntology("EX", "hash-v1", "2026-08-13T00:00:00Z", List.of(
        new SearchIndexStore.IndexedTerm("EX", BASE + "mammal", "Mammal", false, null, true, 2,
            BASE + "animal", "Animal", null)),
        java.util.Map.of());

    HierarchyResponse tree = treeOf(new VersionAwareSearchService(provider, index)
        .hierarchy("EX", BASE + "mammal", null, 0));
    assertEquals("hash-v1", requireNonNull(tree.source().version()).id());
    assertEquals(List.of("Cat", "Dog"), requireNonNull(tree.children()).stream().map(HierarchyResponse.Child::termLabel).toList(),
        "the release before the wolf was read");
  }

  @Test
  public void withoutAnIndexAnUnpinnedHierarchyReadsTheCurrentRelease() throws Exception {
    HierarchyResponse tree = treeOf(service.hierarchy("EX", BASE + "mammal", null, 0));
    assertEquals("hash-v2", requireNonNull(tree.source().version()).id());
    assertEquals(List.of("Cat", "Dog", "Wolf"),
        requireNonNull(tree.children()).stream().map(HierarchyResponse.Child::termLabel).toList());
  }

  @Test
  public void aSourceThatNamesNoOntologyIsRefused() {
    VersionAwareSearchService.BadSearchRequestException refused =
        assertThrows(VersionAwareSearchService.BadSearchRequestException.class,
            () -> service.search(request("cat", List.of("class"), List.of(new SourceSelector(null, " ", null)))));
    assertTrue(requireNonNull(refused.getMessage()).contains("sourceAcronym"), refused.getMessage());
  }

  @Test
  public void aHierarchySaysWhatTheTermItselfMeansAndNotOnlyItsChildren() throws Exception {
    // The first release is the one that records definitions, so the index is made to hold it.
    SearchIndexStore index = SearchIndexStore.openInMemory();
    index.initSchema();
    index.replaceOntology("EX", "hash-v1", "2026-08-13T00:00:00Z", List.of(
        new SearchIndexStore.IndexedTerm("EX", BASE + "mammal", "Mammal", false, null, true, 2,
            BASE + "animal", "Animal", null)),
        java.util.Map.of());
    HierarchyResponse tree = treeOf(new VersionAwareSearchService(provider, index)
        .hierarchy("EX", BASE + "mammal", null, 0));
    assertEquals("A warm-blooded animal.", tree.definition(),
        "the one term the response is about had nothing said about it");
  }

  @Test
  public void aPinnedHierarchySaysWhatTheTermMeantInThatRelease() throws Exception {
    HierarchyResponse tree = treeOf(service.hierarchy("EX", BASE + "mammal", "hash-v1", 0));
    assertEquals("A warm-blooded animal.", tree.definition());
    assertEquals("A small domesticated feline.", requireNonNull(tree.children()).get(0).definition());
  }

  /*
   * The three ways there is no tree, told apart.
   *
   * They were one empty answer, so a caller reported whichever it guessed at — and the picker
   * reported the store as holding no hierarchy for a term even when the release named did not
   * exist, a case in which no term had been looked at. ICO is the real example behind these: its
   * 2020 release predates its import of MONDO, so a term present in the three later releases is
   * genuinely absent from that one, which is a different thing to tell an author than either a
   * misspelled release or a term the store does not hold at all.
   */

  @Test
  public void aReleaseNothingAnswersToIsNotReportedAsAMissingTerm() throws Exception {
    HierarchyLookup lookup = service.hierarchy("EX", BASE + "mammal", "hash-nonesuch", 0);
    assertInstanceOf(HierarchyLookup.ReleaseNotHeld.class, lookup,
        "an unresolvable release was reported as something about the term");
  }

  @Test
  public void anAbbreviatedReleaseIdIsNotAReleaseTheStoreHolds() throws Exception {
    HierarchyLookup lookup = service.hierarchy("EX", BASE + "mammal", "hash", 0);
    assertInstanceOf(HierarchyLookup.ReleaseNotHeld.class, lookup,
        "a prefix of a release identifier resolved to a release, or was blamed on the term");
  }

  @Test
  public void aTermAbsentFromThePinnedReleaseSaysSoAndNamesTheRelease() throws Exception {
    HierarchyLookup lookup = service.hierarchy("EX", BASE + "nosuchterm", "hash-v1", 0);
    HierarchyLookup.TermNotInRelease absent = assertInstanceOf(HierarchyLookup.TermNotInRelease.class, lookup,
        "a term absent from a release the store holds was not reported as such");
    assertEquals("hash-v1", absent.versionId(), "the answer did not say which release was read");
  }

  @Test
  public void aTermTheCurrentReleaseDoesNotHoldIsItsOwnAnswer() throws Exception {
    assertInstanceOf(HierarchyLookup.TermNotHeld.class, withIndex().hierarchy("EX", BASE + "nosuchterm", null, 0));
    assertInstanceOf(HierarchyLookup.TermNotHeld.class, service.hierarchy("EX", BASE + "nosuchterm", null, 0));
    assertInstanceOf(HierarchyLookup.TermNotHeld.class, service.hierarchy("NOTSERVED", BASE + "mammal", null, 0),
        "a source the store does not serve has no current release to read");
  }

  /*
   * Whether a release holds a value set.
   *
   * A value-set constraint pinned to a release resolves to that release's values, so the picker asks
   * before it records one. Read as a tree, any concept of the release was found, so a value or an
   * ontology's class passed for a value set.
   */

  @Test
  public void aValueSetTheReleaseHoldsComesWithItsValues() throws Exception {
    HierarchyResponse set = treeOf(service.hierarchy("VSC", VS + "analyte-class", "hash-vs1", 0, 50, true));
    assertEquals("Analyte class", set.termLabel());
    assertEquals(List.of("Lipid", "Nucleic acid", "Protein"),
        requireNonNull(set.children()).stream().map(HierarchyResponse.Child::termLabel).toList());
    assertEquals(3L, set.totalCount());
  }

  @Test
  public void aValueSetIsReadAtTheCurrentReleaseWhenNoneIsNamed() throws Exception {
    HierarchyResponse set = treeOf(service.hierarchy("VSC", VS + "analyte-class", null, 0, 50, true));
    assertEquals("Analyte class", set.termLabel());
    assertEquals(3L, set.totalCount());
    assertEquals("hash-vs1", requireNonNull(set.source().version()).id(), "the current release");
  }

  @Test
  public void aValueIsNotAValueSetOfItsRelease() throws Exception {
    assertInstanceOf(HierarchyLookup.Found.class, service.hierarchy("VSC", VS + "protein", "hash-vs1", 0),
        "read as a tree, the value is a term the release holds");
    HierarchyLookup.TermNotInRelease absent = assertInstanceOf(HierarchyLookup.TermNotInRelease.class,
        service.hierarchy("VSC", VS + "protein", "hash-vs1", 0, 50, true),
        "a value was accepted as a value set of the release");
    assertEquals("hash-vs1", absent.versionId());
    assertInstanceOf(HierarchyLookup.TermNotHeld.class,
        service.hierarchy("VSC", VS + "protein", null, 0, 50, true));
  }

  @Test
  public void aValueSetTheReleaseLacksIsNotInTheRelease() throws Exception {
    assertInstanceOf(HierarchyLookup.TermNotInRelease.class,
        service.hierarchy("VSC", VS + "no-such-set", "hash-vs1", 0, 50, true));
    assertInstanceOf(HierarchyLookup.ReleaseNotHeld.class,
        service.hierarchy("VSC", VS + "analyte-class", "hash-nonesuch", 0, 50, true));
  }

  @Test
  public void anOntologyHoldsNoValueSet() throws Exception {
    assertInstanceOf(HierarchyLookup.NotValueSetCollection.class,
        service.hierarchy("EX", BASE + "mammal", "hash-v1", 0, 50, true),
        "a class with subclasses was accepted as a value set");
  }

  @Test
  public void corpusAndScopedTermsSearchRankFoldedHitsByPriorAndDefiningOntology() throws Exception {
    // Give OTHER a much higher prior than EX; EX comes first alphabetically, OTHER should win the fold.
    catalog.replaceBasePrefixes("raw_namespace", List.of(
        new CatalogStore.OntologyBasePrefix("EX", BASE, "raw_namespace", "2026-12-11T00:00:00Z"),
        new CatalogStore.OntologyBasePrefix("OTHER", "http://other/", "raw_namespace", "2026-12-11T00:00:00Z")));
    catalog.upsertPriors(List.of(
        new CatalogStore.OntologyPrior("EX", 0.25, false, "{}", "v1", "2026-12-11T00:00:00Z"),
        new CatalogStore.OntologyPrior("OTHER", 0.90, false, "{}", "v1", "2026-12-11T00:00:00Z")));

    // Corpus-wide (indexed) Terms tab: OTHER leads EX for the shared "Cat" fold.
    var indexed = withIndex();
    var corpusResp = indexed.search(request("Cat", List.of("class"), List.of()));
    List<ClassHit> corpusClasses = hits(corpusResp, "class");
    List<String> catOnts = corpusClasses.stream()
        .filter(h -> "Cat".equals(h.termLabel()))
        .map(ClassHit::sourceAcronym)
        .toList();
    assertEquals(List.of("OTHER", "EX"), catOnts);

    // Scoped (snapshot) path agrees on the same fold.
    var scopedResp = service.search(request("Cat", List.of("class"), List.of(
        new SourceSelector("bioportal", "EX", new VersionSelector("hash-v2")),
        new SourceSelector("bioportal", "OTHER", null))));
    List<ClassHit> scopedClasses = hits(scopedResp, "class");
    List<String> scopedCatOnts = scopedClasses.stream()
        .filter(h -> "Cat".equals(h.termLabel()))
        .map(ClassHit::sourceAcronym)
        .toList();
    assertEquals(List.of("OTHER", "EX"), scopedCatOnts);

    // Ranking toggle disabled restores alphabetical order inside the fold.
    var disabled = new VersionAwareSearchService(provider, null, false, false);
    var disabledResp = disabled.search(request("Cat", List.of("class"), List.of(
        new SourceSelector("bioportal", "EX", new VersionSelector("hash-v2")),
        new SourceSelector("bioportal", "OTHER", null))));
    List<ClassHit> disabledClasses = hits(disabledResp, "class");
    List<String> disabledCatOnts = disabledClasses.stream()
        .filter(h -> "Cat".equals(h.termLabel()))
        .map(ClassHit::sourceAcronym)
        .toList();
    assertEquals(List.of("EX", "OTHER"), disabledCatOnts);
  }

  @Test
  public void corpusAndScopedBranchSearchRankFoldedBranchesByPriorAndBreadth() throws Exception {
    // Build a second branch snapshot under OTHER with a broader "Animal" branch (5 descendants vs EX's 3)
    // and higher prior; OTHER should beat EX alphabetically on both corpus-wide and source-scoped branch search.
    try (SearchIndexStore branchIndex = SearchIndexStore.openInMemory()) {
      branchIndex.initSchema();
      branchIndex.replaceOntology("EX", "hash-v2", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", BASE + "animal", "Animal", false, null, true, 1, null, null, "An animal"),
          new SearchIndexStore.IndexedTerm("EX", BASE + "animal_broad", "Animal", false, null, true, 20, null, null, "Broad animal")),
          java.util.Map.of());
      branchIndex.replaceOntology("OTHER", "hash-o1", "now", List.of(
          new SearchIndexStore.IndexedTerm("OTHER", "http://other/animal", "Animal", false, null, true, 500, null, null, "Other animal")),
          java.util.Map.of());
      branchIndex.rebuildFullText();

      // Also add a snapshot version on OTHER with an Animal branch (6 descendants) to test source-scoped branchHits.
      Path otherBranch = tempDir.resolve("OTHER_branch.sqlite");
      try (SnapshotStore store = SnapshotStore.openFile(otherBranch.toString())) {
        store.initSchema();
        store.addConcept("http://other/animal", "Animal");
        for (int i = 0; i < 6; i++) {
          store.addConcept("http://other/a" + i, "Sub " + i);
          store.addEdge("http://other/a" + i, "http://other/animal", "rdfs:subClassOf");
        }
        store.addDefinitions(List.of(
            new SnapshotStore.DefinitionRow("http://other/animal", "IAO:0000115", "en", "An animal branch.")));
        store.materialize();
      }
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-ob", "OTHER", "2.0", "2026-01-01",
          "2026-01-02T00:00:00Z", "OWL", "subsumption", 7, 6, otherBranch.toString(), "other", "open"));

      catalog.replaceBasePrefixes("raw_namespace", List.of(
          new CatalogStore.OntologyBasePrefix("EX", BASE, "raw_namespace", "2026-12-11T00:00:00Z"),
          new CatalogStore.OntologyBasePrefix("OTHER", "http://other/", "raw_namespace", "2026-12-11T00:00:00Z")));
      catalog.upsertPriors(List.of(
          new CatalogStore.OntologyPrior("EX", 0.85, false, "{}", "v1", "2026-12-11T00:00:00Z"),
          new CatalogStore.OntologyPrior("OTHER", 0.82, false, "{}", "v1", "2026-12-11T00:00:00Z")));

      var indexed = new VersionAwareSearchService(provider, branchIndex);
      var resp = indexed.search(request("Animal", List.of("branch"), List.of()));
      List<BranchHit> branchHits = hits(resp, "branch");
      // OTHER (0.82 + ~0.135 breadth) beats EX broad (0.85 + ~0.065) which beats EX stub (0.85 + 0.0).
      assertEquals(List.of("http://other/animal", BASE + "animal_broad", BASE + "animal"),
          branchHits.stream().map(BranchHit::termBaseIri).toList());

      // Source-scoped snapshot path agrees: OTHER (hasDef + 6 descendants) beats EX (no def on v2 Animal, 4 descendants).
      var scopedResp = service.search(request("Animal", List.of("branch"), List.of(
          new SourceSelector("bioportal", "EX", new VersionSelector("hash-v2")),
          new SourceSelector("bioportal", "OTHER", new VersionSelector("hash-ob")))));
      List<BranchHit> scopedBranches = hits(scopedResp, "branch");
      assertEquals(List.of("OTHER", "EX"),
          scopedBranches.stream().map(BranchHit::sourceAcronym).toList());

      // Disabled ranking falls back to alphabetical (EX before OTHER) on both paths.
      var disabled = new VersionAwareSearchService(provider, branchIndex, false, false);
      List<BranchHit> alpha = hits(disabled.search(request("Animal", List.of("branch"), List.of())), "branch");
      assertEquals(List.of("EX", "EX", "OTHER"), alpha.stream().map(BranchHit::sourceAcronym).toList());
      List<BranchHit> scopedAlpha = hits(disabled.search(request("Animal", List.of("branch"), List.of(
          new SourceSelector("bioportal", "EX", new VersionSelector("hash-v2")),
          new SourceSelector("bioportal", "OTHER", new VersionSelector("hash-ob"))))), "branch");
      assertEquals(List.of("EX", "OTHER"), scopedAlpha.stream().map(BranchHit::sourceAcronym).toList());
    }
  }

  @Test
  public void ontologiesTabRanksBySizeDampenedFitAndPriorWhileNarrowingStaysByMatches() throws Exception {
    try (SearchIndexStore ontIndex = SearchIndexStore.openInMemory()) {
      ontIndex.initSchema();
      // EX (small focused ontology: 3 matches out of 20 classes, higher prior) vs OTHER (megavocab: 10 matches out of 500,000 classes, lower prior).
      ontIndex.replaceOntology("EX", "hash-v2", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", BASE + "t1", "melanoma a", false, null, false, 0),
          new SearchIndexStore.IndexedTerm("EX", BASE + "t2", "melanoma b", false, null, false, 0),
          new SearchIndexStore.IndexedTerm("EX", BASE + "t3", "melanoma c", false, null, false, 0)),
          java.util.Map.of());
      List<SearchIndexStore.IndexedTerm> otherTerms = new java.util.ArrayList<>();
      for (int i = 0; i < 10; i++) {
        otherTerms.add(new SearchIndexStore.IndexedTerm("OTHER", "http://other/m" + i, "melanoma " + i, false, null, false, 0));
      }
      ontIndex.replaceOntology("OTHER", "hash-o1", "now", otherTerms, java.util.Map.of());
      ontIndex.rebuildFullText();

      String ts = "2026-12-11T00:00:00Z";
      catalog.upsertPriors(List.of(
          new CatalogStore.OntologyPrior("EX", 0.85, false, "{}", "v1", ts),
          new CatalogStore.OntologyPrior("OTHER", 0.45, false, "{}", "v1", ts)));
      catalog.upsertSignals(List.of(
          new CatalogStore.OntologySignal("EX", "local", "snapshot_class_count", "", 20, ts),
          new CatalogStore.OntologySignal("EX", "local", "snapshot_native_count", "", 20, ts),
          new CatalogStore.OntologySignal("OTHER", "local", "snapshot_class_count", "", 500_000, ts),
          new CatalogStore.OntologySignal("OTHER", "local", "snapshot_native_count", "", 100_000, ts)));

      // Ranked Ontologies tab (byMatches = false): focused EX beats bloated OTHER.
      var indexed = new VersionAwareSearchService(provider, ontIndex);
      List<OntologyHit> byRelevance = hits(indexed.search(request("melanoma", List.of("ontology"), List.of())), "ontology");
      assertEquals(List.of("EX", "OTHER"), byRelevance.stream().map(OntologyHit::sourceAcronym).toList());

      // Narrowing panel (ontologyOrder = "matches"): still orders by raw matchCount DESC (OTHER=10 > EX=3).
      SearchRequest byMatchesReq = new SearchRequest("melanoma", List.of("ontology"), List.of(), null,
          null, SearchRequest.ORDER_BY_MATCHES, null, null);
      List<OntologyHit> byMatches = hits(indexed.search(byMatchesReq), "ontology");
      assertEquals(List.of("OTHER", "EX"), byMatches.stream().map(OntologyHit::sourceAcronym).toList());

      // Ranking disabled falls back to raw matchCount DESC (OTHER=10 > EX=3).
      var disabled = new VersionAwareSearchService(provider, ontIndex, false, false);
      List<OntologyHit> legacy = hits(disabled.search(request("melanoma", List.of("ontology"), List.of())), "ontology");
      assertEquals(List.of("OTHER", "EX"), legacy.stream().map(OntologyHit::sourceAcronym).toList());
    }
  }

  @Test
  public void returnsAndMatchesNotationAcrossSearchAndHierarchy() throws Exception {
    try (SearchIndexStore notIndex = SearchIndexStore.openInMemory()) {
      notIndex.initSchema();
      notIndex.replaceOntology("EX", "hash-v2", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", BASE + "animal", "Animal",
              false, null, true, 1, null, null, "An animal", "AN-1"),
          new SearchIndexStore.IndexedTerm("EX", BASE + "cat", "Cat",
              false, null, false, 0, BASE + "animal", "Animal", "A feline", "CAT-42")),
          java.util.Map.of());
      notIndex.rebuildFullText();

      var indexed = new VersionAwareSearchService(provider, notIndex);
      SearchResponse resp = indexed.search(request("cat-42", List.of("class"), List.of()));
      List<ClassHit> classHits = hits(resp, "class");
      assertEquals(1, classHits.size());
      assertEquals(SearchResponse.MATCH_IDENTIFIER, classHits.get(0).matchType());
      assertEquals("CAT-42", classHits.get(0).notation());

      SearchResponse branchResp = indexed.search(request("an-1", List.of("branch"), List.of()));
      List<BranchHit> branchHits = hits(branchResp, "branch");
      assertEquals(1, branchHits.size());
      assertEquals(SearchResponse.MATCH_IDENTIFIER, branchHits.get(0).matchType());
      assertEquals("AN-1", branchHits.get(0).notation());
    }

    // Snapshot path (pinned version) + hierarchy
    try (SnapshotStore ex = SnapshotStore.openFile(requireNonNull(catalog.resolveVersion("EX", "hash-v2").orElseThrow().filePath()))) {
      ex.initSchema();
      ex.addNotations(List.of(
          new SnapshotStore.NotationRow(BASE + "mammal", "skos:notation", "MAM-1"),
          new SnapshotStore.NotationRow(BASE + "cat", "oboInOwl:id", "EX:CAT-42")));
    }
    SearchRequest pinnedReq = request("ex:cat-42", List.of("class"), List.of(
        new SourceSelector("bioportal", "EX", new VersionSelector("hash-v2"))));
    List<ClassHit> pinnedClasses = hits(service.search(pinnedReq), "class");
    assertEquals(1, pinnedClasses.size());
    assertEquals(SearchResponse.MATCH_IDENTIFIER, pinnedClasses.get(0).matchType());
    assertEquals("EX:CAT-42", pinnedClasses.get(0).notation());

    var lookup = service.hierarchy("EX", BASE + "mammal", "hash-v2", 0, 10, false);
    HierarchyResponse hier = ((HierarchyLookup.Found) lookup).hierarchy();
    assertEquals("MAM-1", hier.notation());
    assertEquals("EX:CAT-42", requireNonNull(hier.children()).stream()
        .filter(c -> c.termIri().equals(BASE + "cat")).findFirst().orElseThrow().notation());
  }
}
