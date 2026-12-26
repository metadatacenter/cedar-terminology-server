package org.metadatacenter.terms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.research.ConstraintEvaluator;
import org.metadatacenter.terms.store.SnapshotStore;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Every surface that reads a composed coded rule admits the same terms: integrated search, integrated retrieval,
 * exact verification and offline evaluation. Each case is a composed rule and the set it admits, checked on all four;
 * each refusal is checked on all four too, and none of them may answer as though an operand it could not read were
 * absent.
 *
 * <p>The fixture holds two branches that share members, one obsolete term below the first, an unrelated control
 * term, and a second vocabulary that holds two of the same terms.
 */
class ComposedConstraintAgreementTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String EX = "EX";
  private static final String BASE = "https://example.org/";
  private static final String VC = "https://repo.metadatacenter.org/value-constraints/";
  private static final List<String> TERMS = List.of("R1", "R2", "A", "B", "C", "D", "E", "F", "O");
  private static final Map<String, String> LABELS = Map.of("R1", "first root", "R2", "second root",
      "A", "alpha cell", "B", "beta cell", "C", "gamma cell", "D", "delta cell", "E", "epsilon control",
      "F", "phi cell", "O", "omicron cell");
  private static final Set<String> UNIVERSE = new LinkedHashSet<>();

  static {
    TERMS.forEach(t -> UNIVERSE.add(BASE + t));
    UNIVERSE.add(BASE + "absent");
  }

  private SnapshotStore store;
  private SnapshotStore other;
  private SqliteTerminologyService service;
  private TermMembershipVerifier verifier;
  private ConstraintEvaluator evaluator;

  @BeforeEach
  void build() throws Exception {
    store = SnapshotStore.openInMemory();
    store.initSchema();
    for (String term : TERMS) store.addConcept(BASE + term, LABELS.get(term), term.equals("O"), null);
    for (String child : List.of("A", "B", "D", "O")) store.addEdge(BASE + child, BASE + "R1", "subclass");
    for (String child : List.of("A", "B", "C", "D", "F")) store.addEdge(BASE + child, BASE + "R2", "subclass");
    store.materialize();
    other = SnapshotStore.openInMemory();
    other.initSchema();
    other.addConcept(BASE + "A", "alpha cell");
    other.addConcept(BASE + "C", "gamma cell");
    other.materialize();
    SqliteTerminologyService.SnapshotProvider provider = new SqliteTerminologyService.SnapshotProvider() {
      @Override public boolean supportsVersionPins() { return true; }
      @Override public Optional<SnapshotStore> forOntology(@Nullable String ontology) { return forOntology(ontology, null); }
      @Override public Optional<SnapshotStore> forOntology(@Nullable String ontology, @Nullable String version) {
        boolean current = version == null || version.equals("latest") || version.equals("v1");
        if (!current) return Optional.empty();
        return EX.equals(ontology) ? Optional.of(store) : "OT".equals(ontology) ? Optional.of(other) : Optional.empty();
      }
    };
    service = new SqliteTerminologyService(provider);
    verifier = new TermMembershipVerifier(provider, null);
    evaluator = new ConstraintEvaluator(provider, 10_000);
  }

  @AfterEach
  void close() throws Exception {
    store.close();
    other.close();
  }

  /* --- Operand builders, in the keys a bound field's snapshot uses. --- */

  private static String term(String name) {
    return "{\"type\":\"class\",\"sourceAcronym\":\"EX\",\"termIri\":\"" + BASE + name + "\",\"termType\":\"class\","
        + "\"termLabel\":\"" + LABELS.getOrDefault(name, name) + "\"}";
  }

  private static String branch(String root) {
    return "{\"type\":\"branch\",\"sourceAcronym\":\"EX\",\"sourceName\":\"Example\",\"termBaseIri\":\"" + BASE + root
        + "\",\"termBaseLabel\":\"" + root + "\",\"operator\":\"descendant-of\"}";
  }

  private static String ontology(String acronym) {
    return "{\"type\":\"ontology\",\"sourceAcronym\":\"" + acronym + "\",\"sourceName\":\"" + acronym + "\"}";
  }

  private static String both(String... operands) {
    return "{\"type\":\"intersection\",\"of\":[" + String.join(",", operands) + "]}";
  }

  private static String ref(String name, @Nullable String resolved) {
    return "{\"type\":\"reference\",\"id\":\"" + VC + name + "\",\"version\":\"1.0.0\""
        + (resolved == null ? "" : ",\"resolved\":" + resolved) + "}";
  }

  private static String rule(boolean includeInactive, List<String> values, List<String> exclude) {
    return "{\"includeInactive\":" + includeInactive + ",\"values\":[" + String.join(",", values) + "]"
        + (exclude.isEmpty() ? "" : ",\"exclude\":[" + String.join(",", exclude) + "]") + "}";
  }

  private static String rule(List<String> values, List<String> exclude) {
    return rule(false, values, exclude);
  }

  private static Set<String> iris(String... names) {
    return Arrays.stream(names).map(n -> BASE + n).collect(Collectors.toCollection(TreeSet::new));
  }

  private static Set<String> ids(PagedResults<SearchResult> page) {
    return page.getCollection().stream().map(r -> requireNonNull(r.getLdId())).collect(Collectors.toCollection(TreeSet::new));
  }

  /* --- The four surfaces. --- */

  private void assertAgreement(String rule, Set<String> expected) throws Exception {
    ValueConstraints constraints = JSON.readValue(rule, ValueConstraints.class);
    Set<String> verified = new TreeSet<>();
    for (String iri : UNIVERSE) {
      TermVerification verdict = verifier.verify(iri, constraints, "");
      assertNotEquals("unavailable", verdict.status(), () -> iri + ": " + verdict.message());
      if (verdict.status().equals("passed")) verified.add(iri);
    }
    assertEquals(expected, verified, "validate-term");
    PagedResults<SearchResult> searched = service.integratedSearch(Optional.empty(), constraints, 1, 100, "", null);
    assertEquals(expected, ids(searched), "integrated-search");
    assertEquals(expected.size(), searched.getTotalCount());
    assertEquals(expected, ids(service.integratedRetrieve(constraints, 1, 100, "")), "integrated-retrieve");
    ConstraintEvaluator.Expansion expansion = evaluator.evaluate(JSON.readTree(rule), Map.of(EX, "v1", "OT", "v1"),
        List.copyOf(UNIVERSE), null);
    assertEquals("complete", expansion.status(), expansion.diagnostics().toString());
    assertEquals(expected, new TreeSet<>(expansion.members().keySet()), "evaluator");
    expansion.checks().forEach((iri, check) -> assertEquals(expected.contains(iri) ? "passed" : "failed",
        check.verification().status(), iri));
  }

  /** No surface may answer: search and retrieval refuse with {@code refusal}, verification and evaluation say why. */
  private void assertFailsClosed(String rule, Class<? extends Exception> refusal) throws Exception {
    ValueConstraints constraints = JSON.readValue(rule, ValueConstraints.class);
    for (String iri : UNIVERSE) {
      assertEquals("unavailable", verifier.verify(iri, constraints, "").status(), iri);
    }
    assertThrows(refusal, () -> service.integratedSearch(Optional.empty(), constraints, 1, 100, "", null));
    assertThrows(refusal, () -> service.integratedSearch(Optional.of("cell"), constraints, 1, 100, "", null));
    assertThrows(refusal, () -> service.integratedRetrieve(constraints, 1, 100, ""));
    ConstraintEvaluator.Expansion expansion = evaluator.evaluate(JSON.readTree(rule), Map.of(EX, "v1"),
        List.copyOf(UNIVERSE), null);
    assertNotEquals("complete", expansion.status());
    assertTrue(expansion.members().isEmpty(), "no member of a rule with an unreadable operand is reported");
    assertFalse(expansion.diagnostics().isEmpty());
    for (String iri : UNIVERSE) {
      assertEquals("unresolved", expansion.decision(iri));
      assertEquals("unavailable", requireNonNull(expansion.checks().get(iri)).verification().status());
    }
  }

  /* --- The contract. --- */

  @Test
  void theMembershipContractHoldsOnEverySurface() throws Exception {
    JsonNode contract;
    try (InputStream input = getClass().getResourceAsStream("/contracts/value-constraints/composition/membership.json")) {
      contract = JSON.readTree(requireNonNull(input));
    }
    assertEquals("subtract(union(intersect(branch,approved),control),withdrawn)", contract.path("operation").asText());
    List<String> approved = new ArrayList<>();
    contract.path("approved").forEach(t -> approved.add(term(t.asText())));
    List<String> control = new ArrayList<>();
    contract.path("control").forEach(t -> control.add(term(t.asText())));
    int cases = 0;
    for (JsonNode example : contract.path("cases")) {
      Set<String> branchTerms = new TreeSet<>();
      example.path("branch").forEach(t -> branchTerms.add(t.asText()));
      String root = branchTerms.equals(Set.of("A", "B", "D")) ? "R1"
          : branchTerms.equals(Set.of("A", "B", "C", "D", "F")) ? "R2" : null;
      assertNotNull(root, "the fixture holds a branch for " + branchTerms);
      String withdrawn;
      if (example.path("withdrawn").isNull()) {
        withdrawn = ref("withdrawn", null);
      } else {
        List<String> removed = new ArrayList<>();
        example.path("withdrawn").forEach(t -> removed.add(term(t.asText())));
        withdrawn = ref("withdrawn", rule(removed, List.of()));
      }
      List<String> values = new ArrayList<>();
      values.add(both(branch(root), ref("approved", rule(approved, List.of()))));
      values.addAll(control);
      String composed = rule(values, List.of(withdrawn));
      JsonNode expected = example.path("expected");
      if (expected.isTextual()) {
        assertEquals("unresolved", expected.asText());
        assertFailsClosed(composed, UnresolvedReferenceException.class);
      } else {
        String[] names = new String[expected.size()];
        for (int i = 0; i < names.length; i++) names[i] = expected.get(i).asText();
        assertAgreement(composed, iris(names));
      }
      cases++;
    }
    assertEquals(4, cases);
  }

  /* --- Union with top-level exclusions. --- */

  @Test
  void eachKindOfExclusionRemovesExactlyWhatItAdmits() throws Exception {
    assertAgreement(rule(List.of(branch("R2")), List.of()), iris("A", "B", "C", "D", "F"));
    assertAgreement(rule(List.of(branch("R2")), List.of(term("B"))), iris("A", "C", "D", "F"));
    assertAgreement(rule(List.of(branch("R2")), List.of(branch("R1"))), iris("C", "F"));
    assertAgreement(rule(List.of(branch("R2")), List.of(ontology("OT"))), iris("B", "D", "F"));
    assertAgreement(rule(List.of(branch("R2")), List.of(both(branch("R1"), branch("R2")))), iris("C", "F"));
    assertAgreement(rule(List.of(branch("R2")), List.of(ref("drop", rule(List.of(term("F")), List.of())))),
        iris("A", "B", "C", "D"));
    assertAgreement(rule(List.of(branch("R2"), term("E")), List.of(term("A"), term("E"))), iris("B", "C", "D", "F"));
  }

  /* --- One-level intersections. --- */

  @Test
  void anIntersectionAdmitsWhatEveryOperandAdmits() throws Exception {
    assertAgreement(rule(List.of(both(branch("R2"), term("C"))), List.of()), iris("C"));
    assertAgreement(rule(List.of(both(branch("R1"), term("C"))), List.of()), iris());
    assertAgreement(rule(List.of(both(branch("R1"), branch("R2"))), List.of()), iris("A", "B", "D"));
    assertAgreement(rule(List.of(both(branch("R2"), ref("approved", rule(List.of(term("A"), term("F"), term("E")),
        List.of())))), List.of()), iris("A", "F"));
    assertAgreement(rule(List.of(both(ontology("OT"), branch("R2"))), List.of()), iris("A", "C"));
    assertAgreement(rule(List.of(both(ontology(EX), ontology("OT"))), List.of(term("A"))), iris("C"));
  }

  /* --- References. --- */

  @Test
  void aChainOfResolvedReferencesIsEvaluatedThroughout() throws Exception {
    String c = ref("c", rule(List.of(branch("R1")), List.of()));
    String b = ref("b", rule(List.of(c), List.of(term("D"))));
    String a = ref("a", rule(List.of(b, term("E")), List.of()));
    assertAgreement(rule(List.of(a), List.of()), iris("A", "B", "E"));
    assertAgreement(rule(List.of(a), List.of(term("E"), ref("x", rule(List.of(term("A")), List.of())))), iris("B"));
    assertAgreement(rule(List.of(both(a, branch("R2"))), List.of()), iris("A", "B"));
  }

  /* --- includeInactive, each rule its own. --- */

  @Test
  void aReferencedRuleKeepsItsOwnFlagAndTheReferringRuleAppliesItsOwn() throws Exception {
    String admitsInactive = ref("child", rule(true, List.of(branch("R1")), List.of()));
    String admitsNone = ref("child", rule(false, List.of(branch("R1")), List.of()));
    assertAgreement(rule(false, List.of(admitsInactive), List.of()), iris("A", "B", "D"));
    assertAgreement(rule(true, List.of(admitsNone), List.of()), iris("A", "B", "D"));
    assertAgreement(rule(true, List.of(admitsInactive), List.of()), iris("A", "B", "D", "O"));
    assertAgreement(rule(false, List.of(admitsNone), List.of()), iris("A", "B", "D"));
    assertAgreement(rule(true, List.of(branch("R1")), List.of()), iris("A", "B", "D", "O"));
    assertAgreement(rule(true, List.of(term("O")), List.of()), iris("O"));
    assertAgreement(rule(false, List.of(term("O")), List.of()), iris());
    // An inactive term the referring rule drops cannot pass through an intersection either.
    assertAgreement(rule(false, List.of(both(admitsInactive, branch("R1"))), List.of()), iris("A", "B", "D"));
    assertAgreement(rule(true, List.of(both(admitsInactive, ref("all", rule(true, List.of(ontology(EX)), List.of())))),
        List.of()), iris("A", "B", "D", "O"));
    // A referenced rule that admits no inactive term removes nothing inactive when it is an exclusion.
    assertAgreement(rule(true, List.of(branch("R1")), List.of(ref("gone", rule(false, List.of(term("O")), List.of())))),
        iris("A", "B", "D", "O"));
    assertAgreement(rule(true, List.of(branch("R1")), List.of(ref("gone", rule(true, List.of(term("O")), List.of())))),
        iris("A", "B", "D"));
  }

  /* --- Fail closed. --- */

  /** A caDSR permissible value, which its own list defines and no vocabulary holds. */
  @Test
  void anAnswerItsOwnListDefinesIsAdmittedOnEverySurface() throws Exception {
    String alive = "https://repo.metadatacenter.org/cadsr/value-domains/1/codes/Alive";
    String dead = "https://repo.metadatacenter.org/cadsr/value-domains/1/codes/Dead";
    String entry = "{\"type\":\"class\",\"sourceAcronym\":\"LOCAL\",\"termIri\":\"%s\",\"termType\":\"value\","
        + "\"termLabel\":\"%s\"}";
    String both = rule(List.of(entry.formatted(alive, "ALIVE"), entry.formatted(dead, "DEAD")), List.of());
    String composed = rule(List.of(ref("cde", both), term("A")), List.of(entry.formatted(dead, "DEAD")));
    Set<String> expected = new TreeSet<>(iris("A"));
    expected.add(alive);
    ValueConstraints constraints = JSON.readValue(composed, ValueConstraints.class);

    assertEquals("passed", verifier.verify(alive, constraints, "").status());
    assertEquals("failed", verifier.verify(dead, constraints, "").status());
    assertEquals(expected, ids(service.integratedSearch(Optional.empty(), constraints, 1, 100, "", null)));
    assertEquals(Set.of(alive), ids(service.integratedSearch(Optional.of("aliv"), constraints, 1, 100, "", null)));
    assertEquals(Set.of(alive), ids(service.integratedSearch(Optional.of(alive), constraints, 1, 100, "", null)));
    assertEquals(expected, ids(service.integratedRetrieve(constraints, 1, 100, "")));
    var expansion = evaluator.evaluate(JSON.readTree(composed), Map.of(EX, "v1"), List.of(alive, dead), null);
    assertEquals("complete", expansion.status(), expansion.diagnostics().toString());
    assertEquals(expected, new TreeSet<>(expansion.members().keySet()));
    assertEquals("passed", requireNonNull(expansion.checks().get(alive)).verification().status());
    assertEquals("failed", requireNonNull(expansion.checks().get(dead)).verification().status());
  }

  @Test
  void anUnresolvedReferenceAnywhereFailsEverySurface() throws Exception {
    assertFailsClosed(rule(List.of(branch("R2")), List.of(ref("withdrawn", null))), UnresolvedReferenceException.class);
    assertFailsClosed(rule(List.of(both(branch("R2"), ref("approved", null))), List.of()),
        UnresolvedReferenceException.class);
    assertFailsClosed(rule(List.of(ref("outer", rule(List.of(branch("R1")), List.of(ref("inner", null))))), List.of()),
        UnresolvedReferenceException.class);
  }

  @Test
  void anUnreadableSourceInAnExclusionOrIntersectionFailsEverySurface() throws Exception {
    assertFailsClosed(rule(List.of(branch("R2")), List.of(ontology("MISSING"))), UnsupportedConstraintException.class);
    assertFailsClosed(rule(List.of(both(branch("R2"), ontology("MISSING"))), List.of()),
        UnsupportedConstraintException.class);
    String unheld = term("B").replace("}", ",\"version\":{\"id\":\"v9\"}}");
    assertFailsClosed(rule(List.of(branch("R2")), List.of(unheld)), PinnedVersionUnavailableException.class);
    assertFailsClosed(rule(List.of(branch("R2")), List.of(branch("nowhere"))), UnresolvedConstraintException.class);
  }

  /* --- Search: text, order and the window. --- */

  @Test
  void searchFiltersByTextAndOrdersExactThenActiveThenClosest() throws Exception {
    ValueConstraints constraints = JSON.readValue(rule(true, List.of(branch("R1"), term("E")), List.of(term("B"))),
        ValueConstraints.class);
    assertEquals(List.of(BASE + "A"), service.integratedSearch(Optional.of("alpha"), constraints, 1, 10, "", null)
        .getCollection().stream().map(SearchResult::getLdId).toList());
    assertEquals(List.of(BASE + "E"), service.integratedSearch(Optional.of("epsilon"), constraints, 1, 10, "", null)
        .getCollection().stream().map(SearchResult::getLdId).toList());
    assertEquals(List.of(), service.integratedSearch(Optional.of("beta"), constraints, 1, 10, "", null).getCollection());
    List<String> browse = service.integratedRetrieve(constraints, 1, 10, "").getCollection().stream()
        .map(SearchResult::getPrefLabel).toList();
    assertEquals(List.of("alpha cell", "delta cell", "epsilon control", "omicron cell"), browse,
        "active terms by label, then the inactive one");
    List<String> exact = service.integratedSearch(Optional.of(BASE + "D"), constraints, 1, 10, "", null)
        .getCollection().stream().map(SearchResult::getLdId).toList();
    assertEquals(BASE + "D", exact.get(0));
    PagedResults<SearchResult> second = service.integratedSearch(Optional.empty(), constraints, 2, 2, "", null);
    assertEquals(4, second.getTotalCount());
    assertEquals(List.of("epsilon control", "omicron cell"),
        second.getCollection().stream().map(SearchResult::getPrefLabel).toList());
  }

  @Test
  void aCandidateWindowThatOverflowsReportsACappedCount() throws Exception {
    try (SnapshotStore big = SnapshotStore.openInMemory()) {
      big.initSchema();
      big.addConcept(BASE + "BIG", "big root");
      for (int i = 0; i < IntegratedSearchWindow.WINDOW + 5; i++) {
        big.addConcept(BASE + "n" + i, "member " + i);
        big.addEdge(BASE + "n" + i, BASE + "BIG", "subclass");
      }
      big.materialize();
      SqliteTerminologyService large = new SqliteTerminologyService(source -> Optional.of(big));
      ValueConstraints constraints = JSON.readValue(rule(List.of(branch("BIG").replace("\"EX\"", "\"BIGO\"")),
          List.of(term("n0").replace("\"EX\"", "\"BIGO\""))), ValueConstraints.class);
      PagedResults<SearchResult> page = large.integratedSearch(Optional.empty(), constraints, 1, 10, "", null);
      assertEquals(true, page.getCountCapped());
      assertEquals(IntegratedSearchWindow.WINDOW - 1, page.getTotalCount());
    }
  }

  /* --- Routing. --- */

  @Test
  void theRouterAnswersAComposedRuleLocallyAndNeverFallsBackToBioPortal() throws Exception {
    ITerminologyService remote = (ITerminologyService) java.lang.reflect.Proxy.newProxyInstance(
        ITerminologyService.class.getClassLoader(), new Class<?>[]{ITerminologyService.class},
        (proxy, method, args) -> { throw new AssertionError("BioPortal was asked: " + method.getName()); });
    ValueConstraints constraints = JSON.readValue(rule(List.of(branch("R2")), List.of(term("B"))), ValueConstraints.class);
    RoutingTerminologyService router = new RoutingTerminologyService(remote, service, EX::equals);
    assertEquals(iris("A", "C", "D", "F"), ids(router.integratedSearch(Optional.empty(), constraints, 1, 100, "", null)));
    assertEquals(iris("A", "C", "D", "F"), ids(router.integratedRetrieve(constraints, 1, 100, "")));

    // An answer its own list defines names no vocabulary, so there is none for the router to require.
    ValueConstraints listed = JSON.readValue(rule(List.of(term("A"), "{\"type\":\"class\",\"sourceAcronym\":\"LOCAL\","
        + "\"termIri\":\"" + BASE + "yes\",\"termType\":\"value\",\"termLabel\":\"Yes\"}"), List.of()), ValueConstraints.class);
    assertEquals(iris("A", "yes"), ids(router.integratedSearch(Optional.empty(), listed, 1, 100, "", null)));

    RoutingTerminologyService narrow = new RoutingTerminologyService(remote, service, "OT"::equals);
    assertThrows(UnsupportedConstraintException.class,
        () -> narrow.integratedSearch(Optional.empty(), constraints, 1, 100, "", null));
    assertThrows(UnsupportedConstraintException.class, () -> narrow.integratedRetrieve(constraints, 1, 100, ""));
    ValueConstraints pinned = JSON.readValue(rule(List.of(branch("R2").replace("}", ",\"version\":{\"id\":\"v1\"}}")),
        List.of()), ValueConstraints.class);
    assertThrows(PinnedVersionUnavailableException.class,
        () -> narrow.integratedSearch(Optional.empty(), pinned, 1, 100, "", null));

    RoutingTerminologyService remoteOnly = new RoutingTerminologyService(remote);
    assertThrows(UnsupportedConstraintException.class,
        () -> remoteOnly.integratedSearch(Optional.empty(), constraints, 1, 100, "", null));

    ValueConstraints unresolved = JSON.readValue(rule(List.of(branch("R2")), List.of(ref("x", null))),
        ValueConstraints.class);
    assertThrows(UnresolvedReferenceException.class,
        () -> router.integratedSearch(Optional.empty(), unresolved, 1, 100, "", null));
  }

  @Test
  void aLocalBackendThatCannotServeTheShapeRefusesRatherThanFallingBack() throws Exception {
    ITerminologyService remote = (ITerminologyService) java.lang.reflect.Proxy.newProxyInstance(
        ITerminologyService.class.getClassLoader(), new Class<?>[]{ITerminologyService.class},
        (proxy, method, args) -> { throw new AssertionError("BioPortal was asked: " + method.getName()); });
    ITerminologyService partial = (ITerminologyService) java.lang.reflect.Proxy.newProxyInstance(
        ITerminologyService.class.getClassLoader(), new Class<?>[]{ITerminologyService.class},
        (proxy, method, args) -> { throw new UnsupportedOperationException("not here"); });
    ValueConstraints constraints = JSON.readValue(rule(List.of(branch("R2")), List.of()), ValueConstraints.class);
    RoutingTerminologyService router = new RoutingTerminologyService(remote, partial, EX::equals);
    UnsupportedConstraintException refusal = assertThrows(UnsupportedConstraintException.class,
        () -> router.integratedSearch(Optional.empty(), constraints, 1, 100, "", null));
    assertEquals("not here", refusal.getMessage());
  }

  @Test
  void theBioPortalAdapterRefusesAComposedRule() throws Exception {
    TerminologyService bioPortal = new TerminologyService("http://127.0.0.1:1/", 100, 100);
    ValueConstraints constraints = JSON.readValue(rule(List.of(branch("R2")), List.of()), ValueConstraints.class);
    assertThrows(UnsupportedConstraintException.class,
        () -> bioPortal.integratedSearch(Optional.empty(), constraints, 1, 10, "key", null));
    assertThrows(UnsupportedConstraintException.class, () -> bioPortal.integratedRetrieve(constraints, 1, 10, "key"));
  }
}
