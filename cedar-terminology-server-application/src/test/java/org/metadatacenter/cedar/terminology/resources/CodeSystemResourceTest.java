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
}
