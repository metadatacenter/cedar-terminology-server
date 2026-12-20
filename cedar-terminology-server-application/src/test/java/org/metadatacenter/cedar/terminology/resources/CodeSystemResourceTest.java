package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.codesystem.CodeSystemRegistry;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CodeSystemResourceTest {

  @BeforeEach
  @AfterEach
  void reset() {
    CodeSystemResource.injectRegistry(null);
  }

  @Test
  void listAndBatchResolveReturnExpectedShapesAndValidateBounds() {
    CodeSystemResource resource = new CodeSystemResource();

    Response listResp = resource.list(false);
    assertEquals(200, listResp.getStatus());
    JsonNode listBody = (JsonNode) listResp.getEntity();
    assertFalse(listBody.path("registryVersion").asText().isBlank());
    assertTrue(listBody.path("curatedCount").asInt() >= 30);

    Response badNull = resource.resolve(null);
    assertEquals(400, badNull.getStatus());

    Response badEmpty = resource.resolve(new CodeSystemRegistry.ResolveRequest(List.of(), List.of()));
    assertEquals(400, badEmpty.getStatus());

    Response ok = resource.resolve(new CodeSystemRegistry.ResolveRequest(
        List.of(
            new CodeSystemRegistry.FhirToCedarRequest("http://loinc.org|2.81", null, "29463-7"),
            new CodeSystemRegistry.FhirToCedarRequest("#hacked", null, "x")),
        List.of(
            new CodeSystemRegistry.CedarToFhirRequest("bioportal", "HP", null, null,
                "http://purl.obolibrary.org/obo/HP_0001250"))));
    assertEquals(200, ok.getStatus());
    JsonNode body = (JsonNode) ok.getEntity();
    assertEquals(2, body.path("fhirToCedar").size());
    assertEquals("unheld", body.path("fhirToCedar").get(0).path("status").asText());
    assertEquals("invalid", body.path("fhirToCedar").get(1).path("status").asText());
    assertEquals("relativeSystemUri", body.path("fhirToCedar").get(1).path("reason").asText());
    assertEquals(1, body.path("cedarToFhir").size());
    assertEquals("http://purl.obolibrary.org/obo/hp.owl",
        body.path("cedarToFhir").get(0).path("canonicalSystem").asText());
    assertEquals("HP:0001250", body.path("cedarToFhir").get(0).path("code").asText());
  }

  @Test
  void batchResolveHonorsExplicitPinsConflictsUnavailableMappingsAndRenamedFrozenIris(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
    String oldUri = "https://vocab.example.org/batch";
    String nextUri = "https://next.example.org/batch";
    String slug = "ext-vocab.example.org-batch";
    String id = "1".repeat(64);
    String absent = "a".repeat(64);
    java.nio.file.Path snap = dir.resolve("snap.sqlite");
    try (var s = org.metadatacenter.terms.store.SnapshotStore.openFile(snap.toString())) {
      s.initSchema();
      s.addConcept(oldUri + "#C1", "Concept One");
      s.replaceNotations(List.of(new org.metadatacenter.terms.store.SnapshotStore.NotationRow(
          oldUri + "#C1", "skos:notation", "C1")), "captured", true, "2025");
      s.materialize();
    }
    try (var catalog = org.metadatacenter.terms.store.CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new org.metadatacenter.terms.store.CatalogStore.OntologyInfo(
          "fhir", slug, "Batch CS", oldUri, "FHIR-JSON"));
      catalog.setOntologyIri("fhir", slug, oldUri, null);
      catalog.addSnapshot(new org.metadatacenter.terms.store.CatalogStore.SnapshotInfo(
          id, slug, "1.0", "2025-01-01", "2025-01-02T00:00:00Z", "FHIR-JSON", "flat",
          1, 0, snap.toString(), "h1", "open", "fhir"));
      catalog.recordSnapshotIdentity("fhir", slug, id,
          new org.metadatacenter.terms.store.CatalogStore.SnapshotIdentity("Batch CS", oldUri, null));
      catalog.setTag("fhir", slug, org.metadatacenter.terms.store.CatalogStore.TAG_LATEST, id);
      catalog.setOntologyIri("fhir", slug, nextUri, null);

      CodeSystemResource.injectRegistry(CodeSystemRegistry.withCatalog(catalog));
      CodeSystemResource resource = new CodeSystemResource();
      var mapper = new com.fasterxml.jackson.databind.ObjectMapper();

      Response resp = resource.resolve(new CodeSystemRegistry.ResolveRequest(
          List.of(
              new CodeSystemRegistry.FhirToCedarRequest(oldUri, id, "C1"),
              new CodeSystemRegistry.FhirToCedarRequest(oldUri, id, "C1", mapper.valueToTree(absent))),
          List.of(
              new CodeSystemRegistry.CedarToFhirRequest("fhir", slug, oldUri, absent, oldUri + "#C1"),
              new CodeSystemRegistry.CedarToFhirRequest("fhir", slug, "https://wrong.example.org/", id, oldUri + "#C1"),
              new CodeSystemRegistry.CedarToFhirRequest("fhir", slug, oldUri, id, oldUri + "#C1"))));
      assertEquals(200, resp.getStatus());
      JsonNode body = (JsonNode) resp.getEntity();
      assertEquals("resolved", body.path("fhirToCedar").get(0).path("status").asText());
      assertEquals(oldUri, body.path("fhirToCedar").get(0).path("sourceIri").asText());
      assertEquals("unavailable", body.path("fhirToCedar").get(1).path("status").asText());
      assertEquals("codeMappingUnavailable", body.path("fhirToCedar").get(1).path("reason").asText());

      assertEquals("unheld", body.path("cedarToFhir").get(0).path("status").asText());
      assertTrue(body.path("cedarToFhir").get(0).path("code").isMissingNode());
      assertEquals("invalid", body.path("cedarToFhir").get(1).path("status").asText());
      assertEquals("sourceIdentityConflict", body.path("cedarToFhir").get(1).path("reason").asText());
      assertEquals("resolved", body.path("cedarToFhir").get(2).path("status").asText());
      assertEquals(oldUri, body.path("cedarToFhir").get(2).path("canonicalSystem").asText());
      assertEquals("C1", body.path("cedarToFhir").get(2).path("code").asText());
    }
  }
}
