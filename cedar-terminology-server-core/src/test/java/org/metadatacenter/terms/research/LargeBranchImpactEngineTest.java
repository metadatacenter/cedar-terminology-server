package org.metadatacenter.terms.research;

import static java.util.Objects.requireNonNull;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.terms.research.ConstraintEvaluator.RootPolicy.DESCENDANTS;
import static org.metadatacenter.terms.research.ConstraintEvaluator.RootPolicy.INCLUSIVE;

class LargeBranchImpactEngineTest {

  private record Fixture(Path catalogPath, Map<String, String> versions, Map<String, Path> snapshotFiles) {}

  private static String writeSnapshot(Path path, ThrowingConsumer<SnapshotStore> populator) throws Exception {
    try (SnapshotStore store = SnapshotStore.openFile(path.toString())) {
      store.initSchema();
      populator.accept(store);
      store.materialize();
      return store.normalizedContentHash(true);
    }
  }

  private static void registerRelease(
      CatalogStore catalog, String acronym, String name, String iri, String versionId,
      Path snapshotFile, String releasedAt, boolean latest
  ) throws Exception {
    catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, name, iri, "OWL"));
    catalog.setOntologyIri(acronym, iri, iri);
    String fileHash = ResearchJson.sha256File(snapshotFile);
    String relPath = catalog.baseDir().map(b -> b.relativize(snapshotFile).toString()).orElse(snapshotFile.toString());
    catalog.addSnapshot(
        new CatalogStore.SnapshotInfo(versionId, acronym, "1.0", releasedAt, "2026-01-01T00:00:00Z",
            "OWL", "complete", null, null, relPath, fileHash, "open"),
        new CatalogStore.SnapshotProvenance("bioportal", 1, "2026-01-01")
    );
    if (latest) {
      catalog.setTag(acronym, CatalogStore.TAG_LATEST, versionId);
    }
  }

  @FunctionalInterface
  private interface ThrowingConsumer<T> {
    void accept(T value) throws Exception;
  }

  private static Fixture buildDifferentialFixture(Path dir) throws Exception {
    Path exOld = dir.resolve("ex-old.sqlite");
    Path exNext = dir.resolve("ex-next.sqlite");
    Path compV1 = dir.resolve("comp-v1.sqlite");
    Path vsOld = dir.resolve("vs-old.sqlite");
    Path vsNext = dir.resolve("vs-next.sqlite");

    String vExOld = writeSnapshot(exOld, s -> {
      for (String t : List.of("root", "a", "b", "c", "d", "other", "moved", "removed_vocab", "genus_mid", "genus_leaf")) {
        s.addConcept(t, t.equals("d") ? null : "Label " + t, t.equals("b"), t.equals("b") ? "c" : null);
      }
      s.addEdge("a", "root", "rdfs:subClassOf");
      s.addEdge("b", "root", "rdfs:subClassOf");
      s.addEdge("c", "b", "rdfs:subClassOf");
      s.addEdge("c", "a", "rdfs:subClassOf"); // diamond: a < b -> shortest path root -> a -> c
      s.addEdge("d", "c", "rdfs:subClassOf");
      s.addEdge("removed_vocab", "a", "rdfs:subClassOf");
      s.addEdge("root", "c", "rdfs:subClassOf"); // cycle
      s.addEdge("root", "root", "rdfs:subClassOf"); // self-loop
      // Redundant genus edge implied by genus_mid under root vs direct edge
      s.addEdge("genus_mid", "root", "rdfs:subClassOf");
      s.addEdge("genus_leaf", "genus_mid", "rdfs:subClassOf");
      s.addEdge("genus_leaf", "root", SnapshotStore.GENUS_PREDICATE);
    });

    String vExNext = writeSnapshot(exNext, s -> {
      for (String t : List.of("root", "a", "b", "c", "d", "other", "moved", "new_term", "genus_mid", "genus_leaf")) {
        String label = t.equals("b") ? "Label b renamed" : (t.equals("d") ? null : "Label " + t);
        boolean obs = t.equals("c");
        String rep = t.equals("c") ? "new_term" : null;
        s.addConcept(t, label, obs, rep);
      }
      s.addEdge("a", "root", "rdfs:subClassOf");
      s.addEdge("b", "root", "rdfs:subClassOf");
      s.addEdge("c", "b", "rdfs:subClassOf"); // path for c changed from root->a->c to root->b->c
      s.addEdge("d", "c", "rdfs:subClassOf");
      s.addEdge("other", "root", "rdfs:subClassOf"); // moved into scope
      s.addEdge("new_term", "b", "rdfs:subClassOf"); // new in vocabulary
      s.addEdge("genus_mid", "root", "rdfs:subClassOf");
      s.addEdge("genus_leaf", "genus_mid", "rdfs:subClassOf");
      s.addEdge("genus_leaf", "root", SnapshotStore.GENUS_PREDICATE);
    });

    String vComp = writeSnapshot(compV1, s -> {
      for (String t : List.of("c_root", "a", "comp_only")) {
        s.addConcept(t, "Comp " + t);
      }
      s.addEdge("a", "c_root", "rdfs:subClassOf");
      s.addEdge("comp_only", "c_root", "rdfs:subClassOf");
    });

    String vVsOld = writeSnapshot(vsOld, s -> {
      s.addConcept("vs_root", "VS Root");
      s.addConcept("vs_1", "VS 1");
      s.addConcept("vs_2", "VS 2");
      s.addConcept("vs_grand", "VS Grand");
      s.addEdge("vs_1", "vs_root", "skos:broader");
      s.addEdge("vs_2", "vs_root", "skos:broader");
      s.addEdge("vs_grand", "vs_1", "skos:broader");
      s.addEdge("vs_root", "vs_root", "skos:broader"); // self-loop on value set
    });

    String vVsNext = writeSnapshot(vsNext, s -> {
      s.addConcept("vs_root", "VS Root");
      s.addConcept("vs_1", "VS 1 renamed");
      s.addConcept("vs_3", "VS 3");
      s.addEdge("vs_1", "vs_root", "skos:broader");
      s.addEdge("vs_3", "vs_root", "skos:broader");
    });

    Path catalogPath = dir.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerRelease(catalog, "EX", "Example", "https://example.org/EX", vExOld, exOld, "2026-01-01T00:00:00Z", false);
      registerRelease(catalog, "EX", "Example", "https://example.org/EX", vExNext, exNext, "2026-02-01T00:00:00Z", true);
      registerRelease(catalog, "COMP", "Companion", "https://example.org/COMP", vComp, compV1, "2026-01-01T00:00:00Z", true);
      registerRelease(catalog, "VSC", "ValueSetCol", "https://example.org/VSC", vVsOld, vsOld, "2026-01-01T00:00:00Z", false);
      registerRelease(catalog, "VSC", "ValueSetCol", "https://example.org/VSC", vVsNext, vsNext, "2026-02-01T00:00:00Z", true);
      catalog.setOntologyKind("VSC", CatalogStore.KIND_VALUE_SET_COLLECTION);
    }

    Map<String, String> versions = new LinkedHashMap<>();
    versions.put("EX_OLD", vExOld);
    versions.put("EX_NEXT", vExNext);
    versions.put("COMP", vComp);
    versions.put("VS_OLD", vVsOld);
    versions.put("VS_NEXT", vVsNext);

    Map<String, Path> files = new LinkedHashMap<>();
    files.put("catalog", catalogPath);
    files.put("exOld", exOld);
    files.put("exNext", exNext);
    files.put("comp", compV1);
    files.put("vsOld", vsOld);
    files.put("vsNext", vsNext);
    return new Fixture(catalogPath, versions, files);
  }

  @Test
  void differentialOracleMatchesConstraintEvaluatorAcrossShapesPoliciesPinsAndActions(@TempDir Path tmp) throws Exception {
    Fixture fx = buildDifferentialFixture(tmp);
    Map<String, String> beforeDigests = snapshotDigests(fx.snapshotFiles());

    String vOld = requireNonNull(fx.versions().get("EX_OLD"));
    String vNext = requireNonNull(fx.versions().get("EX_NEXT"));
    String vComp = requireNonNull(fx.versions().get("COMP"));
    String vVsOld = requireNonNull(fx.versions().get("VS_OLD"));
    String vVsNext = requireNonNull(fx.versions().get("VS_NEXT"));

    List<String> definitions = List.of(
        // 1. Simple branch with cycles, diamonds, redundant genus edge
        """
        {"branches":[{"acronym":"EX","uri":"root"}]}
        """,
        // 2. Finite depth branch (maxDepth=1) where genus_leaf must NOT appear at depth 1
        """
        {"branches":[{"acronym":"EX","uri":"root","maxDepth":1}]}
        """,
        // 3. Direct-child value set with self-loop
        """
        {"valueSets":[{"vsCollection":"http://example.org/VSC","uri":"vs_root"}]}
        """,
        // 4. Overlapping union + classes + delete + move (including move beating delete)
        """
        {"branches":[{"acronym":"EX","uri":"root"},{"acronym":"COMP","uri":"c_root"}],
         "classes":[{"source":"EX","uri":"other"}],
         "actions":[
           {"action":"delete","termUri":"a","type":"OntologyClass","source":"EX"},
           {"action":"delete","termUri":"b","type":"OntologyClass","source":"EX"},
           {"action":"move","termUri":"b","type":"OntologyClass","source":"EX","to":0},
           {"action":"move","termUri":"moved","type":"OntologyClass","source":"EX","to":1},
           {"action":"move","termUri":"nonexistent_moved","type":"OntologyClass","source":"EX","to":2}
         ]}
        """,
        // 5. Small whole ontology + branch union
        """
        {"ontologies":[{"acronym":"EX"}],"branches":[{"acronym":"COMP","uri":"c_root"}]}
        """,
        // 6. Pinned branch + floating class (tests both unchanged pin and upgradePinsFor)
        """
        {"branches":[{"acronym":"EX","uri":"root","version":{"id":"%s","effectiveDate":"2026-01-01"}}],
         "classes":[{"source":"EX","uri":"a","version":"latest"}]}
        """.formatted(vOld),
        // 7. Missing target + missing companion + bad identity
        """
        {"branches":[{"acronym":"EX","uri":"missing_root"}]}
        """,
        """
        {"branches":[{"acronym":"EX","uri":"root"},{"acronym":"UNKNOWN_COMP","uri":"x"}]}
        """,
        """
        {"branches":[{"acronym":"EX","uri":"root","iri":"https://wrong.example.org/EX"}]}
        """,
        // 10. Malformed / unsupported literals-only constraint
        """
        {"literals":[{"label":"free"}]}
        """
    );

    Map<String, String> beforeMap = Map.of("EX", vOld, "COMP", vComp, "VSC", vVsOld);
    Map<String, String> afterMap = Map.of("EX", vNext, "COMP", vComp, "VSC", vVsNext);
    List<String> probes = List.of("root", "a", "b", "c", "d", "other", "moved", "vs_root", "vs_1", "vs_grand", "absent");
    List<List<String>> inlineObs = List.of(List.of("root", "a"), List.of("b", "absent"), List.of(), List.of(""));

    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("EX", "COMP", "VSC"))) {
      ConstraintEvaluator refEngine = new ConstraintEvaluator(provider, 25000);
      LargeBranchImpactEngine newEngine = new LargeBranchImpactEngine(provider, Set.of("EX", "COMP", "VSC"));

      int idx = 0;
      for (String rawDef : definitions) {
        JsonNode def = ResearchJson.readTreeStrict(rawDef);
        for (ConstraintEvaluator.RootPolicy policy : List.of(DESCENDANTS, INCLUSIVE)) {
          for (String upgrade : new String[]{null, "EX"}) {
            ConstraintEvaluator.PinUpgrade pinUpgrade = upgrade == null ? null
                : new ConstraintEvaluator.PinUpgrade(upgrade, vOld);

            ConstraintEvaluator.Expansion refBefore = refEngine.evaluate(def, beforeMap, policy, probes, inlineObs);
            ConstraintEvaluator.Expansion refAfter = refEngine.evaluate(def, afterMap, policy, probes, inlineObs, pinUpgrade);
            ConstraintEvaluator.Difference refDiff = ConstraintEvaluator.compare(refBefore, refAfter);

            Path exportFile = tmp.resolve("export-" + (idx++) + ".jsonl");
            var req = new LargeBranchImpactEngine.Request(
                def, beforeMap, afterMap, policy, probes, inlineObs, upgrade,
                "fp-" + idx, "scope-test", "corpus-test", null, null, null, exportFile, false
            );
            LargeBranchImpactEngine.Outcome out = newEngine.evaluate(req, ImpactLimits.defaults(), new ImpactLimits.CancellationToken());
            JsonNode exported = ResearchJson.readTreeStrict(Files.readString(exportFile, StandardCharsets.UTF_8).trim());

            Map<String, Object> expected = new TreeMap<>();
            expected.put("fingerprint", "fp-" + idx);
            expected.put("before", refBefore);
            expected.put("after", refAfter);
            expected.put("difference", refDiff);
            JsonNode expectedTree = ResearchJson.mapper().valueToTree(expected);

            assertEquals(expectedTree.get("before"), exported.get("before"),
                "before mismatch for def=" + rawDef + " policy=" + policy + " upgrade=" + upgrade);
            assertEquals(expectedTree.get("after"), exported.get("after"),
                "after mismatch for def=" + rawDef + " policy=" + policy + " upgrade=" + upgrade);
            assertEquals(expectedTree.get("difference"), exported.get("difference"),
                "difference mismatch for def=" + rawDef + " policy=" + policy + " upgrade=" + upgrade);
            assertEquals(refDiff.status(), out.status());
          }
        }
      }
    }

    // Source catalog and snapshots must never be mutated or accumulate sidecar files
    assertEquals(beforeDigests, snapshotDigests(fx.snapshotFiles()));
    assertFalse(Files.exists(tmp.resolve("catalog.sqlite-wal")));
    assertFalse(Files.exists(tmp.resolve("ex-old.sqlite-wal")));
  }

  @Test
  void epithelialCellSurvivingRootLosesDescendantAndBatchObservationsResolveOutsideBoth(@TempDir Path tmp) throws Exception {
    String rootIri = "http://purl.obolibrary.org/obo/CL_0000066"; // epithelial cell
    String lungEpi = "http://purl.obolibrary.org/obo/CL_0000082"; // epithelial cell of lung (reparented outside branch)
    String vanished = "http://purl.obolibrary.org/obo/CL_0000099"; // disappears from vocabulary
    String masked = "http://purl.obolibrary.org/obo/CL_0000100"; // masked by delete action
    String altRetained = "http://purl.obolibrary.org/obo/CL_0000101"; // dropped from branch, kept by explicit class
    String repathMeta = "http://purl.obolibrary.org/obo/CL_0000102"; // path + label + obsolete changed
    String midA = "http://purl.obolibrary.org/obo/CL_0000200";
    String midB = "http://purl.obolibrary.org/obo/CL_0000201";
    String outsideBothInVocab = "http://purl.obolibrary.org/obo/CL_0000999";
    String absentFromBoth = "http://purl.obolibrary.org/obo/UNKNOWN_9999999";

    Path clOld = tmp.resolve("cl-old.sqlite");
    Path clNew = tmp.resolve("cl-new.sqlite");

    String vOld = writeSnapshot(clOld, s -> {
      s.addConcept(rootIri, "epithelial cell");
      s.addConcept(midA, "lining cell");
      s.addConcept(midB, "barrier cell");
      s.addConcept(lungEpi, "epithelial cell of lung");
      s.addConcept(vanished, "retired epithelial subtype");
      s.addConcept(masked, "masked subtype");
      s.addConcept(altRetained, "dual-source cell");
      s.addConcept(repathMeta, "glandular cell", false, null);
      s.addConcept(outsideBothInVocab, "neuron");
      s.addEdge(midA, rootIri, "rdfs:subClassOf");
      s.addEdge(midB, rootIri, "rdfs:subClassOf");
      s.addEdge(lungEpi, midA, "rdfs:subClassOf");
      s.addEdge(vanished, midA, "rdfs:subClassOf");
      s.addEdge(masked, midA, "rdfs:subClassOf");
      s.addEdge(altRetained, midA, "rdfs:subClassOf");
      s.addEdge(repathMeta, midA, "rdfs:subClassOf");
    });

    String vNew = writeSnapshot(clNew, s -> {
      s.addConcept(rootIri, "epithelial cell"); // root survives!
      s.addConcept(midA, "lining cell");
      s.addConcept(midB, "barrier cell");
      s.addConcept(lungEpi, "epithelial cell of lung"); // still in CL, reparented outside CL_0000066
      s.addConcept(masked, "masked subtype");
      s.addConcept(altRetained, "dual-source cell"); // still in CL, dropped from branch, kept by explicit class
      s.addConcept(repathMeta, "secretory glandular cell", true, midB); // reparented + relabeled + obsoleted
      s.addConcept(outsideBothInVocab, "neuron");
      s.addEdge(midA, rootIri, "rdfs:subClassOf");
      s.addEdge(midB, rootIri, "rdfs:subClassOf");
      s.addEdge(lungEpi, outsideBothInVocab, "rdfs:subClassOf"); // reparented outside branch
      s.addEdge(masked, midA, "rdfs:subClassOf");
      s.addEdge(repathMeta, midB, "rdfs:subClassOf");
    });

    Path catalogPath = tmp.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerRelease(catalog, "CL", "Cell Ontology", "http://purl.obolibrary.org/obo/cl.owl", vOld, clOld, "2026-01-01T00:00:00Z", false);
      registerRelease(catalog, "CL", "Cell Ontology", "http://purl.obolibrary.org/obo/cl.owl", vNew, clNew, "2026-02-01T00:00:00Z", true);
    }

    JsonNode constraints = ResearchJson.readTreeStrict("""
        {
          "branches": [{"acronym": "CL", "uri": "%s"}],
          "classes": [{"source": "CL", "uri": "%s"}],
          "actions": [{"action": "delete", "termUri": "%s", "type": "OntologyClass", "source": "CL"}],
          "defaultValue": {"termUri": "%s"}
        }
        """.formatted(rootIri, altRetained, masked, lungEpi));

    // Observations with repeated answers on the same record, outsideBoth (in CL), absentFromBoth, uncoded, missing, malformed
    Path obsFile = tmp.resolve("obs.jsonl");
    Files.writeString(obsFile, String.join("\n", List.of(
        """
        {"recordKey":"rec-1","fieldKey":"cell_type","parentContext":"[]","ordinal":0,"status":"coded","code":"%s"}""".formatted(lungEpi),
        """
        {"recordKey":"rec-1","fieldKey":"cell_type","parentContext":"[]","ordinal":1,"status":"coded","code":"%s"}""".formatted(lungEpi),
        """
        {"recordKey":"rec-2","fieldKey":"cell_type","parentContext":"[]","ordinal":0,"status":"coded","code":"%s"}""".formatted(altRetained),
        """
        {"recordKey":"rec-3","fieldKey":"cell_type","parentContext":"[]","ordinal":0,"status":"coded","code":"%s"}""".formatted(outsideBothInVocab),
        """
        {"recordKey":"rec-4","fieldKey":"cell_type","parentContext":"[]","ordinal":0,"status":"coded","code":"%s"}""".formatted(absentFromBoth),
        """
        {"recordKey":"rec-5","fieldKey":"cell_type","parentContext":"[]","ordinal":0,"status":"uncoded"}""",
        """
        {"recordKey":"rec-6","fieldKey":"cell_type","parentContext":"[]","ordinal":0,"status":"missing"}""",
        """
        {"recordKey":"rec-7","fieldKey":"cell_type","parentContext":"[]","ordinal":0,"status":"malformed"}"""
    )) + "\n", StandardCharsets.UTF_8);

    Path evidenceDir = tmp.resolve("evidence-cl");
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("CL"))) {
      LargeBranchImpactEngine engine = new LargeBranchImpactEngine(provider, Set.of("CL"));
      var req = new LargeBranchImpactEngine.Request(
          constraints, Map.of("CL", vOld), Map.of("CL", vNew), DESCENDANTS,
          List.of(rootIri, lungEpi, masked), null, null, null, "hubmap-synth", "corpus-1",
          obsFile, "cell_type", evidenceDir, null, true
      );
      LargeBranchImpactEngine.Outcome out = engine.evaluate(req, ImpactLimits.defaults(), new ImpactLimits.CancellationToken());
      assertEquals("complete", out.status());

      // Surviving root loses default descendant
      @SuppressWarnings("unchecked")
      Map<String, Object> defCheck = (Map<String, Object>) requireNonNull(out.summary().get("defaultCheck"));
      assertEquals("included -> excluded", defCheck.get("status"));
      assertEquals(Boolean.TRUE, defCheck.get("allBranchTargetsSurvived"));
      assertEquals(Boolean.TRUE, defCheck.get("defaultLostUnderSurvivingRoot"));

      // Under DESCENDANTS: root is excluded by policy while exact TermMembershipVerifier passes it!
      @SuppressWarnings("unchecked")
      Map<String, Object> probesMap = (Map<String, Object>) requireNonNull(out.summary().get("probes"));
      @SuppressWarnings("unchecked")
      Map<String, ConstraintEvaluator.Check> beforeProbes = (Map<String, ConstraintEvaluator.Check>) requireNonNull(probesMap.get("before"));
      assertEquals("excluded", requireNonNull(beforeProbes.get(rootIri)).decision());
      assertEquals("passed", requireNonNull(beforeProbes.get(rootIri)).verification().status());

      // Change breakdown distinguishes reparenting, disappearing, alternative source, path/label/metadata
      @SuppressWarnings("unchecked")
      Map<String, Object> breakdown = (Map<String, Object>) requireNonNull(out.summary().get("changeBreakdown"));
      assertEquals(1L, breakdown.get("removedLostFromVocabulary"));
      assertEquals(1L, breakdown.get("removedPresentOutsideBranch"));
      assertEquals(1L, breakdown.get("sharedRetainedAlternativeSource"));
      assertEquals(1L, out.summary().get("labelsChanged"));
      assertEquals(2L, out.summary().get("pathsChanged")); // altRetained + repathMeta
      assertEquals(1L, out.summary().get("metadataChanged"));

      // Observations separate distinct records from occurrences and outsideBoth from absentFromBothSources
      @SuppressWarnings("unchecked")
      Map<String, Object> obs = (Map<String, Object>) requireNonNull(out.summary().get("observations"));
      assertEquals("measured", obs.get("status"));
      assertEquals(1L, obs.get("confirmedLosingRecords"));
      assertEquals(1L, obs.get("distinctLosingRecords"));
      @SuppressWarnings("unchecked")
      Map<String, Long> occ = (Map<String, Long>) requireNonNull(obs.get("occurrenceCounts"));
      assertEquals(2L, occ.get("lost")); // rec-1 had lungEpi twice
      assertEquals(1L, occ.get("retained"));
      assertEquals(1L, occ.get("outsideBoth"));
      assertEquals(1L, occ.get("absentFromBothSources"));
      assertEquals(1L, occ.get("uncoded"));
      assertEquals(1L, occ.get("missing"));
      assertEquals(1L, occ.get("malformed"));
    }

    // Verify companion evidence read-only + explain + paging
    ImpactEvidenceReader.VerificationReport ver = ImpactEvidenceReader.verify(evidenceDir, catalogPath, true);
    assertTrue(ver.valid(), () -> "Errors: " + ver.errors());

    try (ImpactEvidenceReader reader = ImpactEvidenceReader.openVerified(evidenceDir)) {
      Map<String, Object> explainLost = reader.explainTerm(lungEpi);
      assertEquals("removed", explainLost.get("membership"));
      assertEquals("present_outside_branch", ((Map<?, ?>) requireNonNull(explainLost.get("changeAnalysis"))).get("cause"));

      Map<String, Object> explainVanished = reader.explainTerm(vanished);
      assertEquals("lost_from_vocabulary", ((Map<?, ?>) requireNonNull(explainVanished.get("changeAnalysis"))).get("cause"));

      Map<String, Object> explainAlt = reader.explainTerm(altRetained);
      assertEquals("retained_via_alternative_source", ((Map<?, ?>) requireNonNull(explainAlt.get("changeAnalysis"))).get("cause"));

      Map<String, Object> explainMasked = reader.explainTerm(masked);
      assertEquals("excluded", explainMasked.get("membership"));
      assertEquals("masked_by_action", ((Map<?, ?>) requireNonNull(explainMasked.get("changeAnalysis"))).get("cause"));

      // Never fabricate vocabulary presence for unchecked IRIs
      Map<String, Object> explainUnchecked = reader.explainTerm("http://example.org/never-checked");
      assertEquals("excluded", explainUnchecked.get("membership"));
      assertEquals("unknown", ((Map<?, ?>) requireNonNull(explainUnchecked.get("changeAnalysis"))).get("vocabularyPresence"));

      // Paging over changes
      Map<String, Object> page1 = reader.pageChanges("removed", null, 0, 1);
      assertEquals(2L, page1.get("total"));
      assertEquals(Boolean.TRUE, page1.get("hasMore"));
      Map<String, Object> page2 = reader.pageChanges("removed", (String) page1.get("nextAfterIri"), 0, 1);
      assertEquals(Boolean.FALSE, page2.get("hasMore"));

      Map<String, Object> obsPage = reader.pageObservations("cell_type", "lost", 0, 10);
      assertEquals(1L, obsPage.get("total"));
    }

    // Batch observation evaluation WITH catalog separates outsideBoth vs absentFromBothSources
    Map<String, Object> batchWithCatalog = ImpactEvidenceReader.evaluateBatchObservations(
        Map.of("cell_type", evidenceDir), obsFile, catalogPath);
    assertEquals(Boolean.TRUE, batchWithCatalog.get("vocabularyPresenceChecked"));
    @SuppressWarnings("unchecked")
    Map<String, Long> batchOccWith = (Map<String, Long>) requireNonNull(batchWithCatalog.get("occurrenceCounts"));
    assertEquals(1L, batchOccWith.get("outsideBoth"));
    assertEquals(1L, batchOccWith.get("absentFromBothSources"));
    assertEquals(1L, batchWithCatalog.get("distinctLosingRecords"));

    // Batch observation evaluation WITHOUT catalog NEVER collapses unchecked codes into outsideBoth!
    Map<String, Object> batchWithoutCatalog = ImpactEvidenceReader.evaluateBatchObservations(
        Map.of("cell_type", evidenceDir), obsFile, null);
    assertEquals(Boolean.FALSE, batchWithoutCatalog.get("vocabularyPresenceChecked"));
    @SuppressWarnings("unchecked")
    Map<String, Long> batchOccWithout = (Map<String, Long>) requireNonNull(batchWithoutCatalog.get("occurrenceCounts"));
    assertNull(batchOccWithout.get("outsideBoth"));
    assertEquals(2L, batchOccWithout.get("outsideExpansionVocabularyPresenceUnknown"));
  }

  private static String writeLargeSyntheticSnapshot(Path path, int count, boolean candidate) throws Exception {
    try (SnapshotStore init = SnapshotStore.openFile(path.toString())) {
      init.initSchema();
    }
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + path)) {
      try (Statement st = c.createStatement()) {
        st.execute("PRAGMA journal_mode = OFF");
        st.execute("PRAGMA synchronous = OFF");
      }
      c.setAutoCommit(false);
      try (PreparedStatement insC = c.prepareStatement(
              "INSERT INTO concept(id, iri, pref_label, obsolete, replaced_by) VALUES (?, ?, ?, 0, NULL)");
           PreparedStatement insE = c.prepareStatement(
              "INSERT INTO edge(child_id, parent_id, source_pred) VALUES (?, ?, ?)")) {
        insC.setLong(1, 1L); insC.setString(2, "urn:big:root"); insC.setString(3, "Root"); insC.executeUpdate();
        insC.setLong(1, 2L); insC.setString(2, "urn:vs:root"); insC.setString(3, "VS Root"); insC.executeUpdate();
        for (int i = 0; i < count; i++) {
          if (candidate && i == count - 1) continue;
          long id = 10L + i;
          String iri = String.format("urn:big:t%06d", i);
          String label = (candidate && i == 500) ? "Term 500 renamed" : "Term " + i;
          insC.setLong(1, id); insC.setString(2, iri); insC.setString(3, label); insC.addBatch();
          long parentId = i < 100 ? 1L : (10L + (i % 100));
          insE.setLong(1, id); insE.setLong(2, parentId); insE.setString(3, "rdfs:subClassOf"); insE.addBatch();
          insE.setLong(1, id); insE.setLong(2, 2L); insE.setString(3, "skos:broader"); insE.addBatch();
          if ((i & 2047) == 2047) { insC.executeBatch(); insE.executeBatch(); }
        }
        if (candidate) {
          long a1 = 10L + count;
          long a2 = 11L + count;
          insC.setLong(1, a1); insC.setString(2, "urn:big:added1"); insC.setString(3, "Added 1"); insC.addBatch();
          insC.setLong(1, a2); insC.setString(2, "urn:big:added2"); insC.setString(3, "Added 2"); insC.addBatch();
          insE.setLong(1, a1); insE.setLong(2, 10L); insE.setString(3, "rdfs:subClassOf"); insE.addBatch();
          insE.setLong(1, a2); insE.setLong(2, 2L); insE.setString(3, "skos:broader"); insE.addBatch();
        }
        insC.executeBatch();
        insE.executeBatch();
      }
      c.commit();
    }
    try (SnapshotStore store = SnapshotStore.openFile(path.toString())) {
      store.materialize();
      return store.normalizedContentHash(true);
    }
  }

  @Test
  void largeBranchAndDirectChildValueSetExceed25000InBoundedMemoryAndCompanionMode(@TempDir Path tmp) throws Exception {
    final int count = 26_000;
    Path snapOld = tmp.resolve("large-old.sqlite");
    Path snapNew = tmp.resolve("large-new.sqlite");

    String vOld = writeLargeSyntheticSnapshot(snapOld, count, false);
    String vNew = writeLargeSyntheticSnapshot(snapNew, count, true);

    Path catalogPath = tmp.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerRelease(catalog, "BIG", "Big Ontology", "https://example.org/BIG", vOld, snapOld, "2026-01-01T00:00:00Z", false);
      registerRelease(catalog, "BIG", "Big Ontology", "https://example.org/BIG", vNew, snapNew, "2026-02-01T00:00:00Z", true);
    }

    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("BIG"))) {
      // Confirm existing ConstraintEvaluator(25000) fails with Expansion limit reached
      ConstraintEvaluator legacy = new ConstraintEvaluator(provider, 25000);
      JsonNode branchDef = ResearchJson.readTreeStrict("""
          {"branches":[{"acronym":"BIG","uri":"urn:big:root"}]}
          """);
      assertEquals("partial", legacy.evaluate(branchDef, Map.of("BIG", vOld), DESCENDANTS, List.of(), null).status());

      LargeBranchImpactEngine engine = new LargeBranchImpactEngine(provider, Set.of("BIG"));
      Path branchEvDir = tmp.resolve("ev-branch");
      Path branchExport = tmp.resolve("branch-inline.jsonl");
      var branchOutcome = engine.evaluate(
          new LargeBranchImpactEngine.Request(
              branchDef, Map.of("BIG", vOld), Map.of("BIG", vNew), DESCENDANTS,
              List.of("urn:big:root", "urn:big:added1"), null, null, "fp-branch",
              "scope", "corpus", null, null, branchEvDir, branchExport, true
          ),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken()
      );
      assertEquals("complete", branchOutcome.status());
      assertEquals("inline", branchOutcome.inlineMode());
      assertEquals(26_000L, branchOutcome.summary().get("before"));
      assertEquals(26_000L, branchOutcome.summary().get("after")); // -1 +1
      assertEquals(1L, branchOutcome.summary().get("added"));
      assertEquals(1L, branchOutcome.summary().get("removed"));
      assertEquals(1L, branchOutcome.summary().get("labelsChanged"));
      assertTrue(ImpactEvidenceReader.verify(branchEvDir, catalogPath, true).valid());

      // Direct-child value set > 25,000 in companion stub mode (inlineMemberLimit=5000)
      JsonNode vsDef = ResearchJson.readTreeStrict("""
          {"valueSets":[{"vsCollection":"BIG","uri":"urn:vs:root"}]}
          """);
      Path vsEvDir = tmp.resolve("ev-vs");
      Path vsExport = tmp.resolve("vs-stub.jsonl");
      var vsOutcome = engine.evaluate(
          new LargeBranchImpactEngine.Request(
              vsDef, Map.of("BIG", vOld), Map.of("BIG", vNew), INCLUSIVE,
              List.of("urn:vs:root"), null, null, "fp-vs",
              "scope", "corpus", null, null, vsEvDir, vsExport, true
          ),
          ImpactLimits.defaults().withInlineMemberLimit(5000L), new ImpactLimits.CancellationToken()
      );
      assertEquals("complete", vsOutcome.status());
      assertEquals("companion", vsOutcome.inlineMode());
      assertEquals(26_000L, vsOutcome.summary().get("before"));
      assertEquals(26_000L, vsOutcome.summary().get("after")); // -1 +1 (urn:big:added2)
      JsonNode stub = ResearchJson.readTreeStrict(Files.readString(vsExport, StandardCharsets.UTF_8).trim());
      // Stub keeps inline status partial and difference arrays null so legacy readers cannot misread {} as empty
      assertEquals("partial", stub.at("/before/status").asText());
      assertEquals("partial", stub.at("/difference/status").asText());
      assertTrue(stub.at("/difference/shared").isNull());
      assertEquals(26_000L, stub.at("/before/companionEvidence/memberCount").asLong());
      assertEquals("failed", stub.at("/before/checks/urn:vs:root/verification/status").asText());

      // Unsupported large whole ontology (> 25,000 concepts) must explicitly be unresolved, never empty complete
      JsonNode wholeDef = ResearchJson.readTreeStrict("""
          {"ontologies":[{"acronym":"BIG"}]}
          """);
      var wholeOut = engine.evaluate(
          new LargeBranchImpactEngine.Request(
              wholeDef, Map.of("BIG", vOld), Map.of("BIG", vNew), DESCENDANTS,
              List.of(), null, null, "fp-whole", "scope", "corpus", null, null, null, null, false
          ),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken()
      );
      assertEquals("unavailable", wholeOut.status());
      assertNull(wholeOut.summary().get("added"));
    }
  }

  @Test
  void boundsCancellationAtomicityTamperingAndSourceCacheIsolation(@TempDir Path tmp) throws Exception {
    Fixture fx = buildDifferentialFixture(tmp);
    String vOld = requireNonNull(fx.versions().get("EX_OLD"));
    String vNext = requireNonNull(fx.versions().get("EX_NEXT"));
    JsonNode branchDef = ResearchJson.readTreeStrict("""
        {"branches":[{"acronym":"EX","uri":"root"}]}
        """);

    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("EX"))) {
      LargeBranchImpactEngine engine = new LargeBranchImpactEngine(provider, Set.of("EX"));

      // 1. maxMembers and maxPathDepth limits yield explicit unresolved, never empty complete
      var memberBounded = engine.evaluate(
          new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
              List.of(), null, null, null, null, null, null, null, null, null, false),
          ImpactLimits.defaults().withMaxMembers(2L), new ImpactLimits.CancellationToken());
      assertEquals("unavailable", memberBounded.status());
      assertNull(memberBounded.summary().get("shared"));

      var depthBounded = engine.evaluate(
          new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
              List.of(), null, null, null, null, null, null, null, null, null, false),
          ImpactLimits.defaults().withMaxPathDepth(1), new ImpactLimits.CancellationToken());
      assertEquals("unavailable", depthBounded.status());

      // 2. Publish verified evidence, then cancel a replacement -> original evidence stays intact & no temp dirs leak
      Path targetDir = tmp.resolve("published");
      engine.evaluate(
          new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
              List.of(), null, null, null, null, null, null, null, targetDir, null, true),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken());
      String origManifestSha = ResearchJson.sha256File(targetDir.resolve("manifest.json"));

      ImpactLimits.CancellationToken cancelled = new ImpactLimits.CancellationToken();
      cancelled.cancel();
      assertThrows(ImpactLimits.CancelledException.class, () -> engine.evaluate(
          new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), INCLUSIVE,
              List.of(), null, null, null, null, null, null, null, targetDir, null, true),
          ImpactLimits.defaults(), cancelled));
      assertEquals(origManifestSha, ResearchJson.sha256File(targetDir.resolve("manifest.json")));
      assertTrue(ImpactEvidenceReader.verify(targetDir, fx.catalogPath(), true).valid());

      // A stale output name must never replace an existing directory or a catalog.
      String originalCatalog = ResearchJson.sha256File(fx.catalogPath());
      assertThrows(ImpactLimits.InvalidInputException.class, () -> engine.evaluate(
          new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
              List.of(), null, null, null, null, null, null, null, null, fx.catalogPath(), false),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken()));
      assertEquals(originalCatalog, ResearchJson.sha256File(fx.catalogPath()));
      assertThrows(ImpactLimits.InvalidInputException.class, () -> engine.evaluate(
          new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
              List.of(), null, null, null, null, null, null, null, targetDir, null, true),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken()));
      assertEquals(origManifestSha, ResearchJson.sha256File(targetDir.resolve("manifest.json")));

      // 3. Tampering detection in ImpactEvidenceReader.verify
      Path tampered = tmp.resolve("tampered");
      engine.evaluate(
          new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
              List.of(), null, null, null, null, null, null, null, tampered, null, true),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken());
      Files.writeString(tampered.resolve("added.jsonl"), "\"tampered\"\n", StandardCharsets.UTF_8);
      ImpactEvidenceReader.VerificationReport bad = ImpactEvidenceReader.verify(tampered, fx.catalogPath(), true);
      assertFalse(bad.valid());
      assertTrue(bad.errors().stream().anyMatch(e -> e.contains("Digest mismatch for added.jsonl")));

      var incomplete = (com.fasterxml.jackson.databind.node.ObjectNode)
          ResearchJson.readTreeStrict(targetDir.resolve("manifest.json"));
      ((com.fasterxml.jackson.databind.node.ObjectNode) incomplete.get("outputs")).remove("evidence.sqlite");
      Path savedManifest = targetDir.resolve("manifest.json");
      String original = Files.readString(savedManifest);
      Files.writeString(savedManifest, ResearchJson.toPrettyJson(incomplete));
      assertFalse(ImpactEvidenceReader.verify(targetDir, fx.catalogPath(), false).valid());
      Files.writeString(savedManifest, original);

      // 4. SharedSourceCache reuses verified traversals across repeated constraints and deletes db on close
      Path cacheDb = tmp.resolve("cache.sqlite");
      try (ImpactWorkDatabase.SharedSourceCache cache = ImpactWorkDatabase.SharedSourceCache.create(cacheDb, 4096)) {
        engine.evaluate(
            new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
                List.of(), null, null, null, null, null, null, null, null, null, false),
            ImpactLimits.defaults(), new ImpactLimits.CancellationToken(), cache);
        assertEquals(0L, cache.hits());
        assertEquals(2L, cache.misses());
        engine.evaluate(
            new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
                List.of(), null, null, null, null, null, null, null, null, null, false),
            ImpactLimits.defaults(), new ImpactLimits.CancellationToken(), cache);
        assertEquals(2L, cache.hits());
      }
      assertFalse(Files.exists(cacheDb));

      // 5. Evidence query CLI subcommands return exit code 0 on valid evidence and non-zero on invalid
      assertEquals(0, ResearchReplay.runEvidenceQuery(new String[]{"verify", "--evidence", targetDir.toString(), "--verify-jsonl", "--catalog", fx.catalogPath().toString()}));
      assertEquals(0, ResearchReplay.runEvidenceQuery(new String[]{"summary", "--evidence", targetDir.toString()}));
      assertEquals(0, ResearchReplay.runEvidenceQuery(new String[]{"changes", "--evidence", targetDir.toString(), "--category", "added", "--limit", "10"}));
      assertEquals(0, ResearchReplay.runEvidenceQuery(new String[]{"explain", "--evidence", targetDir.toString(), "--iri", "c"}));
      assertEquals(5, ResearchReplay.runEvidenceQuery(new String[]{"verify", "--evidence", tampered.toString()}));
      assertEquals(2, ResearchReplay.runEvidenceQuery(new String[]{"unknown"}));

      // 6. Strict duplicate JSON key rejection
      assertThrows(ImpactLimits.InvalidInputException.class,
          () -> ResearchJson.readTreeStrict("{\"a\":1,\"a\":2}"));

      // 7. Inline limit exceeded without companion evidence reports unavailable, never fake empty complete
      Path limitExport = tmp.resolve("limit-exceeded.jsonl");
      var limitOut = engine.evaluate(
          new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
              List.of("a"), null, null, "fp-lim", null, null, null, null, null, limitExport, false),
          ImpactLimits.defaults().withInlineMemberLimit(2L), new ImpactLimits.CancellationToken());
      assertEquals("limit_exceeded", limitOut.inlineMode());
      JsonNode limNode = ResearchJson.readTreeStrict(Files.readString(limitExport, StandardCharsets.UTF_8).trim());
      assertEquals("unavailable", limNode.at("/before/status").asText());
      assertEquals("unavailable", limNode.at("/difference/status").asText());
      assertTrue(limNode.at("/difference/added").isNull());

      // 8. Duplicate observation slot and bad temp disk limit rejected cleanly
      Path dupObs = tmp.resolve("dup-obs.jsonl");
      Files.writeString(dupObs,
          "{\"recordKey\":\"r1\",\"fieldKey\":\"f1\",\"parentContext\":\"[]\",\"ordinal\":0,\"status\":\"coded\",\"code\":\"a\"}\n"
              + "{\"recordKey\":\"r1\",\"fieldKey\":\"f1\",\"parentContext\":\"[]\",\"ordinal\":0,\"status\":\"coded\",\"code\":\"b\"}\n",
          StandardCharsets.UTF_8);
      assertThrows(ImpactLimits.InvalidInputException.class, () -> engine.evaluate(
          new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
              List.of(), null, null, null, null, null, dupObs, "f1", null, null, false),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken()));

      assertThrows(ImpactLimits.ResourceLimitException.class, () -> engine.evaluate(
          new LargeBranchImpactEngine.Request(branchDef, Map.of("EX", vOld), Map.of("EX", vNext), DESCENDANTS,
              List.of(), null, null, null, null, null, null, null, null, null, false),
          ImpactLimits.defaults().withMaxTempBytes(65_536L).withTimeoutMillis(60_000L), new ImpactLimits.CancellationToken()));

      // 9. batch-observations evidence query CLI subcommand
      Path fieldMap = tmp.resolve("field-map.json");
      Files.writeString(fieldMap, ResearchJson.toCompactJson(Map.of("f1", targetDir.toString())), StandardCharsets.UTF_8);
      Path goodObs = tmp.resolve("good-obs.jsonl");
      Files.writeString(goodObs,
          "{\"recordKey\":\"r1\",\"fieldKey\":\"f1\",\"status\":\"coded\",\"code\":\"removed_vocab\"}\n"
              + "{\"recordKey\":\"r2\",\"fieldKey\":\"f1\",\"status\":\"coded\",\"code\":\"not_anywhere\"}\n",
          StandardCharsets.UTF_8);
      assertEquals(0, ResearchReplay.runEvidenceQuery(new String[]{
          "batch-observations", "--field-map", fieldMap.toString(),
          "--observations", goodObs.toString(), "--catalog", fx.catalogPath().toString()
      }));
    }
  }

  private static Map<String, String> snapshotDigests(Map<String, Path> files) throws Exception {
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, Path> e : files.entrySet()) {
      out.put(e.getKey(), ResearchJson.sha256File(e.getValue()));
    }
    return out;
  }

  @Test
  void workerReplaysMultipleModesAndSupportsPagedEvidenceInspection(@TempDir Path tmp) throws Exception {
    var fixture = buildDifferentialFixture(tmp);
    var evidence = tmp.resolve("evidence");
    var input = new LinkedHashMap<String, Object>();
    input.put("constraints", Map.of("branches", List.of(Map.of("acronym", "EX", "uri", "root"))));
    input.put("before", Map.of("EX", requireNonNull(fixture.versions().get("EX_OLD"))));
    input.put("policy", "DESCENDANTS");
    var requests = new java.util.ArrayList<String>();
    requests.add(ResearchJson.toCompactJson(input));
    input.put("after", Map.of("EX", requireNonNull(fixture.versions().get("EX_NEXT"))));
    input.put("membershipOnly", List.of("a", "absent"));
    requests.add(ResearchJson.toCompactJson(input));
    input.remove("membershipOnly");
    input.put("upgradePinsFor", "EX");
    input.put("probes", List.of("a", "absent"));
    requests.add(ResearchJson.toCompactJson(input));
    var options = new LinkedHashMap<String, Object>();
    options.put("scope", "synthetic");
    options.put("corpus", "synthetic");
    options.put("evidenceDir", evidence.toString());
    options.put("exportPath", tmp.resolve("inline.jsonl").toString());
    options.put("maxMembers", 25000);
    options.put("maxPathDepth", 128);
    options.put("maxTempBytes", 134217728);
    options.put("timeoutMillis", 60000);
    options.put("sqliteCacheKib", 4096);
    options.put("inlineMemberLimit", 5000);
    options.put("largeOntologies", false);
    input.put("largeBranch", options);
    requests.add(ResearchJson.toCompactJson(input));
    input.remove("probes");
    options.remove("evidenceDir");
    options.remove("exportPath");
    options.put("publishCompanion", false);
    requests.add(ResearchJson.toCompactJson(input));

    var output = new java.io.ByteArrayOutputStream();
    var errors = new java.io.ByteArrayOutputStream();
    try (var out = new java.io.PrintStream(output, true, StandardCharsets.UTF_8);
         var err = new java.io.PrintStream(errors, true, StandardCharsets.UTF_8)) {
      String[] args = {"--large-branches", "--", fixture.catalogPath().toString(), "EX"};
      var payload = String.join("\n", requests).getBytes(StandardCharsets.UTF_8);
      assertEquals(0, ResearchReplay.runWorker(args, new java.io.ByteArrayInputStream(payload), out, err),
          errors.toString(StandardCharsets.UTF_8));
      var lines = output.toString(StandardCharsets.UTF_8).lines().map(ResearchJson::readTreeStrict).toList();
      assertEquals(5, lines.size());
      assertTrue(lines.get(0).has("before"));
      assertFalse(lines.get(0).has("after"));
      assertTrue(lines.get(1).has("after"));
      assertFalse(lines.get(1).has("difference"));
      assertTrue(lines.get(2).has("difference"));
      assertTrue(lines.get(3).has("manifestOutputs"));
      assertEquals(lines.get(3).get("status"), lines.get(4).get("status"));
      assertFalse(lines.get(4).has("manifestOutputs"));
      assertEquals(2, ResearchReplay.runWorker(new String[]{"--unknown"}, java.io.InputStream.nullInputStream(), out, err));
      options.put("largeOntologies", true);
      assertEquals(2, ResearchReplay.runWorker(args, new java.io.ByteArrayInputStream(
          ResearchJson.toCompactJson(input).getBytes(StandardCharsets.UTF_8)), out, err));
    }

    try (var reader = ImpactEvidenceReader.openVerified(evidence, fixture.catalogPath())) {
      for (String category : List.of("all", "shared", "added", "removed", "labelsChanged", "pathsChanged", "metadataChanged")) {
        var page = reader.pageChanges(category, null, 0, 1);
        var all = reader.pageChanges(category, null, 0, 100);
        assertEquals(((Number) requireNonNull(all.get("total"))).longValue(), ((List<?>) requireNonNull(all.get("items"))).size(), category);
        if (Boolean.TRUE.equals(page.get("hasMore"))) {
          String cursor = (String) page.get("nextAfterIri");
          assertNotNull(cursor);
          assertEquals(reader.pageChanges(category, null, 1, 1).get("items"),
              reader.pageChanges(category, cursor, 0, 1).get("items"), category);
        }
        assertEquals(List.of(), reader.pageChanges(category, "zzzz", 0, 10).get("items"));
      }
      for (int invalid : new int[]{0, -1, 1001}) {
        assertThrows(ImpactLimits.InvalidInputException.class, () -> reader.pageChanges("all", null, 0, invalid));
        assertThrows(ImpactLimits.InvalidInputException.class, () -> reader.pageObservations(null, null, 0, invalid));
      }
      assertThrows(ImpactLimits.InvalidInputException.class, () -> reader.pageChanges("all", "c", 1, 2));
      assertThrows(ImpactLimits.InvalidInputException.class, () -> reader.pageChanges("all", null, -1, 2));
      assertThrows(ImpactLimits.InvalidInputException.class, () -> reader.pageObservations(null, null, -1, 2));
      assertThrows(ImpactLimits.InvalidInputException.class, () -> reader.pageChanges("unknown", null, 0, 2));
    }
    assertEquals(0, ResearchReplay.runEvidenceQuery(new String[]{"changes", "--evidence", evidence.toString(),
        "--category", "shared", "--after-iri", "a", "--offset", "0", "--limit", "1"}));
    assertEquals(0, ResearchReplay.runEvidenceQuery(new String[]{"observations", "--evidence", evidence.toString(),
        "--field", "test", "--state", "lost"}));
    for (String[] bad : List.of(new String[]{}, new String[]{"batch-observations"}, new String[]{"changes", "--offset", "a"},
        new String[]{"unknown", "--evidence", evidence.toString()}, new String[]{"summary", "--catalog"},
        new String[]{"changes", "--unsupported"}, new String[]{"explain", "--evidence", evidence.toString()})) {
      assertEquals(2, ResearchReplay.runEvidenceQuery(bad));
    }
    var obs = tmp.resolve("batch.jsonl");
    var fields = Map.of("test", evidence, "second", evidence);
    for (String malformed : List.of("[]", "{}", "{\"extra\":true}", "{\"recordKey\":5}", "{\"recordKey\":\" \"}",
        "{\"recordKey\":\"r\"}", "{\"recordKey\":\"r\",\"fieldKey\":4}", "{\"recordKey\":\"r\",\"fieldKey\":\" \"}")) {
      Files.writeString(obs, malformed);
      assertThrows(ImpactLimits.InvalidInputException.class,
          () -> ImpactEvidenceReader.evaluateBatchObservations(fields, obs, fixture.catalogPath()), malformed);
    }
    String prefix = "{\"recordKey\":\"r\",\"fieldKey\":\"test\",";
    for (String invalid : List.of("\"parentContext\":4", "\"ordinal\":1.5", "\"ordinal\":-1",
        "\"ordinal\":2147483648", "\"status\":false", "\"status\":\"unknown\"")) {
      Files.writeString(obs, prefix + invalid + "}");
      assertThrows(ImpactLimits.InvalidInputException.class,
          () -> ImpactEvidenceReader.evaluateBatchObservations(fields, obs, null), invalid);
    }
    Files.writeString(obs, """
        {"recordKey":"one","fieldKey":"test","ordinal":null,"code":null}
        {"recordKey":"two","fieldKey":"test","status":null,"code":3}
        {"recordKey":"three","fieldKey":"test","parentContext":[0],"code":"a"}
        {"recordKey":"three","fieldKey":"test","parentContext":[1],"code":"a"}
        {"recordKey":"four","fieldKey":"test","status":"coded","code":" "}
        {"recordKey":"five","fieldKey":"test","status":"coded"}
        {"recordKey":"six","fieldKey":"test","status":"coded","code":false}
        {"recordKey":"seven","fieldKey":"test","code":" "}
        {"recordKey":"eight","fieldKey":"other","status":"missing"}
        """);
    var counts = (Map<?, ?>) requireNonNull(ImpactEvidenceReader.evaluateBatchObservations(fields, obs,
        fixture.catalogPath()).get("occurrenceCounts"));
    assertEquals(4L, counts.get("malformed"));
    assertEquals(2L, counts.get("missing"));
  }

  @Test
  void checksProvenanceCountsAndDeltaOrderIndependentlyOfFileDigests(@TempDir Path tmp) throws Exception {
    var fixture = buildDifferentialFixture(tmp);
    Path evidence = tmp.resolve("comparison");
    try (var catalog = CatalogStore.openForRead(fixture.catalogPath().toString());
         var provider = new CatalogSnapshotProvider(catalog, Set.of("EX"))) {
      var engine = new LargeBranchImpactEngine(provider, Set.of("EX"));
      var definition = ResearchJson.readTreeStrict("""
          {"branches":[{"acronym":"EX","uri":"root"}]}""");
      engine.evaluate(new LargeBranchImpactEngine.Request(definition,
          Map.of("EX", requireNonNull(fixture.versions().get("EX_OLD"))),
          Map.of("EX", requireNonNull(fixture.versions().get("EX_NEXT"))), DESCENDANTS,
          List.of(), null, null, "a".repeat(64), "scope", "corpus", null, null, evidence, null, true),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken());
    }
    Path manifest = evidence.resolve("manifest.json");
    Path summary = evidence.resolve("summary.json");
    Path added = evidence.resolve("added.jsonl");
    String original = Files.readString(manifest);
    String totals = Files.readString(summary);
    String additions = Files.readString(added);
    assertTrue(ImpactEvidenceReader.verify(evidence, fixture.catalogPath(), true).valid());
    for (String path : List.of("schemaVersion", "engineVersion", "status", "fingerprint", "mode",
        "request.largeOntologies", "limits.allowLargeOntologies", "limits.effectiveWholeOntologyConceptLimit",
        "worker", "worker.schemaVersion", "worker.mainClass", "worker.engineVersion", "inputs.orderedInputsSha256",
        "inputs.orderedSources", "outputs")) {
      var doc = (com.fasterxml.jackson.databind.node.ObjectNode) ResearchJson.readTreeStrict(original);
      int i = path.indexOf('.');
      var parent = i < 0 ? doc : (com.fasterxml.jackson.databind.node.ObjectNode) doc.path(path.substring(0, i));
      assertNotNull(parent.remove(path.substring(i + 1)), path);
      Files.writeString(manifest, ResearchJson.toCompactJson(doc));
      assertFalse(ImpactEvidenceReader.verify(evidence).valid(), path);
    }
    for (String key : List.of("status", "mode", "fingerprint", "largeOntologies", "before", "after",
        "added", "removed", "shared")) {
      var counts = (com.fasterxml.jackson.databind.node.ObjectNode) ResearchJson.readTreeStrict(totals);
      if (counts.path(key).isNumber()) counts.put(key, counts.path(key).longValue() + 1);
      else counts.remove(key);
      Files.writeString(summary, ResearchJson.toCompactJson(counts));
      var doc = (com.fasterxml.jackson.databind.node.ObjectNode) ResearchJson.readTreeStrict(original);
      ((com.fasterxml.jackson.databind.node.ObjectNode) doc.path("outputs")).put("summary.json", ResearchJson.sha256File(summary));
      Files.writeString(manifest, ResearchJson.toCompactJson(doc));
      assertFalse(ImpactEvidenceReader.verify(evidence).valid(), key);
    }
    Files.writeString(summary, totals);
    for (String broken : List.of("\"x\"\n\"x\"\n", "\"z\"\n\"a\"\n", "null\n", "{", additions + "\"zzzz\"\n")) {
      Files.writeString(added, broken);
      var doc = (com.fasterxml.jackson.databind.node.ObjectNode) ResearchJson.readTreeStrict(original);
      ((com.fasterxml.jackson.databind.node.ObjectNode) doc.path("outputs")).put("added.jsonl", ResearchJson.sha256File(added));
      Files.writeString(manifest, ResearchJson.toCompactJson(doc));
      var report = ImpactEvidenceReader.verify(evidence, null, true);
      assertFalse(report.valid(), broken);
      assertTrue(report.errors().stream().anyMatch(s -> s.contains("added.jsonl") && !s.contains("Digest mismatch")));
    }
    Files.writeString(added, additions);
    Files.writeString(manifest, original);
    Path hidden = tmp.resolve("removed");
    for (Path file : List.of(summary, added, evidence.resolve("evidence.sqlite"))) {
      Files.move(file, hidden);
      assertFalse(ImpactEvidenceReader.verify(evidence, null, true).valid());
      Files.createSymbolicLink(file, hidden);
      assertFalse(ImpactEvidenceReader.verify(evidence, null, true).valid());
      Files.delete(file);
      Files.move(hidden, file);
    }
    Files.move(manifest, hidden);
    assertThrows(ImpactLimits.OperationalFailureException.class, () -> ImpactEvidenceReader.verify(evidence));
    Files.createSymbolicLink(manifest, hidden);
    assertThrows(ImpactLimits.OperationalFailureException.class, () -> ImpactEvidenceReader.verify(evidence));
    Files.delete(manifest);
    Files.writeString(manifest, "[]");
    assertThrows(ImpactLimits.OperationalFailureException.class, () -> ImpactEvidenceReader.verify(evidence));
    Files.move(hidden, manifest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    Path alias = Files.createSymbolicLink(tmp.resolve("alias"), evidence);
    assertThrows(ImpactLimits.OperationalFailureException.class, () -> ImpactEvidenceReader.verify(alias));
    assertTrue(ImpactEvidenceReader.verify(evidence, fixture.catalogPath(), true).valid());
  }
}
