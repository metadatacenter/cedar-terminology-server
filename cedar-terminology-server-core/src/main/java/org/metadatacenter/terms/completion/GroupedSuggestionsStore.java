package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.Manifest;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SuggestionGroup;
import org.metadatacenter.terms.search.SearchRequest;
import org.sqlite.SQLiteOpenMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Single-generation, immutable, read-only SQLite store for grouped completion suggestions.
 *
 * <p>Uses a strictly bounded pool of read-only connections (no {@link ThreadLocal} retention and
 * no unbounded connection growth). Once closed, every read is refused with
 * {@link IllegalStateException} without opening a new connection.
 */
public final class GroupedSuggestionsStore implements AutoCloseable {

  public static final int DEFAULT_MAX_CONNECTIONS = 16;
  public static final int HARD_MAX_CONNECTIONS = 64;
  private static final int BUSY_TIMEOUT_MS = 2_000;

  static final String META_SCHEMA_VERSION = "schema_version";
  static final String META_FORMAT = "format";
  static final String META_GENERATION_ID = "generation_id";
  static final String META_CONTEXT_DIGEST = "context_digest";
  static final String META_PAYLOAD_DIGEST = "payload_digest";
  static final String META_MATERIALIZED_QUERIES = "materialized_queries";
  static final String META_UNSUPPORTED_QUERIES = "unsupported_queries";

  private static final ObjectMapper JSON = new ObjectMapper();

  private final Path file;
  private final String jdbcUrl;
  private final int maxConnections;
  private final ArrayBlockingQueue<Connection> idle;
  private final AtomicInteger created = new AtomicInteger(0);
  private final AtomicInteger openConnections = new AtomicInteger(0);
  private final AtomicInteger peakConnections = new AtomicInteger(0);
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final Object closeLock = new Object();

  /** Complete ordered class and branch suggestion groups read from a verified generation. */
  public record LookupResult(List<SuggestionGroup> classes, List<SuggestionGroup> branches) {}

  /** Raised when the persisted SQLite artifact fails schema, checksum, or row integrity checks. */
  public static final class CorruptArtifactException extends IOException {
    public CorruptArtifactException(String message) {
      super(message);
    }

    public CorruptArtifactException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private GroupedSuggestionsStore(Path file, int maxConnections) throws SQLException {
    if (maxConnections < 1 || maxConnections > HARD_MAX_CONNECTIONS) {
      throw new IllegalArgumentException("maxConnections must be between 1 and " + HARD_MAX_CONNECTIONS);
    }
    this.file = file.toAbsolutePath().normalize();
    this.jdbcUrl = "jdbc:sqlite:" + this.file + "?open_mode=" + SQLiteOpenMode.READONLY.flag;
    this.maxConnections = maxConnections;
    this.idle = new ArrayBlockingQueue<>(maxConnections);

    // Eagerly open the first read-only connection so unreadable/non-SQLite files fail fast.
    Connection first = openReadOnlyConnection();
    this.created.set(1);
    this.openConnections.set(1);
    this.peakConnections.set(1);
    this.idle.add(first);
  }

  public static GroupedSuggestionsStore openReadOnly(Path file) throws SQLException {
    return openReadOnly(file, DEFAULT_MAX_CONNECTIONS);
  }

  public static GroupedSuggestionsStore openReadOnly(Path file, int maxConnections) throws SQLException {
    if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
      throw new SQLException("Grouped suggestions artifact is missing or unreadable: " + file);
    }
    return new GroupedSuggestionsStore(file, maxConnections);
  }

  /**
   * Performs full schema, SQLite {@code PRAGMA quick_check}, metadata cross-check, and canonical
   * payload-digest verification against {@code manifest}. Intended to run off the request thread.
   */
  public void verifyIntegrity(Manifest manifest, boolean deserializeAllBlobs)
      throws SQLException, IOException {
    Connection conn = borrowConnection();
    try {
      try (Statement st = conn.createStatement();
           ResultSet rs = st.executeQuery("PRAGMA quick_check")) {
        if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1)) || rs.next()) {
          throw new CorruptArtifactException("SQLite PRAGMA quick_check failed for " + file);
        }
      }
      Map<String, String> meta = readMeta(conn);
      requireMeta(meta, META_SCHEMA_VERSION, Integer.toString(manifest.schemaVersion()));
      requireMeta(meta, META_FORMAT, manifest.format());
      requireMeta(meta, META_GENERATION_ID, manifest.generationId());
      requireMeta(meta, META_CONTEXT_DIGEST, manifest.servingContext().contextDigest());
      requireMeta(meta, META_PAYLOAD_DIGEST, manifest.payloadDigest());
      requireMeta(meta, META_MATERIALIZED_QUERIES, Integer.toString(manifest.counters().materializedQueries()));
      requireMeta(meta, META_UNSUPPORTED_QUERIES, Integer.toString(manifest.counters().unsupportedQueries()));

      MessageDigest payloadMd = ServingContextFingerprint.sha256();
      Map<String, QueryRow> entries = new HashMap<>();
      int readyCount = 0;
      int unsupportedCount = 0;
      try (Statement st = conn.createStatement();
           ResultSet rs = st.executeQuery(
               "SELECT q, status, reason, class_groups, branch_groups, has_window_10 FROM query_entry ORDER BY q")) {
        while (rs.next()) {
          String q = rs.getString(1);
          String status = rs.getString(2);
          String reason = rs.getString(3);
          int classGroups = rs.getInt(4);
          int branchGroups = rs.getInt(5);
          int hasWindow10 = rs.getInt(6);
          if (q == null || status == null) {
            throw new CorruptArtifactException("Null query_entry key or status");
          }
          if (GroupedSuggestionsContract.STATUS_READY.equals(status)) {
            if (classGroups < 0 || classGroups > GroupedSuggestionsContract.MAX_GROUP_DEPTH
                || branchGroups < 0 || branchGroups > GroupedSuggestionsContract.MAX_GROUP_DEPTH
                || (hasWindow10 != 0 && hasWindow10 != 1)) {
              throw new CorruptArtifactException("Out-of-range group counts for query: " + q);
            }
            readyCount++;
          } else if (GroupedSuggestionsContract.STATUS_UNSUPPORTED.equals(status)) {
            if (classGroups != 0 || branchGroups != 0 || hasWindow10 != 0) {
              throw new CorruptArtifactException("Unsupported query carries non-zero group counts: " + q);
            }
            unsupportedCount++;
          } else {
            throw new CorruptArtifactException("Unknown query_entry status: " + status);
          }
          entries.put(q, new QueryRow(status, classGroups, branchGroups, hasWindow10 == 1));
          updateQueryEntryDigest(payloadMd, q, status, reason, classGroups, branchGroups, hasWindow10);
        }
      }
      if (readyCount != manifest.counters().materializedQueries()
          || unsupportedCount != manifest.counters().unsupportedQueries()) {
        throw new CorruptArtifactException("query_entry counts disagree with manifest");
      }

      Map<String, Integer> observedCounts = new HashMap<>();
      try (Statement st = conn.createStatement();
           ResultSet rs = st.executeQuery(
               "SELECT q, kind, window, pos, members FROM head ORDER BY q, kind, window, pos")) {
        while (rs.next()) {
          String q = rs.getString(1);
          String kind = rs.getString(2);
          int window = rs.getInt(3);
          int pos = rs.getInt(4);
          byte[] blob = rs.getBytes(5);
          QueryRow entry = entries.get(q);
          if (entry == null || !GroupedSuggestionsContract.STATUS_READY.equals(entry.status())) {
            throw new CorruptArtifactException("Orphan or unsupported head row for query: " + q);
          }
          if (!SearchRequest.TYPE_CLASS.equals(kind) && !SearchRequest.TYPE_BRANCH.equals(kind)) {
            throw new CorruptArtifactException("Invalid head kind: " + kind);
          }
          if (window != GroupedSuggestionsContract.LIMIT_LARGE
              && !(window == GroupedSuggestionsContract.LIMIT_SMALL && entry.hasWindow10())) {
            throw new CorruptArtifactException("Unexpected head window " + window + " for query: " + q);
          }
          if (blob == null || blob.length == 0) {
            throw new CorruptArtifactException("Empty members blob for query: " + q);
          }
          String counterKey = q + "\0" + kind + "\0" + window;
          int expectedPos = observedCounts.getOrDefault(counterKey, 0);
          if (pos != expectedPos) {
            throw new CorruptArtifactException("Non-contiguous head ordinal for " + q + " " + kind);
          }
          observedCounts.put(counterKey, expectedPos + 1);
          if (deserializeAllBlobs) {
            SuggestionGroup group = JSON.readValue(blob, SuggestionGroup.class);
            if (group == null || group.labelKey() == null || group.members() == null || group.members().isEmpty()) {
              throw new CorruptArtifactException("Invalid SuggestionGroup blob for query: " + q);
            }
          }
          updateHeadRowDigest(payloadMd, q, kind, window, pos, blob);
        }
      }

      for (var entry : entries.entrySet()) {
        QueryRow row = entry.getValue();
        if (!GroupedSuggestionsContract.STATUS_READY.equals(row.status())) {
          continue;
        }
        String q = entry.getKey();
        int actualClasses = observedCounts.getOrDefault(
            q + "\0" + SearchRequest.TYPE_CLASS + "\0" + GroupedSuggestionsContract.LIMIT_LARGE, 0);
        int actualBranches = observedCounts.getOrDefault(
            q + "\0" + SearchRequest.TYPE_BRANCH + "\0" + GroupedSuggestionsContract.LIMIT_LARGE, 0);
        if (actualClasses != row.classGroups() || actualBranches != row.branchGroups()) {
          throw new CorruptArtifactException("Incomplete head rows for query: " + q);
        }
        if (row.hasWindow10()) {
          int w10Classes = observedCounts.getOrDefault(
              q + "\0" + SearchRequest.TYPE_CLASS + "\0" + GroupedSuggestionsContract.LIMIT_SMALL, 0);
          int w10Branches = observedCounts.getOrDefault(
              q + "\0" + SearchRequest.TYPE_BRANCH + "\0" + GroupedSuggestionsContract.LIMIT_SMALL, 0);
          if (w10Classes != Math.min(row.classGroups(), GroupedSuggestionsContract.LIMIT_SMALL)
              || w10Branches != Math.min(row.branchGroups(), GroupedSuggestionsContract.LIMIT_SMALL)) {
            throw new CorruptArtifactException("Incomplete window-10 head rows for query: " + q);
          }
        }
      }

      String actualDigest = ServingContextFingerprint.hex(payloadMd);
      if (!manifest.payloadDigest().equals(actualDigest)) {
        throw new CorruptArtifactException(
            "Payload digest mismatch: expected " + manifest.payloadDigest() + ", got " + actualDigest);
      }
    } finally {
      releaseConnection(conn);
    }
  }

  /**
   * Looks up one exact literal query at a supported window ({@code 10} or {@code 25}).
   *
   * @throws IllegalStateException if this store has been closed
   */
  public Optional<LookupResult> lookup(String query, int limit) throws SQLException, IOException {
    if (!GroupedSuggestionsContract.ALLOWED_LIMIT_SET.contains(limit)) {
      return Optional.empty();
    }
    Connection conn;
    try {
      conn = borrowConnection();
    } catch (java.sql.SQLTimeoutException busy) {
      return Optional.empty();
    }
    try {
      String status;
      int classTotal;
      int branchTotal;
      boolean hasWindow10;
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT status, class_groups, branch_groups, has_window_10 FROM query_entry WHERE q = ?")) {
        ps.setString(1, query);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return Optional.empty();
          }
          status = rs.getString(1);
          classTotal = rs.getInt(2);
          branchTotal = rs.getInt(3);
          hasWindow10 = rs.getInt(4) == 1;
        }
      }
      if (!GroupedSuggestionsContract.STATUS_READY.equals(status)) {
        return Optional.empty();
      }
      int expectedClasses = Math.min(classTotal, limit);
      int expectedBranches = Math.min(branchTotal, limit);
      if (expectedClasses == 0 && expectedBranches == 0) {
        return Optional.of(new LookupResult(List.of(), List.of()));
      }
      int window = (limit == GroupedSuggestionsContract.LIMIT_SMALL && hasWindow10)
          ? GroupedSuggestionsContract.LIMIT_SMALL
          : GroupedSuggestionsContract.LIMIT_LARGE;
      List<SuggestionGroup> classes = new ArrayList<>(expectedClasses);
      List<SuggestionGroup> branches = new ArrayList<>(expectedBranches);
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT kind, pos, members FROM head WHERE q = ? AND window = ? AND pos < ? ORDER BY kind, pos")) {
        ps.setString(1, query);
        ps.setInt(2, window);
        ps.setInt(3, limit);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String kind = rs.getString(1);
            int pos = rs.getInt(2);
            byte[] blob = rs.getBytes(3);
            if (blob == null) {
              throw new CorruptArtifactException("Null members blob for query: " + query);
            }
            SuggestionGroup group = JSON.readValue(blob, SuggestionGroup.class);
            if (SearchRequest.TYPE_CLASS.equals(kind)) {
              if (pos != classes.size()) {
                throw new CorruptArtifactException("Non-contiguous class group ordinal for query: " + query);
              }
              classes.add(group);
            } else if (SearchRequest.TYPE_BRANCH.equals(kind)) {
              if (pos != branches.size()) {
                throw new CorruptArtifactException("Non-contiguous branch group ordinal for query: " + query);
              }
              branches.add(group);
            } else {
              throw new CorruptArtifactException("Unexpected kind in head row: " + kind);
            }
          }
        }
      }
      if (classes.size() != expectedClasses || branches.size() != expectedBranches) {
        throw new CorruptArtifactException("Incomplete suggestion groups for query: " + query);
      }
      return Optional.of(new LookupResult(List.copyOf(classes), List.copyOf(branches)));
    } finally {
      releaseConnection(conn);
    }
  }

  public int openConnectionCount() {
    return openConnections.get();
  }

  public int peakConnectionCount() {
    return peakConnections.get();
  }

  public boolean isClosed() {
    return closed.get();
  }

  public Path file() {
    return file;
  }

  @Override
  public void close() throws SQLException {
    List<Connection> toClose = new ArrayList<>();
    synchronized (closeLock) {
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      idle.drainTo(toClose);
    }
    SQLException first = null;
    for (Connection conn : toClose) {
      try {
        conn.close();
      } catch (SQLException e) {
        if (first == null) {
          first = e;
        }
      } finally {
        openConnections.decrementAndGet();
        created.decrementAndGet();
      }
    }
    if (first != null) {
      throw first;
    }
  }

  private Connection borrowConnection() throws SQLException {
    if (closed.get()) {
      throw closedException();
    }
    Connection conn = idle.poll();
    if (conn != null) {
      if (closed.get()) {
        discardConnection(conn);
        throw closedException();
      }
      return conn;
    }
    while (true) {
      if (closed.get()) {
        throw closedException();
      }
      int current = created.get();
      if (current >= maxConnections) {
        break;
      }
      if (created.compareAndSet(current, current + 1)) {
        Connection fresh = null;
        try {
          fresh = openReadOnlyConnection();
        } catch (SQLException | RuntimeException e) {
          created.decrementAndGet();
          closeQuietly(fresh);
          throw e;
        }
        synchronized (closeLock) {
          if (closed.get()) {
            created.decrementAndGet();
            closeQuietly(fresh);
            throw closedException();
          }
          int open = openConnections.incrementAndGet();
          peakConnections.accumulateAndGet(open, Math::max);
        }
        return fresh;
      }
    }
    if (!closed.get()) {
      try {
        Connection waited = idle.poll(50, TimeUnit.MILLISECONDS);
        if (waited == null) throw new java.sql.SQLTimeoutException("Suggestions reader busy");
        if (closed.get()) {
          discardConnection(waited);
          throw closedException();
        }
        return waited;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new SQLException("Interrupted while waiting for a grouped suggestions connection", e);
      }
    }
    throw closedException();
  }

  private void releaseConnection(Connection conn) {
    boolean discard = false;
    synchronized (closeLock) {
      if (closed.get() || !idle.offer(conn)) {
        discard = true;
      }
    }
    if (discard) {
      discardConnection(conn);
    }
  }

  private void discardConnection(Connection conn) {
    closeQuietly(conn);
    openConnections.decrementAndGet();
    created.decrementAndGet();
  }

  private Connection openReadOnlyConnection() throws SQLException {
    Connection conn = DriverManager.getConnection(jdbcUrl);
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA query_only = ON");
      st.execute("PRAGMA busy_timeout = " + BUSY_TIMEOUT_MS);
    } catch (SQLException | RuntimeException e) {
      closeQuietly(conn);
      throw e;
    }
    return conn;
  }

  private IllegalStateException closedException() {
    return new IllegalStateException("The grouped suggestions store at " + file + " is closed");
  }

  private static void closeQuietly(@Nullable Connection conn) {
    if (conn == null) {
      return;
    }
    try {
      conn.close();
    } catch (SQLException ignored) {
      // Best-effort cleanup on close/discard.
    }
  }

  private static Map<String, String> readMeta(Connection conn) throws SQLException {
    Map<String, String> out = new HashMap<>();
    try (Statement st = conn.createStatement();
         ResultSet rs = st.executeQuery("SELECT key, value FROM meta")) {
      while (rs.next()) {
        out.put(rs.getString(1), rs.getString(2));
      }
    }
    return out;
  }

  private static void requireMeta(Map<String, String> meta, String key, String expected)
      throws CorruptArtifactException {
    String actual = meta.get(key);
    if (!expected.equals(actual)) {
      throw new CorruptArtifactException(
          "Artifact metadata mismatch for '" + key + "': expected '" + expected + "', got '" + actual + "'");
    }
  }

  static void updateQueryEntryDigest(MessageDigest md, String q, String status, @Nullable String reason,
                                     int classGroups, int branchGroups, int hasWindow10) {
    ServingContextFingerprint.updateField(md, "Q");
    ServingContextFingerprint.updateField(md, q);
    ServingContextFingerprint.updateField(md, status);
    ServingContextFingerprint.updateField(md, reason);
    ServingContextFingerprint.updateField(md, Integer.toString(classGroups));
    ServingContextFingerprint.updateField(md, Integer.toString(branchGroups));
    ServingContextFingerprint.updateField(md, Integer.toString(hasWindow10));
  }

  static void updateHeadRowDigest(MessageDigest md, String q, String kind, int window, int pos, byte[] blob) {
    ServingContextFingerprint.updateField(md, "H");
    ServingContextFingerprint.updateField(md, q);
    ServingContextFingerprint.updateField(md, kind);
    ServingContextFingerprint.updateField(md, Integer.toString(window));
    ServingContextFingerprint.updateField(md, Integer.toString(pos));
    ServingContextFingerprint.updateBytes(md, blob);
  }

  private record QueryRow(String status, int classGroups, int branchGroups, boolean hasWindow10) {}
}
