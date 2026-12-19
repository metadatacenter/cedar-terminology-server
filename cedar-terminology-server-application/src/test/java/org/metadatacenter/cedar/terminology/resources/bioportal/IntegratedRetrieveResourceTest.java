package org.metadatacenter.cedar.terminology.resources.bioportal;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.GenericType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.SearchResult;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.cedar.terminology.resources.FakeBioPortal.*;

/** The public offset adapter over production retrieval and a deterministic upstream. */
class IntegratedRetrieveResourceTest extends AbstractTerminologyServerResourceTest {
  @Test
  void offsetsCrossTheBoundaryBetweenThreeEnumeratedTermsAndFourOntologyTerms() {
    ObjectNode constraints = mapper.createObjectNode();
    for (String name : List.of("classes", "ontologies", "branches", "valueSets")) constraints.putArray(name);
    var classes = constraints.putArray("classes");
    for (int i = 0; i < 3; i++) classes.addObject().put("uri", "http://fixture/A" + i)
        .put("prefLabel", "A" + i).put("label", "A" + i).put("type", "OntologyClass").put("source", ONTOLOGY);
    constraints.putArray("ontologies").addObject().put("uri", "http://data.bioontology.org/ontologies/" + ONTOLOGY)
        .put("acronym", ONTOLOGY).put("name", ONTOLOGY);
    List<String> expected = List.of("http://fixture/A0", "http://fixture/A1", "http://fixture/A2", ROOT, ORGAN, TISSUE, HEART);
    for (int limit : List.of(1, 2, 3, 4, 8)) {
      List<String> walked = new ArrayList<>();
      for (int offset = 0; offset <= expected.size() + 1; offset++) {
        var result = retrieve(constraints, limit, offset);
        assertPaging(result, 7, limit, offset);
        var ids = result.getCollection().stream().map(SearchResult::getLdId).toList();
        assertEquals(expected.subList(Math.min(offset, 7), Math.min(offset + limit, 7)), ids,
            "offset=" + offset + ", limit=" + limit);
        if (offset % limit == 0) walked.addAll(ids);
      }
      assertEquals(expected, walked);
    }
  }

  /** A branch without an operator is is-a and offers its root ahead of its descendants; descendant-of does not. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"-1,", "0,", "1,", "2,",
      "-1,descendant-of", "0,descendant-of", "1,descendant-of", "2,descendant-of"})
  void depthLimitsCountsAndWindowsBeforeCombiningSources(int depth, @org.jspecify.annotations.Nullable String operator) {
    ObjectNode constraints = mapper.createObjectNode();
    for (String name : List.of("classes", "ontologies", "branches", "valueSets")) constraints.putArray(name);
    var branch = constraints.putArray("branches").addObject().put("uri", ORGANISM).put("acronym", VIRUSES);
    if (depth >= 0) branch.put("maxDepth", depth);
    if (operator != null) branch.put("operator", operator);
    List<String> descendants = depth == 1 ? List.of(VIRUS, BACTERIUM)
        : depth == 2 ? List.of(VIRUS, CORONAVIRUS, INFLUENZA_VIRUS, BACTERIUM)
        : List.of(VIRUS, CORONAVIRUS, HUMAN_CORONAVIRUS, BAT_CORONAVIRUS, INFLUENZA_VIRUS, BACTERIUM);
    for (boolean mixed : List.of(false, true)) {
      ObjectNode selected = constraints.deepCopy();
      List<String> expected = new ArrayList<>();
      if (mixed) {
        selected.putArray("classes").addObject().put("uri", ROOT).put("source", ONTOLOGY)
            .put("prefLabel", "Root").put("label", "Root").put("type", "OntologyClass");
        expected.add(ROOT);
      }
      if (operator == null) expected.add(ORGANISM);
      expected.addAll(descendants);
      for (int limit : List.of(1, 2, 3)) {
        List<String> walked = new ArrayList<>();
        for (int offset = 0; offset <= expected.size(); offset++) {
          var result = retrieve(selected, limit, offset);
          assertPaging(result, expected.size(), limit, offset);
          var ids = result.getCollection().stream().map(SearchResult::getLdId).toList();
          assertEquals(expected.subList(offset, Math.min(offset + limit, expected.size())), ids);
          if (offset % limit == 0) walked.addAll(ids);
        }
        assertEquals(expected, walked);
        assertEquals(operator == null, walked.contains(ORGANISM), "only an is-a branch offers its root");
      }
      for (String iri : expected) {
        ObjectNode verification = mapper.createObjectNode().put("termIri", iri);
        verification.set("valueConstraints", selected);
        try (Response response = request(baseUrlBp + "/validate-term").post(Entity.json(verification))) {
          assertEquals(200, response.getStatus());
          assertEquals("passed", response.readEntity(com.fasterxml.jackson.databind.JsonNode.class).path("status").asText(), iri);
        }
      }
    }
  }

  private static PagedResults<SearchResult> retrieve(ObjectNode constraints, int limit, int offset) {
    ObjectNode body = mapper.createObjectNode().put("limit", limit).put("offset", offset);
    body.set("valueConstraints", constraints);
    try (Response response = request(baseUrlBpIntegratedRetrieve).post(Entity.json(body))) {
      assertEquals(200, response.getStatus(), () -> response.readEntity(String.class));
      return response.readEntity(new GenericType<>() {});
    }
  }
}
