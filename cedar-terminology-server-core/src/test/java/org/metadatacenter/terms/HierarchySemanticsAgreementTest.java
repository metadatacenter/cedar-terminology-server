package org.metadatacenter.terms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.research.ConstraintEvaluator;
import org.metadatacenter.terms.store.SnapshotStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integrated search, integrated retrieval, the membership check behind validate-term and the offline
 * constraint evaluator all read a constraint the same way: for every operand, branch operator, depth
 * and inactive-term flag, the terms one admits are the terms each of the others admits.
 *
 * <pre>
 *              root  &lt;---------------+
 *           /   |    \                |
 *          a    b*    c               |   (a cycle: root is a child of a2x)
 *         / \         |               |
 *       a1   a2*      c1 ......... root   (c1 also has a genus edge to root, which c implies)
 *             |
 *            a2x -----------------+
 * </pre>
 *
 * A starred term is obsolete. "other" sits outside the branch.
 */
class HierarchySemanticsAgreementTest {

  private static final String BASE = "http://agree/";
  private static final String VERSION = "v1";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static SnapshotStore store;
  private static SqliteTerminologyService service;
  private static TermMembershipVerifier verifier;
  private static ConstraintEvaluator evaluator;
  private static final List<String> TERMS = List.of("root", "a", "a1", "a2", "a2x", "b", "c", "c1", "other");

  @BeforeAll
  static void build() throws Exception {
    store = SnapshotStore.openInMemory();
    store.initSchema();
    for (String term : TERMS) {
      store.addConcept(BASE + term, "Term " + term, term.equals("a2") || term.equals("b"), null);
    }
    edge("a", "root");
    edge("b", "root");
    edge("c", "root");
    edge("a1", "a");
    edge("a2", "a");
    edge("a2x", "a2");
    edge("c1", "c");
    store.addEdge(BASE + "c1", BASE + "root", SnapshotStore.GENUS_PREDICATE);
    edge("root", "a2x");
    store.materialize();
    SqliteTerminologyService.SnapshotProvider provider = new SqliteTerminologyService.SnapshotProvider() {
      @Override
      public Optional<SnapshotStore> forOntology(@Nullable String ontology) {
        return "EX".equals(ontology) ? Optional.of(store) : Optional.empty();
      }

      @Override
      public Optional<SnapshotStore> forOntology(@Nullable String ontology, @Nullable String version) {
        return version == null || VERSION.equals(version) || "latest".equals(version)
            ? forOntology(ontology) : Optional.empty();
      }

      @Override
      public boolean supportsVersionPins() {
        return true;
      }
    };
    service = new SqliteTerminologyService(provider);
    verifier = new TermMembershipVerifier(provider, null);
    evaluator = new ConstraintEvaluator(provider, 1000);
  }

  @AfterAll
  static void close() throws Exception {
    store.close();
  }

  private static void edge(String child, String parent) throws Exception {
    store.addEdge(BASE + child, BASE + parent, "rdfs:subClassOf");
  }

  static Stream<Arguments> constraints() {
    List<Arguments> out = new ArrayList<>();
    for (String operator : new String[] {null, "is-a", "descendant-of", "descendant-leaf"}) {
      for (Integer depth : new Integer[] {null, 0, 1, 2, 3}) {
        for (boolean inactive : List.of(false, true)) {
          ObjectNode branch = JSON.createObjectNode().put("acronym", "EX").put("uri", BASE + "root");
          if (operator != null) branch.put("operator", operator);
          if (depth != null) branch.put("maxDepth", depth);
          out.add(Arguments.of(field(inactive, "branches", branch)));
        }
      }
    }
    for (boolean inactive : List.of(false, true)) {
      out.add(Arguments.of(field(inactive, "ontologies", JSON.createObjectNode().put("acronym", "EX"))));
      out.add(Arguments.of(field(inactive, "valueSets",
          JSON.createObjectNode().put("vsCollection", "EX").put("uri", BASE + "a"))));
      ObjectNode classes = field(inactive, "classes", classEntry("a1"));
      classes.withArray("classes").add(classEntry("b"));
      out.add(Arguments.of(classes));
      ObjectNode mixed = field(inactive, "branches", JSON.createObjectNode().put("acronym", "EX")
          .put("uri", BASE + "a").put("operator", "descendant-leaf"));
      mixed.withArray("classes").add(classEntry("b")).add(classEntry("c"));
      out.add(Arguments.of(mixed));
      ObjectNode branches = field(inactive, "branches", JSON.createObjectNode().put("acronym", "EX")
          .put("uri", BASE + "a2").put("operator", "is-a"));
      branches.withArray("branches").add(JSON.createObjectNode().put("acronym", "EX").put("uri", BASE + "c")
          .put("operator", "descendant-of").put("maxDepth", 1));
      out.add(Arguments.of(branches));
    }
    return out.stream();
  }

  private static ObjectNode classEntry(String term) {
    return JSON.createObjectNode().put("uri", BASE + term).put("prefLabel", "Term " + term)
        .put("type", "OntologyClass").put("source", "EX");
  }

  private static ObjectNode field(boolean inactive, String kind, ObjectNode entry) {
    ObjectNode field = JSON.createObjectNode();
    for (String name : List.of("ontologies", "branches", "valueSets", "classes")) {
      field.putArray(name);
    }
    field.withArray(kind).add(entry);
    if (inactive) {
      field.put("includeInactive", true);
    }
    return field;
  }

  @ParameterizedTest
  @MethodSource("constraints")
  void searchRetrieveValidateTermAndTheEvaluatorAdmitTheSameTerms(ObjectNode field) throws Exception {
    ValueConstraints constraints = JSON.treeToValue(field, ValueConstraints.class);
    Set<String> searched = ids(service.integratedSearch(Optional.empty(), constraints, 1, 500, "", null)
        .getCollection());
    // Retrieval pages its operands one after another by offset, so a term two operands share is listed twice.
    Set<String> retrieved = new TreeSet<>();
    service.integratedRetrieve(constraints, 1, 500, "").getCollection().forEach(r -> retrieved.add(r.getLdId()));
    Set<String> verified = new TreeSet<>();
    for (String term : TERMS) {
      TermVerification answer = verifier.verify(BASE + term, constraints, "");
      assertTrue(Set.of("passed", "failed").contains(answer.status()), field + " " + term + " " + answer.status());
      if (answer.status().equals("passed")) verified.add(BASE + term);
    }
    ConstraintEvaluator.Expansion expansion = evaluator.evaluate(field, Map.of("EX", VERSION), List.of(), null);
    assertEquals("complete", expansion.status(), field.toString());
    Set<String> evaluated = new TreeSet<>(expansion.members().keySet());

    assertEquals(verified, searched, "search " + field);
    assertEquals(verified, retrieved, "retrieve " + field);
    assertEquals(verified, evaluated, "evaluator " + field);
    assertEquals("failed", verifier.verify(BASE + "absent", constraints, "").status());
  }

  private static Set<String> ids(List<SearchResult> results) {
    Set<String> out = new TreeSet<>();
    for (SearchResult result : results) {
      assertTrue(out.add(result.getLdId()), "offered once: " + result.getLdId());
    }
    return out;
  }

  private static Set<String> admitted(String json) throws Exception {
    ValueConstraints constraints = JSON.readValue(json, ValueConstraints.class);
    Set<String> out = new TreeSet<>();
    for (String term : TERMS) {
      if (verifier.verify(BASE + term, constraints, "").status().equals("passed")) out.add(term);
    }
    assertEquals(out.stream().map(t -> BASE + t).collect(java.util.stream.Collectors.toCollection(TreeSet::new)),
        ids(service.integratedSearch(Optional.empty(), constraints, 1, 500, "", null).getCollection()), json);
    return out;
  }

  private static String branch(String extra) {
    return "{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + BASE + "root\"" + extra + "}]" + "}";
  }

  @Test
  void theOperatorsReadTheBranchAsTheirNamesSay() throws Exception {
    assertEquals(Set.of("root", "a", "a1", "a2x", "c", "c1"), admitted(branch("")));
    assertEquals(admitted(branch("")), admitted(branch(",\"operator\":\"is-a\"")));
    assertEquals(Set.of("a", "a1", "a2x", "c", "c1"), admitted(branch(",\"operator\":\"descendant-of\"")));
    // a2x has root as its child through the cycle, so it is no leaf; c1's genus edge is not a direct edge.
    assertEquals(Set.of("a1", "c1"), admitted(branch(",\"operator\":\"descendant-leaf\"")));
    assertEquals(Set.of("a1", "b", "c1"),
        admitted(branch(",\"operator\":\"descendant-leaf\"").replace("}]}", "}],\"includeInactive\":true}")));
  }

  @Test
  void aDepthCountsDirectEdgesSoAGenusEdgeAnotherParentImpliesAddsNoShortcut() throws Exception {
    assertEquals(Set.of("root", "a", "c"), admitted(branch(",\"maxDepth\":1")));
    assertEquals(Set.of("a", "c"), admitted(branch(",\"maxDepth\":1,\"operator\":\"descendant-of\"")));
    assertEquals(Set.of("root", "a", "a1", "c", "c1"), admitted(branch(",\"maxDepth\":2")));
    assertEquals(Set.of("a1", "c1"), admitted(branch(",\"maxDepth\":2,\"operator\":\"descendant-leaf\"")));
  }

  @Test
  void anExplicitObsoleteClassIsAdmittedOnlyWithInactiveTerms() throws Exception {
    String obsolete = "{\"classes\":[{\"uri\":\"" + BASE + "b\",\"prefLabel\":\"Term b\",\"type\":\"OntologyClass\","
        + "\"source\":\"EX\"}]";
    assertEquals(Set.of(), admitted(obsolete + "}"));
    assertEquals(Set.of("b"), admitted(obsolete + ",\"includeInactive\":true}"));
    assertEquals("failed", verifier.verify(BASE + "b", JSON.readValue(obsolete + "}", ValueConstraints.class), "")
        .status());
  }

  @Test
  void aMoveCannotBringBackAnInactiveTerm() throws Exception {
    String moved = "{\"ontologies\":[{\"acronym\":\"EX\"}],\"actions\":[{\"action\":\"move\",\"to\":0,"
        + "\"termUri\":\"" + BASE + "b\",\"type\":\"OntologyClass\",\"source\":\"EX\"}]";
    assertEquals("failed", verifier.verify(BASE + "b", JSON.readValue(moved + "}", ValueConstraints.class), "")
        .status());
    assertEquals("passed", verifier.verify(BASE + "b",
        JSON.readValue(moved + ",\"includeInactive\":true}", ValueConstraints.class), "").status());
  }
}
