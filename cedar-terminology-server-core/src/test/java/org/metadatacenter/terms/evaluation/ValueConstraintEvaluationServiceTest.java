package org.metadatacenter.terms.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.CodedCompositionException;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.TermVerification;
import org.metadatacenter.terms.codesystem.CodeSystemRegistry;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Expansion, semantic diff and code verification over two releases of a small HP-shaped vocabulary, a flat
 * vocabulary of ten terms, and a third vocabulary the catalog holds but the server does not serve.
 *
 * <p>The first release holds a root R with children A and B; C below A; D, E and the obsolete O below B. The second
 * release relabels A, moves C below B, retires D, drops E and adds F below R. D declares a notation unlike the code
 * its IRI derives, and A has a French label.
 */
class ValueConstraintEvaluationServiceTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String HP = "http://purl.obolibrary.org/obo/HP_";
  private static final String HP_SYSTEM = "http://purl.obolibrary.org/obo/hp.owl";
  private static final String R = HP + "0000001";
  private static final String A = HP + "0000002";
  private static final String B = HP + "0000003";
  private static final String C = HP + "0000004";
  private static final String D = HP + "0000005";
  private static final String O = HP + "0000006";
  private static final String E = HP + "0000007";
  private static final String F = HP + "0000008";

  @TempDir
  static Path directory;
  private static CatalogSnapshotProvider provider;
  private static ValueConstraintEvaluationService service;

  @BeforeAll
  static void build() throws Exception {
    Path first = directory.resolve("hp-1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(first.toString())) {
      s.initSchema();
      s.addConcept(R, "All");
      s.addConcept(A, "abnormality of body height");
      s.addConcept(B, "Multicystic kidney dysplasia");
      s.addConcept(C, "Onset");
      s.addConcept(D, "Mode of inheritance");
      s.addConcept(O, "Autosomal dominant inheritance", true, E);
      s.addConcept(E, "Autosomal recessive inheritance");
      for (String child : List.of(A, B)) s.addEdge(child, R, "rdfs:subClassOf");
      s.addEdge(C, A, "rdfs:subClassOf");
      for (String child : List.of(D, O, E)) s.addEdge(child, B, "rdfs:subClassOf");
      s.addLabels(List.of(new SnapshotStore.LabelRow(A, "rdfs:label", "fr", "Anomalie de la taille")));
      s.addNotations(List.of(new SnapshotStore.NotationRow(D, "skos:notation", "X-MOI-9")));
      s.materialize();
    }
    Path second = directory.resolve("hp-2.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(second.toString())) {
      s.initSchema();
      s.addConcept(R, "All");
      s.addConcept(A, "Abnormal body height");
      s.addConcept(B, "Multicystic kidney dysplasia");
      s.addConcept(C, "Onset");
      s.addConcept(D, "Mode of inheritance", true, F);
      s.addConcept(O, "Autosomal dominant inheritance", true, E);
      s.addConcept(F, "Abnormality of the eye");
      for (String child : List.of(A, B, F)) s.addEdge(child, R, "rdfs:subClassOf");
      for (String child : List.of(C, D, O)) s.addEdge(child, B, "rdfs:subClassOf");
      s.addLabels(List.of(new SnapshotStore.LabelRow(A, "rdfs:label", "fr", "Anomalie de la taille")));
      s.addNotations(List.of(new SnapshotStore.NotationRow(D, "skos:notation", "X-MOI-9")));
      s.materialize();
    }
    Path large = directory.resolve("large.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(large.toString())) {
      s.initSchema();
      for (int i = 1000; i < 1600; i++) s.addConcept(HP + i, "Concept " + i);
      s.addNotations(List.of(
          new SnapshotStore.NotationRow(HP + 1597, "skos:notation", "TÉST_%"),
          new SnapshotStore.NotationRow(HP + 1597, "oboInOwl:id", "hidden-alternative"),
          new SnapshotStore.NotationRow(HP + 1598, "skos:notation", "shared"),
          new SnapshotStore.NotationRow(HP + 1599, "skos:notation", "shared")));
      s.materialize();
    }
    Path big = directory.resolve("big.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(big.toString())) {
      s.initSchema();
      for (int i = 1; i <= 10; i++) s.addConcept("http://big.example/T" + String.format("%02d", i), "Big term " + i);
      s.materialize();
    }
    Path other = directory.resolve("other.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(other.toString())) {
      s.initSchema();
      s.addConcept("http://other.example/X", "Other");
      s.materialize();
    }
    Path catalogPath = directory.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("HP", "Human Phenotype Ontology", null, "OWL"));
      catalog.addSnapshot(snapshot("hp-1", "HP", "2024-01-01", first, 7));
      catalog.addSnapshot(snapshot("hp-2", "HP", "2025-01-01", second, 7));
      catalog.addSnapshot(snapshot("hp-large", "HP", "2023-01-01", large, 600));
      catalog.setTag("HP", CatalogStore.TAG_LATEST, "hp-2");
      catalog.upsertOntology(new CatalogStore.OntologyInfo("BIG", "Big", null, "OWL"));
      catalog.addSnapshot(snapshot("big-1", "BIG", "2025-01-01", big, 10));
      catalog.setTag("BIG", CatalogStore.TAG_LATEST, "big-1");
      catalog.upsertOntology(new CatalogStore.OntologyInfo("OTHER", "Other", null, "OWL"));
      catalog.addSnapshot(snapshot("other-1", "OTHER", "2025-01-01", other, 1));
      catalog.setTag("OTHER", CatalogStore.TAG_LATEST, "other-1");
    }
    provider = new CatalogSnapshotProvider(CatalogStore.openFile(catalogPath.toString()), Set.of("HP", "BIG"));
    service = new ValueConstraintEvaluationService(provider, CodeSystemRegistry.withProvider(provider));
  }

  private static CatalogStore.SnapshotInfo snapshot(String id, String acronym, String released, Path file, int terms) {
    return new CatalogStore.SnapshotInfo(id, acronym, id, released, released + "T00:00:00Z", "OWL", "subsumption",
        terms, terms, file.toString(), id, "open");
  }

  @AfterAll
  static void close() {
    provider.close();
  }

  /* --- Helpers. --- */

  private static JsonNode json(String text) throws Exception {
    return JSON.readTree(text.replace('\'', '"'));
  }

  private static ValueConstraintExpansionResponse expand(String constraints) throws Exception {
    return service.expand(json(constraints), ExpansionOptions.firstPage());
  }

  private static ValueConstraintExpansionResponse expand(String constraints, ExpansionOptions options) throws Exception {
    return service.expand(json(constraints), options);
  }

  private static Set<String> iris(ValueConstraintExpansionResponse response) {
    assertEquals("complete", response.status(), response.diagnostics().toString());
    assertEquals(response.total(), response.members().size(), "the whole expansion fits on one page");
    return response.members().stream().map(ExpandedMember::iri).collect(Collectors.toCollection(TreeSet::new));
  }

  private static Set<String> set(String... iris) {
    return new TreeSet<>(List.of(iris));
  }

  private static ExpansionOptions options(@Nullable String filter, int limit, int offset, boolean activeOnly,
                                          @Nullable String lang) {
    return new ExpansionOptions(filter, limit, offset, activeOnly, lang);
  }

  private static String branch(String root, String operator, String version) {
    return "{'type':'branch','sourceAcronym':'HP','sourceName':'HP','termBaseIri':'" + root + "','termBaseLabel':'b',"
        + "'operator':'" + operator + "','version':{'id':'" + version + "'}}";
  }

  private static String term(String iri, String version) {
    return "{'type':'class','sourceAcronym':'HP','termIri':'" + iri + "','termType':'class','termLabel':'t',"
        + "'version':{'id':'" + version + "'}}";
  }

  private static String reference(String resolved) {
    return "{'type':'reference','id':'https://repo.metadatacenter.org/value-constraints/r','version':'1.0.0',"
        + "'resolved':" + resolved + "}";
  }

  /* --- Grouped rules. --- */

  @Test
  void aGroupedRuleExpandsEachKindOfSourceAsTheMembershipCheckReadsIt() throws Exception {
    assertEquals(set(R, A, B, C, D, E), iris(expand("{'branches':[{'acronym':'HP','uri':'" + R + "','version':'hp-1'}]}")),
        "is-a admits the base and every active term below it");
    assertEquals(set(R, A, B, C, D, E), iris(expand("{'ontologies':[{'acronym':'HP','version':'hp-1'}]}")));
    assertEquals(set(A), iris(expand("{'classes':[{'source':'HP','uri':'" + A + "','prefLabel':'a',"
        + "'type':'OntologyClass','version':'hp-1'}]}")));
    assertEquals(set(D, E), iris(expand("{'branches':[{'operator':'descendant-of','maxDepth':1,'acronym':'HP','uri':'" + B + "','version':'hp-1'}]}")),
        "a depth-one descendant branch admits direct children");
    assertEquals(set(R, A, B), iris(expand("{'branches':[{'acronym':'HP','uri':'" + R + "','maxDepth':1,"
        + "'version':'hp-1'}]}")));
    assertEquals(set(A, B, C, D, E), iris(expand("{'branches':[{'acronym':'HP','uri':'" + R + "',"
        + "'operator':'descendant-of','version':'hp-1'}]}")));
    assertEquals(set(C, D, E), iris(expand("{'branches':[{'acronym':'HP','uri':'" + R + "',"
        + "'operator':'descendant-leaf','version':'hp-1'}]}")));
    assertEquals(set(R, B, C, D, E), iris(expand("{'ontologies':[{'acronym':'HP','version':'hp-1','exclusions':['"
        + A + "']}]}")), "an ontology leaves out the terms it excludes");
    assertEquals(set(R, A, B, C, F), iris(expand("{'ontologies':[{'acronym':'HP'}]}")),
        "an unpinned source reads the latest release held, in which D is retired");
  }

  private static final String CDE = "https://repo.metadatacenter.org/cadsr/value-domains/2015151/codes/";

  /** A caDSR permissible value as a CDE's own list states it: no source system, identity or release. */
  private static String answer(String code, String label) {
    return "{'type':'class','sourceAcronym':'caDSR','termIri':'" + CDE + code + "','termType':'value','termLabel':'"
        + label + "'}";
  }

  private static String groupedAnswer(String code, String label) {
    return "{'uri':'" + CDE + code + "','source':'caDSR','prefLabel':'" + label + "','type':'Value'}";
  }

  @Test
  void anAnswerItsOwnListDefinesIsAMemberUnderItsStatedLabelAndReadFromNoRelease() throws Exception {
    for (String rule : List.of("{'classes':[" + groupedAnswer("Dead", "DEAD") + "," + groupedAnswer("Alive", "ALIVE") + "]}",
        "{'values':[" + answer("Dead", "DEAD") + "," + answer("Alive", "ALIVE") + "]}")) {
      var result = expand(rule);
      assertEquals(set(CDE + "Alive", CDE + "Dead"), iris(result), rule);
      assertEquals(List.of("ALIVE", "DEAD"), result.members().stream().map(ExpandedMember::display).toList());
      var first = result.members().get(0);
      assertEquals("caDSR", first.sourceAcronym());
      assertFalse(first.inactive());
      assertNull(first.version());
      assertNull(first.system());
      assertNull(first.code());
      assertEquals(set(CDE + "Dead"), iris(expand(rule, options("dea", 25, 0, false, null))), "a filter reads the label");
      assertEquals(2, expand(rule, options(null, 1, 1, true, "fr")).total(), "every such answer is active");
    }
  }

  @Test
  void aListsOwnAnswersComposeWithVocabulariesExclusionsIntersectionsAndReferences() throws Exception {
    String both = answer("Alive", "ALIVE") + "," + answer("Dead", "DEAD");
    assertEquals(set(CDE + "Alive", A), iris(expand("{'values':[" + both + "," + term(A, "hp-1") + "],'exclude':["
        + answer("Dead", "DEAD") + "]}")));
    String referenced = reference("{'values':[" + both + "]}");
    assertEquals(set(CDE + "Alive", CDE + "Dead"), iris(expand("{'values':[" + referenced + "]}")));
    assertEquals(set(CDE + "Dead"), iris(expand("{'values':[{'type':'intersection','of':[" + referenced + ","
        + answer("Dead", "DEAD") + "]}]}")));
    assertEquals(set(CDE + "Dead"), iris(expand("{'values':[" + referenced + "]}", options("DEAD", 25, 0, false, null))));
    var capped = new ValueConstraintEvaluationService(provider, CodeSystemRegistry.withProvider(provider), 1, 5)
        .expand(json("{'classes':[" + groupedAnswer("Dead", "DEAD") + "," + groupedAnswer("Alive", "ALIVE") + "]}"),
            ExpansionOptions.firstPage());
    assertTrue(capped.totalCapped());
    assertEquals(1, capped.total());
  }

  @Test
  void anEntryNamedLocalThatStatesAnIdentityReleaseOrOtherSystemIsNotTheListsOwn() throws Exception {
    for (String stated : List.of("'iri':'https://example.org/vocabulary'", "'version':'1'", "'sourceSystem':'agroportal'")) {
      var result = expand("{'classes':[" + groupedAnswer("Alive", "ALIVE").replace("}", "," + stated + "}") + "]}");
      assertEquals("unavailable", result.status(), stated);
    }
  }

  @Test
  void aDiffComparesAListsOwnAnswers() throws Exception {
    var diff = service.diff(json("{'values':[" + answer("Alive", "ALIVE") + "," + answer("Dead", "DEAD") + "]}"),
        json("{'values':[" + answer("Alive", "Living") + "," + answer("Unknown", "UNKNOWN") + "]}"), null);
    assertEquals("complete", diff.status(), diff.diagnostics().toString());
    assertEquals(List.of(CDE + "Unknown"), diff.added().stream().map(DiffMember::iri).toList());
    assertEquals(List.of(CDE + "Dead"), diff.removed().stream().map(DiffMember::iri).toList());
    assertEquals(List.of("Living"), diff.labelsChanged().stream().map(LabelChange::afterDisplay).toList());
  }

  @Test
  void actionsDeleteTermsOfTheUnionAndAStoredMoveAddsNone() throws Exception {
    var result = expand("{'branches':[{'acronym':'HP','uri':'" + B + "','operator':'descendant-of','version':'hp-1'}],"
        + "'actions':[{'action':'delete','termUri':'" + D + "','type':'OntologyClass','source':'HP'},"
        + "{'action':'move','termUri':'" + A + "','type':'OntologyClass','source':'HP','to':0}]}");
    assertEquals(set(E), iris(result));
  }

  /* --- Composed rules. --- */

  @Test
  void aComposedRuleRemovesItsExclusionsAndIntersectsItsOperands() throws Exception {
    assertEquals(set(B, C, D, E), iris(expand("{'values':[" + branch(R, "descendant-of", "hp-1") + "],'exclude':["
        + term(A, "hp-1") + "]}")), "excluding a class removes that class, not the terms below it");
    assertEquals(set(B, D, E), iris(expand("{'values':[{'type':'intersection','of':[" + branch(R, "descendant-of", "hp-1")
        + "," + branch(B, "is-a", "hp-1") + "]}]}")));
  }

  @Test
  void aReferenceKeepsItsOwnInactiveFlagAndTheReferringRuleGatesWhatItTakesIn() throws Exception {
    String inactiveInside = reference("{'includeInactive':true,'values':[" + branch(B, "descendant-of", "hp-1") + "]}");
    assertEquals(set(D, E), iris(expand("{'values':[" + inactiveInside + "]}")),
        "a referring rule that admits no inactive term removes the obsolete term its reference admits");
    assertEquals(set(D, E, O), iris(expand("{'includeInactive':true,'values':[" + inactiveInside + "]}")));
    String activeInside = reference("{'values':[" + branch(B, "descendant-of", "hp-1") + "]}");
    assertEquals(set(D, E), iris(expand("{'includeInactive':true,'values':[" + activeInside + "]}")),
        "a referring rule never widens what its reference admits");
  }

  /* --- Filtering, paging, order, activity and language. --- */

  @Test
  void filteringAcrossPagesChecksTheServedCodeIncludingDerivedCodes() throws Exception {
    String ontology = "{'ontologies':[{'acronym':'HP','version':'hp-large'}]}";
    assertEquals(set(HP + 1597), iris(expand(ontology, options("tést_%", 5, 0, false, null))));
    assertEquals(set(), iris(expand(ontology, options("hidden-alternative", 5, 0, false, null))));
    assertEquals(set(), iris(expand(ontology, options("shared", 5, 0, false, null))));
    assertEquals(set(), iris(expand(ontology, options("HP:1597", 5, 0, false, null))));
    assertEquals(set(HP + 1599), iris(expand(ontology, options("hp:1599", 5, 0, false, null))));
  }

  @Test
  void aFilterMatchesDisplayLabelIriOrCodeIgnoringCase() throws Exception {
    String ontology = "{'ontologies':[{'acronym':'HP','version':'hp-1'}]}";
    assertEquals(set(D, E), iris(expand(ontology, options("INHERITANCE", 50, 0, false, null))),
        "the obsolete autosomal dominant inheritance is not admitted");
    assertEquals(set(B), iris(expand(ontology, options("hp_0000003", 50, 0, false, null))), "by IRI");
    assertEquals(set(D), iris(expand(ontology, options("moi-9", 50, 0, false, null))), "by declared notation");
    assertEquals(set(C), iris(expand(ontology, options("hp:0000004", 50, 0, false, null))), "by derived code");
    assertEquals(Set.of(), iris(expand(ontology, options("anomalie", 50, 0, false, null))));
    assertEquals(set(A), iris(expand(ontology, options("anomalie", 50, 0, false, "fr"))),
        "the filter reads the label displayed in the requested language");
    var composed = expand("{'values':[{'type':'intersection','of':[" + branch(R, "descendant-of", "hp-1") + ","
        + branch(B, "is-a", "hp-1") + "]}]}", options("recessive", 50, 0, false, null));
    assertEquals(set(E), iris(composed), "an intersection is filtered once it is complete");
  }

  @Test
  void pagesAreSlicesOfOneDeterministicOrder() throws Exception {
    String all = "{'includeInactive':true,'ontologies':[{'acronym':'HP','version':'hp-1'}]}";
    List<String> expected = List.of(A, R, E, D, B, C, O);
    var whole = expand(all);
    assertEquals(expected, whole.members().stream().map(ExpandedMember::iri).toList(),
        "active before inactive, then display label ignoring case, then IRI");
    assertTrue(whole.members().get(6).inactive());
    for (int offset = 0; offset < 9; offset += 2) {
      var page = expand(all, options(null, 2, offset, false, null));
      assertEquals(7, page.total());
      assertFalse(page.totalCapped());
      assertEquals(offset, page.offset());
      assertEquals(2, page.limit());
      assertEquals(expected.subList(Math.min(offset, 7), Math.min(offset + 2, 7)),
          page.members().stream().map(ExpandedMember::iri).toList(), "offset " + offset);
    }
  }

  @Test
  void activeOnlyTightensARuleThatAdmitsInactiveTermsAndNeverWidensOne() throws Exception {
    var tightened = expand("{'includeInactive':true,'ontologies':[{'acronym':'HP','version':'hp-1'}]}",
        options(null, 50, 0, true, null));
    assertEquals(set(R, A, B, C, D, E), iris(tightened));
    assertEquals(set(R, A, B, C, D, E), iris(expand("{'ontologies':[{'acronym':'HP','version':'hp-1'}]}",
        options(null, 50, 0, true, null))));
    var composed = expand("{'includeInactive':true,'values':[" + reference("{'includeInactive':true,'values':["
        + branch(B, "descendant-of", "hp-1") + "]}") + "]}", options(null, 50, 0, true, null));
    assertEquals(set(D, E), iris(composed));
  }

  @Test
  void membersCarryCodeSystemReleaseActivityAndALabelInTheRequestedLanguage() throws Exception {
    var result = expand("{'includeInactive':true,'ontologies':[{'acronym':'HP','version':'hp-1'}]}",
        options(null, 50, 0, false, "fr"));
    var byIri = result.members().stream().collect(Collectors.toMap(ExpandedMember::iri, m -> m));
    ExpandedMember a = Objects.requireNonNull(byIri.get(A));
    assertEquals("Anomalie de la taille", a.display());
    assertEquals("HP:0000002", a.code(), "derived from the IRI by the code system's rule");
    assertEquals(HP_SYSTEM, a.system());
    assertEquals("hp-1", a.version());
    assertEquals("HP", a.sourceAcronym());
    assertFalse(a.inactive());
    assertEquals("Multicystic kidney dysplasia", Objects.requireNonNull(byIri.get(B)).display(),
        "no French label: the preferred one");
    assertEquals("X-MOI-9", Objects.requireNonNull(byIri.get(D)).code(),
        "a declared notation outranks the derived code");
    assertTrue(Objects.requireNonNull(byIri.get(O)).inactive());
    ExpandedMember big = expand("{'ontologies':[{'acronym':'BIG'}]}").members().get(0);
    assertNull(big.code(), "a vocabulary with no code system and no notation has no code");
    assertEquals("BIG", big.system(), "without a code system the acronym names the system");
    assertEquals("big-1", big.version());
  }

  /* --- The ceiling. --- */

  @Test
  void anExpansionPastTheCeilingIsCappedAndSaysSo() throws Exception {
    var small = new ValueConstraintEvaluationService(provider, CodeSystemRegistry.withProvider(provider), 5, 100);
    var capped = small.expand(json("{'ontologies':[{'acronym':'BIG'}]}"), ExpansionOptions.firstPage());
    assertEquals("complete", capped.status());
    assertTrue(capped.totalCapped());
    assertEquals(5, capped.total());
    assertEquals(5, capped.members().size());
    assertTrue(capped.diagnostics().stream().anyMatch(d -> d.contains("ceiling of 5")), capped.diagnostics().toString());
    var narrowed = small.expand(json("{'ontologies':[{'acronym':'BIG'}]}"), options("term 1", 50, 0, false, null));
    assertFalse(narrowed.totalCapped(), "the ceiling counts the members that match the filter");
    assertEquals(List.of("Big term 1", "Big term 10"),
        narrowed.members().stream().map(ExpandedMember::display).toList());
    var union = small.expand(json("{'ontologies':[{'acronym':'BIG'},{'acronym':'HP','version':'hp-1'}]}"),
        ExpansionOptions.firstPage());
    assertTrue(union.totalCapped());
    assertEquals(5, union.total(), "a union of operands each within the ceiling is still capped at it");
  }

  @Test
  void anExclusionPastTheReadLimitMakesTheExpansionUnavailable() throws Exception {
    var tiny = new ValueConstraintEvaluationService(provider, CodeSystemRegistry.withProvider(provider), 1, 100);
    var result = tiny.expand(json("{'values':[" + term(A, "hp-1") + "],'exclude':[{'type':'ontology',"
        + "'sourceAcronym':'BIG','sourceName':'Big'}]}"), ExpansionOptions.firstPage());
    assertEquals("unavailable", result.status());
    assertTrue(result.members().isEmpty());
    assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("cannot be bounded")), result.diagnostics().toString());
  }

  /* --- Local only. --- */

  @Test
  void whatCannotBeReadLocallyIsUnavailableWithItsReasonAndNoMembers() throws Exception {
    var cases = List.of(
        List.of("{'ontologies':[{'acronym':'NOPE'}]}", "NOPE is not served locally"),
        List.of("{'ontologies':[{'acronym':'OTHER'}]}", "OTHER is not served locally"),
        List.of("{'branches':[{'acronym':'HP','uri':'" + R + "','version':'hp-9'}]}", "HP@hp-9 is not held locally"),
        List.of("{'values':[{'type':'reference','id':'https://repo.metadatacenter.org/value-constraints/x',"
            + "'version':'1.0.0'}]}", "carries no resolved rules"),
        List.of("{'values':[" + branch(HP + "9999999", "is-a", "hp-1") + "]}", "Missing target"),
        List.of("{'values':[" + branch(R, "is-a", "hp-1") + "],'exclude':[{'type':'ontology','sourceAcronym':'NOPE',"
            + "'sourceName':'Nope'}]}", "NOPE is not served locally"),
        List.of("{'ontologies':[],'branches':[],'classes':[],'valueSets':[]}", "name no terminology source"));
    for (List<String> c : cases) {
      var result = expand(c.get(0));
      assertEquals("unavailable", result.status(), c.get(0));
      assertEquals(0, result.total());
      assertTrue(result.members().isEmpty());
      assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains(c.get(1))),
          () -> c.get(1) + " in " + result.diagnostics());
    }
  }

  @Test
  void malformedConstraintsAndOptionsAreRefused() throws Exception {
    assertThrows(CodedCompositionException.class, () -> expand("{'values':[{'type':'union','of':[]}]}"));
    assertThrows(IllegalArgumentException.class, () -> expand("{'branches':[{'acronym':'HP','uri':'" + R + "',"
        + "'operator':'child-of'}]}"));
    assertThrows(IllegalArgumentException.class, () -> service.expand(json("[]"), ExpansionOptions.firstPage()));
    assertThrows(IllegalArgumentException.class, () -> options(null, 0, 0, false, null));
    assertThrows(IllegalArgumentException.class, () -> options(null, 201, 0, false, null));
    assertThrows(IllegalArgumentException.class, () -> options(null, 50, -1, false, null));
  }

  /* --- Semantic diff. --- */

  private static String releaseOf(String version) {
    return "{'includeInactive':true,'branches':[{'acronym':'HP','uri':'" + R + "','version':'" + version + "'}]}";
  }

  @Test
  void aDiffReportsAddedRemovedNewlyObsoleteRelabelledMovedAndChangedTerms() throws Exception {
    var diff = service.diff(json(releaseOf("hp-1")), json(releaseOf("hp-2")), null);
    assertEquals("complete", diff.status(), diff.diagnostics().toString());
    assertEquals(7, diff.beforeTotal());
    assertEquals(7, diff.afterTotal());
    assertEquals(6, diff.sharedCount());
    assertFalse(diff.totalCapped());
    assertFalse(diff.truncated());

    assertEquals(1, diff.addedCount());
    DiffMember added = diff.added().get(0);
    assertEquals(F, added.iri());
    assertEquals("HP:0000008", added.code());
    assertEquals(HP_SYSTEM, added.system());
    assertEquals("hp-2", added.version());
    assertEquals("Abnormality of the eye", added.display());

    assertEquals(1, diff.removedCount());
    assertEquals(E, diff.removed().get(0).iri());
    assertEquals("hp-1", diff.removed().get(0).version());

    assertEquals(1, diff.newlyObsoleteCount());
    assertEquals(D, diff.newlyObsolete().get(0).iri());
    assertTrue(diff.newlyObsolete().get(0).inactive());
    assertEquals("X-MOI-9", diff.newlyObsolete().get(0).code());

    assertEquals(1, diff.labelsChangedCount());
    LabelChange relabelled = diff.labelsChanged().get(0);
    assertEquals(A, relabelled.iri());
    assertEquals("abnormality of body height", relabelled.beforeDisplay());
    assertEquals("Abnormal body height", relabelled.afterDisplay());
    assertEquals("HP:0000002", relabelled.code());

    assertEquals(List.of(C), diff.pathsChanged());
    assertEquals(1, diff.pathsChangedCount());

    assertEquals(1, diff.metadataChangedCount());
    MetadataChange retired = diff.metadataChanged().get(0);
    assertEquals(D, retired.iri());
    assertFalse(retired.beforeInactive());
    assertTrue(retired.afterInactive());
    assertNull(retired.beforeReplacedBy());
    assertEquals(F, retired.afterReplacedBy());
  }

  @Test
  void aDiffInTheRequestedLanguageComparesThoseLabels() throws Exception {
    var diff = service.diff(json(releaseOf("hp-1")), json(releaseOf("hp-2")), "fr");
    assertEquals("complete", diff.status());
    assertEquals(0, diff.labelsChangedCount(), "A keeps its French label across the releases");
  }

  @Test
  void aDiffCutsLongListsButCountsEveryEntry() throws Exception {
    var short_ = new ValueConstraintEvaluationService(provider, CodeSystemRegistry.withProvider(provider), 100, 1);
    var diff = short_.diff(json("{'branches':[{'acronym':'HP','uri':'" + B + "','operator':'descendant-of',"
            + "'version':'hp-1'}]}"),
        json("{'branches':[{'acronym':'HP','uri':'" + R + "','operator':'descendant-of','version':'hp-1'}]}"), null);
    assertEquals("complete", diff.status());
    assertTrue(diff.truncated());
    assertEquals(3, diff.addedCount());
    assertEquals(1, diff.added().size());
    assertEquals(A, diff.added().get(0).iri(), "the first entry in the expansion's order is kept");
  }

  @Test
  void aDiffWithASideThatCannotBeReadOrIsCappedIsUnavailable() throws Exception {
    var unreadable = service.diff(json("{'ontologies':[{'acronym':'NOPE'}]}"), json(releaseOf("hp-2")), null);
    assertEquals("unavailable", unreadable.status());
    assertTrue(unreadable.added().isEmpty());
    assertTrue(unreadable.diagnostics().stream().anyMatch(d -> d.startsWith("before: ") && d.contains("NOPE")),
        unreadable.diagnostics().toString());

    var small = new ValueConstraintEvaluationService(provider, CodeSystemRegistry.withProvider(provider), 5, 100);
    var capped = small.diff(json("{'ontologies':[{'acronym':'BIG'}]}"),
        json("{'branches':[{'acronym':'HP','uri':'" + B + "','operator':'descendant-of','version':'hp-1'}]}"), null);
    assertEquals("unavailable", capped.status());
    assertTrue(capped.totalCapped());
    assertEquals(5, capped.beforeTotal());
    assertTrue(capped.diagnostics().stream().anyMatch(d -> d.contains("before side")), capped.diagnostics().toString());
    assertThrows(IllegalArgumentException.class, () -> service.diff(json("[]"), json(releaseOf("hp-1")), null));
  }

  /* --- (system, code) verification. --- */

  private static ValueConstraints constraints(String text) throws Exception {
    return JSON.treeToValue(json(text), ValueConstraints.class);
  }

  @Test
  void aCodeResolvesThroughItsCodeSystemAndIsCheckedAgainstTheConstraints() throws Exception {
    var field = constraints("{'values':[" + branch(R, "descendant-of", "hp-1") + "],'exclude':[" + term(A, "hp-1")
        + "]}");
    TermVerification passed = service.verifyCode(HP_SYSTEM, null, "HP:0000003", field);
    assertEquals("passed", passed.status());
    assertEquals(B, passed.iri(), "the resolved term is the one reported");
    assertEquals("failed", service.verifyCode(HP_SYSTEM, null, "HP:0000002", field).status(), "excluded");
    TermVerification byNotation = service.verifyCode(HP_SYSTEM, null, "X-MOI-9", field);
    assertEquals("passed", byNotation.status());
    assertEquals(D, byNotation.iri());
    TermVerification byAcronym = service.verifyCode("HP", "hp-1", "X-MOI-9", field);
    assertEquals(D, byAcronym.iri());
    assertEquals(B, service.verifyCode("HP", null, "HP:0000003", field).iri(), "an acronym uses its code system's rule");
  }

  @Test
  void anObsoleteCodePassesOnlyWhereTheConstraintsAdmitInactiveTerms() throws Exception {
    String rule = "'values':[" + branch(B, "descendant-of", "hp-1") + "]";
    assertEquals("failed", service.verifyCode(HP_SYSTEM, null, "HP:0000006", constraints("{" + rule + "}")).status());
    assertEquals("passed", service.verifyCode(HP_SYSTEM, null, "HP:0000006",
        constraints("{'includeInactive':true," + rule + "}")).status());
  }

  @Test
  void anUnknownCodeFailsAndAnUnknownOrUnheldCodeSystemIsUnavailable() throws Exception {
    var field = constraints("{'values':[" + branch(R, "is-a", "hp-1") + "]}");
    TermVerification unknownCode = service.verifyCode(HP_SYSTEM, null, "HP:9999999", field);
    assertEquals("failed", unknownCode.status());
    assertEquals("controlledTermCodeNotFound", unknownCode.code());
    assertNull(unknownCode.iri());
    assertEquals("failed", service.verifyCode("HP", null, "HP:9999999", field).status());

    TermVerification unknownSystem = service.verifyCode("http://example.org/code-systems/unknown", null, "1", field);
    assertEquals("unavailable", unknownSystem.status());
    assertTrue(unknownSystem.message().contains("http://example.org/code-systems/unknown"), unknownSystem.message());
    assertEquals("unavailable", service.verifyCode("NOPE", null, "1", field).status(), "an unserved acronym");
    assertEquals("unavailable", service.verifyCode(HP_SYSTEM, "1999-01-01", "HP:0000003", field).status(),
        "a release that is not held");
    assertEquals("unavailable", service.verifyCode("HP", "hp-9", "HP:0000003", field).status());
    assertEquals("unavailable", service.verifyCode("http://loinc.org", null, "29463-7", field).status(),
        "a known code system no release of which is held");
    assertThrows(IllegalArgumentException.class, () -> service.verifyCode("http://loinc.org|2.81", "2.36", "1", field),
        "an inline version that contradicts the stated one");
    assertThrows(IllegalArgumentException.class, () -> service.verifyCode("HP|hp-1", "hp-2", "1", field));
  }
}
