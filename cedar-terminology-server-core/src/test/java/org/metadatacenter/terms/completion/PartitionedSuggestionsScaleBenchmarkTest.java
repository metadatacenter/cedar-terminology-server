package org.metadatacenter.terms.completion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildResult;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.ProjectedSuggestions;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SearchSuggestionsResponse;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionOptions;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionedBuildMetrics;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproducible large-scale synthetic benchmark and parity harness over thousands of unique keys.
 *
 * <p>Compares the serial reference builder against the partitioned builder across multiple
 * configurations (parallel + reuse, single-worker + reuse, low-memory spill + reuse, and
 * parallel without equivalence reuse), verifying 100% parity while measuring wall-clock
 * throughput, heap footprint, disk/shard overhead, and avoided search work.
 */
class PartitionedSuggestionsScaleBenchmarkTest {

  private static final String[] DOMAINS = {
      "cardiac", "neural", "hepatic", "renal", "pulmonary",
      "vascular", "immune", "metabolic", "epithelial", "skeletal",
      "lymphatic", "endocrine", "dermal", "synaptic", "mitochondrial",
      "ribosomal", "chromosomal", "membrane", "cytoplasmic", "nuclear"
  };

  private static final String[] NOUNS = {
      "receptor", "pathway", "cell", "tissue", "channel",
      "enzyme", "kinase", "transport", "signaling", "differentiation",
      "regulation", "syndrome", "carcinoma", "inflammation", "fibrosis",
      "development", "homeostasis", "metabolism", "secretion", "junction"
  };

  private static final String[] MODIFIERS = {
      "alpha", "beta", "gamma", "delta", "acute",
      "chronic", "primary", "secondary", "basal", "apical"
  };

  @TempDir
  Path tempDir;

  @Test
  void reproducibleScaleRunOverThousandsOfUniqueKeysMatchesSerialAndMeasuresWorkAvoidance() throws Exception {
    Path storeDir = Files.createDirectories(tempDir.resolve("scale-store"));
    Path snapDir = Files.createDirectories(storeDir.resolve("snapshots"));
    Path catalogPath = storeDir.resolve("catalog.sqlite");
    Path indexPath = storeDir.resolve("search-index.sqlite");

    String[] acronyms = {"CL", "GO", "DOID", "NCIT", "AGRO", "SECRET"};
    Set<String> authorized = Set.of("CL", "GO", "DOID", "NCIT", "AGRO");

    // Create minimal valid snapshot files per ontology (with custom AgroPortal presentation on AGRO).
    Map<String, Path> snapFiles = new LinkedHashMap<>();
    for (String ac : acronyms) {
      Path sf = snapDir.resolve(ac + "-v1.sqlite");
      try (SnapshotStore s = SnapshotStore.openFile(sf.toString())) {
        s.initSchema();
        if ("AGRO".equals(ac)) {
          s.setMeta(SourcePresentation.META_KEY,
              "{\"sourceSystem\":\"agroportal\",\"authorityLabel\":\"AgroPortal\"}");
        }
        s.addConcept("http://purl.obolibrary.org/obo/" + ac + "_0000001", "root " + ac);
        s.materialize();
      }
      snapFiles.put(ac, sf);
    }

    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      String[] backends = {"obofoundry", "bioportal", "obofoundry", "bioportal", "agroportal", "url"};
      double[] priors = {0.92, 0.85, 0.78, 0.72, 0.55, 0.99};
      List<CatalogStore.OntologyBasePrefix> prefixes = new ArrayList<>();
      List<CatalogStore.OntologyPrior> priorList = new ArrayList<>();
      for (int i = 0; i < acronyms.length; i++) {
        String ac = acronyms[i];
        catalog.upsertOntology(new CatalogStore.OntologyInfo(
            ac, ac + " Synthetic Ontology", "http://purl.obolibrary.org/obo/" + ac.toLowerCase(Locale.ROOT) + ".owl", "OWL"));
        catalog.addSnapshot(
            new CatalogStore.SnapshotInfo(ac.toLowerCase(Locale.ROOT) + "-hash-v1", ac, "2026-12", "2026-12-01",
                "2026-12-01T00:00:00Z", "OWL", "subsumption", 800, 200,
                Objects.requireNonNull(snapFiles.get(ac)).toString(), "fh-" + ac, "open"),
            new CatalogStore.SnapshotProvenance(backends[i], null, "2026-12-01"));
        catalog.setTag(ac, CatalogStore.TAG_LATEST, ac.toLowerCase(Locale.ROOT) + "-hash-v1");
        if (!"SECRET".equals(ac)) {
          prefixes.add(new CatalogStore.OntologyBasePrefix(
              ac, "http://purl.obolibrary.org/obo/" + ac + "_", "scale", "2026-12-01T00:00:00Z"));
        }
        priorList.add(new CatalogStore.OntologyPrior(
            ac, priors[i], false, "{}", "v1", "2026-12-01T00:00:00Z"));
      }
      catalog.replaceBasePrefixes("scale", prefixes);
      catalog.upsertPriors(priorList);
    }

    // Populate search-index.sqlite with ~4,200 concepts across 6 ontologies (5 authorized + 1 unauthorized).
    int totalConcepts = 0;
    try (SearchIndexStore index = SearchIndexStore.openFile(indexPath.toString())) {
      index.initSchema();
      for (int oi = 0; oi < acronyms.length; oi++) {
        String ac = acronyms[oi];
        List<IndexedTerm> terms = new ArrayList<>();
        Map<String, List<IndexedName>> names = new LinkedHashMap<>();
        int count = "SECRET".equals(ac) ? 200 : 800;
        for (int i = 0; i < count; i++) {
          String domain = DOMAINS[(i + oi * 3) % DOMAINS.length];
          String noun = NOUNS[(i / DOMAINS.length + oi) % NOUNS.length];
          String mod = MODIFIERS[(i / 7 + oi) % MODIFIERS.length];
          // Mix shared identical labels across ontologies with distinct qualified labels.
          String label;
          if (i < 120) {
            label = domain + " " + noun;
          } else if (i < 600) {
            label = domain + " " + noun + " " + mod + " " + String.format(Locale.ROOT, "%02d", i % 25);
          } else if (i < 740) {
            label = String.format(Locale.ROOT, "%s-%s subtype %03d", domain, noun, i);
          } else {
            label = String.format(Locale.ROOT, "specialized %s %s %03d", domain, mod, i);
          }
          // Intentionally import some CL IRIs into GO and AGRO to exercise imported provenance.
          String iri = (oi == 1 && i < 40)
              ? String.format(Locale.ROOT, "http://purl.obolibrary.org/obo/CL_%07d", i)
              : String.format(Locale.ROOT, "http://purl.obolibrary.org/obo/%s_%07d", ac, i);
          boolean obsolete = (i % 37 == 0);
          boolean hasChildren = (i % 4 == 0);
          int descCount = hasChildren ? (1 + (i * 13) % 900) : 0;
          String def = (i % 3 == 0) ? ("Definition for " + label + " in " + ac) : null;
          terms.add(new IndexedTerm(ac, iri, label, obsolete, null, hasChildren, descCount, null, null, def));

          if (i % 5 == 0) {
            List<IndexedName> syns = new ArrayList<>();
            syns.add(new IndexedName("oio:hasExactSynonym", "en",
                String.format(Locale.ROOT, "syn_%s_%s_%03d", domain, noun, i)));
            if (i % 15 == 0) {
              syns.add(new IndexedName("skos:hiddenLabel", "en",
                  String.format(Locale.ROOT, "old %s %s", domain, noun)));
            }
            names.put(iri, syns);
          }
        }
        // Add Unicode & non-ASCII uppercase edge terms into GO.
        if ("GO".equals(ac)) {
          terms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_9000001", "aquifère", false, null, false, 0, null, null, "French aquifer"));
          terms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_9000002", "ÉCOLE", false, null, false, 0, null, null, null));
          terms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_9000003", "école", false, null, false, 0, null, null, null));
          for (int k = 0; k < 12; k++) {
            terms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_9001" + String.format(Locale.ROOT, "%03d", k),
                String.format(Locale.ROOT, "ecole term %02d", k), false, null, false, 0, null, null, null));
          }
          terms.add(new IndexedTerm("GO", "http://purl.obolibrary.org/obo/GO_9000004", "細胞", false, null, false, 0, null, null, null));
          names.put("http://purl.obolibrary.org/obo/GO_9000001",
              List.of(new IndexedName("synonym", "fr", "nappe aquifère")));
        }
        index.replaceOntology(ac, ac.toLowerCase(Locale.ROOT) + "-hash-v1", "2026-12-01T00:00:00Z", terms, names);
        totalConcepts += terms.size();
      }
      index.rebuildLabelOrder();
    }

    // Generate 3,000+ unique realistic completion queries: typing prefix chains, multi-word chains,
    // case variants, empty-prefix chains, synonyms, Unicode, and exact OBO identifiers.
    Set<String> querySet = new LinkedHashSet<>();
    for (String domain : DOMAINS) {
      // Every typed prefix from length 2 up to full domain word
      for (int len = 2; len <= domain.length(); len++) {
        querySet.add(domain.substring(0, len));
      }
      // Case variants
      querySet.add(Character.toUpperCase(domain.charAt(0)) + domain.substring(1));
      querySet.add(domain.toUpperCase(Locale.ROOT));
      // Multi-word prefix chains across all nouns
      for (int ni = 0; ni < NOUNS.length; ni++) {
        String noun = NOUNS[ni];
        String full = domain + " " + noun;
        for (int len = domain.length() + 2; len <= full.length(); len++) {
          querySet.add(full.substring(0, len));
        }
      }
      // Three-word prefix chains with modifiers
      for (int mi = 0; mi < 4; mi++) {
        String full = domain + " " + NOUNS[mi] + " " + MODIFIERS[mi];
        for (int len = domain.length() + NOUNS[mi].length() + 3; len <= full.length(); len++) {
          querySet.add(full.substring(0, len));
        }
      }
    }
    // Empty-prefix chains (terms absent from corpus)
    for (int e = 0; e < 30; e++) {
      String stem = String.format(Locale.ROOT, "zxqabsent%02d", e);
      for (int len = 3; len <= stem.length(); len++) {
        querySet.add(stem.substring(0, len));
      }
    }
    // Synonym prefixes
    for (int i = 0; i < 60; i++) {
      String domain = DOMAINS[i % DOMAINS.length];
      String noun = NOUNS[(i / DOMAINS.length) % NOUNS.length];
      querySet.add("syn_" + domain + "_" + noun);
      querySet.add("old " + domain);
    }
    // Exact compact & full OBO identifiers
    for (int i = 0; i < 40; i++) {
      querySet.add(String.format(Locale.ROOT, "CL:%07d", i));
      querySet.add(String.format(Locale.ROOT, "GO_%07d", i));
      querySet.add(String.format(Locale.ROOT, "http://purl.obolibrary.org/obo/DOID_%07d", i));
    }
    // Unicode & non-ASCII window-10 divergence
    querySet.addAll(List.of("aquifere", "aquifère", "nappe", "ecole", "細胞"));

    List<String> shuffledQueries = new ArrayList<>(querySet);
    Collections.shuffle(shuffledQueries, new Random(20261213L));
    Path queryFile = tempDir.resolve("scale-queries.txt");
    Files.write(queryFile, shuffledQueries, StandardCharsets.UTF_8);
    assertTrue(shuffledQueries.size() >= 3_000, "Expected >= 3,000 unique keys, got " + shuffledQueries.size());

    BuildBounds bounds = BuildBounds.defaults();
    RankingConfig ranking = RankingConfig.defaults();

    // 1. Serial baseline run
    long serialHeapBefore = usedHeapBytes();
    long serialStart = System.nanoTime();
    BuildResult serial = GroupedSuggestionsBuilder.build(BuildConfig.fromQueryFile(
        catalogPath, indexPath, authorized, queryFile, tempDir.resolve("out-serial"), ranking, bounds));
    long serialMs = Math.max(1L, (System.nanoTime() - serialStart) / 1_000_000L);
    long serialHeapAfter = usedHeapBytes();
    long serialArtifactBytes = serial.manifest().artifactBytes();

    // 2. Partitioned run A: 8 partitions, 4 workers, 8 MiB workingBytes (standard parallel + reuse)
    long partAHeapBefore = usedHeapBytes();
    PartitionedBuildResult partA = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(catalogPath, indexPath, authorized, queryFile,
            tempDir.resolve("out-part-4w"), ranking, bounds),
        PartitionOptions.defaults(bounds).withPartitions(8).withWorkers(4).withWorkingBytes(8L * 1024L * 1024L));
    long partAHeapAfter = usedHeapBytes();

    // 3. Partitioned run B: 8 partitions, 1 worker, 8 MiB workingBytes (isolates algorithmic avoided work)
    PartitionedBuildResult part1W = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(catalogPath, indexPath, authorized, queryFile,
            tempDir.resolve("out-part-1w"), ranking, bounds),
        PartitionOptions.defaults(bounds).withPartitions(8).withWorkers(1).withWorkingBytes(8L * 1024L * 1024L));

    // 4. Partitioned run C: 8 partitions, 4 workers, 128 KiB workingBytes (strict low-memory spill mode)
    PartitionedBuildResult partLowMem = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(catalogPath, indexPath, authorized, queryFile,
            tempDir.resolve("out-part-lowmem"), ranking, bounds),
        PartitionOptions.defaults(bounds).withPartitions(8).withWorkers(4).withWorkingBytes(128L * 1024L));

    // 5. Partitioned run D: 8 partitions, 4 workers, equivalence reuse disabled (parallel reference replay)
    PartitionedBuildResult partNoReuse = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueryFile(catalogPath, indexPath, authorized, queryFile,
            tempDir.resolve("out-part-noreuse"), ranking, bounds),
        PartitionOptions.defaults(bounds).withPartitions(8).withWorkers(4).withAllowEquivalenceReuse(false));

    // Exact 100% manifest, digest, counter, and byte parity across ALL FOUR partitioned configurations!
    byte[] serialDbBytes = Files.readAllBytes(serial.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE));
    for (PartitionedBuildResult run : List.of(partA, part1W, partLowMem, partNoReuse)) {
      assertEquals(serial.manifest(), run.buildResult().manifest());
      assertEquals(serial.manifest().generationId(), run.buildResult().manifest().generationId());
      assertEquals(serial.manifest().payloadDigest(), run.buildResult().manifest().payloadDigest());
      assertArrayEquals(serialDbBytes,
          Files.readAllBytes(run.buildResult().generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE)));
    }

    // Verify genuine avoided work (at least 60% of serial search calls avoided on prefix workload!).
    PartitionedBuildMetrics mA = partA.metrics();
    assertTrue(mA.totalAvoidedSearchCalls() > mA.serialEquivalentSearchCalls() * 60L / 100L,
        "Expected >60% avoided search calls on prefix-heavy workload: " + mA);
    assertTrue(mA.avoidedPrefixSubsetCalls() > 1_000, "Expected substantial prefix-subset reuse: " + mA);
    assertTrue(mA.avoidedWindow10Calls() > 0, "Expected window-10 avoidance: " + mA);
    assertTrue(mA.avoidedEmptyPrefixCalls() > 100, "Expected empty-prefix pruning: " + mA);
    assertTrue(mA.avoidedCaseVariantCalls() > 0, "Expected case-variant reuse: " + mA);
    assertTrue(mA.fallbackReferenceCalls() >= 1, "Expected Unicode window-10 fallback ('ecole'): " + mA);
    assertTrue(partLowMem.metrics().externalSortSpillRuns() > 0,
        "Expected external sort spill in low-memory run: " + partLowMem.metrics());

    // Spot-check real GroupedSuggestionsReader against full VersionAwareSearchService across diverse keys.
    List<String> spotChecks = List.of(
        "ca", "cardiac", "cardiac cell", "CARDIAC", "syn_cardiac_receptor",
        "old cardiac", "CL:0000001", "GO_0000005", "http://purl.obolibrary.org/obo/DOID_0000010",
        "aquifere", "ecole", "細胞", "zxqabsent00");
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         SearchIndexStore index = SearchIndexStore.openForRead(indexPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, authorized);
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             tempDir.resolve("out-part-4w"), catalogPath, indexPath, provider, index, ranking)) {
      assertTrue(reader.reloadNow());
      VersionAwareSearchService oracle = new VersionAwareSearchService(provider, index);
      for (String q : spotChecks) {
        for (int limit : List.of(10, 25)) {
          SearchResponse expectedResp = oracle.search(
              SearchRequest.paged(q, List.of("class", "branch"), List.of(), null, limit, 0));
          ProjectedSuggestions expected = GroupedSuggestionsBuilder.project(expectedResp);
          SearchSuggestionsResponse actual = reader.lookup(q, limit).orElseThrow();
          assertEquals(expected.classes(), actual.classes(), "Scale class parity mismatch for " + q + " @" + limit);
          assertEquals(expected.branches(), actual.branches(), "Scale branch parity mismatch for " + q + " @" + limit);
        }
      }
    }

    // Print reproducible structured benchmark telemetry for reporting.
    long indexBytes = Files.size(indexPath);
    System.out.printf(Locale.ROOT,
        "SCALE_BENCHMARK corpusConcepts=%d indexBytes=%d uniqueQueries=%d artifactBytes=%d%n",
        totalConcepts, indexBytes, shuffledQueries.size(), serialArtifactBytes);
    System.out.printf(Locale.ROOT,
        "SCALE_SERIAL elapsedMs=%d qps=%.1f heapBeforeMB=%.1f heapAfterMB=%.1f serialSearchCalls=%d%n",
        serialMs, (shuffledQueries.size() * 1000.0) / serialMs,
        serialHeapBefore / (1024.0 * 1024.0), serialHeapAfter / (1024.0 * 1024.0),
        shuffledQueries.size() * 2L);
    printPartitionSummary("PART_8P_4W_8MB", partA.metrics(), serialMs, serialArtifactBytes,
        partAHeapBefore, partAHeapAfter);
    printPartitionSummary("PART_8P_1W_8MB", part1W.metrics(), serialMs, serialArtifactBytes, -1, -1);
    printPartitionSummary("PART_8P_4W_128KB", partLowMem.metrics(), serialMs, serialArtifactBytes, -1, -1);
    printPartitionSummary("PART_8P_4W_NOREUSE", partNoReuse.metrics(), serialMs, serialArtifactBytes, -1, -1);

    // 6. Zero-prefix workload control (independent non-overlapping OBO identifiers & isolated queries)
    // to measure honest behavior when prefix-subset reuse does not apply.
    List<String> noPrefixQueries = new ArrayList<>(400);
    for (int i = 0; i < 200; i++) {
      noPrefixQueries.add(String.format(Locale.ROOT, "CL:%07d", i));
      noPrefixQueries.add(String.format(Locale.ROOT, "GO_%07d", i));
    }
    long npSerialStart = System.nanoTime();
    BuildResult npSerial = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        catalogPath, indexPath, authorized, noPrefixQueries, tempDir.resolve("out-np-serial"), ranking, bounds));
    long npSerialMs = Math.max(1L, (System.nanoTime() - npSerialStart) / 1_000_000L);

    PartitionedBuildResult npPart = PartitionedSuggestionsBuilder.build(
        BuildConfig.fromQueries(catalogPath, indexPath, authorized, noPrefixQueries,
            tempDir.resolve("out-np-part"), ranking, bounds),
        PartitionOptions.defaults(bounds).withPartitions(4).withWorkers(4));
    assertEquals(npSerial.manifest(), npPart.buildResult().manifest());
    assertEquals(0L, npPart.metrics().candidateCaptureQueries(), "No wasted candidate captures without prefix overlap");
    assertEquals(400L, npPart.metrics().avoidedWindow10Calls(), "Window-10 proof still halves search calls");
    printPartitionSummary("NOPREFIX_4P_4W", npPart.metrics(), npSerialMs, npSerial.manifest().artifactBytes(), -1, -1);
    System.out.printf(Locale.ROOT, "SCALE_NOPREFIX_SERIAL elapsedMs=%d qps=%.1f artifactBytes=%d%n",
        npSerialMs, (noPrefixQueries.size() * 1000.0) / npSerialMs, npSerial.manifest().artifactBytes());
  }

  private static void printPartitionSummary(String label, PartitionedBuildMetrics m,
                                            long serialMs, long artifactBytes,
                                            long heapBefore, long heapAfter) {
    long elapsed = Math.max(1L, m.elapsedMillis());
    double qps = (m.evaluatedQueries() * 1000.0) / elapsed;
    double speedup = (double) serialMs / elapsed;
    double avoidedPct = m.serialEquivalentSearchCalls() == 0 ? 0.0
        : (100.0 * m.totalAvoidedSearchCalls()) / m.serialEquivalentSearchCalls();
    double shardOverheadRatio = artifactBytes == 0 ? 0.0 : (double) m.totalShardBytes() / artifactBytes;
    System.out.printf(Locale.ROOT,
        "SCALE_%s elapsedMs=%d speedup=%.2fx qps=%.1f actualCalls=%d/%d avoidedPct=%.1f%% "
            + "(prefix=%d win10=%d empty=%d case=%d fallback=%d) "
            + "sortSpills=%d groupSpills=%d stackSpills=%d peakWorkKB=%d peakSpillKB=%d shardBytes=%d (%.2fx artifact) "
            + "heapBeforeMB=%.1f heapAfterMB=%.1f%n",
        label, elapsed, speedup, qps, m.totalActualIndexCalls(), m.serialEquivalentSearchCalls(), avoidedPct,
        m.avoidedPrefixSubsetCalls(), m.avoidedWindow10Calls(), m.avoidedEmptyPrefixCalls(),
        m.avoidedCaseVariantCalls(), m.fallbackReferenceCalls(),
        m.externalSortSpillRuns(), m.diskSpilledGroupings(), m.candidateStackSpills(),
        m.peakWorkingBytes() / 1024L, m.peakSpillBytes() / 1024L, m.totalShardBytes(), shardOverheadRatio,
        heapBefore < 0 ? 0.0 : heapBefore / (1024.0 * 1024.0),
        heapAfter < 0 ? 0.0 : heapAfter / (1024.0 * 1024.0));
  }

  private static long usedHeapBytes() {
    Runtime rt = Runtime.getRuntime();
    return rt.totalMemory() - rt.freeMemory();
  }
}
