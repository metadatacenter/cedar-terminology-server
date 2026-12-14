package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Optional trigram postings for an existing immutable release. Run this class offline
 * with the paths of selected snapshot files, then reopen the stores to pick up the
 * new indexes. Neither the catalog nor the releases are changed. Removing the two
 * derived files under .label-index restores the original scan on the next open.
 *
 * To plan historical coverage for selected sources, run
 * {@code SnapshotLabelIndex --history catalog.sqlite NCIT MESH}. Add {@code --apply}
 * immediately after the catalog path to build the missing indexes. This uses the
 * selectable releases and the ingest size threshold. For a known superseded pin or
 * to replace a damaged index, pass the individual snapshot path explicitly.
 *
 * A release ID alone cannot authenticate SQLite row IDs or a later name backfill.
 * Check both files once per store on first use, then retain the verified identities
 * for that store only. A missing, damaged or mismatched pair leaves searches usable.
 */
public final class SnapshotLabelIndex {
  /** Use the same cutoff for offline indexing and new ingests. */
  public static final int MIN_CLASSES = 100_000;

  record Stamp(@Nullable Object key, long size, FileTime modified) {
    static Stamp of(Path path) throws IOException {
      BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class);
      if (!a.isRegularFile() || a.size() == 0 || Files.exists(Path.of(path + "-wal"))
          || Files.exists(Path.of(path + "-journal"))) {
        throw new IOException("Expected a closed, standalone SQLite file at " + path);
      }
      return new Stamp(a.fileKey(), a.size(), a.lastModifiedTime());
    }
  }

  record HashedFile(String sha256, long bytes, long elapsedMillis) {}

  record ManifestDigests(String sourceSha256, String indexSha256) {}

  private final Path source;
  private final Path index;
  private final Stamp sourceStamp;
  private final Stamp indexStamp;
  private final Map<Connection, Integer> readers = new HashMap<>();
  // Hashing a multi-gigabyte release can take seconds. Serialize this optional
  // work across snapshots, retire the idle worker, and keep serving ordinary scans.
  private static final Executor VERIFIER = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
      new LinkedBlockingQueue<>(), job -> {
        Thread thread = new Thread(job, "snapshot-index-verifier");
        thread.setDaemon(true);
        return thread;
      });

  private @Nullable CompletableFuture<Boolean> verification;
  private boolean disabled;

  private SnapshotLabelIndex(Path source, Path index) throws IOException {
    this.source = source;
    this.index = index;
    sourceStamp = Stamp.of(source);
    indexStamp = Stamp.of(index);
  }

  static Path fileFor(Path source) {
    return source.resolveSibling(".label-index").resolve(source.getFileName() + ".fts5");
  }

  static Path manifestFor(Path file) {
    return Path.of(file + ".sha256");
  }

  static @Nullable SnapshotLabelIndex find(Path source) {
    Path file = fileFor(source);
    if (!Files.isRegularFile(file)) return null;
    try {
      return new SnapshotLabelIndex(source, file);
    } catch (IOException unavailable) {
      return null;
    }
  }

  static @Nullable SnapshotLabelIndex forCandidate(Path source, Path candidateIndex) {
    if (!Files.isRegularFile(candidateIndex)) return null;
    try {
      return new SnapshotLabelIndex(source, candidateIndex);
    } catch (IOException unavailable) {
      return null;
    }
  }

  static String hash(Path path) throws IOException {
    return hashWithStats(path).sha256();
  }

  static HashedFile hashWithStats(Path path) throws IOException {
    long started = System.nanoTime();
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      long total = 0;
      byte[] buffer = new byte[64 * 1024];
      try (var input = Files.newInputStream(path)) {
        int read;
        while ((read = input.read(buffer)) >= 0) {
          if (read > 0) {
            digest.update(buffer, 0, read);
            total += read;
          }
        }
      }
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      return new HashedFile(HexFormat.of().formatHex(digest.digest()), total, elapsedMs);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  static String formatManifest(String sourceSha256, String indexSha256) {
    return sourceSha256 + "\n" + indexSha256 + "\n";
  }

  static @Nullable ManifestDigests parseManifest(Path sums) throws IOException {
    if (!Files.isRegularFile(sums) || Files.size(sums) != 130) {
      return null;
    }
    String content;
    try {
      content = Files.readString(sums, StandardCharsets.US_ASCII);
    } catch (java.nio.charset.MalformedInputException badEncoding) {
      return null;
    }
    if (content.length() != 130 || content.charAt(64) != '\n' || content.charAt(129) != '\n') {
      return null;
    }
    String sourceDigest = content.substring(0, 64);
    String indexDigest = content.substring(65, 129);
    if (!isLowerHex64(sourceDigest) || !isLowerHex64(indexDigest)) {
      return null;
    }
    return new ManifestDigests(sourceDigest, indexDigest);
  }

  static boolean isLowerHex64(@Nullable String value) {
    if (value == null || value.length() != 64) {
      return false;
    }
    for (int i = 0; i < 64; i++) {
      char c = value.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
        return false;
      }
    }
    return true;
  }

  static void attachReadOnly(Connection db, Path file, String schema) throws SQLException {
    try (var ps = db.prepareStatement("ATTACH DATABASE ? AS " + schema)) {
      ps.setString(1, file.toUri().toASCIIString() + "?mode=ro&immutable=1");
      ps.execute();
    }
  }

  static void fsyncFile(Path file) throws IOException {
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
      channel.force(true);
    }
  }

  static HashedFile buildCandidate(
      Path source, Path staging, Path sums, Stamp expectedBefore, String expectedSourceDigest)
      throws IOException, SQLException {
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + staging);
         var s = db.createStatement()) {
      attachReadOnly(db, source, "snapshot");
      SnapshotStore.createLabelPostings(s);
      s.executeUpdate("INSERT INTO label_trigram(label_trigram) VALUES('integrity-check')");
      try (var rs = s.executeQuery("PRAGMA integrity_check")) {
        if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
          throw new SQLException("Candidate label index failed SQLite integrity_check");
        }
      }
    }
    if (!expectedBefore.equals(Stamp.of(source)) || !expectedSourceDigest.equals(hash(source))) {
      throw new IOException("Snapshot changed while indexing " + source);
    }
    fsyncFile(staging);
    HashedFile stagedHash = hashWithStats(staging);
    Files.writeString(sums, formatManifest(expectedSourceDigest, stagedHash.sha256()), StandardCharsets.US_ASCII);
    fsyncFile(sums);
    return stagedHash;
  }

  private static int dataVersion(Connection db) throws SQLException {
    try (var s = db.createStatement(); var rows = s.executeQuery("PRAGMA main.data_version")) {
      if (!rows.next()) throw new SQLException("Missing snapshot data version");
      return rows.getInt(1);
    }
  }

  private static boolean matches(Path source, Path index) {
    try {
      Path sums = manifestFor(index);
      return Files.size(sums) == 130 && Files.readString(sums).equals(hash(source) + "\n" + hash(index) + "\n");
    } catch (IOException unavailable) {
      return false;
    }
  }

  synchronized boolean available(Connection db, boolean waitForVerification) {
    if (disabled) return false;
    if (verification == null) {
      // Only paths cross to the worker. It never touches a store or a JDBC connection.
      Path snapshot = source;
      Path postings = index;
      verification = CompletableFuture.supplyAsync(() -> matches(snapshot, postings), VERIFIER)
          .exceptionally(failure -> false);
    }
    if (!waitForVerification && !verification.isDone()) return false;
    if (!verification.join()) return disable();
    try {
      int version = dataVersion(db);
      Integer original = readers.get(db);
      if (original == null) {
        attachReadOnly(db, index, "postings");
        readers.put(db, version);
      } else if (original != version) {
        return disable();
      }
      if (sourceStamp.equals(Stamp.of(source)) && indexStamp.equals(Stamp.of(index))) return true;
    } catch (IOException | SQLException unavailable) {
      // This optimization must never make the original snapshot unavailable.
    }
    return disable();
  }

  private boolean disable() {
    disabled = true;
    return false;
  }

  /** Publish completed files only. A reader between the two moves must verify the pair too. */
  public static Path build(Path source) throws IOException, SQLException {
    Stamp before = Stamp.of(source);
    Path target = fileFor(source);
    Files.createDirectories(target.getParent());
    Path staging = Files.createTempFile(target.getParent(), "labels-", ".tmp");
    Path sums = manifestFor(staging);
    try {
      String digest = hash(source);
      buildCandidate(source, staging, sums, before, digest);
      Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      Files.move(sums, manifestFor(target), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      return target;
    } finally {
      Files.deleteIfExists(sums);
      Files.deleteIfExists(staging);
    }
  }

  static void history(String catalogPath, List<String> acronyms, boolean apply, java.io.PrintStream out)
      throws IOException, SQLException {
    if (acronyms.isEmpty()) throw new IllegalArgumentException("Select one or more ontology acronyms");
    List<CatalogStore.SnapshotInfo> releases = new ArrayList<>();
    // Resolve every source before writing anything. The latest release already
    // participates in the shared search index. Explicit older pins stay resolvable.
    try (var catalog = CatalogStore.openForRead(catalogPath)) {
      for (String acronym : new LinkedHashSet<>(acronyms)) {
        String latest = catalog.resolveLatest(acronym)
            .orElseThrow(() -> new IllegalArgumentException("No latest release for " + acronym)).versionId();
        for (var release : catalog.listCurrentSnapshots(acronym)) {
          Integer count = release.classCount();
          if (!latest.equals(release.versionId()) && count != null && count >= MIN_CLASSES) {
            releases.add(release);
          }
        }
      }
    }
    for (var release : releases) {
      String id = release.acronym() + "@" + release.versionId();
      String path = release.filePath();
      if (path == null || !Files.isRegularFile(Path.of(path))) {
        out.println("missing snapshot " + id);
        continue;
      }
      Path source = Path.of(path);
      Path target = fileFor(source);
      try (var reader = SnapshotStore.openForRead(path)) {
        if (!reader.hasLabelTable()) {
          out.println("no label table " + id);
          continue;
        }
        if (reader.hasLabelIndex()) {
          out.println("indexed " + id);
          continue;
        }
      }
      if (Files.exists(target) || Files.exists(manifestFor(target))) {
        out.println("check existing files " + id);
      } else if (apply) {
        out.println("built " + id + " " + Files.size(build(source)) + " bytes");
      } else {
        out.println("planned " + id + " " + release.classCount() + " classes");
      }
    }
  }

  public static void main(String[] args) throws IOException, SQLException {
    if (args.length == 0) throw new IllegalArgumentException("Supply one or more snapshot paths");
    if ("inspect".equals(args[0]) || "repair".equals(args[0])
        || "help".equals(args[0]) || "--help".equals(args[0]) || "-h".equals(args[0])) {
      int code = SnapshotLabelIndexCli.run(args, System.out, System.err);
      if (code != 0) {
        System.exit(code);
      }
      return;
    }
    if ("--history".equals(args[0])) {
      if (args.length < 3) throw new IllegalArgumentException("Usage: --history CATALOG [--apply] ACRONYM ...");
      boolean apply = "--apply".equals(args[2]);
      history(args[1], Arrays.asList(args).subList(apply ? 3 : 2, args.length), apply, System.out);
      return;
    }
    for (String path : args) System.out.println(build(Path.of(path)));
  }
}
