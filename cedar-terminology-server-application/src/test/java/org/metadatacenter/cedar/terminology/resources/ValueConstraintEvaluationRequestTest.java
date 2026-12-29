package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.evaluation.ValueConstraintDiffResponse;
import org.metadatacenter.terms.evaluation.ValueConstraintExpansionResponse;
import org.metadatacenter.util.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the expansion and diff routes answer before any terminology is read: a malformed request is refused with 400,
 * and a server with no local store says that the answer is unavailable rather than empty.
 */
class ValueConstraintEvaluationRequestTest {

  private final ValueConstraintEvaluationResource resource = new ValueConstraintEvaluationResource();

  @BeforeEach
  void withoutALocalStore() {
    ValueConstraintEvaluationResource.injectService(null);
  }

  private static JsonNode json(String text) throws Exception {
    return JsonMapper.STRICT_MAPPER.readTree(text.replace('\'', '"'));
  }

  @Test
  void anExpansionWithoutALocalStoreIsUnavailableAndKeepsThePageAskedFor() throws Exception {
    Response response = resource.expand(json("{'valueConstraints':{'ontologies':[{'acronym':'HP'}]},'count':7,"
        + "'offset':3,'filter':null,'lang':'pt-BR','activeOnly':true}"));
    assertEquals(200, response.getStatus());
    ValueConstraintExpansionResponse answer = (ValueConstraintExpansionResponse) response.getEntity();
    assertEquals("unavailable", answer.status());
    assertEquals(7, answer.limit());
    assertEquals(3, answer.offset());
    assertTrue(answer.members().isEmpty());
    assertTrue(answer.diagnostics().get(0).contains("local terminology store"), answer.diagnostics().toString());
  }

  @Test
  void aDiffWithoutALocalStoreIsUnavailable() throws Exception {
    Response response = resource.diff(json("{'before':{},'after':{'ontologies':[{'acronym':'HP'}]},'lang':null}"));
    assertEquals(200, response.getStatus());
    ValueConstraintDiffResponse answer = (ValueConstraintDiffResponse) response.getEntity();
    assertEquals("unavailable", answer.status());
    assertFalse(answer.totalCapped());
  }

  @Test
  void aBodyThatIsNotAnObjectIsRefused() throws Exception {
    assertEquals(400, resource.expand(null).getStatus());
    assertEquals(400, resource.diff(null).getStatus());
    assertEquals(400, resource.expand(json("[]")).getStatus());
    assertEquals(400, resource.diff(json("{'before':[],'after':{}}")).getStatus());
    assertEquals(400, resource.expand(json("{'valueConstraints':{},'filter':3}")).getStatus());
    assertEquals(400, resource.expand(json("{'valueConstraints':{},'offset':1.5}")).getStatus());
    assertEquals(400, resource.expand(json("{'valueConstraints':{},'includeSynonyms':'true'}")).getStatus());
    assertEquals(200, resource.expand(json("{'valueConstraints':{},'includeSynonyms':true}")).getStatus());
  }

  @Test
  void anIntersectionWithoutOfIsRefusedWithBadRequest() throws Exception {
    assertEquals(400, resource.expand(json("{'valueConstraints':{'values':[{'type':'intersection'}]}}")).getStatus());
    assertEquals(400, resource.diff(json(
        "{'before':{'values':[{'type':'intersection'}]},'after':{'ontologies':[{'acronym':'HP'}]}}")).getStatus());
  }
}
