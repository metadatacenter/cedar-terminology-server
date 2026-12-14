package org.metadatacenter.terms.research;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.terms.research.ConstraintEvaluator.RootPolicy.DESCENDANTS;
import static org.metadatacenter.terms.research.ConstraintEvaluator.RootPolicy.INCLUSIVE;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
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
 * Unit and integration tests for {@link CompanionIndexExporter}: exact parity with
 * {@link ConstraintEvaluator}, verified empty vs partial/unavailable sides, legacy 1.0.0
 * compatibility, tamper/swap/symlink rejection, disk-limit/cancellation rollback, and special paths.
 */
class CompanionIndexExporterTest {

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
      CatalogStore catalog,
      String acronym,
      String name,
      String iri,
      String versionId,
      Path snapshotFile,
      String releasedAt,
      boolean latest
  ) throws Exception {
    catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, name, iri, "OWL"));
    catalog.setOntologyIri(acronym, iri, iri);
    String fileHash = ResearchJson.sha256File(snapshotFile);
    String relPath = catalog.baseDir().map(b -> b.relativize(snapshotFile).toString()).orElse(snapshotFile.toString());
    catalog.addSnapshot(
        new CatalogStore.SnapshotInfo(
            versionId, acronym, "1.0", releasedAt, "2026-01-01T00:00:00Z",
            "OWL", "complete", null, null, relPath, fileHash, "open"
        ),
        new CatalogStore.SnapshotProvenance("bioportal", 1, "2026-01-01")
    );
    if (latest) {
      catalog.setTag(acronym, CatalogStore.TAG_LATEST, versionId);
    }
  }

  private static Path initTargetStagingDb(Path dbPath) throws Exception {
    Files.createDirectories(dbPath.getParent());
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
         Statement st = conn.createStatement()) {
      st.executeUpdate("""
          CREATE TABLE run_meta (
              id INTEGER PRIMARY KEY CHECK (id = 1),
              schema_version INTEGER NOT NULL,
              run_id TEXT NOT NULL,
              field_count INTEGER NOT NULL,
              evaluation_count INTEGER NOT NULL,
              manifest_json TEXT NOT NULL
          )""");
      st.executeUpdate("""
          CREATE TABLE evaluations (
              fingerprint TEXT PRIMARY KEY,
              difference_status TEXT NOT NULL,
              changes_json TEXT NOT NULL
          ) WITHOUT ROWID""");
      st.executeUpdate("""
          CREATE TABLE evaluation_sides (
              fingerprint TEXT NOT NULL REFERENCES evaluations(fingerprint),
              side TEXT NOT NULL CHECK (side IN ('before', 'after')),
              status TEXT NOT NULL CHECK (status IN ('complete', 'partial', 'unavailable')),
              member_count INTEGER NOT NULL,
              metadata_json TEXT NOT NULL,
              PRIMARY KEY (fingerprint, side)
          ) WITHOUT ROWID""");
      st.executeUpdate("""
          CREATE TABLE fields (
              row_order INTEGER PRIMARY KEY,
              field_id INTEGER NOT NULL UNIQUE,
              artifact_key TEXT NOT NULL,
              change TEXT NOT NULL CHECK (
                  change IN ('membership', 'metadataOrPath', 'unchanged', 'pinned', 'unresolved')
              ),
              fingerprint TEXT NOT NULL REFERENCES evaluations(fingerprint),
              row_json TEXT NOT NULL
          )""");
      st.executeUpdate("""
          CREATE TABLE member_evidence (
              fingerprint TEXT NOT NULL,
              side TEXT NOT NULL CHECK (side IN ('before', 'after')),
              iri TEXT NOT NULL,
              evidence_json TEXT NOT NULL,
              PRIMARY KEY (fingerprint, side, iri),
              FOREIGN KEY (fingerprint, side) REFERENCES evaluation_sides(fingerprint, side)
          ) WITHOUT ROWID""");
    }
    return dbPath;
  }

  private static CompanionIndexExporter.ExportRequest requestFromEvidence(
      Path evidenceDir,
      String fingerprint,
      String corpus,
      String scope,
      String policy,
      String mode,
      boolean largeOntologies,
      Map<String, String> before,
      Map<String, String> after,
      @Nullable String upgradePinsFor,
      @Nullable String catalogSha,
      @Nullable List<CompanionIndexExporter.ExpectedSnapshot> snapshots
  ) throws Exception {
    Path added = evidenceDir.resolve("added.jsonl");
    Path removed = evidenceDir.resolve("removed.jsonl");
    return new CompanionIndexExporter.ExportRequest(
        evidenceDir.toString(),
        fingerprint,
        ResearchJson.sha256File(evidenceDir.resolve("manifest.json")),
        ResearchJson.sha256File(evidenceDir.resolve("summary.json")),
        ResearchJson.sha256File(evidenceDir.resolve("evidence.sqlite")),
        Files.isRegularFile(added) ? ResearchJson.sha256File(added) : null,
        Files.isRegularFile(removed) ? ResearchJson.sha256File(removed) : null,
        corpus,
        scope,
        policy,
        mode,
        largeOntologies,
        before,
        after,
        upgradePinsFor,
        catalogSha,
        snapshots,
        Boolean.TRUE,
        60_000L
    );
  }

  private static Map<String, String> readMembers(Path dbPath, String fp, String side) throws Exception {
    Map<String, String> out = new LinkedHashMap<>();
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
         PreparedStatement ps = conn.prepareStatement(
             "SELECT iri, evidence_json FROM member_evidence WHERE fingerprint = ? AND side = ? ORDER BY iri COLLATE BINARY ASC")) {
      ps.setString(1, fp);
      ps.setString(2, side);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.put(rs.getString(1), rs.getString(2));
        }
      }
    }
    return out;
  }

  @Test
  void forcedCompanionExportMatchesConstraintEvaluatorAcrossPoliciesEmptyAndPartialSides(@TempDir Path tmp)
      throws Exception {
    Path ontAOld = tmp.resolve("a-old.sqlite");
    Path ontANew = tmp.resolve("a-new.sqlite");
    Path ontB = tmp.resolve("b-v1.sqlite");
    Path vsFile = tmp.resolve("vs-v1.sqlite");
    Path emptyFile = tmp.resolve("empty-v1.sqlite");

    String vAOld = writeSnapshot(ontAOld, s -> {
      s.addConcept("urn:a:lost", "A Lost");
      s.addConcept("urn:a:retained", "A Retained");
      s.addConcept("urn:a:label", "Old Label");
      s.addConcept("urn:a:obs", "Active Term", false, null);
      s.addConcept("urn:a:masked", "Masked Term");
      s.addConcept("urn:a:root", "A Root");
      s.addConcept("urn:a:child", "A Child");
      s.addConcept("urn:a:grand", "A Grandchild");
      s.addEdge("urn:a:child", "urn:a:root", "rdfs:subClassOf");
      s.addEdge("urn:a:grand", "urn:a:child", "rdfs:subClassOf");
      s.addConcept("urn:a:leaf_only", "Leaf Without Children");
    });
    String vANew = writeSnapshot(ontANew, s -> {
      s.addConcept("urn:a:label", "New Label");
      s.addConcept("urn:a:obs", "Obsolete Term", true, "urn:a:added");
      s.addConcept("urn:a:masked", "Masked Term");
      s.addConcept("urn:a:root", "A Root");
      s.addConcept("urn:a:child", "A Child");
      s.addConcept("urn:a:grand", "A Grandchild");
      s.addConcept("urn:a:added", "A Added");
      s.addEdge("urn:a:child", "urn:a:root", "rdfs:subClassOf");
      s.addEdge("urn:a:grand", "urn:a:root", "rdfs:subClassOf"); // path changed!
      s.addConcept("urn:a:leaf_only", "Leaf Without Children");
      s.addConcept("urn:a:new_child", "New Child Under Leaf");
      s.addEdge("urn:a:new_child", "urn:a:leaf_only", "rdfs:subClassOf");
    });
    String vB = writeSnapshot(ontB, s -> {
      s.addConcept("urn:a:retained", "B Retaining Copy");
      s.addConcept("urn:a:masked", "B Masked Copy");
      s.addConcept("urn:b:root", "B Root");
      s.addConcept("urn:b:leaf", "B Leaf");
      s.addConcept("urn:b:scalar", "B Scalar");
      s.addConcept("urn:b:moved", "B Moved");
      s.addEdge("urn:b:leaf", "urn:b:root", "rdfs:subClassOf");
    });
    String vVs = writeSnapshot(vsFile, s -> {
      s.addConcept("urn:vs:root", "VS Root");
      s.addConcept("urn:vs:m1", "VS M1");
      s.addEdge("urn:vs:m1", "urn:vs:root", "skos:broader");
    });
    String vEmpty = writeSnapshot(emptyFile, s -> {});

    Path catalogPath = tmp.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerRelease(catalog, "ONTA", "Ont A", "https://example.org/ONTA", vAOld, ontAOld, "2026-01-01T00:00:00Z", false);
      registerRelease(catalog, "ONTA", "Ont A", "https://example.org/ONTA", vANew, ontANew, "2026-02-01T00:00:00Z", true);
      registerRelease(catalog, "ONTB", "Ont B", "https://example.org/ONTB", vB, ontB, "2026-01-01T00:00:00Z", true);
      registerRelease(catalog, "VSC", "VS Col", "https://example.org/VSC", vVs, vsFile, "2026-01-01T00:00:00Z", true);
      catalog.setOntologyKind("VSC", CatalogStore.KIND_VALUE_SET_COLLECTION);
      registerRelease(catalog, "EMPTY", "Empty Ont", "https://example.org/EMPTY", vEmpty, emptyFile, "2026-01-01T00:00:00Z", true);
    }
    String catalogSha = ResearchJson.sha256File(catalogPath);
    List<CompanionIndexExporter.ExpectedSnapshot> expectedSnaps = List.of(
        new CompanionIndexExporter.ExpectedSnapshot("ONTA", vAOld, ResearchJson.sha256File(ontAOld), ResearchJson.sha256File(ontAOld)),
        new CompanionIndexExporter.ExpectedSnapshot("ONTA", vANew, ResearchJson.sha256File(ontANew), ResearchJson.sha256File(ontANew)),
        new CompanionIndexExporter.ExpectedSnapshot("ONTB", vB, ResearchJson.sha256File(ontB), ResearchJson.sha256File(ontB)),
        new CompanionIndexExporter.ExpectedSnapshot("VSC", vVs, ResearchJson.sha256File(vsFile), ResearchJson.sha256File(vsFile)),
        new CompanionIndexExporter.ExpectedSnapshot("EMPTY", vEmpty, ResearchJson.sha256File(emptyFile), ResearchJson.sha256File(emptyFile))
    );

    Map<String, String> before = Map.of("ONTA", vAOld, "ONTB", vB, "VSC", vVs, "EMPTY", vEmpty);
    Map<String, String> after = Map.of("ONTA", vANew, "ONTB", vB, "VSC", vVs, "EMPTY", vEmpty);
    Set<String> allowed = Set.of("ONTA", "ONTB", "VSC", "EMPTY");
    List<List<String>> inlineObs = List.of(
        List.of("urn:a:lost"),
        List.of("urn:a:retained", "urn:a:child"),
        List.of("urn:unknown:missing_code")
    );

    JsonNode mixedDef = ResearchJson.readTreeStrict("""
        {
          "ontologies": [{"acronym": "ONTA"}, {"acronym": "ONTB"}],
          "branches": [{"acronym": "ONTA", "uri": "urn:a:root"}, {"acronym": "ONTB", "uri": "urn:b:root"}],
          "valueSets": [{"vsCollection": "VSC", "uri": "urn:vs:root"}],
          "classes": [{"source": "ONTB", "uri": "urn:b:scalar"}],
          "actions": [
            {"action": "delete", "termUri": "urn:a:masked", "source": "ONTA"},
            {"action": "move", "termUri": "urn:b:moved", "source": "ONTB", "to": 0}
          ],
          "defaultValue": {"termUri": "urn:a:retained"}
        }
        """);
    // Verified empty before-side under DESCENDANTS (leaf_only has 0 children before, 1 child after)
    JsonNode emptyBeforeDef = ResearchJson.readTreeStrict("""
        {"branches": [{"acronym": "ONTA", "uri": "urn:a:leaf_only"}]}
        """);
    // Partial side: ONTA branch succeeds, MISSING_ONT fails -> before/after partial, diff unavailable!
    JsonNode partialDef = ResearchJson.readTreeStrict("""
        {
          "branches": [
            {"acronym": "ONTA", "uri": "urn:a:root"},
            {"acronym": "NO_SUCH", "uri": "urn:none:root"}
          ]
        }
        """);

    for (ConstraintEvaluator.RootPolicy policy : List.of(DESCENDANTS, INCLUSIVE)) {
      Path targetDb = initTargetStagingDb(tmp.resolve("dir with #1 ?q %20/stage-" + policy.name() + ".sqlite"));
      Map<String, ConstraintEvaluator.Expansion> refBeforeByFp = new LinkedHashMap<>();
      Map<String, ConstraintEvaluator.Expansion> refAfterByFp = new LinkedHashMap<>();
      Map<String, ConstraintEvaluator.Difference> refDiffByFp = new LinkedHashMap<>();
      try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
           CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, allowed);
           CompanionIndexExporter exporter = CompanionIndexExporter.open(
               targetDb, 128L * 1024L * 1024L, 4096, 60_000L, new ImpactLimits.CancellationToken())) {
        ConstraintEvaluator reference = new ConstraintEvaluator(provider, 25_000);
        LargeBranchImpactEngine large = new LargeBranchImpactEngine(provider, allowed);
        ImpactLimits limits = ImpactLimits.defaults().withAllowLargeOntologies(true).withInlineMemberLimit(0L);

        int idx = 0;
        for (JsonNode def : List.of(mixedDef, emptyBeforeDef, partialDef)) {
          String fp = String.format("%064x", ++idx);
          List<String> probes = def.has("defaultValue") ? List.of(def.path("defaultValue").path("termUri").asText()) : List.of();
          List<List<String>> obs = (idx == 1) ? inlineObs : null;

          Path evDir = tmp.resolve("ev-" + policy.name() + "-" + idx);
          Path exportJsonl = tmp.resolve("exp-" + policy.name() + "-" + idx + ".jsonl");
          large.evaluate(
              new LargeBranchImpactEngine.Request(
                  def, before, after, policy, probes, obs, null,
                  fp, "scope-test", "corpus-test", null, null, evDir, exportJsonl, true
              ),
              limits,
              new ImpactLimits.CancellationToken()
          );

          String evSqliteBeforeSha = ResearchJson.sha256File(evDir.resolve("evidence.sqlite"));
          CompanionIndexExporter.ExportRequest req = requestFromEvidence(
              evDir, fp, "corpus-test", "scope-test", policy.name(),
              "large-branches+large-ontologies", true, before, after, null, catalogSha, expectedSnaps
          );
          CompanionIndexExporter.ExportResult res = exporter.exportDefinition(req);
          // Source evidence.sqlite must remain untouched
          assertEquals(evSqliteBeforeSha, ResearchJson.sha256File(evDir.resolve("evidence.sqlite")));

          // Compare directly against ConstraintEvaluator reference!
          ConstraintEvaluator.Expansion refBefore = reference.evaluate(def, before, policy, probes, obs);
          ConstraintEvaluator.Expansion refAfter = reference.evaluate(def, after, policy, probes, obs);
          ConstraintEvaluator.Difference refDiff = ConstraintEvaluator.compare(refBefore, refAfter);
          refBeforeByFp.put(fp, refBefore);
          refAfterByFp.put(fp, refAfter);
          refDiffByFp.put(fp, refDiff);

          assertEquals(refBefore.status(), res.beforeStatus());
          assertEquals(refAfter.status(), res.afterStatus());
          assertEquals(refBefore.members().size(), res.beforeMemberCount());
          assertEquals(refAfter.members().size(), res.afterMemberCount());
        }
      }

      // Verify SQLite rows in targetDb after exporter closes and releases EXCLUSIVE lock
      try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + targetDb)) {
        for (String fp : refDiffByFp.keySet()) {
          ConstraintEvaluator.Expansion refBefore = requireNonNull(refBeforeByFp.get(fp));
          ConstraintEvaluator.Expansion refAfter = requireNonNull(refAfterByFp.get(fp));
          ConstraintEvaluator.Difference refDiff = requireNonNull(refDiffByFp.get(fp));

          try (PreparedStatement ps = conn.prepareStatement(
              "SELECT difference_status, changes_json FROM evaluations WHERE fingerprint = ?")) {
            ps.setString(1, fp);
            try (ResultSet rs = ps.executeQuery()) {
              assertTrue(rs.next());
              assertEquals(refDiff.status(), rs.getString(1));
              JsonNode chg = ResearchJson.readTreeStrict(rs.getString(2));
              if ("complete".equals(refDiff.status())) {
                assertEquals(requireNonNull(refDiff.added()).size(), chg.get("added").asInt());
                assertEquals(requireNonNull(refDiff.removed()).size(), chg.get("removed").asInt());
                assertEquals(requireNonNull(refDiff.shared()).size(), chg.get("shared").asInt());
                assertEquals(requireNonNull(refDiff.labelsChanged()).size(), chg.get("labelsChanged").asInt());
                assertEquals(requireNonNull(refDiff.metadataChanged()).size(), chg.get("metadataChanged").asInt());
                assertEquals(requireNonNull(refDiff.pathsChanged()).size(), chg.get("pathsChanged").asInt());
              } else {
                for (String k : List.of("added", "removed", "shared", "labelsChanged", "metadataChanged", "pathsChanged")) {
                  assertTrue(chg.get(k).isNull(), "Incomplete comparison must keep " + k + " null");
                }
              }
            }
          }

          // Check both sides' metadata and member_evidence exact parity!
          for (String side : List.of("before", "after")) {
            ConstraintEvaluator.Expansion refSide = "before".equals(side) ? refBefore : refAfter;
            try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status, member_count, metadata_json FROM evaluation_sides WHERE fingerprint = ? AND side = ?")) {
              ps.setString(1, fp);
              ps.setString(2, side);
              try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(refSide.status(), rs.getString(1));
                assertEquals(refSide.members().size(), rs.getLong(2));
                JsonNode meta = ResearchJson.readTreeStrict(rs.getString(3));
                assertEquals(
                    ResearchJson.toCanonicalJson(refSide.sources()),
                    ResearchJson.toCanonicalJson(meta.get("sources"))
                );
                assertEquals(
                    ResearchJson.toCanonicalJson(refSide.diagnostics()),
                    ResearchJson.toCanonicalJson(meta.get("diagnostics"))
                );
                assertEquals(
                    ResearchJson.toCanonicalJson(refSide.checks()),
                    ResearchJson.toCanonicalJson(meta.get("checks"))
                );
                if (refSide.coverage() == null) {
                  assertTrue(meta.get("coverage").isNull());
                } else {
                  assertEquals(
                      ResearchJson.toCanonicalJson(requireNonNull(refSide.coverage())),
                      ResearchJson.toCanonicalJson(meta.get("coverage"))
                  );
                }
                assertTrue(meta.path("companionEvidence").path("imported").asBoolean(false));
              }
            }

            Map<String, String> actualMembers = readMembers(targetDb, fp, side);
            List<String> expectedIris = new ArrayList<>(refSide.members().keySet());
            expectedIris.sort(ResearchJson.UTF8_UNSIGNED_ORDER);
            assertEquals(expectedIris, new ArrayList<>(actualMembers.keySet()));
            for (String iri : expectedIris) {
              assertEquals(
                  ResearchJson.toCanonicalJson(requireNonNull(refSide.members().get(iri))),
                  ResearchJson.toCanonicalJson(ResearchJson.readTreeStrict(requireNonNull(actualMembers.get(iri)))),
                  "Evidence mismatch for " + iri + " on side " + side + " policy " + policy
              );
            }
          }
        }

        // Verify verified-empty before side under DESCENDANTS explicitly
        if (policy == DESCENDANTS) {
          String emptyFp = String.format("%064x", 2);
          try (PreparedStatement ps = conn.prepareStatement(
              "SELECT status, member_count FROM evaluation_sides WHERE fingerprint = ? AND side = 'before'")) {
            ps.setString(1, emptyFp);
            try (ResultSet rs = ps.executeQuery()) {
              assertTrue(rs.next());
              assertEquals("complete", rs.getString(1));
              assertEquals(0L, rs.getLong(2));
            }
          }
        }
      }
    }
  }

  @Test
  void rejectsTamperingSwapsSymlinksDiskLimitAndCancellationWithCleanRollback(@TempDir Path tmp) throws Exception {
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
    String catalogSha = ResearchJson.sha256File(catalogPath);
    List<CompanionIndexExporter.ExpectedSnapshot> snaps = List.of(
        new CompanionIndexExporter.ExpectedSnapshot("EX", vOld, ResearchJson.sha256File(snapOld), ResearchJson.sha256File(snapOld)),
        new CompanionIndexExporter.ExpectedSnapshot("EX", vNew, ResearchJson.sha256File(snapNew), ResearchJson.sha256File(snapNew))
    );
    Map<String, String> before = Map.of("EX", vOld);
    Map<String, String> after = Map.of("EX", vNew);
    String fp = "a".repeat(64);
    Path evDir = tmp.resolve("ev-valid");
    JsonNode def = ResearchJson.readTreeStrict("{\"ontologies\":[{\"acronym\":\"EX\"}]}");
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("EX"))) {
      LargeBranchImpactEngine engine = new LargeBranchImpactEngine(provider, Set.of("EX"));
      engine.evaluate(
          new LargeBranchImpactEngine.Request(
              def, before, after, DESCENDANTS, List.of(), null, null,
              fp, "scope-1", "corpus-1", null, null, evDir, null, true
          ),
          ImpactLimits.defaults().withAllowLargeOntologies(true).withInlineMemberLimit(0L),
          new ImpactLimits.CancellationToken()
      );
    }

    CompanionIndexExporter.ExportRequest validReq = requestFromEvidence(
        evDir, fp, "corpus-1", "scope-1", "DESCENDANTS",
        "large-branches+large-ontologies", true, before, after, null, catalogSha, snaps
    );

    // 1. Wrong fingerprint, corpus, scope, policy, mode, before/after, checksum, snapshot -> rejected!
    Path dbReject = initTargetStagingDb(tmp.resolve("reject.sqlite"));
    try (CompanionIndexExporter exporter = CompanionIndexExporter.open(
        dbReject, 64L * 1024L * 1024L, 2048, 60_000L, new ImpactLimits.CancellationToken())) {
      assertThrows(ImpactLimits.ImpactException.class, () -> exporter.exportDefinition(
          new CompanionIndexExporter.ExportRequest(
              validReq.evidenceDir(), "b".repeat(64),
              validReq.expectedManifestSha256(), validReq.expectedSummarySha256(), validReq.expectedEvidenceSha256(),
              validReq.expectedAddedSha256(), validReq.expectedRemovedSha256(),
              validReq.expectedCorpus(), validReq.expectedScope(), validReq.expectedPolicy(),
              validReq.expectedMode(), validReq.expectedLargeOntologies(),
              validReq.expectedBefore(), validReq.expectedAfter(), null, catalogSha, snaps, true, 60_000L
          )));
      assertThrows(ImpactLimits.ImpactException.class, () -> exporter.exportDefinition(
          new CompanionIndexExporter.ExportRequest(
              validReq.evidenceDir(), fp,
              "0".repeat(64), validReq.expectedSummarySha256(), validReq.expectedEvidenceSha256(),
              validReq.expectedAddedSha256(), validReq.expectedRemovedSha256(),
              validReq.expectedCorpus(), validReq.expectedScope(), validReq.expectedPolicy(),
              validReq.expectedMode(), validReq.expectedLargeOntologies(),
              validReq.expectedBefore(), validReq.expectedAfter(), null, catalogSha, snaps, true, 60_000L
          )));
      assertThrows(ImpactLimits.ImpactException.class, () -> exporter.exportDefinition(
          new CompanionIndexExporter.ExportRequest(
              validReq.evidenceDir(), fp,
              validReq.expectedManifestSha256(), validReq.expectedSummarySha256(), validReq.expectedEvidenceSha256(),
              validReq.expectedAddedSha256(), validReq.expectedRemovedSha256(),
              "other-corpus", validReq.expectedScope(), validReq.expectedPolicy(),
              validReq.expectedMode(), validReq.expectedLargeOntologies(),
              validReq.expectedBefore(), validReq.expectedAfter(), null, catalogSha, snaps, true, 60_000L
          )));
      assertThrows(ImpactLimits.ImpactException.class, () -> exporter.exportDefinition(
          new CompanionIndexExporter.ExportRequest(
              validReq.evidenceDir(), fp,
              validReq.expectedManifestSha256(), validReq.expectedSummarySha256(), validReq.expectedEvidenceSha256(),
              validReq.expectedAddedSha256(), validReq.expectedRemovedSha256(),
              validReq.expectedCorpus(), validReq.expectedScope(), "INCLUSIVE",
              validReq.expectedMode(), validReq.expectedLargeOntologies(),
              validReq.expectedBefore(), validReq.expectedAfter(), null, catalogSha, snaps, true, 60_000L
          )));
      assertThrows(ImpactLimits.ImpactException.class, () -> exporter.exportDefinition(
          new CompanionIndexExporter.ExportRequest(
              validReq.evidenceDir(), fp,
              validReq.expectedManifestSha256(), validReq.expectedSummarySha256(), validReq.expectedEvidenceSha256(),
              validReq.expectedAddedSha256(), validReq.expectedRemovedSha256(),
              validReq.expectedCorpus(), validReq.expectedScope(), validReq.expectedPolicy(),
              "large-branches", false,
              validReq.expectedBefore(), validReq.expectedAfter(), null, catalogSha, snaps, true, 60_000L
          )));

      // Symlinked evidence directory rejected
      Path linkedEv = tmp.resolve("ev-symlink");
      Files.createSymbolicLink(linkedEv, evDir);
      assertThrows(ImpactLimits.InvalidInputException.class, () -> exporter.exportDefinition(
          new CompanionIndexExporter.ExportRequest(
              linkedEv.toString(), fp,
              validReq.expectedManifestSha256(), validReq.expectedSummarySha256(), validReq.expectedEvidenceSha256(),
              validReq.expectedAddedSha256(), validReq.expectedRemovedSha256(),
              validReq.expectedCorpus(), validReq.expectedScope(), validReq.expectedPolicy(),
              validReq.expectedMode(), validReq.expectedLargeOntologies(),
              validReq.expectedBefore(), validReq.expectedAfter(), null, catalogSha, snaps, true, 60_000L
          )));

      // Tampered orderedInputsSha256 (even with recomputed manifest digest!) rejected
      Path tamperOrdered = tmp.resolve("ev-tamper-ordered");
      Files.createDirectories(tamperOrdered);
      for (String f : List.of("added.jsonl", "removed.jsonl", "evidence.sqlite", "summary.json", "manifest.json")) {
        Files.copy(evDir.resolve(f), tamperOrdered.resolve(f));
      }
      ObjectNode badMan = (ObjectNode) ResearchJson.readTreeStrict(tamperOrdered.resolve("manifest.json"));
      ((ObjectNode) badMan.get("inputs")).put("orderedInputsSha256", "f".repeat(64));
      Files.writeString(tamperOrdered.resolve("manifest.json"), ResearchJson.toPrettyJson(badMan), StandardCharsets.UTF_8);
      try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tamperOrdered.resolve("evidence.sqlite"));
           PreparedStatement ps = c.prepareStatement("UPDATE meta SET value = ? WHERE key = 'ordered_inputs_sha256'")) {
        ps.setString(1, "f".repeat(64));
        ps.executeUpdate();
      }
      ((ObjectNode) badMan.get("outputs")).put("evidence.sqlite", ResearchJson.sha256File(tamperOrdered.resolve("evidence.sqlite")));
      Files.writeString(tamperOrdered.resolve("manifest.json"), ResearchJson.toPrettyJson(badMan), StandardCharsets.UTF_8);
      CompanionIndexExporter.ExportRequest badOrderedReq = requestFromEvidence(
          tamperOrdered, fp, "corpus-1", "scope-1", "DESCENDANTS",
          "large-branches+large-ontologies", true, before, after, null, catalogSha, snaps
      );
      assertThrows(ImpactLimits.OperationalFailureException.class, () -> exporter.exportDefinition(badOrderedReq));
    }
    // Verify zero partial rows leaked into dbReject!
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbReject);
         Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM evaluations")) {
      assertTrue(rs.next());
      assertEquals(0L, rs.getLong(1));
    }

    // 2. Cancellation token triggers clean rollback
    Path dbCancel = initTargetStagingDb(tmp.resolve("cancel.sqlite"));
    ImpactLimits.CancellationToken cancel = new ImpactLimits.CancellationToken();
    cancel.cancel();
    try (CompanionIndexExporter exporter = CompanionIndexExporter.open(
        dbCancel, 64L * 1024L * 1024L, 2048, 60_000L, cancel)) {
      assertThrows(ImpactLimits.CancelledException.class, () -> exporter.exportDefinition(validReq));
    }

    // 3. Disk budget enforcement (tiny maxTempBytes) rolls back cleanly
    Path dbDisk = initTargetStagingDb(tmp.resolve("disk.sqlite"));
    long initialSize = Files.size(dbDisk);
    try (CompanionIndexExporter exporter = CompanionIndexExporter.open(
        dbDisk, Math.max(65_536L, initialSize - 1L), 2048, 60_000L, new ImpactLimits.CancellationToken())) {
      if (initialSize > 65_536L) {
        assertThrows(ImpactLimits.ResourceLimitException.class, () -> exporter.exportDefinition(validReq));
      }
    }
    // Force a DB larger than 65,536 bytes by padding a row in a test DB or enforcing tight budget
    Path dbDiskTight = initTargetStagingDb(tmp.resolve("disk-tight.sqlite"));
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbDiskTight);
         PreparedStatement ps = c.prepareStatement(
             "INSERT INTO evaluations(fingerprint, difference_status, changes_json) VALUES (?, 'complete', ?)")) {
      ps.setString(1, "z".repeat(64));
      ps.setString(2, "{\"pad\":\"" + "x".repeat(70_000) + "\"}");
      ps.executeUpdate();
    }
    try (CompanionIndexExporter exporter = CompanionIndexExporter.open(
        dbDiskTight, 65_536L, 2048, 60_000L, new ImpactLimits.CancellationToken())) {
      assertThrows(ImpactLimits.ResourceLimitException.class, () -> exporter.exportDefinition(validReq));
    }
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbDiskTight);
         PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM evaluations WHERE fingerprint = ?")) {
      ps.setString(1, fp);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        assertEquals(0L, rs.getLong(1));
      }
    }
  }

  @Test
  void supportsLegacyV100CompanionEvidence(@TempDir Path tmp) throws Exception {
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
    String catalogSha = ResearchJson.sha256File(catalogPath);
    Map<String, String> before = Map.of("EX", vOld);
    Map<String, String> after = Map.of("EX", vNew);
    String fp = "c".repeat(64);
    Path ev110 = tmp.resolve("ev-110");
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("EX"))) {
      LargeBranchImpactEngine engine = new LargeBranchImpactEngine(provider, Set.of("EX"));
      engine.evaluate(
          new LargeBranchImpactEngine.Request(
              ResearchJson.readTreeStrict("{\"ontologies\":[{\"acronym\":\"EX\"}]}"),
              before, after, DESCENDANTS, List.of(), null, null,
              fp, "scope-legacy", "corpus-legacy", null, null, ev110, null, true
          ),
          ImpactLimits.defaults().withInlineMemberLimit(0L),
          new ImpactLimits.CancellationToken()
      );
    }

    // Craft faithful legacy 1.0.0 companion directory
    Path legacyDir = tmp.resolve("ev-legacy-100");
    Files.createDirectories(legacyDir);
    for (String f : List.of("added.jsonl", "removed.jsonl", "evidence.sqlite", "summary.json", "manifest.json")) {
      Files.copy(ev110.resolve(f), legacyDir.resolve(f));
    }
    ObjectNode legacySum = (ObjectNode) ResearchJson.readTreeStrict(legacyDir.resolve("summary.json"));
    legacySum.remove("mode");
    legacySum.remove("largeOntologies");
    Files.writeString(legacyDir.resolve("summary.json"), ResearchJson.toPrettyJson(legacySum), StandardCharsets.UTF_8);

    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + legacyDir.resolve("evidence.sqlite"));
         Statement st = conn.createStatement();
         PreparedStatement updSum = conn.prepareStatement("UPDATE meta SET value = ? WHERE key = 'summary_json'")) {
      st.executeUpdate("UPDATE meta SET value = '1.0.0' WHERE key = 'engine_version'");
      st.executeUpdate("DELETE FROM meta WHERE key IN ('mode','allow_large_ontologies','worker_identity_json','effective_limits_json','ordered_inputs_sha256')");
      updSum.setString(1, ResearchJson.toCanonicalJson(legacySum));
      updSum.executeUpdate();
    }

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
    ObjectNode outputs = (ObjectNode) legacyMan.get("outputs");
    outputs.put("summary.json", ResearchJson.sha256File(legacyDir.resolve("summary.json")));
    outputs.put("evidence.sqlite", ResearchJson.sha256File(legacyDir.resolve("evidence.sqlite")));
    Files.writeString(legacyDir.resolve("manifest.json"), ResearchJson.toPrettyJson(legacyMan), StandardCharsets.UTF_8);

    Path targetDb = initTargetStagingDb(tmp.resolve("legacy-target.sqlite"));
    try (CompanionIndexExporter exporter = CompanionIndexExporter.open(
        targetDb, 64L * 1024L * 1024L, 2048, 60_000L, new ImpactLimits.CancellationToken())) {
      CompanionIndexExporter.ExportRequest req = requestFromEvidence(
          legacyDir, fp, "corpus-legacy", "scope-legacy", "DESCENDANTS",
          "large-branches", false, before, after, null, catalogSha, null
      );
      CompanionIndexExporter.ExportResult res = exporter.exportDefinition(req);
      assertEquals("1.0.0", res.engineVersion());
      assertEquals("large-branches", res.mode());
      assertNull(res.orderedInputsSha256());
      assertEquals(2L, res.beforeMemberCount());
      assertEquals(2L, res.afterMemberCount());
    }
    assertEquals(Set.of("urn:ex:1", "urn:ex:2"), readMembers(targetDb, fp, "before").keySet());
    assertEquals(Set.of("urn:ex:1", "urn:ex:3"), readMembers(targetDb, fp, "after").keySet());
  }

  @Test
  void persistentCliStreamsMultipleDefinitionsAndRejectsCorruptParentChain(@TempDir Path tmp) throws Exception {
    Path snapOld = tmp.resolve("b-old.sqlite");
    Path snapNew = tmp.resolve("b-new.sqlite");
    String vOld = writeSnapshot(snapOld, s -> {
      s.addConcept("urn:b:root", "Root");
      s.addConcept("urn:b:child", "Child");
      s.addConcept("urn:b:grand", "Grand");
      s.addEdge("urn:b:child", "urn:b:root", "rdfs:subClassOf");
      s.addEdge("urn:b:grand", "urn:b:child", "rdfs:subClassOf");
    });
    String vNew = writeSnapshot(snapNew, s -> {
      s.addConcept("urn:b:root", "Root");
      s.addConcept("urn:b:child", "Child Renamed");
      s.addEdge("urn:b:child", "urn:b:root", "rdfs:subClassOf");
    });
    Path catalogPath = tmp.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      registerRelease(catalog, "BR", "Branch", "https://example.org/BR", vOld, snapOld, "2026-01-01T00:00:00Z", false);
      registerRelease(catalog, "BR", "Branch", "https://example.org/BR", vNew, snapNew, "2026-02-01T00:00:00Z", true);
    }
    String catalogSha = ResearchJson.sha256File(catalogPath);
    Map<String, String> before = Map.of("BR", vOld);
    Map<String, String> after = Map.of("BR", vNew);
    String fp1 = "1".repeat(64);
    String fp2 = "2".repeat(64);
    Path ev1 = tmp.resolve("ev1");
    Path ev2 = tmp.resolve("ev2");
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("BR"))) {
      LargeBranchImpactEngine engine = new LargeBranchImpactEngine(provider, Set.of("BR"));
      ImpactLimits limits = ImpactLimits.defaults().withInlineMemberLimit(0L);
      engine.evaluate(
          new LargeBranchImpactEngine.Request(
              ResearchJson.readTreeStrict("{\"branches\":[{\"acronym\":\"BR\",\"uri\":\"urn:b:root\"}]}"),
              before, after, DESCENDANTS, List.of(), null, null,
              fp1, "scope-cli", "corpus-cli", null, null, ev1, null, true
          ),
          limits, new ImpactLimits.CancellationToken()
      );
      engine.evaluate(
          new LargeBranchImpactEngine.Request(
              ResearchJson.readTreeStrict("{\"classes\":[{\"source\":\"BR\",\"uri\":\"urn:b:child\"}]}"),
              before, after, DESCENDANTS, List.of(), null, null,
              fp2, "scope-cli", "corpus-cli", null, null, ev2, null, true
          ),
          limits, new ImpactLimits.CancellationToken()
      );
    }

    // 1. CLI bad args rejected with exit code 2
    assertEquals(2, CompanionIndexExporter.runCli(new String[]{"--unknown-flag"}));
    assertEquals(2, CompanionIndexExporter.runCli(new String[]{}));

    // 2. Persistent CLI exports two definitions in one session
    Path targetDb = initTargetStagingDb(tmp.resolve("cli-target.sqlite"));
    CompanionIndexExporter.ExportRequest req1 = requestFromEvidence(
        ev1, fp1, "corpus-cli", "scope-cli", "DESCENDANTS",
        "large-branches", false, before, after, null, catalogSha, null
    );
    CompanionIndexExporter.ExportRequest req2 = requestFromEvidence(
        ev2, fp2, "corpus-cli", "scope-cli", "DESCENDANTS",
        "large-branches", false, before, after, null, catalogSha, null
    );
    String stdinPayload = ResearchJson.toCompactJson(req1) + "\n" + ResearchJson.toCompactJson(req2) + "\n";

    InputStream origIn = System.in;
    PrintStream origOut = System.out;
    ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
    int rc;
    try {
      System.setIn(new ByteArrayInputStream(stdinPayload.getBytes(StandardCharsets.UTF_8)));
      System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
      rc = CompanionIndexExporter.runCli(new String[]{
          "--target-db", targetDb.toString(),
          "--max-temp-bytes", String.valueOf(64L * 1024L * 1024L),
          "--sqlite-cache-kib", "2048",
          "--timeout-millis", "60000"
      });
    } finally {
      System.setIn(origIn);
      System.setOut(origOut);
    }
    assertEquals(0, rc);
    String[] lines = capturedOut.toString(StandardCharsets.UTF_8).trim().split("\n");
    assertEquals(2, lines.length);
    assertEquals(fp1, ResearchJson.readTreeStrict(lines[0]).get("fingerprint").asText());
    assertEquals(fp2, ResearchJson.readTreeStrict(lines[1]).get("fingerprint").asText());
    assertEquals(Set.of("urn:b:child", "urn:b:grand"), readMembers(targetDb, fp1, "before").keySet());
    assertEquals(Set.of("urn:b:child"), readMembers(targetDb, fp2, "after").keySet());

    // 3. Corrupt parent_tid in evidence.sqlite (with recomputed hashes) is caught during streaming!
    Path badParentDir = tmp.resolve("ev-bad-parent");
    Files.createDirectories(badParentDir);
    for (String f : List.of("added.jsonl", "removed.jsonl", "evidence.sqlite", "summary.json", "manifest.json")) {
      Files.copy(ev1.resolve(f), badParentDir.resolve(f));
    }
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + badParentDir.resolve("evidence.sqlite"));
         Statement st = c.createStatement()) {
      st.executeUpdate("UPDATE witness SET parent_tid = 999999 WHERE side = 'before' AND depth = 2");
    }
    ObjectNode badMan = (ObjectNode) ResearchJson.readTreeStrict(badParentDir.resolve("manifest.json"));
    ((ObjectNode) badMan.get("outputs")).put("evidence.sqlite", ResearchJson.sha256File(badParentDir.resolve("evidence.sqlite")));
    Files.writeString(badParentDir.resolve("manifest.json"), ResearchJson.toPrettyJson(badMan), StandardCharsets.UTF_8);

    Path badTarget = initTargetStagingDb(tmp.resolve("bad-parent-target.sqlite"));
    CompanionIndexExporter.ExportRequest badReq = requestFromEvidence(
        badParentDir, fp1, "corpus-cli", "scope-cli", "DESCENDANTS",
        "large-branches", false, before, after, null, catalogSha, null
    );
    try (CompanionIndexExporter exporter = CompanionIndexExporter.open(
        badTarget, 64L * 1024L * 1024L, 2048, 60_000L, new ImpactLimits.CancellationToken())) {
      assertThrows(ImpactLimits.OperationalFailureException.class, () -> exporter.exportDefinition(badReq));
    }
  }
}
