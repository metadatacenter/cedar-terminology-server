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
  void malformedNonemptyCodeSystemsMustFailInsteadOfBeingSkipped() throws Exception {
    for (String fields : List.of("\"count\":2", "\"concept\":{}", "\"concept\":[{}]")) {
      String json = "{\"resourceType\":\"CodeSystem\",\"url\":\"http://hl7.org/fhir/bad\","
          + "\"content\":\"complete\"," + fields + "}";
      try (SnapshotStore store = SnapshotStore.openInMemory()) {
        store.initSchema();
        assertThrows(IllegalArgumentException.class, () ->
            FhirCodeSystemExtractor.extract(json.getBytes(StandardCharsets.UTF_8), store, false));
      }
    }
  }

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

    files.put("package/CodeSystem-message-events.json", """
        {"resourceType":"CodeSystem","url":"http://hl7.org/fhir/message-events","content":"complete"}
        """);
    files.put("package/CodeSystem-empty.json", """
        {"resourceType":"CodeSystem","url":"http://hl7.org/fhir/empty","content":"complete","concept":[]}
        """);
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
      assertEquals(6, report.scannedCodeSystems());
      assertEquals(3, report.ingested());
      assertEquals(0, report.reused());
      assertEquals(3, report.skipped());
      assertTrue(catalog.resolveLatest("fhir", "fhir-message-events").isEmpty());
      assertTrue(catalog.resolveLatest("fhir", "fhir-empty").isEmpty());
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
        assertNotEquals(java.util.Objects.requireNonNull(r21.version()).id(),
            java.util.Objects.requireNonNull(r24.version()).id());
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
        assertEquals(0, java.util.Objects.requireNonNull(unscoped.results().get("class")).totalCount());

        SearchResponse scoped = search.search(new SearchRequest("Baptist", List.of("class"),
            List.of(new SearchRequest.SourceSelector("fhir", "tho-v2-0006", null)), null, false, null, null, null));
        assertEquals(1, java.util.Objects.requireNonNull(scoped.results().get("class")).totalCount());
        assertEquals("fhir", scoped.sources().get(0).sourceSystem());
      }
    }
  }

  /**
   * Two releases of a CodeSystem can have the same content and differ in definitions, which content identity leaves
   * out. A release already held keeps its file; a file another catalog serves under the same name is never replaced.
   */
  @Test
  void aReleaseWithTheSameContentNeverReplacesAHeldFile(@TempDir Path dir) throws Exception {
    String template = """
        {"resourceType":"CodeSystem","url":"http://example.org/CodeSystem/same","version":"1","content":"complete",
         "concept":[{"code":"a","display":"Alpha","definition":"%s"}]}""";
    Path first = dir.resolve("first.tgz");
    writeTgz(first, Map.of("package/package.json", "{\"name\":\"first\",\"version\":\"1\"}",
        "package/CodeSystem-same.json", template.formatted("The first wording.")));
    Path second = dir.resolve("second.tgz");
    writeTgz(second, Map.of("package/package.json", "{\"name\":\"second\",\"version\":\"1\"}",
        "package/CodeSystem-same.json", template.formatted("The second wording.")));
    Path snapDir = dir.resolve("snapshots");
    try (CatalogStore one = CatalogStore.openFile(dir.resolve("one.sqlite").toString());
         CatalogStore other = CatalogStore.openFile(dir.resolve("other.sqlite").toString())) {
      one.initSchema();
      other.initSchema();
      String slug = new FhirPackageCodeSystemIngestor(one, snapDir, false, true).ingestPackage(first).slugs().get(0);
      var held = one.resolveLatest("fhir", slug).orElseThrow();
      Path heldFile = Path.of(held.requireFilePath());
      byte[] heldBytes = Files.readAllBytes(heldFile);

      // The same catalog sees the release again: it is reused and its file is untouched.
      var again = new FhirPackageCodeSystemIngestor(one, snapDir, false, true).ingestPackage(second);
      assertEquals(1, again.reused());
      assertArrayEquals(heldBytes, Files.readAllBytes(heldFile));

      // Another catalog sharing the directory publishes beside the file, never over it.
      new FhirPackageCodeSystemIngestor(other, snapDir, false, true).ingestPackage(second);
      var beside = other.resolveLatest("fhir", slug).orElseThrow();
      assertEquals(held.versionId(), beside.versionId(), "the definition is outside content identity");
      assertNotEquals(heldFile, Path.of(beside.requireFilePath()));
      assertArrayEquals(heldBytes, Files.readAllBytes(heldFile));
      try (SnapshotStore store = SnapshotStore.openForRead(heldFile.toString())) {
        assertEquals("The first wording.", SnapshotStore.servedDefinition(
            store.definitions("http://example.org/CodeSystem/same#a")));
      }
    }
  }

  @Test
  void ingestsStandaloneExternalCodeSystemsWithCuratedAcronymsAndHierarchy(@TempDir Path dir) throws Exception {
    String ucumJson = """
        {
          "resourceType": "CodeSystem",
          "url": "http://unitsofmeasure.org",
          "version": "2.3",
          "name": "UCUM",
          "title": "Unified Code for Units of Measure",
          "status": "active",
          "content": "complete",
          "caseSensitive": true,
          "concept": [
            {"code": "mg/dL", "display": "milligram per deciliter"},
            {"code": "mm[Hg]", "display": "millimeter of mercury"}
          ]
        }
        """;
    String nuccJson = """
        {
          "resourceType": "CodeSystem",
          "url": "http://nucc.org/provider-taxonomy",
          "version": "26.1",
          "name": "NUCC",
          "title": "NUCC Health Care Provider Taxonomy",
          "status": "active",
          "content": "complete",
          "caseSensitive": true,
          "concept": [
            {
              "code": "122300000X",
              "display": "Dentist",
              "concept": [
                {"code": "1223G0001X", "display": "General Practice Dentistry"}
              ]
            }
          ]
        }
        """;
    String skippedJson = """
        {"resourceType":"CodeSystem","url":"http://example.org/not-present","content":"not-present"}
        """;
    Path ucumFile = dir.resolve("UCUM.json");
    Path nuccFile = dir.resolve("NUCC.json");
    Path skippedFile = dir.resolve("skipped.json");
    Files.writeString(ucumFile, ucumJson);
    Files.writeString(nuccFile, nuccJson);
    Files.writeString(skippedFile, skippedJson);

    Path snapDir = dir.resolve("snapshots");
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      FhirPackageCodeSystemIngestor ingestor = new FhirPackageCodeSystemIngestor(catalog, snapDir, false, true);

      var ucumRep = ingestor.ingestCodeSystemFile(ucumFile, "external", null);
      assertEquals("external", ucumRep.sourceSystem());
      assertEquals("UCUM", ucumRep.acronym());
      assertEquals(2, ucumRep.conceptCount());
      assertEquals(0, ucumRep.edgeCount());
      assertFalse(ucumRep.reused());

      // Re-ingesting is idempotent
      var ucumAgain = ingestor.ingestCodeSystemFile(ucumFile, "external", null);
      assertTrue(ucumAgain.reused());
      assertEquals(ucumRep.versionId(), ucumAgain.versionId());

      var nuccRep = ingestor.ingestCodeSystemFile(nuccFile, "external", null);
      assertEquals("external", nuccRep.sourceSystem());
      assertEquals("NUCC", nuccRep.acronym());
      assertEquals(2, nuccRep.conceptCount());
      assertEquals(1, nuccRep.edgeCount());

      assertThrows(IllegalArgumentException.class,
          () -> ingestor.ingestCodeSystemFile(skippedFile, "external", null));

      try (CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("external:*"))) {
        assertTrue(provider.serves(SourceKey.of("external", "UCUM")));
        assertFalse(provider.servesForCorpusSearch(SourceKey.of("external", "UCUM")));

        CodeSystemRegistry registry = CodeSystemRegistry.withProvider(provider);
        var resolved = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            "http://unitsofmeasure.org", null, "mg/dL"));
        assertEquals("resolved", resolved.status());
        assertEquals("external", resolved.sourceSystem());
        assertEquals("UCUM", resolved.sourceAcronym());
        assertEquals("http://unitsofmeasure.org#mg%2FdL", resolved.termIri());
        assertEquals("milligram per deciliter", resolved.termLabel());
        assertEquals(Boolean.TRUE, resolved.termVerified());

        var roundTrip = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
            "external", "UCUM", null, java.util.Objects.requireNonNull(resolved.version()).id(), resolved.termIri()));
        assertEquals("resolved", roundTrip.status());
        assertEquals("http://unitsofmeasure.org", roundTrip.canonicalSystem());
        assertEquals("mg/dL", roundTrip.code());
        assertEquals("milligram per deciliter", roundTrip.display());

        var nuccResolved = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            "http://nucc.org/provider-taxonomy", null, "122300000X"));
        assertEquals("resolved", nuccResolved.status());
        assertEquals("NUCC", nuccResolved.sourceAcronym());
        assertEquals(Boolean.TRUE, nuccResolved.termVerified());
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

  @Test
  void supportsPaxGnuLongLinkBase256SizesDeprecatedFlagAndIngestJobCli(@TempDir Path dir) throws Exception {
    String paxCs = """
        {
          "resourceType": "CodeSystem",
          "url": "https://example.org/fhir/CodeSystem/pax-demo",
          "version": "1.2.3",
          "name": "PaxDemo",
          "content": "complete",
          "concept": [
            {
              "code": "active-1",
              "display": "Active One"
            },
            {
              "code": "dep-1",
              "display": "Deprecated One",
              "property": [{ "code": "deprecated", "valueBoolean": true }]
            }
          ]
        }""";
    String gnuCs = """
        {
          "resourceType": "CodeSystem",
          "url": "urn:ietf:bcp:13:test-longlink",
          "version": "2.0",
          "content": "complete",
          "concept": [{ "code": "text/plain" }]
        }""";
    String brokenCs = "{ not valid json";

    ByteArrayOutputStream tar = new ByteArrayOutputStream();
    // 1. PAX extended header ('x') specifying long path + base-256 size encoding on the data entry
    String paxPath = "package/CodeSystem-pax-very-long-name-exceeding-normal-limits.json";
    String paxRecord = "path=" + paxPath + "\n";
    String paxLine = (paxRecord.length() + 4) + " " + paxRecord;
    // Exact PAX length prefix (self-inclusive)
    int len = paxRecord.length() + 2;
    while (true) {
      String candidate = len + " " + paxRecord;
      if (candidate.getBytes(StandardCharsets.UTF_8).length == len) {
        paxLine = candidate;
        break;
      }
      len = candidate.getBytes(StandardCharsets.UTF_8).length;
    }
    writeTarEntry(tar, "PaxHeader/p", paxLine.getBytes(StandardCharsets.UTF_8), (byte) 'x', false);
    writeTarEntry(tar, "short-placeholder", paxCs.getBytes(StandardCharsets.UTF_8), (byte) '0', true);

    // 2. GNU LongLink ('L') specifying long path
    String gnuPath = "package/CodeSystem-gnu-longlink-urn.json";
    writeTarEntry(tar, "././@LongLink", (gnuPath + "\0").getBytes(StandardCharsets.UTF_8), (byte) 'L', false);
    writeTarEntry(tar, "truncated", gnuCs.getBytes(StandardCharsets.UTF_8), (byte) '0', false);

    // 3. Broken JSON entry that should increment failed count without aborting the package
    writeTarEntry(tar, "package/CodeSystem-broken.json", brokenCs.getBytes(StandardCharsets.UTF_8), (byte) '0', false);

    tar.write(new byte[1024]);
    Path tgz = dir.resolve("advanced.tgz");
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(tgz))) {
      out.write(tar.toByteArray());
    }

    Path catalogPath = dir.resolve("adv-catalog.sqlite");
    Path snapDir = dir.resolve("adv-snaps");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      var report = new FhirPackageCodeSystemIngestor(catalog, snapDir, false, true).ingestPackage(tgz);
      assertEquals(3, report.scannedCodeSystems());
      assertEquals(2, report.ingested());
      assertEquals(1, report.failed());

      var paxSources = catalog.listSourcesByIri("https://example.org/fhir/CodeSystem/pax-demo");
      assertEquals(1, paxSources.size());
      var paxSnap = catalog.resolveLatest("fhir", paxSources.get(0).acronym()).orElseThrow();
      try (SnapshotStore s = SnapshotStore.openForRead(java.util.Objects.requireNonNull(paxSnap.filePath()))) {
        assertTrue(s.conceptMeta("https://example.org/fhir/CodeSystem/pax-demo#dep-1").orElseThrow().obsolete());
        assertFalse(s.conceptMeta("https://example.org/fhir/CodeSystem/pax-demo#active-1").orElseThrow().obsolete());
      }

      var urnSources = catalog.listSourcesByIri("urn:ietf:bcp:13:test-longlink");
      assertEquals(1, urnSources.size());
      assertTrue(urnSources.get(0).acronym().startsWith("urn-"));
    }

    // Exercise IngestJob.main CLI wiring with positional <catalog> <snapshotsDir> --source fhir-package --package
    Path cliTgz = dir.resolve("cli.tgz");
    writeTgz(cliTgz, Map.of(
        "package/package.json", "{\"name\":\"hl7.fhir.cli.test\",\"version\":\"1.0.0\"}",
        "package/CodeSystem-cli.json", paxCs));
    Path cliCatalog = dir.resolve("cli-catalog.sqlite");
    Path cliSnaps = dir.resolve("cli-snaps");
    IngestJob.main(new String[]{
        cliCatalog.toString(),
        cliSnaps.toString(),
        "--source", "fhir-package",
        "--package", cliTgz.toString(),
        "--set-latest"
    });
    try (CatalogStore catalog = CatalogStore.openFile(cliCatalog.toString())) {
      assertEquals(1, catalog.listSourcesByIri("https://example.org/fhir/CodeSystem/pax-demo").size());
    }
  }

  @Test
  void identicalContentWithDifferentCaseSensitivePolicyHonorsObservedMappingInBothOrders(@TempDir Path dir)
      throws Exception {
    String uri = "https://vocab.example.org/test";
    String oneJson = """
        {
          "resourceType": "CodeSystem",
          "url": "https://vocab.example.org/test",
          "version": "one",
          "caseSensitive": false,
          "content": "complete",
          "concept": [{ "code": "ABC", "display": "Alpha" }]
        }""";
    String twoJson = """
        {
          "resourceType": "CodeSystem",
          "url": "https://vocab.example.org/test",
          "version": "two",
          "caseSensitive": true,
          "content": "complete",
          "concept": [{ "code": "ABC", "display": "Alpha" }]
        }""";

    Path oneTgz = dir.resolve("one.tgz");
    Path twoTgz = dir.resolve("two.tgz");
    writeTgz(oneTgz, Map.of("package/CodeSystem-test.json", oneJson));
    writeTgz(twoTgz, Map.of("package/CodeSystem-test.json", twoJson));

    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    for (List<Path> order : List.of(List.of(oneTgz, twoTgz), List.of(twoTgz, oneTgz))) {
      String label = order.get(0).getFileName().toString();
      Path sub = Files.createTempDirectory(dir, "order-");
      try (CatalogStore catalog = CatalogStore.openFile(sub.resolve("catalog.sqlite").toString())) {
        catalog.initSchema();
        Path snapDir = sub.resolve("snapshots");
        var ingestor = new FhirPackageCodeSystemIngestor(catalog, snapDir, false, true);
        var first = ingestor.ingestPackage(order.get(0));
        var second = ingestor.ingestPackage(order.get(1));
        assertEquals(1, first.ingested(), label);
        assertEquals(1, second.reused(), label);

        String slug = FhirCodeSystemExtractor.deriveSlug(uri);
        String versionId = catalog.resolveLatest("fhir", slug).orElseThrow().versionId();
        var reg = CodeSystemRegistry.withCatalog(catalog);

        // Version "one" (caseSensitive=false) resolves lowercase "abc"
        var rOne = reg.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(uri, "one", "abc"));
        assertEquals("resolved", rOne.status(), label);
        assertEquals(Boolean.TRUE, rOne.termVerified(), label + " one should match case-insensitively");
        assertEquals(uri + "#ABC", rOne.termIri(), label);
        assertEquals("one", java.util.Objects.requireNonNull(rOne.version()).declaredVersion(), label);
        var mapOne = java.util.Objects.requireNonNull(rOne.codeMapping(), label);
        assertEquals(Boolean.FALSE, mapOne.caseSensitive(), label);

        // Version "two" (caseSensitive=true) refuses lowercase "abc" and accepts exact "ABC"
        var rTwoLower = reg.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(uri, "two", "abc"));
        assertEquals("unmapped", rTwoLower.status(), label);
        assertNull(rTwoLower.termIri(), label);
        assertEquals(Boolean.FALSE, rTwoLower.termVerified(), label + " two must enforce caseSensitive=true");
        assertEquals("codeNotFoundInRelease", rTwoLower.reason(), label);
        assertEquals("two", java.util.Objects.requireNonNull(rTwoLower.version()).declaredVersion(), label);
        var mapTwo = java.util.Objects.requireNonNull(rTwoLower.codeMapping(), label);
        assertEquals(Boolean.TRUE, mapTwo.caseSensitive(), label);
        assertNotEquals(mapOne.id(), mapTwo.id(), label);

        var rTwoExact = reg.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(uri, "two", "ABC"));
        assertEquals(Boolean.TRUE, rTwoExact.termVerified(), label);

        // Replay both old and new mappings under the exact content-hash version_id
        var replayOne = reg.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            uri, versionId, "abc", mapper.valueToTree(mapOne.id())));
        assertEquals("resolved", replayOne.status(), label);
        assertEquals(Boolean.TRUE, replayOne.termVerified(), label + " replay one");

        var replayTwo = reg.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            uri, versionId, "abc", mapper.valueToTree(mapTwo.id())));
        assertEquals("unmapped", replayTwo.status(), label);
        assertNull(replayTwo.termIri(), label);
        assertEquals(Boolean.FALSE, replayTwo.termVerified(), label + " replay two");

        // Stored snapshot and all archived notation maps pass integrity verification
        String snapFile = catalog.resolveVersion("fhir", slug, versionId).orElseThrow().requireFilePath();
        try (SnapshotStore s = SnapshotStore.openForRead(snapFile)) {
          assertEquals(versionId, s.normalizedContentHash(true), label);
          assertTrue(s.damagedNotationMaps().isEmpty(), label + " damaged maps");
        }
      }
    }
  }

  @Test
  void identicalContentOwlWithDifferentNotationsHonorsObservedMappingInBothOrders(@TempDir Path dir)
      throws Exception {
    String prefix = """
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
        <http://example.org/own> a owl:Ontology .
        <http://purl.obolibrary.org/obo/EX_1> a owl:Class ; rdfs:label "Alpha"@en ;
        """;
    String ttl1 = prefix + "  skos:notation \"X-9\" .\n";
    String ttl2 = prefix + "  skos:notation \"X-10\" .\n";
    record SubDef(int id, String ver, String body) {}
    SubDef s1 = new SubDef(1, "v1", ttl1);
    SubDef s2 = new SubDef(2, "v2", ttl2);

    for (List<SubDef> order : List.of(List.of(s1, s2), List.of(s2, s1))) {
      Path sub = Files.createTempDirectory(dir, "owl-order-");
      try (CatalogStore catalog = CatalogStore.openFile(sub.resolve("catalog.sqlite").toString())) {
        catalog.initSchema();
        Path snapDir = sub.resolve("snapshots");
        for (SubDef def : order) {
          SubmissionSource src = new SubmissionSource() {
            @Override public OntologyAccess accessInfo(String a) { return new OntologyAccess("public", null); }
            @Override public List<Submission> listSubmissions(String a) { return List.of(latestSubmission(a)); }
            @Override public Submission latestSubmission(String a) {
              return new Submission(def.id(), def.ver(), "2025-01-0" + def.id(), "OWL");
            }
            @Override public Path download(String a, int id, Path p) throws IOException {
              Files.createDirectories(p);
              return Files.writeString(p.resolve("ex.ttl"), def.body());
            }
          };
          new IngestJob(src).ingestLatest(catalog, "EX", snapDir);
        }
        try (CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("EX"))) {
          var eval = new org.metadatacenter.terms.evaluation.ValueConstraintEvaluationService(
              provider, CodeSystemRegistry.withProvider(provider));
          // v1 resolves X-9 and not X-10; v2 resolves X-10 and not X-9, regardless of arrival order!
          assertEquals(org.metadatacenter.terms.evaluation.ValueConstraintEvaluationService.CodeResolution.Outcome.RESOLVED,
              eval.resolveCode("EX", "v1", "X-9").outcome(), order.get(0).ver());
          assertEquals(org.metadatacenter.terms.evaluation.ValueConstraintEvaluationService.CodeResolution.Outcome.NOT_FOUND,
              eval.resolveCode("EX", "v1", "X-10").outcome(), order.get(0).ver());
          assertEquals(org.metadatacenter.terms.evaluation.ValueConstraintEvaluationService.CodeResolution.Outcome.RESOLVED,
              eval.resolveCode("EX", "v2", "X-10").outcome(), order.get(0).ver());
          assertEquals(org.metadatacenter.terms.evaluation.ValueConstraintEvaluationService.CodeResolution.Outcome.NOT_FOUND,
              eval.resolveCode("EX", "v2", "X-9").outcome(), order.get(0).ver());
        }
      }
    }
  }

  @Test
  void conceptIriRespectsBareTrailingSlashAndTrailingHashCanonicalUrls() {
    assertEquals("https://example.org/sys#A", FhirCodeSystemExtractor.conceptIri("https://example.org/sys", "A"));
    assertEquals("https://example.org/sys/A", FhirCodeSystemExtractor.conceptIri("https://example.org/sys/", "A"));
    assertEquals("https://example.org/sys#A", FhirCodeSystemExtractor.conceptIri("https://example.org/sys#", "A"));
    assertEquals("https://example.org/sys/a%20b", FhirCodeSystemExtractor.conceptIri("https://example.org/sys/", "a b"));
  }

  private static void writeTarEntry(
      ByteArrayOutputStream tar, String name, byte[] content, byte typeFlag, boolean base256Size) throws IOException {
    byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
    byte[] header = new byte[512];
    System.arraycopy(nameBytes, 0, header, 0, Math.min(nameBytes.length, 100));
    writeOctal(header, 100, 8, 0644);
    writeOctal(header, 108, 8, 0);
    writeOctal(header, 116, 8, 0);
    if (base256Size) {
      header[124] = (byte) 0x80;
      long v = content.length;
      for (int i = 11; i >= 1; i--) {
        header[124 + i] = (byte) (v & 0xff);
        v >>>= 8;
      }
    } else {
      writeOctal(header, 124, 12, content.length);
    }
    writeOctal(header, 136, 12, 0);
    for (int i = 148; i < 156; i++) header[i] = ' ';
    header[156] = typeFlag;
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

  @Test
  void aliasOnOlderContentAndSnapshotLabelHaveOneWinner(@TempDir Path dir) throws Exception {
    String uri = "https://example.org/competition";
    String slug = FhirCodeSystemExtractor.deriveSlug(uri);
    try (var catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      var job = new FhirPackageCodeSystemIngestor(catalog, dir.resolve("snapshots"), false, true);
      for (var row : List.of("a Alpha false", "b Beta false", "b Alpha true")) {
        String[] v = row.split(" ");
        var file = Files.createTempFile(dir, "release", ".tgz");
        writeTgz(file, Map.of("package/CodeSystem-test.json", """
            {"resourceType":"CodeSystem","url":"%s","version":"%s","caseSensitive":%s,
             "content":"complete","concept":[{"code":"ABC","display":"%s"}]}
            """.formatted(uri, v[0], v[2], v[1])));
        job.ingestPackage(file);
      }
      var registry = CodeSystemRegistry.withCatalog(catalog);
      var byUri = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(uri, "b", "abc"));
      var named = catalog.resolveRelease("fhir", slug,
          new org.metadatacenter.terms.store.ReleaseSelector.Declared("b")).orElseThrow();
      assertEquals(named.snapshot().versionId(), byUri.version().id());
      assertEquals(named.notationMapDigest(), byUri.codeMapping().notations());
      String id = named.snapshot().versionId();
      for (String bad : List.of("", " ", " " + id, id + " ")) {
        var batch = registry.resolveBatch(new CodeSystemRegistry.ResolveRequest(
            List.of(new CodeSystemRegistry.FhirToCedarRequest(uri, bad, "ABC")),
            List.of(new CodeSystemRegistry.CedarToFhirRequest("fhir", slug, uri, bad, uri + "#ABC"))));
        assertEquals("invalid", batch.fhirToCedar().get(0).status());
        assertEquals("invalid", batch.cedarToFhir().get(0).status());
      }
      var miss = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(uri, id, "XYZ"));
      assertEquals("unmapped", miss.status());
      assertNull(miss.termIri());
      assertEquals("unmapped", registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "fhir", slug, uri, id, uri + "#XYZ")).status());
    }
  }
}
