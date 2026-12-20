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
      assertEquals("loinc-hash-281", java.util.Objects.requireNonNull(loinc281.version()).id());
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
      var held = java.util.Objects.requireNonNull(loinc236.heldVersions());
      assertEquals(1, held.size());
      assertEquals("loinc-hash-281", held.get(0).id());

      // SNOMED US Edition refused (editionNotHeld), International Edition resolves
      var sctUs = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://snomed.info/sct", "http://snomed.info/sct/731000124108/version/20240901", "73211009"));
      assertEquals("unheld", sctUs.status());
      assertEquals("editionNotHeld", sctUs.reason());
      assertNull(sctUs.version());

      var sctIntl = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://snomed.info/sct", "http://snomed.info/sct/900000000000207008/version/20250901", "73211009"));
      assertEquals("resolved", sctIntl.status());
      assertEquals("sct-intl-20250901", java.util.Objects.requireNonNull(sctIntl.version()).id());
      assertEquals(Boolean.TRUE, sctIntl.termVerified());

      // OBO date normalization: bare YYYY-MM-DD and full PURL both match "releases/2025-05-06"
      var hpBareDate = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://purl.obolibrary.org/obo/hp.owl", "2025-05-06", "HP:0001250"));
      assertEquals("resolved", hpBareDate.status());
      assertEquals("hp-hash-2025", java.util.Objects.requireNonNull(hpBareDate.version()).id());

      var hpFullPurl = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://purl.obolibrary.org/obo/hp.owl", "http://purl.obolibrary.org/obo/hp/releases/2025-05-06/hp.owl", "HP:0001250"));
      assertEquals("resolved", hpFullPurl.status());
      assertEquals("hp-hash-2025", java.util.Objects.requireNonNull(hpFullPurl.version()).id());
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
        assertEquals("v2-0006-hash-21", java.util.Objects.requireNonNull(v2.version()).id());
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

  @Test
  void coversFhirCanonicalAndCodeSystemEntryEdgeCases() {
    // Blank before '|', trailing '|' with blank version, whitespace/control chars, missing host, malformed URN, custom scheme
    assertEquals("missingSystemUri", assertInstanceOf(FhirCanonical.Invalid.class, FhirCanonical.parse(null, null)).reason());
    assertEquals("missingSystemUri", assertInstanceOf(FhirCanonical.Invalid.class, FhirCanonical.parse("|2.1", null)).reason());
    var trailingPipe = assertInstanceOf(FhirCanonical.Parsed.class, FhirCanonical.parse("http://loinc.org|  ", "2.81"));
    assertEquals("http://loinc.org", trailingPipe.system());
    assertEquals("2.81", trailingPipe.version());
    assertFalse(trailingPipe.inlineVersion());

    assertEquals("invalidSystemUri", assertInstanceOf(FhirCanonical.Invalid.class, FhirCanonical.parse("http://loinc.org/\u0007bad", null)).reason());
    assertEquals("invalidSystemUri", assertInstanceOf(FhirCanonical.Invalid.class, FhirCanonical.parse("http://[bad-uri", null)).reason());
    assertEquals("invalidSystemUri", assertInstanceOf(FhirCanonical.Invalid.class, FhirCanonical.parse("http:///no-host", null)).reason());
    assertEquals("invalidSystemUri", assertInstanceOf(FhirCanonical.Invalid.class, FhirCanonical.parse("https:///no-host", null)).reason());
    assertEquals("invalidSystemUri", assertInstanceOf(FhirCanonical.Invalid.class, FhirCanonical.parse("urn:bad", null)).reason());
    assertEquals("invalidSystemUri", assertInstanceOf(FhirCanonical.Invalid.class, FhirCanonical.parse("custom:", null)).reason());
    var customValid = assertInstanceOf(FhirCanonical.Parsed.class, FhirCanonical.parse("custom:foo/bar", null));
    assertEquals("custom:foo/bar", customValid.system());

    // splitUrl happy + error paths
    var split = FhirCanonical.splitUrl("http://hl7.org/fhir/demo|1.0");
    assertEquals("http://hl7.org/fhir/demo", split.system());
    assertEquals("1.0", split.version());
    assertThrows(IllegalArgumentException.class, () -> FhirCanonical.splitUrl("#relative"));

    // CodeSystemEntry defaults, iriToCode edge cases, URL decode malformed escape, fromCatalog variants
    CodeSystemEntry defaults = new CodeSystemEntry(
        "http://example.org/cs", List.of(), "Ex", "Org", "", "EX", null, "http://example.org/cs/", "", "", "");
    assertEquals(List.of(), defaults.aliases());
    assertEquals("bioportal", defaults.sourceSystem());
    assertEquals(CodeSystemEntry.CODE_STYLE_HASH_FRAGMENT, defaults.codeStyle());
    assertEquals(CodeSystemEntry.VERSION_STYLE_EXACT, defaults.versionStyle());
    assertEquals(CodeSystemEntry.TIER_CURATED, defaults.tier());

    assertNull(defaults.iriToCode(null));
    assertNull(defaults.iriToCode("   "));
    assertNull(defaults.iriToCode("http://example.org/cs/")); // empty tail
    assertEquals("a b+c", defaults.iriToCode("http://example.org/cs/a%20b+c"));
    assertEquals("x/y", defaults.iriToCode("http://example.org/cs#x%2Fy")); // canonical # fallback
    assertNull(defaults.iriToCode("http://other.org/cs#z"));
    assertEquals("%ZZ", CodeSystemEntry.decodeCode("%ZZ")); // invalid percent escape falls back cleanly

    CodeSystemEntry suffixEntry = new CodeSystemEntry(
        "http://loinc.org", List.of(), "LOINC", "RI", "bioportal", "LOINC", null,
        "http://purl.bioontology.org/ontology/LNC/", CodeSystemEntry.CODE_STYLE_SUFFIX, CodeSystemEntry.VERSION_STYLE_LOINC, "curated");
    assertEquals("29463-7", suffixEntry.iriToCode("http://purl.bioontology.org/ontology/LNC/29463-7"));
    assertEquals("http://purl.bioontology.org/ontology/LNC/29463-7", suffixEntry.codeToIri("29463-7"));

    CodeSystemEntry oboEntry = new CodeSystemEntry(
        "http://purl.obolibrary.org/obo/hp.owl", List.of(), "HP", "OBO", "bioportal", "HP", null,
        "http://purl.obolibrary.org/obo/HP_", CodeSystemEntry.CODE_STYLE_OBO_CURIE, CodeSystemEntry.VERSION_STYLE_OBO_DATE, "curated");
    assertEquals("NCBITaxon:9606", oboEntry.iriToCode("http://purl.obolibrary.org/obo/NCBITaxon_9606")); // /obo/ fallback
    assertNull(oboEntry.iriToCode("http://example.org/not-obo"));
    assertNull(oboEntry.iriToCode("http://purl.obolibrary.org/obo/notail_"));

    CodeSystemEntry catSlash = CodeSystemEntry.fromCatalog("http://example.org/cs/", "agroportal", "AGRO", null);
    assertEquals("http://example.org/cs/", catSlash.iriPrefix());
    assertEquals("AGRO", catSlash.name());
    assertEquals("AGROPORTAL", catSlash.authority());
    CodeSystemEntry catHash = CodeSystemEntry.fromCatalog("http://example.org/cs#", "fhir", "fhir-ex", "  ");
    assertEquals("http://example.org/cs#", catHash.iriPrefix());
    assertEquals("fhir-ex", catHash.name());
    assertEquals("HL7 FHIR", catHash.authority());
  }

  @Test
  void coversVersionResolverBranchesAndAmbiguity(@TempDir Path dir) throws Exception {
    // Null catalog returns sourceNotHeld
    var noCat = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
        CodeSystemVersionResolver.resolve(null, org.metadatacenter.terms.store.SourceKey.bioPortal("LOINC"),
            "http://loinc.org", CodeSystemEntry.VERSION_STYLE_LOINC, "2.81"));
    assertEquals("sourceNotHeld", noCat.reason());

    assertNull(CodeSystemVersionResolver.toFhirVersion(CodeSystemEntry.VERSION_STYLE_EXACT, null));
    assertNull(CodeSystemVersionResolver.toFhirVersion(CodeSystemEntry.VERSION_STYLE_EXACT, "  "));
    assertEquals("2.81", CodeSystemVersionResolver.toFhirVersion(CodeSystemEntry.VERSION_STYLE_LOINC, "281"));
    assertEquals("2.81", CodeSystemVersionResolver.toFhirVersion(CodeSystemEntry.VERSION_STYLE_LOINC, "2.81"));
    assertEquals("custom-ver", CodeSystemVersionResolver.toFhirVersion(CodeSystemEntry.VERSION_STYLE_LOINC, "custom-ver"));
    assertEquals("2025-05-06", CodeSystemVersionResolver.toFhirVersion(CodeSystemEntry.VERSION_STYLE_OBO_DATE, "releases/2025-05-06"));
    assertEquals("v1", CodeSystemVersionResolver.toFhirVersion(CodeSystemEntry.VERSION_STYLE_OBO_DATE, "v1"));
    assertEquals("4.0.1", CodeSystemVersionResolver.toFhirVersion(CodeSystemEntry.VERSION_STYLE_FHIR, "4.0.1"));

    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("ver-catalog.sqlite").toString())) {
      catalog.initSchema();

      // Source with zero snapshots -> sourceNotHeld
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "EMPTY", "Empty", null, "OWL"));
      assertEquals("sourceNotHeld", assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("EMPTY"),
              "http://example.org/empty", CodeSystemEntry.VERSION_STYLE_EXACT, "1.0")).reason());

      // Superseded snapshot (replaced by newer extraction of same raw bytes) still resolves by exact content hash
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "OLD", "Old", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("old-hash-1", "OLD", "1.0", "2020-01-01",
          "2020-01-02T00:00:00Z", "OWL", "flat", 1, 0, dir.resolve("missing.sqlite").toString(), "same-raw", "open", "bioportal"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("new-hash-2", "OLD", "1.0", "2020-01-01",
          "2020-02-02T00:00:00Z", "OWL", "flat", 1, 0, dir.resolve("missing2.sqlite").toString(), "same-raw", "open", "bioportal"));
      assertTrue(catalog.isSuperseded("old-hash-1", "bioportal", "OLD"));
      var bySupersededHash = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("OLD"),
              "http://example.org/old", CodeSystemEntry.VERSION_STYLE_EXACT, "old-hash-1"));
      assertEquals("contentHash", bySupersededHash.matchKind());

      // Exact/FHIR source with duplicate declaredVersion (ambiguous=true) + ISO releaseDate match + contentHash match
      catalog.upsertOntology(new CatalogStore.OntologyInfo("fhir", "fhir-dup", "Dup", null, "FHIR-JSON"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("dup-h1", "fhir-dup", "4.0.1", "2024-01-15",
          "2024-01-16T00:00:00Z", "FHIR-JSON", "flat", 1, 0, dir.resolve("d1.sqlite").toString(), "fd1", "open", "fhir"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("dup-h2", "fhir-dup", "4.0.1", "2024-02-20",
          "2024-02-21T00:00:00Z", "FHIR-JSON", "flat", 1, 0, dir.resolve("d2.sqlite").toString(), "fd2", "open", "fhir"));
      catalog.setTag("fhir", "fhir-dup", CatalogStore.TAG_LATEST, "dup-h2");

      var dupRes = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.of("fhir", "fhir-dup"),
              "http://hl7.org/fhir/dup", CodeSystemEntry.VERSION_STYLE_FHIR, "4.0.1"));
      assertTrue(dupRes.ambiguous());
      assertEquals("dup-h2", dupRes.version().id()); // newest-first tie-breaking
      assertEquals("declaredVersion", dupRes.matchKind());

      var byDate = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.of("fhir", "fhir-dup"),
              "http://hl7.org/fhir/dup", CodeSystemEntry.VERSION_STYLE_FHIR, "2024-01-15"));
      assertEquals("releaseDate", byDate.matchKind());
      assertEquals("dup-h1", byDate.version().id());

      var byHash = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.of("fhir", "fhir-dup"),
              "http://hl7.org/fhir/dup", CodeSystemEntry.VERSION_STYLE_FHIR, "dup-h1"));
      assertEquals("contentHash", byHash.matchKind());

      var notHeldFhir = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.of("fhir", "fhir-dup"),
              "http://hl7.org/fhir/dup", CodeSystemEntry.VERSION_STYLE_FHIR, "9.9.9"));
      assertEquals("versionNotHeld", notHeldFhir.reason());

      // A release observed again under a later declared version keeps one row; the later name, recorded on its
      // release event, still names it.
      catalog.recordIngestEvent(new CatalogStore.IngestEvent("renamed", "fhir-dup", "dup-h1", "ingest", "succeeded",
          "fhir-package", null, "4.0.2", "2024-01-15", null, "2024-03-01T00:00:00Z", null, "2024-03-01T00:00:00Z",
          null, "fd1b", null, "fhir"));
      var byEventName = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.of("fhir", "fhir-dup"),
              "http://hl7.org/fhir/dup", CodeSystemEntry.VERSION_STYLE_FHIR, "4.0.2"));
      assertEquals("dup-h1", byEventName.version().id());
      assertEquals("declaredVersion", byEventName.matchKind());
      assertFalse(byEventName.ambiguous());

      // SNOMED with US Edition + International Edition: edition-only URI, US edition URI, bare date, unknown edition, unknown date
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "SNOMEDCT", "SNOMED CT", null, "UMLS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("sct-us-2025", "SNOMEDCT", "US1000124_20250301", "2025-03-01",
          "2025-03-02T00:00:00Z", "UMLS", "subsumption", 1, 0, dir.resolve("s1.sqlite").toString(), "fs1", "open", "bioportal"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("sct-intl-2025", "SNOMEDCT", "2025AB", "2025-09-01",
          "2025-09-02T00:00:00Z", "UMLS", "subsumption", 1, 0, dir.resolve("s2.sqlite").toString(), "fs2", "open", "bioportal"));
      catalog.setTag("bioportal", "SNOMEDCT", CatalogStore.TAG_LATEST, "sct-intl-2025");

      var usOnly = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED,
              "http://snomed.info/sct/731000124108"));
      assertEquals("snomedEdition", usOnly.matchKind());
      assertEquals("sct-us-2025", usOnly.version().id());

      var usDated = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED,
              "http://snomed.info/sct/731000124108/version/20250301"));
      assertEquals("snomedEditionVersion", usDated.matchKind());
      assertEquals("sct-us-2025", usDated.version().id());

      var usWrongDate = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED,
              "http://snomed.info/sct/731000124108/version/20200101"));
      assertEquals("versionNotHeld", usWrongDate.reason());

      var otherEdition = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED,
              "http://snomed.info/sct/999000041000000102/version/20250301"));
      assertEquals("editionNotHeld", otherEdition.reason());

      var bareExact = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED, "2025AB"));
      assertEquals("declaredVersion", bareExact.matchKind());

      var bareCompactDate = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED, "20250901"));
      assertEquals("snomedDate", bareCompactDate.matchKind());
      assertEquals("sct-intl-2025", bareCompactDate.version().id());

      var bareMiss = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED, "1999AB"));
      assertEquals("versionNotHeld", bareMiss.reason());

      // OBO date exact declaredVersion, releasedAt fallback, and unheld miss
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "DOID", "Disease Ontology", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("doid-h1", "DOID", "v2025-alpha", "2025-04-10",
          "2025-04-11T00:00:00Z", "OWL", "subsumption", 1, 0, dir.resolve("doid.sqlite").toString(), "fdo", "open", "bioportal"));
      assertEquals("declaredVersion", assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("DOID"),
              "http://purl.obolibrary.org/obo/doid.owl", CodeSystemEntry.VERSION_STYLE_OBO_DATE, "v2025-alpha")).matchKind());
      assertEquals("normalizedOboDate", assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("DOID"),
              "http://purl.obolibrary.org/obo/doid.owl", CodeSystemEntry.VERSION_STYLE_OBO_DATE, "2025-04-10")).matchKind());
      assertEquals("versionNotHeld", assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("DOID"),
              "http://purl.obolibrary.org/obo/doid.owl", CodeSystemEntry.VERSION_STYLE_OBO_DATE, "2019-01-01")).reason());
    }
  }

  @Test
  void coversRegistryBatchValidationUnmappedAndFallbackPaths(@TempDir Path dir) throws Exception {
    Path snapNoNotation = dir.resolve("ncit.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(snapNoNotation.toString())) {
      s.initSchema();
      s.addConcept("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224", "Melanoma");
      s.materialize();
    }

    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("batch-cat.sqlite").toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "NCIT", "NCI Thesaurus", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("ncit-h1", "NCIT", "25.01d", "2025-01-27",
          "2025-01-28T00:00:00Z", "OWL", "subsumption", 1, 0, snapNoNotation.toString(), "fn", "open", "bioportal"));
      catalog.setTag("bioportal", "NCIT", CatalogStore.TAG_LATEST, "ncit-h1");
      // Ontology with no IRI should be skipped cleanly in list(true)
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "NOIRI", "No IRI", null, "OWL"));

      CodeSystemRegistry registry = CodeSystemRegistry.withCatalog(catalog);

      // Batch validation errors
      assertThrows(IllegalArgumentException.class, () -> registry.resolveBatch(null));
      assertThrows(IllegalArgumentException.class,
          () -> registry.resolveBatch(new CodeSystemRegistry.ResolveRequest(List.of(), List.of())));
      List<CodeSystemRegistry.FhirToCedarRequest> tooMany = java.util.Collections.nCopies(
          CodeSystemRegistry.MAX_BATCH_ITEMS + 1,
          new CodeSystemRegistry.FhirToCedarRequest("http://loinc.org", null, null));
      assertThrows(IllegalArgumentException.class,
          () -> registry.resolveBatch(new CodeSystemRegistry.ResolveRequest(tooMany, null)));

      // Mixed batch: null items, unmapped, codeNotFoundInRelease, IRI-fallback verification (no notation), cedarToFhir variants
      var batch = registry.resolveBatch(new CodeSystemRegistry.ResolveRequest(
          java.util.Arrays.asList(
              null,
              new CodeSystemRegistry.FhirToCedarRequest("http://unknown.example.org/cs", null, "X"),
              new CodeSystemRegistry.FhirToCedarRequest("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl", null, "C3224"),
              new CodeSystemRegistry.FhirToCedarRequest("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl", null, "C999999")),
          java.util.Arrays.asList(
              null,
              new CodeSystemRegistry.CedarToFhirRequest("bioportal", null, null, null, null),
              new CodeSystemRegistry.CedarToFhirRequest("bioportal", "UNKNOWN_ONTO", null, null, null),
              new CodeSystemRegistry.CedarToFhirRequest("bioportal", null, "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl",
                  null, "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224"),
              new CodeSystemRegistry.CedarToFhirRequest("bioportal", null, "http://purl.obolibrary.org/obo/ro.owl",
                  null, "http://purl.obolibrary.org/obo/RO_0000052"))));

      assertEquals("invalid", batch.fhirToCedar().get(0).status());
      assertEquals("unmapped", batch.fhirToCedar().get(1).status());
      assertEquals("unknownCodeSystem", batch.fhirToCedar().get(1).reason());
      // C3224 verified via deterministic IRI fallback when notation table has no row
      assertEquals("resolved", batch.fhirToCedar().get(2).status());
      assertEquals(Boolean.TRUE, batch.fhirToCedar().get(2).termVerified());
      assertEquals("Melanoma", batch.fhirToCedar().get(2).termLabel());
      // C999999 not found in release -> verified=false with codeNotFoundInRelease
      assertEquals("resolved", batch.fhirToCedar().get(3).status());
      assertEquals(Boolean.FALSE, batch.fhirToCedar().get(3).termVerified());
      assertEquals("codeNotFoundInRelease", batch.fhirToCedar().get(3).reason());

      assertEquals("invalid", batch.cedarToFhir().get(0).status());
      assertEquals("invalid", batch.cedarToFhir().get(1).status());
      assertEquals("missingSource", batch.cedarToFhir().get(1).reason());
      assertEquals("unmapped", batch.cedarToFhir().get(2).status());
      assertEquals("unknownSource", batch.cedarToFhir().get(2).reason());
      // NCIT lookup by sourceIri with codeFromNotation=false fallback (no notation row in snapshot)
      assertEquals("resolved", batch.cedarToFhir().get(3).status());
      assertEquals("C3224", batch.cedarToFhir().get(3).code());
      assertEquals("Melanoma", batch.cedarToFhir().get(3).display());
      assertEquals(Boolean.FALSE, batch.cedarToFhir().get(3).codeFromNotation());
      // Generic OBO lookup by sourceIri
      assertEquals("resolved", batch.cedarToFhir().get(4).status());
      assertEquals("obo-generic", batch.cedarToFhir().get(4).tier());
      assertEquals("RO:0000052", batch.cedarToFhir().get(4).code());

      var curatedOnly = registry.list(false);
      assertEquals(0, curatedOnly.catalogCount());
      var withCatalog = registry.list(true);
      assertEquals(0, withCatalog.catalogCount()); // NCIT is curated, NOIRI has no IRI

      // Invalid URI through registry.fhirToCedar, exact MAX_BATCH_ITEMS succeeds, cedarToFhir over-limit throws
      assertFalse(registry.registryVersion().isBlank());
      var invThroughRegistry = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest("#hacked", null, "X"));
      assertEquals("invalid", invThroughRegistry.status());
      assertEquals("relativeSystemUri", invThroughRegistry.reason());

      List<CodeSystemRegistry.FhirToCedarRequest> exactLimit = java.util.Collections.nCopies(
          CodeSystemRegistry.MAX_BATCH_ITEMS,
          new CodeSystemRegistry.FhirToCedarRequest("http://loinc.org", null, null));
      assertEquals(CodeSystemRegistry.MAX_BATCH_ITEMS,
          registry.resolveBatch(new CodeSystemRegistry.ResolveRequest(exactLimit, null)).fhirToCedar().size());
      List<CodeSystemRegistry.CedarToFhirRequest> tooManyC2f = java.util.Collections.nCopies(
          CodeSystemRegistry.MAX_BATCH_ITEMS + 1,
          new CodeSystemRegistry.CedarToFhirRequest("bioportal", "LOINC", null, null, null));
      assertThrows(IllegalArgumentException.class,
          () -> registry.resolveBatch(new CodeSystemRegistry.ResolveRequest(null, tooManyC2f)));

      // SNOMED International Edition refuses a catalog holding only US Edition
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "SNOMEDCT", "SNOMED CT", null, "UMLS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("sct-us-only", "SNOMEDCT", "US1000124_20250301", "2025-03-01",
          "2025-03-02T00:00:00Z", "UMLS", "subsumption", 1, 0, dir.resolve("s-us.sqlite").toString(), "fsus", "open", "bioportal"));
      var intlOnUsOnly = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED,
              "http://snomed.info/sct/900000000000207008/version/20250301"));
      assertEquals("editionNotHeld", intlOnUsOnly.reason());

      // Exact LOINC declaredVersion ("281") reports matchKind = "declaredVersion"
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "LOINC", "LOINC", null, "UMLS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("loinc-281", "LOINC", "281", "2025-08-01",
          "2025-08-02T00:00:00Z", "UMLS", "subsumption", 1, 0, dir.resolve("l281.sqlite").toString(), "fl281", "open", "bioportal"));
      var exactLoinc = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, org.metadatacenter.terms.store.SourceKey.bioPortal("LOINC"),
              "http://loinc.org", CodeSystemEntry.VERSION_STYLE_LOINC, "281"));
      assertEquals("declaredVersion", exactLoinc.matchKind());
      assertFalse(exactLoinc.ambiguous());

      // Multi-candidate shared IRI with unheld version pin prefers the held candidate to report heldVersions
      catalog.upsertOntology(new CatalogStore.OntologyInfo("fhir", "tho-dicom-dcim", "DICOM", null, "FHIR-JSON"));
      catalog.setOntologyIri("fhir", "tho-dicom-dcim", "http://dicom.nema.org/resources/ontology/DCM", null);
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("dcm-v1", "tho-dicom-dcim", "2023.1", "2023-01-23",
          "2026-01-01T00:00:00Z", "FHIR-JSON", "flat", 1, 0, dir.resolve("dcm.sqlite").toString(), "fdcm", "open", "fhir"));
      var unheldMulti = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://dicom.nema.org/resources/ontology/DCM", "9999.9", "110150"));
      assertEquals("unheld", unheldMulti.status());
      assertEquals("fhir", unheldMulti.sourceSystem());
      assertTrue(unheldMulti.sourceHeld());
      assertEquals(1, java.util.Objects.requireNonNull(unheldMulti.heldVersions()).size());
    }
  }
}
