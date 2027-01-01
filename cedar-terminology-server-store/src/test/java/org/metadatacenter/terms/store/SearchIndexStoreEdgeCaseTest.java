package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.paging.QueryLimits;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cross-snapshot index at the edges of its contract: empty and blank inputs, transactions a
 * caller already holds, publications and rebuilds that fail, the residual SQL function with
 * missing arguments, a serving store whose reading connections are all taken, and an index path
 * that opens but cannot take the schema.
 */
class SearchIndexStoreEdgeCaseTest {

  private static SearchIndexStore.IndexedTerm term(String acronym, String iri, String label) {
    return new SearchIndexStore.IndexedTerm(acronym, iri, label, false, null, false, 0);
  }

  @Test
  void emptyAndBlankInputsAnswerNothing() throws Exception {
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      index.replaceOntology("EX", "v1", "now", List.of(term("EX", "http://ex/a", "alpha")), Map.of());

      assertEquals(Map.of(), index.namesOf(List.of()));
      assertEquals(List.of(), index.search("   ", List.of(), 10));
      assertEquals(0, index.matchCount("   ", List.of("EX"), false, 100));
      assertEquals(1, index.indexedTermCount("EX"));
      assertEquals(0, index.indexedTermCount("MISSING"));
    }
  }

  /** A query as long as the search accepts is still one SQLite can run, however many words it holds. */
  @Test
  void aQueryOfVeryManyWordsIsAnswered() throws Exception {
    String many = IntStream.range(0, 1500).mapToObj(i -> "w" + i).collect(Collectors.joining(" "));
    String longest = "ab ".repeat(QueryLimits.MAX_QUERY_LENGTH / 3);
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      index.replaceOntology("EX", "v1", "now", List.of(term("EX", "http://ex/a", "alpha"),
          term("EX", "http://ex/many", many)), Map.of());

      assertEquals(List.of("http://ex/many"), index.searchLabelPages(many, List.of("EX"), 0, 10, 100, null, null, false)
          .classes().hits().stream().map(h -> h.term().iri()).toList());
      assertEquals(List.of(), index.searchLabelPages(longest, List.of("EX"), 0, 10, 100, null, null, false)
          .classes().hits());
      assertEquals(List.of(), index.searchLabelPages("a ".repeat(QueryLimits.MAX_QUERY_LENGTH / 2), List.of("EX"), 0, 10,
          100, null, null, false).classes().hits().stream().filter(h -> !h.term().iri().equals("http://ex/a")).toList());
    }
  }

  /** Each token is a read of every name holding it, so one that changes nothing is not asked for. */
  @Test
  void aRepeatedOrImpliedTokenIsAskedForOnceAndMatchesTheSameNames() throws Exception {
    assertEquals("\"a\"", SearchIndexStore.toMatchPlan("a ".repeat(4096)).match());
    assertEquals("\"a\"", SearchIndexStore.toMatchPlan("a a", true).match());
    assertEquals("\"a\"*", SearchIndexStore.toMatchPlan("a").match());
    assertEquals("\"ab\"*", SearchIndexStore.toMatchPlan("ab ab").match());
    assertEquals("\"cell\"* \"carcinoma\"*", SearchIndexStore.toMatchPlan("c cell carcinoma ce cell").match());
    assertEquals("\"h\" \"e\"", SearchIndexStore.toMatchPlan("H&E&H").match());
    assertEquals("\"10\"* \"1a\"*", SearchIndexStore.toMatchPlan("10 1 1a").match());
    // "e" is held back from "e coli" and is not implied by it, where "c" is.
    assertEquals(List.of("e"), SearchIndexStore.toMatchPlan("c e coli e", true).residual());

    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      index.replaceOntology("EX", "v1", "now", List.of(term("EX", "http://ex/a", "Renal cell carcinoma"),
          term("EX", "http://ex/b", "Cell"), term("EX", "http://ex/c", "Carcinoma of a cell"),
          term("EX", "http://ex/d", "Carcinoma")), Map.of());
      var plain = index.searchLabelPages("cell carcinoma", List.of("EX"), 0, 10, 100, null, null, false).classes().hits();
      var repeated = index.searchLabelPages("cell c cell ca carcinoma cell", List.of("EX"), 0, 10, 100, null, null, false)
          .classes().hits();
      assertEquals(java.util.Set.of("http://ex/a", "http://ex/c"),
          plain.stream().map(h -> h.term().iri()).collect(Collectors.toSet()));
      assertEquals(plain.stream().map(h -> h.term().iri()).collect(Collectors.toSet()),
          repeated.stream().map(h -> h.term().iri()).collect(Collectors.toSet()));
    }
  }

  @Test
  void aPairOfPagesWithoutAVocabularyFacetCarriesNone() {
    var empty = new SearchIndexStore.LabelPage(List.of(), 0, 0);
    var pages = new SearchIndexStore.LabelPages(empty, empty);
    assertSame(empty, pages.classes());
    assertNull(pages.vocabulary());
  }

  @Test
  void aQueryThatIsBothAnIriAndANotationMatchesBothAsIdentifiers() throws Exception {
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      index.replaceOntology("EX", "v1", "now", List.of(
          term("EX", "urn:code:42", "abc"),
          new SearchIndexStore.IndexedTerm("EX", "http://ex/b", "bravo", false, null, true, 1,
              null, null, null, "URN:CODE:42"),
          term("EX", "http://ex/c", "charlie"),
          term("EX", "http://ex/d", "urn code 42 note")), Map.of());

      var pages = index.searchLabelPages("urn:code:42", List.of("EX"), 0, 10, 100, null, null, false);
      var classes = pages.classes().hits();
      assertEquals(List.of("urn:code:42", "http://ex/b", "http://ex/d"),
          classes.stream().map(h -> h.term().iri()).toList());
      assertEquals(List.of(true, true, false), classes.stream().map(SearchIndexStore.IndexHit::identifier).toList());
      assertEquals(List.of("urn code 42 note"),
          classes.get(2).matched().stream().map(SearchIndexStore.IndexedName::value).toList());
      assertEquals(List.of("http://ex/b"), pages.branches().hits().stream().map(h -> h.term().iri()).toList());
      assertEquals(3, index.matchCount("urn:code:42", List.of("EX"), false, 100));
    }
  }

  @Test
  void theResidualFunctionPassesMissingTokensAndRefusesMissingNames() throws Exception {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
         SearchIndexStore ignored = new SearchIndexStore(c);
         Statement s = c.createStatement();
         ResultSet r = s.executeQuery("SELECT"
             + " cedar_carries_residual('Escherichia coli', NULL),"
             + " cedar_carries_residual('Escherichia coli', '  '),"
             + " cedar_carries_residual(NULL, 'e'),"
             + " cedar_carries_residual('Escherichia coli', 'e c'),"
             + " cedar_carries_residual('coli', 'e')")) {
      assertTrue(r.next());
      assertEquals(List.of(1, 1, 0, 1, 0), List.of(r.getInt(1), r.getInt(2), r.getInt(3), r.getInt(4), r.getInt(5)));
    }
  }

  @Test
  void foldingReducesOnlyLatinLettersToTheirBase() {
    assertEquals("s", SearchIndexStore.fold("\u1E9B"));
    assertEquals("\u03AC", SearchIndexStore.fold("\u03AC"), "a Greek letter keeps its accent");
    assertEquals("\u2260", SearchIndexStore.fold("\u2260"), "a symbol over a non-letter base is kept whole");
    assertEquals(List.of("s", "coli"), SearchIndexStore.matchTokens("\u1E9B coli"));
  }

  @Test
  void aPublicationByAcronymCommitsWithTheIndexOrRollsBackWithIt() throws Exception {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
         SearchIndexStore index = new SearchIndexStore(c)) {
      index.initSchema();
      try (Statement s = c.createStatement()) {
        s.executeUpdate("CREATE TABLE published(acronym TEXT)");
      }
      var props = List.of(new SnapshotProperties.Property("http://ex/partOf", "object", "part of",
          false, List.of(), List.of()));
      List<Connection> seen = new ArrayList<>();
      index.replaceOntology("EX", "v1", "now", List.of(term("EX", "http://ex/a", "alpha")), Map.of(), props,
          transaction -> {
            seen.add(transaction);
            try (Statement s = transaction.createStatement()) {
              s.executeUpdate("INSERT INTO published VALUES('EX')");
            }
          });
      assertEquals(List.of(c), seen);
      assertEquals(Optional.of("v1"), index.indexedVersion("EX"));
      assertEquals(Optional.of("v1"), index.properties().version("EX"));

      var failure = assertThrows(SQLException.class, () -> index.replaceOntology("EX", "v2", "later",
          List.of(term("EX", "http://ex/b", "bravo")), Map.of(), props, transaction -> {
            throw new SQLException("catalog refused");
          }));
      assertEquals("catalog refused", failure.getMessage());
      assertEquals(Optional.of("v1"), index.indexedVersion("EX"));
      assertEquals(Optional.of("v1"), index.properties().version("EX"));
      assertTrue(index.term("EX", "http://ex/a").isPresent());
      assertTrue(c.getAutoCommit());
      try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT count(*) FROM published")) {
        r.next();
        assertEquals(1, r.getInt(1));
      }
    }
  }

  @Test
  void writesThatNeedTheirOwnTransactionRefuseOneTheCallerHolds() throws Exception {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
         SearchIndexStore index = new SearchIndexStore(c)) {
      index.initSchema();
      c.setAutoCommit(false);

      var nested = assertThrows(SQLException.class, () -> index.replaceOntology("EX", "v1", "now",
          List.of(term("EX", "http://ex/a", "alpha")), Map.of(), List.of(), null));
      assertEquals("Nested ontology publication is not supported", nested.getMessage());
      var rebuild = assertThrows(SQLException.class, index::rebuildLabelOrder);
      assertEquals("Label order rebuild requires its own transaction", rebuild.getMessage());

      c.rollback();
      c.setAutoCommit(true);
      assertEquals(Optional.empty(), index.indexedVersion("EX"));
      assertFalse(index.maintainsLabelOrder());
    }
  }

  @Test
  void aFailedLabelOrderRebuildLeavesNoPartialTables() throws Exception {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
         SearchIndexStore index = new SearchIndexStore(c)) {
      assertThrows(SQLException.class, index::rebuildLabelOrder);

      assertTrue(c.getAutoCommit());
      assertFalse(index.maintainsLabelOrder());
      try (Statement s = c.createStatement();
           ResultSet r = s.executeQuery("SELECT count(*) FROM sqlite_master WHERE name = 'fold_anchor'")) {
        r.next();
        assertEquals(0, r.getInt(1));
      }
    }
  }

  @Test
  void theBusyTimeoutIsAppliedToTheStoresConnection() throws Exception {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
         SearchIndexStore index = new SearchIndexStore(c)) {
      index.setBusyTimeoutMillis(1234);
      try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("PRAGMA busy_timeout")) {
        assertTrue(r.next());
        assertEquals(1234, r.getInt(1));
      }
    }
  }

  @Test
  void anIndexThatOpensButCannotTakeTheSchemaIsRefused() {
    // An in-memory database is no regular file, so no writing open migrates it first, and the
    // read-only connection cannot create the tables.
    var refused = assertThrows(SQLException.class, () -> SearchIndexStore.openForServing(":memory:"));
    assertTrue(String.valueOf(refused.getMessage()).contains("readonly"), refused.getMessage());
  }

  @Test
  void plansStayCorrectWhenTheSelectivityCacheOverflows() throws Exception {
    try (SearchIndexStore index = SearchIndexStore.openInMemory()) {
      index.initSchema();
      index.replaceOntology("EX", "v1", "now", List.of(term("EX", "http://ex/a", "e mel1")), Map.of());
      var expected = new SearchIndexStore.MatchPlan("\"mel1\"*", List.of("e"));
      assertEquals(expected, index.planFor("e mel1", List.of()));
      for (int i = 0; i < 4200; i++) {
        index.planFor("e mel" + i, List.of());
      }
      assertEquals(expected, index.planFor("e mel1", List.of()));
      assertEquals(List.of("http://ex/a"),
          index.search("e mel1", List.of(), 10).stream().map(h -> h.term().iri()).toList());
    }
  }

  @Test
  void aGroupedSearchOnTheSharedServingConnectionReadsItsOwnPage(@TempDir Path dir) throws Exception {
    String file = dir.resolve("index.sqlite").toString();
    try (SearchIndexStore writer = SearchIndexStore.openFile(file)) {
      writer.initSchema();
      writer.replaceOntology("EX", "v1", "now",
          List.of(term("EX", "http://ex/a", "melanoma"), term("EX", "http://ex/b", "uveal melanoma")), Map.of());
    }
    try (SearchIndexStore served = SearchIndexStore.openForRead(file)) {
      // The store's first connection counts against its limit of 64, so 63 living threads holding
      // their own leave the next thread reading on the first one.
      CountDownLatch holding = new CountDownLatch(63);
      CountDownLatch release = new CountDownLatch(1);
      List<Thread> holders = new ArrayList<>();
      for (int i = 0; i < 63; i++) {
        Thread holder = new Thread(() -> {
          try {
            served.indexedOntologyCount();
            holding.countDown();
            release.await();
          } catch (SQLException | InterruptedException e) {
            throw new IllegalStateException(e);
          }
        });
        holder.start();
        holders.add(holder);
      }
      try {
        assertTrue(holding.await(30, TimeUnit.SECONDS));
        var page = served.searchLabelPage("melanoma", List.of("EX"), false, 0, 10, 100, null);
        assertEquals(List.of("http://ex/a", "http://ex/b"), page.hits().stream().map(h -> h.term().iri()).toList());
        assertEquals(2, page.labels());
      } finally {
        release.countDown();
        for (Thread holder : holders) holder.join();
      }
    }
  }
}
