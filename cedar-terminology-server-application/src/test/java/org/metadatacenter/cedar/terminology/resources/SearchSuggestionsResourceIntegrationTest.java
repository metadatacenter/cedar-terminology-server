package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedName;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedTerm;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ephemeral-loopback integration tests for the opt-in {@code POST /search/suggestions} endpoint,
 * offline CLI builder integration, default-off wiring, authorization, strict validation, parity
 * with {@code POST /search}, non-vacuous fast lookup when normal search is unavailable, process
 * restart, staleness invalidation, and generation rotation.
 */
@Tag("integration")
class SearchSuggestionsResourceIntegrationTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  static {
    Map<String, String> env = new HashMap<>(CedarEnvironmentSource.getAll());
    env.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    env.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    env.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(env);
  }

  @TempDir
  Path tempDir;

  @AfterEach
  void cleanProperties() {
    LocalStoreTestProperties.clear();
  }

  private record StoreFixture(Path storeDir, Path catalogPath, Path indexPath, Path queriesFile,
                              Path suggestionsDir, Path telemetryPath) {}

  private StoreFixture createFixture() throws Exception {
    Path storeDir = Files.createDirectories(tempDir.resolve("store"));
    Path snapDir = Files.createDirectories(storeDir.resolve("snapshots"));
    Path catalogPath = storeDir.resolve("catalog.sqlite");
    Path indexPath = storeDir.resolve("search-index.sqlite");
    Path telemetryPath = storeDir.resolve("telemetry.sqlite");

    Path clSnap = snapDir.resolve("CL-v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(clSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000000", "cell");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000066", "epithelial cell");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000099", "cell", true, null);
      s.addEdge("http://purl.obolibrary.org/obo/CL_0000066", "http://purl.obolibrary.org/obo/CL_0000000", "rdfs:subClassOf");
      s.materialize();
    }

    Path goSnap = snapDir.resolve("GO-v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(goSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000066", "epithelial cell");
      s.addConcept("http://purl.obolibrary.org/obo/GO_0000001", "cell");
      s.addConcept("http://purl.obolibrary.org/obo/GO_0000004", "melanoma");
      s.addConcept("http://purl.obolibrary.org/obo/GO_0000005", "amelanotic melanoma");
      s.addEdge("http://purl.obolibrary.org/obo/GO_0000005", "http://purl.obolibrary.org/obo/GO_0000004", "rdfs:subClassOf");
      for (int i = 0; i < 12; i++) {
        s.addConcept("http://purl.obolibrary.org/obo/GO_100" + String.format("%04d", i),
            String.format("win a%02d", i));
      }
      for (int i = 0; i < 11; i++) {
        String parent = "http://purl.obolibrary.org/obo/GO_200" + String.format("%04d", i);
        String child = "http://purl.obolibrary.org/obo/GO_210" + String.format("%04d", i);
        s.addConcept(parent, String.format("win branch %02d", i));
        s.addConcept(child, String.format("win child %02d", i));
        s.addEdge(child, parent, "rdfs:subClassOf");
      }
      // Oversized group (6 members) so --max-members-per-group 5 marks "crowded" UNSUPPORTED
      for (int i = 0; i < 6; i++) {
        s.addConcept("http://purl.obolibrary.org/obo/GO_900" + i, "crowded");
      }
      s.addConcept("http://example.org/term+1", "raw plus");
      s.addConcept("http://example.org/term%2B1", "encoded plus");
      s.materialize();
    }

    Path agroSnap = snapDir.resolve("AGRO-v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(agroSnap.toString())) {
      s.initSchema();
      s.setMeta(SourcePresentation.META_KEY,
          "{\"sourceSystem\":\"agroportal\",\"authorityLabel\":\"AgroPortal\"}");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000000", "Cell");
      s.materialize();
    }

    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      register(catalog, "CL", "Cell Ontology", "http://purl.obolibrary.org/obo/cl.owl",
          "cl-hash-v1", "obofoundry", clSnap);
      register(catalog, "GO", "Gene Ontology", "http://purl.obolibrary.org/obo/go.owl",
          "go-hash-v1", "bioportal", goSnap);
      register(catalog, "AGRO", "Agro Vocabulary", "http://agro.example/agro.owl",
          "agro-hash-v1", "agroportal", agroSnap);
      catalog.replaceBasePrefixes("test", List.of(
          new CatalogStore.OntologyBasePrefix("CL", "http://purl.obolibrary.org/obo/CL_", "test", "2026-12-01T00:00:00Z"),
          new CatalogStore.OntologyBasePrefix("GO", "http://purl.obolibrary.org/obo/GO_", "test", "2026-12-01T00:00:00Z")));
      catalog.upsertPriors(List.of(
          new CatalogStore.OntologyPrior("CL", 0.90, false, "{}", "v1", "2026-12-01T00:00:00Z"),
          new CatalogStore.OntologyPrior("GO", 0.70, false, "{}", "v1", "2026-12-01T00:00:00Z"),
          new CatalogStore.OntologyPrior("AGRO", 0.50, false, "{}", "v1", "2026-12-01T00:00:00Z")));
    }

    try (SearchIndexStore index = SearchIndexStore.openFile(indexPath.toString())) {
      index.initSchema();
      index.replaceOntology("CL", "cl-hash-v1", "2026-12-01T00:00:00Z",
          List.of(
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000000", "cell", false, null, true, 1, null, null, "Unit of life"),
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000066", "epithelial cell", false, null, false, 0,
                  "http://purl.obolibrary.org/obo/CL_0000000", "cell", "Epithelial"),
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000099", "cell", true, null, false, 0, null, null, null)),
          Map.of());

      List<IndexedTerm> goTerms = new ArrayList<>();
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/CL_0000066", "epithelial cell", false, null, false, 0, null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_0000001", "cell", false, null, false, 0, null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_0000004", "melanoma", false, null, true, 1, null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_0000005", "amelanotic melanoma", false, null, false, 0,
          "http://purl.obolibrary.org/obo/GO_0000004", "melanoma", null));
      for (int i = 0; i < 12; i++) {
        goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_100" + String.format("%04d", i),
            String.format("win a%02d", i), false, null, false, 0, null, null, null));
      }
      for (int i = 0; i < 11; i++) {
        goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_200" + String.format("%04d", i),
            String.format("win branch %02d", i), false, null, true, 1 + i, null, null, null));
      }
      for (int i = 0; i < 6; i++) {
        goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_900" + i,
            "crowded", false, null, false, 0, null, null, null));
      }
      goTerms.add(new IndexedTerm("GO", "http://example.org/term+1", "raw plus", false, null, false, 0, null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://example.org/term%2B1", "encoded plus", false, null, false, 0, null, null, null));

      Map<String, List<IndexedName>> goNames = new LinkedHashMap<>();
      goNames.put("http://purl.obolibrary.org/obo/GO_0000004", List.of(new IndexedName("synonym", "fr", "mélanome malin")));
      index.replaceOntology("GO", "go-hash-v1", "2026-12-01T00:00:00Z", goTerms, goNames);

      index.replaceOntology("AGRO", "agro-hash-v1", "2026-12-01T00:00:00Z",
          List.of(new IndexedTerm("AGRO", "http://purl.obolibrary.org/obo/CL_0000000", "Cell", false, null, true, 1, null, null, null)),
          Map.of());
      index.rebuildLabelOrder();
    }

    Path queriesFile = tempDir.resolve("reviewed-queries.txt");
    Files.writeString(queriesFile, String.join("\n",
        "cell",
        "melanome",
        "CL:0000066",
        "win",
        "crowded",
        "http://example.org/term+1",
        "http://example.org/term%2B1",
        "empty materialized query"
    ) + "\n", StandardCharsets.UTF_8);

    Path suggestionsDir = tempDir.resolve("suggestions-out");
    return new StoreFixture(storeDir, catalogPath, indexPath, queriesFile, suggestionsDir, telemetryPath);
  }

  private static void register(CatalogStore catalog, String acronym, String name, String iri,
                               String versionId, String backend, Path snap) throws Exception {
    catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, name, iri, "OWL"));
    catalog.addSnapshot(
        new CatalogStore.SnapshotInfo(versionId, acronym, "1.0", "2026-06-01",
            "2026-12-01T00:00:00Z", "OWL", "subsumption", 5, 2, snap.toString(), "fh-" + versionId, "open"),
        new CatalogStore.SnapshotProvenance(backend, null, "2026-06-01"));
    catalog.setTag(acronym, CatalogStore.TAG_LATEST, versionId);
  }

  private static void runOfflineBuilderCli(StoreFixture fx) throws Exception {
    TerminologyServerApplication.main(new String[]{
        "build-suggestions",
        "--catalog", fx.catalogPath().toString(),
        "--index", fx.indexPath().toString(),
        "--local-ontologies", "CL,GO,AGRO",
        "--queries", fx.queriesFile().toString(),
        "--output", fx.suggestionsDir().toString(),
        "--max-members-per-group", "5"
    });
  }

  private static DropwizardTestSupport<TerminologyServerConfiguration> newServer() {
    return new DropwizardTestSupport<>(
        TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));
  }

  private static String installAuth() {
    CedarConfig config = CedarConfig.getInstance(
        CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_TERMINOLOGY));
    TestAuthUtil.installInMemoryUserService(config);
    return TestAuthUtil.getTestUser1AuthHeader(config);
  }

  private static HttpResponse<String> post(int port, String path, String body, @org.jspecify.annotations.Nullable String authHeader,
                                           String contentType, String accept) throws Exception {
    HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .header("Content-Type", contentType)
        .header("Accept", accept)
        .POST(HttpRequest.BodyPublishers.ofString(body));
    if (authHeader != null) {
      req.header("Authorization", authHeader);
    }
    return CLIENT.send(req.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> get(int port, String path) throws Exception {
    return CLIENT.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void defaultOffWiringLeavesSuggestionsRouteUnregisteredEvenWhenGenerationExists() throws Exception {
    StoreFixture fx = createFixture();
    runOfflineBuilderCli(fx);

    System.setProperty("terminologyStore.catalogPath", fx.catalogPath().toString());
    System.setProperty("terminologyStore.searchIndexPath", fx.indexPath().toString());
    System.setProperty("terminologyStore.localOntologies", "CL,GO,AGRO");
    System.setProperty("terminologyStore.telemetryEnabled", "false");
    System.setProperty("terminologyStore.suggestionsDir", fx.suggestionsDir().toString());
    // suggestionsEnabled deliberately omitted -> must stay OFF!

    DropwizardTestSupport<TerminologyServerConfiguration> server = newServer();
    server.before();
    try {
      String auth = installAuth();
      HttpResponse<String> sug = post(server.getLocalPort(), "/search/suggestions",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "application/json");
      assertEquals(404, sug.statusCode(), sug.body());

      HttpResponse<String> search = post(server.getLocalPort(), "/search",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", null,
          "application/json", "application/json");
      assertEquals(200, search.statusCode(), search.body());
    } finally {
      server.after();
    }

    // Opt-in enabled WITHOUT suggestionsDir -> still remains unregistered (404)
    System.clearProperty("terminologyStore.suggestionsDir");
    System.setProperty("terminologyStore.suggestionsEnabled", "true");
    DropwizardTestSupport<TerminologyServerConfiguration> serverNoDir = newServer();
    serverNoDir.before();
    try {
      String auth = installAuth();
      HttpResponse<String> sug = post(serverNoDir.getLocalPort(), "/search/suggestions",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "application/json");
      assertEquals(404, sug.statusCode(), sug.body());
    } finally {
      serverNoDir.after();
    }
  }

  @Test
  void endToEndOptInEndpointRestartUnavailableNormalSearchStalenessAndRotation() throws Exception {
    StoreFixture fx = createFixture();
    runOfflineBuilderCli(fx);

    System.setProperty("terminologyStore.catalogPath", fx.catalogPath().toString());
    System.setProperty("terminologyStore.searchIndexPath", fx.indexPath().toString());
    System.setProperty("terminologyStore.localOntologies", "CL,GO,AGRO");
    System.setProperty("terminologyStore.telemetryEnabled", "true");
    System.setProperty("terminologyStore.telemetryPath", fx.telemetryPath().toString());
    System.setProperty("terminologyStore.suggestionsEnabled", "true");
    System.setProperty("terminologyStore.suggestionsDir", fx.suggestionsDir().toString());

    String gen1Id;
    DropwizardTestSupport<TerminologyServerConfiguration> server1 = newServer();
    server1.before();
    try {
      int port = server1.getLocalPort();
      String auth = installAuth();

      // 1. Authorization boundary: missing or invalid credentials -> 401 (even on malformed body!)
      assertEquals(401, post(port, "/search/suggestions",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", null,
          "application/json", "application/json").statusCode());
      assertEquals(401, post(port, "/search/suggestions",
          "{not-json", null, "application/json", "application/json").statusCode());
      assertEquals(401, post(port, "/search/suggestions",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", "apiKey invalid-key",
          "application/json", "application/json").statusCode());

      // 2. Media-type and malformed-input errors retain distinct 415 / 406 / 400 CedarError responses
      assertEquals(415, post(port, "/search/suggestions",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "text/plain", "application/json").statusCode());
      assertEquals(406, post(port, "/search/suggestions",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "text/xml").statusCode());

      for (String malformed : List.of(
          "",
          "{bad-json",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10,\"extra\":1}",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":\"10\"}",
          "{\"query\":\"a\",\"types\":[\"class\",\"branch\"],\"limit\":10}",
          "{\"query\":\"cell\",\"types\":[\"bogus\"],\"limit\":10}",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":501}",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10,\"offset\":-1}",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceAcronym\":\"CL\",\"extra\":1}],\"limit\":10}")) {
        HttpResponse<String> bad = post(port, "/search/suggestions", malformed, auth,
            "application/json", "application/json");
        assertEquals(400, bad.statusCode(), malformed + " -> " + bad.body());
        JsonNode err = JSON.readTree(bad.body());
        assertEquals("invalidInput", err.path("errorKey").asText(), bad.body());
      }

      // 3. Valid unsupported requests & misses -> 204 No Content with empty body and Cache-Control: no-store
      for (String missBody : List.of(
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceAcronym\":\"CL\"}],\"limit\":10}",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceAcronym\":\"CL\",\"version\":{\"id\":\"cl-hash-v1\"}}],\"limit\":10}",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"lang\":\"fr\",\"limit\":10}",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"includeVersions\":true,\"limit\":10}",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"ontologyOrder\":\"matches\",\"limit\":10}",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10,\"offset\":10}",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":20}",
          "{\"query\":\"cell\",\"types\":[\"class\"],\"limit\":10}",
          "{\"query\":\"never materialized\",\"types\":[\"class\",\"branch\"],\"limit\":10}",
          "{\"query\":\"crowded\",\"types\":[\"class\",\"branch\"],\"limit\":10}" // marked UNSUPPORTED (>5 members)
      )) {
        HttpResponse<String> miss = post(port, "/search/suggestions", missBody, auth,
            "application/json", "application/json");
        assertEquals(204, miss.statusCode(), missBody + " -> " + miss.body());
        assertEquals("", miss.body());
        assertEquals("no-store", miss.headers().firstValue("Cache-Control").orElse(""));
      }

      // 4. Verified hit -> 200 OK, provisional shape, no fabricated counts/links/paging, Cache-Control: no-store
      HttpResponse<String> hit = post(port, "/search/suggestions",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "application/json");
      assertEquals(200, hit.statusCode(), hit.body());
      assertEquals("no-store", hit.headers().firstValue("Cache-Control").orElse(""));
      JsonNode sugJson = JSON.readTree(hit.body());
      assertTrue(sugJson.path("provisional").asBoolean());
      assertEquals(GroupedSuggestionsContract.RESPONSE_MODE, sugJson.path("mode").asText());
      gen1Id = sugJson.path("generationId").asText();
      assertTrue(GroupedSuggestionsContract.isSafeGenerationId(gen1Id));
      assertEquals("cell", sugJson.path("query").asText());
      assertEquals(10, sugJson.path("limit").asInt());
      // Must NOT fabricate counts, links, paging, or version histories
      for (String forbidden : List.of("totalCount", "countCapped", "distinctLabelCount", "links", "paging", "currentOffset", "versions")) {
        assertTrue(sugJson.path(forbidden).isMissingNode(), "Must not fabricate " + forbidden);
      }

      // Compare ordered members directly against live POST /search
      HttpResponse<String> fullSearch = post(port, "/search",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", null,
          "application/json", "application/json");
      assertEquals(200, fullSearch.statusCode(), fullSearch.body());
      JsonNode fullJson = JSON.readTree(fullSearch.body());
      assertEquals(6, fullJson.path("results").path("class").path("totalCount").asInt());
      assertEquals(2, fullJson.path("results").path("class").path("distinctLabelCount").asInt());
      assertEquals(2, sugJson.path("classes").size());
      JsonNode classMembers = sugJson.path("classes").get(0).path("members");
      assertEquals(4, classMembers.size());
      for (int i = 0; i < 4; i++) {
        JsonNode expectedHit = fullJson.path("results").path("class").path("collection").get(i);
        assertEquals(expectedHit.path("sourceSystem").asText(), classMembers.get(i).path("sourceSystem").asText());
        assertEquals(expectedHit.path("sourceAcronym").asText(), classMembers.get(i).path("sourceAcronym").asText());
        assertEquals(expectedHit.path("termIri").asText(), classMembers.get(i).path("termIri").asText());
        assertEquals(expectedHit.path("termLabel").asText(), classMembers.get(i).path("termLabel").asText());
        assertEquals(expectedHit.path("obsolete").asBoolean(), classMembers.get(i).path("obsolete").asBoolean());
      }

      // Empty materialized result -> 200 OK with empty arrays (distinct from 204 unknown miss)
      HttpResponse<String> emptyHit = post(port, "/search/suggestions",
          "{\"query\":\"empty materialized query\",\"types\":[\"branch\",\"class\"],\"limit\":25}", auth,
          "application/json", "application/json");
      assertEquals(200, emptyHit.statusCode(), emptyHit.body());
      JsonNode emptyJson = JSON.readTree(emptyHit.body());
      assertTrue(emptyJson.path("classes").isEmpty());
      assertTrue(emptyJson.path("branches").isEmpty());

      // Independent branch window & French synonym & raw '+' vs '%2B' over HTTP
      JsonNode winJson = JSON.readTree(post(port, "/search/suggestions",
          "{\"query\":\"win\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "application/json").body());
      assertEquals(10, winJson.path("classes").size());
      assertEquals(10, winJson.path("branches").size());
      assertFalse(winJson.path("classes").get(0).path("members").get(0).path("hasChildren").asBoolean());
      assertTrue(winJson.path("branches").get(0).path("members").get(0).path("hasChildren").asBoolean());

      JsonNode melJson = JSON.readTree(post(port, "/search/suggestions",
          "{\"query\":\"melanome\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "application/json").body());
      assertEquals("synonym", melJson.path("classes").get(0).path("members").get(0).path("matchType").asText());
      assertEquals("fr", melJson.path("classes").get(0).path("members").get(0).path("matchedLabels").get(0).path("language").asText());

      // Existing hierarchy, selection telemetry, and integrated-search endpoints continue functioning normally
      assertEquals(200, get(port,
          "/search/hierarchy?source_acronym=CL&term_iri=http%3A%2F%2Fpurl.obolibrary.org%2Fobo%2FCL_0000000").statusCode());
      assertEquals(202, post(port, "/search/selections",
          "{\"query\":\"cell\",\"surface\":\"termFold\",\"sourceAcronym\":\"CL\",\"shownRank\":0,\"foldSize\":4}",
          null, "application/json", "application/json").statusCode());
      HttpResponse<String> integrated = post(port, "/bioportal/integrated-search",
          "{\"inputText\":\"cell\",\"valueConstraints\":{\"ontologies\":[{\"acronym\":\"CL\"}],"
              + "\"valueSets\":[],\"classes\":[],\"branches\":[]},\"limit\":10,\"offset\":0}",
          null, "application/json", "application/json");
      assertEquals(200, integrated.statusCode(), integrated.body());
      assertFalse(JSON.readTree(integrated.body()).path("collection").isEmpty(), integrated.body());

      // 5. Non-vacuous fast lookup with the normal search implementation UNAVAILABLE after building!
      VersionAwareSearchResource.injectSearchService(null);
      assertEquals(503, post(port, "/search",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", null,
          "application/json", "application/json").statusCode(), "Normal POST /search must be unavailable");

      HttpResponse<String> fastWhileSearchDown = post(port, "/search/suggestions",
          "{\"query\":\"CL:0000066\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "application/json");
      assertEquals(200, fastWhileSearchDown.statusCode(), fastWhileSearchDown.body());
      JsonNode oboHit = JSON.readTree(fastWhileSearchDown.body());
      assertEquals(2, oboHit.path("classes").get(0).path("members").size());
      assertEquals("identifier", oboHit.path("classes").get(0).path("members").get(0).path("matchType").asText());

      // Miss while normal search is down still cleanly returns 204 (never invokes /search!)
      assertEquals(204, post(port, "/search/suggestions",
          "{\"query\":\"not materialized\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "application/json").statusCode());
    } finally {
      server1.after();
    }

    // 6. Process restart: fresh Dropwizard server #2 opens persisted generation and serves 200 OK
    DropwizardTestSupport<TerminologyServerConfiguration> server2 = newServer();
    server2.before();
    try {
      int port = server2.getLocalPort();
      String auth = installAuth();

      HttpResponse<String> afterRestart = post(port, "/search/suggestions",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "application/json");
      assertEquals(200, afterRestart.statusCode(), afterRestart.body());
      assertEquals(gen1Id, JSON.readTree(afterRestart.body()).path("generationId").asText());

      // 7. Live catalog mutation invalidates active generation immediately (204)
      try (CatalogStore writer = CatalogStore.openFile(fx.catalogPath().toString())) {
        writer.upsertPriors(List.of(
            new CatalogStore.OntologyPrior("GO", 0.99, false, "{}", "v1", "2026-12-05T00:00:00Z")));
      }
      HttpResponse<String> stale = post(port, "/search/suggestions",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "application/json");
      assertEquals(204, stale.statusCode(), "Mutated catalog must immediately return 204 miss");

      // 8. Rebuild new generation G2 offline for mutated catalog and observe live HTTP rotation!
      runOfflineBuilderCli(fx);
      HttpResponse<String> rotated;
      long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
      do {
        rotated = post(port, "/search/suggestions",
            "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
            "application/json", "application/json");
        if (rotated.statusCode() == 200) {
          break;
        }
        Thread.sleep(25);
      } while (System.nanoTime() < deadline);
      assertEquals(200, rotated.statusCode(), "Background verifier must activate rotated generation G2");
      String gen2Id = JSON.readTree(rotated.body()).path("generationId").asText();
      assertNotEquals(gen1Id, gen2Id);
    } finally {
      server2.after();
    }

    // 9. Opt-in pointed at absent suggestions directory boots cleanly and serves 204 misses
    System.setProperty("terminologyStore.suggestionsDir", tempDir.resolve("does-not-exist").toString());
    DropwizardTestSupport<TerminologyServerConfiguration> server3 = newServer();
    server3.before();
    try {
      String auth = installAuth();
      assertEquals(204, post(server3.getLocalPort(), "/search/suggestions",
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"limit\":10}", auth,
          "application/json", "application/json").statusCode());
    } finally {
      server3.after();
    }
  }
}
