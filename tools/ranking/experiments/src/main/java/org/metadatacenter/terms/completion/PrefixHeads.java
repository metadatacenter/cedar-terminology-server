package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Offline, one-generation experiment. Materialize complete groups for selected literal
 * prefixes using the serving ranker. Never infer an extension or a subset from a truncated
 * list. A miss means the caller must use regular search. No pagination or count contract.
 */
final class PrefixHeads implements AutoCloseable {
  static final List<String> TYPES = List.of("class", "branch");
  static final int DEPTH = 25;
  static final ObjectMapper JSON = new ObjectMapper();
  private final Connection db;
  private boolean sealed;

  record Member(String kind, String system, String acronym, String version, String iri, String label,
                String matchType, boolean obsolete, Boolean imported, String authority,
                List<SearchResponse.MatchedLabel> matchedLabels) {}
  record Group(String labelKey, List<Member> members) {}
  record Suggestions(List<Group> classes, List<Group> branches) {}
  private record Source(String system, String acronym) {}

  PrefixHeads(Path path) throws Exception {
    // No public reopen operation. A previous experiment's store must never answer a new run.
    Files.createFile(path);
    db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
    try (var stmt = db.createStatement()) {
      db.setAutoCommit(false);
      stmt.execute("CREATE TABLE prefix(q TEXT PRIMARY KEY, classes INTEGER NOT NULL, branches INTEGER NOT NULL)");
      stmt.execute("""
          CREATE TABLE head(q TEXT NOT NULL, kind TEXT NOT NULL, pos INTEGER NOT NULL, members BLOB NOT NULL,
            PRIMARY KEY(q,kind,pos)) WITHOUT ROWID
          """);
    } catch (SQLException e) {
      db.close();
      throw e;
    }
  }

  // ASCII lower mirrors SQLite LOWER in the index. Do not merge distinct non-ASCII groups.
  static String labelKey(String label) {
    StringBuilder out = new StringBuilder(label.length());
    for (int i = 0; i < label.length(); i++) {
      char ch = label.charAt(i);
      out.append(ch >= 'A' && ch <= 'Z' ? (char) (ch + 32) : ch);
    }
    return out.toString();
  }

  static Suggestions project(SearchResponse response) {
    var releases = new HashMap<Source, SearchResponse.SourceBlock>();
    for (var source : response.sources()) {
      if (source.version() == null || source.version().id() == null || !"local".equals(source.served())) {
        throw new IllegalStateException("Missing or nonlocal release for " + source.sourceAcronym());
      }
      var key = new Source(source.sourceSystem(), source.sourceAcronym());
      if (releases.put(key, source) != null) throw new IllegalStateException("Duplicate source " + key);
    }
    return new Suggestions(groups(response, "class", releases), groups(response, "branch", releases));
  }

  private static List<Group> groups(SearchResponse response, String type, Map<Source, SearchResponse.SourceBlock> releases) {
    var result = new ArrayList<Group>();
    for (var hit : response.results().get(type).collection()) {
      var release = releases.get(new Source(hit.sourceSystem(), hit.sourceAcronym()));
      if (release == null || !type.equals(hit.type())) throw new IllegalStateException("Unbound hit");
      Member member;
      if (hit instanceof SearchResponse.ClassHit c) {
        member = new Member(type, hit.sourceSystem(), hit.sourceAcronym(), release.version().id(), c.termIri(), c.termLabel(),
            c.matchType(), c.obsolete(), c.imported(), release.authority(), c.matchedLabels());
      } else if (hit instanceof SearchResponse.BranchHit b) {
        member = new Member(type, hit.sourceSystem(), hit.sourceAcronym(), release.version().id(), b.termBaseIri(), b.termBaseLabel(),
            b.matchType(), b.obsolete(), b.imported(), release.authority(), b.matchedLabels());
      } else {
        throw new IllegalStateException("Unsupported suggestion type " + type);
      }
      String key = labelKey(member.label());
      if (result.isEmpty() || !result.get(result.size() - 1).labelKey().equals(key)) {
        result.add(new Group(key, new ArrayList<>()));
      }
      result.get(result.size() - 1).members().add(member);
    }
    return result;
  }

  void add(String query, Suggestions suggestions) throws SQLException, IOException {
    if (sealed || query.isBlank()) throw new IllegalArgumentException("Only nonempty build keys");
    try (var p = db.prepareStatement("INSERT INTO prefix VALUES(?,?,?)")) {
      p.setString(1, query);
      p.setInt(2, suggestions.classes().size());
      p.setInt(3, suggestions.branches().size());
      p.executeUpdate();
    }
    write(query, "class", suggestions.classes());
    write(query, "branch", suggestions.branches());
  }

  private void write(String query, String kind, List<Group> groups) throws SQLException, IOException {
    if (groups.size() > DEPTH) throw new IllegalArgumentException("Unexpected group limit");
    try (var p = db.prepareStatement("INSERT INTO head VALUES(?,?,?,?)")) {
      int ordinal = 0;
      for (Group group : groups) {
        p.setString(1, query);
        p.setString(2, kind);
        p.setInt(3, ordinal++);
        p.setBytes(4, JSON.writeValueAsBytes(group));
        p.executeUpdate();
      }
    }
  }

  void seal() throws SQLException {
    db.commit();
    try (var statement = db.createStatement()) {
      statement.execute("PRAGMA query_only=ON");
    }
    sealed = true;
  }

  Optional<Suggestions> lookup(SearchRequest r) throws SQLException, IOException {
    if (!sealed || !TYPES.equals(r.types()) || (r.sources() != null && !r.sources().isEmpty())
        || r.lang() != null || Boolean.TRUE.equals(r.includeVersions()) || r.ontologyOrder() != null
        || (r.offset() != null && r.offset() != 0) || r.limit() == null
        || (r.limit() != 10 && r.limit() != DEPTH)) return Optional.empty();
    try (var p = db.prepareStatement("SELECT classes,branches FROM prefix WHERE q=?")) {
      p.setString(1, r.query());
      try (var rs = p.executeQuery()) {
        if (!rs.next()) return Optional.empty();
        return Optional.of(new Suggestions(read(r, "class", rs.getInt(1)), read(r, "branch", rs.getInt(2))));
      }
    }
  }

  private List<Group> read(SearchRequest r, String kind, int size) throws SQLException, IOException {
    try (var p = db.prepareStatement("SELECT members FROM head WHERE q=? AND kind=? ORDER BY pos LIMIT ?")) {
      p.setString(1, r.query());
      p.setString(2, kind);
      p.setInt(3, r.limit());
      List<Group> groups = new ArrayList<>();
      try (var rs = p.executeQuery()) {
        while (rs.next()) groups.add(JSON.readValue(rs.getBytes(1), Group.class));
      }
      if (groups.size() != Math.min(size, r.limit())) throw new IOException("Incomplete groups");
      return groups;
    }
  }

  @Override public void close() throws SQLException {
    db.close();
  }
}
