package org.metadatacenter.terms.codesystem;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.TermIdentifiers;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
  void theCodesASearchAcceptsAreThoseOfTheReviewedRegistry() throws Exception {
    Map<String, String> reviewed = new HashMap<>();
    for (CodeSystemEntry entry : CodeSystemRegistry.loadDefault().curatedEntries()) {
      if (entry.sourceSystem().equals("bioportal") && entry.codeStyle().equals("suffix")) {
        reviewed.put(entry.sourceAcronym(), entry.iriPrefix());
      }
    }
    assertEquals(reviewed, TermIdentifiers.CODE_PREFIXES);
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
    assertEquals("invalidVersion", assertInstanceOf(FhirCanonical.Invalid.class,
        FhirCanonical.parse("http://loinc.org|  ", "2.81")).reason());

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
    assertNull(oboEntry.iriToCode("http://purl.obolibrary.org/obo/NCBITaxon_9606"));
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
      assertEquals("unmapped", batch.fhirToCedar().get(3).status());
      assertNull(batch.fhirToCedar().get(3).termIri());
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

  @Test
  void honorsPinsFrozenIdentityRenameConflictsAndAbsentFilesInBothDirections(@TempDir Path dir) throws Exception {
    String oldUri = "https://vocab.example.org/test";
    String nextUri = "https://next.example.org/test";
    String slug = "ext-vocab.example.org-test";
    String absent = "a".repeat(64);
    String id1 = "1".repeat(64);
    String id2 = "2".repeat(64);

    Path snap1 = dir.resolve("snap1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(snap1.toString())) {
      s.initSchema();
      s.addConcept(oldUri + "#ABC", "Alpha");
      s.replaceNotations(List.of(new SnapshotStore.NotationRow(oldUri + "#ABC", "skos:notation", "ABC")),
          "captured", true, "2025");
      s.materialize();
    }
    Path snap2 = dir.resolve("snap2.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(snap2.toString())) {
      s.initSchema();
      s.addConcept(nextUri + "#ABC", "Alpha Renamed");
      s.replaceNotations(List.of(new SnapshotStore.NotationRow(nextUri + "#ABC", "skos:notation", "ABC")),
          "captured", true, "2026");
      s.materialize();
    }

    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("fhir", slug, "Test CS", oldUri, "FHIR-JSON"));
      catalog.setOntologyIri("fhir", slug, oldUri, null);
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(id1, slug, "one", "2025-01-01",
          "2025-01-02T00:00:00Z", "FHIR-JSON", "flat", 1, 0, snap1.toString(), "h1", "open", "fhir"));
      catalog.recordSnapshotIdentity("fhir", slug, id1, new CatalogStore.SnapshotIdentity("Test CS", oldUri, null));
      catalog.setTag("fhir", slug, CatalogStore.TAG_LATEST, id1);

      CodeSystemRegistry registry = CodeSystemRegistry.withCatalog(catalog);

      // 1. Missing explicit release in cedarToFhir fails closed (never derives a code)
      var missingReverse = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "fhir", slug, oldUri, absent, oldUri + "#ABC"));
      assertEquals("unheld", missingReverse.status());
      assertEquals("versionNotHeld", missingReverse.reason());
      assertNull(missingReverse.code());
      assertNull(missingReverse.display());
      assertNull(missingReverse.codeFromNotation());

      // 2. Missing explicit codeMapping in fhirToCedar returns status=unavailable (not resolved)
      var missingMap = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          oldUri, id1, "ABC", new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(absent)));
      assertEquals("unavailable", missingMap.status());
      assertEquals("codeMappingUnavailable", missingMap.reason());
      assertNull(missingMap.termIri());
      assertEquals(Boolean.FALSE, missingMap.termVerified());

      // 3. Conflicting sourceIri with matching (sourceSystem, acronym) is rejected
      var wrongSource = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "fhir", slug, "https://other.example.org/", id1, oldUri + "#ABC"));
      assertEquals("invalid", wrongSource.status());
      assertEquals("sourceIdentityConflict", wrongSource.reason());
      assertNull(wrongSource.code());

      // 4. Rename canonical IRI on the source while id1 stays frozen under oldUri
      catalog.setOntologyIri("fhir", slug, nextUri, null);

      // Reverse with frozen oldUri succeeds and reports frozen oldUri (NOT nextUri)
      var reverseAfterRename = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "fhir", slug, oldUri, id1, oldUri + "#ABC"));
      assertEquals("resolved", reverseAfterRename.status());
      assertEquals(oldUri, reverseAfterRename.sourceIri());
      assertEquals(oldUri, reverseAfterRename.canonicalSystem());
      assertEquals("ABC", reverseAfterRename.code());
      assertEquals("Alpha", reverseAfterRename.display());

      // Reverse with no sourceIri also reports frozen oldUri for pinned id1
      var reverseNoIri = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "fhir", slug, null, id1, oldUri + "#ABC"));
      assertEquals("resolved", reverseNoIri.status());
      assertEquals(oldUri, reverseNoIri.canonicalSystem());

      // Reverse with renamed nextUri for old pinned id1 conflicts with id1's frozen identity
      var reverseWithNewIri = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "fhir", slug, nextUri, id1, oldUri + "#ABC"));
      assertEquals("invalid", reverseWithNewIri.status());
      assertEquals("sourceIdentityConflict", reverseWithNewIri.reason());

      // Forward historical URI lookup resolves pinned id1 after rename
      var forwardAfterRename = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(oldUri, id1, "ABC"));
      assertEquals("resolved", forwardAfterRename.status());
      assertEquals(oldUri, forwardAfterRename.sourceIri());
      assertEquals(id1, java.util.Objects.requireNonNull(forwardAfterRename.version()).id());
      assertEquals(oldUri + "#ABC", forwardAfterRename.termIri());
      assertEquals(Boolean.TRUE, forwardAfterRename.termVerified());

      // Forward lookup with nextUri for old id1 must NOT resolve id1 under nextUri
      var forwardMismatch = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(nextUri, id1, "ABC"));
      assertNotEquals("resolved", forwardMismatch.status());

      // Register id2 under nextUri; historical oldUri must NOT resolve id2
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(id2, slug, "two", "2026-01-01",
          "2026-01-02T00:00:00Z", "FHIR-JSON", "flat", 1, 0, snap2.toString(), "h2", "open", "fhir"));
      catalog.recordSnapshotIdentity("fhir", slug, id2, new CatalogStore.SnapshotIdentity("Test CS", nextUri, null));
      catalog.setTag("fhir", slug, CatalogStore.TAG_LATEST, id2);

      assertNotEquals("resolved",
          registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(oldUri, id2, "ABC")).status());
      assertEquals("resolved",
          registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(oldUri, id1, "ABC")).status());
      assertEquals("resolved",
          registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(nextUri, id2, "ABC")).status());

      // 5. Absent snapshot file on disk fails closed in both directions without derived codes
      java.nio.file.Files.delete(snap1);
      var absentForward = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(oldUri, id1, "ABC"));
      assertEquals("unavailable", absentForward.status());
      assertEquals("snapshotUnavailable", absentForward.reason());
      assertNull(absentForward.termIri());
      assertEquals(Boolean.FALSE, absentForward.termVerified());

      var absentReverse = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "fhir", slug, oldUri, id1, oldUri + "#ABC"));
      assertEquals("unavailable", absentReverse.status());
      assertEquals("snapshotUnavailable", absentReverse.reason());
      assertNull(absentReverse.code());
      assertNull(absentReverse.display());
    }
  }

  @Test
  void unifiesEventAliasResolutionAcrossSnomedLoincOboAndGeneric(@TempDir Path dir) throws Exception {
    Path loincSnap = dir.resolve("loinc.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(loincSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.bioontology.org/ontology/LNC/29463-7", "Body weight");
      s.replaceNotations(List.of(new SnapshotStore.NotationRow(
          "http://purl.bioontology.org/ontology/LNC/29463-7", "skos:notation", "29463-7")), "captured", true, "2025");
      s.materialize();
    }
    Path snomedSnap = dir.resolve("snomed.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(snomedSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.bioontology.org/ontology/SNOMEDCT/73211009", "Diabetes mellitus");
      s.replaceNotations(List.of(new SnapshotStore.NotationRow(
          "http://purl.bioontology.org/ontology/SNOMEDCT/73211009", "skos:notation", "73211009")), "captured", true, "2025");
      s.materialize();
    }
    Path hpSnap = dir.resolve("hp.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(hpSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.obolibrary.org/obo/HP_0001250", "Seizure");
      s.replaceNotations(List.of(new SnapshotStore.NotationRow(
          "http://purl.obolibrary.org/obo/HP_0001250", "oboInOwl:id", "HP:0001250")), "captured", true, "2025");
      s.materialize();
    }

    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();

      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "LOINC", "LOINC", null, "UMLS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("loinc-v", "LOINC", "281", "2025-08-01",
          "2025-08-02T00:00:00Z", "UMLS", "flat", 1, 0, loincSnap.toString(), "f1", "open", "bioportal"));
      catalog.setTag("bioportal", "LOINC", CatalogStore.TAG_LATEST, "loinc-v");
      catalog.recordIngestEvent(new CatalogStore.IngestEvent("e-loinc-2", "LOINC", "loinc-v", "ingest", "succeeded",
          "bioportal", 2, "282", "2025-09-01", "2025-09-01", "2025-09-02T00:00:00Z", null,
          "2025-09-02T00:00:00Z", null, "f1b", null, "bioportal"));

      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "SNOMEDCT", "SNOMED CT", null, "UMLS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("sct-v", "SNOMEDCT", "20250901", "2025-09-01",
          "2025-09-02T00:00:00Z", "UMLS", "flat", 1, 0, snomedSnap.toString(), "f2", "open", "bioportal"));
      catalog.setTag("bioportal", "SNOMEDCT", CatalogStore.TAG_LATEST, "sct-v");
      catalog.recordIngestEvent(new CatalogStore.IngestEvent("e-sct-2", "SNOMEDCT", "sct-v", "ingest", "succeeded",
          "bioportal", 2, "20251001", "2025-10-01", "2025-10-01", "2025-10-02T00:00:00Z", null,
          "2025-10-02T00:00:00Z", null, "f2b", null, "bioportal"));

      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "HP", "HPO", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("hp-v", "HP", "releases/2025-05-06", "2025-05-06",
          "2025-05-07T00:00:00Z", "OWL", "flat", 1, 0, hpSnap.toString(), "f3", "open", "bioportal"));
      catalog.setTag("bioportal", "HP", CatalogStore.TAG_LATEST, "hp-v");
      catalog.recordIngestEvent(new CatalogStore.IngestEvent("e-hp-2", "HP", "hp-v", "ingest", "succeeded",
          "bioportal", 2, "releases/2025-06-01", "2025-06-01", "2025-06-01", "2025-06-02T00:00:00Z", null,
          "2025-06-02T00:00:00Z", null, "f3b", null, "bioportal"));

      CodeSystemRegistry registry = CodeSystemRegistry.withCatalog(catalog);

      // LOINC normalized alias on event ("282" -> "2.82")
      var loincAlias = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest("http://loinc.org|2.82", null, "29463-7"));
      assertEquals("resolved", loincAlias.status());
      assertEquals("loinc-v", java.util.Objects.requireNonNull(loincAlias.version()).id());
      assertEquals(Boolean.TRUE, loincAlias.termVerified());

      // SNOMED International edition alias on event ("20251001")
      var sctAlias = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://snomed.info/sct", "http://snomed.info/sct/900000000000207008/version/20251001", "73211009"));
      assertEquals("resolved", sctAlias.status());
      assertEquals("sct-v", java.util.Objects.requireNonNull(sctAlias.version()).id());
      assertEquals(Boolean.TRUE, sctAlias.termVerified());

      // OBO date alias on event ("releases/2025-06-01" -> "2025-06-01")
      var hpAlias = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          "http://purl.obolibrary.org/obo/hp.owl", "2025-06-01", "HP:0001250"));
      assertEquals("resolved", hpAlias.status());
      assertEquals("hp-v", java.util.Objects.requireNonNull(hpAlias.version()).id());
      assertEquals(Boolean.TRUE, hpAlias.termVerified());
    }
  }

  private static final String SCT = "http://snomed.info/sct/";
  private static final String SCT_INT = CodeSystemVersionResolver.SNOMED_INTERNATIONAL_EDITION;
  private static final String SCT_US = CodeSystemVersionResolver.SNOMED_US_EDITION;
  private static final String SCT_UK = "999000041000000102";
  private static final String SCT_ES = "449081005";

  private static void addSnomed(CatalogStore catalog, String id, String declared, String released) throws Exception {
    catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "SNOMEDCT", "SNOMED CT", null, "UMLS"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(id, "SNOMEDCT", declared, released,
        released + "T12:00:00Z", "UMLS", "flat", 1, 0, id + ".sqlite", "file-" + id, "open", "bioportal"));
  }

  private static void addSnomedAlias(CatalogStore catalog, String id, String declared, String released)
      throws Exception {
    catalog.recordIngestEvent(new CatalogStore.IngestEvent("event-" + id, "SNOMEDCT", id, "ingest", "succeeded",
        "bioportal", 2, declared, released, released, "2026-01-01T00:00:00Z", null,
        "2026-01-01T00:00:00Z", null, "alias-" + id, null, "bioportal"));
  }

  /** The match kind and release of a held version, or the reason it is not held. */
  private static String snomedOutcome(CatalogStore catalog, String requested) throws Exception {
    var result = CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("SNOMEDCT"),
        "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED, requested);
    if (result instanceof CodeSystemVersionResolver.Resolved r) {
      return r.matchKind() + ":" + r.version().id() + (r.ambiguous() ? ":ambiguous" : "");
    }
    return assertInstanceOf(CodeSystemVersionResolver.Unheld.class, result).reason();
  }

  @Test
  void snomedEditionUriSelectsOnlyAReleaseOfThatEdition() {
    // Each label is the only release held. The second value is the one edition it may satisfy, "" for none.
    List<List<String>> labels = List.of(
        // US conventions
        List.of("US_20250301", SCT_US),
        List.of("us_20250301", SCT_US),
        List.of("US1000124_20250301", SCT_US),
        List.of("US Edition 20250301", SCT_US),
        List.of(SCT_US + "_20250301", SCT_US),
        List.of(SCT + SCT_US + "/version/20250301", SCT_US),
        // Other editions, by identifier and by full URI
        List.of(SCT_UK + "_20250301", SCT_UK),
        List.of(SCT + SCT_UK + "/version/20250301", SCT_UK),
        List.of("https://snomed.info/sct/" + SCT_UK, SCT_UK),
        List.of(SCT_ES + "_20250301", SCT_ES),
        // International conventions: labels that name no edition, and labels that name this one
        List.of("20250301", SCT_INT),
        List.of("2025-03-01", SCT_INT),
        List.of("2025AB", SCT_INT),
        List.of("INT_20250301", SCT_INT),
        List.of("20250301120000", SCT_INT),
        List.of("SnomedCT_InternationalRF2_PRODUCTION_20250301T120000Z", SCT_INT),
        List.of(SCT_INT + "_20250301", SCT_INT),
        List.of(SCT + SCT_INT + "/version/20250301", SCT_INT),
        // An edition identifier outranks a prefix. Two identifiers settle nothing.
        List.of("US_" + SCT_UK + "_20250301", SCT_UK),
        List.of("INT_" + SCT_UK + "_20250301", SCT_UK),
        List.of("US_" + SCT_INT + "_20250301", SCT_INT),
        List.of("INT_" + SCT_US + "_20250301", SCT_US),
        List.of(SCT_US + "_" + SCT_INT + "_20250301", ""),
        // A longer identifier that contains a known one
        List.of("1" + SCT_US + "_20250301", "1" + SCT_US));
    List<org.junit.jupiter.api.function.Executable> checks = new java.util.ArrayList<>();
    for (List<String> row : labels) {
      for (String edition : List.of(SCT_INT, SCT_US, SCT_UK, SCT_ES)) {
        for (boolean dated : List.of(true, false)) {
          String request = SCT + edition + (dated ? "/version/20250301" : "");
          String expected = !edition.equals(row.get(1)) ? "editionNotHeld"
              : (dated ? "snomedEditionVersion:only" : "snomedEdition:only");
          checks.add(() -> {
            try (CatalogStore catalog = CatalogStore.openInMemory()) {
              catalog.initSchema();
              addSnomed(catalog, "only", row.get(0), "2025-03-01");
              assertEquals(expected, snomedOutcome(catalog, request), row.get(0) + " for " + request);
            }
          });
        }
      }
    }
    // Part of a date, a namespace or an identifier is not an edition.
    for (List<String> row : List.of(List.of("20250301", "2025"), List.of("20250301", "20250301"),
        List.of("US1000124_20250301", "1000124"), List.of(SCT_UK + "_20250301", "999000041"))) {
      checks.add(() -> {
        try (CatalogStore catalog = CatalogStore.openInMemory()) {
          catalog.initSchema();
          addSnomed(catalog, "only", row.get(0), "2025-03-01");
          assertEquals("editionNotHeld", snomedOutcome(catalog, SCT + row.get(1)), row.toString());
        }
      });
    }
    assertAll(checks);
  }

  @Test
  void snomedInternationalUriIgnoresOtherEditionsHeldBesideIt() throws Exception {
    for (String other : List.of("US_20251001", SCT_UK + "_20251001")) {
      try (CatalogStore catalog = CatalogStore.openInMemory()) {
        catalog.initSchema();
        addSnomed(catalog, "intl", "20250901", "2025-09-01");
        addSnomed(catalog, "other", other, "2025-10-01");
        assertEquals("snomedEdition:intl", snomedOutcome(catalog, SCT + SCT_INT), other);
        assertEquals("snomedEditionVersion:intl", snomedOutcome(catalog, SCT + SCT_INT + "/version/20250901"), other);
        assertEquals("versionNotHeld", snomedOutcome(catalog, SCT + SCT_INT + "/version/20251001"), other);
      }
    }
  }

  @Test
  void snomedRequestsThatNameNoEditionKeepTheirDateLabelAndHashMatches() throws Exception {
    String hash = "a".repeat(64);
    for (String label : List.of("US_20250301", SCT_UK + "_20250301", "20250301")) {
      try (CatalogStore catalog = CatalogStore.openInMemory()) {
        catalog.initSchema();
        addSnomed(catalog, hash, label, "2025-03-01");
        assertEquals("contentHash:" + hash, snomedOutcome(catalog, hash), label);
        assertEquals("declaredVersion:" + hash, snomedOutcome(catalog, label), label);
        assertEquals((label.equals("20250301") ? "declaredVersion:" : "snomedDate:") + hash,
            snomedOutcome(catalog, "20250301"), label);
        assertEquals("versionNotHeld", snomedOutcome(catalog, "b".repeat(64)), label);
      }
    }
    // A bare date shared by two editions stays flagged as ambiguous.
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      addSnomed(catalog, "intl", "INT_20250301", "2025-03-01");
      addSnomed(catalog, "us", "US_20250301", "2025-03-01");
      assertTrue(snomedOutcome(catalog, "20250301").endsWith(":ambiguous"));
      assertEquals("snomedEditionVersion:intl", snomedOutcome(catalog, SCT + SCT_INT + "/version/20250301"));
      assertEquals("snomedEditionVersion:us", snomedOutcome(catalog, SCT + SCT_US + "/version/20250301"));
    }
  }

  @Test
  void snomedEditionNamedByOneLabelOfAReleaseAppliesToItsUnmarkedLabels() throws Exception {
    // The snapshot row carries a bare date or no label. Its ingest event names another edition.
    for (String rowLabel : java.util.Arrays.asList("20250301", null)) {
      for (String alias : List.of("US_20250301", SCT_UK + "_20250301")) {
        try (CatalogStore catalog = CatalogStore.openInMemory()) {
          catalog.initSchema();
          addSnomed(catalog, "aliased", rowLabel, "2025-03-01");
          addSnomedAlias(catalog, "aliased", alias, "2025-03-01");
          String context = rowLabel + " with alias " + alias;
          String named = alias.startsWith("US_") ? SCT_US : SCT_UK;
          assertEquals("editionNotHeld", snomedOutcome(catalog, SCT + SCT_INT), context);
          assertEquals("editionNotHeld", snomedOutcome(catalog, SCT + SCT_INT + "/version/20250301"), context);
          assertEquals("snomedEditionVersion:aliased",
              snomedOutcome(catalog, SCT + named + "/version/20250301"), context);
        }
      }
    }
    // A release with no label at all keeps its International reading.
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      addSnomed(catalog, "unlabelled", null, "2025-03-01");
      assertEquals("snomedEditionVersion:unlabelled", snomedOutcome(catalog, SCT + SCT_INT + "/version/20250301"));
      assertEquals("editionNotHeld", snomedOutcome(catalog, SCT + SCT_US + "/version/20250301"));
    }
  }

  @Test
  void curatedAliasCannotHideAnEquallyQualifiedPeer(@TempDir Path dir) throws Exception {
    String alias = "http://id.nlm.nih.gov/mesh";
    try (var catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      for (String acronym : List.of("MESH", "MDM")) {
        String id = (acronym.equals("MDM") ? "1" : "2").repeat(64);
        catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, acronym, null, "OWL"));
        catalog.setOntologyIri(acronym, acronym.equals("MDM") ? alias : "http://purl.bioontology.org/ontology/MESH", null);
        catalog.addSnapshot(new CatalogStore.SnapshotInfo(id, acronym, "v", null, "2026", "OWL",
            "flat", 1, 0, dir.resolve(acronym).toString(), "h", "open"));
        catalog.setTag(acronym, "latest", id);
      }
      var registry = CodeSystemRegistry.withCatalog(catalog);
      assertEquals("ambiguousSourceIri", registry.fhirToCedar(
          new CodeSystemRegistry.FhirToCedarRequest(alias, null, null)).reason());
      assertEquals("ambiguousSourceIri", registry.cedarToFhir(
          new CodeSystemRegistry.CedarToFhirRequest("bioportal", null, alias, null, null)).reason());
      for (String acronym : List.of("MESH", "MDM")) {
        String id = catalog.resolveLatest(acronym).orElseThrow().versionId();
        assertEquals(acronym, registry.fhirToCedar(
            new CodeSystemRegistry.FhirToCedarRequest(alias, id, null)).sourceAcronym());
        var reversed = registry.cedarToFhir(
            new CodeSystemRegistry.CedarToFhirRequest("bioportal", null, alias, id, null));
        assertEquals("resolved", reversed.status());
        assertEquals(acronym, reversed.sourceAcronym());
      }
    }
  }

  @Test
  void ambiguousSharedIriAcrossSameAuthoritySourcesReturnsAmbiguousInsteadOfPickingFirst(@TempDir Path dir)
      throws Exception {
    String sharedIri = "https://example.org/shared-cs";
    String v1 = "9".repeat(64);
    Path snapA = dir.resolve("a.sqlite");
    Path snapB = dir.resolve("b.sqlite");
    for (Path p : List.of(snapA, snapB)) {
      try (SnapshotStore s = SnapshotStore.openFile(p.toString())) {
        s.initSchema();
        s.addConcept(sharedIri + "#C1", "Shared Term");
        s.replaceNotations(List.of(new SnapshotStore.NotationRow(sharedIri + "#C1", "skos:notation", "C1")),
            "captured", true, "2025");
        s.materialize();
      }
    }
    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      for (var pair : List.of(List.of("DUP-A", snapA.toString()), List.of("DUP-B", snapB.toString()))) {
        String acr = pair.get(0);
        catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", acr, acr, sharedIri, "OWL"));
        catalog.setOntologyIri("bioportal", acr, sharedIri, null);
        catalog.addSnapshot(new CatalogStore.SnapshotInfo(v1, acr, "1.0", "2025-01-01",
            "2025-01-02T00:00:00Z", "OWL", "flat", 1, 0, pair.get(1), "h-" + acr, "open", "bioportal"));
        catalog.recordSnapshotIdentity("bioportal", acr, v1, new CatalogStore.SnapshotIdentity(acr, sharedIri, null));
        catalog.setTag("bioportal", acr, CatalogStore.TAG_LATEST, v1);
      }

      CodeSystemRegistry registry = CodeSystemRegistry.withCatalog(catalog);

      // IRI-only cedarToFhir across two same-authority sources is explicitly ambiguous.
      var c2fAmb = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "bioportal", null, sharedIri, v1, sharedIri + "#C1"));
      assertEquals("ambiguous", c2fAmb.status());
      assertEquals("ambiguousSourceIri", c2fAmb.reason());
      assertNull(c2fAmb.code());

      // Supplying sourceAcronym disambiguates cleanly.
      var c2fScoped = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
          "bioportal", "DUP-B", sharedIri, v1, sharedIri + "#C1"));
      assertEquals("resolved", c2fScoped.status());
      assertEquals("DUP-B", c2fScoped.sourceAcronym());
      assertEquals("C1", c2fScoped.code());

      // fhirToCedar when two same-authority catalog sources both resolve the shared URI is explicitly ambiguous.
      var f2cAmb = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(sharedIri, v1, "C1"));
      assertEquals("ambiguous", f2cAmb.status());
      assertEquals("ambiguousSourceIri", f2cAmb.reason());
      assertNull(f2cAmb.termIri());
    }
  }

  @Test
  void competingAliasesAndLegacyLabelsUseLogicalReleaseOrderAcrossStyles(@TempDir Path dir) throws Exception {
    for (boolean aliasOnNewest : List.of(false, true)) {
      for (boolean newestArrivesFirst : List.of(false, true)) {
        var file = dir.resolve(aliasOnNewest + "-" + newestArrivesFirst + ".sqlite");
        try (CatalogStore catalog = CatalogStore.openFile(file.toString())) {
          catalog.initSchema();
          catalog.upsertOntology(new CatalogStore.OntologyInfo("EX", "Test", null, "OWL"));
          var key = SourceKey.of("bioportal", "EX");
          for (boolean newest : List.of(newestArrivesFirst, !newestArrivesFirst)) {
            String version = newest ? "new" : "old";
            String declared = newest == aliasOnNewest ? "other" : "shared";
            catalog.addSnapshot(new CatalogStore.SnapshotInfo(version, "EX", declared,
                newest ? "2025-12-01" : "2025-01-01", "2025-12-02T00:00:00Z", "OWL", "flat",
                1, 0, version + ".sqlite", version, "open"));
          }
          // The original label has no event row. The later alias has no historical map metadata.
          catalog.recordIngestEvent(new CatalogStore.IngestEvent("event", "EX", aliasOnNewest ? "new" : "old",
              "ingest", "succeeded", "bioportal", 3, "shared", null, null, "2026-01-01T00:00:00Z",
              null, "2026-01-01T00:00:00Z", null, "third", null, "bioportal"));
          var selected = catalog.resolveRelease("bioportal", "EX", new ReleaseSelector.Declared("shared"))
              .orElseThrow();
          assertEquals("new", selected.snapshot().versionId());
          assertEquals(2, selected.candidates());
          for (String style : List.of(CodeSystemEntry.VERSION_STYLE_SNOMED, CodeSystemEntry.VERSION_STYLE_LOINC,
              CodeSystemEntry.VERSION_STYLE_OBO_DATE, CodeSystemEntry.VERSION_STYLE_FHIR)) {
            var result = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
                CodeSystemVersionResolver.resolve(catalog, key, "https://example.org/ex", style, "shared"));
            assertTrue(result.ambiguous(), style);
            assertEquals("new", result.version().id(), style);
            assertEquals("shared", result.version().declaredVersion(), style);
            assertNull(result.notationMapDigest(), style);
          }
        }
      }
    }
  }

  @Test
  void oboConversionRequiresTheOwningSourceEvenWhenUnheld() throws Exception {
    var registry = CodeSystemRegistry.withCatalog(null);
    String purl = "http://purl.obolibrary.org/obo/";
    for (String code : List.of("NCBITaxon:9606", "NCBITaxon_9606", "HP:", "HP:NCBITaxon:9606")) {
      var wrong = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(purl + "hp.owl", null, code));
      assertNull(wrong.termIri());
      assertEquals("unmapped", wrong.status());
    }
    assertNull(registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
        "bioportal", "HP", null, null, purl + "NCBITaxon_9606")).code());
    assertEquals("NCBITaxon:9606", registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
        "bioportal", "NCBITAXON", null, null, purl + "NCBITaxon_9606")).code());
    var fbbt = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
        purl + "fbbt.owl", null, "FBbt:0001"));
    assertEquals("FB-BT", fbbt.sourceAcronym());
    assertEquals(purl + "FBbt_0001", fbbt.termIri());
    var mixed = registry.entryFor("bioportal", "FB-BT", purl + "fbbt.owl").orElseThrow();
    assertTrue(mixed.acceptsTerm(purl + "FBbt_0001"));
    assertFalse(mixed.acceptsTerm(purl + "FBBT_0001"));
    assertEquals("FBbt:0001", mixed.iriToCode(purl + "FBbt_0001"));
  }

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SWAPPED = "https://vocab.example.org/swapped";
  private static final String ALPHA = SWAPPED + "#alpha";
  private static final String BETA = SWAPPED + "#beta";
  private static final String OLDER = "3".repeat(64);
  private static final String NEWER = "4".repeat(64);

  /**
   * Two releases of one CodeSystem with the same declared version, or none. Code 10 names Alpha in the older release
   * and Beta in the newer one, which is the latest, so the term returned for code 10 identifies the release used.
   */
  private static CodeSystemRegistry swappedCodes(CatalogStore catalog, Path dir, @Nullable String declared)
      throws Exception {
    catalog.initSchema();
    catalog.upsertOntology(new CatalogStore.OntologyInfo("fhir", "swapped", "Swapped", null, "FHIR-JSON"));
    catalog.setOntologyIri("fhir", "swapped", SWAPPED, null);
    for (String id : List.of(OLDER, NEWER)) {
      boolean older = id.equals(OLDER);
      Path file = dir.resolve((older ? "older-" : "newer-") + declared + ".sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
        s.initSchema();
        s.addConcept(ALPHA, "Alpha");
        s.addConcept(BETA, "Beta");
        s.addNotations(List.of(
            new SnapshotStore.NotationRow(ALPHA, "skos:notation", older ? "10" : "20"),
            new SnapshotStore.NotationRow(BETA, "skos:notation", older ? "20" : "10")));
        s.materialize();
      }
      String released = older ? "2025-01-01" : "2026-01-01";
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(id, "swapped", declared, released, released + "T12:00:00Z",
          "FHIR-JSON", "flat", 2, 0, file.toString(), "file-" + id, "open", "fhir"));
    }
    catalog.setTag("fhir", "swapped", CatalogStore.TAG_LATEST, NEWER);
    return CodeSystemRegistry.withCatalog(catalog);
  }

  /** Exports Alpha from the older release and returns the code mapping a consumer keeps with the FHIR coding. */
  private static CodeMapping exportAlpha(CodeSystemRegistry registry, @Nullable String declared) throws Exception {
    var exported = registry.cedarToFhir(new CodeSystemRegistry.CedarToFhirRequest(
        "fhir", "swapped", null, OLDER, ALPHA));
    assertEquals("resolved", exported.status());
    assertEquals(SWAPPED, exported.canonicalSystem());
    assertEquals(declared, exported.version());
    assertEquals("10", exported.code());
    CodeMapping saved = java.util.Objects.requireNonNull(exported.codeMapping());
    assertEquals(OLDER, saved.release(), "the mapping carries the pin");
    return saved;
  }

  @Test
  void savedCodeMappingRoundTripsAPinThatThePublisherVersionCannotIdentify(@TempDir Path dir) throws Exception {
    for (String declared : java.util.Arrays.asList(null, "1.0")) {
      try (CatalogStore catalog = CatalogStore.openInMemory()) {
        var registry = swappedCodes(catalog, dir, declared);
        String context = "publisher version " + declared;
        CodeMapping saved = exportAlpha(registry, declared);
        assertEquals(BETA, registry.fhirToCedar(
            new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, NEWER, "10")).termIri(), context);

        // The FHIR triple alone may be refused. An answer must say that it is not an exact pin. Which release it
        // comes from is deliberately not asserted.
        var triple = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, declared, "10"));
        if ("resolved".equals(triple.status())) {
          assertTrue(declared == null ? "latest".equals(triple.versionMatchKind())
              : Boolean.TRUE.equals(triple.versionAmbiguous()), context);
        }

        JsonNode whole = JSON.readTree(JSON.writeValueAsString(saved));
        JsonNode id = JSON.valueToTree(saved.id());
        for (var request : List.of(
            new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, null, "10", whole),
            new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, saved.release(), "10", whole),
            new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, saved.release(), "10", id))) {
          var imported = registry.fhirToCedar(request);
          assertEquals("resolved", imported.status(), context);
          assertEquals("fhir", imported.sourceSystem(), context);
          assertEquals("swapped", imported.sourceAcronym(), context);
          assertEquals(OLDER, java.util.Objects.requireNonNull(imported.version()).id(), context);
          assertEquals(Boolean.FALSE, imported.versionAmbiguous(), context);
          assertEquals(ALPHA, imported.termIri(), context);
          assertEquals(Boolean.TRUE, imported.termVerified(), context);
          assertEquals(saved, imported.codeMapping(), context);
        }
      }
    }
  }

  @Test
  void mismatchedReleaseIsInvalidOnlyForItsOwnBatchItem(@TempDir Path dir) throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      var registry = swappedCodes(catalog, dir, "1.0");
      JsonNode saved = JSON.valueToTree(exportAlpha(registry, "1.0"));
      var batch = registry.resolveBatch(new CodeSystemRegistry.ResolveRequest(List.of(
          new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, OLDER, "10", saved),
          new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, NEWER, "10", saved),
          new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, NEWER, "10")),
          List.of(new CodeSystemRegistry.CedarToFhirRequest("fhir", "swapped", null, OLDER, ALPHA))));
      var results = batch.fhirToCedar();
      assertEquals(3, results.size());
      assertEquals(ALPHA, results.get(0).termIri());
      assertEquals("invalid", results.get(1).status());
      assertEquals("invalidCodeMapping", results.get(1).reason());
      assertNull(results.get(1).termIri());
      assertEquals(BETA, results.get(2).termIri());
      assertEquals("10", batch.cedarToFhir().get(0).code());
    }
  }

  /** A refused item has a status and no term. It must not abort the batch. */
  private static @Nullable String termUnlessRefused(
      CodeSystemRegistry registry, CodeSystemRegistry.FhirToCedarRequest request) throws Exception {
    var result = registry.fhirToCedar(request);
    assertEquals("resolved".equals(result.status()), result.termIri() != null, request.toString());
    return result.termIri();
  }

  @Test
  void savedCodeMappingNeverYieldsATermFromAConflictingVersion(@TempDir Path dir) throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      var registry = swappedCodes(catalog, dir, "1.0");
      CodeMapping saved = exportAlpha(registry, "1.0");
      JsonNode whole = JSON.valueToTree(saved);
      JsonNode id = JSON.valueToTree(saved.id());

      assertEquals("conflictingVersion", registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
          SWAPPED + "|" + NEWER, OLDER, "10", whole)).reason());
      for (JsonNode mapping : List.of(whole, id)) {
        // Another held release, given separately or inline, and a version that is not held.
        for (var request : List.of(
            new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, NEWER, "10", mapping),
            new CodeSystemRegistry.FhirToCedarRequest(SWAPPED + "|" + NEWER, null, "10", mapping),
            new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, "9.9", "10", mapping))) {
          assertNull(termUnlessRefused(registry, request), request.toString());
        }
        // The shared publisher version does not contradict the mapping. Refusal and the exact term are both safe.
        String term = termUnlessRefused(registry,
            new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, "1.0", "10", mapping));
        assertTrue(term == null || ALPHA.equals(term), "shared version returned " + term);
      }
      // An identifier alone does not carry its release.
      String term = termUnlessRefused(registry, new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, null, "10", id));
      assertTrue(term == null || ALPHA.equals(term), "identifier alone returned " + term);
    }
  }

  @Test
  void wholeCodeMappingDisambiguatesSharedPublisherVersion(@TempDir Path dir) throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      var registry = swappedCodes(catalog, dir, "1.0");
      CodeMapping olderMap = exportAlpha(registry, "1.0");
      JsonNode whole = JSON.valueToTree(olderMap);

      // Without the mapping, shared declared version "1.0" is ambiguous and defaults to the newer release.
      var plain = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, "1.0", "10"));
      assertEquals("resolved", plain.status());
      assertEquals(Boolean.TRUE, plain.versionAmbiguous());
      assertEquals(NEWER, plain.version().id());

      // With the whole mapping for the older release, "1.0" disambiguates cleanly to OLDER and ALPHA.
      var disambiguated = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(SWAPPED, "1.0", "10", whole));
      assertEquals("resolved", disambiguated.status());
      assertEquals(Boolean.FALSE, disambiguated.versionAmbiguous());
      assertEquals(OLDER, disambiguated.version().id());
      assertEquals(ALPHA, disambiguated.termIri());
    }
  }

  @Test
  void genomicsCanonicalAliasesResolveToExpectedAuthorities() throws Exception {
    var registry = CodeSystemRegistry.loadDefault();
    var hp = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
        "http://human-phenotype-ontology.org", null, "HP:0001250"));
    assertEquals("bioportal", hp.sourceSystem());
    assertEquals("HP", hp.sourceAcronym());
    assertEquals("http://purl.obolibrary.org/obo/hp.owl", hp.canonicalSystem());
    assertEquals("http://purl.obolibrary.org/obo/HP_0001250", hp.termIri());

    var so = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
        "http://www.sequenceontology.org", null, "SO:0001583"));
    assertEquals("bioportal", so.sourceSystem());
    assertEquals("SO", so.sourceAcronym());
    assertEquals("http://purl.obolibrary.org/obo/so.owl", so.canonicalSystem());
    assertEquals("http://purl.obolibrary.org/obo/SO_0001583", so.termIri());

    var dbsnp = registry.fhirToCedar(new CodeSystemRegistry.FhirToCedarRequest(
        "http://www.ncbi.nlm.nih.gov/projects/SNP", null, "rs121913529"));
    assertEquals("external", dbsnp.sourceSystem());
    assertEquals("DBSNP", dbsnp.sourceAcronym());
    assertEquals("http://www.ncbi.nlm.nih.gov/snp", dbsnp.canonicalSystem());
  }

  @Test
  void liveBioPortalVerificationChecksUnpinnedUnheldSnomedWithoutStoringSnapshots() throws Exception {
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    CodeSystemRegistry.LiveTermVerifier verifier = (acronym, iri) -> {
      calls.incrementAndGet();
      if ("SNOMEDCT".equals(acronym) && "http://purl.bioontology.org/ontology/SNOMEDCT/73211009".equals(iri)) {
        return CodeSystemRegistry.LiveTermVerifier.Verification.found("Diabetes mellitus", false);
      }
      if ("SNOMEDCT".equals(acronym) && "http://purl.bioontology.org/ontology/SNOMEDCT/503".equals(iri)) {
        return CodeSystemRegistry.LiveTermVerifier.Verification.unavailable("BioPortal HTTP 503.");
      }
      return CodeSystemRegistry.LiveTermVerifier.Verification.notFound();
    };
    CodeSystemRegistry registry = CodeSystemRegistry.withLiveVerifier(verifier);

    // Default (verifyUnheldLive absent/false): verifier is never called.
    var defaultResp = registry.resolveBatch(new CodeSystemRegistry.ResolveRequest(
        List.of(new CodeSystemRegistry.FhirToCedarRequest("http://snomed.info/sct", null, "73211009")), null));
    assertEquals(0, calls.get());
    assertEquals("resolvedUnheld", defaultResp.fhirToCedar().get(0).status());
    assertEquals(Boolean.FALSE, defaultResp.fhirToCedar().get(0).termVerified());

    // Opt-in verifyUnheldLive=true: verifies unpinned SNOMED live, rejects nonexistent, skips version-pinned.
    var liveResp = registry.resolveBatch(new CodeSystemRegistry.ResolveRequest(
        List.of(
            new CodeSystemRegistry.FhirToCedarRequest("http://snomed.info/sct", null, "73211009"),
            new CodeSystemRegistry.FhirToCedarRequest("http://snomed.info/sct", null, "9999999999"),
            new CodeSystemRegistry.FhirToCedarRequest("http://snomed.info/sct", null, "503"),
            new CodeSystemRegistry.FhirToCedarRequest("http://snomed.info/sct",
                "http://snomed.info/sct/731000124108/version/20250901", "73211009")),
        null, Boolean.TRUE));
    assertEquals(3, calls.get());

    var found = liveResp.fhirToCedar().get(0);
    assertEquals("resolvedUnheld", found.status());
    assertEquals("Diabetes mellitus", found.termLabel());
    assertEquals(Boolean.TRUE, found.termVerified());
    assertEquals("liveBioPortal", found.matchedBy());
    assertEquals("verifiedLiveBioPortal", found.reason());
    assertFalse(found.sourceHeld());

    var missing = liveResp.fhirToCedar().get(1);
    assertEquals("unmapped", missing.status());
    assertEquals(Boolean.FALSE, missing.termVerified());
    assertEquals("codeNotFoundInLiveSource", missing.reason());

    var unavailable = liveResp.fhirToCedar().get(2);
    assertEquals("resolvedUnheld", unavailable.status());
    assertEquals(Boolean.FALSE, unavailable.termVerified());
    assertEquals("liveVerificationUnavailable", unavailable.reason());

    var pinned = liveResp.fhirToCedar().get(3);
    assertEquals("unheld", pinned.status());
    assertNull(pinned.termIri());
    assertEquals(Boolean.FALSE, pinned.termVerified());
  }
}
