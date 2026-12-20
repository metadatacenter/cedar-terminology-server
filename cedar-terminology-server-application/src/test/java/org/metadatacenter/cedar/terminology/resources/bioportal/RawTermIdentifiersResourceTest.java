package org.metadatacenter.cedar.terminology.resources.bioportal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.*;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.test.TestAuthUtil;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
class RawTermIdentifiersResourceTest {
  private static final String BASE = "http://raw/";
  private static final Path DIRECTORY;
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER;
  private static Client client;
  private static String auth;
  static {
    var environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(environment);
    try {
      DIRECTORY = Files.createTempDirectory("raw-iri-http");
      Path snapshot = DIRECTORY.resolve("snapshot.sqlite"), catalog = DIRECTORY.resolve("catalog.sqlite");
      try (var store = SnapshotStore.openFile(snapshot.toString())) {
        store.initSchema();
        for (String suffix : List.of("+", "%2B", "%25", "%2F")) {
          store.addConcept(BASE + "branch" + suffix, "Branch " + suffix);
          store.addConcept(BASE + "CD3" + suffix, "Term " + suffix);
          store.addEdge(BASE + "CD3" + suffix, BASE + "branch" + suffix, "rdfs:subClassOf");
        }
        store.materialize();
      }
      try (var store = CatalogStore.openFile(catalog.toString())) {
        store.initSchema(); store.upsertOntology(new CatalogStore.OntologyInfo("RAW", "Raw IRIs", null, "OWL"));
        store.addSnapshot(new CatalogStore.SnapshotInfo("v1", "RAW", "1", "2026-01-01", "2026-01-01T00:00:00Z",
            "OWL", "subsumption", 8, 4, snapshot.toString(), "fixture", "open"));
        store.setTag("RAW", CatalogStore.TAG_LATEST, "v1");
        store.setOntologyIri("RAW", BASE, BASE);
      }
      System.setProperty("terminologyStore.catalogPath", catalog.toString());
      System.setProperty("terminologyStore.localOntologies", "RAW");
    } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    SERVER = new DropwizardTestSupport<>(TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));
  }
  @BeforeAll static void start() throws Exception {
    SERVER.before();
    var config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_TERMINOLOGY));
    TestAuthUtil.installInMemoryUserService(config); auth = TestAuthUtil.getTestUser1AuthHeader(config);
    client = ClientBuilder.newClient();
  }
  @AfterAll static void stop() throws Exception {
    try { if (client != null) client.close(); SERVER.after(); }
    finally {
      LocalStoreTestProperties.clear();
      try (var files = Files.walk(DIRECTORY)) {
        for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
      }
    }
  }
  @Test void jsonIdentityAgreesWithEncodedClassReadAndMembership() throws Exception {
    for (String suffix : List.of("+", "%2B", "%25", "%2F")) {
      String root = BASE + "branch" + suffix, term = BASE + "CD3" + suffix;
      try (Response response = client.target(base() + "ontologies/RAW/classes/" + encoded(term)).request()
          .header("Authorization", auth).get()) {
        assertEquals(200, response.getStatus()); assertEquals(term, response.readEntity(JsonNode.class).path("@id").asText());
      }
      try (Response response = client.target(base() + "ontologies/RAW/classes/" + encoded(term)).request().get()) {
        assertEquals(401, response.getStatus(), "Identifier encoding must not bypass class-read authorization");
      }
      for (String relation : List.of("children", "descendants")) {
        try (Response response = client.target(base() + "ontologies/RAW/classes/" + encoded(root) + "/" + relation)
            .request().header("Authorization", auth).get()) {
          assertEquals(200, response.getStatus(), relation + " for " + suffix);
          JsonNode page = response.readEntity(JsonNode.class);
          assertEquals(1, page.path("totalCount").asInt());
          assertEquals(term, page.path("collection").get(0).path("@id").asText());
        }
      }
      for (boolean encodedInput : List.of(false, true)) {
        ObjectNode constraints = MAPPER.createObjectNode();
        for (String name : List.of("ontologies", "classes", "valueSets")) constraints.putArray(name);
        constraints.putArray("branches").addObject().put("uri", encodedInput ? encoded(root) : root)
            .put("acronym", "RAW").put("version", "v1").put("maxDepth", 1).put("operator", "descendant-of");
        ObjectNode retrieve = MAPPER.createObjectNode().put("limit", 1).put("offset", 0);
        retrieve.set("valueConstraints", constraints);
        JsonNode page = post("integrated-retrieve", retrieve);
        assertEquals(1, page.path("totalCount").asInt()); assertEquals(term, page.path("collection").get(0).path("@id").asText());
        // A stored move is accepted and ignored: retrieval answers as before, and the move adds no term
        // to a search nothing matches.
        constraints.putArray("actions").addObject().put("action", "move").put("termUri", encodedInput ? encoded(term) : term)
            .put("source", "RAW").put("type", "OntologyClass").put("to", 0);
        page = post("integrated-retrieve", retrieve);
        assertEquals(1, page.path("totalCount").asInt()); assertEquals(term, page.path("collection").get(0).path("@id").asText());
        ObjectNode search = MAPPER.createObjectNode().put("limit", 1).put("inputText", "no matching label");
        search.set("valueConstraints", constraints);
        page = post("integrated-search", search);
        assertEquals(0, page.path("totalCount").asInt()); assertEquals(0, page.path("collection").size());
        if (!encodedInput) {
          ObjectNode verification = MAPPER.createObjectNode().put("termIri", term); verification.set("valueConstraints", constraints);
          assertEquals("passed", post("validate-term", verification).path("status").asText());
        }
      }
    }
  }
  private static String base() { return "http://127.0.0.1:" + SERVER.getLocalPort() + "/bioportal/"; }
  private static String encoded(String iri) { return URLEncoder.encode(iri, StandardCharsets.UTF_8); }
  private static JsonNode post(String endpoint, ObjectNode body) {
    try (Response response = client.target(base() + endpoint).request().post(Entity.json(body))) {
      assertEquals(200, response.getStatus(), endpoint); return response.readEntity(JsonNode.class);
    }
  }
}
