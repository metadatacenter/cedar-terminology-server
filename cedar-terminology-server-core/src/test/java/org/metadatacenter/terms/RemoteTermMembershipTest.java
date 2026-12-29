package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.util.HTTPException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER;

/** Exercises the actual BioPortal HTTP/parser/fallback path used by semantic verification. */
@Tag("integration")
class RemoteTermMembershipTest {
  private static final String BASE = "https://example.org/";
  private static final String ONTOLOGY = "{\"ontologies\":[{\"acronym\":\"EX\"}]}";
  private static final String LISTED = "{\"classes\":[{\"source\":\"EX\",\"uri\":\"" + BASE
      + "child\",\"label\":\"Child\",\"prefLabel\":\"Child\",\"type\":\"OntologyClass\"}]}";
  private static final String BRANCH = "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + BASE + "root\",\"maxDepth\":1}]}";
  private HttpServer server;
  private TerminologyService remote;
  private volatile int regularStatus = 200;
  private volatile int provisionalStatus = 404;
  private volatile int ontologyStatus = 200;
  private volatile @Nullable String regularBody;
  private volatile String provisionalBody = "{}";
  private volatile String parentsBody = "[]";

  @BeforeEach void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::answer);
    server.start();
    remote = new TerminologyService("http://127.0.0.1:" + server.getAddress().getPort() + "/", 1000, 1000);
  }

  @AfterEach void stop() {
    if (server != null) server.stop(0);
  }

  @ParameterizedTest @ValueSource(ints = {401, 403, 500, 502, 503, 504})
  void provisionalNotFoundCannotHideARegularLookupFailure(int status) throws Exception {
    regularStatus = status;
    HTTPException legacy = assertThrows(HTTPException.class, () -> remote.findClass(BASE + "child", "EX", "key"));
    assertEquals(404, legacy.getStatusCode(), "the existing details API retains its fallback status");
    assertEquals(status, ((HTTPException) legacy.getSuppressed()[0]).getStatusCode());
    assertEquals("unavailable", check(ONTOLOGY).status());
  }

  /** BioPortal counts by the second, so the provisional lookup can be answered just after the regular one is refused. */
  @Test void aRateLimitedLookupIsNotReportedAsNotFound() throws Exception {
    regularStatus = 429;
    assertEquals(429, assertThrows(HTTPException.class, () -> remote.findClass(BASE + "child", "EX", "key"))
        .getStatusCode());
    assertEquals("unavailable", check(ONTOLOGY).status());
  }

  /** Only a local release answers for a value set, so BioPortal's classes neither admit nor refuse a term of one. */
  @Test void aValueSetIsNotVerifiedAgainstBioPortal() throws Exception {
    var verdict = check("{\"valueSets\":[{\"vsCollection\":\"EX\",\"uri\":\"" + BASE + "root\",\"name\":\"Root\"}]}");
    assertEquals("unavailable", verdict.status());
    assertTrue(verdict.toString().contains("not served locally"), verdict.toString());
  }

  @Test void twoAuthoritativeNotFoundAnswersRemainFailed() throws Exception {
    regularStatus = 404;
    assertEquals("failed", check(ONTOLOGY).status());
    assertEquals("failed", check(LISTED).status(), "a listed class its vocabulary does not hold");
  }

  /** A form can name a source that is no vocabulary, such as ENUM, for a class it lists. */
  @Test void aTermOfAnUnknownVocabularyIsUnverifiedRatherThanRefused() throws Exception {
    regularStatus = 404;
    ontologyStatus = 404;
    for (String constraints : new String[] {ONTOLOGY, LISTED}) {
      var verdict = check(constraints);
      assertEquals("unavailable", verdict.status(), constraints);
      assertTrue(verdict.toString().contains("The vocabulary is not known"), verdict.toString());
    }
    ontologyStatus = 503;
    assertEquals("unavailable", check(LISTED).status(), "an outage does not show the vocabulary is held");
    assertEquals("failed", check(LISTED.replace("child", "other")).status(), "another class is refused without a lookup");
  }

  @ParameterizedTest @ValueSource(strings = {"EX", "http://data.bioontology.org/ontologies/EX", "https://data.bioontology.org/ontologies/EX"})
  void provisionalSuccessRequiresTheRequestedSource(String source) throws Exception {
    regularStatus = 404;
    provisionalStatus = 200;
    provisionalBody = STRICT_MAPPER.createObjectNode().put("@id", BASE + "child")
        .put("ontology", source).put("label", "An irrelevant label").toString();
    assertEquals("passed", check(ONTOLOGY).status());
  }

  @ParameterizedTest @ValueSource(strings = {"OTHER", "", "http://data.bioontology.org/ontologies/OTHER", "https://unrelated.example/ontologies/EX"})
  void provisionalSourceMismatchIsUnverified(String source) throws Exception {
    regularStatus = 404;
    provisionalStatus = 200;
    provisionalBody = STRICT_MAPPER.createObjectNode().put("@id", BASE + "child")
        .put("ontology", source).put("label", "An irrelevant label").toString();
    assertEquals("unavailable", check(ONTOLOGY).status());
  }

  @Test void aProvisionalAnswerWithoutSourceIdentityIsUnverified() throws Exception {
    regularStatus = 404;
    provisionalStatus = 200;
    provisionalBody = "{\"@id\":\"" + BASE + "child\",\"label\":\"An irrelevant label\"}";
    assertEquals("unavailable", check(ONTOLOGY).status());
  }

  @ParameterizedTest @ValueSource(strings = {"{}", "null", "[]", "{\"links\":{}}"})
  void unreadableSuccessfulClassAnswersAreUnavailable(String body) throws Exception {
    regularBody = body;
    assertEquals("unavailable", check(ONTOLOGY).status());
  }

  @Test void aRegularClassFromAnotherSourceIsNotProof() throws Exception {
    regularBody = concept(BASE + "child", "OTHER");
    assertEquals("unavailable", check(ONTOLOGY).status());
  }

  @ParameterizedTest @ValueSource(strings = {"{}", "null", "42", "\"[]\"", "[null]", "[{}]", "{\"collection\":[]}"})
  void malformedHierarchyIsUnavailableRatherThanAnEmptyParentList(String body) throws Exception {
    parentsBody = body;
    assertEquals("unavailable", check(BRANCH).status());
  }

  @Test void aParentWithoutIdentityOrFromAnotherSourceDoesNotProveMembership() throws Exception {
    parentsBody = "[{\"@id\":\"" + BASE + "root\"}]";
    assertEquals("unavailable", check(BRANCH).status());
    parentsBody = "[" + concept(BASE + "root", "OTHER") + "]";
    assertEquals("unavailable", check(BRANCH).status());
  }

  @Test void realEmptyHierarchyFailsAndAnExactParentPasses() throws Exception {
    assertEquals("failed", check(BRANCH).status());
    parentsBody = "[" + concept(BASE + "root", "EX") + "]";
    assertEquals("passed", check(BRANCH).status());
  }

  @Test void aComposedExclusionTheRemoteCannotAnswerLeavesTheTermUnverified() throws Exception {
    String branch = "{\"type\":\"branch\",\"sourceAcronym\":\"EX\",\"sourceName\":\"Example\","
        + "\"termBaseIri\":\"" + BASE + "root\",\"termBaseLabel\":\"root\",\"termMaxDepth\":1}";
    String ontology = "{\"type\":\"ontology\",\"sourceAcronym\":\"EX\",\"sourceName\":\"Example\"}";
    String subtracted = "{\"values\":[" + ontology + "],\"exclude\":[" + branch + "]}";
    String intersected = "{\"values\":[{\"type\":\"intersection\",\"of\":[" + ontology + "," + branch + "]}]}";
    assertEquals("passed", check(subtracted).status());
    assertEquals("failed", check(intersected).status());
    parentsBody = "[" + concept(BASE + "root", "EX") + "]";
    assertEquals("failed", check(subtracted).status());
    assertEquals("passed", check(intersected).status());
    parentsBody = "{}";
    assertEquals("unavailable", check(subtracted).status(), "the positive operand alone does not decide");
    assertEquals("unavailable", check(intersected).status());
  }

  private TermVerification check(String constraints) throws Exception {
    return new TermMembershipVerifier(null, remote).verify(BASE + "child",
        STRICT_MAPPER.readValue(constraints, ValueConstraints.class), "key");
  }

  private static String concept(String iri, String source) {
    var result = STRICT_MAPPER.createObjectNode().put("@id", iri).put("prefLabel", "Label ignored");
    result.putObject("links").put("ontology", source);
    return result.toString();
  }

  private void answer(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    boolean provisional = path.startsWith("/provisional_classes/");
    boolean vocabulary = path.endsWith("/ontologies/EX");
    int status = provisional ? provisionalStatus : vocabulary ? ontologyStatus : regularStatus;
    String body = provisional ? provisionalBody : path.endsWith("/parents") ? parentsBody
        : vocabulary ? "{\"acronym\":\"EX\",\"name\":\"Example\",\"@id\":\"" + BASE + "EX\"}"
        : regularBody != null ? regularBody : concept(BASE + (path.contains("root") ? "root" : "child"), "EX");
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    try (var output = exchange.getResponseBody()) { output.write(bytes); }
    exchange.close();
  }

  @Test void aSecondServiceCannotRedirectRequestsOrChangeAcceptedSources() throws Exception {
    HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    other.createContext("/", exchange -> {
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
    });
    other.start();
    try {
      var second = new TerminologyService("http://127.0.0.1:" + other.getAddress().getPort() + "/", 1000, 1000);
      regularBody = concept(BASE + "child", remote.bioPortalBase() + "ontologies/EX");
      assertEquals("passed", check(ONTOLOGY).status());
      regularBody = concept(BASE + "child", second.bioPortalBase() + "ontologies/EX");
      assertEquals("unavailable", check(ONTOLOGY).status());
    } finally {
      other.stop(0);
    }
  }
}
