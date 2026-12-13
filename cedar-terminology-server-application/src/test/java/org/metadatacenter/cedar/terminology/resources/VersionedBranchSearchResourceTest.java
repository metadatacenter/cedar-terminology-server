package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.TestAuthUtil;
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
import java.util.stream.IntStream;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

/** Branch eligibility and truncation are tested through the service and the real POST /search route. */
@Tag("integration")
class VersionedBranchSearchResourceTest {
  private static final Map<Integer, String> VERSIONS = new HashMap<>();
  private static final Path DIRECTORY;
  private static final Path CATALOG;
  private static CatalogSnapshotProvider provider;
  private static String authorization;

  static {
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(environment);
    try {
      DIRECTORY = Files.createTempDirectory("branch-search-it");
      CATALOG = DIRECTORY.resolve("catalog.sqlite");
      try (CatalogStore catalog = CatalogStore.openFile(CATALOG.toString())) {
        catalog.initSchema();
        for (int branches : List.of(37, 1000, 1013)) {
          String acronym = "BRANCH" + branches;
          Path snapshot = DIRECTORY.resolve(acronym + ".sqlite");
          try (SnapshotStore store = SnapshotStore.openFile(snapshot.toString())) {
            store.initSchema();
            // These matching leaves sort before every branch and used to consume the whole budget.
            for (int i = 0; i < 1100; i++) store.addConcept(iri(branches, "leaf", i), String.format("A%04d", i));
            for (int i = 0; i < branches; i++) {
              store.addConcept(iri(branches, "branch", i), String.format("A branch %04d", i));
              store.addConcept(iri(branches, "child", i), String.format("Z%04d", i));
              store.addEdge(iri(branches, "child", i), iri(branches, "branch", i), "rdfs:subClassOf");
            }
            store.materialize();
            VERSIONS.put(branches, store.normalizedContentHash(true));
          }
          catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, acronym, null, "OWL"));
          catalog.addSnapshot(new CatalogStore.SnapshotInfo(VERSIONS.get(branches), acronym, "1.0", "2026-01-01",
              "2026-01-01T00:00:00Z", "OWL", "subsumption", 1100 + 2 * branches, branches,
              snapshot.toString(), "fixture", "open"));
          catalog.setTag(acronym, CatalogStore.TAG_LATEST, VERSIONS.get(branches));
        }
      }
      System.setProperty("terminologyStore.catalogPath", CATALOG.toString());
      System.setProperty("terminologyStore.localOntologies", "BRANCH37,BRANCH1000,BRANCH1013");
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER = new DropwizardTestSupport<>(
      TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  static void start() throws Exception {
    SERVER.before();
    CedarConfig config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_TERMINOLOGY));
    TestAuthUtil.installInMemoryUserService(config);
    authorization = TestAuthUtil.getTestUser1AuthHeader(config);
    provider = new CatalogSnapshotProvider(CatalogStore.openFile(CATALOG.toString()), Set.of("BRANCH37", "BRANCH1000", "BRANCH1013"));
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      SERVER.after();
    } finally {
      LocalStoreTestProperties.clear();
      if (provider != null) provider.close();
      try (var files = Files.walk(DIRECTORY)) {
        for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"37,false", "1000,false", "1013,false", "37,true", "1000,true", "1013,true"})
  void leavesNeverConsumeTheBranchBudgetAndOnlyActualTruncationCapsTheCount(int branches, boolean http) throws Exception {
    int expectedCount = Math.min(branches, 1000);
    List<String> seen = new ArrayList<>();
    for (int offset = 0; offset <= expectedCount; offset += 125) {
      JsonNode page = search(branches, offset, http);
      assertEquals(expectedCount, page.path("totalCount").asInt());
      assertEquals(branches > 1000, page.path("countCapped").asBoolean());
      assertEquals(offset, page.path("currentOffset").asInt());
      assertEquals(125, page.path("request").path("limit").asInt());
      assertEquals(Math.min(125, Math.max(0, expectedCount - offset)), page.path("collection").size());
      for (JsonNode hit : page.path("collection")) {
        assertEquals("branch", hit.path("type").asText());
        assertEquals(1, hit.path("descendantCount").asInt());
        seen.add(hit.path("termBaseIri").asText());
      }
    }
    assertEquals(IntStream.range(0, expectedCount).mapToObj(i -> iri(branches, "branch", i)).toList(), seen);
    assertEquals(expectedCount, Set.copyOf(seen).size());
    JsonNode end = search(branches, expectedCount, http);
    assertEquals(0, end.path("collection").size());
    assertEquals(expectedCount, end.path("totalCount").asInt());
    assertEquals(branches > 1000, end.path("countCapped").asBoolean());
  }

  private static JsonNode search(int branches, int offset, boolean http) throws Exception {
    SearchRequest request = SearchRequest.paged("a", List.of("branch"), List.of(new SearchRequest.SourceSelector(
        "bioportal", "BRANCH" + branches, new SearchRequest.VersionSelector(requireNonNull(VERSIONS.get(branches))))), null, 125, offset);
    JsonNode response;
    if (http) {
      var result = TestHttpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + "/search"))
          .header("Authorization", authorization).header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(JsonMapper.STRICT_MAPPER.writeValueAsString(request))).build());
      assertEquals(200, result.statusCode(), result.body());
      response = JsonMapper.STRICT_MAPPER.readTree(result.body());
    } else {
      response = JsonMapper.STRICT_MAPPER.valueToTree(new VersionAwareSearchService(provider).search(request));
    }
    assertEquals(VERSIONS.get(branches), response.path("sources").get(0).path("version").path("id").asText());
    return response.path("results").path("branch");
  }

  private static String iri(int count, String kind, int i) {
    return "http://branchtest/" + count + "/" + kind + "-" + String.format("%04d", i);
  }
}
