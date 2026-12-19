package org.metadatacenter.terms.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A branch's operator and depth, and a field's inactive-term flag, as the snapshot applies them.
 *
 * <pre>
 *             root
 *         /    |    \
 *        a     b*    c
 *       / \          |
 *     a1   a2*       c1
 *           |
 *          a2x
 * </pre>
 *
 * A starred term is obsolete. a, b and c are one level below the root; a1, a2 and c1 two; a2x three.
 */
class SnapshotStoreBranchOperatorTest {

  private SnapshotStore store;

  @BeforeEach
  void setUp() throws Exception {
    store = SnapshotStore.openInMemory();
    store.initSchema();
    for (String term : List.of("root", "a", "a1", "a2x", "c", "c1", "outside")) {
      store.addConcept(term, label(term));
    }
    store.addConcept("a2", label("a2"), true, "a1");
    store.addConcept("b", label("b"), true, null);
    store.addEdge("a", "root", "rdfs:subClassOf");
    store.addEdge("b", "root", "rdfs:subClassOf");
    store.addEdge("c", "root", "rdfs:subClassOf");
    store.addEdge("a1", "a", "rdfs:subClassOf");
    store.addEdge("a2", "a", "rdfs:subClassOf");
    store.addEdge("a2x", "a2", "rdfs:subClassOf");
    store.addEdge("c1", "c", "rdfs:subClassOf");
    store.materialize();
  }

  @AfterEach
  void tearDown() throws Exception {
    store.close();
  }

  private static String label(String term) {
    return "Term " + term;
  }

  private Set<String> members(String root, int depth, BranchOperator operator, boolean includeInactive)
      throws SQLException {
    return iris(store.searchBranchByLabel(root, "", false, 0, depth, operator, includeInactive));
  }

  private static Set<String> iris(List<SnapshotStore.Concept> concepts) {
    Set<String> out = new TreeSet<>();
    for (SnapshotStore.Concept concept : concepts) {
      assertTrue(out.add(concept.iri()), "each term is offered once: " + concept.iri());
    }
    return out;
  }

  @Test
  void isAAdmitsTheRootAndEveryActiveDescendantByDefault() throws Exception {
    assertEquals(Set.of("root", "a", "a1", "a2x", "c", "c1"), members("root", 0, BranchOperator.IS_A, false));
    assertEquals(Set.of("root", "a", "a1", "a2", "a2x", "b", "c", "c1"), members("root", 0, BranchOperator.IS_A, true));
  }

  @Test
  void descendantOfLeavesTheRootOut() throws Exception {
    assertEquals(Set.of("a", "a1", "a2x", "c", "c1"), members("root", 0, BranchOperator.DESCENDANT_OF, false));
    assertEquals(Set.of("a", "a1", "a2", "a2x", "b", "c", "c1"), members("root", 0, BranchOperator.DESCENDANT_OF, true));
  }

  @Test
  void descendantLeafAdmitsOnlyTermsWithNoChild() throws Exception {
    // a2 is obsolete but a2x below it is active: an inactive term is walked through, not offered.
    assertEquals(Set.of("a1", "a2x", "c1"), members("root", 0, BranchOperator.DESCENDANT_LEAF, false));
    assertEquals(Set.of("a1", "a2x", "b", "c1"), members("root", 0, BranchOperator.DESCENDANT_LEAF, true));
    assertEquals(Set.of(), members("a1", 0, BranchOperator.DESCENDANT_LEAF, true), "a leaf has no leaf below it");
  }

  @Test
  void aDepthCountsDirectEdgesBelowTheRoot() throws Exception {
    assertEquals(Set.of("root", "a", "c"), members("root", 1, BranchOperator.IS_A, false));
    assertEquals(Set.of("root", "a", "b", "c"), members("root", 1, BranchOperator.IS_A, true));
    assertEquals(Set.of("a", "c"), members("root", 1, BranchOperator.DESCENDANT_OF, false));
    assertEquals(Set.of(), members("root", 1, BranchOperator.DESCENDANT_LEAF, false));
    assertEquals(Set.of("b"), members("root", 1, BranchOperator.DESCENDANT_LEAF, true));

    assertEquals(Set.of("root", "a", "a1", "c", "c1"), members("root", 2, BranchOperator.IS_A, false));
    assertEquals(Set.of("a", "a1", "a2", "b", "c", "c1"), members("root", 2, BranchOperator.DESCENDANT_OF, true));
    assertEquals(Set.of("a1", "c1"), members("root", 2, BranchOperator.DESCENDANT_LEAF, false));
    assertEquals(Set.of("a1", "a2x", "c1"), members("root", 3, BranchOperator.DESCENDANT_LEAF, false));
  }

  @Test
  void aQueryNarrowsWhatTheOperatorAdmits() throws Exception {
    assertEquals(Set.of("root"), iris(store.searchBranchByLabel("root", "Term root", false, 0, 0,
        BranchOperator.IS_A, false)));
    assertEquals(Set.of(), iris(store.searchBranchByLabel("root", "Term root", false, 0, 0,
        BranchOperator.DESCENDANT_OF, false)));
    assertEquals(Set.of("a1"), iris(store.searchBranchByLabel("root", "a1", false, 0, 0,
        BranchOperator.DESCENDANT_LEAF, false)));
    assertEquals(Set.of("a2x"), iris(store.searchBranchByLabel("root", "Term a2", false, 0, 0,
        BranchOperator.DESCENDANT_OF, false)));
    assertEquals(Set.of("a2", "a2x"), iris(store.searchBranchByLabel("root", "Term a2", false, 0, 0,
        BranchOperator.DESCENDANT_OF, true)));
  }

  @Test
  void anAdmittedInactiveTermStillRanksAfterEveryLiveOne() throws Exception {
    List<SnapshotStore.Concept> browse = store.searchBranchByLabel("root", "", false, 0, 1, BranchOperator.IS_A, true);
    assertEquals(4, browse.size());
    assertEquals("b", browse.get(3).iri());
    assertTrue(browse.get(3).obsolete());
  }

  @Test
  void anObsoleteRootIsAdmittedOnlyWithInactiveTerms() throws Exception {
    assertEquals(Set.of("a2x"), members("a2", 0, BranchOperator.IS_A, false));
    assertEquals(Set.of("a2", "a2x"), members("a2", 0, BranchOperator.IS_A, true));
  }

  @Test
  void membersAreOrderedByIri() throws Exception {
    assertEquals(List.of("a", "a1", "a2x", "c", "c1", "root"),
        store.branchMembers("root", 0, BranchOperator.IS_A, false).stream().map(SnapshotStore.Concept::iri).toList());
  }

  @Test
  void theLegacyBranchSearchIsUnchanged() throws Exception {
    // Strict descendants, inactive terms admitted: what every caller read before a branch stated an operator.
    assertEquals(Set.of("a", "a1", "a2", "a2x", "b", "c", "c1"), iris(store.searchByLabelUnderRoot("root", "", false, 0)));
    assertEquals(Set.of("a", "b", "c"), iris(store.searchByLabelUnderRoot("root", "", false, 0, 1)));
  }

  @Test
  void aCycleBackToTheRootNeverAdmitsItUnderTheDescendantOperators() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      for (String term : List.of("top", "m", "n", "leaf")) {
        s.addConcept(term, term);
      }
      s.addEdge("m", "top", "skos:broader");
      s.addEdge("n", "m", "skos:broader");
      s.addEdge("top", "n", "skos:broader");
      s.addEdge("leaf", "n", "skos:broader");
      s.materialize();
      assertEquals(List.of("leaf", "m", "n", "top"),
          s.branchMembers("top", 0, BranchOperator.IS_A, false).stream().map(SnapshotStore.Concept::iri).toList());
      assertEquals(Set.of("m", "n", "leaf"),
          iris(s.searchBranchByLabel("top", "", false, 0, 0, BranchOperator.DESCENDANT_OF, false)));
      assertEquals(Set.of("leaf"),
          iris(s.searchBranchByLabel("top", "", false, 0, 0, BranchOperator.DESCENDANT_LEAF, false)));
      assertEquals(Set.of("top", "m"), iris(s.searchBranchByLabel("top", "", false, 0, 1, BranchOperator.IS_A, false)));
      assertEquals(Set.of("m", "n"),
          iris(s.searchBranchByLabel("top", "", false, 0, 2, BranchOperator.DESCENDANT_OF, false)));
      // The root is three edges down its own cycle, and still left out.
      assertEquals(Set.of("m", "n", "leaf"),
          iris(s.searchBranchByLabel("top", "", false, 0, 3, BranchOperator.DESCENDANT_OF, false)));
      assertEquals(Set.of("leaf"),
          iris(s.searchBranchByLabel("top", "", false, 0, 3, BranchOperator.DESCENDANT_LEAF, false)));
      for (BranchOperator operator : BranchOperator.values()) {
        for (int depth = 0; depth <= 4; depth++) {
          assertEquals(expected(s, "top", depth, operator, false),
              iris(s.searchBranchByLabel("top", "", false, 0, depth, operator, false)), operator + "@" + depth);
        }
      }
    }
  }

  @Test
  void aLeafIsDecidedByTheDirectEdgesAsChildrenReadsThem() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("disease", "Disease");
      s.addConcept("organ", "Organ disease");
      s.addConcept("adrenal", "Adrenal disease");
      s.addEdge("organ", "disease", "rdfs:subClassOf");
      s.addEdge("adrenal", "organ", "rdfs:subClassOf");
      s.addEdge("adrenal", "disease", SnapshotStore.GENUS_PREDICATE);
      s.materialize();
      assertTrue(s.isLeaf("adrenal"));
      assertFalse(s.isLeaf("organ"));
      assertEquals(Set.of("adrenal"),
          iris(s.searchBranchByLabel("disease", "", false, 0, 0, BranchOperator.DESCENDANT_LEAF, false)));
      // The genus edge is not a direct edge, so adrenal is two levels down, not one.
      assertEquals(Set.of(), iris(s.searchBranchByLabel("disease", "", false, 0, 1, BranchOperator.DESCENDANT_LEAF, false)));
      assertEquals(Set.of("adrenal"),
          iris(s.searchBranchByLabel("disease", "", false, 0, 2, BranchOperator.DESCENDANT_LEAF, false)));
    }
  }

  @ParameterizedTest
  @EnumSource(BranchOperator.class)
  void everyOperatorDepthAndActivityAgreesWithItsDefinition(BranchOperator operator) throws Exception {
    for (String root : List.of("root", "a", "a2", "b", "c", "outside")) {
      for (int depth = 0; depth <= 4; depth++) {
        for (boolean inactive : List.of(false, true)) {
          assertEquals(expected(store, root, depth, operator, inactive), members(root, depth, operator, inactive),
              root + " " + operator + "@" + depth + " inactive=" + inactive);
        }
      }
    }
  }

  /** The definition, computed one level at a time down {@link SnapshotStore#children}. */
  private static Set<String> expected(SnapshotStore s, String root, int depth, BranchOperator operator,
                                      boolean inactive) throws SQLException {
    Set<String> below = new HashSet<>();
    List<String> level = List.of(root);
    for (int distance = 1; !level.isEmpty() && (depth <= 0 || distance <= depth); distance++) {
      List<String> next = new ArrayList<>();
      for (String parent : level) {
        for (String child : s.children(parent)) {
          if (below.add(child)) {
            next.add(child);
          }
        }
      }
      level = next;
    }
    Set<String> out = new TreeSet<>();
    if (operator == BranchOperator.IS_A) {
      out.add(root);
    }
    for (String term : below) {
      if (!term.equals(root) && (operator != BranchOperator.DESCENDANT_LEAF || s.isLeaf(term))) {
        out.add(term);
      }
    }
    out.removeIf(term -> {
      try {
        var meta = s.conceptMeta(term);
        return meta.isEmpty() || (!inactive && meta.get().obsolete());
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    });
    return out;
  }

  @Test
  void theWholeOntologyAndItsSearchLeaveObsoleteTermsOutUnlessAdmitted() throws Exception {
    assertEquals(Set.of("a", "a1", "a2x", "c", "c1", "outside", "root"), iris(store.allConceptsDetailed(false)));
    assertEquals(9, store.allConceptsDetailed(true).size());
    assertEquals(store.allConceptsDetailed(), store.allConceptsDetailed(true));
    assertEquals(Set.of("a", "a1", "a2x"), iris(store.searchByLabel("Term a", false, 0, false)));
    assertEquals(Set.of("a", "a1", "a2", "a2x"), iris(store.searchByLabel("Term a", false, 0, true)));
    assertEquals(store.searchByLabel("Term", false, 0), store.searchByLabel("Term", false, 0, true));
  }

  @Test
  void whetherASnapshotHoldsObsoleteTermsIsAnsweredAndKeptForAServedSnapshot(@TempDir Path directory) throws Exception {
    assertTrue(store.hasObsoleteConcepts());
    Path file = directory.resolve("active.sqlite");
    try (SnapshotStore written = SnapshotStore.openFile(file.toString())) {
      written.initSchema();
      written.addConcept("x", "X");
      written.materialize();
      assertFalse(written.hasObsoleteConcepts());
      written.addConcept("y", "Y", true, null);
      assertTrue(written.hasObsoleteConcepts(), "a store opened to write is asked again");
    }
    try (SnapshotStore served = SnapshotStore.openForRead(file.toString())) {
      assertTrue(served.hasObsoleteConcepts());
      assertTrue(served.hasObsoleteConcepts());
    }
  }
}
