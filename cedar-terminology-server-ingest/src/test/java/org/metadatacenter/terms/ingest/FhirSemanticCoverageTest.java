package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.SnapshotStore;

import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Which parts of a FHIR CodeSystem enter a snapshot's version id, one change at a time.
 *
 * A change the model supports gives a new version id. A change outside it gives the same id, and the concept row it
 * would have affected stays as it was. Each case pins one row of the coverage table in the ontology hash decision,
 * so the table and the extractor cannot drift apart.
 */
class FhirSemanticCoverageTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String URL = "http://example.org/fhir/CodeSystem/coverage";

  /** A root with two children, one of which also nests a grandchild. */
  private static ObjectNode codeSystem() {
    ObjectNode cs = JSON.createObjectNode().put("resourceType", "CodeSystem").put("url", URL)
        .put("version", "1").put("name", "Coverage").put("status", "active").put("content", "complete")
        .put("caseSensitive", true).put("hierarchyMeaning", "is-a");
    ArrayNode top = cs.putArray("concept");
    ObjectNode root = top.addObject().put("code", "root").put("display", "Root");
    ArrayNode children = root.putArray("concept");
    children.addObject().put("code", "a").put("display", "A").put("definition", "The first.");
    ObjectNode b = children.addObject().put("code", "b").put("display", "B");
    b.putArray("concept").addObject().put("code", "c").put("display", "C");
    return cs;
  }

  private static ObjectNode concept(ObjectNode cs, String code) {
    ObjectNode root = (ObjectNode) cs.get("concept").get(0);
    if (code.equals("root")) {
      return root;
    }
    if (code.equals("c")) {
      return (ObjectNode) root.get("concept").get(1).get("concept").get(0);
    }
    return (ObjectNode) root.get("concept").get(code.equals("a") ? 0 : 1);
  }

  private static ArrayNode properties(ObjectNode concept) {
    return concept.has("property") ? (ArrayNode) concept.get("property") : concept.putArray("property");
  }

  private record Extraction(String versionId, String conceptA) {}

  private static Extraction extract(ObjectNode cs) throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      String versionId = FhirCodeSystemExtractor.extract(JSON.writeValueAsBytes(cs), store, false)
          .orElseThrow().versionId();
      String a = store.allConceptStates().stream().filter(c -> c.iri().equals(URL + "#a"))
          .map(c -> c.prefLabel() + "\t" + c.obsolete() + "\t" + c.replacedBy()).findFirst().orElseThrow();
      return new Extraction(versionId, a);
    }
  }

  private static final Extraction BASE;

  static {
    try {
      BASE = extract(codeSystem());
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static Extraction changed(Consumer<ObjectNode> change) throws Exception {
    ObjectNode cs = codeSystem();
    change.accept(cs);
    return extract(cs);
  }

  private static void assertSupported(String what, Consumer<ObjectNode> change) throws Exception {
    assertNotEquals(BASE.versionId(), changed(change).versionId(), what + " is in the version id");
  }

  private static void assertOutsideTheModel(String what, Consumer<ObjectNode> change) throws Exception {
    Extraction after = changed(change);
    assertEquals(BASE.versionId(), after.versionId(), what + " is outside the version id");
    assertEquals(BASE.conceptA(), after.conceptA(), what + " leaves the concept row unchanged");
  }

  @Test
  void codesDisplaysNestingRetirementAndSuccessorsAreInTheVersionId() throws Exception {
    assertSupported("a code", cs -> concept(cs, "c").put("code", "c2"));
    assertSupported("a display", cs -> concept(cs, "a").put("display", "A, renamed"));
    assertSupported("nesting", cs -> {
      ObjectNode c = (ObjectNode) ((ArrayNode) concept(cs, "b").get("concept")).remove(0);
      ((ArrayNode) concept(cs, "root").get("concept")).add(c);
    });
    assertSupported("status retired", cs -> properties(concept(cs, "a")).addObject()
        .put("code", "status").put("valueCode", "retired"));
    assertSupported("status deprecated", cs -> properties(concept(cs, "a")).addObject()
        .put("code", "status").put("valueCode", "deprecated"));
    assertSupported("deprecated true", cs -> properties(concept(cs, "a")).addObject()
        .put("code", "deprecated").put("valueBoolean", true));
    assertSupported("replacedBy", cs -> properties(concept(cs, "a")).addObject()
        .put("code", "replacedBy").put("valueCode", "b"));
  }

  @Test
  void selectabilityInactivityAndPropertyHierarchyAreOutsideTheModel() throws Exception {
    // Concepts a ValueSet expansion may exclude stay in the snapshot as ordinary active concepts: the FHIR coverage
    // finding measured that removing them wholesale loses expected members.
    assertOutsideTheModel("notSelectable", cs -> properties(concept(cs, "a")).addObject()
        .put("code", "notSelectable").put("valueBoolean", true));
    assertOutsideTheModel("inactive", cs -> properties(concept(cs, "a")).addObject()
        .put("code", "inactive").put("valueBoolean", true));
    assertOutsideTheModel("status inactive", cs -> properties(concept(cs, "a")).addObject()
        .put("code", "status").put("valueCode", "inactive"));
    assertOutsideTheModel("a parent property", cs -> properties(concept(cs, "a")).addObject()
        .put("code", "parent").put("valueCode", "b"));
    assertOutsideTheModel("hierarchyMeaning", cs -> cs.put("hierarchyMeaning", "grouped-by"));
    assertOutsideTheModel("another property", cs -> properties(concept(cs, "a")).addObject()
        .put("code", "effectiveDate").put("valueDateTime", "2026-01-01"));
  }

  @Test
  void definitionsDesignationsAndCaseSensitivityAreKeptBesideTheVersionId() throws Exception {
    // Served and recorded, but not identity: a definition and a designation are enrichment, and case sensitivity
    // belongs to the code mapping identity, which reports it with every code verification.
    assertOutsideTheModel("a definition", cs -> concept(cs, "a").put("definition", "Another."));
    assertOutsideTheModel("a designation", cs -> concept(cs, "a").putArray("designation").addObject()
        .put("language", "de").put("value", "A auf Deutsch"));
    assertOutsideTheModel("caseSensitive", cs -> cs.put("caseSensitive", false));
    assertOutsideTheModel("the business version", cs -> cs.put("version", "2"));
  }
}
