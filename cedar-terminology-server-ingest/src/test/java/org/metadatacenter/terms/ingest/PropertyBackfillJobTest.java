package org.metadatacenter.terms.ingest;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.*;

class PropertyBackfillJobTest {
  @TempDir Path dir;

  @Test
  void verifiesTheSourceBytesInsideArchiveCompression() throws Exception {
    Path plain = dir.resolve("source.owl");
    Files.writeString(plain, "original ontology source");
    String hash = PropertyBackfillJob.sha256(plain);
    Path compressed = dir.resolve(hash + ".gz");
    try (var out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(compressed))) {
      Files.copy(plain, out);
    }
    assertEquals(hash, PropertyBackfillJob.sha256(compressed));
    assertEquals(compressed, PropertyBackfillJob.raw(dir, hash));
  }

  @Test
  void enrichmentPreservesPinnedFileAndRegistersCombinedSnapshot() throws Exception {
    Path raw = dir.resolve("raw.owl");
    Files.writeString(
        raw,
        """
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:owl="http://www.w3.org/2002/07/owl#">
          <owl:ObjectProperty rdf:about="urn:property"/>
        </rdf:RDF>
        """);
    Path original = dir.resolve("old.sqlite");
    String oldHash;
    try (SnapshotStore s = SnapshotStore.openFile(original.toString())) {
      s.initSchema();
      s.addConcept("urn:class", "Class", false, null);
      oldHash = s.normalizedContentHash(true);
    }
    byte[] originalBytes = Files.readAllBytes(original);
    try (CatalogStore c = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      c.initSchema();
      c.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
      var old =
          new CatalogStore.SnapshotInfo(
              oldHash,
              "EX",
              "v1",
              "2026-01-01",
              "2026-02-01",
              "OWL",
              "subsumption",
              1,
              0,
              "old.sqlite",
              PropertyBackfillJob.sha256(raw),
              "public");
      c.addSnapshot(old);
      c.setTag("EX", "latest", oldHash);
      String combined = PropertyBackfillJob.enrich(c, old, raw);
      assertNotEquals(oldHash, combined);
      assertArrayEquals(originalBytes, Files.readAllBytes(original));
      assertEquals(combined, c.resolveLatest("EX").orElseThrow().versionId());
      assertTrue(c.resolveVersion("EX", oldHash).isPresent());
      assertEquals(combined, c.propertyEnrichment("EX", oldHash).orElseThrow());
      try (SnapshotStore s =
          SnapshotStore.openForRead(
              dir.resolve(c.resolveVersion("EX", combined).orElseThrow().filePath()).toString())) {
        assertEquals("Class", s.allConceptsDetailed().get(0).prefLabel());
        assertTrue(s.properties().property("urn:property", "object").isPresent());
        assertEquals(combined, s.normalizedContentHash(true));
        assertEquals(SnapshotStore.CONTENT_FORMAT_V2, s.contentFormat(), "an enriched release is minted in the current form");
      }
      var first = c.resolveVersion("EX", combined).orElseThrow();
      byte[] enrichedBytes = Files.readAllBytes(Path.of(first.filePath()));
      assertEquals(combined, PropertyBackfillJob.enrich(c, old, raw));
      assertEquals(first, c.resolveVersion("EX", combined).orElseThrow());
      assertArrayEquals(enrichedBytes, Files.readAllBytes(Path.of(first.filePath())));
      assertEquals(2, c.ingestHistory("EX").size());
      assertTrue(c.ingestHistory("EX").stream().allMatch(e -> e.kind().equals("reextract") && e.retrievedAt() == null));
      c.setTag("EX", "latest", oldHash);
      Files.writeString(Path.of(first.filePath()), "corrupt");
      assertThrows(Exception.class, () -> PropertyBackfillJob.enrich(c, old, raw));
      assertEquals(oldHash, c.resolveLatest("EX").orElseThrow().versionId());
      Files.writeString(raw, "different bytes");
      assertThrows(IllegalArgumentException.class, () -> PropertyBackfillJob.enrich(c, old, raw));
    }
  }

  /**
   * A file named for the release that holds other bytes is never used, and a release of a source other than
   * BioPortal is enriched and registered under its own source.
   */
  @Test
  void enrichmentVerifiesTheArchiveAndKeepsTheSource() throws Exception {
    Path raw = dir.resolve("raw.owl");
    Files.writeString(raw, """
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:owl="http://www.w3.org/2002/07/owl#">
          <owl:ObjectProperty rdf:about="urn:property"/>
        </rdf:RDF>
        """);
    String hash = PropertyBackfillJob.sha256(raw);
    Path rawDir = Files.createDirectories(dir.resolve("retained"));
    Path impostor = rawDir.resolve(hash + ".gz");
    try (var out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(impostor))) {
      out.write("other bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    assertNull(PropertyBackfillJob.raw(rawDir, hash), "a file is never trusted for its name");

    Path original = dir.resolve("old.sqlite");
    String oldHash;
    try (SnapshotStore s = SnapshotStore.openFile(original.toString())) {
      s.initSchema();
      s.addConcept("urn:class", "Class", false, null);
      oldHash = s.normalizedContentHash(true);
    }
    try (CatalogStore c = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      c.initSchema();
      c.upsertOntology(new CatalogStore.OntologyInfo("agroportal", "EX", "Example", null, "OWL"));
      var old = new CatalogStore.SnapshotInfo(oldHash, "EX", "v1", "2026-01-01", "2026-02-01", "OWL", "subsumption",
          1, 0, "old.sqlite", hash, "public", "agroportal");
      c.addSnapshot(old);
      c.setTag("agroportal", "EX", "latest", oldHash);
      assertThrows(IllegalArgumentException.class, () -> PropertyBackfillJob.enrich(c, old, impostor));
      String combined = PropertyBackfillJob.enrich(c, old, raw);
      assertEquals(combined, c.resolveLatest("agroportal", "EX").orElseThrow().versionId());
      assertTrue(c.resolveVersion("agroportal", "EX", combined).isPresent());
      assertTrue(c.resolveVersion("EX", combined).isEmpty(), "nothing is registered under BioPortal");
      assertEquals(combined, c.propertyEnrichment("agroportal", "EX", oldHash).orElseThrow());
    }
  }

  /**
   * Enriching a retained older release records the enrichment and leaves {@code latest} on the newer release. The
   * backfill enriches every retained snapshot, so moving {@code latest} to whichever it enriched last would roll each
   * ontology back to an older release.
   */
  @Test
  void enrichingAnOlderReleaseLeavesLatestOnTheNewerOne() throws Exception {
    Path raw = propertySource();
    try (CatalogStore c = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      c.initSchema();
      c.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
      var old = snapshot(c, "old.sqlite", "urn:old", "v1", PropertyBackfillJob.sha256(raw));
      var newer = snapshot(c, "new.sqlite", "urn:new", "v2", "another-archive");
      c.setTag("EX", "latest", newer.versionId());

      String combined = PropertyBackfillJob.enrich(c, old, raw);

      assertEquals(newer.versionId(), c.resolveLatest("EX").orElseThrow().versionId());
      assertEquals(combined, c.propertyEnrichment("EX", old.versionId()).orElseThrow());
      assertTrue(c.resolveVersion("EX", combined).isPresent());
    }
  }

  /**
   * A catalogued enriched snapshot whose file is gone is refused rather than replaced: the catalog keeps the first
   * observation's file, so a missing one must be restored.
   */
  @Test
  void aMissingEnrichedSnapshotIsRefusedRatherThanReplaced() throws Exception {
    Path raw = propertySource();
    try (CatalogStore c = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      c.initSchema();
      c.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
      var old = snapshot(c, "old.sqlite", "urn:old", "v1", PropertyBackfillJob.sha256(raw));
      String combined = PropertyBackfillJob.enrich(c, old, raw);
      var enriched = c.resolveVersion("EX", combined).orElseThrow();
      Files.delete(Path.of(enriched.filePath()));
      int events = c.ingestHistory("EX").size();

      var refused = assertThrows(java.io.IOException.class, () -> PropertyBackfillJob.enrich(c, old, raw));

      assertTrue(requireNonNull(refused.getMessage()).contains("restore it first"), refused.getMessage());
      assertFalse(Files.exists(Path.of(enriched.filePath())), "nothing was written in the missing file's place");
      assertEquals(enriched, c.resolveVersion("EX", combined).orElseThrow());
      assertEquals(events, c.ingestHistory("EX").size(), "a refused enrichment records no success");
    }
  }

  /** A source declaring one object property, the input every enrichment here reads. */
  private Path propertySource() throws Exception {
    Path raw = dir.resolve("raw.owl");
    Files.writeString(
        raw,
        """
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:owl="http://www.w3.org/2002/07/owl#">
          <owl:ObjectProperty rdf:about="urn:property"/>
        </rdf:RDF>
        """);
    return raw;
  }

  /** A one-class snapshot of EX written to the given file and catalogued as the given release. */
  private CatalogStore.SnapshotInfo snapshot(CatalogStore c, String file, String concept, String declared,
                                             String fileHash) throws Exception {
    String hash;
    try (SnapshotStore s = SnapshotStore.openFile(dir.resolve(file).toString())) {
      s.initSchema();
      s.addConcept(concept, "Class", false, null);
      hash = s.normalizedContentHash(true);
    }
    var info = new CatalogStore.SnapshotInfo(hash, "EX", declared, "2026-01-01", "2026-02-01", "OWL", "subsumption",
        1, 0, file, fileHash, "public");
    c.addSnapshot(info);
    return info;
  }
}
