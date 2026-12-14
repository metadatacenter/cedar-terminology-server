package org.metadatacenter.terms.pinnedlab;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotLabelIndex;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic differential correctness gate comparing all three external short-query strategies
 * ({@link StrategyKind#NARROW_GRAM_POSTINGS}, {@link StrategyKind#COMPACT_PREFIX},
 * {@link StrategyKind#HYBRID_TIERED}) and {@link StrategyKind#BASELINE_TRIGRAM} against the
 * unmodified {@link SnapshotStore} oracle across exhaustive edge cases, corpus profiles,
 * and property-style seeded queries.
 */
public class DifferentialParityTest {

  private static final List<StrategyKind> CANDIDATES = List.of(
      StrategyKind.NARROW_GRAM_POSTINGS,
      StrategyKind.COMPACT_PREFIX,
      StrategyKind.HYBRID_TIERED
  );

  @TempDir
  static Path workDir;

  private static SyntheticCorpusBuilder.BuiltSnapshot richSnap;
  private static SyntheticCorpusBuilder.BuiltSnapshot prefOnlySnap;
  private static SyntheticCorpusBuilder.BuiltSnapshot noLabelSnap;
  private static Path richTrigramCopy;
  private static Path auxDir;

  @BeforeAll
  static void setUpFixtures() throws Exception {
    auxDir = workDir.resolve("aux");
    richSnap = SyntheticCorpusBuilder.buildSnapshot(
        workDir.resolve("rich.sqlite"),
        new SyntheticCorpusBuilder.SnapshotSpec("RICH", 2_000, 20261213L,
            SyntheticCorpusBuilder.THESAURUS_BASE, false, true, false));
    prefOnlySnap = SyntheticCorpusBuilder.buildSnapshot(
        workDir.resolve("prefonly.sqlite"),
        new SyntheticCorpusBuilder.SnapshotSpec("PREFONLY", 1_500, 20261214L,
            SyntheticCorpusBuilder.OBO_BASE, true, true, false));
    noLabelSnap = SyntheticCorpusBuilder.buildSnapshot(
        workDir.resolve("nolabel.sqlite"),
        new SyntheticCorpusBuilder.SnapshotSpec("NOLABEL", 500, 20261215L,
            SyntheticCorpusBuilder.OBO_BASE, false, true, true));

    // Separate copy for baseline_trigram so richSnap stays untouched with zero sibling .label-index
    richTrigramCopy = workDir.resolve("trigram-copy/rich.sqlite");
    Files.createDirectories(richTrigramCopy.getParent());
    Files.copy(richSnap.file(), richTrigramCopy);
    SnapshotLabelIndex.build(richTrigramCopy);

    // Build all 3 strategies for all 3 corpus profiles
    for (var snap : List.of(richSnap, prefOnlySnap, noLabelSnap)) {
      for (StrategyKind kind : CANDIDATES) {
        AuxIdentity id = new AuxIdentity("bioportal", snap.spec().name(), snap.versionId(),
            kind, AuxIdentity.CURRENT_SCHEMA_VERSION);
        PinnedAuxIndex.build(snap.file(), auxDir, id, AuxBuildConfig.DEFAULT);
      }
    }
  }

  @AfterAll
  static void tearDown() {
    // @TempDir cleans workDir automatically
  }

  private static List<String> edgeQueries() {
    String base = SyntheticCorpusBuilder.THESAURUS_BASE;
    return List.of(
        // 1-char ASCII common & rare
        "a", "A", "e", "c", "1", "q", "x", "z", "9",
        // 2-char ASCII common & rare & numeric
        "ce", "CE", "in", "on", "ab", "AB", "qx", "zz", "cd", "il", "c1", "12", "50", "99",
        // 3-char & 4-char common IRI stems (trigram skips these on Thesaurus.owl!)
        "the", "THE", "evs", "owl", "org", "http", "obo", "xml",
        // 3-4+ char controls (use trigram)
        "cell", "CELL", "heart", "cardium", "melanoma", "epithelium", "breast carcinoma",
        "primary hepatic", "adrenal cortex", "lobule", "housecat",
        // Exact identifiers, CURIEs, short IRI tails, raw special IRI characters
        "CL:0000066", "cl:0000066", "CL_0000066", "http://purl.obolibrary.org/obo/CL_0000066",
        "UBERON:0000948", "CL:000006", base + "0000001", base + "DUP_A_1",
        "http://example.org/raw/term+", "http://example.org/raw/term%2B",
        "http://example.org/raw/term%25", "part/with/slashes", "term+", "term%2B",
        // Punctuation-split & short multiword queries
        "cd-4", "il-2", "cd 4", "t 1", "a b", "b-12", "a-b", "long name", "disease a", "a cell",
        "the cell", "the a",
        // SQL LIKE wildcards, GLOB metacharacters, separators
        "%", "_", "\\", "50%", "x_cell", "a_b", "a\\b", "ab*cd", "[a]", "test?", "---", "(a)",
        // Multilingual, non-ASCII, case-folding edge cases, supplementary code points (SMP)
        "é", "É", "é a", "É A", "réseau", "célula", "étoile", "Étoile",
        "α", "β", "μg", "α-1", "β2", "σημείο", "über", "größer", "straße",
        "細胞", "日本語", "🧬", "🧬a", "a🧬", "🧬🧬", "𝟙", "𝕏",
        // Whitespace, empty, NUL, no-match
        "", " ", "   ", "  a  ", "a\nb", "a\tline2", "x\0cell", "a\0z", "\0",
        "qqq", "zx", "Ω", "🧬z", "NONEXISTENT:999999"
    );
  }

  @Test
  public void exhaustiveEdgeCasesMatchBaselineScanBitForBitAcrossAllProfilesAndModes() throws Exception {
    for (var snap : List.of(richSnap, prefOnlySnap, noLabelSnap)) {
      try (SnapshotStore oracle = SnapshotStore.openForRead(snap.file().toString())) {
        for (StrategyKind kind : CANDIDATES) {
          AuxIdentity id = new AuxIdentity("bioportal", snap.spec().name(), snap.versionId(),
              kind, AuxIdentity.CURRENT_SCHEMA_VERSION);
          try (AcceleratedSnapshotReader candidate = AcceleratedSnapshotReader.open(
              snap.file(), auxDir, id, AuxBuildConfig.DEFAULT, false)) {
            assertTrue(candidate.awaitVerification(), "Aux should verify for " + snap.spec().name() + "/" + kind);

            for (String q : edgeQueries()) {
              // Class windows (bounded + uncapped)
              for (int limit : List.of(0, 1, 2, 5, 25, 1000)) {
                assertEquals(oracle.searchByLabel(q, false, limit), candidate.searchByLabel(q, false, limit),
                    () -> snap.spec().name() + "/" + kind + " class substring q=" + escape(q) + " limit=" + limit);
              }
              // Prefix-only windows (bounded + uncapped)
              for (int limit : List.of(0, 1, 5, 25)) {
                assertEquals(oracle.searchByLabel(q, true, limit), candidate.searchByLabel(q, true, limit),
                    () -> snap.spec().name() + "/" + kind + " class prefix q=" + escape(q) + " limit=" + limit);
              }
              // Branch-only windows (substring + prefix)
              for (int limit : List.of(0, 1, 5, 25)) {
                assertEquals(oracle.searchBranchesByLabel(q, false, limit), candidate.searchBranchesByLabel(q, false, limit),
                    () -> snap.spec().name() + "/" + kind + " branch substring q=" + escape(q) + " limit=" + limit);
                assertEquals(oracle.searchBranchesByLabel(q, true, limit), candidate.searchBranchesByLabel(q, true, limit),
                    () -> snap.spec().name() + "/" + kind + " branch prefix q=" + escape(q) + " limit=" + limit);
              }
              // Combined class+branch windows (including VersionAwareSearchService's 1000/1001)
              for (int[] pair : new int[][]{{1, 2}, {5, 6}, {10, 11}, {1000, 1001}}) {
                assertEquals(
                    oracle.searchClassAndBranchLabels(q, pair[0], pair[1]),
                    candidate.searchClassAndBranchLabels(q, pair[0], pair[1]),
                    () -> snap.spec().name() + "/" + kind + " combined q=" + escape(q) + " limits=" + pair[0] + "/" + pair[1]);
              }
            }
          }
        }
      }
    }
  }

  @Test
  public void baselineTrigramAlsoMatchesBaselineScanOnRichCorpus() throws Exception {
    try (SnapshotStore scan = SnapshotStore.openForRead(richSnap.file().toString());
         SnapshotStore trigram = SnapshotStore.openForRead(richTrigramCopy.toString())) {
      assertTrue(org.metadatacenter.terms.store.StoreOracleBridge.hasLabelIndex(trigram));
      for (String q : edgeQueries()) {
        assertEquals(scan.searchClassAndBranchLabels(q, 25, 26), trigram.searchClassAndBranchLabels(q, 25, 26),
            "baseline_trigram parity q=" + escape(q));
        assertEquals(scan.searchByLabel(q, true, 25), trigram.searchByLabel(q, true, 25),
            "baseline_trigram prefix parity q=" + escape(q));
      }
    }
  }

  @Test
  public void rootedBranchSearchHonorsStrictDescendantsMaxDepthGenusAndCycles() throws Exception {
    String base = SyntheticCorpusBuilder.THESAURUS_BASE;
    String branchRoot = base + "BRANCH_ROOT";
    String cycleA = base + "CYCLE_A";
    List<String> queries = List.of("", "a", "di", "qx", "disease", "adrenal", "cycle", "alpha", "beta", "the");

    try (SnapshotStore oracle = SnapshotStore.openForRead(richSnap.file().toString())) {
      // Sanity check on oracle: genus edge BRANCH_L2 -> BRANCH_ROOT does NOT shortcut maxDepth=1,
      // and root itself is excluded even in a cycle.
      List<String> d1 = oracle.searchByLabelUnderRoot(branchRoot, "", false, 0, 1)
          .stream().map(SnapshotStore.Concept::iri).toList();
      assertTrue(d1.contains(base + "BRANCH_L1"));
      assertTrue(d1.contains(base + "BRANCH_ALT_L1"));
      assertFalse(d1.contains(base + "BRANCH_L2"), "Implied genus edge must not shortcut depth 1");
      assertFalse(d1.contains(branchRoot), "Branch root must be excluded from search");
      List<String> cyc = oracle.searchByLabelUnderRoot(cycleA, "", false, 0, 0)
          .stream().map(SnapshotStore.Concept::iri).toList();
      assertEquals(List.of(base + "CYCLE_B"), cyc, "Cycle root must be excluded");

      for (StrategyKind kind : CANDIDATES) {
        AuxIdentity id = new AuxIdentity("bioportal", richSnap.spec().name(), richSnap.versionId(),
            kind, AuxIdentity.CURRENT_SCHEMA_VERSION);
        try (AcceleratedSnapshotReader candidate = AcceleratedSnapshotReader.open(
            richSnap.file(), auxDir, id, AuxBuildConfig.DEFAULT, false)) {
          for (String root : List.of(branchRoot, cycleA, base + "DUP_A_1")) {
            for (String q : queries) {
              for (int depth : new int[]{0, 1, 2, 3}) {
                for (boolean prefix : new boolean[]{false, true}) {
                  assertEquals(
                      oracle.searchByLabelUnderRoot(root, q, prefix, 0, depth),
                      candidate.searchByLabelUnderRoot(root, q, prefix, 0, depth),
                      () -> kind + " rooted root=" + root + " q=" + q + " depth=" + depth + " prefix=" + prefix);
                }
              }
            }
          }
        }
      }
    }
  }

  @Test
  public void propertyStyleSeededDifferentialFuzzMatchesOracle100Percent() throws Exception {
    Random rng = new Random(20261213L);
    List<String> pool = new ArrayList<>();
    try (SnapshotStore oracle = SnapshotStore.openForRead(richSnap.file().toString())) {
      // Sample real tokens, substrings, IRIs, and synonyms from the corpus
      List<SnapshotStore.Concept> all = oracle.allConceptsDetailed();
      for (int i = 0; i < all.size(); i += 7) {
        var c = all.get(i);
        if (c.prefLabel() != null && !c.prefLabel().isEmpty()) {
          String lbl = c.prefLabel();
          int[] cps = lbl.codePoints().toArray();
          int len = Math.min(cps.length, 1 + rng.nextInt(4));
          int start = cps.length > len ? rng.nextInt(cps.length - len + 1) : 0;
          pool.add(new String(cps, start, len));
          if (cps.length >= 2) pool.add(new String(cps, 0, Math.min(cps.length, 1 + rng.nextInt(3))));
        }
        if (i % 35 == 0) pool.add(c.iri());
      }
      // Add randomized 2-token short queries and mixed punctuation/Unicode queries
      String[] atoms = {"a", "b", "c", "d", "e", "i", "n", "q", "x", "z", "1", "2", "4", "9",
          "ce", "in", "ab", "cd", "il", "qx", "zz", "the", "obo", "α", "é", "É", "🧬", "%", "_", "-"};
      for (int i = 0; i < 160; i++) {
        String w1 = atoms[rng.nextInt(atoms.length)];
        String w2 = atoms[rng.nextInt(atoms.length)];
        String sep = switch (rng.nextInt(4)) {
          case 0 -> " ";
          case 1 -> "-";
          case 2 -> ",";
          default -> "";
        };
        pool.add(w1 + sep + w2);
      }

      List<AcceleratedSnapshotReader> readers = new ArrayList<>();
      try {
        for (StrategyKind kind : CANDIDATES) {
          AuxIdentity id = new AuxIdentity("bioportal", richSnap.spec().name(), richSnap.versionId(),
              kind, AuxIdentity.CURRENT_SCHEMA_VERSION);
          var r = AcceleratedSnapshotReader.open(richSnap.file(), auxDir, id, AuxBuildConfig.DEFAULT, false);
          assertTrue(r.awaitVerification());
          readers.add(r);
        }

        int checks = 0;
        for (int i = 0; i < 400; i++) {
          String q = pool.get(rng.nextInt(pool.size()));
          boolean prefix = rng.nextBoolean();
          int mode = rng.nextInt(4);
          int limit = switch (rng.nextInt(5)) {
            case 0 -> 0;
            case 1 -> 1;
            case 2 -> 5;
            case 3 -> 25;
            default -> 100;
          };

          for (var r : readers) {
            switch (mode) {
              case 0 -> assertEquals(oracle.searchByLabel(q, prefix, limit), r.searchByLabel(q, prefix, limit),
                  () -> "Fuzz class mismatch kind=" + r.strategy() + " q=" + escape(q) + " prefix=" + prefix + " limit=" + limit);
              case 1 -> assertEquals(oracle.searchBranchesByLabel(q, prefix, limit), r.searchBranchesByLabel(q, prefix, limit),
                  () -> "Fuzz branch mismatch kind=" + r.strategy() + " q=" + escape(q) + " prefix=" + prefix + " limit=" + limit);
              case 2 -> {
                int cl = Math.max(1, limit);
                int bl = cl + 1;
                assertEquals(oracle.searchClassAndBranchLabels(q, cl, bl), r.searchClassAndBranchLabels(q, cl, bl),
                    () -> "Fuzz combined mismatch kind=" + r.strategy() + " q=" + escape(q) + " cl=" + cl);
              }
              default -> {
                String root = SyntheticCorpusBuilder.THESAURUS_BASE + "BRANCH_ROOT";
                int depth = rng.nextInt(4);
                assertEquals(oracle.searchByLabelUnderRoot(root, q, prefix, limit, depth),
                    r.searchByLabelUnderRoot(root, q, prefix, limit, depth),
                    () -> "Fuzz rooted mismatch kind=" + r.strategy() + " q=" + escape(q) + " depth=" + depth);
              }
            }
            checks++;
          }
        }
        assertEquals(1200, checks);
      } finally {
        for (var r : readers) r.close();
      }
    }
  }

  @Test
  public void queryPlannerAndAccelerationPathsActivateAsDesigned() throws Exception {
    // 1. Characterize baseline_trigram planner: 1-2 char, punctuation-split, Unicode, and universal IRI stem ("http")
    //    fall back to SCAN c on richSnap (mixed namespaces -> commonIriPrefix="http://").
    var trigramFile = org.metadatacenter.terms.store.StoreOracleBridge.trigramFileFor(richTrigramCopy);
    for (String q : List.of("a", "ce", "cd-4", "α", "🧬", "http")) {
      var plan = QueryPlanInspector.inspectBaselinePlan(richTrigramCopy, trigramFile, q, "short", false, 25, 26);
      assertFalse(plan.usesTrigramIndex(), "Baseline trigram cannot accelerate " + q);
      assertTrue(plan.scansConceptTable(), "Baseline falls back to full SCAN c for " + q);
    }
    var controlPlan = QueryPlanInspector.inspectBaselinePlan(richTrigramCopy, trigramFile, "melanoma", "control", false, 25, 26);
    assertTrue(controlPlan.usesTrigramIndex(), "Control query 'melanoma' must use FTS5 trigram");

    // 1b. On a pure single-namespace Thesaurus.owl snapshot, commonIriPrefix includes "the"/"owl"/"evs",
    //     so baseline_trigram skips them (full SCAN c), whereas narrow_gram_postings / hybrid_tiered
    //     isolate IRIs in iri_rev and accelerate "the"/"owl" using label-only 2-gram postings!
    Path pureSnapFile = workDir.resolve("pure-thesaurus/snap.sqlite");
    var pureSnap = SyntheticCorpusBuilder.buildSnapshot(pureSnapFile,
        new SyntheticCorpusBuilder.SnapshotSpec("PURETHE", 1_000, 999L,
            SyntheticCorpusBuilder.THESAURUS_BASE, false, false, false));
    Path pureTrigramFile = SnapshotLabelIndex.build(pureSnapFile);
    var pureThePlan = QueryPlanInspector.inspectBaselinePlan(pureSnapFile, pureTrigramFile, "the", "iri_stem", false, 25, 26);
    assertFalse(pureThePlan.usesTrigramIndex(), "Single-namespace Thesaurus.owl skips universal trigram 'the'");
    assertTrue(pureThePlan.scansConceptTable());

    AuxIdentity pureHybridId = new AuxIdentity("bioportal", "PURETHE", pureSnap.versionId(), StrategyKind.HYBRID_TIERED, 1);
    PinnedAuxIndex.build(pureSnapFile, auxDir, pureHybridId, AuxBuildConfig.DEFAULT);
    try (var pureHybrid = AcceleratedSnapshotReader.open(pureSnapFile, auxDir, pureHybridId, AuxBuildConfig.DEFAULT, false);
         var pureOracle = SnapshotStore.openForRead(pureSnapFile.toString())) {
      assertTrue(pureHybrid.awaitVerification());
      var exec = pureHybrid.searchWithTrace(null, "the", false, 25, 26, 0, true);
      assertTrue(Set.of("gram_postings", "empty_fast_exit").contains(exec.trace().planPath()),
          "Label-only postings accelerate 'the' despite Thesaurus.owl IRI stem: " + exec.trace().planPath());
      assertEquals(pureOracle.searchClassAndBranchLabels("the", 25, 26), exec.matches());
    }

    // 2. Verify each candidate strategy triggers its expected plan path on richSnap
    AuxIdentity narrowId = new AuxIdentity("bioportal", "RICH", richSnap.versionId(), StrategyKind.NARROW_GRAM_POSTINGS, 1);
    AuxIdentity prefixId = new AuxIdentity("bioportal", "RICH", richSnap.versionId(), StrategyKind.COMPACT_PREFIX, 1);
    AuxIdentity hybridId = new AuxIdentity("bioportal", "RICH", richSnap.versionId(), StrategyKind.HYBRID_TIERED, 1);

    try (var narrow = AcceleratedSnapshotReader.open(richSnap.file(), auxDir, narrowId, AuxBuildConfig.DEFAULT, false);
         var prefix = AcceleratedSnapshotReader.open(richSnap.file(), auxDir, prefixId, AuxBuildConfig.DEFAULT, false);
         var hybrid = AcceleratedSnapshotReader.open(richSnap.file(), auxDir, hybridId, AuxBuildConfig.DEFAULT, false)) {

      // Narrow postings accelerates selective 2-char, punctuation-split, Unicode, common IRI stem ("http"), and no-match
      assertEquals("gram_postings", narrow.searchWithTrace(null, "qx", false, 25, 0, 0, true).trace().planPath());
      assertEquals("gram_postings", narrow.searchWithTrace(null, "cd-4", false, 25, 0, 0, false).trace().planPath());
      assertEquals("gram_postings", narrow.searchWithTrace(null, "🧬", false, 25, 0, 0, false).trace().planPath());
      assertEquals("gram_postings", narrow.searchWithTrace(null, "http", false, 25, 0, 0, false).trace().planPath());
      assertEquals("empty_fast_exit", narrow.searchWithTrace(null, "Ω", false, 25, 0, 0, false).trace().planPath());
      // High-frequency 'a' safely falls back in narrow_gram_postings
      assertEquals("fallback_scan", narrow.searchWithTrace(null, "a", false, 25, 0, 0, false).trace().planPath());
      // Control query uses trigram
      assertEquals("trigram", narrow.searchWithTrace(null, "melanoma", false, 25, 0, 0, false).trace().planPath());

      // Compact prefix accelerates prefixOnly=true and safely falls back on arbitrary substring short queries
      assertEquals("prefix_btree", prefix.searchWithTrace(null, "a", true, 25, 0, 0, true).trace().planPath());
      assertEquals("prefix_btree", prefix.searchWithTrace(null, "ce", true, 25, 0, 0, false).trace().planPath());
      assertEquals("fallback_scan", prefix.searchWithTrace(null, "qx", false, 25, 0, 0, false).trace().planPath());
      assertEquals("trigram", prefix.searchWithTrace(null, "melanoma", false, 25, 0, 0, false).trace().planPath());

      // Hybrid accelerates high-frequency bounded 'a' via tiered_early_exit, prefix via prefix_btree,
      // selective substring via gram_postings, no-match via empty_fast_exit, control via trigram, and uncapped 'a' falls back!
      var tieredTrace = hybrid.searchWithTrace(null, "a", false, 25, 26, 0, true).trace();
      assertEquals("tiered_early_exit", tieredTrace.planPath());
      assertTrue(tieredTrace.candidatesEvaluated() < tieredTrace.totalConcepts(),
          "Tiered early-exit should evaluate strictly fewer candidates than total concepts");
      assertTrue(tieredTrace.explainPlan().stream().anyMatch(l -> l.contains("INTEGER PRIMARY KEY")),
          "Candidate recheck must use INTEGER PRIMARY KEY point lookup: " + tieredTrace.explainPlan());
      assertEquals("fallback_scan", hybrid.searchWithTrace(null, "a", false, -1, 0, 0, false).trace().planPath(),
          "Uncapped high-frequency query must safely fall back");
      assertEquals("prefix_btree", hybrid.searchWithTrace(null, "ce", true, 25, 0, 0, false).trace().planPath());
      assertEquals("gram_postings", hybrid.searchWithTrace(null, "qx", false, 25, 0, 0, false).trace().planPath());
      assertEquals("trigram", hybrid.searchWithTrace(null, "melanoma", false, 25, 0, 0, false).trace().planPath());
      assertEquals(Set.of("tiered_early_exit", "gram_postings"),
          Set.of(tieredTrace.planPath(), hybrid.searchWithTrace(null, "cd-4", false, 25, 0, 0, false).trace().planPath()));
    }
  }

  private static String escape(String q) {
    return q == null ? "<null>" : q.replace("\0", "\\0").replace("\n", "\\n").replace("\t", "\\t");
  }
}
