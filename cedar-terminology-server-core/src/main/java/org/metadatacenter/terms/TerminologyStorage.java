package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.Set;

/** Logical file sizes. Never walk the whole catalog parent, which may also contain backups or unrelated data. */
public record TerminologyStorage(long catalog, long index, long telemetry, long snapshots, long downloads,
    long workingCopies, long unreferenced, long other, int readErrors) {

  static final class Collector extends SimpleFileVisitor<Path> {
    private final Set<Object> counted = new HashSet<>();
    private long snapshots, downloads, workingCopies, unreferenced, other;
    private int errors;

    @Nullable Long snapshot(@Nullable String name) {
      if (name == null) return null;
      Path path = Path.of(name).toAbsolutePath().normalize();
      try {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class);
        if (!attributes.isRegularFile()) return null;
        if (counted.add(identity(path, attributes))) snapshots += attributes.size();
        return attributes.size();
      } catch (IOException e) {
        return null;
      }
    }

    TerminologyStorage measure(Path catalog, @Nullable Path index, Path telemetry) {
      long catalogBytes = database(catalog);
      long indexBytes = index == null ? 0 : database(index);
      long telemetryBytes = database(telemetry);
      Path root = catalog.resolveSibling("snapshots");
      try {
        if (!Files.notExists(root)) Files.walkFileTree(root, this);
      } catch (IOException e) {
        errors++;
      }
      return new TerminologyStorage(catalogBytes, indexBytes, telemetryBytes, snapshots, downloads,
          workingCopies, unreferenced, other, errors);
    }

    private long database(Path file) {
      long total = 0;
      for (String suffix : new String[]{"", "-wal", "-shm", "-journal"}) {
        Path path = Path.of(file + suffix).toAbsolutePath().normalize();
        try {
          if (!Files.isRegularFile(path)) continue;
          var attributes = Files.readAttributes(path, BasicFileAttributes.class);
          if (counted.add(identity(path, attributes))) total += attributes.size();
        } catch (IOException e) {
          errors++;
        }
      }
      return total;
    }

    // A stored acronym may differ in case from the directory entry on a case-insensitive volume.
    private static Object identity(Path path, BasicFileAttributes attrs) throws IOException {
      Object key = attrs.fileKey();
      return key == null ? path.toRealPath() : key;
    }

    @Override
    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
      if (!attrs.isRegularFile() || !counted.add(identity(file, attrs))) return FileVisitResult.CONTINUE;
      String name = file.getFileName().toString();
      Path parent = file.getParent();
      boolean raw = parent != null && parent.endsWith("raw");
      if (raw && (name.endsWith(".gz") || name.endsWith(".raw"))) downloads += attrs.size();
      else if (raw && (name.endsWith(".expanded") || name.endsWith(".noimports"))) workingCopies += attrs.size();
      else if (name.matches("[a-fA-F0-9]{64}\\.sqlite")) unreferenced += attrs.size();
      else other += attrs.size();
      return FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFileFailed(Path path, IOException error) {
      errors++;
      return FileVisitResult.CONTINUE;
    }
  }
}
