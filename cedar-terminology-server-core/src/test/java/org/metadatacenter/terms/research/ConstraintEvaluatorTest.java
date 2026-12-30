package org.metadatacenter.terms.research;

import static java.util.Objects.requireNonNull;
import org.jspecify.annotations.Nullable;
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
    public Optional<SnapshotStore> forOntology(@Nullable String name) { throw new AssertionError("No latest"); }
    public Optional<SnapshotStore> forOntology(@Nullable String name, @Nullable String version) {
      if (!"EX".equals(name) || version == null) return Optional.empty();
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

  @Test void membershipBatchesMatchExpansionWithMixedPinsBranchesAndActions() throws Exception {
    var mixed = """
        {"ontologies":[{"acronym":"EX","version":"old"}],
         "branches":[{"acronym":"EX","uri":"root"}],
         "actions":[{"action":"delete","termUri":"a","type":"OntologyClass","source":"EX"},
                    {"action":"move","termUri":"other","type":"OntologyClass","source":"EX","to":0}]}
        """;
    for (var raw : List.of(mixed, BRANCH, UNION)) {
      for (var version : List.of("old","next")) {
        for (var policy : List.of(INCLUSIVE, DESCENDANTS)) {
          var definition = JSON.readTree(raw);
          var releases = Map.of("EX", version);
          var all = engine.evaluate(definition, releases, policy, List.of(), null);
          assertEquals("complete", all.status());
          for (var batch : List.of(List.of("root","a","absent"), List.of("b","other","c"), List.<String>of())) {
            var projected = engine.project(definition, releases, policy, batch);
            assertEquals("complete", projected.status());
            var expected = new HashSet<>(all.members().keySet());
            expected.retainAll(batch);
            assertEquals(expected, projected.included());
          }
        }
      }
    }
  }

  @Test void projectionsBoundWorkAndNeverCountMissingCompanionsAsExclusions() throws Exception {
    var small = new ConstraintEvaluator(provider, 2);
    var versions = Map.of("EX","old");
    var source = JSON.readTree("""
        {"ontologies":[{"acronym":"EX"}],"branches":[{"acronym":"EX","uri":"root"}]}
        """);
    assertNotEquals("complete", small.evaluate(source, versions, INCLUSIVE, List.of(), null).status());
    assertEquals(Set.of("c"), small.project(source, versions, DESCENDANTS, List.of("c","absent")).included());
    assertThrows(IllegalArgumentException.class, () -> small.project(source, versions, INCLUSIVE, List.of("a","b","c")));
    for (var raw : List.of("""
        {"ontologies":[{"acronym":"EX"},{"acronym":"UNKNOWN"}]}
        """, """
        {"ontologies":[{"acronym":"EX"}],"branches":[{"acronym":"EX","uri":"missing"}]}
        """)) {
      var projection = small.project(JSON.readTree(raw), versions, DESCENDANTS, List.of("a"));
      assertEquals("unresolved", projection.status());
      assertFalse(projection.diagnostics().isEmpty());
      assertNull(projection.included());
    }
    // A stored move is ignored, so one naming a source the field does not have leaves nothing unresolved.
    var moved = small.project(JSON.readTree("""
        {"ontologies":[{"acronym":"EX"}],"actions":[{"action":"move","source":"UNKNOWN","termUri":"missing"}]}
        """), versions, DESCENDANTS, List.of("a"));
    assertNotEquals("unresolved", moved.status());
    assertEquals(Set.of("a"), moved.included());
  }

  @Test void branchPolicyAndShortestPathsAreIndependentOfExactVerification() throws Exception {
    var inclusive = run(BRANCH, "old");
    assertEquals("complete", inclusive.status());
    assertEquals(List.of("root","a","c"), requireNonNull(inclusive.members().get("c")).get(0).path());
    assertTrue(inclusive.diagnostics().contains("Cycle: root -> root"));
    assertEquals(Set.of("root","a","b","c"), inclusive.members().keySet());
    inclusive.checks().forEach((iri, check) -> assertEquals(
        inclusive.members().containsKey(iri) ? "passed" : "failed", check.verification().status()));
    var strict = engine.evaluate(JSON.readTree(BRANCH), Map.of("EX","old"), DESCENDANTS,
        List.of("root"), List.of(List.of("root","a"), List.of("b"), List.of(), List.of("")));
    assertEquals("passed", requireNonNull(strict.checks().get("root")).verification().status());
    assertEquals("excluded", strict.decision("root"));
    assertEquals(Set.of("root"), ConstraintEvaluator.compare(strict, inclusive).added());
    assertEquals(Map.of("excluded",1,"included",1,"missing",2), requireNonNull(strict.coverage()).records());
    assertEquals(Map.of("excluded",1,"included",2,"missing",1), requireNonNull(strict.coverage()).occurrences());
  }

  @Test void depthDescendantsAndComparison() throws Exception {
    var direct = run(BRANCH.replace("\"uri\"", "\"maxDepth\":1,\"uri\""), "old");
    assertEquals(Set.of("root","a","b"), direct.members().keySet());
    assertEquals("failed", requireNonNull(direct.checks().get("c")).verification().status());
    var values = run(BRANCH.replace("\"uri\"", "\"maxDepth\":1,\"operator\":\"descendant-of\",\"uri\""), "old");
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
    assertEquals(2, requireNonNull(result.members().get("a")).size());
    assertEquals(1, requireNonNull(result.members().get("other")).size());
    assertEquals("passed", requireNonNull(result.checks().get("other")).verification().status());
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
    assertEquals("passed", requireNonNull(result.checks().get("other")).verification().status());
    var fixed = engine.evaluate(input, Map.of("EX","next","ZZ","next"), DESCENDANTS, List.of("other"), null,
        new ConstraintEvaluator.PinUpgrade("ZZ","old"));
    assertEquals("failed", requireNonNull(fixed.checks().get("other")).verification().status());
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
    assertEquals(2, requireNonNull(expansion.members().get("a")).size());
    assertEquals("passed", requireNonNull(expansion.checks().get("other")).verification().status());
    engine = new ConstraintEvaluator(provider, 3);
    assertEquals("unresolved", run(json,"old").decision("other"));
  }

  @Test void deletesOperateOnTheUnionAndStoredMovesAreIgnored() throws Exception {
    String actions = """
        {"branches":[{"acronym":"EX","uri":"root"}],"actions":[
         {"action":"move","termUri":"other","type":"OntologyClass","source":"EX","to":0},
         {"action":"delete","termUri":"a","type":"OntologyClass","source":"EX"}]}
        """;
    var result = run(actions,"old");
    assertEquals(Set.of("root","b","c"), result.members().keySet());
    assertEquals("failed", requireNonNull(result.checks().get("other")).verification().status());
    assertEquals("failed", requireNonNull(result.checks().get("a")).verification().status());
    assertEquals("excluded", run(actions.replace("\"other\"","\"a\""), "old").decision("a"));
  }

  @Test void distinguishMissingCodesFromKnownExclusionsAndKeepOriginalFloatingPin() throws Exception {
    var definition = JSON.readTree(BRANCH.replace("\"uri\"", "\"version\":\"latest\",\"uri\""));
    var result = engine.evaluate(definition, Map.of("EX","old"), DESCENDANTS,
        List.of("absent"), List.of(List.of("absent"), List.of("other"), List.of("a")));
    assertEquals("latest", definition.at("/branches/0/version").asText());
    assertEquals("latest", result.sources().get(0).declared());
    assertEquals("old", result.sources().get(0).resolved());
    assertEquals("failed", requireNonNull(result.checks().get("absent")).verification().status());
    assertEquals(Map.of("unresolved",1, "excluded",1, "included",1), requireNonNull(result.coverage()).records());
  }

  @Test void aSurvivingAlternativeSourceProtectsMembership() throws Exception {
    var left = run(UNION, "old");
    var right = run(UNION.replace("{\"source\":\"EX\",\"uri\":\"a\"},", ""), "old");
    var diff = ConstraintEvaluator.compare(left, right);
    assertTrue(requireNonNull(diff.removed()).isEmpty());
    assertEquals(Set.of("a"), diff.pathsChanged());
  }

  @Test void aStatedOperatorOutranksTheLegacyPolicyWhichSettlesOnlyAnUnstatedOne() throws Exception {
    var stated = BRANCH.replace("\"uri\":\"root\"", "\"uri\":\"root\",\"operator\":\"%s\"");
    for (var policy : List.of(INCLUSIVE, DESCENDANTS, DECLARED)) {
      var isA = engine.evaluate(JSON.readTree(stated.formatted("is-a")), Map.of("EX", "next"), policy, List.of(), null);
      assertEquals(Set.of("root", "a", "b", "c", "other"), isA.members().keySet(), policy.name());
      var below = engine.evaluate(JSON.readTree(stated.formatted("descendant-of")), Map.of("EX", "next"), policy,
          List.of(), null);
      assertEquals(Set.of("a", "b", "c", "other"), below.members().keySet(), policy.name());
      var leaves = engine.evaluate(JSON.readTree(stated.formatted("descendant-leaf")), Map.of("EX", "next"), policy,
          List.of(), null);
      assertEquals(Set.of("a", "c", "other"), leaves.members().keySet(), policy.name());
    }
    var unstated = JSON.readTree(BRANCH);
    assertFalse(engine.evaluate(unstated, Map.of("EX", "next"), DESCENDANTS, List.of(), null).members().containsKey("root"));
    assertTrue(engine.evaluate(unstated, Map.of("EX", "next"), INCLUSIVE, List.of(), null).members().containsKey("root"));
    assertTrue(engine.evaluate(unstated, Map.of("EX", "next"), List.of(), null).members().containsKey("root"),
        "a field without an operator reads as is-a");
  }

  @Test void anUnknownOperatorMakesTheDefinitionMalformed() throws Exception {
    var definition = JSON.readTree(BRANCH.replace("\"uri\":\"root\"", "\"uri\":\"root\",\"operator\":\"child-of\""));
    var result = engine.evaluate(definition, Map.of("EX", "next"), List.of(), null);
    assertTrue(result.members().isEmpty());
    assertTrue(result.diagnostics().contains("Malformed or unsupported constraint"), result.diagnostics().toString());
  }

  @Test void inactiveTermsJoinOnlyAFieldThatAdmitsThem() throws Exception {
    var retired = SnapshotStore.openInMemory();
    retired.initSchema();
    retired.addConcept("root", "root");
    retired.addConcept("live", "live");
    retired.addConcept("gone", "gone", true, "live");
    retired.addEdge("live", "root", "subclass");
    retired.addEdge("gone", "root", "subclass");
    retired.materialize();
    try {
      var withRetired = new ConstraintEvaluator(new SnapshotProvider() {
        public boolean supportsVersionPins() { return true; }
        public Optional<SnapshotStore> forOntology(@Nullable String name) { return Optional.empty(); }
        public Optional<SnapshotStore> forOntology(@Nullable String name, @Nullable String version) {
          return "EX".equals(name) ? Optional.of(retired) : Optional.empty();
        }
      }, 100);
      for (var raw : List.of(BRANCH, "{\"ontologies\":[{\"acronym\":\"EX\"}]}",
          "{\"classes\":[{\"source\":\"EX\",\"uri\":\"gone\"},{\"source\":\"EX\",\"uri\":\"live\"}]}")) {
        var active = withRetired.evaluate(JSON.readTree(raw), Map.of("EX", "v"), List.of(), null);
        assertFalse(active.members().containsKey("gone"), raw);
        assertTrue(active.members().containsKey("live"), raw);
        var all = withRetired.evaluate(JSON.readTree(raw.trim().replaceFirst("}$", ",\"includeInactive\":true}")),
            Map.of("EX", "v"), List.of(), null);
        assertTrue(all.members().containsKey("gone"), raw);
      }
    } finally {
      retired.close();
    }
  }

  /* --- Composed rules. --- */

  private static String branchOperand(@Nullable String version) {
    return "{\"type\":\"branch\",\"sourceAcronym\":\"EX\",\"sourceName\":\"Example\",\"termBaseIri\":\"root\","
        + "\"termBaseLabel\":\"root\",\"operator\":\"descendant-of\""
        + (version == null ? "" : ",\"version\":{\"id\":\"" + version + "\"}") + "}";
  }

  private static String classOperand(String iri) {
    return "{\"type\":\"class\",\"sourceAcronym\":\"EX\",\"termIri\":\"" + iri + "\",\"termType\":\"class\","
        + "\"termLabel\":\"" + iri + "\"}";
  }

  @Test void aComposedProjectionAndItsChecksAgreeWithTheComposedExpansion() throws Exception {
    var composed = "{\"values\":[" + branchOperand(null) + "," + classOperand("other") + "],\"exclude\":["
        + classOperand("b") + "]}";
    for (var version : List.of("old", "next")) {
      var all = run(composed, version);
      assertEquals("complete", all.status(), all.diagnostics().toString());
      assertFalse(all.members().containsKey("b"));
      assertTrue(all.members().containsKey("a"));
      assertTrue(all.members().containsKey("other"));
      all.checks().forEach((iri, check) -> assertEquals(all.members().containsKey(iri) ? "passed" : "failed",
          check.verification().status(), version + " " + iri));
      for (var batch : List.of(List.of("root", "a", "b"), List.of("c", "other", "absent"))) {
        var projected = engine.project(JSON.readTree(composed), Map.of("EX", version), batch);
        assertEquals("complete", projected.status());
        var expected = new HashSet<>(all.members().keySet());
        expected.retainAll(batch);
        assertEquals(expected, projected.included());
      }
    }
  }

  @Test void aComposedOperandKeepsItsPinAndAnUnpinnedOneTakesTheScenarioRelease() throws Exception {
    var floating = run("{\"values\":[" + branchOperand(null) + "]}", "next");
    assertTrue(floating.members().containsKey("other"), "the next release puts other below root");
    var pinned = run("{\"values\":[" + branchOperand("old") + "]}", "next");
    assertEquals("complete", pinned.status());
    assertFalse(pinned.members().containsKey("other"), "the old release does not");
    assertEquals("old", pinned.sources().get(0).resolved());
  }

  @Test void aComposedRuleThatCannotBeEvaluatedSaysWhyAndReportsNoMember() throws Exception {
    var cases = Map.of(
        "{\"values\":[{\"type\":\"union\",\"of\":[]}]}", "unsupported-operator",
        "{\"ontologies\":[{\"acronym\":\"EX\"}],\"values\":[" + branchOperand(null) + "]}", "malformed-snapshot",
        "{\"values\":[" + branchOperand(null) + "],\"exclude\":[{\"type\":\"reference\",\"id\":"
            + "\"https://repo.metadatacenter.org/value-constraints/x\",\"version\":\"1.0.0\"}]}",
        "Unresolved reference: https://repo.metadatacenter.org/value-constraints/x@1.0.0",
        "{\"values\":[" + branchOperand(null) + "],\"exclude\":[" + classOperand("a").replace("\"EX\"", "\"UNKNOWN\"")
            + "]}", "No explicit simulation release for UNKNOWN",
        "{\"values\":[{\"type\":\"intersection\",\"of\":[" + branchOperand(null) + ","
            + branchOperand(null).replace("\"root\",\"termBaseLabel", "\"missing\",\"termBaseLabel") + "]}]}",
        "Missing target: missing");
    for (var entry : cases.entrySet()) {
      var expansion = run(entry.getKey(), "old");
      assertEquals("unavailable", expansion.status(), entry.getKey());
      assertTrue(expansion.members().isEmpty());
      assertTrue(expansion.diagnostics().stream().anyMatch(d -> d.contains(entry.getValue())),
          () -> entry.getValue() + " in " + expansion.diagnostics());
      expansion.checks().values().forEach(check -> assertEquals("unresolved", check.decision()));
      var projection = engine.project(JSON.readTree(entry.getKey()), Map.of("EX", "old"), List.of("a"));
      assertEquals("unresolved", projection.status());
      assertNull(projection.included());
    }
  }

  @Test void aComposedExpansionBeyondTheLimitIsNotComplete() throws Exception {
    var small = new ConstraintEvaluator(provider, 2);
    var expansion = small.evaluate(JSON.readTree("{\"values\":[{\"type\":\"ontology\",\"sourceAcronym\":\"EX\","
        + "\"sourceName\":\"Example\"}]}"), Map.of("EX", "old"), List.of(), null);
    assertNotEquals("complete", expansion.status());
    assertTrue(expansion.diagnostics().contains("Expansion limit reached"));
  }
}
