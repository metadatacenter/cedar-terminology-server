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
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.terms.codesystem.CodeMapping;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotProperties;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.TestAuthUtil;
import org.metadatacenter.util.test.TestHttpClient;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end Dropwizard HTTP integration test for {@code /code-systems},
 * {@code /code-systems/resolve}, and {@code source_system} disambiguation across version,
 * hierarchy, and property routes.
 */
@Tag("integration")
class CodeSystemResourceIntegrationTest {

  private static final Path DIRECTORY;
  private static final Path CATALOG;
  private static final String BP_EX_VERSION;
  private static final String AGRO_EX_VERSION;
  private static final String FHIR_V2_VERSION;
  private static String authorization;

  static {
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(environment);
    try {
      DIRECTORY = Files.createTempDirectory("code-system-http-it");
      CATALOG = DIRECTORY.resolve("catalog.sqlite");

      Path bpSnap = DIRECTORY.resolve("bp-ex.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(bpSnap.toString())) {
        s.initSchema();
        s.addConcept("http://bioportal.example/EX/root", "BioPortal Root");
        s.addConcept("http://bioportal.example/EX/child", "BioPortal Child");
        s.addEdge("http://bioportal.example/EX/child", "http://bioportal.example/EX/root", "rdfs:subClassOf");
        s.properties().write(List.of(new SnapshotProperties.Property(
            "http://bioportal.example/EX/hasPart", "object", "BioPortal Has Part", false, List.of(), List.of())));
        s.materialize();
        BP_EX_VERSION = s.normalizedContentHash(true);
      }

      Path agroSnap = DIRECTORY.resolve("agro-ex.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(agroSnap.toString())) {
        s.initSchema();
        s.addConcept("http://agroportal.example/EX/root", "AgroPortal Root");
        s.addConcept("http://agroportal.example/EX/child", "AgroPortal Child");
        s.addEdge("http://agroportal.example/EX/child", "http://agroportal.example/EX/root", "rdfs:subClassOf");
        s.properties().write(List.of(new SnapshotProperties.Property(
            "http://agroportal.example/EX/growsIn", "object", "AgroPortal Grows In", false, List.of(), List.of())));
        s.materialize();
        AGRO_EX_VERSION = s.normalizedContentHash(true);
      }

      Path fhirSnap = DIRECTORY.resolve("fhir-v2.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(fhirSnap.toString())) {
        s.initSchema();
        s.addConcept("http://terminology.hl7.org/CodeSystem/v2-0006#B", "Baptist");
        s.addNotations(List.of(new SnapshotStore.NotationRow(
            "http://terminology.hl7.org/CodeSystem/v2-0006#B", "skos:notation", "B")));
        s.materialize();
        FHIR_V2_VERSION = s.normalizedContentHash(true);
      }

      try (CatalogStore catalog = CatalogStore.openFile(CATALOG.toString())) {
        catalog.initSchema();

        catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "EX", "BioPortal EX", null, "OWL"));
        catalog.addSnapshot(new CatalogStore.SnapshotInfo(BP_EX_VERSION, "EX", "1.0-bp", "2026-01-01",
            "2026-01-02T00:00:00Z", "OWL", "subsumption", 2, 1, bpSnap.toString(), "fbp", "open", "bioportal"));
        catalog.setTag("bioportal", "EX", CatalogStore.TAG_LATEST, BP_EX_VERSION);

        catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal-current", "GAZ", "Gazetteer", null, "OWL"));
        catalog.addSnapshot(new CatalogStore.SnapshotInfo("internal-only", "GAZ", null, null, "2026-01-01",
            "OWL", "subsumption", 2, 1, bpSnap.toString(), "fgaz", "open", "bioportal-current"));
        catalog.setTag("bioportal-current", "GAZ", CatalogStore.TAG_LATEST, "internal-only");

        catalog.upsertOntology(new CatalogStore.OntologyInfo("agroportal", "EX", "AgroPortal EX", null, "OWL"));
        catalog.addSnapshot(new CatalogStore.SnapshotInfo(AGRO_EX_VERSION, "EX", "2.0-agro", "2026-02-01",
            "2026-02-02T00:00:00Z", "OWL", "subsumption", 2, 1, agroSnap.toString(), "fagro", "open", "agroportal"));
        catalog.setTag("agroportal", "EX", CatalogStore.TAG_LATEST, AGRO_EX_VERSION);

        catalog.upsertOntology(new CatalogStore.OntologyInfo("fhir", "tho-v2-0006", "Religion", null, "FHIR-JSON"));
        catalog.setOntologyIri("fhir", "tho-v2-0006", "http://terminology.hl7.org/CodeSystem/v2-0006", null);
        catalog.addSnapshot(new CatalogStore.SnapshotInfo(FHIR_V2_VERSION, "tho-v2-0006", "2.1", "2019-11-01",
            "2026-03-01T00:00:00Z", "FHIR-JSON", "flat", 1, 0, fhirSnap.toString(), "ffhir", "open", "fhir"));
        catalog.setTag("fhir", "tho-v2-0006", CatalogStore.TAG_LATEST, FHIR_V2_VERSION);
      }

      System.setProperty("terminologyStore.catalogPath", CATALOG.toString());
      System.setProperty("terminologyStore.localOntologies", "EX,agroportal:EX,fhir:*,bioportal-current:GAZ");
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER = new DropwizardTestSupport<>(
      TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  static void start() throws Exception {
    SERVER.before();
    CedarConfig config = CedarConfig.getInstance(
        CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_TERMINOLOGY));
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

  private static String baseUrl() {
    return "http://localhost:" + SERVER.getLocalPort();
  }

  @Test
  void listsCuratedAndCatalogCodeSystemsAnonymously() throws Exception {
    var curatedResp = TestHttpClient.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/code-systems"))
        .GET().build());
    assertEquals(200, curatedResp.statusCode(), curatedResp.body());
    JsonNode curated = JsonMapper.STRICT_MAPPER.readTree(curatedResp.body());
    assertTrue(curated.path("curatedCount").asInt() >= 30);
    assertEquals(0, curated.path("catalogCount").asInt());

    var withCatalogResp = TestHttpClient.send(
        HttpRequest.newBuilder(URI.create(baseUrl() + "/code-systems?include_catalog=true")).GET().build());
    assertEquals(200, withCatalogResp.statusCode(), withCatalogResp.body());
    JsonNode withCatalog = JsonMapper.STRICT_MAPPER.readTree(withCatalogResp.body());
    assertEquals(1, withCatalog.path("catalogCount").asInt());
    boolean sawV2 = false;
    for (JsonNode entry : withCatalog.path("entries")) {
      if ("http://terminology.hl7.org/CodeSystem/v2-0006".equals(entry.path("canonicalSystem").asText())) {
        sawV2 = true;
        assertEquals("fhir", entry.path("sourceSystem").asText());
        assertEquals("tho-v2-0006", entry.path("sourceAcronym").asText());
        assertTrue(entry.path("held").asBoolean());
        assertEquals(FHIR_V2_VERSION, entry.path("latestVersion").path("id").asText());
      }
    }
    assertTrue(sawV2, "include_catalog=true should expose ingested fhir:tho-v2-0006");
  }

  @Test
  void resolvesBatchBidirectionallyAndEnforcesHttpErrorContracts() throws Exception {
    String body = """
        {
          "fhirToCedar": [
            { "system": "http://terminology.hl7.org/CodeSystem/v2-0006|2.1", "code": "B" },
            { "system": "http://terminology.hl7.org/CodeSystem/v2-0006|9.9", "code": "B" }
          ],
          "cedarToFhir": [
            {
              "sourceSystem": "fhir",
              "sourceAcronym": "tho-v2-0006",
              "versionId": "%s",
              "termIri": "http://terminology.hl7.org/CodeSystem/v2-0006#B"
            }
          ]
        }
        """.formatted(FHIR_V2_VERSION);

    var ok = TestHttpClient.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/code-systems/resolve"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body)).build());
    assertEquals(200, ok.statusCode(), ok.body());
    JsonNode json = JsonMapper.STRICT_MAPPER.readTree(ok.body());

    JsonNode hit = json.path("fhirToCedar").get(0);
    assertEquals("resolved", hit.path("status").asText());
    assertEquals(FHIR_V2_VERSION, hit.path("version").path("id").asText());
    assertEquals("Baptist", hit.path("termLabel").asText());
    assertTrue(hit.path("termVerified").asBoolean());

    JsonNode unheld = json.path("fhirToCedar").get(1);
    assertEquals("unheld", unheld.path("status").asText());
    assertEquals("versionNotHeld", unheld.path("reason").asText());
    assertTrue(unheld.path("version").isMissingNode() || unheld.path("version").isNull());

    JsonNode back = json.path("cedarToFhir").get(0);
    assertEquals("resolved", back.path("status").asText());
    assertEquals("http://terminology.hl7.org/CodeSystem/v2-0006", back.path("canonicalSystem").asText());
    assertEquals("2.1", back.path("version").asText());
    assertEquals("B", back.path("code").asText());

    // A valid mapping for a different release is a bad item, not a bad HTTP request.
    CodeMapping saved = JsonMapper.STRICT_MAPPER.treeToValue(back.path("codeMapping"), CodeMapping.class);
    CodeMapping other = CodeMapping.of(BP_EX_VERSION, saved.notations(), saved.notationsCaptured(),
        saved.caseSensitive(), saved.policy(), saved.derivation());
    String mixed = """
        {
          "fhirToCedar": [
            { "system": "http://terminology.hl7.org/CodeSystem/v2-0006|2.1", "code": "B", "codeMapping": %s },
            { "system": "http://terminology.hl7.org/CodeSystem/v2-0006|2.1", "code": "B", "codeMapping": %s }
          ]
        }
        """.formatted(JsonMapper.STRICT_MAPPER.writeValueAsString(other), back.path("codeMapping"));
    var mixedResponse = TestHttpClient.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/code-systems/resolve"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(mixed)).build());
    assertEquals(200, mixedResponse.statusCode(), mixedResponse.body());
    JsonNode items = JsonMapper.STRICT_MAPPER.readTree(mixedResponse.body()).path("fhirToCedar");
    assertEquals(2, items.size());
    assertEquals("invalid", items.get(0).path("status").asText());
    assertEquals("invalidCodeMapping", items.get(0).path("reason").asText());
    assertTrue(items.get(0).path("termIri").isNull() || items.get(0).path("termIri").isMissingNode());
    assertEquals("resolved", items.get(1).path("status").asText());
    assertEquals(hit.path("termIri"), items.get(1).path("termIri"));

    // 400 on empty batch
    var empty = TestHttpClient.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/code-systems/resolve"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString("{}")).build());
    assertEquals(400, empty.statusCode(), empty.body());

    // 415 on non-JSON Content-Type
    var wrongMedia = TestHttpClient.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/code-systems/resolve"))
        .header("Content-Type", "text/plain")
        .POST(HttpRequest.BodyPublishers.ofString("{}")).build());
    assertEquals(415, wrongMedia.statusCode(), wrongMedia.body());
  }

  @Test
  void currentOnlyServiceIsExplicitOverHttpAndCannotSupplyARelease() throws Exception {
    for (String query : java.util.List.of("source_acronym=GAZ", "source_system=bioportal-current&source_acronym=GAZ")) {
      var current = TestHttpClient.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/versions/current?" + query))
          .header("Authorization", authorization).GET().build());
      assertEquals(200, current.statusCode(), current.body());
      var body = JsonMapper.STRICT_MAPPER.readTree(current.body());
      assertEquals("unversioned", body.path("mode").asText());
      assertEquals("bioportal-current", body.path("sourceSystem").asText());
      assertEquals("GAZ", body.path("sourceAcronym").asText());
      assertTrue(body.path("warning").asText().contains("subclasses"));
      assertFalse(body.has("id"));
      assertFalse(current.body().contains("internal-only"));
    }
    for (String system : List.of("bioportal", "bioportal-current")) {
      var term = TestHttpClient.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/versions/current?source_system="
          + system + "&source_acronym=GAZ&term_iri=http://bioportal.example/EX/root")).GET().build());
      assertEquals(404, term.statusCode(), "an unversioned source holds the term but has no release to return");
      assertFalse(term.body().contains("internal-only"));
    }
    var history = TestHttpClient.send(HttpRequest.newBuilder(
            URI.create(baseUrl() + "/bioportal/ontologies/GAZ/versions?source_system=bioportal-current"))
        .header("Authorization", authorization).GET().build());
    assertEquals(200, history.statusCode(), history.body());
    var versions = JsonMapper.STRICT_MAPPER.readTree(history.body());
    assertTrue(versions.isArray() && versions.isEmpty());
  }

  @Test
  void exactVersionChecksAreScopedAndCannotExposeInternalIds() throws Exception {
    for (String request : List.of("GAZ/versions?source_system=bioportal-current&version_id=internal-only",
        "EX/versions?version_id=latest", "EX/versions?version_id=missing",
        "EX/versions?source_system=agroportal&version_id=" + BP_EX_VERSION)) {
      var unavailable = TestHttpClient.send(HttpRequest.newBuilder(
              URI.create(baseUrl() + "/bioportal/ontologies/" + request))
          .header("Authorization", authorization).GET().build());
      assertEquals(200, unavailable.statusCode());
      assertEquals("[]", JsonMapper.STRICT_MAPPER.readTree(unavailable.body()).toString());
    }
    var pinned = TestHttpClient.send(HttpRequest.newBuilder(URI.create(baseUrl()
            + "/bioportal/ontologies/EX/versions?source_system=agroportal&version_id=" + AGRO_EX_VERSION))
        .header("Authorization", authorization).GET().build());
    assertEquals(200, pinned.statusCode());
    var result = JsonMapper.STRICT_MAPPER.readTree(pinned.body());
    assertEquals(1, result.size());
    assertEquals(AGRO_EX_VERSION, result.path(0).path("versionId").asText());
  }

  @Test
  void disambiguatesSameAcronymAcrossAuthoritiesOverHttp() throws Exception {
    // 1. /versions/current returns VersionTriple at the root
    var bpCurrent = TestHttpClient.send(HttpRequest.newBuilder(
            URI.create(baseUrl() + "/versions/current?source_acronym=EX"))
        .header("Authorization", authorization).GET().build());
    assertEquals(200, bpCurrent.statusCode(), bpCurrent.body());
    assertEquals(BP_EX_VERSION, JsonMapper.STRICT_MAPPER.readTree(bpCurrent.body()).path("id").asText());

    var agroCurrent = TestHttpClient.send(HttpRequest.newBuilder(
            URI.create(baseUrl() + "/versions/current?source_system=agroportal&source_acronym=EX"))
        .header("Authorization", authorization).GET().build());
    assertEquals(200, agroCurrent.statusCode(), agroCurrent.body());
    JsonNode agroCurrentJson = JsonMapper.STRICT_MAPPER.readTree(agroCurrent.body());
    assertEquals(AGRO_EX_VERSION, agroCurrentJson.path("id").asText());
    assertEquals("2.0-agro", agroCurrentJson.path("declaredVersion").asText());

    // 2. /bioportal/ontologies/EX/versions?source_system=agroportal vs bioportal returns List<OntologyVersion>
    var bpVersions = TestHttpClient.send(HttpRequest.newBuilder(
            URI.create(baseUrl() + "/bioportal/ontologies/EX/versions"))
        .header("Authorization", authorization).GET().build());
    assertEquals(200, bpVersions.statusCode(), bpVersions.body());
    assertEquals(BP_EX_VERSION, JsonMapper.STRICT_MAPPER.readTree(bpVersions.body()).get(0).path("versionId").asText());

    var agroVersions = TestHttpClient.send(HttpRequest.newBuilder(
            URI.create(baseUrl() + "/bioportal/ontologies/EX/versions?source_system=agroportal"))
        .header("Authorization", authorization).GET().build());
    assertEquals(200, agroVersions.statusCode(), agroVersions.body());
    JsonNode agroVerJson = JsonMapper.STRICT_MAPPER.readTree(agroVersions.body());
    assertEquals(AGRO_EX_VERSION, agroVerJson.get(0).path("versionId").asText());
    assertEquals("2.0-agro", agroVerJson.get(0).path("version").asText());

    // 3. /search/hierarchy?source_system=agroportal&source_acronym=EX&term_iri=...
    String encodedTerm = URLEncoder.encode("http://agroportal.example/EX/child", StandardCharsets.UTF_8);
    var agroHierarchy = TestHttpClient.send(HttpRequest.newBuilder(
            URI.create(baseUrl() + "/search/hierarchy?source_system=agroportal&source_acronym=EX&term_iri=" + encodedTerm))
        .GET().build());
    assertEquals(200, agroHierarchy.statusCode(), agroHierarchy.body());
    JsonNode hierJson = JsonMapper.STRICT_MAPPER.readTree(agroHierarchy.body());
    assertEquals("agroportal", hierJson.path("sourceSystem").asText());
    assertEquals(AGRO_EX_VERSION, hierJson.path("source").path("version").path("id").asText());
    assertEquals("AgroPortal Child", hierJson.path("termLabel").asText());

    // 4. /properties/versions and /properties/roots with source_system=agroportal
    var agroPropVersions = TestHttpClient.send(HttpRequest.newBuilder(
            URI.create(baseUrl() + "/properties/versions?source_system=agroportal&source_acronym=EX"))
        .GET().build());
    assertEquals(200, agroPropVersions.statusCode(), agroPropVersions.body());
    JsonNode propVerJson = JsonMapper.STRICT_MAPPER.readTree(agroPropVersions.body());
    assertEquals(AGRO_EX_VERSION, propVerJson.get(0).path("id").asText());
    assertTrue(propVerJson.get(0).path("propertiesAvailable").asBoolean());

    var agroPropRoots = TestHttpClient.send(HttpRequest.newBuilder(
            URI.create(baseUrl() + "/properties/roots?source_system=agroportal&source_acronym=EX&kind=object"))
        .GET().build());
    assertEquals(200, agroPropRoots.statusCode(), agroPropRoots.body());
    JsonNode propRootsJson = JsonMapper.STRICT_MAPPER.readTree(agroPropRoots.body());
    assertEquals("agroportal", propRootsJson.path("sourceSystem").asText());
    assertEquals(AGRO_EX_VERSION, propRootsJson.path("versionId").asText());
    assertEquals("http://agroportal.example/EX/growsIn", propRootsJson.path("items").get(0).path("iri").asText());
  }
}
