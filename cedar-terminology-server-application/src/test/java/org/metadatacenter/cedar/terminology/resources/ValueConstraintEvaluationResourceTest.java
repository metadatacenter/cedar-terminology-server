package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.cedar.terminology.TerminologyServerConfiguration;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.TestHttpClient;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code POST /value-constraints/expand}, {@code POST /value-constraints/diff} and the {@code (system, code)} form of
 * {@code POST /bioportal/validate-term}, over HTTP against a running server whose catalog serves one release of a
 * small HP-shaped vocabulary and holds a second vocabulary it does not serve. BioPortal is unreachable, so every
 * answer comes from the local store.
 *
 * <p>The release holds a root R with children A and B, C below A, and D and the obsolete O below B. A has a French
 * label and D declares a notation unlike the code its IRI derives.
 */
@Tag("integration")
class ValueConstraintEvaluationResourceTest {

  private static final String HP = "http://purl.obolibrary.org/obo/HP_";
  private static final String HP_SYSTEM = "http://purl.obolibrary.org/obo/hp.owl";
  private static final String R = HP + "0000001";
  private static final String A = HP + "0000002";
  private static final String B = HP + "0000003";
  private static final String C = HP + "0000004";
  private static final String D = HP + "0000005";
  private static final String O = HP + "0000006";

  private static final Path DIRECTORY;
  private static final String HP_VERSION;

  static {
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_TERMINOLOGY_HTTP_PORT", "0");
    environment.put("CEDAR_TERMINOLOGY_ADMIN_PORT", "0");
    environment.put("CEDAR_BIOPORTAL_REST_BASE", "http://127.0.0.1:1/");
    CedarEnvironmentSource.setOverride(environment);
    try {
      DIRECTORY = Files.createTempDirectory("value-constraint-http-it");
      Path catalogPath = DIRECTORY.resolve("catalog.sqlite");
      Path hp = DIRECTORY.resolve("hp.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(hp.toString())) {
        s.initSchema();
        s.addConcept(R, "All");
        s.addConcept(A, "Abnormality of body height");
        s.addConcept(B, "Multicystic kidney dysplasia");
        s.addConcept(C, "Onset");
        s.addConcept(D, "Mode of inheritance");
        s.addConcept(O, "Autosomal dominant inheritance", true, D);
        for (String child : List.of(A, B)) s.addEdge(child, R, "rdfs:subClassOf");
        s.addEdge(C, A, "rdfs:subClassOf");
        for (String child : List.of(D, O)) s.addEdge(child, B, "rdfs:subClassOf");
        s.addLabels(List.of(
            new SnapshotStore.LabelRow(A, "rdfs:label", "fr", "Anomalie de la taille"),
            new SnapshotStore.LabelRow(B, "skos:altLabel", "en", "Multicystic renal dysplasia"),
            new SnapshotStore.LabelRow(B, "oboInOwl:hasExactSynonym", "en", "MCDK")));
        s.addNotations(List.of(new SnapshotStore.NotationRow(D, "skos:notation", "X-MOI-9")));
        s.materialize();
        HP_VERSION = s.normalizedContentHash(true);
      }
      Path other = DIRECTORY.resolve("other.sqlite");
      String otherVersion;
      try (SnapshotStore s = SnapshotStore.openFile(other.toString())) {
        s.initSchema();
        s.addConcept("http://other.example/X", "Other");
        s.materialize();
        otherVersion = s.normalizedContentHash(true);
      }
      try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
        catalog.initSchema();
        catalog.upsertOntology(new CatalogStore.OntologyInfo("HP", "Human Phenotype Ontology", null, "OWL"));
        catalog.addSnapshot(new CatalogStore.SnapshotInfo(HP_VERSION, "HP", "2025-01-01", "2025-01-01",
            "2025-01-02T00:00:00Z", "OWL", "subsumption", 6, 5, hp.toString(), "fhp", "open"));
        catalog.setTag("HP", CatalogStore.TAG_LATEST, HP_VERSION);
        catalog.upsertOntology(new CatalogStore.OntologyInfo("OTHER", "Other", null, "OWL"));
        catalog.addSnapshot(new CatalogStore.SnapshotInfo(otherVersion, "OTHER", "1", "2025-01-01",
            "2025-01-02T00:00:00Z", "OWL", "subsumption", 1, 0, other.toString(), "fother", "open"));
        catalog.setTag("OTHER", CatalogStore.TAG_LATEST, otherVersion);
      }
      System.setProperty("terminologyStore.catalogPath", catalogPath.toString());
      System.setProperty("terminologyStore.localOntologies", "HP");
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static final DropwizardTestSupport<TerminologyServerConfiguration> SERVER = new DropwizardTestSupport<>(
      TerminologyServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  static void start() throws Exception {
    SERVER.before();
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      SERVER.after();
    } finally {
      LocalStoreTestProperties.clear();
      try (var files = Files.walk(DIRECTORY)) {
        for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
      }
    }
  }

  /* --- Helpers. --- */

  private record Answer(int status, JsonNode body) {}

  private static Answer post(String path, String body) throws Exception {
    HttpResponse<String> response = TestHttpClient.send(HttpRequest.newBuilder(
            URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body.replace('\'', '"'))).build());
    return new Answer(response.statusCode(), JsonMapper.STRICT_MAPPER.readTree(response.body()));
  }

  private static Answer expand(String body) throws Exception {
    return post("/value-constraints/expand", body);
  }

  private static Answer diff(String body) throws Exception {
    return post("/value-constraints/diff", body);
  }

  private static Answer verify(String body) throws Exception {
    return post("/bioportal/validate-term", body);
  }

  private static List<String> iris(JsonNode members) {
    List<String> out = new ArrayList<>();
    members.forEach(member -> out.add(member.path("iri").asText()));
    return out;
  }

  private static void assertRefused(Answer answer) {
    assertEquals(400, answer.status(), answer.body().toString());
  }

  private static boolean mentions(JsonNode diagnostics, String text) {
    for (JsonNode diagnostic : diagnostics) {
      if (diagnostic.asText().contains(text)) return true;
    }
    return false;
  }

  private static final String EVERY_TERM = "{'includeInactive':true,'ontologies':[{'acronym':'HP'}]}";

  /* --- Expansion. --- */

  @Test
  void anExpansionReturnsOnePageOfOneOrderWithEachMembersCodeSystemAndRelease() throws Exception {
    Answer page = expand("{'valueConstraints':" + EVERY_TERM + ",'limit':2,'offset':2}");
    assertEquals(200, page.status(), page.body().toString());
    assertEquals("complete", page.body().path("status").asText());
    assertEquals(6, page.body().path("total").asInt());
    assertFalse(page.body().path("totalCapped").asBoolean());
    assertEquals(2, page.body().path("offset").asInt());
    assertEquals(2, page.body().path("limit").asInt());
    assertEquals(List.of(D, B), iris(page.body().path("members")),
        "active before inactive, then display label ignoring case: A, R, D, B, C, then the obsolete O");
    JsonNode d = page.body().path("members").get(0);
    assertEquals("X-MOI-9", d.path("code").asText(), "a declared notation outranks the derived code");
    assertEquals(HP_SYSTEM, d.path("system").asText());
    assertEquals(HP_VERSION, d.path("version").asText());
    assertEquals("HP", d.path("sourceAcronym").asText());
    assertEquals("Mode of inheritance", d.path("display").asText());
    assertFalse(d.path("inactive").asBoolean());
    assertEquals("HP:0000003", page.body().path("members").get(1).path("code").asText());

    Answer last = expand("{'valueConstraints':" + EVERY_TERM + ",'count':2,'offset':5}");
    assertEquals(List.of(O), iris(last.body().path("members")));
    assertTrue(last.body().path("members").get(0).path("inactive").asBoolean());
    assertEquals(2, last.body().path("limit").asInt(), "count is another name for limit");
    assertEquals(3, expand("{'valueConstraints':" + EVERY_TERM + ",'limit':3,'count':3}").body().path("members").size());
  }

  @Test
  void anExpansionIncludesSynonymsOnlyWhenRequested() throws Exception {
    Answer without = expand("{'valueConstraints':{'branches':[{'acronym':'HP','uri':'" + B + "'}]}}");
    assertEquals(200, without.status(), without.body().toString());
    for (JsonNode member : without.body().path("members")) {
      assertFalse(member.has("synonyms"), "synonyms must be omitted unless requested: " + member);
    }

    Answer with = expand("{'valueConstraints':{'branches':[{'acronym':'HP','uri':'" + B + "'}]},'includeSynonyms':true}");
    assertEquals(200, with.status(), with.body().toString());
    JsonNode members = with.body().path("members");
    assertEquals(List.of(D, B), iris(members));
    assertFalse(members.get(0).has("synonyms"), "a term with no synonyms omits the key: " + members.get(0));
    List<String> synonyms = new ArrayList<>();
    members.get(1).path("synonyms").forEach(n -> synonyms.add(n.asText()));
    assertEquals(List.of("MCDK", "Multicystic renal dysplasia"), synonyms);

    assertRefused(expand("{'valueConstraints':" + EVERY_TERM + ",'includeSynonyms':'yes'}"));
  }

  @Test
  void anExpansionIsFilteredNarrowedToActiveTermsAndLabelledInTheRequestedLanguage() throws Exception {
    Answer filtered = expand("{'valueConstraints':" + EVERY_TERM + ",'filter':'INHERITANCE'}");
    assertEquals(List.of(D, O), iris(filtered.body().path("members")));
    assertEquals(2, filtered.body().path("total").asInt());
    Answer active = expand("{'valueConstraints':" + EVERY_TERM + ",'filter':'inheritance','activeOnly':true}");
    assertEquals(List.of(D), iris(active.body().path("members")));
    assertEquals(List.of(C), iris(expand("{'valueConstraints':" + EVERY_TERM + ",'filter':'hp:0000004'}")
        .body().path("members")), "the filter reads the derived code");
    Answer french = expand("{'valueConstraints':" + EVERY_TERM + ",'filter':'anomalie','lang':'fr'}");
    assertEquals(List.of(A), iris(french.body().path("members")));
    assertEquals("Anomalie de la taille", french.body().path("members").get(0).path("display").asText());
    Answer composed = expand("{'valueConstraints':{'values':[{'type':'branch','sourceAcronym':'HP','sourceName':'HP',"
        + "'termBaseIri':'" + R + "','termBaseLabel':'All','operator':'descendant-of'}],'exclude':[{'type':'class',"
        + "'sourceAcronym':'HP','termIri':'" + A + "','termType':'class','termLabel':'a'}]}}");
    assertEquals("complete", composed.body().path("status").asText(), composed.body().toString());
    assertEquals(List.of(D, B, C), iris(composed.body().path("members")),
        "excluding a class removes that class, not the terms below it");
  }

  @Test
  void anExpansionThatCannotBeReadLocallyIsUnavailableWithItsReason() throws Exception {
    for (String acronym : List.of("OTHER", "NOPE")) {
      Answer answer = expand("{'valueConstraints':{'ontologies':[{'acronym':'" + acronym + "'}]}}");
      assertEquals(200, answer.status(), answer.body().toString());
      assertEquals("unavailable", answer.body().path("status").asText());
      assertEquals(0, answer.body().path("total").asInt());
      assertEquals(0, answer.body().path("members").size());
      assertTrue(mentions(answer.body().path("diagnostics"), acronym + " is not served locally"),
          answer.body().toString());
    }
  }

  @Test
  void aMalformedExpansionRequestIsRefused() throws Exception {
    String constraints = "'valueConstraints':" + EVERY_TERM;
    assertRefused(expand("{" + constraints + ",'limit':201}"));
    assertRefused(expand("{" + constraints + ",'limit':0}"));
    assertRefused(expand("{" + constraints + ",'count':201}"));
    assertRefused(expand("{" + constraints + ",'limit':2,'count':3}"));
    assertRefused(expand("{" + constraints + ",'limit':'2'}"));
    assertRefused(expand("{" + constraints + ",'offset':-1}"));
    assertRefused(expand("{" + constraints + ",'activeOnly':'yes'}"));
    assertRefused(expand("{" + constraints + ",'lang':'fr_FR'}"));
    assertRefused(expand("{" + constraints + ",'page':2}"));
    assertRefused(expand("{}"));
    assertRefused(expand("{'valueConstraints':[]}"));
    assertRefused(expand("{'valueConstraints':{'branches':[{'acronym':'HP','uri':'" + R + "','operator':'child-of'}]}}"));
    Answer union = expand("{'valueConstraints':{'values':[{'type':'union','of':[{'type':'ontology',"
        + "'sourceAcronym':'HP','sourceName':'HP'}]}]}}");
    assertRefused(union);
    assertEquals("unsupported-operator", union.body().path("errorReasonKey").asText(), union.body().toString());
    var text = TestHttpClient.send(HttpRequest.newBuilder(
            URI.create("http://localhost:" + SERVER.getLocalPort() + "/value-constraints/expand"))
        .header("Content-Type", "text/plain").POST(HttpRequest.BodyPublishers.ofString("{}")).build());
    assertEquals(415, text.statusCode(), text.body());
  }

  /* --- Diff. --- */

  @Test
  void aDiffReportsTheTermsAddedAndRemovedInExpansionOrder() throws Exception {
    Answer answer = diff("{'before':{'branches':[{'acronym':'HP','uri':'" + A + "'}]},"
        + "'after':{'branches':[{'acronym':'HP','uri':'" + B + "'}]}}");
    assertEquals(200, answer.status(), answer.body().toString());
    JsonNode body = answer.body();
    assertEquals("complete", body.path("status").asText(), body.toString());
    assertEquals(2, body.path("beforeTotal").asInt());
    assertEquals(2, body.path("afterTotal").asInt());
    assertEquals(0, body.path("sharedCount").asInt());
    assertFalse(body.path("truncated").asBoolean());
    assertEquals(2, body.path("addedCount").asInt());
    assertEquals(List.of(D, B), iris(body.path("added")));
    assertEquals("X-MOI-9", body.path("added").get(0).path("code").asText());
    assertEquals(HP_SYSTEM, body.path("added").get(0).path("system").asText());
    assertEquals(2, body.path("removedCount").asInt());
    assertEquals(List.of(A, C), iris(body.path("removed")));
    for (String list : List.of("newlyObsolete", "labelsChanged", "pathsChanged", "metadataChanged")) {
      assertEquals(0, body.path(list).size(), list);
      assertEquals(0, body.path(list + "Count").asInt(), list);
    }
  }

  @Test
  void aDiffWithASideThatCannotBeReadLocallyIsUnavailable() throws Exception {
    Answer answer = diff("{'before':{'ontologies':[{'acronym':'NOPE'}]},'after':" + EVERY_TERM + ",'lang':'fr'}");
    assertEquals(200, answer.status(), answer.body().toString());
    assertEquals("unavailable", answer.body().path("status").asText());
    assertEquals(0, answer.body().path("added").size());
    assertTrue(mentions(answer.body().path("diagnostics"), "before: "), answer.body().toString());
    assertTrue(mentions(answer.body().path("diagnostics"), "NOPE"), answer.body().toString());
  }

  @Test
  void aMalformedDiffRequestIsRefused() throws Exception {
    assertRefused(diff("{'before':" + EVERY_TERM + "}"));
    assertRefused(diff("{'before':" + EVERY_TERM + ",'after':" + EVERY_TERM + ",'limit':2}"));
    assertRefused(diff("{'before':" + EVERY_TERM + ",'after':" + EVERY_TERM + ",'lang':7}"));
    assertRefused(diff("{'before':" + EVERY_TERM + ",'after':{'actions':{}}}"));
    Answer union = diff("{'before':" + EVERY_TERM + ",'after':{'values':[{'type':'union','of':[]}]}}");
    assertRefused(union);
    assertEquals("unsupported-operator", union.body().path("errorReasonKey").asText(), union.body().toString());
  }

  /* --- Verification of a (system, code) pair. --- */

  private static String codeRequest(String system, String code, String constraints) {
    return "{'system':'" + system + "','code':'" + code + "','valueConstraints':" + constraints + "}";
  }

  private static final String BELOW_R = "{'branches':[{'acronym':'HP','uri':'" + R + "'}]}";
  private static final String BELOW_B = "{'branches':[{'acronym':'HP','uri':'" + B + "'}]}";

  @Test
  void aCodeOfAKnownCodeSystemIsResolvedAndCheckedAgainstTheConstraints() throws Exception {
    Answer passed = verify(codeRequest(HP_SYSTEM, "HP:0000003", BELOW_R));
    assertEquals(200, passed.status(), passed.body().toString());
    assertEquals("passed", passed.body().path("status").asText(), passed.body().toString());
    assertEquals(B, passed.body().path("iri").asText(), "the term the code resolved to is reported");

    Answer byNotation = verify("{'system':'" + HP_SYSTEM + "','code':'X-MOI-9','version':'" + HP_VERSION
        + "','valueConstraints':" + BELOW_B + "}");
    assertEquals("passed", byNotation.body().path("status").asText(), byNotation.body().toString());
    assertEquals(D, byNotation.body().path("iri").asText());

    Answer outside = verify(codeRequest(HP_SYSTEM, "HP:0000002", BELOW_B));
    assertEquals("failed", outside.body().path("status").asText(), outside.body().toString());
    assertEquals(A, outside.body().path("iri").asText());
  }

  @Test
  void anUnknownCodeFailsAndAnUnknownCodeSystemIsUnavailable() throws Exception {
    Answer unknownCode = verify(codeRequest(HP_SYSTEM, "HP:9999999", BELOW_R));
    assertEquals(200, unknownCode.status(), unknownCode.body().toString());
    assertEquals("failed", unknownCode.body().path("status").asText());
    assertEquals("controlledTermCodeNotFound", unknownCode.body().path("code").asText());
    assertTrue(unknownCode.body().path("iri").isNull() || unknownCode.body().path("iri").isMissingNode(),
        unknownCode.body().toString());

    Answer unknownSystem = verify(codeRequest("http://example.org/code-systems/unknown", "1", BELOW_R));
    assertEquals(200, unknownSystem.status(), unknownSystem.body().toString());
    assertEquals("unavailable", unknownSystem.body().path("status").asText());
    assertEquals("unavailable", verify(codeRequest("OTHER", "X", BELOW_R)).body().path("status").asText(),
        "a vocabulary the server holds but does not serve");
  }

  @Test
  void aFieldsCompleteConstraintsAreAcceptedAndOnlyItsTermRulesDecide() throws Exception {
    for (String other : List.of("'literals':[]", "'literals':[{'label':'Not known'}]", "'datatype':'iri'",
        "'minLength':1", "'maxLength':25", "'regex':'[A-Z]+'", "'numberType':'xsd:float'", "'minValue':0",
        "'maxValue':9", "'decimalPlace':0", "'decimalPlaces':0", "'unitOfMeasure':'mm'", "'unit':'mm'",
        "'temporalType':'xsd:date'", "'temporalGranularity':'day'", "'finestGranularity':'day'",
        "'coarsestGranularity':'year'", "'timezoneEnabled':false", "'durationType':'xsd:duration'",
        "'booleanType':'xsd:boolean'")) {
      String belowB = "{'requiredValue':false,'multipleChoice':false," + other + "," + BELOW_B.substring(1);
      Answer inside = verify("{'termIri':'" + D + "','valueConstraints':" + belowB + "}");
      assertEquals(200, inside.status(), other + " " + inside.body());
      assertEquals("passed", inside.body().path("status").asText(), other + " " + inside.body());
      Answer outside = verify(codeRequest(HP_SYSTEM, "HP:0000002", belowB));
      assertEquals("failed", outside.body().path("status").asText(), other + " " + outside.body());

      Answer expansion = expand("{'valueConstraints':" + belowB + "}");
      assertEquals(200, expansion.status(), other + " " + expansion.body());
      assertEquals(expand("{'valueConstraints':" + BELOW_B + "}").body(), expansion.body(), other);
      Answer difference = diff("{'before':" + BELOW_B + ",'after':" + belowB + "}");
      assertEquals(200, difference.status(), other + " " + difference.body());
      assertEquals(diff("{'before':" + BELOW_B + ",'after':" + BELOW_B + "}").body(), difference.body(), other);
    }
    String unknown = "{'maximumLength':25," + BELOW_B.substring(1);
    assertRefused(verify("{'termIri':'" + D + "','valueConstraints':" + unknown + "}"));
    assertRefused(expand("{'valueConstraints':" + unknown + "}"));
    assertRefused(diff("{'before':" + BELOW_B + ",'after':" + unknown + "}"));
  }

  @Test
  void aRequestMustIdentifyTheTermOneWay() throws Exception {
    assertRefused(verify("{'termIri':'" + B + "','system':'" + HP_SYSTEM + "','code':'HP:0000003',"
        + "'valueConstraints':" + BELOW_R + "}"));
    assertRefused(verify("{'termIri':'" + B + "','code':'HP:0000003','valueConstraints':" + BELOW_R + "}"));
    assertRefused(verify("{'termIri':'" + B + "','version':'1','valueConstraints':" + BELOW_R + "}"));
    assertRefused(verify("{'code':'HP:0000003','valueConstraints':" + BELOW_R + "}"));
    assertRefused(verify("{'system':'" + HP_SYSTEM + "','valueConstraints':" + BELOW_R + "}"));
    assertRefused(verify(codeRequest(" ", "HP:0000003", BELOW_R)));
    assertRefused(verify(codeRequest("http://loinc.org|2.81", "1", BELOW_R).replace("'code'", "'version':'2.36','code'")));
    Answer iri = verify("{'termIri':'" + B + "','valueConstraints':" + BELOW_R + "}");
    assertEquals("passed", iri.body().path("status").asText(), "the termIri form is unchanged: " + iri.body());
  }
}
