package org.metadatacenter.terms.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.codesystem.CodeSystemRegistry;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Each member of an expansion names the code system of the release it was read from, whatever its source is called now.
 *
 * <p>EX was renamed between its two releases. PEER now claims the IRI EX gave up, and {@code agroportal:EX} holds a
 * release with the same content identity as the first release of EX. No release declares a notation, so every code is
 * derived from the code system of the release.
 */
class ExpansionReleaseIdentityTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String FIRST = "1".repeat(64);
  private static final String SECOND = "2".repeat(64);
  private static final String BEFORE = "https://before.example.org/ex";
  private static final String AFTER = "https://after.example.org/ex";
  private static final String AGRO = "https://agro.example.org/ex";
  private static final String SHARED = "https://shared.example.org/S";
  private static final String HP_SYSTEM = "http://purl.obolibrary.org/obo/hp.owl";
  private static final String HP_TERM = "http://purl.obolibrary.org/obo/HP_0000001";

  @TempDir
  static Path directory;
  private static CatalogSnapshotProvider provider;
  private static ValueConstraintEvaluationService service;

  @BeforeAll
  static void build() throws Exception {
    Path path = directory.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(path.toString())) {
      catalog.initSchema();
      source(catalog, "bioportal", "EX", BEFORE);
      release(catalog, "bioportal", "EX", FIRST, BEFORE + "#A%2FB", SHARED);
      catalog.setOntologyIri("bioportal", "EX", AFTER, null);
      release(catalog, "bioportal", "EX", SECOND, AFTER + "#A%2FB", SHARED);

      source(catalog, "bioportal", "PEER", BEFORE);
      release(catalog, "bioportal", "PEER", FIRST, BEFORE + "#C%2FD");
      source(catalog, "agroportal", "EX", AGRO);
      release(catalog, "agroportal", "EX", FIRST, AGRO + "#E%2FF");

      source(catalog, "bioportal", "CLEARED", "https://cleared.example.org/c");
      release(catalog, "bioportal", "CLEARED", FIRST, "https://cleared.example.org/c#1");
      catalog.clearOntologyIri("bioportal", "CLEARED");
      release(catalog, "bioportal", "CLEARED", SECOND, "https://cleared.example.org/c#2");
      source(catalog, "bioportal", "BARE", null);
      release(catalog, "bioportal", "BARE", FIRST, "https://bare.example.org/b#1");

      source(catalog, "bioportal", "HP", "https://earlier.example.org/hp");
      release(catalog, "bioportal", "HP", FIRST, HP_TERM);
      catalog.setOntologyIri("bioportal", "HP", HP_SYSTEM, null);

      source(catalog, "bioportal-current", "GAZ", null);
      release(catalog, "bioportal-current", "GAZ", FIRST, "https://gaz.example.org/g#1");
    }
    provider = new CatalogSnapshotProvider(CatalogStore.openFile(path.toString()),
        Set.of("EX", "PEER", "CLEARED", "BARE", "HP", "agroportal:EX", "bioportal-current:GAZ"));
    service = new ValueConstraintEvaluationService(provider, CodeSystemRegistry.withProvider(provider));
  }

  @AfterAll
  static void close() {
    provider.close();
  }

  private static void source(CatalogStore catalog, String system, String acronym, @Nullable String iri)
      throws Exception {
    catalog.upsertOntology(new CatalogStore.OntologyInfo(system, acronym, acronym, null, "OWL"));
    if (iri != null) catalog.setOntologyIri(system, acronym, iri, null);
  }

  /** Registers a release holding {@code terms} and makes it the latest. */
  private static void release(CatalogStore catalog, String system, String acronym, String id, String... terms)
      throws Exception {
    Path file = directory.resolve(system + "-" + acronym + "-" + id.charAt(0) + ".sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      for (String term : terms) s.addConcept(term, "Term of release " + id.charAt(0));
      s.materialize();
    }
    String date = "202" + id.charAt(0) + "-01-01";
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(id, acronym, date, date, date + "T00:00:00Z", "OWL", "flat",
        terms.length, 0, file.toString(), system + acronym + id.charAt(0), "open", system));
    catalog.setTag(system, acronym, CatalogStore.TAG_LATEST, id);
  }

  /* --- Helpers. --- */

  private static JsonNode json(String text) throws Exception {
    return JSON.readTree(text.replace('\'', '"'));
  }

  private static String grouped(String... entries) {
    return "{'ontologies':[" + String.join(",", entries) + "]}";
  }

  private static String composed(String... entries) {
    return "{'values':[" + String.join(",", entries) + "]}";
  }

  private static String pin(String acronym, String id) {
    return "{'acronym':'" + acronym + "','version':'" + id + "'}";
  }

  private static String operand(String acronym, String id) {
    return "{'type':'ontology','sourceAcronym':'" + acronym + "','sourceName':'" + acronym + "','version':{'id':'"
        + id + "'}}";
  }

  private static Map<String, ExpandedMember> expand(String constraints, @Nullable String filter) throws Exception {
    var response = service.expand(json(constraints), new ExpansionOptions(filter, 50, 0, false, null));
    assertEquals("complete", response.status(), response.diagnostics().toString());
    return response.members().stream().collect(Collectors.toMap(ExpandedMember::iri, m -> m));
  }

  private static void assertMember(Map<String, ExpandedMember> members, String iri, String system, String version,
                                   @Nullable String code, String acronym) {
    ExpandedMember member = Objects.requireNonNull(members.get(iri), iri);
    assertEquals(system, member.system(), iri);
    assertEquals(version, member.version(), iri);
    assertEquals(code, member.code(), iri);
    assertEquals(acronym, member.sourceAcronym(), iri);
  }

  /* --- A renamed source. --- */

  @Test
  void eachReleaseOfARenamedSourceKeepsItsOwnCodeSystemInEitherOrder() throws Exception {
    for (String rule : List.of(grouped(pin("EX", FIRST), pin("EX", SECOND)), grouped(pin("EX", SECOND), pin("EX", FIRST)),
        composed(operand("EX", FIRST), operand("EX", SECOND)), composed(operand("EX", SECOND), operand("EX", FIRST)))) {
      var members = expand(rule, null);
      assertEquals(Set.of(BEFORE + "#A%2FB", AFTER + "#A%2FB", SHARED), members.keySet(), rule);
      assertMember(members, BEFORE + "#A%2FB", BEFORE, FIRST, "A/B", "EX");
      assertMember(members, AFTER + "#A%2FB", AFTER, SECOND, "A/B", "EX");
      // Both releases hold this term. It is described by one of them, never by a mixture.
      boolean first = rule.indexOf(FIRST) < rule.indexOf(SECOND);
      assertMember(members, SHARED, first ? BEFORE : AFTER, first ? FIRST : SECOND, null, "EX");
    }
  }

  @Test
  void aCodeFilterReadsEachReleaseUnderItsOwnCodeSystemInEitherOrder() throws Exception {
    // Neither the IRIs nor the labels hold the decoded code. The filter reads codes in the order of the sources.
    for (String rule : List.of(grouped(pin("EX", FIRST), pin("EX", SECOND)), grouped(pin("EX", SECOND), pin("EX", FIRST)),
        composed(operand("EX", FIRST), operand("EX", SECOND)), composed(operand("EX", SECOND), operand("EX", FIRST)))) {
      var members = expand(rule, "a/b");
      assertEquals(Set.of(BEFORE + "#A%2FB", AFTER + "#A%2FB"), members.keySet(), rule);
      assertMember(members, BEFORE + "#A%2FB", BEFORE, FIRST, "A/B", "EX");
      assertMember(members, AFTER + "#A%2FB", AFTER, SECOND, "A/B", "EX");
    }
  }

  @Test
  void anUnpinnedSourceNamesTheLatestCodeSystemBesideAPinOfTheEarlierRelease() throws Exception {
    assertMember(expand(grouped("{'acronym':'EX'}"), null), AFTER + "#A%2FB", AFTER, SECOND, "A/B", "EX");
    for (String rule : List.of(grouped("{'acronym':'EX'}", pin("EX", FIRST)),
        grouped(pin("EX", FIRST), "{'acronym':'EX'}"))) {
      var members = expand(rule, "a/b");
      assertMember(members, AFTER + "#A%2FB", AFTER, SECOND, "A/B", "EX");
      assertMember(members, BEFORE + "#A%2FB", BEFORE, FIRST, "A/B", "EX");
    }
  }

  @Test
  void aDiffAcrossTheRenameDescribesEachSideByItsOwnRelease() throws Exception {
    for (boolean forward : List.of(true, false)) {
      var diff = service.diff(json(grouped(pin("EX", forward ? FIRST : SECOND))),
          json(grouped(pin("EX", forward ? SECOND : FIRST))), null);
      assertEquals("complete", diff.status(), diff.diagnostics().toString());
      assertEquals(1, diff.addedCount());
      assertEquals(1, diff.removedCount());
      DiffMember before = forward ? diff.removed().get(0) : diff.added().get(0);
      DiffMember after = forward ? diff.added().get(0) : diff.removed().get(0);
      assertEquals(List.of(BEFORE, FIRST, "A/B"),
          List.of(String.valueOf(before.system()), String.valueOf(before.version()), String.valueOf(before.code())));
      assertEquals(List.of(AFTER, SECOND, "A/B"),
          List.of(String.valueOf(after.system()), String.valueOf(after.version()), String.valueOf(after.code())));
    }
  }

  /* --- Other sources. --- */

  @Test
  void sourcesSharingAnIriOrAContentIdentityStayApart() throws Exception {
    String agro = "{'acronym':'EX','sourceSystem':'agroportal','iri':'" + AGRO + "','version':'" + FIRST + "'}";
    for (String rule : List.of(grouped(pin("EX", FIRST), pin("PEER", FIRST), agro, pin("EX", SECOND)),
        grouped(pin("EX", SECOND), agro, pin("PEER", FIRST), pin("EX", FIRST)))) {
      var members = expand(rule, "/");
      assertMember(members, BEFORE + "#A%2FB", BEFORE, FIRST, "A/B", "EX");
      assertMember(members, BEFORE + "#C%2FD", BEFORE, FIRST, "C/D", "PEER");
      assertMember(members, AGRO + "#E%2FF", AGRO, FIRST, "E/F", "EX");
      assertMember(members, AFTER + "#A%2FB", AFTER, SECOND, "A/B", "EX");
    }
  }

  @Test
  void aReleaseWithoutAnIriIsNamedByItsAcronymAndAnEarlierIriStaysWithItsRelease() throws Exception {
    assertMember(expand(grouped(pin("BARE", FIRST)), null), "https://bare.example.org/b#1", "BARE", FIRST, null, "BARE");
    for (String rule : List.of(grouped(pin("CLEARED", FIRST), pin("CLEARED", SECOND)),
        grouped(pin("CLEARED", SECOND), pin("CLEARED", FIRST)))) {
      var members = expand(rule, null);
      assertMember(members, "https://cleared.example.org/c#1", "https://cleared.example.org/c", FIRST, "1", "CLEARED");
      assertMember(members, "https://cleared.example.org/c#2", "CLEARED", SECOND, null, "CLEARED");
    }
  }

  @Test
  void aCuratedCodeSystemOutranksTheIriRecordedForARelease() throws Exception {
    assertMember(expand(grouped(pin("HP", FIRST)), null), HP_TERM, HP_SYSTEM, FIRST, "HP:0000001", "HP");
  }

  @Test
  void anUnversionedSourceStillMakesTheExpansionUnavailable() throws Exception {
    var response = service.expand(json(grouped(pin("EX", FIRST), "{'acronym':'GAZ'}")), ExpansionOptions.firstPage());
    assertEquals("unavailable", response.status());
    assertTrue(response.members().isEmpty());
    assertTrue(response.diagnostics().stream().anyMatch(d -> d.contains("unversioned GAZ")),
        response.diagnostics().toString());
  }
}
