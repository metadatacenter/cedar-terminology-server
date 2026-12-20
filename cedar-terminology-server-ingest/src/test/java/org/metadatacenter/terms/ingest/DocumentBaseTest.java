package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A relative IRI resolves against a base chosen from the submission, never against the directory the download sits
 * in, so the same bytes extract to the same identity on every machine.
 */
class DocumentBaseTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String DOWNLOAD = "https://data.bioontology.org/ontologies/%s/submissions/%d/download";

  @TempDir Path dir;

  private record Extracted(String versionId, List<String> concepts, JsonNode provenance) {}

  private Path write(String name, String content) throws Exception {
    Path file = dir.resolve(name);
    Files.createDirectories(file.getParent());
    Files.writeString(file, content);
    return file;
  }

  private static Extracted extract(Path file, String acronym, String format, DocumentBase base) throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory();
         ExtractionContext context = new ExtractionContext(base, ImportSession.legacy(false, null),
             SnapshotStore.CURRENT_CONTENT_FORMAT)) {
      store.initSchema();
      String versionId = new IngestJob(null).extract(store, acronym, new Submission(1, "1", null, format), file,
          context);
      return new Extracted(versionId,
          store.allConceptStates().stream().map(SnapshotStore.ConceptState::iri).sorted().toList(),
          JSON.readTree(store.getMeta(ExtractionProvenance.META_KEY).orElseThrow()));
    }
  }

  private static String relativeTurtle() {
    return "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
        + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
        + "<Concept> a owl:Class ; rdfs:label \"Concept\"@en .\n"
        + "<Child> a owl:Class ; rdfs:label \"Child\"@en ; rdfs:subClassOf <Concept> .\n";
  }

  /** RDF/XML that names its classes with {@code rdf:ID}, as COGAT submission 8 did, and declares no base. */
  private static String cogatLike() {
    return "<?xml version=\"1.0\"?>\n"
        + "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"\n"
        + "         xmlns:rdfs=\"http://www.w3.org/2000/01/rdf-schema#\"\n"
        + "         xmlns:owl=\"http://www.w3.org/2002/07/owl#\">\n"
        + "  <owl:Ontology rdf:about=\"\"/>\n"
        + "  <owl:Class rdf:ID=\"trm_1\"><rdfs:label xml:lang=\"en\">working memory</rdfs:label></owl:Class>\n"
        + "  <owl:Class rdf:ID=\"trm_2\"><rdfs:label xml:lang=\"en\">recall</rdfs:label>\n"
        + "    <rdfs:subClassOf rdf:resource=\"#trm_1\"/></owl:Class>\n"
        + "</rdf:RDF>\n";
  }

  @Test
  void theRetrievalUrlIsTheBaseAndTheDirectoryChangesNothing() throws Exception {
    Path one = write("one/download.ttl", relativeTurtle());
    Path two = write("elsewhere/deeper/download.ttl", relativeTurtle());
    String hash = IngestJob.sha256(one);
    String url = String.format(DOWNLOAD, "REL", 3);
    DocumentBase base = DocumentBase.forSubmission("bioportal", "bioportal", "REL", 3, url, hash);
    assertEquals(new DocumentBase(url, DocumentBase.RETRIEVAL_URL), base);

    Extracted fromOne = extract(one, "REL", "OWL", base);
    Extracted fromTwo = extract(two, "REL", "OWL", base);
    assertEquals(fromOne.concepts(), fromTwo.concepts());
    assertEquals(fromOne.versionId(), fromTwo.versionId());
    assertEquals(List.of("https://data.bioontology.org/ontologies/REL/submissions/3/Child",
        "https://data.bioontology.org/ontologies/REL/submissions/3/Concept"), fromOne.concepts());
    assertEquals(url, fromOne.provenance().path("documentIri").asText());
    assertEquals(DocumentBase.RETRIEVAL_URL, fromOne.provenance().path("basePolicy").asText());
    assertEquals(0, fromOne.provenance().path("fileSchemeConcepts").asLong());
  }

  @Test
  void cogatSubmissionEightIsReadUnderTheRepositoryFileItsIdentifiersWerePublishedUnder() throws Exception {
    Path one = write("a/cogat.owl", cogatLike());
    Path two = write("b/c/cogat.owl", cogatLike());
    String hash = IngestJob.sha256(one);
    DocumentBase base = DocumentBase.forSubmission("bioportal", "bioportal", "COGAT", 8,
        String.format(DOWNLOAD, "COGAT", 8), hash);
    assertEquals(new DocumentBase("file:/srv/ncbo/repository/COGAT/8/cogat.owl", DocumentBase.SOURCE_OVERRIDE), base);

    Extracted fromOne = extract(one, "COGAT", "OWL", base);
    Extracted fromTwo = extract(two, "COGAT", "OWL", base);
    assertEquals(fromOne.versionId(), fromTwo.versionId());
    assertEquals(List.of("file:/srv/ncbo/repository/COGAT/8/cogat.owl#trm_1",
        "file:/srv/ncbo/repository/COGAT/8/cogat.owl#trm_2"), fromOne.concepts());
    assertEquals(DocumentBase.SOURCE_OVERRIDE, fromOne.provenance().path("basePolicy").asText());

    // Only that submission: another one, or another distributor, takes the default.
    assertEquals(DocumentBase.RETRIEVAL_URL, DocumentBase.forSubmission("bioportal", "bioportal", "COGAT", 9,
        String.format(DOWNLOAD, "COGAT", 9), hash).policy());
    assertEquals(DocumentBase.RETRIEVAL_URL, DocumentBase.forSubmission("other", "other", "COGAT", 8,
        "https://example.org/cogat.owl", hash).policy());
    Extracted byDefault = extract(one, "COGAT", "OWL", DocumentBase.forSubmission("bioportal", "bioportal",
        "COGAT", 9, String.format(DOWNLOAD, "COGAT", 9), hash));
    assertEquals(0, byDefault.provenance().path("fileSchemeConcepts").asLong());
  }

  @Test
  void aFileIriThePublisherWroteInFullIsKeptUnderEveryBase() throws Exception {
    // CARRE and ALLERGYDETECTOR publish their classes under file: IRIs of their own; those are identifiers, not
    // locations, and stay as written.
    String carre = "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
        + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
        + "<file:/home/carre/carre.owl#Risk> a owl:Class ; rdfs:label \"Risk\"@en .\n";
    Path file = write("carre/carre.ttl", carre);
    String hash = IngestJob.sha256(file);
    for (DocumentBase base : List.of(
        DocumentBase.forSubmission("bioportal", "bioportal", "CARRE", 2, String.format(DOWNLOAD, "CARRE", 2), hash),
        DocumentBase.deterministic("bioportal", "CARRE", hash))) {
      Extracted extracted = extract(file, "CARRE", "OWL", base);
      assertEquals(List.of("file:/home/carre/carre.owl#Risk"), extracted.concepts(), base.policy());
      assertEquals(1, extracted.provenance().path("fileSchemeConcepts").asLong());
    }
  }

  @Test
  void aSubmissionWithNoUrlIsReadUnderAHierarchicalBaseOfItsSourceAndBytes() throws Exception {
    Path one = write("x/local.ttl", relativeTurtle());
    Path two = write("y/local.ttl", relativeTurtle());
    String hash = IngestJob.sha256(one);
    for (String url : new String[] {null, "", "file:/tmp/local.ttl"}) {
      assertEquals(DocumentBase.deterministic("bioportal", "LOCAL", hash),
          DocumentBase.forSubmission("bioportal", "bioportal", "LOCAL", 1, url, hash), String.valueOf(url));
    }
    DocumentBase base = DocumentBase.deterministic("bioportal", "LOCAL", hash);
    assertEquals("cedar-ingest:/bioportal/LOCAL/" + hash, base.documentIri());
    Extracted fromOne = extract(one, "LOCAL", "OWL", base);
    assertEquals(fromOne.versionId(), extract(two, "LOCAL", "OWL", base).versionId());
    assertEquals(List.of("cedar-ingest:/bioportal/LOCAL/Child", "cedar-ingest:/bioportal/LOCAL/Concept"),
        fromOne.concepts());
    assertEquals("cedar-ingest:/bioportal/A%20B%2F%C3%A7/h",
        DocumentBase.deterministic("BioPortal", "A B/\u00e7", "h").documentIri());
  }

  @Test
  void aReplayReadsUnderTheRecordedBaseThenTheLegacyFileThenTheDeterministicBase() throws Exception {
    String hash = "f".repeat(64);
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      assertEquals(DocumentBase.deterministic("bioportal", "R", hash),
          DocumentBase.forReplay(store, "bioportal", "R", hash), "no relative IRI was resolved");

      store.addConcept("file:/Users/someone/Downloads/r.owl#A", "A");
      store.materialize();
      assertEquals(new DocumentBase("file:/Users/someone/Downloads/r.owl", DocumentBase.LEGACY_FILE),
          DocumentBase.forReplay(store, "bioportal", "R", hash), "the directory the legacy extraction read");

      store.setMeta(ExtractionProvenance.META_KEY, "{\"documentIri\":\"https://example.org/r.owl\"}");
      assertEquals(new DocumentBase("https://example.org/r.owl", DocumentBase.RECORDED),
          DocumentBase.forReplay(store, "bioportal", "R", hash));
      assertTrue(DocumentBase.recordedDocumentIri(store).startsWith("https:"));
    }
  }
}
