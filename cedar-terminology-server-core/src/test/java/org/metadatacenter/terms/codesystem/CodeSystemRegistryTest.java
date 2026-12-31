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

  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  void aCallerCanSupplyItsOwnAliasesAndPreferAnAuthorityAmongHeldSources() throws Exception {
    String uri = "https://example.org/shared";
    String alias = "urn:example:alternate";
    var entry = new CodeSystemEntry(uri, List.of(alias), "Example", "Owner", "alpha", "EX", uri, uri + "#",
        CodeSystemEntry.CODE_STYLE_HASH_FRAGMENT, CodeSystemEntry.VERSION_STYLE_EXACT, CodeSystemEntry.TIER_CURATED);
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      for (String system : List.of("alpha", "beta")) {
        catalog.upsertOntology(new CatalogStore.OntologyInfo(system, "EX", "Example", uri, "OWL"));
        catalog.setOntologyIri(system, "EX", uri, null);
        catalog.addSnapshot(new CatalogStore.SnapshotInfo("held", "EX", "1", "2026-01-01",
            "2026-01-01T00:00:00Z", "OWL", "flat", 1, 0, "unused", "hash", "open", system));
        catalog.setTag(system, "EX", CatalogStore.TAG_LATEST, "held");
      }
      var defaults = CodeSystemRegistry.withCatalog(catalog);
      assertEquals("ambiguous", defaults.resolveSystemCode(uri, null, null).status());
      assertEquals(2, defaults.lookupSource(null, null, uri, "held").ambiguousSources().size());
      var preferred = CodeSystemRegistry.withCatalog(catalog, "custom", List.of(), "beta");
      assertEquals("beta", preferred.resolveSystemCode(uri, null, null).sourceSystem());
      var custom = CodeSystemRegistry.withCatalog(catalog, "custom", List.of(entry), "beta");
      assertEquals("custom", custom.registryVersion());
      assertEquals("alpha", custom.resolveSystemCode(uri, null, null).sourceSystem());
      assertEquals(uri, custom.resolveSystemCode(alias, null, null).canonicalSystem());
      assertEquals(entry, custom.lookupSource(null, null, alias, "held").entry());
      assertEquals("unmapped", defaults.resolveSystemCode(alias, null, null).status());
    }
  }

  @Test
  void systemUriParserSplitsInlineVersionsAndRefusesRelativeOrConflictingUris() {
    var split = assertInstanceOf(CodeSystemRegistry.ParsedSystemUri.class,
        CodeSystemRegistry.parseSystemUri("http://example.org/vocab/religion|2.1", null));
    assertEquals("http://example.org/vocab/religion", split.system());
    assertEquals("2.1", split.version());
    assertTrue(split.inlineVersion());

    var matchingExplicit = assertInstanceOf(CodeSystemRegistry.ParsedSystemUri.class,
        CodeSystemRegistry.parseSystemUri("http://example.org/vocab/roles|4.0.1", "4.0.1"));
    assertEquals("4.0.1", matchingExplicit.version());

    var conflict = assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class,
        CodeSystemRegistry.parseSystemUri("http://loinc.org|2.81", "2.36"));
    assertEquals("conflictingVersion", conflict.reason());

    for (String bad : List.of("#hacked", "sample-security-structural-roles", "", "   ", "http://bad host/x", "http://example.org/x#frag")) {
      assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class, CodeSystemRegistry.parseSystemUri(bad, null), "should reject: " + bad);
    }

    var urn = assertInstanceOf(CodeSystemRegistry.ParsedSystemUri.class,
        CodeSystemRegistry.parseSystemUri("urn:oid:2.16.840.1.113883.3.26.1.1", null));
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
  void curatedRegistryResolvesMajorAuthoritiesAliasesUcumAndObo() throws Exception {
    CodeSystemRegistry registry = CodeSystemRegistry.loadDefault();
    assertNotNull(registry.registryVersion());
    assertTrue(registry.curatedEntries().size() >= 30);

    // NCIt via OID alias
    var ncit = registry.resolveSystemCode("urn:oid:2.16.840.1.113883.3.26.1.1", null, "C3224");
    assertEquals("resolvedUnheld", ncit.status());
    assertEquals("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl", ncit.canonicalSystem());
    assertEquals("bioportal", ncit.sourceSystem());
    assertEquals("NCIT", ncit.sourceAcronym());
    assertEquals("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224", ncit.termIri());

    // UCUM with special characters round-trips cleanly through CodeSystemEntry
    var ucum = registry.resolveSystemCode("http://unitsofmeasure.org", null, "mg/dL");
    assertEquals("http://unitsofmeasure.org#mg%2FdL", ucum.termIri());
    var ucumEntry = registry.entryFor("external", "UCUM", null).orElseThrow();
    assertEquals("http://unitsofmeasure.org", ucumEntry.canonicalSystem());
    assertEquals("mg/dL", ucumEntry.iriToCode(ucum.termIri()));

    // HPO OBO CURIE round-trip (accepts HP:0001250, HP_0001250, or 0001250)
    for (String form : List.of("HP:0001250", "HP_0001250", "0001250")) {
      var hp = registry.resolveSystemCode("http://purl.obolibrary.org/obo/hp.owl", null, form);
      assertEquals("http://purl.obolibrary.org/obo/HP_0001250", hp.termIri());
    }
    var hpEntry = registry.entryFor("bioportal", "HP", null).orElseThrow();
    assertEquals("http://purl.obolibrary.org/obo/hp.owl", hpEntry.canonicalSystem());
    assertEquals("HP:0001250", hpEntry.iriToCode("http://purl.obolibrary.org/obo/HP_0001250"));

    // Generic OBO fallback for unlisted OBO Foundry ontology
    var bfo = registry.resolveSystemCode("http://purl.obolibrary.org/obo/bfo.owl", null, "BFO:0000001");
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

      // BioPortal stores LOINC declared_version as "281" while callers request "2.81"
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
      var loinc281 = registry.resolveSystemCode("http://loinc.org|2.81", null, "29463-7");
      assertEquals("resolved", loinc281.status());
      assertEquals("loinc-hash-281", java.util.Objects.requireNonNull(loinc281.version()).id());
      assertEquals("normalizedLoincVersion", loinc281.versionMatchKind());
      assertEquals("Body weight", loinc281.termLabel());
      assertEquals(Boolean.TRUE, loinc281.termVerified());

      // LOINC 2.36 is NOT held -> explicit unheld with heldVersions, null version!
      var loinc236 = registry.resolveSystemCode("http://loinc.org", "2.36", "29463-7");
      assertEquals("unheld", loinc236.status());
      assertTrue(loinc236.sourceHeld());
      assertNull(loinc236.version());
      assertEquals("versionNotHeld", loinc236.reason());
      var held = java.util.Objects.requireNonNull(loinc236.heldVersions());
      assertEquals(1, held.size());
      assertEquals("loinc-hash-281", held.get(0).id());

      // SNOMED US Edition refused (editionNotHeld), International Edition resolves
      var sctUs = registry.resolveSystemCode("http://snomed.info/sct",
          "http://snomed.info/sct/731000124108/version/20240901", "73211009");
      assertEquals("unheld", sctUs.status());
      assertEquals("editionNotHeld", sctUs.reason());
      assertNull(sctUs.version());

      var sctIntl = registry.resolveSystemCode("http://snomed.info/sct",
          "http://snomed.info/sct/900000000000207008/version/20250901", "73211009");
      assertEquals("resolved", sctIntl.status());
      assertEquals("sct-intl-20250901", java.util.Objects.requireNonNull(sctIntl.version()).id());
      assertEquals(Boolean.TRUE, sctIntl.termVerified());

      // OBO date normalization: bare YYYY-MM-DD and full PURL both match "releases/2025-05-06"
      var hpBareDate = registry.resolveSystemCode("http://purl.obolibrary.org/obo/hp.owl", "2025-05-06", "HP:0001250");
      assertEquals("resolved", hpBareDate.status());
      assertEquals("hp-hash-2025", java.util.Objects.requireNonNull(hpBareDate.version()).id());

      var hpFullPurl = registry.resolveSystemCode("http://purl.obolibrary.org/obo/hp.owl",
          "http://purl.obolibrary.org/obo/hp/releases/2025-05-06/hp.owl", "HP:0001250");
      assertEquals("resolved", hpFullPurl.status());
      assertEquals("hp-hash-2025", java.util.Objects.requireNonNull(hpFullPurl.version()).id());
    }
  }

  @Test
  void tier2CatalogResolvesIngestedVocabulariesAndSharedIriCoexistence(@TempDir Path dir) throws Exception {
    Path agroSnap = dir.resolve("agro.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(agroSnap.toString())) {
      s.initSchema();
      s.addConcept("http://aims.fao.org/aos/agrovoc#c_1", "Agriculture");
      s.addNotations(List.of(new SnapshotStore.NotationRow(
          "http://aims.fao.org/aos/agrovoc#c_1", "skos:notation", "c_1")));
      s.materialize();
    }

    Path dicomOlsSnap = dir.resolve("dicom_ols.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(dicomOlsSnap.toString())) {
      s.initSchema();
      s.addConcept("http://dicom.nema.org/resources/ontology/DCM#110150", "Application Activity");
      s.addNotations(List.of(new SnapshotStore.NotationRow(
          "http://dicom.nema.org/resources/ontology/DCM#110150", "skos:notation", "110150")));
      s.materialize();
    }

    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();

      catalog.upsertOntology(new CatalogStore.OntologyInfo("agroportal", "AGROVOC", "AGROVOC", null, "SKOS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("agrovoc-hash-21", "AGROVOC", "2.1", "2024-11-01",
          "2026-12-18T00:00:00Z", "SKOS", "flat", 1, 0, agroSnap.toString(), "fag", "open", "agroportal"));
      catalog.setTag("agroportal", "AGROVOC", CatalogStore.TAG_LATEST, "agrovoc-hash-21");
      catalog.setOntologyIri("agroportal", "AGROVOC", "http://aims.fao.org/aos/agrovoc", null);

      // Only ols:dcm is held (bioportal:DCM is not held) -> Tier 1 falls through to held Tier 2!
      catalog.upsertOntology(new CatalogStore.OntologyInfo("ols", "dcm", "DICOM Controlled Terminology", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("dcm-ols-hash", "dcm", "2023.1.20230123", "2023-01-23",
          "2026-12-18T00:00:00Z", "OWL", "flat", 1, 0, dicomOlsSnap.toString(), "fdcm", "open", "ols"));
      catalog.setTag("ols", "dcm", CatalogStore.TAG_LATEST, "dcm-ols-hash");
      catalog.setOntologyIri("ols", "dcm", "http://dicom.nema.org/resources/ontology/DCM", null);

      try (CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("agroportal:*", "ols:*"))) {
        CodeSystemRegistry registry = CodeSystemRegistry.withProvider(provider);

        var agro = registry.resolveSystemCode("http://aims.fao.org/aos/agrovoc|2.1", null, "c_1");
        assertEquals("resolved", agro.status());
        assertEquals("agroportal", agro.sourceSystem());
        assertEquals("AGROVOC", agro.sourceAcronym());
        assertEquals("catalog", agro.tier());
        assertEquals("agrovoc-hash-21", java.util.Objects.requireNonNull(agro.version()).id());
        assertEquals("Agriculture", agro.termLabel());
        assertEquals(Boolean.TRUE, agro.termVerified());

        // Shared DICOM IRI resolves to held ols:dcm when bioportal:DCM is unheld
        var dcm = registry.resolveSystemCode("http://dicom.nema.org/resources/ontology/DCM", null, "110150");
        assertEquals("resolved", dcm.status());
        assertEquals("ols", dcm.sourceSystem());
        assertEquals("dcm", dcm.sourceAcronym());
        assertEquals("Application Activity", dcm.termLabel());
      }
    }
  }

  @Test
  void coversSystemUriParserAndCodeSystemEntryEdgeCases() {
    assertEquals("missingSystemUri", assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class, CodeSystemRegistry.parseSystemUri(null, null)).reason());
    assertEquals("missingSystemUri", assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class, CodeSystemRegistry.parseSystemUri("|2.1", null)).reason());
    assertEquals("invalidVersion", assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class,
        CodeSystemRegistry.parseSystemUri("http://loinc.org|  ", "2.81")).reason());

    assertEquals("invalidSystemUri", assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class, CodeSystemRegistry.parseSystemUri("http://loinc.org/\u0007bad", null)).reason());
    assertEquals("invalidSystemUri", assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class, CodeSystemRegistry.parseSystemUri("http://[bad-uri", null)).reason());
    assertEquals("invalidSystemUri", assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class, CodeSystemRegistry.parseSystemUri("http:///no-host", null)).reason());
    assertEquals("invalidSystemUri", assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class, CodeSystemRegistry.parseSystemUri("https:///no-host", null)).reason());
    assertEquals("invalidSystemUri", assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class, CodeSystemRegistry.parseSystemUri("urn:bad", null)).reason());
    assertEquals("invalidSystemUri", assertInstanceOf(CodeSystemRegistry.InvalidSystemUri.class, CodeSystemRegistry.parseSystemUri("custom:", null)).reason());
    var customValid = assertInstanceOf(CodeSystemRegistry.ParsedSystemUri.class, CodeSystemRegistry.parseSystemUri("custom:foo/bar", null));
    assertEquals("custom:foo/bar", customValid.system());

    CodeSystemEntry defaults = new CodeSystemEntry(
        "http://example.org/cs", List.of(), "Ex", "Org", "", "EX", null, "http://example.org/cs/", "", "", "");
    assertEquals(List.of(), defaults.aliases());
    assertEquals("bioportal", defaults.sourceSystem());
    assertEquals(CodeSystemEntry.CODE_STYLE_HASH_FRAGMENT, defaults.codeStyle());
    assertEquals(CodeSystemEntry.VERSION_STYLE_EXACT, defaults.versionStyle());
    assertEquals(CodeSystemEntry.TIER_CURATED, defaults.tier());

    assertNull(defaults.iriToCode(null));
    assertNull(defaults.iriToCode("   "));
    assertNull(defaults.iriToCode("http://example.org/cs/"));
    assertEquals("a b+c", defaults.iriToCode("http://example.org/cs/a%20b+c"));
    assertEquals("x/y", defaults.iriToCode("http://example.org/cs#x%2Fy"));
    assertNull(defaults.iriToCode("http://other.org/cs#z"));
    assertEquals("%ZZ", CodeSystemEntry.decodeCode("%ZZ"));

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
    CodeSystemEntry catHash = CodeSystemEntry.fromCatalog("http://example.org/cs#", "ols", "ols-ex", "  ");
    assertEquals("http://example.org/cs#", catHash.iriPrefix());
    assertEquals("ols-ex", catHash.name());
    assertEquals("OLS", catHash.authority());
  }

  @Test
  void coversVersionResolverBranchesAndAmbiguity(@TempDir Path dir) throws Exception {
    var noCat = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
        CodeSystemVersionResolver.resolve(null, SourceKey.bioPortal("LOINC"),
            "http://loinc.org", CodeSystemEntry.VERSION_STYLE_LOINC, "2.81"));
    assertEquals("sourceNotHeld", noCat.reason());

    try (CatalogStore catalog = CatalogStore.openFile(dir.resolve("ver-catalog.sqlite").toString())) {
      catalog.initSchema();

      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "EMPTY", "Empty", null, "OWL"));
      assertEquals("sourceNotHeld", assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("EMPTY"),
              "http://example.org/empty", CodeSystemEntry.VERSION_STYLE_EXACT, "1.0")).reason());

      // Superseded snapshot still resolves by exact content hash
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "OLD", "Old", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("old-hash-1", "OLD", "1.0", "2020-01-01",
          "2020-01-02T00:00:00Z", "OWL", "flat", 1, 0, dir.resolve("missing.sqlite").toString(), "same-raw", "open", "bioportal"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("new-hash-2", "OLD", "1.0", "2020-01-01",
          "2020-02-02T00:00:00Z", "OWL", "flat", 1, 0, dir.resolve("missing2.sqlite").toString(), "same-raw", "open", "bioportal"));
      assertTrue(catalog.isSuperseded("old-hash-1", "bioportal", "OLD"));
      var bySupersededHash = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("OLD"),
              "http://example.org/old", CodeSystemEntry.VERSION_STYLE_EXACT, "old-hash-1"));
      assertEquals("contentHash", bySupersededHash.matchKind());

      // Exact source with duplicate declaredVersion (ambiguous=true) + ISO releaseDate match + contentHash match
      catalog.upsertOntology(new CatalogStore.OntologyInfo("ols", "ols-dup", "Dup", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("dup-h1", "ols-dup", "4.0.1", "2024-01-15",
          "2024-01-16T00:00:00Z", "OWL", "flat", 1, 0, dir.resolve("d1.sqlite").toString(), "fd1", "open", "ols"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("dup-h2", "ols-dup", "4.0.1", "2024-02-20",
          "2024-02-21T00:00:00Z", "OWL", "flat", 1, 0, dir.resolve("d2.sqlite").toString(), "fd2", "open", "ols"));
      catalog.setTag("ols", "ols-dup", CatalogStore.TAG_LATEST, "dup-h2");

      var dupRes = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.of("ols", "ols-dup"),
              "http://example.org/dup", CodeSystemEntry.VERSION_STYLE_EXACT, "4.0.1"));
      assertTrue(dupRes.ambiguous());
      assertEquals("dup-h2", dupRes.version().id());
      assertEquals("declaredVersion", dupRes.matchKind());

      var byDate = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.of("ols", "ols-dup"),
              "http://example.org/dup", CodeSystemEntry.VERSION_STYLE_EXACT, "2024-01-15"));
      assertEquals("releaseDate", byDate.matchKind());
      assertEquals("dup-h1", byDate.version().id());

      var byHash = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.of("ols", "ols-dup"),
              "http://example.org/dup", CodeSystemEntry.VERSION_STYLE_EXACT, "dup-h1"));
      assertEquals("contentHash", byHash.matchKind());

      var notHeld = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.of("ols", "ols-dup"),
              "http://example.org/dup", CodeSystemEntry.VERSION_STYLE_EXACT, "9.9.9"));
      assertEquals("versionNotHeld", notHeld.reason());

      catalog.recordIngestEvent(new CatalogStore.IngestEvent("renamed", "ols-dup", "dup-h1", "ingest", "succeeded",
          "ols", null, "4.0.2", "2024-01-15", null, "2024-03-01T00:00:00Z", null, "2024-03-01T00:00:00Z",
          null, "fd1b", null, "ols"));
      var byEventName = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.of("ols", "ols-dup"),
              "http://example.org/dup", CodeSystemEntry.VERSION_STYLE_EXACT, "4.0.2"));
      assertEquals("dup-h1", byEventName.version().id());
      assertEquals("declaredVersion", byEventName.matchKind());
      assertFalse(byEventName.ambiguous());

      // SNOMED with US Edition + International Edition
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "SNOMEDCT", "SNOMED CT", null, "UMLS"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("sct-us-2025", "SNOMEDCT", "US1000124_20250301", "2025-03-01",
          "2025-03-02T00:00:00Z", "UMLS", "subsumption", 1, 0, dir.resolve("s1.sqlite").toString(), "fs1", "open", "bioportal"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("sct-intl-2025", "SNOMEDCT", "2025AB", "2025-09-01",
          "2025-09-02T00:00:00Z", "UMLS", "subsumption", 1, 0, dir.resolve("s2.sqlite").toString(), "fs2", "open", "bioportal"));
      catalog.setTag("bioportal", "SNOMEDCT", CatalogStore.TAG_LATEST, "sct-intl-2025");

      var usOnly = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED,
              "http://snomed.info/sct/731000124108"));
      assertEquals("snomedEdition", usOnly.matchKind());
      assertEquals("sct-us-2025", usOnly.version().id());

      var usDated = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED,
              "http://snomed.info/sct/731000124108/version/20250301"));
      assertEquals("snomedEditionVersion", usDated.matchKind());
      assertEquals("sct-us-2025", usDated.version().id());

      var usWrongDate = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED,
              "http://snomed.info/sct/731000124108/version/20200101"));
      assertEquals("versionNotHeld", usWrongDate.reason());

      var otherEdition = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED,
              "http://snomed.info/sct/999000041000000102/version/20250301"));
      assertEquals("editionNotHeld", otherEdition.reason());

      var bareExact = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED, "2025AB"));
      assertEquals("declaredVersion", bareExact.matchKind());

      var bareCompactDate = assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED, "20250901"));
      assertEquals("snomedDate", bareCompactDate.matchKind());
      assertEquals("sct-intl-2025", bareCompactDate.version().id());

      var bareMiss = assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("SNOMEDCT"),
              "http://snomed.info/sct", CodeSystemEntry.VERSION_STYLE_SNOMED, "1999AB"));
      assertEquals("versionNotHeld", bareMiss.reason());

      // OBO date exact declaredVersion, releasedAt fallback, and unheld miss
      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "DOID", "Disease Ontology", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("doid-h1", "DOID", "v2025-alpha", "2025-04-10",
          "2025-04-11T00:00:00Z", "OWL", "subsumption", 1, 0, dir.resolve("doid.sqlite").toString(), "fdo", "open", "bioportal"));
      assertEquals("declaredVersion", assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("DOID"),
              "http://purl.obolibrary.org/obo/doid.owl", CodeSystemEntry.VERSION_STYLE_OBO_DATE, "v2025-alpha")).matchKind());
      assertEquals("normalizedOboDate", assertInstanceOf(CodeSystemVersionResolver.Resolved.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("DOID"),
              "http://purl.obolibrary.org/obo/doid.owl", CodeSystemEntry.VERSION_STYLE_OBO_DATE, "2025-04-10")).matchKind());
      assertEquals("versionNotHeld", assertInstanceOf(CodeSystemVersionResolver.Unheld.class,
          CodeSystemVersionResolver.resolve(catalog, SourceKey.bioPortal("DOID"),
              "http://purl.obolibrary.org/obo/doid.owl", CodeSystemEntry.VERSION_STYLE_OBO_DATE, "2019-01-01")).reason());
    }
  }

  @Test
  void coversRegistryUnmappedAndFallbackPaths(@TempDir Path dir) throws Exception {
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

      CodeSystemRegistry registry = CodeSystemRegistry.withCatalog(catalog);
      assertFalse(registry.registryVersion().isBlank());

      var unknown = registry.resolveSystemCode("http://unknown.example.org/cs", null, "X");
      assertEquals("unmapped", unknown.status());
      assertEquals("unknownCodeSystem", unknown.reason());

      var foundByDerivedIri = registry.resolveSystemCode("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl", null, "C3224");
      assertEquals("resolved", foundByDerivedIri.status());
      assertEquals(Boolean.TRUE, foundByDerivedIri.termVerified());
      assertEquals("Melanoma", foundByDerivedIri.termLabel());

      var missingCode = registry.resolveSystemCode("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl", null, "C999999");
      assertEquals("unmapped", missingCode.status());
      assertNull(missingCode.termIri());
      assertEquals(Boolean.FALSE, missingCode.termVerified());
      assertEquals("codeNotFoundInRelease", missingCode.reason());

      var invThroughRegistry = registry.resolveSystemCode("#hacked", null, "X");
      assertEquals("invalid", invThroughRegistry.status());
      assertEquals("relativeSystemUri", invThroughRegistry.reason());

      // Multi-candidate shared IRI with unheld version pin prefers the held candidate to report heldVersions
      catalog.upsertOntology(new CatalogStore.OntologyInfo("ols", "dcm", "DICOM", null, "OWL"));
      catalog.setOntologyIri("ols", "dcm", "http://dicom.nema.org/resources/ontology/DCM", null);
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("dcm-v1", "dcm", "2023.1", "2023-01-23",
          "2026-01-01T00:00:00Z", "OWL", "flat", 1, 0, dir.resolve("dcm.sqlite").toString(), "fdcm", "open", "ols"));
      var unheldMulti = registry.resolveSystemCode("http://dicom.nema.org/resources/ontology/DCM", "9999.9", "110150");
      assertEquals("unheld", unheldMulti.status());
      assertEquals("ols", unheldMulti.sourceSystem());
      assertTrue(unheldMulti.sourceHeld());
      assertEquals(1, java.util.Objects.requireNonNull(unheldMulti.heldVersions()).size());
    }
  }

  @Test
  void honorsPinsFrozenIdentityRenameAndAbsentFiles(@TempDir Path dir) throws Exception {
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
      catalog.upsertOntology(new CatalogStore.OntologyInfo("ols", slug, "Test CS", oldUri, "OWL"));
      catalog.setOntologyIri("ols", slug, oldUri, null);
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(id1, slug, "one", "2025-01-01",
          "2025-01-02T00:00:00Z", "OWL", "flat", 1, 0, snap1.toString(), "h1", "open", "ols"));
      catalog.recordSnapshotIdentity("ols", slug, id1, new CatalogStore.SnapshotIdentity("Test CS", oldUri, null));
      catalog.setTag("ols", slug, CatalogStore.TAG_LATEST, id1);

      CodeSystemRegistry registry = CodeSystemRegistry.withCatalog(catalog);

      // Missing explicit codeMapping returns status=unavailable
      var missingMap = registry.resolveSystemCode(oldUri, id1, "ABC",
          CodeMapping.Requested.read(JSON.valueToTree(absent)));
      assertEquals("unavailable", missingMap.status());
      assertEquals("codeMappingUnavailable", missingMap.reason());
      assertNull(missingMap.termIri());
      assertEquals(Boolean.FALSE, missingMap.termVerified());

      // Rename canonical IRI on the source while id1 stays frozen under oldUri
      catalog.setOntologyIri("ols", slug, nextUri, null);

      var forwardAfterRename = registry.resolveSystemCode(oldUri, id1, "ABC");
      assertEquals("resolved", forwardAfterRename.status());
      assertEquals(oldUri, forwardAfterRename.sourceIri());
      assertEquals(id1, java.util.Objects.requireNonNull(forwardAfterRename.version()).id());
      assertEquals(oldUri + "#ABC", forwardAfterRename.termIri());
      assertEquals(Boolean.TRUE, forwardAfterRename.termVerified());

      // Lookup with nextUri for old id1 must NOT resolve id1 under nextUri
      assertNotEquals("resolved", registry.resolveSystemCode(nextUri, id1, "ABC").status());

      // Register id2 under nextUri; historical oldUri must NOT resolve id2
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(id2, slug, "two", "2026-01-01",
          "2026-01-02T00:00:00Z", "OWL", "flat", 1, 0, snap2.toString(), "h2", "open", "ols"));
      catalog.recordSnapshotIdentity("ols", slug, id2, new CatalogStore.SnapshotIdentity("Test CS", nextUri, null));
      catalog.setTag("ols", slug, CatalogStore.TAG_LATEST, id2);

      assertNotEquals("resolved", registry.resolveSystemCode(oldUri, id2, "ABC").status());
      assertEquals("resolved", registry.resolveSystemCode(oldUri, id1, "ABC").status());
      assertEquals("resolved", registry.resolveSystemCode(nextUri, id2, "ABC").status());

      // Absent snapshot file on disk fails closed
      java.nio.file.Files.delete(snap1);
      var absentForward = registry.resolveSystemCode(oldUri, id1, "ABC");
      assertEquals("unavailable", absentForward.status());
      assertEquals("snapshotUnavailable", absentForward.reason());
      assertNull(absentForward.termIri());
      assertEquals(Boolean.FALSE, absentForward.termVerified());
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

      var loincAlias = registry.resolveSystemCode("http://loinc.org|2.82", null, "29463-7");
      assertEquals("resolved", loincAlias.status());
      assertEquals("loinc-v", java.util.Objects.requireNonNull(loincAlias.version()).id());
      assertEquals(Boolean.TRUE, loincAlias.termVerified());

      var sctAlias = registry.resolveSystemCode("http://snomed.info/sct",
          "http://snomed.info/sct/900000000000207008/version/20251001", "73211009");
      assertEquals("resolved", sctAlias.status());
      assertEquals("sct-v", java.util.Objects.requireNonNull(sctAlias.version()).id());
      assertEquals(Boolean.TRUE, sctAlias.termVerified());

      var hpAlias = registry.resolveSystemCode("http://purl.obolibrary.org/obo/hp.owl", "2025-06-01", "HP:0001250");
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
    List<List<String>> labels = List.of(
        List.of("US_20250301", SCT_US),
        List.of("us_20250301", SCT_US),
        List.of("US1000124_20250301", SCT_US),
        List.of("US Edition 20250301", SCT_US),
        List.of(SCT_US + "_20250301", SCT_US),
        List.of(SCT + SCT_US + "/version/20250301", SCT_US),
        List.of(SCT_UK + "_20250301", SCT_UK),
        List.of(SCT + SCT_UK + "/version/20250301", SCT_UK),
        List.of("https://snomed.info/sct/" + SCT_UK, SCT_UK),
        List.of(SCT_ES + "_20250301", SCT_ES),
        List.of("20250301", SCT_INT),
        List.of("2025-03-01", SCT_INT),
        List.of("2025AB", SCT_INT),
        List.of("INT_20250301", SCT_INT),
        List.of("20250301120000", SCT_INT),
        List.of("SnomedCT_InternationalRF2_PRODUCTION_20250301T120000Z", SCT_INT),
        List.of(SCT_INT + "_20250301", SCT_INT),
        List.of(SCT + SCT_INT + "/version/20250301", SCT_INT),
        List.of("US_" + SCT_UK + "_20250301", SCT_UK),
        List.of("INT_" + SCT_UK + "_20250301", SCT_UK),
        List.of("US_" + SCT_INT + "_20250301", SCT_INT),
        List.of("INT_" + SCT_US + "_20250301", SCT_US),
        List.of(SCT_US + "_" + SCT_INT + "_20250301", ""),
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
      assertEquals("ambiguousSourceIri", registry.resolveSystemCode(alias, null, null).reason());
      for (String acronym : List.of("MESH", "MDM")) {
        String id = catalog.resolveLatest(acronym).orElseThrow().versionId();
        assertEquals(acronym, registry.resolveSystemCode(alias, id, null).sourceAcronym());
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
      var amb = registry.resolveSystemCode(sharedIri, v1, "C1");
      assertEquals("ambiguous", amb.status());
      assertEquals("ambiguousSourceIri", amb.reason());
      assertNull(amb.termIri());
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
          catalog.recordIngestEvent(new CatalogStore.IngestEvent("event", "EX", aliasOnNewest ? "new" : "old",
              "ingest", "succeeded", "bioportal", 3, "shared", null, null, "2026-01-01T00:00:00Z",
              null, "2026-01-01T00:00:00Z", null, "third", null, "bioportal"));
          var selected = catalog.resolveRelease("bioportal", "EX", new ReleaseSelector.Declared("shared"))
              .orElseThrow();
          assertEquals("new", selected.snapshot().versionId());
          assertEquals(2, selected.candidates());
          for (String style : List.of(CodeSystemEntry.VERSION_STYLE_SNOMED, CodeSystemEntry.VERSION_STYLE_LOINC,
              CodeSystemEntry.VERSION_STYLE_OBO_DATE, CodeSystemEntry.VERSION_STYLE_EXACT)) {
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
      var wrong = registry.resolveSystemCode(purl + "hp.owl", null, code);
      assertNull(wrong.termIri());
      assertEquals("unmapped", wrong.status());
    }
    var hpEntry = registry.entryFor("bioportal", "HP", null).orElseThrow();
    assertNull(hpEntry.iriToCode(purl + "NCBITaxon_9606"));
    var taxonEntry = registry.entryFor("bioportal", "NCBITAXON", null).orElseThrow();
    assertEquals("NCBITaxon:9606", taxonEntry.iriToCode(purl + "NCBITaxon_9606"));

    var fbbt = registry.resolveSystemCode(purl + "fbbt.owl", null, "FBbt:0001");
    assertEquals("FB-BT", fbbt.sourceAcronym());
    assertEquals(purl + "FBbt_0001", fbbt.termIri());
    var mixed = registry.entryFor("bioportal", "FB-BT", purl + "fbbt.owl").orElseThrow();
    assertTrue(mixed.acceptsTerm(purl + "FBbt_0001"));
    assertFalse(mixed.acceptsTerm(purl + "FBBT_0001"));
    assertEquals("FBbt:0001", mixed.iriToCode(purl + "FBbt_0001"));
  }

  private static final String SWAPPED = "https://vocab.example.org/swapped";
  private static final String ALPHA = SWAPPED + "#alpha";
  private static final String BETA = SWAPPED + "#beta";
  private static final String OLDER = "3".repeat(64);
  private static final String NEWER = "4".repeat(64);

  private static CodeSystemRegistry swappedCodes(CatalogStore catalog, Path dir, @Nullable String declared)
      throws Exception {
    catalog.initSchema();
    catalog.upsertOntology(new CatalogStore.OntologyInfo("ols", "swapped", "Swapped", null, "OWL"));
    catalog.setOntologyIri("ols", "swapped", SWAPPED, null);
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
          "OWL", "flat", 2, 0, file.toString(), "file-" + id, "open", "ols"));
    }
    catalog.setTag("ols", "swapped", CatalogStore.TAG_LATEST, NEWER);
    return CodeSystemRegistry.withCatalog(catalog);
  }

  private static CodeMapping resolveOlderAlphaMapping(CodeSystemRegistry registry) throws Exception {
    var resolved = registry.resolveSystemCode(SWAPPED, OLDER, "10");
    assertEquals("resolved", resolved.status());
    assertEquals(ALPHA, resolved.termIri());
    CodeMapping saved = java.util.Objects.requireNonNull(resolved.codeMapping());
    assertEquals(OLDER, saved.release());
    return saved;
  }

  @Test
  void savedCodeMappingRoundTripsAPinThatThePublisherVersionCannotIdentify(@TempDir Path dir) throws Exception {
    for (String declared : java.util.Arrays.asList(null, "1.0")) {
      try (CatalogStore catalog = CatalogStore.openInMemory()) {
        var registry = swappedCodes(catalog, dir, declared);
        String context = "publisher version " + declared;
        CodeMapping saved = resolveOlderAlphaMapping(registry);
        assertEquals(BETA, registry.resolveSystemCode(SWAPPED, NEWER, "10").termIri(), context);

        var triple = registry.resolveSystemCode(SWAPPED, declared, "10");
        if ("resolved".equals(triple.status())) {
          assertTrue(declared == null ? "latest".equals(triple.versionMatchKind())
              : Boolean.TRUE.equals(triple.versionAmbiguous()), context);
        }

        CodeMapping.Requested whole = CodeMapping.Requested.read(JSON.readTree(JSON.writeValueAsString(saved)));
        CodeMapping.Requested id = CodeMapping.Requested.read(JSON.valueToTree(saved.id()));
        for (var imported : List.of(
            registry.resolveSystemCode(SWAPPED, null, "10", whole),
            registry.resolveSystemCode(SWAPPED, saved.release(), "10", whole),
            registry.resolveSystemCode(SWAPPED, saved.release(), "10", id))) {
          assertEquals("resolved", imported.status(), context);
          assertEquals("ols", imported.sourceSystem(), context);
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
  void savedCodeMappingNeverYieldsATermFromAConflictingVersion(@TempDir Path dir) throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      var registry = swappedCodes(catalog, dir, "1.0");
      CodeMapping saved = resolveOlderAlphaMapping(registry);
      CodeMapping.Requested whole = CodeMapping.Requested.read(JSON.valueToTree(saved));
      CodeMapping.Requested id = CodeMapping.Requested.read(JSON.valueToTree(saved.id()));

      assertEquals("conflictingVersion", registry.resolveSystemCode(SWAPPED + "|" + NEWER, OLDER, "10", whole).reason());
      for (CodeMapping.Requested mapping : List.of(whole, id)) {
        for (var res : List.of(
            registry.resolveSystemCode(SWAPPED, NEWER, "10", mapping),
            registry.resolveSystemCode(SWAPPED + "|" + NEWER, null, "10", mapping),
            registry.resolveSystemCode(SWAPPED, "9.9", "10", mapping))) {
          assertNotEquals("resolved", res.status());
          assertNull(res.termIri());
        }
        var shared = registry.resolveSystemCode(SWAPPED, "1.0", "10", mapping);
        assertTrue(shared.termIri() == null || ALPHA.equals(shared.termIri()));
      }
      var byIdOnly = registry.resolveSystemCode(SWAPPED, null, "10", id);
      assertTrue(byIdOnly.termIri() == null || ALPHA.equals(byIdOnly.termIri()));
    }
  }

  @Test
  void wholeCodeMappingDisambiguatesSharedPublisherVersion(@TempDir Path dir) throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      var registry = swappedCodes(catalog, dir, "1.0");
      CodeMapping olderMap = resolveOlderAlphaMapping(registry);
      CodeMapping.Requested whole = CodeMapping.Requested.read(JSON.valueToTree(olderMap));

      var plain = registry.resolveSystemCode(SWAPPED, "1.0", "10");
      assertEquals("resolved", plain.status());
      assertEquals(Boolean.TRUE, plain.versionAmbiguous());
      assertEquals(NEWER, java.util.Objects.requireNonNull(plain.version()).id());

      var disambiguated = registry.resolveSystemCode(SWAPPED, "1.0", "10", whole);
      assertEquals("resolved", disambiguated.status());
      assertEquals(Boolean.FALSE, disambiguated.versionAmbiguous());
      assertEquals(OLDER, java.util.Objects.requireNonNull(disambiguated.version()).id());
      assertEquals(ALPHA, disambiguated.termIri());
    }
  }

  @Test
  void genomicsCanonicalAliasesResolveToExpectedAuthorities() throws Exception {
    var registry = CodeSystemRegistry.loadDefault();
    var hp = registry.resolveSystemCode("http://human-phenotype-ontology.org", null, "HP:0001250");
    assertEquals("bioportal", hp.sourceSystem());
    assertEquals("HP", hp.sourceAcronym());
    assertEquals("http://purl.obolibrary.org/obo/hp.owl", hp.canonicalSystem());
    assertEquals("http://purl.obolibrary.org/obo/HP_0001250", hp.termIri());

    var so = registry.resolveSystemCode("http://www.sequenceontology.org", null, "SO:0001583");
    assertEquals("bioportal", so.sourceSystem());
    assertEquals("SO", so.sourceAcronym());
    assertEquals("http://purl.obolibrary.org/obo/so.owl", so.canonicalSystem());
    assertEquals("http://purl.obolibrary.org/obo/SO_0001583", so.termIri());

    var dbsnp = registry.resolveSystemCode("http://www.ncbi.nlm.nih.gov/projects/SNP", null, "rs121913529");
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

    // Default (verifyUnheldLive=false): verifier is never called.
    var defaultResp = registry.resolveSystemCode("http://snomed.info/sct", null, "73211009", null, false);
    assertEquals(0, calls.get());
    assertEquals("resolvedUnheld", defaultResp.status());
    assertEquals(Boolean.FALSE, defaultResp.termVerified());

    // Opt-in verifyUnheldLive=true: verifies unpinned SNOMED live, rejects nonexistent, skips version-pinned.
    var found = registry.resolveSystemCode("http://snomed.info/sct", null, "73211009", null, true);
    var missing = registry.resolveSystemCode("http://snomed.info/sct", null, "9999999999", null, true);
    var unavailable = registry.resolveSystemCode("http://snomed.info/sct", null, "503", null, true);
    var pinned = registry.resolveSystemCode("http://snomed.info/sct",
        "http://snomed.info/sct/731000124108/version/20250901", "73211009", null, true);
    assertEquals(3, calls.get());

    assertEquals("resolvedUnheld", found.status());
    assertEquals("Diabetes mellitus", found.termLabel());
    assertEquals(Boolean.TRUE, found.termVerified());
    assertEquals("liveBioPortal", found.matchedBy());
    assertEquals("verifiedLiveBioPortal", found.reason());
    assertFalse(found.sourceHeld());

    assertEquals("unmapped", missing.status());
    assertEquals(Boolean.FALSE, missing.termVerified());
    assertEquals("codeNotFoundInLiveSource", missing.reason());

    assertEquals("resolvedUnheld", unavailable.status());
    assertEquals(Boolean.FALSE, unavailable.termVerified());
    assertEquals("liveVerificationUnavailable", unavailable.reason());

    assertEquals("unheld", pinned.status());
    assertNull(pinned.termIri());
    assertEquals(Boolean.FALSE, pinned.termVerified());
  }
}
