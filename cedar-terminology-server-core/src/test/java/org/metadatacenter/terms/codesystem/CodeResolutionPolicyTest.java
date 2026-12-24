package org.metadatacenter.terms.codesystem;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.TermVerification;
import org.metadatacenter.terms.evaluation.ValueConstraintEvaluationService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.json.JsonMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Code resolution policy revision 1 and the code mapping it reports. A code shared by several terms is ambiguous
 * wherever it is resolved, an exact-case match precedes case-insensitive ones, a case-sensitive code system admits no
 * case-insensitive match, and a resolution replayed under its mapping gives the same answer after the release's
 * notations change.
 */
class CodeResolutionPolicyTest {

  private static final String NS = "http://ex.org/ex";
  private static final String A = NS + "#A";
  private static final String B = NS + "#B";
  private static final String C = NS + "#c9";
  private static final String D = NS + "#D";
  private static final String ROOT = NS + "#root";
  private static final String OTHER = NS + "#other";
  private static final String HELD = "4".repeat(64);
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir
  Path dir;

  private Path file;
  private CatalogStore catalog;
  private CatalogSnapshotProvider provider;
  private CodeSystemRegistry registry;
  private ValueConstraintEvaluationService evaluation;

  @BeforeEach
  void setUp() throws Exception {
    file = dir.resolve("ex.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      s.addConcept(ROOT, "Root");
      s.addConcept(OTHER, "Other");
      s.addConcept(A, "Alpha");
      s.addConcept(B, "Beta");
      s.addConcept(C, "Gamma");
      s.addConcept(D, "Delta");
      s.addEdge(A, ROOT, "rdfs:subClassOf");
      s.addEdge(C, ROOT, "rdfs:subClassOf");
      s.addEdge(B, OTHER, "rdfs:subClassOf");
      s.addEdge(D, OTHER, "rdfs:subClassOf");
      s.materialize();
      s.addNotations(List.of(
          // SHARED names A and B; A is in the root branch and B is not.
          new SnapshotStore.NotationRow(A, "skos:notation", "SHARED"),
          new SnapshotStore.NotationRow(B, "oboInOwl:id", "SHARED"),
          new SnapshotStore.NotationRow(A, "oboInOwl:id", "ALPHA"),
          // A declares B, which is also the code the code system derives B's IRI from.
          new SnapshotStore.NotationRow(A, "oboInOwl:id", "B"),
          // Mixed and mixed differ only in case.
          new SnapshotStore.NotationRow(C, "skos:notation", "Mixed"),
          new SnapshotStore.NotationRow(D, "skos:notation", "mixed")));
    }
    catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
    catalog.initSchema();
    catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(HELD, "EX", "1.0", "2025-06-01T00:00:00Z",
        "2025-06-02T00:00:00Z", "OWL", "subsumption", 6, 4, file.toString(), "raw-ex", "open"));
    catalog.setTag("EX", CatalogStore.TAG_LATEST, HELD);
    catalog.setOntologyIri("EX", NS, NS + "#");
    provider = new CatalogSnapshotProvider(catalog, Set.of("EX"));
    registry = CodeSystemRegistry.withProvider(provider);
    evaluation = new ValueConstraintEvaluationService(provider, registry);
  }

  @AfterEach
  void tearDown() throws Exception {
    provider.close();
    catalog.close();
  }

  private static ValueConstraints rootBranch() throws Exception {
    return JsonMapper.MAPPER.readValue("{\"branches\":[{\"acronym\":\"EX\",\"uri\":\"" + ROOT + "\"}]}",
        ValueConstraints.class);
  }

  @Test
  void aSharedCodeWhoseCandidatesDifferInMembershipIsAmbiguousByAcronymAndByCanonicalSystem() throws Exception {
    for (String system : List.of("EX", NS)) {
      TermVerification answer = evaluation.verifyCode(system, null, "SHARED", rootBranch());
      assertEquals("failed", answer.status(), system);
      assertEquals("controlledTermCodeAmbiguous", answer.code(), system);
      assertNull(answer.iri(), system);
      assertEquals(List.of(new TermVerification.Candidate(A, "passed"), new TermVerification.Candidate(B, "failed")),
          answer.candidates(), system);
      assertEquals(HELD, Objects.requireNonNull(Objects.requireNonNull(answer.resolution()).release()).id());
    }
    var fhir = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(NS, null, "SHARED"));
    assertEquals("ambiguous", fhir.status());
    assertEquals(List.of(A, B), fhir.candidates());
    assertNull(fhir.termIri());
  }

  @Test
  void aDeclaredCodeThatConflictsWithTheDerivedIriIsAmbiguous() throws Exception {
    var match = resolve("B");
    assertEquals(CodeResolver.Outcome.AMBIGUOUS, match.outcome());
    assertEquals(List.of(A, B), match.candidates());
    var derived = resolve("c9");
    assertEquals(C, derived.iri());
    assertEquals("derived", derived.matchedBy());
    assertEquals("notation", resolve("ALPHA").matchedBy());
  }

  @Test
  void anExactCaseMatchPrecedesCaseInsensitiveOnes() throws Exception {
    assertEquals(C, resolve("Mixed").iri());
    assertEquals(D, resolve("mixed").iri());
    var folded = resolve("MIXED");
    assertEquals(CodeResolver.Outcome.AMBIGUOUS, folded.outcome());
    assertEquals(List.of(D, C), folded.candidates(), "candidates are in code-point order");
    var once = resolve("alpha");
    assertEquals(A, once.iri());
    assertEquals("notationIgnoringCase", once.matchedBy());
  }

  @Test
  void aCaseSensitiveCodeSystemAdmitsNoCaseInsensitiveMatch() throws Exception {
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.recordNotationCapture("extract", Boolean.TRUE);
    }
    var match = resolve("alpha");
    assertEquals(CodeResolver.Outcome.NOT_FOUND, match.outcome());
    assertEquals(Boolean.TRUE, Objects.requireNonNull(match.mapping()).caseSensitive());
    assertEquals(A, resolve("ALPHA").iri());
  }

  @Test
  void aTermIsTranslatedOnlyToACodeThatResolvesBackToIt() throws Exception {
    var alpha = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(null, "EX", null, HELD, A));
    assertEquals("ALPHA", alpha.code(), "SHARED is preferred but names two terms");
    assertEquals(Boolean.TRUE, alpha.codeFromNotation());
    var beta = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(null, "EX", null, HELD, B));
    assertNull(beta.code(), "both of B's codes name another term too");
  }

  @Test
  void aResolutionReplayedUnderItsMappingGivesTheSameAnswerAfterTheNotationsChange() throws Exception {
    TermVerification before = evaluation.verifyCode("EX", HELD, "NEW", rootBranch());
    assertEquals("controlledTermCodeNotFound", before.code());
    CodeMapping first = Objects.requireNonNull(Objects.requireNonNull(before.resolution()).codeMapping());
    assertTrue(first.notationsCaptured());

    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      List<SnapshotStore.NotationRow> rows = new java.util.ArrayList<>(s.allNotations());
      rows.add(new SnapshotStore.NotationRow(C, "skos:notation", "NEW"));
      s.replaceNotations(rows, "backfill:2:raw-ex", null, "2026-12-19T00:00:00Z");
    }

    TermVerification after = evaluation.verifyCode("EX", HELD, "NEW", rootBranch());
    assertEquals("passed", after.status());
    assertEquals(C, after.iri());
    CodeMapping second = Objects.requireNonNull(Objects.requireNonNull(after.resolution()).codeMapping());
    assertNotEquals(first.id(), second.id());
    assertEquals(first.release(), second.release());

    // The whole mapping replays without a version; the identifier alone finds the archived map.
    var whole = CodeMapping.Requested.read(JSON.valueToTree(first));
    TermVerification replayed = evaluation.verifyCode("EX", null, "NEW", whole, rootBranch());
    assertEquals("controlledTermCodeNotFound", replayed.code());
    assertEquals(first, Objects.requireNonNull(replayed.resolution()).codeMapping());
    var byId = CodeMapping.Requested.read(JSON.getNodeFactory().textNode(first.id()));
    assertEquals("controlledTermCodeNotFound", evaluation.verifyCode("EX", HELD, "NEW", byId, rootBranch()).code());
    // The current mapping replays to the current answer.
    var current = CodeMapping.Requested.read(JSON.valueToTree(second));
    assertEquals("passed", evaluation.verifyCode("EX", null, "NEW", current, rootBranch()).status());
  }

  @Test
  void aReleaseWhoseNotationsWereNeverCapturedReplaysByIdentifierAfterABackfill() throws Exception {
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
         var statement = connection.createStatement()) {
      statement.executeUpdate("DELETE FROM notation");
    }
    // Before capture, only the derived IRI is checked, and the mapping says so.
    TermVerification derived = evaluation.verifyCode("EX", HELD, "c9", rootBranch());
    TermVerification missing = evaluation.verifyCode("EX", HELD, "ALPHA", rootBranch());
    assertEquals("passed", derived.status());
    assertEquals("controlledTermCodeNotFound", missing.code());
    CodeMapping uncaptured = Objects.requireNonNull(Objects.requireNonNull(missing.resolution()).codeMapping());
    assertFalse(uncaptured.notationsCaptured());

    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.replaceNotations(List.of(new SnapshotStore.NotationRow(A, "oboInOwl:id", "ALPHA")), "backfill:1:raw-ex", null,
          "2026-12-19T00:00:00Z");
    }
    assertEquals("passed", evaluation.verifyCode("EX", HELD, "ALPHA", rootBranch()).status());

    var byId = CodeMapping.Requested.read(JSON.getNodeFactory().textNode(uncaptured.id()));
    TermVerification replayed = evaluation.verifyCode("EX", HELD, "ALPHA", byId, rootBranch());
    assertEquals("controlledTermCodeNotFound", replayed.code(), "the uncaptured map needs no archive to replay");
    assertEquals(uncaptured, Objects.requireNonNull(replayed.resolution()).codeMapping());
    assertEquals("passed", evaluation.verifyCode("EX", HELD, "c9", byId, rootBranch()).status());
  }

  @Test
  void aMappingThisServerDoesNotHoldIsUnavailableAndATamperedOneIsRefused() throws Exception {
    var unknownId = CodeMapping.Requested.read(JSON.getNodeFactory().textNode("0".repeat(64)));
    assertEquals("unavailable", evaluation.verifyCode("EX", HELD, "ALPHA", unknownId, rootBranch()).status());

    CodeMapping current = Objects.requireNonNull(resolve("ALPHA").mapping());
    CodeMapping unknownMap = CodeMapping.of(HELD, "5".repeat(64), true, null, CodeResolver.POLICY,
        current.derivation());
    assertEquals("unavailable", evaluation.verifyCode("EX", null, "ALPHA",
        CodeMapping.Requested.read(JSON.valueToTree(unknownMap)), rootBranch()).status());
    CodeMapping laterPolicy = CodeMapping.of(HELD, current.notations(), true, null, "2", current.derivation());
    assertEquals("unavailable", evaluation.verifyCode("EX", null, "ALPHA",
        CodeMapping.Requested.read(JSON.valueToTree(laterPolicy)), rootBranch()).status());

    var tampered = JSON.valueToTree(current);
    ((com.fasterxml.jackson.databind.node.ObjectNode) tampered).put("derivation", "suffix " + NS + "/");
    assertThrows(IllegalArgumentException.class, () -> CodeMapping.Requested.read(tampered));
    assertThrows(IllegalArgumentException.class,
        () -> CodeMapping.Requested.read(JSON.getNodeFactory().textNode("short")));
    var otherRelease = CodeMapping.Requested.read(JSON.valueToTree(
        CodeMapping.of("6".repeat(64), current.notations(), true, null, "1", current.derivation())));
    assertThrows(IllegalArgumentException.class,
        () -> evaluation.verifyCode("EX", HELD, "ALPHA", otherRelease, rootBranch()));
  }

  @Test
  void aReplayedDerivationRuleIsAppliedAsRecorded() throws Exception {
    CodeMapping current = Objects.requireNonNull(resolve("c9").mapping());
    CodeMapping noRule = CodeMapping.of(HELD, current.notations(), true, null, CodeResolver.POLICY, null);
    try (SnapshotStore s = SnapshotStore.openForRead(file.toString())) {
      var match = CodeResolver.resolve(s, HELD, registry.entryFor("bioportal", "EX", null).orElseThrow(), "c9",
          CodeMapping.Requested.read(JSON.valueToTree(noRule)));
      assertEquals(CodeResolver.Outcome.NOT_FOUND, match.outcome(), "without a derivation rule c9 names nothing");
    }
    assertThrows(IllegalArgumentException.class, () -> CodeResolver.derivationEntry("nospace"));
    assertThrows(IllegalArgumentException.class, () -> CodeResolver.derivationEntry("unknown " + NS));
  }

  @Test
  void theMappingFormatsHaveFixedTestVectors() {
    // The vectors were computed by an independent implementation of the encoding. A change to either encoding changes
    // them and must take a new format name.
    assertEquals(64, SnapshotStore.uncapturedNotationMap(null).length());
    String uncaptured = SnapshotStore.uncapturedNotationMap(null);
    assertNotEquals(uncaptured, SnapshotStore.uncapturedNotationMap(Boolean.TRUE));
    assertNotEquals(uncaptured, SnapshotStore.digestNotationMap(true, null, List.of()));
    String one = SnapshotStore.digestNotationMap(true, null,
        List.of(new SnapshotStore.NotationRow("urn:a", "skos:notation", "x")));
    String reordered = SnapshotStore.digestNotationMap(true, null, List.of(
        new SnapshotStore.NotationRow("urn:b", "skos:notation", "y"),
        new SnapshotStore.NotationRow("urn:a", "skos:notation", "x")));
    String sorted = SnapshotStore.digestNotationMap(true, null, List.of(
        new SnapshotStore.NotationRow("urn:a", "skos:notation", "x"),
        new SnapshotStore.NotationRow("urn:b", "skos:notation", "y")));
    assertEquals(sorted, reordered, "row order does not matter");
    // A tab inside a value cannot imitate a field boundary.
    assertNotEquals(SnapshotStore.digestNotationMap(true, null,
            List.of(new SnapshotStore.NotationRow("urn:a", "p\tq", "x"))),
        SnapshotStore.digestNotationMap(true, null, List.of(new SnapshotStore.NotationRow("urn:a\tp", "q", "x"))));
    assertEquals(GOLDEN_ONE_ROW, one);
    assertEquals(GOLDEN_MAPPING, CodeMapping.of("a".repeat(64), one, true, null, "1", "hashFragment urn:x#").id());
    assertFalse(new CodeMapping(CodeMapping.FORMAT, "a".repeat(64), one, true, null, "1", null, "0".repeat(64))
        .intact());
  }

  private static final String GOLDEN_ONE_ROW = "27f4f3a3cc5597587628b2cdec2319575cf4006685d08e20c86cc18405f04fb3";
  private static final String GOLDEN_MAPPING = "a98ecae6c018c910f51d86b2a2e14c60e7a9a8085281d3919d0be34c1548e295";

  private CodeResolver.Match resolve(String code) throws Exception {
    try (SnapshotStore s = SnapshotStore.openForRead(file.toString())) {
      return CodeResolver.resolve(s, HELD, registry.entryFor("bioportal", "EX", null).orElseThrow(), code, null);
    }
  }

  @Test
  void codeSelectorsKeepTagDiscoverySeparateFromPublisherVersions() throws Exception {
    catalog.setTag("EX", "moving", HELD);
    for (String system : List.of("bioportal:EX", NS)) {
      for (String tag : List.of("latest", "LATEST", "moving")) {
        assertEquals("UNAVAILABLE", evaluation.resolveCode(system, tag, "ALPHA").outcome().name(), system);
      }
      for (String version : List.of("", " ", HELD + " ", " 1.0")) {
        assertEquals("INVALID", evaluation.resolveCode(system, version, "ALPHA").outcome().name(), system);
      }
      assertEquals(A, evaluation.resolveCode(system, "1.0", "ALPHA").termIri());
      assertEquals(A, evaluation.resolveCode(system, null, "ALPHA").termIri());
    }
  }

  @Test
  void separateCodesRequireExplicitSelectionAndReportTheirOrigin() throws Exception {
    String digest;
    try (var db = SnapshotStore.openFile(file.toString())) {
      digest = db.archiveNotationMap(List.of(new SnapshotStore.NotationRow(A, "skos:notation", "LEGACY")),
          true, false, "root-assertions-v1:EX:private", "2026");
    }
    var listing = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
        null, "EX", null, HELD, null, null, true));
    var options = Objects.requireNonNull(listing.availableCodeMappings());
    assertEquals(2, options.size());
    assertTrue(options.get(0).current());
    assertFalse(options.get(1).current());
    assertEquals(1, options.get(1).entries());
    assertEquals("root-assertions-v1", options.get(1).origin());
    assertFalse(JSON.writeValueAsString(listing).contains("private"));
    var saved = options.get(1).codeMapping();
    assertEquals(digest, saved.notations());
    for (var token : List.<com.fasterxml.jackson.databind.JsonNode>of(
        JSON.valueToTree(saved), JSON.valueToTree(saved.id()))) {
      var reverse = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "bioportal", "EX", null, HELD, A, token));
      assertEquals("LEGACY", reverse.code());
      assertEquals(true, reverse.codeFromNotation());
      assertEquals(saved, reverse.codeMapping());
      var forward = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          NS, HELD, "legacy", token));
      assertEquals(A, forward.termIri());
      assertEquals(saved, forward.codeMapping());
      assertEquals("notationIgnoringCase", forward.matchedBy());
      assertEquals("invalid", registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          null, "EX", null, null, A, token)).status());
    }
    var wrong = CodeMapping.of("other", digest, true, false, CodeResolver.POLICY, saved.derivation());
    for (var token : List.<com.fasterxml.jackson.databind.JsonNode>of(
        JSON.valueToTree(wrong), JSON.valueToTree("f".repeat(64)), JSON.valueToTree("bad"))) {
      var r = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(null, "EX", null, HELD, A, token));
      assertTrue(List.of("invalid", "unavailable").contains(r.status()));
      assertTrue(r.code() == null);
    }
    assertEquals("ALPHA", registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
        null, "EX", null, HELD, A)).code());
    assertEquals("unmapped", registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
        NS, HELD, "LEGACY")).status());
  }
}
