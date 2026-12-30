package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NeutralVocabularyExtractorTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path dir;

  private ObjectNode subsumptionDoc() {
    String base = "https://example.org/vocabs/taxonomy";
    ObjectNode doc = JSON.createObjectNode()
        .put("format", NeutralVocabularyFormat.FORMAT)
        .put("schemaVersion", NeutralVocabularyFormat.SCHEMA_VERSION)
        .put("sourceSystem", "external")
        .put("backend", "external-adapter")
        .put("acronym", "EX-TAX")
        .put("ontologyIri", base)
        .put("title", "Example Taxonomy")
        .put("version", "2.1.0")
        .put("releasedAt", "2026-05-01")
        .put("relationType", NeutralVocabularyFormat.RELATION_SUBSUMPTION)
        .put("hashAllNames", false)
        .put("codeCaseSensitive", true)
        .put("viewingRestriction", "public")
        .put("license", "CC0-1.0");

    ObjectNode pres = doc.putObject("presentation")
        .put("sourceSystem", "external")
        .put("authorityLabel", "Example Authority");
    pres.putObject("links").putObject("class").put("landingPage", "{termIriRaw}").putNull("icon");

    ObjectNode prov = doc.putObject("provenance")
        .put("adapter", "example-adapter")
        .put("adapterVersion", "1.0.0")
        .put("retrievedAt", "2026-12-30T17:00:00Z")
        .put("sourceUrl", base + "/download")
        .put("rawArchiveSha256", "a".repeat(64))
        .put("upstreamFormat", "EXAMPLE-V1");
    prov.putObject("metadata").put("profile", "standard");

    ArrayNode classes = doc.putArray("classes");
    ObjectNode root = classes.addObject()
        .put("iri", base + "#Entity")
        .put("prefLabel", "Entity");
    root.putArray("definitions").addObject().put("value", "Top-level entity").put("lang", "en");
    root.putArray("notations").addObject().put("value", "E001");

    ObjectNode child = classes.addObject()
        .put("iri", base + "#Organism")
        .put("prefLabel", "Organism");
    child.putArray("labels").addObject().put("value", "Organisme").put("lang", "fr");
    child.putArray("synonyms").addObject().put("value", "Living thing").put("lang", "en");
    child.putArray("notations").addObject().put("value", "E002");

    ObjectNode obsolete = classes.addObject()
        .put("iri", base + "#LegacyOrganism")
        .put("prefLabel", "Legacy Organism")
        .put("obsolete", true)
        .put("replacedBy", base + "#Organism");
    obsolete.putArray("notations").addObject().put("value", "E000");

    ArrayNode edges = doc.putArray("edges");
    edges.addObject()
        .put("child", base + "#Organism")
        .put("parent", base + "#Entity");
    edges.addObject()
        .put("child", base + "#LegacyOrganism")
        .put("parent", base + "#Entity");

    doc.putArray("roots").add(base + "#Entity");
    return doc;
  }

  private ObjectNode membershipDoc() {
    String base = "https://example.org/vocabs/lists";
    ObjectNode doc = JSON.createObjectNode()
        .put("format", NeutralVocabularyFormat.FORMAT)
        .put("schemaVersion", NeutralVocabularyFormat.SCHEMA_VERSION)
        .put("sourceSystem", "catalogx")
        .put("backend", "catalogx-adapter")
        .put("acronym", "CATX-LISTS")
        .put("ontologyIri", base)
        .put("title", "Example Enumerated Lists")
        .put("relationType", NeutralVocabularyFormat.RELATION_MEMBERSHIP)
        .put("hashAllNames", true);

    ArrayNode classes = doc.putArray("classes");
    classes.addObject().put("iri", base + "/list-a").put("prefLabel", "List A");
    classes.addObject().put("iri", base + "/list-b").put("prefLabel", "List B");
    ObjectNode m1 = classes.addObject().put("iri", base + "/item-1").put("prefLabel", "Item One");
    m1.putArray("synonyms").addObject().put("value", "Alpha Item");
    m1.putArray("notations").addObject().put("value", "IT-1");
    ObjectNode m2 = classes.addObject().put("iri", base + "/item-2").put("prefLabel", "Item Two");
    m2.putArray("synonyms").addObject().put("value", "Beta Item");

    ArrayNode edges = doc.putArray("edges");
    edges.addObject().put("child", base + "/item-1").put("parent", base + "/list-a")
        .put("relationType", NeutralVocabularyFormat.RELATION_MEMBERSHIP);
    edges.addObject().put("child", base + "/item-1").put("parent", base + "/list-b")
        .put("relationType", NeutralVocabularyFormat.RELATION_MEMBERSHIP);
    edges.addObject().put("child", base + "/item-2").put("parent", base + "/list-b")
        .put("relationType", NeutralVocabularyFormat.RELATION_MEMBERSHIP);

    return doc;
  }

  @Test
  void extractsSubsumptionVocabularyWithLabelsDefinitionsNotationsObsoleteAndProvenance() throws Exception {
    Path file = dir.resolve("subsumption.json");
    JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), subsumptionDoc());

    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      store.selectContentFormat(SnapshotStore.CURRENT_CONTENT_FORMAT);
      NeutralVocabularyExtractor.ExtractionResult res = NeutralVocabularyExtractor.extract(file, store);

      assertEquals(3, res.counts().classCount());
      assertEquals(2, res.counts().edgeCount());
      assertEquals(NeutralVocabularyFormat.RELATION_SUBSUMPTION, res.relationType());
      assertEquals("https://example.org/vocabs/taxonomy", res.ontologyIri());
      assertEquals("Example Taxonomy", res.title());
      assertEquals("2.1.0", res.version());

      String base = "https://example.org/vocabs/taxonomy";
      assertEquals(List.of(base + "#Entity"), store.roots());
      assertTrue(store.subsumes(base + "#Entity", base + "#Organism"));
      assertEquals("Organisme", store.labelInLang(base + "#Organism", "fr").orElseThrow());
      assertEquals(List.of("Living thing"), store.synonyms(base + "#Organism"));
      assertEquals(1, store.definitions(base + "#Entity").size());
      assertEquals("Top-level entity", store.definitions(base + "#Entity").get(0).value());
      assertEquals(List.of(base + "#Organism"),
          store.findByNotation("E002").stream().map(SnapshotStore.Concept::iri).toList());
      assertEquals(Boolean.TRUE, store.codeCaseSensitive());
      assertTrue(store.notationsCaptured());

      SnapshotStore.ConceptState legacy = store.allConceptStates().stream()
          .filter(c -> c.iri().equals(base + "#LegacyOrganism")).findFirst().orElseThrow();
      assertTrue(legacy.obsolete());
      assertEquals(base + "#Organism", legacy.replacedBy());

      assertEquals(NeutralVocabularyFormat.RELATION_SUBSUMPTION,
          store.getMeta(NeutralVocabularyFormat.META_RELATION_TYPE).orElseThrow());
      assertEquals("https://example.org/vocabs/taxonomy", store.getMeta("ontology_iri").orElseThrow());
      assertEquals("Example Taxonomy", store.getMeta("ontology_title").orElseThrow());

      JsonNode prov = JSON.readTree(store.getMeta(ExtractionProvenance.META_KEY).orElseThrow());
      assertEquals("NeutralVocabularyExtractor", prov.path("extractor").path("name").asText());
      assertEquals(NeutralVocabularyFormat.FORMAT, prov.path("extractor").path("vocabularyFormat").asText());
      assertEquals(1, prov.path("extractor").path("schemaVersion").asInt());
      assertEquals("example-adapter", prov.path("sourceProvenance").path("adapter").asText());
      assertEquals("a".repeat(64), prov.path("sourceProvenance").path("rawArchiveSha256").asText());

      SourcePresentation presentation = JSON.readValue(
          store.getMeta(SourcePresentation.META_KEY).orElseThrow(), SourcePresentation.class);
      assertEquals("external", presentation.sourceSystem());
      assertEquals("Example Authority", presentation.authorityLabel());
    }
  }

  @Test
  void extractsMembershipVocabularyAndHashesAllNamesDeterministically() throws Exception {
    Path file1 = dir.resolve("membership-1.json");
    Path file2 = dir.resolve("membership-2.json");
    ObjectNode doc1 = membershipDoc();
    ObjectNode doc2 = membershipDoc();
    // Changing provenance retrievedAt must NOT change the deterministic version_id.
    doc1.putObject("provenance").put("retrievedAt", "2026-01-01T00:00:00Z");
    doc2.putObject("provenance").put("retrievedAt", "2026-12-30T12:00:00Z");
    JSON.writeValue(file1.toFile(), doc1);
    JSON.writeValue(file2.toFile(), doc2);

    String hash1;
    String hash2;
    try (SnapshotStore s1 = SnapshotStore.openInMemory()) {
      s1.initSchema();
      s1.selectContentFormat(SnapshotStore.CURRENT_CONTENT_FORMAT);
      NeutralVocabularyExtractor.ExtractionResult r1 = NeutralVocabularyExtractor.extract(file1, s1);
      assertEquals(4, r1.counts().classCount());
      assertEquals(3, r1.counts().edgeCount());
      assertEquals(NeutralVocabularyFormat.RELATION_MEMBERSHIP, r1.relationType());
      assertEquals("true", s1.getMeta(SnapshotStore.HASH_ALL_NAMES).orElse(null));
      String base = "https://example.org/vocabs/lists";
      assertEquals(List.of(base + "/item-1"),
          s1.searchByLabelUnderRoot(base + "/list-a", "Alpha Item", false, 0, 10)
              .stream().map(SnapshotStore.Concept::iri).toList());
      assertEquals("skos:member", s1.allEdgesWithPredicates().get(0)[2]);
      hash1 = s1.normalizedContentHash(true);
    }
    try (SnapshotStore s2 = SnapshotStore.openInMemory()) {
      s2.initSchema();
      s2.selectContentFormat(SnapshotStore.CURRENT_CONTENT_FORMAT);
      NeutralVocabularyExtractor.extract(file2, s2);
      hash2 = s2.normalizedContentHash(true);
    }
    assertEquals(hash1, hash2, "provenance timestamp must not alter content-hash version_id");

    // Changing a synonym when hashAllNames=true MUST produce a new version_id.
    ObjectNode doc3 = membershipDoc();
    ((ObjectNode) doc3.path("classes").get(2).path("synonyms").get(0)).put("value", "Renamed Alias");
    Path file3 = dir.resolve("membership-3.json");
    JSON.writeValue(file3.toFile(), doc3);
    try (SnapshotStore s3 = SnapshotStore.openInMemory()) {
      s3.initSchema();
      s3.selectContentFormat(SnapshotStore.CURRENT_CONTENT_FORMAT);
      NeutralVocabularyExtractor.extract(file3, s3);
      assertNotEquals(hash1, s3.normalizedContentHash(true));
    }
  }

  @Test
  void rejectsInvalidSchemasWithClearDiagnostics() throws Exception {
    // Wrong format
    ObjectNode badFormat = subsumptionDoc().put("format", "OTHER-JSON");
    assertInvalid(badFormat, "format");

    // Unsupported schemaVersion
    ObjectNode badVersion = subsumptionDoc().put("schemaVersion", 2);
    assertInvalid(badVersion, "schemaVersion");

    // Invalid ontologyIri
    ObjectNode badIri = subsumptionDoc().put("ontologyIri", "not-an-iri");
    assertInvalid(badIri, "ontologyIri");

    // Invalid relationType
    ObjectNode badRel = subsumptionDoc().put("relationType", "partonomy");
    assertInvalid(badRel, "relationType");

    // Empty classes
    ObjectNode emptyClasses = subsumptionDoc();
    emptyClasses.putArray("classes");
    assertInvalid(emptyClasses, "classes");

    // Duplicate class IRI
    ObjectNode dupClass = subsumptionDoc();
    ((ArrayNode) dupClass.get("classes")).addObject()
        .put("iri", "https://example.org/vocabs/taxonomy#Entity")
        .put("prefLabel", "Duplicate");
    assertInvalid(dupClass, "duplicates");

    // Edge referencing unknown concept
    ObjectNode danglingEdge = subsumptionDoc();
    ((ArrayNode) danglingEdge.get("edges")).addObject()
        .put("child", "https://example.org/vocabs/taxonomy#Missing")
        .put("parent", "https://example.org/vocabs/taxonomy#Entity");
    assertInvalid(danglingEdge, "unknown class IRI");

    // Self-loop edge
    ObjectNode selfLoop = subsumptionDoc();
    ((ArrayNode) selfLoop.get("edges")).addObject()
        .put("child", "https://example.org/vocabs/taxonomy#Entity")
        .put("parent", "https://example.org/vocabs/taxonomy#Entity");
    assertInvalid(selfLoop, "self-loop");

    // Unknown root IRI
    ObjectNode badRoot = subsumptionDoc();
    ((ArrayNode) badRoot.get("roots")).add("https://example.org/vocabs/taxonomy#DoesNotExist");
    assertInvalid(badRoot, "unknown class IRI");

    // Invalid JSON file
    Path corrupt = dir.resolve("corrupt.json");
    Files.writeString(corrupt, "{not json");
    assertThrows(IOException.class, () -> NeutralVocabularyFormat.readAndValidate(corrupt));
  }

  private void assertInvalid(ObjectNode doc, String expectedSnippet) throws Exception {
    Path file = dir.resolve("invalid-" + Math.abs(doc.hashCode()) + ".json");
    JSON.writeValue(file.toFile(), doc);
    IOException error = assertThrows(IOException.class, () -> NeutralVocabularyFormat.readAndValidate(file));
    assertTrue(error.getMessage().contains(expectedSnippet),
        "Expected '" + expectedSnippet + "' in: " + error.getMessage());
  }
}
