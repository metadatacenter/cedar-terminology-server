package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.Manifest;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SearchSuggestionsResponse;
import org.metadatacenter.terms.completion.ServingContextFingerprint.DatabaseStamp;
import org.metadatacenter.terms.completion.ServingContextFingerprint.LiveContext;
import org.metadatacenter.terms.completion.ServingContextFingerprint.PlainFileStamp;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Concurrent, context-bound reader for persisted grouped-suggestion generations.
 *
 * <p>Heavy verification (full SHA-256 of {@code suggestions.sqlite}, SQLite {@code PRAGMA quick_check},
 * canonical payload digest verification, and live catalog/index/ranking context capture) runs off
 * the request thread during startup or on a single coalesced background verifier thread. Request
 * threads check file metadata for the served sources and read from an immutable, reference-counted
 * verified generation. Any detected change, uncertainty, corruption, or unavailability conservatively
 * disables serving (returning {@link Optional#empty()}) and schedules background re-verification.
 */
public final class GroupedSuggestionsReader implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(GroupedSuggestionsReader.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  private final Path suggestionsDir;
  private final Path generationsRoot;
  private final Path currentPointerFile;
  private final Path catalogPath;
  private final Path indexPath;
  private final CatalogSnapshotProvider provider;
  private final SearchIndexStore index;
  private final RankingConfig rankingConfig;
  private final int maxConnections;

  private final AtomicReference<@Nullable ActiveGeneration> active = new AtomicReference<>();
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final Object verifyLock = new Object();

  private final ExecutorService verifierExecutor;
  private final AtomicBoolean reloadInFlight = new AtomicBoolean(false);
  private final AtomicBoolean reloadQueued = new AtomicBoolean(false);
  private volatile @Nullable FailureWatch lastFailureWatch;

  private final AtomicLong verificationRuns = new AtomicLong(0);
  private final AtomicInteger peakConnectionsObserved = new AtomicInteger(0);
  private volatile @Nullable String lastVerifierThreadName;

  private record FailureWatch(
      @Nullable PlainFileStamp pointer,
      @Nullable DatabaseStamp catalog,
      @Nullable DatabaseStamp index) {}

  private static final class ActiveGeneration {
    final Manifest manifest;
    final LiveContext liveContext;
    final Path manifestFile;
    final Path artifactFile;
    final PlainFileStamp pointerStamp;
    final PlainFileStamp manifestStamp;
    final DatabaseStamp artifactStamp;
    final GroupedSuggestionsStore store;
    final AtomicInteger refCount = new AtomicInteger(1);
    final AtomicBoolean retired = new AtomicBoolean(false);

    ActiveGeneration(Manifest manifest, LiveContext liveContext, Path manifestFile, Path artifactFile,
                     PlainFileStamp pointerStamp, PlainFileStamp manifestStamp, DatabaseStamp artifactStamp,
                     GroupedSuggestionsStore store) {
      this.manifest = manifest;
      this.liveContext = liveContext;
      this.manifestFile = manifestFile;
      this.artifactFile = artifactFile;
      this.pointerStamp = pointerStamp;
      this.manifestStamp = manifestStamp;
      this.artifactStamp = artifactStamp;
      this.store = store;
    }

    boolean tryAcquire() {
      while (true) {
        int cur = refCount.get();
        if (cur <= 0) {
          return false;
        }
        if (refCount.compareAndSet(cur, cur + 1)) {
          return true;
        }
      }
    }

    void release() {
      if (refCount.decrementAndGet() == 0) {
        closeStoreQuietly(store);
      }
    }

    void retire() {
      if (retired.compareAndSet(false, true)) {
        release();
      }
    }
  }

  public GroupedSuggestionsReader(Path suggestionsDir, Path catalogPath, Path indexPath,
                                  CatalogSnapshotProvider provider, SearchIndexStore index,
                                  RankingConfig rankingConfig) {
    this(suggestionsDir, catalogPath, indexPath, provider, index, rankingConfig,
        GroupedSuggestionsStore.DEFAULT_MAX_CONNECTIONS);
  }

  public GroupedSuggestionsReader(Path suggestionsDir, Path catalogPath, Path indexPath,
                                  CatalogSnapshotProvider provider, SearchIndexStore index,
                                  RankingConfig rankingConfig, int maxConnections) {
    this.suggestionsDir = suggestionsDir.toAbsolutePath().normalize();
    this.generationsRoot = this.suggestionsDir.resolve(GroupedSuggestionsContract.GENERATIONS_DIR).normalize();
    this.currentPointerFile = this.suggestionsDir.resolve(GroupedSuggestionsContract.CURRENT_POINTER_FILE);
    this.catalogPath = catalogPath.toAbsolutePath().normalize();
    this.indexPath = indexPath.toAbsolutePath().normalize();
    this.provider = provider;
    this.index = index;
    this.rankingConfig = rankingConfig;
    this.maxConnections = maxConnections;
    this.verifierExecutor = Executors.newSingleThreadExecutor(runnable -> {
      Thread t = new Thread(runnable, "grouped-suggestions-verifier");
      t.setDaemon(true);
      return t;
    });
  }

  /**
   * Synchronously verifies the currently published generation off any HTTP request path (used at
   * startup and in deterministic tests). Returns {@code true} if a verified generation is active.
   */
  public boolean reloadNow() {
    if (closed.get()) {
      return false;
    }
    return verifyAndActivate();
  }

  /**
   * Serves provisional grouped suggestions for an exact literal query at a supported window
   * ({@code 10} or {@code 25}), or {@link Optional#empty()} on any miss, stale generation,
   * changed context, unavailable source, or closed reader. Never runs heavy digest verification
   * on the caller's thread.
   */
  public Optional<SearchSuggestionsResponse> lookup(String query, int limit) {
    if (closed.get() || !GroupedSuggestionsContract.ALLOWED_LIMIT_SET.contains(limit)) {
      return Optional.empty();
    }
    ActiveGeneration current = acquireActive();
    if (current == null) {
      maybeScheduleReloadFromInactive();
      return Optional.empty();
    }
    try {
      if (!isActiveStillValid(current)) {
        invalidateAndReload(current);
        return Optional.empty();
      }
      Optional<GroupedSuggestionsStore.LookupResult> found = current.store.lookup(query, limit);
      peakConnectionsObserved.accumulateAndGet(current.store.peakConnectionCount(), Math::max);
      if (found.isEmpty()) {
        return Optional.empty();
      }
      GroupedSuggestionsStore.LookupResult result = found.get();
      // A source absent from this page can still affect group eligibility and rank.
      // A periodic background sweep would let stale hits through until the next sweep.
      if (!ServingContextFingerprint.areSnapshotsUnchanged(current.liveContext.allSnapshots())
          || !isActiveStillValid(current)) {
        invalidateAndReload(current);
        return Optional.empty();
      }
      return Optional.of(new SearchSuggestionsResponse(
          true,
          GroupedSuggestionsContract.RESPONSE_MODE,
          current.manifest.generationId(),
          query,
          limit,
          result.classes(),
          result.branches()));
    } catch (SQLException | IOException | IllegalStateException e) {
      log.warn("Grouped suggestions lookup disabled active generation {} due to read failure",
          current.manifest.generationId(), e);
      invalidateAndReload(current);
      return Optional.empty();
    } finally {
      current.release();
    }
  }

  public Optional<String> activeGenerationId() {
    ActiveGeneration current = active.get();
    return current == null || closed.get() ? Optional.empty() : Optional.of(current.manifest.generationId());
  }

  public boolean isActive() {
    return activeGenerationId().isPresent();
  }

  public boolean isClosed() {
    return closed.get();
  }

  public int openConnectionCount() {
    ActiveGeneration current = active.get();
    return current == null ? 0 : current.store.openConnectionCount();
  }

  public int peakConnectionCount() {
    ActiveGeneration current = active.get();
    int curPeak = current == null ? 0 : current.store.peakConnectionCount();
    return Math.max(peakConnectionsObserved.get(), curPeak);
  }

  public long verificationRuns() {
    return verificationRuns.get();
  }

  public @Nullable String lastVerifierThreadName() {
    return lastVerifierThreadName;
  }

  /**
   * Waits for any queued background verification work to drain (intended for deterministic tests).
   */
  public void awaitIdle(long timeout, TimeUnit unit) throws InterruptedException {
    if (closed.get()) {
      return;
    }
    CountDownLatch latch = new CountDownLatch(1);
    try {
      verifierExecutor.execute(latch::countDown);
    } catch (RejectedExecutionException ignored) {
      return;
    }
    latch.await(timeout, unit);
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    ActiveGeneration previous = active.getAndSet(null);
    if (previous != null) {
      previous.retire();
    }
    verifierExecutor.shutdown();
    try {
      if (!verifierExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
        verifierExecutor.shutdownNow();
      }
    } catch (InterruptedException e) {
      verifierExecutor.shutdownNow();
      Thread.currentThread().interrupt();
    }
    // Ensure nothing published racing right before shutdown survived.
    ActiveGeneration straggler = active.getAndSet(null);
    if (straggler != null) {
      straggler.retire();
    }
  }

  private @Nullable ActiveGeneration acquireActive() {
    for (int attempt = 0; attempt < 4; attempt++) {
      ActiveGeneration current = active.get();
      if (current == null) {
        return null;
      }
      if (current.tryAcquire()) {
        return current;
      }
    }
    return null;
  }

  private boolean isActiveStillValid(ActiveGeneration current) {
    Optional<PlainFileStamp> pointer = ServingContextFingerprint.capturePlainFileStamp(currentPointerFile);
    if (pointer.isEmpty() || !pointer.get().equals(current.pointerStamp)) {
      return false;
    }
    Optional<PlainFileStamp> manifest = ServingContextFingerprint.capturePlainFileStamp(current.manifestFile);
    if (manifest.isEmpty() || !manifest.get().equals(current.manifestStamp)) {
      return false;
    }
    Optional<DatabaseStamp> artifact = ServingContextFingerprint.captureDatabaseStamp(current.artifactFile);
    if (artifact.isEmpty() || !artifact.get().equals(current.artifactStamp)) {
      return false;
    }
    return ServingContextFingerprint.isFastCheckValid(current.liveContext, catalogPath, indexPath);
  }

  private void invalidateAndReload(ActiveGeneration stale) {
    if (active.compareAndSet(stale, null)) {
      stale.retire();
    }
    lastFailureWatch = null;
    scheduleAsyncReload();
  }

  private void maybeScheduleReloadFromInactive() {
    FailureWatch now = captureFailureWatch();
    FailureWatch prev = lastFailureWatch;
    if (prev == null || !prev.equals(now)) {
      scheduleAsyncReload();
    }
  }

  private FailureWatch captureFailureWatch() {
    return new FailureWatch(
        ServingContextFingerprint.capturePlainFileStamp(currentPointerFile).orElse(null),
        ServingContextFingerprint.captureDatabaseStamp(catalogPath).orElse(null),
        ServingContextFingerprint.captureDatabaseStamp(indexPath).orElse(null));
  }

  private void scheduleAsyncReload() {
    if (closed.get()) {
      return;
    }
    if (!reloadInFlight.compareAndSet(false, true)) {
      reloadQueued.set(true);
      return;
    }
    try {
      verifierExecutor.execute(this::runBackgroundReloadLoop);
    } catch (RejectedExecutionException ignored) {
      reloadInFlight.set(false);
    }
  }

  private void runBackgroundReloadLoop() {
    try {
      do {
        reloadQueued.set(false);
        if (closed.get()) {
          return;
        }
        verifyAndActivate();
      } while (reloadQueued.get() && !closed.get());
    } finally {
      reloadInFlight.set(false);
      if (reloadQueued.compareAndSet(true, false) && !closed.get()) {
        scheduleAsyncReload();
      }
    }
  }

  private boolean verifyAndActivate() {
    synchronized (verifyLock) {
      if (closed.get()) {
        return false;
      }
      verificationRuns.incrementAndGet();
      lastVerifierThreadName = Thread.currentThread().getName();

      FailureWatch watchAtStart = captureFailureWatch();
      GroupedSuggestionsStore candidateStore = null;
      try {
        // 1. Read and validate CURRENT pointer safely.
        PlainFileStamp pointerBefore = ServingContextFingerprint.capturePlainFileStamp(currentPointerFile)
            .orElse(null);
        if (pointerBefore == null || pointerBefore.size() > 256 || Files.isSymbolicLink(currentPointerFile)) {
          disableActive(watchAtStart, "No published CURRENT generation pointer at " + currentPointerFile);
          return false;
        }
        String rawPointer = Files.readString(currentPointerFile, StandardCharsets.UTF_8).trim();
        if (!GroupedSuggestionsContract.isSafeGenerationId(rawPointer)) {
          disableActive(watchAtStart, "Unsafe generation ID in CURRENT pointer");
          return false;
        }
        Path genDir = generationsRoot.resolve(rawPointer).normalize();
        if (!genDir.startsWith(generationsRoot) || !Files.isDirectory(genDir)
            || Files.isSymbolicLink(generationsRoot) || Files.isSymbolicLink(genDir)) {
          disableActive(watchAtStart, "Published generation directory missing or outside generations root");
          return false;
        }

        // 2. Read and strictly validate manifest.json.
        Path manifestFile = genDir.resolve(GroupedSuggestionsContract.MANIFEST_FILE);
        PlainFileStamp manifestBefore = ServingContextFingerprint.capturePlainFileStamp(manifestFile)
            .orElse(null);
        if (manifestBefore == null || manifestBefore.size() > 65536 || Files.isSymbolicLink(manifestFile)) {
          disableActive(watchAtStart, "Missing manifest.json for generation " + rawPointer);
          return false;
        }
        Manifest manifest = JSON.readValue(Files.readAllBytes(manifestFile), Manifest.class);
        validateManifestBasics(manifest, rawPointer);

        // 3. Verify artifact file stamp, byte length, and full SHA-256 digest OFF request thread.
        Path artifactFile = genDir.resolve(manifest.artifactFile()).normalize();
        if (!genDir.equals(artifactFile.getParent()) || Files.isSymbolicLink(artifactFile)) {
          disableActive(watchAtStart, "Artifact file path escapes generation directory");
          return false;
        }
        DatabaseStamp artifactBefore = ServingContextFingerprint.captureDatabaseStamp(artifactFile)
            .orElse(null);
        if (artifactBefore == null) {
          disableActive(watchAtStart, "Artifact file missing, non-SQLite, or non-quiescent: " + artifactFile);
          return false;
        }
        if (artifactBefore.size() != manifest.artifactBytes()) {
          disableActive(watchAtStart, "Artifact byte length mismatch for generation " + rawPointer);
          return false;
        }
        String actualSha256 = ServingContextFingerprint.sha256File(artifactFile);
        if (!manifest.artifactSha256().equals(actualSha256)) {
          disableActive(watchAtStart, "Artifact SHA-256 digest mismatch for generation " + rawPointer);
          return false;
        }
        DatabaseStamp artifactAfterHash = ServingContextFingerprint.captureDatabaseStamp(artifactFile)
            .orElse(null);
        if (!artifactBefore.equals(artifactAfterHash)) {
          disableActive(watchAtStart, "Artifact file changed during SHA-256 verification");
          return false;
        }

        // 4. Capture live serving context from catalog, index, snapshots, visibility, and ranking config.
        LiveContext liveContext = ServingContextFingerprint.capture(
            catalogPath, indexPath, provider, index, rankingConfig);
        if (!liveContext.servingContext().equals(manifest.servingContext())) {
          disableActive(watchAtStart,
              "Generation " + rawPointer + " serving context does not match live server state");
          return false;
        }

        // 5. If already serving this exact verified generation & identical stamps, keep current store.
        ActiveGeneration existing = active.get();
        if (existing != null
            && existing.manifest.equals(manifest)
            && existing.pointerStamp.equals(pointerBefore)
            && existing.manifestStamp.equals(manifestBefore)
            && existing.artifactStamp.equals(artifactBefore)
            && existing.liveContext.catalogStamp().equals(liveContext.catalogStamp())
            && existing.liveContext.indexStamp().equals(liveContext.indexStamp())
            && ServingContextFingerprint.areSnapshotsUnchanged(existing.liveContext.allSnapshots())) {
          lastFailureWatch = null;
          return true;
        }

        // 6. Open immutable read-only SQLite store and verify schema, quick_check, metadata & payload digest.
        candidateStore = GroupedSuggestionsStore.openReadOnly(artifactFile, maxConnections);
        candidateStore.verifyIntegrity(manifest, true);

        // 7. Re-verify all stamps before atomic activation to prevent partially verified or mixed generations.
        PlainFileStamp pointerAfter = ServingContextFingerprint.capturePlainFileStamp(currentPointerFile)
            .orElse(null);
        PlainFileStamp manifestAfter = ServingContextFingerprint.capturePlainFileStamp(manifestFile)
            .orElse(null);
        DatabaseStamp artifactAfter = ServingContextFingerprint.captureDatabaseStamp(artifactFile)
            .orElse(null);
        if (!Objects.equals(pointerBefore, pointerAfter)
            || !Objects.equals(manifestBefore, manifestAfter)
            || !Objects.equals(artifactBefore, artifactAfter)
            || !ServingContextFingerprint.isFastCheckValid(liveContext, catalogPath, indexPath)
            || !ServingContextFingerprint.areSnapshotsUnchanged(liveContext.allSnapshots())) {
          closeStoreQuietly(candidateStore);
          disableActive(watchAtStart, "Files changed during generation verification");
          return false;
        }

        if (closed.get()) {
          closeStoreQuietly(candidateStore);
          return false;
        }

        ActiveGeneration next = new ActiveGeneration(
            manifest, liveContext, manifestFile, artifactFile,
            pointerBefore, manifestBefore, artifactBefore, candidateStore);
        candidateStore = null; // Ownership transferred to next.
        ActiveGeneration previous = active.getAndSet(next);
        if (previous != null) {
          previous.retire();
        }
        lastFailureWatch = null;
        log.info("Activated grouped suggestions generation {} ({} materialized, {} unsupported, {} served sources)",
            manifest.generationId(),
            manifest.counters().materializedQueries(),
            manifest.counters().unsupportedQueries(),
            manifest.servingContext().servedReleaseCount());
        return true;
      } catch (Exception e) {
        closeStoreQuietly(candidateStore);
        disableActive(watchAtStart, "Failed to verify grouped suggestions generation: " + e.getMessage());
        log.warn("Grouped suggestions verification failed; serving disabled until next valid generation", e);
        return false;
      }
    }
  }

  private void validateManifestBasics(@Nullable Manifest manifest, String expectedGenerationId)
      throws IOException {
    if (manifest == null) {
      throw new IOException("Empty manifest");
    }
    if (manifest.schemaVersion() != GroupedSuggestionsContract.SCHEMA_VERSION) {
      throw new IOException("Unsupported schemaVersion: " + manifest.schemaVersion());
    }
    if (!GroupedSuggestionsContract.FORMAT.equals(manifest.format())) {
      throw new IOException("Unsupported format: " + manifest.format());
    }
    if (!expectedGenerationId.equals(manifest.generationId())) {
      throw new IOException("Manifest generationId does not match CURRENT pointer");
    }
    if (!GroupedSuggestionsContract.ARTIFACT_FILE.equals(manifest.artifactFile())) {
      throw new IOException("Unexpected artifactFile: " + manifest.artifactFile());
    }
    if (manifest.maxGroupDepth() != GroupedSuggestionsContract.MAX_GROUP_DEPTH
        || manifest.allowedLimits() == null
        || !manifest.allowedLimits().containsAll(GroupedSuggestionsContract.ALLOWED_LIMITS)) {
      throw new IOException("Manifest allowed limits or group depth incompatible");
    }
    if (manifest.artifactBytes() <= 0
        || manifest.artifactSha256() == null || manifest.artifactSha256().length() != 64
        || manifest.payloadDigest() == null || manifest.payloadDigest().length() != 64
        || manifest.servingContext() == null) {
      throw new IOException("Manifest missing required integrity or context fields");
    }
  }

  private void disableActive(FailureWatch watch, String reason) {
    ActiveGeneration previous = active.getAndSet(null);
    if (previous != null) {
      previous.retire();
    }
    lastFailureWatch = watch;
    log.debug("Grouped suggestions inactive: {}", reason);
  }

  private static void closeStoreQuietly(@Nullable GroupedSuggestionsStore store) {
    if (store == null) {
      return;
    }
    try {
      store.close();
    } catch (SQLException e) {
      log.warn("Error closing grouped suggestions store {}", store.file(), e);
    }
  }
}
