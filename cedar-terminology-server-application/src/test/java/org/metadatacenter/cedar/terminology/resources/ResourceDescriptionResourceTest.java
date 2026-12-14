package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.ResourceDescriptionService;
import org.metadatacenter.terms.search.ResourceRevisions;
import org.metadatacenter.terms.search.TerminologyLinksContract;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;

import jakarta.ws.rs.core.MediaType;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ResourceDescriptionResourceTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final ResourceDescriptionResource resource = new ResourceDescriptionResource();
  @TempDir Path dir;

  @Test void returnsTheClosedContractWithExplicitlyStoredLinks() throws Exception {
    Path file = dir.resolve("snapshot.sqlite");
    try (var store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      store.addConcept("urn:term:a", "Term");
      store.setMeta(SourcePresentation.META_KEY,
          "{\"sourceSystem\":\"bioportal\",\"links\":{\"class\":{\"landingPage\":\"https://example.org/{termIri}\"}}}");
    }
    try (var catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("v1", "EX", null, null, "2026-01-01T00:00:00Z",
          "OWL", "subsumption", 1, 0, file.toString(), "raw", "public"));
      catalog.setTag("EX", CatalogStore.TAG_LATEST, "v1");
      try (var provider = new CatalogSnapshotProvider(catalog, Set.of("EX"))) {
        ResourceDescriptionResource.injectService(new ResourceDescriptionService(provider));
        try (var response = resource.describe(JSON.readTree(
            "{\"type\":\"class\",\"sourceSystem\":\"bioportal\",\"sourceAcronym\":\"EX\",\"termIri\":\"urn:term:a\"}"))) {
          assertEquals(200, response.getStatus());
          var body = JSON.valueToTree(response.getEntity());
          assertTrue(TerminologyLinksContract.violations("ResourceDescription", body).isEmpty());
          assertEquals("https://example.org/urn%3Aterm%3Aa", body.path("links").path("landingPage").asText());
        } finally {
          ResourceDescriptionResource.injectService(new ResourceDescriptionService(null));
        }
      }
    }
  }

  @Test void rejectsExtensionsAndReturnsMissingPinsAsNormalHttpErrors() throws Exception {
    var reference = JSON.createObjectNode().put("type", "class").put("sourceSystem", "bioportal")
        .put("sourceAcronym", "EX").put("termIri", "urn:term:a");
    try (var response = resource.describe(reference.deepCopy().put("epa", "custom"))) {
      assertEquals(400, response.getStatus());
    }
    try (var response = resource.describe(reference)) {
      assertEquals(404, response.getStatus(), "unheld unpinned sources do not receive invented public links");
    }
    reference.putObject("version").put("id", "missing-release");
    try (var response = resource.describe(reference)) {
      assertEquals(404, response.getStatus());
    }
  }

  @Test void batchReturnsOrderedResultsAndEnforcesRequestAndResponseSizeBounds() throws Exception {
    Path file = dir.resolve("batch.sqlite");
    try (var store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      store.addConcept("urn:term:a", "Term");
      store.setMeta(SourcePresentation.META_KEY,
          "{\"sourceSystem\":\"bioportal\",\"links\":{\"class\":{\"landingPage\":\"https://example.org/{termIri}\"}}}");
    }
    try (var catalog = CatalogStore.openFile(dir.resolve("batch-catalog.sqlite").toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("v1", "EX", null, null, "2026-01-01T00:00:00Z",
          "OWL", "subsumption", 1, 0, file.toString(), "raw", "public"));
      catalog.setTag("EX", CatalogStore.TAG_LATEST, "v1");
      try (var provider = new CatalogSnapshotProvider(catalog, Set.of("EX"))) {
        ResourceDescriptionResource.injectService(new ResourceDescriptionService(provider));
        String body = """
            {"items":[
              {"key":"ok","reference":{"type":"class","sourceSystem":"bioportal","sourceAcronym":"EX","termIri":"urn:term:a","version":{"id":"v1"}}},
              {"key":"missing-pin","reference":{"type":"class","sourceSystem":"bioportal","sourceAcronym":"EX","termIri":"urn:term:a","version":{"id":"v2"}}},
              {"key":"bad","reference":{"type":"class","sourceAcronym":"EX","termIri":"urn:term:a","epa":"no"}}
            ]}""";
        try (var response = resource.describeBatch(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)))) {
          assertEquals(200, response.getStatus());
          assertEquals("private, no-cache", response.getHeaderString("Cache-Control"));
          var json = JSON.readTree((byte[]) response.getEntity());
          assertEquals(3, json.path("results").size());
          assertEquals("ok", json.at("/results/0/key").asText());
          assertEquals("https://example.org/urn%3Aterm%3Aa", json.at("/results/0/description/links/landingPage").asText());
          assertEquals(404, json.at("/results/1/error/statusCode").asInt());
          assertEquals(400, json.at("/results/2/error/statusCode").asInt());
        }
        // Tight request-size bound -> 413
        var tinyRequest = new ResourceDescriptionResource(16, 4096);
        try (var response = tinyRequest.describeBatch(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)))) {
          assertEquals(413, response.getStatus());
        }
        // Tight response-size bound -> 413
        var tinyResponse = new ResourceDescriptionResource(4096, 32);
        try (var response = tinyResponse.describeBatch(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)))) {
          assertEquals(413, response.getStatus());
        }
        // Null/empty stream -> 400
        try (var response = resource.describeBatch((java.io.InputStream) null)) {
          assertEquals(400, response.getStatus());
        }
      } finally {
        ResourceDescriptionResource.injectService(new ResourceDescriptionService(null));
      }
    }
  }

  @Test void negotiatesTheRevisionExtensionOnlyWhenListedExplicitly() {
    var vendor = MediaType.valueOf(ResourceRevisions.MEDIA_TYPE);
    var json = MediaType.APPLICATION_JSON_TYPE;
    assertEquals(ResourceDescriptionResource.BatchMode.LEGACY, ResourceDescriptionResource.BatchMode.of(null, null));
    assertEquals(ResourceDescriptionResource.BatchMode.LEGACY, ResourceDescriptionResource.BatchMode.of(json, "*/*"));
    assertEquals(ResourceDescriptionResource.BatchMode.LEGACY,
        ResourceDescriptionResource.BatchMode.of(json, "application/json, text/plain, */*"));
    assertEquals(ResourceDescriptionResource.BatchMode.LEGACY,
        ResourceDescriptionResource.BatchMode.of(json, "application/*"));
    assertEquals(ResourceDescriptionResource.BatchMode.LEGACY,
        ResourceDescriptionResource.BatchMode.of(json, ResourceRevisions.MEDIA_TYPE + ";q=0, application/json"));
    assertEquals(ResourceDescriptionResource.BatchMode.LEGACY,
        ResourceDescriptionResource.BatchMode.of(json, "not a media type, ;;;"));
    assertEquals(ResourceDescriptionResource.BatchMode.NEGOTIATED,
        ResourceDescriptionResource.BatchMode.of(json, ResourceRevisions.MEDIA_TYPE + ", application/json;q=0.9"));
    assertEquals(ResourceDescriptionResource.BatchMode.NEGOTIATED,
        ResourceDescriptionResource.BatchMode.of(json, "APPLICATION/VND.CEDAR.RESOURCE-REVISION+JSON;q=0.5"));
    assertEquals(ResourceDescriptionResource.BatchMode.REVALIDATION,
        ResourceDescriptionResource.BatchMode.of(vendor, "application/json"));
    assertEquals(ResourceDescriptionResource.BatchMode.REVALIDATION,
        ResourceDescriptionResource.BatchMode.of(MediaType.valueOf(ResourceRevisions.MEDIA_TYPE + ";charset=utf-8"), null));
  }

  @Test void revisionExtensionAnswersUnchangedWithHttp200AndKeepsTheLegacyShapeForOldClients() throws Exception {
    try (var fixture = new Catalog(dir)) {
      ResourceDescriptionResource.injectService(fixture.service);
      try {
        String body = """
            {"items":[
              {"key":"a","reference":{"type":"class","sourceSystem":"bioportal","sourceAcronym":"EX","termIri":"urn:term:a"}},
              {"key":"gone","reference":{"type":"class","sourceAcronym":"EX","termIri":"urn:term:a","version":{"id":"gone"}}}
            ]}""";
        JsonNode legacy;
        try (var response = resource.describeBatchBytes(bytes(body), ResourceDescriptionResource.BatchMode.LEGACY)) {
          assertEquals(200, response.getStatus());
          assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
          legacy = JSON.readTree((byte[]) response.getEntity());
          assertFalse(legacy.has("sources"));
          assertFalse(legacy.at("/results/0").has("validator"));
        }
        String validator;
        try (var response = resource.describeBatchBytes(bytes(body), ResourceDescriptionResource.BatchMode.NEGOTIATED)) {
          assertEquals(200, response.getStatus());
          assertEquals(ResourceRevisions.MEDIA_TYPE, response.getMediaType().toString());
          assertEquals("private, no-cache", response.getHeaderString("Cache-Control"));
          var negotiated = JSON.readTree((byte[]) response.getEntity());
          assertEquals(legacy.at("/results/0/description"), negotiated.at("/results/0/description"));
          assertEquals(legacy.at("/results/1/error/statusCode"), negotiated.at("/results/1/error/statusCode"));
          validator = negotiated.at("/results/0/validator").asText();
          assertTrue(validator.startsWith("v1-"));
          assertTrue(negotiated.at("/sources/EX").asText().startsWith("s1-"));
        }
        String revalidation = "{\"items\":[{\"key\":\"a\",\"ifNoneMatch\":\"" + validator + "\",\"reference\":"
            + "{\"type\":\"class\",\"sourceSystem\":\"bioportal\",\"sourceAcronym\":\"EX\",\"termIri\":\"urn:term:a\"}}]}";
        try (var response = resource.describeBatchBytes(bytes(revalidation), ResourceDescriptionResource.BatchMode.REVALIDATION)) {
          assertEquals(200, response.getStatus(), "a POST is never answered 304");
          var json = JSON.readTree((byte[]) response.getEntity());
          assertTrue(json.at("/results/0/unchanged").asBoolean());
          assertEquals(validator, json.at("/results/0/validator").asText());
          assertTrue(json.at("/results/0/description").isMissingNode());
        }
        // The plain shape stays closed: a validator in a plain request refuses the envelope.
        try (var response = resource.describeBatchBytes(bytes(revalidation), ResourceDescriptionResource.BatchMode.LEGACY)) {
          assertEquals(400, response.getStatus());
        }
        try (var response = new ResourceDescriptionResource(4096, 32)
            .describeBatchBytes(bytes(revalidation), ResourceDescriptionResource.BatchMode.REVALIDATION)) {
          assertEquals(413, response.getStatus());
        }
      } finally {
        ResourceDescriptionResource.injectService(new ResourceDescriptionService(null));
      }
    }
  }

  @Test void revisionSignalCarriesAnEntityTagAnswers304AndBoundsItsInput() throws Exception {
    try (var fixture = new Catalog(dir)) {
      ResourceDescriptionResource.injectService(fixture.service);
      try {
        String tag;
        try (var response = resource.revisions(List.of("EX", "UNSERVED", "EX"), null)) {
          assertEquals(200, response.getStatus());
          assertEquals("private, no-cache", response.getHeaderString("Cache-Control"));
          tag = response.getEntityTag().getValue();
          assertFalse(response.getEntityTag().isWeak());
          var json = JSON.readTree((byte[]) response.getEntity());
          assertEquals(List.of("EX", "UNSERVED"), names(json.path("sources")));
          assertNotEquals(json.at("/sources/EX"), json.at("/sources/UNSERVED"));
        }
        try (var response = resource.revisions(List.of("UNSERVED", "EX"), "W/\"" + tag + "\"")) {
          assertEquals(304, response.getStatus(), "order and duplicates do not change the answer");
          assertNull(response.getEntity());
          assertEquals(tag, response.getEntityTag().getValue());
        }
        // A new release moving latest changes the signal.
        fixture.release("v2");
        try (var response = resource.revisions(List.of("EX", "UNSERVED"), "\"" + tag + "\"")) {
          assertEquals(200, response.getStatus());
          assertNotEquals(tag, response.getEntityTag().getValue());
        }
        try (var response = resource.revisions(null, null)) {
          assertEquals(200, response.getStatus());
          assertEquals(0, JSON.readTree((byte[]) response.getEntity()).path("sources").size());
        }
        for (String bad : List.of("", " ", " EX", "EX ", "E\u0000X", "A".repeat(257))) {
          try (var response = resource.revisions(List.of(bad), null)) {
            assertEquals(400, response.getStatus(), bad);
          }
        }
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i <= ResourceRevisions.MAX_SOURCES; i++) tooMany.add("S" + i);
        try (var response = resource.revisions(tooMany, null)) {
          assertEquals(400, response.getStatus());
        }
      } finally {
        ResourceDescriptionResource.injectService(new ResourceDescriptionService(null));
      }
    }
  }

  /** One served source, EX, whose revisions are never reused, so a catalog change shows at once. */
  private static final class Catalog implements AutoCloseable {
    final Path dir;
    final CatalogStore catalog;
    final CatalogSnapshotProvider provider;
    final ResourceDescriptionService service;

    Catalog(Path dir) throws Exception {
      this.dir = dir;
      catalog = CatalogStore.openFile(dir.resolve("revision-catalog.sqlite").toString());
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
      provider = new CatalogSnapshotProvider(catalog, Set.of("EX"));
      service = new ResourceDescriptionService(provider, new ResourceRevisions(provider, 0, System::nanoTime));
      release("v1");
    }

    void release(String version) throws Exception {
      Path file = dir.resolve("revision-" + version + ".sqlite");
      try (var store = SnapshotStore.openFile(file.toString())) {
        store.initSchema();
        store.addConcept("urn:term:a", "Term");
        store.setMeta(SourcePresentation.META_KEY,
            "{\"sourceSystem\":\"bioportal\",\"links\":{\"class\":{\"landingPage\":\"https://example.org/{version.id}/{termIri}\"}}}");
      }
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(version, "EX", null, null, "2026-01-01T00:00:00Z",
          "OWL", "subsumption", 1, 0, file.toString(), "raw-" + version, "public"));
      catalog.setTag("EX", CatalogStore.TAG_LATEST, version);
    }

    @Override public void close() { provider.close(); }
  }

  private static List<String> names(JsonNode node) {
    List<String> names = new ArrayList<>();
    node.fieldNames().forEachRemaining(names::add);
    return names;
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
