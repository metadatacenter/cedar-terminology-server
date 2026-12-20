package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.util.OffsetPaging;
import org.metadatacenter.terms.util.Util;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class PinnedIntegratedRetrieveTest {
  private static final String BASE = "http://pin/";
  private static final ObjectMapper MAPPER = new ObjectMapper().setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL);

  @Test
  void retrievesEachPinnedPopulationAndPagesItsIntersectionWithDepth() throws Exception {
    try (var old = snapshot(false); var latest = snapshot(true)) {
      var calls = new AtomicInteger(); var router = router(old, latest, calls);
      for (String kind : List.of("ontologies", "branches", "valueSets", "classes")) {
        var vc = constraints(kind, "old");
        var expected = switch (kind) {
          case "ontologies" -> List.of(BASE + "child", BASE + "grand", BASE + "root");
          case "classes" -> List.of(BASE + "child");
          // A depth-1 is-a branch is its root and the root's children, ordered by IRI.
          case "branches" -> List.of(BASE + "child", BASE + "root");
          default -> List.of(BASE + "child");
        };
        for (int limit : List.of(1, 2, 4)) {
          for (int offset = 0; offset <= expected.size() + 1; offset++) {
            var result = OffsetPaging.fetch(new OffsetPaging.Request(offset, limit),
                (page, size) -> router.integratedRetrieve(vc, page, size, "fixture"));
            assertEquals(expected.size(), result.getTotalCount(), kind);
            assertEquals(expected.subList(Math.min(offset, expected.size()), Math.min(offset + limit, expected.size())),
                result.getCollection().stream().map(SearchResult::getLdId).toList(), kind);
          }
        }
      }
      assertEquals(0, calls.get(), "a pinned source never reaches latest-only remote retrieval");
      for (String kind : List.of("ontologies", "branches", "valueSets", "classes")) {
        assertThrows(PinnedVersionUnavailableException.class,
            () -> router.integratedRetrieve(constraints(kind, "missing"), 1, 2, "fixture"), kind);
      }
      assertEquals(0, calls.get());
    }
  }

  @Test
  void combinesPinnedAndRemoteSourcesWithoutLosingOrderOrOverlaps() throws Exception {
    try (var old = snapshot(false); var latest = snapshot(true)) {
      var calls = new AtomicInteger(); var router = router(old, latest, calls);
      var body = MAPPER.valueToTree(constraints("ontologies", "old"));
      ((com.fasterxml.jackson.databind.node.ArrayNode) body.path("ontologies")).add(body.path("ontologies").get(0).deepCopy());
      ((com.fasterxml.jackson.databind.node.ArrayNode) body.path("ontologies")).addObject()
          .put("uri", "http://data.bioontology.org/ontologies/REMOTE").put("acronym", "REMOTE").put("name", "Remote");
      var vc = MAPPER.treeToValue(body, ValueConstraints.class);
      var expected = List.of(BASE + "child", BASE + "grand", BASE + "root", BASE + "child", BASE + "grand", BASE + "root", BASE + "latest");
      for (int offset = 0; offset <= expected.size(); offset++) {
        var result = OffsetPaging.fetch(new OffsetPaging.Request(offset, 2),
            (page, size) -> router.integratedRetrieve(vc, page, size, "fixture"));
        assertEquals(expected.size(), result.getTotalCount());
        assertEquals(expected.subList(offset, Math.min(offset + 2, expected.size())),
            result.getCollection().stream().map(SearchResult::getLdId).toList());
      }
      assertTrue(calls.get() > 0);
    }
  }

  @Test
  void aProviderThatIgnoresPinsCannotAnswerFrozenRetrieval() throws Exception {
    try (var latest = snapshot(true)) {
      var local = new SqliteTerminologyService(acronym -> Optional.of(latest));
      assertThrows(PinnedVersionUnavailableException.class,
          () -> local.integratedRetrieve(constraints("ontologies", "old"), 1, 10, "fixture"));
    }
  }

  private static SnapshotStore snapshot(boolean newer) throws Exception {
    var store = SnapshotStore.openInMemory(); store.initSchema();
    for (String term : List.of("root", "child", "grand")) store.addConcept(BASE + term, term);
    store.addEdge(BASE + "child", BASE + "root", "rdfs:subClassOf");
    store.addEdge(BASE + "grand", BASE + "child", "rdfs:subClassOf");
    if (newer) { store.addConcept(BASE + "latest", "latest"); store.addEdge(BASE + "latest", BASE + "root", "rdfs:subClassOf"); }
    store.materialize(); return store;
  }

  private static RoutingTerminologyService router(SnapshotStore old, SnapshotStore latest, AtomicInteger calls) {
    var provider = new SqliteTerminologyService.SnapshotProvider() {
      public Optional<SnapshotStore> forOntology(@Nullable String acronym) { return "PIN".equals(acronym) ? Optional.of(latest) : Optional.empty(); }
      public Optional<SnapshotStore> forOntology(@Nullable String acronym, @Nullable String version) {
        if (!"PIN".equals(acronym)) return Optional.empty();
        return switch (version == null ? "latest" : version) {
          case "old" -> Optional.of(old); case "latest" -> Optional.of(latest); default -> Optional.empty();
        };
      }
      public boolean supportsVersionPins() { return true; }
    };
    var remote = (ITerminologyService) Proxy.newProxyInstance(PinnedIntegratedRetrieveTest.class.getClassLoader(),
        new Class<?>[]{ITerminologyService.class}, (proxy, method, args) -> {
          if (!method.getName().equals("integratedRetrieve")) throw new AssertionError(method.getName());
          calls.incrementAndGet();
          var hit = new SearchResult(BASE + "latest", BASE + "latest", null, "OntologyClass", "latest", null,
              null, "REMOTE", null, List.of());
          return Util.generatePaginatedResults(List.of(hit), (int) args[1], (int) args[2], Optional.empty());
        });
    return new RoutingTerminologyService(remote, new SqliteTerminologyService(provider), a -> a.equals("PIN"), false);
  }

  private static ValueConstraints constraints(String kind, String version) throws Exception {
    var root = MAPPER.createObjectNode();
    for (String name : List.of("classes", "ontologies", "branches", "valueSets", "actions")) root.putArray(name);
    var item = ((com.fasterxml.jackson.databind.node.ArrayNode) root.path(kind)).addObject().put("version", version);
    switch (kind) {
      case "ontologies" -> item.put("uri", "http://data.bioontology.org/ontologies/PIN").put("acronym", "PIN").put("name", "Pin");
      case "branches" -> item.put("uri", BASE + "root").put("acronym", "PIN").put("maxDepth", 1);
      case "valueSets" -> item.put("uri", BASE + "root").put("vsCollection", "PIN").put("name", "Values");
      case "classes" -> item.put("uri", BASE + "child").put("source", "PIN").put("prefLabel", "stale label").put("type", "OntologyClass");
    }
    if (kind.equals("classes")) ((com.fasterxml.jackson.databind.node.ArrayNode) root.path(kind)).addObject()
        .put("uri", BASE + "latest").put("source", "PIN").put("prefLabel", "latest").put("type", "OntologyClass").put("version", version);
    return MAPPER.treeToValue(root, ValueConstraints.class);
  }
}
