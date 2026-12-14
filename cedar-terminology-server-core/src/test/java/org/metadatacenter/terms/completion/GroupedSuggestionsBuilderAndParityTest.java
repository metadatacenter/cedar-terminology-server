package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildResult;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.ProjectedSuggestions;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SearchSuggestionsResponse;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SuggestionGroup;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SuggestionMember;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedName;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedTerm;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end synthetic parity, reproducibility, bounds, overlap-safety, and CLI tests for the
 * offline grouped suggestions builder.
 */
class GroupedSuggestionsBuilderAndParityTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir
  Path tempDir;

  record SyntheticFixture(Path storeDir, Path catalogPath, Path indexPath, Map<String, Path> snapshots,
                          Set<String> authorized) {}

  static SyntheticFixture createRichFixture(Path root) throws Exception {
    Path storeDir = Files.createDirectories(root.resolve("store"));
    Path snapDir = Files.createDirectories(storeDir.resolve("snapshots"));
    Path catalogPath = storeDir.resolve("catalog.sqlite");
    Path indexPath = storeDir.resolve("search-index.sqlite");
    Map<String, Path> snapshots = new LinkedHashMap<>();

    // 1. CL (OBO Foundry, defining ontology for CL_*)
    Path clSnap = snapDir.resolve("CL-v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(clSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000000", "cell");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000066", "epithelial cell");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000084", "T cell");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000099", "cell", true, null); // obsolete duplicate label
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000540", "neuron");
      s.addEdge("http://purl.obolibrary.org/obo/CL_0000066", "http://purl.obolibrary.org/obo/CL_0000000", "rdfs:subClassOf");
      s.addEdge("http://purl.obolibrary.org/obo/CL_0000084", "http://purl.obolibrary.org/obo/CL_0000000", "rdfs:subClassOf");
      s.addEdge("http://purl.obolibrary.org/obo/CL_0000540", "http://purl.obolibrary.org/obo/CL_0000000", "rdfs:subClassOf");
      s.materialize();
    }
    snapshots.put("CL", clSnap);

    // 2. GO (BioPortal, defining for GO_*, also imports CL_0000066 and holds Unicode + independent branches)
    Path goSnap = snapDir.resolve("GO-v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(goSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.obolibrary.org/obo/GO_0005634", "nucleus");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000066", "epithelial cell");
      s.addConcept("http://purl.obolibrary.org/obo/GO_0000001", "cell");
      s.addConcept("http://purl.obolibrary.org/obo/GO_0000002", "aquifère");
      s.addConcept("http://purl.obolibrary.org/obo/GO_0000003", "細胞");
      s.addConcept("http://purl.obolibrary.org/obo/GO_0000004", "melanoma");
      s.addConcept("http://purl.obolibrary.org/obo/GO_0000005", "amelanotic melanoma");
      s.addEdge("http://purl.obolibrary.org/obo/GO_0000005", "http://purl.obolibrary.org/obo/GO_0000004", "rdfs:subClassOf");
      // 15 leaf labels matching "win" that rank ahead of branches, plus 12 distinct branch groups
      for (int i = 0; i < 15; i++) {
        s.addConcept("http://purl.obolibrary.org/obo/GO_100" + String.format("%04d", i),
            String.format("win a%02d", i));
      }
      for (int i = 0; i < 12; i++) {
        String parent = "http://purl.obolibrary.org/obo/GO_200" + String.format("%04d", i);
        String child = "http://purl.obolibrary.org/obo/GO_210" + String.format("%04d", i);
        s.addConcept(parent, String.format("win branch group %02d", i));
        s.addConcept(child, String.format("descendant %02d", i));
        s.addEdge(child, parent, "rdfs:subClassOf");
      }
      // Non-ASCII uppercase vs lowercase labels (>10 groups for "ecole") to verify window-10 parity
      s.addConcept("http://purl.obolibrary.org/obo/GO_3000001", "ÉCOLE");
      s.addConcept("http://purl.obolibrary.org/obo/GO_3000002", "école");
      for (int i = 0; i < 12; i++) {
        s.addConcept("http://purl.obolibrary.org/obo/GO_3001" + String.format("%03d", i),
            String.format("ecole extra %02d", i));
      }
      // Literal raw IRIs with '+' vs '%2B'
      s.addConcept("http://example.org/term+1", "plus literal");
      s.addConcept("http://example.org/term%2B1", "encoded plus literal");
      s.materialize();
    }
    snapshots.put("GO", goSnap);

    // 3. AGRO (AgroPortal custom sourceSystem via SourcePresentation, mixed authority, imports CL_0000000)
    Path agroSnap = snapDir.resolve("AGRO-v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(agroSnap.toString())) {
      s.initSchema();
      s.setMeta(SourcePresentation.META_KEY,
          "{\"sourceSystem\":\"agroportal\",\"authorityLabel\":\"AgroPortal\"}");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000000", "Cell");
      s.addConcept("http://agro.example/aquifer", "aquifer");
      s.addConcept("http://agro.example/aquifer-sub", "confined aquifer");
      s.addEdge("http://agro.example/aquifer-sub", "http://agro.example/aquifer", "rdfs:subClassOf");
      s.materialize();
    }
    snapshots.put("AGRO", agroSnap);

    // 4. SECRET (Indexed and cataloged, but NOT in authorized allowlist!)
    Path secretSnap = snapDir.resolve("SECRET-v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(secretSnap.toString())) {
      s.initSchema();
      s.addConcept("http://secret.example/cell", "cell");
      s.addConcept("http://secret.example/secret-only", "secret only term");
      s.materialize();
    }
    snapshots.put("SECRET", secretSnap);

    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerOntology(catalog, "CL", "Cell Ontology", "http://purl.obolibrary.org/obo/cl.owl",
          "cl-hash-v1", "2026-05-01", "2026-05-01", "obofoundry", clSnap);
      registerOntology(catalog, "GO", "Gene Ontology", "http://purl.obolibrary.org/obo/go.owl",
          "go-hash-v1", "2026-06-01", "2026-06-01", "bioportal", goSnap);
      registerOntology(catalog, "AGRO", "Agronomy Vocabulary", "http://agro.example/agro.owl",
          "agro-hash-v1", "2026-07-01", "2026-07-01", "agroportal", agroSnap);
      registerOntology(catalog, "SECRET", "Restricted Vocabulary", "http://secret.example/secret.owl",
          "secret-hash-v1", "2026-08-01", "2026-08-01", "url", secretSnap);

      catalog.replaceBasePrefixes("test", List.of(
          new CatalogStore.OntologyBasePrefix("CL", "http://purl.obolibrary.org/obo/CL_", "test", "2026-12-01T00:00:00Z"),
          new CatalogStore.OntologyBasePrefix("GO", "http://purl.obolibrary.org/obo/GO_", "test", "2026-12-01T00:00:00Z"),
          new CatalogStore.OntologyBasePrefix("AGRO", "http://agro.example/", "test", "2026-12-01T00:00:00Z")));
      catalog.upsertPriors(List.of(
          new CatalogStore.OntologyPrior("CL", 0.90, false, "{}", "v1", "2026-12-01T00:00:00Z"),
          new CatalogStore.OntologyPrior("GO", 0.70, false, "{}", "v1", "2026-12-01T00:00:00Z"),
          new CatalogStore.OntologyPrior("AGRO", 0.50, false, "{}", "v1", "2026-12-01T00:00:00Z"),
          new CatalogStore.OntologyPrior("SECRET", 0.99, false, "{}", "v1", "2026-12-01T00:00:00Z")));
    }

    try (SearchIndexStore index = SearchIndexStore.openFile(indexPath.toString())) {
      index.initSchema();
      index.replaceOntology("CL", "cl-hash-v1", "2026-12-01T00:00:00Z",
          List.of(
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000000", "cell", false, null, true, 3,
                  null, null, "Basic unit of life"),
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000066", "epithelial cell", false, null, false, 0,
                  "http://purl.obolibrary.org/obo/CL_0000000", "cell", "Epithelium cell"),
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000084", "T cell", false, null, false, 0,
                  "http://purl.obolibrary.org/obo/CL_0000000", "cell", "Lymphocyte"),
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000099", "cell", true, null, false, 0,
                  null, null, null),
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000540", "neuron", false, null, false, 0,
                  "http://purl.obolibrary.org/obo/CL_0000000", "cell", "Nerve cell")),
          Map.of(
              "http://purl.obolibrary.org/obo/CL_0000066", List.of(new IndexedName("synonym", "en", "epitheliocyte")),
              "http://purl.obolibrary.org/obo/CL_0000084", List.of(new IndexedName("synonym", "en", "T-lymphocyte"))));

      List<IndexedTerm> goTerms = new ArrayList<>();
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_0005634", "nucleus", false, null, false, 0,
          null, null, "Cell nucleus"));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/CL_0000066", "epithelial cell", false, null, false, 0,
          null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_0000001", "cell", false, null, false, 0,
          null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_0000002", "aquifère", false, null, false, 0,
          null, null, "Water-bearing stratum"));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_0000003", "細胞", false, null, false, 0,
          null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_0000004", "melanoma", false, null, true, 1,
          null, null, "Melanocyte cancer"));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_0000005", "amelanotic melanoma", false, null, false, 0,
          "http://purl.obolibrary.org/obo/GO_0000004", "melanoma", null));
      for (int i = 0; i < 15; i++) {
        goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_100" + String.format("%04d", i),
            String.format("win a%02d", i), false, null, false, 0, null, null, null));
      }
      for (int i = 0; i < 12; i++) {
        String parent = "http://purl.obolibrary.org/obo/GO_200" + String.format("%04d", i);
        goTerms.add(new IndexedTerm("GO", parent, String.format("win branch group %02d", i),
            false, null, true, 1 + i, null, null, null));
      }
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_3000001", "ÉCOLE", false, null, false, 0,
          null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_3000002", "école", false, null, false, 0,
          null, null, null));
      for (int i = 0; i < 12; i++) {
        goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_3001" + String.format("%03d", i),
            String.format("ecole extra %02d", i), false, null, false, 0, null, null, null));
      }
      goTerms.add(new IndexedTerm("GO", "http://example.org/term+1", "plus literal", false, null, false, 0, null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://example.org/term%2B1", "encoded plus literal", false, null, false, 0, null, null, null));

      Map<String, List<IndexedName>> goNames = new LinkedHashMap<>();
      goNames.put("http://purl.obolibrary.org/obo/GO_0000004", List.of(
          new IndexedName("synonym", "fr", "mélanome malin")));
      index.replaceOntology("GO", "go-hash-v1", "2026-12-01T00:00:00Z", goTerms, goNames);

      index.replaceOntology("AGRO", "agro-hash-v1", "2026-12-01T00:00:00Z",
          List.of(
              new IndexedTerm("AGRO", "http://purl.obolibrary.org/obo/CL_0000000", "Cell", false, null, true, 1,
                  null, null, null),
              new IndexedTerm("AGRO", "http://agro.example/aquifer", "aquifer", false, null, true, 1,
                  null, null, "Underground water")),
          Map.of());

      index.replaceOntology("SECRET", "secret-hash-v1", "2026-12-01T00:00:00Z",
          List.of(
              new IndexedTerm("SECRET", "http://secret.example/cell", "cell", false, null, true, 5, null, null, null),
              new IndexedTerm("SECRET", "http://secret.example/secret-only", "secret only term", false, null, false, 0, null, null, null)),
          Map.of());
      index.rebuildLabelOrder();
    }

    return new SyntheticFixture(storeDir, catalogPath, indexPath, snapshots, Set.of("CL", "GO", "AGRO"));
  }

  private static void registerOntology(CatalogStore catalog, String acronym, String name, String iri,
                                       String versionId, String declaredVersion, String releasedAt,
                                       String backend, Path snapFile) throws Exception {
    catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, name, iri, "OWL"));
    catalog.addSnapshot(
        new CatalogStore.SnapshotInfo(versionId, acronym, declaredVersion, releasedAt,
            "2026-12-01T00:00:00Z", "OWL", "subsumption", 10, 5,
            snapFile.toString(), "filehash-" + versionId, "open"),
        new CatalogStore.SnapshotProvenance(backend, null, releasedAt));
    catalog.setTag(acronym, CatalogStore.TAG_LATEST, versionId);
  }

  @Test
  void builderAndReaderMatchRankedSearchAcrossAllSemanticCasesAndReproduceByteIdentically() throws Exception {
    SyntheticFixture fx = createRichFixture(tempDir);
    String catalogShaBefore = ServingContextFingerprint.sha256File(fx.catalogPath());
    String indexShaBefore = ServingContextFingerprint.sha256File(fx.indexPath());

    List<String> reviewedInputs = List.of(
        "",
        "   ",
        "a",                      // excludedInvalid (too short)
        "cell",                   // duplicate labels, imports, obsolete, mixed authorities (CL/GO/AGRO)
        "cell",                   // duplicate line
        "epitheliocyte",          // English synonym
        "melanome",               // French diacritic-folded synonym -> matchedLabels with lang="fr"
        "aquifere",               // diacritic-folded preferred label "aquifère" + "aquifer"
        "細胞",                    // non-Latin Unicode
        "ecole",                  // non-ASCII uppercase "ÉCOLE" vs "école" across >10 groups
        "win",                    // independent branch window (15 leaves outrank 12 branch groups)
        "CL:0000066",             // compact OBO colon identifier (defining CL + importing GO)
        "GO_0005634",             // compact OBO underscore identifier
        "http://purl.obolibrary.org/obo/CL_0000084", // full OBO IRI identifier
        "http://example.org/term+1",                 // raw '+' IRI
        "http://example.org/term%2B1",               // raw '%2B' IRI (distinct from '+')
        "secret only",            // exists ONLY in unauthorized SECRET -> empty materialized result!
        "no such match xyz"       // zero matches -> empty materialized result!
    );

    Path out1 = tempDir.resolve("out-1");
    Path out2 = tempDir.resolve("out-2");

    BuildResult r1 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), reviewedInputs, out1,
        RankingConfig.defaults(), BuildBounds.defaults()));
    BuildResult r2 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), reviewedInputs, out2,
        RankingConfig.defaults(), BuildBounds.defaults()));

    // Zero writes to catalog or search index
    assertEquals(catalogShaBefore, ServingContextFingerprint.sha256File(fx.catalogPath()));
    assertEquals(indexShaBefore, ServingContextFingerprint.sha256File(fx.indexPath()));

    // Byte-for-byte reproducibility across independent builds
    assertEquals(r1.manifest(), r2.manifest());
    assertEquals(r1.manifest().generationId(), r2.manifest().generationId());
    assertArrayEquals(
        Files.readAllBytes(r1.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)),
        Files.readAllBytes(r2.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));
    assertArrayEquals(
        Files.readAllBytes(r1.generationDir().resolve(GroupedSuggestionsContract.MANIFEST_FILE)),
        Files.readAllBytes(r2.generationDir().resolve(GroupedSuggestionsContract.MANIFEST_FILE)));

    // Coverage & exclusion counters
    var counters = r1.manifest().counters();
    assertEquals(reviewedInputs.size(), counters.rawLines());
    assertEquals(2, counters.blankLines());
    assertEquals(1, counters.duplicateInputs());
    assertEquals(1, counters.excludedInvalid());
    assertEquals(14, counters.evaluatedQueries());
    assertEquals(14, counters.materializedQueries());
    assertEquals(2, counters.emptyMaterializedQueries());
    assertEquals(0, counters.unsupportedQueries());
    assertEquals(3, r1.manifest().servingContext().servedReleaseCount()); // SECRET excluded

    // Verify 100% parity against VersionAwareSearchService for EVERY query at BOTH limit=10 and limit=25
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized());
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             out1, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {

      assertTrue(reader.reloadNow());
      assertEquals(r1.manifest().generationId(), reader.activeGenerationId().orElseThrow());

      VersionAwareSearchService oracle = new VersionAwareSearchService(provider, index);

      List<String> validQueries = List.of(
          "cell", "epitheliocyte", "melanome", "aquifere", "細胞", "ecole", "win",
          "CL:0000066", "GO_0005634", "http://purl.obolibrary.org/obo/CL_0000084",
          "http://example.org/term+1", "http://example.org/term%2B1",
          "secret only", "no such match xyz");

      for (String q : validQueries) {
        for (int limit : List.of(10, 25)) {
          SearchResponse expectedResponse = oracle.search(
              SearchRequest.paged(q, List.of("class", "branch"), List.of(), null, limit, 0));
          ProjectedSuggestions expected = GroupedSuggestionsBuilder.project(expectedResponse);
          SearchSuggestionsResponse actual = reader.lookup(q, limit).orElseThrow(() -> new AssertionError(q));
          assertTrue(actual.provisional());
          assertEquals(GroupedSuggestionsContract.RESPONSE_MODE, actual.mode());
          assertEquals(r1.manifest().generationId(), actual.generationId());
          assertEquals(q, actual.query());
          assertEquals(limit, actual.limit());
          assertEquals(expected.classes(), actual.classes(), "Class parity mismatch for " + q + " @" + limit);
          assertEquals(expected.branches(), actual.branches(), "Branch parity mismatch for " + q + " @" + limit);
        }
      }

      // Specific semantic checks
      // 1. "cell": duplicate labels, mixed authorities, native before imported, obsolete demoted, SECRET absent
      SearchSuggestionsResponse cell = reader.lookup("cell", 10).orElseThrow();
      SuggestionGroup cellGroup = cell.classes().get(0);
      assertEquals("cell", cellGroup.labelKey());
      assertEquals(4, cellGroup.members().size());
      assertTrue(cellGroup.members().stream().noneMatch(m -> "SECRET".equals(m.sourceAcronym())));
      // Defining CL comes first, imported AGRO carries imported=true & sourceSystem=agroportal & authority=agroportal
      assertEquals("CL", cellGroup.members().get(0).sourceAcronym());
      assertEquals("obofoundry", cellGroup.members().get(0).authority());
      assertEquals("cl-hash-v1", cellGroup.members().get(0).versionId());
      assertNull(cellGroup.members().get(0).imported());
      assertFalse(cellGroup.members().get(0).obsolete());
      SuggestionMember agroCell = cellGroup.members().stream()
          .filter(m -> "AGRO".equals(m.sourceAcronym())).findFirst().orElseThrow();
      assertEquals("agroportal", agroCell.sourceSystem());
      assertEquals("agroportal", agroCell.authority());
      assertEquals(Boolean.TRUE, agroCell.imported());
      assertTrue(cellGroup.members().get(3).obsolete());

      // 2. French synonym match evidence preserved
      SearchSuggestionsResponse melanome = reader.lookup("melanome", 10).orElseThrow();
      SuggestionMember melHit = melanome.classes().get(0).members().get(0);
      assertEquals("synonym", melHit.matchType());
      assertNotNull(melHit.matchedLabels());
      assertEquals("mélanome malin", melHit.matchedLabels().get(0).label());
      assertEquals("fr", melHit.matchedLabels().get(0).language());

      // 3. Exact OBO identifier match preserves defining + importing sources
      SearchSuggestionsResponse oboId = reader.lookup("CL:0000066", 10).orElseThrow();
      List<SuggestionMember> oboMembers = oboId.classes().get(0).members();
      assertEquals(2, oboMembers.size());
      assertEquals("identifier", oboMembers.get(0).matchType());
      assertEquals("CL", oboMembers.get(0).sourceAcronym());
      assertNull(oboMembers.get(0).imported());
      assertEquals("GO", oboMembers.get(1).sourceAcronym());
      assertEquals(Boolean.TRUE, oboMembers.get(1).imported());

      // 4. Raw '+' vs '%2B' IRI identity kept distinct
      SearchSuggestionsResponse plus = reader.lookup("http://example.org/term+1", 10).orElseThrow();
      SearchSuggestionsResponse encPlus = reader.lookup("http://example.org/term%2B1", 10).orElseThrow();
      assertEquals("http://example.org/term+1", plus.classes().get(0).members().get(0).termIri());
      assertEquals("http://example.org/term%2B1", encPlus.classes().get(0).members().get(0).termIri());

      // 5. Independent branch window: at limit=10, classes are 10 leaves (0 branches), while branches has 10 branches!
      SearchSuggestionsResponse win10 = reader.lookup("win", 10).orElseThrow();
      assertEquals(10, win10.classes().size());
      assertTrue(win10.classes().stream().flatMap(g -> g.members().stream()).noneMatch(SuggestionMember::hasChildren));
      assertEquals(10, win10.branches().size());
      assertTrue(win10.branches().stream().flatMap(g -> g.members().stream()).allMatch(m -> m.hasChildren() && m.descendantCount() > 0));

      // 6. Empty materialized results are hits (present with empty lists), whereas unmaterialized queries are misses
      SearchSuggestionsResponse secretOnly = reader.lookup("secret only", 10).orElseThrow();
      assertTrue(secretOnly.classes().isEmpty());
      assertTrue(secretOnly.branches().isEmpty());
      assertTrue(reader.lookup("unmaterialized query", 10).isEmpty());
    }
  }

  @Test
  void oversizedGroupAndStorageBudgetMarkQueriesUnsupportedWithoutTruncating() throws Exception {
    SyntheticFixture fx = createRichFixture(tempDir);
    Path outDir = tempDir.resolve("bounded-out");

    // "cell" has 4 members in its class group; cap maxMembersPerGroup at 3 -> must mark "cell" UNSUPPORTED!
    BuildBounds memberBounds = new BuildBounds(
        100, 500, 3, BuildBounds.DEFAULT_MAX_GROUP_BYTES, 100,
        BuildBounds.DEFAULT_MAX_QUERY_BYTES, BuildBounds.DEFAULT_MAX_TOTAL_PAYLOAD_BYTES, 0);
    BuildResult res = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(),
        List.of("cell", "melanome", "GO_0005634"), outDir, RankingConfig.defaults(), memberBounds));

    assertEquals(2, res.manifest().counters().materializedQueries());
    assertEquals(1, res.manifest().counters().unsupportedQueries());
    assertEquals(1, res.manifest().counters().unsupportedOversizedGroup());

    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized());
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
      assertTrue(reader.reloadNow());
      assertTrue(reader.lookup("cell", 10).isEmpty(), "Oversized group must miss rather than truncate");
      assertTrue(reader.lookup("cell", 25).isEmpty(), "Oversized group must miss rather than truncate");
      assertTrue(reader.lookup("melanome", 10).isPresent());
      assertTrue(reader.lookup("GO_0005634", 10).isPresent());
    }

    // Tight total storage budget + per-query budget -> marks overflow queries UNSUPPORTED cleanly
    Path outBudget = tempDir.resolve("storage-budget-out");
    BuildBounds storageBounds = new BuildBounds(
        100, 500, 256, 1500, 1000, 2500, 1800, 0);
    BuildResult budgetRes = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(),
        List.of("GO_0005634", "aquifere", "melanome", "epitheliocyte", "細胞", "win"),
        outBudget, RankingConfig.defaults(), storageBounds));
    assertTrue(budgetRes.manifest().counters().materializedQueries() >= 1,
        budgetRes.manifest().counters().toString());
    assertTrue(budgetRes.manifest().counters().unsupportedQueryBudget() >= 1,
        budgetRes.manifest().counters().toString());
    assertTrue(budgetRes.manifest().counters().unsupportedStorageBudget() >= 1,
        budgetRes.manifest().counters().toString());

    // Tight per-group byte limit -> marks query UNSUPPORTED (GROUP_BYTE_LIMIT) without truncation
    Path outGroupBytes = tempDir.resolve("group-bytes-out");
    BuildBounds groupByteBounds = new BuildBounds(
        100, 500, 256, 300, 1000, 1000, 10_000, 0);
    BuildResult groupByteRes = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(),
        List.of("cell", "no such match xyz"), outGroupBytes, RankingConfig.defaults(), groupByteBounds));
    assertEquals(1, groupByteRes.manifest().counters().unsupportedOversizedGroup());
    assertEquals(1, groupByteRes.manifest().counters().materializedQueries());
  }

  @Test
  void rejectsUnsafeInputOutputOverlapAndPreservesPriorGenerationOnFailure() throws Exception {
    SyntheticFixture fx = createRichFixture(tempDir);
    Path queriesFile = tempDir.resolve("queries.txt");
    Files.writeString(queriesFile, "cell\nmelanome\n", StandardCharsets.UTF_8);

    // Unsafe overlaps must all be rejected before touching disk
    assertThrows(IllegalArgumentException.class, () -> GroupedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(fx.catalogPath(), fx.indexPath(), fx.authorized(),
            queriesFile, fx.storeDir(), RankingConfig.defaults(), BuildBounds.defaults())));
    assertThrows(IllegalArgumentException.class, () -> GroupedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(fx.catalogPath(), fx.indexPath(), fx.authorized(),
            queriesFile, fx.catalogPath(), RankingConfig.defaults(), BuildBounds.defaults())));
    assertThrows(IllegalArgumentException.class, () -> GroupedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(fx.catalogPath(), fx.indexPath(), fx.authorized(),
            queriesFile, fx.indexPath(), RankingConfig.defaults(), BuildBounds.defaults())));
    assertThrows(IllegalArgumentException.class, () -> GroupedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(fx.catalogPath(), fx.indexPath(), fx.authorized(),
            queriesFile, tempDir, RankingConfig.defaults(), BuildBounds.defaults())));
    // Symlink pointing to storeDir must also be rejected
    Path symlinkToStore = tempDir.resolve("store-link");
    Files.createSymbolicLink(symlinkToStore, fx.storeDir());
    assertThrows(IllegalArgumentException.class, () -> GroupedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(fx.catalogPath(), fx.indexPath(), fx.authorized(),
            queriesFile, symlinkToStore, RankingConfig.defaults(), BuildBounds.defaults())));

    // Build a valid generation G1
    Path outDir = tempDir.resolve("published");
    BuildResult g1 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueryFile(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), queriesFile, outDir,
        RankingConfig.defaults(), BuildBounds.defaults()));
    String pointerBefore = Files.readString(g1.currentPointerFile(), StandardCharsets.UTF_8);
    String artifactShaBefore = ServingContextFingerprint.sha256File(
        g1.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE));

    // Second build into same destination fails due to maxInputs exceeded -> prior generation preserved!
    BuildBounds tooSmallMaxInputs = new BuildBounds(1, 500, 256, 262144, 2000, 1048576, 10485760, 0);
    assertThrows(IllegalArgumentException.class, () -> GroupedSuggestionsBuilder.build(BuildConfig.fromQueryFile(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), queriesFile, outDir,
        RankingConfig.defaults(), tooSmallMaxInputs)));

    assertEquals(pointerBefore, Files.readString(g1.currentPointerFile(), StandardCharsets.UTF_8));
    assertEquals(artifactShaBefore, ServingContextFingerprint.sha256File(
        g1.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));
  }

  @Test
  void cliCommandBuildsGenerationAndReportsStructuredSummaryAndErrors() throws Exception {
    SyntheticFixture fx = createRichFixture(tempDir);
    Path queriesFile = tempDir.resolve("cli-queries.txt");
    Files.writeString(queriesFile, "cell\nCL:0000066\n", StandardCharsets.UTF_8);
    Path outDir = tempDir.resolve("cli-out");

    ByteArrayOutputStream helpOut = new ByteArrayOutputStream();
    ByteArrayOutputStream helpErr = new ByteArrayOutputStream();
    assertEquals(0, GroupedSuggestionsBuilderCommand.run(
        new String[]{"--help"}, new PrintStream(helpOut), new PrintStream(helpErr)));
    assertTrue(helpOut.toString(StandardCharsets.UTF_8).contains("--catalog"));

    ByteArrayOutputStream badOut = new ByteArrayOutputStream();
    ByteArrayOutputStream badErr = new ByteArrayOutputStream();
    assertEquals(2, GroupedSuggestionsBuilderCommand.run(
        new String[]{"--unknown-flag", "x"}, new PrintStream(badOut), new PrintStream(badErr)));

    ByteArrayOutputStream okOut = new ByteArrayOutputStream();
    ByteArrayOutputStream okErr = new ByteArrayOutputStream();
    int code = GroupedSuggestionsBuilderCommand.run(new String[]{
        "--catalog", fx.catalogPath().toString(),
        "--index", fx.indexPath().toString(),
        "--local-ontologies", "CL,GO",
        "--local-roots-ontologies", "AGRO",
        "--queries", queriesFile.toString(),
        "--output", outDir.toString(),
        "--ranking-enabled", "true",
        "--max-members-per-group", "128"
    }, new PrintStream(okOut), new PrintStream(okErr));
    assertEquals(0, code, okErr.toString(StandardCharsets.UTF_8));
    JsonNode summary = JSON.readTree(okOut.toString(StandardCharsets.UTF_8));
    assertTrue(GroupedSuggestionsContract.isSafeGenerationId(summary.path("generationId").asText()));
    assertEquals(3, summary.path("servedReleaseCount").asInt());
    assertEquals(2, summary.path("counters").path("materializedQueries").asInt());

    // Invalid boolean / missing required options exit with code 2
    assertEquals(2, GroupedSuggestionsBuilderCommand.run(
        new String[]{"--catalog", fx.catalogPath().toString()}, new PrintStream(badOut), new PrintStream(badErr)));
    assertEquals(2, GroupedSuggestionsBuilderCommand.run(
        new String[]{"--catalog", fx.catalogPath().toString(), "--index", fx.indexPath().toString(),
            "--local-ontologies", "CL", "--queries", queriesFile.toString(), "--output", outDir.toString(),
            "--ranking-enabled", "maybe"},
        new PrintStream(badOut), new PrintStream(badErr)));

    // Real separate-JVM subprocess offline build -> fresh reader opens persisted generation
    Path subprocessOut = tempDir.resolve("subprocess-out");
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String classpath = System.getProperty("java.class.path");
    Process proc = new ProcessBuilder(
        javaBin, "-cp", classpath, GroupedSuggestionsBuilderCommand.class.getName(),
        "--catalog", fx.catalogPath().toString(),
        "--index", fx.indexPath().toString(),
        "--local-ontologies", "CL,GO,AGRO",
        "--queries", queriesFile.toString(),
        "--output", subprocessOut.toString())
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .start();
    String procOut = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, proc.waitFor(), "Subprocess build failed: " + procOut);
    JsonNode procSummary = JSON.readTree(procOut);
    String procGenId = procSummary.path("generationId").asText();

    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized());
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             subprocessOut, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
      assertTrue(reader.reloadNow());
      assertEquals(procGenId, reader.activeGenerationId().orElseThrow());
      assertTrue(reader.lookup("cell", 10).isPresent());
      assertTrue(reader.lookup("CL:0000066", 10).isPresent());
    }
  }
}
