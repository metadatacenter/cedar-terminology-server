package org.metadatacenter.cedar.terminology.resources.bioportal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.TestAuthUtil;
import org.metadatacenter.util.test.TestHttpClient;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Branch operators and the inactive-term flag through the real HTTP stack: integrated search,
 * integrated retrieval and validate-term each admit the same terms for a field, and each refuses an
 * operator or flag it cannot read with 400.
 *
 * <p>The served ontology holds the root "Organ" with "Heart", "Lung" and the obsolete "Spleen"
 * below it, and "Heart valve" below "Heart". BioPortal is an address that refuses connections, so
 * nothing here can be answered remotely.
 */
@Tag("integration")
class HierarchySemanticsResourceTest {

  private static final String ONT = "HIER";
  private static final String VERSION = "hier-v1";
  private static final String BASE = "http://hierarchy.test/";
  private static final List<String> TERMS = List.of("organ", "heart", "valve", "lung", "spleen");
  private static final Path DIRECTORY;
  private static String authorization;

  static {
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(environment);
    try {
      DIRECTORY = Files.createTempDirectory("hierarchy-semantics-it");
      Path snapshot = DIRECTORY.resolve("hier.sqlite");
      try (SnapshotStore store = SnapshotStore.openFile(snapshot.toString())) {
        store.initSchema();
        store.addConcept(BASE + "organ", "Organ");
        store.addConcept(BASE + "heart", "Heart");
        store.addConcept(BASE + "valve", "Heart valve");
        store.addConcept(BASE + "lung", "Lung");
        store.addConcept(BASE + "spleen", "Spleen", true, null);
        store.addEdge(BASE + "heart", BASE + "organ", "rdfs:subClassOf");
        store.addEdge(BASE + "lung", BASE + "organ", "rdfs:subClassOf");
        store.addEdge(BASE + "spleen", BASE + "organ", "rdfs:subClassOf");
        store.addEdge(BASE + "valve", BASE + "heart", "rdfs:subClassOf");
        store.materialize();
      }
      Path catalog = DIRECTORY.resolve("catalog.sqlite");
      try (CatalogStore store = CatalogStore.openFile(catalog.toString())) {
        store.initSchema();
        store.upsertOntology(new CatalogStore.OntologyInfo(ONT, "Hierarchy", null, "OWL"));
        store.addSnapshot(new CatalogStore.SnapshotInfo(VERSION, ONT, "1.0", "2026-01-01", "2026-01-01T00:00:00Z",
            "OWL", "subsumption", 5, 4, snapshot.toString(), VERSION, "open"));
        store.setTag(ONT, CatalogStore.TAG_LATEST, VERSION);
      }
      System.setProperty("terminologyStore.catalogPath", catalog.toString());
      System.setProperty("terminologyStore.localOntologies", ONT);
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
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      SERVER.after();
    } finally {
      LocalStoreTestProperties.clear();
      try (var files = Files.walk(DIRECTORY)) {
        for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
      }
    }
  }

  /** A field constraining the branch below "Organ", pinned so retrieval reads the snapshot. */
  private static ObjectNode field(String acronym, JsonNode operator, JsonNode maxDepth, JsonNode includeInactive) {
    ObjectNode constraints = JsonMapper.MAPPER.createObjectNode();
    for (String kind : List.of("ontologies", "valueSets", "classes")) constraints.putArray(kind);
    ObjectNode branch = constraints.putArray("branches").addObject()
        .put("acronym", acronym).put("source", acronym).put("uri", BASE + "organ").put("version", VERSION);
    if (!operator.isMissingNode()) branch.set("operator", operator);
    if (!maxDepth.isMissingNode()) branch.set("maxDepth", maxDepth);
    if (!includeInactive.isMissingNode()) constraints.set("includeInactive", includeInactive);
    return constraints;
  }

  private static JsonNode text(String value) {
    return JsonMapper.MAPPER.getNodeFactory().textNode(value);
  }

  private static JsonNode missing() {
    return JsonMapper.MAPPER.missingNode();
  }

  private static HttpResponse<String> post(String route, ObjectNode body) throws Exception {
    return TestHttpClient.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + SERVER.getLocalPort() + route))
        .header("Authorization", authorization).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(JsonMapper.MAPPER.writeValueAsString(body))).build());
  }

  private static HttpResponse<String> search(ObjectNode constraints) throws Exception {
    ObjectNode body = JsonMapper.MAPPER.createObjectNode().put("inputText", "").put("limit", 50);
    body.set("valueConstraints", constraints);
    return post("/bioportal/integrated-search", body);
  }

  private static HttpResponse<String> retrieve(ObjectNode constraints) throws Exception {
    ObjectNode body = JsonMapper.MAPPER.createObjectNode().put("limit", 50);
    body.set("valueConstraints", constraints);
    return post("/bioportal/integrated-retrieve", body);
  }

  private static HttpResponse<String> validate(String term, ObjectNode constraints) throws Exception {
    ObjectNode body = JsonMapper.MAPPER.createObjectNode().put("termIri", BASE + term);
    body.set("valueConstraints", constraints);
    return post("/bioportal/validate-term", body);
  }

  private static Set<String> offered(HttpResponse<String> response) throws Exception {
    assertEquals(200, response.statusCode(), response.body());
    Set<String> terms = new TreeSet<>();
    for (JsonNode result : JsonMapper.MAPPER.readTree(response.body()).path("collection")) {
      terms.add(result.path("@id").asText().substring(BASE.length()));
    }
    return terms;
  }

  private static Set<String> verified(ObjectNode constraints) throws Exception {
    Set<String> terms = new TreeSet<>();
    for (String term : TERMS) {
      HttpResponse<String> response = validate(term, constraints);
      assertEquals(200, response.statusCode(), response.body());
      String status = JsonMapper.MAPPER.readTree(response.body()).path("status").asText();
      assertTrue(Set.of("passed", "failed").contains(status), term + ": " + response.body());
      if (status.equals("passed")) terms.add(term);
    }
    return terms;
  }

  static Stream<Arguments> admitted() {
    List<Arguments> cases = new ArrayList<>();
    cases.add(Arguments.of(missing(), missing(), missing(), Set.of("organ", "heart", "valve", "lung")));
    cases.add(Arguments.of(text("is-a"), missing(), missing(), Set.of("organ", "heart", "valve", "lung")));
    cases.add(Arguments.of(text("descendant-of"), missing(), missing(), Set.of("heart", "valve", "lung")));
    cases.add(Arguments.of(text("descendant-leaf"), missing(), missing(), Set.of("valve", "lung")));
    cases.add(Arguments.of(text("is-a"), num(1), missing(), Set.of("organ", "heart", "lung")));
    cases.add(Arguments.of(text("descendant-of"), num(1), missing(), Set.of("heart", "lung")));
    cases.add(Arguments.of(text("descendant-leaf"), num(1), missing(), Set.of("lung")));
    cases.add(Arguments.of(text("is-a"), num(0), bool(false), Set.of("organ", "heart", "valve", "lung")));
    cases.add(Arguments.of(text("is-a"), missing(), bool(true), Set.of("organ", "heart", "valve", "lung", "spleen")));
    cases.add(Arguments.of(text("descendant-of"), missing(), bool(true), Set.of("heart", "valve", "lung", "spleen")));
    cases.add(Arguments.of(text("descendant-leaf"), missing(), bool(true), Set.of("valve", "lung", "spleen")));
    return cases.stream();
  }

  private static JsonNode num(int value) {
    return JsonMapper.MAPPER.getNodeFactory().numberNode(value);
  }

  private static JsonNode bool(boolean value) {
    return JsonMapper.MAPPER.getNodeFactory().booleanNode(value);
  }

  @ParameterizedTest
  @MethodSource("admitted")
  void everyRouteAdmitsWhatTheOperatorDepthAndInactiveFlagState(JsonNode operator, JsonNode maxDepth,
                                                               JsonNode includeInactive, Set<String> expected)
      throws Exception {
    ObjectNode constraints = field(ONT, operator, maxDepth, includeInactive);
    assertEquals(expected, offered(search(constraints)), "integrated-search");
    assertEquals(expected, offered(retrieve(constraints)), "integrated-retrieve");
    assertEquals(expected, verified(constraints), "validate-term");
  }

  static Stream<JsonNode> unreadableOperators() {
    var nodes = JsonMapper.MAPPER.getNodeFactory();
    return Stream.of(text("child-of"), text("descendent-of"), text(""), text("IS-A"), nodes.nullNode(),
        nodes.numberNode(1), nodes.booleanNode(true), nodes.arrayNode().add("is-a"));
  }

  @ParameterizedTest
  @MethodSource("unreadableOperators")
  void anUnreadableOperatorIsABadRequestOnEveryRoute(JsonNode operator) throws Exception {
    ObjectNode constraints = field(ONT, operator, missing(), missing());
    assertEquals(400, search(constraints).statusCode(), "integrated-search");
    assertEquals(400, retrieve(constraints).statusCode(), "integrated-retrieve");
    assertEquals(400, validate("heart", constraints).statusCode(), "validate-term");
  }

  static Stream<JsonNode> unreadableFlags() {
    var nodes = JsonMapper.MAPPER.getNodeFactory();
    return Stream.of(text("true"), text("false"), nodes.numberNode(1), nodes.numberNode(0), nodes.nullNode(),
        nodes.arrayNode(), nodes.objectNode());
  }

  @ParameterizedTest
  @MethodSource("unreadableFlags")
  void aNonBooleanInactiveFlagIsABadRequestOnEveryRoute(JsonNode includeInactive) throws Exception {
    ObjectNode constraints = field(ONT, missing(), missing(), includeInactive);
    assertEquals(400, search(constraints).statusCode(), "integrated-search");
    assertEquals(400, retrieve(constraints).statusCode(), "integrated-retrieve");
    assertEquals(400, validate("heart", constraints).statusCode(), "validate-term");
  }

  @Test
  void anExplicitObsoleteClassIsOfferedAndVerifiedOnlyWithInactiveTerms() throws Exception {
    ObjectNode constraints = JsonMapper.MAPPER.createObjectNode();
    for (String kind : List.of("ontologies", "valueSets", "branches")) constraints.putArray(kind);
    constraints.putArray("classes").addObject().put("uri", BASE + "spleen").put("prefLabel", "Spleen")
        .put("type", "OntologyClass").put("source", ONT);
    assertEquals(Set.of(), offered(search(constraints)));
    assertEquals(Set.of(), verified(constraints));
    constraints.put("includeInactive", true);
    assertEquals(Set.of("spleen"), offered(search(constraints)));
    assertEquals(Set.of("spleen"), verified(constraints));
  }

  @Test
  void leavesOnlyBioPortalCouldListAreUnprocessableAndUnverifiable() throws Exception {
    ObjectNode constraints = field("NOTSERVED", text("descendant-leaf"), missing(), missing());
    ((ObjectNode) constraints.path("branches").get(0)).remove("version");
    HttpResponse<String> searched = search(constraints);
    assertEquals(422, searched.statusCode(), searched.body());
    assertTrue(searched.body().contains("descendant-leaf"), searched.body());
    assertEquals(422, retrieve(constraints).statusCode());
    HttpResponse<String> checked = validate("heart", constraints);
    assertEquals(200, checked.statusCode(), checked.body());
    assertEquals("unavailable", JsonMapper.MAPPER.readTree(checked.body()).path("status").asText());
  }
}
