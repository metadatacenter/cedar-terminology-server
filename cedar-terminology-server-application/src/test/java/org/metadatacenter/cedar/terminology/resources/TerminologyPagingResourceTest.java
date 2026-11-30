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
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The terminology server's paged routes read by limit and offset, answered in CEDAR's body envelope,
 * over HTTP against a local store.
 *
 * <p>The fixture's one ontology has a root with 23 children whose labels are written out of order, so
 * paging has something to walk and an offset something to land inside. Each route family is checked
 * for what a client relies on: that an offset lands where it says, that the links carry the filters,
 * that a limit defaults to 100 and is refused above 500, and that the withdrawn page-number paging is
 * refused, except for the {@code page} 1 that published clients send in a JSON body.
 */
@Tag("integration")
public class TerminologyPagingResourceTest {

  private static final String ONT = "PAGETEST";
  private static final String BASE = "http://pagetest/";
  private static final String ROOT = BASE + "root";
  private static final int CHILDREN = 23;
  private static String version;

  static {
    Map<String, String> environment =
        new HashMap<>(org.metadatacenter.config.environment.CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    // No case here asks BioPortal. An address that refuses connections keeps it so, rather than the
    // BioPortal the environment names, which is the real one on a workstation.
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    org.metadatacenter.config.environment.CedarEnvironmentSource.setOverride(environment);
    try {
      Path dir = Files.createTempDirectory("terminology-paging-it");
      Path snapshot = dir.resolve("snap.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(snapshot.toString())) {
        s.initSchema();
        s.addConcept(ROOT, "Root");
        for (int i = 0; i < CHILDREN; i++) {
          int k = (int) (((long) i * 1_000_003 + 7) % CHILDREN);
          s.addConcept(BASE + "c" + k, String.format("Child %03d", k));
          s.addEdge(BASE + "c" + k, ROOT, "rdfs:subClassOf");
        }
        s.materialize();
        version = s.normalizedContentHash(true);
      }
      Path catalog = dir.resolve("catalog.sqlite");
      try (CatalogStore c = CatalogStore.openFile(catalog.toString())) {
        c.initSchema();
        c.upsertOntology(new CatalogStore.OntologyInfo(ONT, "Paging Test", null, "OWL"));
        c.addSnapshot(new CatalogStore.SnapshotInfo(version, ONT, "1.0", "2026-01-01", "2026-01-01T00:00:00Z",
            "OWL", "subsumption", CHILDREN + 1, CHILDREN, snapshot.toString(), "p1", "open"));
        c.setTag(ONT, CatalogStore.TAG_LATEST, version);
        c.setOntologyIri(ONT, BASE, BASE);
      }
      System.setProperty("terminologyStore.catalogPath", catalog.toString());
      System.setProperty("terminologyStore.localOntologies", ONT);
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER =
      new DropwizardTestSupport<>(TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static String authHeader;

  @BeforeAll
  public static void setUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_TERMINOLOGY);
    CedarConfig cedarConfig = CedarConfig.getInstance(environment);
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    authHeader = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
  }

  @AfterAll
  public static void tearDown() {
    try {
      SERVER.after();
    } finally {
      LocalStoreTestProperties.clear();
    }
  }

  private static String children(String query) {
    return "/bioportal/ontologies/" + ONT + "/classes/" + URLEncoder.encode(ROOT, StandardCharsets.UTF_8)
        + "/children" + query;
  }

  // ---- a GET route that pages by number upstream -------------------------------------------------

  @Test
  public void anOffsetLandsWhereItSaysAndTheEnvelopeSaysSo() throws Exception {
    List<String> whole = labels(get(children("?limit=100")));

    JsonNode page = get(children("?limit=5&offset=7"));

    assertEquals(whole.subList(7, 12), labels(page));
    assertEquals(CHILDREN, page.get("totalCount").asInt());
    assertEquals(7, page.get("currentOffset").asLong());
    assertEquals(5, page.get("request").get("limit").asInt());
    assertEquals(7, page.get("request").get("offset").asInt());
    assertEquals("12", param(page.get("paging").get("next").asText(), "offset"));
    assertEquals("20", param(page.get("paging").get("last").asText(), "offset"));
  }

  @Test
  public void followingNextVisitsEveryChildOnceInTheSourcesOrder() throws Exception {
    List<String> whole = labels(get(children("")));

    List<String> walked = new ArrayList<>();
    String next = children("?limit=6");
    while (next != null) {
      JsonNode page = get(next);
      walked.addAll(labels(page));
      next = page.get("paging").has("next") ? pathOf(page.get("paging").get("next").asText()) : null;
    }

    assertEquals(CHILDREN, whole.size());
    assertEquals(whole, walked);
  }

  @Test
  public void aPageCarriesTheEnvelopeAndNoneOfTheWithdrawnFields() throws Exception {
    JsonNode page = get(children("?limit=5&offset=5"));

    assertEquals(5, page.get("currentOffset").asLong());
    assertEquals(5, page.get("request").get("limit").asInt());
    assertEquals(5, page.get("request").get("offset").asInt());
    assertTrue(page.has("paging"));
    assertNoPageNumberFields(page);
    String next = page.get("paging").get("next").asText();
    assertEquals("10", param(next, "offset"));
    assertEquals(200, status(pathOf(next)), "a link can be followed");
  }

  @Test
  public void withoutALimitAPageHoldsAHundred() throws Exception {
    JsonNode page = get(children(""));

    assertEquals(100, page.get("request").get("limit").asInt());
    assertEquals(0, page.get("request").get("offset").asInt());
    assertEquals(0, page.get("currentOffset").asLong());
  }

  @Test
  public void aLimitOfFiveHundredIsServedAndOneMoreIsRefused() throws Exception {
    assertEquals(500, get(children("?limit=500")).get("request").get("limit").asInt());
    assertEquals(400, status(children("?limit=501")));
    assertEquals(400, status(children("?limit=0")));
    assertEquals(400, status(children("?offset=-1")));
  }

  @Test
  public void everyPageNumberParameterIsRefusedNamingLimitAndOffset() throws Exception {
    for (String query : List.of("?page=1", "?page=2", "?pageSize=5", "?page_size=5", "?page=1&limit=5",
        "?pageSize=5&offset=5")) {
      HttpResponse<String> r = send(HttpRequest.newBuilder(uri(children(query))).GET());
      assertEquals(400, r.statusCode(), query + " -> " + r.body());
      assertTrue(r.body().contains("limit") && r.body().contains("offset"), query + " -> " + r.body());
    }
  }

  @Test
  public void aPageNumberParameterIsRefusedNamingIt() throws Exception {
    for (String name : List.of("page", "pageSize", "page_size")) {
      HttpResponse<String> r = send(HttpRequest.newBuilder(uri(children("?" + name + "=2"))).GET());
      assertEquals(400, r.statusCode(), name + " -> " + r.body());
      assertEquals("2", JsonMapper.STRICT_MAPPER.readTree(r.body()).path("parameters").path(name).asText(null),
          name + " -> " + r.body());
    }
  }

  // ---- integrated search, a POST -----------------------------------------------------------------

  @Test
  public void integratedSearchTakesAnOffsetInItsBodyAndAnswersWithoutLinks() throws Exception {
    String constraint = "{\"ontologies\":[{\"uri\":\"https://data.bioontology.org/ontologies/" + ONT
        + "\",\"acronym\":\"" + ONT + "\",\"name\":\"" + ONT + "\"}],\"branches\":[],\"valueSets\":[],"
        + "\"classes\":[]}";
    JsonNode whole = post("/bioportal/integrated-search", "{\"parameterObject\":{\"valueConstraints\":" + constraint
        + ",\"inputText\":\"child\"},\"limit\":100}");

    JsonNode page = post("/bioportal/integrated-search", "{\"parameterObject\":{\"valueConstraints\":" + constraint
        + ",\"inputText\":\"child\"},\"limit\":4,\"offset\":9}");

    assertEquals(labels(whole).subList(9, 13), labels(page));
    assertEquals(9, page.get("currentOffset").asLong());
    assertEquals(4, page.get("request").get("limit").asInt());
    assertFalse(page.has("paging"), "a POST has no URL to link to");
    assertNoPageNumberFields(page);
  }

  @Test
  public void integratedSearchServesThePublishedEditorsBodyAtTheDefaultLimit() throws Exception {
    String body = "{\"parameterObject\":{\"valueConstraints\":" + localConstraint() + ",\"inputText\":\"child\"}";

    JsonNode legacy = post("/bioportal/integrated-search", body + ",\"page\":1,\"pageSize\":50}");
    JsonNode sizeOnly = post("/bioportal/integrated-search", body + ",\"pageSize\":5}");
    JsonNode bare = post("/bioportal/integrated-search", body + "}");

    assertEquals(100, legacy.get("request").get("limit").asInt(), "pageSize is ignored");
    assertEquals(0, legacy.get("currentOffset").asLong());
    assertEquals(CHILDREN, legacy.get("collection").size());
    assertEquals(100, sizeOnly.get("request").get("limit").asInt(), "pageSize without page is page 1");
    assertEquals(100, bare.get("request").get("limit").asInt());
    assertNoPageNumberFields(legacy);
  }

  @Test
  public void integratedSearchRefusesAnyOtherPageAndALimitAboveFiveHundred() throws Exception {
    String body = "{\"parameterObject\":{\"valueConstraints\":" + localConstraint() + ",\"inputText\":\"child\"}";

    HttpResponse<String> second = send(HttpRequest.newBuilder(uri("/bioportal/integrated-search"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body + ",\"page\":2,\"pageSize\":50}")));
    assertEquals(400, second.statusCode(), second.body());
    assertTrue(second.body().contains("limit") && second.body().contains("offset"), second.body());
    assertEquals(400, postStatus("/bioportal/integrated-search", body + ",\"page\":2,\"limit\":4}"));
    assertEquals(500, post("/bioportal/integrated-search", body + ",\"limit\":500}").get("request").get("limit")
        .asInt());
    assertEquals(400, postStatus("/bioportal/integrated-search", body + ",\"limit\":501}"));
  }

  private static String localConstraint() {
    return "{\"ontologies\":[{\"uri\":\"https://data.bioontology.org/ontologies/" + ONT
        + "\",\"acronym\":\"" + ONT + "\",\"name\":\"" + ONT + "\"}],\"branches\":[],\"valueSets\":[],"
        + "\"classes\":[]}";
  }

  @Test
  public void aLocallyServedFieldKeepsItsExclusionsAndMoves() throws Exception {
    String ontology = "{\"uri\":\"https://data.bioontology.org/ontologies/" + ONT + "\",\"acronym\":\"" + ONT
        + "\",\"name\":\"" + ONT + "\"}";
    String plain = "{\"ontologies\":[" + ontology + "],\"branches\":[],\"valueSets\":[],\"classes\":[]}";
    List<String> before = labels(post("/bioportal/integrated-search", "{\"parameterObject\":{\"valueConstraints\":"
        + plain + ",\"inputText\":\"child\"},\"limit\":100}"));
    String first = before.get(0);
    String second = before.get(1);
    String firstIri = BASE + "c" + Integer.parseInt(first.substring(first.length() - 3));
    String secondIri = BASE + "c" + Integer.parseInt(second.substring(second.length() - 3));
    String arranged = "{\"ontologies\":[" + ontology + "],\"branches\":[],\"valueSets\":[],\"classes\":[],"
        + "\"actions\":[{\"action\":\"delete\",\"termUri\":\"" + firstIri + "\",\"type\":\"OntologyClass\","
        + "\"source\":\"" + ONT + "\"},{\"to\":7,\"action\":\"move\",\"termUri\":\"" + secondIri
        + "\",\"type\":\"OntologyClass\",\"source\":\"" + ONT + "\"}]}";

    List<String> walked = new ArrayList<>();
    for (int offset = 0; offset < CHILDREN; offset += 5) {
      walked.addAll(labels(post("/bioportal/integrated-search", "{\"parameterObject\":{\"valueConstraints\":"
          + arranged + ",\"inputText\":\"child\"},\"limit\":5,\"offset\":" + offset + "}")));
    }

    assertEquals(CHILDREN - 1, walked.size(), "the deleted term is gone and nothing else is");
    assertFalse(walked.contains(first));
    assertEquals(second, walked.get(7), "the moved term is at its position, on the second page");
  }

  // ---- the versioned search and its hierarchy ----------------------------------------------------

  @Test
  public void theVersionedSearchPagesEachBlockByOffset() throws Exception {
    String body = "{\"query\":\"child\",\"types\":[\"class\"],\"sources\":[{\"sourceAcronym\":\"" + ONT + "\"}]";
    JsonNode whole = post("/search", body + "}").get("results").get("class");

    JsonNode block = post("/search", body + ",\"limit\":3,\"offset\":4}").get("results").get("class");

    assertEquals(labels(whole, "termLabel").subList(4, 7), labels(block, "termLabel"));
    assertEquals(4, block.get("currentOffset").asLong());
    assertEquals(3, block.get("request").get("limit").asInt());
    assertNoPageNumberFields(block);
  }

  @Test
  public void theVersionedSearchIgnoresPageOneRefusesTheRestAndBoundsItsLimit() throws Exception {
    String body = "{\"query\":\"child\",\"types\":[\"class\"],\"sources\":[{\"sourceAcronym\":\"" + ONT + "\"}]";

    JsonNode legacy = post("/search", body + ",\"page\":1,\"pageSize\":50}").get("results").get("class");

    assertEquals(100, legacy.get("request").get("limit").asInt(), "pageSize is ignored");
    assertEquals(0, legacy.get("currentOffset").asLong());
    assertEquals(3, post("/search", body + ",\"page\":1,\"limit\":3}").get("results").get("class")
        .get("request").get("limit").asInt());
    assertEquals(400, postStatus("/search", body + ",\"page\":2}"));
    assertEquals(500, post("/search", body + ",\"limit\":500}").get("results").get("class").get("request")
        .get("limit").asInt());
    assertEquals(400, postStatus("/search", body + ",\"limit\":501}"));
  }

  @Test
  public void aHierarchyPagesItsChildrenAndLinksToTheRest() throws Exception {
    String path = "/search/hierarchy?source_acronym=" + ONT + "&term_iri=" + URLEncoder.encode(ROOT, StandardCharsets.UTF_8)
        + "&version_id=" + version;

    for (String retired : List.of("sourceAcronym", "versionId", "termIri", "propertyIri")) {
      assertEquals(400, status(path + "&" + retired + "=ignored"), retired);
    }
    JsonNode page = get(path + "&limit=10&offset=20");

    assertEquals(3, page.get("children").size());
    assertEquals(CHILDREN, page.get("totalCount").asInt());
    assertEquals(20, page.get("currentOffset").asLong());
    assertFalse(page.get("paging").has("next"));
    assertEquals("10", param(page.get("paging").get("prev").asText(), "offset"));
    assertEquals(100, get(path).get("request").get("limit").asInt(), "without a limit, a hundred");
    assertEquals(500, get(path + "&limit=500").get("request").get("limit").asInt());
    assertEquals(400, status(path + "&limit=501"));
    assertEquals(400, status(path + "&page=2"));
    assertEquals(400, status(path + "&pageSize=5"));
    assertEquals(400, status(path + "&page_size=5"));
  }

  // ---- helpers -----------------------------------------------------------------------------------

  @Test
  void exactTermVerificationIsVersionAwareAndStrictAtTheHttpBoundary() throws Exception {
    String body = "{\"termIri\":\"" + BASE + "c0\",\"valueConstraints\":{\"ontologies\":[{\"acronym\":\"" + ONT
        + "\",\"iri\":\"" + BASE + "\",\"version\":{\"id\":\"" + version + "\"}}]}}";
    assertEquals(400, postStatus("/bioportal/validate-term", body.replace("termIri", "iri")));
    JsonNode passed = post("/bioportal/validate-term", body);
    assertEquals("passed", passed.path("status").asText());
    assertEquals(BASE + "c0", passed.path("iri").asText());
    assertEquals("failed", post("/bioportal/validate-term", body.replace(BASE + "c0", BASE + "unknown")).path("status").asText());
    assertEquals("unavailable", post("/bioportal/validate-term", body.replace(version, "missing-release")).path("status").asText());
    assertEquals("notChecked", post("/bioportal/validate-term", "{\"termIri\":\"urn:test:value\",\"valueConstraints\":{}}").path("status").asText());
    for (String invalid : List.of("{}", "null", "{\"termIri\":12,\"valueConstraints\":{}}",
        "{\"termIri\":\"relative\",\"valueConstraints\":{}}", "{\"termIri\":\"urn:test:value\",\"valueConstraints\":{\"ontologies\":null}}",
        "{\"termIri\":\"urn:test:value\",\"valueConstraints\":{\"futureConstraint\":true}}",
        "{\"termIri\":\"urn:test:value\",\"valueConstraints\":{\"branches\":[{\"uri\":\"urn:root\",\"acronym\":\"EX\",\"maxDepth\":1.5}]}}")) {
      assertEquals(400, postStatus("/bioportal/validate-term", invalid), invalid);
    }
  }

  /** Asserts that a page carries none of the page-number fields BioPortal answers with. */
  private static void assertNoPageNumberFields(JsonNode page) {
    for (String dropped : List.of("page", "pageCount", "pageSize", "prevPage", "nextPage", "total")) {
      assertFalse(page.has(dropped), dropped + " in " + page);
    }
  }

  private static List<String> labels(JsonNode page) {
    return labels(page.has("collection") ? page.get("collection") : page, "prefLabel");
  }

  private static List<String> labels(JsonNode node, String field) {
    JsonNode rows = node.has("collection") ? node.get("collection") : node;
    List<String> out = new ArrayList<>();
    rows.forEach(r -> {
      String label = r.path(field).asText("");
      // A comparison of blank labels would pass whatever the server did, so a missing one fails here.
      assertFalse(label.isBlank(), "a row without " + field + ": " + r);
      out.add(label);
    });
    assertEquals(out.size(), new java.util.HashSet<>(out).size(), "the fixture's labels are distinct: " + out);
    return out;
  }

  private static JsonNode get(String pathAndQuery) throws Exception {
    HttpResponse<String> r = send(HttpRequest.newBuilder(uri(pathAndQuery)).GET());
    assertEquals(200, r.statusCode(), pathAndQuery + " -> " + r.body());
    return JsonMapper.STRICT_MAPPER.readTree(r.body());
  }

  private static int status(String pathAndQuery) throws Exception {
    return send(HttpRequest.newBuilder(uri(pathAndQuery)).GET()).statusCode();
  }

  private static JsonNode post(String path, String body) throws Exception {
    HttpResponse<String> r = send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body)));
    assertEquals(200, r.statusCode(), path + " " + body + " -> " + r.body());
    return JsonMapper.STRICT_MAPPER.readTree(r.body());
  }

  private static int postStatus(String path, String body) throws Exception {
    return send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))).statusCode();
  }

  private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return CLIENT.send(request.header("Authorization", authHeader).build(), HttpResponse.BodyHandlers.ofString());
  }

  private static URI uri(String pathAndQuery) {
    return URI.create("http://localhost:" + SERVER.getLocalPort() + pathAndQuery);
  }

  private static String pathOf(String link) {
    URI uri = URI.create(link);
    return uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
  }

  private static String param(String link, String name) {
    String raw = URI.create(link).getRawQuery();
    if (raw == null) {
      return null;
    }
    for (String pair : raw.split("&")) {
      String[] kv = pair.split("=", 2);
      if (kv[0].equals(name)) {
        return URLDecoder.decode(kv.length > 1 ? kv[1] : "", StandardCharsets.UTF_8);
      }
    }
    return null;
  }
}
