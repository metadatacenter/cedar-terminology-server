package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.BatchResourceDescription;
import org.metadatacenter.terms.search.ResourceDescriptionService;
import org.metadatacenter.terms.search.TerminologyLinksContract;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;
import org.metadatacenter.util.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end loopback HTTP verification of {@code POST /resources/describe} and
 * {@code POST /resources/description} through the real Dropwizard/Jersey server on ephemeral port 0.
 */
@Tag("integration")
public class ResourceDescriptionLoopbackIntegrationTest {
  private static final ObjectMapper JSON = JsonMapper.STRICT_MAPPER;
  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  static {
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(environment);
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER =
      new DropwizardTestSupport<>(TerminologyServerApplication.class,
          ResourceHelpers.resourceFilePath("test-config.yml"));

  private static @Nullable Path tempDir;
  private static @Nullable CatalogStore catalog;
  private static @Nullable CatalogSnapshotProvider provider;

  @BeforeAll
  static void setUp() throws Exception {
    SERVER.before();
    tempDir = Files.createTempDirectory("cedar-batch-describe-it-");
    catalog = CatalogStore.openFile(tempDir.resolve("catalog.sqlite").toString());
    catalog.initSchema();
    catalog.upsertOntology(new CatalogStore.OntologyInfo("DOID", "Human Disease Ontology",
        "http://purl.obolibrary.org/obo/doid", "OWL"));
    catalog.upsertOntology(new CatalogStore.OntologyInfo("EPA-PFAS", "EPA PFAS Method Lists",
        "https://metadatacenter.org/terminology/value-sets/epa-pfas", "custom"));
    catalog.upsertOntology(new CatalogStore.OntologyInfo("CORRUPT", "Corrupt Snapshot",
        "urn:source:corrupt", "OWL"));

    Path doidV1 = writeSnapshot("doid-v1.sqlite",
        new SourcePresentation("bioportal", "BioPortal",
            Map.of(
                "class", new SourcePresentation.LinkPattern(
                    "https://bioportal.bioontology.org/ontologies/{sourceAcronym}?p=classes&conceptid={termIri}",
                    "{serviceBase}/resources/icons/bioportal.png"),
                "branch", new SourcePresentation.LinkPattern(
                    "https://bioportal.bioontology.org/ontologies/{sourceAcronym}?p=classes&conceptid={termBaseIri}",
                    "{serviceBase}/resources/icons/bioportal.png"),
                "ontology", new SourcePresentation.LinkPattern(
                    "https://bioportal.bioontology.org/ontologies/{sourceAcronym}",
                    "{serviceBase}/resources/icons/bioportal.png")),
            Map.of()),
        List.of("http://purl.obolibrary.org/obo/DOID_4", "http://purl.obolibrary.org/obo/DOID_9351"));

    Path doidV2 = writeSnapshot("doid-v2.sqlite",
        new SourcePresentation("bioportal", "BioPortal",
            Map.of(
                "class", new SourcePresentation.LinkPattern(
                    "https://bioportal.bioontology.org/ontologies/{sourceAcronym}/releases/{version.id}?conceptid={termIri}",
                    "{serviceBase}/resources/icons/bioportal.png"),
                "branch", new SourcePresentation.LinkPattern(
                    "https://bioportal.bioontology.org/ontologies/{sourceAcronym}/releases/{version.id}?branch={termBaseIri}",
                    "{serviceBase}/resources/icons/bioportal.png")),
            Map.of()),
        List.of("http://purl.obolibrary.org/obo/DOID_4", "http://purl.obolibrary.org/obo/DOID_9351"));

    Path epaV1 = writeSnapshot("epa-v1.sqlite",
        new SourcePresentation("epa", "EPA",
            Map.of("class", new SourcePresentation.LinkPattern("{termIriRaw}", null)),
            Map.of(
                "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/477",
                new SourcePresentation.LinkPattern(
                    "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/477", null),
                "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/475",
                new SourcePresentation.LinkPattern(
                    "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/475", null))),
        List.of(
            "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/477",
            "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/475",
            "https://comptox.epa.gov/dashboard/chemical/details/DTXSID8031865"));

    Path corrupt = tempDir.resolve("corrupt.sqlite");
    try (var store = SnapshotStore.openFile(corrupt.toString())) {
      store.initSchema();
      store.addConcept("urn:corrupt:1", "Corrupt");
      store.setMeta(SourcePresentation.META_KEY, "{broken");
    }

    catalog.addSnapshot(new CatalogStore.SnapshotInfo("doid-pin-v1", "DOID", "2025-05-01", "2025-05-02", "2025-05-03",
        "OWL", "subsumption", 2, 1, doidV1.toString(), "r1", "public"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("doid-pin-v2", "DOID", "2026-07-01", "2026-07-02", "2026-07-03",
        "OWL", "subsumption", 2, 1, doidV2.toString(), "r2", "public"));
    catalog.setTag("DOID", CatalogStore.TAG_LATEST, "doid-pin-v2");
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("epa-pin-v1", "EPA-PFAS", "2026-10", "2026-10-27", "2026-10-27",
        "custom", "membership", 3, 2, epaV1.toString(), "r3", "public"));
    catalog.setTag("EPA-PFAS", CatalogStore.TAG_LATEST, "epa-pin-v1");
    catalog.addSnapshot(new CatalogStore.SnapshotInfo("corrupt-pin-v1", "CORRUPT", "1", "2026-01-01", "2026-01-01",
        "OWL", "subsumption", 1, 0, corrupt.toString(), "r4", "public"));
    catalog.setTag("CORRUPT", CatalogStore.TAG_LATEST, "corrupt-pin-v1");

    provider = new CatalogSnapshotProvider(catalog, Set.of("DOID", "EPA-PFAS", "CORRUPT"));
    ResourceDescriptionResource.injectService(new ResourceDescriptionService(provider));
  }

  @AfterAll
  static void tearDown() throws Exception {
    ResourceDescriptionResource.injectService(new ResourceDescriptionService(null));
    if (provider != null) provider.close();
    SERVER.after();
    if (tempDir != null) {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
          try { Files.deleteIfExists(path); } catch (Exception ignored) {}
        });
      }
    }
  }

  @Test
  void anonymousBatchMatchesSingleRouteAndIsolatesMixedItemFailuresOverRealHttp() throws Exception {
    String batchBody = """
        {
          "items": [
            { "key": "k-doid-v1", "reference": { "type": "class", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_9351", "version": { "id": "doid-pin-v1" } } },
            { "key": "k-doid-v1-reordered", "reference": { "version": { "id": "doid-pin-v1" }, "termIri": "http://purl.obolibrary.org/obo/DOID_9351", "sourceAcronym": "DOID", "sourceSystem": "bioportal", "type": "class" } },
            { "key": "k-doid-v2", "reference": { "type": "class", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_9351", "version": { "id": "doid-pin-v2" } } },
            { "key": "k-doid-branch", "reference": { "type": "branch", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termBaseIri": "http://purl.obolibrary.org/obo/DOID_9351", "version": { "id": "doid-pin-v2" } } },
            { "key": "k-epa-set-533", "reference": { "type": "valueSet", "sourceSystem": "epa", "sourceAcronym": "EPA-PFAS", "termBaseIri": "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/477", "version": "latest" } },
            { "key": "k-epa-set-537", "reference": { "type": "valueSet", "sourceSystem": "epa", "sourceAcronym": "EPA-PFAS", "termBaseIri": "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/475" } },
            { "key": "k-epa-chem", "reference": { "type": "class", "sourceSystem": "epa", "sourceAcronym": "EPA-PFAS", "termIri": "https://comptox.epa.gov/dashboard/chemical/details/DTXSID8031865", "version": { "id": "epa-pin-v1" } } },
            { "key": "k-missing-pin", "reference": { "type": "class", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_9351", "version": { "id": "does-not-exist" } } },
            { "key": "k-unknown-term", "reference": { "type": "class", "sourceSystem": "bioportal", "sourceAcronym": "DOID", "termIri": "http://purl.obolibrary.org/obo/DOID_000000", "version": { "id": "doid-pin-v1" } } },
            { "key": "k-malformed", "reference": { "type": "class", "sourceAcronym": "DOID", "termIri": "not a valid iri" } },
            { "key": "k-corrupt", "reference": { "type": "class", "sourceAcronym": "CORRUPT", "termIri": "urn:corrupt:1", "version": { "id": "corrupt-pin-v1" } } }
          ]
        }
        """;

    HttpResponse<String> batchResponse = post("/resources/describe", batchBody, "application/json");
    assertEquals(200, batchResponse.statusCode(), batchResponse.body());
    assertEquals("private, no-cache", batchResponse.headers().firstValue("Cache-Control").orElse(null));
    JsonNode parsed = JSON.readTree(batchResponse.body());
    JsonNode results = parsed.path("results");
    assertEquals(11, results.size());

    // Exact deterministic request order
    List<String> actualKeys = new ArrayList<>();
    for (JsonNode r : results) actualKeys.add(r.path("key").asText());
    assertEquals(List.of("k-doid-v1", "k-doid-v1-reordered", "k-doid-v2", "k-doid-branch",
        "k-epa-set-533", "k-epa-set-537", "k-epa-chem", "k-missing-pin", "k-unknown-term",
        "k-malformed", "k-corrupt"), actualKeys);

    // Exact parity between POST /resources/describe and POST /resources/description
    HttpResponse<String> singleResponse = post("/resources/description",
        "{\"type\":\"class\",\"sourceSystem\":\"bioportal\",\"sourceAcronym\":\"DOID\","
            + "\"termIri\":\"http://purl.obolibrary.org/obo/DOID_9351\",\"version\":{\"id\":\"doid-pin-v1\"}}",
        "application/json");
    assertEquals(200, singleResponse.statusCode());
    assertEquals(JSON.readTree(singleResponse.body()), results.get(0).path("description"));
    assertEquals(results.get(0).path("description"), results.get(1).path("description"));

    // Distinct pin & branch vs class links
    assertEquals("doid-pin-v2", results.get(2).at("/description/constraint/version/id").asText());
    assertTrue(results.get(2).at("/description/links/landingPage").asText().contains("conceptid="));
    assertTrue(results.get(3).at("/description/links/landingPage").asText().contains("branch="));
    assertEquals("branch", results.get(3).at("/description/constraint/type").asText());

    // Separate EPA value sets and CompTox chemical link
    assertEquals("https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/477",
        results.get(4).at("/description/links/landingPage").asText());
    assertEquals("https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/475",
        results.get(5).at("/description/links/landingPage").asText());
    assertEquals("https://comptox.epa.gov/dashboard/chemical/details/DTXSID8031865",
        results.get(6).at("/description/links/landingPage").asText());

    // Every successful description conforms to the closed contract (never puts errors in links)
    for (int i = 0; i <= 6; i++) {
      assertTrue(results.get(i).path("error").isMissingNode());
      assertTrue(TerminologyLinksContract.violations("ResourceDescription", results.get(i).path("description")).isEmpty());
    }

    // Independent item errors
    assertEquals(404, results.get(7).at("/error/statusCode").asInt());
    assertEquals("The requested version is not held", results.get(7).at("/error/message").asText());
    assertTrue(results.get(7).path("description").isMissingNode());

    assertEquals(404, results.get(8).at("/error/statusCode").asInt());
    assertEquals(400, results.get(9).at("/error/statusCode").asInt());

    assertEquals(500, results.get(10).at("/error/statusCode").asInt());
    assertEquals("Could not describe the terminology resource", results.get(10).at("/error/message").asText());
    assertDoesNotThrow(() -> UUID.fromString(results.get(10).at("/error/errorId").asText()));
    assertFalse(batchResponse.body().contains("{broken"));
  }

  @Test
  void rejectsInvalidBatchEnvelopesOversizedBodiesAndUnsupportedMediaTypesOverHttp() throws Exception {
    // Oversized items (> 100)
    ObjectNode oversizedItems = JSON.createObjectNode();
    ArrayNode items = oversizedItems.putArray("items");
    for (int i = 0; i <= BatchResourceDescription.MAX_ITEMS; i++) {
      items.addObject().put("key", "k-" + i)
          .putObject("reference").put("type", "ontology").put("sourceAcronym", "DOID");
    }
    HttpResponse<String> tooMany = post("/resources/describe", oversizedItems.toString(), "application/json");
    assertEquals(400, tooMany.statusCode());
    assertEquals(400, JSON.readTree(tooMany.body()).path("statusCode").asInt());

    // Duplicate keys
    HttpResponse<String> dupKey = post("/resources/describe",
        "{\"items\":[{\"key\":\"same\",\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\"}},"
            + "{\"key\":\"same\",\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\"}}]}",
        "application/json");
    assertEquals(400, dupKey.statusCode());

    // Oversized request payload (> 256 KiB) -> 413
    String huge = "{\"items\":[{\"key\":\"k1\",\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\""
        + "A".repeat(BatchResourceDescription.MAX_REQUEST_BYTES + 1024) + "\"}}]}";
    HttpResponse<String> tooLarge = post("/resources/describe", huge, "application/json");
    assertEquals(413, tooLarge.statusCode());
    assertEquals(413, JSON.readTree(tooLarge.body()).path("statusCode").asInt());

    // Unsupported media type -> 415
    HttpResponse<String> wrongMedia = post("/resources/describe", "{}", "text/plain");
    assertEquals(415, wrongMedia.statusCode());
  }

  @Test
  void handlesConcurrentLoopbackBatchRequestsWithoutCrossTalk() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Callable<Void>> tasks = new ArrayList<>();
      for (int worker = 0; worker < 8; worker++) {
        final int id = worker;
        tasks.add(() -> {
          String pin = (id % 2 == 0) ? "doid-pin-v1" : "doid-pin-v2";
          String key = "worker-" + id;
          String body = "{\"items\":[{\"key\":\"" + key + "\",\"reference\":{\"type\":\"class\","
              + "\"sourceSystem\":\"bioportal\",\"sourceAcronym\":\"DOID\","
              + "\"termIri\":\"http://purl.obolibrary.org/obo/DOID_4\",\"version\":{\"id\":\"" + pin + "\"}}}]}";
          HttpResponse<String> res = post("/resources/describe", body, "application/json");
          assertEquals(200, res.statusCode());
          JsonNode json = JSON.readTree(res.body());
          assertEquals(key, json.at("/results/0/key").asText());
          assertEquals(pin, json.at("/results/0/description/constraint/version/id").asText());
          return null;
        });
      }
      for (Future<Void> f : pool.invokeAll(tasks)) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static HttpResponse<String> post(String path, String body, String contentType) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://127.0.0.1:" + SERVER.getLocalPort() + path))
        .header("Content-Type", contentType)
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static Path writeSnapshot(String name, SourcePresentation profile, List<String> concepts) throws Exception {
    Path file = java.util.Objects.requireNonNull(tempDir).resolve(name);
    try (var store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      for (String iri : concepts) store.addConcept(iri, "Label " + iri);
      store.setMeta(SourcePresentation.META_KEY, JSON.writeValueAsString(profile));
    }
    return file;
  }
}
