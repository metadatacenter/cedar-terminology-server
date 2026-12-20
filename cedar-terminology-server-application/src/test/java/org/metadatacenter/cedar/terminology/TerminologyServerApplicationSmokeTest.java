package org.metadatacenter.cedar.terminology;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.resources.bioportal.ValueResource;
import org.metadatacenter.cedar.terminology.resources.bioportal.ValueSetResource;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceIndexResource;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.RouteSurface;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Boots the real application in test mode through the Dropwizard test rule and exercises the
 * wiring no backend is needed for: the index endpoint and the authentication gate. Unlike the
 * BioPortal resource tests, this runs without network access to BioPortal, so it catches
 * configuration and startup rot even where the full suite can not run.
 */
@Tag("integration")
public class TerminologyServerApplicationSmokeTest {

  static {
    // Must run before the test support boots the server, which reads the port env vars.
    // OS-assigned server ports, so the test instance never collides with a running dev server.
    java.util.Map<String, String> environment =
        new java.util.HashMap<>(org.metadatacenter.config.environment.CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    // No case here asks BioPortal. An address that refuses connections keeps it so, rather than the
    // BioPortal the environment names, which is the real one on a workstation.
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    org.metadatacenter.config.environment.CedarEnvironmentSource.setOverride(environment);
  }

  public static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER =
      new DropwizardTestSupport<>(TerminologyServerApplication.class,
          ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  public static void startServer() throws Exception {
    SERVER.before();
  }

  @AfterAll
  public static void stopServer() {
    SERVER.after();
  }

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  private HttpResponse<String> get(String path) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .GET()
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> post(String path, String body) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  @Test
  public void indexIsServed() throws Exception {
    HttpResponse<String> response = get("/");
    Assertions.assertEquals(200, response.statusCode());
  }

  @Test
  public void forwardedHttpsOriginIsPreservedOnIndexLinks() throws Exception {
    HttpRequest forwarded = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/"))
        .header("X-Forwarded-Proto", "https")
        .header("X-Forwarded-Host", "terminology.example.org")
        .header("X-Forwarded-Port", "443")
        .GET()
        .build();
    HttpResponse<String> response = CLIENT.send(forwarded, HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(200, response.statusCode(), response.body());
    Assertions.assertTrue(response.body().contains("https://terminology.example.org/"), response.body());
    Assertions.assertFalse(response.body().contains("http://terminology.example.org/"), response.body());
  }

  @Test
  public void adapterIconsUseThePublicHostFromTheBootedApplication(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
      throws Exception {
    var file = dir.resolve("snapshot.sqlite");
    try (var store = org.metadatacenter.terms.store.SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      store.setMeta(org.metadatacenter.terms.store.SourcePresentation.META_KEY,
          "{\"sourceSystem\":\"example\",\"links\":{\"ontology\":{\"icon\":\"{serviceBase}/resources/icons/bioportal.png\"}}}");
    }
    try (var catalog = org.metadatacenter.terms.store.CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new org.metadatacenter.terms.store.CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
      catalog.addSnapshot(new org.metadatacenter.terms.store.CatalogStore.SnapshotInfo("v1", "EX", null, null, "2026-01-01T00:00:00Z",
          "OWL", "subsumption", 0, 0, file.toString(), "raw", "public"));
      catalog.setTag("EX", "latest", "v1");
      try (var provider = new org.metadatacenter.terms.CatalogSnapshotProvider(catalog, Set.of("EX"))) {
        var description = new org.metadatacenter.terms.search.ResourceDescriptionService(provider).describe(
            new org.metadatacenter.terms.search.ResourceDescription.Reference("ontology", "example", "EX", null,
                null, null, null));
        Assertions.assertNotNull(description.links(), "A private or unresolved service base must not silently drop icons");
        String host = org.metadatacenter.config.CedarConfig.getInstanceEnvironment().get("CEDAR_HOST");
        Assertions.assertEquals("https://terminology." + host + "/resources/icons/bioportal.png", description.links().icon());
      }
    }
    Assertions.assertEquals(200, get("/resources/icons/bioportal.png").statusCode());
  }

  /**
   * Terminology ships an API spec, so it advertises the documentation links and serves the document.
   *
   * <p>The counterpart to {@code RepoServerApplicationSmokeTest.noApiDocumentationIsAdvertisedOrServed}:
   * the same shared library code gates both, and gating it wrongly would silence a service that does
   * have documentation just as easily as it would quieten one that does not.
   */
  @Test
  public void theApiSpecIsAdvertisedAndServed() throws Exception {
    String index = get("/").body();
    Assertions.assertTrue(index.contains("apiDocs"), "A service with a spec should advertise it: " + index);
    Assertions.assertTrue(index.contains("/swagger-api/swagger.json"),
        "The advertised links should name the spec: " + index);

    HttpResponse<String> spec = get("/swagger-api/swagger.json");
    Assertions.assertEquals(200, spec.statusCode(), "The advertised spec path should serve the document");
    Assertions.assertTrue(spec.body().contains("openapi"),
        "The document served should be an OpenAPI spec");
  }

  @Test
  public void unauthenticatedBioPortalRequestIsRejected() throws Exception {
    // The logged-in assertion runs before any BioPortal call, so this needs no network access
    HttpResponse<String> response = get("/bioportal/ontologies");
    Assertions.assertEquals(401, response.statusCode());
  }

  /**
   * The relation route answers, and answers with the authentication gate.
   *
   * <p>A resource dropped from registration, or a path that stopped matching, is caught here. The
   * check stops at the credential, so it needs no BioPortal.
   */
  @Test
  public void theRelationRouteIsReachableAndGuarded() throws Exception {
    HttpResponse<String> response = get("/bioportal/relations/some-relation-id");
    Assertions.assertEquals(401, response.statusCode());
  }

  /**
   * Integrated retrieve is registered and matches its path.
   *
   * <p>This asserts reachability rather than a status. The route serves anonymous callers, as
   * {@code IntegratedSearchResource} does, and {@code AnonymousBioPortalRoutesTest} asserts what such
   * a caller is answered, against a stub BioPortal. Here an empty set of constraints keeps the request
   * away from BioPortal altogether.
   */
  @Test
  public void theIntegratedRetrieveRouteIsReachable() throws Exception {
    String body = "{\"valueConstraints\":{\"ontologies\":[],\"valueSets\":[],\"classes\":[],\"branches\":[]},"
        + "\"page\":1,\"pageSize\":10}";
    HttpResponse<String> response = post("/bioportal/integrated-retrieve", body);
    Assertions.assertNotEquals(404, response.statusCode(),
        "POST /bioportal/integrated-retrieve did not match a registered route");
    Assertions.assertNotEquals(405, response.statusCode(),
        "POST /bioportal/integrated-retrieve is registered under a different method");
  }

  @Test
  public void exactTermVerificationAcceptsAnAnonymousCallerWithoutClaimingUnconstrainedSuccess() throws Exception {
    HttpResponse<String> response = post("/bioportal/validate-term",
        "{\"termIri\":\"urn:test:term\",\"valueConstraints\":{}}");
    Assertions.assertEquals(200, response.statusCode());
    JsonNode answer = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("notChecked", answer.path("status").asText());
    Assertions.assertEquals("semanticNotChecked", answer.path("code").asText());
    Assertions.assertEquals("urn:test:term", answer.path("iri").asText());
  }

  /** The terminology resource classes Jersey actually registered, less the index resource. */
  private static List<Class<?>> registeredResources() {
    org.glassfish.jersey.server.ResourceConfig resourceConfig =
        SERVER.getEnvironment().jersey().getResourceConfig();
    List<Object> registeredComponents = new ArrayList<>();
    registeredComponents.addAll(resourceConfig.getInstances());
    registeredComponents.addAll(resourceConfig.getSingletons());
    registeredComponents.addAll(resourceConfig.getClasses());
    registeredComponents.addAll(resourceConfig.getResources());
    return RouteSurface.registeredResourceClasses(
            registeredComponents, "org.metadatacenter.cedar.terminology.resources").stream()
        .filter(resourceClass -> !CedarMicroserviceIndexResource.class.isAssignableFrom(resourceClass))
        .toList();
  }

  @Test
  public void runtimeRegistrationInventoryIncludesEveryTerminologyEndpoint() {
    List<Class<?>> registeredResources = registeredResources();

    Assertions.assertTrue(registeredResources.size() >= 11,
        "the runtime-derived inventory should include all registered terminology resources: "
            + registeredResources);
    List<RouteSurface.Endpoint> endpoints = RouteSurface.endpoints(registeredResources);
    Assertions.assertTrue(endpoints.size() >= 40,
        "the runtime-derived inventory should include the complete terminology route surface: "
            + endpoints);
    Assertions.assertEquals(endpoints.size(), endpoints.stream().map(RouteSurface.Endpoint::key).distinct().count(),
        "registered terminology routes must have unique verb/path identities");
  }

  /**
   * The routes that answer an anonymous caller rather than refusing one.
   *
   * <p>The local property and search routes are unauthenticated by design. Five BioPortal routes are
   * anonymous too. The integrated search and the BioPortal search serve CEDAR's embeddable components,
   * which call them from the browser with no credential. The class descendants route was opened for
   * CEDAR's public metadata viewer in 2019. Integrated retrieve has answered anonymous callers since it
   * was written, although the one CEDAR client that calls it sends a key. Exact term verification is
   * also public for the embeddable components, and so are value-constraint expansion and diff and the
   * current-version lookup, which read only the local store. The other class routes and
   * {@code property-search} all assert {@code LoggedIn}.
   *
   * <p>{@code LocalStoreResourceTest} calls the local routes without a credential, and
   * {@code AnonymousBioPortalRoutesTest} sends each of the four BioPortal routes an anonymous request
   * against a stub BioPortal. {@link #theSpecDocumentsACredentialAsOptionalOnExactlyTheseRoutes()}
   * holds the spec to this list.
   */
  private static final java.util.Set<String> UNAUTHENTICATED_ROUTES = java.util.Set.of(
      // Local property reads follow the same public-read contract as local class search.
      "GET /code-systems", "POST /code-systems/resolve",
      "POST /properties/search", "GET /properties", "GET /properties/hierarchy",
      "GET /properties/roots", "GET /properties/versions",
      "POST /search",
      "POST /search/selections",
      "GET /search/hierarchy",
      "POST /resources/describe",
      "POST /resources/description",
      "GET /resources/revision",
      "GET /resources/icons/bioportal.png",
      "POST /bioportal/integrated-search",
      "POST /bioportal/integrated-retrieve",
      "POST /bioportal/validate-term",
      "POST /value-constraints/expand",
      "POST /value-constraints/diff",
      // The current-version lookup reads only the local store and serves fill-time provenance in
      // the embeddable components, which call it with no credential.
      "GET /versions/current",
      "GET /bioportal/search",
      "GET /bioportal/ontologies/{acronym}/classes/{id}/descendants");

  /**
   * Every terminology route that declares an authentication gate stops an anonymous caller at it.
   *
   * <p>The probe reaches only as far as the logged-in assertion, so it needs no BioPortal, and it
   * catches what a refactor breaks: a resource dropped from registration, a path that stopped
   * matching, a verb that changed, or a gate that was lost.
   * {@code findValueSetByValue} went without its gate long enough to be found by an audit rather
   * than by a test, which is the case this probe exists to make impossible.
   *
   * <p>The route list comes from Jersey's own registration, so a resource added to the application
   * is probed without anyone remembering to add it here.
   */
  @Test
  public void everyTerminologyRouteRequiresAuthentication() {
    List<RouteSurface.Endpoint> registered = RouteSurface.endpoints(registeredResources());
    List<String> keys = registered.stream().map(RouteSurface.Endpoint::key).toList();
    Assertions.assertTrue(keys.containsAll(UNAUTHENTICATED_ROUTES),
        "The exclusion list names a route that is no longer registered: " + UNAUTHENTICATED_ROUTES);

    List<RouteSurface.Endpoint> gated = registered.stream()
        .filter(endpoint -> !UNAUTHENTICATED_ROUTES.contains(endpoint.key()))
        // property-search declares @NotEmpty on its query, and bean validation answers 400 before
        // the method body reaches the gate. It is probed with a query below instead.
        .filter(endpoint -> !endpoint.key().equals("GET /bioportal/property-search"))
        .toList();
    Assertions.assertTrue(gated.size() >= 31,
        "the gated terminology surface should be nearly the whole route list: " + gated);
    RouteSurface.assertEveryRouteAnswers("http://localhost:" + SERVER.getLocalPort(), gated, 401);
  }

  /**
   * The property search refuses an anonymous caller once its query passes bean validation.
   *
   * <p>Without {@code q} it answers 400 before the gate is reached, which says nothing about
   * authentication, so the probe above cannot cover it.
   */
  @Test
  public void thePropertySearchRouteIsGuarded() throws Exception {
    HttpResponse<String> response = get("/bioportal/property-search?q=title");
    Assertions.assertEquals(401, response.statusCode());
  }

  /**
   * The spec says a credential is required on every registered route that refuses an anonymous
   * caller, and on no other.
   *
   * <p>The probe above holds the runtime to {@link #UNAUTHENTICATED_ROUTES}; this holds the spec to
   * it. The spec declared {@code api_key} on every route under {@code /bioportal}, including the four
   * that serve anonymous callers, so a client built from it demanded a key those routes never read.
   * An operation requires a credential when every requirement it lists names a scheme. No
   * requirement at all, or an empty one among them, means a caller may send none.
   */
  @Test
  public void theSpecDocumentsACredentialAsOptionalOnExactlyTheseRoutes() throws Exception {
    JsonNode spec;
    try (InputStream input = getClass().getResourceAsStream("/assets/swagger-api/swagger.json")) {
      Assertions.assertNotNull(input, "generated OpenAPI document");
      spec = JsonMapper.STRICT_MAPPER.readTree(input);
    }
    Set<String> registered = new TreeSet<>();
    RouteSurface.endpoints(registeredResources()).forEach(endpoint -> registered.add(endpoint.key()));

    Set<String> documented = new TreeSet<>();
    Set<String> optional = new TreeSet<>();
    spec.path("paths").fields().forEachRemaining(path -> path.getValue().fields().forEachRemaining(operation -> {
      String key = operation.getKey().toUpperCase(Locale.ROOT) + " " + path.getKey();
      documented.add(key);
      JsonNode security = operation.getValue().has("security")
          ? operation.getValue().get("security") : spec.path("security");
      boolean required = security.size() > 0;
      for (JsonNode requirement : security) {
        required &= requirement.size() > 0;
      }
      if (!required && registered.contains(key)) {
        optional.add(key);
      }
    }));

    Assertions.assertTrue(documented.containsAll(registered),
        "every registered route is in the spec; missing: " + difference(registered, documented));
    Assertions.assertEquals(new TreeSet<>(UNAUTHENTICATED_ROUTES), optional);
  }

  private static Set<String> difference(Set<String> from, Set<String> less) {
    Set<String> rest = new TreeSet<>(from);
    rest.removeAll(less);
    return rest;
  }

}
