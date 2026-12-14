package org.metadatacenter.terms.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;
import org.metadatacenter.util.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The revision extension of the batch description service: validators, unchanged answers and source
 * revisions, against a synthetic catalog with two providers and several releases of one source.
 */
class ResourceRevisionsTest {
  private static final ObjectMapper JSON = JsonMapper.STRICT_MAPPER;
  private static final String DOID_4 = "http://purl.obolibrary.org/obo/DOID_4";
  private static final String DOID_9351 = "http://purl.obolibrary.org/obo/DOID_9351";
  private static final String EPA_477 = "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/477";
  private static final String EPA_475 = "https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/475";
  @TempDir Path dir;

  /** A catalog with DOID at two releases (latest on the first) and one EPA value-set release. */
  private final class Fixture implements AutoCloseable {
    final CatalogStore catalog;
    final AtomicLong clock = new AtomicLong();
    final ControlledProvider provider;
    final ResourceDescriptionService service;
    final Path doidV1;

    Fixture() throws Exception {
      catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("DOID", "Human Disease Ontology",
          "http://purl.obolibrary.org/obo/doid", "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("EPA-PFAS", "EPA PFAS Method Lists",
          "https://metadatacenter.org/terminology/value-sets/epa-pfas", "custom"));
      doidV1 = snapshot("doid-v1.sqlite", bioportal("https://bioportal.bioontology.org/ontologies/{sourceAcronym}?p=classes&conceptid={termIri}"),
          List.of(DOID_4, DOID_9351));
      Path doidV2 = snapshot("doid-v2.sqlite", bioportal(
          "https://bioportal.bioontology.org/ontologies/{sourceAcronym}/releases/{version.id}?conceptid={termIri}"),
          List.of(DOID_4, DOID_9351));
      Path epa = snapshot("epa-v1.sqlite", new SourcePresentation("epa", "EPA",
          Map.of("class", new SourcePresentation.LinkPattern("{termIriRaw}", null)),
          Map.of(EPA_477, new SourcePresentation.LinkPattern(EPA_477, null),
              EPA_475, new SourcePresentation.LinkPattern(EPA_475, null))), List.of(EPA_477, EPA_475));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("doid-v1", "DOID", "2025-05-01", "2025-05-02", "2025-05-03",
          "OWL", "subsumption", 2, 1, doidV1.toString(), "r1", "public"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("doid-v2", "DOID", "2026-07-01", "2026-07-02", "2026-07-03",
          "OWL", "subsumption", 2, 1, doidV2.toString(), "r2", "public"));
      catalog.setTag("DOID", CatalogStore.TAG_LATEST, "doid-v1");
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("epa-v1", "EPA-PFAS", "2026-10", "2026-10-27", "2026-10-27",
          "custom", "membership", 2, 1, epa.toString(), "r3", "public"));
      catalog.setTag("EPA-PFAS", CatalogStore.TAG_LATEST, "epa-v1");
      provider = new ControlledProvider(catalog, Set.of("DOID", "EPA-PFAS"));
      service = new ResourceDescriptionService(provider, new ResourceRevisions(provider, 1_000, clock::get));
    }

    /** Lets the revision memo expire, as two seconds passing would. */
    void elapse() { clock.addAndGet(2_000_000_000L); }

    @Override public void close() { provider.close(); }
  }

  /** A provider whose serving and catalog reads a test can withdraw or observe. */
  private static final class ControlledProvider extends CatalogSnapshotProvider {
    final Set<String> withdrawn = new java.util.HashSet<>();
    int catalogReads;
    @Nullable Runnable beforeIdentity;

    ControlledProvider(CatalogStore catalog, Set<String> allowed) { super(catalog, allowed); }

    @Override public boolean serves(String ontology) {
      return !withdrawn.contains(ontology) && super.serves(ontology);
    }

    @Override public CatalogStore catalog() {
      catalogReads++;
      return super.catalog();
    }

    @Override public Optional<CatalogStore.SnapshotIdentity> sourceIdentity(String ontology, @Nullable String version)
        throws SQLException {
      Runnable hook = beforeIdentity;
      if (hook != null) { beforeIdentity = null; hook.run(); }
      return super.sourceIdentity(ontology, version);
    }
  }

  @Test void negotiatedBatchCarriesValidatorsAndSourceRevisionsForMixedProvidersAndPins() throws Exception {
    try (var f = new Fixture()) {
      var response = f.service.describeBatchWithRevisions(items(
          item("pin-v1", classRef("DOID", "bioportal", DOID_9351, "doid-v1"), null),
          item("pin-v2", classRef("DOID", "bioportal", DOID_9351, "doid-v2"), null),
          item("alias", classRef("DOID", "bioportal", DOID_9351, null), null),
          item("set-477", setRef("EPA-PFAS", "epa", EPA_477), null),
          item("set-475", setRef("EPA-PFAS", "epa", EPA_475), null),
          item("missing-pin", classRef("DOID", "bioportal", DOID_9351, "never-held"), null)));
      var byKey = byKey(response);
      assertEquals(List.of("pin-v1", "pin-v2", "alias", "set-477", "set-475", "missing-pin"),
          response.results().stream().map(BatchResourceDescription.RevisionResult::key).toList());
      for (String key : List.of("pin-v1", "pin-v2", "alias", "set-477", "set-475")) {
        var result = byKey.get(key);
        assertNotNull(result.description(), key);
        assertNull(result.unchanged(), key);
        assertNull(result.error(), key);
        assertTrue(requireNonNull(result.validator()).matches("v1-[A-Za-z0-9_-]{22}"), key);
        assertTrue(TerminologyLinksContract.violations("ResourceDescription",
            JSON.valueToTree(result.description())).isEmpty(), key);
      }
      // The alias resolves to the pin's release and description, yet their validators differ.
      assertEquals(byKey.get("pin-v1").description(), byKey.get("alias").description());
      assertNotEquals(byKey.get("pin-v1").validator(), byKey.get("alias").validator());
      assertNotEquals(byKey.get("set-477").validator(), byKey.get("set-475").validator());
      // A missing exact pin is an error, never latest, and has no validator.
      var missing = byKey.get("missing-pin");
      assertEquals(404, requireNonNull(missing.error()).statusCode);
      assertNull(missing.description());
      assertNull(missing.validator());
      assertEquals(Set.of("DOID", "EPA-PFAS"), response.sources().keySet());
      for (String revision : response.sources().values()) assertTrue(revision.matches("s1-[A-Za-z0-9_-]{22}"));
      // The wire form keeps the closed result shape: absent members are omitted, not null.
      JsonNode wire = JSON.readTree(JSON.writeValueAsBytes(response));
      assertFalse(wire.at("/results/0").has("unchanged"));
      assertFalse(wire.at("/results/5").has("validator"));
      assertTrue(wire.has("sources"));
    }
  }

  @Test void revalidationAnswersUnchangedAndChangedInOneBatchAfterLatestMoves() throws Exception {
    try (var f = new Fixture()) {
      var refs = new Keyed<>(Map.of(
          "pin", classRef("DOID", "bioportal", DOID_4, "doid-v1"),
          "alias", classRef("DOID", "bioportal", DOID_4, null),
          "set", setRef("EPA-PFAS", "epa", EPA_477)));
      var first = byKey(f.service.describeBatchWithRevisions(items(
          item("pin", refs.get("pin"), null), item("alias", refs.get("alias"), null), item("set", refs.get("set"), null))));
      var firstSources = f.service.sourceRevisions(List.of("DOID", "EPA-PFAS")).sources();

      // Warm revalidation with every validator: nothing is described again.
      var warm = f.service.describeBatchWithRevisions(items(
          item("pin", refs.get("pin"), first.get("pin").validator()),
          item("alias", refs.get("alias"), first.get("alias").validator()),
          item("set", refs.get("set"), first.get("set").validator())));
      for (var result : warm.results()) {
        assertEquals(Boolean.TRUE, result.unchanged(), result.key());
        assertNull(result.description(), result.key());
        assertEquals(first.get(result.key()).validator(), result.validator());
      }
      byte[] warmBytes = JSON.writeValueAsBytes(warm);
      assertFalse(new String(warmBytes, StandardCharsets.UTF_8).contains("landingPage"));

      // An ingest moves latest. The alias changes; the pin and the unrelated EPA source do not.
      f.catalog.setTag("DOID", CatalogStore.TAG_LATEST, "doid-v2");
      f.elapse();
      var moved = byKey(f.service.describeBatchWithRevisions(items(
          item("pin", refs.get("pin"), first.get("pin").validator()),
          item("alias", refs.get("alias"), first.get("alias").validator()),
          item("set", refs.get("set"), first.get("set").validator()))));
      assertEquals(Boolean.TRUE, moved.get("pin").unchanged());
      assertEquals(Boolean.TRUE, moved.get("set").unchanged());
      var alias = requireNonNull(moved.get("alias").description());
      assertEquals("doid-v2", requireNonNull(alias.constraint().version()).id());
      assertTrue(requireNonNull(requireNonNull(alias.links()).landingPage()).contains("/releases/doid-v2"));
      assertNotEquals(first.get("alias").validator(), moved.get("alias").validator());
      var movedSources = f.service.sourceRevisions(List.of("DOID", "EPA-PFAS")).sources();
      assertNotEquals(firstSources.get("DOID"), movedSources.get("DOID"));
      assertEquals(firstSources.get("EPA-PFAS"), movedSources.get("EPA-PFAS"), "an unrelated source keeps its revision");
    }
  }

  @Test void urlOnlyCorrectionChangesValidatorAndSourceRevisionWithoutANewRelease() throws Exception {
    try (var f = new Fixture()) {
      var ref = classRef("DOID", "bioportal", DOID_9351, null);
      var before = byKey(f.service.describeBatchWithRevisions(items(item("k", ref, null)))).get("k");
      String revisionBefore = f.service.sourceRevisions(List.of("DOID")).sources().get("DOID");
      try (var store = SnapshotStore.openFile(f.doidV1.toString())) {
        store.setMeta(SourcePresentation.META_KEY, JSON.writeValueAsString(bioportal(
            "https://bioportal.example.org/corrected/{sourceAcronym}?conceptid={termIri}")));
      }
      // Within the reuse window the source revision is the remembered one; the validator is not.
      var during = byKey(f.service.describeBatchWithRevisions(items(item("k", ref, before.validator())))).get("k");
      assertNull(during.unchanged());
      assertEquals("doid-v1", requireNonNull(requireNonNull(during.description()).constraint().version()).id());
      assertTrue(requireNonNull(requireNonNull(during.description().links()).landingPage())
          .startsWith("https://bioportal.example.org/corrected/DOID"));
      assertEquals(revisionBefore, f.service.sourceRevisions(List.of("DOID")).sources().get("DOID"));
      f.elapse();
      assertNotEquals(revisionBefore, f.service.sourceRevisions(List.of("DOID")).sources().get("DOID"));
    }
  }

  @Test void currentAccessAndHeldReleasesAreCheckedBeforeAnyValidatorIsCompared() throws Exception {
    try (var f = new Fixture()) {
      var pin = classRef("DOID", "bioportal", DOID_9351, "doid-v2");
      var set = setRef("EPA-PFAS", "epa", EPA_477);
      var first = byKey(f.service.describeBatchWithRevisions(items(item("pin", pin, null), item("set", set, null))));
      String servedRevision = f.service.sourceRevisions(List.of("DOID")).sources().get("DOID");
      f.provider.withdrawn.add("DOID");
      f.elapse();
      var after = f.service.describeBatchWithRevisions(items(
          item("pin", pin, first.get("pin").validator()), item("set", set, first.get("set").validator())));
      var results = byKey(after);
      assertEquals(404, requireNonNull(results.get("pin").error()).statusCode, "a matching validator never outlives access");
      assertNull(results.get("pin").unchanged());
      assertNull(results.get("pin").validator());
      assertEquals(Boolean.TRUE, results.get("set").unchanged(), "a sibling keeps its answer");
      assertNotEquals(servedRevision, after.sources().get("DOID"), "withdrawal is reported as a source change");
    }
  }

  @Test void validatorsBindTheRequestedIdentityAndIgnoreTheCorrelationKey() throws Exception {
    try (var f = new Fixture()) {
      var pin = classRef("DOID", "bioportal", DOID_4, "doid-v1");
      var alias = classRef("DOID", "bioportal", DOID_4, "latest");
      var noAuthority = classRef("DOID", null, DOID_4, "doid-v1");
      var wrongAuthority = classRef("DOID", "epa", DOID_4, "doid-v1");
      var first = byKey(f.service.describeBatchWithRevisions(items(
          item("a", pin, null), item("b", pin, null), item("alias", alias, null),
          item("none", noAuthority, null), item("wrong", wrongAuthority, null))));
      assertEquals(first.get("a").validator(), first.get("b").validator(), "the key is not part of a validator");
      assertEquals(404, requireNonNull(first.get("wrong").error()).statusCode, "authority ambiguity is never guessed");
      assertEquals("bioportal", requireNonNull(first.get("none").description()).constraint().sourceSystem());
      assertNotEquals(first.get("a").validator(), first.get("none").validator());
      // The pin's validator does not confirm the alias, even though both describe the same release.
      var crossed = byKey(f.service.describeBatchWithRevisions(items(
          item("alias", alias, first.get("a").validator()), item("pin", pin, first.get("alias").validator()))));
      assertNotNull(crossed.get("alias").description());
      assertNotNull(crossed.get("pin").description());
      // A fresh service, as after a restart or on another instance with the same catalog, issues the same validators.
      try (var other = new CatalogSnapshotProvider(f.catalog, Set.of("DOID", "EPA-PFAS")) {
        @Override public void close() {}
      }) {
        var again = byKey(new ResourceDescriptionService(other).describeBatchWithRevisions(items(item("x", pin, null))));
        assertEquals(first.get("a").validator(), again.get("x").validator());
      }
    }
  }

  @Test void malformedForeignOrDuplicatedValidatorsAreAnsweredInFullOrRefusedAsEnvelopes() throws Exception {
    try (var f = new Fixture()) {
      var ref = classRef("DOID", "bioportal", DOID_4, "doid-v1");
      ObjectNode root = JSON.createObjectNode();
      ArrayNode array = root.putArray("items");
      array.addObject().put("key", "number").set("reference", JSON.valueToTree(ref));
      ((ObjectNode) array.get(0)).put("ifNoneMatch", 42);
      array.addObject().put("key", "long").put("ifNoneMatch", "v1-" + "a".repeat(80)).set("reference", JSON.valueToTree(ref));
      array.addObject().put("key", "quoted").put("ifNoneMatch", "\"v1-abc\"").set("reference", JSON.valueToTree(ref));
      array.addObject().put("key", "empty").put("ifNoneMatch", "").set("reference", JSON.valueToTree(ref));
      array.addObject().put("key", "foreign").put("ifNoneMatch", "v1-AAAAAAAAAAAAAAAAAAAAAA").set("reference", JSON.valueToTree(ref));
      array.addObject().put("key", "bad-ref").put("ifNoneMatch", "v1-AAAAAAAAAAAAAAAAAAAAAA")
          .putObject("reference").put("type", "class").put("sourceAcronym", "DOID");
      var parsed = TerminologyLinksContract.readBatchRequest(JSON.writeValueAsBytes(root), true);
      assertNull(parsed.get(0).ifNoneMatch());
      assertNull(parsed.get(1).ifNoneMatch());
      assertNull(parsed.get(2).ifNoneMatch());
      assertNull(parsed.get(3).ifNoneMatch());
      assertEquals("v1-AAAAAAAAAAAAAAAAAAAAAA", parsed.get(4).ifNoneMatch());
      var results = f.service.describeBatchWithRevisions(parsed).results();
      for (int i = 0; i < 5; i++) {
        assertNotNull(results.get(i).description(), results.get(i).key());
        assertNull(results.get(i).unchanged(), results.get(i).key());
      }
      assertEquals(400, requireNonNull(results.get(5).error()).statusCode);

      // The plain request stays closed; the revalidation request keeps every envelope rule.
      String plain = "{\"items\":[{\"key\":\"k\",\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\"},"
          + "\"ifNoneMatch\":\"v1-AAAAAAAAAAAAAAAAAAAAAA\"}]}";
      assertEnvelopeRefused(plain, false);
      assertEquals(1, TerminologyLinksContract.readBatchRequest(plain.getBytes(StandardCharsets.UTF_8), true).size());
      assertEnvelopeRefused("{\"items\":[{\"key\":\"dup\",\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\"}},"
          + "{\"key\":\"dup\",\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\"}}]}", true);
      assertEnvelopeRefused("{\"items\":[{\"key\":\"k\",\"reference\":{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\"},"
          + "\"validator\":\"v1-AAAAAAAAAAAAAAAAAAAAAA\"}]}", true);
      assertEnvelopeRefused("{\"items\":[],\"sources\":{}}", true);
    }
  }

  @Test void legacyBatchKeepsItsExactShape() throws Exception {
    try (var f = new Fixture()) {
      var response = f.service.describeBatch(items(item("k", classRef("DOID", "bioportal", DOID_4, null), null)));
      JsonNode wire = JSON.readTree(JSON.writeValueAsBytes(response));
      assertEquals(Set.of("results"), fieldNames(wire));
      assertEquals(Set.of("key", "description"), fieldNames(wire.at("/results/0")));
    }
  }

  @Test void sourceRevisionsAreRememberedBrieflyAndOnlyForServedSources() throws Exception {
    try (var f = new Fixture()) {
      var revisions = new ResourceRevisions(f.provider, 1_000, f.clock::get);
      int reads = f.provider.catalogReads;
      String doid = revisions.sourceRevision("DOID");
      String again = revisions.sourceRevision("DOID");
      assertEquals(doid, again);
      assertEquals(reads + 1, f.provider.catalogReads, "the second read within the window reuses the first");
      for (int i = 0; i < 50; i++) revisions.sourceRevision("UNSERVED-" + i);
      assertEquals(reads + 1, f.provider.catalogReads, "unserved acronyms never read the catalog");
      assertEquals(revisions.sourceRevision("UNSERVED-1"), revisions.sourceRevision("UNSERVED-1"));
      assertNotEquals(revisions.sourceRevision("UNSERVED-1"), revisions.sourceRevision("UNSERVED-2"));
      f.elapse();
      assertEquals(doid, revisions.sourceRevision("DOID"), "an unchanged catalog keeps its revision");
      assertEquals(reads + 2, f.provider.catalogReads);
      // Without a local store nothing is served, and the revision says so the same way every time.
      assertEquals(new ResourceRevisions(null).sourceRevision("X"), new ResourceRevisions(null).sourceRevision("X"));
      // Sorted, deduplicated output for the GET route.
      assertEquals(List.of("A", "DOID"), new ArrayList<>(f.service.sourceRevisions(List.of("DOID", "A", "DOID")).sources().keySet()));
    }
  }

  @Test void sourceRevisionsAreReadBeforeItemsResolveSoARaceIsRevalidatedNotMissed() throws Exception {
    try (var f = new Fixture()) {
      var alias = classRef("DOID", "bioportal", DOID_4, null);
      String before = f.service.sourceRevisions(List.of("DOID")).sources().get("DOID");
      // The ingest lands while the batch resolves its item, after the alias was bound to its release.
      f.provider.beforeIdentity = () -> {
        try { f.catalog.setTag("DOID", CatalogStore.TAG_LATEST, "doid-v2"); }
        catch (SQLException e) { throw new IllegalStateException(e); }
      };
      var pending = byKey(f.service.describeBatchWithRevisions(items(item("alias", alias, null))));
      var response = f.service.describeBatchWithRevisions(items(item("alias", alias, null)));
      assertNull(f.provider.beforeIdentity, "the hook ran during the first batch");
      var bound = requireNonNull(pending.get("alias").description());
      assertEquals("doid-v1", requireNonNull(bound.constraint().version()).id(), "the alias was bound once");
      assertEquals(before, response.sources().get("DOID"), "the revision reported predates the change");
      f.elapse();
      String after = f.service.sourceRevisions(List.of("DOID")).sources().get("DOID");
      assertNotEquals(before, after, "so the next poll reports the change");
      var revalidated = byKey(f.service.describeBatchWithRevisions(items(item("alias", alias, pending.get("alias").validator()))));
      assertEquals("doid-v2", requireNonNull(requireNonNull(revalidated.get("alias").description()).constraint().version()).id());
    }
  }

  @Test void ifNoneMatchUsesWeakComparisonOverAList() {
    assertTrue(ResourceRevisions.matchesIfNoneMatch("\"e1-x\"", "e1-x"));
    assertTrue(ResourceRevisions.matchesIfNoneMatch("W/\"e1-x\"", "e1-x"));
    assertTrue(ResourceRevisions.matchesIfNoneMatch("\"a\", W/\"e1-x\"", "e1-x"));
    assertTrue(ResourceRevisions.matchesIfNoneMatch("*", "e1-x"));
    assertFalse(ResourceRevisions.matchesIfNoneMatch(null, "e1-x"));
    assertFalse(ResourceRevisions.matchesIfNoneMatch("e1-x", "e1-x"));
    assertFalse(ResourceRevisions.matchesIfNoneMatch("\"e1-y\"", "e1-x"));
    assertFalse(ResourceRevisions.matchesIfNoneMatch("\"", "e1-x"));
    assertEquals(ResourceRevisions.entityTag("{}".getBytes(StandardCharsets.UTF_8)),
        ResourceRevisions.entityTag("{}".getBytes(StandardCharsets.UTF_8)));
    assertTrue(ResourceRevisions.isWellFormedToken("v1-AAAAAAAAAAAAAAAAAAAAAA"));
    assertFalse(ResourceRevisions.isWellFormedToken("v1 A"));
    assertFalse(ResourceRevisions.isWellFormedToken(null));
  }

  private static Set<String> fieldNames(JsonNode node) {
    Set<String> names = new java.util.TreeSet<>();
    node.fieldNames().forEachRemaining(names::add);
    return names;
  }

  private static void assertEnvelopeRefused(String body, boolean revalidation) {
    var e = assertThrows(TerminologyLinksContract.InvalidBatchRequestException.class,
        () -> TerminologyLinksContract.readBatchRequest(body.getBytes(StandardCharsets.UTF_8), revalidation));
    assertEquals(400, e.statusCode());
  }

  /** A lookup that fails the test, rather than answering null, when a key is absent. */
  private record Keyed<V>(Map<String, V> values) {
    V get(String key) { return requireNonNull(values.get(key), key); }
  }

  private static Keyed<BatchResourceDescription.RevisionResult> byKey(BatchResourceDescription.RevisionResponse response) {
    Map<String, BatchResourceDescription.RevisionResult> out = new HashMap<>();
    for (var result : response.results()) out.put(result.key(), result);
    return new Keyed<>(out);
  }

  private static List<BatchResourceDescription.ParsedItem> items(BatchResourceDescription.ParsedItem... items) {
    return List.of(items);
  }

  private static BatchResourceDescription.ParsedItem item(String key, ResourceDescription.Reference reference,
                                                          @Nullable String ifNoneMatch) {
    return BatchResourceDescription.ParsedItem.valid(key, reference, ifNoneMatch);
  }

  // Read through the contract parser, which is how a reference without an authority reaches the service.
  private static ResourceDescription.Reference classRef(String acronym, @Nullable String system, String iri,
                                                        @Nullable String version) {
    var node = JSON.createObjectNode().put("type", "class").put("sourceAcronym", acronym).put("termIri", iri);
    if (system != null) node.put("sourceSystem", system);
    if (version != null) node.putObject("version").put("id", version);
    return TerminologyLinksContract.readReference(node);
  }

  private static ResourceDescription.Reference setRef(String acronym, String system, String iri) {
    return new ResourceDescription.Reference("valueSet", system, acronym, null, null, iri, null);
  }

  private static SourcePresentation bioportal(String classPattern) {
    return new SourcePresentation("bioportal", "BioPortal",
        Map.of("class", new SourcePresentation.LinkPattern(classPattern, null)), Map.of());
  }

  private Path snapshot(String name, SourcePresentation profile, List<String> concepts) throws Exception {
    Path file = dir.resolve(name);
    try (var store = SnapshotStore.openFile(file.toString())) {
      store.initSchema();
      for (String iri : concepts) store.addConcept(iri, "Label " + iri);
      store.setMeta(SourcePresentation.META_KEY, JSON.writeValueAsString(profile));
    }
    return file;
  }
}
