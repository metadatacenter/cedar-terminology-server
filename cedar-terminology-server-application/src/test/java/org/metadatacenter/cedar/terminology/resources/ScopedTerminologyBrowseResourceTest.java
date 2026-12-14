package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.TestHttpClient;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

/** Named-source browsing agrees with the same release regardless of index availability or pinning. */
@Tag("integration")
class ScopedTerminologyBrowseResourceTest {
  private static final List<String> LABELS = List.of("Alpha", "Beta", "Gamma", "Delta", "Epsilon", "Zeta");
  private static final Map<String, String> VERSIONS = new HashMap<>();
  private static final Path DIRECTORY;
  private static final Path CATALOG;
  private static final Path INDEX;
  private static CatalogSnapshotProvider provider;
  private static SearchIndexStore index;

  static {
    var environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(environment);
    try {
      DIRECTORY = Files.createTempDirectory("scoped-browse-it");
      CATALOG = DIRECTORY.resolve("catalog.sqlite");
      INDEX = DIRECTORY.resolve("search.sqlite");
      try (CatalogStore catalog = CatalogStore.openFile(CATALOG.toString());
           SearchIndexStore searchIndex = SearchIndexStore.openFile(INDEX.toString())) {
        catalog.initSchema();
        searchIndex.initSchema();
        for (String acronym : List.of("BROWSE", "FALLBACK", "OTHER", "HIDDEN")) {
          Path snapshot = DIRECTORY.resolve(acronym + ".sqlite");
          try (SnapshotStore store = SnapshotStore.openFile(snapshot.toString())) {
            store.initSchema();
            for (String label : LABELS) store.addConcept(iri(acronym, label), label);
            for (String label : List.of("Beta", "Epsilon", "Zeta")) store.addEdge(iri(acronym, label), iri(acronym, "Alpha"), "rdfs:subClassOf");
            for (String label : List.of("Gamma", "Delta")) store.addEdge(iri(acronym, label), iri(acronym, "Beta"), "rdfs:subClassOf");
            store.materialize();
            VERSIONS.put(acronym, store.normalizedContentHash(true));
          }
          catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, acronym, null, "OWL"));
          catalog.addSnapshot(new CatalogStore.SnapshotInfo(VERSIONS.get(acronym), acronym, "1.0", "2026-01-01",
              "2026-01-01T00:00:00Z", "OWL", "subsumption", 6, 5, snapshot.toString(), "fixture", "open"));
          catalog.setTag(acronym, CatalogStore.TAG_LATEST, VERSIONS.get(acronym));
          if (!acronym.equals("FALLBACK")) {
            List<SearchIndexStore.IndexedTerm> terms = LABELS.stream().map(label ->
                new SearchIndexStore.IndexedTerm(acronym, iri(acronym, label), label, false, null,
                    label.equals("Alpha") || label.equals("Beta"), label.equals("Alpha") ? 5 : label.equals("Beta") ? 2 : 0)).toList();
            searchIndex.replaceOntology(acronym, VERSIONS.get(acronym), "2026-01-01T00:00:00Z", terms, Map.of());
          }
        }
        searchIndex.rebuildFullText();
      }
      System.setProperty("terminologyStore.catalogPath", CATALOG.toString());
      System.setProperty("terminologyStore.searchIndexPath", INDEX.toString());
      System.setProperty("terminologyStore.localOntologies", "BROWSE,FALLBACK,OTHER");
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER = new DropwizardTestSupport<>(
      TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  static void start() throws Exception {
    SERVER.before();
    provider = new CatalogSnapshotProvider(CatalogStore.openFile(CATALOG.toString()), Set.of("BROWSE", "FALLBACK", "OTHER"));
    index = SearchIndexStore.openForRead(INDEX.toString());
    assertEquals(VERSIONS.get("BROWSE"), index.indexedVersion("BROWSE").orElseThrow());
    assertTrue(index.indexedVersion("FALLBACK").isEmpty());
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      SERVER.after();
    } finally {
      LocalStoreTestProperties.clear();
      if (index != null) index.close();
      if (provider != null) provider.close();
      try (var files = Files.walk(DIRECTORY)) {
        for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
      }
    }
  }

  static Stream<Arguments> browseRequests() {
    return Stream.of("indexed", "fallback", "pinned").flatMap(mode -> Stream.of("class", "branch").flatMap(type ->
        Stream.of("", (String) null).flatMap(query -> Stream.of(false, true).map(http -> Arguments.of(mode, type, query, http)))));
  }

  @ParameterizedTest
  @MethodSource("browseRequests")
  void anEmptyOrOmittedQueryBrowsesOnlyTheNamedSource(String mode, String type, String query, boolean http) throws Exception {
    String acronym = mode.equals("fallback") ? "FALLBACK" : "BROWSE";
    var selector = new SearchRequest.SourceSelector("bioportal", acronym,
        mode.equals("pinned") ? new SearchRequest.VersionSelector(requireNonNull(VERSIONS.get(acronym))) : null);
    List<String> labels = type.equals("branch") ? List.of("Alpha", "Beta") : LABELS;
    List<String> seen = new ArrayList<>();
    for (int offset = 0; offset <= labels.size(); offset++) {
      var request = SearchRequest.paged(query, List.of(type), List.of(selector), null, 1, offset);
      JsonNode response = search(request, http);
      assertEquals(VERSIONS.get(acronym), response.path("sources").get(0).path("version").path("id").asText());
      JsonNode page = response.path("results").path(type);
      assertEquals(labels.size(), page.path("totalCount").asInt());
      assertFalse(page.path("countCapped").asBoolean());
      assertEquals(offset, page.path("currentOffset").asInt());
      assertEquals(1, page.path("request").path("limit").asInt());
      assertEquals(offset < labels.size() ? 1 : 0, page.path("collection").size());
      for (JsonNode hit : page.path("collection")) {
        assertEquals(acronym, hit.path("sourceAcronym").asText());
        seen.add(hit.path(type.equals("branch") ? "termBaseIri" : "termIri").asText());
      }
    }
    assertEquals(labels.size(), seen.size());
    assertEquals(Set.copyOf(labels.stream().map(label -> iri(acronym, label)).toList()), Set.copyOf(seen));
  }

  @Test
  void identifierSearchNamesTheMatchAndHonorsVisibilityOnTheWire() throws Exception {
    var types = List.of("class", "branch");
    for (String source : List.of("BROWSE", "FALLBACK")) {
      for (boolean pinned : List.of(true, false)) {
        var selector = new SearchRequest.SourceSelector(null, source,
            pinned ? new SearchRequest.VersionSelector(requireNonNull(VERSIONS.get(source))) : null);
        String query = iri(source, "Beta");
        var response = search(SearchRequest.paged(query, types, List.of(selector), null, 1, 0), true);
        assertEquals(VERSIONS.get(source), response.path("sources").get(0).path("version").path("id").asText());
        for (String type : types) {
          var page = response.path("results").path(type);
          assertEquals(1, page.path("totalCount").asInt());
          assertEquals(!pinned && source.equals("BROWSE"), page.hasNonNull("distinctLabelCount"));
          var hit = page.path("collection").get(0);
          assertEquals(query, hit.path(type.equals("branch") ? "termBaseIri" : "termIri").asText());
          assertEquals("identifier", hit.path("matchType").asText());
          assertFalse(hit.hasNonNull("matchedLabels"));
        }
      }
    }
    var hidden = search(new SearchRequest(iri("HIDDEN", "Alpha"), types, List.of(), null), true);
    assertTrue(hidden.path("sources").isEmpty());
    for (String type : types) assertEquals(0, hidden.path("results").path(type).path("totalCount").asInt());
  }

  @Test
  void browsingDoesNotOpenTheCorpusOrAnUnservedSourceAndNonemptyQueriesStillUseTheIndex() throws Exception {
    for (String query : new String[]{null, ""}) {
      for (String type : List.of("class", "branch")) {
        var corpus = SearchRequest.paged(query, List.of(type), List.of(), null, 1, 0);
        assertThrows(VersionAwareSearchService.BadSearchRequestException.class,
            () -> new VersionAwareSearchService(provider, index).search(corpus));
        assertEquals(400, post(corpus).statusCode());
        var hidden = SearchRequest.paged(query, List.of(type),
            List.of(new SearchRequest.SourceSelector("bioportal", "HIDDEN", null)), null, 1, 0);
        for (boolean http : List.of(false, true)) assertEquals(0, search(hidden, http).path("results").path(type).path("totalCount").asInt());
      }
    }
    var query = SearchRequest.paged("Beta", List.of("class"),
        List.of(new SearchRequest.SourceSelector("bioportal", "BROWSE", null)), null, 1, 0);
    for (boolean http : List.of(false, true)) {
      JsonNode page = search(query, http).path("results").path("class");
      assertEquals(1, page.path("totalCount").asInt());
      assertEquals(1, page.path("distinctLabelCount").asInt(), "the configured index supplies label facets");
    }
  }

  @Test
  void pinnedLabelMetricsCountRequestsInFixedLengthBuckets() throws Exception {
    var metrics = SERVER.getEnvironment().metrics();
    var pin = new SearchRequest.SourceSelector("bioportal", "BROWSE",
        new SearchRequest.VersionSelector(requireNonNull(VERSIONS.get("BROWSE"))));
    String prefix = "terminology.search.pinnedLabels.";
    var types = List.of("class", "branch");
    var buckets = List.of("one", "two", "three", "longer");
    var before = buckets.stream().map(b -> metrics.counter(prefix + b).getCount()).toList();
    for (String query : List.of(" 🐾 ", "al", "alp", "alpha", "")) {
      search(new SearchRequest(query, types, List.of(pin), null), true);
    }
    search(new SearchRequest("alpha", List.of("ontology"), List.of(pin), null), true);
    search(new SearchRequest("alpha", types, List.of(
        new SearchRequest.SourceSelector("bioportal", "BROWSE", null)), null), true);
    for (int i = 0; i < buckets.size(); i++) {
      assertEquals(before.get(i) + 1, metrics.counter(prefix + buckets.get(i)).getCount());
    }
    assertEquals(4, metrics.getNames().stream().filter(n -> n.startsWith(prefix)).count());
  }

  private static JsonNode search(SearchRequest request, boolean http) throws Exception {
    if (!http) return JsonMapper.STRICT_MAPPER.valueToTree(new VersionAwareSearchService(provider, index).search(request));
    var response = post(request);
    assertEquals(200, response.statusCode(), response.body());
    return JsonMapper.STRICT_MAPPER.readTree(response.body());
  }

  private static java.net.http.HttpResponse<String> post(SearchRequest request) throws Exception {
    ObjectNode body = JsonMapper.STRICT_MAPPER.valueToTree(request);
    if (request.query() == null) body.remove("query");
    return TestHttpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + "/search"))
        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build());
  }

  private static String iri(String acronym, String label) { return "http://browsetest/" + acronym + "/" + label; }
}
