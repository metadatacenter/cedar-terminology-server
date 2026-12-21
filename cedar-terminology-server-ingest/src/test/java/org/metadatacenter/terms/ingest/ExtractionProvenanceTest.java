package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What one extraction depends on besides the bytes it reads, and the record ingest keeps of it.
 *
 * The same document always extracts to the same version id, wherever it is read from. Two things can still change
 * it. The order in which a document states two equally ranked labels decides which is chosen. A CodeSystem that
 * lists one code twice under different displays keeps the first. These tests hold each of those as the behaviour
 * ingest has and every published version id was made under, and check that the snapshot records what a replay needs
 * to reproduce it: the base its relative IRIs resolved against and the imports it read.
 */
@Tag("integration")
class ExtractionProvenanceTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String EX = "http://example.org/prov#";

  @TempDir Path dir;

  private record Extracted(String versionId, String label, JsonNode provenance, JsonNode imports) {}

  private static Extracted ingest(Path file, String conceptIri) throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      String versionId = new IngestJob(null).extract(store, "PROV", new Submission(1, "1", null, "OWL"), file);
      String label = store.allConceptStates().stream().filter(c -> c.iri().equals(conceptIri))
          .map(c -> String.valueOf(c.prefLabel())).findFirst().orElse("<absent>");
      return new Extracted(versionId, label,
          JSON.readTree(store.getMeta(ExtractionProvenance.META_KEY).orElse("null")),
          JSON.readTree(store.getMeta(ExtractionProvenance.META_IMPORTS).orElse("null")));
    }
  }

  private Path write(String name, String content) throws Exception {
    Path file = dir.resolve(name);
    Files.createDirectories(file.getParent());
    Files.writeString(file, content);
    return file;
  }

  private static String twoLabels(String first, String second) {
    return "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
        + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
        + "<http://example.org/prov> a owl:Ontology .\n"
        + "<" + EX + "A> a owl:Class ;\n"
        + "  rdfs:label \"" + first + "\"@en ;\n"
        + "  rdfs:label \"" + second + "\"@en .\n";
  }

  @Test
  void theSameDocumentExtractsToOneVersionIdAndRecordsTheLabelPolicy() throws Exception {
    Path file = write("same.ttl", twoLabels("Alpha", "Beta"));
    Extracted first = ingest(file, EX + "A");
    Extracted second = ingest(file, EX + "A");
    assertEquals(first.versionId(), second.versionId());
    assertEquals(ExtractionProvenance.FORMAT, first.provenance().path("format").asText());
    assertEquals("label-choice-" + LabelChoice.REVISION, first.provenance().path("labelPolicy").asText());
    assertEquals("owl-properties-2", first.provenance().path("propertyPolicy").asText());
    assertEquals("OwlHierarchyExtractor", first.provenance().path("extractor").path("name").asText());
    assertEquals("closure", first.provenance().path("extractor").path("imports").asText());
    assertEquals("owlapi 5.5.1", first.provenance().path("parser").asText());
    assertEquals("5.0.2", first.provenance().path("rdf4jVersion").asText());
  }

  @Test
  void swappingTwoTiedEnglishLabelsChangesTheLabelAndTheVersionId() throws Exception {
    // The rule the audit observed: of two equally ranked labels the first stated wins. It is kept, because every
    // published version id of a release with tied labels was made under it.
    Extracted alphaFirst = ingest(write("alpha.ttl", twoLabels("Alpha", "Beta")), EX + "A");
    Extracted betaFirst = ingest(write("beta.ttl", twoLabels("Beta", "Alpha")), EX + "A");
    assertEquals("Alpha", alphaFirst.label());
    assertEquals("Beta", betaFirst.label());
    assertNotEquals(alphaFirst.versionId(), betaFirst.versionId());
  }

  private static String relativeConcept() {
    return "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
        + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
        + "<Concept> a owl:Class ; rdfs:label \"Concept\"@en .\n"
        + "<" + EX + "B> a owl:Class ; rdfs:label \"B\"@en ; rdfs:subClassOf <Concept> .\n";
  }

  @Test
  void aRelativeIriResolvesAgainstTheChosenBaseWhereverTheFileIsAndTheRecordSaysSo() throws Exception {
    Path one = write("one/release.ttl", relativeConcept());
    Path two = write("two/release.ttl", relativeConcept());
    Extracted fromOne = ingest(one, EX + "B");
    Extracted fromTwo = ingest(two, EX + "B");
    assertEquals(fromOne.versionId(), fromTwo.versionId(), "the same bytes in two places");
    String base = DocumentBase.deterministic("local", "file", IngestJob.sha256(one)).documentIri();
    assertEquals(base, fromOne.provenance().path("documentIri").asText());
    assertEquals(DocumentBase.DETERMINISTIC, fromOne.provenance().path("basePolicy").asText());
    assertEquals(0, fromOne.provenance().path("fileSchemeConcepts").asLong());

    Path absoluteOne = write("one/absolute.ttl", twoLabels("Alpha", "Beta"));
    Path absoluteTwo = write("two/absolute.ttl", twoLabels("Alpha", "Beta"));
    Extracted absolute = ingest(absoluteOne, EX + "A");
    assertEquals(absolute.versionId(), ingest(absoluteTwo, EX + "A").versionId(), "absolute IRIs move freely");
    assertEquals(0, absolute.provenance().path("fileSchemeConcepts").asLong());
  }

  @Test
  void theImportClosureIsRecordedWithWhereEachOntologyWasRead() throws Exception {
    try (ImportServer server = new ImportServer()) {
      server.serve("imported.ttl", "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
          + "<http://example.org/imported> a owl:Ontology ; owl:versionIRI <http://example.org/imported/2> .\n"
          + "<" + EX + "Imported> a owl:Class .\n");
      String absent = server.url("absent.ttl");
      Path release = write("release.ttl", "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
          + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
          + "<http://example.org/prov> a owl:Ontology ;\n"
          + "  owl:imports <" + server.url("imported.ttl") + "> , <" + absent + "> .\n"
          + "<" + EX + "A> a owl:Class ; rdfs:label \"A\"@en ; rdfs:subClassOf <" + EX + "Imported> .\n");
      String hash = IngestJob.sha256(release);
      JsonNode imports;
      try (SnapshotStore store = SnapshotStore.openInMemory();
           ExtractionContext context = new ExtractionContext(DocumentBase.deterministic("local", "PROV", hash),
               ImportSession.capture(dir.resolve("raw"), hash, new ImportFetcher()),
               SnapshotStore.CURRENT_CONTENT_FORMAT)) {
        store.initSchema();
        new IngestJob(null).extract(store, "PROV", new Submission(1, "1", null, "OWL"), release, context);
        imports = JSON.readTree(store.getMeta(ExtractionProvenance.META_IMPORTS).orElseThrow());
      }
      assertEquals(ImportSession.Mode.CAPTURE.label(), imports.path("mode").asText());
      assertEquals(1, imports.path("loaded").size(), imports.toString());
      JsonNode loaded = imports.path("loaded").get(0);
      assertEquals("http://example.org/imported", loaded.path("ontologyIri").asText());
      assertEquals("http://example.org/imported/2", loaded.path("versionIri").asText());
      assertEquals(server.url("imported.ttl"), loaded.path("document").asText());
      assertEquals("archived-fetch", loaded.path("origin").asText());
      assertEquals(64, loaded.path("sha256").asText().length());
      assertTrue(loaded.path("axioms").asInt() > 0);
      assertEquals(1, imports.path("missing").size(), imports.toString());
      assertEquals(absent, imports.path("missing").get(0).path("requestedIri").asText());
      assertEquals("http-404", imports.path("missing").get(0).path("reason").asText());
      assertTrue(imports.path("manifest").asText().startsWith(hash + "-"), imports.toString());
    }
  }

  private static ObjectNode codeSystemWithDuplicate(String first, String second) {
    ObjectNode cs = JSON.createObjectNode().put("resourceType", "CodeSystem")
        .put("url", "http://example.org/fhir/CodeSystem/prov").put("version", "1").put("name", "Prov")
        .put("status", "active").put("content", "complete");
    ArrayNode top = cs.putArray("concept");
    top.addObject().put("code", "p").put("display", "P").putArray("concept").addObject()
        .put("code", "dup").put("display", first);
    top.addObject().put("code", "q").put("display", "Q").putArray("concept").addObject()
        .put("code", "dup").put("display", second);
    return cs;
  }

  private record Fhir(String versionId, String label, JsonNode provenance) {}

  private static Fhir fhir(ObjectNode codeSystem) throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      String versionId = FhirCodeSystemExtractor.extract(JSON.writeValueAsBytes(codeSystem), store, false)
          .orElseThrow().versionId();
      String label = store.allConceptStates().stream()
          .filter(c -> c.iri().equals("http://example.org/fhir/CodeSystem/prov#dup"))
          .map(c -> String.valueOf(c.prefLabel())).findFirst().orElse("<absent>");
      return new Fhir(versionId, label, JSON.readTree(store.getMeta(ExtractionProvenance.META_KEY).orElseThrow()));
    }
  }

  @Test
  void aCodeListedTwiceUnderTwoDisplaysTakesTheFirstAndIsCounted() throws Exception {
    Fhir firstFirst = fhir(codeSystemWithDuplicate("First", "Second"));
    Fhir secondFirst = fhir(codeSystemWithDuplicate("Second", "First"));
    assertEquals("First", firstFirst.label());
    assertEquals("Second", secondFirst.label());
    assertNotEquals(firstFirst.versionId(), secondFirst.versionId());
    assertEquals(1, firstFirst.provenance().path("conflictingDisplays").asInt());
    assertEquals("first occurrence in the document", firstFirst.provenance().path("tiedLabels").asText());

    Fhir agreeing = fhir(codeSystemWithDuplicate("Same", "Same"));
    assertEquals(0, agreeing.provenance().path("conflictingDisplays").asInt());
    assertEquals(agreeing.versionId(), fhir(codeSystemWithDuplicate("Same", "Same")).versionId());
  }
}
