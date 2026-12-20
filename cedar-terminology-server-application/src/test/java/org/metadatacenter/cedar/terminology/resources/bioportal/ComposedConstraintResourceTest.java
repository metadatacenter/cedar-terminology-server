package org.metadatacenter.cedar.terminology.resources.bioportal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.test.TestAuthUtil;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Composed coded rules through the real HTTP stack: integrated search, integrated retrieval and exact verification
 * admit the same terms for each rule, and refuse together when a rule cannot be evaluated.
 *
 * <p>The served vocabulary holds two branches that share members, one obsolete term below the first and an
 * unrelated control term. A second vocabulary holds two of the same terms.
 */
@Tag("integration")
public class ComposedConstraintResourceTest {

  static {
    // OS-assigned ports, and a BioPortal that refuses connections: a composed rule must never reach it.
    Map<String, String> environment =
        new java.util.HashMap<>(org.metadatacenter.config.environment.CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    org.metadatacenter.config.environment.CedarEnvironmentSource.setOverride(environment);
  }

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String ONT = "COMPTEST";
  private static final String OTHER = "COMPOTHER";
  private static final String BASE = "http://composed.test/";
  private static final String VC = "https://repo.metadatacenter.org/value-constraints/";
  private static final List<String> TERMS = List.of("R1", "R2", "A", "B", "C", "D", "E", "F", "O");
  private static final Map<String, String> LABELS = Map.of("R1", "first root", "R2", "second root",
      "A", "alpha cell", "B", "beta cell", "C", "gamma cell", "D", "delta cell", "E", "epsilon control",
      "F", "phi cell", "O", "omicron cell");

  static {
    try {
      Path dir = Files.createTempDirectory("composed-it");
      Path main = dir.resolve("main.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(main.toString())) {
        s.initSchema();
        for (String term : TERMS) s.addConcept(BASE + term, LABELS.get(term), term.equals("O"), null);
        for (String child : List.of("A", "B", "D", "O")) s.addEdge(BASE + child, BASE + "R1", "rdfs:subClassOf");
        for (String child : List.of("A", "B", "C", "D", "F")) s.addEdge(BASE + child, BASE + "R2", "rdfs:subClassOf");
        s.materialize();
      }
      Path other = dir.resolve("other.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(other.toString())) {
        s.initSchema();
        s.addConcept(BASE + "A", "alpha cell");
        s.addConcept(BASE + "C", "gamma cell");
        s.materialize();
      }
      Path catalog = dir.resolve("catalog.sqlite");
      try (CatalogStore c = CatalogStore.openFile(catalog.toString())) {
        c.initSchema();
        c.upsertOntology(new CatalogStore.OntologyInfo(ONT, "Composed Test", null, "OWL"));
        c.addSnapshot(new CatalogStore.SnapshotInfo("c1", ONT, "1.0", "2025-01-01", "2025-01-01T00:00:00Z",
            "OWL", "subsumption", TERMS.size(), 9, main.toString(), "c1", "open"));
        c.setTag(ONT, CatalogStore.TAG_LATEST, "c1");
        c.upsertOntology(new CatalogStore.OntologyInfo(OTHER, "Composed Other", null, "OWL"));
        c.addSnapshot(new CatalogStore.SnapshotInfo("o1", OTHER, "1.0", "2025-01-01", "2025-01-01T00:00:00Z",
            "OWL", "subsumption", 2, 0, other.toString(), "o1", "open"));
        c.setTag(OTHER, CatalogStore.TAG_LATEST, "o1");
      }
      System.setProperty("terminologyStore.catalogPath", catalog.toString());
      System.setProperty("terminologyStore.localOntologies", ONT + "," + OTHER);
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  public static final DropwizardTestSupport<TerminologyServerConfiguration> RULE =
      new DropwizardTestSupport<>(TerminologyServerApplication.class,
          ResourceHelpers.resourceFilePath("test-config.yml"));

  private static Client client;
  private static String base;

  @BeforeAll
  public static void setUp() throws Exception {
    RULE.before();
    CedarConfig cedarConfig = CedarConfig.getInstance(
        CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_TERMINOLOGY));
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    client = ClientBuilder.newClient();
    base = "http://127.0.0.1:" + RULE.getLocalPort() + "/bioportal/";
  }

  @AfterAll
  public static void tearDown() {
    try {
      client.close();
      RULE.after();
    } finally {
      LocalStoreTestProperties.clear();
    }
  }

  /* --- Operands. --- */

  private static String term(String name) {
    return "{\"type\":\"class\",\"sourceAcronym\":\"" + ONT + "\",\"termIri\":\"" + BASE + name + "\","
        + "\"termType\":\"class\",\"termLabel\":\"" + LABELS.getOrDefault(name, name) + "\"}";
  }

  private static String branch(String root) {
    return "{\"type\":\"branch\",\"sourceAcronym\":\"" + ONT + "\",\"sourceName\":\"Composed Test\",\"termBaseIri\":\""
        + BASE + root + "\",\"termBaseLabel\":\"" + root + "\",\"operator\":\"descendant-of\"}";
  }

  private static String ontology(String acronym) {
    return "{\"type\":\"ontology\",\"sourceAcronym\":\"" + acronym + "\",\"sourceName\":\"" + acronym + "\","
        + "\"sourceUri\":\"https://data.bioontology.org/ontologies/" + acronym + "\"}";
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

  /* --- The three routes. --- */

  private record Answer(int status, JsonNode body) {}

  private static Answer post(String route, String body) {
    try (Response response = client.target(base + route).request().post(Entity.json(body))) {
      return new Answer(response.getStatus(), response.readEntity(JsonNode.class));
    }
  }

  private static Answer search(String rule, String inputText) {
    return post("integrated-search", "{\"valueConstraints\":" + rule + ",\"inputText\":\"" + inputText
        + "\",\"limit\":100}");
  }

  private static Answer retrieve(String rule) {
    return post("integrated-retrieve", "{\"valueConstraints\":" + rule + ",\"limit\":100}");
  }

  private static Answer verify(String rule, String iri) {
    return post("validate-term", "{\"termIri\":\"" + iri + "\",\"valueConstraints\":" + rule + "}");
  }

  private static Set<String> ids(Answer answer) {
    assertEquals(200, answer.status(), answer.body().toString());
    Set<String> found = new TreeSet<>();
    answer.body().path("collection").forEach(r -> found.add(r.path("@id").asText()));
    assertEquals(found.size(), answer.body().path("totalCount").asInt());
    return found;
  }

  private static void assertAgreement(String rule, Set<String> expected) {
    assertEquals(expected, ids(search(rule, "")), "integrated-search");
    assertEquals(expected, ids(retrieve(rule)), "integrated-retrieve");
    Set<String> verified = new TreeSet<>();
    for (String name : TERMS) {
      Answer answer = verify(rule, BASE + name);
      assertEquals(200, answer.status(), answer.body().toString());
      String status = answer.body().path("status").asText();
      assertTrue(Set.of("passed", "failed").contains(status), answer.body().toString());
      if (status.equals("passed")) verified.add(BASE + name);
    }
    assertEquals(expected, verified, "validate-term");
  }

  private static void assertRefused(String rule, int status, @Nullable String reason) {
    for (Answer answer : List.of(search(rule, ""), search(rule, "cell"), retrieve(rule))) {
      assertEquals(status, answer.status(), answer.body().toString());
      if (reason != null) assertEquals(reason, answer.body().path("errorReasonKey").asText(), answer.body().toString());
    }
  }

  /* --- Cases. --- */

  @Test
  public void theMembershipContractHoldsOnEveryRoute() throws Exception {
    JsonNode contract;
    try (InputStream input = getClass().getResourceAsStream("/contracts/value-constraints/composition/membership.json")) {
      contract = JSON.readTree(requireNonNull(input));
    }
    List<String> approved = new ArrayList<>();
    contract.path("approved").forEach(t -> approved.add(term(t.asText())));
    List<String> control = new ArrayList<>();
    contract.path("control").forEach(t -> control.add(term(t.asText())));
    int cases = 0;
    for (JsonNode example : contract.path("cases")) {
      Set<String> branchTerms = new TreeSet<>();
      example.path("branch").forEach(t -> branchTerms.add(t.asText()));
      String root = branchTerms.equals(Set.of("A", "B", "D")) ? "R1" : "R2";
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
        assertRefused(composed, 422, "unresolved-reference");
        for (String name : TERMS) assertEquals("unavailable", verify(composed, BASE + name).body().path("status").asText());
      } else {
        String[] names = new String[expected.size()];
        for (int i = 0; i < names.length; i++) names[i] = expected.get(i).asText();
        assertAgreement(composed, iris(names));
      }
      cases++;
    }
    assertEquals(4, cases);
  }

  @Test
  public void everyKindOfExclusionAndIntersectionAgreesAcrossRoutes() {
    assertAgreement(rule(List.of(branch("R2")), List.of(term("B"))), iris("A", "C", "D", "F"));
    assertAgreement(rule(List.of(branch("R2")), List.of(branch("R1"))), iris("C", "F"));
    assertAgreement(rule(List.of(branch("R2")), List.of(ontology(OTHER))), iris("B", "D", "F"));
    assertAgreement(rule(List.of(branch("R2")), List.of(both(branch("R1"), branch("R2")))), iris("C", "F"));
    assertAgreement(rule(List.of(branch("R2")), List.of(ref("drop", rule(List.of(term("F")), List.of())))),
        iris("A", "B", "C", "D"));
    assertAgreement(rule(List.of(both(branch("R2"), term("C"))), List.of()), iris("C"));
    assertAgreement(rule(List.of(both(branch("R1"), branch("R2"))), List.of()), iris("A", "B", "D"));
    assertAgreement(rule(List.of(both(branch("R2"), ref("approved", rule(List.of(term("A"), term("F")), List.of())))),
        List.of()), iris("A", "F"));
  }

  @Test
  public void aChainOfReferencesAndEachRulesInactiveFlagHoldOverHttp() {
    String c = ref("c", rule(List.of(branch("R1")), List.of()));
    String b = ref("b", rule(List.of(c), List.of(term("D"))));
    assertAgreement(rule(List.of(ref("a", rule(List.of(b, term("E")), List.of()))), List.of()), iris("A", "B", "E"));
    String admitsInactive = ref("child", rule(true, List.of(branch("R1")), List.of()));
    String admitsNone = ref("child", rule(false, List.of(branch("R1")), List.of()));
    assertAgreement(rule(false, List.of(admitsInactive), List.of()), iris("A", "B", "D"));
    assertAgreement(rule(true, List.of(admitsNone), List.of()), iris("A", "B", "D"));
    assertAgreement(rule(true, List.of(admitsInactive), List.of()), iris("A", "B", "D", "O"));
  }

  @Test
  public void searchFiltersComposedResultsByText() {
    String composed = rule(List.of(branch("R2"), term("E")), List.of(term("B")));
    assertEquals(iris("A"), ids(search(composed, "alpha")));
    assertEquals(iris("E"), ids(search(composed, "epsilon")));
    assertEquals(iris(), ids(search(composed, "beta")));
  }

  @Test
  public void anOperandThatCannotBeReadFailsEveryRoute() {
    String unserved = rule(List.of(branch("R2")), List.of(ontology("NOTSERVED")));
    assertRefused(unserved, 422, null);
    String unheld = rule(List.of(branch("R2")), List.of(term("B").replace("}", ",\"version\":{\"id\":\"c9\"}}")));
    assertRefused(unheld, 422, null);
    assertEquals("pinnedVersionUnavailable", retrieve(unheld).body().path("errorKey").asText());
    String unresolved = rule(List.of(both(branch("R2"), ref("approved", null))), List.of());
    assertRefused(unresolved, 422, "unresolved-reference");
    for (String rule : List.of(unserved, unheld, unresolved)) {
      for (String name : List.of("A", "C", "R1")) {
        Answer answer = verify(rule, BASE + name);
        assertEquals(200, answer.status());
        assertEquals("unavailable", answer.body().path("status").asText(), answer.body().toString());
      }
    }
  }

  @Test
  public void anUnknownOperatorOrAMixedRuleIsRefusedWithItsReason() {
    Map<String, String> refused = Map.of(
        rule(List.of("{\"type\":\"union\",\"of\":[" + term("A") + "]}"), List.of()), "unsupported-operator",
        rule(List.of(branch("R2")), List.of("{\"type\":\"complement\"}")), "unsupported-operator",
        rule(List.of(both(branch("R2"), both(term("A"), term("B")))), List.of()), "unsupported-operator",
        "{\"classes\":[{\"uri\":\"" + BASE + "A\",\"prefLabel\":\"alpha cell\",\"type\":\"OntologyClass\","
            + "\"source\":\"" + ONT + "\"}],\"values\":[" + term("A") + "]}", "malformed-snapshot",
        rule(List.of(both(branch("R2"))), List.of()), "invalid-rule");
    refused.forEach((composed, reason) -> {
      assertRefused(composed, 400, reason);
      Answer answer = verify(composed, BASE + "A");
      assertEquals(400, answer.status(), answer.body().toString());
      assertEquals(reason, answer.body().path("errorReasonKey").asText(), answer.body().toString());
    });
  }

  @Test
  public void verificationRefusesARelativeComposedIdentifier() {
    Answer answer = verify(rule(List.of(term("A").replace(BASE + "A", "relative/A")), List.of()), BASE + "A");
    assertEquals(400, answer.status());
  }
}
