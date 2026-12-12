package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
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
 * A release ID alone cannot authenticate SQLite row IDs or a later name backfill.
 * Check both files once per store on first use, then retain the verified identities
 * for that store only. A missing, damaged or mismatched pair leaves searches usable.
 */
public final class SnapshotLabelIndex {
  private record Stamp(@Nullable Object key, long size, FileTime modified) {
    static Stamp of(Path path) throws IOException {
      BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class);
      if (!a.isRegularFile() || a.size() == 0 || Files.exists(Path.of(path + "-wal"))
          || Files.exists(Path.of(path + "-journal"))) {
        throw new IOException("Expected a closed, standalone SQLite file at " + path);
      }
      return new Stamp(a.fileKey(), a.size(), a.lastModifiedTime());
    }
  }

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

  private static Path manifest(Path file) {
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

  private static String hash(Path path) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      try (var input = new DigestInputStream(Files.newInputStream(path), digest)) {
        input.transferTo(OutputStream.nullOutputStream());
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static void attach(Connection db, Path file, String schema) throws SQLException {
    try (var ps = db.prepareStatement("ATTACH DATABASE ? AS " + schema)) {
      ps.setString(1, file.toUri().toASCIIString() + "?mode=ro&immutable=1");
      ps.execute();
    }
  }

  private static int dataVersion(Connection db) throws SQLException {
    try (var s = db.createStatement(); var rows = s.executeQuery("PRAGMA main.data_version")) {
      if (!rows.next()) throw new SQLException("Missing snapshot data version");
      return rows.getInt(1);
    }
  }

  private static boolean matches(Path source, Path index) {
    try {
      Path sums = manifest(index);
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
        attach(db, index, "postings");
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
    Path sums = manifest(staging);
    try {
      String digest = hash(source);
      try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + staging);
           var s = db.createStatement()) {
        attach(db, source, "snapshot");
        SnapshotStore.createLabelPostings(s);
        s.executeUpdate("INSERT INTO label_trigram(label_trigram) VALUES('integrity-check')");
      }
      if (!before.equals(Stamp.of(source)) || !digest.equals(hash(source))) {
        throw new IOException("Snapshot changed while indexing " + source);
      }
      Files.writeString(sums, digest + "\n" + hash(staging) + "\n");
      Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      Files.move(sums, manifest(target), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      return target;
    } finally {
      Files.deleteIfExists(sums);
      Files.deleteIfExists(staging);
    }
  }

  public static void main(String[] args) throws IOException, SQLException {
    if (args.length == 0) throw new IllegalArgumentException("Supply one or more snapshot paths");
    for (String path : args) System.out.println(build(Path.of(path)));
  }
}
