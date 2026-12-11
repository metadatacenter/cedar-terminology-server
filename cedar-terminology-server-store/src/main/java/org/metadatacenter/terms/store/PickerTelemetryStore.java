package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

/**
 * Separate, append-only SQLite WAL store for shadow-logged term-picker selection events.
 *
 * <p>Lives in its own database file (e.g., {@code telemetry.sqlite} beside {@code catalog.sqlite})
 * so UI pick writes never contend with serving readers on {@link CatalogStore}.
 */
public final class PickerTelemetryStore implements AutoCloseable {

  public record SelectionEvent(
      String ts,
      String period,
      String query,
      String surface,
      @Nullable String authority,
      String acronym,
      @Nullable String termIri,
      @Nullable Boolean isDefining,
      int shownRank,
      int foldSize,
      int pageOffset,
      boolean narrowed,
      @Nullable String formulaVersion,
      @Nullable String sessionId) {}

  public record MonthlyPickCount(String acronym, String period, long picks) {}

  private final Connection connection;

  private PickerTelemetryStore(Connection connection) {
    this.connection = connection;
  }

  public static PickerTelemetryStore openFile(String path) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + path);
    try (Statement s = conn.createStatement()) {
      s.execute("PRAGMA journal_mode=WAL");
      s.execute("PRAGMA synchronous=NORMAL");
      s.execute("PRAGMA busy_timeout=5000");
    }
    return new PickerTelemetryStore(conn);
  }

  public static PickerTelemetryStore openInMemory() throws SQLException {
    return new PickerTelemetryStore(DriverManager.getConnection("jdbc:sqlite::memory:"));
  }

  public void initSchema() throws SQLException {
    try (Statement s = connection.createStatement()) {
      s.executeUpdate("""
          CREATE TABLE IF NOT EXISTS picker_selection (
            id              INTEGER PRIMARY KEY AUTOINCREMENT,
            ts              TEXT NOT NULL,
            period          TEXT NOT NULL,
            query           TEXT NOT NULL,
            surface         TEXT NOT NULL,
            authority       TEXT,
            acronym         TEXT NOT NULL,
            term_iri        TEXT,
            is_defining     INTEGER,
            shown_rank      INTEGER NOT NULL,
            fold_size       INTEGER NOT NULL,
            page_offset     INTEGER NOT NULL DEFAULT 0,
            narrowed        INTEGER NOT NULL DEFAULT 0,
            formula_version TEXT,
            session_id      TEXT
          )""");
      s.executeUpdate("""
          CREATE INDEX IF NOT EXISTS idx_picker_selection_period
            ON picker_selection(period, acronym)""");
    }
  }

  public void recordBatch(List<SelectionEvent> events) throws SQLException {
    if (events.isEmpty()) {
      return;
    }
    boolean auto = connection.getAutoCommit();
    if (auto) {
      connection.setAutoCommit(false);
    }
    try (PreparedStatement ps = connection.prepareStatement("""
        INSERT INTO picker_selection(
          ts, period, query, surface, authority, acronym, term_iri, is_defining,
          shown_rank, fold_size, page_offset, narrowed, formula_version, session_id)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
      for (SelectionEvent e : events) {
        ps.setString(1, e.ts());
        ps.setString(2, e.period());
        ps.setString(3, e.query());
        ps.setString(4, e.surface());
        ps.setString(5, e.authority());
        ps.setString(6, e.acronym());
        ps.setString(7, e.termIri());
        if (e.isDefining() == null) {
          ps.setNull(8, Types.INTEGER);
        } else {
          ps.setInt(8, e.isDefining() ? 1 : 0);
        }
        ps.setInt(9, e.shownRank());
        ps.setInt(10, e.foldSize());
        ps.setInt(11, e.pageOffset());
        ps.setInt(12, e.narrowed() ? 1 : 0);
        ps.setString(13, e.formulaVersion());
        ps.setString(14, e.sessionId());
        ps.addBatch();
      }
      ps.executeBatch();
      if (auto) {
        connection.commit();
      }
    } catch (SQLException | RuntimeException ex) {
      if (auto) {
        try {
          connection.rollback();
        } catch (SQLException rollback) {
          ex.addSuppressed(rollback);
        }
      }
      throw ex;
    } finally {
      if (auto) {
        connection.setAutoCommit(true);
      }
    }
  }

  /**
   * Monthly pick counts per ontology excluding pre-narrowed searches (where the author had no
   * cross-ontology choice) and deduplicating repeated picks within the same ephemeral session for
   * the same {@code (acronym, query, surface)}.
   */
  public List<MonthlyPickCount> monthlyPickCounts() throws SQLException {
    List<MonthlyPickCount> out = new ArrayList<>();
    try (Statement s = connection.createStatement();
         ResultSet rs = s.executeQuery("""
             SELECT acronym, period, COUNT(*) FROM (
               SELECT acronym, period, query, surface,
                      CASE WHEN session_id IS NOT NULL AND session_id != '' THEN session_id ELSE CAST(id AS TEXT) END AS dedup_key
               FROM picker_selection
               WHERE narrowed = 0
               GROUP BY acronym, period, query, surface, dedup_key
             )
             GROUP BY acronym, period
             ORDER BY acronym, period""")) {
      while (rs.next()) {
        out.add(new MonthlyPickCount(rs.getString(1), rs.getString(2), rs.getLong(3)));
      }
    }
    return out;
  }

  public long totalEvents() throws SQLException {
    try (Statement s = connection.createStatement();
         ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM picker_selection")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  @Override
  public void close() throws SQLException {
    connection.close();
  }
}
