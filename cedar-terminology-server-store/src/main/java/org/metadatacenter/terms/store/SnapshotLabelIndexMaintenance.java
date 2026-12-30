package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Targeted read-only inspection and explicit opt-in repair for standard
 * {@link SnapshotLabelIndex} companions in a CEDAR terminology store.
 *
 * <p>Inspection never writes files, creates directories, stages candidates, or creates lock files.
 * Repair operates on one named, exact {@code (acronym, versionId)} release at a time, requires a
 * fresh inspection matching the intended source byte digest, builds into an isolated same-filesystem
 * staging directory, proves FTS5 integrity and ordered search parity against a pure scan before
 * publication, preserves a recoverable prior pair across the two-file atomic rename window, verifies
 * acceptance through the ordinary {@link SnapshotStore#openForRead} reader, and never modifies the
 * snapshot SQLite bytes, {@code catalog.sqlite}, release IDs, or active {@code latest} selection.
 */
public final class SnapshotLabelIndexMaintenance {

  public static final String SCHEMA_VERSION = "cedar.snapshot-label-index.v1";
  public static final int DEFAULT_INVENTORY_LIMIT = 200;

  public static final int EXIT_OK = 0;
  public static final int EXIT_USAGE = 2;
  public static final int EXIT_REPAIRABLE = 3;
  public static final int EXIT_ACTIONABLE = 4;
  public static final int EXIT_BUSY = 5;
  public static final int EXIT_REPAIR_FAILED = 6;

  private static final String REPAIR_RUN_PREFIX = ".repair-run-";
  private static final String REPAIR_LOCK_SUFFIX = ".repair.lock";
  private static final int PARITY_CLASS_LIMIT = 25;
  private static final int PARITY_BRANCH_LIMIT = 25;
  private static final int PARITY_SMALL_LIMIT = 5;
  private static final int MAX_PARITY_QUERIES = 24;
  private static final int MAX_SPOT_CHECK_SAMPLES = 8;
  private static final Pattern ASCII_TOKEN = Pattern.compile("[A-Za-z0-9]{3,}");
  private static final Set<String> STANDARD_COMPANION_TABLES = Set.of(
      "label_trigram",
      "label_trigram_data",
      "label_trigram_idx",
      "label_trigram_docsize",
      "label_trigram_config",
      "label_trigram_content",
      "label_index_info");

  // In-JVM lock tracking complements OS advisory locks (which are per-process on POSIX).
  private static final ConcurrentHashMap<Path, String> ACTIVE_IN_JVM_LOCKS = new ConcurrentHashMap<>();

  public enum IndexStatus {
    EMBEDDED_VERIFIED("embedded_verified", true, false, false),
    INCOMPATIBLE_EMBEDDED_INDEX("incompatible_embedded_index", false, false, true),
    HEALTHY_COMPANION("healthy_companion", true, false, false),
    MISSING_PAIR("missing_pair", false, true, false),
    ORPHAN_INDEX("orphan_index", false, true, false),
    ORPHAN_MANIFEST("orphan_manifest", false, true, false),
    INVALID_MANIFEST("invalid_manifest", false, true, false),
    STALE_SOURCE_DIGEST("stale_source_digest", false, true, false),
    INCORRECT_INDEX_DIGEST("incorrect_index_digest", false, true, false),
    SOURCE_AND_INDEX_DIGEST_MISMATCH("source_and_index_digest_mismatch", false, true, false),
    INCOMPATIBLE_COMPANION("incompatible_companion", false, true, false),
    UNSUPPORTED_LABEL_PROFILE("unsupported_label_profile", false, false, true),
    INACCESSIBLE_SNAPSHOT("inaccessible_snapshot", false, false, true),
    NORMALIZED_HASH_MISMATCH("normalized_hash_mismatch", false, false, true),
    IN_PROGRESS_OR_BUSY("in_progress_or_busy", false, false, false),
    UNSAFE_PATH("unsafe_path", false, false, true),
    UNCERTAIN_CATALOG_BINDING("uncertain_catalog_binding", false, false, true),
    NOT_FOUND_IN_CATALOG("not_found_in_catalog", false, false, true),
    IDENTITY_MISMATCH("identity_mismatch", false, false, true),
    INSPECTION_ERROR("inspection_error", false, false, true);

    private final String wireName;
    private final boolean healthy;
    private final boolean repairable;
    private final boolean actionableFailure;

    IndexStatus(String wireName, boolean healthy, boolean repairable, boolean actionableFailure) {
      this.wireName = wireName;
      this.healthy = healthy;
      this.repairable = repairable;
      this.actionableFailure = actionableFailure;
    }

    public String wireName() { return wireName; }
    public boolean isHealthy() { return healthy; }
    public boolean isRepairable() { return repairable; }
    public boolean isActionableFailure() { return actionableFailure; }
  }

  public record ExpectedIdentity(
      @Nullable String sourceSha256,
      @Nullable String ontologyIri,
      @Nullable String backend,
      @Nullable String fileHash) {
    public static final ExpectedIdentity NONE = new ExpectedIdentity(null, null, null, null);
  }

  public record VerificationStats(
      @Nullable Long sourceBytes,
      long sourceBytesHashed,
      @Nullable Long companionBytes,
      long companionBytesHashed,
      @Nullable Long manifestBytes,
      long totalBytesHashed,
      long sourceHashMs,
      long companionHashMs,
      long contentHashMs,
      long totalInspectMs) {}

  public record EligibilityInfo(
      boolean eligible,
      boolean isLatest,
      boolean superseded,
      boolean nonOntologySource,
      @Nullable Integer catalogClassCount,
      int minClasses,
      List<String> reasons) {}

  public record ReleaseInspection(
      String acronym,
      String versionId,
      IndexStatus status,
      boolean healthy,
      boolean repairable,
      boolean actionable,
      String recommendedAction,
      @Nullable String ontologyName,
      @Nullable String ontologyIri,
      @Nullable String backend,
      @Nullable String declaredVersion,
      @Nullable String releasedAt,
      @Nullable String catalogFileHash,
      @Nullable String snapshotPath,
      @Nullable String companionPath,
      @Nullable String manifestPath,
      @Nullable EligibilityInfo eligibility,
      @Nullable Long snapshotConceptCount,
      @Nullable String labelProfile,
      String embeddedIndexState,
      @Nullable Boolean expectedPreferredOnly,
      @Nullable Boolean companionPreferredOnly,
      @Nullable String normalizedContentHash,
      @Nullable Boolean normalizedHashMatches,
      @Nullable String sourceSha256,
      @Nullable String manifestSourceSha256,
      @Nullable Boolean sourceDigestMatches,
      @Nullable String companionSha256,
      @Nullable String manifestCompanionSha256,
      @Nullable Boolean companionDigestMatches,
      @Nullable Boolean companionContentValid,
      @Nullable Boolean expectedIdentityMatched,
      List<String> fallbackReasons,
      List<String> warnings,
      List<String> strayArtifacts,
      VerificationStats verification,
      @Nullable String detail) {}

  public record OrphanArtifact(
      String path,
      String kind,
      long bytes,
      @Nullable String acronym,
      @Nullable String versionId,
      List<String> details) {}

  public record InspectionSummary(
      int total,
      int healthy,
      int embeddedVerified,
      int healthyCompanion,
      int repairable,
      int unsupported,
      int inProgressOrBusy,
      int actionableFailures,
      int orphanArtifacts,
      int totalEligibleBeforeLimit,
      boolean truncated,
      Map<String, Integer> byStatus,
      long totalSourceBytesHashed,
      long totalCompanionBytesHashed,
      long totalBytesHashed,
      long totalDurationMs) {}

  public record InspectionReport(
      String schemaVersion,
      String command,
      String mode,
      boolean readOnly,
      String catalog,
      int minClasses,
      @Nullable Integer limit,
      boolean includeIneligible,
      List<ReleaseInspection> releases,
      List<OrphanArtifact> orphanArtifacts,
      InspectionSummary summary,
      int exitCode) {}

  public record ParityReport(
      boolean passed,
      int queriesChecked,
      int classWindowChecks,
      int branchWindowChecks,
      int prefixChecks,
      int identifierProbes,
      int synonymProbes,
      int trigramActiveProbes,
      @Nullable String failureReason) {}

  public record PublicationSemantics(
      String twoFileWindow,
      String openReaders,
      String filesystemRequirements,
      boolean reopenRequiredForOpenReaders,
      boolean snapshotAndCatalogPreserved) {
    static PublicationSemantics standard() {
      return new PublicationSemantics(
          "Companion .fts5 and .fts5.sha256 are published via two same-filesystem atomic renames "
              + "after fsync. A reader opening in the brief gap between the two moves observes a "
              + "digest mismatch and falls back cleanly to scanning.",
          "An already-open SnapshotStore permanently disables a replaced or previously invalid "
              + "companion on stamp or digest mismatch and continues answering via scan. Existing "
              + "open stores adopt a newly repaired companion only after cache eviction/reopen or "
              + "terminology-server restart; newly opened stores adopt it immediately.",
          "Requires same-filesystem ATOMIC_MOVE support inside .label-index/. Prior pairs are "
              + "preserved via hard link when supported, with byte-copy fallback. Concurrent "
              + "maintenance uses cooperative per-target POSIX advisory FileLock plus in-JVM guards.",
          true,
          true);
    }
  }

  public record RepairResult(
      String schemaVersion,
      String command,
      boolean dryRun,
      String acronym,
      String versionId,
      String catalog,
      String outcome,
      boolean repaired,
      String recoveryStatus,
      boolean recovered,
      ReleaseInspection beforeInspection,
      @Nullable ReleaseInspection afterInspection,
      @Nullable ParityReport parity,
      PublicationSemantics publicationSemantics,
      boolean cleanedRunArtifacts,
      @Nullable String retainedRecoveryPath,
      List<String> warnings,
      @Nullable String detail,
      int exitCode) {}

  /** Deterministic test seams for concurrency and fault injection. Unused in production runs. */
  interface RepairHooks {
    RepairHooks NOOP = new RepairHooks() {};
    default void afterLockAcquired(Path stagingDir) throws IOException {}
    default void afterStagingBuilt(Path stagingFile, Path stagingManifest) throws IOException {}
    default void beforePromotion(Path stagingFile, Path stagingManifest) throws IOException {}
    default void beforeManifestMove(Path targetIndex, Path targetManifest) throws IOException {}
    default void afterPublicationBeforeVerify(Path targetIndex, Path targetManifest) throws IOException {}
  }

  private record ResolvedPaths(
      boolean safe,
      @Nullable Path sourceRealOrResolved,
      @Nullable String relativeSource,
      @Nullable Path companion,
      @Nullable String relativeCompanion,
      @Nullable Path manifest,
      @Nullable String relativeManifest,
      @Nullable String unsafeReason) {}

  private record CompanionCheck(
      boolean valid,
      @Nullable Boolean preferredOnly,
      @Nullable String failureReason) {}

  private record PriorBackup(
      boolean hadPriorIndex,
      boolean hadPriorManifest,
      Path priorIndex,
      Path priorManifest,
      @Nullable String backupMode) {}

  private SnapshotLabelIndexMaintenance() {}

  /* --------------------------------------------------------------------------------------------
   * Public inspection entry points (strictly read-only)
   * ------------------------------------------------------------------------------------------ */

  public static InspectionReport inspectRelease(
      Path catalogPath, String acronym, String versionId, ExpectedIdentity expected)
      throws IOException, SQLException {
    long started = System.nanoTime();
    Path validatedCatalog = validateCatalogFile(catalogPath);
    Path realCatalog = validatedCatalog.toRealPath();
    Path lexicalRoot = validatedCatalog.toAbsolutePath().normalize().getParent();
    Path realRoot = realCatalog.getParent();
    if (lexicalRoot == null || realRoot == null) {
      throw new IOException("Catalog has no parent directory");
    }
    try (CatalogStore catalog = openValidatedCatalog(validatedCatalog)) {
      Map<Path, List<String>> ownersByRealPath = indexCatalogFileOwners(catalog, lexicalRoot, realRoot, realCatalog);
      ReleaseInspection item = inspectOneRelease(
          catalog, realCatalog, lexicalRoot, realRoot, acronym, versionId, expected, ownersByRealPath);
      List<ReleaseInspection> releases = List.of(item);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      InspectionSummary summary = buildSummary(releases, List.of(), 1, false, elapsedMs);
      int exitCode = computeInspectionExitCode(releases, List.of());
      return new InspectionReport(
          SCHEMA_VERSION, "inspect", "exact", true, validatedCatalog.getFileName().toString(),
          SnapshotLabelIndex.MIN_CLASSES, null, true, releases, List.of(), summary, exitCode);
    }
  }

  public static InspectionReport inspectInventory(
      Path catalogPath, List<String> acronyms, int limit, boolean includeIneligible)
      throws IOException, SQLException {
    if (limit < 1) {
      throw new IllegalArgumentException("Inventory --limit must be positive");
    }
    long started = System.nanoTime();
    Path validatedCatalog = validateCatalogFile(catalogPath);
    Path realCatalog = validatedCatalog.toRealPath();
    Path lexicalRoot = validatedCatalog.toAbsolutePath().normalize().getParent();
    Path realRoot = realCatalog.getParent();
    if (lexicalRoot == null || realRoot == null) {
      throw new IOException("Catalog has no parent directory");
    }
    try (CatalogStore catalog = openValidatedCatalog(validatedCatalog)) {
      Map<Path, List<String>> ownersByRealPath = indexCatalogFileOwners(catalog, lexicalRoot, realRoot, realCatalog);
      List<String> targetAcronyms = selectInventoryAcronyms(catalog, acronyms);
      List<ReleaseInspection> releases = new ArrayList<>();
      Set<String> missingAcronyms = new LinkedHashSet<>();
      List<ReleaseKey> selectedSnapshots = new ArrayList<>();
      for (String acronym : targetAcronyms) {
        if (!catalog.hasOntologySource(acronym)) {
          missingAcronyms.add(acronym);
          continue;
        }
        try {
          selectedSnapshots.addAll(selectInventoryReleases(catalog, acronym, includeIneligible));
        } catch (InvalidPathException unreadableRow) {
          // A release of this acronym stores a file_path no filesystem accepts, so its catalog rows
          // cannot be read or filtered by eligibility. Inspect each one, which reports the bad row.
          for (CatalogStore.SnapshotBinding binding : catalog.allSnapshotBindings()) {
            if (SourceKey.DEFAULT_SYSTEM.equals(binding.sourceSystem()) && acronym.equals(binding.acronym())) {
              selectedSnapshots.add(new ReleaseKey(binding.acronym(), binding.versionId()));
            }
          }
        }
      }
      selectedSnapshots.sort(Comparator.comparing(ReleaseKey::acronym).thenComparing(ReleaseKey::versionId));
      int totalBeforeLimit = selectedSnapshots.size() + missingAcronyms.size();
      boolean truncated = totalBeforeLimit > limit;
      int remaining = limit;
      for (String missingAcronym : missingAcronyms) {
        if (remaining <= 0) break;
        remaining--;
        releases.add(missingAcronymRecord(missingAcronym));
      }
      for (ReleaseKey snap : selectedSnapshots) {
        if (remaining <= 0) break;
        remaining--;
        try {
          releases.add(inspectOneRelease(
              catalog, realCatalog, lexicalRoot, realRoot,
              snap.acronym(), snap.versionId(), ExpectedIdentity.NONE, ownersByRealPath));
        } catch (Exception failure) {
          // Inspecting one bad release must never abort the rest of the inventory.
          releases.add(inspectionErrorRecord(snap.acronym(), snap.versionId(), failure));
        }
      }
      releases.sort(Comparator.comparing(ReleaseInspection::acronym)
          .thenComparing(ReleaseInspection::versionId));
      List<OrphanArtifact> orphans = scanLabelIndexArtifacts(
          catalog, targetAcronyms, lexicalRoot, realRoot, realCatalog, includeIneligible);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      InspectionSummary summary = buildSummary(releases, orphans, totalBeforeLimit, truncated, elapsedMs);
      int exitCode = computeInspectionExitCode(releases, orphans);
      return new InspectionReport(
          SCHEMA_VERSION, "inspect", "inventory", true, validatedCatalog.getFileName().toString(),
          SnapshotLabelIndex.MIN_CLASSES, limit, includeIneligible, releases, orphans, summary, exitCode);
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Public repair entry points (explicit opt-in for one exact release)
   * ------------------------------------------------------------------------------------------ */

  public static RepairResult repairRelease(
      Path catalogPath,
      String acronym,
      String versionId,
      ExpectedIdentity expected,
      boolean apply,
      boolean allowIneligible)
      throws IOException, SQLException {
    return repairRelease(catalogPath, acronym, versionId, expected, apply, allowIneligible, RepairHooks.NOOP);
  }

  static RepairResult repairRelease(
      Path catalogPath,
      String acronym,
      String versionId,
      ExpectedIdentity expected,
      boolean apply,
      boolean allowIneligible,
      RepairHooks hooks)
      throws IOException, SQLException {
    List<String> leftoverRunArtifacts = new ArrayList<>(1);
    RepairResult result = repairReleaseOnce(
        catalogPath, acronym, versionId, expected, apply, allowIneligible, hooks, leftoverRunArtifacts);
    if (leftoverRunArtifacts.isEmpty()) {
      return result;
    }
    // The result was settled before the run's staging directory was removed, so it claims a
    // cleanup that did not happen. Correct the claim and name each directory left behind.
    List<String> warnings = new ArrayList<>(result.warnings());
    for (String leftover : leftoverRunArtifacts) {
      warnings.add("run_artifacts_not_removed: " + leftover);
    }
    return new RepairResult(
        result.schemaVersion(), result.command(), result.dryRun(), result.acronym(), result.versionId(),
        result.catalog(), result.outcome(), result.repaired(), result.recoveryStatus(), result.recovered(),
        result.beforeInspection(), result.afterInspection(), result.parity(), result.publicationSemantics(),
        false, result.retainedRecoveryPath(), List.copyOf(warnings), result.detail(), result.exitCode());
  }

  /**
   * One repair attempt. The run's own staging directory is removed on the way out; a directory that
   * cannot be removed is added to {@code leftoverRunArtifacts}, relative to the catalog root.
   */
  private static RepairResult repairReleaseOnce(
      Path catalogPath,
      String acronym,
      String versionId,
      ExpectedIdentity expected,
      boolean apply,
      boolean allowIneligible,
      RepairHooks hooks,
      List<String> leftoverRunArtifacts)
      throws IOException, SQLException {
    Path validatedCatalog = validateCatalogFile(catalogPath);
    Path realCatalog = validatedCatalog.toRealPath();
    Path lexicalRoot = validatedCatalog.toAbsolutePath().normalize().getParent();
    Path realRoot = realCatalog.getParent();
    if (lexicalRoot == null || realRoot == null) {
      throw new IOException("Catalog has no parent directory");
    }
    String catalogDisplay = validatedCatalog.getFileName().toString();

    SnapshotLabelIndex.Stamp catalogStamp = SnapshotLabelIndex.Stamp.of(realCatalog);
    // 1. Fresh read-only inspection BEFORE creating any directory, lock, or temp file.
    ReleaseInspection before;
    ResolvedPaths resolved;
    try (CatalogStore catalog = openValidatedCatalog(validatedCatalog)) {
      Map<Path, List<String>> ownersByRealPath = indexCatalogFileOwners(catalog, lexicalRoot, realRoot, realCatalog);
      before = inspectOneRelease(
          catalog, realCatalog, lexicalRoot, realRoot, acronym, versionId, expected, ownersByRealPath);
      resolved = resolveCatalogSnapshotPaths(catalog, acronym, versionId, lexicalRoot, realRoot, realCatalog);
    }

    // 2. Check refusal / idempotence / dry-run rules before mutating anything.
    String refusal = checkRepairPreconditions(before, expected, apply, allowIneligible);
    if (refusal != null) {
      int code = before.status() == IndexStatus.IN_PROGRESS_OR_BUSY ? EXIT_BUSY : EXIT_ACTIONABLE;
      return new RepairResult(
          SCHEMA_VERSION, "repair", !apply, acronym, versionId, catalogDisplay,
          "refused", false, "not_needed", true, before, null, null,
          PublicationSemantics.standard(), true, null, before.warnings(), refusal, code);
    }

    if (before.status() == IndexStatus.HEALTHY_COMPANION) {
      return new RepairResult(
          SCHEMA_VERSION, "repair", !apply, acronym, versionId, catalogDisplay,
          "already_healthy", false, "not_needed", true, before, before, null,
          PublicationSemantics.standard(), true, null, before.warnings(),
          "Companion is already verified and healthy; no writes performed.", EXIT_OK);
    }

    if (!apply) {
      return new RepairResult(
          SCHEMA_VERSION, "repair", true, acronym, versionId, catalogDisplay,
          "dry_run_repairable", false, "not_needed", true, before, null, null,
          PublicationSemantics.standard(), true, null, before.warnings(),
          "Dry run only; pass --apply with --expected-source-sha256 " + before.sourceSha256() + " to repair.",
          EXIT_REPAIRABLE);
    }

    // At this point --apply is true, preconditions passed, and paths are verified safe.
    Path source = Objects.requireNonNull(resolved.sourceRealOrResolved());
    Path targetIndex = Objects.requireNonNull(resolved.companion());
    Path targetManifest = Objects.requireNonNull(resolved.manifest());
    Path indexDir = Objects.requireNonNull(targetIndex.getParent());
    String expectedSourceSha = Objects.requireNonNull(before.sourceSha256());

    // Re-verify .label-index is a real directory, or absent, before reading anything inside it or
    // creating it: a symlink or a regular file there is refused rather than followed or failed on.
    if (!isAbsentOrDirectory(indexDir)) {
      return new RepairResult(
          SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
          "refused", false, "not_needed", true, before, null, null,
          PublicationSemantics.standard(), true, null, before.warnings(),
          "Companion directory path is unsafe or not a directory", EXIT_ACTIONABLE);
    }
    var priorIndexStamp = fileStamp(targetIndex);
    var priorManifestStamp = fileStamp(targetManifest);

    SnapshotLabelIndex.Stamp beforeStamp;
    try {
      beforeStamp = SnapshotLabelIndex.Stamp.of(source);
    } catch (IOException changed) {
      return new RepairResult(
          SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
          "refused", false, "not_needed", true, before, null, null,
          PublicationSemantics.standard(), true, null, before.warnings(),
          "Snapshot is no longer a closed standalone SQLite file: " + changed.getMessage(), EXIT_BUSY);
    }

    Files.createDirectories(indexDir);
    if (!indexDir.toRealPath().startsWith(realRoot)) {
      return new RepairResult(
          SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
          "refused", false, "not_needed", true, before, null, null,
          PublicationSemantics.standard(), true, null, before.warnings(),
          "Companion directory resolved outside catalog root", EXIT_ACTIONABLE);
    }

    String runId = UUID.randomUUID().toString();
    Path lockPath = lockFileFor(targetIndex);
    Path canonicalLockKey = canonicalLockKey(targetIndex);

    // 3. Acquire exclusive per-target maintenance lock (both in-JVM and OS advisory).
    if (ACTIVE_IN_JVM_LOCKS.putIfAbsent(canonicalLockKey, runId) != null) {
      return new RepairResult(
          SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
          "busy_concurrent_maintenance", false, "not_needed", true, before, null, null,
          PublicationSemantics.standard(), true, null, before.warnings(),
          "Another maintenance run in this process already holds the lock for this companion.", EXIT_BUSY);
    }

    FileChannel lockChannel = null;
    FileLock fileLock = null;
    Path stagingDir = null;
    boolean keepStagingForManualRecovery = false;
    List<String> warnings = new ArrayList<>(before.warnings());
    try {
      if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)
          && !Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS)) {
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "refused", false, "not_needed", true, before, null, null,
            PublicationSemantics.standard(), true, null, warnings,
            "Lock path is not a regular file; refusing to proceed.", EXIT_ACTIONABLE);
      }
      lockChannel = FileChannel.open(lockPath,
          StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
      try {
        fileLock = lockChannel.tryLock();
      } catch (OverlappingFileLockException overlap) {
        fileLock = null;
      }
      if (fileLock == null) {
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "busy_concurrent_maintenance", false, "not_needed", true, before, null, null,
            PublicationSemantics.standard(), true, null, warnings,
            "Another process currently holds the maintenance lock for this companion.", EXIT_BUSY);
      }
      if (!Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "busy_concurrent_maintenance", false, "not_needed", true, before, null, null,
            PublicationSemantics.standard(), true, null, warnings,
            "Maintenance lock file was replaced concurrently.", EXIT_BUSY);
      }
      // A persistent, empty lock has a stable inode for all competing processes. Never
      // truncate or unlink a pre-existing file, which could alias a catalog or snapshot.
      if (lockChannel.size() != 0) {
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "refused", false, "not_needed", true, before, null, null,
            PublicationSemantics.standard(), true, null, warnings,
            "Unexpected nonempty maintenance lock file.", EXIT_ACTIONABLE);
      }

      // 4. Create isolated per-run staging directory owned exclusively by this run.
      stagingDir = Files.createDirectory(indexDir.resolve(REPAIR_RUN_PREFIX + runId));
      hooks.afterLockAcquired(stagingDir);

      // 5. Recheck source/catalog/sidecars under lock before doing build work.
      String underLockMismatch = recheckIdentityBeforeWork(
          validatedCatalog, realCatalog, lexicalRoot, realRoot,
          acronym, versionId, source, targetIndex, targetManifest, beforeStamp, expectedSourceSha);
      if (underLockMismatch != null) {
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "refused", false, "not_needed", true, before, null, null,
            PublicationSemantics.standard(), true, null, warnings, underLockMismatch, EXIT_ACTIONABLE);
      }

      // 6. Build standard companion in isolated staging via shared production helper.
      Path stagingIndex = stagingDir.resolve("candidate.fts5");
      Path stagingManifest = SnapshotLabelIndex.manifestFor(stagingIndex);
      SnapshotLabelIndex.HashedFile stagedHash;
      try {
        stagedHash = SnapshotLabelIndex.buildCandidate(
            source, stagingIndex, stagingManifest, beforeStamp, expectedSourceSha);
      } catch (IOException | SQLException buildFailure) {
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "build_failed", false, "not_needed", true, before, null, null,
            PublicationSemantics.standard(), true, null, warnings,
            "Failed to build and verify candidate companion in staging: " + buildFailure.getMessage(),
            EXIT_REPAIR_FAILED);
      }

      hooks.afterStagingBuilt(stagingIndex, stagingManifest);

      String changedAfterBuild = recheckIdentityBeforeWork(
          validatedCatalog, realCatalog, lexicalRoot, realRoot,
          acronym, versionId, source, targetIndex, targetManifest, beforeStamp, expectedSourceSha);
      if (changedAfterBuild != null) {
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "refused_changed_before_promotion", false, "not_needed", true, before, null, null,
            PublicationSemantics.standard(), true, null, warnings, changedAfterBuild, EXIT_ACTIONABLE);
      }

      // 7. Verify staged candidate's schema, preferred_only, and ordered search parity against scan.
      boolean expectedPreferredOnly = Boolean.TRUE.equals(before.expectedPreferredOnly());
      CompanionCheck stagedSchema = inspectCompanionContent(source, stagingIndex, expectedPreferredOnly, false);
      if (!stagedSchema.valid()) {
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "candidate_verification_failed", false, "not_needed", true, before, null, null,
            PublicationSemantics.standard(), true, null, warnings,
            "Staged companion failed verification: " + stagedSchema.failureReason(), EXIT_REPAIR_FAILED);
      }

      ParityReport parity = proveSearchParity(source, stagingIndex);
      if (!parity.passed()) {
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "parity_mismatch", false, "not_needed", true, before, null, parity,
            PublicationSemantics.standard(), true, null, warnings,
            "Staged companion failed ordered search parity against scan: " + parity.failureReason(),
            EXIT_REPAIR_FAILED);
      }

      hooks.beforePromotion(stagingIndex, stagingManifest);

      // 8. Immediate pre-promotion identity recheck (catalog, source bytes, normalized content hash, candidate).
      String prePromoteError = recheckIdentityBeforePromotion(
          validatedCatalog, realCatalog, lexicalRoot, realRoot,
          acronym, versionId, source, targetIndex, targetManifest,
          beforeStamp, expectedSourceSha, stagingIndex, stagingManifest, stagedHash.sha256());
      if (!catalogStamp.equals(SnapshotLabelIndex.Stamp.of(validatedCatalog))
          || !Objects.equals(priorIndexStamp, fileStamp(targetIndex))
          || !Objects.equals(priorManifestStamp, fileStamp(targetManifest))) {
        prePromoteError = "Catalog or companion changed during repair.";
      }
      if (prePromoteError != null) {
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "refused_changed_before_promotion", false, "not_needed", true, before, null, parity,
            PublicationSemantics.standard(), true, null, warnings, prePromoteError, EXIT_ACTIONABLE);
      }

      // 9. Preserve recoverable prior pair (if any) without removing live files before promotion.
      Path priorDir = Files.createDirectory(stagingDir.resolve("prior"));
      PriorBackup prior = preservePriorPair(targetIndex, targetManifest, priorDir);
      if (prior.backupMode() != null && "copy".equals(prior.backupMode())) {
        warnings.add("prior_pair_preserved_via_copy");
      }

      // 10. Publish safely across the two-file atomic rename window, with automatic recovery.
      boolean indexMoved = false;
      boolean manifestMoved = false;
      ReleaseInspection after;
      try {
        moveAtomic(stagingIndex, targetIndex);
        indexMoved = true;
        hooks.beforeManifestMove(targetIndex, targetManifest);
        moveAtomic(stagingManifest, targetManifest);
        manifestMoved = true;
        fsyncDirectoryBestEffort(indexDir);

        hooks.afterPublicationBeforeVerify(targetIndex, targetManifest);

        // 11. Verify final acceptance through the ordinary SnapshotStore.openForRead reader.
        verifyPublishedReader(source, expectedSourceSha, versionId);

        // The catalog can become unavailable even after the ordinary reader succeeds.
        // Keep both backups until the final inspection has also succeeded.
        try (CatalogStore catalog = openValidatedCatalog(validatedCatalog)) {
          var owners = indexCatalogFileOwners(catalog, lexicalRoot, realRoot, realCatalog);
          after = inspectOneRelease(catalog, realCatalog, lexicalRoot, realRoot, acronym,
              versionId, expected, owners, runId);
        }
        if (!catalogStamp.equals(SnapshotLabelIndex.Stamp.of(validatedCatalog))
            || after.status() != IndexStatus.HEALTHY_COMPANION) {
          throw new IOException("Post-publication catalog or inspection changed: " + after.status().wireName());
        }
      } catch (Exception publishOrVerifyError) {
        String recoveryDetail;
        boolean recovered;
        try {
          recoveryDetail = restorePriorPair(prior, targetIndex, targetManifest, indexMoved, manifestMoved);
          fsyncDirectoryBestEffort(indexDir);
          recovered = true;
        } catch (IOException recoveryError) {
          keepStagingForManualRecovery = true;
          recoveryDetail = "recovery_failed_prior_retained";
          recovered = false;
          warnings.add("automatic_recovery_failed: " + recoveryError.getMessage());
        }
        String retained = keepStagingForManualRecovery ? relativizeSafe(realRoot, priorDir) : null;
        ReleaseInspection afterFailure = null;
        try (CatalogStore catalog = openValidatedCatalog(validatedCatalog)) {
          Map<Path, List<String>> ownersByRealPath = indexCatalogFileOwners(catalog, lexicalRoot, realRoot, realCatalog);
          afterFailure = inspectOneRelease(
              catalog, realCatalog, lexicalRoot, realRoot, acronym, versionId,
              ExpectedIdentity.NONE, ownersByRealPath, runId);
        } catch (Exception ignored) {
          // Best-effort post-rollback inspection.
        }
        return new RepairResult(
            SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
            "publication_failed", false, recoveryDetail, recovered, before, afterFailure, parity,
            PublicationSemantics.standard(), !keepStagingForManualRecovery, retained, warnings,
            "Publication or final reader verification failed: " + publishOrVerifyError.getMessage(),
            EXIT_REPAIR_FAILED);
      }

      return new RepairResult(
          SCHEMA_VERSION, "repair", false, acronym, versionId, catalogDisplay,
          "repaired", true, "not_needed", true, before, after, parity,
          PublicationSemantics.standard(), true, null, warnings,
          "Rebuilt, verified parity against scan, published atomically, and verified ordinary reader acceptance.",
          EXIT_OK);
    } finally {
      // Only this run’s staging directory belongs to us.
      if (stagingDir != null && !keepStagingForManualRecovery && !deleteTree(stagingDir)) {
        leftoverRunArtifacts.add(relativizeSafe(realRoot, stagingDir));
      }
      if (fileLock != null) {
        try {
          fileLock.release();
        } catch (IOException ignored) {
          // Closing the channel below also releases the lock.
        }
      }
      if (lockChannel != null) {
        try {
          lockChannel.close();
        } catch (IOException ignored) {
          // Best-effort cleanup; the maintenance outcome is already decided.
        }
      }
      ACTIVE_IN_JVM_LOCKS.remove(canonicalLockKey, runId);
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Core read-only inspection logic
   * ------------------------------------------------------------------------------------------ */

  private static ReleaseInspection inspectOneRelease(
      CatalogStore catalog,
      Path realCatalog,
      Path lexicalRoot,
      Path realRoot,
      String acronym,
      String versionId,
      ExpectedIdentity expected,
      Map<Path, List<String>> ownersByRealPath) throws SQLException {
    return inspectOneRelease(catalog, realCatalog, lexicalRoot, realRoot,
        acronym, versionId, expected, ownersByRealPath, null);
  }

  private static ReleaseInspection inspectOneRelease(
      CatalogStore catalog,
      Path realCatalog,
      Path lexicalRoot,
      Path realRoot,
      String acronym,
      String versionId,
      ExpectedIdentity expected,
      Map<Path, List<String>> ownersByRealPath,
      @Nullable String ownedRunId) throws SQLException {
    long started = System.nanoTime();
    try {
      return inspectResolvableRelease(catalog, realCatalog, lexicalRoot, realRoot,
          acronym, versionId, expected, ownersByRealPath, ownedRunId, started);
    } catch (InvalidPathException invalid) {
      // The catalog resolves every snapshot row it reads to a filesystem path, so a stored file_path
      // no filesystem accepts (a NUL byte, say) fails the read rather than reaching the safe-path
      // checks. Report it as the unsafe path it is.
      ResolvedPaths own = resolveCatalogSnapshotPaths(catalog, acronym, versionId, lexicalRoot, realRoot, realCatalog);
      String detail = own.safe()
          ? "Another catalog release of " + acronym + " has a file_path that is not a valid filesystem path ("
              + invalid.getReason() + "), so this release's catalog binding cannot be read."
          : Objects.requireNonNullElse(own.unsafeReason(), "Catalog snapshot file_path is not a valid filesystem path.");
      return unsafeCatalogPathRecord(acronym, versionId, detail, started);
    }
  }

  private static ReleaseInspection inspectResolvableRelease(
      CatalogStore catalog,
      Path realCatalog,
      Path lexicalRoot,
      Path realRoot,
      String acronym,
      String versionId,
      ExpectedIdentity expected,
      Map<Path, List<String>> ownersByRealPath,
      @Nullable String ownedRunId,
      long started) throws SQLException {
    List<String> warnings = new ArrayList<>();
    List<String> strayArtifacts = new ArrayList<>();

    // Exact (acronym, versionId) lookup ONLY. Never substitute latest, tag, date, or declaredVersion.
    Optional<CatalogStore.SnapshotInfo> infoOpt = catalog.resolveVersion(acronym, versionId);
    if (infoOpt.isEmpty()) {
      return new ReleaseInspection(
          acronym, versionId, IndexStatus.NOT_FOUND_IN_CATALOG,
          false, false, true, "verify_catalog_acronym_and_version",
          null, null, null, null, null, null, null, null, null,
          null, null, null, "unknown", null, null,
          null, null, null, null, null, null, null, null, null, null,
          List.of("not_found_in_catalog"), warnings, strayArtifacts,
          emptyVerification(started),
          "Exact release " + acronym + "@" + versionId + " not found in catalog (never substitutes latest).");
    }

    CatalogStore.SnapshotInfo info = infoOpt.get();
    boolean hasSource = catalog.hasOntologySource(acronym);
    Optional<CatalogStore.SnapshotIdentity> identityOpt = catalog.snapshotIdentity(acronym, versionId);
    Optional<CatalogStore.SnapshotProvenance> provOpt = catalog.snapshotProvenance(versionId, acronym);
    String ontologyName = identityOpt.map(CatalogStore.SnapshotIdentity::name).orElse(null);
    String ontologyIri = identityOpt.map(CatalogStore.SnapshotIdentity::iri).orElse(null);
    String rawNamespace = identityOpt.map(CatalogStore.SnapshotIdentity::rawNamespace).orElse(null);
    String backend = provOpt.map(CatalogStore.SnapshotProvenance::backend).orElse(null);

    boolean nonOntology = catalog.isNonOntologySource(acronym);
    Optional<CatalogStore.SnapshotInfo> latestOpt = catalog.resolveLatest(acronym);
    boolean isLatest = latestOpt.map(s -> versionId.equals(s.versionId())).orElse(false);
    boolean superseded = catalog.isSuperseded(versionId, acronym);
    EligibilityInfo eligibility = computeEligibility(info, isLatest, superseded, nonOntology);

    if (!hasSource) {
      return earlyReleaseRecord(
          info, ontologyName, ontologyIri, backend, null, null, null, eligibility,
          IndexStatus.UNCERTAIN_CATALOG_BINDING, "repair_catalog_ontology_source",
          List.of("uncertain_catalog_binding"), warnings, strayArtifacts,
          emptyVerification(started), "Snapshot row has no matching ontology_source entry for " + acronym + ".");
    }
    if (ontologyIri != null && rawNamespace != null && !rawNamespace.isBlank()) {
      String canonical = OntologyIri.canonical(rawNamespace);
      if (canonical != null && !canonical.equals(ontologyIri)) {
        return earlyReleaseRecord(
            info, ontologyName, ontologyIri, backend, null, null, null, eligibility,
            IndexStatus.UNCERTAIN_CATALOG_BINDING, "verify_catalog_snapshot_identity",
            List.of("uncertain_catalog_binding"), warnings, strayArtifacts,
            emptyVerification(started),
            "Catalog snapshot_identity IRI disagrees with canonical raw_namespace.");
      }
    }

    // Check optional catalog-level expected authority/identity guards early.
    String catalogIdentityError = checkCatalogIdentityGuards(expected, ontologyIri, backend, info.fileHash());

    ResolvedPaths paths = resolveCatalogSnapshotPaths(catalog, acronym, versionId, lexicalRoot, realRoot, realCatalog);
    if (!paths.safe()) {
      return earlyReleaseRecord(
          info, ontologyName, ontologyIri, backend,
          paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(), eligibility,
          IndexStatus.UNSAFE_PATH, "verify_catalog_file_path",
          List.of("unsafe_path"), warnings, strayArtifacts,
          emptyVerification(started), paths.unsafeReason());
    }

    Path source = Objects.requireNonNull(paths.sourceRealOrResolved());
    Path companion = Objects.requireNonNull(paths.companion());
    Path manifest = Objects.requireNonNull(paths.manifest());

    // Check uncertain catalog binding: multiple distinct catalog rows mapping to same physical file.
    Path ownerKey = canonicalKeyBestEffort(source);
    List<String> owners = ownersByRealPath.getOrDefault(ownerKey, List.of());
    if (owners.size() > 1) {
      return earlyReleaseRecord(
          info, ontologyName, ontologyIri, backend,
          paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(), eligibility,
          IndexStatus.UNCERTAIN_CATALOG_BINDING, "resolve_duplicate_catalog_file_binding",
          List.of("uncertain_catalog_binding"), warnings, strayArtifacts,
          emptyVerification(started),
          "Multiple catalog entries resolve to the same snapshot file: " + String.join(", ", owners));
    }
    // Also check if another catalog entry's companion path collides (e.g. case-insensitive volume).
    Path companionOwnerKey = canonicalKeyBestEffort(companion);
    List<String> companionOwners = ownersByRealPath.getOrDefault(companionOwnerKey, List.of());
    if (companionOwners.size() > 1 || ownersByRealPath.getOrDefault(canonicalKeyBestEffort(manifest), List.of()).size() > 1) {
      return earlyReleaseRecord(
          info, ontologyName, ontologyIri, backend,
          paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(), eligibility,
          IndexStatus.UNCERTAIN_CATALOG_BINDING, "resolve_companion_path_collision",
          List.of("uncertain_catalog_binding"), warnings, strayArtifacts,
          emptyVerification(started),
          "Multiple catalog entries collide on the same companion path: " + String.join(", ", companionOwners));
    }

    // Check snapshot accessibility without modifying anything.
    if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
      return earlyReleaseRecord(
          info, ontologyName, ontologyIri, backend,
          paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(), eligibility,
          IndexStatus.INACCESSIBLE_SNAPSHOT, "restore_missing_snapshot_file",
          List.of("inaccessible_snapshot"), warnings, strayArtifacts,
          emptyVerification(started), "Snapshot file does not exist.");
    }
    BasicFileAttributes sourceAttrs;
    try {
      sourceAttrs = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (IOException unreadable) {
      return earlyReleaseRecord(
          info, ontologyName, ontologyIri, backend,
          paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(), eligibility,
          IndexStatus.INACCESSIBLE_SNAPSHOT, "check_snapshot_permissions",
          List.of("inaccessible_snapshot"), warnings, strayArtifacts,
          emptyVerification(started), "Cannot read snapshot attributes: " + unreadable.getMessage());
    }
    if (!sourceAttrs.isRegularFile() || sourceAttrs.size() == 0 || !Files.isReadable(source)) {
      return earlyReleaseRecord(
          info, ontologyName, ontologyIri, backend,
          paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(), eligibility,
          IndexStatus.INACCESSIBLE_SNAPSHOT, "restore_valid_snapshot_file",
          List.of("inaccessible_snapshot"), warnings, strayArtifacts,
          emptyVerification(started),
          !sourceAttrs.isRegularFile() ? "Snapshot path is not a regular file."
              : sourceAttrs.size() == 0 ? "Snapshot file is empty (0 bytes)."
              : "Snapshot file is not readable.");
    }
    long sourceBytes = sourceAttrs.size();

    // Detect in-progress / busy inputs strictly read-only (no lock files created).
    String busyReason = detectBusyOrInProgress(source, companion, realRoot, strayArtifacts, ownedRunId);
    if (busyReason != null) {
      return earlyReleaseRecord(
          info, ontologyName, ontologyIri, backend,
          paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(), eligibility,
          IndexStatus.IN_PROGRESS_OR_BUSY, "wait_for_active_writer_or_recover_journal",
          List.of("in_progress_or_busy"), warnings, strayArtifacts,
          new VerificationStats(sourceBytes, 0, sizeIfRegular(companion), 0, sizeIfRegular(manifest),
              0, 0, 0, 0, elapsedMillis(started)),
          busyReason);
    }

    // Hash snapshot bytes (verify source bytes and account for verification cost).
    SnapshotLabelIndex.HashedFile sourceHash;
    try {
      sourceHash = SnapshotLabelIndex.hashWithStats(source);
    } catch (IOException unreadable) {
      return earlyReleaseRecord(
          info, ontologyName, ontologyIri, backend,
          paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(), eligibility,
          IndexStatus.INACCESSIBLE_SNAPSHOT, "check_snapshot_readability",
          List.of("inaccessible_snapshot"), warnings, strayArtifacts,
          new VerificationStats(sourceBytes, 0, sizeIfRegular(companion), 0, sizeIfRegular(manifest),
              0, 0, 0, 0, elapsedMillis(started)),
          "Failed to hash snapshot file: " + unreadable.getMessage());
    }

    // Inspect snapshot SQLite tables, normalized content hash, label profile, and embedded index.
    Long conceptCount = null;
    String labelProfile = null;
    String embeddedIndexState = "absent";
    Boolean expectedPreferredOnly = null;
    String computedNormalizedHash = null;
    Boolean normalizedHashMatches = null;
    long contentHashMs = 0;
    boolean embeddedValid = false;
    String embeddedError = null;

    try (Connection rawSnap = openReadOnlySqlite(source)) {
      if (!hasCoreSnapshotTables(rawSnap)) {
        return new ReleaseInspection(
            info.acronym(), info.versionId(), IndexStatus.INACCESSIBLE_SNAPSHOT,
            false, false, true, "restore_valid_snapshot_file",
            ontologyName, ontologyIri, backend, info.declaredVersion(), info.releasedAt(), info.fileHash(),
            paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(),
            eligibility, null, null, "unknown", null, null,
            null, null, sourceHash.sha256(), null, null, null, null, null, null,
            checkExpectedSourceSha(expected, sourceHash.sha256(), catalogIdentityError),
            List.of("inaccessible_snapshot"), warnings, strayArtifacts,
            new VerificationStats(sourceBytes, sourceHash.bytes(), sizeIfRegular(companion), 0,
                sizeIfRegular(manifest), sourceHash.bytes(), sourceHash.elapsedMillis(), 0, 0,
                elapsedMillis(started)),
            "Snapshot database is missing required core tables (concept, edge, relation, closure, root, meta).");
      }
      labelProfile = classifyLabelProfile(rawSnap);
    } catch (SQLException sqlError) {
      IndexStatus status = isBusySql(sqlError) ? IndexStatus.IN_PROGRESS_OR_BUSY : IndexStatus.INACCESSIBLE_SNAPSHOT;
      return new ReleaseInspection(
          info.acronym(), info.versionId(), status,
          false, false, status.isActionableFailure(),
          status == IndexStatus.IN_PROGRESS_OR_BUSY ? "retry_when_snapshot_idle" : "restore_corrupt_snapshot_file",
          ontologyName, ontologyIri, backend, info.declaredVersion(), info.releasedAt(), info.fileHash(),
          paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(),
          eligibility, null, null, "unknown", null, null,
          null, null, sourceHash.sha256(), null, null, null, null, null, null,
          checkExpectedSourceSha(expected, sourceHash.sha256(), catalogIdentityError),
          List.of(status.wireName()), warnings, strayArtifacts,
          new VerificationStats(sourceBytes, sourceHash.bytes(), sizeIfRegular(companion), 0,
              sizeIfRegular(manifest), sourceHash.bytes(), sourceHash.elapsedMillis(), 0, 0,
              elapsedMillis(started)),
          "Snapshot SQLite open or schema check failed: " + sqlError.getMessage());
    }

    try (SnapshotStore store = SnapshotStore.openForReadWithCompanion(source.toString(), null)) {
      conceptCount = store.conceptCount();
      boolean hashAllNames = "true".equals(store.getMeta(SnapshotStore.HASH_ALL_NAMES).orElse(null));
      if (hashAllNames && !"supported".equals(labelProfile)) {
        // HASH_ALL_NAMES requires the label table to compute normalizedContentHash.
        return new ReleaseInspection(
            info.acronym(), info.versionId(), IndexStatus.UNSUPPORTED_LABEL_PROFILE,
            false, false, true, "unsupported_label_schema",
            ontologyName, ontologyIri, backend, info.declaredVersion(), info.releasedAt(), info.fileHash(),
            paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(),
            eligibility, conceptCount, labelProfile, "unknown", null, null,
            null, null, sourceHash.sha256(), null, null, null, null, null, null,
            checkExpectedSourceSha(expected, sourceHash.sha256(), catalogIdentityError),
            List.of("unsupported_label_profile"), warnings, strayArtifacts,
            new VerificationStats(sourceBytes, sourceHash.bytes(), sizeIfRegular(companion), 0,
                sizeIfRegular(manifest), sourceHash.bytes(), sourceHash.elapsedMillis(), 0, 0,
                elapsedMillis(started)),
            "Snapshot declares content_hash_all_names=true but has unsupported label profile (" + labelProfile + ").");
      }
      long hashStart = System.nanoTime();
      computedNormalizedHash = store.normalizedContentHash(true);
      contentHashMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - hashStart);
      normalizedHashMatches = info.versionId().equals(computedNormalizedHash);

      if ("supported".equals(labelProfile)) {
        expectedPreferredOnly = store.hasPreferredOnlyLabels();
        labelProfile = expectedPreferredOnly ? "preferred_only" : "multi_name";
      }
      if (store.hasEmbeddedLabelIndex()) {
        embeddedIndexState = "ready";
        CompanionCheck embeddedCheck = inspectEmbeddedIndex(source, Boolean.TRUE.equals(expectedPreferredOnly));
        embeddedValid = embeddedCheck.valid();
        embeddedError = embeddedCheck.failureReason();
      } else if (store.hasEmbeddedLabelTable()) {
        embeddedIndexState = "invalidated";
        warnings.add("embedded_label_index_invalidated");
      }
    } catch (SQLException sqlError) {
      IndexStatus status = isBusySql(sqlError) ? IndexStatus.IN_PROGRESS_OR_BUSY : IndexStatus.INACCESSIBLE_SNAPSHOT;
      return new ReleaseInspection(
          info.acronym(), info.versionId(), status,
          false, false, status.isActionableFailure(),
          status == IndexStatus.IN_PROGRESS_OR_BUSY ? "retry_when_snapshot_idle" : "restore_corrupt_snapshot_file",
          ontologyName, ontologyIri, backend, info.declaredVersion(), info.releasedAt(), info.fileHash(),
          paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(),
          eligibility, conceptCount, labelProfile, embeddedIndexState, expectedPreferredOnly, null,
          computedNormalizedHash, normalizedHashMatches, sourceHash.sha256(), null, null, null, null, null, null,
          checkExpectedSourceSha(expected, sourceHash.sha256(), catalogIdentityError),
          List.of(status.wireName()), warnings, strayArtifacts,
          new VerificationStats(sourceBytes, sourceHash.bytes(), sizeIfRegular(companion), 0,
              sizeIfRegular(manifest), sourceHash.bytes(), sourceHash.elapsedMillis(), 0, contentHashMs,
              elapsedMillis(started)),
          "Snapshot read or content-hash verification failed: " + sqlError.getMessage());
    }

    // Inspect companion files and verify companion bytes (even if snapshot has issues, for diagnostics).
    boolean companionExists = Files.exists(companion, LinkOption.NOFOLLOW_LINKS);
    boolean manifestExists = Files.exists(manifest, LinkOption.NOFOLLOW_LINKS);
    Long companionBytes = null;
    long companionBytesHashed = 0;
    long companionHashMs = 0;
    String companionSha = null;
    Long manifestBytes = null;
    String manifestSourceSha = null;
    String manifestCompanionSha = null;
    Boolean sourceDigestMatches = null;
    Boolean companionDigestMatches = null;
    Boolean companionContentValid = null;
    Boolean companionPreferredOnly = null;
    String companionDetail = null;
    boolean manifestFormatValid = false;
    boolean companionNonRegularOrEmpty = false;

    if (companionExists) {
      try {
        BasicFileAttributes ca = Files.readAttributes(companion, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!ca.isRegularFile() || ca.size() == 0) {
          companionNonRegularOrEmpty = true;
          companionBytes = ca.isRegularFile() ? ca.size() : null;
          companionDetail = !ca.isRegularFile()
              ? "Companion path is not a regular file."
              : "Companion index file is empty (0 bytes).";
        } else {
          companionBytes = ca.size();
          SnapshotLabelIndex.HashedFile ch = SnapshotLabelIndex.hashWithStats(companion);
          companionSha = ch.sha256();
          companionBytesHashed = ch.bytes();
          companionHashMs = ch.elapsedMillis();
        }
      } catch (IOException unreadable) {
        companionNonRegularOrEmpty = true;
        companionDetail = "Companion index file is unreadable: " + unreadable.getMessage();
      }
    }

    if (manifestExists) {
      try {
        BasicFileAttributes ma = Files.readAttributes(manifest, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (ma.isRegularFile()) {
          manifestBytes = ma.size();
          SnapshotLabelIndex.ManifestDigests parsed = SnapshotLabelIndex.parseManifest(manifest);
          if (parsed != null) {
            manifestFormatValid = true;
            manifestSourceSha = parsed.sourceSha256();
            manifestCompanionSha = parsed.indexSha256();
            sourceDigestMatches = sourceHash.sha256().equals(manifestSourceSha);
            if (companionSha != null) {
              companionDigestMatches = companionSha.equals(manifestCompanionSha);
            }
          } else {
            companionDetail = "Companion manifest is malformed (expected 130 bytes: two 64-char lowercase hex SHA-256 lines; found "
                + ma.size() + " bytes).";
          }
        } else {
          companionDetail = "Companion manifest path is not a regular file.";
        }
      } catch (IOException unreadable) {
        companionDetail = "Companion manifest is unreadable: " + unreadable.getMessage();
      }
    }

    if (companionExists && !companionNonRegularOrEmpty && expectedPreferredOnly != null) {
      CompanionCheck check = inspectCompanionContent(
          source, companion, expectedPreferredOnly,
          Boolean.TRUE.equals(sourceDigestMatches) && Boolean.TRUE.equals(companionDigestMatches));
      companionContentValid = check.valid();
      companionPreferredOnly = check.preferredOnly();
      if (!check.valid() && companionDetail == null) {
        companionDetail = check.failureReason();
      }
    }

    // Check expected identity guards (source SHA-256 + catalog guards).
    Boolean expectedIdentityMatched = checkExpectedSourceSha(expected, sourceHash.sha256(), catalogIdentityError);
    String expectedIdentityDetail = null;
    if (Boolean.FALSE.equals(expectedIdentityMatched)) {
      expectedIdentityDetail = catalogIdentityError != null ? catalogIdentityError
          : "Expected source SHA-256 does not match actual snapshot file SHA-256.";
    }

    // Determine authoritative primary status by safety precedence.
    IndexStatus status;
    String recommendedAction;
    String detail;
    if (Boolean.FALSE.equals(normalizedHashMatches)) {
      status = IndexStatus.NORMALIZED_HASH_MISMATCH;
      recommendedAction = "investigate_snapshot_content_mutation_do_not_repair";
      detail = "Computed normalized content hash does not match catalog version_id.";
    } else if (!"preferred_only".equals(labelProfile) && !"multi_name".equals(labelProfile)) {
      status = IndexStatus.UNSUPPORTED_LABEL_PROFILE;
      recommendedAction = "unsupported_label_profile_no_companion";
      detail = "Snapshot has unsupported label profile (" + labelProfile + "); SnapshotLabelIndex requires a standard label table.";
    } else if (Boolean.FALSE.equals(expectedIdentityMatched)) {
      status = IndexStatus.IDENTITY_MISMATCH;
      recommendedAction = "re_inspect_and_verify_intended_identity";
      detail = expectedIdentityDetail;
    } else if ("ready".equals(embeddedIndexState)) {
      if (embeddedValid) {
        status = IndexStatus.EMBEDDED_VERIFIED;
        recommendedAction = "none";
        detail = "Snapshot carries a verified embedded label_trigram index.";
        if (companionExists || manifestExists) {
          warnings.add("redundant_companion_shadowed_by_embedded_index");
        }
      } else {
        status = IndexStatus.INCOMPATIBLE_EMBEDDED_INDEX;
        recommendedAction = "reingest_snapshot_embedded_index_corrupt";
        detail = "Embedded label_trigram index failed verification: " + embeddedError;
      }
    } else if (!companionExists && !manifestExists) {
      status = IndexStatus.MISSING_PAIR;
      recommendedAction = eligibility.eligible() ? "repair_to_build_companion" : "none_outside_eligibility";
      detail = "No companion .fts5 or .sha256 files exist.";
    } else if (companionExists && !manifestExists) {
      status = IndexStatus.ORPHAN_INDEX;
      recommendedAction = "repair_to_rebuild_companion_pair";
      detail = "Companion .fts5 exists without its .sha256 manifest.";
    } else if (!companionExists) {
      status = IndexStatus.ORPHAN_MANIFEST;
      recommendedAction = "repair_to_rebuild_companion_pair";
      detail = "Companion .sha256 manifest exists without its .fts5 index file.";
    } else if (companionNonRegularOrEmpty) {
      status = IndexStatus.INCOMPATIBLE_COMPANION;
      recommendedAction = "repair_to_rebuild_companion_pair";
      detail = companionDetail;
    } else if (!manifestFormatValid) {
      status = IndexStatus.INVALID_MANIFEST;
      recommendedAction = "repair_to_rebuild_companion_pair";
      detail = companionDetail;
    } else if (!Boolean.TRUE.equals(sourceDigestMatches) && Boolean.TRUE.equals(companionDigestMatches)) {
      status = IndexStatus.STALE_SOURCE_DIGEST;
      recommendedAction = "repair_to_rebuild_companion_pair";
      detail = "Snapshot bytes changed since companion was built (e.g., metadata enrichment); normalized release identity still matches.";
    } else if (Boolean.TRUE.equals(sourceDigestMatches) && !Boolean.TRUE.equals(companionDigestMatches)) {
      status = IndexStatus.INCORRECT_INDEX_DIGEST;
      recommendedAction = "repair_to_rebuild_companion_pair";
      detail = "Companion .fts5 byte digest does not match .sha256 manifest.";
    } else if (!Boolean.TRUE.equals(sourceDigestMatches)) {
      status = IndexStatus.SOURCE_AND_INDEX_DIGEST_MISMATCH;
      recommendedAction = "repair_to_rebuild_companion_pair";
      detail = "Both source snapshot digest and companion .fts5 digest disagree with .sha256 manifest.";
    } else if (!Boolean.TRUE.equals(companionContentValid)) {
      status = IndexStatus.INCOMPATIBLE_COMPANION;
      recommendedAction = "repair_to_rebuild_companion_pair";
      detail = companionDetail != null ? companionDetail : "Companion content failed schema, integrity, or posting verification.";
    } else {
      status = IndexStatus.HEALTHY_COMPANION;
      recommendedAction = "none";
      detail = "Verified standard companion pair matches snapshot bytes and content checks.";
    }

    List<String> fallbackReasons = buildFallbackReasons(status, labelProfile, expectedPreferredOnly);
    VerificationStats stats = new VerificationStats(
        sourceBytes, sourceHash.bytes(), companionBytes, companionBytesHashed, manifestBytes,
        sourceHash.bytes() + companionBytesHashed,
        sourceHash.elapsedMillis(), companionHashMs, contentHashMs, elapsedMillis(started));

    return new ReleaseInspection(
        info.acronym(), info.versionId(), status,
        status.isHealthy(), status.isRepairable(), status.isActionableFailure(), recommendedAction,
        ontologyName, ontologyIri, backend, info.declaredVersion(), info.releasedAt(), info.fileHash(),
        paths.relativeSource(), paths.relativeCompanion(), paths.relativeManifest(),
        eligibility, conceptCount, labelProfile, embeddedIndexState,
        expectedPreferredOnly, companionPreferredOnly,
        computedNormalizedHash, normalizedHashMatches,
        sourceHash.sha256(), manifestSourceSha, sourceDigestMatches,
        companionSha, manifestCompanionSha, companionDigestMatches,
        companionContentValid, expectedIdentityMatched,
        List.copyOf(fallbackReasons), List.copyOf(warnings), List.copyOf(strayArtifacts),
        stats, detail);
  }

  /* --------------------------------------------------------------------------------------------
   * Repair preconditions, parity verification, safe publication, and recovery
   * ------------------------------------------------------------------------------------------ */

  private static @Nullable String checkRepairPreconditions(
      ReleaseInspection before, ExpectedIdentity expected, boolean apply, boolean allowIneligible) {
    IndexStatus status = before.status();
    if (status == IndexStatus.NOT_FOUND_IN_CATALOG
        || status == IndexStatus.UNSAFE_PATH
        || status == IndexStatus.UNCERTAIN_CATALOG_BINDING
        || status == IndexStatus.INACCESSIBLE_SNAPSHOT
        || status == IndexStatus.NORMALIZED_HASH_MISMATCH
        || status == IndexStatus.UNSUPPORTED_LABEL_PROFILE
        || status == IndexStatus.INCOMPATIBLE_EMBEDDED_INDEX
        || status == IndexStatus.IDENTITY_MISMATCH
        || status == IndexStatus.INSPECTION_ERROR) {
      return "Refusing repair because fresh inspection reported " + status.wireName() + ": " + before.detail();
    }
    if (status == IndexStatus.IN_PROGRESS_OR_BUSY) {
      return "Refusing repair because input is busy or in progress: " + before.detail();
    }
    if (status == IndexStatus.EMBEDDED_VERIFIED) {
      return "Refusing repair because snapshot already has a verified embedded label_trigram index.";
    }
    EligibilityInfo elig = before.eligibility();
    if (elig != null && elig.nonOntologySource()) {
      return "Refusing repair because non-ontology sources are not supported for historical label-index companions.";
    }
    if (elig != null && !elig.eligible() && !allowIneligible) {
      return "Refusing repair because release is outside historical eligibility ("
          + String.join(", ", elig.reasons()) + "). Pass --allow-ineligible only for an explicitly reviewed historical release.";
    }
    if (apply) {
      if (expected.sourceSha256() == null || !SnapshotLabelIndex.isLowerHex64(expected.sourceSha256().toLowerCase(Locale.ROOT))) {
        return "Applying repair requires --expected-source-sha256 matching the fresh inspection's 64-hex SHA-256.";
      }
      if (before.sourceSha256() == null
          || !before.sourceSha256().equalsIgnoreCase(expected.sourceSha256())) {
        return "Expected source SHA-256 does not match the freshly inspected snapshot file.";
      }
    }
    return null;
  }

  private static @Nullable String recheckIdentityBeforeWork(
      Path validatedCatalog,
      Path realCatalog,
      Path lexicalRoot,
      Path realRoot,
      String acronym,
      String versionId,
      Path expectedSource,
      Path targetIndex,
      Path targetManifest,
      SnapshotLabelIndex.Stamp beforeStamp,
      String expectedSourceSha) throws IOException, SQLException {
    if (Files.isSymbolicLink(expectedSource) || Files.isSymbolicLink(targetIndex) || Files.isSymbolicLink(targetManifest)) {
      return "Target or snapshot path became a symbolic link.";
    }
    if (hasSqliteSidecars(expectedSource) || hasSqliteSidecars(targetIndex)) {
      return "SQLite -wal, -journal, or -shm sidecar appeared before build.";
    }
    if (!beforeStamp.equals(SnapshotLabelIndex.Stamp.of(expectedSource))) {
      return "Snapshot file stamp changed after fresh inspection.";
    }
    try (CatalogStore catalog = openValidatedCatalog(validatedCatalog)) {
      ResolvedPaths rechecked = resolveCatalogSnapshotPaths(catalog, acronym, versionId, lexicalRoot, realRoot, realCatalog);
      if (!rechecked.safe() || rechecked.sourceRealOrResolved() == null
          || !Files.isSameFile(rechecked.sourceRealOrResolved(), expectedSource)) {
        return "Catalog resolution changed after fresh inspection.";
      }
    }
    if (!expectedSourceSha.equals(SnapshotLabelIndex.hash(expectedSource))) {
      return "Snapshot byte digest changed before build.";
    }
    return null;
  }

  private static @Nullable String recheckIdentityBeforePromotion(
      Path validatedCatalog,
      Path realCatalog,
      Path lexicalRoot,
      Path realRoot,
      String acronym,
      String versionId,
      Path expectedSource,
      Path targetIndex,
      Path targetManifest,
      SnapshotLabelIndex.Stamp beforeStamp,
      String expectedSourceSha,
      Path stagingIndex,
      Path stagingManifest,
      String expectedCandidateSha) throws IOException, SQLException {
    String basic = recheckIdentityBeforeWork(
        validatedCatalog, realCatalog, lexicalRoot, realRoot,
        acronym, versionId, expectedSource, targetIndex, targetManifest, beforeStamp, expectedSourceSha);
    if (basic != null) {
      return basic;
    }
    try (SnapshotStore store = SnapshotStore.openForReadWithCompanion(expectedSource.toString(), null)) {
      if (!versionId.equals(store.normalizedContentHash(true))) {
        return "Snapshot normalized content hash changed before promotion.";
      }
    }
    if (!expectedCandidateSha.equals(SnapshotLabelIndex.hash(stagingIndex))) {
      return "Staged candidate digest changed before promotion.";
    }
    SnapshotLabelIndex.ManifestDigests parsed = SnapshotLabelIndex.parseManifest(stagingManifest);
    if (parsed == null || !expectedSourceSha.equals(parsed.sourceSha256())
        || !expectedCandidateSha.equals(parsed.indexSha256())) {
      return "Staged manifest digests no longer match candidate or snapshot.";
    }
    return null;
  }

  private static ParityReport proveSearchParity(Path source, Path stagingIndex) throws SQLException {
    SnapshotLabelIndex candidate = SnapshotLabelIndex.forCandidate(source, stagingIndex);
    if (candidate == null) {
      return new ParityReport(false, 0, 0, 0, 0, 0, 0, 0, "Could not initialize staged companion reader.");
    }
    try (SnapshotStore scan = SnapshotStore.openForReadWithCompanion(source.toString(), null);
         SnapshotStore indexed = SnapshotStore.openForReadWithCompanion(source.toString(), candidate)) {
      if (scan.hasLabelIndex()) {
        return new ParityReport(false, 0, 0, 0, 0, 0, 0, 0, "Scan baseline unexpectedly used an embedded index.");
      }
      if (!indexed.hasLabelIndex()) {
        return new ParityReport(false, 0, 0, 0, 0, 0, 0, 0, "Staged candidate companion was rejected by SnapshotLabelIndex.");
      }

      ProbeSet probes = sampleParityProbes(source, scan.commonIriPrefixForIndex());
      int classWindowChecks = 0;
      int branchWindowChecks = 0;
      int prefixChecks = 0;
      int trigramActiveProbes = 0;

      for (String query : probes.queries()) {
        SnapshotStore.LabelMatches scanFull = scan.searchClassAndBranchLabels(query, PARITY_CLASS_LIMIT, PARITY_BRANCH_LIMIT);
        SnapshotStore.LabelMatches idxFull = indexed.searchClassAndBranchLabels(query, PARITY_CLASS_LIMIT, PARITY_BRANCH_LIMIT);
        classWindowChecks++;
        branchWindowChecks++;
        if (!scanFull.classes().equals(idxFull.classes())) {
          return new ParityReport(false, classWindowChecks, classWindowChecks, branchWindowChecks, prefixChecks,
              probes.identifierProbes(), probes.synonymProbes(), trigramActiveProbes,
              "Ordered class window mismatch on probe #" + classWindowChecks);
        }
        if (!scanFull.branches().equals(idxFull.branches())) {
          return new ParityReport(false, classWindowChecks, classWindowChecks, branchWindowChecks, prefixChecks,
              probes.identifierProbes(), probes.synonymProbes(), trigramActiveProbes,
              "Ordered branch window mismatch on probe #" + classWindowChecks);
        }

        SnapshotStore.LabelMatches scanSmall = scan.searchClassAndBranchLabels(query, PARITY_SMALL_LIMIT, PARITY_SMALL_LIMIT);
        SnapshotStore.LabelMatches idxSmall = indexed.searchClassAndBranchLabels(query, PARITY_SMALL_LIMIT, PARITY_SMALL_LIMIT);
        if (!scanSmall.equals(idxSmall)) {
          return new ParityReport(false, classWindowChecks, classWindowChecks, branchWindowChecks, prefixChecks,
              probes.identifierProbes(), probes.synonymProbes(), trigramActiveProbes,
              "Tight class/branch window mismatch on probe #" + classWindowChecks);
        }

        List<SnapshotStore.Concept> scanPrefix = scan.searchByLabel(query, true, PARITY_CLASS_LIMIT);
        List<SnapshotStore.Concept> idxPrefix = indexed.searchByLabel(query, true, PARITY_CLASS_LIMIT);
        prefixChecks++;
        if (!scanPrefix.equals(idxPrefix)) {
          return new ParityReport(false, classWindowChecks, classWindowChecks, branchWindowChecks, prefixChecks,
              probes.identifierProbes(), probes.synonymProbes(), trigramActiveProbes,
              "Ordered prefix search mismatch on probe #" + classWindowChecks);
        }

        List<SnapshotStore.Concept> scanBranches = scan.searchBranchesByLabel(query, false, PARITY_BRANCH_LIMIT);
        List<SnapshotStore.Concept> idxBranches = indexed.searchBranchesByLabel(query, false, PARITY_BRANCH_LIMIT);
        if (!scanBranches.equals(idxBranches)) {
          return new ParityReport(false, classWindowChecks, classWindowChecks, branchWindowChecks, prefixChecks,
              probes.identifierProbes(), probes.synonymProbes(), trigramActiveProbes,
              "Ordered branch-only search mismatch on probe #" + classWindowChecks);
        }

        if (!SnapshotStore.candidateTrigrams(query, probes.commonPrefix()).isEmpty()
            && !idxFull.classes().isEmpty()) {
          trigramActiveProbes++;
        }
      }
      return new ParityReport(true, probes.queries().size(), classWindowChecks, branchWindowChecks,
          prefixChecks, probes.identifierProbes(), probes.synonymProbes(), trigramActiveProbes, null);
    }
  }

  private record ProbeSet(List<String> queries, int identifierProbes, int synonymProbes, String commonPrefix) {}

  private static final int MAX_LABEL_PROBES = 10;
  private static final int MAX_IDENTIFIER_PROBES = 6;
  private static final int MAX_SYNONYM_PROBES = 8;

  private static ProbeSet sampleParityProbes(Path source, String commonPrefix) throws SQLException {
    LinkedHashSet<String> queries = new LinkedHashSet<>();
    int labelProbes = 0;
    int identifierProbes = 0;
    int synonymProbes = 0;

    try (Connection db = openReadOnlySqlite(source); Statement s = db.createStatement()) {
      // Sample preferred labels and identifiers from concepts (including branches and obsolete rows).
      List<String[]> concepts = new ArrayList<>();
      try (ResultSet rs = s.executeQuery("""
          SELECT iri, pref_label FROM concept
          WHERE pref_label IS NOT NULL AND pref_label <> ''
          ORDER BY iri LIMIT 4""")) {
        while (rs.next()) concepts.add(new String[]{rs.getString(1), rs.getString(2)});
      }
      try (ResultSet rs = s.executeQuery("""
          SELECT iri, pref_label FROM concept
          WHERE pref_label IS NOT NULL AND pref_label <> ''
          ORDER BY iri DESC LIMIT 2""")) {
        while (rs.next()) concepts.add(new String[]{rs.getString(1), rs.getString(2)});
      }
      // Ensure branch concepts (those with children) are explicitly probed.
      try (ResultSet rs = s.executeQuery("""
          SELECT c.iri, c.pref_label FROM concept c
          WHERE EXISTS (SELECT 1 FROM edge e WHERE e.parent_id = c.id)
          ORDER BY c.iri LIMIT 3""")) {
        while (rs.next()) concepts.add(new String[]{rs.getString(1), rs.getString(2)});
      }

      for (String[] row : concepts) {
        String iri = row[0];
        String label = row[1];
        if (labelProbes < MAX_LABEL_PROBES && label != null && !label.isBlank()) {
          if (addBoundedProbe(queries, label, MAX_PARITY_QUERIES)) labelProbes++;
          List<String> words = SnapshotStore.searchWords(label);
          if (!words.isEmpty()) {
            if (labelProbes < MAX_LABEL_PROBES && addBoundedProbe(queries, words.get(0), MAX_PARITY_QUERIES)) {
              labelProbes++;
            }
            if (words.size() > 1 && labelProbes < MAX_LABEL_PROBES
                && addBoundedProbe(queries, words.get(0) + " " + words.getLast(), MAX_PARITY_QUERIES)) {
              labelProbes++;
            }
            if (words.get(0).length() >= 2 && labelProbes < MAX_LABEL_PROBES
                && addBoundedProbe(queries, words.get(0).substring(0, 2), MAX_PARITY_QUERIES)) {
              labelProbes++;
            }
          }
        }
        if (identifierProbes < MAX_IDENTIFIER_PROBES && iri != null && !iri.isBlank()) {
          if (addBoundedProbe(queries, iri, MAX_PARITY_QUERIES)) identifierProbes++;
          String local = localIdentifier(iri);
          if (local != null && !local.isBlank()) {
            if (identifierProbes < MAX_IDENTIFIER_PROBES && addBoundedProbe(queries, local, MAX_PARITY_QUERIES)) {
              identifierProbes++;
            }
            if (identifierProbes < MAX_IDENTIFIER_PROBES && local.matches("[A-Za-z][A-Za-z0-9]*_[^/\\s]+")) {
              String curie = local.replaceFirst("_", ":");
              if (addBoundedProbe(queries, curie, MAX_PARITY_QUERIES)) identifierProbes++;
            }
          }
        }
      }

      // Dedicated budget for non-preferred labels and synonyms (always probed when present).
      try (ResultSet rs = s.executeQuery("""
          SELECT l.value FROM label l JOIN concept c ON c.id = l.concept_id
          WHERE l.value IS NOT c.pref_label AND l.value <> ''
          ORDER BY l.value LIMIT 6""")) {
        while (rs.next() && synonymProbes < MAX_SYNONYM_PROBES) {
          String val = rs.getString(1);
          if (val != null && !val.isBlank()) {
            if (addBoundedProbe(queries, val, MAX_PARITY_QUERIES + 4)) synonymProbes++;
            Matcher m = ASCII_TOKEN.matcher(val);
            if (synonymProbes < MAX_SYNONYM_PROBES && m.find()
                && addBoundedProbe(queries, m.group(), MAX_PARITY_QUERIES + 4)) {
              synonymProbes++;
            }
          }
        }
      }
      try (ResultSet rs = s.executeQuery("""
          SELECT l.value FROM label l JOIN concept c ON c.id = l.concept_id
          WHERE l.value IS NOT c.pref_label AND l.value <> ''
          ORDER BY l.value DESC LIMIT 2""")) {
        while (rs.next() && synonymProbes < MAX_SYNONYM_PROBES) {
          String val = rs.getString(1);
          if (val != null && !val.isBlank() && addBoundedProbe(queries, val, MAX_PARITY_QUERIES + 4)) {
            synonymProbes++;
          }
        }
      }
    }

    // Always include a deterministic negative probe.
    queries.add("zzq9x7no_match_probe");
    return new ProbeSet(List.copyOf(queries), identifierProbes, synonymProbes, commonPrefix);
  }

  private static boolean addBoundedProbe(LinkedHashSet<String> queries, String value, int cap) {
    if (queries.size() >= cap || value.isEmpty()) {
      return false;
    }
    return queries.add(value);
  }

  private static @Nullable String localIdentifier(String iri) {
    int cut = Math.max(iri.lastIndexOf('/'), iri.lastIndexOf('#'));
    if (cut >= 0 && cut + 1 < iri.length()) {
      return iri.substring(cut + 1);
    }
    return null;
  }

  private static SnapshotLabelIndex.@Nullable Stamp fileStamp(Path path) throws IOException {
    try {
      var a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!a.isRegularFile()) throw new IOException("Unexpected file type at " + path);
      return new SnapshotLabelIndex.Stamp(a.fileKey(), a.size(), a.lastModifiedTime());
    } catch (NoSuchFileException absent) {
      return null;
    }
  }

  private static PriorBackup preservePriorPair(Path targetIndex, Path targetManifest, Path priorDir)
      throws IOException {
    Path priorIndex = priorDir.resolve("prior.fts5");
    Path priorManifest = priorDir.resolve("prior.fts5.sha256");
    boolean hadIndex = Files.exists(targetIndex, LinkOption.NOFOLLOW_LINKS);
    boolean hadManifest = Files.exists(targetManifest, LinkOption.NOFOLLOW_LINKS);
    String mode = null;
    if (hadIndex) {
      mode = backupSingleFile(targetIndex, priorIndex);
    }
    if (hadManifest) {
      String m = backupSingleFile(targetManifest, priorManifest);
      if (mode == null || "copy".equals(m)) {
        mode = m;
      }
    }
    return new PriorBackup(hadIndex, hadManifest, priorIndex, priorManifest, mode);
  }

  private static String backupSingleFile(Path existing, Path backup) throws IOException {
    try {
      Files.createLink(backup, existing);
      return "hardlink";
    } catch (UnsupportedOperationException | IOException linkUnavailable) {
      Files.copy(existing, backup, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING);
      SnapshotLabelIndex.fsyncFile(backup);
      return "copy";
    }
  }

  private static String restorePriorPair(
      PriorBackup prior, Path targetIndex, Path targetManifest, boolean indexMoved, boolean manifestMoved)
      throws IOException {
    if (prior.hadPriorIndex()) {
      moveAtomic(prior.priorIndex(), targetIndex);
    } else if (indexMoved) {
      Files.deleteIfExists(targetIndex);
    }
    if (prior.hadPriorManifest()) {
      moveAtomic(prior.priorManifest(), targetManifest);
    } else if (manifestMoved) {
      Files.deleteIfExists(targetManifest);
    }
    return (prior.hadPriorIndex() || prior.hadPriorManifest())
        ? "restored_prior_pair"
        : "removed_partial_new_pair";
  }

  private static void verifyPublishedReader(Path source, String expectedSourceSha, String expectedVersionId)
      throws IOException, SQLException {
    if (!expectedSourceSha.equals(SnapshotLabelIndex.hash(source))) {
      throw new IOException("Snapshot bytes changed during publication.");
    }
    try (SnapshotStore ordinaryReader = SnapshotStore.openForRead(source.toString());
         SnapshotStore scanReader = SnapshotStore.openForReadWithCompanion(source.toString(), null)) {
      if (!expectedVersionId.equals(ordinaryReader.normalizedContentHash(true))) {
        throw new IOException("Snapshot normalized content hash changed during publication.");
      }
      if (!ordinaryReader.hasLabelIndex()) {
        throw new IOException("Ordinary SnapshotStore.openForRead rejected the published companion pair.");
      }
      // Verify at least a focused post-publication search agrees with scan through the real reader.
      ProbeSet probes = sampleParityProbes(source, scanReader.commonIriPrefixForIndex());
      int checked = 0;
      for (String query : probes.queries()) {
        if (checked >= 6) break;
        if (!scanReader.searchClassAndBranchLabels(query, PARITY_SMALL_LIMIT, PARITY_SMALL_LIMIT)
            .equals(ordinaryReader.searchClassAndBranchLabels(query, PARITY_SMALL_LIMIT, PARITY_SMALL_LIMIT))) {
          throw new IOException("Ordinary reader search diverged from scan after publication.");
        }
        checked++;
      }
    }
  }

  private static void moveAtomic(Path from, Path to) throws IOException {
    try {
      Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException unsupported) {
      throw new IOException("Filesystem does not support same-directory ATOMIC_MOVE for " + to.getFileName(), unsupported);
    }
  }

  private static void fsyncDirectoryBestEffort(Path dir) {
    try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException ignored) {
      // Directory fsync is unsupported on some platforms/filesystems; file fsyncs already completed.
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Companion and embedded SQLite content checks (strictly read-only)
   * ------------------------------------------------------------------------------------------ */

  private static CompanionCheck inspectEmbeddedIndex(Path source, boolean expectedPreferredOnly) {
    try (Connection db = openReadOnlySqlite(source); Statement s = db.createStatement()) {
      String trigramSql = findTableSql(db, "main", "label_trigram");
      if (trigramSql == null || !isStandardLabelTrigramSql(trigramSql)) {
        return new CompanionCheck(false, null, "Embedded label_trigram table does not match standard FTS5 trigram schema.");
      }
      Boolean preferredOnly = readPreferredOnly(db, "main");
      if (Boolean.TRUE.equals(preferredOnly) && !expectedPreferredOnly) {
        return new CompanionCheck(false, preferredOnly,
            "Embedded label_index_info claims preferred_only=1 while snapshot contains non-preferred labels.");
      }
      // Read-only FTS5 probe query.
      try (ResultSet rs = s.executeQuery("SELECT rowid FROM label_trigram WHERE label_trigram MATCH '\"aaa\"' LIMIT 1")) {
        rs.next();
      }
      return new CompanionCheck(true, preferredOnly, null);
    } catch (SQLException e) {
      return new CompanionCheck(false, null, "Embedded label index probe failed: " + e.getMessage());
    }
  }

  private static CompanionCheck inspectCompanionContent(
      Path source, Path companion, boolean expectedPreferredOnly, boolean runSpotCheck) {
    try (Connection db = openReadOnlySqlite(companion); Statement s = db.createStatement()) {
      try (ResultSet rs = s.executeQuery("PRAGMA integrity_check(1)")) {
        if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
          return new CompanionCheck(false, null, "Companion failed SQLite PRAGMA integrity_check.");
        }
      }
      String trigramSql = findTableSql(db, "main", "label_trigram");
      if (trigramSql == null || !isStandardLabelTrigramSql(trigramSql)) {
        return new CompanionCheck(false, null,
            "Companion is missing standard label_trigram FTS5 table (trigram, content='', detail=none, columnsize=0).");
      }
      // Reject non-standard / experimental hybrid schemas carrying extra tables.
      try (ResultSet rs = s.executeQuery(
          "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")) {
        while (rs.next()) {
          String table = rs.getString(1);
          if (!STANDARD_COMPANION_TABLES.contains(table)) {
            return new CompanionCheck(false, null,
                "Companion contains unsupported non-standard table: " + table);
          }
        }
      }
      Boolean preferredOnly = null;
      if (hasTable(db, "main", "label_index_info")) {
        preferredOnly = readPreferredOnlyStrict(db, "main");
        if (preferredOnly == null) {
          return new CompanionCheck(false, null, "Companion label_index_info table has invalid schema or row.");
        }
        if (preferredOnly && !expectedPreferredOnly) {
          return new CompanionCheck(false, true,
              "Companion label_index_info claims preferred_only=1 while snapshot contains non-preferred labels.");
        }
      }
      // Basic FTS5 read-only probe.
      try (ResultSet rs = s.executeQuery("SELECT rowid FROM label_trigram WHERE label_trigram MATCH '\"aaa\"' LIMIT 1")) {
        rs.next();
      }
      if (runSpotCheck) {
        String spotError = spotCheckCompanionPostings(source, db);
        if (spotError != null) {
          return new CompanionCheck(false, preferredOnly, spotError);
        }
      }
      return new CompanionCheck(true, preferredOnly, null);
    } catch (SQLException e) {
      return new CompanionCheck(false, null, "Companion SQLite verification failed: " + e.getMessage());
    }
  }

  /**
   * Bounded read-only spot check verifying that sampled snapshot concepts and synonyms actually
   * appear in {@code label_trigram}. Detects stale or foreign companions whose {@code .sha256}
   * manifest was tampered with by hand.
   */
  private static @Nullable String spotCheckCompanionPostings(Path source, Connection companionDb)
      throws SQLException {
    String commonPrefix;
    List<long[]> sampleIds = new ArrayList<>();
    List<String> sampleTexts = new ArrayList<>();
    try (Connection snapDb = openReadOnlySqlite(source); Statement s = snapDb.createStatement()) {
      try (ResultSet rs = s.executeQuery("""
          SELECT (SELECT iri FROM concept ORDER BY iri LIMIT 1),
                 (SELECT iri FROM concept ORDER BY iri DESC LIMIT 1)""")) {
        if (!rs.next() || rs.getString(1) == null) {
          return null; // Empty snapshot has no postings to sample.
        }
        String first = rs.getString(1);
        String last = rs.getString(2);
        if (last == null) {
          return null;
        }
        int n = 0;
        while (n < first.length() && n < last.length() && first.charAt(n) == last.charAt(n)) n++;
        commonPrefix = first.substring(0, n).toLowerCase(Locale.ROOT);
      }
      try (ResultSet rs = s.executeQuery("""
          SELECT id, pref_label, iri FROM concept
          ORDER BY id LIMIT 4""")) {
        while (rs.next()) {
          sampleIds.add(new long[]{rs.getLong(1)});
          String pref = rs.getString(2);
          sampleTexts.add(pref != null && !pref.isBlank() ? pref : rs.getString(3));
        }
      }
      try (ResultSet rs = s.executeQuery("""
          SELECT l.concept_id, l.value FROM label l JOIN concept c ON c.id = l.concept_id
          WHERE l.value IS NOT c.pref_label AND l.value <> ''
          ORDER BY l.concept_id, l.value LIMIT 4""")) {
        while (rs.next() && sampleIds.size() < MAX_SPOT_CHECK_SAMPLES) {
          sampleIds.add(new long[]{rs.getLong(1)});
          sampleTexts.add(rs.getString(2));
        }
      }
    }
    try (PreparedStatement ps = companionDb.prepareStatement(
        "SELECT 1 FROM label_trigram WHERE rowid = ? AND label_trigram MATCH ? LIMIT 1")) {
      for (int i = 0; i < sampleIds.size(); i++) {
        String text = sampleTexts.get(i);
        if (text == null) continue;
        String grams = SnapshotStore.candidateTrigrams(text, commonPrefix);
        if (grams.isEmpty()) continue;
        ps.setLong(1, sampleIds.get(i)[0]);
        ps.setString(2, grams);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return "Companion postings are missing sampled snapshot concept or synonym rowid="
                + sampleIds.get(i)[0] + ".";
          }
        }
      }
    }
    return null;
  }

  private static boolean isStandardLabelTrigramSql(String sql) {
    String norm = sql.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").replace('"', '\'');
    return norm.contains("using fts5(")
        && norm.contains("tokenize='trigram'")
        && norm.contains("content=''")
        && norm.contains("detail=none")
        && norm.contains("columnsize=0");
  }

  private static @Nullable String findTableSql(Connection db, String schema, String tableName) throws SQLException {
    try (PreparedStatement ps = db.prepareStatement(
        "SELECT sql FROM " + schema + ".sqlite_master WHERE type = 'table' AND name = ?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static boolean hasTable(Connection db, String schema, String tableName) throws SQLException {
    try (PreparedStatement ps = db.prepareStatement(
        "SELECT 1 FROM " + schema + ".sqlite_master WHERE type = 'table' AND name = ?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static @Nullable Boolean readPreferredOnly(Connection db, String schema) throws SQLException {
    if (!hasTable(db, schema, "label_index_info")) {
      return null;
    }
    return readPreferredOnlyStrict(db, schema);
  }

  private static @Nullable Boolean readPreferredOnlyStrict(Connection db, String schema) throws SQLException {
    try (Statement s = db.createStatement()) {
      int rows = 0;
      int val = -1;
      try (ResultSet rs = s.executeQuery("SELECT id, preferred_only FROM " + schema + ".label_index_info")) {
        while (rs.next()) {
          rows++;
          if (rs.getInt(1) != 1) return null;
          val = rs.getInt(2);
        }
      }
      if (rows != 1 || (val != 0 && val != 1)) {
        return null;
      }
      return val == 1;
    }
  }

  private static boolean hasCoreSnapshotTables(Connection db) throws SQLException {
    for (String required : List.of("concept", "edge", "relation", "closure", "root", "meta")) {
      if (!hasTable(db, "main", required)) {
        return false;
      }
    }
    Set<String> conceptCols = tableColumns(db, "concept");
    return conceptCols.containsAll(Set.of("id", "iri", "pref_label", "obsolete", "replaced_by"));
  }

  private static String classifyLabelProfile(Connection db) throws SQLException {
    if (!hasTable(db, "main", "label")) {
      return "no_label_table";
    }
    Set<String> cols = tableColumns(db, "label");
    if (!cols.containsAll(Set.of("concept_id", "property", "lang", "value"))) {
      return "invalid_label_schema";
    }
    return "supported";
  }

  private static Set<String> tableColumns(Connection db, String table) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement s = db.createStatement();
         ResultSet rs = s.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        String name = rs.getString("name");
        if (name != null) cols.add(name.toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  /* --------------------------------------------------------------------------------------------
   * Catalog validation, safe path resolution, busy detection, and artifact scanning
   * ------------------------------------------------------------------------------------------ */

  private static Path validateCatalogFile(Path catalogPath) throws IOException {
    if (!Files.exists(catalogPath)) {
      throw new IOException("Catalog file does not exist: " + catalogPath);
    }
    if (!Files.isRegularFile(catalogPath)) {
      throw new IOException("Catalog path is not a regular file: " + catalogPath);
    }
    if (Files.size(catalogPath) == 0) {
      throw new IOException("Catalog file is empty: " + catalogPath);
    }
    if (!Files.isReadable(catalogPath)) {
      throw new IOException("Catalog file is not readable: " + catalogPath);
    }
    if (Files.exists(Path.of(catalogPath + "-journal"))) {
      throw new IOException("Catalog has an active rollback journal (-journal); recover or finish writer first.");
    }
    return catalogPath;
  }

  private static CatalogStore openValidatedCatalog(Path catalogPath) throws IOException, SQLException {
    CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
    try {
      if (!catalog.hasRequiredCatalogSchema()) {
        catalog.close();
        throw new IOException("Database is not a valid CEDAR terminology catalog (missing required tables).");
      }
      return catalog;
    } catch (SQLException | RuntimeException e) {
      try {
        catalog.close();
      } catch (SQLException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  private static Map<Path, List<String>> indexCatalogFileOwners(
      CatalogStore catalog, Path lexicalRoot, Path realRoot, Path realCatalog) throws SQLException {
    Map<Path, List<String>> owners = new HashMap<>();
    for (CatalogStore.SnapshotBinding binding : catalog.allSnapshotBindings()) {
      ResolvedPaths rp = resolveRawPathSafely(binding.storedFilePath(), lexicalRoot, realRoot, realCatalog);
      if (rp.safe() && rp.sourceRealOrResolved() != null && rp.companion() != null && rp.manifest() != null) {
        String label = binding.acronym() + "@" + binding.versionId();
        owners.computeIfAbsent(canonicalKeyBestEffort(rp.sourceRealOrResolved()), k -> new ArrayList<>()).add(label);
        owners.computeIfAbsent(canonicalKeyBestEffort(rp.companion()), k -> new ArrayList<>()).add(label);
        owners.computeIfAbsent(canonicalKeyBestEffort(rp.manifest()), k -> new ArrayList<>()).add(label);
      }
    }
    return owners;
  }

  private static ResolvedPaths resolveCatalogSnapshotPaths(
      CatalogStore catalog, String acronym, String versionId,
      Path lexicalRoot, Path realRoot, Path realCatalog) throws SQLException {
    String rawStored = null;
    for (CatalogStore.SnapshotBinding b : catalog.allSnapshotBindings()) {
      if (acronym.equals(b.acronym()) && versionId.equals(b.versionId())) {
        rawStored = b.storedFilePath();
        break;
      }
    }
    return resolveRawPathSafely(rawStored, lexicalRoot, realRoot, realCatalog);
  }

  private static ResolvedPaths resolveRawPathSafely(
      @Nullable String storedPath, Path lexicalRoot, Path realRoot, Path realCatalog) {
    if (storedPath == null || storedPath.isBlank()) {
      return new ResolvedPaths(false, null, null, null, null, null, null, "Catalog snapshot file_path is null or blank.");
    }
    Path raw;
    try {
      raw = Path.of(storedPath);
    } catch (InvalidPathException invalid) {
      return new ResolvedPaths(false, null, null, null, null, null, null,
          "Catalog snapshot file_path is not a valid filesystem path: " + invalid.getReason() + ".");
    }
    Path normalized = raw.isAbsolute() ? raw.normalize() : lexicalRoot.resolve(raw).normalize();
    Path matchedRoot;
    if (normalized.startsWith(lexicalRoot)) {
      matchedRoot = lexicalRoot;
    } else if (normalized.startsWith(realRoot)) {
      matchedRoot = realRoot;
    } else {
      return new ResolvedPaths(false, null, null, null, null, null, null,
          "Snapshot path resolves outside the catalog root directory.");
    }
    Path rel = matchedRoot.relativize(normalized);
    if (rel.toString().isEmpty()) {
      return new ResolvedPaths(false, null, null, null, null, null, null,
          "Snapshot path resolves to the catalog root directory itself.");
    }
    // Check every path component under realRoot for symbolic links (without following symlinks).
    Path cur = realRoot;
    for (Path segment : rel) {
      String segName = segment.toString();
      if (".".equals(segName) || "..".equals(segName) || segName.isEmpty()) {
        return new ResolvedPaths(false, null, null, null, null, null, null, "Snapshot path contains unsafe traversal segment.");
      }
      cur = cur.resolve(segment);
      if (Files.isSymbolicLink(cur)) {
        return new ResolvedPaths(false, null, null, null, null, null, null,
            "Snapshot path traverses or targets a symbolic link.");
      }
    }
    if (cur.equals(realCatalog)) {
      return new ResolvedPaths(false, null, null, null, null, null, null,
          "Snapshot path points to the catalog database itself.");
    }
    if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
      try {
        Path realTarget = cur.toRealPath();
        if (!realTarget.startsWith(realRoot) || realTarget.equals(realCatalog)) {
          return new ResolvedPaths(false, null, null, null, null, null, null,
              "Resolved snapshot real path escapes catalog root.");
        }
      } catch (IOException e) {
        return new ResolvedPaths(false, null, null, null, null, null, null,
            "Unable to resolve real snapshot path: " + e.getMessage());
      }
    }

    Path companion = SnapshotLabelIndex.fileFor(cur);
    Path indexDir = companion.getParent();
    Path manifest = SnapshotLabelIndex.manifestFor(companion);
    if (indexDir == null || !indexDir.normalize().startsWith(realRoot)) {
      return new ResolvedPaths(false, null, null, null, null, null, null,
          "Derived companion directory escapes catalog root.");
    }
    if (Files.isSymbolicLink(indexDir) || Files.isSymbolicLink(companion) || Files.isSymbolicLink(manifest)) {
      return new ResolvedPaths(false, null, null, null, null, null, null,
          "Companion directory or companion file is a symbolic link.");
    }
    if (!isAbsentOrDirectory(indexDir)) {
      return new ResolvedPaths(false, null, null, null, null, null, null,
          "Companion directory path exists but is not a directory.");
    }
    return new ResolvedPaths(
        true,
        cur,
        relativizeSafe(realRoot, cur),
        companion,
        relativizeSafe(realRoot, companion),
        manifest,
        relativizeSafe(realRoot, manifest),
        null);
  }

  private static @Nullable String detectBusyOrInProgress(
      Path source, Path companion, Path realRoot, List<String> strayArtifacts, @Nullable String ownedRunId) {
    if (hasSqliteSidecars(source)) {
      return "Snapshot file has active SQLite -wal, -journal, or -shm sidecar files.";
    }
    if (hasSqliteSidecars(companion)) {
      return "Companion .fts5 file has active SQLite -wal, -journal, or -shm sidecar files.";
    }
    Path indexDir = companion.getParent();
    Path canonicalKey = canonicalLockKey(companion);
    String activeOwner = ACTIVE_IN_JVM_LOCKS.get(canonicalKey);
    boolean isSelfOwned = ownedRunId != null && ownedRunId.equals(activeOwner);
    if (activeOwner != null && !isSelfOwned) {
      return "Concurrent maintenance lock is active in this process.";
    }
    Path lockPath = lockFileFor(companion);
    if (!isSelfOwned && Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
      if (isExclusivelyLockedReadOnly(lockPath)) {
        return "Concurrent maintenance lock is actively held by another process.";
      }
      if (sizeIfRegularOrZero(lockPath) != 0) strayArtifacts.add(relativizeSafe(realRoot, lockPath));
    }
    String ownStagingName = ownedRunId != null ? REPAIR_RUN_PREFIX + ownedRunId : null;
    if (indexDir != null && Files.isDirectory(indexDir, LinkOption.NOFOLLOW_LINKS)) {
      try (var stream = Files.list(indexDir)) {
        List<Path> found = stream.sorted().toList();
        for (Path entry : found) {
          String name = entry.getFileName().toString();
          if (name.equals(ownStagingName)) {
            continue;
          }
          if (name.startsWith(REPAIR_RUN_PREFIX) || (name.startsWith("labels-") && name.contains(".tmp"))) {
            strayArtifacts.add(relativizeSafe(realRoot, entry));
          }
        }
      } catch (IOException ignored) {
        // A directory that cannot be listed contributes no stray artifacts.
      }
    }
    return null;
  }

  /**
   * Read-only lock probe on an ALREADY-EXISTING lock file. Never creates or modifies the file.
   * Returns {@code true} if another thread or process currently holds an exclusive write lock.
   */
  private static boolean isExclusivelyLockedReadOnly(Path lockPath) {
    if (!Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    try (FileChannel ch = FileChannel.open(lockPath, StandardOpenOption.READ)) {
      FileLock shared = ch.tryLock(0L, Long.MAX_VALUE, true);
      if (shared == null) {
        return true;
      }
      shared.release();
      return false;
    } catch (OverlappingFileLockException overlap) {
      return true;
    } catch (IOException unavailable) {
      return false;
    }
  }

  private static List<OrphanArtifact> scanLabelIndexArtifacts(
      CatalogStore catalog,
      List<String> targetAcronyms,
      Path lexicalRoot,
      Path realRoot,
      Path realCatalog,
      boolean includeIneligible) throws SQLException {
    Set<String> acronymFilter = new HashSet<>(targetAcronyms);
    Map<Path, CatalogStore.SnapshotBinding> knownCompanions = new HashMap<>();
    Map<Path, EligibilityInfo> eligibilityByCompanion = new HashMap<>();
    Set<Path> dirsToScan = new LinkedHashSet<>();
    Set<Path> lockPaths = new HashSet<>();

    Map<String, String> latestByAcronym = new HashMap<>();
    for (CatalogStore.SnapshotBinding binding : catalog.allSnapshotBindings()) {
      ResolvedPaths rp = resolveRawPathSafely(binding.storedFilePath(), lexicalRoot, realRoot, realCatalog);
      if (!rp.safe() || rp.companion() == null || rp.manifest() == null) continue;
      Path indexDir = rp.companion().getParent();
      if (indexDir != null && acronymFilter.contains(binding.acronym())
          && Files.isDirectory(indexDir, LinkOption.NOFOLLOW_LINKS)) {
        dirsToScan.add(indexDir);
      }
      lockPaths.add(lockFileFor(rp.companion()));
      Path keyIdx = canonicalKeyBestEffort(rp.companion());
      Path keySum = canonicalKeyBestEffort(rp.manifest());
      knownCompanions.put(keyIdx, binding);
      knownCompanions.put(keySum, binding);

      if (!eligibilityByCompanion.containsKey(keyIdx)) {
        String latest = latestByAcronym.computeIfAbsent(binding.acronym(), acr -> {
          try {
            return catalog.resolveLatest(acr).map(CatalogStore.SnapshotInfo::versionId).orElse("");
          } catch (SQLException | InvalidPathException unreadable) {
            // A latest that cannot be read marks no release as latest. Its row is reported as unsafe.
            return "";
          }
        });
        Optional<CatalogStore.SnapshotInfo> snapOpt = catalog.resolveVersion(binding.acronym(), binding.versionId());
        if (snapOpt.isPresent()) {
          boolean nonOntology = catalog.isNonOntologySource(binding.acronym());
          boolean isLatest = !latest.isEmpty() && latest.equals(binding.versionId());
          boolean sup = catalog.isSuperseded(binding.versionId(), binding.acronym());
          EligibilityInfo elig = computeEligibility(snapOpt.get(), isLatest, sup, nonOntology);
          eligibilityByCompanion.put(keyIdx, elig);
          eligibilityByCompanion.put(keySum, elig);
        }
      }
    }

    List<OrphanArtifact> out = new ArrayList<>();
    for (Path dir : dirsToScan) {
      try (var stream = Files.list(dir)) {
        for (Path entry : stream.sorted().toList()) {
          String name = entry.getFileName().toString();
          String rel = relativizeSafe(realRoot, entry);
          long size = sizeIfRegularOrZero(entry);
          if (name.startsWith(REPAIR_RUN_PREFIX) || name.endsWith(REPAIR_LOCK_SUFFIX)
              || (name.startsWith("labels-") && name.contains(".tmp"))) {
            boolean active = name.endsWith(REPAIR_LOCK_SUFFIX) && isExclusivelyLockedReadOnly(entry);
            if (!active && size == 0 && lockPaths.contains(entry)) continue;
            out.add(new OrphanArtifact(rel,
                active ? "active_maintenance_lock" : "temp_or_lock_artifact",
                size, null, null,
                List.of(active ? "maintenance_lock_actively_held" : "leftover_maintenance_artifact")));
            continue;
          }
          Path key = canonicalKeyBestEffort(entry);
          CatalogStore.SnapshotBinding owner = knownCompanions.get(key);
          if (owner == null) {
            out.add(new OrphanArtifact(rel, "unreferenced_artifact", size, null, null,
                List.of("no_catalog_snapshot_maps_to_artifact")));
          } else if (!includeIneligible) {
            EligibilityInfo elig = eligibilityByCompanion.get(key);
            if (elig != null && !elig.eligible()) {
              out.add(new OrphanArtifact(rel, "artifact_outside_eligibility", size,
                  owner.acronym(), owner.versionId(), elig.reasons()));
            }
          }
        }
      } catch (IOException ignored) {
        // A directory that cannot be listed contributes no orphan artifacts.
      }
    }
    out.sort(Comparator.comparing(OrphanArtifact::path));
    return out;
  }

  /* --------------------------------------------------------------------------------------------
   * Helpers
   * ------------------------------------------------------------------------------------------ */

  private static EligibilityInfo computeEligibility(
      CatalogStore.SnapshotInfo info, boolean isLatest, boolean superseded, boolean nonOntology) {
    List<String> reasons = new ArrayList<>();
    if (nonOntology) reasons.add("non_ontology_source");
    if (isLatest) reasons.add("is_latest");
    if (superseded) reasons.add("superseded");
    Integer count = info.classCount();
    if (count == null) {
      reasons.add("missing_class_count");
    } else if (count < SnapshotLabelIndex.MIN_CLASSES) {
      reasons.add("below_min_classes");
    }
    return new EligibilityInfo(
        reasons.isEmpty(), isLatest, superseded, nonOntology, count, SnapshotLabelIndex.MIN_CLASSES, List.copyOf(reasons));
  }

  private static List<String> buildFallbackReasons(
      IndexStatus status, @Nullable String labelProfile, @Nullable Boolean expectedPreferredOnly) {
    List<String> reasons = new ArrayList<>();
    if (!status.isHealthy()) {
      reasons.add("index_unavailable:" + status.wireName());
    }
    if (status == IndexStatus.HEALTHY_COMPANION) {
      reasons.add("first_request_async_verification");
      reasons.add("replacement_requires_reopen");
    }
    if (status == IndexStatus.HEALTHY_COMPANION || status == IndexStatus.EMBEDDED_VERIFIED) {
      reasons.add("short_or_non_ascii_query_without_usable_trigram");
      reasons.add("rooted_branch_or_empty_browse_query");
      if (Boolean.TRUE.equals(expectedPreferredOnly)) {
        reasons.add("preferred_only_skips_label_subquery_even_on_short_queries");
      }
    } else if ("no_label_table".equals(labelProfile)) {
      reasons.add("no_label_table_skips_label_index");
    }
    return reasons;
  }

  private static @Nullable String checkCatalogIdentityGuards(
      ExpectedIdentity expected,
      @Nullable String actualIri,
      @Nullable String actualBackend,
      String actualFileHash) {
    if (expected.ontologyIri() != null && !expected.ontologyIri().equals(actualIri)) {
      return "Expected ontology IRI '" + expected.ontologyIri() + "' did not match catalog identity '" + actualIri + "'.";
    }
    if (expected.backend() != null && !expected.backend().equals(actualBackend)) {
      return "Expected backend '" + expected.backend() + "' did not match catalog backend '" + actualBackend + "'.";
    }
    if (expected.fileHash() != null && !expected.fileHash().equalsIgnoreCase(actualFileHash)) {
      return "Expected raw file hash did not match catalog file_hash.";
    }
    return null;
  }

  private static @Nullable Boolean checkExpectedSourceSha(
      ExpectedIdentity expected, String actualSourceSha, @Nullable String catalogIdentityError) {
    boolean hasAny = expected.sourceSha256() != null || expected.ontologyIri() != null
        || expected.backend() != null || expected.fileHash() != null;
    if (!hasAny) {
      return null;
    }
    if (catalogIdentityError != null) {
      return false;
    }
    if (expected.sourceSha256() != null) {
      return actualSourceSha.equalsIgnoreCase(expected.sourceSha256());
    }
    return true;
  }

  private record ReleaseKey(String acronym, String versionId) {}

  private static List<ReleaseKey> selectInventoryReleases(
      CatalogStore catalog, String acronym, boolean includeIneligible) throws SQLException {
    boolean nonOntology = catalog.isNonOntologySource(acronym);
    Optional<CatalogStore.SnapshotInfo> latestOpt = catalog.resolveLatest(acronym);
    String latestVersion = latestOpt.map(CatalogStore.SnapshotInfo::versionId).orElse(null);
    List<CatalogStore.SnapshotInfo> candidates = includeIneligible
        ? catalog.listSnapshots(acronym)
        : catalog.listCurrentSnapshots(acronym);
    List<ReleaseKey> selected = new ArrayList<>();
    for (CatalogStore.SnapshotInfo snap : candidates) {
      Integer count = snap.classCount();
      boolean eligible = includeIneligible || (!nonOntology
          && (latestVersion == null || !latestVersion.equals(snap.versionId()))
          && count != null && count >= SnapshotLabelIndex.MIN_CLASSES);
      if (eligible) {
        selected.add(new ReleaseKey(snap.acronym(), snap.versionId()));
      }
    }
    return selected;
  }

  private static List<String> selectInventoryAcronyms(CatalogStore catalog, List<String> requested)
      throws SQLException {
    if (!requested.isEmpty()) {
      List<String> out = new ArrayList<>(new LinkedHashSet<>(requested));
      out.sort(Comparator.naturalOrder());
      return out;
    }
    List<String> out = new ArrayList<>();
    for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
      out.add(o.acronym());
    }
    out.sort(Comparator.naturalOrder());
    return out;
  }

  private static ReleaseInspection earlyReleaseRecord(
      CatalogStore.SnapshotInfo info,
      @Nullable String ontologyName,
      @Nullable String ontologyIri,
      @Nullable String backend,
      @Nullable String relSource,
      @Nullable String relCompanion,
      @Nullable String relManifest,
      EligibilityInfo eligibility,
      IndexStatus status,
      String recommendedAction,
      List<String> fallbackReasons,
      List<String> warnings,
      List<String> strayArtifacts,
      VerificationStats stats,
      @Nullable String detail) {
    return new ReleaseInspection(
        info.acronym(), info.versionId(), status,
        status.isHealthy(), status.isRepairable(), status.isActionableFailure(), recommendedAction,
        ontologyName, ontologyIri, backend, info.declaredVersion(), info.releasedAt(), info.fileHash(),
        relSource, relCompanion, relManifest,
        eligibility, null, null, "unknown", null, null,
        null, null, null, null, null, null, null, null, null, null,
        List.copyOf(fallbackReasons), List.copyOf(warnings), List.copyOf(strayArtifacts),
        stats, detail);
  }

  private static ReleaseInspection missingAcronymRecord(String acronym) {
    return new ReleaseInspection(
        acronym, "", IndexStatus.NOT_FOUND_IN_CATALOG,
        false, false, true, "verify_catalog_acronym",
        null, null, null, null, null, null, null, null, null,
        null, null, null, "unknown", null, null,
        null, null, null, null, null, null, null, null, null, null,
        List.of("not_found_in_catalog"), List.of(), List.of(),
        new VerificationStats(null, 0, null, 0, null, 0, 0, 0, 0, 0),
        "Ontology acronym not found in catalog.");
  }

  private static ReleaseInspection unsafeCatalogPathRecord(
      String acronym, String versionId, String detail, long startedNanos) {
    return new ReleaseInspection(
        acronym, versionId, IndexStatus.UNSAFE_PATH,
        false, false, true, "verify_catalog_file_path",
        null, null, null, null, null, null, null, null, null,
        null, null, null, "unknown", null, null,
        null, null, null, null, null, null, null, null, null, null,
        List.of("unsafe_path"), List.of(), List.of(),
        emptyVerification(startedNanos), detail);
  }

  private static ReleaseInspection inspectionErrorRecord(String acronym, String versionId, Exception failure) {
    return new ReleaseInspection(
        acronym, versionId, IndexStatus.INSPECTION_ERROR,
        false, false, true, "inspect_error_and_retry",
        null, null, null, null, null, null, null, null, null,
        null, null, null, "unknown", null, null,
        null, null, null, null, null, null, null, null, null, null,
        List.of("inspection_error"), List.of(), List.of(),
        new VerificationStats(null, 0, null, 0, null, 0, 0, 0, 0, 0),
        failure.getClass().getSimpleName() + ": " + failure.getMessage());
  }

  private static InspectionSummary buildSummary(
      List<ReleaseInspection> releases,
      List<OrphanArtifact> orphans,
      int totalEligibleBeforeLimit,
      boolean truncated,
      long totalDurationMs) {
    int healthy = 0;
    int embeddedVerified = 0;
    int healthyCompanion = 0;
    int repairable = 0;
    int unsupported = 0;
    int busy = 0;
    int actionable = 0;
    long srcBytes = 0;
    long cmpBytes = 0;
    Map<String, Integer> byStatus = new TreeMap<>();

    for (ReleaseInspection r : releases) {
      byStatus.merge(r.status().wireName(), 1, Integer::sum);
      if (r.healthy()) healthy++;
      if (r.status() == IndexStatus.EMBEDDED_VERIFIED) embeddedVerified++;
      if (r.status() == IndexStatus.HEALTHY_COMPANION) healthyCompanion++;
      if (r.repairable()) repairable++;
      if (r.status() == IndexStatus.UNSUPPORTED_LABEL_PROFILE) unsupported++;
      if (r.status() == IndexStatus.IN_PROGRESS_OR_BUSY) busy++;
      if (r.actionable()) actionable++;
      srcBytes += r.verification().sourceBytesHashed();
      cmpBytes += r.verification().companionBytesHashed();
    }
    return new InspectionSummary(
        releases.size(), healthy, embeddedVerified, healthyCompanion, repairable,
        unsupported, busy, actionable, orphans.size(), totalEligibleBeforeLimit, truncated,
        Map.copyOf(byStatus), srcBytes, cmpBytes, srcBytes + cmpBytes, totalDurationMs);
  }

  private static int computeInspectionExitCode(
      List<ReleaseInspection> releases, List<OrphanArtifact> orphans) {
    boolean anyActionable = false;
    boolean anyBusy = false;
    boolean anyRepairable = false;
    for (ReleaseInspection r : releases) {
      if (r.actionable()) anyActionable = true;
      else if (r.status() == IndexStatus.IN_PROGRESS_OR_BUSY) anyBusy = true;
      else if (r.repairable()) anyRepairable = true;
    }
    for (OrphanArtifact o : orphans) {
      if ("active_maintenance_lock".equals(o.kind())) anyBusy = true;
      else anyRepairable = true;
    }
    if (anyActionable) return EXIT_ACTIONABLE;
    if (anyBusy) return EXIT_BUSY;
    if (anyRepairable) return EXIT_REPAIRABLE;
    return EXIT_OK;
  }

  private static Connection openReadOnlySqlite(Path file) throws SQLException {
    return DriverManager.getConnection("jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1");
  }

  private static boolean hasSqliteSidecars(Path dbFile) {
    return Files.exists(Path.of(dbFile + "-wal"), LinkOption.NOFOLLOW_LINKS)
        || Files.exists(Path.of(dbFile + "-journal"), LinkOption.NOFOLLOW_LINKS)
        || Files.exists(Path.of(dbFile + "-shm"), LinkOption.NOFOLLOW_LINKS);
  }

  private static boolean isBusySql(SQLException e) {
    int code = e.getErrorCode();
    if (code == 5 || code == 6) return true; // SQLITE_BUSY, SQLITE_LOCKED
    String msg = e.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("SQLITE_LOCKED")
        || msg.contains("SQLITE_READONLY_ROLLBACK"));
  }

  static Path lockFileFor(Path targetIndex) {
    Path parent = Objects.requireNonNull(targetIndex.getParent());
    return parent.resolve("." + targetIndex.getFileName() + REPAIR_LOCK_SUFFIX);
  }

  private static Path canonicalLockKey(Path companion) {
    Path parent = companion.getParent();
    Path name = Objects.requireNonNull(companion.getFileName());
    if (parent != null) {
      return canonicalKeyBestEffort(parent).resolve(name);
    }
    return canonicalKeyBestEffort(companion);
  }

  private static Path canonicalKeyBestEffort(Path path) {
    try {
      return path.toRealPath();
    } catch (NoSuchFileException missing) {
      Path parent = path.getParent();
      if (parent != null) {
        try {
          return parent.toRealPath().resolve(path.getFileName());
        } catch (IOException ignored) {
          // Fall back to the normalized absolute path below.
        }
      }
      return path.toAbsolutePath().normalize();
    } catch (IOException e) {
      return path.toAbsolutePath().normalize();
    }
  }

  private static String relativizeSafe(Path realRoot, Path path) {
    try {
      Path normalized = path.toAbsolutePath().normalize();
      if (normalized.startsWith(realRoot)) {
        return realRoot.relativize(normalized).toString().replace('\\', '/');
      }
    } catch (IllegalArgumentException ignored) {
      // A path outside the root falls back to its file name below.
    }
    return path.getFileName() != null ? path.getFileName().toString() : "";
  }

  /** Whether nothing exists at {@code path}, or a directory does. A symlink, even to a directory, is neither. */
  private static boolean isAbsentOrDirectory(Path path) {
    return !Files.exists(path, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
  }

  private static @Nullable Long sizeIfRegular(Path path) {
    try {
      BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      return a.isRegularFile() ? a.size() : null;
    } catch (IOException e) {
      return null;
    }
  }

  private static long sizeIfRegularOrZero(Path path) {
    Long s = sizeIfRegular(path);
    return s == null ? 0L : s;
  }

  private static VerificationStats emptyVerification(long startedNanos) {
    return new VerificationStats(null, 0, null, 0, null, 0, 0, 0, 0, elapsedMillis(startedNanos));
  }

  private static long elapsedMillis(long startedNanos) {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
  }

  /**
   * Deletes a directory tree, continuing past entries that cannot be removed. Returns whether the
   * directory is gone afterwards; a failure leaves the rest of the tree for the caller to report.
   */
  private static boolean deleteTree(Path dir) {
    try (var walk = Files.walk(dir)) {
      List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path p : paths) {
        try {
          Files.deleteIfExists(p);
        } catch (IOException ignored) {
          // Keep going; the directory's survival below reports the failure.
        }
      }
    } catch (IOException | UncheckedIOException ignored) {
      // An unreadable tree, or a subdirectory the walk cannot enter, stays in place, which the
      // check below reports.
    }
    return !Files.exists(dir, LinkOption.NOFOLLOW_LINKS);
  }
}
