package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ParserErrorRepairJobTest {
  private static final String BAD = "http://org.semanticweb.owlapi/error#Error1";
  private static final String ROOT = "http://qudt.org/schema/qudt/Concept";
  @TempDir Path dir;

  @Test void preservesBrowseRootsAndNeverChangesTheInput() throws Exception {
    Path source = dir.resolve("original.sqlite"), out = dir.resolve("new.sqlite");
    String id;
    try (var db = SnapshotStore.openFile(source.toString())) {
      db.initSchema();
      for (String name : Set.of(BAD, ROOT, "leaf", "other", "https://org.semanticweb.owlapi/error#2", "hidden"))
        db.addConcept(name, name);
      db.addEdge(ROOT, BAD, "is-a");
      db.addEdge("leaf", ROOT, "is-a");
      db.addEdge("leaf", BAD, "is-a");
      db.addEdge("hidden", "https://org.semanticweb.owlapi/error#2", "is-a");
      db.materialize();
      id = db.normalizedContentHash(true);
    }
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + source); var s = c.createStatement()) {
      s.executeUpdate("DELETE FROM root WHERE concept_id IN (SELECT id FROM concept WHERE iri LIKE 'https:%')");
    }
    var bytes = Files.readAllBytes(source);
    assertThrows(IOException.class, () -> ParserErrorRepairJob.prepare(source, "wrong", out));
    assertFalse(Files.exists(out));
    var result = ParserErrorRepairJob.prepare(source, id, out);
    assertEquals(2, result.removed());
    assertEquals(1, result.rootsAdded());
    assertNotEquals(id, result.version());
    try (var db = SnapshotStore.openForRead(out.toString())) {
      assertEquals(Set.of(ROOT, "other"), Set.copyOf(db.roots()));
      assertEquals(result.version(), db.normalizedContentHash(true));
      assertEquals(id, db.getMeta("parser_error_repair_from").orElseThrow());
      assertTrue(db.subsumes(ROOT, "leaf"));
      assertTrue(db.contains("hidden"));
      assertFalse(db.contains(BAD));
    }
    assertThrows(IOException.class, () -> ParserErrorRepairJob.prepare(source, id, out));
    assertArrayEquals(bytes, Files.readAllBytes(source));
  }

  @Test void refusesToSeverARealAncestorAndRollsBack() throws Exception {
    try (var db = SnapshotStore.openInMemory()) {
      db.initSchema();
      for (String name : Set.of(BAD, ROOT, "leaf")) db.addConcept(name, name);
      db.addEdge(BAD, ROOT, "is-a");
      db.addEdge("leaf", BAD, "is-a");
      db.materialize();
      assertThrows(SQLException.class, db::removeParserErrors);
      assertTrue(db.contains(BAD));
      assertTrue(db.subsumes(ROOT, "leaf"));
    }
  }

  @Test void refusesToLoseTheOnlyPathThroughAnObsoleteClass() throws Exception {
    try (var db = SnapshotStore.openInMemory()) {
      db.initSchema();
      db.addConcept(BAD, "error");
      db.addConcept("old", "old", true, null);
      db.addConcept("leaf", "leaf");
      db.addEdge("old", BAD, "is-a");
      db.addEdge("leaf", "old", "is-a");
      db.materialize();
      assertThrows(SQLException.class, db::removeParserErrors);
      assertTrue(db.contains(BAD));
    }
  }
}
