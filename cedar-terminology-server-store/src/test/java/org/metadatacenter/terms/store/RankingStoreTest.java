package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore.OntologyBasePrefix;
import org.metadatacenter.terms.store.CatalogStore.OntologyInfo;
import org.metadatacenter.terms.store.CatalogStore.OntologyPrior;
import org.metadatacenter.terms.store.CatalogStore.OntologySignal;
import org.metadatacenter.terms.store.CatalogStore.RankingSnapshot;
import org.metadatacenter.terms.store.CatalogStore.SignalFetchRun;
import org.metadatacenter.terms.store.CatalogStore.SnapshotInfo;
import org.metadatacenter.terms.store.SearchIndexStore.IndexHit;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedName;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedTerm;
import org.metadatacenter.terms.store.TermFoldComparator.Candidate;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RankingStoreTest {

  private static SnapshotInfo snapshot(String acronym, String versionId, int classes) {
    return new SnapshotInfo(versionId, acronym, "2026-01-01", "2026-01-01", "2026-01-02T00:00:00Z",
        "OWL", "subsumption", classes, classes, "/snapshots/" + acronym + ".sqlite", versionId, "open");
  }

  @Test
  public void signalsPrefixesPriorsAndRunsRoundTrip() throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      catalog.upsertOntology(new OntologyInfo("DOID", "Human Disease Ontology", null, "OWL"));
      catalog.upsertOntology(new OntologyInfo("NCIT", "NCI Thesaurus", null, "OWL"));
      catalog.setOntologyIri("DOID", "http://purl.obolibrary.org/obo/doid", "http://purl.obolibrary.org/obo/DOID_");
      catalog.setOntologyIri("NCIT", "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl",
          "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#");
      catalog.addSnapshot(snapshot("DOID", "v1", 19000), new CatalogStore.SnapshotProvenance("obofoundry", null, null));
      catalog.setTag("DOID", CatalogStore.TAG_LATEST, "v1");
      catalog.addSnapshot(snapshot("NCIT", "v2", 200000), new CatalogStore.SnapshotProvenance("bioportal", 42, null));
      catalog.setTag("NCIT", CatalogStore.TAG_LATEST, "v2");

      assertTrue(catalog.loadRankingSnapshot().isEmpty());
      assertTrue(catalog.latestPriorComputedAt().isEmpty());

      catalog.upsertSignals(List.of());
      catalog.upsertSignals(List.of(
          new OntologySignal("DOID", "bioportal", "portal_visits_monthly", "2026-10", 1200.0, "2026-12-11T00:00:00Z"),
          new OntologySignal("NCIT", "bioportal", "portal_visits_monthly", "2026-10", 50000.0, "2026-12-11T00:00:00Z"),
          new OntologySignal("DOID", "obofoundry", "obo_dashboard_score", "", 0.88, "2026-12-11T00:00:00Z")));
      // Upsert updates existing period cleanly.
      catalog.upsertSignals(List.of(
          new OntologySignal("DOID", "bioportal", "portal_visits_monthly", "2026-10", 1500.0, "2026-12-11T01:00:00Z")));

      assertEquals(3, catalog.loadSignals(null, null).size());
      List<OntologySignal> bpVisits = catalog.loadSignals("bioportal", "portal_visits_monthly");
      assertEquals(2, bpVisits.size());
      assertEquals(1500.0, bpVisits.get(0).value());

      catalog.replaceBasePrefixes("obo_dashboard", List.of(
          new OntologyBasePrefix("DOID", "http://purl.obolibrary.org/obo/DOID_", "obo_dashboard", "2026-12-11T00:00:00Z")));
      catalog.replaceBasePrefixes("raw_namespace", List.of(
          new OntologyBasePrefix("NCIT", "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#", "raw_namespace", "2026-12-11T00:00:00Z")));
      // Replacing one source leaves the other intact.
      catalog.replaceBasePrefixes("obo_dashboard", List.of(
          new OntologyBasePrefix("DOID", "http://purl.obolibrary.org/obo/DOID_", "obo_dashboard", "2026-12-11T02:00:00Z"),
          new OntologyBasePrefix("DOID", "https://purl.obolibrary.org/obo/DOID_", "obo_dashboard", "2026-12-11T02:00:00Z")));

      catalog.upsertPriors(List.of());
      catalog.upsertPriors(List.of(
          new OntologyPrior("DOID", 0.785, false, "{\"visits\":0.75}", "v1", "2026-12-11T01:00:00Z"),
          new OntologyPrior("NCIT", 0.912, false, "{\"visits\":0.95}", "v1", "2026-12-11T02:00:00Z")));

      RankingSnapshot snap = catalog.loadRankingSnapshot();
      assertFalse(snap.isEmpty());
      assertEquals("v1", snap.formulaVersion());
      assertEquals("2026-12-11T02:00:00Z", snap.computedAt());
      assertEquals(0.785, snap.priorOf("DOID").orElseThrow().priorScore());
      assertTrue(snap.priorOf("MISSING").isEmpty());
      assertEquals(Set.of("http://purl.obolibrary.org/obo/DOID_", "https://purl.obolibrary.org/obo/DOID_"),
          snap.basePrefixes().get("DOID"));
      assertEquals(Set.of("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#"),
          snap.basePrefixes().get("NCIT"));
      assertEquals("2026-12-11T02:00:00Z", catalog.latestPriorComputedAt().orElseThrow());

      catalog.recordSignalFetchRun(new SignalFetchRun(
          "run-1", "bioportal", "ontoportal_analytics", "ok", 1200,
          "2026-12-11T00:00:00Z", "2026-12-11T00:00:05Z", null));
      catalog.recordSignalFetchRun(new SignalFetchRun(
          "run-2", "agroportal", "ontoportal_analytics", "error", 0,
          "2026-12-11T00:01:00Z", "2026-12-11T00:01:02Z", "HTTP_401"));
      List<SignalFetchRun> runs = catalog.listSignalFetchRuns(10);
      assertEquals(2, runs.size());
      assertEquals("run-2", runs.get(0).id());
      assertEquals("HTTP_401", runs.get(0).errorType());

      var meta = catalog.listOntologyRankingMetadata();
      assertEquals(2, meta.size());
      assertEquals("obofoundry", meta.get(0).backend());
      assertEquals(19000, meta.get(0).classCount());
      assertEquals("bioportal", meta.get(1).backend());
    }
  }

  @Test
  public void legacyReadOnlyCatalogWithoutRankingTablesReturnsEmpty(@TempDir Path dir) throws Exception {
    Path db = dir.resolve("legacy.sqlite");
    try (CatalogStore writer = CatalogStore.openFile(db.toString())) {
      writer.initSchema();
      writer.upsertOntology(new OntologyInfo("DOID", "Human Disease Ontology", null, "OWL"));
    }
    // Simulate a pre-ranking catalog by dropping the four new tables before opening read-only.
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
         Statement st = conn.createStatement()) {
      st.executeUpdate("DROP TABLE ontology_signal");
      st.executeUpdate("DROP TABLE ontology_base_prefix");
      st.executeUpdate("DROP TABLE ontology_prior");
      st.executeUpdate("DROP TABLE signal_fetch_run");
    }
    try (CatalogStore reader = CatalogStore.openForRead(db.toString())) {
      RankingSnapshot snap = reader.loadRankingSnapshot();
      assertTrue(snap.isEmpty());
      assertNull(snap.formulaVersion());
      assertTrue(reader.loadSignals(null, null).isEmpty());
      assertTrue(reader.listSignalFetchRuns(5).isEmpty());
      assertTrue(reader.latestPriorComputedAt().isEmpty());
    }
  }

  @Test
  public void sharedM4mNumbersStayUnclaimedWithPartialOrStalePrefixCaches() {
    String root = "http://purl.org/m4m/";
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace(root));
    for (String prefix : List.of(root, "http://purl.org/", root + "1")) {
      var prefixes = Map.of("GFF-M4M", Set.of(prefix));
      assertFalse(DefiningOntologyMatcher.isDefining("GFF-M4M", root + "1000", prefixes));
      assertFalse(DefiningOntologyMatcher.isImported("M4M-CHAR", root + "1000", prefixes));
    }
    assertTrue(DefiningOntologyMatcher.isDefining("OTHER", root + "other/1000",
        Map.of("OTHER", Set.of(root + "other/"))));
  }

  @Test
  public void definingOntologyMatcherDistinguishesOwnersFromImportersAndPlaceholders() {
    Map<String, Set<String>> prefixes = Map.of(
        "NCIT", Set.of("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#"),
        "APOLLO_SV", Set.of("http://purl.obolibrary.org/obo/APOLLO_SV_"),
        "BAD", Set.of("http://webprotege.stanford.edu/R123")
    );
    assertTrue(DefiningOntologyMatcher.isDefining("DOID", "http://purl.obolibrary.org/obo/DOID_4", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("GENEPIO", "http://purl.obolibrary.org/obo/DOID_4", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("GO-PLUS", "http://purl.obolibrary.org/obo/GO_0005739", prefixes));
    assertTrue(DefiningOntologyMatcher.isDefining("GO", "http://purl.obolibrary.org/obo/GO_0005739", prefixes));
    assertTrue(DefiningOntologyMatcher.isDefining("APOLLO_SV", "http://purl.obolibrary.org/obo/APOLLO_SV_0000001", prefixes));
    assertTrue(DefiningOntologyMatcher.isDefining("NCIT", "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("OTHER", "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("BAD", "http://webprotege.stanford.edu/R12345", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining(null, "http://purl.obolibrary.org/obo/DOID_4", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("DOID", "", prefixes));

    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace(null));
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace("http://www.w3.org/2004/02/skos/core#"));
    assertFalse(DefiningOntologyMatcher.isPlaceholderNamespace("http://purl.obolibrary.org/obo/DOID_"));
  }

  @Test
  public void termFoldComparatorFollowsPrecedenceAndSupportsDefinitionToggle() {
    RankingSnapshot snap = new RankingSnapshot(
        Map.of(
            "DOID", new OntologyPrior("DOID", 0.80, false, "{}", "v1", "2026-12-11T00:00:00Z"),
            "NCIT", new OntologyPrior("NCIT", 0.92, false, "{}", "v1", "2026-12-11T00:00:00Z"),
            "SMALL", new OntologyPrior("SMALL", 0.30, false, "{}", "v1", "2026-12-11T00:00:00Z"),
            "NDFRT", new OntologyPrior("NDFRT", 0.99, true, "{}", "v1", "2026-12-11T00:00:00Z"),
            "GENEPIO", new OntologyPrior("GENEPIO", 0.95, false, "{}", "v1", "2026-12-11T00:00:00Z")),
        Map.of(
            "NCIT", Set.of("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#"),
            "SMALL", Set.of("http://small.example.net/"),
            "NDFRT", Set.of("http://purl.bioontology.org/ontology/NDFRT/")),
        "v1",
        "2026-12-11T00:00:00Z");

    Candidate ncitNoDef = new Candidate("NCIT", "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224", false, 0, false);
    Candidate doidWithDef = new Candidate("DOID", "http://purl.obolibrary.org/obo/DOID_1909", false, 0, true);
    Candidate smallWithDef = new Candidate("SMALL", "http://small.example.net/1", false, 0, true);
    Candidate doidSynOnly = new Candidate("DOID", "http://purl.obolibrary.org/obo/DOID_9999", false, 2, true);
    Candidate genepioImport = new Candidate("GENEPIO", "http://purl.obolibrary.org/obo/DOID_1909", false, 0, true);
    Candidate retired = new Candidate("NDFRT", "http://purl.bioontology.org/ontology/NDFRT/N0001", false, 0, true);
    Candidate obsolete = new Candidate("NCIT", "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C0001", true, 0, true);

    List<Candidate> priorFirst = new ArrayList<>(List.of(
        obsolete, retired, genepioImport, doidSynOnly, smallWithDef, doidWithDef, ncitNoDef));
    priorFirst.sort(new TermFoldComparator(snap, false));
    assertEquals(List.of(ncitNoDef, doidWithDef, smallWithDef, doidSynOnly, genepioImport, retired, obsolete),
        priorFirst);

    List<Candidate> defFirst = new ArrayList<>(List.of(ncitNoDef, doidWithDef, smallWithDef));
    defFirst.sort(new TermFoldComparator(snap, true));
    assertEquals(List.of(doidWithDef, smallWithDef, ncitNoDef), defFirst);

    // Soft additive definition bonus (+0.15): DOID (0.80+0.15=0.95) passes NCIT (0.92), SMALL (0.30+0.15=0.45) stays below.
    List<Candidate> softBonus = new ArrayList<>(List.of(ncitNoDef, doidWithDef, smallWithDef));
    softBonus.sort(new TermFoldComparator(snap, false, 0.15));
    assertEquals(List.of(doidWithDef, ncitNoDef, smallWithDef), softBonus);

    // IndexHit adapter & match rank classification
    IndexHit prefHit = new IndexHit(
        new IndexedTerm("DOID", "http://purl.obolibrary.org/obo/DOID_1909", "melanoma", false, null, false, 0, null, null, "A skin cancer"),
        List.of(new IndexedName("prefLabel", "en", "melanoma")));
    IndexHit synHit = new IndexHit(
        new IndexedTerm("DOID", "http://purl.obolibrary.org/obo/DOID_2000", "melanoma", false, null, false, 0, null, null, "A skin cancer"),
        List.of(new IndexedName("synonym", "en", "melanoma")));
    assertEquals(0, TermFoldComparator.bestMatchRank(prefHit.matched(), "melanoma"));
    assertEquals(2, TermFoldComparator.bestMatchRank(synHit.matched(), "melanoma"));
    assertEquals(4, TermFoldComparator.bestMatchRank(List.of(), "melanoma"));

    List<IndexHit> hits = new ArrayList<>(List.of(synHit, prefHit));
    hits.sort(new TermFoldComparator(snap).forIndexHits("Melanoma"));
    assertEquals(prefHit.term().iri(), hits.get(0).term().iri());

    // Branch breadth bonus: substantive defining branch (MONDO 30k) beats 1-child stub (MESH 1)
    // with higher prior, saturates at 1,000 descendants so 20k species tree doesn't overtake higher-prior 3k,
    // and orders polyhierarchy duplicates within the same ontology by descendantCount DESC.
    RankingSnapshot branchSnap = new RankingSnapshot(
        Map.of(
            "MESH", new OntologyPrior("MESH", 0.90, false, "{}", "v1", "2026-12-11T00:00:00Z"),
            "MONDO", new OntologyPrior("MONDO", 0.80, false, "{}", "v1", "2026-12-11T00:00:00Z"),
            "CL", new OntologyPrior("CL", 0.78, false, "{}", "v1", "2026-12-11T00:00:00Z"),
            "FBBT", new OntologyPrior("FBBT", 0.72, false, "{}", "v1", "2026-12-11T00:00:00Z")),
        Map.of(
            "MESH", Set.of("http://purl.bioontology.org/ontology/MESH/"),
            "MONDO", Set.of("http://purl.obolibrary.org/obo/MONDO_"),
            "CL", Set.of("http://purl.obolibrary.org/obo/CL_"),
            "FBBT", Set.of("http://purl.obolibrary.org/obo/FBbt_")),
        "v1", "2026-12-11T00:00:00Z");

    Candidate meshStub = new Candidate("MESH", "http://purl.bioontology.org/ontology/MESH/D004194", false, 0, true, 1);
    Candidate mondoBig = new Candidate("MONDO", "http://purl.obolibrary.org/obo/MONDO_0000001", false, 0, true, 30000);
    Candidate clBig = new Candidate("CL", "http://purl.obolibrary.org/obo/CL_0000000", false, 0, true, 3300);
    Candidate fbbtHuge = new Candidate("FBBT", "http://purl.obolibrary.org/obo/FBbt_00007002", false, 0, true, 20000);
    Candidate meshDupBroad = new Candidate("MESH", "http://purl.bioontology.org/ontology/MESH/D008545_B", false, 0, true, 13);
    Candidate meshDupNarrow = new Candidate("MESH", "http://purl.bioontology.org/ontology/MESH/D008545_A", false, 0, true, 6);

    TermFoldComparator branchCmp = new TermFoldComparator(branchSnap, false, 0.06, 0.15);
    List<Candidate> branchFold = new ArrayList<>(List.of(meshStub, fbbtHuge, clBig, mondoBig));
    branchFold.sort(branchCmp);
    assertEquals(List.of(mondoBig, clBig, meshStub, fbbtHuge), branchFold);

    List<Candidate> polyDup = new ArrayList<>(List.of(meshDupNarrow, meshDupBroad));
    polyDup.sort(branchCmp);
    assertEquals(List.of(meshDupBroad, meshDupNarrow), polyDup);
  }

  @Test
  public void ontologyRankingComparatorAppliesTiersBm25LengthNormalizationAndTitleWordBoost() throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("GO", "Gene Ontology", null, "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("GO-PLUS", "Gene Ontology Plus", null, "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("CL", "Cell Ontology", null, "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("CLO", "Cell Line Ontology", null, "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("MONDO", "Mondo Disease Ontology", null, "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("DOID", "Human Disease Ontology", null, "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("MEDGEN", "MedGen", null, "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("UBERON", "Uber Anatomy Ontology", null, "OWL"));
      catalog.upsertOntology(new CatalogStore.OntologyInfo("OLD", "Old Disease Vocab", null, "OWL"));

      String ts = "2026-12-11T00:00:00Z";
      catalog.upsertPriors(List.of(
          new OntologyPrior("GO", 0.85, false, "{}", "v1", ts),
          new OntologyPrior("GO-PLUS", 0.60, false, "{}", "v1", ts),
          new OntologyPrior("CL", 0.83, false, "{}", "v1", ts),
          new OntologyPrior("CLO", 0.69, false, "{}", "v1", ts),
          new OntologyPrior("MONDO", 0.80, false, "{}", "v1", ts),
          new OntologyPrior("DOID", 0.78, false, "{}", "v1", ts),
          new OntologyPrior("MEDGEN", 0.55, false, "{}", "v1", ts),
          new OntologyPrior("UBERON", 0.79, false, "{}", "v1", ts),
          new OntologyPrior("OLD", 0.90, true, "{}", "v1", ts)));
      catalog.upsertSignals(List.of(
          new CatalogStore.OntologySignal("MONDO", "local", "snapshot_class_count", "", 36_000, ts),
          new CatalogStore.OntologySignal("MONDO", "local", "snapshot_native_count", "", 35_000, ts),
          new CatalogStore.OntologySignal("DOID", "local", "snapshot_class_count", "", 19_500, ts),
          new CatalogStore.OntologySignal("DOID", "local", "snapshot_native_count", "", 19_000, ts),
          new CatalogStore.OntologySignal("MEDGEN", "local", "snapshot_class_count", "", 470_000, ts),
          new CatalogStore.OntologySignal("MEDGEN", "local", "snapshot_native_count", "", 100_000, ts),
          new CatalogStore.OntologySignal("UBERON", "local", "snapshot_class_count", "", 26_000, ts),
          new CatalogStore.OntologySignal("UBERON", "local", "snapshot_native_count", "", 25_000, ts)));

      RankingSnapshot snap = catalog.loadRankingSnapshot();
      assertEquals(4, snap.sizeStats().size());
      assertTrue(snap.averageClassCount() > 100_000.0);
      assertEquals(1.0, new CatalogStore.OntologySizeStats(0, 0).nativeRatio());

      // Tier 0: exact acronym GO beats prefix GO-PLUS even with fewer matches.
      var goOrder = new ArrayList<>(List.of(
          new OntologyRankingComparator.Candidate("GO-PLUS", "Gene Ontology Plus", 4000),
          new OntologyRankingComparator.Candidate("GO", "Gene Ontology", 3900)));
      goOrder.sort(new OntologyRankingComparator(snap, "go"));
      assertEquals(List.of("GO", "GO-PLUS"), goOrder.stream().map(OntologyRankingComparator.Candidate::acronym).toList());

      // Tier 1: higher-prior CL beats larger-count CLO; retired demoted.
      var cellOrder = new ArrayList<>(List.of(
          new OntologyRankingComparator.Candidate("CLO", "Cell Line Ontology", 39_000),
          new OntologyRankingComparator.Candidate("CL", "Cell Ontology", 4_800)));
      cellOrder.sort(new OntologyRankingComparator(snap, "cell"));
      assertEquals(List.of("CL", "CLO"), cellOrder.stream().map(OntologyRankingComparator.Candidate::acronym).toList());

      // Tier 2: focused MONDO and DOID beat megavocabulary MEDGEN; retired OLD drops to bottom.
      var diseaseOrder = new ArrayList<>(List.of(
          new OntologyRankingComparator.Candidate("OLD", "Old Disease Vocab", 5_000),
          new OntologyRankingComparator.Candidate("MEDGEN", "MedGen", 15_000),
          new OntologyRankingComparator.Candidate("DOID", "Human Disease Ontology", 1_500),
          new OntologyRankingComparator.Candidate("MONDO", "Mondo Disease Ontology", 4_100)));
      diseaseOrder.sort(new OntologyRankingComparator(snap, "disease"));
      assertEquals(List.of("MONDO", "DOID", "MEDGEN", "OLD"),
          diseaseOrder.stream().map(OntologyRankingComparator.Candidate::acronym).toList());

      // Whole-word title match lifts UBERON ("Uber Anatomy Ontology") above megavocabulary on "anatomy".
      var anatomyOrder = new ArrayList<>(List.of(
          new OntologyRankingComparator.Candidate("MEDGEN", "MedGen", 50),
          new OntologyRankingComparator.Candidate("UBERON", "Uber Anatomy Ontology", 3)));
      anatomyOrder.sort(new OntologyRankingComparator(snap, "anatomy"));
      assertEquals(List.of("UBERON", "MEDGEN"),
          anatomyOrder.stream().map(OntologyRankingComparator.Candidate::acronym).toList());

      // Imported provenance detection: defining -> false, foreign OBO -> true, foreign under known prefix -> true,
      // unknown non-OBO ontology without registered prefix -> false.
      Map<String, Set<String>> prefixes = Map.of(
          "DOID", Set.of("http://purl.obolibrary.org/obo/DOID_"),
          "NCIT", Set.of("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#"));
      assertFalse(DefiningOntologyMatcher.isImported("DOID", "http://purl.obolibrary.org/obo/DOID_4", prefixes));
      assertTrue(DefiningOntologyMatcher.isImported("GENEPIO", "http://purl.obolibrary.org/obo/DOID_4", prefixes));
      assertFalse(DefiningOntologyMatcher.isImported("NCIT", "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C1", prefixes));
      assertFalse(DefiningOntologyMatcher.isImported("NCIT", "http://other.org/term/1", prefixes));
      assertTrue(DefiningOntologyMatcher.isImported("WRAPPER",
          "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C1", prefixes));
      String root = "http://purl.obolibrary.org/obo/";
      String alias = root + "MOD_";
      var shared = Map.of("NND_CH", Set.of(root), "MOD", Set.of(alias),
          "APOLLO_SV", Set.of(root + "APOLLO_SV_"));
      assertFalse(DefiningOntologyMatcher.isDefining("NND_CH", alias + "1", shared));
      assertFalse(DefiningOntologyMatcher.isImported("PSIMOD", alias + "1", shared));
      assertFalse(DefiningOntologyMatcher.isImported("APOLLO-SV", root + "APOLLO_SV_1", shared));
      assertTrue(DefiningOntologyMatcher.isImported("GO-PLUS", alias + "1", shared));
      assertFalse(DefiningOntologyMatcher.isImported("GO-PLUS", root + "UNSEEN_1", shared));
      assertFalse(DefiningOntologyMatcher.isImported("PSIMOD", alias + "1", prefixes));
      assertFalse(DefiningOntologyMatcher.isImported("PSIMOD", alias + "1",
          Map.of("PSIMOD", Set.of(alias))));
      assertFalse(DefiningOntologyMatcher.isImported("WRAPPER", alias + "1",
          Map.of("PSIMOD", Set.of(alias), "MIRROR", Set.of(alias))));
      assertFalse(DefiningOntologyMatcher.isImported("UNREG", "http://unreg.org/term/1", prefixes));
      assertFalse(DefiningOntologyMatcher.isImported(null, "http://unreg.org/term/1", prefixes));
    }
  }
}
