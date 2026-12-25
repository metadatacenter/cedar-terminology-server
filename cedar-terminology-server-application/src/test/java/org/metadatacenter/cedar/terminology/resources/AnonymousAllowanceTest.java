package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.core.setup.Environment;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.cedar.util.dw.ratelimit.QuotaStore;
import org.metadatacenter.cedar.util.dw.ratelimit.UserRateLimitFeature;
import org.metadatacenter.cedar.util.dw.ratelimit.UserRateLimits;
import org.metadatacenter.config.RateLimitConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.metadatacenter.cedar.terminology.resources.FakeBioPortal.ONTOLOGY;
import static org.metadatacenter.cedar.terminology.resources.FakeBioPortal.ROOT;

/**
 * The five routes that spend the deployment's BioPortal key for a caller holding no credential each charge one
 * request to the allowance those callers share, and refuse the caller when it is used up.
 */
@Tag("integration")
public class AnonymousAllowanceTest {

  private static final String NO_CONSTRAINTS =
      "{\"ontologies\":[],\"branches\":[],\"valueSets\":[],\"classes\":[],\"multipleChoice\":false}";

  /** Each route with the body it is sent, or null for a GET. */
  private static final Map<String, @Nullable String> SPENDING_ROUTES = new LinkedHashMap<>();

  static {
    SPENDING_ROUTES.put("/bioportal/search?q=heart&scope=classes&sources=" + ONTOLOGY, null);
    SPENDING_ROUTES.put("/bioportal/ontologies/" + ONTOLOGY + "/classes/"
        + URLEncoder.encode(ROOT, StandardCharsets.UTF_8) + "/descendants", null);
    SPENDING_ROUTES.put("/bioportal/integrated-search", "{\"valueConstraints\":" + NO_CONSTRAINTS + ",\"inputText\":\"heart\"}");
    SPENDING_ROUTES.put("/bioportal/integrated-retrieve", "{\"valueConstraints\":" + NO_CONSTRAINTS + "}");
    SPENDING_ROUTES.put("/bioportal/validate-term", "{\"termIri\":\"" + ROOT + "\",\"valueConstraints\":" + NO_CONSTRAINTS + "}");
  }

  /** Remembers what was charged, and refuses it when the test says so. */
  private static final class RecordingStore implements QuotaStore {
    final List<String> charged = Collections.synchronizedList(new ArrayList<>());
    volatile boolean refusing;

    @Override
    public Decision acquire(String userId, String policy) {
      charged.add("user");
      return new Decision(true, 0, policy);
    }

    @Override
    public Decision acquireAnonymous(String credential) {
      charged.add(credential);
      return new Decision(!refusing, refusing ? 7 : 0, "anonymous");
    }

    @Override
    public void close() {
    }
  }

  private static final FakeBioPortal BIOPORTAL = startBioPortal();
  private static final RecordingStore STORE = new RecordingStore();
  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static final ObjectMapper JSON = new ObjectMapper();

  static {
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.putAll(BIOPORTAL.environment());
    CedarEnvironmentSource.setOverride(environment);
  }

  /** The server with its admission filter in front of a store the test controls, where a deployment has Redis. */
  public static class LimitedTerminologyApplication extends TerminologyServerApplication {
    @Override
    public void runApp(TerminologyServerConfiguration configuration, Environment environment) {
      super.runApp(configuration, environment);
      RateLimitConfig limits = JSON.convertValue(
          Map.of("mode", "observe", "anonymous", Map.of("mode", "enforce")), RateLimitConfig.class);
      environment.jersey().register(new UserRateLimitFeature(new UserRateLimits(limits, STORE, environment.metrics())));
    }
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER = new DropwizardTestSupport<>(
      LimitedTerminologyApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  public static void startServer() throws Exception {
    SERVER.before();
  }

  @AfterAll
  public static void stopServer() {
    SERVER.after();
    BIOPORTAL.close();
  }

  @BeforeEach
  public void reset() {
    STORE.charged.clear();
    STORE.refusing = false;
  }

  @Test
  void eachRouteChargesTheSharedAllowanceOnceAndNoUserQuota() throws Exception {
    for (var route : SPENDING_ROUTES.entrySet()) {
      STORE.charged.clear();
      HttpResponse<String> response = send(route.getKey(), route.getValue());
      assertEquals(200, response.statusCode(), route.getKey() + " answered " + response.body());
      assertEquals(List.of("bioportal"), STORE.charged, route.getKey());
    }
  }

  @Test
  void aUsedUpAllowanceIsRefusedWithATimeToRetry() throws Exception {
    STORE.refusing = true;
    for (var route : SPENDING_ROUTES.entrySet()) {
      HttpResponse<String> response = send(route.getKey(), route.getValue());
      assertEquals(429, response.statusCode(), route.getKey() + " answered " + response.body());
      assertEquals("7", response.headers().firstValue("Retry-After").orElse(""), route.getKey());
      JsonNode body = JSON.readTree(response.body());
      assertEquals("rateLimitExceeded", body.path("errorKey").asText(), response.body());
      assertEquals("anonymous", body.path("parameters").path("policy").asText(), response.body());
    }
  }

  /** A route answered from the local store spends no key, so a used-up allowance leaves it answering. */
  @Test
  void aRouteThatSpendsNoKeyIsNeitherChargedNorRefused() throws Exception {
    STORE.refusing = true;
    assertNotEquals(429, send("/value-constraints/expand", "{\"valueConstraints\":" + NO_CONSTRAINTS + "}").statusCode());
    assertEquals(List.of(), STORE.charged);
  }

  private static HttpResponse<String> send(String route, @Nullable String body) throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + route));
    if (body == null) {
      request.GET();
    } else {
      request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
    }
    return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static FakeBioPortal startBioPortal() {
    try {
      return new FakeBioPortal();
    } catch (IOException e) {
      throw new IllegalStateException("Could not start the fake BioPortal", e);
    }
  }
}
