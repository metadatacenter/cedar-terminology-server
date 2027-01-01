package org.metadatacenter.cedar.terminology.resources;

import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A server started without a catalog answers the versioned routes 503, saying no local store is configured.
 * <p>
 * The search service an earlier start opened is held in a static field. Surefire runs every class of the module in
 * one JVM, so a start without a catalog that did not reset it served the store of whichever class ran before, and
 * these two answered 200 after {@code LocalStoreResourceTest}.
 */
@Tag("integration")
public class NoCatalogSearchTest {

  static {
    LocalStoreTestProperties.clear();
    System.setProperty(VersionAwareSearchResource.PROP_SEARCH_LIMIT_MILLIS, "300");
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    // Nothing here reads BioPortal; an address that refuses connections keeps it so.
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(environment);
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER =
      new DropwizardTestSupport<>(TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));
  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  @BeforeAll
  static void start() throws Exception {
    SERVER.before();
  }

  @AfterAll
  static void stop() {
    SERVER.after();
    LocalStoreTestProperties.clear();
  }

  @Test
  void theVersionedSearchSaysThatNoCatalogIsConfigured() throws Exception {
    HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
            URI.create("http://localhost:" + SERVER.getLocalPort() + "/search"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(
            "{\"query\":\"melanoma\",\"types\":[\"class\"],\"sources\":[{\"sourceAcronym\":\"LOCALTEST\"}]}"))
        .build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(503, response.statusCode(), response.body());
    assertTrue(response.body().contains("no catalog is configured"), response.body());
  }

  @Test
  void aSearchStoppedAtItsTimeLimitSaysWhatToDo(@TempDir Path directory) throws Exception {
    String path = directory.resolve("index.sqlite").toString();
    try (SearchIndexStore writer = SearchIndexStore.openFile(path)) {
      writer.initSchema();
    }
    try (SearchIndexStore index = SearchIndexStore.openForRead(path);
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(CatalogStore.openInMemory(), Set.of())) {
      VersionAwareSearchResource.injectSearchService(new VersionAwareSearchService(provider, index) {
        @Override
        public SearchResponse search(SearchRequest request) throws SQLException {
          while (true) {
            index.indexedVersion("LOCALTEST");
          }
        }
      });
      HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
              URI.create("http://localhost:" + SERVER.getLocalPort() + "/search"))
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString("{\"query\":\"a b c\"}"))
          .build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(503, response.statusCode(), response.body());
      assertTrue(response.body().contains("The search took too long and was stopped."), response.body());
    } finally {
      VersionAwareSearchResource.injectSearchService(null);
    }
  }

  @Test
  void theHierarchySaysThatNoCatalogIsConfigured() throws Exception {
    HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
            URI.create("http://localhost:" + SERVER.getLocalPort()
                + "/search/hierarchy?source_acronym=LOCALTEST&term_iri=http%3A%2F%2Flocaltest%2Fcancer&version_id=v2"))
        .GET().build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(503, response.statusCode(), response.body());
    assertTrue(response.body().contains("no catalog is configured"), response.body());
  }
}
