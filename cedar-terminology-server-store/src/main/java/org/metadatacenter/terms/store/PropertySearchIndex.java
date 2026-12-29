package org.metadatacenter.terms.store;

import java.sql.*;
import java.util.*;
import org.jspecify.annotations.Nullable;

/** Derived property search tables in the existing cross-snapshot search-index.sqlite. */
public final class PropertySearchIndex {
  /** A property found, with the ontology that holds it. {@code sourceName} is null where the catalog records no name. */
  public record Hit(String sourceSystem, String sourceAcronym, String versionId, SnapshotProperties.Summary property,
                    @Nullable String sourceName) {
    public Hit {
      sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    }

    public Hit(String sourceSystem, String sourceAcronym, String versionId, SnapshotProperties.Summary property) {
      this(sourceSystem, sourceAcronym, versionId, property, null);
    }

    /** This hit with the name of its ontology. */
    public Hit named(@Nullable String name) {
      return new Hit(sourceSystem, sourceAcronym, versionId, property, name);
    }

    public Hit(String sourceAcronym, String versionId, SnapshotProperties.Summary property) {
      this(SourceKey.DEFAULT_SYSTEM, sourceAcronym, versionId, property);
    }

    public SourceKey sourceKey() {
      return SourceKey.of(sourceSystem, sourceAcronym);
    }
  }

  public record Page(long total, List<Hit> items) {}

  private final SnapshotProperties.ConnectionSource source;

  PropertySearchIndex(SnapshotProperties.ConnectionSource source) {
    this.source = source;
  }

  private Connection connection() throws SQLException {
    return source.get();
  }

  public void initSchema() throws SQLException {
    try (Statement s = connection().createStatement()) {
      s.execute(
          "CREATE TABLE IF NOT EXISTS property_indexed_snapshot("
              + "source_system TEXT NOT NULL DEFAULT 'bioportal', "
              + "acronym TEXT NOT NULL, "
              + "version TEXT NOT NULL, "
              + "PRIMARY KEY(source_system, acronym))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS property_index("
              + "id INTEGER PRIMARY KEY, "
              + "source_system TEXT NOT NULL DEFAULT 'bioportal', "
              + "acronym TEXT NOT NULL, "
              + "iri TEXT NOT NULL, "
              + "kind TEXT NOT NULL, "
              + "label TEXT NOT NULL, "
              + "obsolete INTEGER NOT NULL, "
              + "has_children INTEGER NOT NULL, "
              + "UNIQUE(source_system, acronym, iri, kind))");
      s.execute(
          "CREATE VIRTUAL TABLE IF NOT EXISTS property_index_fts USING"
              + " fts5(label,iri,names,tokenize='unicode61 remove_diacritics 2')");
    }
    migrateToSourceSystem();
  }

  private void migrateToSourceSystem() throws SQLException {
    boolean needSnap = !hasColumn("property_indexed_snapshot", "source_system");
    boolean needIdx = !hasColumn("property_index", "source_system");
    if (!needSnap && !needIdx) {
      return;
    }
    Connection c = connection();
    boolean auto = c.getAutoCommit();
    if (auto) c.setAutoCommit(false);
    try (Statement s = c.createStatement()) {
      if (needSnap) {
        s.execute(
            "CREATE TABLE property_indexed_snapshot_scoped("
                + "source_system TEXT NOT NULL DEFAULT 'bioportal', "
                + "acronym TEXT NOT NULL, "
                + "version TEXT NOT NULL, "
                + "PRIMARY KEY(source_system, acronym))");
        s.execute(
            "INSERT INTO property_indexed_snapshot_scoped(source_system, acronym, version) "
                + "SELECT 'bioportal', acronym, version FROM property_indexed_snapshot");
        s.execute("DROP TABLE property_indexed_snapshot");
        s.execute("ALTER TABLE property_indexed_snapshot_scoped RENAME TO property_indexed_snapshot");
      }
      if (needIdx) {
        s.execute(
            "CREATE TABLE property_index_scoped("
                + "id INTEGER PRIMARY KEY, "
                + "source_system TEXT NOT NULL DEFAULT 'bioportal', "
                + "acronym TEXT NOT NULL, "
                + "iri TEXT NOT NULL, "
                + "kind TEXT NOT NULL, "
                + "label TEXT NOT NULL, "
                + "obsolete INTEGER NOT NULL, "
                + "has_children INTEGER NOT NULL, "
                + "UNIQUE(source_system, acronym, iri, kind))");
        // Preserve id so property_index_fts rowids remain valid without rebuilding FTS.
        s.execute(
            "INSERT INTO property_index_scoped(id, source_system, acronym, iri, kind, label, obsolete, has_children) "
                + "SELECT id, 'bioportal', acronym, iri, kind, label, obsolete, has_children FROM property_index");
        s.execute("DROP TABLE property_index");
        s.execute("ALTER TABLE property_index_scoped RENAME TO property_index");
      }
      if (auto) c.commit();
    } catch (SQLException | RuntimeException | Error e) {
      if (auto) c.rollback();
      throw e;
    } finally {
      if (auto) c.setAutoCommit(true);
    }
  }

  private boolean hasColumn(String table, String column) throws SQLException {
    try (Statement s = connection().createStatement();
        ResultSet r = s.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (r.next()) {
        if (column.equalsIgnoreCase(r.getString("name"))) return true;
      }
      return false;
    }
  }

  private boolean hasSourceSystemSchema() throws SQLException {
    return hasColumn("property_indexed_snapshot", "source_system")
        && hasColumn("property_index", "source_system");
  }

  public boolean available() throws SQLException {
    try (Statement s = connection().createStatement();
        ResultSet r =
            s.executeQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND"
                    + " name='property_indexed_snapshot'")) {
      return r.next();
    }
  }

  public Optional<String> version(String acronym) throws SQLException {
    return version(SourceKey.DEFAULT_SYSTEM, acronym);
  }

  public Optional<String> version(String sourceSystem, String acronym) throws SQLException {
    if (!available()) return Optional.empty();
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return Optional.empty();
      try (PreparedStatement p =
          connection()
              .prepareStatement("SELECT version FROM property_indexed_snapshot WHERE acronym=?")) {
        p.setString(1, acronym);
        try (ResultSet r = p.executeQuery()) {
          return r.next() ? Optional.of(r.getString(1)) : Optional.empty();
        }
      }
    }
    try (PreparedStatement p =
        connection()
            .prepareStatement(
                "SELECT version FROM property_indexed_snapshot WHERE source_system=? AND acronym=?")) {
      p.setString(1, sys);
      p.setString(2, acronym);
      try (ResultSet r = p.executeQuery()) {
        return r.next() ? Optional.of(r.getString(1)) : Optional.empty();
      }
    }
  }

  /** A property from this release and authority, including pre-authority BioPortal indexes. */
  boolean hasSearchableContent(SourceKey key, String version) throws SQLException {
    if (!hasColumn("property_indexed_snapshot", "version")
        || version(key.sourceSystem(), key.acronym()).filter(version::equals).isEmpty()) return false;
    boolean scoped = hasSourceSystemSchema();
    String sql = "SELECT 1 FROM property_index WHERE acronym = ? "
        + (scoped ? "AND source_system = ? " : "") + "LIMIT 1";
    try (PreparedStatement query = connection().prepareStatement(sql)) {
      query.setString(1, key.acronym());
      if (scoped) query.setString(2, key.sourceSystem());
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  public void replace(String acronym, String version, List<SnapshotProperties.Property> properties)
      throws SQLException {
    replace(SourceKey.DEFAULT_SYSTEM, acronym, version, properties);
  }

  public void replace(
      String sourceSystem,
      String acronym,
      String version,
      List<SnapshotProperties.Property> properties)
      throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    initSchema();
    Connection c = connection();
    boolean auto = c.getAutoCommit();
    c.setAutoCommit(false);
    try {
      try (PreparedStatement p =
          c.prepareStatement(
              "DELETE FROM property_index_fts WHERE rowid IN(SELECT id FROM property_index WHERE"
                  + " source_system=? AND acronym=?)")) {
        p.setString(1, sys);
        p.setString(2, acronym);
        p.executeUpdate();
      }
      try (PreparedStatement p =
          c.prepareStatement("DELETE FROM property_index WHERE source_system=? AND acronym=?")) {
        p.setString(1, sys);
        p.setString(2, acronym);
        p.executeUpdate();
      }
      Set<String> parents = new HashSet<>();
      for (var p : properties)
        for (String parent : p.parents()) parents.add(p.kind() + "\n" + parent);
      for (var v : properties) {
        long id;
        try (PreparedStatement p =
            c.prepareStatement(
                "INSERT INTO property_index(source_system,acronym,iri,kind,label,obsolete,has_children)"
                    + " VALUES(?,?,?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
          SnapshotProperties.bind(
              p,
              List.of(
                  sys,
                  acronym,
                  v.iri(),
                  v.kind(),
                  v.label(),
                  v.obsolete(),
                  parents.contains(v.kind() + "\n" + v.iri())));
          p.executeUpdate();
          try (ResultSet r = p.getGeneratedKeys()) {
            r.next();
            id = r.getLong(1);
          }
        }
        try (PreparedStatement p =
            c.prepareStatement(
                "INSERT INTO property_index_fts(rowid,label,iri,names) VALUES(?,?,?,?)")) {
          SnapshotProperties.bind(p, List.of(id, v.label(), v.iri(), SnapshotProperties.names(v)));
          p.executeUpdate();
        }
      }
      try (PreparedStatement p =
          c.prepareStatement(
              "INSERT INTO property_indexed_snapshot(source_system,acronym,version) VALUES(?,?,?)"
                  + " ON CONFLICT(source_system,acronym) DO UPDATE SET version=excluded.version")) {
        p.setString(1, sys);
        p.setString(2, acronym);
        p.setString(3, version);
        p.executeUpdate();
      }
      if (auto) c.commit();
    } catch (SQLException | RuntimeException | Error e) {
      if (auto) c.rollback();
      throw e;
    } finally {
      if (auto) c.setAutoCommit(true);
    }
  }

  /** An unextracted legacy snapshot must not inherit the previous release's properties. */
  void clear(String acronym) throws SQLException {
    clear(SourceKey.DEFAULT_SYSTEM, acronym);
  }

  void clear(String sourceSystem, String acronym) throws SQLException {
    if (!available()) return;
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!hasSourceSystemSchema()) {
      if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) return;
      try (PreparedStatement p = connection().prepareStatement(
          "DELETE FROM property_index_fts WHERE rowid IN (SELECT id FROM property_index WHERE acronym=?)")) {
        p.setString(1, acronym); p.executeUpdate();
      }
      for (String table : List.of("property_index", "property_indexed_snapshot")) {
        try (PreparedStatement p = connection().prepareStatement("DELETE FROM " + table + " WHERE acronym=?")) {
          p.setString(1, acronym); p.executeUpdate();
        }
      }
      return;
    }
    // Called only inside SearchIndexStore's publication transaction.
    try (PreparedStatement p = connection().prepareStatement(
        "DELETE FROM property_index_fts WHERE rowid IN (SELECT id FROM property_index WHERE source_system=? AND acronym=?)")) {
      p.setString(1, sys); p.setString(2, acronym); p.executeUpdate();
    }
    for (String table : List.of("property_index", "property_indexed_snapshot")) {
      try (PreparedStatement p = connection().prepareStatement(
          "DELETE FROM " + table + " WHERE source_system=? AND acronym=?")) {
        p.setString(1, sys); p.setString(2, acronym); p.executeUpdate();
      }
    }
  }

  public Page search(String query, List<String> acronyms, List<String> kinds, int offset, int limit)
      throws SQLException {
    List<SourceKey> keys = new ArrayList<>(acronyms.size());
    for (String acronym : acronyms) {
      keys.add(SourceKey.bioPortal(acronym));
    }
    return searchByKey(query, keys, kinds, offset, limit);
  }

  public Page searchByKey(
      String query, Collection<SourceKey> keys, List<String> kinds, int offset, int limit)
      throws SQLException {
    SnapshotProperties.validateKinds(kinds);
    String tokens = SnapshotProperties.queryTokens(query);
    if (!available())
      throw new IllegalStateException("The property search index has not been built");
    if (keys.isEmpty()) return new Page(0, List.of());
    boolean scoped = hasSourceSystemSchema();
    Map<String, List<String>> bySystem = new LinkedHashMap<>();
    for (SourceKey key : keys) {
      if (!scoped && !key.isBioPortal()) continue;
      bySystem.computeIfAbsent(key.sourceSystem(), ignored -> new ArrayList<>()).add(key.acronym());
    }
    if (bySystem.isEmpty()) return new Page(0, List.of());
    List<Object> args = new ArrayList<>(List.of(tokens, query.trim()));
    StringBuilder scopeClause = new StringBuilder();
    if (!scoped) {
      List<String> acronyms = bySystem.getOrDefault(SourceKey.DEFAULT_SYSTEM, List.of());
      scopeClause.append("p.acronym IN (")
          .append(String.join(",", Collections.nCopies(acronyms.size(), "?")))
          .append(')');
      args.addAll(acronyms);
    } else {
      scopeClause.append('(');
      int idx = 0;
      for (var entry : bySystem.entrySet()) {
        if (idx++ > 0) scopeClause.append(" OR ");
        scopeClause.append("(p.source_system=? AND p.acronym IN (")
            .append(String.join(",", Collections.nCopies(entry.getValue().size(), "?")))
            .append("))");
        args.add(entry.getKey());
        args.addAll(entry.getValue());
      }
      scopeClause.append(')');
    }
    String where =
        " WHERE (p.id IN(SELECT rowid FROM property_index_fts WHERE property_index_fts MATCH ?) OR"
            + " p.iri=?) AND "
            + scopeClause;
    if (!kinds.isEmpty()) {
      where += " AND p.kind IN (" + String.join(",", Collections.nCopies(kinds.size(), "?")) + ")";
      args.addAll(kinds);
    }
    Connection c = connection();
    boolean auto = c.getAutoCommit();
    c.setAutoCommit(false);
    try {
      long total;
      try (PreparedStatement p =
          c.prepareStatement("SELECT count(*) FROM property_index p" + where)) {
        SnapshotProperties.bind(p, args);
        try (ResultSet r = p.executeQuery()) {
          r.next();
          total = r.getLong(1);
        }
      }
      List<Hit> items = new ArrayList<>();
      args.addAll(PropertyRank.bindings(query));
      args.add(limit);
      args.add(offset);
      String select = scoped
          ? "SELECT p.*,v.version FROM property_index p JOIN property_indexed_snapshot v ON"
              + " v.source_system=p.source_system AND v.acronym=p.acronym"
              + where
              + " ORDER BY " + PropertyRank.SQL + ",p.iri,p.source_system,p.acronym,p.kind LIMIT ? OFFSET ?"
          : "SELECT p.*,v.version FROM property_index p JOIN property_indexed_snapshot v ON"
              + " v.acronym=p.acronym"
              + where
              + " ORDER BY " + PropertyRank.SQL + ",p.iri,p.acronym,p.kind LIMIT ? OFFSET ?";
      try (PreparedStatement p = c.prepareStatement(select)) {
        SnapshotProperties.bind(p, args);
        try (ResultSet r = p.executeQuery()) {
          while (r.next()) {
            String sys = scoped ? r.getString("source_system") : SourceKey.DEFAULT_SYSTEM;
            items.add(
                new Hit(
                    sys, r.getString("acronym"), r.getString("version"), SnapshotProperties.summary(r)));
          }
        }
      }
      c.commit();
      return new Page(total, items);
    } catch (SQLException | RuntimeException e) {
      c.rollback();
      throw e;
    } finally {
      c.setAutoCommit(auto);
    }
  }
}
