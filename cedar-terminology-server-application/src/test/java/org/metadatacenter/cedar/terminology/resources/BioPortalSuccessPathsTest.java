package org.metadatacenter.cedar.terminology.resources;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.util.test.TestAuthUtil;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.metadatacenter.cedar.terminology.resources.FakeBioPortal.*;

/**
 * Each route the terminology server answers from BioPortal, asked of a BioPortal that answers as it does when all
 * goes well. {@link BioPortalAnswerMatrixTest} covers the ways BioPortal can fail; this covers what the server makes
 * of its answers: an ontology with its details, a class with its tree, children, descendants and parents, the same
 * for properties, provisional classes and relations, searches, and value sets with their values, each translated
 * into the server's own objects. The integrated search and retrieve, and term verification, draw on several of these.
 */
@Tag("integration")
public class BioPortalSuccessPathsTest {

  private static final FakeBioPortal BIOPORTAL = startBioPortal();

  static {
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.putAll(BIOPORTAL.environment());
    CedarEnvironmentSource.setOverride(environment);
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER =
      new DropwizardTestSupport<>(TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));
  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static final ObjectMapper JSON = new ObjectMapper();
  private static String authHeader;

  @BeforeAll
  public static void setUp() throws Exception {
    SERVER.before();
    CedarConfig cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_TERMINOLOGY));
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    authHeader = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
  }

  @AfterAll
  public static void tearDown() {
    SERVER.after();
    BIOPORTAL.close();
  }

  @Test
  void anOntologyIsListedAndDescribed() {
    JsonNode ontologies = get("/bioportal/ontologies");
    assertTrue(ids(ontologies).contains(ONTOLOGY), ontologies.toString());

    JsonNode ontology = get("/bioportal/ontologies/" + ONTOLOGY);
    assertEquals(ONTOLOGY, ontology.get("id").asText());
    assertEquals("Test Ontology", ontology.get("name").asText());
    JsonNode details = ontology.get("details");
    assertEquals("A test ontology", details.path("description").asText(), ontology.toString());
    assertEquals(4, details.path("numberOfClasses").asInt(), ontology.toString());

    assertEquals(List.of("Root"), labels(get("/bioportal/ontologies/" + ONTOLOGY + "/classes/roots")));
    assertEquals(List.of("has part"), labels(get("/bioportal/ontologies/" + ONTOLOGY + "/properties/roots")));
  }

  /**
   * The list takes its class counts from the one request for every ontology's metrics, which it does not wait for. A
   * list read once the answer is in shows them, and none for an ontology BioPortal holds as metadata only.
   */
  @Test
  void theListCarriesClassCountsOnceTheyAreIn() throws Exception {
    long deadline = System.nanoTime() + java.time.Duration.ofSeconds(20).toNanos();
    JsonNode counted = listedDetails(ONTOLOGY);
    while (!counted.get("metricsAvailable").asBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(50);
      counted = listedDetails(ONTOLOGY);
    }
    assertEquals(4, counted.get("numberOfClasses").asInt(), counted.toString());
    assertTrue(counted.get("metricsAvailable").asBoolean(), counted.toString());
    assertFalse(listedDetails(SUMMARY_ONLY).get("metricsAvailable").asBoolean());
    assertEquals(1, BIOPORTAL.requests().stream().filter(r -> trimmed(r.path()).equals("/metrics")).count(),
        "one request answers for every list");
  }

  /** The categories come with the list, and name the same ones the ontology's own details do. */
  @Test
  void theListCarriesTheCategoriesOfEachOntology() {
    assertEquals(List.of("Anatomy"), strings(listedDetails(ONTOLOGY).get("categories")));
    assertEquals(List.of("Anatomy"), strings(get("/bioportal/ontologies/" + ONTOLOGY).get("details").get("categories")));
    assertEquals(List.of(), strings(listedDetails(VIRUSES).get("categories")), "BioPortal sorts it into none");
  }

  private static JsonNode listedDetails(String acronym) {
    for (JsonNode ontology : get("/bioportal/ontologies")) {
      if (acronym.equals(ontology.get("id").asText())) {
        return ontology.get("details");
      }
    }
    throw new AssertionError(acronym + " is not listed");
  }

  /**
   * An ontology without a parsed latest submission is still described. One BioPortal holds as metadata only has no
   * submissions and no metrics. One whose latest submission failed to parse keeps the metrics of an earlier one, so
   * it has submissions and a class count, and no submission details.
   */
  @Test
  void anOntologyWithoutAParsedLatestSubmissionIsDescribed() {
    JsonNode summaryOnly = get("/bioportal/ontologies/" + SUMMARY_ONLY).get("details");
    assertFalse(summaryOnly.get("hasSubmissions").asBoolean(), summaryOnly.toString());
    assertFalse(summaryOnly.get("metricsAvailable").asBoolean(), summaryOnly.toString());
    assertEquals(0, summaryOnly.get("numberOfClasses").asInt(), summaryOnly.toString());
    assertEquals(List.of("Anatomy"), strings(summaryOnly.get("categories")), "the categories are metadata");

    JsonNode unparsed = get("/bioportal/ontologies/" + UNPARSED).get("details");
    assertTrue(unparsed.get("hasSubmissions").asBoolean(), unparsed.toString());
    assertTrue(unparsed.get("metricsAvailable").asBoolean(), unparsed.toString());
    assertEquals(UNPARSED_CLASSES, unparsed.get("numberOfClasses").asInt(), unparsed.toString());
    assertTrue(unparsed.get("description").isNull(), "no submission was read: " + unparsed);
  }

  @Test
  void aClassIsReadWithItsHierarchy() {
    String classes = "/bioportal/ontologies/" + ONTOLOGY + "/classes/";
    JsonNode heart = get(classes + enc(HEART));
    assertEquals("Heart", heart.get("prefLabel").asText());
    assertEquals(HEART, heart.get("@id").asText());
    assertEquals(List.of("Cor"), strings(heart.get("synonyms")));
    assertEquals(List.of("The heart."), strings(heart.get("definitions")));
    assertFalse(heart.get("hasChildren").asBoolean());

    assertEquals(4, get("/bioportal/ontologies/" + ONTOLOGY + "/classes").get("collection").size());
    assertEquals(List.of("Organ", "Tissue"), labels(get(classes + enc(ROOT) + "/children").get("collection")));
    assertEquals(3, get(classes + enc(ROOT) + "/descendants").get("collection").size());
    assertEquals(List.of("Organ"), labels(get(classes + enc(HEART) + "/parents")));

    JsonNode tree = get(classes + enc(HEART) + "/tree");
    JsonNode root = tree.get(0);
    assertEquals("Root", root.get("prefLabel").asText(), tree.toString());
    JsonNode organ = root.get("children").get(0);
    assertEquals("Organ", organ.get("prefLabel").asText());
    assertEquals("Heart", organ.get("children").get(0).get("prefLabel").asText(), "the branch down to the class is open");
  }

  @Test
  void bareEmptyDescendantsRemainASuccessfulEmptyBranch() {
    JsonNode descendants = get("/bioportal/ontologies/" + ONTOLOGY + "/classes/" + enc(HEART) + "/descendants");
    assertEquals(0, descendants.path("totalCount").asInt(-1));
    assertTrue(descendants.path("collection").isEmpty());
    ObjectNode leaf = JSON.createObjectNode().put("acronym", ONTOLOGY).put("source", ONTOLOGY)
        .put("uri", HEART).put("name", "Heart").put("maxDepth", 0).put("operator", "descendant-of");
    assertTrue(integrated("integrated-retrieve", null, constraints("branches", leaf)).isEmpty());
    // Under is-a, the default, the branch is the leaf class alone.
    leaf.remove("operator");
    assertEquals(List.of("Heart"), labels(integrated("integrated-retrieve", null, constraints("branches", leaf))));
  }

  @Test
  void provisionalClassesAndRelationsAreRead() {
    JsonNode all = get("/bioportal/classes/provisional");
    assertEquals(List.of("Provisional Heart", "Provisional Lung"), labels(all.get("collection")));
    JsonNode inOntology = get("/bioportal/ontologies/" + ONTOLOGY + "/classes/provisional");
    JsonNode provisional = inOntology.get("collection").get(0);
    assertTrue(provisional.get("provisional").asBoolean());
    assertEquals(ROOT, provisional.get("subclassOf").asText());
    assertEquals(HEART, provisional.get("relations").get(0).get("targetClassId").asText());

    // The route takes the relation's short identifier.
    JsonNode relation = get("/bioportal/relations/" + PROVISIONAL_RELATION.substring(PROVISIONAL_RELATION.lastIndexOf('/') + 1));
    assertEquals(HEART, relation.get("targetClassId").asText(), relation.toString());
  }

  @Test
  void aPropertyIsReadWithItsHierarchy() {
    String properties = "/bioportal/ontologies/" + ONTOLOGY + "/properties/";
    JsonNode hasPart = get(properties + enc(HAS_PART));
    assertEquals("has part", hasPart.get("prefLabel").asText());
    assertEquals(List.of("has part"), strings(hasPart.get("labels")));
    assertTrue(hasPart.get("hasChildren").asBoolean());

    assertEquals(2, get("/bioportal/ontologies/" + ONTOLOGY + "/properties").size());
    assertEquals(List.of("has chamber"), labels(get(properties + enc(HAS_PART) + "/children")));
    assertEquals(List.of("has chamber"), labels(get(properties + enc(HAS_PART) + "/descendants")));
    assertEquals(List.of("has part"), labels(get(properties + enc(HAS_CHAMBER) + "/parents")));
    assertEquals("has part", get(properties + enc(HAS_CHAMBER) + "/tree").get(0).get("prefLabel").asText());
  }

  @Test
  void searchEncodesEachSourceSeparatelyAndPreservesTheListSeparator() throws Exception {
    String names = "EX%2BONE,EX%26TWO";
    assertSourceParameter("/bioportal/search?q=heart&scope=classes&sources=" + names, "ontologies=" + names);
    assertSourceParameter("/bioportal/property-search?q=part&sources=" + names, "ontologies=" + names);
    assertSourceParameter("/bioportal/search?q=heart&scope=classes&source_acronym=EX%2BONE&term_iri=urn%3Aroot",
        "ontology=EX%2BONE");
  }

  private static void assertSourceParameter(String route, String expected) throws Exception {
    // The fake may return 404 for an unknown source. Check the query before any decoding by the fake.
    int before = BIOPORTAL.requests().size();
    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + route))
        .header("Authorization", authHeader).GET().build();
    var response = CLIENT.send(request, HttpResponse.BodyHandlers.discarding());
    assertTrue(response.statusCode() == 200 || response.statusCode() == 404);
    var requests = BIOPORTAL.requests();
    assertTrue(requests.subList(before, requests.size()).stream()
        .anyMatch(r -> r.target().contains("&" + expected + "&")), route);
  }

  /** A search names each result's kind: a class of an ontology, or a value set or value of a collection. */
  @Test
  void aSearchClassifiesWhatItFinds() {
    JsonNode byLabel = get("/bioportal/search?q=heart&scope=classes&sources=" + ONTOLOGY).get("collection");
    assertEquals(List.of("Heart"), labels(byLabel));
    assertEquals("OntologyClass", byLabel.get(0).get("type").asText());

    JsonNode bySynonym = get("/bioportal/search?q=cor&scope=classes&sources=" + ONTOLOGY).get("collection");
    assertEquals("synonym", bySynonym.get(0).get("matchType").asText(), bySynonym.toString());
    assertEquals(List.of("Cor"), strings(bySynonym.get(0).get("matchedSynonyms")));

    Map<String, String> kinds = new HashMap<>();
    for (JsonNode result : get("/bioportal/search?q=yes&scope=all&sources=" + VS_COLLECTION).get("collection")) {
      kinds.put(result.get("prefLabel").asText(), result.get("type").asText());
    }
    assertEquals(Map.of("Yes No", "ValueSet", "Yes", "Value"), kinds);

    JsonNode properties = get("/bioportal/property-search?q=part&sources=" + ONTOLOGY).get("collection");
    assertEquals(List.of("has part"), labels(properties));
  }

  @Test
  void valueSetsAndTheirValuesAreRead() {
    String collection = "/bioportal/vs-collections/" + VS_COLLECTION;
    assertTrue(ids(get("/bioportal/vs-collections")).contains(VS_COLLECTION));
    assertEquals(List.of("Yes No"), labels(get(collection + "/value-sets").get("collection")));
    assertEquals("Yes No", get(collection + "/value-sets/" + enc(VALUE_SET)).get("prefLabel").asText());

    JsonNode values = get(collection + "/value-sets/" + enc(VALUE_SET) + "/values").get("collection");
    assertEquals(List.of("Yes", "No"), labels(values));
    JsonNode yes = values.get(0);
    assertEquals("Y", yes.get("notation").asText());
    assertEquals(YES_CONCEPT, yes.get("@id").asText(), "a caDSR value is identified by the concept it matches");
    assertEquals("N", values.get(1).get("notation").asText());
    assertEquals(NO, values.get(1).get("@id").asText());

    assertEquals("Yes", get(collection + "/values/" + enc(YES)).get("prefLabel").asText());
    assertEquals("Yes No", get(collection + "/values/" + enc(YES) + "/value-set").get("prefLabel").asText());
    assertEquals(2, get(collection + "/values/" + enc(YES) + "/all-values").get("collection").size());
    JsonNode valueTree = get(collection + "/values/" + enc(YES) + "/tree");
    assertEquals("Yes No", valueTree.get("prefLabel").asText(), valueTree.toString());
    assertEquals(2, valueTree.get("children").size());
    assertEquals(2, get(collection + "/value-sets/" + enc(VALUE_SET) + "/tree").get("children").size());
    assertTrue(labels(get("/bioportal/value-sets")).contains("Yes No"));
  }

  /** The integrated search reads every source a field's constraints name, and the retrieve lists them unsearched. */
  @Test
  void theIntegratedSearchDrawsOnEverySourceAConstraintNames() {
    ObjectNode ontology = JSON.createObjectNode().put("acronym", ONTOLOGY).put("uri", BIOPORTAL.base() + "ontologies/" + ONTOLOGY)
        .put("name", "Test Ontology");
    ObjectNode branch = JSON.createObjectNode().put("acronym", ONTOLOGY).put("uri", ORGAN).put("name", "Organ")
        .put("source", "Test Ontology (" + ONTOLOGY + ")").put("maxDepth", 3);
    ObjectNode valueSet = JSON.createObjectNode().put("vsCollection", VS_COLLECTION).put("uri", VALUE_SET).put("name", "Yes No");

    assertEquals(List.of("Heart"), labels(integrated("integrated-search", "heart", constraints("ontologies", ontology))));
    assertEquals(List.of("Heart"), labels(integrated("integrated-search", "heart", constraints("branches", branch))));
    assertEquals(List.of("Yes"), labels(integrated("integrated-search", "yes", constraints("valueSets", valueSet))));

    ObjectNode both = constraints("ontologies", ontology);
    both.withArray("valueSets").add(valueSet);
    List<String> everything = labels(integrated("integrated-search", null, both));
    assertTrue(everything.containsAll(List.of("Root", "Organ", "Tissue", "Heart", "Yes", "No")), everything.toString());

    assertEquals(List.of("Yes", "No"), labels(integrated("integrated-retrieve", null, constraints("valueSets", valueSet))));
  }

  /**
   * A hit proxied from BioPortal names BioPortal as its system and carries no release, since BioPortal identifies
   * none. Its older keys keep their order, and no catalog records either source, so no source IRI is known.
   */
  @Test
  void aProxiedHitNamesBioPortalAndNoRelease() {
    ObjectNode ontology = JSON.createObjectNode().put("acronym", ONTOLOGY).put("uri", BIOPORTAL.base() + "ontologies/" + ONTOLOGY)
        .put("name", "Test Ontology");
    ObjectNode valueSet = JSON.createObjectNode().put("vsCollection", VS_COLLECTION).put("uri", VALUE_SET).put("name", "Yes No");
    List<JsonNode> hits = new ArrayList<>();
    integrated("integrated-search", "heart", constraints("ontologies", ontology)).forEach(hits::add);
    integrated("integrated-search", "yes", constraints("valueSets", valueSet)).forEach(hits::add);
    integrated("integrated-retrieve", null, constraints("valueSets", valueSet)).forEach(hits::add);
    assertFalse(hits.isEmpty());
    for (JsonNode hit : hits) {
      List<String> keys = new ArrayList<>();
      hit.fieldNames().forEachRemaining(keys::add);
      assertEquals(List.of("id", "@id", "@type", "type", "prefLabel", "notation", "definition", "source",
          "sourceSystem"), keys.subList(0, 9), hit.toString());
      assertEquals("bioportal", hit.get("sourceSystem").asText(), hit.toString());
      assertFalse(hit.has("version"), hit.toString());
      assertFalse(hit.has("sourceIri"), hit.toString());
    }
  }

  /** A term is checked against a field's constraints: passed when a constraint holds it, failed when none does. */
  @Test
  void aTermIsVerifiedAgainstTheFieldsConstraints() {
    ObjectNode ontology = JSON.createObjectNode().put("acronym", ONTOLOGY).put("uri", BIOPORTAL.base() + "ontologies/" + ONTOLOGY)
        .put("name", "Test Ontology");
    assertEquals("passed", verify(HEART, constraints("ontologies", ontology)).path("status").asText());
    assertEquals("failed", verify(NS + "Spleen", constraints("ontologies", ontology)).path("status").asText());
  }

  /**
   * What each DAO sends BioPortal: a GET carrying the configured key, asking for the attributes the server reads. The
   * class reads name {@code properties} only where the server reads a value's notation and matched concept, a single
   * class read asks for {@code obsolete}, which decides whether a field that admits no inactive term admits the class,
   * and the searches ask for links, which every search result is read through.
   */
  @Test
  void eachDaoSendsTheRequestBioPortalExpects() {
    String classes = "/bioportal/ontologies/" + ONTOLOGY + "/classes/";
    String collection = "/bioportal/vs-collections/" + VS_COLLECTION;
    String attributes = "prefLabel,hasChildren,created,synonym,definition";

    FakeBioPortal.Request classRead = sent(classes + enc(HEART), "/ontologies/" + ONTOLOGY + "/classes/" + HEART);
    assertEquals(attributes + ",properties,obsolete", classRead.parameter("include"));
    FakeBioPortal.Request values = sent(collection + "/value-sets/" + enc(VALUE_SET) + "/values",
        "/ontologies/" + VS_COLLECTION + "/classes/" + VALUE_SET + "/children");
    assertEquals(attributes + ",properties", values.parameter("include"), "a caDSR value is read with its properties");
    FakeBioPortal.Request roots = sent(classes + "roots", "/ontologies/" + ONTOLOGY + "/classes/roots");
    assertEquals(attributes, roots.parameter("include"));
    sent("/bioportal/ontologies/" + ONTOLOGY + "/properties/" + enc(HAS_PART),
        "/ontologies/" + ONTOLOGY + "/properties/" + HAS_PART);
    sent("/bioportal/classes/provisional", "/provisional_classes");
    String relation = PROVISIONAL_RELATION.substring(PROVISIONAL_RELATION.lastIndexOf('/') + 1);
    sent("/bioportal/relations/" + relation, "/provisional_relations/" + relation);
    FakeBioPortal.Request search = sent("/bioportal/search?q=heart&scope=classes&sources=" + ONTOLOGY, "/search");
    assertEquals("true", search.parameter("display_links"), search.target());
    FakeBioPortal.Request propertySearch = sent("/bioportal/property-search?q=part&sources=" + ONTOLOGY,
        "/property_search");
    assertEquals("true", propertySearch.parameter("display_links"), propertySearch.target());
  }

  /**
   * The literal public key goes only with the registry and value-set reads {@code Cache} makes. Every other request
   * carries the configured key, so a new caller of that literal fails here rather than in production.
   */
  @Test
  void onlyTheCacheSendsThePublicKey() {
    get("/bioportal/ontologies");
    get("/bioportal/ontologies/" + ONTOLOGY);
    get("/bioportal/value-sets");
    List<FakeBioPortal.Request> withPublicKey = BIOPORTAL.requests().stream()
        .filter(r -> PUBLIC_API_KEY.equals(r.key())).toList();
    assertFalse(withPublicKey.isEmpty(), "Cache sends the public key until the configured one replaces it");
    for (FakeBioPortal.Request request : withPublicKey) {
      String path = trimmed(request.path());
      boolean registry = path.matches("/metrics|/categories|/ontologies(/[^/]+(/(latest_submission|metrics|categories))?)?");
      boolean valueSets = path.equals("/search") && "true".equals(request.parameter("valueset_roots_only"));
      assertTrue(registry || valueSets, "only Cache's reads may send the public key: " + request.target());
    }
    for (FakeBioPortal.Request request : BIOPORTAL.requests()) {
      assertEquals("GET", request.method(), request.target());
      assertTrue(API_KEY.equals(request.key()) || PUBLIC_API_KEY.equals(request.key()), request.target());
    }
  }

  /**
   * The one request a route made BioPortal answer at the given path, asserted to be a GET carrying the configured key.
   */
  private static FakeBioPortal.Request sent(String route, String bioPortalPath) {
    int before = BIOPORTAL.requests().size();
    get(route);
    List<FakeBioPortal.Request> matching = BIOPORTAL.requests().subList(before, BIOPORTAL.requests().size()).stream()
        .filter(r -> trimmed(URLDecoder.decode(r.path(), StandardCharsets.UTF_8)).equals(bioPortalPath)).toList();
    assertEquals(1, matching.size(), route + " asked " + BIOPORTAL.requests().subList(before, BIOPORTAL.requests().size()));
    FakeBioPortal.Request request = matching.get(0);
    assertEquals("GET", request.method(), request.target());
    assertEquals(API_KEY, request.key(), route + " sent " + request.target() + " with another key");
    return request;
  }

  /** A path without the trailing slash some DAOs send, which BioPortal ignores. */
  private static String trimmed(String path) {
    return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
  }

  private static ObjectNode constraints(String kind, ObjectNode constraint) {
    ObjectNode constraints = JSON.createObjectNode();
    for (String each : List.of("ontologies", "branches", "valueSets", "classes")) {
      constraints.putArray(each);
    }
    constraints.withArray(kind).add(constraint);
    constraints.put("multipleChoice", false);
    return constraints;
  }

  private static JsonNode integrated(String route, @Nullable String text, ObjectNode valueConstraints) {
    ObjectNode body = JSON.createObjectNode();
    body.set("valueConstraints", valueConstraints);
    if (!route.equals("integrated-retrieve") && text != null) {
      body.put("inputText", text);
    }
    body.put("limit", 50);
    return post("/bioportal/" + route, body).get("collection");
  }

  private static JsonNode verify(String iri, ObjectNode valueConstraints) {
    ObjectNode body = JSON.createObjectNode().put("termIri", iri);
    body.set("valueConstraints", valueConstraints);
    return post("/bioportal/validate-term", body);
  }

  private static JsonNode get(String route) {
    return send(HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + route))
        .header("Authorization", authHeader).GET().build(), route);
  }

  private static JsonNode post(String route, JsonNode body) {
    return send(HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + route))
        .header("Authorization", authHeader).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), route + " " + body);
  }

  private static JsonNode send(HttpRequest request, String description) {
    try {
      HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(200, response.statusCode(), description + " answered " + response.body());
      return JSON.readTree(response.body());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static List<String> labels(JsonNode items) {
    List<String> labels = new ArrayList<>();
    items.forEach(item -> labels.add(item.has("prefLabel") ? item.get("prefLabel").asText() : item.path("name").asText()));
    return labels;
  }

  private static List<String> ids(JsonNode items) {
    List<String> ids = new ArrayList<>();
    items.forEach(item -> ids.add(item.get("id").asText()));
    return ids;
  }

  private static List<String> strings(JsonNode array) {
    List<String> strings = new ArrayList<>();
    array.forEach(item -> strings.add(item.asText()));
    return strings;
  }

  private static String enc(String iri) {
    return URLEncoder.encode(iri, StandardCharsets.UTF_8);
  }

  private static FakeBioPortal startBioPortal() {
    try {
      return new FakeBioPortal();
    } catch (IOException e) {
      throw new IllegalStateException("Could not start the fake BioPortal", e);
    }
  }
}
