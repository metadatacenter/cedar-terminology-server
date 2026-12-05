package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.*;
import org.metadatacenter.cedar.terminology.*;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Real HTTP requests with a local snapshot and a BioPortal whose index has no matching class. */
@Tag("integration")
class LocalSearchCompatibilityTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final FakeBioPortal BIOPORTAL;
  private static final String IRI = "http://example.org/media/audio";
  private static final String QUOTED = "http://example.org/chemical/quoted";
  static {
    try {
      BIOPORTAL = new FakeBioPortal();
      var env = new HashMap<>(CedarEnvironmentSource.getAll());
      env.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
      env.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
      env.putAll(BIOPORTAL.environment());
      CedarEnvironmentSource.setOverride(env);
      var dir = Files.createTempDirectory("search-compat-it");
      var snapshot = dir.resolve("snapshot.sqlite");
      try (var store = SnapshotStore.openFile(snapshot.toString())) {
        store.initSchema();
        store.addConcept(IRI, "audio");
        store.addConcept(QUOTED, "4\"-O-methyl");
        store.materialize();
      }
      var catalog = dir.resolve("catalog.sqlite");
      try (var store = CatalogStore.openFile(catalog.toString())) {
        store.initSchema();
        for (String source : List.of(FakeBioPortal.SUMMARY_ONLY, FakeBioPortal.ONTOLOGY)) {
          store.upsertOntology(new CatalogStore.OntologyInfo(source, "Local test", null, "OWL"));
          store.addSnapshot(new CatalogStore.SnapshotInfo("v1-" + source, source, "1.0", "2026-12-04",
              "2026-12-04T00:00:00Z", "OWL", "subsumption", 2, 0, snapshot.toString(), "v1-" + source, "open"));
          store.setTag(source, CatalogStore.TAG_LATEST, "v1-" + source);
        }
      }
      System.setProperty("terminologyStore.catalogPath", catalog.toString());
      System.setProperty("terminologyStore.localOntologies", FakeBioPortal.SUMMARY_ONLY + "," + FakeBioPortal.ONTOLOGY);
    } catch (Exception e) { throw new ExceptionInInitializerError(e); }
  }
  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER =
      new DropwizardTestSupport<>(TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));
  private static String auth;

  @BeforeAll static void start() throws Exception {
    SERVER.before();
    var config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_TERMINOLOGY));
    TestAuthUtil.installInMemoryUserService(config);
    auth = TestAuthUtil.getTestUser1AuthHeader(config);
  }
  @AfterAll static void stop() {
    try { SERVER.after(); } finally { BIOPORTAL.close(); LocalStoreTestProperties.clear(); }
  }
  private JsonNode send(String path, String body) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + SERVER.getLocalPort() + path))
        .header("Authorization", auth);
    if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
    var response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }
  private JsonNode search(String query, String source, String scope, int offset) throws Exception {
    return send("/bioportal/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
        + "&sources=" + source + "&scope=" + scope + "&limit=1&offset=" + offset, null);
  }
  @Test void valuesPickerCanSelectLocalClassWhenRemoteSearchIsEmpty() throws Exception {
    var answer = search("audio", FakeBioPortal.SUMMARY_ONLY, "classes,values", 0);
    assertEquals(1, answer.path("totalCount").asInt());
    assertEquals(IRI, answer.path("collection").get(0).path("@id").asText());
    assertEquals("audio", answer.path("collection").get(0).path("prefLabel").asText());
    assertTrue(search("audio", FakeBioPortal.SUMMARY_ONLY, "classes,values", 1).path("collection").isEmpty());
    assertTrue(search("audio", FakeBioPortal.SUMMARY_ONLY, "values", 0).path("collection").isEmpty());
    assertTrue(search("not present", FakeBioPortal.SUMMARY_ONLY, "classes,values", 0).path("collection").isEmpty());
  }
  @Test void nonemptyRemoteClassAndValueResultsArePreserved() throws Exception {
    assertEquals(FakeBioPortal.HEART, search("heart", FakeBioPortal.ONTOLOGY, "classes,values", 0)
        .path("collection").get(0).path("@id").asText());
    assertFalse(search("yes", FakeBioPortal.VS_COLLECTION, "classes,values", 0).path("collection").isEmpty());
  }
  @Test void escapedLabelSurvivesGetAndJsonPostTransport() throws Exception {
    for (String query : List.of("4\"-O-methyl", "4\\\"-O-methyl")) {
      for (String scope : List.of("classes", "classes,values")) {
        var result = search(query, FakeBioPortal.SUMMARY_ONLY, scope, 0).path("collection").get(0);
        assertEquals(QUOTED, result.path("@id").asText());
        assertEquals("4\"-O-methyl", result.path("prefLabel").asText());
      }
      var body = JSON.createObjectNode();
      var parameters = body.putObject("parameterObject");
      parameters.put("inputText", query);
      var constraints = parameters.putObject("valueConstraints");
      for (String part : List.of("ontologies", "branches", "classes", "valueSets")) constraints.putArray(part);
      constraints.withArray("ontologies").addObject().put("acronym", FakeBioPortal.SUMMARY_ONLY);
      body.put("limit", 10).put("offset", 0);
      assertEquals(QUOTED, send("/bioportal/integrated-search", body.toString()).path("collection").get(0).path("@id").asText());
    }
  }
}
