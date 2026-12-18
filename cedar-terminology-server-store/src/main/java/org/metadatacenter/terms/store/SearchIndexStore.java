package org.metadatacenter.terms.store;

import org.sqlite.SQLiteOpenMode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;

/**
 * One searchable index across every served snapshot, so a query need not open 1,215 SQLite files.
 *
 * A snapshot is a self-contained file, which is what makes a version reproducible and what makes a
 * search of the whole corpus impossible to serve by iteration: 13.9 million concepts and about 16
 * million captured names, spread over 8.2 GB, measured 2026-08-13. This is the one place they are
 * gathered.
 *
 * <p><b>It holds the current version of each ontology and no other.</b> That is not a shortcut. A
 * corpus-wide search cannot be pinned — there is no one version to pin it to, only a version per
 * ontology — so searching everything is searching what is current. A search that names its sources
 * can be pinned, and that path reads the snapshot itself rather than this index. The index records
 * the {@code version_id} it holds for each ontology, so a caller can say which version answered
 * and a rebuild can skip what has not moved.
 *
 * <p>Matching is FTS5 rather than the snapshot's {@code LIKE}: token prefixes instead of arbitrary
 * substrings, and diacritics folded, so {@code aquifere} finds {@code aquifère}. The two paths
 * therefore answer the same query slightly differently, which is a real inconsistency and belongs
 * with the search-ordering work rather than being papered over here.
 */
public class SearchIndexStore implements AutoCloseable {

  /**
   * A term as the index holds it, with the structural facts a result row needs.
   *
   * {@code parentLabel} is the immediate parent's name, and it is here because a label does not
   * always identify a class. IRAEO carries fifteen classes labelled "Disease", one under each body
   * system, so a corpus-wide result listing them by label alone is fifteen rows nobody can choose
   * between. The parent is what separates them. One step, not the whole chain: the chain needs a
   * walk per term and the step is a join.
   */
  public record IndexedTerm(
      String acronym,
      String iri,
      @Nullable String prefLabel,
      boolean obsolete,
      @Nullable String replacedBy,
      boolean hasChildren,
      int descendantCount,
      @Nullable String parentIri,
      @Nullable String parentLabel,
      @Nullable String definition,
      @Nullable String notation) {

    public IndexedTerm(String acronym, String iri, @Nullable String prefLabel, boolean obsolete, @Nullable String replacedBy,
                       boolean hasChildren, int descendantCount) {
      this(acronym, iri, prefLabel, obsolete, replacedBy, hasChildren, descendantCount, null, null, null, null);
    }

    public IndexedTerm(String acronym, String iri, @Nullable String prefLabel, boolean obsolete, @Nullable String replacedBy,
                       boolean hasChildren, int descendantCount, @Nullable String parentIri, @Nullable String parentLabel,
                       @Nullable String definition) {
      this(acronym, iri, prefLabel, obsolete, replacedBy, hasChildren, descendantCount, parentIri, parentLabel,
          definition, null);
    }
  }

  /** A searchable name of a term: its preferred label, a synonym, or a label in another language. */
  public record IndexedName(String property, @Nullable String lang, String value) {}

  /** An identifier match needs no label explanation. */
  public record IndexHit(IndexedTerm term, List<IndexedName> matched, boolean identifier) {
    public IndexHit(IndexedTerm term, List<IndexedName> matched) {
      this(term, matched, false);
    }
  }

  /**
   * Every name a page of terms carries, keyed by acronym and IRI.
   *
   * One query for the page rather than one per row: a term's synonyms are what say whether it is
   * the concept an author meant, and they are worth nothing if fetching them costs a round trip a
   * row. An IRI can belong to more than one ontology — OBO terms are imported widely — so the key
   * is the pair that addresses a term and not the IRI alone.
   */
  public Map<String, List<IndexedName>> namesOf(Collection<String> iris) throws SQLException {
    Map<String, List<IndexedName>> out = new HashMap<>();
    if (iris.isEmpty()) {
      return out;
    }
    List<String> distinct = List.copyOf(new LinkedHashSet<>(iris));
    String sql = "SELECT t.acronym, t.iri, n.property, n.lang, n.value FROM term t"
        + " JOIN name n ON n.term_id = t.term_id WHERE t.iri IN ("
        + String.join(",", Collections.nCopies(distinct.size(), "?")) + ")";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      for (int i = 0; i < distinct.size(); i++) {
        ps.setString(i + 1, distinct.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.computeIfAbsent(nameKey(rs.getString(1), rs.getString(2)), key -> new ArrayList<>())
              .add(new IndexedName(rs.getString(3), rs.getString(4), rs.getString(5)));
        }
      }
    }
    return out;
  }

  /**
   * The chain above a term, root first.
   *
   * Walked in SQLite rather than a query a step, since a deep vocabulary is thirty steps and each
   * would be a round trip. Bounded by depth rather than trusted to terminate: a broader/narrower
   * cycle, which some SKOS vocabularies carry, would otherwise recurse until the process died.
   */
  public List<IndexedTerm> ancestors(String acronym, String iri, int maxDepth) throws SQLException {
    // SQLite keeps the left side of a CROSS JOIN outermost. Look up the handful of ancestor
    // IRIs rather than scanning every term in the ontology once for each hit on the page.
    String sql = """
        WITH RECURSIVE up(iri, depth) AS (
          SELECT parent_iri, 1 FROM term WHERE acronym = ? AND iri = ? AND parent_iri IS NOT NULL
          UNION ALL
          SELECT t.parent_iri, up.depth + 1 FROM term t JOIN up ON t.iri = up.iri
            WHERE t.acronym = ? AND t.parent_iri IS NOT NULL AND up.depth < ?
        )
        SELECT t.acronym, t.iri, t.pref_label, t.obsolete, t.replaced_by, t.has_children,
               t.descendant_count, t.parent_iri, t.parent_label, t.definition, t.notation, up.depth
        FROM up CROSS JOIN term t ON t.iri = up.iri AND t.acronym = ?
        ORDER BY up.depth DESC""";
    List<IndexedTerm> chain = new ArrayList<>();
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, acronym);
      ps.setString(2, iri);
      ps.setString(3, acronym);
      ps.setInt(4, maxDepth);
      ps.setString(5, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          chain.add(readTerm(rs));
        }
      }
    }
    return chain;
  }

  public Optional<IndexedTerm> term(String acronym, String iri) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT acronym, iri, pref_label, obsolete, replaced_by, has_children, descendant_count,"
            + " parent_iri, parent_label, definition, notation FROM term WHERE acronym = ? AND iri = ?")) {
      ps.setString(1, acronym);
      ps.setString(2, iri);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(readTerm(rs)) : Optional.empty();
      }
    }
  }

  private static IndexedTerm readTerm(ResultSet rs) throws SQLException {
    return new IndexedTerm(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4) != 0,
        rs.getString(5), rs.getInt(6) != 0, rs.getInt(7), rs.getString(8), rs.getString(9),
        rs.getString(10), rs.getString(11));
  }

  /** Whether a table already has a column, so a migration runs once rather than failing twice. */
  private static boolean hasColumn(Statement st, String table, String column) throws SQLException {
    try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equals(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  /** The pair that addresses a term, as one string, for keying a lookup. */
  public static String nameKey(String acronym, String iri) {
    return acronym + '\u0000' + iri;
  }

  private final Connection connection;

  /**
   * A connection each reading thread, or {@code null} when this store was opened to write.
   *
   * A writer keeps the one connection it commits on. Only a store opened by {@link #openForRead}
   * hands out others, because only then is every statement a read.
   */
  private final @Nullable ReadConnections reads;

  /**
   * Connections a serving store will open before threads start sharing one again. Every search
   * consults the index, and a thread sharing a connection waits for the query that holds it, so the
   * limit covers the worker threads a busy server uses rather than a handful of them.
   */
  private static final int READ_CONNECTION_LIMIT = 64;

  // Broad grouped pages read scattered name and term rows across the whole index.
  // Let readers share the OS file cache. This is a virtual address ceiling, limited
  // further by the actual file length and SQLite build, not a private page cache.
  private static final long READ_MAP_BYTES = 12L << 30;

  /** How the index splits and folds a name. {@link #fold} mirrors it for a held-back token. */
  static final String TOKENIZER = "unicode61 remove_diacritics 2";

  /** The SQL name of the function applying {@link #carriesResidual}. */
  static final String RESIDUAL_FN = "cedar_carries_residual";

  SearchIndexStore(Connection connection) throws SQLException {
    this(connection, null);
  }

  private SearchIndexStore(Connection connection, @Nullable String readPath) throws SQLException {
    this.connection = connection;
    if (readPath == null) registerResidualFunction(connection);
    else prepareRead(connection);
    this.reads = readPath == null ? null
        : ReadConnections.single(readPath, connection, SearchIndexStore::prepareRead,
            READ_CONNECTION_LIMIT);
  }

  /** Everything a freshly opened reading connection needs before it answers a query. */
  private static void prepareRead(Connection fresh) throws SQLException {
    registerResidualFunction(fresh);
    try (Statement st = fresh.createStatement()) {
      st.execute("PRAGMA main.mmap_size = " + READ_MAP_BYTES);
    }
  }

  public PropertySearchIndex properties() { return new PropertySearchIndex(this::connection); }

  /**
   * The connection this call should use: the caller's thread has its own when the store serves.
   */
  private Connection connection() throws SQLException {
    return reads == null ? connection : reads.get();
  }

  /**
   * Teaches SQLite the test a held-back token has to pass.
   *
   * The test belongs where the rows are, not where they land: the paged query ranks and groups its
   * matches in SQL, so a filter applied to its output would rank names it is about to discard. A
   * scalar function keeps one definition of the rule, in Java, and lets every query apply it before
   * it aggregates.
   */
  private static void registerResidualFunction(Connection connection) throws SQLException {
    org.sqlite.Function.create(connection, RESIDUAL_FN, new org.sqlite.Function() {
      @Override
      protected void xFunc() throws SQLException {
        String value = value_text(0);
        String held = value_text(1);
        if (held == null || held.isBlank()) {
          result(1);
          return;
        }
        result(carriesResidual(value, Arrays.asList(held.split(" "))) ? 1 : 0);
      }
    });
  }

  /** {@code ""} when the plan held nothing back, otherwise a predicate with one bound parameter. */
  private static String residualFilter(MatchPlan plan) {
    return plan.residual().isEmpty() ? "" : " AND " + RESIDUAL_FN + "(n.value, ?) = 1";
  }

  public static SearchIndexStore openFile(String path) throws SQLException {
    return new SearchIndexStore(DriverManager.getConnection("jdbc:sqlite:" + path));
  }

  /**
   * Opens the index to answer queries, where lookups arrive on many threads at once.
   *
   * The store this returns writes nothing. An ingest opens the same file with {@link #openFile},
   * which keeps the single connection its transactions need.
   *
   * Every connection opens the file read-only, as a served snapshot's connections do, and SQLite
   * creates no file it opens that way. A mistyped path therefore fails to open. A read-write open would create an
   * empty index there, and the server would report corpus-wide search as enabled and find nothing.
   */
  public static SearchIndexStore openForRead(String path) throws SQLException {
    String readOnly = path + "?open_mode=" + SQLiteOpenMode.READONLY.flag;
    return new SearchIndexStore(DriverManager.getConnection("jdbc:sqlite:" + readOnly), readOnly);
  }

  /**
   * Brings an existing index to the current schema, then opens it for queries.
   *
   * <p>A schema change, such as a new column, writes, and {@link #openForRead} cannot. The
   * migration therefore runs through a brief writing open, as the catalog's does, and the server
   * then holds the index read-only. Each migration step adds only what is missing, so an index
   * already current is not written, and a read-only mount still opens. The writing open is made
   * only for a file that exists, because it would otherwise create an empty index. Building the
   * label-order tables is not part of the schema: it takes the better part of a minute over the full
   * corpus, so it stays an offline step, and readers group by label text until it has run.
   *
   * <p>An index that needs a migration it cannot receive, because the file or its mount is
   * read-only, fails here rather than serving a schema its queries do not match.
   */
  public static SearchIndexStore openForServing(String path) throws SQLException {
    if (Files.isRegularFile(Path.of(path))) {
      try (SearchIndexStore schema = openFile(path)) {
        schema.initSchema();
      }
    }
    SearchIndexStore index = openForRead(path);
    try {
      index.initSchema();
    } catch (SQLException | RuntimeException e) {
      index.close();
      throw e;
    }
    return index;
  }

  public static SearchIndexStore openInMemory() throws SQLException {
    return new SearchIndexStore(DriverManager.getConnection("jdbc:sqlite::memory:"));
  }

  public void initSchema() throws SQLException {
    try (Statement st = connection().createStatement()) {
      st.executeUpdate("""
          CREATE TABLE IF NOT EXISTS indexed_snapshot (
            acronym     TEXT PRIMARY KEY,
            version_id  TEXT NOT NULL,
            term_count  INTEGER NOT NULL,
            indexed_at  TEXT NOT NULL
          )""");
      st.executeUpdate("""
          CREATE TABLE IF NOT EXISTS term (
            term_id          INTEGER PRIMARY KEY,
            acronym          TEXT NOT NULL,
            iri              TEXT NOT NULL,
            pref_label       TEXT,
            obsolete         INTEGER NOT NULL DEFAULT 0,
            replaced_by      TEXT,
            has_children     INTEGER NOT NULL DEFAULT 0,
            descendant_count INTEGER NOT NULL DEFAULT 0,
            parent_iri       TEXT,
            parent_label     TEXT,
            definition       TEXT,
            notation         TEXT
          )""");
      st.executeUpdate("CREATE INDEX IF NOT EXISTS term_by_acronym ON term(acronym)");
      // Terms are also reached by IRI alone, which is how a page of corpus-wide hits fetches its
      // names: the hits come from the whole corpus, so there is no acronym to narrow by. Without
      // this the lookup scans every term in the index -- fifteen million rows for a page of
      // twenty-five, on every corpus-wide search -- and the scan, not the search, is what the
      // request costs.
      st.executeUpdate("CREATE INDEX IF NOT EXISTS term_by_iri ON term(iri)");
      // An index built before definitions were captured has no such column; adding it here means an
      // existing index keeps working and fills as ontologies are rebuilt, rather than all at once.
      if (!hasColumn(st, "term", "definition")) {
        st.executeUpdate("ALTER TABLE term ADD COLUMN definition TEXT");
      }
      if (!hasColumn(st, "term", "notation")) {
        st.executeUpdate("ALTER TABLE term ADD COLUMN notation TEXT");
      }
      st.executeUpdate(
          "CREATE INDEX IF NOT EXISTS term_by_notation ON term(notation COLLATE NOCASE) WHERE notation IS NOT NULL");
      st.executeUpdate("""
          CREATE TABLE IF NOT EXISTS name (
            name_id  INTEGER PRIMARY KEY,
            term_id  INTEGER NOT NULL,
            property TEXT,
            lang     TEXT,
            value    TEXT NOT NULL,
            ont      TEXT,
            pref_copy INTEGER NOT NULL DEFAULT 0
          )""");
      // An index built before the ontology was indexed alongside the text has no such column. It
      // keeps working: the column stays empty, and a scoped search then filters rows after the
      // match, which is what every scoped search used to do. Rebuilding the index fills it.
      if (!hasColumn(st, "name", "ont")) {
        st.executeUpdate("ALTER TABLE name ADD COLUMN ont TEXT");
      }
      // Old rows stay independently searchable until explicitly marked offline.
      if (!hasColumn(st, "name", "pref_copy")) {
        st.executeUpdate("ALTER TABLE name ADD COLUMN pref_copy INTEGER NOT NULL DEFAULT 0");
      }
      st.executeUpdate("CREATE INDEX IF NOT EXISTS name_by_term ON name(term_id)");
      // External-content FTS: the searchable text lives once, in `name`, and the index refers to it
      // by rowid. Storing it twice would add a gigabyte to say the same thing.
      //
      // remove_diacritics 2 folds accents, so "aquifere" finds "aquifère" — which the snapshot's
      // LIKE cannot do, since SQLite folds ASCII case only.
      //
      // `ont` carries the ontology a name belongs to, so that narrowing a search to one ontology
      // narrows what the index reads rather than what it returns. Filtered after the match, a search
      // of DOID's 19,578 terms costs what a search of all 15.3 million costs, because the match has
      // already walked them: "acid" in DOID took 284 ms that way and 21 ms this way, and in RH-MESH
      // 1,526 ms became 27 ms.
      //
      // The value is the acronym hex-encoded rather than the acronym. An acronym is not one token to
      // this tokenizer — 191 of the 1,266 carry a hyphen or an underscore — so `RH-MESH` indexed as
      // text answers a search scoped to `MESH`. Stripping the punctuation instead collides 16 pairs,
      // among them COVID-19 with COVID19, which are different ontologies holding different terms.
      // Hex is one token, and one token an acronym.
      st.executeUpdate("""
          CREATE VIRTUAL TABLE IF NOT EXISTS name_fts USING fts5(
            value,
            ont,
            content='name',
            content_rowid='name_id',
            tokenize="%s"
          )""".formatted(TOKENIZER));
      // replaceOntology batches postings inside the same transaction as the content rows.
      // Remove the previous per-name triggers on upgrade, or postings would be applied twice.
      st.executeUpdate("DROP TRIGGER IF EXISTS name_fts_insert");
      st.executeUpdate("DROP TRIGGER IF EXISTS name_fts_delete");
      st.executeUpdate("DROP TRIGGER IF EXISTS name_fts_update");
    }
  }

  /** Whether this SQLite build has FTS5. Called before a build rather than discovered mid-way. */
  public static boolean supportsFts5() {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
         Statement st = c.createStatement()) {
      st.executeUpdate("CREATE VIRTUAL TABLE probe USING fts5(v)");
      return true;
    } catch (SQLException noFts5) {
      return false;
    }
  }

  /**
   * How many terms the index holds for an ontology, or zero where it holds none.
   *
   * Recorded when the ontology was indexed rather than counted on demand, so a caller deciding
   * whether an ontology is large enough to answer from the index pays nothing to ask.
   */
  public long indexedTermCount(String acronym) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT term_count FROM indexed_snapshot WHERE acronym = ?")) {
      ps.setString(1, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  /** The version of an ontology the index currently holds, if any. */
  public Optional<String> indexedVersion(String acronym) throws SQLException {
    try (PreparedStatement ps =
             connection().prepareStatement("SELECT version_id FROM indexed_snapshot WHERE acronym = ?")) {
      ps.setString(1, acronym);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
      }
    }
  }

  /** Every ontology in the index, with the version held for each. */
  public Map<String, String> indexedVersions() throws SQLException {
    Map<String, String> out = new LinkedHashMap<>();
    try (Statement st = connection().createStatement();
         ResultSet rs = st.executeQuery("SELECT acronym, version_id FROM indexed_snapshot ORDER BY acronym")) {
      while (rs.next()) {
        out.put(rs.getString(1), rs.getString(2));
      }
    }
    return out;
  }

  public record IndexEntry(String versionId, long terms, String indexedAt) {}

  /** Read metadata only, including entries that have no matching catalog tag. */
  public Map<String, IndexEntry> indexInventory() throws SQLException {
    Map<String, IndexEntry> entries = new LinkedHashMap<>();
    try (Statement st = connection().createStatement();
         ResultSet rs = st.executeQuery("SELECT acronym, version_id, term_count, indexed_at FROM indexed_snapshot ORDER BY acronym")) {
      while (rs.next()) {
        entries.put(rs.getString(1), new IndexEntry(rs.getString(2), rs.getLong(3), rs.getString(4)));
      }
    }
    return entries;
  }

  public int indexedOntologyCount() throws SQLException {
    try (Statement st = connection().createStatement();
         ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM indexed_snapshot")) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  public long termCount() throws SQLException {
    try (Statement st = connection().createStatement();
         ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM term")) {
      return rs.next() ? rs.getLong(1) : 0;
    }
  }

  /**
   * Replaces everything the index holds for one ontology, in a single transaction.
   *
   * Replace rather than merge: an ontology's terms are whatever its current snapshot says, and a
   * re-ingest can retire a term as easily as add one. Merging would leave the retired term
   * searchable and pointing at a version that no longer contains it.
   */
  public void replaceOntology(String acronym, String versionId, String indexedAt,
                              Collection<IndexedTerm> terms,
                              Map<String, List<IndexedName>> namesByIri) throws SQLException {
    boolean autoCommit = connection().getAutoCommit();
    connection().setAutoCommit(false);
    try {
      replaceFullTextRows(acronym, true);
      deleteOntologyRows(acronym);
      try (PreparedStatement insertTerm = connection().prepareStatement(
               "INSERT INTO term(acronym, iri, pref_label, obsolete, replaced_by, has_children, "
                   + "descendant_count, parent_iri, parent_label, definition, notation) "
                   + "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
               Statement.RETURN_GENERATED_KEYS);
           PreparedStatement insertName = connection().prepareStatement(
               "INSERT INTO name(term_id, property, lang, value, ont, pref_copy) VALUES (?,?,?,?,?,?)")) {
        String ont = ontToken(acronym);
        for (IndexedTerm t : terms) {
          insertTerm.setString(1, acronym);
          insertTerm.setString(2, t.iri());
          insertTerm.setString(3, t.prefLabel());
          insertTerm.setInt(4, t.obsolete() ? 1 : 0);
          insertTerm.setString(5, t.replacedBy());
          insertTerm.setInt(6, t.hasChildren() ? 1 : 0);
          insertTerm.setInt(7, t.descendantCount());
          insertTerm.setString(8, t.parentIri());
          insertTerm.setString(9, t.parentLabel());
          insertTerm.setString(10, t.definition());
          insertTerm.setString(11, t.notation());
          insertTerm.executeUpdate();
          long termId;
          try (ResultSet keys = insertTerm.getGeneratedKeys()) {
            termId = keys.next() ? keys.getLong(1) : -1;
          }
          // The preferred label is a searchable name like any other, so a plain label match needs no
          // separate query path.
          String preferred = t.prefLabel();
          if (preferred != null && !preferred.isBlank()) {
            addName(insertName, termId, "prefLabel", null, preferred, ont, false);
          }
          for (IndexedName n : namesByIri.getOrDefault(t.iri(), List.of())) {
            boolean copy = preferred != null && !preferred.isBlank() && preferred.equals(n.value());
            addName(insertName, termId, n.property(), n.lang(), n.value(), ont, copy);
          }
        }
        insertName.executeBatch();
      }
      replaceFullTextRows(acronym, false);
      try (PreparedStatement ps = connection().prepareStatement(
          "INSERT OR REPLACE INTO indexed_snapshot(acronym, version_id, term_count, indexed_at) VALUES (?,?,?,?)")) {
        ps.setString(1, acronym);
        ps.setString(2, versionId);
        ps.setInt(3, terms.size());
        ps.setString(4, indexedAt);
        ps.executeUpdate();
      }
      if (autoCommit) connection().commit();
    } catch (SQLException | RuntimeException | Error e) {
      if (autoCommit) connection().rollback();
      throw e;
    } finally {
      if (autoCommit) connection().setAutoCommit(true);
    }
  }

  /** Publish both search lanes and their version markers as one durable unit. */
  public void replaceOntology(String acronym, String versionId, String indexedAt,
                              Collection<IndexedTerm> terms, Map<String, List<IndexedName>> namesByIri,
                              @Nullable List<SnapshotProperties.Property> properties) throws SQLException {
    replaceOntology(acronym, versionId, indexedAt, terms, namesByIri, properties, null);
  }

  /** Runs with the index write lock held. Throwing rolls back both attached catalog and index. */
  @FunctionalInterface
  public interface Publication {
    void publish(Connection transaction) throws SQLException;
  }

  public void replaceOntology(String acronym, String versionId, String indexedAt,
                              Collection<IndexedTerm> terms, Map<String, List<IndexedName>> namesByIri,
                              @Nullable List<SnapshotProperties.Property> properties,
                              @Nullable Publication publication) throws SQLException {
    if (!connection().getAutoCommit()) throw new SQLException("Nested ontology publication is not supported");
    connection().setAutoCommit(false);
    try {
      replaceOntology(acronym, versionId, indexedAt, terms, namesByIri);
      if (properties == null) properties().clear(acronym);
      else properties().replace(acronym, versionId, properties);
      if (publication != null) publication.publish(connection());
      connection().commit();
    } catch (SQLException | RuntimeException | Error e) {
      connection().rollback();
      throw e;
    } finally {
      connection().setAutoCommit(true);
    }
  }

  private static void addName(PreparedStatement insertName, long termId, String property, @Nullable String lang,
                              String value, String ont, boolean copy) throws SQLException {
    insertName.setLong(1, termId);
    insertName.setString(2, property);
    insertName.setString(3, lang);
    insertName.setString(4, value);
    insertName.setString(5, ont);
    insertName.setInt(6, copy ? 1 : 0);
    insertName.addBatch();
  }

  /**
   * Delete postings before deleting their content, or insert them after all new names exist.
   * One INSERT ... SELECT lets FTS process an ontology as a batch instead of one trigger per name.
   * Both calls belong to the enclosing ontology transaction, including its rollback on failure.
   */
  private void replaceFullTextRows(String acronym, boolean delete) throws SQLException {
    boolean scoped = scopesInIndex();
    String sql = "INSERT INTO name_fts(" + (delete ? "name_fts, " : "")
        + "rowid, value" + (scoped ? ", ont" : "") + ") SELECT "
        + (delete ? "'delete', " : "") + "n.name_id, n.value" + (scoped ? ", n.ont" : "")
        + " FROM name n JOIN term t ON t.term_id = n.term_id WHERE t.acronym = ?";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      ps.setString(1, acronym);
      ps.executeUpdate();
    }
  }

  private void deleteOntologyRows(String acronym) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "DELETE FROM name WHERE term_id IN (SELECT term_id FROM term WHERE acronym = ?)")) {
      ps.setString(1, acronym);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = connection().prepareStatement("DELETE FROM term WHERE acronym = ?")) {
      ps.setString(1, acronym);
      ps.executeUpdate();
    }
  }

  /**
   * One offline pass for existing indexes. Only exact copies with the same term and FTS scope
   * qualify. The first preferred name remains the representative even for several languages.
   * No posting, source version or name ID changes.
   */
  public int markPreferredCopies() throws SQLException {
    try (Statement st = connection().createStatement()) {
      return st.executeUpdate("""
          UPDATE name SET pref_copy = 1 WHERE pref_copy = 0 AND name_id IN (
            SELECT b.name_id FROM name a JOIN name b ON b.term_id = a.term_id AND b.name_id > a.name_id
            WHERE a.property = 'prefLabel' AND b.value = a.value AND a.ont IS b.ont)
          """);
    }
  }

  /** A normal slice build can reuse the order maintained during ontology replacement. */
  public boolean maintainsLabelOrder() throws SQLException {
    try (Statement st = connection().createStatement()) {
      return hasColumn(st, "term_fold_live", "label_order");
    }
  }

  /**
   * Freeze the order of the initial folded labels, even if the terms disappear later.
   * Existing labels retain integer keys. A new label stores its predecessor's rank, a
   * colon and its folded text. The first rank is one, leaving zero for earlier labels.
   * This preserves exact SQLite order without running out of gaps or renumbering terms.
   * Null labels retain their separate SQL semantics for totals and pagination.
   */
  public int rebuildLabelOrder() throws SQLException {
    Connection db = connection();
    if (!db.getAutoCommit()) throw new SQLException("Label order rebuild requires its own transaction");
    db.setAutoCommit(false);
    try (Statement st = db.createStatement()) {
      for (String event : List.of("INSERT", "DELETE", "UPDATE")) {
        st.executeUpdate("DROP TRIGGER IF EXISTS invalidate_fold_" + event);
        st.executeUpdate("DROP TRIGGER IF EXISTS maintain_fold_" + event);
      }
      // Older readers must fall back to label text if they cannot order new keys.
      st.executeUpdate("DROP TABLE IF EXISTS term_fold_ready");
      st.executeUpdate("DROP TABLE IF EXISTS term_fold");
      st.executeUpdate("DROP TABLE IF EXISTS term_fold_live");
      st.executeUpdate("DROP TABLE IF EXISTS fold_anchor");
      st.executeUpdate("""
          CREATE TABLE fold_anchor (
            label TEXT PRIMARY KEY, position INTEGER NOT NULL
          ) WITHOUT ROWID""");
      st.executeUpdate("""
          INSERT INTO fold_anchor
          SELECT LOWER(pref_label), ROW_NUMBER() OVER (ORDER BY LOWER(pref_label))
          FROM term WHERE pref_label IS NOT NULL GROUP BY LOWER(pref_label) ORDER BY LOWER(pref_label)
          """);
      st.executeUpdate("""
          CREATE TABLE term_fold_live (
            term_id INTEGER PRIMARY KEY, acronym TEXT NOT NULL, label_order INTEGER,
            has_children INTEGER NOT NULL, obsolete INTEGER NOT NULL, descendant_count INTEGER NOT NULL
          )""");
      // Generate the same positions in a sequential pass, avoiding a random seek per term.
      int rows = st.executeUpdate("""
          INSERT INTO term_fold_live
          SELECT term_id, acronym, CASE WHEN pref_label IS NOT NULL THEN
                 DENSE_RANK() OVER (ORDER BY pref_label IS NULL, LOWER(pref_label)) END,
                 has_children, obsolete, descendant_count FROM term ORDER BY term_id
          """);
      // Empty on a fresh build. This lets readers choose integer sorting in constant time.
      st.executeUpdate("CREATE INDEX fold_additions ON term_fold_live(term_id) WHERE typeof(label_order)='text'");
      installFoldTriggers(st);
      db.commit();
      return rows;
    } catch (SQLException | RuntimeException | Error e) {
      db.rollback();
      throw e;
    } finally {
      db.setAutoCommit(true);
    }
  }

  private static void installFoldTriggers(Statement st) throws SQLException {
    // Use built-in SQLite operations so a writer outside this process maintains the same keys.
    String insert = """
        INSERT INTO term_fold_live VALUES (NEW.term_id, NEW.acronym,
          CASE WHEN NEW.pref_label IS NOT NULL THEN COALESCE(
            (SELECT CASE WHEN label = LOWER(NEW.pref_label) THEN position
                         ELSE position || ':' || LOWER(NEW.pref_label) END
             FROM fold_anchor WHERE label <= LOWER(NEW.pref_label) ORDER BY label DESC LIMIT 1),
            '0:' || LOWER(NEW.pref_label)) END,
          NEW.has_children, NEW.obsolete, NEW.descendant_count)
        ON CONFLICT(term_id) DO UPDATE SET acronym=excluded.acronym, label_order=excluded.label_order,
          has_children=excluded.has_children, obsolete=excluded.obsolete, descendant_count=excluded.descendant_count;
        """;
    String delete = "DELETE FROM term_fold_live WHERE term_id=OLD.term_id;";
    st.executeUpdate("CREATE TRIGGER maintain_fold_INSERT AFTER INSERT ON term BEGIN " + insert + " END");
    st.executeUpdate("CREATE TRIGGER maintain_fold_DELETE AFTER DELETE ON term BEGIN " + delete + " END");
    st.executeUpdate("CREATE TRIGGER maintain_fold_UPDATE AFTER UPDATE ON term BEGIN " + delete + insert + " END");
  }

  /**
   * Builds the full-text index from the names table.
   *
   * Ontology publication already maintains postings transactionally. This explicit rebuild also
   * repairs older indexes and upgrades the pre-scope FTS schema; callers need not run it to make
   * a completed ontology replacement searchable.
   */
  public void rebuildFullText() throws SQLException {
    try (Statement st = connection().createStatement()) {
      // An index whose full-text table predates the ontology column is widened here rather than on
      // open, because opening is what a serving process does: dropping the table there would leave
      // the server answering nothing until a rebuild it has no reason to run. A rebuild is already
      // the operation that repopulates it, and the text it draws on lives in `name` either way.
      if (!hasColumn(st, "name_fts", "ont")) {
        st.executeUpdate("DROP TABLE name_fts");
        st.executeUpdate("""
            CREATE VIRTUAL TABLE name_fts USING fts5(
              value,
              ont,
              content='name',
              content_rowid='name_id',
              tokenize="%s"
            )""".formatted(TOKENIZER));
        scopedIndex = null;
      }
      st.executeUpdate("INSERT INTO name_fts(name_fts) VALUES('rebuild')");
    }
  }

  /** Reclaims space and updates the planner's statistics. Worth running once after a full build. */
  public void optimize() throws SQLException {
    try (Statement st = connection().createStatement()) {
      st.executeUpdate("INSERT INTO name_fts(name_fts) VALUES('optimize')");
      st.executeUpdate("ANALYZE");
    }
  }

  /**
   * Terms whose names match {@code query}, across every indexed ontology or a named subset.
   *
   * Each token is matched as a prefix, which is what a picker's search means: "melano" should reach
   * melanoma while it is still being typed. A term that matched through several of its names is
   * returned once, carrying all of them, so a caller can say what matched without a second query.
   */
  public List<IndexHit> search(String query, Collection<String> acronyms, int limit) throws SQLException {
    return search(query, acronyms, false, limit);
  }

  /**
   * @param branchesOnly return only terms that have descendants. Filtered here rather than by the
   *                     caller: filtering after the limit under-fills a page, since most terms are
   *                     leaves.
   */
  public List<IndexHit> search(String query, Collection<String> acronyms, boolean branchesOnly, int limit)
      throws SQLException {
    if (isIdentifierQuery(query, acronyms)) {
      return searchLabelPage(query, acronyms, branchesOnly, 0, limit, Integer.MAX_VALUE, null)
          .hits().stream().limit(Math.max(0, limit)).toList();
    }
    MatchPlan plan = planFor(query, acronyms);
    String match = plan.match();
    if (match.isEmpty()) {
      return List.of();
    }
    match = scopedMatch(match, acronyms);
    MatchRank ranking = matchRank(query);
    StringBuilder sql = new StringBuilder("""
        SELECT t.acronym, t.iri, t.pref_label, t.obsolete, t.replaced_by, t.has_children,
               t.descendant_count, n.property, n.lang, n.value, t.term_id, t.parent_iri, t.parent_label,
               t.definition, t.notation AS notation
        FROM name_fts f
        JOIN name n ON n.name_id = f.rowid
        JOIN term t ON t.term_id = n.term_id
        WHERE name_fts MATCH ?""");
    // A held-back token is applied here, before the rows are ranked and limited. Applied to the
    // rows that came back, it left a page short whenever names without it ranked first.
    sql.append(residualFilter(plan));
    if (branchesOnly) {
      sql.append(" AND t.has_children = 1");
    }
    if (acronyms != null && !acronyms.isEmpty()) {
      sql.append(" AND t.acronym IN (")
          .append(String.join(",", java.util.Collections.nCopies(acronyms.size(), "?")))
          .append(')');
    }
    // Ranked here rather than by the caller: the limit truncates before a caller can reorder, so
    // ordering by label length alone fills the cap with the shortest labels in the corpus — the
    // numeric codes of coded vocabularies — and drops the terms actually named after the query.
    // Exact identifiers use the grouped path above. Rank text matches live-first before LIMIT.
    sql.append(" ORDER BY t.obsolete, ").append(ranking.sql())
        .append(", LENGTH(n.value), n.value, t.iri LIMIT ?");

    Map<Long, IndexHit> byTerm = new LinkedHashMap<>();
    try (PreparedStatement ps = connection().prepareStatement(sql.toString())) {
      int p = 1;
      ps.setString(p++, match);
      if (!plan.residual().isEmpty()) {
        ps.setString(p++, String.join(" ", plan.residual()));
      }
      if (acronyms != null) {
        for (String acronym : acronyms) {
          ps.setString(p++, acronym);
        }
      }
      for (String parameter : ranking.parameters()) {
        ps.setString(p++, parameter);
      }
      // Names, not terms: one term can match several of its names, so ask for enough rows to fill
      // the requested number of terms.
      ps.setInt(p, Math.max(limit, 1) * 4);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long termId = rs.getLong(11);
          IndexHit hit = byTerm.get(termId);
          if (hit == null) {
            if (byTerm.size() >= limit) {
              continue;
            }
            hit = new IndexHit(new IndexedTerm(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getInt(4) != 0, rs.getString(5), rs.getInt(6) != 0, rs.getInt(7),
                rs.getString(12), rs.getString(13), rs.getString(14), rs.getString(15)), new ArrayList<>());
            byTerm.put(termId, hit);
          }
          hit.matched().add(new IndexedName(rs.getString(8), rs.getString(9), rs.getString(10)));
        }
      }
    }
    return List.copyOf(byTerm.values());
  }

  /**
   * A page of matches, paged by distinct label rather than by hit, with every hit of those labels.
   *
   * Paging by hit makes collapsing impossible to do honestly. A query for a common term returns the
   * same string from a hundred vocabularies, so a page of twenty-five hits is one or two labels, and
   * a client that folds them can only say "in 24 vocabularies on this page" — it has no way to know
   * what the next page holds. Choosing the labels first and then returning all their hits makes the
   * fold complete: the row can say how many vocabularies offer the label, full stop.
   *
   * The labels are ranked as {@link #search} ranks hits, so the first page holds the same terms it
   * would have.
   */
  public List<IndexHit> searchByLabelPage(String query, Collection<String> acronyms, boolean branchesOnly,
                                          int page, int pageSize) throws SQLException {
    int size = Math.max(pageSize, 1);
    return searchByLabelRange(query, acronyms, branchesOnly, Math.max(page - 1, 0) * size, size);
  }

  /** The labels from {@code offset} on, at most {@code limit} of them, with every hit of each. */
  public List<IndexHit> searchByLabelRange(String query, Collection<String> acronyms, boolean branchesOnly,
                                           int offset, int limit) throws SQLException {
    return searchByLabelRange(query, acronyms, branchesOnly, offset, limit, null);
  }

  /**
   * The labels from {@code offset} on, at most {@code limit} of them, with every hit of each.
   * When {@code intraFoldOrder} is non-null, it orders hits that share the same folded preferred
   * label instead of falling back to alphabetical acronym/IRI order; inter-label ordering and
   * pagination remain unchanged.
   */
  public List<IndexHit> searchByLabelRange(String query, Collection<String> acronyms, boolean branchesOnly,
                                           int offset, int limit,
                                           @Nullable Comparator<IndexHit> intraFoldOrder) throws SQLException {
    return searchLabelPage(query, acronyms, branchesOnly, offset, limit, Integer.MAX_VALUE, intraFoldOrder).hits();
  }

  // All the inputs to the SQL. The ranking snapshot and cap only affect how a caller
  // consumes the rows. The single-type and paired queries have separate in-flight maps.
  private record PageKey(String query, List<String> scope, MatchPlan plan, int offset, int limit,
                         boolean branchesOnly, boolean classVotes, boolean branchVotes, boolean vocabulary) {}

  private final ConcurrentPages<PageKey, PageRows> singlePages = new ConcurrentPages<>();
  private final ConcurrentPages<PageKey, PairedRows> pairedPages = new ConcurrentPages<>();

  @FunctionalInterface
  interface PageRead<T> {
    T read() throws SQLException;
  }

  /** Only simultaneous requests share work. Never leave a result attached to the store. */
  static final class ConcurrentPages<K, T> {
    private final Map<K, CompletableFuture<Optional<T>>> running = new ConcurrentHashMap<>();

    T read(K key, Connection db, PageRead<T> load) throws SQLException {
      var mine = new CompletableFuture<Optional<T>>();
      var other = running.putIfAbsent(key, mine);
      if (other != null) {
        try {
          Optional<T> shared = other.get();
          return shared.isPresent() ? shared.get() : load.read();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new SQLException("Interrupted waiting for grouped search", e);
        } catch (ExecutionException e) {
          throw new SQLException("Grouped search failed", e.getCause());
        }
      }
      Optional<T> shared = Optional.empty();
      try {
        long before = dataVersion(db);
        T result = load.read();
        // Close admission before checking for an intervening commit. Compare on this
        // one connection, outside the result cursors. On change or failure, waiters
        // read their own snapshot instead of receiving stale or partial rows.
        running.remove(key, mine);
        if (before == dataVersion(db)) shared = Optional.of(result);
        return result;
      } finally {
        running.remove(key, mine);
        mine.complete(shared);
      }
    }

    private static long dataVersion(Connection db) throws SQLException {
      try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery("PRAGMA main.data_version")) {
        if (!rs.next()) throw new SQLException("Missing SQLite data version");
        return rs.getLong(1);
      }
    }
  }

  private <T> T groupedRead(ConcurrentPages<PageKey, T> pages, PageKey key, FoldQuery<T> load) throws SQLException {
    Connection db = connection();
    // A writer can see its own uncommitted changes. The overflow connection may be
    // in another thread's read transaction. Neither can vouch for a fresh snapshot.
    if (reads == null || db == connection) return withFoldSource(load);
    return pages.read(key, db, () -> withFoldSource(load));
  }

  private record FoldSource(String table, String key, boolean mixed) {
    static final FoldSource TERMS = new FoldSource("term", "LOWER(t.pref_label)", false);
    static final FoldSource LEGACY = new FoldSource("term_fold", "t.label_order", false);

    // For a shared position SQLite sorts the integer anchor before every text key.
    // Those text keys have identical decimal prefixes, so only the folded label breaks ties.
    String order(String label) {
      return mixed ? "CAST(" + label + " AS INTEGER), " + label : label;
    }
  }

  @FunctionalInterface
  private interface FoldQuery<T> {
    T read(FoldSource source) throws SQLException;
  }

  private <T> T withFoldSource(FoldQuery<T> query) throws SQLException {
    try (Statement st = connection().createStatement()) {
      // Keep the cursor open so the mode and the page see the same SQLite snapshot,
      // even across a concurrent WAL commit. The partial index covers only new labels.
      if (hasColumn(st, "term_fold_live", "label_order")) {
        try (ResultSet rs = st.executeQuery(
            "SELECT EXISTS(SELECT 1 FROM term_fold_live INDEXED BY fold_additions WHERE typeof(label_order)='text')")) {
          if (!rs.next()) throw new SQLException("Missing label order mode");
          return query.read(new FoldSource("term_fold_live", "t.label_order", rs.getBoolean(1)));
        }
      }
      if (!hasColumn(st, "term_fold_ready", "ready")) return query.read(FoldSource.TERMS);
      try (ResultSet ready = st.executeQuery("SELECT ready FROM term_fold_ready")) {
        return query.read(ready.next() ? FoldSource.LEGACY : FoldSource.TERMS);
      }
    }
  }

  // Identical text within one term passes the same residuals and has the same length.
  // A preferred name always ranks at least as high as its copies. Keep the copies out
  // of the term sort, then restore all their properties and languages in name_id order.
  // Keep both halves together so an older read-only index can use the original query.
  private record PageNames(String filter, String expansion) {}

  private PageNames pageNames() throws SQLException {
    try (Statement st = connection().createStatement()) {
      if (!hasColumn(st, "name", "pref_copy")) {
        return new PageNames("", "LEFT JOIN name n ON n.name_id = m.value");
      }
    }
    return new PageNames(" AND n.pref_copy = 0", """
        LEFT JOIN name representative ON representative.name_id = m.value
        LEFT JOIN name n ON n.term_id = representative.term_id AND (
          n.name_id = representative.name_id OR
          (representative.property = 'prefLabel' AND n.pref_copy = 1
           AND n.value = representative.value AND n.ont IS representative.ont))
        """);
  }

  /**
   * One result type can filter leaves before ranking. Group once, then derive the two counts from
   * those same groups. Every term has one preferred label, even if several names matched.
   */
  public LabelPage searchLabelPage(String query, Collection<String> acronyms, boolean branchesOnly, int offset,
                                   int limit, int cap, @Nullable Comparator<IndexHit> intraFoldOrder)
      throws SQLException {
    // Use one term-level union for identifier searches, including branch-only requests.
    // The ordinary single-type fast paths below can still prune leaves before scoring.
    if (isIdentifierQuery(query, acronyms)) {
      var both = searchLabelPages(query, acronyms, offset, limit, cap,
          branchesOnly ? null : intraFoldOrder, branchesOnly ? intraFoldOrder : null);
      return branchesOnly ? both.branches() : both.classes();
    }
    MatchPlan plan = planFor(query, acronyms);
    if (plan.match().isEmpty()) return new LabelPage(List.of(), 0, 0);
    boolean votes = countVotes(acronyms, intraFoldOrder);
    var key = new PageKey(query, acronyms == null ? List.of() : List.copyOf(acronyms), plan, offset, limit,
        branchesOnly, !branchesOnly && votes, branchesOnly && votes, false);
    return groupedRead(singlePages, key, source -> labelPage(key, source)).page(cap, intraFoldOrder);
  }

  private PageRows labelPage(PageKey key, FoldSource source) throws SQLException {
    boolean branchesOnly = key.branchesOnly();
    boolean votes = branchesOnly ? key.branchVotes() : key.classVotes();
    MatchPlan plan = key.plan();
    List<String> acronyms = key.scope();
    String match = scopedMatch(plan.match(), acronyms);
    MatchRank ranking = matchRank(key.query());
    String scope = acronymFilter(acronyms);
    PageNames names = pageNames();
    String residual = names.filter() + residualFilter(plan);
    String order = (branchesOnly ? "outdated, score, breadth DESC, votes DESC, "
        : "outdated, score, shortest, votes DESC, ") + source.order("label");
    // Branch searches benefit from rejecting leaves before scoring. Class searches keep all
    // matches, so combine synonyms by term before joining the same metadata for every name.
    String candidates = branchesOnly ? """
        WITH candidates AS (
          SELECT n.name_id id, t.term_id tid, t.acronym, %s label, t.obsolete,
                 t.descendant_count, %s score
          FROM name_fts f JOIN name n ON n.name_id = f.rowid JOIN %s t ON t.term_id = n.term_id
          WHERE name_fts MATCH ? AND t.has_children = 1%s%s LIMIT -1 OFFSET 0
        )
        """.formatted(source.key(), ranking.sql(), source.table(), residual, scope)
        : groupedCandidates(ranking.sql(), scope, residual, false, source, List.of());
    // Expand names in their original order only for selected labels. A null label occupies a
    // position but cannot supply a hit.
    String sql = candidates + """
        , folds AS MATERIALIZED (
          SELECT label, MIN(score) score, MIN(obsolete) outdated, %s, %s votes,
                 %s member_ids, %s terms
          FROM candidates GROUP BY label
        ), page AS (
          SELECT * FROM folds ORDER BY %s LIMIT ? OFFSET ?
        ), totals AS (
          SELECT SUM(terms) term_count, COUNT(*) label_count FROM folds
        )
        SELECT t.acronym, t.iri, t.pref_label, t.obsolete, t.replaced_by, t.has_children,
               t.descendant_count, n.property, n.lang, n.value, t.term_id, t.parent_iri, t.parent_label,
               t.definition, LOWER(t.pref_label), totals.*, t.notation AS notation
        FROM totals LEFT JOIN page ON page.label IS NOT NULL
        LEFT JOIN json_each(page.member_ids) m ON true
        %s
        LEFT JOIN term t ON t.term_id = n.term_id
        ORDER BY %s, n.name_id
        """.formatted(branchesOnly ? "MAX(descendant_count) breadth" : "MIN(len) shortest",
            votes ? "COUNT(DISTINCT acronym)" : "0",
            branchesOnly ? "json_group_array(id)" : "'[' || group_concat(ids) || ']'",
            branchesOnly ? "COUNT(DISTINCT tid)" : "COUNT(*)", order, names.expansion(), order);
    LabelRows rows = new LabelRows(List.of(), null);
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      int p = bindLabelMatch(ps, ranking, match, acronyms, plan, List.of(), null);
      ps.setInt(p++, Math.max(key.limit(), 1));
      ps.setInt(p, Math.max(key.offset(), 0));
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) throw new SQLException("Missing label page totals");
        long terms = rs.getLong("term_count");
        long labels = rs.getLong("label_count");
        do {
          if (rs.getString(15) != null) rows.add(rs);
        } while (rs.next());
        return new PageRows(rows, terms, labels);
      }
    }
  }

  // A group has exactly one vote when scoped to one ontology, including a branch
  // group after leaves are removed. A constant gives the same ties without DISTINCT.
  private static boolean countVotes(Collection<String> acronyms, @Nullable Comparator<IndexHit> order) {
    return order != null && (acronyms == null || acronyms.size() != 1);
  }

  private static String acronymFilter(Collection<String> acronyms) {
    return acronyms == null || acronyms.isEmpty() ? ""
        : " AND t.acronym IN (" + String.join(",", java.util.Collections.nCopies(acronyms.size(), "?")) + ")";
  }

  private boolean isIdentifierQuery(@Nullable String query, @Nullable Collection<String> acronyms)
      throws SQLException {
    return !TermIdentifiers.exactIris(query).isEmpty() || hasNotationMatch(query, acronyms);
  }

  private boolean hasNotationMatch(@Nullable String query, @Nullable Collection<String> acronyms)
      throws SQLException {
    if (query == null || query.isBlank()) {
      return false;
    }
    String sql = "SELECT 1 FROM term t WHERE t.notation IS NOT NULL AND t.notation = ? COLLATE NOCASE"
        + acronymFilter(acronyms) + " LIMIT 1";
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      int p = 1;
      ps.setString(p++, query);
      if (acronyms != null) {
        for (String acronym : acronyms) {
          ps.setString(p++, acronym);
        }
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int bindLabelMatch(PreparedStatement ps, MatchRank ranking, String match,
                                    Collection<String> acronyms, MatchPlan plan, List<String> iris,
                                    @Nullable String notationQuery) throws SQLException {
    int p = 1;
    if (!match.isEmpty()) {
      for (String parameter : ranking.parameters()) ps.setString(p++, parameter);
      ps.setString(p++, match);
      if (!plan.residual().isEmpty()) ps.setString(p++, String.join(" ", plan.residual()));
    }
    for (String iri : iris) ps.setString(p++, iri);
    if (notationQuery != null) ps.setString(p++, notationQuery);
    if (acronyms != null) {
      for (String acronym : acronyms) ps.setString(p++, acronym);
    }
    return p;
  }

  private static final class LabelRows {
    private final Map<Long, IndexHit> byTerm = new LinkedHashMap<>();
    private final Map<String, Integer> order = new LinkedHashMap<>();
    private final List<String> iris;
    private final @Nullable String notationQuery;

    LabelRows(List<String> iris, @Nullable String notationQuery) {
      this.iris = iris;
      this.notationQuery = notationQuery;
    }

    void add(ResultSet rs) throws SQLException {
      order.putIfAbsent(rs.getString(15), order.size());
      long termId = rs.getLong(11);
      IndexHit hit = byTerm.get(termId);
      if (hit == null) {
        String iri = rs.getString(2);
        String notation = rs.getString("notation");
        boolean identifier = iris.contains(iri)
            || (notationQuery != null && notation != null && notationQuery.equalsIgnoreCase(notation));
        hit = new IndexHit(new IndexedTerm(rs.getString(1), iri, rs.getString(3),
            rs.getInt(4) != 0, rs.getString(5), rs.getInt(6) != 0, rs.getInt(7),
            rs.getString(12), rs.getString(13), rs.getString(14), notation), new ArrayList<>(), identifier);
        byTerm.put(termId, hit);
      }
      if (!hit.identifier()) hit.matched().add(new IndexedName(rs.getString(8), rs.getString(9), rs.getString(10)));
    }

    List<IndexHit> ordered(@Nullable Comparator<IndexHit> intraFoldOrder) {
      // Returned in the label order the ranking chose, so a client folds contiguous runs.
      // A comparator and its caller must only see their own mutable matched-name lists.
      List<IndexHit> hits = new ArrayList<>(byTerm.size());
      for (IndexHit hit : byTerm.values()) {
        hits.add(new IndexHit(hit.term(), new ArrayList<>(hit.matched()), hit.identifier()));
      }
      Comparator<IndexHit> byLabel = Comparator.comparingInt((IndexHit h) -> order.getOrDefault(
          h.term().prefLabel() == null ? "" : h.term().prefLabel().toLowerCase(Locale.ROOT), Integer.MAX_VALUE));
      Comparator<IndexHit> withinLabel = intraFoldOrder != null
          ? intraFoldOrder
          : Comparator.comparing((IndexHit h) -> h.term().obsolete())
              .thenComparing(h -> h.term().acronym())
              .thenComparing(h -> h.term().iri());
      if (!iris.isEmpty() || notationQuery != null) {
        withinLabel = Comparator.comparing(IndexHit::identifier).reversed().thenComparing(withinLabel);
      }
      hits.sort(byLabel.thenComparing(withinLabel));
      return List.copyOf(hits);
    }
  }

  private record PageRows(LabelRows rows, long terms, long labels) {
    LabelPage page(int cap, @Nullable Comparator<IndexHit> order) {
      return new LabelPage(rows.ordered(order), (int) Math.min(cap, terms), (int) Math.min(cap, labels));
    }
  }

  private record PairedRows(PageRows classes, PageRows branches, @Nullable List<VocabularyMatch> vocabulary) {}

  public record LabelPage(List<IndexHit> hits, int terms, int labels) {}
  /** Vocabulary counts are exact over the entire eligible scope, or absent if a separate facet is needed. */
  public record LabelPages(LabelPage classes, LabelPage branches, @Nullable List<VocabularyMatch> vocabulary) {
    public LabelPages(LabelPage classes, LabelPage branches) { this(classes, branches, null); }
  }

  public LabelPages searchLabelPages(String query, Collection<String> acronyms, int offset, int limit,
                                     int cap, @Nullable Comparator<IndexHit> classOrder,
                                     @Nullable Comparator<IndexHit> branchOrder) throws SQLException {
    return searchLabelPages(query, acronyms, offset, limit, cap, classOrder, branchOrder, false);
  }

  /**
   * Compute two independently ordered pages and their counts from the same matching names.
   * Only a corpus search using the same residual plan can also answer vocabulary discovery.
   * A narrower scope can move a short token out of FTS, so compare plans before sharing.
   */
  public LabelPages searchLabelPages(String query, Collection<String> acronyms, int offset, int limit,
                                     int cap, @Nullable Comparator<IndexHit> classOrder,
                                     @Nullable Comparator<IndexHit> branchOrder, boolean includeVocabulary)
      throws SQLException {
    MatchPlan plan = planFor(query, acronyms);
    boolean share = includeVocabulary && plan.equals(planFor(query, List.of()));
    if (plan.match().isEmpty() && !isIdentifierQuery(query, acronyms)) {
      LabelPage empty = new LabelPage(List.of(), 0, 0);
      return new LabelPages(empty, empty, share ? List.of() : null);
    }
    var key = new PageKey(query, acronyms == null ? List.of() : List.copyOf(acronyms), plan, offset, limit,
        false, countVotes(acronyms, classOrder), countVotes(acronyms, branchOrder), share);
    PairedRows rows = groupedRead(pairedPages, key, source -> labelPages(key, source));
    return new LabelPages(rows.classes().page(cap, classOrder), rows.branches().page(cap, branchOrder),
        rows.vocabulary());
  }

  private PairedRows labelPages(PageKey key, FoldSource source) throws SQLException {
    MatchPlan plan = key.plan();
    List<String> acronyms = key.scope();
    String match = plan.match().isEmpty() ? "" : scopedMatch(plan.match(), acronyms);
    MatchRank ranking = matchRank(key.query());
    List<String> iris = TermIdentifiers.exactIris(key.query());
    String notationQuery = hasNotationMatch(key.query(), acronyms) ? key.query() : null;
    String sql = labelPagesSql(ranking.sql(), acronymFilter(acronyms), residualFilter(plan), pageNames(), source,
        key.vocabulary(), key.classVotes(), key.branchVotes(), iris, notationQuery, !match.isEmpty());
    LabelRows classes = new LabelRows(iris, notationQuery);
    LabelRows branches = new LabelRows(iris, notationQuery);
    try (PreparedStatement ps = connection().prepareStatement(sql)) {
      int p = bindLabelMatch(ps, ranking, match, acronyms, plan, iris, notationQuery);
      for (int i = 0; i < 2; i++) {
        ps.setInt(p++, Math.max(key.limit(), 1));
        ps.setInt(p++, Math.max(key.offset(), 0));
      }
      try (ResultSet rs = ps.executeQuery()) {
        // The totals side of the left join survives even a request beyond both last pages.
        if (!rs.next()) throw new SQLException("Missing label page totals");
        long classTerms = rs.getLong("class_terms");
        long classLabels = rs.getLong("class_labels");
        long branchTerms = rs.getLong("branch_terms");
        long branchLabels = rs.getLong("branch_labels");
        List<VocabularyMatch> vocabulary = new ArrayList<>();
        do {
          if (rs.getInt(16) == 2) {
            vocabulary.add(new VocabularyMatch(rs.getString("vocabulary"), rs.getInt("matches")));
          } else if (rs.getString(15) != null) {
            (rs.getInt(16) == 0 ? classes : branches).add(rs);
          }
        } while (rs.next());
        return new PairedRows(new PageRows(classes, classTerms, classLabels),
            new PageRows(branches, branchTerms, branchLabels), key.vocabulary() ? List.copyOf(vocabulary) : null);
      }
    }
  }

  private static String groupedCandidates(String rank, String scope, String residual, boolean shareVocabulary,
                                          FoldSource source, List<String> iris) {
    return groupedCandidates(rank, scope, residual, shareVocabulary, source, iris, null, true);
  }

  private static String groupedCandidates(String rank, String scope, String residual, boolean shareVocabulary,
                                          FoldSource source, List<String> iris, @Nullable String notationQuery,
                                          boolean hasTextMatch) {
    // OFFSET 0 prevents SQLite from flattening the projection. Compute rank and length before
    // sorting so the sort carries only integers, even for long preferred labels and synonyms.
    // Group the matching names by term before joining the wider metadata. Each term then
    // contributes exactly once both to its label and to any requested vocabulary counts.
    // Let SQLite stream namesByTerm into the join even when two consumers share candidates.
    // Only the latter needs to be materialized for the vocabulary counts.
    // The preferred name supplies the row for the existing page expansion. Its text is
    // never presented as the reason for an IRI match. Grouping by term_id absorbs overlaps
    // with FTS before scope, branch eligibility, vocabulary counts and label pagination.
    boolean hasIdentifiers = !iris.isEmpty() || notationQuery != null;
    String idPredicate;
    if (!iris.isEmpty() && notationQuery != null) {
      idPredicate = "(i.iri IN (" + String.join(",", Collections.nCopies(iris.size(), "?"))
          + ") OR (i.notation IS NOT NULL AND i.notation = ? COLLATE NOCASE))";
    } else if (!iris.isEmpty()) {
      idPredicate = "i.iri IN (" + String.join(",", Collections.nCopies(iris.size(), "?")) + ")";
    } else if (notationQuery != null) {
      idPredicate = "i.notation IS NOT NULL AND i.notation = ? COLLATE NOCASE";
    } else {
      idPredicate = "";
    }
    String textBranch = hasTextMatch ? """
          SELECT * FROM (SELECT n.term_id, n.name_id, LENGTH(n.value) len, %s score
                FROM name_fts f JOIN name n ON n.name_id = f.rowid
                WHERE name_fts MATCH ?%s%s LIMIT -1 OFFSET 0)""".formatted(rank, residual, "") : "";
    String identifierSelect = !hasIdentifiers ? "" : """
                SELECT i.term_id, n.name_id, LENGTH(i.pref_label) len, -1 score
                FROM term i JOIN name n ON n.term_id = i.term_id
                WHERE %s AND n.property = 'prefLabel' AND n.value = i.pref_label
        """.formatted(idPredicate);
    String unionBody = hasTextMatch && hasIdentifiers
        ? textBranch + "\n                UNION ALL\n" + identifierSelect
        : hasTextMatch ? textBranch : identifierSelect;
    return """
        WITH namesByTerm AS NOT MATERIALIZED (
          SELECT term_id, MIN(score) score, MIN(len) len, group_concat(%sname_id) ids
          FROM (%s)
          GROUP BY term_id
        ), candidates AS %s (
          SELECT m.score, m.len, m.ids, t.acronym, %s label,
                 t.has_children, t.obsolete, t.descendant_count
          FROM namesByTerm m JOIN %s t ON t.term_id = m.term_id WHERE 1%s
        )
        """.formatted(hasIdentifiers ? "DISTINCT " : "", unionBody,
            shareVocabulary ? "MATERIALIZED" : "", source.key(), source.table(), scope);
  }

  private static String labelPagesSql(String rank, String scope, String residual, PageNames names, FoldSource source,
                                      boolean shareVocabulary, boolean classVotes, boolean branchVotes,
                                      List<String> iris, @Nullable String notationQuery, boolean hasTextMatch) {
    String candidates = groupedCandidates(rank, scope, names.filter() + residual, shareVocabulary, source, iris,
        notationQuery, hasTextMatch);
    // Vocabulary counts already materialize candidates. In that case keep name ID
    // lists out of the label sort and collect them only for labels on either page.
    // Without the facet we can stream candidates directly into the groups instead.
    String selected = shareVocabulary ? """
        , selected AS MATERIALIZED (
          SELECT label, ids FROM candidates
          WHERE label IN (SELECT label FROM page WHERE label IS NOT NULL)
        )
        """ : "";
    String members = shareVocabulary ? "selected.ids" : "page.member_ids";
    // The extra rows have no member IDs. Keep them in the final ORDER BY so neither page order
    // nor the vocabulary tie-break depends on the order SQLite happens to emit UNION ALL inputs.
    String vocabulary = shareVocabulary ? """
          UNION ALL
          SELECT 2, NULL, NULL, NULL, NULL, NULL, NULL, NULL, acronym, COUNT(*)
          FROM candidates GROUP BY acronym
        """ : "";
    // Only a term contributed by the exact IRI union scores -1. Keep that group ahead
    // of live text matches even when the identifier also matches other labels via FTS.
    return candidates + """
        , folds AS MATERIALIZED (
          SELECT label, MIN(score) class_rank, MIN(obsolete) class_obsolete, MIN(len) shortest,
                 %s class_votes, %s ids, COUNT(*) terms,
                 MIN(score) FILTER (WHERE has_children = 1) branch_rank,
                 MIN(obsolete) FILTER (WHERE has_children = 1) branch_obsolete,
                 MAX(descendant_count) FILTER (WHERE has_children = 1) breadth,
                 %s branch_votes, COUNT(*) FILTER (WHERE has_children = 1) branches
          FROM candidates GROUP BY label
        ), classes AS (
          SELECT 0 kind, label, class_rank score, 0 beneath, CASE WHEN class_rank = -1 THEN -1 ELSE class_obsolete END priority,
                 shortest len, class_votes votes, ids member_ids
          FROM folds ORDER BY priority, score, len, votes DESC, %s LIMIT ? OFFSET ?
        ), roots AS (
          SELECT 1 kind, label, branch_rank score, breadth beneath, CASE WHEN branch_rank = -1 THEN -1 ELSE branch_obsolete END priority,
                 0 len, branch_votes votes, ids member_ids
          FROM folds WHERE branches > 0
          ORDER BY priority, score, beneath DESC, votes DESC, %s LIMIT ? OFFSET ?
        ), page AS (
          SELECT *, NULL vocabulary, NULL matches FROM classes
          UNION ALL SELECT *, NULL, NULL FROM roots
          %s
        ) %s, totals AS (
          SELECT SUM(terms) class_terms, COUNT(*) class_labels,
                 SUM(branches) branch_terms, COUNT(*) FILTER (WHERE branches > 0) branch_labels FROM folds
        )
        SELECT t.acronym, t.iri, t.pref_label, t.obsolete, t.replaced_by, t.has_children,
               t.descendant_count, n.property, n.lang, n.value, t.term_id, t.parent_iri, t.parent_label,
               t.definition, LOWER(t.pref_label), page.kind, totals.*, page.vocabulary, page.matches,
               t.notation AS notation
        FROM totals LEFT JOIN page ON page.label IS NOT NULL OR page.kind = 2
        %s
        LEFT JOIN json_each('[' || %s || ']') m ON true
        %s
        LEFT JOIN term t ON t.term_id = n.term_id
        WHERE page.kind IS NOT 1 OR t.has_children = 1
        ORDER BY page.kind, page.priority, page.score, page.beneath DESC, page.len,
                 page.votes DESC, %s, n.name_id, page.matches DESC, page.vocabulary
        """.formatted(classVotes ? "COUNT(DISTINCT acronym)" : "0",
            shareVocabulary ? "NULL" : "group_concat(ids)",
            branchVotes ? "COUNT(DISTINCT acronym) FILTER (WHERE has_children = 1)" : "0",
            source.order("label"), source.order("label"), vocabulary, selected,
            shareVocabulary ? "LEFT JOIN selected ON selected.label = page.label" : "",
            members, names.expansion(), source.order("page.label"));
  }

  /**
   * How well one matched name answers the query, lower being better.
   *
   * The field half of BioPortal's model, which is the half that can be reproduced without a usage
   * signal: what matched matters as much as how much of it matched. An exact hit on the served
   * label beats an exact hit on a synonym, then whole-word matches beat word prefixes,
   * and a hidden label — a vocabulary's record of a misspelling — comes last among the names worth
   * matching at all.
   *
   * Deliberately not the whole of it. The measurement behind the term-ordering item found that the
   * field boosts settle the shape of a list and not its head: a common word has far more exact
   * label matches than a page can hold, and BioPortal picks between them with a demand signal —
   * page visits — that CEDAR does not have. This orders equally-good matches by length and then
   * deterministically, and says nothing about which vocabulary deserves the top of the page.
   *
   * Whole-word predicates and their bindings are built together by {@link #matchRank}.
   */
  private static final String MATCH_RANK = """
      CASE
        WHEN n.property = 'skos:hiddenLabel' THEN 9
        WHEN n.value = ? COLLATE NOCASE AND LOWER(n.value) = ? THEN
          CASE WHEN n.property = 'prefLabel' THEN 0 WHEN n.property LIKE '%ExactSynonym' THEN 1 ELSE 2 END
        WHEN {wholeWords} THEN CASE WHEN n.property = 'prefLabel' THEN 3 ELSE 4 END
        WHEN n.value LIKE ? ESCAPE '\\' THEN CASE WHEN n.property = 'prefLabel' THEN 5 ELSE 6 END
        WHEN n.property = 'prefLabel' THEN 7
        ELSE 8
      END""";

  private record MatchRank(String sql, List<String> parameters) {}

  /** Match every complete query word in one name, including nonadjacent words and punctuation. */
  private static MatchRank matchRank(String query) {
    String needle = query.trim().toLowerCase(Locale.ROOT);
    List<String> words = SnapshotStore.searchWords(needle);
    String wordPredicate = SnapshotStore.wordForm("n.value") + " LIKE ? ESCAPE '\\'";
    List<String> predicates = new ArrayList<>();
    List<String> parameters = new ArrayList<>();
    // NOCASE and lower() both fold ASCII in SQLite. Reject unequal names before allocating
    // their lowercase text. Keep the binary check because NOCASE stops at an embedded NUL.
    parameters.add(needle);
    parameters.add(needle);
    for (String word : words) {
      String literal = "instr(' ' || lower(n.value) || ' ', ?) > 0";
      String pattern = "% " + escapeRankLike(word) + " %";
      if (word.matches("[a-z0-9]{3,}")) {
        // SQLite LIKE folds ASCII as lower() does. Check literal spaces without allocating
        // lowercase text, then normalize punctuation only for possible word endings.
        // LIKE stops at NUL, so keep the byte-length-aware literal check for that case.
        predicates.add("((' ' || n.value || ' ') LIKE ? OR ((lower(n.value) || ' ') GLOB ? AND "
            + wordPredicate + ") OR (instr(n.value, char(0)) > 0 AND " + literal + "))");
        parameters.add(pattern);
        parameters.add("*" + word + SnapshotStore.WORD_END_GLOB + "*");
        parameters.add(pattern);
        parameters.add(" " + word + " ");
      } else {
        predicates.add("(" + literal + " OR " + wordPredicate + ")");
        parameters.add(" " + word + " ");
        parameters.add(pattern);
      }
    }
    String wholeWords = predicates.isEmpty() ? "0" : "(" + String.join(" AND ", predicates) + ")";
    parameters.add(escapeRankLike(needle) + "%");
    return new MatchRank(MATCH_RANK.replace("{wholeWords}", wholeWords), List.copyOf(parameters));
  }

  private static String escapeRankLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  /** How many terms of one vocabulary a query matched. */
  public record VocabularyMatch(String acronym, int matchCount) {}

  /**
   * How many matches a query has, counted rather than inferred from a page.
   *
   * Counting stops at {@code cap}, and the cap is what makes this affordable. Counting every match
   * of a broad query is a full deduplication of the corpus: "cell" takes 3.2 seconds unbounded and
   * 40 milliseconds at ten thousand, measured 2026-08-13. A caller shows the exact number below the
   * cap and says "more than" above it, which is the honest reading either way — nobody scrolls ten
   * thousand rows, so the difference between 10,000 and 300,000 is not a difference a badge can act
   * on.
   *
   * @param distinctLabels count distinct preferred labels rather than terms — the rows a client that
   *                       collapses identical labels will actually render
   */
  public int matchCount(String query, Collection<String> acronyms, boolean distinctLabels, int cap)
      throws SQLException {
    return matchCount(query, acronyms, distinctLabels, false, cap);
  }

  /**
   * @param branchesOnly count only terms that have descendants — the branch results are the class
   *                     results filtered that way, so their count has to be filtered the same way
   */
  public int matchCount(String query, Collection<String> acronyms, boolean distinctLabels,
                        boolean branchesOnly, int cap) throws SQLException {
    if (isIdentifierQuery(query, acronyms)) {
      var page = searchLabelPage(query, acronyms, branchesOnly, 0, 1, cap, null);
      return distinctLabels ? page.labels() : page.terms();
    }
    MatchPlan plan = planFor(query, acronyms);
    String match = plan.match();
    if (match.isEmpty()) {
      return 0;
    }
    match = scopedMatch(match, acronyms);
    String selected = distinctLabels ? "DISTINCT LOWER(t.pref_label)" : "DISTINCT t.term_id";
    // The space matters: a text block drops the newline after its opening delimiter, so without it
    // the column list runs straight into FROM.
    StringBuilder inner = new StringBuilder("SELECT ").append(selected).append(" ").append("""
         FROM name_fts f
         JOIN name n ON n.name_id = f.rowid
         JOIN term t ON t.term_id = n.term_id
         WHERE name_fts MATCH ?""");
    if (branchesOnly) {
      inner.append(" AND t.has_children = 1");
    }
    if (acronyms != null && !acronyms.isEmpty()) {
      inner.append(" AND t.acronym IN (")
          .append(String.join(",", java.util.Collections.nCopies(acronyms.size(), "?")))
          .append(')');
    }
    inner.append(residualFilter(plan));
    inner.append(" LIMIT ?");
    try (PreparedStatement ps = connection().prepareStatement("SELECT COUNT(*) FROM (" + inner + ")")) {
      int p = 1;
      ps.setString(p++, match);
      if (acronyms != null) {
        for (String acronym : acronyms) {
          ps.setString(p++, acronym);
        }
      }
      if (!plan.residual().isEmpty()) {
        ps.setString(p++, String.join(" ", plan.residual()));
      }
      ps.setInt(p, cap);
      try (ResultSet rs = ps.executeQuery()) {

        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  /**
   * Which vocabularies a query landed in, and how many terms each matched, most first.
   *
   * This is the answer to "which vocabulary should this field draw from", and the query already has
   * it: a group-by over the same match. Note it is not derivable from a page of results — a page is
   * truncated and its sources are whichever happened to rank highest, which undercounts. Measured
   * 2026-08-13, "melanoma" is in 113 vocabularies where the first thousand hits come from 88.
   *
   * Unlike a result-count badge, ontology discovery cannot stop after a fixed number of terms:
   * doing so drops entire vocabularies later in index order. Both membership and counts here are
   * exact. Deduplicate the narrow term identifiers before joining their ontology records, so a
   * term found through several names needs only one record lookup. The caller pages the complete
   * ranked list; neither term nor ontology limits belong before that pagination.
   */
  public List<VocabularyMatch> vocabularyFacet(String query) throws SQLException {
    if (isIdentifierQuery(query, List.of())) {
      return java.util.Objects.requireNonNull(
          searchLabelPages(query, List.of(), 0, 1, 1, null, null, true).vocabulary());
    }
    MatchPlan plan = planFor(query, List.of());
    String match = plan.match();
    if (match.isEmpty()) {
      return List.of();
    }
    return withFoldSource(source -> vocabularyFacet(plan, source));
  }

  private List<VocabularyMatch> vocabularyFacet(MatchPlan plan, FoldSource source) throws SQLException {
    List<VocabularyMatch> out = new ArrayList<>();
    try (PreparedStatement ps = connection().prepareStatement("""
        SELECT t.acronym, COUNT(*) c FROM (
          SELECT DISTINCT n.term_id
          FROM name_fts f
          JOIN name n ON n.name_id = f.rowid
          WHERE name_fts MATCH ?"""
        + residualFilter(plan) + """
          ) matches
        JOIN %s t ON t.term_id = matches.term_id
        GROUP BY t.acronym
        ORDER BY c DESC, t.acronym""".formatted(source.table()))) {
      int p = 1;
      ps.setString(p++, scopedMatch(plan.match(), List.of()));
      if (!plan.residual().isEmpty()) {
        ps.setString(p++, String.join(" ", plan.residual()));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new VocabularyMatch(rs.getString(1), rs.getInt(2)));
        }
      }
    }
    return out;
  }

  /** Streaming visitor over every indexed term for offline ranking signal extraction. */
  @FunctionalInterface
  public interface TermRowConsumer {
    void accept(String acronym, String iri, boolean obsolete, boolean hasDefinition);
  }

  /**
   * Streams every row in {@code term} once without buffering the full corpus in memory.
   */
  public long scanTerms(TermRowConsumer consumer) throws SQLException {
    long count = 0;
    try (Statement st = connection().createStatement();
         ResultSet rs = st.executeQuery("""
             SELECT acronym, iri, obsolete,
                    CASE WHEN definition IS NOT NULL AND TRIM(definition) != '' THEN 1 ELSE 0 END
             FROM term""")) {
      while (rs.next()) {
        consumer.accept(rs.getString(1), rs.getString(2), rs.getInt(3) != 0, rs.getInt(4) != 0);
        count++;
      }
    }
    return count;
  }

  /**
   * The single token standing for an ontology in the index, which is its acronym hex-encoded.
   *
   * Encoded rather than written out because the tokenizer splits on punctuation and 191 acronyms
   * carry some, so `RH-MESH` written plainly would answer a search scoped to `MESH`. Stripping the
   * punctuation collides COVID-19 with COVID19, and those hold different terms.
   */
  static String ontToken(String acronym) {
    StringBuilder out = new StringBuilder("o");
    for (byte b : acronym.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
      out.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
    }
    return out.toString();
  }

  /**
   * The match expression, narrowed to the ontologies asked for where the index can carry the scope.
   *
   * Kept beside the SQL acronym filter rather than replacing it. The filter is then reached with the
   * rows already narrowed, so it costs nothing, and an index without the column still answers the
   * scope correctly through it alone.
   */
  private String scopedMatch(String match, Collection<String> acronyms) throws SQLException {
    if (match.isEmpty()) {
      return match;
    }
    if (acronyms == null || acronyms.isEmpty() || !scopesInIndex()) {
      return "value: (" + match + ")";
    }
    // A serving allowlist commonly includes almost the entire corpus. OR-ing a thousand ontology
    // postings makes a broad text query walk nearly every name. Subtract the smaller complement
    // instead; the SQL acronym filter remains authoritative in either plan.
    boolean exclude = acronyms.size() > indexedOntologyCount() / 2;
    if (exclude) {
      var omitted = new java.util.LinkedHashSet<>(indexedVersions().keySet());
      omitted.removeAll(acronyms);
      if (omitted.isEmpty()) {
        return "value: (" + match + ")";
      }
      acronyms = omitted;
    }
    StringBuilder scope = new StringBuilder();
    for (String acronym : acronyms) {
      if (!scope.isEmpty()) {
        scope.append(" OR ");
      }
      scope.append(ontToken(acronym));
    }
    return exclude ? "value: (" + match + ") NOT ont: (" + scope + ")"
        : "ont: (" + scope + ") AND value: (" + match + ")";
  }

  /** Whether this index carries the ontology alongside the text, so a scope can narrow the match. */
  private boolean scopesInIndex() throws SQLException {
    if (scopedIndex == null) {
      try (Statement st = connection().createStatement()) {
        scopedIndex = hasColumn(st, "name_fts", "ont");
      }
    }
    return scopedIndex;
  }

  /** Cached: an index predating the scoped column filters after the match, as it always did. */
  private @Nullable Boolean scopedIndex;

  /**
   * Turns typed text into an FTS5 MATCH expression via {@link #toMatchPlan(String)}: retained
   * tokens are quoted and prefix-matched (short tokens may be held back when a selective token
   * drives the query).
   *
   * Quoting is not cosmetic. FTS5's query language reads bare {@code -}, {@code *}, {@code "},
   * {@code (}, {@code :} and {@code OR} as syntax, and an ontology search is full of them — "type-2
   * diabetes" would otherwise parse as a NOT.
   */
  static String toPrefixMatch(String query) {
    return toMatchPlan(query).match();
  }

  /**
   * The tokens a query contributes to the index, folded and split the way the index splits them.
   */
  static List<String> matchTokens(String query) {
    if (query == null) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (String token : fold(query).trim().split("\\s+")) {
      String cleaned = token.replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
      if (cleaned.isEmpty()) {
        continue;
      }
      out.addAll(Arrays.asList(cleaned.split("\\s+")));
    }
    return out;
  }

  /**
   * Folds text as the index's tokenizer does: lower case, and a Latin letter without its diacritics.
   *
   * The index is built with {@code unicode61 remove_diacritics 2}, which reduces a letter to its
   * ASCII base where it has one and leaves the letters of other scripts as they are. A held-back
   * token is compared with a name here and not by the index, so the two have to fold alike: without
   * this, "e" held back from "e coli" refused "échoendoscopie colique", which the index matches.
   */
  static String fold(String text) {
    String lower = text.toLowerCase(Locale.ROOT);
    int plain = 0;
    while (plain < lower.length() && lower.charAt(plain) < 0x80) {
      plain++;
    }
    if (plain == lower.length()) {
      return lower;
    }
    StringBuilder out = new StringBuilder(lower.length());
    out.append(lower, 0, plain);
    for (int i = plain; i < lower.length(); ) {
      int codePoint = lower.codePointAt(i);
      i += Character.charCount(codePoint);
      if (codePoint < 0x80) {
        out.append((char) codePoint);
      } else if (!isRemovedMark(codePoint)) {
        out.appendCodePoint(foldLetter(codePoint));
      }
    }
    return out.toString();
  }

  /** The combining marks the tokenizer removes from a token. It ends the token at any other mark. */
  private static boolean isRemovedMark(int codePoint) {
    if (codePoint < 0x300 || codePoint > 0x331) {
      return false;
    }
    int bit = codePoint - 0x300;
    return bit < 32 ? (0x08029FDF & (1 << bit)) != 0 : (0x000361F8 & (1 << (bit - 32))) != 0;
  }

  private static int foldLetter(int codePoint) {
    switch (codePoint) {
      case 0x00B5: return 0x03BC; // the micro sign, which the tokenizer reads as mu
      case 0x017F: return 's';    // long s
      case 0x01E1: return codePoint; // the one Latin letter whose diacritics the tokenizer keeps
      case 0x03C2: return 0x03C3; // final sigma, and the symbol forms of six Greek letters
      case 0x03D0: return 0x03B2;
      case 0x03D1: return 0x03B8;
      case 0x03D5: return 0x03C6;
      case 0x03D6: return 0x03C0;
      case 0x03F0: return 0x03BA;
      case 0x03F1: return 0x03C1;
      case 0x03F5: return 0x03B5;
      default:
        String decomposed = Normalizer.normalize(Character.toString(codePoint), Normalizer.Form.NFD);
        char base = decomposed.charAt(0) == 0x017F ? 's' : decomposed.charAt(0);
        return decomposed.length() > 1 && base >= 'a' && base <= 'z' ? base : codePoint;
    }
  }

  private static String prefixExpr(List<String> tokens) {
    StringBuilder out = new StringBuilder();
    for (String token : tokens) {
      if (!out.isEmpty()) {
        out.append(' ');
      }
      out.append('"').append(token).append("\"*");
    }
    return out.toString();
  }

  /**
   * How a query is put to the index: an FTS expression, and the tokens held back from it.
   *
   * A token of one or two characters prefix-matched against the whole index is not a search, it is
   * most of the index: {@code "d"*} reaches seven million names where {@code "mannitol"*} reaches
   * 2,398. Punctuation makes those tokens without anyone typing them, since the index splits on it,
   * so "D-mannitol" asks for {@code "d"* "mannitol"*} and pays for the first. Chemical and strain
   * names are built out of exactly these fragments, which is why adding a term to such a query used
   * to make it slower rather than faster.
   *
   * Holding those tokens back and applying them to the matched names afterwards costs nothing when
   * something else can carry the match, and everything when nothing can: dropping "ca" from
   * "cell ca" leaves {@code "cell"*} to walk a million names alone. So the exchange is made only
   * when a token is long enough to be selective on its own, which leaves every query that has no
   * such token exactly as it was. Measured over 300 labels drawn from six ontologies, the plans
   * agree with the unconditional form on all 300 and take a third of the time.
   *
   * A single letter can be held back more often than that rule allows. A possessive leaves one,
   * since the index splits on the apostrophe, and "Crohn's disease" put whole to the index walks
   * every name with a token beginning with s: 1.5 s within one ontology, and 23 ms with "s" held
   * back. The exchange still fails when the word that remains is common. "t cell" put to the whole
   * corpus takes 1.7 s, and about 7 s with "t" held back, because "cell" alone reaches more than a
   * million names and each is read to be checked. So {@link #planFor} holds a single letter back
   * only while the rest of the query matches few names in the scope asked for, which one count
   * against the index decides. Measured over 453 queries drawn from six ontologies, every plan
   * returned the page, the counts and the vocabulary list of the unconditional form.
   */
  record MatchPlan(String match, List<String> residual) {}

  /** Shorter than this, a prefix match is broad enough to dominate the query it appears in. */
  private static final int MIN_SELECTIVE_LENGTH = 3;

  /** Long enough that a prefix match on it can carry a query by itself. */
  private static final int DRIVING_LENGTH = 8;

  /**
   * The most names a held-back single letter is checked against.
   *
   * A token held back is checked against every name the rest of the query matches, and each check
   * reads the name's row. Up to this many rows that costs less than the index pays to intersect a
   * single letter. Past it the index is faster, so the query is put to it whole.
   */
  static final int RESIDUAL_ROW_LIMIT = 50_000;

  private int residualRowLimit = RESIDUAL_ROW_LIMIT;

  /**
   * Whether an expression matches few enough names, by expression. The answer decides how fast a
   * query runs and never what it returns, so one that the corpus has since outgrown is harmless.
   */
  private final Map<String, Boolean> matchesFew = Collections.synchronizedMap(
      new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
          return size() > 4096;
        }
      });

  void residualRowLimit(int limit) {
    residualRowLimit = limit;
    matchesFew.clear();
  }

  static MatchPlan toMatchPlan(String query) {
    return toMatchPlan(query, false);
  }

  /**
   * @param singleLetters also hold a one-letter token back when a token of at least
   *                      {@link #MIN_SELECTIVE_LENGTH} characters remains, whatever its length
   */
  static MatchPlan toMatchPlan(String query, boolean singleLetters) {
    List<String> tokens = matchTokens(query);
    if (tokens.isEmpty()) {
      return new MatchPlan("", List.of());
    }
    boolean canDrive = tokens.stream().anyMatch(t -> t.length() >= DRIVING_LENGTH);
    boolean canCarry = tokens.stream().anyMatch(t -> t.length() >= MIN_SELECTIVE_LENGTH);
    java.util.function.Predicate<String> isHeld = t -> t.length() < MIN_SELECTIVE_LENGTH
        && (canDrive || (singleLetters && t.length() == 1 && canCarry));
    List<String> held = tokens.stream().filter(isHeld).toList();
    if (held.isEmpty()) {
      return new MatchPlan(prefixExpr(tokens), List.of());
    }
    return new MatchPlan(prefixExpr(tokens.stream().filter(isHeld.negate()).toList()), held);
  }

  /**
   * The plan for a query in a scope.
   *
   * A query with a long token is planned by its tokens alone. One without is also planned with its
   * single letters held back, and that plan is used while the names left for them to be checked
   * against stay within {@link #RESIDUAL_ROW_LIMIT}. The count is of the scope asked for, so the
   * same query can be held back within one ontology and put whole to the corpus.
   */
  MatchPlan planFor(String query, Collection<String> acronyms) throws SQLException {
    MatchPlan settled = toMatchPlan(query, false);
    MatchPlan selective = toMatchPlan(query, true);
    if (selective.equals(settled)) {
      return settled;
    }
    String scoped = scopedMatch(selective.match(), acronyms);
    Boolean few = matchesFew.get(scoped);
    if (few == null) {
      few = matchesAtMost(scoped, residualRowLimit);
      matchesFew.put(scoped, few);
    }
    return few ? selective : settled;
  }

  private boolean matchesAtMost(String scopedMatch, int limit) throws SQLException {
    try (PreparedStatement ps = connection().prepareStatement(
        "SELECT COUNT(*) FROM (SELECT rowid FROM name_fts WHERE name_fts MATCH ? LIMIT ?)")) {
      ps.setString(1, scopedMatch);
      ps.setInt(2, limit + 1);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) <= limit;
      }
    }
  }

  /**
   * Whether a matched name also carries the tokens the plan held back, by the rule the index would
   * have applied to them: some token of the name begins with each of them.
   */
  static boolean carriesResidual(String value, List<String> residual) {
    if (residual.isEmpty()) {
      return true;
    }
    if (value == null) {
      return false;
    }
    List<String> tokens = matchTokens(value);
    for (String held : residual) {
      boolean found = false;
      for (String token : tokens) {
        if (token.startsWith(held)) {
          found = true;
          break;
        }
      }
      if (!found) {
        return false;
      }
    }
    return true;
  }

  public void setBusyTimeoutMillis(int millis) throws SQLException {
    try (Statement st = connection().createStatement()) {
      st.executeUpdate("PRAGMA busy_timeout = " + millis);
    }
  }

  /** Bulk-load cache sizing without sacrificing rollback or crash recovery of an existing index. */
  public void applyBulkLoadPragmas() throws SQLException {
    try (Statement st = connection().createStatement()) {
      st.executeUpdate("PRAGMA journal_mode = DELETE");
      st.executeUpdate("PRAGMA synchronous = FULL");
      st.executeUpdate("PRAGMA cache_size = -200000");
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
