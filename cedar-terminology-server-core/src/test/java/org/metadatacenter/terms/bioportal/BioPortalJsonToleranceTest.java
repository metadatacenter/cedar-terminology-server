package org.metadatacenter.terms.bioportal;

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.BpClass;
import org.metadatacenter.terms.bioportal.domainObjects.BpOntology;
import org.metadatacenter.terms.bioportal.domainObjects.BpProperty;
import org.metadatacenter.terms.bioportal.domainObjects.BpTreeNode;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER;
import static org.metadatacenter.util.json.JsonMapper.TOLERANT_MAPPER;

/**
 * Where this service's tolerance for BioPortal's payloads comes from.
 *
 * <p>BioPortal owns these shapes and adds fields to them without warning. Every model used to
 * carry {@code @JsonIgnoreProperties(ignoreUnknown = true)}, which made tolerance a property of
 * the class: a model nobody remembered to annotate was strict by accident. The reads already
 * named the tolerant mapper, so the annotations said nothing the read did not. These tests hold
 * the tolerance where it belongs and would fail if a read moved to the strict policy.
 */
class BioPortalJsonToleranceTest {

  private static final String CLASS_WITH_A_NEW_FIELD = """
      {"@id": "http://purl.obolibrary.org/obo/DOID_4", "prefLabel": "disease",
       "fieldBioPortalAddedLater": "and did not tell us"}
      """;

  @Test
  void aClassCarryingAFieldThisModelDoesNotKnowStillReads() throws Exception {
    BpClass read = TOLERANT_MAPPER.readValue(CLASS_WITH_A_NEW_FIELD, BpClass.class);

    assertEquals("disease", read.getPrefLabel());
  }

  @Test
  void theSameBytesAreRefusedByTheStrictPolicy() {
    assertThrows(UnrecognizedPropertyException.class,
        () -> STRICT_MAPPER.readValue(CLASS_WITH_A_NEW_FIELD, BpClass.class),
        "the tolerance must come from the mapper, or this test proves nothing");
  }

  @Test
  void pagedPropertiesUseTheReadPolicyEvenWhenTheParserHasAStrictCodec() throws Exception {
    String json = """
        {"collection":[{"@id":"http://example.org/title", "label":["title"],
          "links":{"ontology":"http://example.org/RO", "submission":"http://example.org/RO/1"}}]}
        """;
    var tree = STRICT_MAPPER.readTree(json);
    var type = new TypeReference<BpPagedResults<BpProperty>>() {};
    var read = TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(tree), type);
    assertEquals("title", read.getCollection().get(0).getPrefLabel());
    assertEquals("http://example.org/RO", requireNonNull(read.getCollection().get(0).getLinks()).getOntology());
    assertThrows(UnrecognizedPropertyException.class,
        () -> STRICT_MAPPER.readValue(TOLERANT_MAPPER.treeAsTokens(tree), type));
  }

  @Test
  void treeLinksAndNestedChildrenUseTheReadPolicyRatherThanTheParserCodec() throws Exception {
    // Exercise root links and child links independently: either codec leak must fail this test.
    for (String json : new String[]{
        """
        {"@id":"root", "prefLabel":"Root", "links":{"ontology":"RO", "submission":"new"}}
        """,
        """
        {"@id":"root", "prefLabel":"Root", "children":[
          {"@id":"child", "prefLabel":"Child", "links":{"ontology":"RO", "submission":"new"}}]}
        """}) {
      var tree = STRICT_MAPPER.readTree(json);
      BpTreeNode read = TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(tree), BpTreeNode.class);
      assertEquals("Root", read.getPrefLabel());
      BpTreeNode linked = requireNonNull(read.getChildren()).isEmpty() ? read : read.getChildren().get(0);
      assertEquals("RO", requireNonNull(linked.getLinks()).getOntology());
      assertThrows(UnrecognizedPropertyException.class,
          () -> STRICT_MAPPER.readValue(TOLERANT_MAPPER.treeAsTokens(tree), BpTreeNode.class));
    }
  }

  @Test
  void anOntologyCarryingANewFieldStillReads() throws Exception {
    String ontology = """
        {"@id": "http://data.bioontology.org/ontologies/DOID", "acronym": "DOID",
         "name": "Human Disease Ontology", "fieldBioPortalAddedLater": "and did not tell us"}
        """;

    BpOntology read = TOLERANT_MAPPER.readValue(ontology, BpOntology.class);

    assertEquals("DOID", read.getAcronym());
  }
}
