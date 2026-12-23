package org.metadatacenter.cedar.terminology.resources.bioportal;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.GenericType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Response.Status;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.OntologyClass;
import org.metadatacenter.terms.domainObjects.OntologyVersion;
import org.metadatacenter.terms.domainObjects.VersionTriple;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.domainObjects.VersionDiff;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;
import static org.metadatacenter.cedar.terminology.utils.Constants.BP_CHILDREN;
import static org.metadatacenter.cedar.terminology.utils.Constants.BP_CLASSES;
import static org.metadatacenter.cedar.terminology.utils.Constants.BP_ENDPOINT;
import static org.metadatacenter.cedar.terminology.utils.Constants.BP_ONTOLOGIES;
import static org.metadatacenter.constant.HttpConstants.HTTP_HEADER_AUTHORIZATION;

/**
 * Integration test that the local SQLite backend is served through the real HTTP stack.
 *
 * A synthetic ontology "LOCALTEST" is written to a temporary catalog + snapshot before the app
 * starts, and the local store is enabled for it via system properties (set in the static
 * initializer, which runs before the {@code DropwizardTestSupport} starts the app). The class-children
 * endpoint for a LOCALTEST class must then be answered from the snapshot, not BioPortal.
 *
 * Auth is provided by {@link TestAuthUtil}'s in-memory user service (installed after startup), so
 * this test needs neither Neo4j nor BioPortal — only the CEDAR environment variables that
 * {@link CedarConfig} requires.
 */
@Tag("integration")
public class LocalStoreResourceTest {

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

  private static final String ONT = "LOCALTEST";
  // A non-standard collection name (not one of the historical CEDARVS/NLMVS/CADSR-VS): integrated-search
  // now imposes no collection allow-list, so a value-set constraint on any collection resolves. Serving
  // this proves the cap is gone.
  private static final String VS = "LOCALVS";
  private static final String BASE = "http://localtest/";

  static {
    try {
      Path dir = Files.createTempDirectory("localstore-it");

      Path snapshot = dir.resolve("snap.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(snapshot.toString())) {
        s.initSchema();
        s.addConcept(BASE + "disease", "Disease");
        s.addConcept(BASE + "cancer", "Cancer");
        s.addConcept(BASE + "melanoma", "Melanoma");
        s.addEdge(BASE + "cancer", BASE + "disease", "rdfs:subClassOf");
        s.addEdge(BASE + "melanoma", BASE + "cancer", "rdfs:subClassOf");
        s.materialize();
      }

      // A second, newer version that adds one concept ("infection", a sibling of "cancer" under
      // "disease"). It leaves cancer's children unchanged, so the children test above still holds,
      // while giving the /versions and /versions/diff endpoints real history to report.
      Path snapshot2 = dir.resolve("snap2.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(snapshot2.toString())) {
        s.initSchema();
        s.addConcept(BASE + "disease", "Disease");
        s.addConcept(BASE + "cancer", "Cancer");
        s.addConcept(BASE + "melanoma", "Melanoma");
        s.addConcept(BASE + "infection", "Infection");
        s.properties().write(java.util.List.of(
            new org.metadatacenter.terms.store.SnapshotProperties.Property(BASE + "relatedTo", "object", "related to", false, java.util.List.of(), java.util.List.of()),
            new org.metadatacenter.terms.store.SnapshotProperties.Property(BASE + "hasDisease", "object", "has disease", false, java.util.List.of(), java.util.List.of(BASE + "relatedTo"))));
        s.addEdge(BASE + "cancer", BASE + "disease", "rdfs:subClassOf");
        s.addEdge(BASE + "melanoma", BASE + "cancer", "rdfs:subClassOf");
        s.addEdge(BASE + "infection", BASE + "disease", "rdfs:subClassOf");
        s.materialize();
      }

      Path catalog = dir.resolve("catalog.sqlite");
      try (CatalogStore c = CatalogStore.openFile(catalog.toString())) {
        c.initSchema();
        c.upsertOntology(new CatalogStore.OntologyInfo(ONT, "Local Test", null, "OWL"));
        c.addSnapshot(new CatalogStore.SnapshotInfo("v1", ONT, "1.0", "2025-01-01", "2025-01-01T00:00:00Z",
            "OWL", "subsumption", 3, 2, snapshot.toString(), "v1", "open"));
        c.addSnapshot(new CatalogStore.SnapshotInfo("v2", ONT, "2.0", "2025-06-01", "2025-06-01T00:00:00Z",
            "OWL", "subsumption", 4, 3, snapshot2.toString(), "v2", "open"));
        c.setTag(ONT, CatalogStore.TAG_LATEST, "v2");
        c.upsertOntology(new CatalogStore.OntologyInfo("bioportal-current", "GAZ", "GAZ", null, "OWL"));
        c.addSnapshot(new CatalogStore.SnapshotInfo("gaz-internal", "GAZ", null, null, "2025-06-01T00:00:00Z",
            "OWL", "subsumption", 4, 3, snapshot2.toString(), "gaz-file", "open", "bioportal-current"));
        c.setTag("bioportal-current", "GAZ", CatalogStore.TAG_LATEST, "gaz-internal");
        // Claim the term ID-space so a class/term IRI can be mapped back to its owning ontology (the
        // reverse of the A6 iri derivation). idspace("http://localtest/cancer") is "http://localtest/",
        // so that is LOCALTEST's raw namespace; the iri value itself is only provenance here.
        c.setOntologyIri(ONT, BASE, BASE);

        // A value-set collection, versioned by the same content-hash mechanism. Value-set-collection
        // version resolution gates on the catalog's kind marker, not the ontology serving allowlist.
        // It reuses the ONT snapshot file (the version-current endpoint reads only catalog columns
        // for the triple).
        c.upsertOntology(new CatalogStore.OntologyInfo(VS, "Local Value Sets", null, "SKOS"));
        c.addSnapshot(new CatalogStore.SnapshotInfo("vs1", VS, "2024-05-01", "2024-05-01",
            "2024-05-02T00:00:00Z", "SKOS", "subsumption", 3, 2, snapshot.toString(), "vs1", "open"));
        // A second, newer version of the collection (reusing the v2 snapshot, which adds "infection"
        // under "disease"), left un-tagged so `latest` stays vs1 — it gives a value-set constraint a
        // pinned version distinct from current, so a frozen value-set read can be exercised.
        c.addSnapshot(new CatalogStore.SnapshotInfo("vs2", VS, "2024-11-01", "2024-11-01",
            "2024-11-02T00:00:00Z", "SKOS", "subsumption", 4, 3, snapshot2.toString(), "vs2", "open"));
        c.setTag(VS, CatalogStore.TAG_LATEST, "vs1");
        c.setOntologyKind(VS, CatalogStore.KIND_VALUE_SET_COLLECTION);
      }

      // Override the (empty) cedar-main.yml localStore config for this test. Uses the non-"cedar."
      // property names the app recognizes, set before the app starts so the local store is enabled.
      System.setProperty("terminologyStore.catalogPath", catalog.toString());
      // Serve LOCALTEST and the LOCALVS collection: a value-set collection is in the serving allowlist
      // (as CEDARVS is in production) so its members can be enumerated at populate time.
      System.setProperty("terminologyStore.localOntologies", ONT + "," + VS + ",bioportal-current:GAZ");
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  public static final DropwizardTestSupport<TerminologyServerConfiguration> RULE =
      new DropwizardTestSupport<>(TerminologyServerApplication.class,
          ResourceHelpers.resourceFilePath("test-config.yml"));

  private static ClientBuilder clientBuilder;
  private static String authHeader;
  private static String adminHeader;
  private static String childrenUrlBase;

  @BeforeAll
  public static void setUp() throws Exception {
    RULE.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_TERMINOLOGY);
    CedarConfig cedarConfig = CedarConfig.getInstance(environment);

    // Replace the app's Neo4j-backed user service with an in-memory one (no auth backend needed).
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    adminHeader = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);
    authHeader = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);

    clientBuilder = ClientBuilder.newBuilder();
    childrenUrlBase = "http://localhost:" + RULE.getLocalPort() + "/" + BP_ENDPOINT + "/" + BP_ONTOLOGIES;
  }

  @AfterAll
  public static void tearDown() {
    try {
      RULE.after();
    } finally {
      LocalStoreTestProperties.clear();
    }
  }

  @Test
  public void reportRequiresMonitorAccessAndNeverSerializesStorePaths() {
    String url = "http://127.0.0.1:" + RULE.getLocalPort() + "/terminology-report";
    try (var client = clientBuilder.build()) {
      for (String suffix : List.of("", "/" + ONT)) {
        var target = client.target(url + suffix);
        try (Response denied = target.request().header(HTTP_HEADER_AUTHORIZATION, authHeader).get()) {
          Assertions.assertEquals(403, denied.getStatus());
        }
        try (Response response = target.request().header(HTTP_HEADER_AUTHORIZATION, adminHeader).get()) {
          Assertions.assertEquals(200, response.getStatus());
          var tree = response.readEntity(JsonNode.class);
          Assertions.assertFalse(tree.toString().contains(".sqlite"));
          if (suffix.isEmpty()) {
            Assertions.assertFalse(tree.path("indexAvailable").asBoolean(true));
            var source = tree.path("sources").get(0);
            Assertions.assertEquals(ONT, source.path("acronym").asText());
            Assertions.assertFalse(source.has("lastSuccess"), "unknown dates are omitted");
            Assertions.assertFalse(source.has("terms"), "no index is different from zero terms");
            Assertions.assertEquals(2, source.path("releases").asInt());
            Assertions.assertTrue(source.path("bytes").asLong() > 0);
            Assertions.assertTrue(source.path("browse").asBoolean());
            Assertions.assertEquals("value_set_collection", tree.path("sources").get(1).path("kind").asText());
          } else {
            Assertions.assertEquals("v2", tree.path("snapshots").get(0).path("versionId").asText());
            Assertions.assertEquals(2, tree.path("snapshots").size());
          }
        }
      }
      try (Response response = client.target(url + "/absent").request().header(HTTP_HEADER_AUTHORIZATION, adminHeader).get()) {
        Assertions.assertEquals(404, response.getStatus());
      }
    }
  }

  @Test
  public void missingBranchIsNotASuccessfulEmptyConstraint() throws Exception {
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    for (String root : List.of("missing", "melanoma")) {
      for (String route : List.of("integrated-search", "integrated-retrieve")) {
        var vc = mapper.createObjectNode();
        for (String key : List.of("ontologies", "classes", "valueSets")) vc.putArray(key);
        vc.putArray("branches").addObject().put("acronym", ONT).put("source", ONT)
            .put("uri", BASE + root).put("version", "v2");
        var body = mapper.createObjectNode().put("limit", 10);
        body.set("valueConstraints", vc);
        if (route.equals("integrated-search")) body.put("inputText", "");
        try (var client = clientBuilder.build(); Response response = client.target(
            "http://127.0.0.1:" + RULE.getLocalPort() + "/bioportal/" + route).request()
            .header(HTTP_HEADER_AUTHORIZATION, authHeader).post(Entity.json(body))) {
          var result = response.readEntity(JsonNode.class);
          Assertions.assertEquals(root.equals("missing") ? 404 : 200, response.getStatus(), result.toString());
          if (root.equals("missing")) Assertions.assertTrue(result.path("message").asText().contains("constraint root"));
          // A branch without an operator is is-a, so a leaf's branch is the leaf alone.
          else Assertions.assertEquals(1, result.path("totalCount").asInt());
        }
      }
    }
  }

  @Test
  public void classLookupDistinguishesPresentAndMissingEncodedIris() {
    for (String term : List.of("cancer", "missing#term/with?query=value")) {
      String iri = BASE + term;
      String url = childrenUrlBase + "/" + ONT + "/classes/" + URLEncoder.encode(iri, StandardCharsets.UTF_8);
      try (var client = clientBuilder.build(); Response response = client.target(url).request()
          .header(HTTP_HEADER_AUTHORIZATION, authHeader).get()) {
        JsonNode body = response.readEntity(JsonNode.class);
        if (term.equals("cancer")) {
          Assertions.assertEquals(200, response.getStatus(), body.toString());
          Assertions.assertEquals(iri, body.path("@id").asText());
          Assertions.assertEquals("Cancer", body.path("prefLabel").asText());
        } else {
          Assertions.assertEquals(404, response.getStatus(), body.toString());
          Assertions.assertEquals("NOT_FOUND", body.path("status").asText());
          Assertions.assertEquals(404, body.path("statusCode").asInt());
          Assertions.assertEquals("resourceNotFound", body.path("errorKey").asText());
          Assertions.assertFalse(body.path("message").asText().isBlank());
          Assertions.assertFalse(body.has("exception"));
        }
      }
    }
  }

  @Test
  public void childrenServedFromLocalStore() {
    String classId = BASE + "cancer";
    String encoded = URLEncoder.encode(classId, StandardCharsets.UTF_8);
    String url = childrenUrlBase + "/" + ONT + "/" + BP_CLASSES + "/" + encoded + "/" + BP_CHILDREN;

    Response response = clientBuilder.build().target(url).request()
        .header(HTTP_HEADER_AUTHORIZATION, authHeader).get();

    Assertions.assertEquals(Status.OK.getStatusCode(), response.getStatus());
    PagedResults<OntologyClass> children = response.readEntity(new GenericType<PagedResults<OntologyClass>>() {
    });
    response.close();

    // "melanoma" is the only child of "cancer" in the local snapshot; served without BioPortal.
    Assertions.assertEquals(Integer.valueOf(1), children.getTotalCount());
    OntologyClass child = children.getCollection().get(0);
    Assertions.assertEquals(BASE + "melanoma", child.getLdId());
    Assertions.assertEquals("Melanoma", child.getPrefLabel());
  }

  @Test
  public void versionsServedFromLocalStore() {
    String url = childrenUrlBase + "/" + ONT + "/versions";
    Response response = clientBuilder.build().target(url).request()
        .header(HTTP_HEADER_AUTHORIZATION, authHeader).get();

    Assertions.assertEquals(Status.OK.getStatusCode(), response.getStatus());
    List<OntologyVersion> versions = response.readEntity(new GenericType<List<OntologyVersion>>() {});
    response.close();

    // Both ingested versions are reported, keyed by content-hash id.
    Assertions.assertEquals(Set.of("v1", "v2"),
        versions.stream().map(OntologyVersion::versionId).collect(Collectors.toSet()));
    // Exactly one is the current version, and it is v2 (the tagged latest).
    List<OntologyVersion> latest = versions.stream().filter(OntologyVersion::latest).collect(Collectors.toList());
    Assertions.assertEquals(1, latest.size());
    Assertions.assertEquals("v2", latest.get(0).versionId());
    // Each entry carries the full triple: effectiveDate (the release day) alongside the id and the
    // declared version. v2 released 2025-06-01.
    Assertions.assertEquals("2025-06-01", latest.get(0).effectiveDate());
    Assertions.assertEquals("2.0", latest.get(0).version());
  }

  @Test
  public void currentVersionRequiresExactlyOneSelectorAndAllowsAnonymous() {
    String base = "http://localhost:" + RULE.getLocalPort();
    for (String query : List.of("", "?source_acronym=", "?source_acronym=" + ONT + "&collection=" + VS,
        "?term_iri=%20", "?sourceAcronym=" + ONT, "?source_acronym=" + ONT + "&term_iri=",
        "?source_acronym=%20&term_iri=" + BASE + "cancer", "?term_iri=" + BASE + "cancer&collection=" + VS,
        "?source_acronym=" + ONT + "&term_iri=" + BASE + "cancer&collection=" + VS)) {
      try (Response response = clientBuilder.build().target(base + "/versions/current" + query).request()
          .header(HTTP_HEADER_AUTHORIZATION, authHeader).get()) {
        Assertions.assertEquals(400, response.getStatus(), query);
      }
    }
    try (Response response = clientBuilder.build().target(base + "/versions/current?source_acronym=" + ONT)
        .request().get()) {
      Assertions.assertEquals(200, response.getStatus());
      VersionTriple triple = response.readEntity(VersionTriple.class);
      Assertions.assertEquals("v2", triple.id());
    }
    for (String path : List.of("/bioportal/ontologies/" + ONT + "/versions/current",
        "/bioportal/classes/version-current?term_iri=x", "/bioportal/vs-collections/version-current?collection=" + VS)) {
      try (Response response = clientBuilder.build().target(base + path).request()
          .header(HTTP_HEADER_AUTHORIZATION, authHeader).get()) {
        Assertions.assertEquals(404, response.getStatus(), path);
      }
    }
  }

  @Test
  public void currentVersionTripleServedFromLocalStore() {
    String url = "http://localhost:" + RULE.getLocalPort() + "/versions/current?source_acronym=" + ONT;
    Response response = clientBuilder.build().target(url).request()
        .header(HTTP_HEADER_AUTHORIZATION, authHeader).get();

    Assertions.assertEquals(Status.OK.getStatusCode(), response.getStatus());
    VersionTriple triple = response.readEntity(VersionTriple.class);
    response.close();

    // The current snapshot is the tagged latest (v2): its content-hash id, release day, and label.
    Assertions.assertEquals("v2", triple.id());
    Assertions.assertEquals("2025-06-01", triple.effectiveDate());
    Assertions.assertEquals("2.0", triple.declaredVersion());
  }

  @Test
  public void valueSetCollectionCurrentVersionServedFromLocalStore() {
    String url = "http://localhost:" + RULE.getLocalPort() + "/versions/current?collection=" + VS;
    Response response = clientBuilder.build().target(url).request()
        .header(HTTP_HEADER_AUTHORIZATION, authHeader).get();

    Assertions.assertEquals(Status.OK.getStatusCode(), response.getStatus());
    VersionTriple triple = response.readEntity(VersionTriple.class);
    response.close();

    // The collection's current snapshot triple, resolved via its value-set-collection kind marker
    // in the catalog.
    Assertions.assertEquals("vs1", triple.id());
    Assertions.assertEquals("2024-05-01", triple.effectiveDate());
  }

  @Test
  public void valueSetCollectionCurrentVersionIs404ForAnOntologyOrUnknown() {
    // An ordinary ontology acronym is not a value-set collection (the kind guard), and an unknown one
    // is not served — both 404, so a value-set constraint pointing at neither is left unpinned.
    for (String collection : new String[]{ONT, "NOPE"}) {
      String url = "http://localhost:" + RULE.getLocalPort() + "/versions/current?collection=" + collection;
      Response response = clientBuilder.build().target(url).request()
          .header(HTTP_HEADER_AUTHORIZATION, authHeader).get();
      response.close();
      Assertions.assertEquals(Status.NOT_FOUND.getStatusCode(), response.getStatus(),
          "collection=" + collection + " must not resolve");
    }
  }

  @Test
  public void classCurrentVersionServedForLocalConceptIri() {
    // A caller holding a term IRI but no source. The IRI's namespace is mapped back to LOCALTEST, whose
    // current triple (v2) is returned. This is the only endpoint that resolves an ontology from a bare
    // term IRI. Publication names the selected source as well.
    String url = "http://localhost:" + RULE.getLocalPort() + "/versions/current?term_iri="
        + URLEncoder.encode(BASE + "melanoma", StandardCharsets.UTF_8);
    Response response = clientBuilder.build().target(url).request()
        .header(HTTP_HEADER_AUTHORIZATION, authHeader).get();

    Assertions.assertEquals(Status.OK.getStatusCode(), response.getStatus());
    VersionTriple triple = response.readEntity(VersionTriple.class);
    response.close();

    Assertions.assertEquals("v2", triple.id());
    Assertions.assertEquals("2025-06-01", triple.effectiveDate());
    Assertions.assertEquals("2.0", triple.declaredVersion());
  }

  @Test
  public void classCurrentVersionIs404ForAnUnservedNamespace() {
    // A term whose namespace maps to no locally served ontology cannot be pinned — 404, so a class
    // constraint pointing outside the local store is left unpinned rather than mis-resolved.
    String url = "http://localhost:" + RULE.getLocalPort() + "/versions/current?term_iri="
        + URLEncoder.encode("http://elsewhere.example/nope", StandardCharsets.UTF_8);
    Response response = clientBuilder.build().target(url).request()
        .header(HTTP_HEADER_AUTHORIZATION, authHeader).get();
    response.close();
    Assertions.assertEquals(Status.NOT_FOUND.getStatusCode(), response.getStatus());
  }

  @Test
  public void aNamedSourceResolvesATermOnlyWhenItsCurrentVersionHoldsIt() {
    // LOCALTEST owns the namespace of every term here. LOCALVS's current version holds "melanoma" too, and
    // its unpromoted version alone holds "infection".
    String base = "http://localhost:" + RULE.getLocalPort() + "/versions/current?source_acronym=";
    Map<String, String> versions = Map.of(
        ONT + "&term_iri=" + BASE + "melanoma", "v2",
        ONT + "&source_system=BioPortal&term_iri=" + BASE + "infection", "v2",
        VS + "&term_iri=" + BASE + "melanoma", "vs1");
    versions.forEach((query, version) -> {
      try (var client = clientBuilder.build(); Response response = client.target(base + query).request().get()) {
        Assertions.assertEquals(200, response.getStatus(), query);
        Assertions.assertEquals(version, response.readEntity(VersionTriple.class).id(), query);
      }
    });
    for (String query : List.of(VS + "&term_iri=" + BASE + "infection", "NOPE&term_iri=" + BASE + "melanoma",
        ONT + "&source_system=agroportal&term_iri=" + BASE + "melanoma")) {
      try (var client = clientBuilder.build(); Response response = client.target(base + query).request().get()) {
        Assertions.assertEquals(404, response.getStatus(), query);
      }
    }
  }

  @Test
  public void integratedSearchResolvesAPinByDeclaredVersion() {
    // The pin is the self-declared label ("1.0"/"2.0"), not the content-hash id ("v1"/"v2") that
    // integratedSearchHonoursPinnedVersionOverHttp uses — the declared-version branch of the resolver
    // reached over HTTP. This is exactly the shape a frozen template carries. v1 has 3 concepts, v2 4.
    Assertions.assertEquals(3, integratedSearchOntologyConceptCount(",\"version\":\"1.0\""));
    Assertions.assertEquals(4, integratedSearchOntologyConceptCount(",\"version\":\"2.0\""));
  }

  @Test
  public void integratedSearchResolvesAPinByAsOfDate() {
    // A date pin serves the newest snapshot released on or before it (as-of-date resolution). v1
    // released 2025-01-01, v2 2025-06-01: a 2025-03-01 pin lands on v1 (3 concepts), a later date on
    // v2 (4). (A date before either resolves to empty and fails loud as an unavailable explicit pin;
    // that boundary is covered by the store-layer unit tests.)
    Assertions.assertEquals(3, integratedSearchOntologyConceptCount(",\"version\":\"2025-03-01\""));
    Assertions.assertEquals(4, integratedSearchOntologyConceptCount(",\"version\":\"2025-09-01\""));
  }

  @Test
  public void versionDiffServedFromLocalStore() {
    String url = childrenUrlBase + "/" + ONT + "/versions/diff?from_version=v1&to_version=v2";
    Response response = clientBuilder.build().target(url).request()
        .header(HTTP_HEADER_AUTHORIZATION, authHeader).get();

    Assertions.assertEquals(Status.OK.getStatusCode(), response.getStatus());
    VersionDiff diff = response.readEntity(VersionDiff.class);
    response.close();

    // v2 added exactly one concept ("infection") and one subsumption edge; nothing was removed.
    Assertions.assertEquals(3, diff.conceptsBefore());
    Assertions.assertEquals(4, diff.conceptsAfter());
    Assertions.assertEquals(1, diff.conceptsAdded());
    Assertions.assertEquals(0, diff.conceptsRemoved());
    Assertions.assertEquals(1, diff.edgesAdded());
    Assertions.assertTrue(diff.sampleAddedConcepts().contains(BASE + "infection"),
        "the added concept IRI is sampled in the diff");
  }

  @Test
  public void versionDiffForUnknownVersionIs404() {
    String url = childrenUrlBase + "/" + ONT + "/versions/diff?from_version=v1&to_version=nope";
    Response response = clientBuilder.build().target(url).request()
        .header(HTTP_HEADER_AUTHORIZATION, authHeader).get();
    response.close();
    Assertions.assertEquals(Status.NOT_FOUND.getStatusCode(), response.getStatus());
  }

  /**
   * from and to became from_version and to_version. A request that still sends an old name is refused
   * rather than answered as though it had sent no version, and so is one that leaves a version out.
   * Each refusal names the parameter at fault.
   */
  @Test
  public void versionDiffRefusesTheOldNamesAndAMissingVersion() throws Exception {
    Map<String, Set<String>> refusals = Map.of(
        "from=v1&to=v2", Set.of("from"),
        "from_version=v1&to_version=v2&to=v2", Set.of("to"),
        "to_version=v2", Set.of("from_version"),
        "from_version=v1", Set.of("to_version"));
    for (var refusal : refusals.entrySet()) {
      String url = childrenUrlBase + "/" + ONT + "/versions/diff?" + refusal.getKey();
      Response response = clientBuilder.build().target(url).request()
          .header(HTTP_HEADER_AUTHORIZATION, authHeader).get();
      String body = response.readEntity(String.class);
      response.close();
      Assertions.assertEquals(Status.BAD_REQUEST.getStatusCode(), response.getStatus(), refusal.getKey() + ": " + body);
      Set<String> named = new java.util.HashSet<>();
      new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).path("parameters").fieldNames()
          .forEachRemaining(named::add);
      Assertions.assertEquals(refusal.getValue(), named, refusal.getKey() + ": " + body);
    }
  }

  /**
   * Serve-at-version through the real integrated-search HTTP endpoint, JSON body included. The
   * ontology constraint's optional {@code version} is a plain field with a getter but no setter, so
   * this is the test that proves Jackson does not silently drop it on the way in — the feature is
   * only meaningful if a pinned version actually reaches the store. Enumerating LOCALTEST (empty
   * input text) returns its 3 concepts pinned to v1 and its 4 at latest (v2, which added "infection").
   * Service-level tests construct the constraint in Java and so cannot catch a deserialization gap.
   */
  @Test
  public void integratedSearchHonoursPinnedVersionOverHttp() {
    Assertions.assertEquals(3, integratedSearchOntologyConceptCount(",\"version\":{\"id\":\"v1\","
        + "\"effectiveDate\":\"2025-01-01\",\"declaredVersion\":\"1.0\"}"));
    Assertions.assertEquals(4, integratedSearchOntologyConceptCount("")); // no version -> latest (v2)
  }

  @Test
  public void integratedSearchHonoursPinnedVersionForABranch() {
    // A branch (a class + its descendants) served at a pinned version. The "disease" branch spans the
    // whole tree; v2 adds "infection" under "disease", so latest carries exactly one more concept than
    // v1. Pinning v1 must serve the smaller v1 subtree, proving the pin reaches the branch read path.
    int pinnedV1 = integratedSearchCount("{\"ontologies\":[],\"branches\":[{\"acronym\":\"" + ONT
        + "\",\"uri\":\"" + BASE + "disease\",\"version\":{\"id\":\"v1\"}}],"
        + "\"valueSets\":[],\"classes\":[]}");
    int latest = integratedSearchCount("{\"ontologies\":[],\"branches\":[{\"acronym\":\"" + ONT
        + "\",\"uri\":\"" + BASE + "disease\"}],\"valueSets\":[],\"classes\":[]}");
    Assertions.assertTrue(pinnedV1 >= 2, "v1 branch is non-empty");
    Assertions.assertEquals(pinnedV1 + 1, latest, "v2 adds exactly one concept to the disease branch");
  }

  @Test
  public void integratedSearchHonoursPinnedVersionForAValueSet() {
    // A value set's members are the children of its root class in the collection snapshot. Under
    // "disease": 1 child (cancer) in vs1, 2 (cancer, infection) in vs2. Pinning each serves that version.
    Assertions.assertEquals(1, integratedSearchCount("{\"ontologies\":[],\"branches\":[],\"valueSets\":[{"
        + "\"vsCollection\":\"" + VS + "\",\"uri\":\"" + BASE
        + "disease\",\"version\":{\"id\":\"vs1\"}}],\"classes\":[]}"));
    Assertions.assertEquals(2, integratedSearchCount("{\"ontologies\":[],\"branches\":[],\"valueSets\":[{"
        + "\"vsCollection\":\"" + VS + "\",\"uri\":\"" + BASE
        + "disease\",\"version\":{\"id\":\"vs2\"}}],\"classes\":[]}"));
  }

  @Test
  public void integratedSearchToleratesTheFrozenSpecFieldsOnAClassConstraint() {
    // A frozen template carries iri / sourceSystem / version on a class entry too. An enumerated class
    // is self-describing (uri + prefLabel used as-is), so those fields are not consumed — but the
    // request must still deserialize and return the class rather than 400 on the extra fields.
    int count = integratedSearchCount("{\"ontologies\":[],\"branches\":[],\"valueSets\":[],\"classes\":[{"
        + "\"uri\":\"" + BASE + "cancer\",\"prefLabel\":\"Cancer\",\"type\":\"OntologyClass\","
        + "\"source\":\"" + ONT + "\",\"iri\":\"" + BASE + "cancer\",\"sourceSystem\":\"bioportal\","
        + "\"version\":{\"id\":\"v1\",\"effectiveDate\":\"2025-01-01\",\"declaredVersion\":\"1.0\"}}]}");
    Assertions.assertEquals(1, count);
  }

  /**
   * A hit read from a local snapshot records, over the real HTTP stack, its system, its vocabulary's canonical IRI
   * and the release that answered, after every older key and with a term that has no notation still carrying a
   * null one.
   */
  @Test
  public void integratedHitsRecordTheirSourceAndTheReleaseThatAnswered() {
    String ontology = "{\"ontologies\":[{\"acronym\":\"" + ONT + "\"%s}],\"branches\":[],\"valueSets\":[],"
        + "\"classes\":[]}";
    JsonNode latest = integratedHit("integrated-search", ontology.formatted(""), BASE + "melanoma");
    List<String> keys = new java.util.ArrayList<>();
    latest.fieldNames().forEachRemaining(keys::add);
    Assertions.assertEquals(List.of("id", "@id", "@type", "type", "prefLabel", "notation", "definition", "source",
        "sourceSystem", "matchType", "matchedSynonyms", "sourceIri", "version"), keys);
    Assertions.assertTrue(latest.get("notation").isNull());
    Assertions.assertEquals("bioportal", latest.get("sourceSystem").asText());
    Assertions.assertEquals(BASE, latest.get("sourceIri").asText());
    Assertions.assertEquals(tree("{\"id\":\"v2\",\"effectiveDate\":\"2025-06-01\",\"declaredVersion\":\"2.0\"}"),
        latest.get("version"));

    JsonNode pinned = integratedHit("integrated-search", ontology.formatted(",\"version\":{\"id\":\"v1\"}"),
        BASE + "melanoma");
    Assertions.assertEquals(tree("{\"id\":\"v1\",\"effectiveDate\":\"2025-01-01\",\"declaredVersion\":\"1.0\"}"),
        pinned.get("version"));

    JsonNode retrieved = integratedHit("integrated-retrieve", ontology.formatted(",\"version\":\"v1\""),
        BASE + "melanoma");
    Assertions.assertEquals("v1", retrieved.at("/version/id").asText());

    // The collection records no canonical IRI, so the hit carries none.
    JsonNode member = integratedHit("integrated-search", "{\"ontologies\":[],\"branches\":[],\"valueSets\":[{"
        + "\"vsCollection\":\"" + VS + "\",\"uri\":\"" + BASE + "disease\",\"version\":{\"id\":\"vs2\"}}],"
        + "\"classes\":[]}", BASE + "infection");
    Assertions.assertFalse(member.has("sourceIri"), member.toString());
    Assertions.assertEquals(tree("{\"id\":\"vs2\",\"effectiveDate\":\"2024-11-01\","
        + "\"declaredVersion\":\"2024-11-01\"}"), member.get("version"));
  }

  /** The hit for one term from an integrated route, as raw JSON. */
  private static JsonNode integratedHit(String route, String valueConstraintsJson, String iri) {
    String url = "http://localhost:" + RULE.getLocalPort() + "/" + BP_ENDPOINT + "/" + route;
    String body = "{\"valueConstraints\":" + valueConstraintsJson + ",\"limit\":50}";
    try (Response response = clientBuilder.build().target(url).request().post(Entity.json(body))) {
      Assertions.assertEquals(Status.OK.getStatusCode(), response.getStatus());
      JsonNode collection = response.readEntity(JsonNode.class).get("collection");
      for (JsonNode hit : collection) {
        if (iri.equals(hit.path("@id").asText())) {
          return hit;
        }
      }
      throw new AssertionError(iri + " not in " + collection);
    }
  }

  private static JsonNode tree(String json) {
    try {
      return org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER.readTree(json);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  /** POST integrated-search with an explicit valueConstraints object (inner JSON) and return the total. */
  private static int integratedSearchCount(String valueConstraintsJson) {
    String url = "http://localhost:" + RULE.getLocalPort() + "/" + BP_ENDPOINT + "/integrated-search";
    String body = "{\"valueConstraints\":" + valueConstraintsJson
        + ",\"inputText\":\"\",\"limit\":50}";
    Response response = clientBuilder.build().target(url).request().post(Entity.json(body));
    Assertions.assertEquals(Status.OK.getStatusCode(), response.getStatus());
    PagedResults<SearchResult> results = response.readEntity(new GenericType<PagedResults<SearchResult>>() {});
    response.close();
    return requireNonNull(results.getTotalCount());
  }

  /** POST integrated-search enumerating one ontology constraint (empty input text) and return its
   *  total result count. {@code versionSuffix} is either {@code ""} or {@code ,"version":"..."}. */
  private static int integratedSearchOntologyConceptCount(String versionSuffix) {
    String url = "http://localhost:" + RULE.getLocalPort() + "/" + BP_ENDPOINT + "/integrated-search";
    String body = "{\"valueConstraints\":{"
        + "\"ontologies\":[{\"acronym\":\"" + ONT + "\"" + versionSuffix + "}],"
        + "\"branches\":[],\"valueSets\":[],\"classes\":[]},\"inputText\":\"\","
        + "\"limit\":50}";
    Response response = clientBuilder.build().target(url).request().post(Entity.json(body));
    Assertions.assertEquals(Status.OK.getStatusCode(), response.getStatus());
    PagedResults<SearchResult> results =
        response.readEntity(new GenericType<PagedResults<SearchResult>>() {});
    response.close();
    return requireNonNull(results.getTotalCount());
  }

  /* ------------------------------------------------------------------------------------------------
   * POST /search — version-aware search, at its own root path rather than under /bioportal.
   *
   * These exercise the wiring and the JSON contract over the real HTTP stack; what the service does
   * with a snapshot is covered by VersionAwareSearchServiceTest in the core module.
   * --------------------------------------------------------------------------------------------- */

  private static JsonNode postSearch(String body, Status expected) {
    String url = "http://localhost:" + RULE.getLocalPort() + "/search";
    // No Authorization header: this endpoint is unauthenticated, like integrated-search.
    Response response = clientBuilder.build().target(url).request().post(Entity.json(body));
    Assertions.assertEquals(expected.getStatusCode(), response.getStatus());
    JsonNode json = response.readEntity(JsonNode.class);
    response.close();
    return json;
  }

  @Test
  public void propertiesUseTheSameOntologyVersionThroughRealHttp() {
    String root = "http://localhost:" + RULE.getLocalPort() + "/properties";
    try (Response response = clientBuilder.build().target(root + "/search").request().post(Entity.json(
        "{\"query\":\"disease\",\"sources\":[{\"sourceAcronym\":\"LOCALTEST\",\"versionId\":\"v2\"}]}"))) {
      Assertions.assertEquals(200, response.getStatus());
      JsonNode json = response.readEntity(JsonNode.class);
      Assertions.assertEquals(1, json.get("totalCount").asInt());
      Assertions.assertEquals("v2", json.get("items").get(0).get("versionId").asText());
    }
    try (Response response = clientBuilder.build().target(root + "/hierarchy")
        .queryParam("source_acronym", ONT).queryParam("version_id", "v2")
        .queryParam("property_iri", BASE + "hasDisease").queryParam("kind", "object").request().get()) {
      Assertions.assertEquals(200, response.getStatus());
      JsonNode json = response.readEntity(JsonNode.class);
      Assertions.assertEquals(BASE + "relatedTo", json.get("ancestors").get(0).get("iri").asText());
      Assertions.assertEquals("v2", json.get("selected").get("versionId").asText());
    }
    try (Response response = clientBuilder.build().target(root)
        .queryParam("source_acronym", ONT).queryParam("version_id", "v1")
        .queryParam("property_iri", BASE + "hasDisease").queryParam("kind", "object").request().get()) {
      Assertions.assertEquals(503, response.getStatus(), "Legacy snapshot must not pretend its properties were extracted");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "property failure {0}")
  @org.junit.jupiter.params.provider.CsvSource({"400,LOCALTEST,v2,''", "404,UNKNOWN,v2,x", "503,LOCALTEST,v1,x"})
  public void propertyFailuresUseTheNativeErrorEnvelope(int status, String acronym, String version, String iri) {
    try (Response response = clientBuilder.build().target("http://127.0.0.1:" + RULE.getLocalPort() + "/properties")
        .queryParam("source_acronym",acronym).queryParam("version_id",version)
        .queryParam("property_iri",iri).queryParam("kind","object").request().get()) {
      Assertions.assertEquals(status,response.getStatus());
      JsonNode error = response.readEntity(JsonNode.class);
      Assertions.assertEquals(status,error.path("statusCode").asInt(),error.toString());
      Assertions.assertTrue(error.has("errorKey"));
      Assertions.assertTrue(error.path("parameters").isObject());
      Assertions.assertFalse(error.path("message").asText().isBlank());
    }
  }

  /**
   * A property hierarchy or roots page holds at most the store's 500, and the route refuses a larger
   * limit itself, with a message naming the range.
   */
  @org.junit.jupiter.params.ParameterizedTest(name = "{0} with limit {1}")
  @org.junit.jupiter.params.provider.CsvSource({"hierarchy,500,200", "hierarchy,501,400",
      "roots,500,200", "roots,501,400"})
  public void aPropertyPageIsBoundedByTheStorePageSize(String route, int limit, int status) {
    jakarta.ws.rs.client.WebTarget target = clientBuilder.build()
        .target("http://localhost:" + RULE.getLocalPort() + "/properties/" + route)
        .queryParam("source_acronym", ONT).queryParam("version_id", "v2").queryParam("kind", "object")
        .queryParam("limit", limit);
    if (route.equals("hierarchy")) {
      target = target.queryParam("property_iri", BASE + "relatedTo");
    }
    try (Response response = target.request().get()) {
      JsonNode body = response.readEntity(JsonNode.class);
      Assertions.assertEquals(status, response.getStatus(), body.toString());
      if (status == 200) {
        Assertions.assertEquals(limit, body.path("request").path("limit").asInt(), body.toString());
        Assertions.assertEquals(1, (route.equals("hierarchy") ? body.path("children") : body.path("items")).size(),
            body.toString());
      } else {
        Assertions.assertEquals("limit must be 1–500 and offset must not be negative", body.path("message").asText(),
            body.toString());
      }
    }
  }

  /** A property hierarchy or roots request carrying a page-number parameter is refused. */
  @org.junit.jupiter.params.ParameterizedTest(name = "{0} with {1}")
  @org.junit.jupiter.params.provider.CsvSource({"hierarchy,page", "hierarchy,pageSize", "hierarchy,page_size",
      "roots,page", "roots,pageSize", "roots,page_size"})
  public void aPropertyPageRefusesAPageNumber(String route, String parameter) {
    jakarta.ws.rs.client.WebTarget target = clientBuilder.build()
        .target("http://localhost:" + RULE.getLocalPort() + "/properties/" + route)
        .queryParam("source_acronym", ONT).queryParam("version_id", "v2").queryParam("kind", "object")
        .queryParam(parameter, 1);
    if (route.equals("hierarchy")) {
      target = target.queryParam("property_iri", BASE + "relatedTo");
    }
    try (Response response = target.request().get()) {
      JsonNode body = response.readEntity(JsonNode.class);
      Assertions.assertEquals(400, response.getStatus(), body.toString());
      String message = body.path("message").asText();
      Assertions.assertTrue(message.contains("limit") && message.contains("offset"), message);
    }
  }

  /**
   * A property search defaults to 100, serves 500 and refuses 501, refuses page-number fields
   * (including page 1 with pageSize), and answers without the page-number fields.
   */
  @Test
  public void aPropertySearchPagesByLimitAndOffsetAlone() {
    String url = "http://localhost:" + RULE.getLocalPort() + "/properties/search";
    String body = "{\"query\":\"disease\",\"sources\":[{\"sourceAcronym\":\"LOCALTEST\",\"versionId\":\"v2\"}]";
    java.util.function.Function<String, Response> post =
        extra -> clientBuilder.build().target(url).request().post(Entity.json(body + extra + "}"));
    try (Response response = post.apply("")) {
      JsonNode json = response.readEntity(JsonNode.class);
      Assertions.assertEquals(200, response.getStatus(), json.toString());
      Assertions.assertEquals(100, json.path("request").path("limit").asInt(), json.toString());
      Assertions.assertEquals(0, json.path("currentOffset").asInt(), json.toString());
      for (String dropped : List.of("total", "page", "pageSize")) {
        Assertions.assertFalse(json.has(dropped), dropped + " in " + json);
      }
    }
    try (Response response = post.apply(",\"page\":1,\"pageSize\":50")) {
      Assertions.assertEquals(400, response.getStatus());
    }
    try (Response response = post.apply(",\"limit\":500")) {
      Assertions.assertEquals(200, response.getStatus());
    }
    try (Response response = post.apply(",\"limit\":501")) {
      Assertions.assertEquals(400, response.getStatus());
    }
    try (Response response = post.apply(",\"page\":2")) {
      Assertions.assertEquals(400, response.getStatus());
    }
  }

  @Test
  public void versionAwareSearchIsServedFromTheLocalStore() {
    JsonNode json = postSearch("{\"query\":\"melanoma\",\"types\":[\"class\"],"
        + "\"sources\":[{\"sourceAcronym\":\"" + ONT + "\"}]}", Status.OK);

    JsonNode classes = json.get("results").get("class");
    Assertions.assertEquals(1, classes.get("totalCount").asInt());
    JsonNode hit = classes.get("collection").get(0);
    Assertions.assertEquals("class", hit.get("type").asText());
    Assertions.assertEquals(BASE + "melanoma", hit.get("termIri").asText());
    Assertions.assertEquals("Melanoma", hit.get("termLabel").asText());
    // The addressing pair is on the hit; everything else about the source is in the envelope.
    Assertions.assertEquals("bioportal", hit.get("sourceSystem").asText());
    Assertions.assertEquals(ONT, hit.get("sourceAcronym").asText());
    Assertions.assertFalse(hit.has("sourceIri"));

    JsonNode source = json.get("sources").get(0);
    Assertions.assertEquals("local", source.get("served").asText());
    Assertions.assertTrue(source.get("pinnable").asBoolean());
    Assertions.assertEquals("v2", source.get("version").get("id").asText(), "latest, with no pin asked for");
  }

  @Test
  public void versionAwareSearchHonoursAPin() {
    // v2 adds "infection"; v1 predates it. Searching latest while pinned to v1 is exactly the bug
    // this endpoint exists to prevent, so the pinned search must not see it.
    JsonNode latest = postSearch("{\"query\":\"infection\",\"types\":[\"class\"],"
        + "\"sources\":[{\"sourceAcronym\":\"" + ONT + "\"}]}", Status.OK);
    Assertions.assertEquals(1, latest.get("results").get("class").get("totalCount").asInt());

    JsonNode pinned = postSearch("{\"query\":\"infection\",\"types\":[\"class\"],"
        + "\"sources\":[{\"sourceAcronym\":\"" + ONT + "\",\"version\":{\"id\":\"v1\"}}]}", Status.OK);
    Assertions.assertEquals(0, pinned.get("results").get("class").get("totalCount").asInt());
    Assertions.assertEquals("v1", pinned.get("sources").get(0).get("version").get("id").asText());
  }

  @Test
  public void versionAwareSearchAcceptsLatestAsAVersion() {
    JsonNode json = postSearch("{\"query\":\"infection\",\"types\":[\"class\"],"
        + "\"sources\":[{\"sourceAcronym\":\"" + ONT + "\",\"version\":\"latest\"}]}", Status.OK);
    Assertions.assertEquals(1, json.get("results").get("class").get("totalCount").asInt(),
        "\"latest\" is the constraint spec's spelling of unpinned");
  }

  @Test
  public void versionAwareSearchReportsASourceItCouldNotSearch() {
    JsonNode json = postSearch("{\"query\":\"melanoma\",\"types\":[\"class\"],"
        + "\"sources\":[{\"sourceAcronym\":\"" + ONT + "\"},"
        + "{\"sourceSystem\":\"agroportal\",\"sourceAcronym\":\"NOSUCH\"}]}", Status.OK);

    JsonNode absent = json.get("sources").get(1);
    Assertions.assertEquals("unavailable", absent.get("served").asText());
    Assertions.assertEquals("sourceUnknown", absent.get("reason").asText());
    Assertions.assertEquals("agroportal", absent.get("sourceSystem").asText());
    // The rest of the results still came back: a search across sources has a partial answer.
    Assertions.assertEquals(1, json.get("results").get("class").get("totalCount").asInt());
  }

  /* ------------------------------------------------------------------------------------------------
   * GET /search/hierarchy — where a term sits, at the same root path as POST /search.
   *
   * Every read is answered from a snapshot: the release named, or without a name the current one.
   * This fixture deliberately builds no index, because an index would take over the searches above,
   * which exist to prove the snapshots serve them. Which release an index makes current is covered by
   * VersionAwareSearchServiceTest in the core module.
   * --------------------------------------------------------------------------------------------- */

  private static Response hierarchyResponse(String query) {
    String url = "http://localhost:" + RULE.getLocalPort() + "/search/hierarchy?" + query;
    // No Authorization header: this endpoint is unauthenticated, like POST /search.
    return clientBuilder.build().target(url).request().get();
  }

  private static JsonNode getHierarchy(String query, Status expected) {
    Response response = hierarchyResponse(query);
    Assertions.assertEquals(expected.getStatusCode(), response.getStatus());
    JsonNode json = response.readEntity(JsonNode.class);
    response.close();
    return json;
  }

  /** A term in LOCALTEST at the named release, ready to append further parameters to. */
  private static String termAt(String term, String versionId) {
    return "source_acronym=" + ONT + "&term_iri=" + URLEncoder.encode(BASE + term, StandardCharsets.UTF_8)
        + "&version_id=" + versionId;
  }

  private static Set<String> childIris(JsonNode hierarchy) {
    Set<String> iris = new java.util.HashSet<>();
    if (hierarchy.hasNonNull("children")) {
      hierarchy.get("children").forEach(child -> iris.add(child.get("termIri").asText()));
    }
    return iris;
  }

  @Test
  public void versionAwareHierarchyIsServedFromTheLocalStore() {
    JsonNode json = getHierarchy(termAt("cancer", "v2"), Status.OK);

    Assertions.assertEquals(BASE + "cancer", json.get("termIri").asText());
    Assertions.assertEquals("Cancer", json.get("termLabel").asText());
    Assertions.assertEquals(ONT, json.get("sourceAcronym").asText());
    // Root first, ending at the term's parent. Cancer sits directly under Disease.
    Assertions.assertEquals(1, json.get("path").size());
    Assertions.assertEquals(BASE + "disease", json.get("path").get(0).get("termIri").asText());
    Assertions.assertEquals(Set.of(BASE + "melanoma"), childIris(json));
    Assertions.assertEquals(1, json.get("totalCount").asInt());
    Assertions.assertFalse(json.has("childCount"));
    Assertions.assertFalse(json.has("offset"));
  }

  @Test
  public void versionAwareHierarchyOmitsThePathOfARoot() {
    JsonNode json = getHierarchy(termAt("disease", "v2"), Status.OK);
    // Nothing sits above a root, and an empty chain is left out rather than serialized as [].
    Assertions.assertFalse(json.hasNonNull("path"), "Disease is a root, so it should carry no path");
  }

  @Test
  public void versionAwareHierarchyOmitsTheChildrenOfALeaf() {
    JsonNode json = getHierarchy(termAt("melanoma", "v2"), Status.OK);
    Assertions.assertFalse(json.hasNonNull("children"), "Melanoma is a leaf, so it should carry no children");
    Assertions.assertEquals(0, json.get("totalCount").asInt());
  }

  @Test
  public void versionAwareHierarchyIsReadAtTheReleaseAsked() {
    // v2 adds "infection" under "disease"; v1 predates it. A hierarchy belongs to a release, so the
    // two reads of the same term must differ exactly by that term.
    Assertions.assertEquals(Set.of(BASE + "cancer", BASE + "infection"),
        childIris(getHierarchy(termAt("disease", "v2"), Status.OK)));
    Assertions.assertEquals(Set.of(BASE + "cancer"),
        childIris(getHierarchy(termAt("disease", "v1"), Status.OK)),
        "v1 predates infection, so a read pinned to it must not see the term");
  }

  @Test
  public void anUnpinnedHierarchyIsReadAtTheCurrentRelease() {
    String disease = "source_acronym=" + ONT + "&term_iri=" + URLEncoder.encode(BASE + "disease", StandardCharsets.UTF_8);
    JsonNode json = getHierarchy(disease, Status.OK);
    Assertions.assertEquals(Set.of(BASE + "cancer", BASE + "infection"), childIris(json));
    Assertions.assertEquals("v2", json.get("source").get("version").get("id").asText());
  }

  @Test
  public void versionAwareHierarchyRefusesARequestNamingNoTerm() {
    // An IRI addresses a term only within a source, so neither half is optional.
    getHierarchy("source_acronym=" + ONT + "&version_id=v2", Status.BAD_REQUEST);
    getHierarchy("term_iri=" + URLEncoder.encode(BASE + "cancer", StandardCharsets.UTF_8) + "&version_id=v2",
        Status.BAD_REQUEST);
  }

  @Test
  public void versionAwareHierarchyDistinguishesAnUnheldReleaseFromAnAbsentTerm() {
    // Each way of having no tree is reported as itself. Collapsing them once sent a reader looking
    // for a missing ingest when the request had simply named a release nothing matches.
    JsonNode unheldRelease = getHierarchy(termAt("cancer", "nosuch"), Status.NOT_FOUND);
    Assertions.assertTrue(unheldRelease.toString().contains("nosuch"),
        "A release nothing matches should be named: " + unheldRelease);

    JsonNode absentTerm = getHierarchy(termAt("nonesuch", "v2"), Status.NOT_FOUND);
    Assertions.assertTrue(absentTerm.toString().contains("nonesuch"),
        "A term the release does not contain should be named: " + absentTerm);
  }

  /** A term of the LOCALVS collection at the named release, asked about as a value set. */
  private static String valueSetAt(String term, String versionId) {
    return "source_acronym=" + VS + "&term_iri=" + URLEncoder.encode(BASE + term, StandardCharsets.UTF_8)
        + "&version_id=" + versionId + "&kind=valueSet";
  }

  @Test
  public void aValueSetIsReadWithItsValuesAtTheReleaseAsked() {
    JsonNode json = getHierarchy(valueSetAt("disease", "vs2"), Status.OK);
    Assertions.assertEquals(BASE + "disease", json.get("termIri").asText());
    Assertions.assertEquals(Set.of(BASE + "cancer", BASE + "infection"), childIris(json));
    Assertions.assertEquals("vs2", json.get("source").get("version").get("id").asText());
  }

  @Test
  public void aReleaseHoldingTheIriAsAValueHoldsNoValueSetOfIt() {
    // Melanoma has nothing beneath it, so it is a value. As a tree it is found; as a value set the
    // release says it does not contain it, in the sentence it uses for any term it lacks.
    getHierarchy(termAt("melanoma", "v2"), Status.OK);
    JsonNode value = getHierarchy(valueSetAt("melanoma", "vs2"), Status.NOT_FOUND);
    Assertions.assertTrue(value.get("message").asText().contains("Release vs2 of " + VS + " does not contain"),
        value.toString());
    JsonNode absent = getHierarchy(valueSetAt("infection", "vs1"), Status.NOT_FOUND);
    Assertions.assertTrue(absent.get("message").asText().contains("does not contain " + BASE + "infection"),
        absent.toString());
  }

  /** A term of the LOCALVS collection, asked about as a value set with no release named. */
  private static String currentValueSet(String term) {
    return "source_acronym=" + VS + "&term_iri=" + URLEncoder.encode(BASE + term, StandardCharsets.UTF_8)
        + "&kind=valueSet";
  }

  @Test
  public void aValueSetIsReadAtTheCurrentReleaseWhenNoneIsNamed() {
    // LOCALVS's latest is vs1, where disease has one value; vs2 adds infection beside cancer.
    JsonNode json = getHierarchy(currentValueSet("disease"), Status.OK);
    Assertions.assertEquals(Set.of(BASE + "cancer"), childIris(json));
    Assertions.assertEquals("vs1", json.get("source").get("version").get("id").asText());
  }

  @Test
  public void theCurrentReleaseHoldsNoValueSetOfAValue() {
    JsonNode value = getHierarchy(currentValueSet("melanoma"), Status.NOT_FOUND);
    Assertions.assertEquals("The store holds no term " + BASE + "melanoma in " + VS + ".",
        value.get("message").asText(), value.toString());
  }

  @Test
  public void aValueSetAskedOfAnOntologyIsRefused() {
    JsonNode json = getHierarchy(termAt("cancer", "v2") + "&kind=valueSet", Status.NOT_FOUND);
    Assertions.assertTrue(json.get("message").asText().contains("not a value-set collection"), json.toString());
  }

  @Test
  public void aHierarchyOfATypeItDoesNotKnowIsRefused() {
    getHierarchy(termAt("cancer", "v2") + "&kind=class", Status.OK);
    getHierarchy(termAt("cancer", "v2") + "&kind=branch", Status.OK);
    getHierarchy(termAt("cancer", "v2") + "&kind=valueset", Status.BAD_REQUEST);
  }

  @Test
  public void versionAwareSearchRefusesWhatItWillNotAnswer() {
    postSearch("{\"query\":\"melanoma\",\"types\":[\"nonsense\"],"
        + "\"sources\":[{\"sourceAcronym\":\"" + ONT + "\"}]}", Status.BAD_REQUEST);
    // Every type but ontology needs a source: corpus-wide search would mean querying every snapshot.
    postSearch("{\"query\":\"melanoma\",\"types\":[\"class\"],\"sources\":[]}", Status.BAD_REQUEST);
  }

  @Test
  public void versionAwareSearchAnswersEveryTypeAtOnce() {
    JsonNode json = postSearch("{\"query\":\"disease\","
        + "\"sources\":[{\"sourceAcronym\":\"" + ONT + "\"}]}", Status.OK);

    JsonNode results = json.get("results");
    Assertions.assertTrue(results.has("ontology"));
    Assertions.assertTrue(results.has("branch"));
    Assertions.assertTrue(results.has("class"));
    Assertions.assertTrue(results.has("valueSet"));
    // "Disease" has something beneath it, so it is a branch as well as a class. Three descendants,
    // not two: this searches latest, which is v2, and v2 adds "infection" under "disease".
    JsonNode branch = results.get("branch").get("collection").get(0);
    Assertions.assertEquals(BASE + "disease", branch.get("termBaseIri").asText());
    Assertions.assertEquals(3, branch.get("descendantCount").asInt());
  }
  @Test
  public void integratedRetrieveEnforcesAuthorityAndWarnsForUnversionedClasses() throws Exception {
    String endpoint = "http://127.0.0.1:" + RULE.getLocalPort() + "/bioportal/integrated-retrieve";
    String body = """
        {"valueConstraints":{"classes":[{"type":"OntologyClass","prefLabel":"Disease",
          "uri":"%sdisease","source":"http://data.bioontology.org/ontologies/GAZ","sourceSystem":"%s"}],
          "branches":[],"ontologies":[],"valueSets":[]}}
        """;
    try (Response response = clientBuilder.build().target(endpoint).request()
        .post(Entity.json(body.formatted(BASE, "agroportal")))) {
      Assertions.assertEquals(422, response.getStatus());
    }
    try (Response response = clientBuilder.build().target(endpoint).request()
        .post(Entity.json(body.formatted(BASE, "bioportal-current")))) {
      Assertions.assertEquals(200, response.getStatus());
      JsonNode hit = response.readEntity(JsonNode.class).path("collection").path(0);
      Assertions.assertEquals(BASE + "disease", hit.path("@id").asText());
      Assertions.assertEquals("bioportal-current", hit.path("sourceSystem").asText());
      Assertions.assertEquals("unversioned", hit.path("mode").asText());
      Assertions.assertTrue(hit.path("warning").asText().startsWith("Unversioned."));
      Assertions.assertFalse(hit.has("version"));
    }
  }

  @Test
  public void integratedRetrieveHonorsPinsBeforePagingAndRejectsMissingReleases() throws Exception {
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    for (String kind : List.of("ontologies", "branches", "valueSets")) {
      var constraints = mapper.createObjectNode();
      for (String key : List.of("ontologies", "branches", "valueSets", "classes")) constraints.putArray(key);
      var source = ((com.fasterxml.jackson.databind.node.ArrayNode) constraints.path(kind)).addObject();
      if (kind.equals("ontologies")) source.put("uri", "http://data.bioontology.org/ontologies/" + ONT)
          .put("acronym", ONT).put("name", "Local").put("version", "v1");
      if (kind.equals("branches")) source.put("uri", BASE + "disease").put("acronym", ONT).put("maxDepth", 1).put("version", "v1");
      if (kind.equals("valueSets")) source.put("uri", BASE + "disease").put("vsCollection", VS).put("name", "Values").put("version", "vs1");
      // The branch is is-a, so it holds its root; a value set holds only the values below its node.
      List<String> expected = kind.equals("valueSets") ? List.of(BASE + "cancer")
          : List.of(BASE + "cancer", BASE + "disease", BASE + "melanoma").subList(0, kind.equals("ontologies") ? 3 : 2);
      for (int offset = 0; offset <= expected.size(); offset++) {
        var body = mapper.createObjectNode().put("limit", 1).put("offset", offset);
        body.set("valueConstraints", constraints);
        try (Response response = clientBuilder.build().target("http://127.0.0.1:" + RULE.getLocalPort()
            + "/bioportal/integrated-retrieve").request().post(Entity.json(body))) {
          Assertions.assertEquals(200, response.getStatus(), kind);
          JsonNode result = response.readEntity(JsonNode.class);
          Assertions.assertEquals(expected.size(), result.path("totalCount").asInt());
          Assertions.assertEquals(offset, result.path("currentOffset").asInt());
          Assertions.assertEquals(1, result.path("request").path("limit").asInt());
          Assertions.assertEquals(offset < expected.size() ? 1 : 0, result.path("collection").size());
          if (offset < expected.size()) Assertions.assertEquals(expected.get(offset), result.path("collection").get(0).path("@id").asText());
        }
      }
      source.put("version", "not-held");
      var body = mapper.createObjectNode(); body.set("valueConstraints", constraints);
      try (Response response = clientBuilder.build().target("http://127.0.0.1:" + RULE.getLocalPort()
          + "/bioportal/integrated-retrieve").request().post(Entity.json(body))) {
        Assertions.assertEquals(422, response.getStatus());
        Assertions.assertTrue(response.readEntity(String.class).contains("pinnedVersionUnavailable"));
      }
    }
  }

  /**
   * Stored fields still carry move actions, so a request holding one is accepted. A move is ignored:
   * search answers what it answers without the move, a moved term outside the field is neither offered
   * nor verified, and a move does not undo a delete.
   */
  @Test
  public void storedMovesAreAcceptedAndIgnoredBySearchAndMembership() throws Exception {
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    String base = "http://127.0.0.1:" + RULE.getLocalPort() + "/bioportal/";
    for (String version : List.of("v1", "v2")) {
      var plain = mapper.createObjectNode();
      for (String key : List.of("ontologies", "valueSets", "classes")) plain.putArray(key);
      plain.putArray("branches").addObject().put("acronym", ONT).put("uri", BASE + "cancer").put("version", version);
      var moved = plain.deepCopy();
      var actions = moved.putArray("actions");
      actions.addObject().put("action", "move").put("termUri", BASE + "infection").put("source", ONT).put("type", "OntologyClass").put("to", 0);
      actions.addObject().put("action", "move").put("termUri", BASE + "melanoma").put("source", ONT).put("type", "OntologyClass").put("to", 0);
      for (String query : List.of("no label matches this", "melanoma", "cancer")) {
        Assertions.assertEquals(searchIds(base, mapper, plain, query), searchIds(base, mapper, moved, query),
            "a stored move changed the answer to '" + query + "' at " + version);
      }
      Assertions.assertEquals(List.of(), searchIds(base, mapper, moved, "no label matches this"));
      Assertions.assertEquals("failed", verdict(base, mapper, moved, BASE + "infection"),
          "a term outside the branch was admitted by a stored move at " + version);
      Assertions.assertEquals("passed", verdict(base, mapper, moved, BASE + "melanoma"));

      var deleted = moved.deepCopy();
      ((com.fasterxml.jackson.databind.node.ArrayNode) deleted.get("actions")).addObject().put("action", "delete")
          .put("termUri", BASE + "melanoma").put("source", ONT).put("type", "OntologyClass");
      Assertions.assertEquals("failed", verdict(base, mapper, deleted, BASE + "melanoma"));
      Assertions.assertFalse(searchIds(base, mapper, deleted, "melanoma").contains(BASE + "melanoma"));
    }
  }

  private List<String> searchIds(String base, com.fasterxml.jackson.databind.ObjectMapper mapper, JsonNode constraints,
                                 String query) {
    var body = mapper.createObjectNode().put("limit", 10).put("inputText", query);
    body.set("valueConstraints", constraints);
    try (Response response = clientBuilder.build().target(base + "integrated-search").request().post(Entity.json(body))) {
      Assertions.assertEquals(200, response.getStatus());
      JsonNode result = response.readEntity(JsonNode.class);
      var ids = new java.util.ArrayList<String>();
      result.path("collection").forEach(term -> ids.add(term.path("@id").asText()));
      Assertions.assertEquals(ids.size(), result.path("totalCount").asInt());
      return ids;
    }
  }

  private String verdict(String base, com.fasterxml.jackson.databind.ObjectMapper mapper, JsonNode constraints,
                         String iri) {
    var body = mapper.createObjectNode().put("termIri", iri);
    body.set("valueConstraints", constraints);
    try (Response response = clientBuilder.build().target(base + "validate-term").request().post(Entity.json(body))) {
      Assertions.assertEquals(200, response.getStatus());
      return response.readEntity(JsonNode.class).path("status").asText();
    }
  }

}
