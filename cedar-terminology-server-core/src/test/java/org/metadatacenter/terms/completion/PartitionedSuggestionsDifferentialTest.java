package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildResult;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.ProjectedSuggestions;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilderAndParityTest.SyntheticFixture;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SearchSuggestionsResponse;
import org.metadatacenter.terms.completion.GroupedSuggestionsRequestValidator.ValidatedRequest;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionOptions;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionedBuildResult;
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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exhaustive differential parity tests comparing {@link PartitionedSuggestionsBuilder} against both
 * serial {@link GroupedSuggestionsBuilder} and full {@link VersionAwareSearchService} across
 * partition counts, worker counts, shuffled/sorted inputs, Unicode, synonyms, exact identifiers,
 * bounds, disk spills, fallback paths, unsupported request envelopes, and CLI invocations.
 */
class PartitionedSuggestionsDifferentialTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir
  Path tempDir;

  static SyntheticFixture createExtendedFixture(Path root) throws Exception {
    Path storeDir = Files.createDirectories(root.resolve("store-ext"));
    Path snapDir = Files.createDirectories(storeDir.resolve("snapshots"));
    Path catalogPath = storeDir.resolve("catalog.sqlite");
    Path indexPath = storeDir.resolve("search-index.sqlite");
    Map<String, Path> snapshots = new LinkedHashMap<>();

    // 1. CL (OBO Foundry, defining for CL_*, rich synonyms + ExactSynonym + hiddenLabel + pref_copy)
    Path clSnap = snapDir.resolve("CL-v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(clSnap.toString())) {
      s.initSchema();
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000000", "cell");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000066", "epithelial cell");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000084", "T cell");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000099", "cell", true, null);
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000540", "neuron");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000738", "leukocyte");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000800", "cellular component");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000801", "cellular process");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000802", "cellular death");
      s.addEdge("http://purl.obolibrary.org/obo/CL_0000066", "http://purl.obolibrary.org/obo/CL_0000000", "rdfs:subClassOf");
      s.addEdge("http://purl.obolibrary.org/obo/CL_0000084", "http://purl.obolibrary.org/obo/CL_0000000", "rdfs:subClassOf");
      s.addEdge("http://purl.obolibrary.org/obo/CL_0000540", "http://purl.obolibrary.org/obo/CL_0000000", "rdfs:subClassOf");
      s.addEdge("http://purl.obolibrary.org/obo/CL_0000801", "http://purl.obolibrary.org/obo/CL_0000800", "rdfs:subClassOf");
      s.addEdge("http://purl.obolibrary.org/obo/CL_0000802", "http://purl.obolibrary.org/obo/CL_0000800", "rdfs:subClassOf");
      s.materialize();
    }
    snapshots.put("CL", clSnap);

    // 2. GO (BioPortal, defining for GO_*, imports CL_0000066, Unicode, >10 window-10 divergence, many identical labels)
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
      for (int i = 0; i < 15; i++) {
        s.addConcept("http://purl.obolibrary.org/obo/GO_100" + String.format(java.util.Locale.ROOT, "%04d", i),
            String.format(java.util.Locale.ROOT, "win a%02d", i));
      }
      for (int i = 0; i < 12; i++) {
        String parent = "http://purl.obolibrary.org/obo/GO_200" + String.format(java.util.Locale.ROOT, "%04d", i);
        String child = "http://purl.obolibrary.org/obo/GO_210" + String.format(java.util.Locale.ROOT, "%04d", i);
        s.addConcept(parent, String.format(java.util.Locale.ROOT, "win branch group %02d", i));
        s.addConcept(child, String.format(java.util.Locale.ROOT, "descendant %02d", i));
        s.addEdge(child, parent, "rdfs:subClassOf");
      }
      // Non-ASCII uppercase vs lowercase labels (>10 groups for "ecole")
      s.addConcept("http://purl.obolibrary.org/obo/GO_3000001", "ÉCOLE");
      s.addConcept("http://purl.obolibrary.org/obo/GO_3000002", "école");
      for (int i = 0; i < 12; i++) {
        s.addConcept("http://purl.obolibrary.org/obo/GO_3001" + String.format(java.util.Locale.ROOT, "%03d", i),
            String.format(java.util.Locale.ROOT, "ecole extra %02d", i));
      }
      // Many identical labels ("homonym")
      for (int i = 0; i < 8; i++) {
        s.addConcept("http://purl.obolibrary.org/obo/GO_400" + String.format(java.util.Locale.ROOT, "%04d", i),
            "homonym");
      }
      // Raw '+' vs '%2B' IRIs
      s.addConcept("http://example.org/term+1", "plus literal");
      s.addConcept("http://example.org/term%2B1", "encoded plus literal");
      // Prefix chain family for ASCII candidate reuse ("protein ...")
      for (int i = 0; i < 40; i++) {
        String iri = "http://purl.obolibrary.org/obo/GO_500" + String.format(java.util.Locale.ROOT, "%04d", i);
        String label = String.format(java.util.Locale.ROOT, "protein kinase %02d", i);
        s.addConcept(iri, label);
        if (i % 3 == 0) {
          String child = "http://purl.obolibrary.org/obo/GO_510" + String.format(java.util.Locale.ROOT, "%04d", i);
          s.addConcept(child, String.format(java.util.Locale.ROOT, "protein kinase child %02d", i));
          s.addEdge(child, iri, "rdfs:subClassOf");
        }
      }
      s.materialize();
    }
    snapshots.put("GO", goSnap);

    // 3. AGRO (AgroPortal custom sourceSystem, imports CL_0000000)
    Path agroSnap = snapDir.resolve("AGRO-v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(agroSnap.toString())) {
      s.initSchema();
      s.setMeta(SourcePresentation.META_KEY,
          "{\"sourceSystem\":\"agroportal\",\"authorityLabel\":\"AgroPortal\"}");
      s.addConcept("http://purl.obolibrary.org/obo/CL_0000000", "Cell");
      s.addConcept("http://agro.example/aquifer", "aquifer");
      s.addConcept("http://agro.example/aquifer-sub", "confined aquifer");
      s.addConcept("http://agro.example/homonym-a", "Homonym");
      s.addEdge("http://agro.example/aquifer-sub", "http://agro.example/aquifer", "rdfs:subClassOf");
      s.materialize();
    }
    snapshots.put("AGRO", agroSnap);

    // 4. SECRET (unauthorized — must never appear in results)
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
                  "http://purl.obolibrary.org/obo/CL_0000000", "cell", "Nerve cell"),
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000738", "leukocyte", false, null, false, 0,
                  null, null, "White blood cell"),
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000800", "cellular component", false, null, true, 2,
                  null, null, "Part of a cell"),
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000801", "cellular process", false, null, false, 0,
                  "http://purl.obolibrary.org/obo/CL_0000800", "cellular component", "Process at cellular level"),
              new IndexedTerm("CL", "http://purl.obolibrary.org/obo/CL_0000802", "cellular death", false, null, false, 0,
                  "http://purl.obolibrary.org/obo/CL_0000800", "cellular component", null)),
          Map.of(
              "http://purl.obolibrary.org/obo/CL_0000000", List.of(
                  new IndexedName("synonym", "en", "cell")), // pref_copy=1!
              "http://purl.obolibrary.org/obo/CL_0000066", List.of(
                  new IndexedName("oio:hasExactSynonym", "en", "epitheliocyte"),
                  new IndexedName("synonym", "en", "epitheliocyte cell")),
              "http://purl.obolibrary.org/obo/CL_0000084", List.of(
                  new IndexedName("synonym", "en", "T-lymphocyte")),
              "http://purl.obolibrary.org/obo/CL_0000738", List.of(
                  new IndexedName("skos:hiddenLabel", "en", "leucocyte"),
                  new IndexedName("oio:hasExactSynonym", "en", "white blood cell"))));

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
        goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_100" + String.format(java.util.Locale.ROOT, "%04d", i),
            String.format(java.util.Locale.ROOT, "win a%02d", i), false, null, false, 0, null, null, null));
      }
      for (int i = 0; i < 12; i++) {
        String parent = "http://purl.obolibrary.org/obo/GO_200" + String.format(java.util.Locale.ROOT, "%04d", i);
        goTerms.add(new IndexedTerm("GO", parent, String.format(java.util.Locale.ROOT, "win branch group %02d", i),
            false, null, true, 1 + i, null, null, null));
      }
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_3000001", "ÉCOLE", false, null, false, 0,
          null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_3000002", "école", false, null, false, 0,
          null, null, null));
      for (int i = 0; i < 12; i++) {
        goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_3001" + String.format(java.util.Locale.ROOT, "%03d", i),
            String.format(java.util.Locale.ROOT, "ecole extra %02d", i), false, null, false, 0, null, null, null));
      }
      for (int i = 0; i < 8; i++) {
        goTerms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_400" + String.format(java.util.Locale.ROOT, "%04d", i),
            "homonym", i == 7, null, i < 3, i < 3 ? (i + 2) : 0, null, null, i % 2 == 0 ? "Def " + i : null));
      }
      goTerms.add(new IndexedTerm("GO", "http://example.org/term+1", "plus literal", false, null, false, 0, null, null, null));
      goTerms.add(new IndexedTerm("GO", "http://example.org/term%2B1", "encoded plus literal", false, null, false, 0, null, null, null));
      for (int i = 0; i < 40; i++) {
        String iri = "http://purl.obolibrary.org/obo/GO_500" + String.format(java.util.Locale.ROOT, "%04d", i);
        goTerms.add(new IndexedTerm("GO", iri, String.format(java.util.Locale.ROOT, "protein kinase %02d", i),
            false, null, i % 3 == 0, i % 3 == 0 ? (1 + i) : 0, null, null, i % 2 == 0 ? "Enzyme " + i : null));
      }

      Map<String, List<IndexedName>> goNames = new LinkedHashMap<>();
      goNames.put("http://purl.obolibrary.org/obo/GO_0000004", List.of(
          new IndexedName("synonym", "fr", "mélanome malin")));
      goNames.put("http://purl.obolibrary.org/obo/GO_5000005", List.of(
          new IndexedName("oio:hasExactSynonym", "en", "kinase enzyme 05"),
          new IndexedName("synonym", "en", "phosphotransferase-05")));
      index.replaceOntology("GO", "go-hash-v1", "2026-12-01T00:00:00Z", goTerms, goNames);

      index.replaceOntology("AGRO", "agro-hash-v1", "2026-12-01T00:00:00Z",
          List.of(
              new IndexedTerm("AGRO", "http://purl.obolibrary.org/obo/CL_0000000", "Cell", false, null, true, 1,
                  null, null, null),
              new IndexedTerm("AGRO", "http://agro.example/aquifer", "aquifer", false, null, true, 1,
                  null, null, "Underground water"),
              new IndexedTerm("AGRO", "http://agro.example/homonym-a", "Homonym", false, null, true, 4,
                  null, null, "Agro homonym")),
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

  private static List<String> comprehensiveQueries() {
    return List.of(
        "",
        "   ",
        "a",
        "bad\u0007ctrl",
        "ce",
        "cel",
        "cell",
        "cell",
        "Cell",
        "CELL",
        "cellu",
        "cellul",
        "cellular",
        "cellular c",
        "cellular p",
        "ep",
        "epi",
        "epith",
        "epitheliocyte",
        "leucocyte",
        "white blood cell",
        "mel",
        "melan",
        "melanome",
        "aquifere",
        "aquifère",
        "細胞",
        "ecole",
        "win",
        "win a",
        "win branch",
        "hom",
        "homonym",
        "Homonym",
        "pr",
        "pro",
        "prot",
        "prote",
        "protei",
        "protein",
        "protein k",
        "protein ki",
        "protein kin",
        "protein kinase",
        "protein kinase 0",
        "protein kinase 1",
        "protein kinase 2",
        "kinase enzyme",
        "phosphotransferase-05",
        "--",
        "CL:0000066",
        "cl:0000066",
        "GO_0005634",
        "http://purl.obolibrary.org/obo/CL_0000084",
        "http://example.org/term+1",
        "http://example.org/term%2B1",
        "secret only",
        "zzz",
        "zzza",
        "zzzab",
        "zzzabc"
    );
  }

  @Test
  void matchesSerialAndFullSearchAcross1_2_7_UnevenPartitionsShuffledAndSortedStreams() throws Exception {
    SyntheticFixture fx = createExtendedFixture(tempDir);
    String catalogShaBefore = ServingContextFingerprint.sha256File(fx.catalogPath());
    String indexShaBefore = ServingContextFingerprint.sha256File(fx.indexPath());

    List<String> rawInputs = comprehensiveQueries();
    Path serialOut = tempDir.resolve("serial-out");
    BuildResult serial = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), rawInputs, serialOut,
        RankingConfig.defaults(), BuildBounds.defaults()));

    // Shuffled permutation with exact same lines (including blanks, duplicates, invalids).
    List<String> shuffled = new ArrayList<>(rawInputs);
    Collections.shuffle(shuffled, new Random(20261213L));

    // Test 1, 2, 7 partitions, uneven partitionSize=5, workers=1 and workers=4, and disabled reuse!
    List<PartitionOptions> matrix = List.of(
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(1).withWorkers(1),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(2).withWorkers(2),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(7).withWorkers(4),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitionSize(5).withWorkers(4),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(7).withWorkers(4).withAllowEquivalenceReuse(false),
        // Tight workingBytes (64 KiB) to force external sort + candidate stack + fold grouper spills!
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(3).withWorkers(2)
            .withWorkingBytes(PartitionedSuggestionsConfig.MIN_WORKING_BYTES)
    );

    byte[] serialDbBytes = Files.readAllBytes(serial.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE));
    byte[] serialManifestBytes = Files.readAllBytes(serial.generationDir().resolve(GroupedSuggestionsContract.MANIFEST_FILE));

    int runIdx = 0;
    for (PartitionOptions opts : matrix) {
      Path partOut = tempDir.resolve("part-out-" + runIdx);
      List<String> inputs = (runIdx % 2 == 0) ? rawInputs : shuffled;
      PartitionedBuildResult res = PartitionedSuggestionsBuilder.build(
          BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), inputs, partOut,
              RankingConfig.defaults(), BuildBounds.defaults()),
          opts);

      BuildResult br = res.buildResult();
      assertEquals(serial.manifest(), br.manifest(), "Manifest mismatch for matrix idx=" + runIdx);
      assertEquals(serial.manifest().generationId(), br.manifest().generationId());
      assertEquals(serial.manifest().payloadDigest(), br.manifest().payloadDigest());
      assertArrayEquals(serialManifestBytes,
          Files.readAllBytes(br.generationDir().resolve(GroupedSuggestionsContract.MANIFEST_FILE)));
      assertArrayEquals(serialDbBytes,
          Files.readAllBytes(br.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));

      if (opts.allowEquivalenceReuse()) {
        assertTrue(res.metrics().totalAvoidedSearchCalls() > 0,
            "Expected proven-equivalent avoided work for runIdx=" + runIdx + ": " + res.metrics());
        assertTrue(res.metrics().avoidedWindow10Calls() > 0);
        assertTrue(res.metrics().avoidedPrefixSubsetCalls() > 0);
        assertTrue(res.metrics().avoidedEmptyPrefixCalls() > 0);
        assertTrue(res.metrics().avoidedCaseVariantCalls() > 0);
        // "ecole" triggers Unicode window-10 fallback to unrestricted reference replay!
        assertTrue(res.metrics().fallbackReferenceCalls() >= 1,
            "Expected fallback for Unicode window-10 divergence ('ecole'): " + res.metrics());
      } else {
        assertEquals(0L, res.metrics().avoidedWindow10Calls());
        assertEquals(res.metrics().serialEquivalentSearchCalls(), res.metrics().fallbackReferenceCalls());
      }
      runIdx++;
    }

    // Sorted query stream (--sorted-queries) produces exact parity with serial!
    List<String> validSorted = new ArrayList<>();
    TreeSet<String> dedup = new TreeSet<>();
    for (String line : rawInputs) {
      String trimmed = line.trim();
      if (!trimmed.isEmpty() && GroupedSuggestionsRequestValidator.isValidCorpusQuery(trimmed, 500)) {
        dedup.add(trimmed);
      }
    }
    validSorted.addAll(dedup);
    // Include consecutive duplicate and blanks/invalids inside sorted stream to verify exact counter parity.
    List<String> sortedStreamLines = new ArrayList<>();
    sortedStreamLines.add("");
    sortedStreamLines.add("   ");
    sortedStreamLines.add("a");
    sortedStreamLines.add("bad\u0007ctrl");
    for (String q : validSorted) {
      sortedStreamLines.add(q);
      if ("cell".equals(q)) {
        sortedStreamLines.add("cell");
      }
    }
    Path sortedFile = tempDir.resolve("sorted-queries.txt");
    Files.write(sortedFile, sortedStreamLines, StandardCharsets.UTF_8);

    Path sortedOut = tempDir.resolve("sorted-part-out");
    PartitionedBuildResult sortedRes = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(fx.catalogPath(), fx.indexPath(), fx.authorized(), sortedFile, sortedOut,
            RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(7).withWorkers(3).withSortedInput(true));
    assertEquals(serial.manifest(), sortedRes.buildResult().manifest());
    assertArrayEquals(serialDbBytes,
        Files.readAllBytes(sortedRes.buildResult().generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));

    // Out-of-order input with sortedInput=true MUST fail loudly!
    Path unsortedFile = tempDir.resolve("unsorted-queries.txt");
    Files.writeString(unsortedFile, "zebra\nalpha\n", StandardCharsets.UTF_8);
    assertThrows(IllegalArgumentException.class, () -> PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(fx.catalogPath(), fx.indexPath(), fx.authorized(), unsortedFile,
            tempDir.resolve("unsorted-fail"), RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(2).withSortedInput(true)));

    // Verify 100% parity against BOTH serial reader AND full VersionAwareSearchService at limit=10 & limit=25!
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized());
         GroupedSuggestionsReader serialReader = new GroupedSuggestionsReader(
             serialOut, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults());
         GroupedSuggestionsReader partReader = new GroupedSuggestionsReader(
             sortedOut, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {

      assertTrue(serialReader.reloadNow());
      assertTrue(partReader.reloadNow());
      assertEquals(serialReader.activeGenerationId(), partReader.activeGenerationId());

      VersionAwareSearchService oracle = new VersionAwareSearchService(provider, index);
      for (String q : validSorted) {
        for (int limit : List.of(10, 25)) {
          SearchResponse expectedResp = oracle.search(
              SearchRequest.paged(q, List.of("class", "branch"), List.of(), null, limit, 0));
          ProjectedSuggestions expected = GroupedSuggestionsBuilder.project(expectedResp);

          SearchSuggestionsResponse serialAns = serialReader.lookup(q, limit).orElseThrow();
          SearchSuggestionsResponse partAns = partReader.lookup(q, limit).orElseThrow();
          assertEquals(serialAns, partAns, "Serial vs partitioned mismatch for '" + q + "' @" + limit);
          assertEquals(expected.classes(), partAns.classes(), "Oracle class mismatch for '" + q + "' @" + limit);
          assertEquals(expected.branches(), partAns.branches(), "Oracle branch mismatch for '" + q + "' @" + limit);
        }
      }

      // Unsupported scopes, pins, constraints, offsets, and limits must never be answered globally.
      assertInstanceOf(ValidatedRequest.Unsupported.class, GroupedSuggestionsRequestValidator.parseAndValidate(
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceAcronym\":\"CL\"}],\"limit\":10}"));
      assertInstanceOf(ValidatedRequest.Unsupported.class, GroupedSuggestionsRequestValidator.parseAndValidate(
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"sources\":[{\"sourceAcronym\":\"CL\",\"version\":\"cl-hash-v1\"}],\"limit\":10}"));
      assertInstanceOf(ValidatedRequest.Unsupported.class, GroupedSuggestionsRequestValidator.parseAndValidate(
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"lang\":\"fr\",\"limit\":10}"));
      assertInstanceOf(ValidatedRequest.Unsupported.class, GroupedSuggestionsRequestValidator.parseAndValidate(
          "{\"query\":\"cell\",\"types\":[\"class\",\"branch\"],\"offset\":10,\"limit\":10}"));
      assertInstanceOf(ValidatedRequest.Unsupported.class, GroupedSuggestionsRequestValidator.parseAndValidate(
          "{\"query\":\"cell\",\"types\":[\"class\"],\"limit\":10}"));
      assertTrue(partReader.lookup("cell", 15).isEmpty());
      assertTrue(partReader.lookup("unmaterialized-key", 10).isEmpty());
    }

    // Read-only guarantee on catalog and search index.
    assertEquals(catalogShaBefore, ServingContextFingerprint.sha256File(fx.catalogPath()));
    assertEquals(indexShaBefore, ServingContextFingerprint.sha256File(fx.indexPath()));
  }

  @Test
  void enforcesGlobalBudgetsOversizedGroupsCustomRankingAndFallbackPathsIdenticallyToSerial() throws Exception {
    SyntheticFixture fx = createExtendedFixture(tempDir);
    List<String> queries = List.of(
        "cell", "homonym", "protein", "protein k", "protein kinase", "win",
        "GO_0005634", "aquifere", "melanome", "epitheliocyte", "細胞", "ecole", "no such match");

    // 1. Tight global storage budget + per-query budget + member limit across 5 shuffled partitions & 4 workers
    List<String> shuffled = new ArrayList<>(queries);
    Collections.shuffle(shuffled, new Random(99L));

    BuildBounds tightBounds = new BuildBounds(100, 500, 6, 1500, 1000, 2500, 1800, 0);
    BuildResult serialTight = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
        tempDir.resolve("serial-tight"), RankingConfig.defaults(), tightBounds));
    PartitionedBuildResult partTight = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), shuffled,
            tempDir.resolve("part-tight"), RankingConfig.defaults(), tightBounds),
        PartitionOptions.defaults(tightBounds).withPartitions(5).withWorkers(4));

    assertEquals(serialTight.manifest(), partTight.buildResult().manifest());
    assertTrue(partTight.buildResult().manifest().counters().unsupportedOversizedGroup() >= 1,
        partTight.buildResult().manifest().counters().toString());
    assertTrue(partTight.buildResult().manifest().counters().unsupportedQueryBudget() >= 1,
        partTight.buildResult().manifest().counters().toString());
    assertTrue(partTight.buildResult().manifest().counters().unsupportedStorageBudget() >= 1,
        partTight.buildResult().manifest().counters().toString());
    assertArrayEquals(
        Files.readAllBytes(serialTight.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)),
        Files.readAllBytes(partTight.buildResult().generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));

    // 2. Ranking disabled and custom ranking bonuses (definitionBeforePrior=true)
    for (RankingConfig rc : List.of(
        new RankingConfig(false, false, 0.12, 0.06, 0.15),
        new RankingConfig(true, true, 0.25, 0.10, 0.30))) {
      String tag = rc.rankingEnabled() ? "custom-rank" : "no-rank";
      BuildResult serialRank = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
          fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
          tempDir.resolve("serial-" + tag), rc, BuildBounds.defaults()));
      PartitionedBuildResult partRank = PartitionedSuggestionsBuilder.build(
          BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), shuffled,
              tempDir.resolve("part-" + tag), rc, BuildBounds.defaults()),
          PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(4).withWorkers(3));
      assertEquals(serialRank.manifest(), partRank.buildResult().manifest());
      assertArrayEquals(
          Files.readAllBytes(serialRank.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)),
          Files.readAllBytes(partRank.buildResult().generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));
    }

    // 3. Fallback when index contains a term with pref_label IS NULL (must trigger window-10 reference fallback!)
    Path nullFixtureRoot = tempDir.resolve("null-pref-fx");
    SyntheticFixture nullFx = createExtendedFixture(nullFixtureRoot);
    try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + nullFx.indexPath());
         var st = conn.createStatement()) {
      st.executeUpdate(
          "INSERT INTO term(acronym, iri, pref_label, obsolete, has_children, descendant_count) "
              + "VALUES ('GO', 'http://purl.obolibrary.org/obo/GO_9999999', NULL, 0, 0, 0)");
      st.executeUpdate(
          "INSERT INTO name(term_id, property, lang, value, ont, pref_copy) "
              + "SELECT term_id, 'synonym', 'en', 'win null label', 'o474f', 0 FROM term "
              + "WHERE iri = 'http://purl.obolibrary.org/obo/GO_9999999'");
      st.executeUpdate("INSERT INTO name_fts(name_fts) VALUES('rebuild')");
    }
    BuildResult serialNull = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        nullFx.catalogPath(), nullFx.indexPath(), nullFx.authorized(),
        List.of("win", "cell", "protein", "protein k"),
        tempDir.resolve("serial-null"), RankingConfig.defaults(), BuildBounds.defaults()));
    PartitionedBuildResult partNull = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(nullFx.catalogPath(), nullFx.indexPath(), nullFx.authorized(),
            List.of("win", "cell", "protein", "protein k"),
            tempDir.resolve("part-null"), RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(2).withWorkers(2));
    assertEquals(serialNull.manifest(), partNull.buildResult().manifest());
    assertTrue(partNull.metrics().fallbackReferenceCalls() >= 4,
        "Expected reference fallback for window-10 when null pref_labels exist: " + partNull.metrics());
    assertArrayEquals(
        Files.readAllBytes(serialNull.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)),
        Files.readAllBytes(partNull.buildResult().generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));

    // 4. Legacy index without rebuildLabelOrder() (maintainsLabelOrder == false) matches serial identically.
    Path legacyRoot = tempDir.resolve("legacy-index-fx");
    SyntheticFixture legacyFx = createExtendedFixture(legacyRoot);
    try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + legacyFx.indexPath());
         var st = conn.createStatement()) {
      for (String ev : List.of("INSERT", "DELETE", "UPDATE")) {
        st.executeUpdate("DROP TRIGGER IF EXISTS maintain_fold_" + ev);
      }
      st.executeUpdate("DROP TABLE IF EXISTS term_fold_live");
      st.executeUpdate("DROP TABLE IF EXISTS fold_anchor");
    }
    BuildResult serialLegacy = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        legacyFx.catalogPath(), legacyFx.indexPath(), legacyFx.authorized(),
        List.of("cell", "protein", "protein k", "win", "ecole", "CL:0000066"),
        tempDir.resolve("serial-legacy"), RankingConfig.defaults(), BuildBounds.defaults()));
    PartitionedBuildResult partLegacy = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(legacyFx.catalogPath(), legacyFx.indexPath(), legacyFx.authorized(),
            List.of("cell", "protein", "protein k", "win", "ecole", "CL:0000066"),
            tempDir.resolve("part-legacy"), RankingConfig.defaults(), BuildBounds.defaults()),
        PartitionOptions.defaults(BuildBounds.defaults()).withPartitions(3).withWorkers(2));
    assertFalse(partLegacy.buildResult().manifest().servingContext().indexMaintainsLabelOrder());
    assertEquals(serialLegacy.manifest(), partLegacy.buildResult().manifest());
    assertArrayEquals(
        Files.readAllBytes(serialLegacy.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)),
        Files.readAllBytes(partLegacy.buildResult().generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));

    // 5. Exact GROUP_BYTE_LIMIT vs GROUP_MEMBER_LIMIT precedence inside candidate-reuse fast path.
    BuildBounds precedenceBounds = new BuildBounds(100, 500, 5, 450, 1000, 10_000, 100_000, 0);
    List<String> precQueries = List.of("ho", "hom", "homo", "homonym", "pr", "pro", "protein", "protein k");
    BuildResult serialPrec = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), precQueries,
        tempDir.resolve("serial-prec"), RankingConfig.defaults(), precedenceBounds));
    PartitionedBuildResult partPrec = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), precQueries,
            tempDir.resolve("part-prec"), RankingConfig.defaults(), precedenceBounds),
        PartitionOptions.defaults(precedenceBounds).withPartitions(2).withWorkers(2));
    assertEquals(serialPrec.manifest(), partPrec.buildResult().manifest());
    assertArrayEquals(
        Files.readAllBytes(serialPrec.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)),
        Files.readAllBytes(partPrec.buildResult().generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));
  }

  @Test
  void diskSpillsExerciseExternalSortCandidateStackAndFoldGrouperWithoutChangingOutput() throws Exception {
    SyntheticFixture fx = createExtendedFixture(tempDir);
    // Add 220 extra ASCII "protein" terms to GO so 64 KiB workingBytes forces real DiskBackedFoldGrouper
    // AND PrefixCandidateStack disk spills alongside external query sort spills.
    try (SearchIndexStore idx = SearchIndexStore.openFile(fx.indexPath().toString())) {
      List<IndexedTerm> extra = new ArrayList<>();
      for (int i = 0; i < 220; i++) {
        String iri = "http://purl.obolibrary.org/obo/GO_700" + String.format(java.util.Locale.ROOT, "%04d", i);
        extra.add(new IndexedTerm("GO", iri,
            String.format(java.util.Locale.ROOT, "protein domain family %03d", i),
            false, null, i % 4 == 0, i % 4 == 0 ? (i + 1) : 0, null, null,
            "Detailed synthetic definition text for protein domain family " + i));
      }
      idx.replaceOntology("GO", "go-hash-v1", "2026-12-01T00:00:00Z", extra, Map.of());
      idx.rebuildLabelOrder();
    }

    // Generate 600+ unique queries including deep ASCII prefix chains ("pr" -> "pro" -> ... -> "protein domain family 0")
    // so 64 KiB workingBytes forces external sort spills, candidate stack spills, and fold-grouper spills.
    List<String> queries = new ArrayList<>();
    queries.addAll(List.of(
        "pr", "pro", "prot", "prote", "protei", "protein",
        "protein d", "protein do", "protein dom", "protein doma", "protein domai", "protein domain",
        "protein domain f", "protein domain fa", "protein domain fam", "protein domain family",
        "protein domain family 0", "protein domain family 01", "protein domain family 02",
        "protein domain family 1", "protein domain family 2"));
    for (int i = 0; i < 220; i++) {
      queries.add(String.format(java.util.Locale.ROOT, "protein domain family %03d", i));
      queries.add(String.format(java.util.Locale.ROOT, "synthetic-long-query-prefix-chain-entry-%04d", i));
      queries.add(String.format(java.util.Locale.ROOT, "other-bucket-term-variant-%04d", i));
    }
    Collections.shuffle(queries, new Random(777L));

    BuildBounds bounds = BuildBounds.defaults();
    BuildResult serial = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
        tempDir.resolve("serial-spill"), RankingConfig.defaults(), bounds));

    PartitionOptions tightMem = PartitionOptions.defaults(bounds)
        .withPartitions(3)
        .withWorkers(2)
        .withWorkingBytes(PartitionedSuggestionsConfig.MIN_WORKING_BYTES);

    PartitionedBuildResult part = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(), queries,
            tempDir.resolve("part-spill"), RankingConfig.defaults(), bounds),
        tightMem);

    assertEquals(serial.manifest(), part.buildResult().manifest());
    assertArrayEquals(
        Files.readAllBytes(serial.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)),
        Files.readAllBytes(part.buildResult().generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));
    assertTrue(part.metrics().externalSortSpillRuns() > 0,
        "Expected external sort spill runs at 64 KiB workingBytes: " + part.metrics());
    assertTrue(part.metrics().diskSpilledGroupings() > 0,
        "Expected DiskBackedFoldGrouper disk spills at 64 KiB workingBytes: " + part.metrics());
    assertTrue(part.metrics().candidateStackSpills() > 0,
        "Expected PrefixCandidateStack disk spills at 64 KiB workingBytes: " + part.metrics());
    assertTrue(part.metrics().avoidedPrefixSubsetCalls() > 0,
        "Expected proven-equivalent prefix-subset reuse: " + part.metrics());
  }

  @Test
  void cliPreservesDefaultSerialBehaviorSupportsPartitionedOptionsAndWorksInSubprocess() throws Exception {
    SyntheticFixture fx = createExtendedFixture(tempDir);
    Path queriesFile = tempDir.resolve("cli-queries.txt");
    Files.writeString(queriesFile, String.join("\n",
        "cell", "Cell", "cellu", "cellular", "protein", "protein k", "CL:0000066", "ecole", "melanome") + "\n",
        StandardCharsets.UTF_8);

    // 1. Default CLI command (no partitioned options) runs serial path unchanged (no "partitioned" field).
    Path defaultOut = tempDir.resolve("cli-default-out");
    ByteArrayOutputStream defOut = new ByteArrayOutputStream();
    ByteArrayOutputStream defErr = new ByteArrayOutputStream();
    int defCode = GroupedSuggestionsBuilderCommand.run(new String[]{
        "--catalog", fx.catalogPath().toString(),
        "--index", fx.indexPath().toString(),
        "--local-ontologies", "CL,GO,AGRO",
        "--queries", queriesFile.toString(),
        "--output", defaultOut.toString()
    }, new PrintStream(defOut, true, StandardCharsets.UTF_8), new PrintStream(defErr, true, StandardCharsets.UTF_8));
    assertEquals(0, defCode, defErr.toString(StandardCharsets.UTF_8));
    JsonNode defSummary = JSON.readTree(defOut.toString(StandardCharsets.UTF_8));
    assertFalse(defSummary.has("partitioned"), "Default CLI must remain serial without partitioned block");

    // 2. Partitioned CLI options without --partitioned/--partitions/--partition-size must fail with exit code 2.
    ByteArrayOutputStream badOut = new ByteArrayOutputStream();
    ByteArrayOutputStream badErr = new ByteArrayOutputStream();
    assertEquals(2, GroupedSuggestionsBuilderCommand.run(new String[]{
        "--catalog", fx.catalogPath().toString(),
        "--index", fx.indexPath().toString(),
        "--local-ontologies", "CL,GO,AGRO",
        "--queries", queriesFile.toString(),
        "--output", tempDir.resolve("bad-out").toString(),
        "--workers", "2"
    }, new PrintStream(badOut, true, StandardCharsets.UTF_8), new PrintStream(badErr, true, StandardCharsets.UTF_8)));

    // Conflicting --partitions and --partition-size -> exit code 2.
    assertEquals(2, GroupedSuggestionsBuilderCommand.run(new String[]{
        "--catalog", fx.catalogPath().toString(),
        "--index", fx.indexPath().toString(),
        "--local-ontologies", "CL,GO,AGRO",
        "--queries", queriesFile.toString(),
        "--output", tempDir.resolve("bad-out-2").toString(),
        "--partitions", "2",
        "--partition-size", "3"
    }, new PrintStream(badOut, true, StandardCharsets.UTF_8), new PrintStream(badErr, true, StandardCharsets.UTF_8)));

    // 3. Separate-JVM subprocess partitioned CLI matches default serial output byte-for-byte!
    Path partOut = tempDir.resolve("cli-part-out");
    Path spillDir = tempDir.resolve("cli-spill");
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String classpath = System.getProperty("java.class.path");
    Process proc = new ProcessBuilder(
        javaBin, "-cp", classpath, GroupedSuggestionsBuilderCommand.class.getName(),
        "--catalog", fx.catalogPath().toString(),
        "--index", fx.indexPath().toString(),
        "--local-ontologies", "CL,GO,AGRO",
        "--queries", queriesFile.toString(),
        "--output", partOut.toString(),
        "--partitions", "3",
        "--workers", "2",
        "--spill-dir", spillDir.toString(),
        "--working-bytes", "131072")
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .start();
    String procOut = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, proc.waitFor(), "Subprocess partitioned build failed: " + procOut);
    JsonNode partSummary = JSON.readTree(procOut);
    assertEquals(defSummary.path("generationId").asText(), partSummary.path("generationId").asText());
    assertEquals(defSummary.path("artifactSha256").asText(), partSummary.path("artifactSha256").asText());
    assertEquals(3, partSummary.path("partitioned").path("partitionCount").asInt());
    assertFalse(Files.exists(spillDir), "Spill dir should be cleaned up on success when --keep-work is absent");
  }
}
