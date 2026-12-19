package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares two versions of a small ontology with {@link SnapshotDiff}: added, removed and changed
 * concepts, hierarchy edges and typed relations, the obsoletion transitions, the sorted order of
 * every list, the summary line, and the command-line report.
 */
class SnapshotDiffTest {

  private static SnapshotStore emptyStore() throws Exception {
    SnapshotStore store = SnapshotStore.openInMemory();
    store.initSchema();
    return store;
  }

  /** Version 1: a root with three children, a relation, and one concept already obsolete. */
  private static void fillFrom(SnapshotStore s) throws Exception {
    s.addConcept("urn:root", "Root");
    s.addConcept("urn:a", "A");
    s.addConcept("urn:b", "B");
    s.addConcept("urn:c", "C");
    s.addConcept("urn:gone", "Gone");
    s.addConcept("urn:old", "Old", true, null);
    s.addConcept("urn:retire", "Retire");
    s.addConcept("urn:replace", "Replace");
    s.addEdge("urn:a", "urn:root", "rdfs:subClassOf");
    s.addEdge("urn:b", "urn:root", "rdfs:subClassOf");
    s.addEdge("urn:gone", "urn:root", "rdfs:subClassOf");
    s.addRelation("urn:a", "ex:partOf", "urn:b");
    s.addRelation("urn:gone", "ex:partOf", "urn:root");
  }

  /** Version 2 of the same ontology with each kind of change applied once or twice. */
  private static void fillTo(SnapshotStore s) throws Exception {
    s.addConcept("urn:root", "Root");
    s.addConcept("urn:a", "A renamed");
    s.addConcept("urn:b", "B");
    s.addConcept("urn:c", "C", false, "urn:a");
    s.addConcept("urn:z-new", "Z");
    s.addConcept("urn:m-new", "M");
    s.addConcept("urn:old", "Old", true, "urn:a");
    s.addConcept("urn:retire", "Retire", true, null);
    s.addConcept("urn:replace", "Replace", true, "urn:b");
    s.addConcept("urn:born-obsolete", "Born obsolete", true, null);
    s.addEdge("urn:a", "urn:root", "rdfs:subClassOf");
    s.addEdge("urn:b", "urn:a", "rdfs:subClassOf");
    s.addEdge("urn:m-new", "urn:root", "skos:broader");
    s.addRelation("urn:a", "ex:partOf", "urn:b");
    s.addRelation("urn:b", "ex:hasPart", "urn:c");
  }

  @Test
  void reportsEveryCategoryInSortedOrder() throws Exception {
    try (SnapshotStore from = emptyStore(); SnapshotStore to = emptyStore()) {
      fillFrom(from);
      fillTo(to);

      SnapshotDiff.Diff d = new SnapshotDiff().diff(from, to);

      assertEquals(8, d.fromConcepts());
      assertEquals(10, d.toConcepts());
      assertEquals(List.of("urn:born-obsolete", "urn:m-new", "urn:z-new"), d.addedConcepts());
      assertEquals(List.of("urn:gone"), d.removedConcepts());
      // A label change, a new replacement and an obsoletion each change a concept's state.
      assertEquals(List.of("urn:a", "urn:c", "urn:old", "urn:replace", "urn:retire"), d.changedConcepts());

      assertEquals(3, d.fromEdges());
      assertEquals(3, d.toEdges());
      assertEquals(List.of("urn:b -[rdfs:subClassOf]-> urn:a", "urn:m-new -[skos:broader]-> urn:root"),
          d.addedEdges());
      assertEquals(List.of("urn:b -[rdfs:subClassOf]-> urn:root", "urn:gone -[rdfs:subClassOf]-> urn:root"),
          d.removedEdges());

      assertEquals(2, d.fromRelations());
      assertEquals(2, d.toRelations());
      assertEquals(List.of("urn:b -[ex:hasPart]-> urn:c"), d.addedRelations());
      assertEquals(List.of("urn:gone -[ex:partOf]-> urn:root"), d.removedRelations());

      // Only active-to-obsolete transitions count: neither a concept that was already obsolete nor one
      // that first appears obsolete is newly obsoleted.
      assertEquals(List.of("urn:replace => urn:b", "urn:retire"), d.newlyObsoleted());

      assertEquals("concepts: 8 -> 10 (+3 -1 ~5); edges: 3 -> 3 (+2 -2); "
          + "relations: 2 -> 2 (+1 -1); newly obsoleted: 2", d.summary());
    }
  }

  @Test
  void identicalSnapshotsHaveNoDifferences() throws Exception {
    try (SnapshotStore from = emptyStore(); SnapshotStore to = emptyStore()) {
      fillFrom(from);
      fillFrom(to);

      SnapshotDiff.Diff d = new SnapshotDiff().diff(from, to);

      assertEquals(d.fromConcepts(), d.toConcepts());
      assertTrue(d.addedConcepts().isEmpty());
      assertTrue(d.removedConcepts().isEmpty());
      assertTrue(d.changedConcepts().isEmpty());
      assertTrue(d.addedEdges().isEmpty());
      assertTrue(d.removedEdges().isEmpty());
      assertTrue(d.addedRelations().isEmpty());
      assertTrue(d.removedRelations().isEmpty());
      assertTrue(d.newlyObsoleted().isEmpty());
      assertEquals("concepts: 8 -> 8 (+0 -0 ~0); edges: 3 -> 3 (+0 -0); "
          + "relations: 2 -> 2 (+0 -0); newly obsoleted: 0", d.summary());
    }
  }

  @Test
  void emptySnapshotsDiffToNothingAndEverythingIsAddedToAnEmptyBase() throws Exception {
    try (SnapshotStore empty = emptyStore(); SnapshotStore alsoEmpty = emptyStore();
         SnapshotStore full = emptyStore()) {
      fillFrom(full);

      SnapshotDiff.Diff none = new SnapshotDiff().diff(empty, alsoEmpty);
      assertEquals("concepts: 0 -> 0 (+0 -0 ~0); edges: 0 -> 0 (+0 -0); "
          + "relations: 0 -> 0 (+0 -0); newly obsoleted: 0", none.summary());

      SnapshotDiff.Diff grown = new SnapshotDiff().diff(empty, full);
      assertEquals(full.allConceptIris().stream().sorted().toList(), grown.addedConcepts());
      assertEquals(3, grown.addedEdges().size());
      assertEquals(2, grown.addedRelations().size());
      // Nothing can change or be obsoleted relative to a base that does not hold it.
      assertTrue(grown.changedConcepts().isEmpty());
      assertTrue(grown.newlyObsoleted().isEmpty());

      SnapshotDiff.Diff shrunk = new SnapshotDiff().diff(full, empty);
      assertEquals(grown.addedConcepts(), shrunk.removedConcepts());
      assertEquals(grown.addedEdges(), shrunk.removedEdges());
      assertEquals(grown.addedRelations(), shrunk.removedRelations());
    }
  }

  @Test
  void anEdgeWithoutASourcePredicateIsShownAsNull(@TempDir Path dir) throws Exception {
    Path fromFile = dir.resolve("from.sqlite");
    Path toFile = dir.resolve("to.sqlite");
    for (Path file : List.of(fromFile, toFile)) {
      try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
        s.initSchema();
        s.addConcept("urn:root", "Root");
        s.addConcept("urn:leaf", "Leaf");
      }
    }
    // Snapshots written before edges recorded their predicate carry a NULL source_pred.
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + toFile);
         Statement s = c.createStatement()) {
      s.executeUpdate("INSERT INTO edge (child_id, parent_id, source_pred) SELECT c.id, p.id, NULL"
          + " FROM concept c, concept p WHERE c.iri = 'urn:leaf' AND p.iri = 'urn:root'");
    }
    try (SnapshotStore from = SnapshotStore.openForRead(fromFile.toString());
         SnapshotStore to = SnapshotStore.openForRead(toFile.toString())) {
      SnapshotDiff.Diff d = new SnapshotDiff().diff(from, to);
      assertEquals(List.of("urn:leaf -[<null>]-> urn:root"), d.addedEdges());
    }
  }

  @Test
  void mainPrintsTheSummaryAndASampleOfEachNonEmptyCategory(@TempDir Path dir) throws Exception {
    Path fromFile = dir.resolve("from.sqlite");
    Path toFile = dir.resolve("to.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(fromFile.toString())) {
      s.initSchema();
      fillFrom(s);
    }
    try (SnapshotStore s = SnapshotStore.openFile(toFile.toString())) {
      s.initSchema();
      fillTo(s);
      for (int i = 0; i < 20; i++) {
        s.addConcept(String.format("urn:bulk-%02d", i), "Bulk " + i);
      }
    }

    String output = runMain(fromFile.toString(), toFile.toString());
    List<String> lines = output.lines().toList();

    assertEquals("concepts: 8 -> 30 (+23 -1 ~5); edges: 3 -> 3 (+2 -2); "
        + "relations: 2 -> 2 (+1 -1); newly obsoleted: 2", lines.get(0));
    assertTrue(lines.contains("added concepts (23, showing up to 15):"));
    assertTrue(lines.contains("removed concepts (1, showing up to 15):"));
    assertTrue(lines.contains("changed concepts (5, showing up to 15):"));
    assertTrue(lines.contains("added edges (2, showing up to 15):"));
    assertTrue(lines.contains("removed edges (2, showing up to 15):"));
    assertTrue(lines.contains("added relations (1, showing up to 15):"));
    assertTrue(lines.contains("removed relations (1, showing up to 15):"));
    assertTrue(lines.contains("newly obsoleted (2, showing up to 15):"));
    assertTrue(lines.contains("  urn:replace => urn:b"));

    // The sample of added concepts stops at fifteen of the twenty-three.
    int start = lines.indexOf("added concepts (23, showing up to 15):");
    int end = lines.indexOf("removed concepts (1, showing up to 15):");
    assertEquals(15, end - start - 1);
    assertTrue(lines.subList(start + 1, end).stream().allMatch(l -> l.startsWith("  urn:")));

    // Identical snapshots print the summary line alone.
    String same = runMain(fromFile.toString(), fromFile.toString());
    assertEquals(1, same.lines().count());
    assertFalse(same.contains("showing up to"));
  }

  private static String runMain(String... args) throws Exception {
    PrintStream original = System.out;
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (PrintStream capture = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setOut(capture);
      SnapshotDiff.main(args);
    } finally {
      System.setOut(original);
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }
}
