package org.metadatacenter.terms.store;

import org.metadatacenter.terms.paging.QueryLimits;
import org.sqlite.SQLiteOpenMode;

import java.io.File;
import java.util.Locale;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A read-optimized, single-snapshot hierarchy store backed by one SQLite database.
 *
 * One instance corresponds to exactly one {@code (ontology, version)} snapshot, so the schema
 * carries no ontology or version columns — those are properties of the file. Concepts are keyed
 * by IRI; the transitive closure is precomputed at ingestion so subsumption and descendant
 * queries are indexed reads rather than graph traversals.
 *
 * Lifecycle: construct (opens a connection), {@link #initSchema()}, ingest concepts and edges,
 * {@link #materialize()} to compute the closure and roots, then serve reads. Writable and
 * in-memory stores hold a single JDBC connection (an in-memory database's contents live only for
 * the life of that connection); {@link #openForRead} opens a read-only connection per reading
 * thread. Call {@link #close()} when done.
 *
 * Closure materialization is cycle-safe: {@code UNION} terminates even if the asserted hierarchy
 * contains cycles (a cyclic node becomes its own ancestor/descendant).
 */
public class SnapshotStore implements AutoCloseable {

  /** New enumerable sources may include every searchable name in their immutable snapshot identity.
   * Existing ontology snapshots retain their established hash contract unless explicitly opted in. */
  public static final String HASH_ALL_NAMES = "content_hash_all_names";

  /** The source predicate of an edge drawn to the named genus of an {@code owl:equivalentClass} definition. */
  public static final String GENUS_PREDICATE = "equivalentClass:genus";

  /**
   * Keeps an edge {@code e} unless it is a genus edge that another of the child's parents implies.
   *
   * A genus edge is a true subsumption, and for a class with no other named parent it is the only
   * place the class can be drawn: OBI's defined assays are the reason the extractor records it. Most
   * defined classes also assert where they belong, and then the genus is an ancestor already. DOID
   * defines 189 classes as "disease and has_location some X" while filing each under its organ
   * system, so every read of a direct edge drew all 189 directly under "disease" beside the 8
   * classes DOID asserts there.
   *
   * The edge stays in the snapshot. Edges enter the content hash, so dropping it at extraction would
   * change the identifier of every release that has one, and every constraint pinned to it. It is
   * left out of the reads of direct edges, where another parent below the genus says the same thing.
   * A parent the child is itself an ancestor of does not count: it sits below the genus only through
   * the child, and counting it would let a cycle hide a class from its genus. The closure is unchanged by this: whatever the edge implies, the other parent
   * implies too.
   */
  private static final String DIRECT_EDGE = """
      (e.source_pred IS NOT '%s' OR NOT EXISTS (
        SELECT 1 FROM edge o
        JOIN closure up ON up.descendant_id = o.parent_id AND up.ancestor_id = e.parent_id
        WHERE o.child_id = e.child_id AND o.parent_id <> e.parent_id
          AND NOT EXISTS (SELECT 1 FROM closure cy
                          WHERE cy.ancestor_id = e.child_id AND cy.descendant_id = o.parent_id)))"""
      .formatted(GENUS_PREDICATE);

  /**
   * A concept row with the fields callers commonly need together: its IRI, preferred label,
   * obsolete flag, and whether it has any direct children (so a UI can render an expand control).
   */
  public record Concept(String iri, String prefLabel, boolean obsolete, boolean hasChildren) {}

  /** A concept's cross-version identity metadata: IRI, obsolete flag, and replacement IRI if any. */
  public record ConceptMeta(String iri, boolean obsolete, String replacedBy) {}

  /** Every concept field that participates in label-sensitive normalized content identity. */
  public record ConceptState(String iri, String prefLabel, boolean obsolete, String replacedBy) {}

  /** One captured name literal to insert: the concept it names, the property CURIE (e.g.
   *  {@code skos:prefLabel}), the BCP-47 language tag ({@code ""} = untagged), and the value. */
  public record LabelRow(String conceptIri, String property, String lang, String value) {}

  /** One captured name literal read back, without the concept IRI (the caller keyed the query on it). */
  public record LabelEntry(String property, String lang, String value) {}

  /** A definition literal to capture, addressed by the concept's IRI. */
  public record DefinitionRow(String conceptIri, String property, String lang, String value) {}

  /** One captured definition read back, without the concept IRI. */
  public record DefinitionEntry(String property, @Nullable String lang, String value) {}

  /** A declared local code/notation to capture, addressed by the concept's IRI. */
  public record NotationRow(String conceptIri, String property, String value) {}

  /** One captured notation read back, without the concept IRI. */
  public record NotationEntry(String property, String value) {}

  /** Property tables share this snapshot's connection and version identity. */
  public SnapshotProperties properties() { return new SnapshotProperties(this::connection); }

  private final Connection connection;
  private final @Nullable SnapshotLabelIndex companion;
  private @Nullable Boolean labelTablePresent; // cached: a snapshot ingested before label capture has no label table
  // Cached only for a served snapshot, which nothing writes; a store opened to write can gain an obsolete concept.
  private volatile @Nullable Boolean obsoletePresent;

  /**
   * A connection each reading thread, or {@code null} when this store was opened to write.
   *
   * A snapshot is served to many request threads at once and written by one ingest at a time, so
   * only the serving side hands out more than one connection.
   */
  private final @Nullable ReadConnections reads;

  /**
   * Connections a served snapshot will open before threads start sharing one again.
   *
   * Set to the concurrency worth serving rather than to something smaller: a thread past the limit
   * queues on the first connection, so a limit below the number of request threads leaves most of
   * them exactly where they were. SQLite gives a connection a two-megabyte page cache by default,
   * and a snapshot is opened only when something asks for it, so the cost follows demand.
   */
  private static final int READ_CONNECTION_LIMIT = 16;

  private static Connection openConnection(String url) throws SQLException {
    Connection db = DriverManager.getConnection(url);
    try {
      registerShortRank(db);
      return db;
    } catch (SQLException | RuntimeException e) {
      try {
        db.close();
      } catch (SQLException closing) {
        e.addSuppressed(closing);
      }
      throw e;
    }
  }

  private SnapshotStore(Connection connection, @Nullable ReadConnections reads,
                        @Nullable SnapshotLabelIndex companion) {
    this.companion = companion;
    this.connection = connection;
    this.reads = reads;
  }

  /** The connection this call should use: a reading thread has its own when the store serves. */
  private Connection connection() throws SQLException {
    return reads == null ? connection : reads.get();
  }

  /** Opens a snapshot store backed by the given SQLite file (created if absent). */
  public static SnapshotStore openFile(String path) throws SQLException {
    return new SnapshotStore(openConnection("jdbc:sqlite:" + path), null, null);
  }

  /**
   * Opens a private temporary SQLite file for one-shot staging prior to atomic publication.
   * Disables per-statement journal syncs while building the unshared file; callers publish only
   * after closing the store cleanly.
   */
  public static SnapshotStore openStagingFile(String path) throws SQLException {
    Connection db = openConnection("jdbc:sqlite:" + path);
    try (Statement s = db.createStatement()) {
      s.execute("PRAGMA journal_mode = MEMORY");
      s.execute("PRAGMA synchronous = OFF");
    } catch (SQLException | RuntimeException e) {
      try { db.close(); } catch (SQLException closing) { e.addSuppressed(closing); }
      throw e;
    }
    return new SnapshotStore(db, null, null);
  }

  /**
   * Opens a snapshot to answer queries, where lookups arrive on many threads at once.
   *
   * A snapshot opened this way writes nothing. An ingest opens the same file with
   * {@link #openFile}, keeping the single connection its transactions need.
   *
   * Every connection opens the file read-only, and SQLite creates no file it opens that way. A
   * catalogued snapshot whose file is gone therefore fails to open, and the caller can fall back. A
   * read-write open would leave an empty database at the path, which would then be served and fail
   * every lookup.
   *
   * An empty file is refused in the same way. SQLite reads a zero-byte file as a database with no
   * tables and opens it, and the read-write open used to leave exactly such a file behind.
   */
  public static SnapshotStore openForRead(String path) throws SQLException {
    return openForReadWithCompanion(path, SnapshotLabelIndex.find(new File(path).toPath()));
  }

  static SnapshotStore openForReadWithCompanion(String path, @Nullable SnapshotLabelIndex index)
      throws SQLException {
    File file = new File(path);
    if (file.isFile() && file.length() == 0) {
      throw new SQLException("Snapshot file is empty: " + path);
    }
    String readOnly = path + "?open_mode=" + SQLiteOpenMode.READONLY.flag;
    Connection first = openConnection("jdbc:sqlite:" + readOnly);
    QueryTimeLimit.watch(first);
    return new SnapshotStore(first,
        ReadConnections.of(readOnly, first, SnapshotStore::prepareRead, READ_CONNECTION_LIMIT), index);
  }

  /** Opens an in-memory snapshot store, useful for tests and transient ingestion. */
  public static SnapshotStore openInMemory() throws SQLException {
    return new SnapshotStore(openConnection("jdbc:sqlite::memory:"), null, null);
  }

  public void initSchema() throws SQLException {
    try (Statement s = connection().createStatement()) {
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS concept (
            id             INTEGER PRIMARY KEY,
            iri            TEXT NOT NULL UNIQUE,
            pref_label     TEXT,
            obsolete       INTEGER NOT NULL DEFAULT 0,
            replaced_by    TEXT
          )""");
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS edge (
            child_id    INTEGER NOT NULL,
            parent_id   INTEGER NOT NULL,
            source_pred TEXT,
            PRIMARY KEY (child_id, parent_id)
          ) WITHOUT ROWID""");
      s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_edge_parent ON edge(parent_id)");
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS closure (
            ancestor_id   INTEGER NOT NULL,
            descendant_id INTEGER NOT NULL,
            PRIMARY KEY (ancestor_id, descendant_id)
          ) WITHOUT ROWID""");
      s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_closure_desc ON closure(descendant_id)");
      s.executeUpdate("CREATE TABLE IF NOT EXISTS root (concept_id INTEGER PRIMARY KEY)");
      // Level-1 typed relations: non-hierarchical object relations retained for compositional
      // vocabularies (e.g. RxNorm has_ingredient / has_dose_form). Nothing looks up one concept's
      // relations. normalizedContentHash reads every relation, so adding or removing one changes the
      // snapshot's version_id. SnapshotDiff compares them between two versions of an ontology, and
      // the versions diff route reports the relations added and removed as counts.
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS relation (
            subject_id INTEGER NOT NULL,
            predicate  TEXT NOT NULL,
            object_id  INTEGER NOT NULL,
            PRIMARY KEY (subject_id, predicate, object_id)
          ) WITHOUT ROWID""");
      // No remaining query looks a relation up by predicate and object. This index served the
      // reverse lookup subjectsWith, which has been removed. SQLite may scan the index in place of
      // the table when it reads every relation (allRelations, normalizedContentHash), but the table
      // holds the same three columns, so nothing depends on it. It stays because stored snapshots
      // carry it, and dropping it from them needs a store rebuild.
      s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_relation_obj ON relation(predicate, object_id)");
      // Every language variant of a concept's names — its labels and synonyms — with the BCP-47
      // language tag ('' = untagged, BioPortal's "none"). The served pref_label keeps the single
      // best-ranked label; this table preserves the rest so a multilingual ontology is not collapsed
      // to one language. Outside existing ontology content identities; new enumerable sources can
      // opt into HASH_ALL_NAMES. CREATE ... IF NOT EXISTS migrates an old snapshot to an empty table
      // that the label backfill then fills.
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS label (
            concept_id INTEGER NOT NULL,
            property   TEXT NOT NULL,
            lang       TEXT NOT NULL DEFAULT '',
            value      TEXT NOT NULL,
            PRIMARY KEY (concept_id, property, lang, value)
          ) WITHOUT ROWID""");
      // What a source says a concept means, with the property it was asserted under and its language
      // tag. Several are allowed: a term can carry a definition and an alternative one, and which
      // property it came from is the difference between a definition and an editor's note.
      //
      // This table stays outside content identity, as the label table does and for the same reason.
      // A snapshot is identified by a hash over its concepts with their preferred labels, its
      // hierarchy edges, its typed relations and its ontology properties. Admitting definitions to
      // that hash would change the identity of every snapshot already written and break every pin
      // with it.
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS definition (
            concept_id INTEGER NOT NULL,
            property   TEXT NOT NULL,
            lang       TEXT NOT NULL DEFAULT '',
            value      TEXT NOT NULL,
            PRIMARY KEY (concept_id, property, lang, value)
          ) WITHOUT ROWID""");
      // Declared local codes (skos:notation, oboInOwl:id, NCIT codes). Additive and outside content identity
      // for the same reason as label and definition: admitting notations to normalizedContentHash
      // would alter every existing snapshot version_id and break pinned constraints.
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS notation (
            concept_id INTEGER NOT NULL,
            property   TEXT NOT NULL,
            value      TEXT NOT NULL,
            PRIMARY KEY (concept_id, property, value)
          ) WITHOUT ROWID""");
      s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_notation_value ON notation(value COLLATE NOCASE)");
      // Small key/value provenance for the snapshot itself (e.g. a marker that label backfill has run,
      // so a resume skips a snapshot even when it legitimately has zero real labels). Outside identity.
      s.executeUpdate("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT)");
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Ingestion
   * ------------------------------------------------------------------------------------------ */

  /** Adds an active concept. Idempotent on IRI; a repeated IRI is ignored. */
  public void addConcept(String iri, @Nullable String prefLabel) throws SQLException {
    addConcept(iri, prefLabel, false, null);
  }

  /**
   * Adds a concept, recording whether it is obsolete (deprecated) and, if so, the IRI of the
   * concept that replaces it (from an OBO {@code term replaced by} annotation, when present).
   * Idempotent on IRI.
   */
  public void addConcept(String iri, @Nullable String prefLabel, boolean obsolete, @Nullable String replacedBy)
      throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "INSERT OR IGNORE INTO concept (iri, pref_label, obsolete, replaced_by) VALUES (?, ?, ?, ?)")) {
      ps.setString(1, iri);
      ps.setString(2, prefLabel);
      ps.setInt(3, obsolete ? 1 : 0);
      ps.setString(4, replacedBy);
      ps.executeUpdate();
    }
  }

  /**
   * Adds a child-to-parent hierarchy edge. Both concepts must already exist. The {@code sourcePred}
   * records which relation produced the edge (e.g. {@code rdfs:subClassOf}, {@code skos:broader}).
   */
  public void addEdge(String childIri, String parentIri, String sourcePred) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT OR IGNORE INTO edge (child_id, parent_id, source_pred)
        SELECT c.id, p.id, ? FROM concept c, concept p WHERE c.iri = ? AND p.iri = ?""")) {
      ps.setString(1, sourcePred);
      ps.setString(2, childIri);
      ps.setString(3, parentIri);
      ps.executeUpdate();
    }
  }

  /**
   * Adds a non-hierarchical typed relation {@code subject --predicate--> object} (e.g.
   * {@code drug has_ingredient ingredient}). Both endpoints must already be concepts; a relation to
   * a non-concept is silently ignored.
   */
  public void addRelation(String subjectIri, String predicate, String objectIri) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT OR IGNORE INTO relation (subject_id, predicate, object_id)
        SELECT s.id, ?, o.id FROM concept s, concept o WHERE s.iri = ? AND o.iri = ?""")) {
      ps.setString(1, predicate);
      ps.setString(2, subjectIri);
      ps.setString(3, objectIri);
      ps.executeUpdate();
    }
  }

  /**
   * Bulk-adds typed relations, each as {@code [subjectIri, predicate, objectIri]}, in a single
   * transaction. Relations whose endpoints are not both concepts are ignored.
   */
  public void addRelations(List<String[]> triples) throws SQLException {
    boolean autoCommit = connection().getAutoCommit();
    connection().setAutoCommit(false);
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT OR IGNORE INTO relation (subject_id, predicate, object_id)
        SELECT s.id, ?, o.id FROM concept s, concept o WHERE s.iri = ? AND o.iri = ?""")) {
      for (String[] t : triples) {
        ps.setString(1, t[1]);
        ps.setString(2, t[0]);
        ps.setString(3, t[2]);
        ps.addBatch();
      }
      ps.executeBatch();
      connection().commit();
    } finally {
      connection().setAutoCommit(autoCommit);
    }
  }

  /** How long a write waits for a lock held by another connection (e.g. a live server reading this
   *  snapshot) before failing, instead of erroring immediately with SQLITE_BUSY. Lets a backfill write
   *  labels into a snapshot the server is serving. */
  public void setBusyTimeoutMillis(int millis) throws SQLException {
    try (Statement s = connection().createStatement()) {
      s.execute("PRAGMA busy_timeout = " + millis);
    }
  }

  /**
   * Bulk-adds captured name literals in a single transaction. Each row names an existing concept by
   * IRI; a row whose concept IRI is not in the store is silently ignored (matches {@link #addEdge}).
   * Idempotent — duplicate rows are dropped by the primary key. Outside content identity.
   */
  public void addLabels(List<LabelRow> rows) throws SQLException {
    boolean autoCommit = connection().getAutoCommit();
    // Inside an outer transaction (see inTransaction) the rows join it and the outer caller commits.
    boolean joined = !autoCommit;
    connection().setAutoCommit(false);
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT OR IGNORE INTO label (concept_id, property, lang, value)
        SELECT c.id, ?, ?, ? FROM concept c WHERE c.iri = ?""")) {
      for (LabelRow r : rows) {
        ps.setString(1, r.property());
        ps.setString(2, r.lang() == null ? "" : r.lang());
        ps.setString(3, r.value());
        ps.setString(4, r.conceptIri());
        ps.addBatch();
      }
      ps.executeBatch();
      if (!joined) {
        connection().commit();
      }
    } finally {
      connection().setAutoCommit(autoCommit);
    }
  }

  /** Every captured name literal for one concept, ordered by property then language. */
  public List<LabelEntry> labels(String conceptIri) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT l.property, l.lang, l.value FROM label l JOIN concept c ON c.id = l.concept_id "
            + "WHERE c.iri = ? ORDER BY l.property, l.lang, l.value")) {
      ps.setString(1, conceptIri);
      try (ResultSet rs = ps.executeQuery()) {
        List<LabelEntry> out = new ArrayList<>();
        while (rs.next()) {
          out.add(new LabelEntry(rs.getString("property"), rs.getString("lang"), rs.getString("value")));
        }
        return out;
      }
    }
  }

  /**
   * Captures definitions, ignoring any whose concept is not in this snapshot.
   *
   * Insert-or-ignore on the whole row, so a definition asserted twice under one property collapses
   * and a backfill can be run again without duplicating what it already wrote.
   */
  public void addDefinitions(List<DefinitionRow> rows) throws SQLException {
    boolean autoCommit = connection().getAutoCommit();
    // Inside an outer transaction (see inTransaction) the rows join it and the outer caller commits.
    boolean joined = !autoCommit;
    connection().setAutoCommit(false);
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT OR IGNORE INTO definition (concept_id, property, lang, value)
        SELECT c.id, ?, ?, ? FROM concept c WHERE c.iri = ?
          AND trim(?) <> trim(coalesce(c.pref_label, '')) COLLATE NOCASE""")) {
      // A repeated preferred label or an empty-value sentinel cannot distinguish two hits.
      for (DefinitionRow r : rows) {
        if (r.value() == null || r.value().isBlank() || r.value().strip().equals("-")
            || r.value().strip().equals("_")) continue;
        ps.setString(1, r.property());
        ps.setString(2, r.lang() == null ? "" : r.lang());
        ps.setString(3, r.value());
        ps.setString(4, r.conceptIri());
        ps.setString(5, r.value());
        ps.addBatch();
      }
      ps.executeBatch();
      if (!joined) {
        connection().commit();
      }
    } finally {
      connection().setAutoCommit(autoCommit);
    }
  }

  /** Every definition a concept carries, or empty where the snapshot predates the capture. */
  public List<DefinitionEntry> definitions(String conceptIri) throws SQLException {
    if (!hasTable("definition")) {
      return List.of();
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT d.property, d.lang, d.value FROM definition d JOIN concept c ON c.id = d.concept_id "
            + "WHERE c.iri = ? ORDER BY d.property, d.lang, d.value")) {
      ps.setString(1, conceptIri);
      try (ResultSet rs = ps.executeQuery()) {
        List<DefinitionEntry> out = new ArrayList<>();
        while (rs.next()) {
          out.add(new DefinitionEntry(rs.getString("property"), rs.getString("lang"), rs.getString("value")));
        }
        return out;
      }
    }
  }

  /** How many definitions this snapshot holds, for a backfill to report and to resume by. */
  public int definitionCount() throws SQLException {
    if (!hasTable("definition")) {
      return 0;
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM definition")) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  /**
   * Captures declared notations ({@code skos:notation}, {@code oboInOwl:id}, NCIT codes), ignoring any whose
   * concept is not in this snapshot. Insert-or-ignore keeps repeated assertions and backfills
   * idempotent.
   */
  public void addNotations(List<NotationRow> rows) throws SQLException {
    if (rows.isEmpty()) {
      return;
    }
    boolean autoCommit = connection().getAutoCommit();
    // Inside an outer transaction (see inTransaction) the rows join it and the outer caller commits.
    boolean joined = !autoCommit;
    connection().setAutoCommit(false);
    try (PreparedStatement ps = connection().prepareStatement("""
        INSERT OR IGNORE INTO notation (concept_id, property, value)
        SELECT c.id, ?, ? FROM concept c WHERE c.iri = ?""")) {
      for (NotationRow r : rows) {
        if (r.value() == null || r.value().isBlank()) continue;
        ps.setString(1, r.property());
        ps.setString(2, r.value().trim());
        ps.setString(3, r.conceptIri());
        ps.addBatch();
      }
      ps.executeBatch();
      // A recorded digest no longer describes the rows; the next capture record or a recomputation replaces it.
      if (hasTable("meta")) {
        try (PreparedStatement stale = connection().prepareStatement("DELETE FROM meta WHERE key = ?")) {
          stale.setString(1, META_NOTATION_MAP);
          stale.executeUpdate();
        }
      }
      if (!joined) {
        connection().commit();
      }
      computedNotationMap = null;
    } finally {
      connection().setAutoCommit(autoCommit);
    }
  }

  /** Every declared notation a concept carries, or empty where the snapshot predates the capture. */
  public List<NotationEntry> notations(String conceptIri) throws SQLException {
    if (!hasTable("notation")) {
      return List.of();
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT n.property, n.value FROM notation n JOIN concept c ON c.id = n.concept_id "
            + "WHERE c.iri = ? ORDER BY n.property, n.value")) {
      ps.setString(1, conceptIri);
      try (ResultSet rs = ps.executeQuery()) {
        List<NotationEntry> out = new ArrayList<>();
        while (rs.next()) {
          out.add(new NotationEntry(rs.getString("property"), rs.getString("value")));
        }
        return out;
      }
    }
  }

  /** Whether any declared notation of {@code conceptIri} matches {@code query} (ASCII case-insensitive). */
  public boolean matchesNotation(String conceptIri, @Nullable String query) throws SQLException {
    if (query == null || query.isBlank() || !hasTable("notation")) {
      return false;
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT 1 FROM notation n JOIN concept c ON c.id = n.concept_id "
            + "WHERE c.iri = ? AND n.value = ? COLLATE NOCASE LIMIT 1")) {
      ps.setString(1, conceptIri);
      ps.setString(2, query);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * Concepts carrying a declared notation matching {@code code}, exact-case matches first and then
   * ASCII case-insensitive matches, ordered deterministically by concept IRI.
   */
  public List<Concept> findByNotation(@Nullable String code) throws SQLException {
    if (code == null || code.isBlank() || !hasTable("notation")) {
      return List.of();
    }
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT c.iri, c.pref_label, c.obsolete,
               EXISTS(SELECT 1 FROM edge e WHERE e.parent_id = c.id) AS has_children,
               MIN(CASE WHEN n.value = ? THEN 0 ELSE 1 END) AS exact_rank
          FROM notation n
          JOIN concept c ON c.id = n.concept_id
         WHERE n.value = ? COLLATE NOCASE
         GROUP BY c.id
         ORDER BY exact_rank, c.iri""")) {
      ps.setString(1, code);
      ps.setString(2, code);
      try (ResultSet rs = ps.executeQuery()) {
        List<Concept> out = new ArrayList<>();
        while (rs.next()) {
          out.add(new Concept(rs.getString("iri"), rs.getString("pref_label"),
              rs.getInt("obsolete") != 0, rs.getInt("has_children") != 0));
        }
        return out;
      }
    }
  }

  /** How many notations this snapshot holds, for a backfill to report and to resume by. */
  public int notationCount() throws SQLException {
    if (!hasTable("notation")) {
      return 0;
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM notation")) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  /**
   * Candidate IRIs for a literal, case-insensitive code filter. A notation need not be the served code, so callers
   * must still resolve each candidate. An absent result means the set exceeded the caller's budget and no IRI
   * can safely be ruled out. Compare in Java to use the same Unicode case folding as the label and IRI filters.
   */
  public Optional<Set<String>> notationCandidates(String filter, int budget) throws SQLException {
    if (!hasTable("notation")) return Optional.of(Set.of());
    String needle = filter.toLowerCase(Locale.ROOT);
    Set<String> matches = new HashSet<>();
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT n.value, c.iri FROM notation n JOIN concept c ON c.id = n.concept_id")) {
      while (rs.next()) {
        if (rs.getString(1).toLowerCase(Locale.ROOT).contains(needle)) {
          matches.add(rs.getString(2));
          if (matches.size() > budget) return Optional.empty();
        }
      }
    }
    return Optional.of(matches);
  }

  /** Every captured notation in the snapshot, for a bulk pass such as building the index. */
  public List<NotationRow> allNotations() throws SQLException {
    if (!hasTable("notation")) {
      return List.of();
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT c.iri, n.property, n.value FROM notation n JOIN concept c ON c.id = n.concept_id")) {
      List<NotationRow> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new NotationRow(rs.getString("iri"), rs.getString("property"), rs.getString("value")));
      }
      return out;
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Notation maps
   *
   * A release's notations are the codes it declares for its concepts. They sit outside the release's content
   * identity, so an enrichment can add them without moving a pin, and they are therefore identified separately: the
   * notation map digest covers the rows, whether they were captured at all, and whether the code system declares its
   * codes case-sensitive. A replacement keeps the superseded map in an archive inside the snapshot, so a code
   * resolution recorded against it can still be replayed.
   * ------------------------------------------------------------------------------------------ */

  /** First field of a notation map digest. */
  public static final String NOTATION_MAP_FORMAT = "CEDAR-notation-map-v1";
  /** Meta key: the digest of the current notation map, written with the map. */
  public static final String META_NOTATION_MAP = "notation_map_digest";
  /** Meta key: how the current notations were captured, such as {@code extract} or {@code backfill:1:<fileHash>}. */
  public static final String META_NOTATION_CAPTURE = "notation_capture";
  /** Meta key: {@code true} or {@code false} when the code system declares whether codes are case-sensitive. */
  public static final String META_CODE_CASE_SENSITIVE = "code_case_sensitive";
  /** Meta key the first notation backfill wrote; its presence also means the notations were captured. */
  public static final String META_LEGACY_NOTATION_BACKFILL = "notationsBackfilled";

  private volatile @Nullable String computedNotationMap;

  /** One notation map: its digest, how many rows it holds, and whether it is the current one. */
  public record NotationMapRecord(String digest, boolean captured, @Nullable Boolean caseSensitive, int entries,
                                  @Nullable String capture, @Nullable String recordedAt, boolean current) {}

  /**
   * Whether this release's notations were captured: by an extractor that records them, or by a notation backfill.
   * A release extracted before capture existed has no notation map; a code absent from it is then established only
   * by the IRI its code system derives.
   */
  public boolean notationsCaptured() throws SQLException {
    if (!hasTable("notation")) {
      return false;
    }
    return getMeta(META_NOTATION_CAPTURE).isPresent() || getMeta(META_LEGACY_NOTATION_BACKFILL).isPresent()
        || notationCount() > 0;
  }

  /** Whether the code system declares its codes case-sensitive; null where it says nothing. */
  public @Nullable Boolean codeCaseSensitive() throws SQLException {
    String value = getMeta(META_CODE_CASE_SENSITIVE).orElse(null);
    return value == null ? null : Boolean.valueOf("true".equals(value));
  }

  /** The digest of the current notation map. */
  public String notationMapDigest() throws SQLException {
    if (!notationsCaptured()) {
      return digestNotationMap(false, codeCaseSensitive(), List.of());
    }
    Optional<String> recorded = getMeta(META_NOTATION_MAP);
    if (recorded.isPresent()) {
      return recorded.get();
    }
    String computed = computedNotationMap;
    if (computed == null) {
      computed = computeNotationMapDigest();
      computedNotationMap = computed;
    }
    return computed;
  }

  /** The digest of the notation rows as they are now, ignoring any recorded value. */
  public String computeNotationMapDigest() throws SQLException {
    return digestNotationMap(notationsCaptured(), codeCaseSensitive(), allNotations());
  }

  /** The digest of the map a release whose notations were never captured has, for a case setting. */
  public static String uncapturedNotationMap(@Nullable Boolean caseSensitive) {
    return digestNotationMap(false, caseSensitive, List.of());
  }

  /**
   * The digest of a notation map: the format, whether the rows were captured, the case setting, the number of rows
   * and each row's concept IRI, property and value in code-point order, every field length-prefixed.
   */
  public static String digestNotationMap(boolean captured, @Nullable Boolean caseSensitive, List<NotationRow> rows) {
    List<NotationRow> sorted = new ArrayList<>(rows);
    sorted.sort(java.util.Comparator.comparing(NotationRow::conceptIri, CanonicalFrames.CODE_POINT_ORDER)
        .thenComparing(NotationRow::property, CanonicalFrames.CODE_POINT_ORDER)
        .thenComparing(NotationRow::value, CanonicalFrames.CODE_POINT_ORDER));
    java.security.MessageDigest md = CanonicalFrames.sha256();
    CanonicalFrames.field(md, NOTATION_MAP_FORMAT);
    CanonicalFrames.field(md, captured ? "captured" : "uncaptured");
    CanonicalFrames.field(md, caseSensitive == null ? null : caseSensitive.toString());
    CanonicalFrames.field(md, Integer.toString(sorted.size()));
    for (NotationRow row : sorted) {
      CanonicalFrames.field(md, row.conceptIri());
      CanonicalFrames.field(md, row.property());
      CanonicalFrames.field(md, row.value());
    }
    return CanonicalFrames.hex(md.digest());
  }

  /**
   * The rows of the notation map with {@code digest}: the current rows, no rows for the map of an uncaptured release,
   * or the archived rows of a superseded map. Empty when this snapshot does not hold that map.
   */
  public Optional<List<NotationRow>> notationMap(String digest) throws SQLException {
    if (digest.equals(notationMapDigest())) {
      return Optional.of(allNotations());
    }
    for (Boolean flag : java.util.Arrays.asList(null, Boolean.TRUE, Boolean.FALSE)) {
      if (digest.equals(uncapturedNotationMap(flag))) {
        return Optional.of(List.of());
      }
    }
    if (!hasTable("notation_map_entry")) {
      return Optional.empty();
    }
    try (PreparedStatement known = connection().prepareStatement(
        "SELECT 1 FROM notation_map WHERE digest = ?")) {
      known.setString(1, digest);
      try (ResultSet rs = known.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
      }
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT concept_iri, property, value FROM notation_map_entry WHERE digest = ? "
            + "ORDER BY concept_iri, property, value")) {
      ps.setString(1, digest);
      try (ResultSet rs = ps.executeQuery()) {
        List<NotationRow> out = new ArrayList<>();
        while (rs.next()) {
          out.add(new NotationRow(rs.getString(1), rs.getString(2), rs.getString(3)));
        }
        return Optional.of(out);
      }
    }
  }

  public boolean hasArchivedNotationEntries() throws SQLException {
    return hasTable("notation_map_entry");
  }

  /** Query one archived map without materializing every code of the release on each lookup. */
  public List<String> archivedConceptsWithNotation(String digest, String code, boolean fold) throws SQLException {
    if (!hasTable("notation_map_entry")) return List.of();
    try (var ps = connection().prepareStatement(
        "SELECT DISTINCT concept_iri FROM notation_map_entry WHERE digest=? AND value=? COLLATE NOCASE"
            + (fold ? "" : " AND value=?") + " ORDER BY concept_iri")) {
      ps.setString(1, digest);
      ps.setString(2, code);
      if (!fold) ps.setString(3, code);
      List<String> iris = new ArrayList<>();
      try (var rs = ps.executeQuery()) {
        while (rs.next()) iris.add(rs.getString(1));
      }
      return iris;
    }
  }

  /** The properties and values on one concept in a superseded or separately captured map. */
  public List<NotationEntry> archivedNotations(String digest, String iri) throws SQLException {
    if (!hasTable("notation_map_entry")) return List.of();
    try (var ps = connection().prepareStatement(
        "SELECT property, value FROM notation_map_entry WHERE digest=? AND concept_iri=?")) {
      ps.setString(1, digest);
      ps.setString(2, iri);
      List<NotationEntry> out = new ArrayList<>();
      try (var rs = ps.executeQuery()) {
        while (rs.next()) out.add(new NotationEntry(rs.getString(1), rs.getString(2)));
      }
      return out;
    }
  }

  /** The case setting recorded with an archived map, or the current setting for the current map. */
  public @Nullable Boolean notationMapCaseSensitive(String digest) throws SQLException {
    if (digest.equals(notationMapDigest())) {
      return codeCaseSensitive();
    }
    if (digest.equals(uncapturedNotationMap(Boolean.TRUE))) return Boolean.TRUE;
    if (digest.equals(uncapturedNotationMap(Boolean.FALSE))) return Boolean.FALSE;
    if (!hasTable("notation_map")) {
      return null;
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT case_sensitive FROM notation_map WHERE digest = ?")) {
      ps.setString(1, digest);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getString(1) == null) {
          return null;
        }
        return Boolean.valueOf("true".equals(rs.getString(1)));
      }
    }
  }

  /** The current map and every archived one, current first, then newest archived first. */
  public List<NotationMapRecord> notationMaps() throws SQLException {
    List<NotationMapRecord> out = new ArrayList<>();
    String capture = getMeta(META_NOTATION_CAPTURE).orElse(null);
    if (capture == null) {
      capture = getMeta(META_LEGACY_NOTATION_BACKFILL).map(value -> "backfill:" + value).orElse(null);
    }
    out.add(new NotationMapRecord(notationMapDigest(), notationsCaptured(), codeCaseSensitive(), notationCount(),
        capture, null, true));
    if (!hasTable("notation_map")) {
      return out;
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT digest, captured, case_sensitive, entries, capture, recorded_at "
             + "FROM notation_map ORDER BY recorded_at DESC, digest")) {
      while (rs.next()) {
        String flag = rs.getString(3);
        out.add(new NotationMapRecord(rs.getString(1), rs.getInt(2) != 0,
            flag == null ? null : Boolean.valueOf("true".equals(flag)), rs.getInt(4), rs.getString(5),
            rs.getString(6), false));
      }
    }
    return out;
  }

  /**
   * Replaces the release's notations with {@code rows} and records how they were captured, in one transaction. The
   * map being replaced is archived first, unless it is the map of an uncaptured release, which holds no rows to keep,
   * or the replacement is identical. Rows whose concept the snapshot does not hold, and blank values, are dropped, as
   * {@link #addNotations} drops them.
   *
   * @return the digest of the new current map
   */
  public String replaceNotations(List<NotationRow> rows, String capture, @Nullable Boolean caseSensitive,
                                 String recordedAt) throws SQLException {
    boolean autoCommit = connection().getAutoCommit();
    boolean joined = !autoCommit;
    connection().setAutoCommit(false);
    try {
      try (Statement s = connection().createStatement()) {
        s.executeUpdate("""
            CREATE TABLE IF NOT EXISTS notation (
              concept_id INTEGER NOT NULL,
              property   TEXT NOT NULL,
              value      TEXT NOT NULL,
              PRIMARY KEY (concept_id, property, value)
            ) WITHOUT ROWID""");
        s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_notation_value ON notation(value COLLATE NOCASE)");
        s.executeUpdate("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT)");
        s.executeUpdate("""
            CREATE TABLE IF NOT EXISTS notation_map (
              digest TEXT PRIMARY KEY NOT NULL, captured INTEGER NOT NULL, case_sensitive TEXT,
              entries INTEGER NOT NULL, capture TEXT, recorded_at TEXT NOT NULL)""");
        s.executeUpdate("""
            CREATE TABLE IF NOT EXISTS notation_map_entry (
              digest TEXT NOT NULL, concept_iri TEXT NOT NULL, property TEXT NOT NULL, value TEXT NOT NULL,
              PRIMARY KEY (digest, concept_iri, property, value)) WITHOUT ROWID""");
        s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_archived_code ON notation_map_entry(digest, value COLLATE NOCASE)");
      }
      boolean wasCaptured = notationsCaptured();
      Boolean previousCase = codeCaseSensitive();
      List<NotationRow> previous = allNotations();
      String previousDigest = digestNotationMap(wasCaptured, previousCase, previous);
      String previousCapture = getMeta(META_NOTATION_CAPTURE).orElse(null);
      try (Statement s = connection().createStatement()) {
        s.executeUpdate("DELETE FROM notation");
      }
      try (PreparedStatement ps = connection().prepareStatement("""
          INSERT OR IGNORE INTO notation (concept_id, property, value)
          SELECT c.id, ?, ? FROM concept c WHERE c.iri = ?""")) {
        for (NotationRow r : rows) {
          if (r.value() == null || r.value().isBlank()) continue;
          ps.setString(1, r.property());
          ps.setString(2, r.value().trim());
          ps.setString(3, r.conceptIri());
          ps.addBatch();
        }
        ps.executeBatch();
      }
      if (caseSensitive == null) {
        try (PreparedStatement ps = connection().prepareStatement("DELETE FROM meta WHERE key = ?")) {
          ps.setString(1, META_CODE_CASE_SENSITIVE);
          ps.executeUpdate();
        }
      } else {
        setMeta(META_CODE_CASE_SENSITIVE, caseSensitive.toString());
      }
      setMeta(META_NOTATION_CAPTURE, capture);
      String digest = digestNotationMap(true, caseSensitive, allNotations());
      setMeta(META_NOTATION_MAP, digest);
      if (wasCaptured && !previousDigest.equals(digest)) {
        try (PreparedStatement map = connection().prepareStatement(
                 "INSERT OR IGNORE INTO notation_map (digest, captured, case_sensitive, entries, capture, recorded_at) "
                     + "VALUES (?, 1, ?, ?, ?, ?)");
             PreparedStatement entry = connection().prepareStatement(
                 "INSERT OR IGNORE INTO notation_map_entry (digest, concept_iri, property, value) VALUES (?, ?, ?, ?)")) {
          map.setString(1, previousDigest);
          map.setString(2, previousCase == null ? null : previousCase.toString());
          map.setInt(3, previous.size());
          map.setString(4, previousCapture);
          map.setString(5, recordedAt);
          map.executeUpdate();
          for (NotationRow row : previous) {
            entry.setString(1, previousDigest);
            entry.setString(2, row.conceptIri());
            entry.setString(3, row.property());
            entry.setString(4, row.value());
            entry.addBatch();
          }
          entry.executeBatch();
        }
      }
      if (!joined) {
        connection().commit();
      }
      computedNotationMap = null;
      return digest;
    } catch (SQLException | RuntimeException e) {
      if (!joined) {
        connection().rollback();
      }
      throw e;
    } finally {
      connection().setAutoCommit(autoCommit);
    }
  }

  /**
   * Archives an observed notation map (such as a second publisher release with identical normalized content
   * but different {@code caseSensitive} policy or declared codes) without mutating the snapshot's current
   * {@code notation} table or content identity. Returns the digest of the archived (or already current) map.
   */
  public String archiveNotationMap(List<NotationRow> rows, boolean captured, @Nullable Boolean caseSensitive,
                                   String capture, String recordedAt) throws SQLException {
    java.util.LinkedHashMap<String, NotationRow> filtered = new java.util.LinkedHashMap<>();
    try (PreparedStatement exists = connection().prepareStatement("SELECT 1 FROM concept WHERE iri = ?")) {
      for (NotationRow r : rows) {
        if (r.value() == null || r.value().isBlank()) continue;
        String trimmed = r.value().trim();
        exists.setString(1, r.conceptIri());
        try (ResultSet rs = exists.executeQuery()) {
          if (!rs.next()) continue;
        }
        String key = r.conceptIri() + "\u0000" + r.property() + "\u0000" + trimmed;
        filtered.putIfAbsent(key, new NotationRow(r.conceptIri(), r.property(), trimmed));
      }
    }
    List<NotationRow> kept = new ArrayList<>(filtered.values());
    String digest = digestNotationMap(captured, caseSensitive, kept);
    if (digest.equals(notationMapDigest())) {
      return digest;
    }
    inTransaction(() -> {
      try (Statement s = connection().createStatement()) {
        s.executeUpdate("""
            CREATE TABLE IF NOT EXISTS notation_map (
              digest TEXT PRIMARY KEY NOT NULL, captured INTEGER NOT NULL, case_sensitive TEXT,
              entries INTEGER NOT NULL, capture TEXT, recorded_at TEXT NOT NULL)""");
        s.executeUpdate("""
            CREATE TABLE IF NOT EXISTS notation_map_entry (
              digest TEXT NOT NULL, concept_iri TEXT NOT NULL, property TEXT NOT NULL, value TEXT NOT NULL,
              PRIMARY KEY (digest, concept_iri, property, value)) WITHOUT ROWID""");
        s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_archived_code ON notation_map_entry(digest, value COLLATE NOCASE)");
      }
      try (PreparedStatement map = connection().prepareStatement(
               "INSERT OR IGNORE INTO notation_map (digest, captured, case_sensitive, entries, capture, recorded_at) "
                   + "VALUES (?, ?, ?, ?, ?, ?)");
           PreparedStatement entry = connection().prepareStatement(
               "INSERT OR IGNORE INTO notation_map_entry (digest, concept_iri, property, value) VALUES (?, ?, ?, ?)")) {
        map.setString(1, digest);
        map.setInt(2, captured ? 1 : 0);
        map.setString(3, caseSensitive == null ? null : caseSensitive.toString());
        map.setInt(4, kept.size());
        map.setString(5, capture);
        map.setString(6, recordedAt);
        map.executeUpdate();
        for (NotationRow row : kept) {
          entry.setString(1, digest);
          entry.setString(2, row.conceptIri());
          entry.setString(3, row.property());
          entry.setString(4, row.value());
          entry.addBatch();
        }
        entry.executeBatch();
      }
    });
    return digest;
  }

  /** Work against this snapshot that may throw a SQL exception. */
  @FunctionalInterface
  public interface SqlWork {
    void run() throws SQLException;
  }

  /**
   * Runs {@code work} in one transaction: all of it is written, or none of it. The enrichment writers
   * ({@link #addLabels}, {@link #addDefinitions}, {@link #addNotations}, {@link #replaceNotations},
   * {@link #replaceDefinitions}) join it rather than committing on their own, so rows and the marker that records
   * them land together.
   */
  public void inTransaction(SqlWork work) throws SQLException {
    boolean autoCommit = connection().getAutoCommit();
    if (!autoCommit) {
      work.run();
      return;
    }
    connection().setAutoCommit(false);
    try {
      work.run();
      connection().commit();
    } catch (SQLException | RuntimeException e) {
      connection().rollback();
      throw e;
    } finally {
      connection().setAutoCommit(true);
    }
  }

  /** Replaces every definition with {@code rows}, as {@link #addDefinitions} admits them, in one transaction. */
  public void replaceDefinitions(List<DefinitionRow> rows) throws SQLException {
    inTransaction(() -> {
      if (hasTable("definition")) {
        try (Statement s = connection().createStatement()) {
          s.executeUpdate("DELETE FROM definition");
        }
      }
      addDefinitions(rows);
    });
  }

  /**
   * Records how the notations an extractor wrote were captured, and the digest of the resulting map. Called once
   * after extraction, before the release is published.
   */
  public void recordNotationCapture(String capture, @Nullable Boolean caseSensitive) throws SQLException {
    if (caseSensitive != null) {
      setMeta(META_CODE_CASE_SENSITIVE, caseSensitive.toString());
    }
    setMeta(META_NOTATION_CAPTURE, capture);
    computedNotationMap = null;
    setMeta(META_NOTATION_MAP, digestNotationMap(true, caseSensitive == null ? codeCaseSensitive() : caseSensitive,
        allNotations()));
  }

  /**
   * Concepts carrying a notation equal to {@code code} in exactly this case, ordered by IRI. Empty where the
   * snapshot has no notation table.
   */
  public List<String> conceptsWithNotationExactly(String code) throws SQLException {
    return conceptsWithNotation(code, true);
  }

  /**
   * Concepts carrying a notation equal to {@code code} ignoring ASCII case, the comparison SQLite's {@code NOCASE}
   * makes, ordered by IRI.
   */
  public List<String> conceptsWithNotationIgnoringCase(String code) throws SQLException {
    return conceptsWithNotation(code, false);
  }

  private List<String> conceptsWithNotation(String code, boolean exact) throws SQLException {
    if (code.isBlank() || !hasTable("notation")) {
      return List.of();
    }
    String sql = "SELECT DISTINCT c.iri FROM notation n JOIN concept c ON c.id = n.concept_id "
        + "WHERE n.value = ? COLLATE NOCASE" + (exact ? " AND n.value = ?" : "") + " ORDER BY c.iri";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, code);
      if (exact) {
        ps.setString(2, code);
      }
      try (ResultSet rs = ps.executeQuery()) {
        List<String> out = new ArrayList<>();
        while (rs.next()) {
          out.add(rs.getString(1));
        }
        return out;
      }
    }
  }

  /** ASCII case folding, the comparison SQLite's {@code NOCASE} collation makes. */
  public static String foldAscii(String value) {
    StringBuilder out = null;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c >= 'A' && c <= 'Z') {
        if (out == null) {
          out = new StringBuilder(value);
        }
        out.setCharAt(i, (char) (c + ('a' - 'A')));
      }
    }
    return out == null ? value : out.toString();
  }

  /**
   * Which of a concept's notations to serve, where it has more than one.
   *
   * Prefers {@code skos:notation} over {@code oboInOwl:id}, then source-specific codes, breaking ties deterministically in
   * Unicode code-point order so one release always serves one code.
   */
  public static @Nullable String servedNotation(List<NotationEntry> entries) {
    return entries.stream()
        .min(java.util.Comparator
            .comparingInt((NotationEntry e) -> notationPropertyRank(e.property()))
            .thenComparing(NotationEntry::value))
        .map(NotationEntry::value)
        .orElse(null);
  }

  private static int notationPropertyRank(String property) {
    return switch (property) {
      case "skos:notation" -> 0;
      case "oboInOwl:id" -> 1;
      default -> 2;
    };
  }

  private boolean hasTable(String name) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
      ps.setString(1, name);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /** The synonym-scope property CURIEs — every captured name that is a synonym rather than the label
   *  proper. Kept in sync with the ingest-side capture (LabelProperties); the label table stores CURIEs. */
  private static final String SYNONYM_PROPERTY_LIST =
      "'skos:altLabel','skos:hiddenLabel','oboInOwl:hasExactSynonym','oboInOwl:hasRelatedSynonym',"
          + "'oboInOwl:hasBroadSynonym','oboInOwl:hasNarrowSynonym','oboInOwl:hasSynonym','ncit:FULL_SYN','ncit:P90'";

  private static final java.util.regex.Pattern ASCII_RUN = java.util.regex.Pattern.compile("[A-Za-z0-9]{3,}");

  /**
   * Build on a completed, unpublished snapshot. Store only postings keyed by concept ID.
   * The original name and identifier predicates still decide membership, including whether
   * all the query words appear in a single synonym. Derived data stays outside the content hash.
   */
  public void buildLabelIndex() throws SQLException {
    Connection db = connection();
    try (Statement s = db.createStatement()) {
      s.executeUpdate("SAVEPOINT build_label_index");
      try {
        s.executeUpdate("DROP TABLE IF EXISTS label_trigram");
        createLabelPostings(s);
        // A backfill or repair can change the names without changing the snapshot's identity.
        // Invalidate in the same transaction so readers never rely on stale postings.
        for (String table : List.of("concept", "label")) {
          for (String event : List.of("INSERT", "UPDATE", "DELETE")) {
            s.executeUpdate("CREATE TRIGGER IF NOT EXISTS invalidate_label_index_" + table + "_" + event
                + " AFTER " + event + " ON " + table
                + " BEGIN DELETE FROM meta WHERE key = 'label_trigram_ready'; END");
          }
        }
        setMeta("label_trigram_ready", "1");
        s.executeUpdate("RELEASE build_label_index");
      } catch (SQLException e) {
        s.executeUpdate("ROLLBACK TO build_label_index");
        s.executeUpdate("RELEASE build_label_index");
        throw e;
      }
    }
  }

  // The offline builder runs this in an empty database with the snapshot attached
  // read-only. In both cases concept and label come from the same snapshot.
  static void createLabelPostings(Statement s) throws SQLException {
    s.executeUpdate("""
        CREATE VIRTUAL TABLE label_trigram USING fts5(
          body, tokenize='trigram', content='', detail=none, columnsize=0)
        """);
    s.executeUpdate("""
        INSERT INTO label_trigram(rowid, body)
        SELECT c.id, c.iri || char(10) || ifnull(c.pref_label, '') || char(10) ||
               coalesce((SELECT group_concat(value, char(10)) FROM label
                         WHERE concept_id = c.id AND value IS NOT c.pref_label), '')
        FROM concept c
        """);
    // Some large releases capture only the preferred name again. Prove that
    // skipping the second lookup is safe while building the index, off the read path.
    s.executeUpdate("""
        CREATE TABLE IF NOT EXISTS main.label_index_info (
          id INTEGER PRIMARY KEY CHECK(id = 1), preferred_only INTEGER NOT NULL
        )
        """);
    s.executeUpdate("""
        INSERT OR REPLACE INTO main.label_index_info
        SELECT 1, NOT EXISTS (
          SELECT 1 FROM label l JOIN concept c ON c.id = l.concept_id
          WHERE l.value IS NOT c.pref_label)
        """);
  }

  // The caller has already checked the embedded invalidation marker or verified
  // the companion against the exact snapshot bytes. Older indexes have no proof.
  private boolean preferredOnly(String schema) throws SQLException {
    try (Statement s = connection().createStatement()) {
      try (ResultSet rs = s.executeQuery("SELECT 1 FROM " + schema
          + ".sqlite_master WHERE type='table' AND name='label_index_info'")) {
        if (!rs.next()) return false;
      }
      try (ResultSet rs = s.executeQuery("SELECT preferred_only FROM " + schema + ".label_index_info WHERE id=1")) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  /** An explicit index check waits for verification. A live search never waits for it. */
  boolean hasLabelIndex() throws SQLException {
    return labelIndexSchema(true) != null;
  }

  boolean hasEmbeddedLabelTable() throws SQLException {
    return hasTable("label_trigram");
  }

  boolean hasEmbeddedLabelIndex() throws SQLException {
    return hasTable("label_trigram") && hasTable("meta") && getMeta("label_trigram_ready").isPresent();
  }

  boolean hasMetaTable() throws SQLException {
    return hasTable("meta");
  }

  boolean hasPreferredOnlyLabels() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT NOT EXISTS (
               SELECT 1 FROM label l JOIN concept c ON c.id = l.concept_id
               WHERE l.value IS NOT c.pref_label)
             """)) {
      return rs.next() && rs.getInt(1) == 1;
    }
  }

  String commonIriPrefixForIndex() throws SQLException {
    return commonIriPrefix();
  }

  private @Nullable String labelIndexSchema(boolean waitForVerification) throws SQLException {
    if (hasTable("label_trigram") && getMeta("label_trigram_ready").isPresent()) return "main";
    return companion != null && companion.available(connection(), waitForVerification) ? "postings" : null;
  }

  // The ends of the unique IRI index bound the common prefix of every identifier.
  // A trigram in that prefix admits the entire snapshot (e.g. "the" in Thesaurus.owl).
  private String commonIriPrefix() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT (SELECT iri FROM concept ORDER BY iri LIMIT 1),
                    (SELECT iri FROM concept ORDER BY iri DESC LIMIT 1)
             """)) {
      if (!rs.next() || rs.getString(1) == null) return "";
      String first = rs.getString(1), last = rs.getString(2);
      int n = 0;
      while (n < first.length() && n < last.length() && first.charAt(n) == last.charAt(n)) n++;
      return first.substring(0, n).toLowerCase(Locale.ROOT);
    }
  }

  // Every literal ASCII run must occur in a matching name or identifier. CURIE expansion
  // only changes punctuation. Three-character terms work with positionless FTS postings.
  // For a full IRI spend the bounded expression on the local identifier first, even
  // when the namespace contains more runs than the budget allows.
  static String candidateTrigrams(String query, String commonPrefix) {
    if (query.indexOf(0) >= 0) return "";
    var runs = ASCII_RUN.matcher(query);
    int tail = Math.max(query.lastIndexOf('/'), query.lastIndexOf('#')) + 1;
    if (tail > 0 && runs.find(tail)) runs.region(tail, query.length());
    else runs.reset();
    var terms = new java.util.LinkedHashSet<String>();
    while (terms.size() < 8 && runs.find()) {
      String run = runs.group().toLowerCase(Locale.ROOT);
      for (String gram : List.of(run.substring(0, 3), run.substring(run.length() - 3))) {
        if (!commonPrefix.contains(gram)) terms.add("\"" + gram + "\"");
        if (terms.size() == 8) break;
      }
    }
    return String.join(" AND ", terms);
  }

  /** Whether this snapshot has a {@code label} table. A snapshot ingested before multilingual capture
   *  (and never backfilled) has none; the read paths that consult labels must tolerate its absence rather
   *  than fail with "no such table: label". Cached per connection. */
  boolean hasLabelTable() throws SQLException {
    if (labelTablePresent == null) {
      try (Statement s = connection().createStatement();
           ResultSet rs = s.executeQuery(
               "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'label'")) {
        labelTablePresent = rs.next();
      }
    }
    return labelTablePresent;
  }

  /** The concept's label in a requested BCP-47 language, or empty if it has none in that language (the
   *  caller falls back to the served {@code pref_label}). Matches the exact tag or a regional variant
   *  ({@code fr} matches {@code fr-CA}), preferring an exact tag and {@code rdfs:label} over
   *  {@code skos:prefLabel}. A null/blank language yields empty. */
  public Optional<String> labelInLang(String conceptIri, @Nullable String lang) throws SQLException {
    if (lang == null || lang.isBlank() || !hasLabelTable()) {
      return Optional.empty();
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT l.value FROM label l JOIN concept c ON c.id = l.concept_id "
            + "WHERE c.iri = ? AND l.property IN ('rdfs:label','skos:prefLabel') "
            + "AND (LOWER(l.lang) = LOWER(?) OR LOWER(l.lang) LIKE LOWER(?)) "
            + "ORDER BY (CASE WHEN LOWER(l.lang) = LOWER(?) THEN 0 ELSE 1 END), "
            + "(CASE l.property WHEN 'rdfs:label' THEN 0 ELSE 1 END), l.value LIMIT 1")) {
      ps.setString(1, conceptIri);
      ps.setString(2, lang);
      ps.setString(3, lang + "-%");
      ps.setString(4, lang);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
      }
    }
  }

  /** A concept's synonyms — the captured altLabels and OBO synonym scopes, distinct values across all
   *  languages, ordered. The label proper ({@code rdfs:label}/{@code skos:prefLabel}) is excluded. */
  public List<String> synonyms(String conceptIri) throws SQLException {
    if (!hasLabelTable()) {
      return new ArrayList<>();
    }
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT DISTINCT l.value FROM label l JOIN concept c ON c.id = l.concept_id "
            + "WHERE c.iri = ? AND l.property IN (" + SYNONYM_PROPERTY_LIST + ") ORDER BY l.value")) {
      ps.setString(1, conceptIri);
      try (ResultSet rs = ps.executeQuery()) {
        List<String> out = new ArrayList<>();
        while (rs.next()) {
          out.add(rs.getString(1));
        }
        return out;
      }
    }
  }

  /** Compare literals outside the content identity, streaming in IRI order across different local row IDs. */
  public boolean sameAuxiliaryContent(SnapshotStore other) throws SQLException {
    for (String table : List.of("label", "definition")) {
      if (!hasTable(table) || !other.hasTable(table)) {
        if (table.equals("label") ? labelCount() != other.labelCount() : definitionCount() != other.definitionCount()) {
          return false;
        }
        continue;
      }
      String sql = "SELECT c.iri, t.property, t.lang, t.value FROM " + table
          + " t LEFT JOIN concept c ON c.id=t.concept_id ORDER BY 1,2,3,4";
      try (Statement a = connection().createStatement(); Statement b = other.connection().createStatement();
           ResultSet left = a.executeQuery(sql); ResultSet right = b.executeQuery(sql)) {
        while (left.next()) {
          if (!right.next()) return false;
          for (int col = 1; col <= 4; col++) {
            if (!java.util.Objects.equals(left.getString(col), right.getString(col))) return false;
          }
        }
        if (right.next()) return false;
      }
    }
    return true;
  }

  /** Every captured name literal in the snapshot, as insertable rows (concept IRI carried). Used to
   *  copy a freshly-extracted snapshot's labels into an existing snapshot file during backfill. */
  public List<LabelRow> allLabels() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT c.iri, l.property, l.lang, l.value FROM label l "
                 + "JOIN concept c ON c.id = l.concept_id")) {
      List<LabelRow> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new LabelRow(rs.getString("iri"), rs.getString("property"),
            rs.getString("lang"), rs.getString("value")));
      }
      return out;
    }
  }

  /** Every captured definition in the snapshot, for a bulk pass such as building the index. */
  public List<DefinitionRow> allDefinitions() throws SQLException {
    if (!hasTable("definition")) {
      return List.of();
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT c.iri, d.property, d.lang, d.value FROM definition d "
                 + "JOIN concept c ON c.id = d.concept_id")) {
      List<DefinitionRow> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new DefinitionRow(rs.getString("iri"), rs.getString("property"),
            rs.getString("lang"), rs.getString("value")));
      }
      return out;
    }
  }

  /**
   * Which of a concept's definitions to serve, where it has more than one.
   *
   * A term can carry a definition under several properties and in several languages, and a row has
   * room for one. English first, because that is the language the rest of the picker serves; then
   * the property, a definition proper ahead of an alternative one — NCIT's ALT_DEFINITION is a
   * second reading for a different audience, not the primary sense.
   */
  public static @Nullable String servedDefinition(List<DefinitionEntry> entries) {
    return entries.stream()
        .min(java.util.Comparator
            .comparingInt((DefinitionEntry e) -> languageRank(e.lang()))
            .thenComparingInt(e -> propertyRank(e.property()))
            .thenComparing(DefinitionEntry::value))
        .map(DefinitionEntry::value)
        .orElse(null);
  }

  private static int languageRank(@Nullable String lang) {
    if (lang == null || lang.isEmpty()) {
      return 1;
    }
    return lang.toLowerCase(Locale.ROOT).startsWith("en") ? 0 : 2;
  }

  private static int propertyRank(String property) {
    return switch (property) {
      case "IAO:0000115" -> 0;
      case "skos:definition" -> 1;
      case "NCIT:DEFINITION" -> 2;
      case "dcterms:description" -> 3;
      case "dc:description" -> 4;
      default -> 5;
    };
  }

  /** Total captured name literals. Zero means labels have not been captured for this snapshot yet
   *  (the backfill skip check). */
  public int labelCount() throws SQLException {
    if (!hasTable("label")) {
      return 0;
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM label")) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  /** Number of concepts in the snapshot. Queries the {@code concept} table directly (no schema
   *  creation), so it throws on a malformed or truncated store whose table is absent — which the
   *  integrity check treats as unreadable. */
  public long conceptCount() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM concept")) {
      return rs.next() ? rs.getLong(1) : 0;
    }
  }

  /**
   * Whether this snapshot holds a release: at least one concept or one ontology property. Ingest refuses to publish
   * a snapshot that holds neither, and the integrity check counts one as empty, by this one definition.
   */
  public boolean isNonEmptyRelease() throws SQLException {
    return conceptCount() > 0 || properties().count() > 0;
  }

  /** The number of concepts whose IRI begins with {@code prefix}. */
  public long countConceptsWithIriPrefix(String prefix) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT COUNT(*) FROM concept WHERE substr(iri, 1, ?) = ?")) {
      ps.setInt(1, prefix.length());
      ps.setString(2, prefix);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0;
      }
    }
  }

  /**
   * The notation maps whose rows no longer give the digest they are known by: the current map when a recorded digest
   * differs from its rows, and any archived map whose entries differ from its digest. Empty for an intact snapshot.
   */
  public List<String> damagedNotationMaps() throws SQLException {
    List<String> damaged = new ArrayList<>();
    Optional<String> recorded = getMeta(META_NOTATION_MAP);
    if (recorded.isPresent() && notationsCaptured() && !recorded.get().equals(computeNotationMapDigest())) {
      damaged.add(recorded.get());
    }
    if (!hasTable("notation_map")) {
      return damaged;
    }
    for (NotationMapRecord map : notationMaps()) {
      if (map.current()) {
        continue;
      }
      List<NotationRow> rows = notationMap(map.digest()).orElse(List.of());
      if (rows.size() != map.entries()
          || !map.digest().equals(digestNotationMap(map.captured(), map.caseSensitive(), rows))) {
        damaged.add(map.digest());
      }
    }
    return damaged;
  }

  /** Sets a snapshot-level provenance value (see the {@code meta} table). */
  public void setMeta(String key, String value) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "INSERT INTO meta (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value")) {
      ps.setString(1, key);
      ps.setString(2, value);
      ps.executeUpdate();
    }
  }

  /** Removes a snapshot-level provenance value; nothing happens when it is unset. */
  public void deleteMeta(String key) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("DELETE FROM meta WHERE key = ?")) {
      ps.setString(1, key);
      ps.executeUpdate();
    }
  }

  /** A snapshot-level provenance value, or empty if unset. */
  public java.util.Optional<String> getMeta(String key) throws SQLException {
    if (!hasTable("meta")) {
      return java.util.Optional.empty();
    }
    try (PreparedStatement ps = connection().prepareStatement("SELECT value FROM meta WHERE key = ?")) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? java.util.Optional.ofNullable(rs.getString(1)) : java.util.Optional.empty();
      }
    }
  }

  /**
   * Removes concepts with their names, definitions, edges and relations, and recomputes the closure.
   * A remaining concept that loses its last parent becomes a root, unless it is obsolete. Every other
   * root is kept as it is, including the import roots ingestion pruned, which recomputing every root
   * would bring back. Ingestion never removes a concept. This is for a repair that takes out of a copy
   * of a served snapshot what its source never asserted as a term, so that the copy differs from the
   * snapshot by that alone. An IRI the snapshot does not hold is ignored.
   */
  public void removeConcepts(java.util.Collection<String> iris) throws SQLException {
    removeConcepts(iris, false);
  }

  /** Remove only OWLAPI error concepts on a disposable copy. Refuse any change to
   * reachability or subsumption between surviving concepts, including paths through cycles. */
  public int removeParserErrors() throws SQLException {
    List<String> errors = new ArrayList<>();
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT iri FROM concept WHERE iri GLOB 'http://org.semanticweb.owlapi/error#*'
                OR iri GLOB 'https://org.semanticweb.owlapi/error#*'""")) {
      while (rs.next()) errors.add(rs.getString(1));
    }
    if (!errors.isEmpty()) removeConcepts(errors, true);
    return errors.size();
  }

  // Include the root itself. The active-only walk must also stop at obsolete intermediates.
  private static String browseSet(boolean activeOnly) {
    String filter = activeOnly ? " WHERE c.obsolete=0" : "";
    return "WITH RECURSIVE browse(id) AS ("
        + "SELECT c.id FROM root r JOIN concept c ON c.id=r.concept_id" + filter
        + " UNION SELECT c.id FROM browse b JOIN edge e ON e.parent_id=b.id"
        + " JOIN concept c ON c.id=e.child_id" + filter
        + ") SELECT id FROM browse WHERE id NOT IN (SELECT id FROM removed_concept)";
  }

  private static void checkSameSet(Statement s, String expected, String actual, String label) throws SQLException {
    String original = "SELECT * FROM " + expected;
    String current = "SELECT * FROM (" + actual + ")";
    for (String difference : List.of(original + " EXCEPT " + current, current + " EXCEPT " + original)) {
      try (ResultSet rs = s.executeQuery(difference + " LIMIT 1")) {
        if (rs.next()) throw new SQLException("Parser error removal changed " + label);
      }
    }
    s.executeUpdate("DROP TABLE " + expected);
  }

  private void removeConcepts(java.util.Collection<String> iris, boolean preservePaths) throws SQLException {
    Connection c = connection();
    boolean autoCommit = c.getAutoCommit();
    c.setAutoCommit(false);
    try (Statement s = c.createStatement()) {
      s.executeUpdate("CREATE TEMP TABLE removed_concept (id INTEGER PRIMARY KEY)");
      try (PreparedStatement ps = c.prepareStatement(
          "INSERT OR IGNORE INTO removed_concept (id) SELECT id FROM concept WHERE iri = ?")) {
        for (String iri : iris) {
          ps.setString(1, iri);
          ps.addBatch();
        }
        ps.executeBatch();
      }
      if (preservePaths) {
        s.executeUpdate("CREATE TEMP TABLE old_browse AS " + browseSet(false));
        s.executeUpdate("CREATE TEMP TABLE old_active AS " + browseSet(true));
        s.executeUpdate("""
            CREATE TEMP TABLE old_closure AS
            SELECT ancestor_id, descendant_id FROM closure
            WHERE ancestor_id NOT IN (SELECT id FROM removed_concept)
              AND descendant_id NOT IN (SELECT id FROM removed_concept)""");
      }
      s.executeUpdate("CREATE TEMP TABLE orphan_candidate (id INTEGER PRIMARY KEY)");
      s.executeUpdate("INSERT OR IGNORE INTO orphan_candidate (id) SELECT child_id FROM edge"
          + " WHERE parent_id IN (SELECT id FROM removed_concept)"
          + " AND child_id NOT IN (SELECT id FROM removed_concept)");
      if (preservePaths) {
        // A deliberately hidden branch must not become visible when it loses a parent.
        s.executeUpdate("DELETE FROM orphan_candidate WHERE id NOT IN (SELECT id FROM old_browse)");
      }
      if (hasTable("label")) {
        s.executeUpdate("DELETE FROM label WHERE concept_id IN (SELECT id FROM removed_concept)");
      }
      if (hasTable("definition")) {
        s.executeUpdate("DELETE FROM definition WHERE concept_id IN (SELECT id FROM removed_concept)");
      }
      if (hasTable("notation")) {
        s.executeUpdate("DELETE FROM notation WHERE concept_id IN (SELECT id FROM removed_concept)");
      }
      s.executeUpdate("DELETE FROM edge WHERE child_id IN (SELECT id FROM removed_concept)"
          + " OR parent_id IN (SELECT id FROM removed_concept)");
      s.executeUpdate("DELETE FROM relation WHERE subject_id IN (SELECT id FROM removed_concept)"
          + " OR object_id IN (SELECT id FROM removed_concept)");
      s.executeUpdate("DELETE FROM root WHERE concept_id IN (SELECT id FROM removed_concept)");
      s.executeUpdate("DELETE FROM concept WHERE id IN (SELECT id FROM removed_concept)");
      s.executeUpdate("""
          INSERT OR IGNORE INTO root (concept_id)
          SELECT c.id FROM concept c JOIN orphan_candidate o ON o.id = c.id
          WHERE c.obsolete = 0
            AND NOT EXISTS (SELECT 1 FROM edge e WHERE e.child_id = c.id)""");
      s.executeUpdate("DROP TABLE orphan_candidate");
      materializeClosure(s);
      if (preservePaths) {
        checkSameSet(s, "old_browse", browseSet(false), "reachable concepts");
        checkSameSet(s, "old_active", browseSet(true), "active paths");
        checkSameSet(s, "old_closure", "SELECT ancestor_id, descendant_id FROM closure", "subsumption");
      }
      s.executeUpdate("DROP TABLE removed_concept");
      c.commit();
    } catch (SQLException e) {
      c.rollback();
      throw e;
    } finally {
      c.setAutoCommit(autoCommit);
    }
  }

  /**
   * Computes the transitive closure from the asserted edges and records the roots (non-obsolete
   * concepts with no parent). Run once after all concepts and edges are ingested. Cycle-safe:
   * terminates even if the asserted hierarchy contains cycles.
   */
  public void materialize() throws SQLException {
    try (Statement s = connection().createStatement()) {
      materializeClosure(s);
      s.executeUpdate("DELETE FROM root");
      // A root is a non-obsolete class with no named parent. This matches BioPortal's /classes/roots
      // for hierarchical ontologies: verified against the goldens, the parentless set reproduces
      // BioPortal's roots exactly for DOID (15), and the top classes are parentless in the source
      // rather than explicit owl:Thing subclasses (doid.owl asserts no owl:Thing at all). The earlier
      // rule keyed on an explicit owl:Thing declaration and so dropped every parentless top class that
      // did not assert it -- the picker's tree then had no entry point (DOID returned evidence and
      // sequence, not disease). owl:Thing is never materialized, so a class asserting subClassOf
      // owl:Thing is simply parentless here and is included. Obsolete classes are never roots.
      s.executeUpdate("""
          INSERT INTO root (concept_id)
          SELECT c.id FROM concept c
          WHERE c.obsolete = 0
            AND NOT EXISTS (SELECT 1 FROM edge e WHERE e.child_id = c.id)""");
    }
  }

  /**
   * Replaces the computed {@code root} table with an explicit set of concept IRIs (for vocabularies
   * that declare entry-point roots directly). Every IRI must already exist in {@code concept}.
   */
  public void replaceRoots(java.util.Collection<String> rootIris) throws SQLException {
    inTransaction(() -> {
      try (Statement s = connection().createStatement()) {
        s.executeUpdate("DELETE FROM root");
      }
      try (PreparedStatement ps = connection().prepareStatement(
          "INSERT OR IGNORE INTO root (concept_id) SELECT id FROM concept WHERE iri = ?")) {
        for (String iri : rootIris) {
          ps.setString(1, iri);
          ps.addBatch();
        }
        ps.executeBatch();
      }
    });
  }

  /** Replaces the closure with the one the asserted edges imply. */
  private static void materializeClosure(Statement s) throws SQLException {
    s.executeUpdate("DELETE FROM closure");
    // Cycle-safe: UNION over (ancestor, descendant) pairs terminates once no new pair appears,
    // even if the asserted hierarchy contains a cycle (a cyclic node ends up as its own
    // ancestor/descendant, which callers can detect). Depth is not tracked (it was never read and
    // its ever-increasing values made the recursion non-terminating on cycles).
    s.executeUpdate("""
        INSERT INTO closure (ancestor_id, descendant_id)
        WITH RECURSIVE walk(ancestor_id, descendant_id) AS (
            SELECT parent_id, child_id FROM edge
          UNION
            SELECT w.ancestor_id, e.child_id
            FROM walk w JOIN edge e ON e.parent_id = w.descendant_id
        )
        SELECT ancestor_id, descendant_id FROM walk""");
  }

  /**
   * A content hash of the normalized extracted model, independent of the source file's bytes and
   * serialization (VERSIONING-ROADMAP "The Model" §4.3). Two snapshots with the same served content hash to the
   * same value even when they came from different serializations (OBO vs OWL) or backends; a genuine
   * content change gives a different hash. Ingestion takes it, with labels, as the snapshot's
   * {@code version_id}.
   *
   * The canonical form is built over IRIs (stable, source-independent), never internal row ids:
   * <ul>
   *   <li>every concept, sorted by IRI, as {@code C<TAB>iri<TAB>obsolete} — and, when
   *       {@code includeLabels}, also {@code <TAB>prefLabel<TAB>replacedBy};</li>
   *   <li>every hierarchy edge, sorted, as {@code E<TAB>childIri<TAB>parentIri<TAB>sourcePred}. Each
   *       edge records the predicate it came from: a subsumption, a broader term or, for an ontology
   *       configured with one, a partonomy relation;</li>
   *   <li>every typed relation, sorted, as {@code R<TAB>subjectIri<TAB>predicate<TAB>objectIri};</li>
   *   <li>every ontology property with its kind, label, obsolescence, literals and parents, through
   *       {@link SnapshotProperties#updateHash}. A snapshot extracted before properties were kept has
   *       none, and hashes as it always did.</li>
   * </ul>
   * Edges, relations and properties are always included; {@code includeLabels=true} is the settled
   * production identity rule (§4.3) — hashing the single English-first {@code pref_label} and
   * {@code replaced_by} while keeping auxiliary {@code label}, {@code definition} and
   * {@code notation} tables outside {@code version_id} so backfills never churn pins.
   * {@link #HASH_ALL_NAMES} is restricted to opt-in sources complete at ingest and never backfilled.
   * Section tags (C/E/R) and the properties' own length-prefixed encoding prevent cross-section
   * collisions; the binary default collation makes the SQL ordering deterministic.
   */
  public String normalizedContentHash(boolean includeLabels) throws SQLException {
    if (CONTENT_FORMAT_V2.equals(getMeta(META_CONTENT_FORMAT).orElse(null))) {
      return normalizedContentHashV2(includeLabels);
    }
    return normalizedContentHashV1(includeLabels);
  }

  /** Meta key naming the canonical form a snapshot's identity was computed over; absent for the original form. */
  public static final String META_CONTENT_FORMAT = "content_hash_format";

  /** The length-prefixed canonical form ({@link #normalizedContentHashV2}). */
  public static final String CONTENT_FORMAT_V2 = "CEDAR-content-v2";

  /** The name of the original canonical form, which a snapshot selects by naming no form ({@link #normalizedContentHashV1}). */
  public static final String CONTENT_FORMAT_V1 = "CEDAR-content-v1";

  /**
   * The canonical form every newly minted snapshot is identified in. Since the pre-release cutover of December 2026
   * every ingest, refresh, property enrichment and repair names {@value #CONTENT_FORMAT_V2}; a snapshot that names no
   * form is a historical release identified in the original form and is still verified in it.
   */
  public static final String CURRENT_CONTENT_FORMAT = CONTENT_FORMAT_V2;

  /**
   * The canonical form this snapshot's identity is computed in: {@value #CONTENT_FORMAT_V2} when its
   * {@link #META_CONTENT_FORMAT} names that form, otherwise {@value #CONTENT_FORMAT_V1}.
   */
  public String contentFormat() throws SQLException {
    return CONTENT_FORMAT_V2.equals(getMeta(META_CONTENT_FORMAT).orElse(null)) ? CONTENT_FORMAT_V2 : CONTENT_FORMAT_V1;
  }

  /**
   * Names the canonical form this snapshot is identified in. A newly minted snapshot names
   * {@link #CURRENT_CONTENT_FORMAT} before its identity is computed; a replay of an existing snapshot names the form
   * that snapshot was identified in, so the recomputed identity can be compared with the stored one. Naming the
   * original form removes the marker, so the snapshot hashes exactly as a snapshot that never named one.
   *
   * @throws IllegalArgumentException for a form this store cannot compute
   */
  public void selectContentFormat(String format) throws SQLException {
    if (CONTENT_FORMAT_V2.equals(format)) {
      setMeta(META_CONTENT_FORMAT, CONTENT_FORMAT_V2);
    } else if (CONTENT_FORMAT_V1.equals(format)) {
      deleteMeta(META_CONTENT_FORMAT);
    } else {
      throw new IllegalArgumentException("Unknown canonical content form: " + format);
    }
  }

  /**
   * The original canonical form, described at {@link #normalizedContentHash}. Every identity minted before the
   * pre-release cutover was computed over it, so it never changes and stays the identity of every snapshot that names
   * no other form. Its fields are separated by tabs and its records end in a line feed, so a value holding either can
   * make two different models produce one byte stream ({@link #v1FramingHazards}). A null concept field is written as
   * a single NUL; a null property field, as in every form, is the length {@code -1}.
   */
  public String normalizedContentHashV1(boolean includeLabels) throws SQLException {
    java.security.MessageDigest md;
    try {
      md = java.security.MessageDigest.getInstance("SHA-256");
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e); // guaranteed present on every JVM
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT iri, pref_label, obsolete, replaced_by FROM concept ORDER BY iri")) {
      while (rs.next()) {
        StringBuilder line = new StringBuilder("C\t").append(rs.getString("iri"))
            .append('\t').append(rs.getInt("obsolete"));
        if (includeLabels) {
          line.append('\t').append(hashField(rs.getString("pref_label")))
              .append('\t').append(hashField(rs.getString("replaced_by")));
        }
        md.update(line.append('\n').toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT c.iri AS child, p.iri AS parent, e.source_pred AS pred FROM edge e "
                 + "JOIN concept c ON c.id = e.child_id JOIN concept p ON p.id = e.parent_id "
                 + "ORDER BY child, parent, pred")) {
      while (rs.next()) {
        String line = "E\t" + rs.getString("child") + '\t' + rs.getString("parent")
            + '\t' + hashField(rs.getString("pred")) + '\n';
        md.update(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT s.iri AS subj, r.predicate AS pred, o.iri AS obj FROM relation r "
                 + "JOIN concept s ON s.id = r.subject_id JOIN concept o ON o.id = r.object_id "
                 + "ORDER BY subj, pred, obj")) {
      while (rs.next()) {
        String line = "R\t" + rs.getString("subj") + '\t' + rs.getString("pred")
            + '\t' + rs.getString("obj") + '\n';
        md.update(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
    }
    if (includeLabels && "true".equals(getMeta(HASH_ALL_NAMES).orElse(null))) {
      md.update("CEDAR-all-names-v1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      try (Statement s = connection().createStatement();
           ResultSet rs = s.executeQuery("SELECT c.iri,l.property,l.lang,l.value FROM label l "
               + "JOIN concept c ON c.id=l.concept_id ORDER BY c.iri,l.property,l.lang,l.value")) {
        while (rs.next()) {
          for (int column = 1; column <= 4; column++) {
            byte[] bytes = rs.getString(column).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            md.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
            md.update(bytes);
          }
        }
      }
    }
    properties().updateHash(md);
    byte[] digest = md.digest();
    StringBuilder hex = new StringBuilder(digest.length * 2);
    for (byte b : digest) {
      hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
    }
    return hex.toString();
  }

  /**
   * The length-prefixed canonical form, {@value #CONTENT_FORMAT_V2}. It covers exactly what the original form covers,
   * in the same order, and frames every field with {@link CanonicalFrames#field}: a four-byte big-endian length and
   * the UTF-8 bytes, or the length -1 for null. Every record begins with a tag field naming its kind and holds a fixed
   * number of fields, so no value, whatever characters it holds, can be read as the start of another field or
   * record. The stream is:
   * <ol>
   *   <li>{@value #CONTENT_FORMAT_V2}, then {@code labels} or {@code structure};</li>
   *   <li>per concept, sorted by IRI: {@code C}, IRI, obsolete as {@code 0} or {@code 1}, and with labels the
   *       preferred label and the replacement;</li>
   *   <li>per edge, sorted: {@code E}, child IRI, parent IRI, source predicate;</li>
   *   <li>per relation, sorted: {@code R}, subject IRI, predicate, object IRI;</li>
   *   <li>with labels, for a snapshot whose identity covers every name, per label sorted: {@code N}, concept IRI,
   *       property, language, value;</li>
   *   <li>where properties were extracted, {@code properties}, then per property sorted by IRI and kind:
   *       {@code P}, IRI, kind, label, obsolete as {@code true} or {@code false}; per literal {@code PL}, predicate,
   *       language, value; per parent {@code PP}, parent IRI;</li>
   *   <li>{@code end}.</li>
   * </ol>
   * A snapshot is hashed in this form only when its {@link #META_CONTENT_FORMAT} names it. Every snapshot minted since
   * the pre-release cutover names it ({@link #CURRENT_CONTENT_FORMAT}); historical snapshots keep the original form.
   */
  public String normalizedContentHashV2(boolean includeLabels) throws SQLException {
    java.security.MessageDigest md = CanonicalFrames.sha256();
    CanonicalFrames.field(md, CONTENT_FORMAT_V2);
    CanonicalFrames.field(md, includeLabels ? "labels" : "structure");
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT iri, pref_label, obsolete, replaced_by FROM concept ORDER BY iri")) {
      while (rs.next()) {
        CanonicalFrames.field(md, "C");
        CanonicalFrames.field(md, rs.getString("iri"));
        CanonicalFrames.field(md, Integer.toString(rs.getInt("obsolete")));
        if (includeLabels) {
          CanonicalFrames.field(md, rs.getString("pref_label"));
          CanonicalFrames.field(md, rs.getString("replaced_by"));
        }
      }
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT c.iri AS child, p.iri AS parent, e.source_pred AS pred FROM edge e "
                 + "JOIN concept c ON c.id = e.child_id JOIN concept p ON p.id = e.parent_id "
                 + "ORDER BY child, parent, pred")) {
      while (rs.next()) {
        CanonicalFrames.field(md, "E");
        CanonicalFrames.field(md, rs.getString("child"));
        CanonicalFrames.field(md, rs.getString("parent"));
        CanonicalFrames.field(md, rs.getString("pred"));
      }
    }
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT s.iri AS subj, r.predicate AS pred, o.iri AS obj FROM relation r "
                 + "JOIN concept s ON s.id = r.subject_id JOIN concept o ON o.id = r.object_id "
                 + "ORDER BY subj, pred, obj")) {
      while (rs.next()) {
        CanonicalFrames.field(md, "R");
        CanonicalFrames.field(md, rs.getString("subj"));
        CanonicalFrames.field(md, rs.getString("pred"));
        CanonicalFrames.field(md, rs.getString("obj"));
      }
    }
    if (includeLabels && "true".equals(getMeta(HASH_ALL_NAMES).orElse(null))) {
      try (Statement s = connection().createStatement();
           ResultSet rs = s.executeQuery("SELECT c.iri,l.property,l.lang,l.value FROM label l "
               + "JOIN concept c ON c.id=l.concept_id ORDER BY c.iri,l.property,l.lang,l.value")) {
        while (rs.next()) {
          CanonicalFrames.field(md, "N");
          for (int column = 1; column <= 4; column++) {
            CanonicalFrames.field(md, rs.getString(column));
          }
        }
      }
    }
    if (properties().available()) {
      CanonicalFrames.field(md, "properties");
      for (SnapshotProperties.Property p : properties().all()) {
        CanonicalFrames.field(md, "P");
        CanonicalFrames.field(md, p.iri());
        CanonicalFrames.field(md, p.kind());
        CanonicalFrames.field(md, p.label());
        CanonicalFrames.field(md, Boolean.toString(p.obsolete()));
        for (SnapshotProperties.Literal l : p.literals()) {
          CanonicalFrames.field(md, "PL");
          CanonicalFrames.field(md, l.predicate());
          CanonicalFrames.field(md, l.lang());
          CanonicalFrames.field(md, l.value());
        }
        for (String parent : p.parents()) {
          CanonicalFrames.field(md, "PP");
          CanonicalFrames.field(md, parent);
        }
      }
    }
    CanonicalFrames.field(md, "end");
    return CanonicalFrames.hex(md.digest());
  }

  /**
   * The number of values the original canonical form cannot frame unambiguously: concept IRIs, preferred labels,
   * replacements, edge endpoints and predicates, and relation fields holding a tab, a line feed or a NUL. Zero means
   * the original form is unambiguous for this snapshot.
   */
  public long v1FramingHazards() throws SQLException {
    String hazard = "(instr(%1$s, char(9)) > 0 OR instr(%1$s, char(10)) > 0 OR instr(%1$s, char(0)) > 0)";
    long total = 0;
    try (Statement s = connection().createStatement()) {
      for (String query : List.of(
          "SELECT COUNT(*) FROM concept WHERE " + hazard.formatted("iri") + " OR "
              + hazard.formatted("coalesce(pref_label,'')") + " OR " + hazard.formatted("coalesce(replaced_by,'')"),
          "SELECT COUNT(*) FROM edge WHERE " + hazard.formatted("coalesce(source_pred,'')"),
          "SELECT COUNT(*) FROM relation WHERE " + hazard.formatted("predicate"))) {
        try (ResultSet rs = s.executeQuery(query)) {
          total += rs.next() ? rs.getLong(1) : 0;
        }
      }
    }
    return total;
  }

  /** Represents a null field with a NUL sentinel so it is distinct from an empty string in the hash
   *  stream (NUL never appears in an IRI or a well-formed label). */
  private static String hashField(String value) {
    return value == null ? "\u0000" : value;
  }

  private static final java.util.regex.Pattern OBO_ID =
      java.util.regex.Pattern.compile("^(.*/obo/)([A-Za-z][A-Za-z0-9]*)_");
  private static final java.util.regex.Pattern OBO_SPACE =
      java.util.regex.Pattern.compile(".*/obo/([A-Za-z][A-Za-z0-9]*)_$");

  /**
   * The ID-space of an IRI. OBO IDs collapse to {@code .../obo/<PREFIX>_} so that {@code PO_} and
   * {@code NCBITaxon_} stay distinct even though both sit under {@code .../obo/}; every other IRI
   * yields the namespace up to and including its {@code '#'} or its last {@code '/'}.
   */
  public static String idspace(String iri) {
    java.util.regex.Matcher m = OBO_ID.matcher(iri);
    if (m.lookingAt()) {
      return m.group(1) + m.group(2) + "_";
    }
    int hash = iri.indexOf('#');
    if (hash >= 0) {
      return iri.substring(0, hash + 1);
    }
    int slash = iri.lastIndexOf('/');
    return slash >= 0 ? iri.substring(0, slash + 1) : iri;
  }

  /**
   * The ontology's own ID-spaces, keyed to its acronym rather than to frequency — an import-heavy
   * ontology's concepts are mostly imported (CL is 40% GO_, 26% UBERON_, only 19% its own CL_), so
   * frequency cannot find "own". For OBO the own space is {@code .../obo/<ACRONYM>_}; for others it
   * is an ID-space whose namespace carries an acronym token. Falls back to the single most common
   * space only when the acronym matches nothing, so oddly-named ontologies stay servable.
   */
  private java.util.Set<String> ownIdspaces(String acronym) throws SQLException {
    java.util.Set<String> tokens = new java.util.HashSet<>();
    for (String t : acronym.split("[^A-Za-z0-9]+")) {
      if (!t.isEmpty()) {
        tokens.add(t.toUpperCase(Locale.ROOT));
      }
    }
    java.util.Map<String, Integer> freq = new java.util.HashMap<>();
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT iri FROM concept")) {
      while (rs.next()) {
        freq.merge(idspace(rs.getString(1)), 1, Integer::sum);
      }
    }
    java.util.Set<String> own = new java.util.HashSet<>();
    for (String sp : freq.keySet()) {
      java.util.regex.Matcher m = OBO_SPACE.matcher(sp);
      if (m.matches()) {
        if (tokens.contains(m.group(1).toUpperCase(Locale.ROOT))) {
          own.add(sp);
        }
      } else {
        String up = sp.toUpperCase(Locale.ROOT);
        for (String t : tokens) {
          if (t.length() >= 3 && up.contains(t)) {
            own.add(sp);
            break;
          }
        }
      }
    }
    if (own.isEmpty() && !freq.isEmpty()) {
      // Acronym matched no namespace: fall back to the dominant namespace AMONG NON-IMPORTS, so a
      // mostly-imported ontology's own (minority) namespace is not overridden by an import it pulls
      // in wholesale (e.g. NIF-Dysfunction is 34% GO / 31% PATO / 18% UBERON, its own nifstd only 4%).
      java.util.Map<String, Integer> pool = new java.util.HashMap<>();
      for (var e : freq.entrySet()) {
        if (!isImportSpace(e.getKey())) {
          pool.put(e.getKey(), e.getValue());
        }
      }
      if (pool.isEmpty()) {
        pool = freq; // pure aggregator — nothing but imports; keep the plain dominant
      }
      own.add(mostFrequent(pool));
    }
    return own;
  }

  /**
   * The ontology's single dominant own ID-space: the most frequent among {@link #ownIdspaces}, or
   * empty when the snapshot holds no concepts. This is the raw term-ID namespace (trailing separator
   * intact — {@code .../obo/DOID_}, {@code .../ontology/MESH/}) from which the canonical ontology IRI
   * is normalized ({@link OntologyIri#canonical}). Acronym-keyed like {@link #ownIdspaces}, so an
   * import-heavy ontology resolves to its own space (OBI → {@code obo/OBI_}), not a bulk-imported one
   * (OBI's most frequent concept space is {@code obo/CHEBI_}).
   */
  public java.util.Optional<String> dominantOwnIdspace(String acronym) throws SQLException {
    java.util.Set<String> own = ownIdspaces(acronym);
    if (own.isEmpty()) {
      return java.util.Optional.empty();
    }
    java.util.Map<String, Integer> freq = new java.util.HashMap<>();
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT iri FROM concept")) {
      while (rs.next()) {
        String sp = idspace(rs.getString(1));
        if (own.contains(sp)) {
          freq.merge(sp, 1, Integer::sum);
        }
      }
    }
    if (freq.isEmpty()) {
      // Own spaces were identified from the acronym but none was counted among concepts (e.g. the
      // fallback picked a space no concept sits directly in): keep resolution deterministic.
      return java.util.Optional.of(java.util.Collections.min(own));
    }
    return java.util.Optional.of(mostFrequent(freq));
  }

  /**
   * The most frequent ID-space, and of several equally frequent the smallest. Without the second
   * rule, {@code Collections.max} returns whichever tied entry a {@code HashMap} visits first, and
   * that can depend on the order the concepts were read in.
   */
  private static String mostFrequent(java.util.Map<String, Integer> freq) {
    return java.util.Collections.max(freq.entrySet(),
        java.util.Map.Entry.<String, Integer>comparingByValue()
            .thenComparing(java.util.Map.Entry.comparingByKey(java.util.Comparator.reverseOrder())))
        .getKey();
  }

  /** Common imported / upper-reference ontologies and meta vocabularies — consulted only in the
   *  {@link #ownIdspaces} frequency fallback, to avoid mistaking imported content for the ontology's
   *  own. Never applied when the acronym itself matches a namespace, so gating one of these
   *  ontologies directly still resolves its own space. */
  private static final java.util.Set<String> IMPORT_OBO = java.util.Set.of(
      "BFO", "RO", "IAO", "BSPO", "GO", "CHEBI", "PATO", "NCBITAXON", "PR", "UBERON", "CL", "SO",
      "ENVO", "GAZ", "OGMS", "COB", "OMIM", "CARO", "OBA", "UO", "NBO", "MOP", "CHMO");
  private static final String[] IMPORT_HOST = {
      "W3.ORG", "XMLNS.COM/FOAF", "PURL.ORG/DC", "SKOS/CORE", "/2006/TIME", "SCHEMA.ORG", "ONTOLOGY/BIBO"};

  private static boolean isImportSpace(String sp) {
    java.util.regex.Matcher m = OBO_SPACE.matcher(sp);
    if (m.matches() && IMPORT_OBO.contains(m.group(1).toUpperCase(Locale.ROOT))) {
      return true;
    }
    String up = sp.toUpperCase(Locale.ROOT);
    for (String h : IMPORT_HOST) {
      if (up.contains(h)) {
        return true;
      }
    }
    return false;
  }

  /** Meta key recording the revision of the browse-root rule that produced a snapshot's root table. */
  public static final String META_ROOT_POLICY = "root_policy";

  /**
   * The revision of the browse-root rule. Revision 2 judges a label by its stored value alone: a label equal to the
   * fallback {@link #labelFromIri} gives counts as no label. Revision 1 asked whether a label had been asserted,
   * which two releases with one content identity can answer differently.
   */
  public static final String ROOT_POLICY = "2";

  /**
   * Whether a stored preferred label carries a name: it is present and is not the fallback {@link #labelFromIri}
   * would give. A label asserted equal to that fallback is indistinguishable from the fallback in the stored content,
   * so the browse-root rule treats both alike, and roots follow from content identity alone.
   */
  public static boolean carriesName(String iri, @Nullable String prefLabel) {
    return prefLabel != null && !prefLabel.isEmpty() && !prefLabel.equals(labelFromIri(iri));
  }

  /**
   * Removes dead-end import references from the root set. A parentless class is not a real browse
   * root when it carries no name ({@link #carriesName}), lives in a foreign ID-space (one the ontology merely
   * references, not its own), and leads to no content: no descendant carries a name or lives in an own ID-space. Such a class is an unresolved-{@code owl:imports}
   * dangling reference: the ontology names it in an axiom but its defining ontology was not loaded,
   * so it arrives unlabeled and parentless and only looks like a root. BioPortal resolves the import
   * and roots it elsewhere; we drop it from the tree's entry points. The labeled-descendant guard
   * means a root that leads to real content is always kept, so no reachable class is ever hidden.
   * Leaves the concept and its edges intact (still resolvable by direct lookup); only the {@code
   * root} table changes. Idempotent, and indifferent to whether {@link #fillMissingLabelsFromIri} has run: the
   * decision reads only content identity covers, so two snapshots with one identity get one root set. Records
   * {@link #ROOT_POLICY} in {@code meta}. Returns the number of roots pruned.
   */
  public @Nullable int pruneDeadEndImportRoots(String acronym) throws SQLException {
    java.util.Set<String> own = ownIdspaces(acronym);
    List<Long> unlabeledForeign = new ArrayList<>();
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT ci.id, ci.iri, ci.pref_label FROM root r JOIN concept ci ON ci.id = r.concept_id")) {
      while (rs.next()) {
        if (!carriesName(rs.getString(2), rs.getString(3)) && !own.contains(idspace(rs.getString(2)))) {
          unlabeledForeign.add(rs.getLong(1));
        }
      }
    }
    setMeta(META_ROOT_POLICY, ROOT_POLICY);
    List<Long> victims = new ArrayList<>();
    try (PreparedStatement descendants = connection().prepareStatement(
             "SELECT d.iri, d.pref_label FROM closure cl JOIN concept d ON d.id = cl.descendant_id "
                 + "WHERE cl.ancestor_id = ?")) {
      for (long id : unlabeledForeign) {
        descendants.setLong(1, id);
        boolean leadsToContent = false;
        try (ResultSet rs = descendants.executeQuery()) {
          while (!leadsToContent && rs.next()) {
            leadsToContent = carriesName(rs.getString(1), rs.getString(2)) || own.contains(idspace(rs.getString(1)));
          }
        }
        if (!leadsToContent) {
          victims.add(id); // no named descendant — a dead-end dangling reference
        }
      }
    }
    if (victims.isEmpty()) {
      return 0;
    }
    // Never prune an ontology to zero roots. A label-less but structured ontology (no rdfs:label
    // anywhere, so every root is unlabeled with no labeled descendant) would otherwise lose its
    // entire tree entry set and become unbrowsable; an unlabeled tree still beats none.
    int totalRoots;
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM root")) {
      rs.next();
      totalRoots = rs.getInt(1);
    }
    if (victims.size() >= totalRoots) {
      return 0;
    }
    try (PreparedStatement del = connection().prepareStatement("DELETE FROM root WHERE concept_id = ?")) {
      for (long id : victims) {
        del.setLong(1, id);
        del.addBatch();
      }
      del.executeBatch();
    }
    return victims.size();
  }

  /**
   * The fallback display label for a class that carries no {@code rdfs:label}/{@code skos:prefLabel}:
   * its last nonempty hash-delimited part, or slash-delimited part when there is no hash, verbatim.
   * Trailing separators are ignored, as in BioPortal's Utils::Triples.last_iri_fragment. This matches
   * what BioPortal serves for such classes exactly — e.g. {@code …#Alcoholic_Hallucinosis} →
   * {@code "Alcoholic_Hallucinosis"} (underscores kept, no CamelCase split, no decoding) — so a term
   * chosen here matches one BioPortal filled, and label-less ontologies stay consistent whether served
   * locally or from BioPortal. Returns null only when there is no nonempty part.
   */
  public static @Nullable String labelFromIri(@Nullable String iri) {
    if (iri == null) {
      return null;
    }
    // String.split drops trailing empty parts, matching Ruby's split used by BioPortal. In
    // particular, a namespace IRI ending in '#' falls back to the entire preceding URI, whereas
    // one ending in '/' falls back to its last path part. Never decode or rewrite the identifier.
    String[] parts = iri.split(iri.contains("#") ? "#" : "/");
    return parts.length == 0 || parts[parts.length - 1].isEmpty() ? null : parts[parts.length - 1];
  }

  /**
   * Gives every unlabeled concept a fallback label from its IRI fragment ({@link #labelFromIri}), so
   * label-less ontologies (no {@code rdfs:label}/{@code skos:prefLabel} anywhere — their name lives in
   * the IRI) are searchable and browsable locally instead of returning empty, matching BioPortal.
   * Run after {@link #pruneDeadEndImportRoots}: the prune keys on the genuinely-unlabeled state, and
   * this only writes {@code pref_label}, never the {@code root} table, so it does not resurrect pruned
   * roots. Idempotent. Returns the number of concepts labeled.
   */
  public int fillMissingLabelsFromIri() throws SQLException {
    List<long[]> ids = new ArrayList<>();
    List<String> labels = new ArrayList<>();
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery(
             "SELECT id, iri FROM concept WHERE pref_label IS NULL OR pref_label = ''")) {
      while (rs.next()) {
        String label = labelFromIri(rs.getString(2));
        if (label != null) {
          ids.add(new long[]{rs.getLong(1)});
          labels.add(label);
        }
      }
    }
    if (ids.isEmpty()) {
      return 0;
    }
    try (PreparedStatement up = connection().prepareStatement("UPDATE concept SET pref_label = ? WHERE id = ?")) {
      for (int i = 0; i < ids.size(); i++) {
        up.setString(1, labels.get(i));
        up.setLong(2, ids.get(i)[0]);
        up.addBatch();
      }
      up.executeBatch();
    }
    return ids.size();
  }

  /* --------------------------------------------------------------------------------------------
   * Reads — the terminology-server operations, each an indexed lookup, no traversal.
   * ------------------------------------------------------------------------------------------ */

  /** validate-code: whether the snapshot contains the concept. */
  public boolean contains(String iri) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("SELECT 1 FROM concept WHERE iri = ?")) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /** lookup: the concept's preferred label, if present. */
  public Optional<String> prefLabel(String iri) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("SELECT pref_label FROM concept WHERE iri = ?")) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
      }
    }
  }

  /** Direct children (subclasses) of a concept, leaving out a genus edge another parent implies. */
  public List<String> children(String parentIri) throws SQLException {
    return queryIris("""
        SELECT c.iri FROM edge e
        JOIN concept c ON c.id = e.child_id
        JOIN concept p ON p.id = e.parent_id
        WHERE p.iri = ? AND """ + DIRECT_EDGE + " ORDER BY c.iri", parentIri);
  }

  /**
   * Direct children of a concept, by label, at most {@code limit} of them.
   *
   * Ordering and limiting together, rather than a caller taking the first n of {@link #children} and
   * sorting those: children come back by IRI, so taking the first n of that and then sorting them
   * for display yields an arbitrary subset presented as an alphabetical list. The same edges as
   * {@link #children}, so a genus edge another parent implies is left out here too.
   *
   * Case-insensitively, because the order is read by a person. SQLite's default collation compares
   * bytes, which puts every capitalised label before every lowercase one: DOID's "disease" listed
   * "Y-linked monogenic disease" above "abducens nerve palsy", and a reader looking for a term among
   * 194 children of which 50 are shown reasonably concluded it was absent. The label is still the
   * tiebreak after the case-folded comparison, so two labels differing only in case keep a stable
   * order rather than depending on which row the query reached first.
   */
  public List<LabelledConcept> childrenByLabel(String parentIri, int offset, int limit)
      throws SQLException {
    List<LabelledConcept> out = new ArrayList<>();
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT c.iri, c.pref_label FROM edge e
        JOIN concept c ON c.id = e.child_id
        JOIN concept p ON p.id = e.parent_id
        WHERE p.iri = ? AND """ + DIRECT_EDGE
        + " ORDER BY c.pref_label COLLATE NOCASE, c.pref_label, c.iri LIMIT ? OFFSET ?")) {
      ps.setString(1, parentIri);
      ps.setInt(2, limit);
      ps.setInt(3, offset);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new LabelledConcept(rs.getString(1), rs.getString(2)));
        }
      }
    }
    return out;
  }

  /** A concept's IRI with the label the snapshot records for it, which may be absent. */
  public record LabelledConcept(String iri, String prefLabel) {
  }

  /** How many direct children a concept has, without reading them: the edges {@link #children} reads. */
  public int childCount(String parentIri) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT COUNT(*) FROM edge e
        JOIN concept p ON p.id = e.parent_id
        WHERE p.iri = ? AND """ + DIRECT_EDGE)) {
      ps.setString(1, parentIri);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  /** Direct parents of a concept, leaving out a genus edge another parent implies. */
  public List<String> parents(String childIri) throws SQLException {
    return queryIris("""
        SELECT p.iri FROM edge e
        JOIN concept c ON c.id = e.child_id
        JOIN concept p ON p.id = e.parent_id
        WHERE c.iri = ? AND """ + DIRECT_EDGE + " ORDER BY p.iri", childIri);
  }

  /** All descendants of a concept (value-set expansion). */
  public List<String> descendants(String ancestorIri) throws SQLException {
    return queryIris("""
        SELECT d.iri FROM closure cl
        JOIN concept a ON a.id = cl.ancestor_id
        JOIN concept d ON d.id = cl.descendant_id
        WHERE a.iri = ? ORDER BY d.iri""", ancestorIri);
  }

  /**
   * How many descendants a concept has, counted in the closure rather than materialized.
   *
   * A branch constraint offers a class's subtypes, so this is the size of what constraining to it
   * would capture — the number a picker shows beside a branch. Counting in SQL matters because the
   * caller asks it once per row of a result page: {@link #descendants} would build and discard a
   * list of IRIs, which for an upper-level class is tens of thousands of strings per row.
   */
  public int descendantCount(String ancestorIri) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT COUNT(*) FROM closure cl
        JOIN concept a ON a.id = cl.ancestor_id
        WHERE a.iri = ?""")) {
      ps.setString(1, ancestorIri);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  /**
   * The descendant count of every concept that has one, in a single pass.
   *
   * {@link #descendantCount} answers for one concept, which is what a page of results needs. Building
   * an index needs the answer for all of them, and asking one at a time over a snapshot the size of
   * NCBITaxon is millions of statements against a table that can produce the whole answer with one
   * GROUP BY. Concepts with no descendants are absent rather than present with zero.
   */
  public Map<String, Integer> descendantCounts() throws SQLException {
    Map<String, Integer> out = new HashMap<>();
    try (Statement st = connection().createStatement();
         ResultSet rs = st.executeQuery("""
             SELECT a.iri, COUNT(*) FROM closure cl
             JOIN concept a ON a.id = cl.ancestor_id
             GROUP BY a.iri""")) {
      while (rs.next()) {
        out.put(rs.getString(1), rs.getInt(2));
      }
    }
    return out;
  }

  /**
   * The captured labels of one concept that match {@code query}, with the property and language each
   * was recorded under.
   *
   * {@link #searchByLabel} matches a concept through any captured name — a label in any language, a
   * synonym — so a hit's served {@code pref_label} often has no visible relation to what was typed.
   * This answers what did match, which is what lets a result say so rather than looking like a
   * defect. A label matches by the rule that search applies outside type-ahead, so a query of several
   * words matches a label holding each of them anywhere. Empty when {@code query} is null or empty,
   * when no captured label matches, or when the snapshot carries no label table.
   */
  public List<LabelEntry> matchingLabels(String conceptIri, String query) throws SQLException {
    if (query == null || query.isEmpty() || !hasLabelTable()) {
      return List.of();
    }
    List<Object> params = new ArrayList<>();
    params.add(conceptIri);
    String sql = """
        SELECT l.property, l.lang, l.value FROM label l
        JOIN concept c ON c.id = l.concept_id
        WHERE c.iri = ? AND
        """ + allLike("l.value", searchWords(query), "%" + escapeLike(query) + "%", params)
        + "\nORDER BY LENGTH(l.value), l.value";
    List<LabelEntry> out = new ArrayList<>();
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      for (int i = 0; i < params.size(); i++) {
        ps.setObject(i + 1, params.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new LabelEntry(rs.getString(1), rs.getString(2), rs.getString(3)));
        }
      }
    }
    return out;
  }

  /** All ancestors of a concept. */
  public List<String> ancestors(String descendantIri) throws SQLException {
    return queryIris("""
        SELECT a.iri FROM closure cl
        JOIN concept a ON a.id = cl.ancestor_id
        JOIN concept d ON d.id = cl.descendant_id
        WHERE d.iri = ? ORDER BY a.iri""", descendantIri);
  }

  /** subsumes: whether {@code ancestorIri} is a (transitive) ancestor of {@code descendantIri}. */
  public boolean subsumes(String ancestorIri, String descendantIri) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT 1 FROM closure cl
        JOIN concept a ON a.id = cl.ancestor_id
        JOIN concept d ON d.id = cl.descendant_id
        WHERE a.iri = ? AND d.iri = ? LIMIT 1""")) {
      ps.setString(1, ancestorIri);
      ps.setString(2, descendantIri);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /** Root concepts (top of the hierarchy). */
  public List<String> roots() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT c.iri FROM root r JOIN concept c ON c.id = r.concept_id ORDER BY c.iri""")) {
      List<String> out = new ArrayList<>();
      while (rs.next()) {
        out.add(rs.getString(1));
      }
      return out;
    }
  }

  /** The number of roots, without materializing the list — a cheap emptiness/size check. */
  public int rootCount() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM root")) {
      rs.next();
      return rs.getInt(1);
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Detail reads — return concept rows (iri + label + obsolete + hasChildren) in one query, so
   * callers can build richer objects without a per-row follow-up.
   * ------------------------------------------------------------------------------------------ */

  /** The concept, if present, with its label and hasChildren flag. */
  public Optional<Concept> get(@Nullable String iri) throws SQLException {
    List<Concept> rows = queryConcepts("""
        SELECT c.iri, c.pref_label, c.obsolete,
               EXISTS(SELECT 1 FROM edge e WHERE e.parent_id = c.id) AS has_children
        FROM concept c WHERE c.iri = ?""", iri);
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }

  /** Cross-version identity metadata for one concept (obsolete flag + replacement IRI), if present. */
  public Optional<ConceptMeta> conceptMeta(String iri) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT iri, obsolete, replaced_by FROM concept WHERE iri = ?")) {
      ps.setString(1, iri);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? Optional.of(new ConceptMeta(rs.getString(1), rs.getInt(2) != 0, rs.getString(3)))
            : Optional.empty();
      }
    }
  }

  /** Direct children as concept rows. */
  public List<Concept> childrenDetailed(@Nullable String parentIri) throws SQLException {
    return queryConcepts("""
        SELECT c.iri, c.pref_label, c.obsolete,
               EXISTS(SELECT 1 FROM edge e2 WHERE e2.parent_id = c.id) AS has_children
        FROM edge e JOIN concept c ON c.id = e.child_id
        JOIN concept p ON p.id = e.parent_id
        WHERE p.iri = ? ORDER BY c.iri""", parentIri);
  }

  /** Direct parents as concept rows. */
  public List<Concept> parentsDetailed(@Nullable String childIri) throws SQLException {
    return queryConcepts("""
        SELECT p.iri, p.pref_label, p.obsolete,
               EXISTS(SELECT 1 FROM edge e2 WHERE e2.parent_id = p.id) AS has_children
        FROM edge e JOIN concept c ON c.id = e.child_id
        JOIN concept p ON p.id = e.parent_id
        WHERE c.iri = ? ORDER BY p.iri""", childIri);
  }

  /** All descendants as concept rows. */
  public List<Concept> descendantsDetailed(@Nullable String ancestorIri) throws SQLException {
    return queryConcepts("""
        SELECT d.iri, d.pref_label, d.obsolete,
               EXISTS(SELECT 1 FROM edge e2 WHERE e2.parent_id = d.id) AS has_children
        FROM closure cl JOIN concept a ON a.id = cl.ancestor_id
        JOIN concept d ON d.id = cl.descendant_id
        WHERE a.iri = ? ORDER BY d.iri""", ancestorIri);
  }

  /** Root concepts as concept rows. */
  public List<Concept> rootsDetailed() throws SQLException {
    return queryConcepts("""
        SELECT c.iri, c.pref_label, c.obsolete,
               EXISTS(SELECT 1 FROM edge e2 WHERE e2.parent_id = c.id) AS has_children
        FROM root r JOIN concept c ON c.id = r.concept_id ORDER BY c.iri""", null);
  }

  /** Every concept as a row, ordered by IRI — for whole-ontology enumeration. */
  public List<Concept> allConceptsDetailed() throws SQLException {
    return allConceptsDetailed(true);
  }

  /**
   * Every concept as a row, ordered by IRI, leaving out obsolete concepts unless {@code includeInactive}.
   * This is the whole-ontology operand of a value constraint, which admits an inactive term only when
   * the constraint says it does.
   */
  public List<Concept> allConceptsDetailed(boolean includeInactive) throws SQLException {
    return queryConcepts("""
        SELECT c.iri, c.pref_label, c.obsolete,
               EXISTS(SELECT 1 FROM edge e2 WHERE e2.parent_id = c.id) AS has_children
        FROM concept c""" + (includeInactive ? "" : " WHERE c.obsolete = 0") + " ORDER BY c.iri", null);
  }

  /**
   * Whether any concept is obsolete.
   *
   * A served snapshot is never written, so its answer is kept. The question costs a scan of every
   * concept when the answer is no, and the search path asks it of large ontologies.
   */
  public boolean hasObsoleteConcepts() throws SQLException {
    Boolean cached = obsoletePresent;
    if (cached != null) {
      return cached;
    }
    boolean present;
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT EXISTS(SELECT 1 FROM concept WHERE obsolete <> 0)")) {
      present = rs.next() && rs.getInt(1) != 0;
    }
    if (reads != null) {
      obsoletePresent = present;
    }
    return present;
  }

  /**
   * Whether a concept is a leaf: it has no child over the direct edges {@link #children} reads.
   *
   * A branch's {@code descendant-leaf} operator admits only leaves, and the search and the membership
   * check both decide it with these edges, so they cannot disagree about a term whose only child edge
   * is a genus edge another parent implies.
   */
  public boolean isLeaf(String iri) throws SQLException {
    return childCount(iri) == 0;
  }

  /* --------------------------------------------------------------------------------------------
   * Label search — the primitive behind the picker's class search and type-ahead autocomplete.
   *
   * This is a case-insensitive match of the query's words against a concept's names. It deliberately
   * does NOT reproduce BioPortal's Solr behaviour (stemming, synonym expansion, edge n-grams, scoring
   * over definitions): a word match will both miss some Solr hits and over-match others. The equivalence
   * harness measures that divergence rather than assuming it away.
   * ------------------------------------------------------------------------------------------ */

  /**
   * Concepts whose identifier, preferred label, or captured name matches {@code query}. When
   * {@code prefixOnly} is true the name must start with the query (type-ahead style); otherwise the
   * query may occur anywhere in it. Matching is case-insensitive (SQLite {@code LIKE} folds ASCII
   * case). Outside type-ahead, a query of several words matches a name holding each word anywhere.
   * Exact identifiers lead, then live concepts, then obsolete ones. Within each group rank by
   * preferred label equal to the query,
   * captured name equal to the query, preferred label holding every query word as a whole word,
   * preferred label starting with the query, preferred label holding every word at the start of a
   * word, preferred label holding them anywhere, and last a concept matched non-exactly only
   * through another captured name. Break ties by shortest label,
   * label, and IRI. The result is capped at {@code limit} ({@code <= 0} means no cap).
   */
  public List<Concept> searchByLabel(String query, boolean prefixOnly, int limit) throws SQLException {
    return labelSearch(null, query, prefixOnly, limit, 0);
  }

  /**
   * As {@link #searchByLabel(String, boolean, int)}, leaving out obsolete concepts unless
   * {@code includeInactive}. Admitted obsolete concepts still rank after every live one.
   */
  public List<Concept> searchByLabel(String query, boolean prefixOnly, int limit, boolean includeInactive)
      throws SQLException {
    return labelSearch(null, query, prefixOnly, limit == 0 ? -1 : limit, 0, 0, BranchOperator.DESCENDANT_OF,
        includeInactive).classes();
  }

  /** Matching branches only; apply child eligibility before the bounded result window. */
  public List<Concept> searchBranchesByLabel(String query, boolean prefixOnly, int limit) throws SQLException {
    return labelSearch(null, query, prefixOnly, 0, limit == 0 ? -1 : limit, 0).branches();
  }

  /**
   * Matching concepts in rank order, and the IRIs among them whose preferred label or another captured
   * name equals the query. A caller that merges several releases or shows another language ranks the
   * label it shows with {@link #labelRank}, which cannot see an exact match on a name left unshown.
   */
  public record LabelMatches(List<Concept> classes, List<Concept> branches, Set<String> exactNames) {}

  /** One type's window of the ranked matches, with their exact names. */
  public LabelMatches searchLabels(String query, boolean branches, int limit) throws SQLException {
    if (limit <= 0) throw new IllegalArgumentException("The limit must be positive");
    return labelSearch(null, query, false, branches ? 0 : limit, branches ? limit : 0, 0);
  }

  /** Take independent windows from the same ranked snapshot, including branches after the class cutoff. */
  public LabelMatches searchClassAndBranchLabels(String query, int classLimit, int branchLimit) throws SQLException {
    if (classLimit <= 0 || branchLimit <= 0) throw new IllegalArgumentException("Both limits must be positive");
    return labelSearch(null, query, false, classLimit, branchLimit, 0);
  }

  /** As {@link #searchByLabel}, but restricted to the strict descendants of {@code rootIri}; the
   * branch root itself is excluded, matching BioPortal's branch semantics. Obsolete descendants are
   * included. This is the {@code descendant-of} reading of a branch, with inactive terms admitted; a
   * value constraint states its own reading, which {@link #searchBranchByLabel} applies. */
  public List<Concept> searchByLabelUnderRoot(@Nullable String rootIri, String query, boolean prefixOnly, int limit)
      throws SQLException {
    return labelSearch(rootIri, query, prefixOnly, limit, 0);
  }

  /**
   * As {@link #searchByLabelUnderRoot}, but no more than {@code maxDepth} levels below the root, or at
   * any depth where it is 0 or less.
   *
   * A branch constraint carries the depth its author chose, and the membership check honours it: a
   * term is in a depth-1 branch only when the root is one of its parents. A search that offered the
   * whole subtree offered terms the check then refused. The levels are counted over the same direct
   * edges {@link #parents} reads, so the two agree on what a level is.
   */
  public List<Concept> searchByLabelUnderRoot(@Nullable String rootIri, String query, boolean prefixOnly, int limit,
                                              int maxDepth) throws SQLException {
    return labelSearch(rootIri, query, prefixOnly, limit, maxDepth);
  }

  /**
   * Concepts a branch admits whose identifier or names match {@code query}, ranked as
   * {@link #searchByLabel} ranks them. An empty query enumerates the branch.
   *
   * <ul>
   *   <li>{@link BranchOperator#IS_A} admits {@code rootIri} itself and the terms below it;</li>
   *   <li>{@link BranchOperator#DESCENDANT_OF} admits the terms below it, never the root, even when a
   *       cycle leads back to it;</li>
   *   <li>{@link BranchOperator#DESCENDANT_LEAF} admits the terms below it that {@link #isLeaf} calls
   *       leaves.</li>
   * </ul>
   *
   * A positive {@code maxDepth} admits terms at most that many direct edges below the root; zero or less
   * admits every depth. The root counts as depth 0, so {@code is-a} at depth 1 is the root and its
   * children. Obsolete concepts are left out unless {@code includeInactive}, the root included.
   */
  public List<Concept> searchBranchByLabel(String rootIri, String query, boolean prefixOnly, int limit, int maxDepth,
                                           BranchOperator operator, boolean includeInactive) throws SQLException {
    return labelSearch(rootIri, query, prefixOnly, limit == 0 ? -1 : limit, 0, maxDepth, operator, includeInactive)
        .classes();
  }

  /**
   * Every concept a branch admits, ordered by IRI: {@link #searchBranchByLabel} with no query, for a
   * caller that enumerates the branch rather than ranking it.
   */
  public List<Concept> branchMembers(String rootIri, int maxDepth, BranchOperator operator, boolean includeInactive)
      throws SQLException {
    List<Concept> members = new ArrayList<>(searchBranchByLabel(rootIri, "", false, 0, maxDepth, operator,
        includeInactive));
    members.sort(java.util.Comparator.comparing(Concept::iri));
    return members;
  }

  private List<Concept> labelSearch(@Nullable String rootIri, String query, boolean prefixOnly, int limit, int maxDepth)
      throws SQLException {
    return labelSearch(rootIri, query, prefixOnly, limit == 0 ? -1 : limit, 0, maxDepth).classes();
  }

  // The reading every caller had before a branch stated its operator: the strict descendants, with
  // obsolete concepts admitted and ranked last.
  private LabelMatches labelSearch(@Nullable String rootIri, String query, boolean prefixOnly,
                                   int classLimit, int branchLimit, int maxDepth) throws SQLException {
    return labelSearch(rootIri, query, prefixOnly, classLimit, branchLimit, maxDepth, BranchOperator.DESCENDANT_OF,
        true);
  }

  // Internally a zero window omits that type. A negative limit retains the uncapped single-type API.
  private LabelMatches labelSearch(@Nullable String rootIri, String asked, boolean prefixOnly,
                                   int classLimit, int branchLimit, int maxDepth, BranchOperator operator,
                                   boolean includeInactive) throws SQLException {
    String query = asked == null ? null : TermIdentifiers.inOneRelease(asked);
    boolean branchesOnly = classLimit == 0;
    String escaped = escapeLike(query == null ? "" : query);
    // A search finds a name holding every word of the query, as BioPortal does: "breast carcinoma" finds
    // "Breast Ductal Carcinoma". Type-ahead keeps the query whole, since its last word is still being typed.
    List<String> words = prefixOnly || query == null ? List.of() : searchWords(query);
    boolean byWords = words.size() > 1;
    List<Object> params = new ArrayList<>();
    String pattern = prefixOnly ? escaped + "%" : "%" + escaped + "%";
    // A non-empty query also matches any captured name — a label in any language, or a synonym — so a
    // French term or an exact synonym finds the concept, not only its served pref_label. An empty query
    // is a browse: pref_label already matches every concept, so the label join is skipped (and its per-row
    // cost avoided).
    boolean searchNames = query != null && !query.isEmpty() && hasLabelTable();
    boolean searchNotations = query != null && !query.isBlank() && hasTable("notation");
    // Even a query too short for a trigram can reuse a verified name profile.
    // Rooted queries are already bounded and keep the ordinary predicates.
    String schema = rootIri == null && searchNames ? labelIndexSchema(false) : null;
    if (schema != null && preferredOnly(schema)) searchNames = false;
    boolean bounded = rootIri != null && maxDepth > 0;
    StringBuilder sql = new StringBuilder();
    if (bounded) {
      // Level by level down the direct edges. UNION stops a node reached twice at one level from being
      // walked twice, and the bound stops a cycle.
      sql.append("WITH RECURSIVE down(id, depth) AS (\n" +
                 "    SELECT e.child_id, 1 FROM edge e JOIN concept r ON r.id = e.parent_id\n" +
                 "    WHERE r.iri = ? AND ").append(DIRECT_EDGE).append("\n" +
                 "  UNION\n" +
                 "    SELECT e.child_id, d.depth + 1 FROM down d JOIN edge e ON e.parent_id = d.id\n" +
                 "    WHERE d.depth < ? AND ").append(DIRECT_EDGE).append(")\n");
      params.add(rootIri);
      params.add(maxDepth);
    }
    sql.append(
        "SELECT c.iri, c.pref_label, c.obsolete,\n" +
        "       EXISTS(SELECT 1 FROM edge e2 WHERE e2.parent_id = c.id) AS has_children,\n" +
        "       ").append(matchRank(query, prefixOnly, words, searchNames, pattern, params)).append(" AS match_rank\n" +
        "FROM concept c\n");
    // COALESCE the label to '' so a concept with no label is not silently dropped: NULL LIKE '%'
    // is NULL (not true), which would otherwise exclude every unlabeled concept from a browse
    // (empty query). Some ontologies carry a correct hierarchy but no rdfs:label/skos:prefLabel
    // (e.g. GALEN, whose labels live only in the IRI). An empty query then matches them ('' LIKE
    // '%'), while a real search term still cannot match a label-less concept ('' LIKE '%term%' is
    // false) — so browse enumerates the subtree while prefix search stays label-driven.
    if (rootIri != null) {
      // The terms below the root, and the root itself only under is-a. The closure is non-reflexive,
      // but a broader/narrower cycle (which some SKOS vocabularies contain, e.g. HRAVS) can make a node
      // reach itself; the explicit c.iri <> root keeps the root out of the other two operators. The
      // root joins is-a as a member of the set rather than through an OR, so the set stays one lookup.
      sql.append(bounded
              ? "WHERE c.id IN (SELECT id FROM down"
              : "WHERE c.id IN (\n" +
                "        SELECT cl.descendant_id FROM closure cl\n" +
                "        JOIN concept a ON a.id = cl.ancestor_id WHERE a.iri = ?");
      if (!bounded) {
        params.add(rootIri);
      }
      if (operator.admitsBase()) {
        sql.append("\n        UNION SELECT base.id FROM concept base WHERE base.iri = ?)\n  AND ");
        params.add(rootIri);
      } else {
        sql.append(")\n  AND c.iri <> ?\n  AND ");
        params.add(rootIri);
      }
      if (operator == BranchOperator.DESCENDANT_LEAF) {
        // A leaf by the direct edges, as isLeaf decides it.
        sql.append("NOT EXISTS (SELECT 1 FROM edge e WHERE e.parent_id = c.id AND ").append(DIRECT_EDGE)
            .append(")\n  AND ");
      }
    } else {
      sql.append("WHERE ");
    }
    if (!includeInactive) {
      sql.append("c.obsolete = 0 AND ");
    }
    String grams = schema != null && query != null && query.indexOf(0) < 0 && ASCII_RUN.matcher(query).find()
        ? candidateTrigrams(query, commonIriPrefix()) : "";
    if (!grams.isEmpty()) {
      if (searchNotations) {
        sql.append("(c.id IN (SELECT rowid FROM ").append(schema)
            .append(".label_trigram WHERE label_trigram MATCH ?)")
            .append(" OR EXISTS(SELECT 1 FROM notation nt WHERE nt.concept_id = c.id AND nt.value = ? COLLATE NOCASE)) AND ");
        params.add(grams);
        params.add(query);
      } else {
        sql.append("c.id IN (SELECT rowid FROM ").append(schema)
            .append(".label_trigram WHERE label_trigram MATCH ?) AND ");
        params.add(grams);
      }
    }
    // The match, used identically in the rooted and unrooted forms.
    sql.append('(');
    if (query != null && !query.isBlank()) sql.append(identifierMatch(query, params, searchNotations)).append(" OR ");
    sql.append(allLike("COALESCE(c.pref_label, '')", words, pattern, params));
    if (searchNames) {
      sql.append(" OR EXISTS(SELECT 1 FROM label l WHERE l.concept_id = c.id AND ")
          .append(allLike("l.value", words, pattern, params)).append(')');
    }
    sql.append(")\n");
    if (branchesOnly) sql.append(" AND EXISTS(SELECT 1 FROM edge e2 WHERE e2.parent_id = c.id)\n");
    // Ranked by how the concept's identifier, preferred label, or captured names match. A concept
    // matched non-exactly only through another name comes last: shortest first alone put MESH's
    // Tylophora, matched through "Tylophora asthmatica", above "Asthma, Occupational", and the drug
    // "asthmalgine" above both. Browsing keeps live concepts first, then sorts by length.
    if (query != null && !query.isEmpty()) {
      sql.append("ORDER BY CASE WHEN ").append(identifierMatch(query, params, searchNotations))
          .append(" THEN 0 ELSE 1 END, c.obsolete, match_rank, length(c.pref_label), c.pref_label, c.iri");
    } else {
      sql.append("ORDER BY c.obsolete, length(c.pref_label), c.pref_label, c.iri");
    }
    // Only single-type scans can push their limit into SQL. In a combined scan an arbitrary
    // number of leaves may precede the last eligible branch. Stop the cursor once both windows fill.
    if (branchesOnly && branchLimit > 0) sql.append(" LIMIT ").append(branchLimit);
    if (branchLimit == 0 && classLimit > 0) sql.append(" LIMIT ").append(classLimit);
    try (PreparedStatement ps = connection().prepareStatement(sql.toString())) {
      for (int i = 0; i < params.size(); i++) {
        ps.setObject(i + 1, params.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        List<Concept> classes = new ArrayList<>();
        List<Concept> branches = new ArrayList<>();
        Set<String> exactNames = new HashSet<>();
        while (rs.next()) {
          boolean hasChildren = rs.getInt(4) != 0;
          boolean takeClass = classes.size() != classLimit;
          boolean takeBranch = hasChildren && branches.size() != branchLimit;
          if (!takeClass && !takeBranch) continue;
          var concept = new Concept(rs.getString(1), rs.getString(2), rs.getInt(3) != 0, hasChildren);
          if (takeClass) classes.add(concept);
          if (takeBranch) branches.add(concept);
          if (rs.getInt(5) <= RANK_EXACT_NAME) exactNames.add(concept.iri());
          if (classes.size() == classLimit && branches.size() == branchLimit) break;
        }
        return new LabelMatches(classes, branches, exactNames);
      }
    }
  }

  /** The rank of a preferred label equal to the query. */
  public static final int RANK_EXACT_LABEL = -1;
  /** The rank of a concept with another captured name equal to the query. */
  public static final int RANK_EXACT_NAME = 0;
  private static final int RANK_WHOLE_WORDS = 1;
  private static final int RANK_PREFIX = 2;
  private static final int RANK_WORD_STARTS = 3;
  private static final int RANK_WITHIN = 4;
  /** The rank of a concept whose preferred label does not hold the query. */
  private static final int RANK_OTHER_NAME = 5;

  /** The rank {@link #searchByLabel} orders by, as SQL. {@link #labelRank} ranks a label alone by the same rules. */
  private static String matchRank(@Nullable String query, boolean prefixOnly, List<String> words, boolean searchNames,
                                  String pattern, List<Object> params) {
    if (query == null || query.isEmpty()) return String.valueOf(RANK_OTHER_NAME);
    StringBuilder sql = new StringBuilder("CASE WHEN lower(c.pref_label) = lower(?) THEN ").append(RANK_EXACT_LABEL);
    params.add(query);
    if (searchNames) {
      sql.append("\n WHEN EXISTS(SELECT 1 FROM label exact_name WHERE exact_name.concept_id=c.id"
          + " AND lower(exact_name.value)=lower(?)) THEN ").append(RANK_EXACT_NAME);
      params.add(query);
    }
    if (!prefixOnly && query.matches("[A-Za-z0-9]{1,3}")) {
      params.add(query.toLowerCase(Locale.ROOT));
      return sql.append("\n ELSE cedar_short_rank(c.pref_label, ?) END").toString();
    }
    List<String> rankWords = words.isEmpty() ? searchWords(query) : words;
    if (!rankWords.isEmpty()) {
      sql.append("\n WHEN ").append(rankWords(rankWords, true, params)).append(" THEN ").append(RANK_WHOLE_WORDS);
    }
    sql.append("\n WHEN c.pref_label LIKE ? ESCAPE '\\' THEN ").append(RANK_PREFIX);
    params.add(escapeLike(query) + "%");
    if (!rankWords.isEmpty()) {
      sql.append("\n WHEN ").append(rankWords(rankWords, false, params)).append(" THEN ").append(RANK_WORD_STARTS);
    }
    return sql.append("\n WHEN ").append(allLike("c.pref_label", words, pattern, params)).append(" THEN ").append(RANK_WITHIN)
        .append(" ELSE ").append(RANK_OTHER_NAME).append(" END").toString();
  }

  /**
   * How well one label answers a query, lower being better, by the rules {@link #searchByLabel} ranks a
   * preferred label with. It never returns {@link #RANK_EXACT_NAME}, which belongs to a name other than
   * the label given. Case folds beyond ASCII here, which SQLite's {@code lower} does not do.
   */
  public static int labelRank(@Nullable String label, String query) {
    if (label == null || query.isEmpty()) return RANK_OTHER_NAME;
    String name = label.toLowerCase(Locale.ROOT);
    String needle = query.toLowerCase(Locale.ROOT);
    if (name.equals(needle)) return RANK_EXACT_LABEL;
    List<String> words = searchWords(needle);
    StringBuilder padded = new StringBuilder(name.length() + 2).append(' ');
    for (int i = 0; i < name.length(); i++) {
      padded.append(wordBoundary(name.charAt(i)) ? ' ' : name.charAt(i));
    }
    String form = padded.append(' ').toString();
    if (!words.isEmpty() && words.stream().allMatch(word -> form.contains(" " + word + " "))) return RANK_WHOLE_WORDS;
    if (name.startsWith(needle)) return RANK_PREFIX;
    if (!words.isEmpty() && words.stream().allMatch(word -> form.contains(" " + word))) return RANK_WORD_STARTS;
    return holds(name, needle, words) ? RANK_WITHIN : RANK_OTHER_NAME;
  }

  /**
   * Whether a label answers a query by the rule {@link #searchByLabel} matches a name with outside
   * type-ahead: it holds every word of a query of several words, or else the query as typed. Case folds
   * beyond ASCII here, which SQLite's {@code LIKE} does not do.
   */
  public static boolean labelHolds(@Nullable String label, String query) {
    if (label == null) return false;
    String needle = query.toLowerCase(Locale.ROOT);
    return holds(label.toLowerCase(Locale.ROOT), needle, searchWords(needle));
  }

  private static boolean holds(String name, String needle, List<String> words) {
    return words.size() > 1 ? words.stream().allMatch(name::contains) : name.contains(needle);
  }

  /** Exact raw IRI, boundary-delimited local identifier (CURIEs use the OBO underscore form), or declared notation. */
  private static String identifierMatch(String query, List<Object> params, boolean searchNotations) {
    params.add(query);
    String local = query.matches("[A-Za-z][A-Za-z0-9]*:[^/\\s]+") ? query.replace(':', '_') : query;
    params.add("%/" + escapeLike(local));
    params.add("%#" + escapeLike(local));
    if (!searchNotations) {
      return "(c.iri = ? OR c.iri LIKE ? ESCAPE '\\' OR c.iri LIKE ? ESCAPE '\\')";
    }
    params.add(query);
    return "(c.iri = ? OR c.iri LIKE ? ESCAPE '\\' OR c.iri LIKE ? ESCAPE '\\'"
        + " OR EXISTS(SELECT 1 FROM notation nt WHERE nt.concept_id = c.id AND nt.value = ? COLLATE NOCASE))";
  }

  /** Characters that separate the words of a name, besides white space. */
  private static final String WORD_SEPARATORS = ",-()/;:.'[]";

  // SQLite GLOB treats ] and - literally at the beginning and end of a character class.
  static final String WORD_END_GLOB = "[] " + WORD_SEPARATORS.replace("]", "").replace("-", "") + "-]";

  // A common short word can rank nearly every row. For literal ASCII tokens,
  // check the separators directly instead of running eleven replacements twice
  // per label. Longer expressions and wildcard characters keep the LIKE path.
  static String rankWords(List<String> words, boolean whole, List<Object> params) {
    if (words.size() == 1 && words.get(0).matches("[a-z0-9]{1,3}")) {
      params.add("*" + WORD_END_GLOB + words.get(0) + (whole ? WORD_END_GLOB : "") + "*");
      return "(' ' || lower(COALESCE(c.pref_label, '')) || ' ') GLOB ?";
    }
    return allLike(wordForm("c.pref_label"), words, "% ", whole ? " %" : "%", params);
  }

  /** Everything a freshly opened reading connection needs before it answers a query. */
  private static void prepareRead(Connection fresh) throws SQLException {
    registerShortRank(fresh);
    QueryTimeLimit.watch(fresh);
  }

  // A one-character query can rank nearly the entire snapshot. Classify all
  // remaining matches in one pass after identifier and exact-name precedence.
  static void registerShortRank(Connection db) throws SQLException {
    org.sqlite.Function.create(db, "cedar_short_rank", new org.sqlite.Function() {
      @Override
      protected void xFunc() throws SQLException {
        result(shortRank(value_text(0), value_text(1)));
      }
    }, 2, org.sqlite.Function.FLAG_DETERMINISTIC);
  }

  // Match SQLite LIKE's ASCII folding and the same literal separators as wordForm.
  // GLOB and LIKE stop at NUL, which itself is not the trailing space in a padded name.
  private static int shortRank(@Nullable String label, String word) {
    if (label == null || word.isEmpty()) return 5;
    int best = 5;
    boolean boundary = true;
    for (int start = 0; start + word.length() <= label.length(); start++) {
      char first = label.charAt(start);
      if (first == 0) break;
      if (matchesAscii(label, start, word)) {
        int end = start + word.length();
        if (boundary && (end == label.length() || wordBoundary(label.charAt(end)))) return 1;
        best = Math.min(best, start == 0 ? 2 : boundary ? 3 : 4);
      }
      boundary = wordBoundary(first);
    }
    return best;
  }

  private static boolean wordBoundary(char ch) {
    return ch == ' ' || WORD_SEPARATORS.indexOf(ch) >= 0;
  }

  private static boolean matchesAscii(String text, int start, String word) {
    for (int i = 0; i < word.length(); i++) {
      char ch = text.charAt(start + i);
      if (ch >= 'A' && ch <= 'Z') ch += 'a' - 'A';
      if (ch != word.charAt(i)) return false;
    }
    return true;
  }

  /**
   * The words of a query, split as {@link #wordForm} splits a name. A query of more than
   * {@link QueryLimits#MAX_MATCHED_WORDS} words has none, so it is matched as it was typed: a condition
   * for each word would nest deeper than SQLite allows.
   */
  static List<String> searchWords(String query) {
    List<String> out = new ArrayList<>();
    for (String w : query.toLowerCase(java.util.Locale.ROOT)
        .split("[\\s" + java.util.regex.Pattern.quote(WORD_SEPARATORS) + "]+")) {
      if (!w.isEmpty()) {
        out.add(w);
      }
    }
    return out.size() > QueryLimits.MAX_MATCHED_WORDS ? List.of() : out;
  }

  /**
   * A column as lower-case words between single spaces, with a space at each end, so {@code LIKE '% w %'}
   * holds exactly when {@code w} is a whole word of it. Other white space stays, which only costs a
   * multi-line label a whole-word match.
   */
  static String wordForm(String column) {
    String expr = "lower(COALESCE(" + column + ", ''))";
    for (char ch : WORD_SEPARATORS.toCharArray()) {
      expr = "replace(" + expr + ", '" + (ch == '\'' ? "''" : String.valueOf(ch)) + "', ' ')";
    }
    return "(' ' || " + expr + " || ' ')";
  }

  /** {@code column LIKE pattern}, or with several words, the column holding each of them. */
  private static String allLike(String column, List<String> words, String pattern, List<Object> params) {
    if (words.size() <= 1) {
      params.add(pattern);
      return column + " LIKE ? ESCAPE '\\'";
    }
    return allLike(column, words, "%", "%", params);
  }

  /** {@code column} holding every word, each between {@code before} and {@code after}. */
  private static String allLike(String column, List<String> words, String before, String after,
                                List<Object> params) {
    StringBuilder out = new StringBuilder("(");
    for (String w : new LinkedHashSet<>(words)) {
      if (out.length() > 1) {
        out.append(" AND ");
      }
      out.append(column).append(" LIKE ? ESCAPE '\\'");
      params.add(before + escapeLike(w) + after);
    }
    return out.append(')').toString();
  }

  /** Escapes the SQL {@code LIKE} metacharacters so a query is matched literally. */
  private static String escapeLike(String s) {
    return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  private List<Concept> queryConcepts(String sql, @Nullable String param) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      if (param != null) {
        ps.setString(1, param);
      }
      try (ResultSet rs = ps.executeQuery()) {
        List<Concept> out = new ArrayList<>();
        while (rs.next()) {
          out.add(new Concept(rs.getString(1), rs.getString(2), rs.getInt(3) != 0, rs.getInt(4) != 0));
        }
        return out;
      }
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Bulk reads — enumerate the whole snapshot (for validation and export).
   * ------------------------------------------------------------------------------------------ */

  /** Historical resolution base for fragment-only RDF subjects. Never open this as a file. */
  public java.util.Optional<String> uniqueFileDocumentIri() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT DISTINCT substr(iri,1,instr(iri,'#')-1) FROM concept
             WHERE iri GLOB 'file:/*#*' LIMIT 2""")) {
      if (!rs.next()) return java.util.Optional.empty();
      String base = rs.getString(1);
      return rs.next() ? java.util.Optional.empty() : java.util.Optional.of(base);
    }
  }

  /** Every concept IRI in the snapshot. */
  public List<String> allConceptIris() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT iri FROM concept")) {
      List<String> out = new ArrayList<>();
      while (rs.next()) {
        out.add(rs.getString(1));
      }
      return out;
    }
  }

  /** Every concept's cross-version identity metadata (IRI, obsolete flag, replacement IRI). */
  public List<ConceptMeta> allConceptMeta() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT iri, obsolete, replaced_by FROM concept")) {
      List<ConceptMeta> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new ConceptMeta(rs.getString(1), rs.getInt(2) != 0, rs.getString(3)));
      }
      return out;
    }
  }

  /** Keyset page for offline expansion. The cursor is the last exact IRI from this snapshot. */
  public List<ConceptState> conceptStatesAfter(@Nullable String cursor, int pageSize) throws SQLException {
    if (pageSize < 1 || pageSize > 1000) throw new IllegalArgumentException("Invalid page size");
    String where = cursor == null ? "" : " WHERE iri > ?";
    try (PreparedStatement query = connection().prepareStatement(
        "SELECT iri, pref_label, obsolete, replaced_by FROM concept" + where + " ORDER BY iri LIMIT ?")) {
      int index = 1;
      if (cursor != null) query.setString(index++, cursor);
      query.setInt(index, pageSize);
      try (ResultSet rs = query.executeQuery()) {
        List<ConceptState> out = new ArrayList<>();
        while (rs.next()) {
          out.add(new ConceptState(rs.getString(1), rs.getString(2), rs.getInt(3) != 0, rs.getString(4)));
        }
        return out;
      }
    }
  }

  /** Every concept's complete label-sensitive content state, for version comparison. */
  public List<ConceptState> allConceptStates() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("SELECT iri, pref_label, obsolete, replaced_by FROM concept")) {
      List<ConceptState> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new ConceptState(rs.getString(1), rs.getString(2), rs.getInt(3) != 0, rs.getString(4)));
      }
      return out;
    }
  }

  /**
   * The parent each concept's path runs through, for every concept that has one: the first of its
   * {@link #parents} by IRI.
   *
   * A path names one chain, and a concept with several parents has several. This is the step every
   * reader of one release takes, so a search row and the tree it opens draw the same chain. Taking
   * whichever edge a scan reached first made the choice depend on internal row ids: DOID's
   * "cardiovascular system disease" was filed directly under "disease" by a genus edge, rather than
   * under "disease of anatomical entity" where DOID asserts it.
   */
  public Map<String, String> pathParents() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT c.iri, MIN(p.iri) FROM edge e
             JOIN concept c ON c.id = e.child_id
             JOIN concept p ON p.id = e.parent_id
             WHERE """ + DIRECT_EDGE + " GROUP BY e.child_id")) {
      Map<String, String> out = new HashMap<>();
      while (rs.next()) {
        out.put(rs.getString(1), rs.getString(2));
      }
      return out;
    }
  }

  /** Every direct edge as a {@code [childIri, parentIri]} pair. */
  public List<String[]> allEdges() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT c.iri, p.iri FROM edge e
             JOIN concept c ON c.id = e.child_id
             JOIN concept p ON p.id = e.parent_id""")) {
      List<String[]> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new String[]{rs.getString(1), rs.getString(2)});
      }
      return out;
    }
  }

  /** Every direct edge as a {@code [childIri, parentIri, sourcePredicate]} triple. */
  public List<String[]> allEdgesWithPredicates() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT c.iri, p.iri, e.source_pred FROM edge e
             JOIN concept c ON c.id = e.child_id
             JOIN concept p ON p.id = e.parent_id""")) {
      List<String[]> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new String[]{rs.getString(1), rs.getString(2), rs.getString(3)});
      }
      return out;
    }
  }

  /** Every typed relation as a {@code [subjectIri, predicate, objectIri]} triple. */
  public List<String[]> allRelations() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT subj.iri, r.predicate, obj.iri FROM relation r
             JOIN concept subj ON subj.id = r.subject_id
             JOIN concept obj ON obj.id = r.object_id""")) {
      List<String[]> out = new ArrayList<>();
      while (rs.next()) {
        out.add(new String[]{rs.getString(1), rs.getString(2), rs.getString(3)});
      }
      return out;
    }
  }

  /** Every closure pair, encoded as {@code ancestorIri + '\t' + descendantIri}. */
  public java.util.Set<String> allClosurePairs() throws SQLException {
    try (Statement s = connection().createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT a.iri, d.iri FROM closure cl
             JOIN concept a ON a.id = cl.ancestor_id
             JOIN concept d ON d.id = cl.descendant_id""")) {
      java.util.Set<String> out = new java.util.HashSet<>();
      while (rs.next()) {
        out.add(rs.getString(1) + '\t' + rs.getString(2));
      }
      return out;
    }
  }

  private List<String> queryIris(String sql, String param) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        List<String> out = new ArrayList<>();
        while (rs.next()) {
          out.add(rs.getString(1));
        }
        return out;
      }
    }
  }

  /**
   * Closes the store. A store opened to serve refuses every later read with an
   * {@link IllegalStateException} rather than opening a connection nothing would close.
   */
  @Override
  public void close() throws SQLException {
    if (reads != null) {
      reads.close();
      return;
    }
    connection.close();
  }
}
