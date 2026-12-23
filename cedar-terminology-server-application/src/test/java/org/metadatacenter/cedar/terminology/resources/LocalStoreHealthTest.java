package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A configured local store that can answer nothing is refused at startup and named in the health report.
 *
 * <p>A blank catalog used to open, log the store as enabled and leave no trace in the health report. A
 * blank index used to answer every corpus-wide search with zero results.
 */
@Tag("integration")
class LocalStoreHealthTest {
  private static final String STORE = "terminology-store";
  private static final String INDEX = "search-index";
  private static final String IRI = "http://ex/cell";

  @TempDir
  Path directory;

  @BeforeAll
  static void environment() {
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(environment);
  }

  @AfterEach
  void clear() {
    LocalStoreTestProperties.clear();
  }

  @Test
  void aServerWithoutALocalStoreReportsNoStoreCheck() throws Exception {
    serve(server -> {
      JsonNode health = health(server);
      assertTrue(health.path(STORE).isMissingNode(), health.toString());
      assertTrue(health.path(INDEX).isMissingNode(), health.toString());
    });
  }

  @Test
  void aUsableStoreIsHealthyAndAnswersACorpusWideSearch() throws Exception {
    configure(catalog("bioportal", "EX", true), "EX");
    System.setProperty("terminologyStore.searchIndexPath", index("EX", "v1").toString());

    serve(server -> {
      JsonNode health = health(server);
      for (String check : List.of(STORE, INDEX)) {
        assertUsable(health.path(check));
      }
      HttpResponse<String> response = search(server);
      assertEquals(200, response.statusCode(), response.body());
      assertEquals(1, JsonMapper.STRICT_MAPPER.readTree(response.body())
          .path("results").path("class").path("totalCount").asInt(), response.body());
    });
  }

  @Test
  void aStoreHoldingOnlyAnUnversionedDistributionIsHealthy() throws Exception {
    configure(catalog("bioportal-current", "GAZ", true), "bioportal-current:GAZ");
    System.setProperty("terminologyStore.localOnly", "true");

    serve(server -> assertUsable(health(server).path(STORE)));
  }

  @Test
  void anEmptyCatalogIsReportedAndNotServedWhileBioPortalStillAnswers() throws Exception {
    Path catalog = Files.createFile(directory.resolve("catalog.sqlite"));
    configure(catalog, "EX");

    serve(server -> {
      JsonNode check = health(server).path(STORE);
      assertTrue(check.path("healthy").asBoolean(), check.toString());
      assertUnusable(check, catalog);
      assertEquals(503, search(server).statusCode());
    });
  }

  @Test
  void anUnusableCatalogFailsTheHealthOfAStrictLocalServer() throws Exception {
    Path missing = directory.resolve("missing.sqlite");
    Path invalid = Files.writeString(directory.resolve("invalid.sqlite"), "not a database ".repeat(100));
    Path empty = catalog("bioportal", "EX", false);
    for (Path catalog : List.of(missing, invalid, empty)) {
      configure(catalog, "EX");
      System.setProperty("terminologyStore.localOnly", "true");

      serve(server -> {
        JsonNode check = health(server).path(STORE);
        assertTrue(check.has("healthy") && !check.path("healthy").asBoolean(), catalog + ": " + check);
        assertUnusable(check, catalog);
      });
    }
    assertFalse(Files.exists(missing), "opening a missing catalog must not create one");
  }

  @Test
  void anIndexThatCanAnswerNothingIsReportedAndNotSearched() throws Exception {
    Path blank = Files.createFile(directory.resolve("blank-index.sqlite"));
    Path catalog = catalog("bioportal", "EX", true);
    for (Path index : List.of(blank, index("EX", "not-in-the-catalog"))) {
      configure(catalog, "EX");
      System.setProperty("terminologyStore.searchIndexPath", index.toString());

      serve(server -> {
        JsonNode health = health(server);
        assertUsable(health.path(STORE));
        JsonNode check = health.path(INDEX);
        assertTrue(check.path("healthy").asBoolean(), "the index stays optional: " + check);
        assertUnusable(check, index);
        assertEquals(400, search(server).statusCode(), "a corpus-wide search must not answer zero results");
      });
    }
  }

  private static void assertUsable(JsonNode check) {
    assertTrue(check.path("healthy").asBoolean(), check.toString());
    assertTrue(check.path("message").asText().endsWith(" is reachable"), check.toString());
  }

  private static void assertUnusable(JsonNode check, Path file) {
    String message = check.path("message").asText();
    assertTrue(message.contains(file.toString()) && message.contains("is unreachable"), check.toString());
  }

  private void configure(Path catalog, String ontologies) {
    System.setProperty("terminologyStore.catalogPath", catalog.toString());
    System.setProperty("terminologyStore.localOntologies", ontologies);
    System.setProperty("terminologyStore.telemetryEnabled", "false");
  }

  /** A catalog of one source, whose current snapshot holds one concept or none. */
  private Path catalog(String system, String acronym, boolean content) throws Exception {
    Path snapshot = directory.resolve(acronym + "-snapshot.sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(snapshot.toString())) {
      store.initSchema();
      if (content) store.addConcept(IRI, "cell");
      store.materialize();
    }
    Path file = directory.resolve(acronym + "-catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(file.toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo(system, acronym, acronym, null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("v1", acronym, "1.0", "2026-01-01", "2026-01-01T00:00:00Z",
          "OWL", "subsumption", content ? 1 : 0, 0, snapshot.toString(), "v1", "open", system));
      catalog.setTag(system, acronym, CatalogStore.TAG_LATEST, "v1");
    }
    return file;
  }

  private Path index(String acronym, String version) throws Exception {
    Path file = directory.resolve(version + "-index.sqlite");
    try (SearchIndexStore index = SearchIndexStore.openFile(file.toString())) {
      index.initSchema();
      index.replaceOntology(acronym, version, "2026-01-01T00:00:00Z",
          List.of(new SearchIndexStore.IndexedTerm(acronym, IRI, "cell", false, null, false, 0)), Map.of());
    }
    return file;
  }

  @FunctionalInterface
  private interface Assertions {
    void check(DropwizardTestSupport<TerminologyServerConfiguration> server) throws Exception;
  }

  private static void serve(Assertions assertions) throws Exception {
    DropwizardTestSupport<TerminologyServerConfiguration> server = new DropwizardTestSupport<>(
        TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));
    server.before();
    try {
      assertions.check(server);
    } finally {
      server.after();
    }
  }

  private static JsonNode health(DropwizardTestSupport<TerminologyServerConfiguration> server) throws Exception {
    return JsonMapper.STRICT_MAPPER.readTree(HttpClient.newHttpClient().send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + server.getAdminPort() + "/healthcheck"))
        .GET().build(), HttpResponse.BodyHandlers.ofString()).body());
  }

  /** A search that names no source, which only the cross-snapshot index can answer. */
  private static HttpResponse<String> search(DropwizardTestSupport<TerminologyServerConfiguration> server)
      throws Exception {
    return HttpClient.newHttpClient().send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + server.getLocalPort() + "/search"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString("{\"query\":\"cell\",\"types\":[\"class\"]}"))
        .build(), HttpResponse.BodyHandlers.ofString());
  }
}
