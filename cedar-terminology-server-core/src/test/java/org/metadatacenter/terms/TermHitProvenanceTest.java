package org.metadatacenter.terms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.domainObjects.TermVersion;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.util.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A hit on the fill path says where its term came from: the system and canonical IRI of its vocabulary, its notation,
 * and, when a local snapshot answered, that snapshot's release. A hit proxied from BioPortal names no release, and
 * every key a caller read before keeps its place and its value.
 */
class TermHitProvenanceTest {

  private static final String BASE = "http://ex.org/EX_";
  private static final String EX_IRI = "http://ex.org/ex";
  private static final String VS_IRI = "http://ex.org/values";
  private static final String REMOTE_IRI = "http://remote.org/remote";
  private static final ObjectMapper READER = new ObjectMapper();

  /** The keys every hit carried before provenance, in the order they are written. */
  private static final List<String> LEGACY_KEYS = List.of("id", "@id", "@type", "type", "prefLabel", "notation",
      "definition", "source");

  @TempDir
  Path dir;

  private CatalogStore catalog;
  private SearchIndexStore index;
  private CatalogSnapshotProvider provider;
  private SqliteTerminologyService local;
  private RoutingTerminologyService router;
  private final List<SearchResult> remoteHits = new ArrayList<>();

  @BeforeEach
  void setUp() throws Exception {
    Path v1 = snapshot("v1.sqlite", false);
    Path v2 = snapshot("v2.sqlite", true);
    Path values = dir.resolve("values.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(values.toString())) {
      s.initSchema();
      s.addConcept("http://ex.org/values/colours", "Colours");
      s.addConcept("http://ex.org/values/red", "Red");
      s.addEdge("http://ex.org/values/red", "http://ex.org/values/colours", "rdfs:subClassOf");
      s.materialize();
      s.addNotations(List.of(new SnapshotStore.NotationRow("http://ex.org/values/red", "skos:notation", "R")));
    }

    catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
    catalog.initSchema();
    catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-v1", "EX", "1.0", "2025-01-01T00:00:00Z",
        "2025-01-02T00:00:00Z", "OWL", "subsumption", 3, 2, v1.toString(), "f1", "open"));
    // The newer release declares no version, so its version object leaves declaredVersion out.
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-v2", "EX", null, "2025-06-01T00:00:00Z",
        "2025-06-02T00:00:00Z", "OWL", "subsumption", 4, 3, v2.toString(), "f2", "open"));
    catalog.setTag("EX", CatalogStore.TAG_LATEST, "hash-v2");
    catalog.setOntologyIri("EX", EX_IRI, BASE);

    catalog.upsertOntology(new CatalogStore.OntologyInfo("VS", "Values", null, "SKOS"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("hash-vs", "VS", "2024-05-01", "2024-05-01",
        "2024-05-02T00:00:00Z", "SKOS", "subsumption", 2, 1, values.toString(), "fv", "open"));
    catalog.setTag("VS", CatalogStore.TAG_LATEST, "hash-vs");
    catalog.setOntologyIri("VS", VS_IRI, "http://ex.org/values/");
    catalog.setOntologyKind("VS", CatalogStore.KIND_VALUE_SET_COLLECTION);

    // Known to the catalog but not served, as a proxied ontology may be.
    catalog.upsertOntology(new CatalogStore.OntologyInfo("REMOTE", "Remote", null, "OWL"));
    catalog.setOntologyIri("REMOTE", REMOTE_IRI, "http://remote.org/REMOTE_");

    index = SearchIndexStore.openInMemory();
    index.initSchema();
    index.replaceOntology(SourceKey.bioPortal("EX"), "hash-v2", "now", List.of(
        new SearchIndexStore.IndexedTerm("EX", BASE + "2", "Melanoma", false, null, false, 0, BASE + "1", "Disease",
            null, "EX:2", "bioportal")), Map.of());

    provider = new CatalogSnapshotProvider(catalog, Set.of("EX", "VS"));
    local = new SqliteTerminologyService(provider, null);
    router = new RoutingTerminologyService(remote(), local, local::isAvailable);
  }

  @AfterEach
  void tearDown() throws Exception {
    provider.close();
    index.close();
  }

  /** A release of EX: a disease, melanoma with a notation and melanocyte with none; the newer adds naevus. */
  private Path snapshot(String name, boolean newer) throws Exception {
    Path file = dir.resolve(name);
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      s.addConcept(BASE + "1", "Disease");
      s.addConcept(BASE + "2", "Melanoma");
      s.addConcept(BASE + "3", "Melanocyte");
      s.addEdge(BASE + "2", BASE + "1", "rdfs:subClassOf");
      s.addEdge(BASE + "3", BASE + "1", "rdfs:subClassOf");
      if (newer) {
        s.addConcept(BASE + "4", "Naevus");
        s.addEdge(BASE + "4", BASE + "1", "rdfs:subClassOf");
      }
      s.materialize();
      s.addNotations(List.of(new SnapshotStore.NotationRow(BASE + "2", "skos:notation", "EX:2")));
    }
    return file;
  }

  /** BioPortal, answering every search and retrieval with the hits the test puts in {@link #remoteHits}. */
  private ITerminologyService remote() {
    return (ITerminologyService) Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[]{ITerminologyService.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "integratedSearch", "integratedRetrieve" -> new PagedResults<>(remoteHits.size(), false,
              new ArrayList<>(remoteHits));
          case "bioPortalBase" -> "https://data.bioontology.org/";
          default -> throw new UnsupportedOperationException(method.getName());
        });
  }

  private static ValueConstraints constraints(String json) throws Exception {
    return READER.readValue(json, ValueConstraints.class);
  }

  private static SearchResult only(PagedResults<SearchResult> page, String iri) {
    return page.getCollection().stream().filter(hit -> iri.equals(hit.getLdId())).findFirst()
        .orElseThrow(() -> new AssertionError(iri + " not in " + page.getCollection().stream()
            .map(SearchResult::getLdId).toList()));
  }

  private static JsonNode json(SearchResult hit) {
    return JsonMapper.STRICT_MAPPER.valueToTree(hit);
  }

  private static List<String> keys(JsonNode node) {
    List<String> keys = new ArrayList<>();
    node.fieldNames().forEachRemaining(keys::add);
    return keys;
  }

  @Test
  void aLocalHitCarriesItsSourceItsNotationAndTheReleaseThatAnswered() throws Exception {
    PagedResults<SearchResult> page = router.integratedSearch(Optional.of("melanoma"),
        constraints("{\"ontologies\":[{\"acronym\":\"EX\"}]}"), 1, 10, "unused", null);
    SearchResult hit = only(page, BASE + "2");

    assertEquals("bioportal", hit.getSourceSystem());
    assertEquals(EX_IRI, hit.getSourceIri());
    assertEquals("EX:2", hit.getNotation());
    assertEquals(new TermVersion("hash-v2", "2025-06-01", null), hit.getVersion());

    JsonNode node = json(hit);
    assertEquals("hash-v2", node.at("/version/id").asText());
    assertEquals("2025-06-01", node.at("/version/effectiveDate").asText());
    assertFalse(node.path("version").has("declaredVersion"), "an undeclared version is left out, not null");
  }

  @Test
  void aPinnedConstraintCreditsThePinnedReleaseAndItsDeclaredVersion() throws Exception {
    PagedResults<SearchResult> page = router.integratedSearch(Optional.of("melanoma"),
        constraints("{\"ontologies\":[{\"acronym\":\"EX\",\"version\":\"hash-v1\"}]}"), 1, 10, "unused", null);
    assertEquals(new TermVersion("hash-v1", "2025-01-01", "1.0"), only(page, BASE + "2").getVersion());
    JsonNode version = json(only(page, BASE + "2")).path("version");
    assertEquals(List.of("id", "effectiveDate", "declaredVersion"), keys(version));
  }

  @Test
  void aHitWithNoNotationKeepsTheNullNotationItAlwaysCarried() throws Exception {
    PagedResults<SearchResult> page = router.integratedSearch(Optional.of("melanocyte"),
        constraints("{\"ontologies\":[{\"acronym\":\"EX\"}]}"), 1, 10, "unused", null);
    SearchResult hit = only(page, BASE + "3");
    assertNull(hit.getNotation());
    JsonNode node = json(hit);
    assertTrue(node.has("notation") && node.get("notation").isNull(), node.toString());
    assertEquals("hash-v2", node.at("/version/id").asText());
  }

  @Test
  void theOlderKeysKeepTheirOrderAndTheNewOnesFollowThem() throws Exception {
    PagedResults<SearchResult> page = router.integratedSearch(Optional.of("melanoma"),
        constraints("{\"ontologies\":[{\"acronym\":\"EX\"}]}"), 1, 10, "unused", null);
    List<String> keys = keys(json(only(page, BASE + "2")));
    assertEquals(LEGACY_KEYS, keys.subList(0, LEGACY_KEYS.size()));
    assertEquals(List.of("sourceSystem", "matchType", "matchedSynonyms", "sourceIri", "version"),
        keys.subList(LEGACY_KEYS.size(), keys.size()));
  }

  @Test
  void aHitAnsweredFromTheIndexCreditsTheReleaseTheIndexHolds() throws Exception {
    SqliteTerminologyService routed = new SqliteTerminologyService(provider, index, 1);
    PagedResults<SearchResult> page = routed.integratedSearch(Optional.of("melanoma"),
        constraints("{\"ontologies\":[{\"acronym\":\"EX\"}]}"), 1, 10, "unused", null);
    SearchResult hit = only(page, BASE + "2");
    assertEquals("EX:2", hit.getNotation());
    assertEquals(EX_IRI, hit.getSourceIri());
    assertEquals(new TermVersion("hash-v2", "2025-06-01", null), hit.getVersion());
  }

  @Test
  void branchValueSetAndCombinedHitsEachCarryTheirOwnRelease() throws Exception {
    PagedResults<SearchResult> branch = router.integratedSearch(Optional.of("mel"),
        constraints("{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + BASE + "1\",\"version\":\"hash-v1\"}]}"),
        1, 10, "unused", null);
    assertEquals("hash-v1", requireVersion(only(branch, BASE + "2")).id());

    PagedResults<SearchResult> values = router.integratedSearch(Optional.empty(),
        constraints("{\"valueSets\":[{\"vsCollection\":\"VS\",\"uri\":\"http://ex.org/values/colours\"}]}"),
        1, 10, "unused", null);
    SearchResult red = only(values, "http://ex.org/values/red");
    assertEquals(VS_IRI, red.getSourceIri());
    assertEquals("R", red.getNotation());
    assertEquals(new TermVersion("hash-vs", "2024-05-01", "2024-05-01"), red.getVersion());

    PagedResults<SearchResult> combined = router.integratedSearch(Optional.empty(), constraints(
        "{\"ontologies\":[{\"acronym\":\"EX\"}],"
            + "\"valueSets\":[{\"vsCollection\":\"VS\",\"uri\":\"http://ex.org/values/colours\"}]}"),
        1, 50, "unused", null);
    assertEquals("hash-vs", requireVersion(only(combined, "http://ex.org/values/red")).id());
    assertEquals("hash-v2", requireVersion(only(combined, BASE + "4")).id());
  }

  @Test
  void anEnumeratedClassIsCreditedOnlyToAReleaseThatHoldsIt() throws Exception {
    PagedResults<SearchResult> page = router.integratedSearch(Optional.empty(), constraints(
        "{\"classes\":[{\"uri\":\"" + BASE + "2\",\"source\":\"EX\",\"prefLabel\":\"Melanoma\",\"type\":\"OntologyClass\"},"
            + "{\"uri\":\"" + BASE + "9\",\"source\":\"EX\",\"prefLabel\":\"Gone\",\"type\":\"OntologyClass\"}]}"),
        1, 10, "unused", null);
    SearchResult held = only(page, BASE + "2");
    assertEquals("bioportal", held.getSourceSystem());
    assertEquals("EX:2", held.getNotation());
    assertEquals("hash-v2", requireVersion(held).id());

    SearchResult unheld = only(page, BASE + "9");
    assertEquals("bioportal", unheld.getSourceSystem());
    assertNull(unheld.getVersion());
    assertNull(unheld.getSourceIri());
  }

  @Test
  void aLocallyRetrievedHitCarriesTheReleaseThatAnswered() throws Exception {
    // A pinned retrieval is read from the local snapshot.
    PagedResults<SearchResult> page = router.integratedRetrieve(
        constraints("{\"ontologies\":[{\"acronym\":\"EX\",\"version\":\"hash-v1\"}]}"), 1, 10, "unused");
    SearchResult hit = only(page, BASE + "2");
    assertEquals(EX_IRI, hit.getSourceIri());
    assertEquals("EX:2", hit.getNotation());
    assertEquals(new TermVersion("hash-v1", "2025-01-01", "1.0"), hit.getVersion());
  }

  @Test
  void aProxiedHitNamesBioPortalAndTheKnownIriButNoRelease() throws Exception {
    SearchResult known = new SearchResult("R_1", "http://remote.org/REMOTE_1", null, "OntologyClass", "Remote term",
        null, null, "https://data.bioontology.org/ontologies/REMOTE", null, List.of());
    SearchResult unknown = new SearchResult("U_1", "http://unknown.org/U_1", null, "OntologyClass", "Unknown term",
        null, null, "https://data.bioontology.org/ontologies/UNKNOWN", null, List.of());
    remoteHits.addAll(List.of(known, unknown));

    PagedResults<SearchResult> page = router.integratedSearch(Optional.of("term"),
        constraints("{\"ontologies\":[{\"acronym\":\"REMOTE\"},{\"acronym\":\"UNKNOWN\"}]}"), 1, 10, "unused", null);
    SearchResult first = only(page, "http://remote.org/REMOTE_1");
    assertEquals("bioportal", first.getSourceSystem());
    assertEquals(REMOTE_IRI, first.getSourceIri());
    assertNull(first.getVersion());
    assertFalse(json(first).has("version"), "a proxied hit has no content hash, so no version");

    SearchResult second = only(page, "http://unknown.org/U_1");
    assertEquals("bioportal", second.getSourceSystem());
    assertFalse(json(second).has("sourceIri"));
    assertFalse(json(second).has("version"));
    assertEquals(LEGACY_KEYS, keys(json(second)).subList(0, LEGACY_KEYS.size()));

    PagedResults<SearchResult> retrieved = router.integratedRetrieve(
        constraints("{\"ontologies\":[{\"acronym\":\"REMOTE\"}]}"), 1, 10, "unused");
    assertNull(only(retrieved, "http://remote.org/REMOTE_1").getVersion());
    assertEquals(REMOTE_IRI, only(retrieved, "http://remote.org/REMOTE_1").getSourceIri());
  }

  @Test
  void aProviderWithoutACatalogLeavesHitsUnattributed() throws Exception {
    try (SnapshotStore store = SnapshotStore.openForRead(dir.resolve("v2.sqlite").toString())) {
      SqliteTerminologyService bare = new SqliteTerminologyService(
          acronym -> "EX".equals(acronym) ? Optional.of(store) : Optional.empty());
      SearchResult hit = only(bare.integratedSearch(Optional.of("melanoma"),
          constraints("{\"ontologies\":[{\"acronym\":\"EX\"}]}"), 1, 10, "unused", null), BASE + "2");
      assertEquals("bioportal", hit.getSourceSystem());
      assertEquals("EX:2", hit.getNotation());
      assertNull(hit.getSourceIri());
      assertNull(hit.getVersion());
    }
  }

  private static TermVersion requireVersion(SearchResult hit) {
    TermVersion version = hit.getVersion();
    assertNotNull(version, hit.getLdId() + " has no version");
    return version;
  }
}
