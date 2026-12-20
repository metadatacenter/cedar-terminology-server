package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.util.Util;
import java.lang.reflect.Proxy;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

class RawTermIdentifiersTest {
  private static final String UNUSED_API_KEY = "unused";
  private static final String BASE = "http://raw/";
  @Test
  void rawJsonIrisAndOnceEncodedTransportIdentifyTheSameDistinctTerms() throws Exception {
    try (var store = SnapshotStore.openInMemory()) {
      store.initSchema();
      for (String suffix : List.of("+", "%2B", "%25", "%2F")) {
        store.addConcept(BASE + "branch" + suffix, "Branch " + suffix);
        store.addConcept(BASE + "child" + suffix, "Child " + suffix);
        store.addEdge(BASE + "child" + suffix, BASE + "branch" + suffix, "rdfs:subClassOf");
      }
      store.materialize();
      var provider = new SqliteTerminologyService.SnapshotProvider() {
        public Optional<SnapshotStore> forOntology(@Nullable String acronym) { return Optional.of(store); }
        public Optional<SnapshotStore> forOntology(@Nullable String acronym, @Nullable String version) { return Optional.of(store); }
        public boolean supportsVersionPins() { return true; }
      };
      var local = new SqliteTerminologyService(provider);
      var remote = (ITerminologyService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ITerminologyService.class},
          (proxy, method, args) -> { throw new AssertionError("Unexpected remote request " + method.getName()); });
      var router = new RoutingTerminologyService(remote, local, acronym -> true, false);
      var mapper = new ObjectMapper();
      for (String suffix : List.of("+", "%2B", "%25", "%2F")) {
        String root = BASE + "branch" + suffix, child = BASE + "child" + suffix;
        assertEquals(child, requireNonNull(local.findClass(child, "RAW", UNUSED_API_KEY)).getLdId());
        assertEquals(child, requireNonNull(local.findClass(encoded(child), "RAW", UNUSED_API_KEY)).getLdId());
        for (boolean encodedInput : List.of(false, true)) {
          String input = encodedInput ? encoded(root) : root;
          assertEquals(List.of(child), local.getClassChildren(input, "RAW", 1, 5, UNUSED_API_KEY).getCollection().stream().map(c -> c.getLdId()).toList());
          var json = mapper.createObjectNode();
          for (String name : List.of("ontologies", "classes", "valueSets")) json.putArray(name);
          json.putArray("branches").addObject().put("uri", input).put("acronym", "RAW").put("version", "v1").put("maxDepth", 1);
          var constraints = mapper.treeToValue(json, ValueConstraints.class);
          // The is-a branch admits its root, which keeps its raw identifier as its children do.
          var found = router.integratedSearch(Optional.empty(), constraints, 1, 5, UNUSED_API_KEY, null);
          assertEquals(List.of(root, child), found.getCollection().stream().map(SearchResult::getLdId).sorted().toList());
          assertEquals(List.of(root, child), router.integratedRetrieve(constraints, 1, 5, UNUSED_API_KEY).getCollection().stream().map(SearchResult::getLdId).toList());
          json.putArray("actions").addObject().put("action", "move").put("termUri", encodedInput ? encoded(child) : child)
              .put("source", "RAW").put("type", "OntologyClass").put("to", 0);
          constraints = mapper.treeToValue(json, ValueConstraints.class);
          // A stored move is ignored: it adds no term to a search nothing matches, and leaves membership alone.
          var moved = router.integratedSearch(Optional.of("no label matches"), constraints, 1, 5, UNUSED_API_KEY, null);
          assertEquals(List.of(), moved.getCollection().stream().map(SearchResult::getLdId).toList());
          assertEquals(0, moved.getTotalCount());
          if (!encodedInput) assertEquals("passed", local.verifyTerm(child, constraints, UNUSED_API_KEY).status());
        }
      }
    }
  }
  @Test
  void outboundPathEncodingPreservesRawIdentityAndAcceptsEncodedInputs() throws Exception {
    for (String suffix : List.of("+", "%2B", "%25", "%2F")) {
      String iri = BASE + "CD3" + suffix;
      assertEquals(encoded(iri), Util.encodeIfNeeded(iri));
      assertEquals(encoded(iri), Util.encodeIfNeeded(encoded(iri)));
    }
  }
  private static String encoded(String iri) { return URLEncoder.encode(iri, StandardCharsets.UTF_8); }
}
