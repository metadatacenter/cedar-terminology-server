package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A configured cross-snapshot index that does not open is named in the health report.
 *
 * <p>The server keeps serving without it, so the check reports rather than fails. Before it existed,
 * the only record of the lost corpus-wide search was one line in the startup log.
 */
@Tag("integration")
class SearchIndexHealthTest {
  private static final Path DIRECTORY;
  private static final Path MISSING_INDEX;

  static {
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(environment);
    try {
      DIRECTORY = Files.createTempDirectory("search-index-health-it");
      Path catalog = DIRECTORY.resolve("catalog.sqlite");
      // The catalog must be servable, or the server refuses it and never reaches the index.
      Path snapshot = DIRECTORY.resolve("snapshot.sqlite");
      try (SnapshotStore store = SnapshotStore.openFile(snapshot.toString())) {
        store.initSchema();
        store.addConcept("http://ex/cell", "cell");
        store.materialize();
      }
      try (CatalogStore store = CatalogStore.openFile(catalog.toString())) {
        store.initSchema();
        store.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
        store.addSnapshot(new CatalogStore.SnapshotInfo("v1", "EX", "1.0", "2026-01-01", "2026-01-01T00:00:00Z",
            "OWL", "subsumption", 1, 0, snapshot.toString(), "v1", "open"));
        store.setTag("EX", CatalogStore.TAG_LATEST, "v1");
      }
      MISSING_INDEX = DIRECTORY.resolve("search-index.sqlite");
      System.setProperty("terminologyStore.catalogPath", catalog.toString());
      System.setProperty("terminologyStore.localOntologies", "EX");
      System.setProperty("terminologyStore.searchIndexPath", MISSING_INDEX.toString());
      System.setProperty("terminologyStore.telemetryEnabled", "false");
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER = new DropwizardTestSupport<>(
      TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  static void start() throws Exception {
    SERVER.before();
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      SERVER.after();
    } finally {
      LocalStoreTestProperties.clear();
      try (var files = Files.walk(DIRECTORY)) {
        files.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }

  @Test
  void anIndexThatDidNotOpenIsReportedWithoutFailingTheServer() throws Exception {
    HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getAdminPort() + "/healthcheck"))
        .GET().build(), HttpResponse.BodyHandlers.ofString());
    JsonNode check = JsonMapper.STRICT_MAPPER.readTree(response.body()).path("search-index");

    assertTrue(check.path("healthy").asBoolean(), response.body());
    String message = check.path("message").asText();
    assertTrue(message.contains(MISSING_INDEX.toString()), message);
    assertTrue(message.contains("is unreachable"), message);
    assertFalse(Files.exists(MISSING_INDEX), "opening a missing index must not create one");
  }
}
