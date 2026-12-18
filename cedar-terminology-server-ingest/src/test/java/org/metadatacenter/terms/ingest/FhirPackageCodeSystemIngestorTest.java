package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.codesystem.CodeSystemRegistry;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class FhirPackageCodeSystemIngestorTest {

  @Test
  void extractsHierarchyNotationsDesignationsDefinitionsAndObsoleteFlags(@TempDir Path dir) throws Exception {
    String json = """
        {
          "resourceType": "CodeSystem",
          "id": "demo-cs",
          "url": "http://hl7.org/fhir/demo-cs",
          "version": "4.0.1",
          "title": "Demo CodeSystem",
          "date": "2019-11-01T09:29:23+11:00",
          "content": "complete",
          "concept": [
            {
              "code": "parent",
              "display": "Parent Concept",
              "definition": "Top-level grouping.",
              "designation": [
                { "language": "fr", "use": { "code": "display" }, "value": "Concept Parent" },
                { "language": "en", "value": "Root Group" }
              ],
              "concept": [
                {
                  "code": "child/1",
                  "display": "Child One"
                },
                {
                  "code": "old-child",
                  "display": "Retired Child",
                  "property": [
                    { "code": "status", "valueCode": "retired" },
                    { "code": "replacedBy", "valueCode": "child/1" }
                  ]
                }
              ]
            }
          ]
        }
        """;

    Path snapPath = dir.resolve("demo.sqlite");
    try (SnapshotStore store = SnapshotStore.openFile(snapPath.toString())) {
      store.initSchema();
      var extracted = FhirCodeSystemExtractor.extract(json.getBytes(StandardCharsets.UTF_8), store, false).orElseThrow();
      assertEquals("fhir-demo-cs", extracted.slug());
      assertEquals("http://hl7.org/fhir/demo-cs", extracted.canonicalUrl());
      assertEquals("4.0.1", extracted.declaredVersion());
      assertEquals("2019-11-01", extracted.releasedAt());
      assertEquals("subsumption", extracted.hierarchyStatus());
      assertEquals(3, extracted.conceptCount());
      assertEquals(2, extracted.edgeCount());

      String childIri = "http://hl7.org/fhir/demo-cs#child%2F1";
      assertTrue(store.contains(childIri));
      assertEquals(List.of("http://hl7.org/fhir/demo-cs#parent"), store.parents(childIri));
      assertEquals(1, store.findByNotation("child/1").size());
      assertEquals(childIri, store.findByNotation("child/1").get(0).iri());

      String oldIri = "http://hl7.org/fhir/demo-cs#old-child";
      var oldMeta = store.conceptMeta(oldIri).orElseThrow();
      assertTrue(oldMeta.obsolete());
      assertEquals(childIri, oldMeta.replacedBy());

      assertEquals(1, store.definitions("http://hl7.org/fhir/demo-cs#parent").size());
      assertEquals(2, store.labels("http://hl7.org/fhir/demo-cs#parent").size());
    }
  }

  @Test
  void skipsNonCompleteContentModesUnlessExamplesEnabled(@TempDir Path dir) throws Exception {
    for (String mode : List.of("not-present", "supplement", "fragment")) {
      String json = "{\"resourceType\":\"CodeSystem\",\"url\":\"http://hl7.org/fhir/skip\",\"content\":\"" + mode + "\"}";
      try (SnapshotStore store = SnapshotStore.openInMemory()) {
        store.initSchema();
        assertTrue(FhirCodeSystemExtractor.extract(json.getBytes(StandardCharsets.UTF_8), store, true).isEmpty(),
            "should skip content=" + mode);
      }
    }
    String example = "{\"resourceType\":\"CodeSystem\",\"url\":\"http://hl7.org/fhir/ex\",\"content\":\"example\","
        + "\"concept\":[{\"code\":\"a\",\"display\":\"A\"}]}";
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      assertTrue(FhirCodeSystemExtractor.extract(example.getBytes(StandardCharsets.UTF_8), store, false).isEmpty());
      assertTrue(FhirCodeSystemExtractor.extract(example.getBytes(StandardCharsets.UTF_8), store, true).isPresent());
    }
  }

  @Test
  void ingestsSyntheticTgzPackageResolvesInlinePipeVersionsAndExcludesFhirFromDefaultCorpusSearch(@TempDir Path dir)
      throws Exception {
    Map<String, String> files = new LinkedHashMap<>();
    files.put("package/package.json", "{\"name\":\"hl7.fhir.test.core\",\"version\":\"4.0.1\"}");
    files.put("package/CodeSystem-v2-2.1-0006.json", """
        {
          "resourceType": "CodeSystem",
          "id": "v2-2.1-0006",
          "url": "http://terminology.hl7.org/CodeSystem/v2-0006|2.1",
          "version": "0006",
          "title": "Religion",
          "content": "complete",
          "concept": [
            { "code": "B", "display": "Baptist" },
            { "code": "C", "display": "Catholic" }
          ]
        }""");
    files.put("package/CodeSystem-v2-2.4-0006.json", """
        {
          "resourceType": "CodeSystem",
          "id": "v2-2.4-0006",
          "url": "http://terminology.hl7.org/CodeSystem/v2-0006|2.4",
          "version": "0006",
          "title": "Religion",
          "content": "complete",
          "concept": [
            { "code": "B", "display": "Baptist" },
            { "code": "C", "display": "Catholic" },
            { "code": "J", "display": "Judaism" }
          ]
        }""");
    files.put("package/CodeSystem-dicom-dcim.json", """
        {
          "resourceType": "CodeSystem",
          "id": "dicom-dcim",
          "url": "http://dicom.nema.org/resources/ontology/DCM",
          "version": "2023.1",
          "title": "DICOM Controlled Terminology",
          "content": "complete",
          "concept": [
            { "code": "110150", "display": "Application Activity" }
          ]
        }""");
    files.put("package/CodeSystem-not-present.json", """
        {
          "resourceType": "CodeSystem",
          "id": "snomed-stub",
          "url": "http://snomed.info/sct",
          "content": "not-present"
        }""");

    Path tgz = dir.resolve("test-fhir.tgz");
    writeTgz(tgz, files);

    Path catalogPath = dir.resolve("catalog.sqlite");
    Path snapDir = dir.resolve("snapshots");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString());
         SearchIndexStore index = SearchIndexStore.openInMemory()) {
      catalog.initSchema();
      index.initSchema();

      // Pre-seed bioportal:DCM with the exact same ontology IRI to verify cross-authority coexistence!
      Path bpDcm = dir.resolve("bp_dcm.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(bpDcm.toString())) {
        s.initSchema();
        s.addConcept("http://dicom.nema.org/resources/ontology/DCM/110150", "BioPortal Application Activity");
        s.materialize();
      }
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "DCM", "BioPortal DICOM", null, "OWL"));
      catalog.setOntologyIri("bioportal", "DCM", "http://dicom.nema.org/resources/ontology/DCM", null);
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("bp-dcm-v1", "DCM", "2024", "2024-01-01",
          "2024-01-02T00:00:00Z", "OWL", "flat", 1, 0, bpDcm.toString(), "f-bp", "open", "bioportal"));
      catalog.setTag("bioportal", "DCM", CatalogStore.TAG_LATEST, "bp-dcm-v1");

      FhirPackageCodeSystemIngestor ingestor = new FhirPackageCodeSystemIngestor(catalog, snapDir, false, true);
      var report = ingestor.ingestPackage(tgz);
      assertEquals("hl7.fhir.test.core", report.packageName());
      assertEquals("4.0.1", report.packageVersion());
      assertEquals(4, report.scannedCodeSystems());
      assertEquals(3, report.ingested());
      assertEquals(0, report.reused());
      assertEquals(1, report.skipped());
      assertEquals(0, report.failed());

      // Re-ingesting the same package is idempotent (reuses snapshots)
      var second = ingestor.ingestPackage(tgz);
      assertEquals(0, second.ingested());
      assertEquals(3, second.reused());

      // Both bioportal:DCM and fhir:ext-dicom.nema.org-resources-ontology-dcm coexist under shared IRI
      var shared = catalog.listSourcesByIri("http://dicom.nema.org/resources/ontology/DCM");
      assertEquals(2, shared.size());
      assertTrue(shared.stream().anyMatch(o -> "bioportal".equals(o.sourceSystem()) && "DCM".equals(o.acronym())));
      assertTrue(shared.stream().anyMatch(o -> "fhir".equals(o.sourceSystem())));

      // CodeSystemRegistry resolves both inline v2-0006|2.1 and v2-0006|2.4 to distinct content hashes!
      try (CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("DCM", "fhir:*"))) {
        CodeSystemRegistry registry = CodeSystemRegistry.withProvider(provider);

        var r21 = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            "http://terminology.hl7.org/CodeSystem/v2-0006|2.1", null, "B"));
        var r24 = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            "http://terminology.hl7.org/CodeSystem/v2-0006|2.4", null, "J"));
        assertEquals("resolved", r21.status());
        assertEquals("resolved", r24.status());
        assertNotEquals(r21.version().id(), r24.version().id());
        assertEquals("Baptist", r21.termLabel());
        assertEquals("Judaism", r24.termLabel());
        assertEquals(Boolean.TRUE, r21.termVerified());
        assertEquals(Boolean.TRUE, r24.termVerified());

        // Round-trip back to FHIR
        var back = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
            "fhir", "tho-v2-0006", null, r24.version().id(), r24.termIri()));
        assertEquals("http://terminology.hl7.org/CodeSystem/v2-0006", back.canonicalSystem());
        assertEquals("2.4", back.version());
        assertEquals("J", back.code());
        assertEquals("Judaism", back.display());

        // Index both bioportal:DCM and fhir:tho-v2-0006 -> unscoped corpus search excludes fhir:*
        SearchIndexJob indexJob = new SearchIndexJob(catalog, index);
        indexJob.indexOntology(SourceKey.bioPortal("DCM"), true, 0);
        indexJob.indexOntology(SourceKey.of("fhir", "tho-v2-0006"), true, 0);

        VersionAwareSearchService search = new VersionAwareSearchService(provider, index);
        SearchResponse unscoped = search.search(new SearchRequest("Baptist", List.of("class"), List.of(), null, false, null, null, null));
        assertEquals(0, unscoped.results().get("class").totalCount());

        SearchResponse scoped = search.search(new SearchRequest("Baptist", List.of("class"),
            List.of(new SearchRequest.SourceSelector("fhir", "tho-v2-0006", null)), null, false, null, null, null));
        assertEquals(1, scoped.results().get("class").totalCount());
        assertEquals("fhir", scoped.sources().get(0).sourceSystem());
      }
    }
  }

  /** Writes a standard POSIX ustar .tgz archive in memory for testing. */
  private static void writeTgz(Path dest, Map<String, String> entries) throws IOException {
    ByteArrayOutputStream tar = new ByteArrayOutputStream();
    for (Map.Entry<String, String> entry : entries.entrySet()) {
      byte[] nameBytes = entry.getKey().getBytes(StandardCharsets.UTF_8);
      byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
      byte[] header = new byte[512];
      System.arraycopy(nameBytes, 0, header, 0, Math.min(nameBytes.length, 100));
      writeOctal(header, 100, 8, 0644);
      writeOctal(header, 108, 8, 0);
      writeOctal(header, 116, 8, 0);
      writeOctal(header, 124, 12, content.length);
      writeOctal(header, 136, 12, 0);
      for (int i = 148; i < 156; i++) header[i] = ' ';
      header[156] = '0';
      System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 6);
      System.arraycopy("00".getBytes(StandardCharsets.US_ASCII), 0, header, 263, 2);
      long sum = 0;
      for (byte b : header) sum += (b & 0xff);
      writeOctal(header, 148, 8, sum);
      tar.write(header);
      tar.write(content);
      int pad = (512 - (content.length % 512)) % 512;
      if (pad > 0) tar.write(new byte[pad]);
    }
    tar.write(new byte[1024]); // two zero blocks end-of-archive
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(dest))) {
      out.write(tar.toByteArray());
    }
  }

  private static void writeOctal(byte[] buf, int offset, int length, long value) {
    String octal = Long.toOctalString(value);
    int digits = length - 1;
    int start = offset + digits - octal.length();
    for (int i = offset; i < start; i++) buf[i] = '0';
    for (int i = 0; i < octal.length(); i++) buf[start + i] = (byte) octal.charAt(i);
    buf[offset + digits] = 0;
  }
}
