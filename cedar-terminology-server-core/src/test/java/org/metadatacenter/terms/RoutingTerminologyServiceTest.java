package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.Ontology;
import org.metadatacenter.terms.domainObjects.OntologyClass;
import org.metadatacenter.terms.domainObjects.OntologyDetails;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.domainObjects.TreeNode;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.util.ValueSetIds;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Verifies the router's dispatch: local when available and implemented, remote otherwise —
 * including fallback when the local backend answers a routed call with UnsupportedOperationException.
 */
public class RoutingTerminologyServiceTest {
  private static final String UNUSED_API_KEY = "unused";

  private static final String EX = "EX";
  private static final String REMOTE = "REMOTE";

  private SnapshotStore store;
  private RoutingTerminologyService router;

  private static String iri(String s) {
    return "http://ex/" + s;
  }

  /**
   * A remote backend that returns a recognizable sentinel for the two operations exercised here
   * and throws for everything else. Built with a dynamic proxy to avoid stubbing ~45 methods.
   */
  private static ITerminologyService sentinelRemote() {
    return (ITerminologyService) Proxy.newProxyInstance(
        RoutingTerminologyServiceTest.class.getClassLoader(),
        new Class[]{ITerminologyService.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getClassTree" -> List.of(new TreeNode(null, null, null, null, REMOTE, null, false, null, false));
          case "findClass", "findRegularClass" ->
              new OntologyClass(REMOTE, iri("remote"), REMOTE, null, REMOTE, null, null, null, null, false, null, false);
          case "search", "integratedSearch" -> new PagedResults<>(1, false,
              List.of(new SearchResult(REMOTE, iri("remote"), null, "OntologyClass", REMOTE, null, null, REMOTE, null,
                  null)));
          default -> throw new UnsupportedOperationException("remote stub does not implement " + method.getName());
        });
  }

  @BeforeEach
  public void setUp() throws Exception {
    store = SnapshotStore.openInMemory();
    store.initSchema();
    store.addConcept(iri("mammal"), "Mammal");
    store.addConcept(iri("dog"), "Dog");
    store.addConcept(iri("cat"), "Cat");
    store.addEdge(iri("dog"), iri("mammal"), "rdfs:subClassOf");
    store.addEdge(iri("cat"), iri("mammal"), "rdfs:subClassOf");
    store.materialize();

    SqliteTerminologyService local = new SqliteTerminologyService(
        ontology -> EX.equals(ontology) ? Optional.of(store) : Optional.empty());
    router = new RoutingTerminologyService(sentinelRemote(), local, local::isAvailable);
  }

  @AfterEach
  public void tearDown() throws Exception {
    store.close();
  }

  @Test
  public void availableAndImplemented_servedByLocal() throws Exception {
    OntologyClass dog = router.findClass(iri("dog"), EX, UNUSED_API_KEY);
    assertEquals("Dog", requireNonNull(dog).getPrefLabel()); // local data, not the REMOTE sentinel
  }

  @Test
  public void availableButUnimplemented_fallsBackToRemote() throws Exception {
    // local throws UnsupportedOperationException for getClassTree -> router falls back to remote
    List<TreeNode> tree = router.getClassTree(iri("dog"), EX, false, UNUSED_API_KEY);
    assertEquals(REMOTE, tree.get(0).getPrefLabel());
  }

  @Test
  public void unavailableOntology_servedByRemote() throws Exception {
    OntologyClass c = router.findClass(iri("dog"), "OTHER", UNUSED_API_KEY);
    assertEquals(REMOTE, requireNonNull(c).getPrefLabel());
  }

  @Test
  public void localChildren_servedByLocal() throws Exception {
    assertEquals(Integer.valueOf(2), router.getClassChildren(iri("mammal"), EX, 1, 50, UNUSED_API_KEY).getTotalCount());
  }

  /* search routing — the seam the equivalence harness relies on */

  private static List<String> ldIds(PagedResults<SearchResult> r) {
    return r.getCollection().stream().map(SearchResult::getLdId).collect(Collectors.toList());
  }

  @Test
  public void searchScopedToOneLocalOntology_servedByLocal() throws Exception {
    // Labels containing "a" in EX: Cat, Mammal — from the local store, not the REMOTE sentinel.
    PagedResults<SearchResult> r = router.search("a", List.of("classes"), List.of(EX), false, null, null, 0, 1, 50,
        false, false, UNUSED_API_KEY, ValueSetIds.NONE);
    assertEquals(List.of(iri("cat"), iri("mammal")), ldIds(r));
  }

  @Test
  public void branchSearchInLocalOntology_servedByLocal() throws Exception {
    // The branch is the root's descendants (cat, dog); the root mammal is excluded. "a" matches Cat.
    PagedResults<SearchResult> r = router.search("a", List.of("classes"), List.of(), false, EX, iri("mammal"), 0, 1, 50,
        false, false, UNUSED_API_KEY, ValueSetIds.NONE);
    assertEquals(List.of(iri("cat")), ldIds(r));
  }

  @Test
  public void leafRetrievalStaysLocalBecauseBioPortalCannotListLeaves() throws Exception {
    String branch = "{\"ontologies\":[],\"valueSets\":[],\"classes\":[],\"branches\":[{\"acronym\":\"EX\","
        + "\"uri\":\"" + iri("mammal") + "\",\"operator\":\"%s\"}]}";
    ValueConstraints leaves = new ObjectMapper().readValue(branch.formatted("descendant-leaf"), ValueConstraints.class);
    assertEquals(List.of(iri("cat"), iri("dog")), ldIds(router.integratedRetrieve(leaves, 1, 50, UNUSED_API_KEY)));
    ValueConstraints below = new ObjectMapper().readValue(branch.formatted("descendant-of"), ValueConstraints.class);
    UnsupportedOperationException remote = assertThrows(UnsupportedOperationException.class,
        () -> router.integratedRetrieve(below, 1, 50, UNUSED_API_KEY));
    assertTrue(String.valueOf(remote.getMessage()).contains("remote stub"), "an unpinned branch goes to BioPortal");
  }

  @Test
  public void searchAcrossMultipleSources_servedByRemote() throws Exception {
    PagedResults<SearchResult> r = router.search("a", List.of("classes"), List.of(EX, "OTHER"), false, null, null, 0,
        1, 50, false, false, UNUSED_API_KEY, ValueSetIds.NONE);
    assertEquals(REMOTE, r.getCollection().get(0).getPrefLabel());
  }

  @Test
  public void searchNonClassScopeInLocalOntology_fallsBackToRemote() throws Exception {
    // Single local source, but a value-set scope the local backend cannot serve -> remote sentinel.
    PagedResults<SearchResult> r = router.search("a", List.of("value_sets"), List.of(EX), false, null, null, 0, 1, 50,
        false, false, UNUSED_API_KEY, ValueSetIds.NONE);
    assertEquals(REMOTE, r.getCollection().get(0).getPrefLabel());
  }

  @Test
  public void searchInNonLocalOntology_servedByRemote() throws Exception {
    PagedResults<SearchResult> r = router.search("a", List.of("classes"), List.of("OTHER"), false, null, null, 0, 1,
        50, false, false, UNUSED_API_KEY, ValueSetIds.NONE);
    assertEquals(REMOTE, r.getCollection().get(0).getPrefLabel());
  }


  private RoutingTerminologyService withRemoteAnswer(PagedResults<SearchResult> answer, boolean localOnly) {
    ITerminologyService remote = (ITerminologyService) Proxy.newProxyInstance(
        getClass().getClassLoader(), new Class[]{ITerminologyService.class}, (proxy, method, args) -> {
          assertEquals("search", method.getName());
          return answer;
        });
    SqliteTerminologyService local = new SqliteTerminologyService(
        ontology -> EX.equals(ontology) ? Optional.of(store) : Optional.empty());
    return new RoutingTerminologyService(remote, local, local::isAvailable, localOnly);
  }

  private PagedResults<SearchResult> mixedSearch(RoutingTerminologyService service, int page) throws Exception {
    return service.search("a", List.of("classes", "values"), List.of(EX), true, null, null, 0,
        page, 1, false, false, UNUSED_API_KEY, () -> { throw new AssertionError("Must not fetch value-set IDs"); });
  }

  @Test
  public void emptyRemoteValuesSearchFallsBackToLocalClassesWithPaging() throws Exception {
    var fallback = withRemoteAnswer(new PagedResults<>(0, false, List.of()), false);
    var first = mixedSearch(fallback, 1);
    assertEquals(List.of(iri("cat")), ldIds(first));
    assertEquals(2, first.getTotalCount());
    assertTrue(first.hasNextPage());
    assertEquals(List.of(iri("mammal")), ldIds(mixedSearch(fallback, 2)));
    assertEquals(List.of(), ldIds(mixedSearch(fallback, 3)));
  }

  @Test
  public void remoteValuesAndTheirOrderingRemainUnchanged() throws Exception {
    var value = new SearchResult("value", iri("value"), null, "Value", "Remote value", null, null, EX, null, null);
    var answer = new PagedResults<>(1, false, List.of(value));
    org.junit.jupiter.api.Assertions.assertSame(answer, mixedSearch(withRemoteAnswer(answer, false), 1));
    assertEquals(List.of(iri("remote")), ldIds(mixedSearch(router, 1)));
  }

  @Test
  public void unknownPartialAndBeyondLastRemotePagesDoNotFallBack() throws Exception {
    for (Integer total : java.util.Arrays.asList(null, 1, 20)) {
      var answer = new PagedResults<SearchResult>(total, false, List.of());
      org.junit.jupiter.api.Assertions.assertSame(answer, mixedSearch(withRemoteAnswer(answer, false), 2));
    }
    var capped = new PagedResults<SearchResult>(0, false, List.of());
    capped.setCountCapped(true);
    org.junit.jupiter.api.Assertions.assertSame(capped, mixedSearch(withRemoteAnswer(capped, false), 1));
    var more = new PagedResults<SearchResult>(0, true, List.of());
    org.junit.jupiter.api.Assertions.assertSame(more, mixedSearch(withRemoteAnswer(more, false), 1));
  }

  @Test
  public void emptyRemoteFallbackDoesNotBroadenOtherSearchShapes() throws Exception {
    var empty = new PagedResults<SearchResult>(0, false, List.of());
    var fallback = withRemoteAnswer(empty, false);
    for (List<String> scope : List.of(List.of("values"), List.of("all"), List.of("value_sets"),
        List.of("classes", "values", "properties"))) {
      org.junit.jupiter.api.Assertions.assertSame(empty, fallback.search("a", scope, List.of(EX), false,
          null, null, 0, 1, 50, false, false, UNUSED_API_KEY, ValueSetIds.NONE));
    }
    for (List<String> sources : List.of(List.of(EX, "OTHER"), List.of("OTHER"), List.<String>of())) {
      org.junit.jupiter.api.Assertions.assertSame(empty, fallback.search("a", List.of("classes", "values"),
          sources, false, null, null, 0, 1, 50, false, false, UNUSED_API_KEY, ValueSetIds.NONE));
    }
    org.junit.jupiter.api.Assertions.assertSame(empty, fallback.search("a", List.of("classes", "values"),
        List.of(EX), false, EX, iri("mammal"), 0, 1, 50, false, false, UNUSED_API_KEY, ValueSetIds.NONE));
    assertThrows(UnsupportedOperationException.class, () -> mixedSearch(withRemoteAnswer(empty, true), 1));
  }

  @Test
  public void remoteFailureIsNotConvertedToAnEmptySearch() {
    ITerminologyService failed = (ITerminologyService) Proxy.newProxyInstance(
        getClass().getClassLoader(), new Class[]{ITerminologyService.class}, (proxy, method, args) -> {
          throw new java.io.IOException("BioPortal unavailable");
        });
    SqliteTerminologyService local = new SqliteTerminologyService(ontology -> Optional.of(store));
    assertThrows(java.io.IOException.class, () -> mixedSearch(
        new RoutingTerminologyService(failed, local, local::isAvailable), 1));
  }

  /* integratedSearch routing — the CEE surface */

  private static final ObjectMapper VC = new ObjectMapper()
      .setVisibility(new ObjectMapper().getVisibilityChecker().withFieldVisibility(JsonAutoDetect.Visibility.ANY));

  private ValueConstraints vc(String json) throws Exception {
    return VC.readValue(json, ValueConstraints.class);
  }

  @Test
  public void integratedSearchInLocalOntology_servedByLocal() throws Exception {
    // Empty text enumerates the local ontology (mammal, dog, cat) — not the REMOTE sentinel.
    PagedResults<SearchResult> r = router.integratedSearch(Optional.empty(),
        vc("{\"ontologies\":[{\"acronym\":\"" + EX + "\"}]}"), 1, 50, UNUSED_API_KEY);
    assertEquals(Integer.valueOf(3), r.getTotalCount());
  }

  @Test
  public void integratedSearchWithLocalValueSet_servedByLocal() throws Exception {
    // A value set whose collection (EX) is served locally: its values are the value-set class's
    // children (mammal -> cat, dog), from the snapshot, not the REMOTE sentinel.
    PagedResults<SearchResult> r = router.integratedSearch(Optional.empty(),
        vc("{\"valueSets\":[{\"vsCollection\":\"" + EX + "\",\"uri\":\"" + iri("mammal") + "\"}]}"), 1, 50, UNUSED_API_KEY);
    assertEquals(List.of(iri("cat"), iri("dog")), ldIds(r));
  }

  @Test
  public void integratedSearchWithNonLocalValueSet_servedByRemote() throws Exception {
    // A value set whose collection is not local falls through to BioPortal.
    PagedResults<SearchResult> r = router.integratedSearch(Optional.of("x"), vc("{\"valueSets\":[{}]}"), 1, 50, UNUSED_API_KEY);
    assertEquals(REMOTE, r.getCollection().get(0).getPrefLabel());
  }

  @Test
  public void integratedSearchInNonLocalOntology_servedByRemote() throws Exception {
    PagedResults<SearchResult> r = router.integratedSearch(Optional.of("x"),
        vc("{\"ontologies\":[{\"acronym\":\"OTHER\"}]}"), 1, 50, UNUSED_API_KEY);
    assertEquals(REMOTE, r.getCollection().get(0).getPrefLabel());
  }

  /* version-pin routing — a pinned (frozen) read must never be silently downgraded to remote latest */

  /**
   * A local backend serving EX, but only at the pinned version "good"; any other explicit pin misses.
   * The default {@code SnapshotProvider} ignores the version, so a version-aware one is built by hand.
   */
  private RoutingTerminologyService pinAwareRouter() {
    SqliteTerminologyService local = new SqliteTerminologyService(new SqliteTerminologyService.SnapshotProvider() {
      @Override
      public Optional<SnapshotStore> forOntology(@Nullable String ontology) {
        return EX.equals(ontology) ? Optional.of(store) : Optional.empty();
      }

      @Override
      public Optional<SnapshotStore> forOntology(@Nullable String ontology, @Nullable String version) {
        if (!EX.equals(ontology)) {
          return Optional.empty();
        }
        boolean unpinnedOrKnown =
            version == null || version.isBlank() || "latest".equals(version) || "good".equals(version);
        return unpinnedOrKnown ? Optional.of(store) : Optional.empty();
      }
    });
    return new RoutingTerminologyService(sentinelRemote(), local, local::isAvailable);
  }

  @Test
  public void integratedSearchWithResolvablePin_servedByLocal() throws Exception {
    // A pin the local store can honor resolves locally (the three EX concepts), not the REMOTE sentinel.
    PagedResults<SearchResult> r = pinAwareRouter().integratedSearch(Optional.empty(),
        vc("{\"ontologies\":[{\"acronym\":\"" + EX + "\",\"version\":\"good\"}]}"), 1, 50, UNUSED_API_KEY);
    assertEquals(Integer.valueOf(3), r.getTotalCount());
  }

  @Test
  public void integratedSearchWithUnresolvablePin_failsLoud() {
    // The reviewer's case: EX is served locally, but the pinned snapshot is absent. This must fail loud,
    // NOT fall back to BioPortal (which serves latest and would silently break the frozen read).
    assertThrows(PinnedVersionUnavailableException.class, () -> pinAwareRouter().integratedSearch(Optional.empty(),
        vc("{\"ontologies\":[{\"acronym\":\"" + EX + "\",\"version\":\"absent-snapshot\"}]}"), 1, 50, UNUSED_API_KEY));
  }

  @Test
  public void integratedSearchWithPinOnNonLocalOntology_failsLoud() {
    // The pinned source is not served locally at all; remote would serve latest. Fail loud instead of
    // returning the REMOTE sentinel.
    assertThrows(PinnedVersionUnavailableException.class, () -> router.integratedSearch(Optional.empty(),
        vc("{\"ontologies\":[{\"acronym\":\"OTHER\",\"version\":\"deadbeef\"}]}"), 1, 50, UNUSED_API_KEY));
  }

  /* sourceSystem routing — a non-BioPortal source is served locally or reported unavailable, never proxied */

  @Test
  public void integratedSearchNonBioPortalSourceNotLocal_unavailableNotRemote() throws Exception {
    // OTHER names a non-BioPortal source and is not served locally: return no results rather than proxy
    // BioPortal (which would answer with a different source's content).
    PagedResults<SearchResult> r = router.integratedSearch(Optional.of("x"),
        vc("{\"ontologies\":[{\"acronym\":\"OTHER\",\"sourceSystem\":\"agroportal\"}]}"), 1, 50, UNUSED_API_KEY);
    assertEquals(Integer.valueOf(0), r.getTotalCount());
    assertTrue(r.getCollection().isEmpty());
  }

  @Test
  public void integratedSearchNonBioPortalSourceServedLocally_servedByLocal() throws Exception {
    // A non-BioPortal source is routed to local only when explicitly served under that sourceSystem
    // (a BioPortal-only local snapshot must NOT answer an agroportal request).
    PagedResults<SearchResult> wrongSystem = router.integratedSearch(Optional.empty(),
        vc("{\"ontologies\":[{\"acronym\":\"" + EX + "\",\"sourceSystem\":\"agroportal\"}]}"), 1, 50, UNUSED_API_KEY);
    assertEquals(Integer.valueOf(0), wrongSystem.getTotalCount());

    SqliteTerminologyService agroLocal = new SqliteTerminologyService(new SqliteTerminologyService.SnapshotProvider() {
      @Override public Optional<SnapshotStore> forOntology(@Nullable String ontology) { return Optional.empty(); }
      @Override public Optional<SnapshotStore> forOntology(@Nullable String sourceSystem, @Nullable String ontology, @Nullable String version) {
        return "agroportal".equals(sourceSystem) && EX.equals(ontology) ? Optional.of(store) : Optional.empty();
      }
    });
    RoutingTerminologyService agroRouter = new RoutingTerminologyService(sentinelRemote(), agroLocal,
        new RoutingTerminologyService.LocalAvailability() {
          @Override public boolean isLocal(String ontology) { return false; }
          @Override public boolean isLocal(@Nullable String sourceSystem, String ontology) {
            return agroLocal.isAvailable(sourceSystem, ontology);
          }
        });
    PagedResults<SearchResult> r = agroRouter.integratedSearch(Optional.empty(),
        vc("{\"ontologies\":[{\"acronym\":\"" + EX + "\",\"sourceSystem\":\"agroportal\"}]}"), 1, 50, UNUSED_API_KEY);
    assertEquals(Integer.valueOf(3), r.getTotalCount());
    assertEquals("agroportal", r.getCollection().get(0).getSourceSystem());
  }

  /* localOnly — the strict mode the equivalence harness runs under */

  private RoutingTerminologyService strictRouter() {
    SqliteTerminologyService local = new SqliteTerminologyService(
        ontology -> EX.equals(ontology) ? Optional.of(store) : Optional.empty());
    return new RoutingTerminologyService(sentinelRemote(), local, local::isAvailable, true);
  }

  @Test
  public void localOnly_localOntologyDoesNotFallBack() {
    // getClassTree is unimplemented locally; strict mode must propagate, not return the REMOTE tree.
    assertThrows(UnsupportedOperationException.class,
        () -> strictRouter().getClassTree(iri("dog"), EX, false, UNUSED_API_KEY));
  }

  @Test
  public void localOnly_nonLocalOntologyStillUsesRemote() throws Exception {
    // localOnly only forbids fallback for locally-served ontologies; others are unaffected.
    assertEquals(REMOTE, requireNonNull(strictRouter().findClass(iri("dog"), "OTHER", UNUSED_API_KEY)).getPrefLabel());
  }

  /* findAllOntologies — the ontology-list endpoint the picker reads */

  private static final String BP = "https://data.bioontology.org/ontologies/";

  /** A remote whose findAllOntologies returns a fixed registry; throws for anything else. */
  private static ITerminologyService remoteListing(List<Ontology> registry) {
    return (ITerminologyService) Proxy.newProxyInstance(
        RoutingTerminologyServiceTest.class.getClassLoader(),
        new Class[]{ITerminologyService.class},
        (proxy, method, args) -> {
          if ("findAllOntologies".equals(method.getName())) {
            return registry;
          }
          throw new UnsupportedOperationException(method.getName());
        });
  }

  /** A local backend that reports {@code served} as the ontologies it versions. */
  private static SqliteTerminologyService localListing(List<Ontology> served) {
    return new SqliteTerminologyService(new SqliteTerminologyService.SnapshotProvider() {
      @Override
      public Optional<SnapshotStore> forOntology(@Nullable String ontology) {
        return Optional.empty();
      }

      @Override
      public List<Ontology> ontologies() {
        return served;
      }
    });
  }

  @Test
  public void findAllOntologies_partialCutover_unionsRemoteRegistryWithLocal() throws Exception {
    // localOnly=false is an incremental cutover: BioPortal is still the source for everything not
    // migrated, so the list must be the full remote registry, plus any locally-served ontology
    // BioPortal omits — not just the allowlist. For an ontology present in both, BioPortal's metadata
    // must win: its display name ("Human Disease Ontology") is what the picker shows; the catalog's
    // bare-acronym name would degrade the label.
    Ontology remoteDoid = new Ontology("DOID", BP + "DOID", "Human Disease Ontology", false, null);
    Ontology remoteGo = new Ontology("GO", BP + "GO", "Gene Ontology", false, null);
    Ontology localDoid = new Ontology("DOID", BP + "DOID", "DOID", false, null);      // catalog name = acronym
    Ontology localOnly = new Ontology("LOCAL", BP + "LOCAL", "A Local-only Ontology", false, null);
    RoutingTerminologyService r = new RoutingTerminologyService(
        remoteListing(List.of(remoteDoid, remoteGo)), localListing(List.of(localDoid, localOnly)),
        acr -> "DOID".equals(acr) || "LOCAL".equals(acr), false);

    List<Ontology> all = r.findAllOntologies(false, UNUSED_API_KEY);
    // Full remote registry, plus the local-only ontology appended.
    assertEquals(List.of("DOID", "GO", "LOCAL"), all.stream().map(Ontology::getId).collect(Collectors.toList()));
    // BioPortal's richer name wins for the ontology present in both — not the catalog's bare acronym.
    assertEquals("Human Disease Ontology",
        all.stream().filter(o -> "DOID".equals(o.getId())).findFirst().orElseThrow().getName());
  }

  private static Ontology listed(String acronym, boolean hasSubmissions, @Nullable Integer classes) {
    OntologyDetails details = new OntologyDetails();
    details.setHasSubmissions(hasSubmissions);
    if (classes != null) {
      details.recordClassCount(classes);
    }
    return new Ontology(acronym, BP + acronym, acronym + " by name", false, details);
  }

  @Test
  public void findAllOntologies_partialCutover_countsTheClassesOfTheLocalRelease() throws Exception {
    // The values this server offers come from the local release, so its count wins over BioPortal's.
    Ontology bare = new Ontology("BARE", BP + "BARE", "BARE by name", false, null);
    RoutingTerminologyService r = new RoutingTerminologyService(
        remoteListing(List.of(listed("DOID", true, 99), listed("GO", true, null), listed("NONE", true, null), bare)),
        localListing(List.of(listed("DOID", true, 5), listed("NONE", true, null), listed("BARE", true, 7))),
        acr -> !"GO".equals(acr), false);

    var counts = new LinkedHashMap<String, String>();
    for (Ontology o : r.findAllOntologies(false, UNUSED_API_KEY)) {
      OntologyDetails details = requireNonNull(o.getDetails());
      counts.put(o.getId(), details.getMetricsAvailable() ? String.valueOf(details.getNumberOfClasses()) : "unknown");
    }
    assertEquals(Map.of("DOID", "5", "GO", "unknown", "NONE", "unknown", "BARE", "7"), counts);
  }

  @Test
  public void findClassCounts_asksBioPortalUnlessTheServerIsLocalOnly() throws Exception {
    ITerminologyService remote = (ITerminologyService) Proxy.newProxyInstance(
        getClass().getClassLoader(), new Class[]{ITerminologyService.class}, (p, m, a) -> {
          if ("findClassCounts".equals(m.getName())) {
            return Map.of("GO", 3);
          }
          throw new UnsupportedOperationException(m.getName());
        });
    assertEquals(Map.of("GO", 3), new RoutingTerminologyService(
        remote, localListing(List.of()), acr -> true, false).findClassCounts(UNUSED_API_KEY));
    assertEquals(Map.of(), new RoutingTerminologyService(
        remote, localListing(List.of()), acr -> true, true).findClassCounts(UNUSED_API_KEY));
  }

  @Test
  public void perEndpoint_rootsBrowseFromRemoteWhileSearchStaysLocal() throws Exception {
    // EX is served locally (search/children), but its roots are NOT browse-local: getRootClasses must
    // come from the remote sentinel, while getClassChildren still comes from the local store. This is
    // the per-endpoint cutover for an ontology whose integrated-search is equivalent but whose local
    // roots still diverge.
    SqliteTerminologyService local = new SqliteTerminologyService(
        ontology -> EX.equals(ontology) ? Optional.of(store) : Optional.empty());
    ITerminologyService remote = (ITerminologyService) Proxy.newProxyInstance(
        getClass().getClassLoader(), new Class[]{ITerminologyService.class},
        (p, m, a) -> {
          if ("getRootClasses".equals(m.getName())) {
            return List.of(new OntologyClass(REMOTE, iri("remote"), REMOTE, null, REMOTE, null, null, null, null,
                false, null, false));
          }
          throw new UnsupportedOperationException(m.getName());
        });
    RoutingTerminologyService r = new RoutingTerminologyService(
        remote, local, local::isAvailable, ontology -> false, false); // nothing is browse-local

    assertEquals(REMOTE, r.getRootClasses(EX, false, UNUSED_API_KEY).get(0).getPrefLabel()); // roots -> remote
    assertEquals(Integer.valueOf(2),
        r.getClassChildren(iri("mammal"), EX, 1, 50, UNUSED_API_KEY).getTotalCount());        // children -> local
  }

  @Test
  public void findAllOntologies_localOnly_returnsOnlyTheServedSet() throws Exception {
    // A fully offline deployment reports only what it versions; it must not call BioPortal at all
    // (the remote stub throws for findAllOntologies, proving it is not consulted).
    Ontology localDoid = new Ontology("DOID", BP + "DOID", "Human Disease Ontology", false, null);
    RoutingTerminologyService r = new RoutingTerminologyService(
        remoteListing(List.of()), localListing(List.of(localDoid)), acr -> true, true);
    assertEquals(List.of("DOID"), r.findAllOntologies(false, UNUSED_API_KEY).stream()
        .map(Ontology::getId).collect(Collectors.toList()));
  }
}
