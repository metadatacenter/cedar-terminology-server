package org.metadatacenter.terms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.BadRequestException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;
import org.metadatacenter.terms.util.ObjectConverter;
import org.metadatacenter.terms.util.OffsetPaging;
import org.metadatacenter.terms.util.Util;
import org.metadatacenter.util.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integrated retrieval reads a source that names a system other than BioPortal from that system's own snapshot, or
 * refuses it. BioPortal is asked only about BioPortal sources, and answers those as it always has.
 */
class SourceSystemRetrieveTest {

  private static final String CURRENT = "bioportal-current";
  private static final String GAZ = "http://gaz.test/";
  private static final String HHEARVS = "http://hhearvs.test/";
  private static final String EPA = "http://epa.test/";
  private static final String EX = "http://ex.test/";
  private static final String BP = "https://data.bioontology.org/";
  private static final List<String> KINDS = List.of("classes", "ontologies", "branches", "valueSets");

  @TempDir
  Path dir;

  private CatalogStore catalog;
  private CatalogSnapshotProvider provider;
  private ITerminologyService remote;
  private RoutingTerminologyService router;
  /** Every constraint BioPortal was asked about. */
  private final List<ValueConstraints> proxied = new ArrayList<>();

  @BeforeEach
  void setUp() throws Exception {
    catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
    catalog.initSchema();
    hold(CURRENT, "GAZ", GAZ);
    hold(CURRENT, "HHEARVS", HHEARVS);
    // Held and allowlisted, but never reviewed as a current distribution.
    hold(CURRENT, "EX", EX);
    hold("bioportal", "EX", EX);
    hold("epa", "EPA-PFAS", EPA);
    provider = new CatalogSnapshotProvider(catalog, Set.of(CURRENT + ":GAZ", CURRENT + ":HHEARVS", CURRENT + ":EX",
        "EX", "epa:EPA-PFAS"));
    var local = new SqliteTerminologyService(provider);
    remote = remote();
    router = new RoutingTerminologyService(remote, local, new RoutingTerminologyService.LocalAvailability() {
      @Override public boolean isLocal(String ontology) { return isLocal("bioportal", ontology); }
      @Override public boolean isLocal(@Nullable String system, String ontology) {
        return provider.serves(system, ontology) && local.isAvailable(system, ontology);
      }
    });
  }

  @AfterEach
  void tearDown() {
    provider.close();
  }

  /** A snapshot of three live terms, b and c below a, and an obsolete term d below a. */
  private void hold(String system, String acronym, String base) throws Exception {
    Path file = dir.resolve(system + "-" + acronym + ".sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
      s.initSchema();
      for (String term : List.of("a", "b", "c")) s.addConcept(base + term, term);
      s.addConcept(base + "d", "d", true, null);
      for (String term : List.of("b", "c", "d")) s.addEdge(base + term, base + "a", "rdfs:subClassOf");
      s.materialize();
    }
    String id = "hash-" + system + "-" + acronym;
    catalog.upsertOntology(new CatalogStore.OntologyInfo(system, acronym, acronym, null, "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(id, acronym, "1", "2026-01-01", "2026-01-02T00:00:00Z", "OWL",
        "subsumption", 4, 3, file.toString(), "f-" + id, "open", system));
    catalog.setTag(system, acronym, CatalogStore.TAG_LATEST, id);
  }

  /** BioPortal: the listed classes as given, then two terms for every other source, whatever system it names. */
  private ITerminologyService remote() {
    return (ITerminologyService) Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[]{ITerminologyService.class}, (proxy, method, args) -> {
          if (!method.getName().equals("integratedRetrieve")) throw new AssertionError(method.getName());
          var constraints = (ValueConstraints) args[0];
          proxied.add(constraints);
          List<SearchResult> hits = new ArrayList<>();
          constraints.getClasses().forEach(c -> hits.add(ObjectConverter.toSearchResult(c, BP)));
          constraints.getOntologies().forEach(o -> hits.addAll(remoteTerms(o.getAcronym())));
          constraints.getBranches().forEach(b -> hits.addAll(remoteTerms(b.getAcronym())));
          assertTrue(constraints.getValueSets().isEmpty(), "BioPortal is asked for no value set");
          return Util.generatePaginatedResults(hits, (int) args[1], (int) args[2], Optional.empty());
        });
  }

  private static List<SearchResult> remoteTerms(String acronym) {
    List<SearchResult> hits = new ArrayList<>();
    for (String iri : remoteIris(acronym)) {
      hits.add(new SearchResult(iri, iri, null, "OntologyClass", iri, null, null, BP + "ontologies/" + acronym, null,
          List.of()));
    }
    return hits;
  }

  private static List<String> remoteIris(String acronym) {
    return List.of("http://remote.test/" + acronym + "/1", "http://remote.test/" + acronym + "/2");
  }

  /** One entry of a kind, with {@code extra} holding further keys, each preceded by a comma. */
  private static String entry(String kind, @Nullable String system, String acronym, String base, String extra) {
    String source = (system == null ? "" : ",\"sourceSystem\":\"" + system + "\"") + extra + "}";
    return switch (kind) {
      case "classes" -> "{\"uri\":\"" + base + "b\",\"prefLabel\":\"b\",\"type\":\"OntologyClass\",\"source\":\"" + BP
          + "ontologies/" + acronym + "\"" + source;
      case "ontologies" -> "{\"acronym\":\"" + acronym + "\"" + source;
      case "branches" -> "{\"acronym\":\"" + acronym + "\",\"uri\":\"" + base + "a\"" + source;
      default -> "{\"vsCollection\":\"" + acronym + "\",\"uri\":\"" + base + "a\"" + source;
    };
  }

  private static ValueConstraints only(String kind, @Nullable String system, String acronym, String base, String extra)
      throws Exception {
    return constraints("{\"" + kind + "\":[" + entry(kind, system, acronym, base, extra) + "]}");
  }

  private static ValueConstraints constraints(String json) throws Exception {
    return new ObjectMapper().readValue(json, ValueConstraints.class);
  }

  private List<SearchResult> retrieve(ValueConstraints constraints) throws Exception {
    return router.integratedRetrieve(constraints, 1, 50, "unused").getCollection();
  }

  private static List<String> iris(List<SearchResult> hits) {
    return hits.stream().map(SearchResult::getLdId).toList();
  }

  private void assertRefused(ValueConstraints constraints, String why) {
    assertThrows(UnsupportedConstraintException.class, () -> retrieve(constraints), why);
    assertEquals(0, proxied.size(), why + ": BioPortal was asked");
  }

  private void assertEveryWindow(List<String> expected, ValueConstraints constraints) throws Exception {
    for (int limit : List.of(1, 2, 3, 50)) {
      for (int offset = 0; offset <= expected.size(); offset++) {
        var page = OffsetPaging.fetch(new OffsetPaging.Request(offset, limit),
            (number, size) -> router.integratedRetrieve(constraints, number, size, "unused"));
        assertEquals(expected.size(), page.getTotalCount());
        assertEquals(expected.subList(offset, Math.min(offset + limit, expected.size())), iris(page.getCollection()),
            "offset " + offset + ", limit " + limit);
      }
    }
  }

  @Test
  void anotherSystemsSourceIsReadFromItsOwnSnapshot() throws Exception {
    record Source(String system, String acronym, String base) {}
    for (Source source : List.of(new Source(CURRENT, "GAZ", GAZ), new Source(CURRENT, "HHEARVS", HHEARVS),
        new Source("epa", "EPA-PFAS", EPA))) {
      for (String kind : KINDS) {
        String label = source + " " + kind;
        List<String> expected = switch (kind) {
          case "classes" -> List.of(source.base + "b");
          case "valueSets" -> List.of(source.base + "b", source.base + "c");
          default -> List.of(source.base + "a", source.base + "b", source.base + "c");
        };
        var constraints = only(kind, source.system, source.acronym, source.base, "");
        assertEveryWindow(expected, constraints);
        for (SearchResult hit : retrieve(constraints)) {
          assertEquals(source.system, hit.getSourceSystem(), label);
          JsonNode json = JsonMapper.STRICT_MAPPER.valueToTree(hit);
          if (source.system.equals(CURRENT)) {
            assertEquals("unversioned", json.path("mode").asText(), label);
            assertTrue(json.path("warning").asText().startsWith("Unversioned."), label + " " + json);
            assertFalse(json.has("version"), label);
          } else {
            assertNotNull(hit.getVersion(), label);
            assertFalse(json.has("warning"), label);
          }
        }
      }
    }
    assertEquals(0, proxied.size());
  }

  @Test
  void aSourceItsOwnSystemDoesNotServeIsRefusedWhoeverElseHoldsTheAcronym() throws Exception {
    for (String kind : KINDS) {
      assertRefused(only(kind, "agroportal", "GAZ", GAZ, ""), "GAZ is held only as a current distribution " + kind);
      assertRefused(only(kind, "epa", "EX", EX, ""), "EX is held only for BioPortal " + kind);
      assertRefused(only(kind, CURRENT, "EPA-PFAS", EPA, ""), "EPA-PFAS is held only for EPA " + kind);
      assertRefused(only(kind, CURRENT, "EX", EX, ""), "EX is not a reviewed current distribution " + kind);
      assertRefused(only(kind, "epa", "UNHELD", EPA, ""), "UNHELD is held by nobody " + kind);
    }
    assertRefused(only("ontologies", "agroportal", "GAZ", GAZ, ",\"exclusions\":[\"" + GAZ + "b\"]"), "exclusions");
    assertRefused(only("branches", "agroportal", "GAZ", GAZ, ",\"operator\":\"descendant-leaf\""), "leaves");
  }

  @Test
  void aServerWithNoLocalStoreRefusesAnotherSystemsSource() throws Exception {
    router = new RoutingTerminologyService(remote);
    for (String kind : KINDS) {
      assertRefused(only(kind, CURRENT, "GAZ", GAZ, ""), kind);
    }
  }

  @Test
  void mixedSourcesKeepTheirOrderAndPagingAndBioPortalSeesOnlyItsOwn() throws Exception {
    var mixed = constraints("{\"classes\":[" + entry("classes", null, "R0", "http://r0.test/", "") + "],"
        + "\"ontologies\":[" + entry("ontologies", null, "R1", "", "") + "," + entry("ontologies", CURRENT, "GAZ", GAZ, "")
        + "," + entry("ontologies", "bioportal", "R2", "", "") + "],"
        + "\"branches\":[" + entry("branches", CURRENT, "HHEARVS", HHEARVS, "") + ","
        + entry("branches", null, "R3", "http://r3.test/", "") + "],"
        + "\"valueSets\":[" + entry("valueSets", "epa", "EPA-PFAS", EPA, "") + "]}");
    List<String> expected = new ArrayList<>(List.of("http://r0.test/b"));
    expected.addAll(remoteIris("R1"));
    expected.addAll(List.of(GAZ + "a", GAZ + "b", GAZ + "c"));
    expected.addAll(remoteIris("R2"));
    expected.addAll(List.of(HHEARVS + "a", HHEARVS + "b", HHEARVS + "c"));
    expected.addAll(remoteIris("R3"));
    expected.addAll(List.of(EPA + "b", EPA + "c"));

    assertEveryWindow(expected, mixed);
    assertFalse(proxied.isEmpty());
    for (ValueConstraints asked : proxied) {
      asked.getOntologies().forEach(o -> assertTrue(Set.of("R1", "R2").contains(o.getAcronym()), o.getAcronym()));
      asked.getBranches().forEach(b -> assertEquals("R3", b.getAcronym()));
      assertTrue(asked.getValueSets().isEmpty());
    }
  }

  @Test
  void interleavedClassesKeepTheirOrderAndEachIsAnsweredForItsOwnSystem() throws Exception {
    var mixed = constraints("{\"classes\":[" + entry("classes", null, "EX", EX, "") + ","
        + entry("classes", CURRENT, "GAZ", GAZ, "") + "," + entry("classes", "epa", "EPA-PFAS", EPA, "") + ","
        + entry("classes", "bioportal", "R1", "http://r1.test/", "") + "]}");
    assertEveryWindow(List.of(EX + "b", GAZ + "b", EPA + "b", "http://r1.test/b"), mixed);

    List<SearchResult> hits = retrieve(mixed);
    assertEquals(List.of("bioportal", CURRENT, "epa", "bioportal"),
        hits.stream().map(SearchResult::getSourceSystem).toList());
    assertNull(hits.get(0).getVersion(), "an unpinned BioPortal class is still answered by BioPortal");
    assertNotNull(hits.get(1).warning());
    assertNotNull(hits.get(2).getVersion());
    for (ValueConstraints asked : proxied) {
      asked.getClasses().forEach(c -> assertFalse(Set.of(GAZ + "b", EPA + "b").contains(c.getUri()), c.getUri()));
    }
  }

  @Test
  void oneUnavailableSourceRefusesTheWholeRetrievalBeforeBioPortalIsAsked() throws Exception {
    assertRefused(constraints("{\"ontologies\":[" + entry("ontologies", null, "R1", "", "") + ","
        + entry("ontologies", "agroportal", "GAZ", GAZ, "") + "]}"), "ontologies");
    assertRefused(constraints("{\"classes\":[" + entry("classes", null, "R1", "http://r1.test/", "") + ","
        + entry("classes", CURRENT, "GAZ", GAZ, "") + "," + entry("classes", "epa", "EX", EX, "") + "]}"), "classes");
    assertRefused(constraints("{\"classes\":[" + entry("classes", null, "EX", EX, ",\"version\":\"hash-bioportal-EX\"")
        + "," + entry("classes", "epa", "EX", EX, "") + "]}"), "beside a pinned class");
  }

  @Test
  void pinsResolveWithinTheirOwnSystemOrAreUnavailable() throws Exception {
    for (String kind : KINDS) {
      var hits = retrieve(only(kind, "epa", "EPA-PFAS", EPA, ",\"version\":\"hash-epa-EPA-PFAS\""));
      assertFalse(hits.isEmpty(), kind);
      hits.forEach(hit -> assertEquals("epa", hit.getSourceSystem(), kind));
      for (var unavailable : List.of(only(kind, "epa", "EPA-PFAS", EPA, ",\"version\":\"absent\""),
          only(kind, "epa", "EX", EX, ",\"version\":\"hash-bioportal-EX\""),
          only(kind, CURRENT, "GAZ", GAZ, ",\"version\":\"hash-" + CURRENT + "-GAZ\""))) {
        assertThrows(PinnedVersionUnavailableException.class, () -> retrieve(unavailable), kind);
      }
    }
    assertEquals(0, proxied.size());
  }

  @Test
  void aCurrentDistributionRefusesWhatItCannotEstablish() throws Exception {
    String absent = entry("classes", CURRENT, "GAZ", GAZ, "").replace(GAZ + "b", GAZ + "absent");
    assertRefused(constraints("{\"classes\":[" + absent + "]}"), "absent class");
    assertRefused(constraints("{\"classes\":[" + entry("classes", "epa", "EPA-PFAS", EPA,
        ",\"version\":\"hash-epa-EPA-PFAS\"") + "," + absent + "]}"), "absent class beside a pinned one");
    String leaves = ",\"operator\":\"descendant-leaf\"";
    assertRefused(only("branches", CURRENT, "HHEARVS", HHEARVS, leaves), "HHEARVS leaves");
    assertEquals(List.of(GAZ + "b", GAZ + "c"), iris(retrieve(only("branches", CURRENT, "GAZ", GAZ, leaves))));
    assertThrows(UnresolvedConstraintException.class,
        () -> retrieve(only("branches", CURRENT, "GAZ", "http://elsewhere.test/", "")));
    assertEquals(0, proxied.size());
  }

  @Test
  void exclusionsAndInactiveTermsApplyToAnotherSystemsSource() throws Exception {
    assertEquals(List.of(GAZ + "a", GAZ + "c"),
        iris(retrieve(only("ontologies", CURRENT, "GAZ", GAZ, ",\"exclusions\":[\"" + GAZ + "b\"]"))));
    assertEquals(List.of(GAZ + "a", GAZ + "b", GAZ + "c", GAZ + "d"), iris(retrieve(constraints(
        "{\"includeInactive\":true,\"ontologies\":[" + entry("ontologies", CURRENT, "GAZ", GAZ, "") + "]}"))));
    assertEquals(0, proxied.size());
  }

  @Test
  void aDeleteActionIsStillRefusedAndAStoredMoveIsStillAccepted() throws Exception {
    String field = "{\"ontologies\":[" + entry("ontologies", CURRENT, "GAZ", GAZ, "") + "],\"actions\":[{\"action\":"
        + "\"%s\",\"to\":0,\"termUri\":\"" + GAZ + "b\",\"type\":\"OntologyClass\",\"source\":\"GAZ\"}]}";
    var delete = constraints(field.formatted("delete"));
    assertThrows(BadRequestException.class, () -> retrieve(delete));
    String pinned = field.formatted("delete").replace(entry("ontologies", CURRENT, "GAZ", GAZ, ""),
        entry("ontologies", "bioportal", "EX", EX, ",\"version\":\"hash-bioportal-EX\""));
    assertThrows(BadRequestException.class, () -> retrieve(constraints(pinned)));
    assertEquals(List.of(GAZ + "a", GAZ + "b", GAZ + "c"), iris(retrieve(constraints(field.formatted("move")))));
    assertEquals(0, proxied.size());
  }

  /** A catalog written before sources carried their authority files another authority's lists under BioPortal. */
  @Test
  void aSourceFiledUnderBioPortalAnswersUnderTheSystemItsSnapshotRecords() throws Exception {
    String lists = "http://example.org/lists/";
    hold("bioportal", "LISTS", lists);
    try (SnapshotStore s = SnapshotStore.openFile(dir.resolve("bioportal-LISTS.sqlite").toString())) {
      s.setMeta(SourcePresentation.META_KEY, new ObjectMapper().writeValueAsString(
          new SourcePresentation("epa", "EPA", java.util.Map.of(), java.util.Map.of())));
    }
    try (var older = new CatalogSnapshotProvider(catalog, Set.of("EX", "LISTS", "epa:EX", "epa:LISTS", "fhir:LISTS"))) {
      var local = new SqliteTerminologyService(older);
      var routed = new RoutingTerminologyService(remote, local, new RoutingTerminologyService.LocalAvailability() {
        @Override public boolean isLocal(String ontology) { return isLocal("bioportal", ontology); }
        @Override public boolean isLocal(@Nullable String system, String ontology) {
          return older.serves(system, ontology) && local.isAvailable(system, ontology);
        }
      });
      for (String version : List.of("", ",\"version\":\"hash-bioportal-LISTS\"")) {
        var saved = only("valueSets", "epa", "LISTS", lists, version);
        var retrieved = routed.integratedRetrieve(saved, 1, 50, "unused").getCollection();
        assertEquals(List.of(lists + "b", lists + "c"), iris(retrieved));
        retrieved.forEach(hit -> assertEquals("epa", hit.getSourceSystem()));
        assertEquals(List.of(lists + "b"),
            iris(routed.integratedSearch(Optional.of("b"), saved, 1, 50, "unused").getCollection()));
      }
      assertEquals("hash-bioportal-LISTS", java.util.Objects.requireNonNull(
          local.resolveCurrentVersion("epa", "LISTS")).id());
      assertEquals(1, local.getVersions("epa", "LISTS").size());
      // The snapshot must record the system asked for, and its own rows are the only ones a pin can name.
      for (var refused : List.of(only("valueSets", "epa", "EX", EX, ""), only("valueSets", "fhir", "LISTS", lists, ""),
          only("valueSets", "epa", "LISTS", lists, ",\"version\":\"hash-bioportal-EX\""))) {
        assertThrows(RuntimeException.class, () -> routed.integratedRetrieve(refused, 1, 50, "unused"));
      }
      assertEquals(0, proxied.size());
    }
  }

  @Test
  void aValueSetFiledUnderBioPortalIsAnsweredLocallyOrRefused() throws Exception {
    for (String system : java.util.Arrays.asList(null, "", "bioportal", "BioPortal", " bioportal ")) {
      assertEquals(List.of(EX + "b", EX + "c"), iris(retrieve(only("valueSets", system, "EX", EX, ""))));
      assertThrows(UnsupportedConstraintException.class, () -> retrieve(only("valueSets", system, "R1", EX, "")));
    }
    assertEquals(0, proxied.size());
  }

  @Test
  void aBioPortalSourceIsStillProxiedWholeEvenWhenHeldLocally() throws Exception {
    for (String system : java.util.Arrays.asList(null, "", "bioportal", "BioPortal", " bioportal ")) {
      for (String acronym : List.of("EX", "GAZ", "R1")) {
        for (String kind : KINDS) {
          if (kind.equals("valueSets")) continue;
          proxied.clear();
          var constraints = only(kind, system, acronym, EX, "");
          for (SearchResult hit : retrieve(constraints)) {
            assertEquals("bioportal", hit.getSourceSystem());
            assertNull(hit.getVersion());
            assertNull(hit.warning(), "a BioPortal hit is not a current distribution's");
          }
          assertEquals(1, proxied.size());
          assertSame(constraints, proxied.get(0), "one request, passed on unsplit");
        }
      }
    }
  }

  @Test
  void onlyAReviewedCurrentDistributionWarnsHoweverItsSourceIsWritten() {
    for (String acronym : List.of("GAZ", "HHEARVS")) {
      String warning = hit(CURRENT, acronym).warning();
      assertNotNull(warning);
      assertEquals(warning, hit(CURRENT, BP + "ontologies/" + acronym).warning());
      assertEquals(warning, hit(CURRENT, "http://data.bioontology.org/ontologies/" + acronym).warning());
      assertNull(hit("bioportal", BP + "ontologies/" + acronym).warning());
      assertNull(hit("agroportal", BP + "ontologies/" + acronym).warning());
      assertNull(hit(null, BP + "ontologies/" + acronym).warning());
    }
    for (String source : List.of("EX", BP + "ontologies/EX", BP + "ontologies/gaz", BP + "ontologies/GAZ2",
        BP + "ontologies/GAZ/submissions/1", BP + "ontologies/", "ontologies/GAZ", "")) {
      assertNull(hit(CURRENT, source).warning(), source);
    }
    assertNull(hit(CURRENT, null).warning());
  }

  private static SearchResult hit(@Nullable String system, @Nullable String source) {
    var hit = new SearchResult("b", GAZ + "b", null, "OntologyClass", "b", null, null, source, null, List.of());
    hit.setSourceSystem(system);
    return hit;
  }
}
