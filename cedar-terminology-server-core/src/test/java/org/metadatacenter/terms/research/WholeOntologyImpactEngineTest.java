package org.metadatacenter.terms.research;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.terms.research.ConstraintEvaluator.RootPolicy.DESCENDANTS;
import static org.metadatacenter.terms.research.ConstraintEvaluator.RootPolicy.INCLUSIVE;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Focused unit and integration tests for opt-in bounded whole-ontology and mixed-source
 * release impact, provenance binding, legacy 1.0.0 compatibility, and resource limits.
 */
class WholeOntologyImpactEngineTest {

  @FunctionalInterface
  private interface ThrowingConsumer<T> {
    void accept(T value) throws Exception;
  }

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

  private static String writeSyntheticWholeSnapshot(Path path, int conceptCount, boolean candidate) throws Exception {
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
              "INSERT INTO concept(id, iri, pref_label, obsolete, replaced_by) VALUES (?, ?, ?, ?, ?)");
           PreparedStatement insE = c.prepareStatement(
              "INSERT INTO edge(child_id, parent_id, source_pred) VALUES (?, ?, ?)")) {
        // Stable synthetic IDs across [0, conceptCount):
        //   0: removed completely in candidate (lost from vocabulary; used as default)
        //   1: removed in candidate, retained via companion ontology in mixed union
        //   2: label changed in candidate
        //   3: becomes obsolete + replaced_by urn:w:added_0 in candidate
        //   4: masked by delete action
        //   5: shared IRI across BIG + companion with distinct labels
        //   6: branch root under BIG (also tests DESCENDANTS vs INCLUSIVE with whole ontology)
        for (int i = 0; i < conceptCount; i++) {
          if (candidate && (i == 0 || i == 1)) continue;
          long id = 1L + i;
          String iri = String.format("urn:w:c%06d", i);
          String label = (candidate && i == 2) ? "Concept 2 Renamed" : ("Concept " + i);
          int obsolete = (candidate && i == 3) ? 1 : 0;
          String replacedBy = (candidate && i == 3) ? "urn:w:added_0" : null;
          insC.setLong(1, id);
          insC.setString(2, iri);
          insC.setString(3, label);
          insC.setInt(4, obsolete);
          if (replacedBy == null) insC.setNull(5, java.sql.Types.VARCHAR);
          else insC.setString(5, replacedBy);
          insC.addBatch();
          if (i >= 7 && i < 20) {
            insE.setLong(1, id);
            insE.setLong(2, 7L); // child of c000006 (id=7)
            insE.setString(3, "rdfs:subClassOf");
            insE.addBatch();
          }
          if ((i & 4095) == 4095) {
            insC.executeBatch();
            insE.executeBatch();
          }
        }
        if (candidate) {
          long a0 = 1L + conceptCount;
          long a1 = 2L + conceptCount;
          insC.setLong(1, a0); insC.setString(2, "urn:w:added_0"); insC.setString(3, "Added Zero");
          insC.setInt(4, 0); insC.setNull(5, java.sql.Types.VARCHAR); insC.addBatch();
          insC.setLong(1, a1); insC.setString(2, "urn:w:added_1"); insC.setString(3, "Added One");
          insC.setInt(4, 0); insC.setNull(5, java.sql.Types.VARCHAR); insC.addBatch();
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
  void smallMixedWholeOntologyDifferentialOracleMatchesDefaultEvaluatorWithAndWithoutCache(@TempDir Path tmp) throws Exception {
    Path ontAOld = tmp.resolve("a-old.sqlite");
    Path ontANew = tmp.resolve("a-new.sqlite");
    Path ontB = tmp.resolve("b-v1.sqlite");
    Path vsFile = tmp.resolve("vs-v1.sqlite");
    Path emptyFile = tmp.resolve("empty-v1.sqlite");

    String vAOld = writeSnapshot(ontAOld, s -> {
      s.addConcept("urn:shared:1", "A Shared 1");
      s.addConcept("urn:shared:retained", "A Retained");
      s.addConcept("urn:a:lost", "A Lost");
      s.addConcept("urn:a:label", "A Old Label");
      s.addConcept("urn:a:obs", "A Active", false, null);
      s.addConcept("urn:a:masked", "A Masked");
      s.addConcept("urn:a:root", "A Root");
      s.addConcept("urn:a:child", "A Child");
      s.addEdge("urn:a:child", "urn:a:root", "rdfs:subClassOf");
    });
    String vANew = writeSnapshot(ontANew, s -> {
      s.addConcept("urn:shared:1", "A Shared 1");
      s.addConcept("urn:a:label", "A New Label");
      s.addConcept("urn:a:obs", "A Obsolete", true, "urn:a:added");
      s.addConcept("urn:a:masked", "A Masked");
      s.addConcept("urn:a:root", "A Root");
      s.addConcept("urn:a:child", "A Child");
      s.addConcept("urn:a:added", "A Added");
      s.addEdge("urn:a:child", "urn:a:root", "rdfs:subClassOf");
    });
    String vB = writeSnapshot(ontB, s -> {
      s.addConcept("urn:shared:1", "B Shared 1 Different Label");
      s.addConcept("urn:shared:retained", "B Retaining Copy");
      s.addConcept("urn:a:masked", "B Masked Too");
      s.addConcept("urn:b:root", "B Root");
      s.addConcept("urn:b:leaf", "B Leaf");
      s.addConcept("urn:b:scalar", "B Scalar");
      s.addConcept("urn:b:moved", "B Moved");
      s.addEdge("urn:b:leaf", "urn:b:root", "rdfs:subClassOf");
    });
    String vVs = writeSnapshot(vsFile, s -> {
      s.addConcept("urn:vs:root", "VS Root");
      s.addConcept("urn:vs:m1", "VS Member 1");
      s.addConcept("urn:shared:retained", "VS Retaining Copy");
      s.addEdge("urn:vs:m1", "urn:vs:root", "skos:broader");
      s.addEdge("urn:shared:retained", "urn:vs:root", "skos:broader");
    });
    String vEmpty = writeSnapshot(emptyFile, s -> {
      // Valid empty ontology with 0 concepts (must be distinct from unavailable release)
    });

    Path catalogPath = tmp.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerRelease(catalog, "ONTA", "Ontology A", "https://example.org/ONTA", vAOld, ontAOld, "2026-01-01T00:00:00Z", false);
      registerRelease(catalog, "ONTA", "Ontology A", "https://example.org/ONTA", vANew, ontANew, "2026-02-01T00:00:00Z", true);
      registerRelease(catalog, "ONTB", "Ontology B", "https://example.org/ONTB", vB, ontB, "2026-01-01T00:00:00Z", true);
      registerRelease(catalog, "VSC", "ValueSet Col", "https://example.org/VSC", vVs, vsFile, "2026-01-01T00:00:00Z", true);
      catalog.setOntologyKind("VSC", CatalogStore.KIND_VALUE_SET_COLLECTION);
      registerRelease(catalog, "EMPTY", "Empty Ont", "https://example.org/EMPTY", vEmpty, emptyFile, "2026-01-01T00:00:00Z", true);
    }

    List<String> definitions = List.of(
        // 1. Multiple whole ontologies + branches + valueSets + scalar classes + delete + move + default
        """
        {
          "ontologies": [{"acronym": "ONTA"}, {"acronym": "ONTB"}],
          "branches": [{"acronym": "ONTB", "uri": "urn:b:root"}, {"acronym": "ONTA", "uri": "urn:a:root"}],
          "valueSets": [{"vsCollection": "VSC", "uri": "urn:vs:root"}],
          "classes": [{"source": "ONTB", "uri": "urn:b:scalar"}],
          "actions": [
            {"action": "delete", "termUri": "urn:a:masked", "type": "OntologyClass", "source": "ONTA"},
            {"action": "move", "termUri": "urn:b:moved", "type": "OntologyClass", "source": "ONTB", "to": 0}
          ],
          "defaultValue": {"termUri": "urn:a:lost"}
        }
        """,
        // 2. Duplicate whole ontologies: floating ONTA + pinned baseline ONTA (tests retention & upgradePinsFor)
        """
        {
          "ontologies": [
            {"acronym": "ONTA"},
            {"acronym": "ONTA", "version": {"id": "%s"}}
          ]
        }
        """.formatted(vAOld),
        // 3. Valid empty whole ontology (0 concepts)
        """
        {"ontologies": [{"acronym": "EMPTY"}]}
        """,
        // 4. Whole ontology with missing companion release (must be unavailable, never 0-member complete)
        """
        {"ontologies": [{"acronym": "ONTA"}, {"acronym": "MISSING_ONT"}]}
        """
    );

    Map<String, String> beforeMap = Map.of("ONTA", vAOld, "ONTB", vB, "VSC", vVs, "EMPTY", vEmpty);
    Map<String, String> afterMap = Map.of("ONTA", vANew, "ONTB", vB, "VSC", vVs, "EMPTY", vEmpty);
    List<String> probes = List.of("urn:a:lost", "urn:shared:retained", "urn:shared:1", "urn:a:masked", "urn:b:root", "urn:vs:root", "urn:absent");
    List<List<String>> inlineObs = List.of(
        List.of("urn:a:lost", "urn:shared:retained"),
        List.of("urn:a:masked", "urn:absent"),
        List.of()
    );

    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("ONTA", "ONTB", "VSC", "EMPTY"));
         ImpactWorkDatabase.SharedSourceCache cache = ImpactWorkDatabase.SharedSourceCache.create(tmp.resolve("cache.sqlite"), 4096)) {
      ConstraintEvaluator refEngine = new ConstraintEvaluator(provider, 25000);
      LargeBranchImpactEngine largeEngine = new LargeBranchImpactEngine(provider, Set.of("ONTA", "ONTB", "VSC", "EMPTY"));
      ImpactLimits limits = ImpactLimits.defaults().withAllowLargeOntologies(true);

      int idx = 0;
      for (boolean useCache : new boolean[]{false, true}) {
        for (String rawDef : definitions) {
          JsonNode def = ResearchJson.readTreeStrict(rawDef);
          for (ConstraintEvaluator.RootPolicy policy : List.of(DESCENDANTS, INCLUSIVE)) {
            for (String upgrade : new String[]{null, "ONTA"}) {
              ConstraintEvaluator.PinUpgrade pinUpgrade = upgrade == null ? null
                  : new ConstraintEvaluator.PinUpgrade(upgrade, vAOld);
              ConstraintEvaluator.Expansion refBefore = refEngine.evaluate(def, beforeMap, policy, probes, inlineObs);
              ConstraintEvaluator.Expansion refAfter = refEngine.evaluate(def, afterMap, policy, probes, inlineObs, pinUpgrade);
              ConstraintEvaluator.Difference refDiff = ConstraintEvaluator.compare(refBefore, refAfter);

              Path exportFile = tmp.resolve("exp-" + (idx++) + ".jsonl");
              var req = new LargeBranchImpactEngine.Request(
                  def, beforeMap, afterMap, policy, probes, inlineObs, upgrade,
                  "fp-small-" + idx, "scope-w", "corpus-w", null, null, null, exportFile, false
              );
              LargeBranchImpactEngine.Outcome out = largeEngine.evaluate(
                  req, limits, new ImpactLimits.CancellationToken(), useCache ? cache : null
              );
              JsonNode exported = ResearchJson.readTreeStrict(Files.readString(exportFile, StandardCharsets.UTF_8).trim());
              Map<String, Object> expected = new TreeMap<>();
              expected.put("fingerprint", "fp-small-" + idx);
              expected.put("before", refBefore);
              expected.put("after", refAfter);
              expected.put("difference", refDiff);
              JsonNode expectedTree = ResearchJson.mapper().valueToTree(expected);

              assertEquals(expectedTree.get("before"), exported.get("before"),
                  "before mismatch useCache=" + useCache + " policy=" + policy + " upgrade=" + upgrade);
              assertEquals(expectedTree.get("after"), exported.get("after"),
                  "after mismatch useCache=" + useCache + " policy=" + policy + " upgrade=" + upgrade);
              assertEquals(expectedTree.get("difference"), exported.get("difference"),
                  "difference mismatch useCache=" + useCache + " policy=" + policy + " upgrade=" + upgrade);
              assertEquals(refDiff.status(), out.status());
            }
          }
        }
      }
      // Empty valid ontology returns complete with 0 members (not unavailable)
      var emptyOut = largeEngine.evaluate(
          new LargeBranchImpactEngine.Request(
              ResearchJson.readTreeStrict(definitions.get(2)), beforeMap, afterMap, DESCENDANTS,
              List.of(), null, null, "fp-empty", "scope-w", "corpus-w", null, null, null, null, false),
          limits, new ImpactLimits.CancellationToken(), cache);
      assertEquals("complete", emptyOut.status());
      assertEquals(0L, emptyOut.summary().get("before"));
      assertEquals(0L, emptyOut.summary().get("after"));
      assertTrue(cache.hits() > 0L, "Expected SharedSourceCache reuse hits across fields");
    }
  }

  @Test
  void workerCliOptInLegacyV100CompatibilityAndIncompatibleEvidenceRejection(@TempDir Path tmp) throws Exception {
    // 1. CLI opt-in rules
    ResearchReplay.WorkerCliArgs legacy = ResearchReplay.parseWorkerArgs(new String[]{"cat.sqlite", "EX"});
    assertFalse(legacy.largeBranches());
    assertFalse(legacy.largeOntologies());

    ResearchReplay.WorkerCliArgs lbOnly = ResearchReplay.parseWorkerArgs(new String[]{"--large-branches", "cat.sqlite", "EX"});
    assertTrue(lbOnly.largeBranches());
    assertFalse(lbOnly.largeOntologies());

    ResearchReplay.WorkerCliArgs both = ResearchReplay.parseWorkerArgs(new String[]{"--large-branches", "--large-ontologies", "cat.sqlite", "EX"});
    assertTrue(both.largeBranches());
    assertTrue(both.largeOntologies());

    ImpactLimits.InvalidInputException missingLb = assertThrows(
        ImpactLimits.InvalidInputException.class,
        () -> ResearchReplay.parseWorkerArgs(new String[]{"--large-ontologies", "cat.sqlite", "EX"})
    );
    assertEquals(2, missingLb.exitCode());
    assertTrue(requireNonNull(missingLb.getMessage()).contains("--large-branches"));

    assertThrows(ImpactLimits.InvalidInputException.class,
        () -> ResearchReplay.parseWorkerArgs(new String[]{"--unknown", "cat.sqlite", "EX"}));

    // Request enabling largeOntologies without worker flag must fail explicitly
    var optsTrue = new ResearchReplay.LargeBranchOptions(
        null, null, null, null, null, null, null, null, null, null, null, null, null, null, Boolean.TRUE);
    assertThrows(ImpactLimits.InvalidInputException.class, () -> ResearchReplay.resolveLimits(optsTrue, false));
    assertTrue(ResearchReplay.resolveLimits(optsTrue, true).allowLargeOntologies());

    // 2. Build a real evidence directory and craft a faithful legacy 1.0.0 copy to prove backward verification
    Path snapOld = tmp.resolve("ex-old.sqlite");
    Path snapNew = tmp.resolve("ex-new.sqlite");
    String vOld = writeSnapshot(snapOld, s -> {
      s.addConcept("urn:ex:1", "One");
      s.addConcept("urn:ex:2", "Two");
    });
    String vNew = writeSnapshot(snapNew, s -> {
      s.addConcept("urn:ex:1", "One");
      s.addConcept("urn:ex:3", "Three");
    });
    Path catalogPath = tmp.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerRelease(catalog, "EX", "Example", "https://example.org/EX", vOld, snapOld, "2026-01-01T00:00:00Z", false);
      registerRelease(catalog, "EX", "Example", "https://example.org/EX", vNew, snapNew, "2026-02-01T00:00:00Z", true);
    }

    Path evV110 = tmp.resolve("ev-110");
    Path evLargeOnt = tmp.resolve("ev-large-ont");
    JsonNode def = ResearchJson.readTreeStrict("""
        {"ontologies":[{"acronym":"EX"}]}
        """);
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("EX"))) {
      LargeBranchImpactEngine engine = new LargeBranchImpactEngine(provider, Set.of("EX"));
      engine.evaluate(
          new LargeBranchImpactEngine.Request(def, Map.of("EX", vOld), Map.of("EX", vNew), DESCENDANTS,
              List.of(), null, null, "fp-ex", "scope-1", "corpus-1", null, null, evV110, null, true),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken());
      engine.evaluate(
          new LargeBranchImpactEngine.Request(def, Map.of("EX", vOld), Map.of("EX", vNew), DESCENDANTS,
              List.of(), null, null, "fp-ex", "scope-1", "corpus-1", null, null, evLargeOnt, null, true),
          ImpactLimits.defaults().withAllowLargeOntologies(true), new ImpactLimits.CancellationToken());
    }
    assertTrue(ImpactEvidenceReader.verify(evV110, catalogPath, true).valid());
    assertTrue(ImpactEvidenceReader.verify(evLargeOnt, catalogPath, true).valid());

    // Mixing large-branches and large-branches+large-ontologies in evaluateBatchObservations must be rejected!
    Path obsStream = tmp.resolve("obs.jsonl");
    Files.writeString(obsStream,
        "{\"recordKey\":\"r1\",\"fieldKey\":\"f1\",\"parentContext\":\"[]\",\"ordinal\":0,\"status\":\"coded\",\"code\":\"urn:ex:1\"}\n",
        StandardCharsets.UTF_8);
    assertThrows(ImpactLimits.InvalidInputException.class, () ->
        ImpactEvidenceReader.evaluateBatchObservations(Map.of("f1", evV110, "f2", evLargeOnt), obsStream, catalogPath));

    // Construct an authentic legacy 1.0.0 evidence directory (stripping 1.1.0 fields + updating sqlite meta & digests)
    Path legacyDir = tmp.resolve("ev-legacy-100");
    Files.createDirectories(legacyDir);
    for (String f : List.of("added.jsonl", "removed.jsonl", "evidence.sqlite", "summary.json", "manifest.json")) {
      Files.copy(evV110.resolve(f), legacyDir.resolve(f));
    }
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + legacyDir.resolve("evidence.sqlite"));
         Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE meta SET value = '1.0.0' WHERE key = 'engine_version'");
      st.executeUpdate("DELETE FROM meta WHERE key IN ('mode','allow_large_ontologies','worker_identity_json','effective_limits_json','ordered_inputs_sha256')");
    }
    ObjectNode legacySum = (ObjectNode) ResearchJson.readTreeStrict(legacyDir.resolve("summary.json"));
    legacySum.remove("mode");
    legacySum.remove("largeOntologies");
    Files.writeString(legacyDir.resolve("summary.json"), ResearchJson.toPrettyJson(legacySum), StandardCharsets.UTF_8);

    ObjectNode legacyMan = (ObjectNode) ResearchJson.readTreeStrict(legacyDir.resolve("manifest.json"));
    legacyMan.put("engineVersion", "1.0.0");
    legacyMan.remove("mode");
    legacyMan.remove("worker");
    ((ObjectNode) legacyMan.get("request")).remove("largeOntologies");
    ((ObjectNode) legacyMan.get("request")).remove("probes");
    ((ObjectNode) legacyMan.get("inputs")).remove("orderedSources");
    ((ObjectNode) legacyMan.get("inputs")).remove("orderedInputsSha256");
    ((ObjectNode) legacyMan.get("limits")).remove("allowLargeOntologies");
    ((ObjectNode) legacyMan.get("limits")).remove("maxCycleWarnings");
    ((ObjectNode) legacyMan.get("limits")).remove("effectiveWholeOntologyConceptLimit");
    ((ObjectNode) legacyMan.get("limits")).remove("wholeOntologyPageSize");
    ObjectNode legacyOutputs = (ObjectNode) legacyMan.get("outputs");
    legacyOutputs.put("summary.json", ResearchJson.sha256File(legacyDir.resolve("summary.json")));
    legacyOutputs.put("evidence.sqlite", ResearchJson.sha256File(legacyDir.resolve("evidence.sqlite")));
    Files.writeString(legacyDir.resolve("manifest.json"), ResearchJson.toPrettyJson(legacyMan), StandardCharsets.UTF_8);

    // Record hashes before verification and prove reading leaves them untouched and passes 100%
    String legacyDbShaBefore = ResearchJson.sha256File(legacyDir.resolve("evidence.sqlite"));
    String legacyManShaBefore = ResearchJson.sha256File(legacyDir.resolve("manifest.json"));
    ImpactEvidenceReader.VerificationReport legacyReport = ImpactEvidenceReader.verify(legacyDir, catalogPath, true);
    assertTrue(legacyReport.valid(), () -> "Legacy 1.0.0 errors: " + legacyReport.errors());
    assertEquals("1.0.0", legacyReport.engineVersion());
    try (ImpactEvidenceReader reader = ImpactEvidenceReader.openVerified(legacyDir)) {
      assertEquals("removed", reader.explainTerm("urn:ex:2").get("membership"));
      assertEquals(1L, reader.pageChanges("added", null, 0, 10).get("total"));
    }
    assertEquals(legacyDbShaBefore, ResearchJson.sha256File(legacyDir.resolve("evidence.sqlite")));
    assertEquals(legacyManShaBefore, ResearchJson.sha256File(legacyDir.resolve("manifest.json")));

    // 3. Incompatible schemaVersion / engineVersion / mode mismatch must be rejected explicitly
    ObjectNode badSchema = legacyMan.deepCopy();
    badSchema.put("schemaVersion", 99);
    Path badSchemaDir = tmp.resolve("bad-schema");
    copyEvidenceDir(evV110, badSchemaDir);
    Files.writeString(badSchemaDir.resolve("manifest.json"), ResearchJson.toPrettyJson(badSchema), StandardCharsets.UTF_8);
    ImpactEvidenceReader.VerificationReport badSchemaRep = ImpactEvidenceReader.verify(badSchemaDir, null, false);
    assertFalse(badSchemaRep.valid());
    assertTrue(badSchemaRep.errors().stream().anyMatch(e -> e.contains("Unsupported evidence schemaVersion")));

    Path badEngineDir = tmp.resolve("bad-engine");
    copyEvidenceDir(evV110, badEngineDir);
    ObjectNode badEngine = (ObjectNode) ResearchJson.readTreeStrict(badEngineDir.resolve("manifest.json"));
    badEngine.put("engineVersion", "9.9.9");
    Files.writeString(badEngineDir.resolve("manifest.json"), ResearchJson.toPrettyJson(badEngine), StandardCharsets.UTF_8);
    ImpactEvidenceReader.VerificationReport badEngineRep = ImpactEvidenceReader.verify(badEngineDir, null, false);
    assertFalse(badEngineRep.valid());
    assertTrue(badEngineRep.errors().stream().anyMatch(e -> e.contains("Unsupported engine version")));

    Path badModeDir = tmp.resolve("bad-mode");
    copyEvidenceDir(evV110, badModeDir);
    ObjectNode badMode = (ObjectNode) ResearchJson.readTreeStrict(badModeDir.resolve("manifest.json"));
    badMode.put("mode", "large-branches+large-ontologies");
    Files.writeString(badModeDir.resolve("manifest.json"), ResearchJson.toPrettyJson(badMode), StandardCharsets.UTF_8);
    ImpactEvidenceReader.VerificationReport badModeRep = ImpactEvidenceReader.verify(badModeDir, null, false);
    assertFalse(badModeRep.valid());
    assertTrue(badModeRep.errors().stream().anyMatch(e -> e.contains("mode")));
  }

  @Test
  void largeWholeOntologyOptInMixedUnionCacheReuseAndResourceLimits(@TempDir Path tmp) throws Exception {
    final int conceptCount = 30_000;
    Path bigOld = tmp.resolve("big-old.sqlite");
    Path bigNew = tmp.resolve("big-new.sqlite");
    Path compFile = tmp.resolve("comp.sqlite");

    String vBigOld = writeSyntheticWholeSnapshot(bigOld, conceptCount, false);
    String vBigNew = writeSyntheticWholeSnapshot(bigNew, conceptCount, true);
    String vComp = writeSnapshot(compFile, s -> {
      s.addConcept("urn:w:c000001", "Companion Retainer");
      s.addConcept("urn:w:c000004", "Companion Masked");
      s.addConcept("urn:w:c000005", "Companion Shared Label");
      s.addConcept("urn:comp:only", "Companion Only");
    });

    Path catalogPath = tmp.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerRelease(catalog, "BIG", "Big Synthetic", "https://example.org/BIG", vBigOld, bigOld, "2026-01-01T00:00:00Z", false);
      registerRelease(catalog, "BIG", "Big Synthetic", "https://example.org/BIG", vBigNew, bigNew, "2026-02-01T00:00:00Z", true);
      registerRelease(catalog, "COMP", "Companion", "https://example.org/COMP", vComp, compFile, "2026-01-01T00:00:00Z", true);
    }

    JsonNode singleWhole = ResearchJson.readTreeStrict("""
        {"ontologies":[{"acronym":"BIG"}],"defaultValue":{"termUri":"urn:w:c000000"}}
        """);
    JsonNode mixedWhole = ResearchJson.readTreeStrict("""
        {
          "ontologies":[{"acronym":"BIG"},{"acronym":"COMP"}],
          "branches":[{"acronym":"BIG","uri":"urn:w:c000006"}],
          "actions":[{"action":"delete","termUri":"urn:w:c000004","type":"OntologyClass","source":"BIG"}],
          "defaultValue":{"termUri":"urn:w:c000001"}
        }
        """);

    Map<String, String> before = Map.of("BIG", vBigOld, "COMP", vComp);
    Map<String, String> after = Map.of("BIG", vBigNew, "COMP", vComp);

    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("BIG", "COMP"));
         ImpactWorkDatabase.SharedSourceCache cache = ImpactWorkDatabase.SharedSourceCache.create(tmp.resolve("session-cache.sqlite"), 8192)) {
      LargeBranchImpactEngine engine = new LargeBranchImpactEngine(provider, Set.of("BIG", "COMP"));

      // 1. Without allowLargeOntologies: refused explicitly at 25,000
      var refused = engine.evaluate(
          new LargeBranchImpactEngine.Request(singleWhole, before, after, DESCENDANTS,
              List.of(), null, null, "fp-refused", "scope", "corpus", null, null, null, null, false),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken(), cache);
      assertEquals("unavailable", refused.status());
      assertNull(refused.summary().get("added"));

      // 2. With allowLargeOntologies + low inline limit + companion evidence
      ImpactLimits optInLimits = ImpactLimits.defaults()
          .withAllowLargeOntologies(true)
          .withInlineMemberLimit(500L);

      Path evSingle = tmp.resolve("ev-single");
      Path expSingle = tmp.resolve("exp-single.jsonl");
      var outSingle = engine.evaluate(
          new LargeBranchImpactEngine.Request(singleWhole, before, after, DESCENDANTS,
              List.of("urn:w:c000000", "urn:w:added_0"), null, null, "fp-single", "scope", "corpus",
              null, null, evSingle, expSingle, true),
          optInLimits, new ImpactLimits.CancellationToken(), cache);
      assertEquals("complete", outSingle.status());
      assertEquals("companion", outSingle.inlineMode());
      assertEquals(30_000L, outSingle.summary().get("before"));
      assertEquals(30_000L, outSingle.summary().get("after")); // -2 +2
      assertEquals(2L, outSingle.summary().get("added"));
      assertEquals(2L, outSingle.summary().get("removed"));
      assertEquals(29_998L, outSingle.summary().get("shared"));
      assertEquals(1L, outSingle.summary().get("labelsChanged"));
      assertEquals(1L, outSingle.summary().get("metadataChanged"));
      assertEquals(0L, outSingle.summary().get("pathsChanged"));
      assertTrue(ImpactEvidenceReader.verify(evSingle, catalogPath, true).valid());
      // Companion stub in evaluations.jsonl stays tiny and honest
      assertTrue(Files.size(expSingle) < 32_768L);

      // 3. Second overlapping mixed field reuses cached immutable pair delta and concept counts!
      long hitsBefore = cache.hits();
      Path evMixed = tmp.resolve("ev-mixed");
      Path expMixed = tmp.resolve("exp-mixed.jsonl");
      var outMixed = engine.evaluate(
          new LargeBranchImpactEngine.Request(mixedWhole, before, after, DESCENDANTS,
              List.of("urn:w:c000001", "urn:w:c000004", "urn:w:c000006"), null, null, "fp-mixed", "scope", "corpus",
              null, null, evMixed, expMixed, true),
          optInLimits, new ImpactLimits.CancellationToken(), cache);
      assertEquals("complete", outMixed.status());
      assertEquals("companion", outMixed.inlineMode());
      // BIG(30000) + COMP_only(1) - deleted(c000004) = 30000 before;
      // after: c000000 lost (-1), c000001 retained via COMP (0), added_0 & added_1 (+2) => 30001!
      assertEquals(30_000L, outMixed.summary().get("before"));
      assertEquals(30_001L, outMixed.summary().get("after"));
      assertEquals(2L, outMixed.summary().get("added"));
      assertEquals(1L, outMixed.summary().get("removed"));
      assertEquals(29_999L, outMixed.summary().get("shared"));
      @SuppressWarnings("unchecked")
      Map<String, Object> breakdown = (Map<String, Object>) requireNonNull(outMixed.summary().get("changeBreakdown"));
      assertEquals(1L, breakdown.get("sharedRetainedAlternativeSource"));
      assertEquals(1L, breakdown.get("removedLostFromVocabulary"));
      assertTrue(cache.hits() > hitsBefore, "Expected session cache hits on second overlapping field");

      // Verify zero whole-ontology rows were copied into cache_witness (no repeated full copies!)
      // Only the 13-node branch BIG:c000006 (x2 sides) should be in cache_witness, NOT 30,000 concepts!
      assertTrue(cache.witnessRowCount() < 100L,
          "Whole ontology must not be copied into cache_witness; got " + cache.witnessRowCount());
      // Only the 6 differing IRIs (2 removed + 2 added + 1 relabeled + 1 obsoleted) should be cached in pair delta!
      assertEquals(6L, cache.wholePairDeltaRowCount());

      // Inspect paged changes and explanations on mixed companion evidence
      assertTrue(ImpactEvidenceReader.verify(evMixed, catalogPath, true).valid());
      try (ImpactEvidenceReader reader = ImpactEvidenceReader.openVerified(evMixed)) {
        Map<String, Object> exRetained = reader.explainTerm("urn:w:c000001");
        assertEquals("shared", exRetained.get("membership"));
        assertEquals("retained_via_alternative_source",
            ((Map<?, ?>) requireNonNull(exRetained.get("changeAnalysis"))).get("cause"));

        Map<String, Object> exMasked = reader.explainTerm("urn:w:c000004");
        assertEquals("excluded", exMasked.get("membership"));
        assertEquals("masked_by_action",
            ((Map<?, ?>) requireNonNull(exMasked.get("changeAnalysis"))).get("cause"));

        // Unchanged shared term in 30k whole ontology is still fully explainable without catalog!
        Map<String, Object> exUnchanged = reader.explainTerm("urn:w:c015000");
        assertEquals("shared", exUnchanged.get("membership"));
        assertEquals("retained_unchanged",
            ((Map<?, ?>) requireNonNull(exUnchanged.get("changeAnalysis"))).get("cause"));

        // Paging over added items in binary IRI order
        Map<String, Object> addedPage1 = reader.pageChanges("added", null, 0, 1);
        assertEquals(2L, addedPage1.get("total"));
        assertEquals(Boolean.TRUE, addedPage1.get("hasMore"));
        Map<String, Object> addedPage2 = reader.pageChanges("added", (String) addedPage1.get("nextAfterIri"), 0, 1);
        assertEquals(Boolean.FALSE, addedPage2.get("hasMore"));
      }

      // 4. Witness limit (maxMembers) and temp disk limit (maxTempBytes) enforcement
      var maxMemberHit = engine.evaluate(
          new LargeBranchImpactEngine.Request(singleWhole, before, after, DESCENDANTS,
              List.of(), null, null, "fp-maxm", "scope", "corpus", null, null, null, null, false),
          optInLimits.withMaxMembers(10_000L), new ImpactLimits.CancellationToken());
      assertEquals("unavailable", maxMemberHit.status());
      assertNull(maxMemberHit.summary().get("added"));

      Path diskTarget = tmp.resolve("ev-disk-fail");
      assertThrows(ImpactLimits.ResourceLimitException.class, () -> engine.evaluate(
          new LargeBranchImpactEngine.Request(singleWhole, before, after, DESCENDANTS,
              List.of(), null, null, "fp-disk", "scope", "corpus", null, null, diskTarget, null, true),
          optInLimits.withMaxTempBytes(200_000L), new ImpactLimits.CancellationToken()));
      assertFalse(Files.exists(diskTarget), "Failed temp-disk run must not publish partial evidence");
    }
  }

  @Test
  void utf8BinaryOrderCancellationTimeoutAndTamperedLegacyLargeOntologyRejected(@TempDir Path tmp) throws Exception {
    Path snapOld = tmp.resolve("utf-old.sqlite");
    Path snapNew = tmp.resolve("utf-new.sqlite");
    // Mix ASCII, Latin-1 (2-byte UTF-8), BMP (3-byte UTF-8), and astral (4-byte UTF-8) IRIs
    String astral = "urn:u:\uD83D\uDE00"; // U+1F600 (UTF-8 F0 9F 98 80)
    String bmp = "urn:u:\u2603";          // U+2603  (UTF-8 E2 98 83)
    String latin = "urn:u:\u00e9";        // U+00E9  (UTF-8 C3 A9)
    String asciiZ = "urn:u:z";            // ASCII   (UTF-8 7A)
    String vOld = writeSnapshot(snapOld, s -> {
      s.addConcept(astral, "Astral");
      s.addConcept(bmp, "BMP");
      s.addConcept(latin, "Latin");
      s.addConcept(asciiZ, "Ascii Z");
    });
    String vNew = writeSnapshot(snapNew, s -> {
      s.addConcept(asciiZ, "Ascii Z");
      s.addConcept("urn:u:a", "Ascii A");
      s.addConcept("urn:u:\u00f0", "Latin eth");
      s.addConcept("urn:u:\u2604", "Comet");
    });

    Path catalogPath = tmp.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerRelease(catalog, "UTF", "UTF Ont", "https://example.org/UTF", vOld, snapOld, "2026-01-01T00:00:00Z", false);
      registerRelease(catalog, "UTF", "UTF Ont", "https://example.org/UTF", vNew, snapNew, "2026-02-01T00:00:00Z", true);
    }

    JsonNode def = ResearchJson.readTreeStrict("""
        {"ontologies":[{"acronym":"UTF"}]}
        """);
    Path evDir = tmp.resolve("ev-utf");
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("UTF"))) {
      LargeBranchImpactEngine engine = new LargeBranchImpactEngine(provider, Set.of("UTF"));
      ImpactLimits limits = ImpactLimits.defaults().withAllowLargeOntologies(true).withBatchSize(1);
      var out = engine.evaluate(
          new LargeBranchImpactEngine.Request(def, Map.of("UTF", vOld), Map.of("UTF", vNew), DESCENDANTS,
              List.of(), null, null, "fp-utf", "scope", "corpus", null, null, evDir, null, true),
          limits, new ImpactLimits.CancellationToken());
      assertEquals("complete", out.status());
      assertTrue(ImpactEvidenceReader.verify(evDir, catalogPath, true).valid());

      // Exact unsigned UTF-8 binary order: latin (0xC3) < bmp (0xE2) < astral (0xF0)
      List<String> removedLines = Files.readAllLines(evDir.resolve("removed.jsonl"), StandardCharsets.UTF_8);
      assertEquals(List.of(
          ResearchJson.toCompactJson(latin),
          ResearchJson.toCompactJson(bmp),
          ResearchJson.toCompactJson(astral)
      ), removedLines);

      // Cancelled evaluation must leave existing published evidence untouched and exit with code 4
      String origManifestSha = ResearchJson.sha256File(evDir.resolve("manifest.json"));
      ImpactLimits.CancellationToken cancelled = new ImpactLimits.CancellationToken();
      cancelled.cancel();
      Path cancelTarget = tmp.resolve("ev-cancelled");
      ImpactLimits.CancelledException ce = assertThrows(ImpactLimits.CancelledException.class, () -> engine.evaluate(
          new LargeBranchImpactEngine.Request(def, Map.of("UTF", vOld), Map.of("UTF", vNew), DESCENDANTS,
              List.of(), null, null, "fp-cancel", "scope", "corpus", null, null, cancelTarget, null, true),
          limits, cancelled));
      assertEquals(4, ce.exitCode());
      assertFalse(Files.exists(cancelTarget));
      assertEquals(origManifestSha, ResearchJson.sha256File(evDir.resolve("manifest.json")));

      // Verify a non-opt-in evidence directory tampered to contain a >25,000 complete whole ontology is rejected
      Path nonOptInDir = tmp.resolve("ev-non-opt-in");
      engine.evaluate(
          new LargeBranchImpactEngine.Request(def, Map.of("UTF", vOld), Map.of("UTF", vNew), DESCENDANTS,
              List.of(), null, null, "fp-nonopt", "scope", "corpus", null, null, nonOptInDir, null, true),
          ImpactLimits.defaults(), new ImpactLimits.CancellationToken());
      try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + nonOptInDir.resolve("evidence.sqlite"));
           Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE source_spec SET member_count = 30000 WHERE kind = 'ontologies'");
      }
      ObjectNode man = (ObjectNode) ResearchJson.readTreeStrict(nonOptInDir.resolve("manifest.json"));
      ((ObjectNode) man.get("outputs")).put("evidence.sqlite",
          ResearchJson.sha256File(nonOptInDir.resolve("evidence.sqlite")));
      Files.writeString(nonOptInDir.resolve("manifest.json"), ResearchJson.toPrettyJson(man), StandardCharsets.UTF_8);
      ImpactEvidenceReader.VerificationReport tamperedWhole = ImpactEvidenceReader.verify(nonOptInDir, null, false);
      assertFalse(tamperedWhole.valid());
      assertTrue(tamperedWhole.errors().stream().anyMatch(e -> e.contains("non-opt-in limit")));
    }
  }

  private static void copyEvidenceDir(Path src, Path dst) throws Exception {
    Files.createDirectories(dst);
    List<String> files = new ArrayList<>();
    try (var s = Files.list(src)) {
      s.filter(Files::isRegularFile).forEach(p -> files.add(p.getFileName().toString()));
    }
    for (String name : files) {
      Files.copy(src.resolve(name), dst.resolve(name));
    }
  }
}
