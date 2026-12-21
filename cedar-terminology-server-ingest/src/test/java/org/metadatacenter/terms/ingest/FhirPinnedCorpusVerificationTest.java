package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.codesystem.CodeSystemRegistry;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end replay of the 5 pinned HL7 FHIR NPM packages (R4, R5, US Core 7.0.0, IPS 2.0.0,
 * Genomics Reporting 3.0.0) against {@link FhirPackageCodeSystemIngestor} and
 * {@link CodeSystemRegistry}.
 *
 * <p>Skips automatically when the local workstation corpus directory is not present (e.g. clean CI
 * runners without the 25 MB FHIR package cache).
 */
class FhirPinnedCorpusVerificationTest {

  private static final Path PACKAGES_DIR = Path.of(System.getProperty("cedar.fhir.packages",
      Path.of(System.getProperty("user.home"), "CEDAR", ".cedar", "corpora", "fhir", "packages").toString()));
  private static final List<String> PACKAGE_HASHES = List.of(
      "b090bf929e1f665cf2c91583720849695bc38d2892a7c5037c56cb00817fb091",
      "74b27cd1bfce9e80eaceac431edf230b0945a443564fbf5512f82e5fa50a80d4",
      "175504a170680c69e56a3449e091f6670c6a28e43b18e78c6c83d37ec16d655f",
      "7a42cdfae8d47f0d39a2ad5c46ec9028ede4848655600e7deaff440b44d4d221",
      "b3964eba08ee699bc121b905c4290641e54dd34f2cf3b5cd3edeb08a40a66979");

  @Test
  void replaysAllFivePinnedFhirPackagesAndResolvesCanonicalPins(@TempDir Path dir) throws Exception {
    Assumptions.assumeTrue(Files.isDirectory(PACKAGES_DIR),
        "Local FHIR packages directory not present; skipping workstation corpus replay");

    List<Path> packages = PACKAGE_HASHES.stream().map(hash -> PACKAGES_DIR.resolve(hash + ".tgz")).toList();
    Assumptions.assumeTrue(packages.stream().allMatch(Files::isRegularFile), "Missing pinned FHIR package");

    Path catalogPath = dir.resolve("catalog.sqlite");
    Path snapDir = dir.resolve("snapshots");

    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();

      // Seed simulated held BioPortal LOINC (281) and SNOMEDCT (International 20250901) + DCM
      // to verify exact release-pin behavior and cross-authority coexistence.
      Path loincSnap = dir.resolve("loinc.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(loincSnap.toString())) {
        s.initSchema();
        s.addConcept("http://purl.bioontology.org/ontology/LNC/29463-7", "Body weight");
        s.addNotations(List.of(new SnapshotStore.NotationRow(
            "http://purl.bioontology.org/ontology/LNC/29463-7", "skos:notation", "29463-7")));
        s.materialize();
      }
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "LOINC", "LOINC", null, "UMLS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("bp-loinc-281", "LOINC", "281", "2025-08-01",
          "2025-08-02T00:00:00Z", "UMLS", "subsumption", 1, 0, loincSnap.toString(), "f-lnc", "open", "bioportal"));
      catalog.setTag("bioportal", "LOINC", CatalogStore.TAG_LATEST, "bp-loinc-281");

      Path sctSnap = dir.resolve("sct.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(sctSnap.toString())) {
        s.initSchema();
        s.addConcept("http://purl.bioontology.org/ontology/SNOMEDCT/73211009", "Diabetes mellitus");
        s.materialize();
      }
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "SNOMEDCT", "SNOMED CT", null, "UMLS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("bp-sct-intl", "SNOMEDCT", "20250901", "2025-09-01",
          "2025-09-02T00:00:00Z", "UMLS", "subsumption", 1, 0, sctSnap.toString(), "f-sct", "open", "bioportal"));
      catalog.setTag("bioportal", "SNOMEDCT", CatalogStore.TAG_LATEST, "bp-sct-intl");

      Path bpDcm = dir.resolve("bp_dcm.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(bpDcm.toString())) {
        s.initSchema();
        s.addConcept("http://dicom.nema.org/resources/ontology/DCM/110150", "Application Activity");
        s.materialize();
      }
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "DCM", "DICOM", null, "OWL"));
      catalog.setOntologyIri("bioportal", "DCM", "http://dicom.nema.org/resources/ontology/DCM", null);
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("bp-dcm-v1", "DCM", "2024", "2024-01-01",
          "2024-01-02T00:00:00Z", "OWL", "flat", 1, 0, bpDcm.toString(), "f-dcm", "open", "bioportal"));
      catalog.setTag("bioportal", "DCM", CatalogStore.TAG_LATEST, "bp-dcm-v1");

      // Ingest all 5 pinned packages
      FhirPackageCodeSystemIngestor ingestor = new FhirPackageCodeSystemIngestor(catalog, snapDir, false, true);
      int totalIngested = 0;
      int totalReused = 0;
      int totalFailed = 0;
      for (Path pkg : packages) {
        assertEquals(pkg.getFileName().toString(), ImportArchive.sha256(pkg) + ".tgz");
        var r = ingestor.ingestPackage(pkg);
        totalIngested += r.ingested();
        totalReused += r.reused();
        totalFailed += r.failed();
      }

      assertEquals(0, totalFailed, "Every CodeSystem in all 5 pinned packages should ingest cleanly");
      long fhirSourceCount = catalog.listOntologies().stream()
          .filter(o -> "fhir".equals(o.sourceSystem()))
          .count();
      // R4 and R5 message-events and R4 policyHolderRole declare complete content but supply no codes.
      assertTrue(catalog.listSourcesByIri("http://hl7.org/fhir/message-events").isEmpty());
      assertTrue(catalog.listSourcesByIri("http://terminology.hl7.org/CodeSystem/v3-policyHolderRole").isEmpty());
      assertEquals(1299, fhirSourceCount);
      assertEquals(1351, totalIngested);
      assertEquals(1511, totalIngested + totalReused);

      // Shared DICOM IRI coexistence (bioportal:DCM + fhir copy)
      var dcmSources = catalog.listSourcesByIri("http://dicom.nema.org/resources/ontology/DCM");
      assertEquals(2, dcmSources.size());

      try (CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("LOINC", "SNOMEDCT", "DCM", "fhir:*"))) {
        CodeSystemRegistry registry = CodeSystemRegistry.withProvider(provider);

        // 1. All 7 system|version corpus URIs resolve to real local content-hash VersionTriples!
        List<String> sevenPipeCanonicals = List.of(
            "http://terminology.hl7.org/CodeSystem/v2-0006|2.1",
            "http://terminology.hl7.org/CodeSystem/v2-0006|2.4",
            "http://terminology.hl7.org/CodeSystem/v2-0360|2.3.1",
            "http://terminology.hl7.org/CodeSystem/v2-0360|2.7",
            "http://terminology.hl7.org/CodeSystem/v2-0391|2.4",
            "http://terminology.hl7.org/CodeSystem/v2-0391|2.6",
            "http://terminology.hl7.org/CodeSystem/provenance-participant-type|4.0.1");
        for (String canonical : sevenPipeCanonicals) {
          var res = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(canonical, null, null));
          assertEquals("resolved", res.status(), "Failed to resolve " + canonical + ": " + res);
          assertNotNull(res.version(), "Expected real VersionTriple for " + canonical);
          assertEquals(64, res.version().id().length(), "Expected 64-char SHA-256 content hash for " + canonical);
          assertEquals("fhir", res.sourceSystem());
        }

        // 2. HL7 version-mismatched pins return explicit Unheld (never silently downgrading to latest)
        var task360 = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            "http://hl7.org/fhir/CodeSystem/task-code", "3.6.0", null));
        assertEquals("unheld", task360.status());
        assertEquals("versionNotHeld", task360.reason());
        assertNull(task360.version());
        assertTrue(task360.sourceHeld());
        assertFalse(java.util.Objects.requireNonNull(task360.heldVersions()).isEmpty());

        for (String metaVer : List.of("20210721", "20220721")) {
          var metaRes = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
              "http://hl7.org/fhir/CodeSystem/example-metadata", metaVer, null));
          assertEquals("unheld", metaRes.status());
          assertEquals("versionNotHeld", metaRes.reason());
          assertNull(metaRes.version());
          assertTrue(metaRes.sourceHeld());
        }

        // 3. Unheld external pins: SNOMED US Edition (editionNotHeld) & LOINC 2.36 (versionNotHeld)
        var sctUs = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            "http://snomed.info/sct", "http://snomed.info/sct/731000124108/version/20240901", "73211009"));
        assertEquals("unheld", sctUs.status());
        assertEquals("editionNotHeld", sctUs.reason());
        assertNull(sctUs.version());

        var loinc236 = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            "http://loinc.org", "2.36", "29463-7"));
        assertEquals("unheld", loinc236.status());
        assertEquals("versionNotHeld", loinc236.reason());
        assertNull(loinc236.version());

        var loinc281 = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            "http://loinc.org", "2.81", "29463-7"));
        assertEquals("resolved", loinc281.status());
        assertEquals("bp-loinc-281", java.util.Objects.requireNonNull(loinc281.version()).id());

        // 4. Scoped search on fhir:fhir-observation-status finds "Final" with notation "final"
        VersionAwareSearchService search = new VersionAwareSearchService(provider);
        SearchResponse obs = search.search(new SearchRequest("Final", List.of("class"),
            List.of(new SearchRequest.SourceSelector("fhir", "fhir-observation-status", null)),
            null, false, null, null, null));
        assertEquals("fhir", obs.sources().get(0).sourceSystem());
        assertEquals(SearchResponse.SourceBlock.SERVED_LOCAL, obs.sources().get(0).served());
        var classResults = java.util.Objects.requireNonNull(obs.results().get("class"));
        assertTrue(classResults.totalCount() >= 1);
        var hit = assertInstanceOf(SearchResponse.ClassHit.class, classResults.collection().get(0));
        assertEquals("final", hit.notation());
      }
    }
  }
}
