package org.metadatacenter.terms.research;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.metadatacenter.terms.SqliteTerminologyService.SnapshotProvider;
import org.metadatacenter.terms.store.SnapshotStore;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.terms.research.ConstraintEvaluator.RootPolicy.*;

class ConstraintEvaluatorTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String BRANCH = """
      {"branches":[{"acronym":"EX","uri":"root"}]}
      """;
  private static final String UNION = """
      {"branches":[{"acronym":"EX","uri":"root","version":{"id":"old"}}],
       "classes":[{"source":"EX","uri":"a"},{"source":"EX","uri":"other"}]}
      """;
  private SnapshotStore old, next;
  private ConstraintEvaluator engine;
  private final SnapshotProvider provider = new SnapshotProvider() {
    public boolean supportsVersionPins() { return true; }
    public Optional<SnapshotStore> forOntology(String name) { throw new AssertionError("No latest"); }
    public Optional<SnapshotStore> forOntology(String name, String version) {
      if (!"EX".equals(name)) return Optional.empty();
      return Optional.ofNullable(switch (version) { case "old" -> old; case "next" -> next; default -> null; });
    }
  };

  @BeforeEach void start() throws Exception {
    old = SnapshotStore.openInMemory();
    next = SnapshotStore.openInMemory();
    for (var store : List.of(old, next)) {
      store.initSchema();
      for (String term : List.of("root", "a", "b", "c", "other"))
        store.addConcept(term, term.equals("b") && store == next ? "B" : term);
      store.addEdge("a", "root", "subclass");
      store.addEdge("b", "root", "subclass");
      store.addEdge("c", "b", "subclass");
      if (store == old) {
        store.addEdge("c", "a", "subclass");
        store.addEdge("root", "c", "subclass");
        store.addEdge("root", "root", "subclass");
      } else store.addEdge("other", "root", "subclass");
      store.materialize();
    }
    engine = new ConstraintEvaluator(provider, 100);
  }

  @AfterEach void end() throws Exception { old.close(); next.close(); }

  private ConstraintEvaluator.Expansion run(String json, String version) throws Exception {
    return engine.evaluate(JSON.readTree(json), Map.of("EX", version), INCLUSIVE,
        List.of("root", "a", "b", "c", "other", "absent"), null);
  }

  @Test void branchPolicyAndShortestPathsAreIndependentOfExactVerification() throws Exception {
    var inclusive = run(BRANCH, "old");
    assertEquals("complete", inclusive.status());
    assertEquals(List.of("root","a","c"), inclusive.members().get("c").get(0).path());
    assertTrue(inclusive.diagnostics().contains("Cycle: root -> root"));
    assertEquals(Set.of("root","a","b","c"), inclusive.members().keySet());
    inclusive.checks().forEach((iri, check) -> assertEquals(
        inclusive.members().containsKey(iri) ? "passed" : "failed", check.verification().status()));
    var strict = engine.evaluate(JSON.readTree(BRANCH), Map.of("EX","old"), DESCENDANTS,
        List.of("root"), List.of(List.of("root","a"), List.of("b"), List.of(), List.of("")));
    assertEquals("passed", strict.checks().get("root").verification().status());
    assertEquals("excluded", strict.decision("root"));
    assertEquals(Set.of("root"), ConstraintEvaluator.compare(strict, inclusive).added());
    assertEquals(Map.of("excluded",1,"included",1,"missing",2), strict.coverage().records());
    assertEquals(Map.of("excluded",1,"included",2,"missing",1), strict.coverage().occurrences());
  }

  @Test void depthValueSetsAndComparison() throws Exception {
    var direct = run(BRANCH.replace("\"uri\"", "\"maxDepth\":1,\"uri\""), "old");
    assertEquals(Set.of("root","a","b"), direct.members().keySet());
    assertEquals("failed", direct.checks().get("c").verification().status());
    var values = run(BRANCH.replace("branches","valueSets").replace("acronym","vsCollection"), "old");
    assertEquals(Set.of("a","b"), values.members().keySet());
    var diff = ConstraintEvaluator.compare(run(BRANCH, "old"), run(BRANCH, "next"));
    assertEquals(Set.of("other"), diff.added());
    assertEquals(Set.of("b"), diff.labelsChanged());
    assertEquals(Set.of("c"), diff.pathsChanged());
    assertEquals(Set.of("root","a","b","c"), diff.shared());
    assertEquals(Set.of("other"), ConstraintEvaluator.compare(run(BRANCH, "next"),run(BRANCH,"old")).removed());
  }

  @Test void exactPinsSurviveAndDuplicatesRetainTheirProvenance() throws Exception {
    var result = run(UNION, "next");
    assertEquals("old", result.sources().get(0).resolved());
    assertEquals("next", result.sources().get(1).resolved());
    assertEquals(2, result.members().get("a").size());
    assertEquals(1, result.members().get("other").size());
    assertEquals("passed", result.checks().get("other").verification().status());
  }

  @Test void upgradeOnlyTheSelectedBaselineAndPreserveOriginalPins() throws Exception {
    var input = JSON.readTree("""
        {"branches":[{"acronym":"EX","uri":"root","version":{"id":"old"}},
                     {"acronym":"EX","uri":"a","version":"next"}],
         "classes":[{"source":"EX","uri":"a","version":"old"}]}
        """);
    var change = new ConstraintEvaluator.PinUpgrade("EX","old");
    var result = engine.evaluate(input, Map.of("EX","next"), DESCENDANTS, List.of("other"), null, change);
    assertEquals("old", input.at("/branches/0/version/id").asText());
    assertEquals(List.of("old","next","old"), result.sources().stream().map(ConstraintEvaluator.Source::declared).toList());
    assertTrue(result.sources().stream().allMatch(s -> "next".equals(s.resolved())));
    assertEquals("passed", result.checks().get("other").verification().status());
    var fixed = engine.evaluate(input, Map.of("EX","next","ZZ","next"), DESCENDANTS, List.of("other"), null,
        new ConstraintEvaluator.PinUpgrade("ZZ","old"));
    assertEquals("failed", fixed.checks().get("other").verification().status());
    assertEquals(Set.of("other"), ConstraintEvaluator.compare(fixed, result).added());
    assertThrows(IllegalArgumentException.class, () -> engine.evaluate(input, Map.of("EX","latest"),
        INCLUSIVE, List.of(), null, change));
  }

  @Test void missingInputsNeverTurnIntoNegativeEvidence() throws Exception {
    var absent = run(BRANCH.replace("root","absent"), "old");
    assertEquals("unavailable", absent.status());
    assertEquals("unresolved", absent.decision("a"));
    var partial = run(UNION.replace("old","gone"), "next");
    assertEquals("partial", partial.status());
    assertEquals("unresolved", partial.decision("b"));
    assertNull(ConstraintEvaluator.compare(partial, absent).removed());
    assertEquals("unavailable", run(BRANCH, "latest").status());
    assertEquals("unavailable", run(BRANCH.replace("root", " "), "old").status());
    assertEquals("unavailable", run("{\"literals\":[{}]}", "old").status());
    assertEquals("unavailable", run(BRANCH.replace("\"uri\"", "\"iri\":\"wrong\",\"uri\""), "old").status());
    engine = new ConstraintEvaluator(provider, 2);
    assertEquals("partial", run(BRANCH, "old").status());
  }

  @Test void wholeOntologyUsesBoundedPagesAndPreservesOverlaps() throws Exception {
    var pages = old.conceptStatesAfter(null, 2);
    assertEquals(List.of("a", "b"), pages.stream().map(SnapshotStore.ConceptState::iri).toList());
    assertEquals("c", old.conceptStatesAfter("b", 2).get(0).iri());
    assertTrue(old.conceptStatesAfter("root", 2).isEmpty());
    assertThrows(IllegalArgumentException.class, () -> old.conceptStatesAfter(null, 1001));
    var json = """
        {"ontologies":[{"acronym":"EX"}],"branches":[{"acronym":"EX","uri":"root"}]}
        """;
    var expansion = run(json, "old");
    assertEquals("complete", expansion.status());
    assertEquals(5, expansion.members().size());
    assertEquals(2, expansion.members().get("a").size());
    assertEquals("passed", expansion.checks().get("other").verification().status());
    engine = new ConstraintEvaluator(provider, 3);
    assertEquals("unresolved", run(json,"old").decision("other"));
  }

  @Test void actionsOperateOnTheUnion() throws Exception {
    String actions = """
        {"branches":[{"acronym":"EX","uri":"root"}],"actions":[
         {"action":"move","termUri":"other","type":"OntologyClass","source":"EX","to":0},
         {"action":"delete","termUri":"a","type":"OntologyClass","source":"EX"}]}
        """;
    var result = run(actions,"old");
    assertEquals(Set.of("root","b","c","other"), result.members().keySet());
    assertEquals("passed", result.checks().get("other").verification().status());
    assertEquals("failed", result.checks().get("a").verification().status());
    assertEquals("included", run(actions.replace("\"other\"","\"a\""), "old").decision("a"));
  }

  @Test void distinguishMissingCodesFromKnownExclusionsAndKeepOriginalFloatingPin() throws Exception {
    var definition = JSON.readTree(BRANCH.replace("\"uri\"", "\"version\":\"latest\",\"uri\""));
    var result = engine.evaluate(definition, Map.of("EX","old"), DESCENDANTS,
        List.of("absent"), List.of(List.of("absent"), List.of("other"), List.of("a")));
    assertEquals("latest", definition.at("/branches/0/version").asText());
    assertEquals("latest", result.sources().get(0).declared());
    assertEquals("old", result.sources().get(0).resolved());
    assertEquals("failed", result.checks().get("absent").verification().status());
    assertEquals(Map.of("unresolved",1, "excluded",1, "included",1), result.coverage().records());
  }

  @Test void aSurvivingAlternativeSourceProtectsMembership() throws Exception {
    var left = run(UNION, "old");
    var right = run(UNION.replace("{\"source\":\"EX\",\"uri\":\"a\"},", ""), "old");
    var diff = ConstraintEvaluator.compare(left, right);
    assertTrue(diff.removed().isEmpty());
    assertEquals(Set.of("a"), diff.pathsChanged());
  }
}
