package org.metadatacenter.terms.refresh;

import org.metadatacenter.config.TerminologyPolicy.Ingestion;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** One private worker directory at a time under the catalog writer lock. */
final class StagingArea implements AutoCloseable {
  private static final long MIB = 1024L * 1024;
  private static final String OWNER = ".worker-pid";
  private final Path root;
  private final Ingestion policy;
  private final long remaining;
  final Path work;

  static final class StagingLimitExceeded extends IOException {}

  StagingArea(Path root, Ingestion policy) throws IOException {
    this.root = Files.createDirectories(root);
    this.policy = policy;
    expire(root, Instant.now().minus(policy.abandonedAfterDays(), ChronoUnit.DAYS));
    remaining = policy.maxStagingMiB() * MIB - size(root);
    if (remaining <= 0 || lowSpace()) throw new StagingLimitExceeded();
    work = Files.createTempDirectory(root, ".pending-");
  }

  void track(Process child) throws IOException {
    Files.writeString(work.resolve(OWNER), Long.toString(child.pid()), StandardOpenOption.CREATE_NEW);
  }

  private boolean lowSpace() throws IOException {
    return Files.getFileStore(root).getUsableSpace() < policy.minFreeMiB() * MIB;
  }

  // Check while the worker runs and after it exits. Only a result within budget can be retained.
  void check() throws IOException {
    if (lowSpace() || size(work) > remaining) throw new StagingLimitExceeded();
  }

  void retain() throws IOException {
    check();
    try (var paths = Files.list(work)) {
      var candidates = paths.filter(p -> p.getFileName().toString().matches("[a-f0-9]{64}") &&
          Files.isDirectory(p, NOFOLLOW_LINKS)).toList();
      if (candidates.size() != 1) throw new IOException("Expected one candidate");
      Path directory = candidates.get(0);
      Path target = root.resolve(directory.getFileName());
      if (Files.exists(target, NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
      Files.move(directory, target, StandardCopyOption.ATOMIC_MOVE);
    }
  }

  private static long size(Path directory) throws IOException {
    var visitor = new SimpleFileVisitor<Path>() {
      long bytes;
      @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
        bytes += attrs.size();
        return FileVisitResult.CONTINUE;
      }
      @Override public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
        // The worker can remove journals and intermediate files between listing and stat.
        if (error instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
        throw error;
      }
    };
    Files.walkFileTree(directory, visitor);
    return visitor.bytes;
  }

  static void expire(Path root, Instant before) throws IOException {
    // Never expire a completed candidate, an unmarked directory, or a live orphan worker.
    try (var paths = Files.newDirectoryStream(root, ".pending-*")) {
      for (Path dir : paths) {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) continue;
        Path owner = dir.resolve(OWNER);
        if (!Files.isRegularFile(owner, NOFOLLOW_LINKS) ||
            !Files.getLastModifiedTime(owner, NOFOLLOW_LINKS).toInstant().isBefore(before)) continue;
        try {
          long pid = Long.parseLong(Files.readString(owner));
          if (pid > 0 && ProcessHandle.of(pid).isEmpty()) remove(dir);
        } catch (NumberFormatException ignored) {
          // Unrecognized ownership evidence is not sufficient for deletion.
        }
      }
    }
  }

  private static void remove(Path directory) throws IOException {
    try (var paths = Files.walk(directory)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
    }
  }

  @Override public void close() throws IOException { remove(work); }
}
