package org.metadatacenter.terms.pinnedlab;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies external auxiliary data lifecycle, cryptographic identity binding, atomic replacement,
 * stale/partial/missing/corrupt fallback, concurrent read safety, cross-release/cross-authority
 * isolation, exact identifier precedence, pagination, multilingual display, search vs membership
 * distinction and the read-only pilot.
 */
public class LifecycleAndIsolationTest {

  @Test
  public void inputSnapshotsAreNeverMutatedAndAuxFilesStayExternal(@TempDir Path dir) throws Exception {
    Path snapDir = dir.resolve("immutable-snapshots");
    Path auxDir = dir.resolve("external-aux");
    var snap = SyntheticCorpusBuilder.buildSnapshot(
        snapDir.resolve("synont-v1.sqlite"),
        new SyntheticCorpusBuilder.SnapshotSpec("SYNONT", 600, 101L,
            SyntheticCorpusBuilder.OBO_BASE, false, true, false));

    byte[] beforeBytes = Files.readAllBytes(snap.file());
    String beforeHash = PinnedAuxIndex.sha256File(snap.file());
    var beforeMtime = Files.getLastModifiedTime(snap.file());

    for (StrategyKind kind : List.of(StrategyKind.NARROW_GRAM_POSTINGS, StrategyKind.COMPACT_PREFIX, StrategyKind.HYBRID_TIERED)) {
      AuxIdentity id = new AuxIdentity("bioportal", "SYNONT", snap.versionId(), kind, AuxIdentity.CURRENT_SCHEMA_VERSION);
      var report = PinnedAuxIndex.build(snap.file(), auxDir, id, AuxBuildConfig.DEFAULT);
      assertTrue(report.auxFile().startsWith(auxDir));
      assertTrue(Files.isRegularFile(report.auxFile()));
      assertTrue(Files.isRegularFile(report.manifestFile()));

      try (var reader = AcceleratedSnapshotReader.open(snap.file(), auxDir, id, AuxBuildConfig.DEFAULT, false)) {
        assertTrue(reader.awaitVerification());
        assertFalse(reader.searchByLabel("a", false, 10).isEmpty());
        assertFalse(reader.searchByLabel("ce", true, 10).isEmpty());
      }
    }

    // No auxiliary files created inside the snapshot directory
    try (var files = Files.list(snapDir)) {
      assertEquals(List.of(snap.file()), files.toList(), "Snapshot directory must remain untouched");
    }
    assertEquals(beforeHash, PinnedAuxIndex.sha256File(snap.file()));
    assertArrayEquals(beforeBytes, Files.readAllBytes(snap.file()));
    assertEquals(beforeMtime, Files.getLastModifiedTime(snap.file()));
  }

  @Test
  public void stalePartialMissingCorruptAndMismatchedAuxFallBackSafely(@TempDir Path dir) throws Exception {
    Path snapPath = dir.resolve("release.sqlite");
    Path auxDir = dir.resolve("aux");
    var snap = SyntheticCorpusBuilder.buildSnapshot(
        snapPath,
        new SyntheticCorpusBuilder.SnapshotSpec("SYN", 400, 202L,
            SyntheticCorpusBuilder.OBO_BASE, false, true, false));

    AuxIdentity id = new AuxIdentity("bioportal", "SYN", snap.versionId(),
        StrategyKind.HYBRID_TIERED, AuxIdentity.CURRENT_SCHEMA_VERSION);

    List<SnapshotStore.Concept> expected;
    try (SnapshotStore oracle = SnapshotStore.openForRead(snapPath.toString())) {
      expected = oracle.searchByLabel("qx", false, 20);
    }

    // 1. Missing aux file -> graceful fallback
    try (var r = AcceleratedSnapshotReader.open(snapPath, auxDir, id, AuxBuildConfig.DEFAULT, false)) {
      assertFalse(r.awaitVerification());
      assertEquals("missing_aux_file", r.auxStatus());
      assertEquals(expected, r.searchByLabel("qx", false, 20));
    }

    // Build valid aux
    var built = PinnedAuxIndex.build(snapPath, auxDir, id, AuxBuildConfig.DEFAULT);
    assertTrue(PinnedAuxIndex.verify(snapPath, built.auxFile(), id).valid());

    // 2. Wrong authority / wrong acronym / wrong algorithm / wrong schema version -> rejected
    assertFalse(PinnedAuxIndex.verify(snapPath, built.auxFile(),
        new AuxIdentity("agroportal", "SYN", snap.versionId(), StrategyKind.HYBRID_TIERED, 1)).valid());
    assertFalse(PinnedAuxIndex.verify(snapPath, built.auxFile(),
        new AuxIdentity("bioportal", "OTHER", snap.versionId(), StrategyKind.HYBRID_TIERED, 1)).valid());
    assertFalse(PinnedAuxIndex.verify(snapPath, built.auxFile(),
        new AuxIdentity("bioportal", "SYN", snap.versionId(), StrategyKind.NARROW_GRAM_POSTINGS, 1)).valid());
    assertFalse(PinnedAuxIndex.verify(snapPath, built.auxFile(),
        new AuxIdentity("bioportal", "SYN", snap.versionId(), StrategyKind.HYBRID_TIERED, 2)).valid());

    // 3. Partial write (manifest deleted) -> rejected + safe fallback
    byte[] savedManifest = Files.readAllBytes(built.manifestFile());
    Files.delete(built.manifestFile());
    try (var r = AcceleratedSnapshotReader.open(snapPath, auxDir, id, AuxBuildConfig.DEFAULT, false)) {
      assertFalse(r.awaitVerification());
      assertEquals("missing_manifest", r.auxStatus());
      assertEquals(expected, r.searchByLabel("qx", false, 20));
    }
    Files.write(built.manifestFile(), savedManifest);

    // 4. Corrupted aux DB bytes -> SHA-256 mismatch -> rejected + safe fallback
    byte[] savedAux = Files.readAllBytes(built.auxFile());
    Files.writeString(built.auxFile(), "corrupted-sqlite-bytes");
    try (var r = AcceleratedSnapshotReader.open(snapPath, auxDir, id, AuxBuildConfig.DEFAULT, false)) {
      assertFalse(r.awaitVerification());
      assertEquals("aux_sha256_mismatch", r.auxStatus());
      assertEquals(expected, r.searchByLabel("qx", false, 20));
    }
    Files.write(built.auxFile(), savedAux);

    // The external manifest must not be able to remove synonyms from the search.
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var metadata = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(savedManifest);
    metadata.put("preferredOnly", !metadata.get("preferredOnly").asBoolean());
    mapper.writeValue(built.manifestFile().toFile(), metadata);
    try (var r = AcceleratedSnapshotReader.open(snapPath, auxDir, id, AuxBuildConfig.DEFAULT, false)) {
      assertFalse(r.awaitVerification());
      assertEquals("aux_meta_mismatch", r.auxStatus());
      assertEquals(expected, r.searchByLabel("qx", false, 20));
    }
    Files.write(built.manifestFile(), savedManifest);
    // An incomplete sibling build is ignored. Its writer owns the temporary files.
    Files.writeString(auxDir.resolve("orphan.tmp.1234.sqlite"), "partial");
    assertTrue(Files.isRegularFile(built.auxFile()));
    assertTrue(PinnedAuxIndex.verify(snapPath, built.auxFile(), id).valid());

    // 6. Stale aux after an in-place label backfill (same version_id, different snapshot bytes!)
    try (var openReader = AcceleratedSnapshotReader.open(snapPath, auxDir, id, AuxBuildConfig.DEFAULT, false)) {
      assertTrue(openReader.awaitVerification());
      // Mutate a copy/snapshot in-place by adding a synonym (does not change version_id, DOES change bytes & data_version!)
      try (SnapshotStore writer = SnapshotStore.openFile(snapPath.toString())) {
        writer.addLabels(List.of(new SnapshotStore.LabelRow(
            SyntheticCorpusBuilder.OBO_BASE + "DUP_AB_1", "skos:altLabel", "es", "perro_zz")));
      }
      assertFalse(openReader.awaitVerification(), "Open reader must detect snapshot mutation immediately");
      assertEquals(List.of(SyntheticCorpusBuilder.OBO_BASE + "DUP_AB_1"),
          openReader.searchByLabel("perro_zz", false, 10).stream().map(SnapshotStore.Concept::iri).toList());
    }
    // New open also refuses stale aux even though version_id is unchanged!
    var staleCheck = PinnedAuxIndex.verify(snapPath, built.auxFile(), id);
    assertFalse(staleCheck.valid());
    assertEquals("snapshot_sha256_mismatch", staleCheck.reason());

    // Removing aux leaves snapshot usable
    assertTrue(PinnedAuxIndex.remove(built.auxFile()));
    assertFalse(Files.exists(built.auxFile()));
    assertFalse(Files.exists(built.manifestFile()));
  }

  @Test
  public void twoReleasesUnderOneAcronymNeverContaminateAndNeverFallBackToLatest(@TempDir Path dir) throws Exception {
    var cat = SyntheticCorpusBuilder.buildTwoReleaseCatalog(dir.resolve("store"), 600, 303L);
    Path auxDir = dir.resolve("aux");
    assertNotEquals(cat.v1Id(), cat.v2Id());

    for (StrategyKind kind : List.of(StrategyKind.NARROW_GRAM_POSTINGS, StrategyKind.COMPACT_PREFIX, StrategyKind.HYBRID_TIERED)) {
      AuxIdentity idV1 = new AuxIdentity("bioportal", cat.acronym(), cat.v1Id(), kind, 1);
      AuxIdentity idV2 = new AuxIdentity("bioportal", cat.acronym(), cat.v2Id(), kind, 1);
      AuxIdentity idAgro = new AuxIdentity("agroportal", cat.altAuthorityAcronym(), cat.altVersionId(), kind, 1);
      PinnedAuxIndex.build(cat.v1File(), auxDir, idV1, AuxBuildConfig.DEFAULT);
      PinnedAuxIndex.build(cat.v2File(), auxDir, idV2, AuxBuildConfig.DEFAULT);
      PinnedAuxIndex.build(cat.altFile(), auxDir, idAgro, AuxBuildConfig.DEFAULT);
    }

    try (CatalogStore catalog = CatalogStore.openForRead(cat.catalogFile().toString())) {
      // Latest is v2
      assertEquals(cat.v2Id(), catalog.resolveLatest(cat.acronym()).orElseThrow().versionId());

      for (StrategyKind kind : List.of(StrategyKind.BASELINE_SCAN, StrategyKind.NARROW_GRAM_POSTINGS,
          StrategyKind.COMPACT_PREFIX, StrategyKind.HYBRID_TIERED)) {

        // 1. Short query "ab": v1 has SYNMED_1001 ("ab alpha v1", active branch) and SYNMED_1002 ("ab child v1", leaf).
        //    v2 renamed SYNMED_1001 ("renamed gamma v2", obsolete leaf) and made SYNMED_1002 ("ab beta v2", branch).
        var v1Branches = PinnedSearchFacade.searchPinnedPage(catalog, cat.acronym(), cat.v1Id(), "bioportal",
            "ab", true, null, 0, 50, true, kind, auxDir, AuxBuildConfig.DEFAULT);
        var v2Branches = PinnedSearchFacade.searchPinnedPage(catalog, cat.acronym(), cat.v2Id(), "bioportal",
            "ab", true, null, 0, 50, true, kind, auxDir, AuxBuildConfig.DEFAULT);
        assertEquals(cat.v1Id(), v1Branches.versionId());
        assertEquals(cat.v2Id(), v2Branches.versionId());
        List<String> v1BranchIris = v1Branches.hits().stream().map(PinnedSearchFacade.PinnedHit::termIri).toList();
        List<String> v2BranchIris = v2Branches.hits().stream().map(PinnedSearchFacade.PinnedHit::termIri).toList();
        assertTrue(v1BranchIris.contains("http://purl.obolibrary.org/obo/SYNMED_1001"), kind + " v1 branch");
        assertFalse(v1BranchIris.contains("http://purl.obolibrary.org/obo/SYNMED_1002"), kind + " v1 leaf excluded");
        assertFalse(v2BranchIris.contains("http://purl.obolibrary.org/obo/SYNMED_1001"), kind + " v2 leaf excluded");
        assertTrue(v2BranchIris.contains("http://purl.obolibrary.org/obo/SYNMED_1002"), kind + " v2 branch");

        // 2. Release-exclusive synonyms ("zq" only in v1, "qw" only in v2) and concepts ("qx")
        var v1Zq = PinnedSearchFacade.searchPinnedPage(catalog, cat.acronym(), cat.v1Id(), "bioportal",
            "zq", false, null, 0, 10, true, kind, auxDir, AuxBuildConfig.DEFAULT);
        var v2Zq = PinnedSearchFacade.searchPinnedPage(catalog, cat.acronym(), cat.v2Id(), "bioportal",
            "zq", false, null, 0, 10, true, kind, auxDir, AuxBuildConfig.DEFAULT);
        assertTrue(v1Zq.hits().stream().anyMatch(h -> h.termIri().equals("http://purl.obolibrary.org/obo/SYNMED_SHARED")));
        assertFalse(v2Zq.hits().stream().anyMatch(h -> h.termIri().equals("http://purl.obolibrary.org/obo/SYNMED_SHARED")));

        // 3. Multilingual display re-labeling differs between v1 and v2 ("ab français v1" vs "ab français v2")
        var v1Fr = PinnedSearchFacade.searchPinnedPage(catalog, cat.acronym(), cat.v1Id(), "bioportal",
            "ab", false, "fr", 0, 25, false, kind, auxDir, AuxBuildConfig.DEFAULT);
        assertTrue(v1Fr.hits().stream().anyMatch(h -> "ab français v1".equals(h.displayLabel())));
        assertFalse(v1Fr.hits().stream().anyMatch(h -> "ab français v2".equals(h.displayLabel())));

        // 4. Exact identifier precedence across pages (CL:0000066 beats decoy pref_label "CL:0000066")
        for (boolean ranked : List.of(false, true)) {
          var p0 = PinnedSearchFacade.searchPinnedPage(catalog, cat.acronym(), cat.v1Id(), "bioportal",
              "CL:0000066", false, null, 0, 1, ranked, kind, auxDir, AuxBuildConfig.DEFAULT);
          var p1 = PinnedSearchFacade.searchPinnedPage(catalog, cat.acronym(), cat.v1Id(), "bioportal",
              "CL:0000066", false, null, 1, 1, ranked, kind, auxDir, AuxBuildConfig.DEFAULT);
          assertEquals(2, p0.totalCount());
          assertEquals("http://purl.obolibrary.org/obo/CL_0000066", p0.hits().get(0).termIri());
          assertEquals("identifier", p0.hits().get(0).matchType());
          assertEquals(SyntheticCorpusBuilder.OBO_BASE + "DECOY_CL", p1.hits().get(0).termIri());
          assertEquals("termLabel", p1.hits().get(0).matchType());
        }

        // 5. Missing pin NEVER falls back to latest!
        var missingPin = PinnedSearchFacade.searchPinnedPage(catalog, cat.acronym(), "deadbeef_missing_version",
            "bioportal", "ab", false, null, 0, 10, true, kind, auxDir, AuxBuildConfig.DEFAULT);
        assertEquals("versionNotHeld", missingPin.status());
        assertTrue(missingPin.hits().isEmpty());

        // 6. Wrong authority for AGROSYN rejected (never crosses bioportal <-> agroportal)
        var wrongAuth = PinnedSearchFacade.searchPinnedPage(catalog, cat.altAuthorityAcronym(), cat.altVersionId(),
            "bioportal", "a", false, null, 0, 10, true, kind, auxDir, AuxBuildConfig.DEFAULT);
        assertEquals("versionNotHeld", wrongAuth.status());
      }

      // 7. Deliberate cross-release swap attack: copy v2's aux onto v1's expected aux path!
      AuxIdentity idV1 = new AuxIdentity("bioportal", cat.acronym(), cat.v1Id(), StrategyKind.HYBRID_TIERED, 1);
      AuxIdentity idV2 = new AuxIdentity("bioportal", cat.acronym(), cat.v2Id(), StrategyKind.HYBRID_TIERED, 1);
      Path v1Aux = PinnedAuxIndex.auxFileFor(auxDir, idV1);
      Path v2Aux = PinnedAuxIndex.auxFileFor(auxDir, idV2);
      Files.copy(v2Aux, v1Aux, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      Files.copy(PinnedAuxIndex.manifestFileFor(v2Aux), PinnedAuxIndex.manifestFileFor(v1Aux),
          java.nio.file.StandardCopyOption.REPLACE_EXISTING);

      try (var swappedReader = AcceleratedSnapshotReader.open(cat.v1File(), auxDir, idV1, AuxBuildConfig.DEFAULT, false)) {
        assertFalse(swappedReader.awaitVerification(), "Swapped v2 aux MUST be rejected for v1");
        assertEquals("version_id_mismatch", swappedReader.auxStatus());
        List<String> iris = swappedReader.searchByLabel("qx", false, 50).stream().map(SnapshotStore.Concept::iri).toList();
        assertTrue(iris.contains("http://purl.obolibrary.org/obo/SYNMED_ONLY_V1"));
        assertFalse(iris.contains("http://purl.obolibrary.org/obo/SYNMED_ONLY_V2"), "Zero cross-release leakage!");
      }

      // 8. Search vs Membership distinction preserved on pinned releases
      String branchRoot = SyntheticCorpusBuilder.OBO_BASE + "BRANCH_ROOT";
      String l1 = SyntheticCorpusBuilder.OBO_BASE + "BRANCH_L1";
      String l2 = SyntheticCorpusBuilder.OBO_BASE + "BRANCH_L2";
      // Exact membership ACCEPTS branch root; searchByLabelUnderRoot EXCLUDES branch root!
      assertEquals("passed", PinnedSearchFacade.verifyPinnedBranchMembership(
          catalog, cat.acronym(), cat.v1Id(), branchRoot, branchRoot, 0, false).status());
      assertEquals("failed", PinnedSearchFacade.verifyPinnedBranchMembership(
          catalog, cat.acronym(), cat.v1Id(), branchRoot, branchRoot, 1, true).status(), "Value set excludes root");
      // MaxDepth=1 honors direct edges only (genus edge l2 -> root is implied, not direct)
      assertEquals("passed", PinnedSearchFacade.verifyPinnedBranchMembership(
          catalog, cat.acronym(), cat.v1Id(), branchRoot, l1, 1, false).status());
      assertEquals("failed", PinnedSearchFacade.verifyPinnedBranchMembership(
          catalog, cat.acronym(), cat.v1Id(), branchRoot, l2, 1, false).status());
      assertEquals("passed", PinnedSearchFacade.verifyPinnedBranchMembership(
          catalog, cat.acronym(), cat.v1Id(), branchRoot, l2, 2, false).status());
      // Missing pin in membership -> unavailable, NEVER falls back to latest!
      assertEquals("unavailable", PinnedSearchFacade.verifyPinnedBranchMembership(
          catalog, cat.acronym(), "missing_pin", branchRoot, l1, 0, false).status());
    }
  }

  @Test
  public void concurrentReadsAndLiveAtomicRebuildPreserveExactParity(@TempDir Path dir) throws Exception {
    Path snapPath = dir.resolve("concurrent.sqlite");
    Path auxDir = dir.resolve("aux");
    var snap = SyntheticCorpusBuilder.buildSnapshot(
        snapPath,
        new SyntheticCorpusBuilder.SnapshotSpec("CONC", 3_000, 404L,
            SyntheticCorpusBuilder.THESAURUS_BASE, false, true, false));

    List<String> queries = List.of("a", "ce", "qx", "cd-4", "🧬", "the", "melanoma", "CL:0000066");
    List<SnapshotStore.LabelMatches> oracleAnswers = new ArrayList<>();
    List<List<SnapshotStore.Concept>> oraclePrefixes = new ArrayList<>();
    try (SnapshotStore oracle = SnapshotStore.openForRead(snapPath.toString())) {
      for (String q : queries) {
        oracleAnswers.add(oracle.searchClassAndBranchLabels(q, 25, 26));
        oraclePrefixes.add(oracle.searchByLabel(q, true, 25));
      }
    }

    for (StrategyKind kind : List.of(StrategyKind.NARROW_GRAM_POSTINGS, StrategyKind.COMPACT_PREFIX, StrategyKind.HYBRID_TIERED)) {
      AuxIdentity id = new AuxIdentity("bioportal", "CONC", snap.versionId(), kind, 1);
      PinnedAuxIndex.build(snapPath, auxDir, id, AuxBuildConfig.DEFAULT);

      try (var reader = AcceleratedSnapshotReader.open(snapPath, auxDir, id, AuxBuildConfig.DEFAULT, true)) {
        var pool = Executors.newFixedThreadPool(8);
        try {
          List<Future<Void>> futures = new ArrayList<>();
          for (int t = 0; t < 8; t++) {
            int threadIdx = t;
            futures.add(pool.submit((Callable<Void>) () -> {
              for (int iter = 0; iter < 15; iter++) {
                int qi = (threadIdx + iter) % queries.size();
                String q = queries.get(qi);
                assertEquals(oracleAnswers.get(qi), reader.searchClassAndBranchLabels(q, 25, 26));
                assertEquals(oraclePrefixes.get(qi), reader.searchByLabel(q, true, 25));
              }
              return null;
            }));
          }
          // Trigger an atomic rebuild concurrently while readers are running!
          futures.add(pool.submit(() -> {
            PinnedAuxIndex.build(snapPath, auxDir, id, AuxBuildConfig.DEFAULT);
            return null;
          }));
          for (var f : futures) f.get();
        } finally {
          pool.shutdownNow();
        }
      }

      // Fresh reopen adopts the newly built auxiliary cleanly
      try (var reopened = AcceleratedSnapshotReader.open(snapPath, auxDir, id, AuxBuildConfig.DEFAULT, false)) {
        assertTrue(reopened.awaitVerification());
        for (int i = 0; i < queries.size(); i++) {
          assertEquals(oracleAnswers.get(i), reopened.searchClassAndBranchLabels(queries.get(i), 25, 26));
        }
      }
    }
  }

  @Test
  public void readOnlyPilotCliProducesJsonReportWithoutMutatingSnapshot(@TempDir Path dir) throws Exception {
    Path snapDir = dir.resolve("ro-input");

    Path outDir = dir.resolve("pilot-out");
    var snap = SyntheticCorpusBuilder.buildSnapshot(
        snapDir.resolve("pilot.sqlite"),
        new SyntheticCorpusBuilder.SnapshotSpec("PILOT", 500, 505L,
            SyntheticCorpusBuilder.OBO_BASE, false, true, false));
    String beforeSha = PinnedAuxIndex.sha256File(snap.file());

    PinnedReplay.main(new String[] {snap.file().toString(), outDir.toString(),
        "bioportal", "PILOT", snap.versionId(), "1"});

    Path report = outDir.resolve("readonly-pilot-results.json");
    assertTrue(Files.isRegularFile(report));
    String json = Files.readString(report);
    assertTrue(json.contains("\"exactParityPassed\" : true"));
    assertTrue(json.contains("\"snapshotUnmutated\" : true"));
    assertEquals(beforeSha, PinnedAuxIndex.sha256File(snap.file()));
    try (var files = Files.list(snapDir)) {
      assertEquals(List.of(snap.file()), files.toList(), "No sidecar files written inside input snapshot directory");
    }
  }

}
