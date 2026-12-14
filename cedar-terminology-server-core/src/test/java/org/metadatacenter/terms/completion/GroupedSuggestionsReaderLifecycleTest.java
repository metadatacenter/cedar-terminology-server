package org.metadatacenter.terms.completion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildResult;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilderAndParityTest.SyntheticFixture;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SearchSuggestionsResponse;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lifecycle, staleness, integrity, visibility, rotation, concurrency, and read-after-close
 * regression tests for {@link GroupedSuggestionsReader} and {@link GroupedSuggestionsStore}.
 */
class GroupedSuggestionsReaderLifecycleTest {

  @TempDir
  Path tempDir;

  @Test
  void handlesAbsentUnsafePartiallyWrittenAndTamperedGenerationsConservatively() throws Exception {
    SyntheticFixture fx = GroupedSuggestionsBuilderAndParityTest.createRichFixture(tempDir);
    Path outDir = tempDir.resolve("suggestions");

    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized())) {

      // 1. Absent directory
      try (GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
          outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
        assertFalse(reader.reloadNow());
        assertTrue(reader.lookup("cell", 10).isEmpty());
      }

      // 2. Build valid generation G1 and prove stray .staging does not disrupt serving
      BuildResult g1 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
          fx.catalogPath(), fx.indexPath(), fx.authorized(), List.of("cell", "melanome"),
          outDir, RankingConfig.defaults(), BuildBounds.defaults()));
      Path strayStaging = Files.createDirectories(outDir.resolve(".staging/build-interrupted"));
      Files.writeString(strayStaging.resolve("suggestions.sqlite"), "partial garbage", StandardCharsets.UTF_8);

      try (GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
          outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
        assertTrue(reader.reloadNow());
        assertTrue(reader.lookup("cell", 10).isPresent());
      }

      // 3. Unsafe traversal CURRENT pointer
      Files.writeString(g1.currentPointerFile(), "../store\n", StandardCharsets.UTF_8);
      try (GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
          outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
        assertFalse(reader.reloadNow());
        assertTrue(reader.lookup("cell", 10).isEmpty());
      }

      // 4. Partially written generation (missing manifest.json)
      Path partialGen = Files.createDirectories(outDir.resolve("generations/gen-partial"));
      Files.writeString(partialGen.resolve("suggestions.sqlite"), "not-a-db", StandardCharsets.UTF_8);
      Files.writeString(g1.currentPointerFile(), "gen-partial\n", StandardCharsets.UTF_8);
      try (GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
          outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
        assertFalse(reader.reloadNow());
        assertTrue(reader.lookup("cell", 10).isEmpty());
      }

      // 5. Altered/tampered SQLite artifact (flip 1 byte inside suggestions.sqlite -> SHA-256 mismatch)
      Files.writeString(g1.currentPointerFile(), g1.manifest().generationId() + "\n", StandardCharsets.UTF_8);
      Path artifact = g1.generationDir().resolve(GroupedSuggestionsContract.ARTIFACT_FILE);
      byte[] originalBytes = Files.readAllBytes(artifact);
      try (RandomAccessFile raf = new RandomAccessFile(artifact.toFile(), "rw")) {
        long pos = Math.max(200, raf.length() - 16);
        raf.seek(pos);
        int b = raf.read();
        raf.seek(pos);
        raf.write(b ^ 0xFF);
      }
      try (GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
          outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
        assertFalse(reader.reloadNow());
        assertTrue(reader.lookup("cell", 10).isEmpty());
      }

      // 6. Altered manifest.json (invalid schemaVersion) after restoring artifact bytes
      Files.write(artifact, originalBytes);
      Path manifestPath = g1.generationDir().resolve(GroupedSuggestionsContract.MANIFEST_FILE);
      String manifestJson = Files.readString(manifestPath, StandardCharsets.UTF_8);
      Files.writeString(manifestPath, manifestJson.replace("\"schemaVersion\" : 1", "\"schemaVersion\" : 99"),
          StandardCharsets.UTF_8);
      try (GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
          outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
        assertFalse(reader.reloadNow());
        assertTrue(reader.lookup("cell", 10).isEmpty());
      }

      // 7. Tampered SQLite row content even if artifactSha256/artifactBytes are re-signed -> payloadDigest check catches it!
      Files.writeString(manifestPath, manifestJson, StandardCharsets.UTF_8);
      try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + artifact);
           var st = db.createStatement()) {
        st.executeUpdate("DELETE FROM head WHERE q = 'melanome'");
      }
      String rehashed = ServingContextFingerprint.sha256File(artifact);
      long resized = Files.size(artifact);
      String resignedManifest = manifestJson
          .replace(g1.manifest().artifactSha256(), rehashed)
          .replace("\"artifactBytes\" : " + g1.manifest().artifactBytes(), "\"artifactBytes\" : " + resized);
      Files.writeString(manifestPath, resignedManifest, StandardCharsets.UTF_8);
      try (GroupedSuggestionsStore direct = GroupedSuggestionsStore.openReadOnly(artifact, 1)) {
        var parsedManifest = new com.fasterxml.jackson.databind.ObjectMapper()
            .readValue(Files.readAllBytes(manifestPath), GroupedSuggestionsContract.Manifest.class);
        assertThrows(GroupedSuggestionsStore.CorruptArtifactException.class,
            () -> direct.verifyIntegrity(parsedManifest, true));
      }
      try (GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
          outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
        assertFalse(reader.reloadNow());
        assertTrue(reader.lookup("cell", 10).isEmpty());
      }
    }
  }

  @Test
  void disablesOnVisibilityNarrowingRankingConfigChangeAndSourceUnavailability() throws Exception {
    SyntheticFixture fx = GroupedSuggestionsBuilderAndParityTest.createRichFixture(tempDir);
    Path outDir = tempDir.resolve("suggestions");
    GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), List.of("cell", "melanome"),
        outDir, RankingConfig.defaults(), BuildBounds.defaults()));

    // 1. Visibility narrowing: built for {CL, GO, AGRO}, serving only {CL, GO} -> MUST disable!
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider narrowed = new CatalogSnapshotProvider(catalog, Set.of("CL", "GO"));
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             outDir, fx.catalogPath(), fx.indexPath(), narrowed, index, RankingConfig.defaults())) {
      assertFalse(reader.reloadNow());
      assertTrue(reader.lookup("cell", 10).isEmpty());
    }

    // 2. Visibility widening: serving {CL, GO, AGRO, SECRET} -> MUST disable!
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider widened = new CatalogSnapshotProvider(catalog, Set.of("CL", "GO", "AGRO", "SECRET"));
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             outDir, fx.catalogPath(), fx.indexPath(), widened, index, RankingConfig.defaults())) {
      assertFalse(reader.reloadNow());
      assertTrue(reader.lookup("cell", 10).isEmpty());
    }

    // 3. Ranking config change (ranking disabled or bonus altered) -> MUST disable!
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized())) {
      RankingConfig changed = new RankingConfig(false, false, 0.12, 0.06, 0.15);
      try (GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
          outDir, fx.catalogPath(), fx.indexPath(), provider, index, changed)) {
        assertFalse(reader.reloadNow());
        assertTrue(reader.lookup("cell", 10).isEmpty());
      }

      // 4. Active generation detects source unavailability (deleted snapshot) immediately on next request!
      try (GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
          outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
        assertTrue(reader.reloadNow());
        assertTrue(reader.lookup("cell", 10).isPresent());

        // Delete one served snapshot file -> immediate disable on next lookup!
        Files.delete(fx.snapshots().get("AGRO"));
        assertTrue(reader.lookup("cell", 10).isEmpty(), "Deleted served snapshot must invalidate immediately");
        reader.awaitIdle(5, TimeUnit.SECONDS);
        assertFalse(reader.isActive());
      }
    }
  }

  @Test
  void disablesImmediatelyOnInPlaceCatalogMutationActiveWalAndAtomicIndexReplacement() throws Exception {
    SyntheticFixture fx = GroupedSuggestionsBuilderAndParityTest.createRichFixture(tempDir);
    Path outDir = tempDir.resolve("suggestions");
    GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), List.of("cell", "melanome"),
        outDir, RankingConfig.defaults(), BuildBounds.defaults()));

    // 1. Active non-empty -wal sidecar conservatively invalidates
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized());
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
      assertTrue(reader.reloadNow());
      assertTrue(reader.lookup("cell", 10).isPresent());

      Path fakeWal = Path.of(fx.indexPath().toString() + "-wal");
      Files.writeString(fakeWal, "uncheckpointed-wal-frame", StandardCharsets.UTF_8);
      try {
        assertTrue(reader.lookup("cell", 10).isEmpty());
        reader.awaitIdle(5, TimeUnit.SECONDS);
        assertFalse(reader.isActive());
      } finally {
        Files.deleteIfExists(fakeWal);
      }

      // After WAL clears, reload recovers cleanly
      assertTrue(reader.reloadNow());
      assertTrue(reader.lookup("cell", 10).isPresent());

      // 2. In-place catalog mutation (prior update changes SQLite header change counter + ranking digest)
      try (CatalogStore writer = CatalogStore.openFile(fx.catalogPath().toString())) {
        writer.upsertPriors(List.of(
            new CatalogStore.OntologyPrior("GO", 0.95, false, "{}", "v1", "2026-12-02T00:00:00Z")));
      }
      assertTrue(reader.lookup("cell", 10).isEmpty(), "In-place catalog mutation must invalidate immediately");
      reader.awaitIdle(5, TimeUnit.SECONDS);
      assertFalse(reader.isActive());
    }

    // 3. Rebuild for mutated catalog, then atomically replace search-index.sqlite with a new inode
    GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), List.of("cell", "melanome"),
        outDir, RankingConfig.defaults(), BuildBounds.defaults()));
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized());
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
      assertTrue(reader.reloadNow());
      assertTrue(reader.lookup("cell", 10).isPresent());

      Path replacement = tempDir.resolve("search-index-replacement.sqlite");
      Files.copy(fx.indexPath(), replacement);
      try (SearchIndexStore idxWriter = SearchIndexStore.openFile(replacement.toString())) {
        idxWriter.replaceOntology("CL", "cl-hash-v1", "2026-12-03T00:00:00Z", List.of(), Map.of());
      }
      Files.move(replacement, fx.indexPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);

      assertTrue(reader.lookup("cell", 10).isEmpty(), "Atomic replacement of index must invalidate immediately");
      reader.awaitIdle(5, TimeUnit.SECONDS);
      assertFalse(reader.isActive());
    }
  }

  @Test
  void cannotReactivateAnOldGenerationAfterSnapshotReplacement() throws Exception {
    SyntheticFixture fx = GroupedSuggestionsBuilderAndParityTest.createRichFixture(tempDir);
    Path output = tempDir.resolve("suggestions");
    var config = BuildConfig.fromQueries(fx.catalogPath(), fx.indexPath(), fx.authorized(),
        List.of("cell"), output, RankingConfig.defaults(), BuildBounds.defaults());
    var original = GroupedSuggestionsBuilder.build(config);
    Path snapshot = fx.snapshots().get("AGRO");
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized());
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             output, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
      assertTrue(reader.reloadNow());
      Path swapped = tempDir.resolve("new.sqlite");
      Files.copy(snapshot, swapped, StandardCopyOption.COPY_ATTRIBUTES);
      Files.move(swapped, snapshot, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      assertTrue(reader.lookup("cell", 10).isEmpty());
      reader.awaitIdle(5, TimeUnit.SECONDS);
      assertFalse(reader.reloadNow());
    }
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized());
         GroupedSuggestionsReader restarted = new GroupedSuggestionsReader(
             output, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults())) {
      assertFalse(restarted.reloadNow());
      assertNotEquals(original.manifest().generationId(),
          GroupedSuggestionsBuilder.build(config).manifest().generationId());
      assertTrue(restarted.reloadNow());
      assertTrue(restarted.lookup("cell", 10).isPresent());
    }
  }

  @Test
  void rotatesOffRequestThreadHandlesConcurrencyBoundsConnectionsAndRefusesClosedReads() throws Exception {
    SyntheticFixture fx = GroupedSuggestionsBuilderAndParityTest.createRichFixture(tempDir);
    Path outDir = tempDir.resolve("suggestions");

    BuildResult g1 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
        fx.catalogPath(), fx.indexPath(), fx.authorized(), List.of("cell"),
        outDir, RankingConfig.defaults(), BuildBounds.defaults()));

    int maxConnections = 4;
    try (CatalogStore catalog = CatalogStore.openForRead(fx.catalogPath().toString());
         SearchIndexStore index = SearchIndexStore.openForRead(fx.indexPath().toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, fx.authorized());
         GroupedSuggestionsReader reader = new GroupedSuggestionsReader(
             outDir, fx.catalogPath(), fx.indexPath(), provider, index, RankingConfig.defaults(), maxConnections)) {

      assertTrue(reader.reloadNow());
      assertEquals(g1.manifest().generationId(), reader.activeGenerationId().orElseThrow());
      assertTrue(reader.lookup("cell", 10).isPresent());
      assertTrue(reader.lookup("melanome", 10).isEmpty());

      // Concurrent stress reads across 12 threads (> maxConnections=4) during rotation from G1 to G2
      BuildResult g2 = GroupedSuggestionsBuilder.build(BuildConfig.fromQueries(
          fx.catalogPath(), fx.indexPath(), fx.authorized(), List.of("cell", "melanome"),
          outDir, RankingConfig.defaults(), BuildBounds.defaults()));
      assertNotEquals(g1.manifest().generationId(), g2.manifest().generationId());

      // First request sees CURRENT rotated -> returns miss (never runs heavy digest on request thread)
      // and triggers background verifier thread.
      long runsBefore = reader.verificationRuns();
      assertTrue(reader.lookup("cell", 10).isEmpty(), "Transition request must miss and verify off-thread");
      reader.awaitIdle(5, TimeUnit.SECONDS);
      assertTrue(reader.verificationRuns() > runsBefore);
      assertEquals("grouped-suggestions-verifier", reader.lastVerifierThreadName());
      assertEquals(g2.manifest().generationId(), reader.activeGenerationId().orElseThrow());
      assertTrue(reader.lookup("melanome", 10).isPresent());

      // Hammer concurrently from 12 threads while bounded to maxConnections=4
      ExecutorService pool = Executors.newFixedThreadPool(12);
      try {
        List<Callable<Void>> tasks = new ArrayList<>();
        AtomicBoolean stop = new AtomicBoolean(false);
        for (int t = 0; t < 12; t++) {
          final int tid = t;
          tasks.add(() -> {
            for (int i = 0; i < 60 && !stop.get(); i++) {
              String q = (tid + i) % 2 == 0 ? "cell" : "melanome";
              int limit = (i % 2 == 0) ? 10 : 25;
              Optional<SearchSuggestionsResponse> ans = reader.lookup(q, limit);
              assertTrue(ans.isPresent(), "Expected hit for " + q);
              assertEquals(g2.manifest().generationId(), ans.get().generationId());
              assertEquals(q, ans.get().query());
            }
            return null;
          });
        }
        List<Future<Void>> futures = pool.invokeAll(tasks);
        for (Future<Void> f : futures) {
          f.get(15, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }
      assertTrue(reader.peakConnectionCount() <= maxConnections,
          "Peak connections exceeded bound: " + reader.peakConnectionCount());
      assertTrue(reader.peakConnectionCount() >= 1);

      // Closing reader closes all connections cleanly and refuses further lookups/reloads
      reader.close();
      reader.close(); // idempotent
      assertTrue(reader.isClosed());
      assertEquals(0, reader.openConnectionCount());
      assertTrue(reader.lookup("cell", 10).isEmpty());
      assertFalse(reader.reloadNow());
    }

    // Direct store read-after-close contract (same thread + new thread -> IllegalStateException, 0 connections)
    Path g2Artifact = outDir.resolve("generations")
        .resolve(Files.readString(outDir.resolve("CURRENT"), StandardCharsets.UTF_8).trim())
        .resolve(GroupedSuggestionsContract.ARTIFACT_FILE);
    GroupedSuggestionsStore store = GroupedSuggestionsStore.openReadOnly(g2Artifact, 2);
    assertTrue(store.lookup("cell", 10).isPresent());
    store.close();
    store.close(); // idempotent
    assertTrue(store.isClosed());
    assertEquals(0, store.openConnectionCount());
    assertThrows(IllegalStateException.class, () -> store.lookup("cell", 10));

    AtomicReference<Throwable> otherThreadError = new AtomicReference<>();
    Thread other = new Thread(() -> {
      try {
        store.lookup("cell", 10);
      } catch (Throwable t) {
        otherThreadError.set(t);
      }
    });
    other.start();
    other.join();
    assertInstanceOf(IllegalStateException.class, otherThreadError.get());
    assertEquals(0, store.openConnectionCount());
  }
}
