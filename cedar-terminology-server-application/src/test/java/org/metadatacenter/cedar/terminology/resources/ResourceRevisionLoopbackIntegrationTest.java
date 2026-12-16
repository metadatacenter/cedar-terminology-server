package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.ResourceDescriptionService;
import org.metadatacenter.terms.search.ResourceRevisions;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;
import org.metadatacenter.util.json.JsonMapper;

import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Loopback contract of the revision extension: a client that keeps descriptions and revalidates them
 * against the real Dropwizard server, with every exchange counted.
 *
 * <p>The client follows the rules of CEE's resource description service. Its first request is the plain
 * body with the extension accepted. It polls {@code GET /resources/revision} for the sources it shows and
 * revalidates, with the validators it holds, only references from a source whose revision changed. The
 * catalog moves through an ingest that moves {@code latest}, an in-place public-link correction, an
 * unrelated release and a withdrawn source. The server's answer for every reference in every state is
 * recorded beside the exchanges, and the record, with tokens replaced by stable placeholders, must equal
 * the checked-in exchange fixture that CEE replays through its own service. Run with
 * {@code -Dcedar.test.updateRevisionFixture=true} to rewrite the fixture after an intended change.
 */
@Tag("integration")
public class ResourceRevisionLoopbackIntegrationTest {
  private static final ObjectMapper JSON = JsonMapper.STRICT_MAPPER;
  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static final String FIXTURE = "revision/resource-revision-exchange.json";
  private static final String UPDATE_PROPERTY = "cedar.test.updateRevisionFixture";
  private static final String VENDOR = ResourceRevisions.MEDIA_TYPE;
  /** The Accept header CEE sends with every batch. */
  private static final String NEGOTIATING_ACCEPT = VENDOR + ", application/json;q=0.9";
  /** The Accept header Angular's HttpClient sends for a JSON request, as an older CEE does. */
  private static final String ANGULAR_ACCEPT = "application/json, text/plain, */*";
  private static final Pattern ISSUED_TOKEN = Pattern.compile("(v1|s1|e1)-[A-Za-z0-9_-]{22}");

  private static final String DOID_4 = "http://purl.obolibrary.org/obo/DOID_4";
  private static final String DOID_9351 = "http://purl.obolibrary.org/obo/DOID_9351";
  private static final String EPA_477 = "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/477";
  private static final String EPA_CHEMICAL = "https://comptox.epa.gov/dashboard/chemical/details/DTXSID8031865";
  private static final String HP_1 = "http://purl.obolibrary.org/obo/HP_0000001";

  /** The references one open editor shows, in the order it shows them. */
  private static final Map<String, ObjectNode> REFERENCES = references();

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

  private @Nullable Catalog catalog;

  @BeforeAll
  static void startServer() throws Exception {
    SERVER.before();
  }

  @AfterAll
  static void stopServer() {
    ResourceDescriptionResource.injectService(new ResourceDescriptionService(null));
    SERVER.after();
  }

  @BeforeEach
  void openCatalog() throws Exception {
    catalog = new Catalog();
    // Revisions are recomputed on every request, so each catalog change is visible to the next poll.
    ResourceDescriptionResource.injectService(new ResourceDescriptionService(catalog.provider,
        new ResourceRevisions(catalog.provider, 0, System::nanoTime)));
  }

  @AfterEach
  void closeCatalog() throws Exception {
    ResourceDescriptionResource.injectService(new ResourceDescriptionService(null));
    if (catalog != null) catalog.close();
  }

  @Test
  void aClientRevalidatesOnlyWhatChangedAndTheExchangesMatchTheFixture() throws Exception {
    Catalog c = Objects.requireNonNull(catalog);
    Recorder r = new Recorder();
    List<String> shown = List.copyOf(REFERENCES.keySet());
    Holder client = new Holder();

    // Cold open: nothing is held, so the request is the plain body that an older server also accepts.
    r.enter("initial", "DOID holds doid-v1 and doid-v2 with latest at doid-v1; EPA-PFAS holds epa-v1; HP holds hp-v1");
    JsonNode cold = r.batch("cold", shown, client, false);
    assertEquals(VENDOR, r.lastContentType);
    assertEquals(Set.of("DOID", "EPA-PFAS"), names(cold.path("sources")));
    client.accept(shown, cold);
    assertEquals(6, client.validators().size());
    for (String failing : List.of("doidMissingPin", "doidWrongAuthority")) {
      assertEquals(404, client.get(failing).outcome().at("/error/statusCode").asInt(), failing);
    }
    assertEquals("The requested version is not held",
        client.get("doidMissingPin").outcome().at("/error/message").asText());

    // An older client sends Angular's default Accept and receives exactly the plain shape.
    JsonNode legacy = r.legacyBatch("legacyClient", shown);
    assertEquals("application/json", r.lastContentType);
    assertEquals(Set.of("results"), names(legacy));
    for (JsonNode result : legacy.path("results")) {
      Set<String> fields = names(result);
      assertTrue(fields.equals(Set.of("key", "description")) || fields.equals(Set.of("key", "error")), fields::toString);
    }

    // A quiet editor polls; the second poll carries the entity tag and transfers no body.
    assertEquals(Set.of(), r.poll("poll", client));
    assertEquals(200, r.lastStatus);
    assertEquals(Set.of(), r.poll("poll", client));
    assertEquals(304, r.lastStatus);
    assertEquals(0, r.lastBytesReceived);

    // The finite lifetime lapses: every held validator is revalidated, and nothing has changed.
    JsonNode warm = r.batch("revalidate", shown, client, true);
    assertEquals(Map.of("unchanged", 6L, "error", 2L), outcomeCounts(warm));
    client.accept(shown, warm);

    // An ingest moves latest. Only DOID is revalidated, and only its moving references change.
    r.enter("latestMoved", "DOID latest moves to doid-v2", c::moveDoidLatest);
    Set<String> changed = r.poll("poll", client);
    assertEquals(Set.of("DOID"), changed);
    List<String> doid = client.from(changed);
    JsonNode afterMove = r.batch("revalidate", doid, client, true);
    assertEquals(Map.of("doidLatest", "description", "doidPinV1", "unchanged", "doidPinV2", "unchanged",
        "doidOntology", "description", "doidMissingPin", "error", "doidWrongAuthority", "error"), outcomes(doid, afterMove));
    client.accept(doid, afterMove);
    assertEquals("doid-v2", client.get("doidLatest").outcome().at("/description/constraint/version/id").asText());
    assertEquals("doid-v1", client.get("doidPinV1").outcome().at("/description/constraint/version/id").asText());

    // A public link is corrected in place, with no new release. Only the corrected link changes.
    r.enter("linkCorrected", "The EPA-PFAS value-set link is corrected in epa-v1 without a new release", c::correctEpaLink);
    changed = r.poll("poll", client);
    assertEquals(Set.of("EPA-PFAS"), changed);
    List<String> epa = client.from(changed);
    JsonNode afterCorrection = r.batch("revalidate", epa, client, true);
    assertEquals(Map.of("epaSetLatest", "description", "epaChemicalPin", "unchanged"), outcomes(epa, afterCorrection));
    client.accept(epa, afterCorrection);
    assertTrue(client.get("epaSetLatest").outcome().at("/description/links/landingPage").asText().endsWith("?corrected"));

    // A release of a source the editor does not show changes nothing it holds.
    r.enter("unrelatedRelease", "HP adds hp-v2 and latest moves to it", c::releaseUnrelated);
    assertEquals(Set.of(), r.poll("poll", client));
    assertEquals(304, r.lastStatus);

    // A source stops being served. Its references fail; the other source's are not even sent.
    r.enter("sourceWithdrawn", "EPA-PFAS stops being served", c::withdrawEpa);
    changed = r.poll("poll", client);
    assertEquals(Set.of("EPA-PFAS"), changed);
    JsonNode afterWithdrawal = r.batch("revalidate", client.from(changed), client, true);
    assertEquals(Map.of("epaSetLatest", "error", "epaChemicalPin", "error"), outcomes(epa, afterWithdrawal));
    client.accept(epa, afterWithdrawal);
    assertEquals("doid-v2", client.get("doidLatest").outcome().at("/description/constraint/version/id").asText());

    // A validator the server could not have issued is answered in full; only an envelope error refuses.
    r.revalidateWith("malformedValidator", "doidPinV1", "not a validator!");
    assertEquals(Map.of("description", 1L), outcomeCounts(r.lastBody));
    r.revalidateWith("foreignValidator", "doidPinV1", "v1-AAAAAAAAAAAAAAAAAAAAAA");
    assertEquals(Map.of("description", 1L), outcomeCounts(r.lastBody));
    r.raw("duplicateKeys", "POST", "/resources/describe", VENDOR, NEGOTIATING_ACCEPT,
        "{\"items\":[{\"key\":\"same\",\"reference\":" + ref("doidOntology") + "},"
            + "{\"key\":\"same\",\"reference\":" + ref("doidOntology") + "}]}");
    assertEquals(400, r.lastStatus);
    // A route that does not consume the extension answers its content type with 415, as an older
    // server's batch route does; that answer is what makes a client fall back.
    r.raw("unsupportedRoute", "POST", "/resources/description", VENDOR, NEGOTIATING_ACCEPT,
        ref("doidOntology").toString());
    assertEquals(415, r.lastStatus);
    r.raw("tooManySources", "GET", "/resources/revision?" + java.util.stream.IntStream.rangeClosed(0, ResourceRevisions.MAX_SOURCES)
        .mapToObj(i -> "source=S" + i).collect(Collectors.joining("&")), null, null, null);
    assertEquals(400, r.lastStatus);

    ObjectNode fixture = r.fixture();
    printMeasurements(fixture, r);
    compareWithFixture(fixture);
  }

  @Test
  void theRevisionSignalAnswersBrowserCacheRevalidationAndBoundsItsInput() throws Exception {
    HttpResponse<byte[]> first = get("/resources/revision?source=EPA-PFAS&source=DOID&source=DOID", null);
    assertEquals(200, first.statusCode());
    assertEquals("private, no-cache", first.headers().firstValue("Cache-Control").orElse(null));
    String tag = first.headers().firstValue("ETag").orElseThrow();
    assertTrue(tag.matches("\"e1-[A-Za-z0-9_-]{22}\""), tag);
    JsonNode body = JSON.readTree(first.body());
    assertEquals(List.of("DOID", "EPA-PFAS"), List.copyOf(names(body.path("sources"))));

    // A browser cache revalidates with the stored tag, possibly weakened and listed with others.
    assertEquals(304, get("/resources/revision?source=DOID&source=EPA-PFAS", tag).statusCode());
    assertEquals(304, get("/resources/revision?source=DOID&source=EPA-PFAS", "\"other\", W/" + tag).statusCode());
    assertEquals(200, get("/resources/revision?source=DOID", tag).statusCode());

    // An acronym the server does not serve has a revision, so withdrawing one is a visible change.
    JsonNode unserved = JSON.readTree(get("/resources/revision?source=NOT-SERVED", null).body());
    assertTrue(unserved.at("/sources/NOT-SERVED").asText().startsWith("s1-"));

    for (String bad : List.of("source=", "source=%20DOID", "source=DO%01ID", "source=" + "A".repeat(257))) {
      assertEquals(400, get("/resources/revision?" + bad, null).statusCode(), bad);
    }
    assertEquals(Map.of(), toMap(JSON.readTree(get("/resources/revision", null).body()).path("sources")));
  }

  /** What one client holds for one reference: the last outcome and the validator that names it. */
  private record Held(@Nullable String validator, JsonNode outcome) {}

  /** The client's state: what it holds and the source revisions it last saw. */
  private static final class Holder {
    final Map<String, Held> held = new LinkedHashMap<>();
    final Map<String, String> sources = new TreeMap<>();
    @Nullable String signalTag;

    void accept(List<String> sent, JsonNode response) {
      Map<String, JsonNode> byKey = new HashMap<>();
      for (JsonNode result : response.path("results")) byKey.put(result.path("key").asText(), result);
      for (int i = 0; i < sent.size(); i++) {
        String name = sent.get(i);
        JsonNode result = Objects.requireNonNull(byKey.get("k" + i), name);
        Held previous = held.get(name);
        if (result.path("unchanged").asBoolean(false)) {
          assertNotNull(previous, name);
          assertEquals(previous.validator(), result.path("validator").asText(), name);
          continue;
        }
        String validator = result.hasNonNull("validator") ? result.path("validator").asText() : null;
        held.put(name, new Held(validator, result));
      }
      response.path("sources").fields().forEachRemaining(e -> sources.put(e.getKey(), e.getValue().asText()));
    }

    Held get(String name) {
      return Objects.requireNonNull(held.get(name), name);
    }

    Map<String, String> validators() {
      Map<String, String> out = new LinkedHashMap<>();
      held.forEach((name, value) -> { if (value.validator() != null) out.put(name, value.validator()); });
      return out;
    }

    List<String> from(Set<String> acronyms) {
      return held.keySet().stream()
          .filter(name -> acronyms.contains(ref(name).path("sourceAcronym").asText()))
          .toList();
    }

    Set<String> acronyms() {
      Set<String> out = new TreeSet<>();
      for (String name : held.keySet()) out.add(ref(name).path("sourceAcronym").asText());
      return out;
    }
  }

  /** Sends each exchange, keeps its counted record and the server's answers in each catalog state. */
  private final class Recorder {
    final ArrayNode states = JSON.createArrayNode();
    final ArrayNode exchanges = JSON.createArrayNode();
    /** Wall-clock time the client spent on its own exchanges in each state, never asserted. */
    final Map<String, Long> clientNanos = new LinkedHashMap<>();
    final Map<String, Integer> clientRoundTrips = new LinkedHashMap<>();
    @Nullable String state;
    @Nullable JsonNode answers;
    int lastStatus;
    @Nullable String lastContentType;
    long lastBytesReceived;
    JsonNode lastBody = JSON.nullNode();

    void enter(String name, String change) throws Exception {
      enter(name, change, () -> {});
    }

    void enter(String name, String change, ThrowingRunnable mutation) throws Exception {
      mutation.run();
      state = name;
      // An observer asks for every reference with the extension, outside the client's exchanges, so
      // the fixture holds the answer a replay must give for any reference in this state.
      ObjectNode body = JSON.createObjectNode();
      ArrayNode items = body.putArray("items");
      List<String> names = List.copyOf(REFERENCES.keySet());
      for (int i = 0; i < names.size(); i++) {
        items.addObject().put("key", "k" + i).set("reference", ref(names.get(i)));
      }
      HttpResponse<byte[]> response = post("/resources/describe", body.toString(), "application/json", NEGOTIATING_ACCEPT);
      assertEquals(200, response.statusCode());
      JsonNode parsed = JSON.readTree(response.body());
      ObjectNode byName = JSON.createObjectNode();
      for (int i = 0; i < names.size(); i++) {
        JsonNode result = parsed.path("results").get(i);
        assertEquals("k" + i, result.path("key").asText());
        ObjectNode answer = byName.putObject(names.get(i));
        if (result.has("description")) {
          answer.put("validator", result.path("validator").asText());
          answer.set("description", result.path("description"));
        } else {
          answer.set("error", result.path("error"));
        }
      }
      answers = byName;
      ObjectNode entry = states.addObject();
      entry.put("name", name);
      entry.put("change", change);
      entry.set("sources", parsed.path("sources"));
      entry.set("answers", byName);
    }

    JsonNode batch(String purpose, List<String> names, Holder client, boolean conditional) throws Exception {
      ObjectNode body = JSON.createObjectNode();
      ArrayNode items = body.putArray("items");
      ArrayNode logged = JSON.createArrayNode();
      for (int i = 0; i < names.size(); i++) {
        String name = names.get(i);
        ObjectNode item = items.addObject();
        item.put("key", "k" + i);
        item.set("reference", ref(name));
        ObjectNode log = logged.addObject().put("ref", name);
        @Nullable Held held = client.held.get(name);
        if (conditional && held != null && held.validator() != null) {
          item.put("ifNoneMatch", held.validator());
          log.put("ifNoneMatch", held.validator());
        }
      }
      String contentType = conditional ? VENDOR : "application/json";
      long started = System.nanoTime();
      HttpResponse<byte[]> response = post("/resources/describe", body.toString(), contentType, NEGOTIATING_ACCEPT);
      timed(started);
      JsonNode parsed = record(purpose, "POST", "/resources/describe", contentType, NEGOTIATING_ACCEPT, null,
          logged, body.toString(), response, names);
      assertEquals(200, response.statusCode(), purpose);
      checkAgainstAnswers(names, parsed, client, true);
      return parsed;
    }

    JsonNode legacyBatch(String purpose, List<String> names) throws Exception {
      ObjectNode body = JSON.createObjectNode();
      ArrayNode items = body.putArray("items");
      ArrayNode logged = JSON.createArrayNode();
      for (int i = 0; i < names.size(); i++) {
        items.addObject().put("key", "k" + i).set("reference", ref(names.get(i)));
        logged.addObject().put("ref", names.get(i));
      }
      HttpResponse<byte[]> response = post("/resources/describe", body.toString(), "application/json", ANGULAR_ACCEPT);
      JsonNode parsed = record(purpose, "POST", "/resources/describe", "application/json", ANGULAR_ACCEPT, null,
          logged, body.toString(), response, names);
      assertEquals(200, response.statusCode());
      checkAgainstAnswers(names, parsed, new Holder(), false);
      return parsed;
    }

    /** Polls the client's sources and returns the acronyms whose revision differs from the one it holds. */
    Set<String> poll(String purpose, Holder client) throws Exception {
      Set<String> acronyms = client.acronyms();
      String path = "/resources/revision?" + acronyms.stream()
          .map(a -> "source=" + URLEncoder.encode(a, StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
      String ifNoneMatch = client.signalTag == null ? null : "\"" + client.signalTag + "\"";
      long started = System.nanoTime();
      HttpResponse<byte[]> response = get(path, ifNoneMatch);
      timed(started);
      ArrayNode logged = JSON.createArrayNode();
      acronyms.forEach(logged::add);
      JsonNode parsed = record(purpose, "GET", "/resources/revision", null, null, ifNoneMatch, logged, "", response,
          List.of());
      if (response.statusCode() == 304) return Set.of();
      assertEquals(200, response.statusCode());
      client.signalTag = response.headers().firstValue("ETag").orElseThrow().replace("\"", "");
      Set<String> changed = new TreeSet<>();
      parsed.path("sources").fields().forEachRemaining(e -> {
        if (!e.getValue().asText().equals(client.sources.get(e.getKey()))) changed.add(e.getKey());
        client.sources.put(e.getKey(), e.getValue().asText());
      });
      return changed;
    }

    void revalidateWith(String purpose, String name, String validator) throws Exception {
      ObjectNode body = JSON.createObjectNode();
      body.putArray("items").addObject().put("key", "k0").put("ifNoneMatch", validator).set("reference", ref(name));
      ArrayNode logged = JSON.createArrayNode();
      logged.addObject().put("ref", name).put("ifNoneMatch", validator);
      HttpResponse<byte[]> response = post("/resources/describe", body.toString(), VENDOR, NEGOTIATING_ACCEPT);
      record(purpose, "POST", "/resources/describe", VENDOR, NEGOTIATING_ACCEPT, null, logged, body.toString(),
          response, List.of(name));
      assertEquals(200, response.statusCode());
      checkAgainstAnswers(List.of(name), lastBody, new Holder(), true);
    }

    void raw(String purpose, String method, String path, @Nullable String contentType, @Nullable String accept,
             @Nullable String body) throws Exception {
      HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path));
      if (contentType != null) builder.header("Content-Type", contentType);
      if (accept != null) builder.header("Accept", accept);
      builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
      HttpResponse<byte[]> response = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
      int queryAt = path.indexOf('?');
      record(purpose, method, queryAt < 0 ? path : path.substring(0, queryAt), contentType, accept, null,
          JSON.createArrayNode(), body == null ? "" : body, response, List.of());
    }

    private void timed(long started) {
      String current = Objects.requireNonNull(state);
      clientNanos.merge(current, System.nanoTime() - started, Long::sum);
      clientRoundTrips.merge(current, 1, Integer::sum);
    }

    private JsonNode record(String purpose, String method, String path, @Nullable String contentType,
                            @Nullable String accept, @Nullable String ifNoneMatch, ArrayNode logged, String sent,
                            HttpResponse<byte[]> response, List<String> names) throws Exception {
      lastStatus = response.statusCode();
      lastContentType = response.headers().firstValue("Content-Type").map(v -> v.split(";")[0].trim()).orElse(null);
      lastBytesReceived = response.body().length;
      lastBody = parse(response.body());
      ObjectNode entry = exchanges.addObject();
      entry.put("state", state);
      entry.put("purpose", purpose);
      ObjectNode request = entry.putObject("request");
      request.put("method", method);
      request.put("path", path);
      if (contentType != null) request.put("contentType", contentType);
      if (accept != null) request.put("accept", accept);
      if (ifNoneMatch != null) request.put("ifNoneMatch", ifNoneMatch.replace("\"", ""));
      request.set(method.equals("GET") ? "sources" : "items", logged);
      ObjectNode answer = entry.putObject("response");
      answer.put("status", response.statusCode());
      if (lastContentType != null) answer.put("contentType", lastContentType);
      response.headers().firstValue("ETag").ifPresent(tag -> answer.put("etag", tag.replace("\"", "")));
      if (lastBody.has("results")) {
        ObjectNode outcomes = answer.putObject("outcomes");
        for (int i = 0; i < names.size(); i++) outcomes.put(names.get(i), outcome(lastBody.path("results").get(i)));
      }
      if (lastBody.has("sources")) answer.set("sources", lastBody.path("sources"));
      if (lastBody.has("statusCode")) answer.put("errorStatusCode", lastBody.path("statusCode").asInt());
      entry.put("bytesSent", sent.getBytes(StandardCharsets.UTF_8).length);
      entry.put("bytesReceived", response.body().length);
      return lastBody;
    }

    /** Every result must be exactly the observer's answer for its reference in the current state. */
    private void checkAgainstAnswers(List<String> names, JsonNode parsed, Holder client, boolean withValidators) {
      JsonNode known = Objects.requireNonNull(answers);
      for (int i = 0; i < names.size(); i++) {
        JsonNode result = parsed.path("results").get(i);
        JsonNode expected = known.path(names.get(i));
        assertEquals("k" + i, result.path("key").asText());
        if (result.path("unchanged").asBoolean(false)) {
          assertEquals(Set.of("key", "unchanged", "validator"), names(result));
          assertEquals(expected.path("validator").asText(), result.path("validator").asText());
        } else if (result.has("description")) {
          assertEquals(expected.path("description"), result.path("description"), names.get(i));
          if (withValidators) assertEquals(expected.path("validator").asText(), result.path("validator").asText());
          else assertFalse(result.has("validator"));
        } else {
          assertEquals(expected.path("error"), result.path("error"), names.get(i));
          assertFalse(result.has("validator"));
        }
      }
    }

    ObjectNode fixture() {
      ObjectNode out = JSON.createObjectNode();
      out.put("fixture", "cedar-resource-revision-exchange/1");
      out.put("mediaType", VENDOR);
      out.put("accept", NEGOTIATING_ACCEPT);
      out.put("regenerate", "./mvnw -o -B -ntp test -pl cedar-terminology-server-application -am "
          + "-Dtest=ResourceRevisionLoopbackIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -D"
          + UPDATE_PROPERTY + "=true");
      ObjectNode references = out.putObject("references");
      REFERENCES.forEach(references::set);
      out.set("states", states);
      out.set("exchanges", exchanges);
      out.set("totals", totals());
      return (ObjectNode) normalize(out, new HashMap<>());
    }

    private ObjectNode totals() {
      long unconditional = 0, revalidations = 0, revalidatedItems = 0, unchanged = 0, refreshed = 0, polls = 0,
          notModified = 0, sent = 0, received = 0;
      for (JsonNode exchange : exchanges) {
        String purpose = exchange.path("purpose").asText();
        if (!Set.of("cold", "poll", "revalidate").contains(purpose)) continue;
        sent += exchange.path("bytesSent").asLong();
        received += exchange.path("bytesReceived").asLong();
        if (purpose.equals("poll")) {
          polls++;
          if (exchange.at("/response/status").asInt() == 304) notModified++;
          continue;
        }
        boolean conditional = false;
        for (JsonNode item : exchange.at("/request/items")) {
          if (!item.has("ifNoneMatch")) continue;
          conditional = true;
          revalidatedItems++;
          String outcome = exchange.at("/response/outcomes").path(item.path("ref").asText()).asText();
          if (outcome.equals("unchanged")) unchanged++;
          if (outcome.equals("description")) refreshed++;
        }
        if (conditional) revalidations++; else unconditional++;
      }
      ObjectNode totals = JSON.createObjectNode();
      totals.put("unconditionalCalls", unconditional);
      totals.put("revalidationCalls", revalidations);
      totals.put("revalidatedItems", revalidatedItems);
      totals.put("unchangedItems", unchanged);
      totals.put("refreshedItems", refreshed);
      totals.put("polls", polls);
      totals.put("notModifiedPolls", notModified);
      totals.put("bytesSent", sent);
      totals.put("bytesReceived", received);
      return totals;
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  /** A synthetic catalog whose releases, links and serving a test changes while the server runs. */
  private static final class Catalog implements AutoCloseable {
    final Path dir;
    final CatalogStore store;
    final ControlledProvider provider;
    final Path epa;

    Catalog() throws Exception {
      dir = Files.createTempDirectory("cedar-revision-it-");
      store = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
      store.initSchema();
      store.upsertOntology(new CatalogStore.OntologyInfo("DOID", "Human Disease Ontology",
          "http://purl.obolibrary.org/obo/doid", "OWL"));
      store.upsertOntology(new CatalogStore.OntologyInfo("EPA-PFAS", "EPA PFAS Method Lists",
          "https://metadatacenter.org/terminology/value-sets/epa-pfas", "custom"));
      store.upsertOntology(new CatalogStore.OntologyInfo("HP", "Human Phenotype Ontology",
          "http://purl.obolibrary.org/obo/hp", "OWL"));
      Path doidV1 = snapshot("doid-v1.sqlite", bioportal(
          "https://bioportal.bioontology.org/ontologies/{sourceAcronym}?p=classes&conceptid={termIri}"), List.of(DOID_4, DOID_9351));
      Path doidV2 = snapshot("doid-v2.sqlite", bioportal(
          "https://bioportal.bioontology.org/ontologies/{sourceAcronym}/releases/{version.id}?conceptid={termIri}"),
          List.of(DOID_4, DOID_9351));
      epa = snapshot("epa-v1.sqlite", epaPresentation(EPA_477), List.of(EPA_477, EPA_CHEMICAL));
      Path hpV1 = snapshot("hp-v1.sqlite", bioportal(
          "https://bioportal.bioontology.org/ontologies/{sourceAcronym}?p=classes&conceptid={termIri}"), List.of(HP_1));
      store.addSnapshot(new CatalogStore.SnapshotInfo("doid-v1", "DOID", "2025-05-01", "2025-05-02", "2025-05-03",
          "OWL", "subsumption", 2, 1, doidV1.toString(), "r1", "public"));
      store.addSnapshot(new CatalogStore.SnapshotInfo("doid-v2", "DOID", "2026-07-01", "2026-07-02", "2026-07-03",
          "OWL", "subsumption", 2, 1, doidV2.toString(), "r2", "public"));
      store.setTag("DOID", CatalogStore.TAG_LATEST, "doid-v1");
      store.addSnapshot(new CatalogStore.SnapshotInfo("epa-v1", "EPA-PFAS", "2026-10", "2026-10-27", "2026-10-27",
          "custom", "membership", 2, 1, epa.toString(), "r3", "public"));
      store.setTag("EPA-PFAS", CatalogStore.TAG_LATEST, "epa-v1");
      store.addSnapshot(new CatalogStore.SnapshotInfo("hp-v1", "HP", "2026-01-01", "2026-01-02", "2026-01-03",
          "OWL", "subsumption", 1, 0, hpV1.toString(), "r4", "public"));
      store.setTag("HP", CatalogStore.TAG_LATEST, "hp-v1");
      provider = new ControlledProvider(store, Set.of("DOID", "EPA-PFAS", "HP"));
    }

    void moveDoidLatest() throws Exception {
      store.setTag("DOID", CatalogStore.TAG_LATEST, "doid-v2");
    }

    void correctEpaLink() throws Exception {
      try (var snapshot = SnapshotStore.openFile(epa.toString())) {
        snapshot.setMeta(SourcePresentation.META_KEY, JSON.writeValueAsString(epaPresentation(EPA_477 + "?corrected")));
      }
    }

    void releaseUnrelated() throws Exception {
      Path hpV2 = snapshot("hp-v2.sqlite", bioportal(
          "https://bioportal.bioontology.org/ontologies/{sourceAcronym}?p=classes&conceptid={termIri}"), List.of(HP_1));
      store.addSnapshot(new CatalogStore.SnapshotInfo("hp-v2", "HP", "2026-11-01", "2026-11-02", "2026-11-03",
          "OWL", "subsumption", 1, 0, hpV2.toString(), "r5", "public"));
      store.setTag("HP", CatalogStore.TAG_LATEST, "hp-v2");
    }

    void withdrawEpa() {
      provider.withdrawn.add("EPA-PFAS");
    }

    private Path snapshot(String name, SourcePresentation presentation, List<String> concepts) throws Exception {
      Path file = dir.resolve(name);
      try (var snapshot = SnapshotStore.openFile(file.toString())) {
        snapshot.initSchema();
        for (String iri : concepts) snapshot.addConcept(iri, "Label " + iri);
        snapshot.setMeta(SourcePresentation.META_KEY, JSON.writeValueAsString(presentation));
      }
      return file;
    }

    @Override
    public void close() throws Exception {
      provider.close();
      try (var walk = Files.walk(dir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(path -> {
          try { Files.deleteIfExists(path); } catch (Exception ignored) { /* best effort */ }
        });
      }
    }
  }

  /** A provider whose serving a test can withdraw while requests are answered. */
  private static final class ControlledProvider extends CatalogSnapshotProvider {
    final Set<String> withdrawn = ConcurrentHashMap.newKeySet();

    ControlledProvider(CatalogStore catalog, Set<String> allowed) { super(catalog, allowed); }

    @Override public boolean serves(String ontology) {
      return !withdrawn.contains(ontology) && super.serves(ontology);
    }
  }

  private static SourcePresentation bioportal(String classPattern) {
    return new SourcePresentation("bioportal", "BioPortal", Map.of(
        "class", new SourcePresentation.LinkPattern(classPattern, null),
        "ontology", new SourcePresentation.LinkPattern("https://bioportal.bioontology.org/ontologies/{sourceAcronym}", null)),
        Map.of());
  }

  private static SourcePresentation epaPresentation(String setLink) {
    return new SourcePresentation("epa", "EPA",
        Map.of("class", new SourcePresentation.LinkPattern("{termIriRaw}", null)),
        Map.of(EPA_477, new SourcePresentation.LinkPattern(setLink, null)));
  }

  private static ObjectNode ref(String name) {
    return Objects.requireNonNull(REFERENCES.get(name), name);
  }

  private static Map<String, ObjectNode> references() {
    Map<String, ObjectNode> out = new LinkedHashMap<>();
    out.put("doidLatest", reference("class", "bioportal", "DOID", "termIri", DOID_9351, null));
    out.put("doidPinV1", reference("class", "bioportal", "DOID", "termIri", DOID_9351, "doid-v1"));
    out.put("doidPinV2", reference("class", "bioportal", "DOID", "termIri", DOID_4, "doid-v2"));
    out.put("doidOntology", reference("ontology", "bioportal", "DOID", null, null, null));
    out.put("epaSetLatest", reference("valueSet", "epa", "EPA-PFAS", "termBaseIri", EPA_477, "latest"));
    out.put("epaChemicalPin", reference("class", "epa", "EPA-PFAS", "termIri", EPA_CHEMICAL, "epa-v1"));
    out.put("doidMissingPin", reference("class", "bioportal", "DOID", "termIri", DOID_9351, "doid-v0"));
    out.put("doidWrongAuthority", reference("class", "ols", "DOID", "termIri", DOID_9351, null));
    return out;
  }

  private static ObjectNode reference(String type, String authority, String acronym, @Nullable String iriField,
                                      @Nullable String iri, @Nullable String version) {
    ObjectNode node = JSON.createObjectNode();
    node.put("type", type);
    node.put("sourceSystem", authority);
    node.put("sourceAcronym", acronym);
    if (iriField != null) node.put(iriField, iri);
    if ("latest".equals(version)) node.put("version", "latest");
    else if (version != null) node.putObject("version").put("id", version);
    return node;
  }

  // A framework error page is not JSON; only its status matters to the record.
  private static JsonNode parse(byte[] body) {
    if (body.length == 0) return JSON.nullNode();
    try {
      return JSON.readTree(body);
    } catch (java.io.IOException e) {
      return JSON.nullNode();
    }
  }

  private static String outcome(JsonNode result) {
    if (result.path("unchanged").asBoolean(false)) return "unchanged";
    return result.has("description") ? "description" : "error";
  }

  private static Map<String, String> outcomes(List<String> names, JsonNode response) {
    Map<String, String> out = new HashMap<>();
    for (int i = 0; i < names.size(); i++) out.put(names.get(i), outcome(response.path("results").get(i)));
    return out;
  }

  private static Map<String, Long> outcomeCounts(JsonNode response) {
    Map<String, Long> out = new HashMap<>();
    for (JsonNode result : response.path("results")) out.merge(outcome(result), 1L, Long::sum);
    return out;
  }

  private static Set<String> names(JsonNode node) {
    Set<String> out = new java.util.LinkedHashSet<>();
    node.fieldNames().forEachRemaining(out::add);
    return out;
  }

  private static Map<String, String> toMap(JsonNode node) {
    Map<String, String> out = new TreeMap<>();
    node.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText()));
    return out;
  }

  /**
   * Replaces every issued token with a placeholder of the same shape and length, numbered by first
   * appearance, so the fixture records which answers share a token without depending on hash values.
   */
  private static JsonNode normalize(JsonNode node, Map<String, String> seen) {
    if (node.isTextual()) {
      String text = node.textValue();
      if (!ISSUED_TOKEN.matcher(text).matches()) return node;
      return TextNode.valueOf(seen.computeIfAbsent(text, token -> {
        String prefix = token.substring(0, 3);
        long n = seen.keySet().stream().filter(k -> k.startsWith(prefix)).count();
        return prefix + String.format("fixture%015d", n);
      }));
    }
    if (node.isArray()) {
      ArrayNode out = JSON.createArrayNode();
      for (JsonNode child : node) out.add(normalize(child, seen));
      return out;
    }
    if (node.isObject()) {
      ObjectNode out = JSON.createObjectNode();
      for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
        var entry = it.next();
        out.set(entry.getKey(), normalize(entry.getValue(), seen));
      }
      return out;
    }
    return node;
  }

  private static void printMeasurements(ObjectNode fixture, Recorder recorder) {
    List<String> lines = new ArrayList<>();
    for (JsonNode exchange : fixture.path("exchanges")) {
      lines.add(String.format("%-18s %-20s %-4s %-22s status=%d sent=%d received=%d",
          exchange.path("state").asText(), exchange.path("purpose").asText(), exchange.at("/request/method").asText(),
          exchange.at("/request/path").asText(), exchange.at("/response/status").asInt(),
          exchange.path("bytesSent").asLong(), exchange.path("bytesReceived").asLong()));
    }
    lines.add("totals " + fixture.path("totals"));
    // Wall-clock time the client spent converging after each change over loopback. Printed for the
    // record and never asserted, since it depends on the machine.
    recorder.clientNanos.forEach((state, nanos) -> lines.add(String.format("client time in %s: %.1f ms over %d round trips",
        state, nanos / 1e6, recorder.clientRoundTrips.get(state))));
    lines.forEach(line -> System.out.println("[revision-loopback] " + line));
  }

  private static void compareWithFixture(ObjectNode actual) throws Exception {
    if (Boolean.getBoolean(UPDATE_PROPERTY)) {
      Path target = Path.of("src", "test", "resources").resolve(FIXTURE);
      Files.createDirectories(target.getParent());
      Files.writeString(target, JSON.copy().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(actual) + "\n");
      return;
    }
    try (InputStream in = ResourceRevisionLoopbackIntegrationTest.class.getClassLoader().getResourceAsStream(FIXTURE)) {
      assertNotNull(in, "Missing " + FIXTURE + "; run with -D" + UPDATE_PROPERTY + "=true to record it");
      JsonNode expected = JSON.readTree(in);
      // Compared as read back from text, so a long counter equals the same number in the file.
      if (!expected.equals(JSON.readTree(JSON.writeValueAsString(actual)))) {
        Path written = Path.of("target", "resource-revision-exchange.actual.json");
        Files.writeString(written, JSON.copy().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(actual) + "\n");
        fail("The revision exchange no longer matches " + FIXTURE + "; the actual record is in " + written
            + ". Rerun with -D" + UPDATE_PROPERTY + "=true after an intended change and copy it to CEE");
      }
    }
  }

  private static URI uri(String path) {
    return URI.create("http://127.0.0.1:" + SERVER.getLocalPort() + path);
  }

  private static HttpResponse<byte[]> post(String path, String body, String contentType, String accept) throws Exception {
    HttpRequest request = HttpRequest.newBuilder(uri(path))
        .header("Content-Type", contentType)
        .header("Accept", accept)
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
  }

  private static HttpResponse<byte[]> get(String path, @Nullable String ifNoneMatch) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).GET();
    if (ifNoneMatch != null) builder.header("If-None-Match", ifNoneMatch);
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
  }
}
