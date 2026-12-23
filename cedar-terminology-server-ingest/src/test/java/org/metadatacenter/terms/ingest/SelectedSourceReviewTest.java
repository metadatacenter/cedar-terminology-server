package org.metadatacenter.terms.ingest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import static org.junit.jupiter.api.Assertions.*;

class SelectedSourceReviewTest {
  @TempDir Path dir;

  private void add(CatalogStore catalog, String name, String id, String declaration) throws Exception {
    Path parent = dir.resolve(name), raw = Files.createDirectories(parent.resolve("raw"));
    Path file = parent.resolve(id + ".sqlite");
    catalog.upsertOntology(new CatalogStore.OntologyInfo(name, name, null, "OWL"));
    try (var db = SnapshotStore.openFile(file.toString())) {
      db.initSchema();
    }
    String xml = """
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
          xmlns:owl="http://www.w3.org/2002/07/owl#" xml:base="%s">
          <owl:Ontology rdf:about=""/>
          <owl:Class rdf:about="http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C123"/>
        </rdf:RDF>
        """.formatted(declaration);
    Path input = Files.writeString(parent.resolve("document"), xml);
    String hash = IngestJob.sha256(input);
    if (!name.equals("ABSENT")) Files.move(input, raw.resolve(hash + ".raw"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(id, name, null, null, "2026-12-22T00:00:00Z",
        "OWL", "ok", 0, 0, file.toString(), hash, "public"));
    catalog.setTag(name, "latest", id);
  }

  @Test void considersAllCurrentPeersAndOnlyTheSelectedReleasesDeclaration() throws Exception {
    Path path = dir.resolve("catalog.sqlite");
    String shared = "http://purl.org/ontology/mammography_screening_recommendation";
    try (var catalog = CatalogStore.openFile(path.toString())) {
      catalog.initSchema();
      add(catalog, "MSR", "first", "https://example.org/old.owl");
      add(catalog, "MSR", "next", shared);
      add(catalog, "MAMO-SCR-ONTO", "peer", shared);
      add(catalog, "NLN", "n", "http://purl.org/n-lighten/");
      add(catalog, "suicideo", "s", "http://purl.org/net/miCLIP");
      add(catalog, "ABSENT", "absent", "https://example.org/lost.owl");
      add(catalog, "X", "x", "https://example.org/old.owl");
      add(catalog, "DAMAGED", "bad", "https://example.org/bad.owl");
      try (var files = Files.list(dir.resolve("DAMAGED/raw"))) {
        Files.writeString(files.findFirst().orElseThrow(), "changed");
      }
    }
    var before = Files.readAllBytes(path);
    try (var catalog = CatalogStore.openForRead(path.toString())) {
      assertThrows(IOException.class, () -> DeriveOntologyIriBackfill.review(catalog));
      Map<String, SourceOwnership.Decision> decisions = DeriveOntologyIriBackfill.reviewSelection(catalog)
          .stream().collect(Collectors.toMap(d -> d.claim().key().acronym(), d -> d));
      assertEquals("next", decisions.get("MSR").claim().version());
      assertEquals("sharedDeclaration", decisions.get("MSR").reason());
      assertNull(decisions.get("MAMO-SCR-ONTO").iri());
      assertEquals("http://purl.org/n-lighten/", decisions.get("NLN").iri());
      assertEquals("http://purl.org/net/miCLIP", decisions.get("suicideo").iri());
      assertEquals("https://example.org/old.owl", decisions.get("X").iri());
      assertEquals("missingArchive", decisions.get("ABSENT").reason());
      assertEquals("archiveRejected", decisions.get("DAMAGED").reason());
    }
    Path report = dir.resolve("decisions.json");
    String[] args = {path.toString(), "--selected", "--output", report.toString(), "bioportal:MSR"};
    DeriveOntologyIriBackfill.main(args);
    var filtered = new com.fasterxml.jackson.databind.ObjectMapper().readTree(report.toFile());
    assertEquals(1, filtered.size());
    assertEquals("sharedDeclaration", filtered.get(0).get("reason").asText());
    assertThrows(IOException.class, () -> DeriveOntologyIriBackfill.main(args));
    assertArrayEquals(before, Files.readAllBytes(path));
  }
}
