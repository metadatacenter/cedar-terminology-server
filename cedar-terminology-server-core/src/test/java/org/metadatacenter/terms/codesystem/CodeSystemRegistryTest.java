package org.metadatacenter.terms.codesystem;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CodeSystemRegistryTest {

  @Test
  void fhirCanonicalSplitsInlineVersionsAndRefusesRelativeOrConflictingUris() {
    var split = assertInstanceOf(FhirCanonical.Parsed.class,
        FhirCanonical.parse("http://terminology.hl7.org/CodeSystem/v2-0006|2.1", null));
    assertEquals("http://terminology.hl7.org/CodeSystem/v2-0006", split.system());
    assertEquals("2.1", split.version());
    assertTrue(split.inlineVersion());

    var matchingExplicit = assertInstanceOf(FhirCanonical.Parsed.class,
        FhirCanonical.parse("http://hl7.org/fhir/provenance-participant-type|4.0.1", "4.0.1"));
    assertEquals("4.0.1", matchingExplicit.version());

    var conflict = assertInstanceOf(FhirCanonical.Invalid.class,
        FhirCanonical.parse("http://loinc.org|2.81", "2.36"));
    assertEquals("conflictingVersion", conflict.reason());

    for (String bad : List.of("#hacked", "sample-security-structural-roles", "", "   ", "http://bad host/x", "http://hl7.org/fhir/x#frag")) {
      assertInstanceOf(FhirCanonical.Invalid.class, FhirCanonical.parse(bad, null), "should reject: " + bad);
    }

    var urn = assertInstanceOf(FhirCanonical.Parsed.class,
        FhirCanonical.parse("urn:oid:2.16.840.1.113883.3.26.1.1", null));
    assertEquals("urn:oid:2.16.840.1.113883.3.26.1.1", urn.system());
    assertNull(urn.version());
  }

  @Test
  void curatedRegistryResolvesMajorAuthoritiesAliasesUcumAndOboBidirectionally() throws Exception {
    CodeSystemRegistry registry = CodeSystemRegistry.loadDefault();
    assertNotNull(registry.registryVersion());
    assertTrue(registry.curatedEntries().size() >= 30);

    // NCIt via OID alias
    var ncit = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
        "urn:oid:2.16.840.1.113883.3.26.1.1", null, "C3224"));
    assertEquals("resolvedUnheld", ncit.status());
    assertEquals("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl", ncit.canonicalSystem());
    assertEquals("bioportal", ncit.sourceSystem());
    assertEquals("NCIT", ncit.sourceAcronym());
    assertEquals("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224", ncit.termIri());

    // UCUM with special characters round-trips cleanly
    var ucum = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
        "http://unitsofmeasure.org", null, "mg/dL"));
    assertEquals("http://unitsofmeasure.org#mg%2FdL", ucum.termIri());
    var ucumBack = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
        "external", "UCUM", null, null, ucum.termIri()));
    assertEquals("resolved", ucumBack.status());
    assertEquals("http://unitsofmeasure.org", ucumBack.canonicalSystem());
    assertEquals("mg/dL", ucumBack.code());

    // HPO OBO CURIE round-trip (accepts HP:0001250, HP_0001250, or 0001250)
    for (String form : List.of("HP:0001250", "HP_0001250", "0001250")) {
      var hp = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://purl.obolibrary.org/obo/hp.owl", null, form));
      assertEquals("http://purl.obolibrary.org/obo/HP_0001250", hp.termIri());
    }
    var hpBack = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
        "bioportal", "HP", null, null, "http://purl.obolibrary.org/obo/HP_0001250"));
    assertEquals("http://purl.obolibrary.org/obo/hp.owl", hpBack.canonicalSystem());
    assertEquals("HP:0001250", hpBack.code());

    // Generic OBO fallback for unlisted OBO Foundry ontology
    var bfo = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
        "http://purl.obolibrary.org/obo/bfo.owl", null, "BFO:0000001"));
    assertEquals("obo-generic", bfo.tier());
    assertEquals("BFO", bfo.sourceAcronym());
    assertEquals("http://purl.obolibrary.org/obo/BFO_0000001", bfo.termIri());
  }

  @Test
  void versionNormalizationAndUnheldPinsNeverDowngradeToLatest(@TempDir Path dir) throws Exception {
    Path loincSnap = dir.resolve("loinc.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(loincSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.bioontology.org/ontology/LNC/29463-7", "Body weight");
      s.addNotations(List.of(new SnapshotStore.NotationRow(
          "http://purl.bioontology.org/ontology/LNC/29463-7", "skos:notation", "29463-7")));
      s.materialize();
    }

    Path snomedSnap = dir.resolve("snomed.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(snomedSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.bioontology.org/ontology/SNOMEDCT/73211009", "Diabetes mellitus");
      s.addNotations(List.of(new SnapshotStore.NotationRow(
          "http://purl.bioontology.org/ontology/SNOMEDCT/73211009", "skos:notation", "73211009")));
      s.materialize();
    }

    Path hpSnap = dir.resolve("hp.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(hpSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.obolibrary.org/obo/HP_0001250", "Seizure");
      s.addNotations(List.of(new SnapshotStore.NotationRow(
          "http://purl.obolibrary.org/obo/HP_0001250", "oboInOwl:id", "HP:0001250")));
      s.materialize();
    }

    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();

      // BioPortal stores LOINC declared_version as "281" while FHIR requests "2.81"
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "LOINC", "LOINC", null, "UMLS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("loinc-hash-281", "LOINC", "281", "2025-08-01",
          "2025-08-02T00:00:00Z", "UMLS", "subsumption", 1, 0, loincSnap.toString(), "f1", "open", "bioportal"));
      catalog.setTag("bioportal", "LOINC", CatalogStore.TAG_LATEST, "loinc-hash-281");

      // International Edition SNOMED CT only (no US Edition 731000124108)
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "SNOMEDCT", "SNOMED CT", null, "UMLS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("sct-intl-20250901", "SNOMEDCT", "20250901", "2025-09-01",
          "2025-09-02T00:00:00Z", "UMLS", "subsumption", 1, 0, snomedSnap.toString(), "f2", "open", "bioportal"));
      catalog.setTag("bioportal", "SNOMEDCT", CatalogStore.TAG_LATEST, "sct-intl-20250901");

      // HPO with OBO releases/YYYY-MM-DD declared version
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "HP", "Human Phenotype Ontology", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("hp-hash-2025", "HP", "releases/2025-05-06", "2025-05-06",
          "2025-05-07T00:00:00Z", "OWL", "subsumption", 1, 0, hpSnap.toString(), "f3", "open", "bioportal"));
      catalog.setTag("bioportal", "HP", CatalogStore.TAG_LATEST, "hp-hash-2025");

      CodeSystemRegistry registry = CodeSystemRegistry.withCatalog(catalog);

      // LOINC 2.81 matches held "281" and verifies code via notation
      var loinc281 = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://loinc.org|2.81", null, "29463-7"));
      assertEquals("resolved", loinc281.status());
      assertEquals("loinc-hash-281", loinc281.version().id());
      assertEquals("normalizedLoincVersion", loinc281.versionMatchKind());
      assertEquals("Body weight", loinc281.termLabel());
      assertEquals(Boolean.TRUE, loinc281.termVerified());

      // CEDAR -> FHIR normalizes "281" back to "2.81" and reads code from notation
      var loincBack = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "bioportal", "LOINC", null, "loinc-hash-281", "http://purl.bioontology.org/ontology/LNC/29463-7"));
      assertEquals("http://loinc.org", loincBack.canonicalSystem());
      assertEquals("2.81", loincBack.version());
      assertEquals("29463-7", loincBack.code());
      assertEquals("Body weight", loincBack.display());
      assertEquals(Boolean.TRUE, loincBack.codeFromNotation());

      // LOINC 2.36 is NOT held -> explicit unheld with heldVersions, null version!
      var loinc236 = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://loinc.org", "2.36", "29463-7"));
      assertEquals("unheld", loinc236.status());
      assertTrue(loinc236.sourceHeld());
      assertNull(loinc236.version());
      assertEquals("versionNotHeld", loinc236.reason());
      assertEquals(1, loinc236.heldVersions().size());
      assertEquals("loinc-hash-281", loinc236.heldVersions().get(0).id());

      // SNOMED US Edition refused (editionNotHeld), International Edition resolves
      var sctUs = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://snomed.info/sct", "http://snomed.info/sct/731000124108/version/20240901", "73211009"));
      assertEquals("unheld", sctUs.status());
      assertEquals("editionNotHeld", sctUs.reason());
      assertNull(sctUs.version());

      var sctIntl = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://snomed.info/sct", "http://snomed.info/sct/900000000000207008/version/20250901", "73211009"));
      assertEquals("resolved", sctIntl.status());
      assertEquals("sct-intl-20250901", sctIntl.version().id());
      assertEquals(Boolean.TRUE, sctIntl.termVerified());

      // OBO date normalization: bare YYYY-MM-DD and full PURL both match "releases/2025-05-06"
      var hpBareDate = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://purl.obolibrary.org/obo/hp.owl", "2025-05-06", "HP:0001250"));
      assertEquals("resolved", hpBareDate.status());
      assertEquals("hp-hash-2025", hpBareDate.version().id());

      var hpFullPurl = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://purl.obolibrary.org/obo/hp.owl", "http://purl.obolibrary.org/obo/hp/releases/2025-05-06/hp.owl", "HP:0001250"));
      assertEquals("resolved", hpFullPurl.status());
      assertEquals("hp-hash-2025", hpFullPurl.version().id());
    }
  }

  @Test
  void tier2CatalogResolvesFhirCodeSystemsAndSharedIriCoexistence(@TempDir Path dir) throws Exception {
    Path v2Snap = dir.resolve("v2_0006.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(v2Snap.toString())) {
      s.initSchema();
      s.addConcept("http://terminology.hl7.org/CodeSystem/v2-0006#B", "Baptist");
      s.addNotations(List.of(new SnapshotStore.NotationRow(
          "http://terminology.hl7.org/CodeSystem/v2-0006#B", "skos:notation", "B")));
      s.materialize();
    }

    Path dicomFhirSnap = dir.resolve("dicom_fhir.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(dicomFhirSnap.toString())) {
      s.initSchema();
      s.addConcept("http://dicom.nema.org/resources/ontology/DCM#110150", "Application Activity");
      s.addNotations(List.of(new SnapshotStore.NotationRow(
          "http://dicom.nema.org/resources/ontology/DCM#110150", "skos:notation", "110150")));
      s.materialize();
    }

    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();

      catalog.upsertOntology(new CatalogStore.OntologyInfo("fhir", "tho-v2-0006", "Religion", null, "FHIR-JSON"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("v2-0006-hash-21", "tho-v2-0006", "2.1", "2019-11-01",
          "2026-12-18T00:00:00Z", "FHIR-JSON", "flat", 1, 0, v2Snap.toString(), "fv2", "open", "fhir"));
      catalog.setTag("fhir", "tho-v2-0006", CatalogStore.TAG_LATEST, "v2-0006-hash-21");
      catalog.setOntologyIri("fhir", "tho-v2-0006", "http://terminology.hl7.org/CodeSystem/v2-0006", null);

      // Only fhir:dicom-dcim is held (bioportal:DCM is not held) -> Tier 1 falls through to held Tier 2!
      catalog.upsertOntology(new CatalogStore.OntologyInfo("fhir", "tho-dicom-dcim", "DICOM Controlled Terminology", null, "FHIR-JSON"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("dcm-fhir-hash", "tho-dicom-dcim", "2023.1.20230123", "2023-01-23",
          "2026-12-18T00:00:00Z", "FHIR-JSON", "flat", 1, 0, dicomFhirSnap.toString(), "fdcm", "open", "fhir"));
      catalog.setTag("fhir", "tho-dicom-dcim", CatalogStore.TAG_LATEST, "dcm-fhir-hash");
      catalog.setOntologyIri("fhir", "tho-dicom-dcim", "http://dicom.nema.org/resources/ontology/DCM", null);

      try (CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("fhir:*"))) {
        CodeSystemRegistry registry = CodeSystemRegistry.withProvider(provider);

        var v2 = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            "http://terminology.hl7.org/CodeSystem/v2-0006|2.1", null, "B"));
        assertEquals("resolved", v2.status());
        assertEquals("fhir", v2.sourceSystem());
        assertEquals("tho-v2-0006", v2.sourceAcronym());
        assertEquals("catalog", v2.tier());
        assertEquals("v2-0006-hash-21", v2.version().id());
        assertEquals("Baptist", v2.termLabel());
        assertEquals(Boolean.TRUE, v2.termVerified());

        // Round-trip CEDAR -> FHIR for Tier 2 HL7 CodeSystem
        var v2Back = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
            "fhir", "tho-v2-0006", null, "v2-0006-hash-21", v2.termIri()));
        assertEquals("resolved", v2Back.status());
        assertEquals("http://terminology.hl7.org/CodeSystem/v2-0006", v2Back.canonicalSystem());
        assertEquals("2.1", v2Back.version());
        assertEquals("B", v2Back.code());
        assertEquals("Baptist", v2Back.display());
        assertEquals(Boolean.TRUE, v2Back.codeFromNotation());

        // Shared DICOM IRI resolves to held fhir:tho-dicom-dcim when bioportal:DCM is unheld
        var dcm = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
            "http://dicom.nema.org/resources/ontology/DCM", null, "110150"));
        assertEquals("resolved", dcm.status());
        assertEquals("fhir", dcm.sourceSystem());
        assertEquals("tho-dicom-dcim", dcm.sourceAcronym());
        assertEquals("Application Activity", dcm.termLabel());

        // Listing with includeCatalog=true includes Tier 2 entries
        var listing = registry.list(true);
        assertEquals(2, listing.catalogCount());
      }
    }
  }
}
