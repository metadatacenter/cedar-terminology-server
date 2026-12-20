package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.store.SnapshotStore;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Stored moves on a pinned field. A move no longer admits a term, so a term outside the branch is
 * offered and verified at no release, and nothing is looked up to place it, locally or remotely.
 */
class PinnedMoveActionsTest {
  private static final String BASE = "http://moved/";
  @Test
  void storedMovesAdmitNoTermOutsideThePinnedConstraintAtAnyRelease() throws Exception {
    try (var old = snapshot("oldOnly", "Old label"); var latest = snapshot("newOnly", "New label")) {
      var provider = new SqliteTerminologyService.SnapshotProvider() {
        public Optional<SnapshotStore> forOntology(@Nullable String acronym) { return Optional.of(latest); }
        public Optional<SnapshotStore> forOntology(@Nullable String acronym, @Nullable String version) {
          return switch (version == null ? "latest" : version) {
            case "old" -> Optional.of(old); case "new", "latest" -> Optional.of(latest); default -> Optional.empty();
          };
        }
        public boolean supportsVersionPins() { return true; }
      };
      var remote = (ITerminologyService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ITerminologyService.class},
          (proxy, method, args) -> { throw new AssertionError("Remote lookup escaped the local release: " + method.getName()); });
      var local = new SqliteTerminologyService(provider);
      var router = new RoutingTerminologyService(remote, local, acronym -> true, false);
      for (String version : List.of("old", "new", "latest")) {
        var constraints = constraints(version);
        var page = router.integratedSearch(Optional.of("no label matches this"), constraints, 1, 1, "fixture", null);
        assertEquals(List.of(), page.getCollection().stream().map(SearchResult::getLdId).toList());
        assertEquals(0, page.getTotalCount());
        assertEquals("failed", local.verifyTerm(BASE + "oldOnly", constraints, "fixture").status());
        assertEquals("failed", local.verifyTerm(BASE + "newOnly", constraints, "fixture").status());
      }
      assertThrows(PinnedVersionUnavailableException.class,
          () -> router.integratedSearch(Optional.of("none"), constraints("missing"), 1, 1, "fixture", null));
    }
  }

  private static SnapshotStore snapshot(String term, String label) throws Exception {
    var store = SnapshotStore.openInMemory(); store.initSchema();
    store.addConcept(BASE + "root", "Root"); store.addConcept(BASE + term, label);
    // Deliberately outside the branch, where only a move could once have placed it.
    store.materialize(); return store;
  }

  private static ValueConstraints constraints(String version) throws Exception {
    var mapper = new ObjectMapper(); var root = mapper.createObjectNode();
    for (String name : List.of("ontologies", "valueSets", "classes")) root.putArray(name);
    root.putArray("branches").addObject().put("acronym", "MOVE").put("uri", BASE + "root").put("version", version);
    var actions = root.putArray("actions");
    actions.addObject().put("action", "move").put("termUri", BASE + "oldOnly").put("source", "MOVE").put("type", "OntologyClass").put("to", 0);
    actions.addObject().put("action", "move").put("termUri", BASE + "newOnly").put("source", "MOVE").put("type", "OntologyClass").put("to", 1);
    return mapper.treeToValue(root, ValueConstraints.class);
  }
}
