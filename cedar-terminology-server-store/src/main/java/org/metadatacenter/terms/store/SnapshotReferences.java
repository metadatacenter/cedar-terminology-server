package org.metadatacenter.terms.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** References held by a snapshot directory's catalogs. Keep the reservations until deletion finishes. */
public final class SnapshotReferences implements AutoCloseable {
  private final List<Connection> connections = new ArrayList<>();
  private final Set<Path> active = new HashSet<>();
  private final Set<Path> shared = new HashSet<>();
  private final Map<Path, Object> catalogs = new TreeMap<>();
  private final Set<Path> roots = new HashSet<>();
  private final Set<Path> extra = new HashSet<>();

  /** Caller already holds the active catalog writer reservation when applying. */
  public void collect(CatalogStore catalog, Path snapshots, List<Path> additional, boolean apply)
      throws IOException, SQLException {
    Path root = snapshots.toAbsolutePath().normalize().getParent();
    if (root == null) throw new IOException("Refusing to scan filesystem root");
    roots.add(root);
    catalog.baseDir().ifPresent(roots::add);
    for (Path path : additional) extra.add(path.toRealPath());
    Path base = catalog.baseDir().orElse(Path.of("").toAbsolutePath());
    for (Path file : catalog.snapshotFiles()) active.add(resolve(base.resolve(file)));
    var primary = catalog.databaseFile();
    catalogs.putAll(discover());
    for (Path file : catalogs.keySet()) {
      if (primary.isPresent() && Files.isSameFile(file, primary.get())) continue;
      try {
        read(file, apply);
      } catch (SQLException e) {
        throw new SQLException("Cannot check snapshot references in " + file + ": " + e.getMessage(), e);
      }
    }
  }

  private Map<Path, Object> discover() throws IOException {
    Set<Path> files = new HashSet<>(extra);
    for (Path base : roots) {
      for (Path dir : List.of(base, base.resolve("backups"))) {
        if (Files.notExists(dir)) continue;
        try (var entries = Files.newDirectoryStream(dir)) {
          for (Path path : entries) {
            String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.matches(".*-(wal|shm|journal)")) continue;
            // RefreshManager keeps its staging workspace beside the catalog as <catalog>.refresh/.
            if (name.matches(".*\\.(sqlite3?|db)\\.refresh") && Files.isDirectory(path)) continue;
            if (name.matches(".*\\.(sqlite3?|db)([.-].*)?") || (name.startsWith("catalog") && name.endsWith(".bak"))) {
              files.add(path.toRealPath());
            }
          }
        }
      }
    }
    Map<Path, Object> identities = new TreeMap<>();
    for (Path path : files) {
      var attrs = Files.readAttributes(path, BasicFileAttributes.class);
      if (!attrs.isRegularFile()) throw new IOException("Expected a catalog file: " + path);
      Object key = attrs.fileKey();
      identities.put(path, key == null ? attrs.creationTime() : key);
    }
    return identities;
  }

  /** Check again after walking the directory, before the first deletion. */
  public void checkCatalogsUnchanged() throws IOException {
    if (!catalogs.equals(discover())) throw new IOException("Catalog set changed during snapshot scan");
  }

  private void read(Path file, boolean apply) throws SQLException, IOException {
    // Read the minimal historical schema directly. Never migrate backups or create a missing file.
    String uri = "jdbc:sqlite:" + file.toUri();
    try (Connection db = DriverManager.getConnection(uri + "?mode=ro");
         var query = db.createStatement();
         var tables = query.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='snapshot'")) {
      if (!tables.next()) {
        if (extra.contains(file) || file.getFileName().toString().toLowerCase(Locale.ROOT).contains("catalog")) {
          throw new SQLException("Expected a catalog with a snapshot table");
        }
        return; // Other SQLite databases, including the search index and telemetry.
      }
    }
    Connection db = DriverManager.getConnection(uri + (apply ? "?mode=rw" : "?mode=ro"));
    connections.add(db);
    if (apply) {
      // A read transaction alone would let a publisher move a file before committing its row.
      try (var statement = db.createStatement()) {
        statement.execute("PRAGMA busy_timeout=0");
        statement.execute("BEGIN IMMEDIATE");
      }
    }
    // A bare file name has no parent; its snapshot paths are relative to the working directory.
    Path parent = file.getParent();
    Path base = parent != null ? parent : Path.of("");
    for (Path path : CatalogStore.snapshotFiles(db)) {
      shared.add(resolve(base.resolve(path)));
      // A relocated backup may still use paths relative to the original store.
      if (!path.isAbsolute()) for (Path root : roots) shared.add(resolve(root.resolve(path)));
    }
  }

  private static Path resolve(Path file) throws IOException {
    try {
      return file.toRealPath();
    } catch (NoSuchFileException missing) {
      return file.toAbsolutePath().normalize();
    }
  }

  public int otherCatalogs() { return connections.size(); }
  public boolean active(Path file) { return active.contains(file); }
  public boolean shared(Path file) { return shared.contains(file); }

  @Override
  public void close() throws SQLException {
    SQLException failure = null;
    for (Connection connection : connections) {
      try {
        connection.close(); // SQLite rolls back the reservation. No rows were written.
      } catch (SQLException e) {
        if (failure == null) failure = e;
        else failure.addSuppressed(e);
      }
    }
    if (failure != null) throw failure;
  }
}
