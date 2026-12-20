package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every snapshot ingest mints is identified in the length-prefixed form, which frames the values the original form
 * framed ambiguously: the tabs GAZ and TCDO hold in labels, line feeds, and a NUL, which the original form also used
 * for a missing value.
 */
class CurrentFormIngestTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String URL = "http://example.org/fhir/CodeSystem/hazard";

  @TempDir Path dir;

  private static ObjectNode codeSystem(String... codeAndDisplay) {
    ObjectNode cs = JSON.createObjectNode().put("resourceType", "CodeSystem").put("url", URL).put("version", "1")
        .put("name", "Hazard").put("status", "active").put("content", "complete");
    ArrayNode concepts = cs.putArray("concept");
    for (int i = 0; i < codeAndDisplay.length; i += 2) {
      concepts.addObject().put("code", codeAndDisplay[i]).put("display", codeAndDisplay[i + 1]);
    }
    return cs;
  }

  private record Minted(String versionId, String original, String format, long hazards) {}

  private static Minted fhir(ObjectNode cs) throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      String versionId = FhirCodeSystemExtractor.extract(JSON.writeValueAsBytes(cs), store, false).orElseThrow()
          .versionId();
      return new Minted(versionId, store.normalizedContentHashV1(true), store.contentFormat(),
          store.v1FramingHazards());
    }
  }

  @Test
  void twoCodeSystemsTheOriginalFormConflatesGetTwoIdentities() throws Exception {
    // One concept whose display holds a tab, the original form's NUL for a missing value, a line feed and the second
    // concept's record, against two concepts. The original form hashes both to one stream.
    Minted one = fhir(codeSystem("I1", "a\t\u0000\nC\t" + URL + "#I2\t0\tb"));
    Minted two = fhir(codeSystem("I1", "a", "I2", "b"));
    assertEquals(one.original(), two.original(), "the original form conflates them");
    assertNotEquals(one.versionId(), two.versionId(), "the identity ingest mints does not");
    assertEquals(SnapshotStore.CONTENT_FORMAT_V2, one.format());
    assertEquals(SnapshotStore.CONTENT_FORMAT_V2, two.format());
    assertEquals(1, one.hazards());
    assertEquals(0, two.hazards());
  }

  private static String owlWithHazards() {
    // GAZ writes tabs into place names; a line feed survives in a synonym.
    return "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
        + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
        + "@prefix skos: <http://www.w3.org/2004/02/skos/core#> .\n"
        + "<http://example.org/gaz> a owl:Ontology .\n"
        + "<http://example.org/gaz#Place> a owl:Class ; rdfs:label \"Place\"@en .\n"
        + "<http://example.org/gaz#Tabbed> a owl:Class ; rdfs:label \"Saint\\tPierre\"@en ;\n"
        + "  skos:altLabel \"two\\nlines\"@en ; rdfs:subClassOf <http://example.org/gaz#Place> .\n";
  }

  @Test
  void anIngestedReleaseIsIdentifiedInTheCurrentFormAndVerifiesDeeply() throws Exception {
    Path source = dir.resolve("gaz.ttl");
    Files.writeString(source, owlWithHazards());
    Submission sub = new Submission(3, "3", "2026-12-01", "OWL");
    SubmissionSource fake = new SubmissionSource() {
      @Override
      public OntologyAccess accessInfo(String acronym) {
        return new OntologyAccess("public", null);
      }

      @Override
      public List<Submission> listSubmissions(String acronym) {
        return List.of(sub);
      }

      @Override
      public Submission latestSubmission(String acronym) {
        return sub;
      }

      @Override
      public Path download(String acronym, int submissionId, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        return Files.copy(source, targetDir.resolve("gaz.ttl"), StandardCopyOption.REPLACE_EXISTING);
      }
    };
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      IngestJob job = new IngestJob(fake);
      IngestJob.IngestResult result = job.ingestLatest(catalog, "GAZ", dir.resolve("snapshots"));
      try (SnapshotStore s = SnapshotStore.openForRead(result.snapshotFile().toString())) {
        assertEquals(SnapshotStore.CONTENT_FORMAT_V2, s.contentFormat());
        assertEquals(result.versionId(), s.normalizedContentHashV2(true));
        assertNotEquals(result.versionId(), s.normalizedContentHashV1(true));
        assertTrue(Long.parseLong(s.getMeta("content_v1_framing_hazards").orElseThrow()) >= 1);
      }
      IngestJob.VerifySummary verified = job.verifyStore(catalog, dir.resolve("snapshots"), true);
      assertTrue(verified.clean(), verified.toString());
      assertEquals(1, verified.hashChecked());
      assertEquals(1, verified.currentForm());
    }
  }
}
