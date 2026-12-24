package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DeclaredCodeMapJobTest {
  @TempDir Path dir;
  private static final String TERM = "http://purl.bioontology.org/ontology/LNC/123";
  private static final String ROOT = """
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
      <urn:root> owl:imports <http://www.w3.org/2004/02/skos/core> .
      <http://purl.bioontology.org/ontology/LNC/123> skos:notation "LOCAL" .
      <urn:other> skos:notation "OTHER" .
      """;

  @Test void onlyExplicitCodesOnHeldConceptsAreArchived() throws Exception {
    var file = dir.resolve("original");
    String version;
    try (var db = SnapshotStore.openFile(file.toString())) {
      db.initSchema();
      db.addConcept(TERM, "Concept");
      db.addConcept("urn:uncoded", "Uncoded");
      db.materialize();
      version = db.normalizedContentHash(true);
    }
    var before = Files.readAllBytes(file);
    var raw = Files.writeString(dir.resolve("root.ttl"), ROOT);
    var hash = IngestJob.sha256(raw);
    var key = SourceKey.bioPortal("LOINC");
    var out = dir.resolve("new");
    assertThrows(IOException.class, () -> DeclaredCodeMapJob.prepare(key, file, version, "bad", raw, out));
    assertThrows(IOException.class, () -> DeclaredCodeMapJob.prepare(key, file, "bad", hash, raw, out));
    assertThrows(IllegalArgumentException.class, () -> DeclaredCodeMapJob.prepare(
        SourceKey.of("other", "LOINC"), file, version, hash, raw, out));
    var unexpected = Files.writeString(dir.resolve("unreviewed.ttl"), ROOT + "<urn:r> owl:imports <urn:other> .");
    assertThrows(IOException.class, () -> DeclaredCodeMapJob.prepare(
        key, file, version, IngestJob.sha256(unexpected), unexpected, out));
    assertFalse(Files.exists(out));
    var review = DeclaredCodeMapJob.prepare(key, file, version, hash, raw, out);
    assertEquals(1, review.entries());
    assertEquals(1, review.uncoded());
    assertTrue(review.capture().contains(hash));
    try (var db = SnapshotStore.openForRead(out.toString())) {
      assertEquals(version, db.normalizedContentHash(true));
      assertTrue(db.getMeta(ExtractionProvenance.META_IMPORTS).isEmpty());
      assertFalse(db.notationsCaptured());
      assertTrue(db.allNotations().isEmpty());
      assertEquals(List.of(new SnapshotStore.NotationRow(TERM, "skos:notation", "LOCAL")),
          db.notationMap(review.notationDigest()).orElseThrow());
      assertTrue(db.damagedNotationMaps().isEmpty());
    }
    assertThrows(IOException.class, () -> DeclaredCodeMapJob.prepare(key, file, version, hash, raw, out));
    assertArrayEquals(before, Files.readAllBytes(file));
    assertEquals(ROOT, Files.readString(raw));
  }

  @Test void ambiguousCodesAreNotAdmitted() throws Exception {
    var first = new SnapshotStore.NotationRow(TERM, "skos:notation", "AA");
    var second = new SnapshotStore.NotationRow("urn:other", "skos:notation", "aa");
    var third = new SnapshotStore.NotationRow(TERM, "skos:notation", "BB");
    assertThrows(IOException.class, () -> DeclaredCodeMapJob.checkUnique(List.of(first, second), false));
    assertThrows(IOException.class, () -> DeclaredCodeMapJob.checkUnique(List.of(first, third), true));
    assertThrows(IOException.class, () -> DeclaredCodeMapJob.checkUnique(List.of(), true));
    DeclaredCodeMapJob.checkUnique(List.of(first, second), true);
  }
}
