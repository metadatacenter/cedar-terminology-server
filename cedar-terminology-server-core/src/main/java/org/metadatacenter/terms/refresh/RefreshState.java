package org.metadatacenter.terms.refresh;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.sql.*;
import java.util.HashMap;
import java.util.Map;

/** A single writer per catalog. Readers never need to write to the serving catalog. */
final class RefreshState implements AutoCloseable {
  record Source(String acronym, String provider, String version, String rawHash, int submission, String format) {}
  record Result(String status, @Nullable String upstream, @Nullable String reason,
                @Nullable String candidate, @Nullable String approval, int validationRevision) {
    // Bump when the approval criteria change. Legacy rows have revision zero.
    private static final int REVISION = 1;

    Result(String status, @Nullable String upstream, @Nullable String reason,
           @Nullable String candidate, @Nullable String approval) {
      this(status, upstream, reason, candidate, approval, REVISION);
    }

    Result {
      if ("Ready".equals(status) && validationRevision != REVISION) {
        status = "Changed";
        reason = "Candidate needs revalidation";
        candidate = null;
        approval = null;
      }
    }

    static Result of(String status, @Nullable String upstream) {
      return new Result(status, upstream, null, null, null);
    }
  }
  record Entry(Source source, long checked, long next, int failures, Result result) {}

  private final FileChannel channel;
  private final FileLock lock;
  private final Connection db;
  private static final ObjectMapper JSON = new ObjectMapper();

  RefreshState(Path directory) throws IOException, SQLException {
    Files.createDirectories(directory);
    channel = FileChannel.open(directory.resolve("writer.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    try {
      lock = channel.tryLock();
      if (lock == null) throw new IOException("Refresh writer already active");
      db = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("state.sqlite"));
      try (Statement sql = db.createStatement()) {
        sql.execute("CREATE TABLE IF NOT EXISTS checks(acronym TEXT PRIMARY KEY, entry TEXT NOT NULL)");
      } catch (SQLException e) {
        db.close();
        throw e;
      }
    } catch (IOException | RuntimeException | SQLException e) {
      channel.close();
      throw e;
    }
  }

  synchronized Map<String, Entry> read() throws IOException, SQLException {
    Map<String, Entry> entries = new HashMap<>();
    try (Statement s = db.createStatement(); ResultSet rows = s.executeQuery("SELECT acronym,entry FROM checks")) {
      while (rows.next()) entries.put(rows.getString(1), JSON.readValue(rows.getString(2), Entry.class));
    }
    return entries;
  }

  synchronized void save(Entry entry) throws SQLException, IOException {
    try (PreparedStatement s = db.prepareStatement("INSERT OR REPLACE INTO checks VALUES (?,?)")) {
      s.setString(1, entry.source().acronym());
      s.setString(2, JSON.writeValueAsString(entry));
      s.executeUpdate();
    }
  }

  static Map<String, Source> inventory(Path catalog) throws SQLException {
    Map<String, Source> sources = new HashMap<>();
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + catalog.toUri() + "?mode=ro");
         Statement s = c.createStatement(); ResultSet rs = s.executeQuery("""
        -- A repackaged release can keep its normalized version. The snapshot holds the
        -- original hash, while the last successful ingest records the bytes now accepted.
        SELECT s.acronym,coalesce(s.backend,'unknown'),s.version_id,
          coalesce((SELECT e.raw_file_hash FROM ingest_event e
            WHERE e.acronym=s.acronym AND e.version_id=s.version_id AND e.backend=s.backend
              AND e.kind='ingest' AND e.status='succeeded' AND e.raw_file_hash IS NOT NULL
            ORDER BY rtrim(e.completed_at,'Z') DESC, e.rowid DESC LIMIT 1),s.file_hash),
          max(coalesce(s.submission_id,0), coalesce((SELECT max(e.submission_id) FROM ingest_event e
            WHERE e.acronym=s.acronym AND e.version_id=s.version_id AND e.backend=s.backend
              AND e.kind='ingest' AND e.status='succeeded'),0)),coalesce(s.format,'OWL')
        FROM snapshot s JOIN version_tag t USING(acronym,version_id) WHERE t.tag='latest'
        """)) {
      while (rs.next()) sources.put(rs.getString(1), new Source(rs.getString(1), rs.getString(2),
          rs.getString(3), rs.getString(4), rs.getInt(5), rs.getString(6)));
    }
    return sources;
  }

  @Override public synchronized void close() throws IOException, SQLException {
    try (channel; lock) { db.close(); }
  }
}
