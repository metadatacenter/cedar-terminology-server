package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class IngestJobNeutralFileTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path dir;

  private Path writeNeutralFile(String fileName, String sourceSystem, String acronym, String relationType,
                                boolean hashAllNames, String viewingRestriction) throws Exception {
    String base = "https://example.org/neutral/" + acronym.toLowerCase();
    ObjectNode doc = JSON.createObjectNode()
        .put("format", NeutralVocabularyFormat.FORMAT)
        .put("schemaVersion", NeutralVocabularyFormat.SCHEMA_VERSION)
        .put("sourceSystem", sourceSystem)
        .put("backend", sourceSystem + "-adapter")
        .put("acronym", acronym)
        .put("ontologyIri", base)
        .put("title", "Title for " + acronym)
        .put("version", "1.0.0")
        .put("releasedAt", "2026-06-15")
        .put("relationType", relationType)
        .put("hashAllNames", hashAllNames)
        .put("codeCaseSensitive", true)
        .put("viewingRestriction", viewingRestriction)
        .put("license", "CC0-1.0");

    ObjectNode pres = doc.putObject("presentation")
        .put("sourceSystem", sourceSystem)
        .put("authorityLabel", sourceSystem.toUpperCase());
    pres.putObject("links").putObject("class").put("landingPage", "{termIriRaw}").putNull("icon");

    doc.putObject("provenance")
        .put("adapter", "test-adapter")
        .put("adapterVersion", "0.1.0")
        .put("retrievedAt", "2026-12-30T17:00:00Z");

    ArrayNode classes = doc.putArray("classes");
    ObjectNode root = classes.addObject().put("iri", base + "#Root").put("prefLabel", "Root");
    root.putArray("notations").addObject().put("value", "R0");
    ObjectNode leaf = classes.addObject().put("iri", base + "#Leaf").put("prefLabel", "Leaf");
    leaf.putArray("synonyms").addObject().put("value", "Leaf Alias");
    leaf.putArray("notations").addObject().put("value", "L1");

    doc.putArray("edges").addObject()
        .put("child", base + "#Leaf")
        .put("parent", base + "#Root")
        .put("relationType", relationType);

    Path file = dir.resolve(fileName);
    JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), doc);
    return file;
  }

  @Test
  void ingestsSubsumptionAndMembershipFilesViaMainCliWithAndWithoutSourceSystemOverride() throws Exception {
    Path subFile = writeNeutralFile("sub.json", "extsys", "SUB-VOCAB",
        NeutralVocabularyFormat.RELATION_SUBSUMPTION, false, "public");
    Path memFile = writeNeutralFile("mem.json", "listsys", "MEM-VOCAB",
        NeutralVocabularyFormat.RELATION_MEMBERSHIP, true, "public");

    Path catalogPath = dir.resolve("catalog.sqlite");
    Path snapshotDir = dir.resolve("snapshots");

    // Ingest subsumption file without trailing acronym (derived from file)
    IngestJob.main(new String[]{
        catalogPath.toString(),
        snapshotDir.toString(),
        "--source", "neutral-file", subFile.toString()
    });

    // Ingest membership file with --source-system override and explicit acronym
    IngestJob.main(new String[]{
        catalogPath.toString(),
        snapshotDir.toString(),
        "--source", "neutral-file", memFile.toString(),
        "--source-system", "customsys",
        "MEM-VOCAB"
    });

    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString())) {
      var subSnap = catalog.resolveLatest("extsys", "SUB-VOCAB").orElseThrow();
      assertEquals(NeutralVocabularyFormat.FORMAT, subSnap.format());
      assertEquals(NeutralVocabularyFormat.RELATION_SUBSUMPTION, subSnap.hierarchyStatus());
      assertEquals("1.0.0", subSnap.declaredVersion());
      assertEquals("2026-06-15", subSnap.releasedAt());
      assertEquals(2, subSnap.classCount());
      assertEquals(1, subSnap.edgeCount());
      assertEquals("https://example.org/neutral/sub-vocab",
          catalog.ontologyIri("extsys", "SUB-VOCAB").orElseThrow());
      assertEquals("Title for SUB-VOCAB", catalog.ontologyName("extsys", "SUB-VOCAB"));
      assertEquals("extsys-adapter",
          catalog.snapshotProvenance(subSnap.versionId(), "extsys", "SUB-VOCAB").orElseThrow().backend());

      var memSnap = catalog.resolveLatest("customsys", "MEM-VOCAB").orElseThrow();
      assertTrue(catalog.resolveLatest("listsys", "MEM-VOCAB").isEmpty());
      assertEquals(NeutralVocabularyFormat.FORMAT, memSnap.format());
      assertEquals(NeutralVocabularyFormat.RELATION_MEMBERSHIP, memSnap.hierarchyStatus());
      assertEquals(2, memSnap.classCount());
      assertEquals(1, memSnap.edgeCount());

      try (SnapshotStore memStore = SnapshotStore.openForRead(memSnap.requireFilePath())) {
        assertEquals(memSnap.versionId(), memStore.normalizedContentHash(true));
        assertEquals("true", memStore.getMeta(SnapshotStore.HASH_ALL_NAMES).orElse(null));
        assertEquals(Boolean.TRUE, memStore.codeCaseSensitive());
        SourcePresentation pres = JSON.readValue(
            memStore.getMeta(SourcePresentation.META_KEY).orElseThrow(), SourcePresentation.class);
        assertEquals("customsys", pres.sourceSystem());
      }

      // Store integrity check must pass cleanly on neutral snapshots.
      IngestJob.VerifySummary verify = new IngestJob(null).verifyStore(catalog, snapshotDir, true);
      assertTrue(verify.clean(), verify.toString());
      assertEquals(2, verify.ok());
    }
  }

  @Test
  void refusesNonPublicNeutralFileViaLicensingGuard() throws Exception {
    Path restricted = writeNeutralFile("restricted.json", "extsys", "LIC-VOCAB",
        NeutralVocabularyFormat.RELATION_SUBSUMPTION, false, "licensed");

    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      NeutralVocabularySource source = new NeutralVocabularySource(restricted);
      IOException error = assertThrows(IOException.class, () ->
          new IngestJob(source).ingestLatest(catalog, source.acronym(), dir.resolve("snaps-lic")));
      assertTrue(error.getMessage().contains("restricted"), error.getMessage());
      assertTrue(catalog.listOntologies().isEmpty());
    }
  }

  @Test
  void reIngestingIdenticalNeutralFileReusesExistingVersionIdAndPreservesHistory() throws Exception {
    Path file = writeNeutralFile("idempotent.json", "extsys", "IDEMP",
        NeutralVocabularyFormat.RELATION_SUBSUMPTION, false, "public");
    Path catalogPath = dir.resolve("idemp-catalog.sqlite");
    Path snapshotDir = dir.resolve("idemp-snaps");

    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      NeutralVocabularySource source = new NeutralVocabularySource(file);
      IngestJob job = new IngestJob(source);
      IngestJob.IngestResult first = job.ingestLatest(catalog, source.acronym(), snapshotDir);
      IngestJob.IngestResult second = job.ingestLatest(catalog, source.acronym(), snapshotDir);
      assertEquals(first.versionId(), second.versionId());
      assertEquals(1, catalog.listSnapshots("extsys", "IDEMP").size());
      assertEquals(2, catalog.ingestHistory("extsys", "IDEMP").size());
      assertTrue(Files.isRegularFile(first.snapshotFile()));
    }
  }

  @Test
  void selectSourceRejectsInvalidNeutralFile() throws Exception {
    Path bad = dir.resolve("bad.json");
    Files.writeString(bad, "{\"format\":\"WRONG\"}");
    assertThrows(IllegalArgumentException.class, () ->
        IngestJob.selectSource("neutral-file", null, null, null, null, null, bad.toString(), null));
  }
}
