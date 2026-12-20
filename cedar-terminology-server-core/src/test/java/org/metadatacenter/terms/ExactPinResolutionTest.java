package org.metadatacenter.terms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.codesystem.CodeSystemRegistry;
import org.metadatacenter.terms.evaluation.ExpansionOptions;
import org.metadatacenter.terms.evaluation.ValueConstraintEvaluationService;
import org.metadatacenter.terms.search.HierarchyLookup;
import org.metadatacenter.terms.search.ResourceDescription;
import org.metadatacenter.terms.search.ResourceDescriptionService;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.search.VersionedPropertyService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.json.JsonMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A pinned release that is not held is unavailable at every consumer, even when the held release declares a version,
 * or a tag is named, with exactly the text of the missing identity. The held release is the control: pinned by its
 * own identity, each consumer answers from it.
 */
class ExactPinResolutionTest {

  private static final String BASE = "http://ex.org/EX_";
  private static final String HELD = "1".repeat(64);
  private static final String MISSING = "3".repeat(64);
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir
  Path dir;

  private CatalogStore catalog;
  private CatalogSnapshotProvider provider;

  @BeforeEach
  void setUp() throws Exception {
    Path file = dir.resolve("held.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      s.addConcept(BASE + "1", "Disease");
      s.addConcept(BASE + "2", "Melanoma");
      s.addEdge(BASE + "2", BASE + "1", "rdfs:subClassOf");
      s.materialize();
      s.addNotations(List.of(new SnapshotStore.NotationRow(BASE + "2", "skos:notation", "EX:2")));
    }
    catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
    catalog.initSchema();
    catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
    // The held release declares a version that reads exactly like the missing identity.
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(HELD, "EX", MISSING, "2025-06-01T00:00:00Z",
        "2025-06-02T00:00:00Z", "OWL", "subsumption", 2, 1, file.toString(), "raw-held", "open"));
    catalog.setTag("EX", CatalogStore.TAG_LATEST, HELD);
    catalog.setTag("EX", "historic", HELD);
    catalog.setOntologyIri("EX", "http://ex.org/ex", BASE);
    provider = new CatalogSnapshotProvider(catalog, Set.of("EX"));
  }

  @AfterEach
  void tearDown() throws Exception {
    provider.close();
    catalog.close();
  }

  private static String ontology(String version) {
    return "{\"ontologies\":[{\"acronym\":\"EX\",\"version\":" + version + "}]}";
  }

  private static String mapping(String id) {
    return "{\"id\":\"" + id + "\"}";
  }

  private static String text(String id) {
    return "\"" + id + "\"";
  }

  private static ValueConstraints constraints(String json) throws Exception {
    return JsonMapper.MAPPER.readValue(json, ValueConstraints.class);
  }

  @Test
  void integratedSearchAndRetrieveRefuseAMissingPinWhateverItsForm() throws Exception {
    SqliteTerminologyService local = new SqliteTerminologyService(provider, null);
    for (String version : List.of(mapping(MISSING), text(MISSING))) {
      ValueConstraints vc = constraints(ontology(version));
      assertThrows(PinnedVersionUnavailableException.class,
          () -> local.integratedSearch(Optional.of("Melanoma"), vc, 1, 10, "unused", null), version);
      assertThrows(PinnedVersionUnavailableException.class,
          () -> local.integratedRetrieve(vc, 1, 10, "unused"), version);
    }
    assertEquals(1, local.integratedSearch(Optional.of("Melanoma"), constraints(ontology(mapping(HELD))), 1, 10,
        "unused", null).getCollection().size());
  }

  @Test
  void aMappingPinsItsIdExactlyWhileABareStringMayNameATag() throws Exception {
    SqliteTerminologyService local = new SqliteTerminologyService(provider, null);
    assertThrows(PinnedVersionUnavailableException.class, () -> local.integratedSearch(Optional.of("Melanoma"),
        constraints(ontology(mapping("historic"))), 1, 10, "unused", null));
    assertEquals(1, local.integratedSearch(Optional.of("Melanoma"), constraints(ontology(text("historic"))), 1, 10,
        "unused", null).getCollection().size());
  }

  @Test
  void membershipIsUnavailableForAMissingPin() throws Exception {
    TermMembershipVerifier verifier = new TermMembershipVerifier(provider, null);
    for (String version : List.of(mapping(MISSING), text(MISSING))) {
      assertEquals("unavailable", verifier.verify(BASE + "2", constraints(ontology(version)), "").status(), version);
    }
    assertEquals("passed", verifier.verify(BASE + "2", constraints(ontology(mapping(HELD))), "").status());
  }

  @Test
  void expansionAndCodeVerificationAreUnavailableForAMissingPin() throws Exception {
    var evaluation = new ValueConstraintEvaluationService(provider, CodeSystemRegistry.withProvider(provider));
    ExpansionOptions options = new ExpansionOptions(null, 10, 0, false, null);
    for (String version : List.of(mapping(MISSING), text(MISSING))) {
      JsonNode vc = JSON.readTree(ontology(version));
      assertEquals("unavailable", evaluation.expand(vc, options).status(), version);
    }
    assertEquals("complete", evaluation.expand(JSON.readTree(ontology(mapping(HELD))), options).status());

    ValueConstraints any = constraints(ontology(mapping(HELD)));
    assertEquals("unavailable", evaluation.verifyCode("EX", MISSING, "EX:2", any).status());
    assertEquals("unavailable", evaluation.verifyCode("EX|" + MISSING, null, "EX:2", any).status());
    assertEquals("passed", evaluation.verifyCode("EX", HELD, "EX:2", any).status());
  }

  @Test
  void codeSystemTranslationDoesNotReadAnotherReleaseForAMissingPin() throws Exception {
    CodeSystemRegistry registry = CodeSystemRegistry.withProvider(provider);
    var toCedar = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest("http://ex.org/ex", MISSING, "2"));
    assertEquals("unheld", toCedar.status());
    assertFalse(Boolean.TRUE.equals(toCedar.termVerified()));
    var toFhir = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(null, "EX", null, MISSING, BASE + "2"));
    assertEquals("unheld", toFhir.status(), "missing explicit release pin must fail closed in cedarToFhir");
    assertEquals("versionNotHeld", toFhir.reason());
    assertEquals(null, toFhir.code(), "must not derive a code for a missing explicit release");
    assertEquals(null, toFhir.display(), "the held release's label is not read for a missing pin");
    var control = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(null, "EX", null, HELD, BASE + "2"));
    assertEquals("resolved", control.status());
    assertEquals("Melanoma", control.display());
  }

  @Test
  void storedObjectPinLatestAndWhitespaceFailClosedAcrossConsumers() throws Exception {
    SqliteTerminologyService local = new SqliteTerminologyService(provider, null);
    TermMembershipVerifier verifier = new TermMembershipVerifier(provider, null);
    var evaluation = new ValueConstraintEvaluationService(provider, CodeSystemRegistry.withProvider(provider));
    ExpansionOptions options = new ExpansionOptions(null, 10, 0, false, null);

    for (String badId : List.of("latest", "LATEST", " " + HELD + " ", "v1")) {
      String groupedJson = ontology(mapping(badId));
      ValueConstraints groupedVc = constraints(groupedJson);
      assertThrows(PinnedVersionUnavailableException.class,
          () -> local.integratedSearch(Optional.of("Melanoma"), groupedVc, 1, 10, "unused", null), badId);
      assertThrows(PinnedVersionUnavailableException.class,
          () -> local.integratedRetrieve(groupedVc, 1, 10, "unused"), badId);
      assertEquals("unavailable", verifier.verify(BASE + "2", groupedVc, "").status(), badId);
      assertEquals("unavailable", evaluation.expand(JSON.readTree(groupedJson), options).status(), badId);

      String composedJson = "{\"values\":[{\"type\":\"ontology\",\"sourceAcronym\":\"EX\",\"sourceName\":\"EX\","
          + "\"version\":{\"id\":\"" + badId + "\"}}]}";
      ValueConstraints composedVc = constraints(composedJson);
      assertEquals("unavailable", verifier.verify(BASE + "2", composedVc, "").status(), "composed:" + badId);
      assertEquals("unavailable", evaluation.expand(JSON.readTree(composedJson), options).status(), "composed:" + badId);
    }

    // Discovery bare string "latest" stays distinct from a stored object pin.
    String discoveryLatest = ontology(text("latest"));
    assertEquals("complete", evaluation.expand(JSON.readTree(discoveryLatest), options).status());
    assertEquals("passed", verifier.verify(BASE + "2", constraints(discoveryLatest), "").status());
  }

  @Test
  void searchHierarchyDescriptionsAndPropertiesReportAMissingPinAsNotHeld() throws Exception {
    VersionAwareSearchService search = new VersionAwareSearchService(provider, null);
    SearchResponse response = search.search(new SearchRequest("Melanoma", List.of("class"), List.of(
        new SearchRequest.SourceSelector(null, "EX", new SearchRequest.VersionSelector(MISSING))), null));
    assertEquals(SearchResponse.SourceBlock.REASON_VERSION_NOT_HELD, response.sources().get(0).reason());
    assertInstanceOf(HierarchyLookup.ReleaseNotHeld.class, search.hierarchy("EX", BASE + "2", MISSING, 0, 10));
    assertInstanceOf(HierarchyLookup.Found.class, search.hierarchy("EX", BASE + "2", HELD, 0, 10));

    ResourceDescriptionService descriptions = new ResourceDescriptionService(provider);
    var missing = new ResourceDescription.Reference("class", "bioportal", "EX", null, BASE + "2", null,
        new SearchResponse.VersionInfo(MISSING, null, null));
    assertThrows(ResourceDescriptionService.NotFoundException.class, () -> descriptions.describe(missing));

    VersionedPropertyService properties = new VersionedPropertyService(provider, null);
    assertThrows(VersionedPropertyService.NotHeld.class,
        () -> properties.find("EX", MISSING, "http://ex.org/p", "annotation"));
  }
}
