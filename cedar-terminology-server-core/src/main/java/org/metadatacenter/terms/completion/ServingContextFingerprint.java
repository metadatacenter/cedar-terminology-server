package org.metadatacenter.terms.completion;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.ServingContext;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SqliteHeaderToken;
import org.metadatacenter.terms.search.ResourceDescriptionService;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.CatalogStore.IndexedRelease;
import org.metadatacenter.terms.store.CatalogStore.OntologyPrior;
import org.metadatacenter.terms.store.CatalogStore.RankingSnapshot;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Captures and verifies the exact serving context and filesystem/SQLite generation tokens that a
 * grouped suggestions artifact depends on.
 *
 * <p>Uses actual server generation semantics — catalog release bindings, source visibility,
 * search-index inventory, ranking configuration and priors, plus SQLite database header counters
 * and file identity ({@code fileKey}, size, mtime, sidecar quiescence) — rather than relying on
 * filenames or timestamps alone.
 */
public final class ServingContextFingerprint {

  private static final byte[] SQLITE_MAGIC = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
  private static final int SQLITE_HEADER_BYTES = 100;

  private ServingContextFingerprint() {}

  /** Live filesystem + SQLite header watch token for a database file. */
  public record DatabaseStamp(
      @Nullable Object fileKey,
      long size,
      long lastModifiedNanos,
      SqliteHeaderToken header) {}

  /** Live filesystem watch token for a plain file (pointer or manifest). */
  public record PlainFileStamp(
      @Nullable Object fileKey,
      long size,
      long lastModifiedNanos) {}

  /** Live filesystem watch token for a served ontology snapshot file. */
  public record SnapshotWatch(
      String acronym,
      Path path,
      @Nullable Object fileKey,
      long size,
      long lastModifiedNanos) {}

  /** Verified point-in-time capture of logical serving context and file watch tokens. */
  public record LiveContext(
      ServingContext servingContext,
      DatabaseStamp catalogStamp,
      DatabaseStamp indexStamp,
      List<SnapshotWatch> allSnapshots) {}

  /** Raised when inputs change mid-capture or cannot be read reliably. */
  public static final class ContextUnavailableException extends IOException {
    public ContextUnavailableException(String message) {
      super(message);
    }

    public ContextUnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * Captures a consistent, quiescent serving context across catalog, search index, served
   * snapshots, visibility allowlist, and ranking configuration.
   */
  public static LiveContext capture(Path catalogPath, Path indexPath,
                                    CatalogSnapshotProvider provider, SearchIndexStore index,
                                    RankingConfig rankingConfig)
      throws IOException, SQLException {
    DatabaseStamp catalogBefore = captureDatabaseStamp(catalogPath)
        .orElseThrow(() -> new ContextUnavailableException("Catalog is missing, unreadable, or non-quiescent: " + catalogPath));
    DatabaseStamp indexBefore = captureDatabaseStamp(indexPath)
        .orElseThrow(() -> new ContextUnavailableException("Search index is missing, unreadable, or non-quiescent: " + indexPath));

    Map<String, SearchIndexStore.IndexEntry> fullInventory = new TreeMap<>(index.indexInventory());
    long indexTermCount = index.termCount();
    boolean maintainsLabelOrder = index.maintainsLabelOrder();

    Map<String, String> allowedIndexedVersions = new LinkedHashMap<>();
    for (var entry : fullInventory.entrySet()) {
      if (provider.serves(entry.getKey())) {
        allowedIndexedVersions.put(entry.getKey(), entry.getValue().versionId());
      }
    }

    Map<String, IndexedRelease> releases = provider.catalog().indexedReleases(allowedIndexedVersions);
    TreeMap<String, IndexedRelease> servedReleases = new TreeMap<>();
    List<SnapshotWatch> allSnapshots = new ArrayList<>();

    for (var entry : releases.entrySet()) {
      String acronym = entry.getKey();
      IndexedRelease release = entry.getValue();
      String filePath = release.snapshot().filePath();
      if (filePath == null) throw new ContextUnavailableException("Missing snapshot path: " + acronym);
      Path snapPath = Path.of(filePath);
      Optional<PlainFileStamp> snapStamp = capturePlainFileStamp(snapPath);
      if (snapStamp.isEmpty()) throw new ContextUnavailableException("Missing served snapshot: " + acronym);
      servedReleases.put(acronym, release);
    }

    MessageDigest releasesDigest = sha256();
    bindFile(releasesDigest, catalogBefore.fileKey(), catalogBefore.size(), catalogBefore.lastModifiedNanos());
    bindFile(releasesDigest, indexBefore.fileKey(), indexBefore.size(), indexBefore.lastModifiedNanos());
    int servedCount = 0;
    for (var entry : servedReleases.entrySet()) {
      String acronym = entry.getKey();
      IndexedRelease release = entry.getValue();
      CatalogStore.SnapshotInfo snap = release.snapshot();
      Path indexedSnapPath = Path.of(Objects.requireNonNull(snap.filePath()));
      PlainFileStamp indexedStamp = capturePlainFileStamp(indexedSnapPath)
          .orElseThrow(() -> new ContextUnavailableException("Served snapshot became unreadable: " + acronym));

      List<SnapshotWatch> watches = new ArrayList<>();
      watches.add(new SnapshotWatch(acronym, indexedSnapPath, indexedStamp.fileKey(),
          indexedStamp.size(), indexedStamp.lastModifiedNanos()));

      // Mirror VersionAwareSearchService.sourceSystemOf(acronym) + indexedSourceBlock(...)
      String latestSystem = SearchRequest.BIOPORTAL;
      boolean latestReadable = false;
      Optional<CatalogStore.SnapshotInfo> latestInfo = provider.snapshotInfo(acronym, null);
      if (latestInfo.isPresent() && latestInfo.get().filePath() != null) {
        Path latestPath = Path.of(latestInfo.get().filePath());
        Optional<PlainFileStamp> latestStamp = latestPath.equals(indexedSnapPath)
            ? Optional.of(indexedStamp)
            : capturePlainFileStamp(latestPath);
        if (latestStamp.isPresent()) {
          latestReadable = true;
          if (!latestPath.equals(indexedSnapPath)) {
            watches.add(new SnapshotWatch(acronym, latestPath, latestStamp.get().fileKey(),
                latestStamp.get().size(), latestStamp.get().lastModifiedNanos()));
          }
          Optional<SnapshotStore> latestStore = provider.forOntology(acronym);
          if (latestStore.isPresent()) {
            latestSystem = ResourceDescriptionService.presentation(latestStore.get())
                .map(SourcePresentation::sourceSystem)
                .orElse(SearchRequest.BIOPORTAL);
          }
        }
      }

      Optional<SnapshotStore> indexedStore = provider.forOntology(acronym, snap.versionId());
      if (indexedStore.isEmpty()) {
        throw new ContextUnavailableException("Indexed snapshot could not be opened for " + acronym);
      }
      String indexedSystem = ResourceDescriptionService.presentation(indexedStore.get())
          .map(SourcePresentation::sourceSystem)
          .orElse(SearchRequest.BIOPORTAL);

      // The open provider can still hold a connection to a replaced file. Persist the
      // identity of the actual local inputs, even for a reload in a different process.
      for (SnapshotWatch watch : watches) {
        bindFile(releasesDigest, watch.fileKey(), watch.size(), watch.lastModifiedNanos());
      }
      allSnapshots.addAll(watches);

      updateField(releasesDigest, acronym);
      updateField(releasesDigest, snap.versionId());
      updateField(releasesDigest, snap.fileHash());
      updateField(releasesDigest, latestSystem);
      updateField(releasesDigest, Boolean.toString(latestReadable));
      updateField(releasesDigest, indexedSystem);
      updateField(releasesDigest, release.authority());
      updateField(releasesDigest, snap.effectiveDate());
      updateField(releasesDigest, snap.declaredVersion());
      updateField(releasesDigest, Boolean.toString(release.superseded()));
      updateField(releasesDigest, release.name());
      updateField(releasesDigest, release.iri());
      servedCount++;
    }
    String servedReleasesHex = hex(releasesDigest);

    MessageDigest inventoryDigest = sha256();
    updateField(inventoryDigest, Long.toString(indexTermCount));
    updateField(inventoryDigest, Boolean.toString(maintainsLabelOrder));
    for (var entry : fullInventory.entrySet()) {
      updateField(inventoryDigest, entry.getKey());
      updateField(inventoryDigest, entry.getValue().versionId());
      updateField(inventoryDigest, Long.toString(entry.getValue().terms()));
      updateField(inventoryDigest, entry.getValue().indexedAt());
    }
    String indexInventoryHex = hex(inventoryDigest);

    RankingSnapshot rankingSnapshot = rankingConfig.rankingEnabled()
        ? provider.catalog().loadRankingSnapshot()
        : RankingSnapshot.EMPTY;
    String rankingDataHex = hashRankingSnapshot(rankingSnapshot);

    // Re-check file stamps AFTER reading to prevent a torn snapshot capture.
    DatabaseStamp catalogAfter = captureDatabaseStamp(catalogPath)
        .orElseThrow(() -> new ContextUnavailableException("Catalog became unavailable during capture"));
    DatabaseStamp indexAfter = captureDatabaseStamp(indexPath)
        .orElseThrow(() -> new ContextUnavailableException("Search index became unavailable during capture"));
    if (!catalogBefore.equals(catalogAfter) || !indexBefore.equals(indexAfter)) {
      throw new ContextUnavailableException("Catalog or search index changed during context capture");
    }
    for (SnapshotWatch watch : allSnapshots) {
      if (!isSnapshotUnchanged(watch)) {
        throw new ContextUnavailableException("Served snapshot changed during context capture: " + watch.acronym());
      }
    }

    String contextDigest = computeContextDigest(
        GroupedSuggestionsContract.SEMANTICS_VERSION,
        rankingConfig,
        rankingDataHex,
        rankingSnapshot.formulaVersion(),
        rankingSnapshot.computedAt(),
        servedCount,
        servedReleasesHex,
        fullInventory.size(),
        indexTermCount,
        maintainsLabelOrder,
        indexInventoryHex,
        catalogAfter.header(),
        indexAfter.header());

    ServingContext servingContext = new ServingContext(
        contextDigest,
        GroupedSuggestionsContract.SEMANTICS_VERSION,
        rankingConfig,
        rankingDataHex,
        rankingSnapshot.formulaVersion(),
        rankingSnapshot.computedAt(),
        servedCount,
        servedReleasesHex,
        fullInventory.size(),
        indexTermCount,
        maintainsLabelOrder,
        indexInventoryHex,
        catalogAfter.header(),
        indexAfter.header());

    return new LiveContext(servingContext, catalogAfter, indexAfter,
        List.copyOf(allSnapshots));
  }

  private static void bindFile(MessageDigest digest, @Nullable Object key, long size, long nanos)
      throws ContextUnavailableException {
    if (key == null) throw new ContextUnavailableException("Local filesystem has no stable file identity");
    updateField(digest, key.toString());
    updateField(digest, Long.toString(size));
    updateField(digest, Long.toString(nanos));
  }

  /** Snapshot availability is checked separately before returning a hit. */
  public static boolean isFastCheckValid(LiveContext baseline, Path catalogPath, Path indexPath) {
    Optional<DatabaseStamp> cat = captureDatabaseStamp(catalogPath);
    if (cat.isEmpty() || !cat.get().equals(baseline.catalogStamp())) {
      return false;
    }
    Optional<DatabaseStamp> idx = captureDatabaseStamp(indexPath);
    if (idx.isEmpty() || !idx.get().equals(baseline.indexStamp())) {
      return false;
    }
    return true;
  }

  public static boolean areSnapshotsUnchanged(List<SnapshotWatch> watches) {
    for (SnapshotWatch watch : watches) {
      if (!isSnapshotUnchanged(watch)) {
        return false;
      }
    }
    return true;
  }

  public static boolean isSnapshotUnchanged(SnapshotWatch watch) {
    if (hasActiveSidecar(watch.path(), "-wal") || hasActiveSidecar(watch.path(), "-journal")) return false;
    Optional<PlainFileStamp> current = capturePlainFileStamp(watch.path());
    if (current.isEmpty()) {
      return false;
    }
    PlainFileStamp stamp = current.get();
    return Objects.equals(watch.fileKey(), stamp.fileKey())
        && watch.size() == stamp.size()
        && watch.lastModifiedNanos() == stamp.lastModifiedNanos();
  }

  /**
   * Captures a database file's identity, quiescence (no non-empty WAL or rollback journal), and
   * SQLite 3 header counters. Returns empty if missing, unreadable, non-SQLite, or non-quiescent.
   */
  public static Optional<DatabaseStamp> captureDatabaseStamp(Path file) {
    try {
      if (!Files.isReadable(file)) {
        return Optional.empty();
      }
      if (hasActiveSidecar(file, "-journal") || hasActiveSidecar(file, "-wal")) {
        return Optional.empty();
      }
      BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
      if (!attrs.isRegularFile() || attrs.size() < SQLITE_HEADER_BYTES) {
        return Optional.empty();
      }
      Optional<SqliteHeaderToken> header = readSqliteHeader(file, attrs.size());
      if (header.isEmpty()) {
        return Optional.empty();
      }
      // Guard against concurrent write starting right as header was read.
      if (hasActiveSidecar(file, "-journal") || hasActiveSidecar(file, "-wal")) {
        return Optional.empty();
      }
      return Optional.of(new DatabaseStamp(
          attrs.fileKey(),
          attrs.size(),
          attrs.lastModifiedTime().toInstant().getEpochSecond() * 1_000_000_000L
              + attrs.lastModifiedTime().toInstant().getNano(),
          header.get()));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  public static Optional<PlainFileStamp> capturePlainFileStamp(Path file) {
    try {
      if (!Files.isReadable(file)) {
        return Optional.empty();
      }
      BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
      if (!attrs.isRegularFile()) {
        return Optional.empty();
      }
      return Optional.of(new PlainFileStamp(
          attrs.fileKey(),
          attrs.size(),
          attrs.lastModifiedTime().toInstant().getEpochSecond() * 1_000_000_000L
              + attrs.lastModifiedTime().toInstant().getNano()));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  static Optional<SqliteHeaderToken> readSqliteHeader(Path file, long fileSize) throws IOException {
    byte[] header = new byte[SQLITE_HEADER_BYTES];
    try (SeekableByteChannel channel = Files.newByteChannel(file, StandardOpenOption.READ)) {
      ByteBuffer buf = ByteBuffer.wrap(header);
      while (buf.hasRemaining()) {
        int n = channel.read(buf);
        if (n < 0) {
          return Optional.empty();
        }
      }
    }
    for (int i = 0; i < SQLITE_MAGIC.length; i++) {
      if (header[i] != SQLITE_MAGIC[i]) {
        return Optional.empty();
      }
    }
    ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
    int rawPageSize = bb.getShort(16) & 0xFFFF;
    int pageSize = rawPageSize == 1 ? 65536 : rawPageSize;
    long fileChangeCounter = Integer.toUnsignedLong(bb.getInt(24));
    long pageCount = Integer.toUnsignedLong(bb.getInt(28));
    long schemaCookie = Integer.toUnsignedLong(bb.getInt(40));
    long versionValidFor = Integer.toUnsignedLong(bb.getInt(92));
    return Optional.of(new SqliteHeaderToken(
        fileChangeCounter, pageCount, schemaCookie, versionValidFor, pageSize, fileSize));
  }

  private static boolean hasActiveSidecar(Path dbFile, String suffix) {
    Path sidecar = Path.of(dbFile.toString() + suffix);
    try {
      if (!Files.exists(sidecar)) {
        return false;
      }
      // A non-empty WAL or rollback journal indicates uncheckpointed or in-flight writes.
      return !Files.isRegularFile(sidecar) || Files.size(sidecar) > 0;
    } catch (IOException e) {
      return true;
    }
  }

  public static String sha256File(Path file) throws IOException {
    MessageDigest md = sha256();
    byte[] buffer = new byte[64 * 1024];
    try (InputStream in = Files.newInputStream(file)) {
      int n;
      while ((n = in.read(buffer)) >= 0) {
        if (n > 0) {
          md.update(buffer, 0, n);
        }
      }
    }
    return hex(md);
  }

  public static String computeContextDigest(
      int semanticsVersion,
      RankingConfig rankingConfig,
      String rankingDataDigest,
      @Nullable String rankingFormulaVersion,
      @Nullable String rankingComputedAt,
      int servedReleaseCount,
      String servedReleasesDigest,
      int indexOntologyCount,
      long indexTermCount,
      boolean indexMaintainsLabelOrder,
      String indexInventoryDigest,
      SqliteHeaderToken catalogHeader,
      SqliteHeaderToken indexHeader) {
    MessageDigest md = sha256();
    updateField(md, Integer.toString(semanticsVersion));
    updateField(md, Boolean.toString(rankingConfig.rankingEnabled()));
    updateField(md, Boolean.toString(rankingConfig.definitionBeforePrior()));
    updateField(md, Long.toString(Double.doubleToLongBits(rankingConfig.definitionBonus())));
    updateField(md, Long.toString(Double.doubleToLongBits(rankingConfig.branchDefinitionBonus())));
    updateField(md, Long.toString(Double.doubleToLongBits(rankingConfig.branchBreadthBonus())));
    updateField(md, rankingDataDigest);
    updateField(md, rankingFormulaVersion);
    updateField(md, rankingComputedAt);
    updateField(md, Integer.toString(servedReleaseCount));
    updateField(md, servedReleasesDigest);
    updateField(md, Integer.toString(indexOntologyCount));
    updateField(md, Long.toString(indexTermCount));
    updateField(md, Boolean.toString(indexMaintainsLabelOrder));
    updateField(md, indexInventoryDigest);
    updateHeader(md, catalogHeader);
    updateHeader(md, indexHeader);
    return hex(md);
  }

  private static String hashRankingSnapshot(RankingSnapshot snapshot) {
    MessageDigest md = sha256();
    updateField(md, snapshot.formulaVersion());
    updateField(md, snapshot.computedAt());
    TreeMap<String, OntologyPrior> sortedPriors = new TreeMap<>(snapshot.priors());
    updateField(md, Integer.toString(sortedPriors.size()));
    for (var entry : sortedPriors.entrySet()) {
      OntologyPrior p = entry.getValue();
      updateField(md, p.acronym());
      updateField(md, Long.toString(Double.doubleToLongBits(p.priorScore())));
      updateField(md, Boolean.toString(p.retired()));
      updateField(md, p.formulaVersion());
      updateField(md, p.computedAt());
    }
    TreeMap<String, Set<String>> sortedPrefixes = new TreeMap<>(snapshot.basePrefixes());
    updateField(md, Integer.toString(sortedPrefixes.size()));
    for (var entry : sortedPrefixes.entrySet()) {
      updateField(md, entry.getKey());
      TreeSet<String> prefixes = new TreeSet<>(entry.getValue());
      updateField(md, Integer.toString(prefixes.size()));
      for (String prefix : prefixes) {
        updateField(md, prefix);
      }
    }
    return hex(md);
  }

  private static void updateHeader(MessageDigest md, SqliteHeaderToken token) {
    updateField(md, Long.toString(token.fileChangeCounter()));
    updateField(md, Long.toString(token.pageCount()));
    updateField(md, Long.toString(token.schemaCookie()));
    updateField(md, Long.toString(token.versionValidFor()));
    updateField(md, Integer.toString(token.pageSize()));
    updateField(md, Long.toString(token.fileSize()));
  }

  static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  static void updateField(MessageDigest md, @Nullable String value) {
    if (value == null) {
      md.update((byte) 0);
      return;
    }
    md.update((byte) 1);
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    ByteBuffer len = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(bytes.length);
    md.update(len.array());
    md.update(bytes);
  }

  static void updateBytes(MessageDigest md, byte[] bytes) {
    ByteBuffer len = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(bytes.length);
    md.update(len.array());
    md.update(bytes);
  }

  static String hex(MessageDigest md) {
    return HexFormat.of().formatHex(md.digest());
  }
}
