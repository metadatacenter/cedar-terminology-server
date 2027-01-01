package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An integrated search and an integrated retrieval against a BioPortal whose every answer comes in time, and whose
 * answers together do not. The limit is three seconds here, and each call may take thirty.
 */
@Tag("integration")
public class IntegratedTimeLimitTest {

  private static final int LIMIT_MILLIS = 3_000;
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  /** The path of each request BioPortal was sent. */
  private static final List<String> ASKED = new CopyOnWriteArrayList<>();
  private static volatile int answerMillis;
  /** What the other tests of this JVM run under. */
  private static final Map<String, String> ENVIRONMENT = CedarEnvironmentSource.getAll();
  private static final HttpServer BIOPORTAL = startBioPortal();

  static {
    Map<String, String> environment = new HashMap<>(ENVIRONMENT);
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:" + BIOPORTAL.getAddress().getPort() + "/");
    environment.put("CEDAR_HTTP_INTEGRATED_SEARCH_MS", String.valueOf(LIMIT_MILLIS));
    CedarEnvironmentSource.setOverride(environment);
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER =
      new DropwizardTestSupport<>(TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));
  private static String authHeader;

  private record Answer(int status, JsonNode body, long millis) {}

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
    BIOPORTAL.stop(0);
    CedarEnvironmentSource.setOverride(ENVIRONMENT);
  }

  @BeforeEach
  public void reset() {
    ASKED.clear();
    answerMillis = 0;
  }

  @Test
  public void aSearchWithinTheLimitIsAnswered() throws Exception {
    Answer answer = search("\"limit\":50", "ONE", "TWO");

    assertEquals(200, answer.status(), answer.body().toString());
    assertEquals(2, answer.body().get("collection").size(), answer.body().toString());
  }

  @Test
  public void aTextLongerThanTheLimitIsRefusedBeforeAnySourceIsAsked() throws Exception {
    Answer answer = search("\"inputText\":\"" + "a".repeat(8193) + "\",\"limit\":50", "ONE");

    assertEquals(400, answer.status(), answer.body().toString());
    assertEquals("A query can hold at most 8192 characters.", answer.body().get("message").asText());
    assertEquals(0, ASKED.size(), ASKED.toString());
  }

  @Test
  public void aBioPortalThatStallsEndsTheSearchAtTheLimit() throws Exception {
    answerMillis = 20_000;

    isRefused(search("\"inputText\":\"heart\",\"limit\":50", "ONE"));

    assertEquals(1, ASKED.size(), ASKED.toString());
  }

  /** Each source takes a third of the limit, so a limit on each call would let all eight be read. */
  @Test
  public void theSourcesOfOneSearchShareTheLimit() throws Exception {
    answerMillis = LIMIT_MILLIS / 3;

    isRefused(search("\"limit\":50", "ONE", "TWO", "THREE", "FOUR", "FIVE", "SIX", "SEVEN", "EIGHT"));

    assertTrue(ASKED.size() < 5, "sources were still read after the limit: " + ASKED);
  }

  /** An offset inside an upstream page takes two searches. Either finishes in time alone, and both do not. */
  @Test
  public void theTwoPagesOfAnUnalignedOffsetShareTheLimit() throws Exception {
    answerMillis = LIMIT_MILLIS * 3 / 5;

    isRefused(search("\"inputText\":\"heart\",\"limit\":10,\"offset\":5", "ONE"));

    assertEquals(2, ASKED.size(), ASKED.toString());
  }

  @Test
  public void aRetrievalWithinTheLimitIsAnswered() throws Exception {
    Answer answer = retrieve("\"limit\":50", "ONE", "TWO");

    assertEquals(200, answer.status(), answer.body().toString());
    assertEquals(2, answer.body().get("collection").size(), answer.body().toString());
  }

  @Test
  public void aBioPortalThatStallsEndsTheRetrievalAtTheLimit() throws Exception {
    answerMillis = 20_000;

    isRefused("retrieval", retrieve("\"limit\":50", "ONE"));

    assertEquals(1, ASKED.size(), ASKED.toString());
  }

  @Test
  public void theSourcesOfOneRetrievalShareTheLimit() throws Exception {
    answerMillis = LIMIT_MILLIS / 3;

    isRefused("retrieval", retrieve("\"limit\":50", "ONE", "TWO", "THREE", "FOUR"));

    assertTrue(ASKED.size() < 5, "sources were still read after the limit: " + ASKED);
  }

  private static void isRefused(Answer answer) {
    isRefused("search", answer);
  }

  private static void isRefused(String request, Answer answer) {
    assertEquals(503, answer.status(), answer.body().toString());
    assertEquals("The " + request + " did not finish within 3 seconds", answer.body().path("message").asText(),
        answer.body().toString());
    assertEquals(503, answer.body().path("statusCode").asInt(), answer.body().toString());
    assertFalse(answer.body().has("collection"), "no partial results: " + answer.body());
    assertTrue(answer.millis() >= LIMIT_MILLIS && answer.millis() < LIMIT_MILLIS * 2, "took " + answer.millis() + " ms");
  }

  private static Answer search(String options, String... acronyms) throws Exception {
    return ask("integrated-search", options, acronyms);
  }

  private static Answer retrieve(String options, String... acronyms) throws Exception {
    return ask("integrated-retrieve", options, acronyms);
  }

  private static Answer ask(String route, String options, String... acronyms) throws Exception {
    String ontologies = Stream.of(acronyms).map(acronym -> "{\"acronym\":\"" + acronym + "\",\"name\":\"" + acronym
        + "\",\"uri\":\"https://data.bioontology.org/ontologies/" + acronym + "\"}").collect(Collectors.joining(","));
    long started = System.nanoTime();
    HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
            URI.create("http://localhost:" + SERVER.getLocalPort() + "/bioportal/" + route))
        .header("Authorization", authHeader).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString("{\"valueConstraints\":{\"ontologies\":[" + ontologies
            + "],\"branches\":[],\"valueSets\":[],\"classes\":[]}," + options + "}")).build(),
        HttpResponse.BodyHandlers.ofString());
    return new Answer(response.statusCode(), JSON.readTree(response.body()), (System.nanoTime() - started) / 1_000_000);
  }

  private static HttpServer startBioPortal() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", IntegratedTimeLimitTest::answer);
      server.setExecutor(Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "slow-bioportal");
        thread.setDaemon(true);
        return thread;
      }));
      server.start();
      return server;
    } catch (IOException e) {
      throw new IllegalStateException("Could not bind the stub BioPortal", e);
    }
  }

  /** One page of ten terms and the promise of another for a search, and one term for a listed ontology. */
  private static void answer(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    ASKED.add(path);
    try {
      Thread.sleep(answerMillis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    boolean search = path.endsWith("/search");
    String terms = Stream.iterate(0, i -> i + 1).limit(search ? 10 : 1).map(i -> "{\"@id\":\"http://example.org" + path
        + "/" + i + "\",\"@type\":\"http://www.w3.org/2002/07/owl#Class\",\"prefLabel\":\"Heart " + i
        + "\",\"links\":{\"ontology\":\"https://data.bioontology.org/ontologies/ONE\"}}").collect(Collectors.joining(","));
    byte[] body = ("{\"page\":1,\"pageCount\":" + (search ? 2 : 1) + ",\"totalCount\":" + (search ? 20 : 1)
        + ",\"prevPage\":null,\"nextPage\":" + (search ? "2" : "null") + ",\"links\":{},\"collection\":[" + terms + "]}")
        .getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, body.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(body);
    }
  }
}
