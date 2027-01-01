package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A request's reads of the local stores stop at its limit, and what they were read with stays usable. */
class QueryTimeLimitTest {

  private static final Duration SHORT = Duration.ofMillis(50);

  private static long count(Connection db, String rows) throws SQLException {
    try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery(
        "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n " + rows + ") SELECT COUNT(*) FROM n")) {
      return rs.next() ? rs.getLong(1) : -1;
    }
  }

  @Test
  void aStatementWithNoEndIsStoppedAndTheConnectionAnswersTheNextOne() throws Exception {
    try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      QueryTimeLimit.watch(db);
      long started = System.nanoTime();
      var stopped = assertThrows(QueryTimeLimit.ExceededException.class, () -> QueryTimeLimit.within(SHORT, () -> count(db, "")));
      assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 5);
      assertEquals("The local stores were still being read after 50 ms", stopped.getMessage());

      assertEquals(100_000, QueryTimeLimit.within(Duration.ofMinutes(1), () -> count(db, "WHERE i < 100000")));
      // Without a limit of its own, a thread reads for as long as it needs.
      assertEquals(100_000, count(db, "WHERE i < 100000"));
    }
  }

  @Test
  void aStatementStoppedAndPassedOverStillEndsTheRequest() throws Exception {
    try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      QueryTimeLimit.watch(db);
      assertThrows(QueryTimeLimit.ExceededException.class, () -> QueryTimeLimit.within(SHORT, () -> {
        assertThrows(SQLException.class, () -> count(db, ""));
        return "a partial answer";
      }));
      assertThrows(QueryTimeLimit.ExceededException.class, () -> QueryTimeLimit.within(SHORT, () -> {
        try {
          return count(db, "");
        } catch (SQLException e) {
          throw new IllegalStateException(e);
        }
      }));
    }
  }

  @Test
  void anotherFailureIsNotTakenForTheLimit() {
    var failure = new SQLException("broken");
    assertSame(failure, assertThrows(SQLException.class, () -> QueryTimeLimit.within(SHORT, () -> {
      throw failure;
    })));
    var refusal = new IllegalArgumentException("refused");
    assertSame(refusal, assertThrows(IllegalArgumentException.class, () -> QueryTimeLimit.within(SHORT, () -> {
      throw refusal;
    })));
    assertThrows(IllegalStateException.class,
        () -> QueryTimeLimit.within(SHORT, () -> QueryTimeLimit.within(SHORT, () -> 1)));
  }

  /** Both the first connection of a serving store and the one a later thread opens are watched. */
  @Test
  void theServingIndexAndSnapshotStopAtTheLimit(@TempDir Path dir) throws Exception {
    String indexPath = dir.resolve("index.sqlite").toString();
    String snapshotPath = dir.resolve("snapshot.sqlite").toString();
    try (SearchIndexStore index = SearchIndexStore.openFile(indexPath);
         SnapshotStore snapshot = SnapshotStore.openFile(snapshotPath)) {
      index.initSchema();
      index.replaceOntology("EX", "v1", "now", IntStream.range(0, 4000).mapToObj(i -> new SearchIndexStore.IndexedTerm(
          "EX", "http://ex/" + i, "heart " + i, false, null, false, 0)).toList(), Map.of());
      snapshot.initSchema();
      for (int i = 0; i < 4000; i++) {
        snapshot.addConcept("http://ex/" + i, "heart " + i);
      }
      snapshot.materialize();
    }
    try (SearchIndexStore index = SearchIndexStore.openForRead(indexPath);
         SnapshotStore snapshot = SnapshotStore.openForRead(snapshotPath)) {
      var reads = List.<QueryTimeLimit.Read<Integer>>of(
          () -> index.searchLabelPages("heart", List.of("EX"), 0, 10, 5000, null, null, false).classes().hits().size(),
          () -> snapshot.searchByLabel("heart", false, 10).size());
      Runnable check = () -> {
        for (var read : reads) {
          assertThrows(QueryTimeLimit.ExceededException.class, () -> QueryTimeLimit.within(Duration.ZERO, read));
          try {
            assertEquals(10, QueryTimeLimit.within(Duration.ofMinutes(1), read));
          } catch (SQLException e) {
            throw new AssertionError(e);
          }
        }
      };
      check.run();
      var failure = new Throwable[1];
      Thread other = new Thread(check);
      other.setUncaughtExceptionHandler((thread, e) -> failure[0] = e);
      other.start();
      other.join();
      assertFalse(failure[0] != null, () -> String.valueOf(failure[0]));
    }
  }
}
