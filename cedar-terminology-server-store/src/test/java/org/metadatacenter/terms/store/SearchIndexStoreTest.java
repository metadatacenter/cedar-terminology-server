package org.metadatacenter.terms.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SearchIndexStoreTest {

  private SearchIndexStore index;

  @BeforeEach
  public void setUp() throws Exception {
    index = SearchIndexStore.openInMemory();
    index.initSchema();
    index.replaceOntology("EX", "hash-v1", "2026-08-13T00:00:00Z",
        List.of(
            new SearchIndexStore.IndexedTerm("EX", "http://ex/melanoma", "melanoma", false, null, true, 31),
            new SearchIndexStore.IndexedTerm("EX", "http://ex/aquifer", "aquifer", false, null, false, 0),
            new SearchIndexStore.IndexedTerm("EX", "http://ex/hound", "hound", true, "http://ex/dog", false, 0)),
        Map.of(
            "http://ex/melanoma", List.of(new SearchIndexStore.IndexedName("synonym", "en", "malignant melanoma")),
            "http://ex/aquifer", List.of(new SearchIndexStore.IndexedName("prefLabel", "fr", "aquifère"))));
    index.replaceOntology("OTHER", "hash-o1", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("OTHER", "http://other/melanoma", "melanoma", false, null, false, 0)),
        Map.of());
    index.rebuildFullText();
  }

  @AfterEach
  public void tearDown() throws Exception {
    index.close();
  }

  @Test
  public void theBundledSqliteHasFts5() {
    // Everything else here rests on it, so it is asserted rather than assumed.
    assertTrue(SearchIndexStore.supportsFts5());
  }

  @Test
  public void identifierHitsJoinNamesBeforeFoldingCountingAndPaging() throws Exception {
    String iri = "http://purl.obolibrary.org/obo/CL_0000066";
    index.replaceOntology("CL", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("CL", iri, "Epithelial cell", false, null, true, 31),
        new SearchIndexStore.IndexedTerm("CL", "urn:decoy", "CL:0000066", false, null, true, 80),
        new SearchIndexStore.IndexedTerm("CL", "urn:other", "Epithelial cell", false, null, true, 87)),
        Map.of(iri, List.of(new SearchIndexStore.IndexedName("synonym", "en", "CL:0000066")),
            "urn:other", List.of(new SearchIndexStore.IndexedName("synonym", "en", "CL:0000066"))));
    index.replaceOntology("IMPORT", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("IMPORT", iri, "epithelial cell", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("IMPORT", "https://other.org/CL_0000066", "Foreign", false, null, true, 9)),
        Map.of());
    var scope = List.of("CL", "IMPORT");
    for (boolean folded : List.of(false, true)) {
      if (folded) index.rebuildLabelOrder();
      for (String query : List.of("CL:0000066", "CL_0000066")) {
        var first = index.searchLabelPages(query, scope, 0, 1, 99, null, null, true);
        assertEquals(4, first.classes().terms());
        assertEquals(2, first.classes().labels());
        assertEquals(3, first.branches().terms());
        assertEquals(2, first.branches().labels());
        assertEquals(List.of(iri, iri, "urn:other"), orderedIris(first.classes().hits()));
        assertEquals(List.of(iri, "urn:other"), orderedIris(first.branches().hits()));
        assertTrue(first.classes().hits().get(1).matched().isEmpty(), "IRI lookup must not invent a synonym");
        assertEquals(List.of(new SearchIndexStore.VocabularyMatch("CL", 3),
            new SearchIndexStore.VocabularyMatch("IMPORT", 1)), first.vocabulary());
        assertEquals(first.vocabulary(), index.vocabularyFacet(query));
        for (boolean branch : List.of(false, true)) {
          var page = branch ? first.branches() : first.classes();
          assertEquals(page, index.searchLabelPage(query, scope, branch, 0, 1, 99, null));
          assertEquals(page.terms(), index.matchCount(query, scope, false, branch, 99));
          assertEquals(page.labels(), index.matchCount(query, scope, true, branch, 99));
          assertEquals(List.of("urn:decoy"), orderedIris(index.searchByLabelRange(query, scope, branch, 1, 1)));
          var past = index.searchLabelPage(query, scope, branch, 2, 1, 1, null);
          assertTrue(past.hits().isEmpty());
          assertEquals(1, past.terms());
          assertEquals(1, past.labels());
        }
      }
    }
  }

  @Test
  public void exactIdentifiersAreLiteralScopedAndRetainLifecycleAndEligibility() throws Exception {
    String raw = "https://example.org/T%2F1#A_B";
    String compact = "http://purl.obolibrary.org/obo/GO_0005634";
    index.replaceOntology("IMPORT", "one", "now", List.of(
        new SearchIndexStore.IndexedTerm("IMPORT", raw, "Historical", true, "urn:new", false, 0),
        new SearchIndexStore.IndexedTerm("IMPORT", compact, "Nucleus", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("IMPORT", "urn:example:7", "Something", false, null, false, 0)),
        Map.of());
    var scope = List.of("IMPORT");
    for (String query : List.of(raw, "urn:example:7", compact, "GO:0005634", "GO_0005634")) {
      var page = index.searchLabelPages(query, scope, 0, 10, 99, null, null);
      assertEquals(1, page.classes().terms(), query);
      assertEquals(query.equals(raw) || query.startsWith("urn:") ? 0 : 1, page.branches().terms());
      assertTrue(index.searchByLabelRange(query, List.of("EX"), false, 0, 10).isEmpty());
      assertEquals(page.classes().hits(), index.search(query, scope, 10));
    }
    var obsolete = index.searchByLabelRange(raw, scope, false, 0, 10).get(0).term();
    assertTrue(obsolete.obsolete());
    assertEquals("urn:new", obsolete.replacedBy());
    for (String query : List.of(raw.toLowerCase(java.util.Locale.ROOT), raw.replace("%2F", "/"),
        raw.replace("_", "X"), "GO:000563", "GO:0005634x", "GO:5634", "IMPORT:0005634")) {
      assertTrue(index.searchByLabelRange(query, scope, false, 0, 10).isEmpty(), query);
    }
    index.replaceOntology("IMPORT", "two", "now", List.of(), Map.of());
    assertEquals(0, index.searchLabelPage(raw, scope, false, 0, 1, 99, null).terms());
  }

  @Test
  public void obsoleteExactSynonymFollowsLiveTextEvenAcrossPagesButExactIdentifierLeads() throws Exception {
    String retired = "http://purl.obolibrary.org/obo/GO_0000001";
    var scope = List.of("TEST");
    index.replaceOntology("TEST", "one", "now", List.of(
        new SearchIndexStore.IndexedTerm("TEST", retired, "obsolete_melanoma", true, null, true, 500),
        new SearchIndexStore.IndexedTerm("TEST", "urn:live", "Malignant melanoma", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("TEST", "urn:text", "GO:0000001", false, null, true, 1)),
        Map.of(retired, List.of(new SearchIndexStore.IndexedName("oboInOwl:hasExactSynonym", "en", "melanoma"))));
    for (boolean branch : List.of(false, true)) {
      assertEquals("urn:live", index.search("melanoma", scope, branch, 1).get(0).term().iri());
      for (int offset : List.of(0, 1)) {
        var single = index.searchLabelPage("melanoma", scope, branch, offset, 1, 99, null);
        assertEquals(2, single.terms());
        assertEquals(offset == 0 ? "urn:live" : retired, single.hits().get(0).term().iri());
        for (boolean facets : List.of(false, true)) {
          var pair = index.searchLabelPages("melanoma", scope, offset, 1, 99, null, null, facets);
          assertEquals(single, branch ? pair.branches() : pair.classes());
        }
      }
      var exact = index.searchLabelPage("GO:0000001", scope, branch, 0, 1, 99, null);
      assertEquals(2, exact.terms());
      assertEquals(retired, exact.hits().get(0).term().iri());
      assertTrue(exact.hits().get(0).identifier());
    }
  }

  @Test
  public void aLabelPageReusesMatchingNamesWithoutScanningCandidatesAgain() throws Exception {
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
         var store = new SearchIndexStore(connection)) {
      store.initSchema();
      store.replaceOntology("CHEM", "v1", "now", List.of(
          new SearchIndexStore.IndexedTerm("CHEM", "d", "D-mannitol", false, null, true, 3),
          new SearchIndexStore.IndexedTerm("CHEM", "l", "L-mannitol", false, null, false, 0)),
          Map.of("d", List.of(new SearchIndexStore.IndexedName("synonym", "en", "Mannitol D"),
              new SearchIndexStore.IndexedName("synonym", "en", "Mannitol L"))));
      // Count visits to the residual predicate, independent of the machine's speed.
      var visited = new java.util.ArrayList<String>();
      org.sqlite.Function.create(connection, SearchIndexStore.RESIDUAL_FN, new org.sqlite.Function() {
        @Override
        protected void xFunc() throws SQLException {
          visited.add(value_text(0));
          result(SearchIndexStore.carriesResidual(value_text(0), List.of(value_text(1))) ? 1 : 0);
        }
      });
      var hits = store.searchByLabelRange("D-mannitol", List.of("CHEM"), false, 0, 1);
      assertEquals(List.of("d"), orderedIris(hits));
      assertEquals(List.of("D-mannitol", "Mannitol D"),
          hits.get(0).matched().stream().map(SearchIndexStore.IndexedName::value).toList());
      assertEquals(4, visited.size(), "one evaluation per matching candidate, including rejected names");
      visited.clear();
      var single = store.searchLabelPage("D-mannitol", List.of("CHEM"), false, 0, 1, 10, null);
      assertEquals(4, visited.size(), "one residual pass including both single-type counts");
      assertEquals(new SearchIndexStore.LabelPage(hits, 1, 1), single);
      visited.clear();
      var pages = store.searchLabelPages("D-mannitol", List.of("CHEM"), 0, 1, 10, null, null);
      assertEquals(4, visited.size(), "one residual pass for both pages and all four counts");
      assertEquals(new SearchIndexStore.LabelPage(hits, 1, 1), pages.classes());
      assertEquals(pages.classes(), pages.branches());

      visited.clear();
      var shared = store.searchLabelPages("D-mannitol", List.of("CHEM"), 0, 1, 10, null, null, true);
      assertEquals(4, visited.size(), "the vocabulary must reuse the residual pass");
      assertEquals(pages.classes(), shared.classes());
      assertEquals(pages.branches(), shared.branches());
      assertEquals(List.of(new SearchIndexStore.VocabularyMatch("CHEM", 1)), shared.vocabulary());
    }
  }

  @Test
  public void preferredCopiesSkipScoringAndReturnInOriginalOrder() throws Exception {
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
         var store = new SearchIndexStore(db)) {
      store.initSchema();
      var term = new SearchIndexStore.IndexedTerm("CHEM", "d", "D-mannitol", false, null, true, 1);
      var aliases = List.of(new SearchIndexStore.IndexedName("synonym", "en", "D-mannitol"),
          new SearchIndexStore.IndexedName("synonym", "es", "Mannitol D"),
          new SearchIndexStore.IndexedName("skos:hiddenLabel", "fr", "D-mannitol"),
          new SearchIndexStore.IndexedName("prefLabel", "de", "D-mannitol"));
      store.replaceOntology("CHEM", "v1", "now", List.of(term), Map.of("d", aliases));
      var visited = new java.util.ArrayList<String>();
      org.sqlite.Function.create(db, SearchIndexStore.RESIDUAL_FN, new org.sqlite.Function() {
        @Override
        protected void xFunc() throws SQLException {
          visited.add(value_text(0));
          result(1);
        }
      });
      var scope = List.of("CHEM");
      var pages = store.searchLabelPages("D-mannitol", scope, 0, 1, 99, null, null, true);
      assertEquals(List.of("D-mannitol", "Mannitol D"), visited);
      assertEquals(1, pages.classes().terms());
      assertEquals(1, pages.classes().labels());
      assertEquals(pages.classes(), pages.branches());
      assertEquals(List.of(new SearchIndexStore.VocabularyMatch("CHEM", 1)), pages.vocabulary());
      var names = pages.classes().hits().get(0).matched();
      assertEquals(5, names.size());
      assertEquals(aliases, names.subList(1, names.size()));
      for (boolean branches : List.of(true, false)) {
        assertEquals(pages.classes(), store.searchLabelPage("D-mannitol", scope, branches, 0, 1, 99, null));
      }
      store.replaceOntology("CHEM", "v2", "now", List.of(term), Map.of());
      assertEquals(1, store.searchByLabelRange("D-mannitol", scope, false, 0, 1).get(0).matched().size());
    }
  }

  @Test
  public void compactLabelOrderUsesSqliteTiesAndPreservesEveryPage() throws Exception {
    var terms = new java.util.ArrayList<SearchIndexStore.IndexedTerm>();
    var names = new java.util.HashMap<String, List<SearchIndexStore.IndexedName>>();
    for (String label : java.util.Arrays.asList("z", "A", "a", "Ä", "ä", "a-b", "", null)) {
      String iri = "urn:" + terms.size();
      terms.add(new SearchIndexStore.IndexedTerm("TEST", iri, label, false, null, true, 2));
      names.put(iri, List.of(new SearchIndexStore.IndexedName("synonym", "en", "cell")));
    }
    index.replaceOntology("TEST", "v1", "now", terms, names);
    var scope = List.of("TEST");
    var before = new java.util.ArrayList<SearchIndexStore.LabelPages>();
    for (int offset = 0; offset <= terms.size(); offset++) {
      before.add(index.searchLabelPages("cell", scope, offset, 2, 5, null, null, true));
    }
    assertEquals(index.termCount(), index.rebuildLabelOrder());
    for (int offset = 0; offset < before.size(); offset++) {
      var expected = before.get(offset);
      assertEquals(expected, index.searchLabelPages("cell", scope, offset, 2, 5, null, null, true));
      assertEquals(expected.classes(), index.searchLabelPage("cell", scope, false, offset, 2, 5, null));
      assertEquals(expected.branches(), index.searchLabelPage("cell", scope, true, offset, 2, 5, null));
    }
  }

  @Test
  public void independentTermWritesMaintainRanksAndRollBackTogether() throws Exception {
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
         var store = new SearchIndexStore(db);
         var st = db.createStatement()) {
      store.initSchema();
      var scope = List.of("CHEM");
      store.replaceOntology("CHEM", "v1", "now", List.of(
          new SearchIndexStore.IndexedTerm("CHEM", "one", "Cell", false, null, true, 2),
          new SearchIndexStore.IndexedTerm("CHEM", "two", "cell", false, null, false, 0)), Map.of());
      assertEquals(2, store.rebuildLabelOrder());
      try (var rs = st.executeQuery("SELECT count(DISTINCT label_order) FROM term_fold_live")) {
        assertTrue(rs.next());
        assertEquals(1, rs.getInt(1));
      }
      db.setAutoCommit(false);
      st.executeUpdate("UPDATE term SET has_children=0");
      assertEquals(0, store.searchLabelPage("cell", scope, true, 0, 5, 9, null).terms());
      db.rollback();
      db.setAutoCommit(true);
      assertTrue(store.maintainsLabelOrder());
      assertEquals(1, store.searchLabelPage("cell", scope, true, 0, 5, 9, null).terms());
      st.executeUpdate("UPDATE term SET pref_label='Cell type' WHERE iri='two'");
      assertEquals(2, store.searchLabelPages("cell", scope, 0, 5, 9, null, null).classes().labels());
      assertTrue(store.maintainsLabelOrder());
      store.replaceOntology("MORE", "v2", "now", List.of(
          new SearchIndexStore.IndexedTerm("MORE", "three", "cell", false, null, true, 4)), Map.of());
      assertEquals(2, store.vocabularyFacet("cell").size());
      assertTrue(store.maintainsLabelOrder());
      store.replaceOntology("MORE", "v3", "now", List.of(), Map.of());
      assertTrue(store.maintainsLabelOrder());
      try (var rs = st.executeQuery("SELECT COUNT(*) FROM term_fold_live")) {
        assertTrue(rs.next());
        assertEquals(2, rs.getInt(1));
      }
    }
  }

  @Test
  public void upgradesLegacyRanksAndKeepsDirectSqlReplacementsInOrder() throws Exception {
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
         var store = new SearchIndexStore(db);
         var st = db.createStatement()) {
      store.initSchema();
      store.replaceOntology("EX", "v1", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", "old", "Cell", false, null, true, 1)), Map.of());
      st.executeUpdate("CREATE TABLE term_fold_ready(ready INTEGER PRIMARY KEY)");
      st.executeUpdate("INSERT INTO term_fold_ready VALUES(1)");
      st.executeUpdate("CREATE TABLE term_fold AS SELECT term_id, acronym, 1 AS label_order, " +
          "has_children, obsolete, descendant_count FROM term");
      st.executeUpdate("CREATE TRIGGER invalidate_fold_UPDATE AFTER UPDATE ON term " +
          "BEGIN DELETE FROM term_fold_ready; END");
      var scope = List.of("EX");
      assertFalse(store.maintainsLabelOrder());
      var legacy = store.searchLabelPages("cell", scope, 0, 3, 4, null, null, true);
      st.executeUpdate("UPDATE term SET has_children=0");
      assertEquals(0, store.searchLabelPages("cell", scope, 0, 3, 4, null, null, true).branches().terms());
      st.executeUpdate("UPDATE term SET has_children=1");
      assertEquals(1, store.rebuildLabelOrder());
      assertTrue(store.maintainsLabelOrder());
      assertEquals(legacy, store.searchLabelPages("cell", scope, 0, 3, 4, null, null, true));
      st.executeUpdate("UPDATE term SET term_id=77, pref_label='Cell type'");
      st.executeUpdate("INSERT OR REPLACE INTO term(term_id, acronym, iri, pref_label) VALUES(77,'EX','new','CELL')");
      try (var rs = st.executeQuery("SELECT term_id, label_order, has_children FROM term_fold_live")) {
        assertTrue(rs.next());
        assertEquals(77, rs.getLong(1));
        assertEquals(1, rs.getInt(2));
        assertEquals(0, rs.getInt(3));
        assertFalse(rs.next());
      }
    }
  }

  @Test
  public void incrementalLabelsBetweenDeletedAnchorsMatchTextPaging() throws Exception {
    var scope = List.of("TEST");
    var terms = new java.util.ArrayList<SearchIndexStore.IndexedTerm>();
    var names = new java.util.HashMap<String, List<SearchIndexStore.IndexedName>>();
    for (String label : java.util.Arrays.asList("c", "cat", "d", "f", "g", "i", "m", "n", "p", "q", "x", "z", null)) {
      terms.add(new SearchIndexStore.IndexedTerm("TEST", "old:" + terms.size(), label, false, null, false, 0));
    }
    index.replaceOntology("TEST", "old", "now", terms, Map.of());
    assertFalse(index.maintainsLabelOrder());
    index.rebuildLabelOrder();
    terms.clear();
    for (String label : java.util.Arrays.asList("caz", "CA", "c", "cat", null, "", "ca", "ca-b",
        "0", "010", "2", "Ä", "ä", "Z", "ca\0x", "ca\0y", "cazz", "caa", "pa", "qa", "xa", "q:42", "123:abc")) {
      String iri = "new:" + terms.size();
      terms.add(new SearchIndexStore.IndexedTerm("TEST", iri, label, false, null, true, 1));
      names.put(iri, List.of(new SearchIndexStore.IndexedName("synonym", "en", "cell")));
    }
    try (var plain = SearchIndexStore.openInMemory()) {
      plain.initSchema();
      plain.replaceOntology("TEST", "new", "now", terms, names);
      index.replaceOntology("TEST", "new", "now", terms, names);
      assertTrue(index.maintainsLabelOrder());
      for (int offset = 0; offset <= terms.size(); offset++) {
        var expected = plain.searchLabelPages("cell", scope, offset, 3, 5, null, null, true);
        assertEquals(expected, index.searchLabelPages("cell", scope, offset, 3, 5, null, null, true));
        assertEquals(expected.classes(), index.searchLabelPage("cell", scope, false, offset, 3, 5, null));
        assertEquals(expected.branches(), index.searchLabelPage("cell", scope, true, offset, 3, 5, null));
      }
    }
  }

  @Test
  public void sharedLabelPagesMatchSinglePagesIncludingMissingLabelsAndEmptyOffsets() throws Exception {
    index.replaceOntology("TEST", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("TEST", "null", null, false, null, true, 11),
        new SearchIndexStore.IndexedTerm("TEST", "long", "cellular", false, null, true, 7),
        new SearchIndexStore.IndexedTerm("TEST", "word", "blood cell", false, null, true, 10),
        new SearchIndexStore.IndexedTerm("TEST", "multi", "BLOOD CELL", true, null, false, 0),
        new SearchIndexStore.IndexedTerm("TEST", "short", "T-cell", false, null, false, 0)),
        Map.of("null", List.of(new SearchIndexStore.IndexedName("synonym", "en", "cell")),
            "word", List.of(new SearchIndexStore.IndexedName("synonym", "en", "cell variant")),
            "multi", List.of(new SearchIndexStore.IndexedName("synonym", "en", "cell"))));
    var scope = List.of("TEST");
    for (String q : List.of("cell", "t cell", "nonexistent", "???")) {
      for (int offset : List.of(0, 1, 3, 99)) {
        var pages = index.searchLabelPages(q, scope, offset, 2, 4, null, null);
        var shared = index.searchLabelPages(q, scope, offset, 2, 4, null, null, true);
        assertEquals(index.vocabularyFacet(q), shared.vocabulary());
        assertEquals(pages.classes(), shared.classes());
        assertEquals(pages.branches(), shared.branches());
        for (boolean branch : List.of(false, true)) {
          var actual = branch ? pages.branches() : pages.classes();
          assertEquals(index.searchLabelPage(q, scope, branch, offset, 2, 4, null), actual);
          assertEquals(index.matchCount(q, scope, false, branch, 4), actual.terms());
          assertEquals(index.matchCount(q, scope, true, branch, 4), actual.labels());
        }
      }
    }
  }

  @Test
  public void mixedLabelMembersRetainOnlyEligibleAliasesOnTheBranchPage() throws Exception {
    var names = List.of(new SearchIndexStore.IndexedName("synonym", "en", "blood cell"),
        new SearchIndexStore.IndexedName("synonym", "fr", "cellule"));
    index.replaceOntology("A", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("A", "leaf", "Cell", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("A", "parent", "CELL", true, null, true, 7)),
        Map.of("leaf", names, "parent", names));
    index.replaceOntology("B", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("B", "other", "cell", false, null, false, 0)), Map.of());
    var scope = List.of("A", "B");
    var paired = index.searchLabelPages("cell", scope, 0, 1, 10, null, null, true);
    assertEquals(index.searchLabelPage("cell", scope, false, 0, 1, 10, null), paired.classes());
    assertEquals(index.searchLabelPage("cell", scope, true, 0, 1, 10, null), paired.branches());
    assertEquals(3, paired.classes().terms());
    assertEquals(1, paired.branches().terms());
    assertEquals(List.of("parent"), orderedIris(paired.branches().hits()));
    assertEquals(3, paired.branches().hits().get(0).matched().size());
    assertEquals(index.vocabularyFacet("cell"), paired.vocabulary());
  }

  @Test
  public void sharedFacetExpandsBothPagesIndependentlyAcrossLabelAndSourceTies() throws Exception {
    var aliases = List.of(new SearchIndexStore.IndexedName("synonym", "en", "cell"),
        new SearchIndexStore.IndexedName("synonym", "fr", "cellule"));
    for (String source : List.of("X", "Y")) {
      index.replaceOntology(source, "now", "today", List.of(
          new SearchIndexStore.IndexedTerm(source, "leaf", "Cell", false, null, false, 0),
          new SearchIndexStore.IndexedTerm(source, "root", "CELL", false, null, true, 0),
          new SearchIndexStore.IndexedTerm(source, "broad", "Cell B", false, null, true, 40),
          new SearchIndexStore.IndexedTerm(source, "only", "Cell A", false, null, false, 0)),
          Map.of("leaf", aliases, "root", aliases, "broad", aliases));
    }
    var byIri = java.util.Comparator.comparing((SearchIndexStore.IndexHit h) -> h.term().iri());
    for (var scope : List.of(List.of("X"), List.of("X", "Y"))) {
      for (int offset : List.of(0, 1, 2, 3)) {
        var pages = index.searchLabelPages("cell", scope, offset, 1, 100, byIri, byIri, true);
        assertEquals(index.searchLabelPage("cell", scope, false, offset, 1, 100, byIri), pages.classes());
        assertEquals(index.searchLabelPage("cell", scope, true, offset, 1, 100, byIri), pages.branches());
        assertEquals(scope.stream().map(a -> new SearchIndexStore.VocabularyMatch(a, 4)).toList(),
            pages.vocabulary());
        assertEquals(3, pages.classes().labels());
        assertEquals(2, pages.branches().labels());
      }
    }
  }

  @Test
  public void classPageKeepsEachMatchingAliasInOrderAndCountsEachTermOnce() throws Exception {
    var names = List.of(new SearchIndexStore.IndexedName("synonym", "en", "cell growth"),
        new SearchIndexStore.IndexedName("hasExactSynonym", "en", "cell"),
        new SearchIndexStore.IndexedName("synonym", "fr", "cellule"));
    index.replaceOntology("A", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("A", "leaf", "Other", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("A", "root", "Cell type", false, null, true, 9)),
        Map.of("leaf", names));
    var scope = List.of("A");
    var first = index.searchLabelPage("cell", scope, false, 0, 1, 10, null);
    assertEquals(2, first.terms());
    assertEquals(2, first.labels());
    assertEquals(List.of("leaf"), orderedIris(first.hits()));
    assertEquals(names, first.hits().get(0).matched());
    assertEquals(List.of("root"), orderedIris(index.searchLabelPage("cell", scope, false, 1, 1, 10, null).hits()));
    assertEquals(List.of("root"), orderedIris(index.searchLabelPage("cell", scope, true, 0, 1, 10, null).hits()));
  }

  @Test
  public void vocabularyCountsAllEligibleTermsOnceEvenBeyondCappedPages() throws Exception {
    index.replaceOntology("ALPHA", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("ALPHA", "a", "Melanoma", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("ALPHA", "b", "Melanoma type", false, null, true, 8)),
        Map.of("a", List.of(new SearchIndexStore.IndexedName("synonym", "en", "skin melanoma"))));
    var expected = List.of(new SearchIndexStore.VocabularyMatch("ALPHA", 2),
        new SearchIndexStore.VocabularyMatch("EX", 1), new SearchIndexStore.VocabularyMatch("OTHER", 1));
    for (var scope : List.of(List.<String>of(), List.of("EX", "ALPHA"))) {
      var eligible = expected.stream().filter(v -> scope.isEmpty() || scope.contains(v.acronym())).toList();
      for (int offset : List.of(0, 1, 10)) {
        var shared = index.searchLabelPages("melanoma", scope, offset, 1, 1, null, null, true);
        var separate = index.searchLabelPages("melanoma", scope, offset, 1, 1, null, null);
        assertEquals(eligible, shared.vocabulary());
        assertEquals(1, shared.classes().terms());
        assertEquals(separate.classes(), shared.classes());
        assertEquals(separate.branches(), shared.branches());
      }
    }
  }

  @Test
  public void deepAncestorChainDoesNotRescanTheSourceAtEveryLevel() throws Exception {
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
         var store = new SearchIndexStore(db)) {
      store.initSchema();
      var terms = new java.util.ArrayList<SearchIndexStore.IndexedTerm>();
      terms.add(new SearchIndexStore.IndexedTerm("TAX", "t0", "Root", false, null, true, 4096));
      for (int i = 1; i <= 4096; i++) {
        String parent = "t" + (i <= 32 ? i - 1 : 0);
        terms.add(new SearchIndexStore.IndexedTerm("TAX", "t" + i, "Taxon " + i, false, null,
            i < 32, Math.max(0, 32 - i), parent, parent, null));
      }
      store.replaceOntology("TAX", "v1", "now", terms, Map.of());
      // Count SQLite VM instructions instead of elapsed time. Indexed lookups along this path
      // stay well below this ceiling. A scan of 4097 terms per ancestor would interrupt the query.
      org.sqlite.ProgressHandler.setHandler(db, 100_000, new org.sqlite.ProgressHandler() {
        @Override protected int progress() { return 1; }
      });
      try {
        var ancestors = store.ancestors("TAX", "t32", 64);
        assertEquals(32, ancestors.size());
        assertEquals("t0", ancestors.getFirst().iri());
        assertEquals("t31", ancestors.getLast().iri());
      } finally {
        org.sqlite.ProgressHandler.clearHandler(db);
      }
    }
  }

  @Test
  public void ancestorLookupFollowsOnlyTheRequestedOntologyAndHonoursDepth() throws Exception {
    for (String acronym : List.of("ONE", "TWO")) {
      index.replaceOntology(acronym, "v1", "now", List.of(
          new SearchIndexStore.IndexedTerm(acronym, "root-" + acronym, "Root", false, null, true, 2),
          new SearchIndexStore.IndexedTerm(acronym, "middle", "Middle", false, null, true, 1,
              "root-" + acronym, "Root", null),
          new SearchIndexStore.IndexedTerm(acronym, "child", "Child", false, null, false, 0,
              "middle", "Middle", null)), Map.of());
    }
    assertEquals(List.of("root-TWO", "middle"), index.ancestors("TWO", "child", 8).stream()
        .map(SearchIndexStore.IndexedTerm::iri).toList());
    assertEquals(List.of("ONE"), index.ancestors("ONE", "child", 1).stream()
        .map(SearchIndexStore.IndexedTerm::acronym).toList());
    assertTrue(index.ancestors("ONE", "root-ONE", 8).isEmpty());
  }

  @Test
  public void wholeWordRankUsesLiteralPunctuationAndOnlyTheSnapshotWordBoundaries() throws Exception {
    String separators = " ,-()/;:.'[]";
    var terms = new java.util.ArrayList<SearchIndexStore.IndexedTerm>();
    for (char separator : separators.toCharArray()) {
      terms.add(new SearchIndexStore.IndexedTerm("WORDS", "boundary-" + (int) separator,
          "long" + separator + "cell" + separator + "name", false, null, false, 0));
    }
    terms.add(new SearchIndexStore.IndexedTerm("WORDS", "prefix", "cells", false, null, false, 0));
    terms.add(new SearchIndexStore.IndexedTerm("WORDS", "underscore", "A_cell", false, null, false, 0));
    terms.add(new SearchIndexStore.IndexedTerm("WORDS", "tab", "A\tcell", false, null, false, 0));
    terms.add(new SearchIndexStore.IndexedTerm("WORDS", "dash", "ab-cd", false, null, false, 0));
    terms.add(new SearchIndexStore.IndexedTerm("WORDS", "star", "X ab*cd", false, null, false, 0));
    terms.add(new SearchIndexStore.IndexedTerm("WORDS", "question", "X ab?cd", false, null, false, 0));
    index.replaceOntology("WORDS", "v1", "now", terms, Map.of());

    var scope = List.of("WORDS");
    var rows = orderedIris(index.searchByLabelRange("cell", scope, false, 0, 30));
    assertEquals(separators.length(), rows.indexOf("prefix"));
    assertTrue(rows.indexOf("underscore") > rows.indexOf("prefix"));
    assertTrue(rows.indexOf("tab") > rows.indexOf("prefix"));
    assertEquals("star", index.search("ab*cd", scope, 1).get(0).term().iri());
    assertEquals("question", index.search("ab?cd", scope, 1).get(0).term().iri());
  }

  @Test
  public void aScopeCoveringMostOfTheIndexStillFiltersCountsAndWholeLabelGroups() throws Exception {
    index.replaceOntology("EXCLUDED", "v1", "now",
        List.of(new SearchIndexStore.IndexedTerm("EXCLUDED", "http://excluded/melanoma", "melanoma",
            false, null, true, 10)), Map.of());
    index.rebuildFullText();
    var scope = List.of("EX", "OTHER");
    assertEquals(2, index.matchCount("melanoma", scope, false, 100));
    assertEquals(1, index.matchCount("melanoma", scope, true, 100));
    assertEquals(1, index.matchCount("melanoma", scope, false, true, 100));
    assertEquals(List.of("EX", "OTHER"), index.searchByLabelRange("melanoma", scope, false, 0, 1)
        .stream().map(h -> h.term().acronym()).sorted().toList());
    assertTrue(index.searchByLabelRange("melanoma", scope, false, 1, 1).isEmpty());
    assertEquals(3, index.matchCount("melanoma", List.of("EX", "OTHER", "EXCLUDED"), false, 100));
  }

  @Test
  public void aQuerySpansEveryIndexedOntology() throws Exception {
    List<SearchIndexStore.IndexHit> hits = index.search("melanoma", List.of(), 20);
    assertEquals(List.of("EX", "OTHER"),
        hits.stream().map(h -> h.term().acronym()).sorted().toList());
  }

  @Test
  public void aQueryCanBeNarrowedToNamedOntologies() throws Exception {
    List<SearchIndexStore.IndexHit> hits = index.search("melanoma", List.of("OTHER"), 20);
    assertEquals(1, hits.size());
    assertEquals("OTHER", hits.get(0).term().acronym());
  }

  @Test
  public void ontologyDiscoveryDoesNotLoseLaterSourcesOrCountMatchingNamesTwice() throws Exception {
    var many = java.util.stream.IntStream.range(0, 10_001)
        .mapToObj(i -> new SearchIndexStore.IndexedTerm("AAA", "http://aaa/" + i,
            "organ " + i, false, null, false, 0)).toList();
    index.replaceOntology("AAA", "a1", "now", many, Map.of());
    index.replaceOntology("UBERON", "u1", "now", List.of(
        new SearchIndexStore.IndexedTerm("UBERON", "http://uberon/organ", "organ", false, null, false, 0)),
        Map.of("http://uberon/organ", List.of(
            new SearchIndexStore.IndexedName("synonym", "en", "body organ"),
            new SearchIndexStore.IndexedName("synonym", "en", "organ system"))));

    assertEquals(List.of(new SearchIndexStore.VocabularyMatch("AAA", 10_001),
        new SearchIndexStore.VocabularyMatch("UBERON", 1)), index.vocabularyFacet("organ"));
    // A fresh lookup must reflect re-ingestion, including retired terms.
    index.replaceOntology("AAA", "a2", "later", List.of(), Map.of());
    assertEquals(List.of(new SearchIndexStore.VocabularyMatch("UBERON", 1)), index.vocabularyFacet("organ"));
  }

  @Test
  public void ontologyDiscoveryUsesTheSameResidualTokensAndDiacriticFoldingAsTermSearch() throws Exception {
    index.replaceOntology("CHEM", "c1", "now", List.of(
        new SearchIndexStore.IndexedTerm("CHEM", "http://chem/d", "D-mannitol", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("CHEM", "http://chem/l", "L-mannitol", false, null, false, 0)), Map.of());
    assertEquals(List.of(new SearchIndexStore.VocabularyMatch("CHEM", 1)), index.vocabularyFacet("D-mannitol"));
    assertEquals(List.of(new SearchIndexStore.VocabularyMatch("EX", 1)), index.vocabularyFacet("aquifere"));
    assertEquals(List.of(), index.vocabularyFacet("?!"));
  }

  @Test
  public void aTokenMatchesAsAPrefix() throws Exception {
    // What a picker's search means: "melano" reaches melanoma while it is still being typed.
    assertEquals(2, index.search("melano", List.of(), 20).size());
    assertEquals(0, index.search("elanoma", List.of(), 20).size(),
        "a prefix, not a substring — this is where the index and the snapshot differ");
  }

  @Test
  public void diacriticsAreFolded() throws Exception {
    List<SearchIndexStore.IndexHit> hits = index.search("aquifere", List.of(), 20);
    assertEquals(1, hits.size(), "the snapshot's LIKE cannot do this: SQLite folds ASCII case only");
    assertEquals("aquifère", hits.get(0).matched().get(0).value());
    assertEquals("fr", hits.get(0).matched().get(0).lang());
  }

  @Test
  public void aTermMatchedThroughASynonymSaysSo() throws Exception {
    List<SearchIndexStore.IndexHit> hits = index.search("malignant", List.of(), 20);
    assertEquals(1, hits.size());
    assertEquals("melanoma", hits.get(0).term().prefLabel());
    assertEquals("malignant melanoma", hits.get(0).matched().get(0).value());
  }

  @Test
  public void structuralFactsTravelWithTheTerm() throws Exception {
    // The branch results need these, and reading them per row from a snapshot is what the index exists
    // to avoid.
    SearchIndexStore.IndexedTerm term = index.search("melanoma", List.of("EX"), 20).get(0).term();
    assertTrue(term.hasChildren());
    assertEquals(31, term.descendantCount());

    SearchIndexStore.IndexedTerm obsolete = index.search("hound", List.of(), 20).get(0).term();
    assertTrue(obsolete.obsolete());
    assertEquals("http://ex/dog", obsolete.replacedBy());
  }

  @Test
  public void reindexingAnOntologyReplacesItRatherThanAddingToIt() throws Exception {
    index.replaceOntology("EX", "hash-v2", "2026-08-14T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("EX", "http://ex/wolf", "wolf", false, null, false, 0)),
        Map.of());
    index.rebuildFullText();

    assertEquals("hash-v2", index.indexedVersion("EX").orElseThrow());
    assertTrue(index.search("wolf", List.of(), 20).size() == 1);
    // A re-ingest can retire a term; merging would leave it searchable against a version that no
    // longer contains it.
    assertEquals(0, index.search("aquifere", List.of(), 20).size());
    assertEquals(1, index.search("melanoma", List.of(), 20).size(), "OTHER's melanoma is untouched");
  }

  @Test
  public void theIndexKnowsWhatVersionItHoldsOfEach() throws Exception {
    assertEquals(Map.of("EX", "hash-v1", "OTHER", "hash-o1"), index.indexedVersions());
    assertEquals(2, index.indexedOntologyCount());
    assertEquals(4, index.termCount());
    assertTrue(index.indexedVersion("NOSUCH").isEmpty());
  }

  @Test
  public void anOntologyWhoseAcronymSplitsIntoTokensStillScopesToItself() throws Exception {
    // The tokenizer splits on punctuation, so an acronym written into the index as text would let a
    // search scoped to MESH answer from RH-MESH as well. 191 of the 1,266 acronyms carry a hyphen or
    // an underscore, so this is the common case rather than the odd one.
    index.replaceOntology("MESH", "hash-m1", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("MESH", "http://mesh/1", "aspirin", false, null, false, 0)),
        Map.of());
    index.replaceOntology("RH-MESH", "hash-r1", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("RH-MESH", "http://rh/1", "aspirin", false, null, false, 0)),
        Map.of());
    index.rebuildFullText();

    List<SearchIndexStore.IndexHit> mesh = index.search("aspirin", List.of("MESH"), 10);
    assertEquals(1, mesh.size());
    assertEquals("MESH", mesh.get(0).term().acronym());

    List<SearchIndexStore.IndexHit> rh = index.search("aspirin", List.of("RH-MESH"), 10);
    assertEquals(1, rh.size());
    assertEquals("RH-MESH", rh.get(0).term().acronym());
  }

  @Test
  public void oneTokenStandsForOneOntology() {
    // Stripping the punctuation instead would collide these, and they hold different terms.
    assertNotEquals(SearchIndexStore.ontToken("COVID-19"), SearchIndexStore.ontToken("COVID19"));
    assertNotEquals(SearchIndexStore.ontToken("APOLLO-SV"), SearchIndexStore.ontToken("APOLLO_SV"));
    // One token to the tokenizer, so a scope cannot be answered by half of an acronym.
    assertEquals(1, SearchIndexStore.matchTokens(SearchIndexStore.ontToken("RH-MESH")).size());
  }

  @Test
  public void punctuationInAQueryIsTextRatherThanSyntax() {
    // FTS5 reads bare -, *, ", ( and OR as operators, and ontology labels are full of them.
    assertEquals("\"or\"*", SearchIndexStore.toPrefixMatch("OR"));
    assertEquals("", SearchIndexStore.toPrefixMatch("  -  "));
    assertFalse(SearchIndexStore.toPrefixMatch("a\"b").contains("a\"b"));
  }

  @Test
  public void aShortTokenIsHeldBackOnlyWhenAnotherTokenCanCarryTheMatch() {
    // "diabetes" is long enough to find the rows on its own, so "2" waits and is applied to them.
    SearchIndexStore.MatchPlan held = SearchIndexStore.toMatchPlan("type-2 diabetes");
    assertEquals("\"type\"* \"diabetes\"*", held.match());
    assertEquals(List.of("2"), held.residual());

    // Nothing here can carry it, so the query is put to the index whole, exactly as before.
    SearchIndexStore.MatchPlan whole = SearchIndexStore.toMatchPlan("e coli");
    assertEquals("\"e\"* \"coli\"*", whole.match());
    assertTrue(whole.residual().isEmpty());

    // A query with nothing short about it is unchanged either way.
    assertEquals("\"mannitol\"*", SearchIndexStore.toMatchPlan("mannitol").match());
  }

  @Test
  public void lettersSetApartBySymbolsAreMatchedAsWords() {
    // As a prefix the letter of "C++" asks for every name with a word that begins with c.
    assertEquals("\"c\"", SearchIndexStore.toMatchPlan("C++").match());
    assertEquals("\"k\"", SearchIndexStore.toMatchPlan("K+", true).match());
    assertEquals("\"h\" \"e\"", SearchIndexStore.toMatchPlan("H&E").match());
    // A letter with no symbol, and a word with one, can still be the start of a longer word.
    assertEquals("\"c\"*", SearchIndexStore.toMatchPlan("c").match());
    assertEquals("\"h\"* \"e\"*", SearchIndexStore.toMatchPlan("h e").match());
    assertEquals("\"er\"*", SearchIndexStore.toMatchPlan("ER+").match());
  }

  @Test
  public void aSingleLetterCanBeHeldBackWhereverAWordRemains() {
    // A possessive leaves a one-letter token, because the index splits on the apostrophe.
    SearchIndexStore.MatchPlan held = SearchIndexStore.toMatchPlan("Crohn's disease", true);
    assertEquals("\"crohn\"* \"disease\"*", held.match());
    assertEquals(List.of("s"), held.residual());
    assertEquals(SearchIndexStore.toMatchPlan("e coli", true),
        new SearchIndexStore.MatchPlan("\"coli\"*", List.of("e")));

    // Two letters stay with the rule that needs a long token, and a query of short tokens stays whole.
    assertTrue(SearchIndexStore.toMatchPlan("cell ca", true).residual().isEmpty());
    assertTrue(SearchIndexStore.toMatchPlan("e co", true).residual().isEmpty());
    // Where a long token already carries the match, both forms hold the same tokens.
    assertEquals(SearchIndexStore.toMatchPlan("type-2 diabetes"), SearchIndexStore.toMatchPlan("type-2 diabetes", true));
  }

  @Test
  public void aSingleLetterIsHeldBackOnlyWhileFewNamesRemainForItToBeCheckedAgainst() throws Exception {
    index.replaceOntology("VIT", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("VIT", "http://vit/d", "vitamin D", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("VIT", "http://vit/d2", "vitamin D2", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("VIT", "http://vit/k", "vitamin K", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("VIT", "http://vit/c", "vitamin C", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("VIT", "http://vit/b12", "vitamin B12", false, null, false, 0)), Map.of());
    index.rebuildFullText();

    // Five names carry "vitamin". Within the limit, "d" waits and is checked against those five.
    index.residualRowLimit(5);
    assertEquals(List.of("d"), index.planFor("vitamin d", List.of()).residual());
    List<String> held = iris(index.searchByLabelRange("vitamin d", List.of(), false, 0, 20));
    int heldCount = index.matchCount("vitamin d", List.of(), false, 100);

    // Past the limit the index applies "d" itself, and the answer is the same.
    index.residualRowLimit(4);
    assertTrue(index.planFor("vitamin d", List.of()).residual().isEmpty());
    assertEquals(held, iris(index.searchByLabelRange("vitamin d", List.of(), false, 0, 20)));
    assertEquals(heldCount, index.matchCount("vitamin d", List.of(), false, 100));
    assertEquals(List.of("http://vit/d", "http://vit/d2"), held);
    assertEquals(List.of(new SearchIndexStore.VocabularyMatch("VIT", 2)), index.vocabularyFacet("vitamin d"));

    // The limit counts the names in the scope asked for, so a scope with nothing in it holds back.
    assertEquals(List.of("d"), index.planFor("vitamin d", List.of("EX")).residual());
    var scoped = index.searchLabelPages("vitamin d", List.of("EX"), 0, 1, 10, null, null, true);
    assertNull(scoped.vocabulary(),
        "a different corpus match plan requires the standalone vocabulary facet");
  }

  private static List<String> iris(List<SearchIndexStore.IndexHit> hits) {
    return hits.stream().map(hit -> hit.term().iri()).sorted().toList();
  }

  @Test
  public void aHeldBackTokenIsAppliedBeforeTheUnpagedSearchLimitsItsRows() throws Exception {
    // Eight short names match "type" and "diabetes" and hold no token beginning with 2. They rank
    // ahead of the one name that does, and the query asks the index for four rows for one term.
    List<SearchIndexStore.IndexedTerm> terms = new java.util.ArrayList<>();
    for (char letter = 'a'; letter <= 'h'; letter++) {
      terms.add(new SearchIndexStore.IndexedTerm("DIAB", "http://diab/" + letter, "type " + letter + " diabetes",
          false, null, false, 0));
    }
    terms.add(new SearchIndexStore.IndexedTerm("DIAB", "http://diab/2", "type 2 diabetes of the young",
        false, null, false, 0));
    index.replaceOntology("DIAB", "d1", "now", terms, Map.of());
    index.rebuildFullText();

    assertEquals(List.of("2"), SearchIndexStore.toMatchPlan("type-2 diabetes").residual());
    List<SearchIndexStore.IndexHit> hits = index.search("type-2 diabetes", List.of(), 1);
    assertEquals(1, hits.size());
    assertEquals("http://diab/2", hits.get(0).term().iri());
  }

  @Test
  public void aHeldBackTokenFoldsANameAsTheIndexDoes() {
    // The index reaches these names through "e" and "a", so a held-back token must as well.
    assertTrue(SearchIndexStore.carriesResidual("échoendoscopie colique", List.of("e")));
    assertTrue(SearchIndexStore.carriesResidual("groupe électrogène à essence", List.of("a")));
    assertTrue(SearchIndexStore.carriesResidual("Ångström unit", List.of("a")));
    assertFalse(SearchIndexStore.carriesResidual("école", List.of("c")));
    // A query typed with the diacritic is read as the same tokens, and holds back the same one.
    assertEquals(List.of("e", "coli"), SearchIndexStore.matchTokens("É coli"));
    assertEquals(List.of("e"), SearchIndexStore.toMatchPlan("É coli", true).residual());
  }

  @Test
  public void foldingAgreesWithTheIndexTokenizerForLatinGreekAndCyrillicLetters() throws Exception {
    // One token around each code point, put through the tokenizer the index is built with.
    java.util.Map<Integer, List<String>> indexed = new java.util.TreeMap<>();
    try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
         java.sql.Statement st = c.createStatement()) {
      st.execute("CREATE VIRTUAL TABLE t USING fts5(v, tokenize=\"" + SearchIndexStore.TOKENIZER + "\")");
      st.execute("CREATE VIRTUAL TABLE tv USING fts5vocab(t, instance)");
      try (java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO t(rowid, v) VALUES (?, ?)")) {
        for (int codePoint = 0x80; codePoint <= 0x1EFF; codePoint++) {
          boolean covered = codePoint <= 0x0527 || codePoint >= 0x1E00;
          // U+037F entered Unicode after the tokenizer's tables were drawn, so it is not lower-cased.
          if (!covered || codePoint == 0x037F || Character.getType(codePoint) == Character.UNASSIGNED) {
            continue;
          }
          ps.setInt(1, codePoint);
          ps.setString(2, "q" + Character.toString(codePoint) + "z");
          ps.addBatch();
        }
        ps.executeBatch();
      }
      try (java.sql.ResultSet rs = st.executeQuery("SELECT doc, term FROM tv ORDER BY doc, offset")) {
        while (rs.next()) {
          indexed.computeIfAbsent(rs.getInt(1), k -> new java.util.ArrayList<>()).add(rs.getString(2));
        }
      }
    }
    assertTrue(indexed.size() > 1400, "the tokenizer answered for " + indexed.size() + " code points");
    for (var entry : indexed.entrySet()) {
      assertEquals(entry.getValue(), SearchIndexStore.matchTokens("q" + Character.toString(entry.getKey()) + "z"),
          () -> String.format("U+%04X %s", entry.getKey(), Character.getName(entry.getKey())));
    }
  }

  @Test
  public void aHeldBackTokenMatchesTheStartOfAWordJustAsTheIndexWould() {
    // The rule has to be the prefix match it replaced: "d" reaches "D2", which is why holding it
    // back cannot become an exact comparison.
    assertTrue(SearchIndexStore.carriesResidual("vitamin D2 deficiency", List.of("d")));
    assertTrue(SearchIndexStore.carriesResidual("N,N'-diphenylthiourea", List.of("n")));
    // Any token may carry it, which is why "deficiency" would answer for "d" and this does not.
    assertFalse(SearchIndexStore.carriesResidual("vitamin C", List.of("d")));
    assertTrue(SearchIndexStore.carriesResidual("anything", List.of()));
  }

  @Test
  public void wholeWordsOutrankPrefixesInSearchAndLabelPagesWithoutChangingCounts() throws Exception {
    index.replaceOntology("MESH", "m1", "now", List.of(
        new SearchIndexStore.IndexedTerm("MESH", "asthma", "Asthma", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("MESH", "drug", "asthmalgine", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("MESH", "occupational", "Asthma, Occupational", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("MESH", "cough", "Cough-Variant Asthma", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("MESH", "retired", "Old asthma", true, null, true, 1),
        new SearchIndexStore.IndexedTerm("MESH", "synonym", "Other condition", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("MESH", "hidden", "Typo", false, null, true, 1)),
        Map.of("synonym", List.of(new SearchIndexStore.IndexedName("synonym", "en", "Occupational asthma")),
            "hidden", List.of(new SearchIndexStore.IndexedName("skos:hiddenLabel", "en", "asthma"))));
    index.rebuildFullText();

    var scope = List.of("MESH");
    var expected = List.of("asthma", "occupational", "cough", "synonym", "drug", "hidden", "retired");
    for (boolean branchesOnly : List.of(false, true)) {
      assertEquals(expected, orderedIris(index.search("ASTHMA", scope, branchesOnly, 20)));
      assertEquals(expected, orderedIris(index.searchByLabelRange("asthma", scope, branchesOnly, 0, 20)));
      assertEquals(expected.subList(0, 2), orderedIris(index.search("asthma", scope, branchesOnly, 2)));
      for (int offset = 0; offset < expected.size(); offset += 2) {
        assertEquals(expected.subList(offset, Math.min(offset + 2, expected.size())),
            orderedIris(index.searchByLabelPage("asthma", scope, branchesOnly, offset / 2 + 1, 2)));
      }
      assertTrue(index.searchByLabelRange("asthma", scope, branchesOnly, 7, 2).isEmpty());
      assertEquals(7, index.matchCount("asthma", scope, false, branchesOnly, 100));
      assertEquals(7, index.matchCount("asthma", scope, true, branchesOnly, 100));
    }
  }

  @Test
  public void exactNameGuardPreservesAsciiCaseAndTheDistinctionBetweenExactAndFoldedNames() throws Exception {
    var scope = List.of("EX");
    index.replaceOntology("EX", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("EX", "accent", "Café", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("EX", "literal", "CAFE", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("EX", "alias", "Coffee", false, null, true, 1)),
        Map.of("alias", List.of(new SearchIndexStore.IndexedName("hasExactSynonym", "en", "Cafe"))));
    var expected = List.of("literal", "alias", "accent");
    assertEquals(expected, orderedIris(index.search("cAfE", scope, 5)));
    assertEquals(expected, orderedIris(index.searchLabelPage("cAfE", scope, false, 0, 5, 10, null).hits()));
    assertEquals(expected, orderedIris(index.searchLabelPages("cAfE", scope, 0, 5, 10, null, null).branches().hits()));
    assertEquals("accent", index.search("café", scope, 1).get(0).term().iri());
  }

  @Test
  public void asciiSpaceCheckKeepsWholeWordsAfterEmbeddedNullsAheadOfShortPrefixes() throws Exception {
    index.replaceOntology("WORDS", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("WORDS", "prefix", "CELLs", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("WORDS", "after", "cellular\0 CELL ", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("WORDS", "upper", "Some CELL type", false, null, true, 1)), Map.of());
    var scope = List.of("WORDS");
    var expected = List.of("after", "upper", "prefix");
    assertEquals(expected, orderedIris(index.search("ceLL", scope, 3)));
    var pages = index.searchLabelPages("ceLL", scope, 0, 3, 10, null, null);
    assertEquals(expected, orderedIris(pages.classes().hits()));
    assertEquals(expected, orderedIris(pages.branches().hits()));
  }

  @Test
  public void wordEndShortcutKeepsEverySeparatorAndFindsALaterCompleteWord() throws Exception {
    var terms = new java.util.ArrayList<SearchIndexStore.IndexedTerm>();
    for (char separator : " ,-()/;:.'[]".toCharArray()) {
      terms.add(new SearchIndexStore.IndexedTerm("SEP", "id-" + (int) separator,
          "cellular" + separator + "CELL" + separator + "type", false, null, true, 1, null, null, null));
    }
    terms.add(new SearchIndexStore.IndexedTerm("SEP", "prefix", "cellular", false, null, true, 1, null, null, null));
    index.replaceOntology("SEP", "v1", "now", terms, Map.of());
    var page = index.searchLabelPages("cell", List.of("SEP"), 0, 30, 50, null, null, true);
    assertEquals(terms.size(), page.classes().hits().size());
    assertEquals("prefix", page.classes().hits().get(terms.size() - 1).term().iri());
    assertEquals(page.classes().hits(), page.branches().hits());
  }

  @Test
  public void wholeWordRankingMatchesEveryQueryWordAcrossPunctuation() throws Exception {
    index.replaceOntology("TEST", "t1", "now", List.of(
        new SearchIndexStore.IndexedTerm("TEST", "prefix", "Breast carcinomatosis", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("TEST", "whole", "Breast (ductal) carcinoma", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("TEST", "exact", "Breast carcinoma", false, null, false, 0)), Map.of());
    index.rebuildFullText();
    for (String query : List.of("breast carcinoma", "breast-carcinoma", " carcinoma   breast ")) {
      var expected = List.of("exact", "whole", "prefix");
      assertEquals(expected, orderedIris(index.search(query, List.of("TEST"), 20)));
      assertEquals(expected, orderedIris(index.searchByLabelRange(query, List.of("TEST"), false, 0, 20)));
      assertEquals(3, index.matchCount(query, List.of("TEST"), false, 100));
    }
  }

  private static List<String> orderedIris(List<SearchIndexStore.IndexHit> hits) {
    return hits.stream().map(hit -> hit.term().iri()).toList();
  }

  @Test
  public void aLabelIsRankedByTheLengthOfItsBestNameRatherThanItsShortest() throws Exception {
    // Every label has a whole-word synonym. "Cellule" also matches through its own shorter prefix,
    // and "Pair" through the shorter prefix of a second term. Neither length may be borrowed.
    index.replaceOntology("TEST", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("TEST", "one-term", "Cellule", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("TEST", "pair-word", "Pair", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("TEST", "pair-prefix", "Pair", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("TEST", "whole", "Whole", false, null, false, 0)),
        Map.of("one-term", List.of(new SearchIndexStore.IndexedName("synonym", "en", "primary blood cell")),
            "pair-word", List.of(new SearchIndexStore.IndexedName("synonym", "en", "primitive blood cell")),
            "pair-prefix", List.of(new SearchIndexStore.IndexedName("synonym", "en", "cells")),
            "whole", List.of(new SearchIndexStore.IndexedName("synonym", "en", "blood cell"))));
    assertGroupedLabelsFollowSearch(List.of("Whole", "Cellule", "Pair"), false);
  }

  @Test
  public void anObsoleteTermDoesNotLendItsRankToALiveTermWithTheSameLabel() throws Exception {
    index.replaceOntology("TEST", "v1", "now", List.of(
        new SearchIndexStore.IndexedTerm("TEST", "live", "Shared", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("TEST", "retired", "Shared", true, null, true, 1),
        new SearchIndexStore.IndexedTerm("TEST", "whole", "Whole", false, null, true, 1),
        new SearchIndexStore.IndexedTerm("TEST", "gone", "Gone", true, null, true, 1)),
        Map.of("live", List.of(new SearchIndexStore.IndexedName("synonym", "en", "cellular thing")),
            "retired", List.of(new SearchIndexStore.IndexedName("synonym", "en", "cell")),
            "whole", List.of(new SearchIndexStore.IndexedName("synonym", "en", "blood cell")),
            "gone", List.of(new SearchIndexStore.IndexedName("synonym", "en", "cell"))));
    // "Shared" stays ahead of the wholly retired label, on the strength of its live term alone.
    assertGroupedLabelsFollowSearch(List.of("Whole", "Shared", "Gone"), false);
    assertGroupedLabelsFollowSearch(List.of("Whole", "Shared", "Gone"), true);
    assertEquals(List.of("live", "retired"),
        orderedIris(index.searchByLabelRange("cell", List.of("TEST"), false, 1, 1)));
  }

  @Test
  public void labelsWithAccentedCapitalsKeepTheirPlaceAndStayContiguous() throws Exception {
    // SQLite folds "CELL É" to "cell É". Java's lower case is "cell é", which is a different label.
    for (String source : List.of("A", "B")) {
      String word = "A".equals(source) ? "CELL " : "Cell ";
      index.replaceOntology(source, "v1", "now", List.of(
          new SearchIndexStore.IndexedTerm(source, source + ":u", word + "Ü", false, null, true, 1),
          new SearchIndexStore.IndexedTerm(source, source + ":e", word + "É", false, null, true, 1),
          new SearchIndexStore.IndexedTerm(source, source + ":z", word + "zone", false, null, true, 1)), Map.of());
    }
    var scope = List.of("A", "B");
    var expected = List.of("A:e", "B:e", "A:u", "B:u", "A:z", "B:z");
    for (boolean folded : List.of(false, true)) {
      if (folded) index.rebuildLabelOrder();
      var pages = index.searchLabelPages("cell", scope, 0, 10, 99, null, null, true);
      assertEquals(3, pages.classes().labels());
      assertEquals(expected, orderedIris(pages.classes().hits()));
      for (boolean branch : List.of(false, true)) {
        assertEquals(branch ? pages.branches() : pages.classes(),
            index.searchLabelPage("cell", scope, branch, 0, 10, 99, null));
      }
    }
  }

  /** Every grouped path, on one page and paged label by label, orders labels as ungrouped hits do. */
  private void assertGroupedLabelsFollowSearch(List<String> expected, boolean branch) throws Exception {
    var scope = List.of("TEST");
    assertEquals(expected, distinctLabels(index.search("cell", scope, branch, 20)));
    for (boolean folded : List.of(false, true)) {
      if (folded) index.rebuildLabelOrder();
      for (int size : List.of(expected.size(), 1)) {
        for (int offset = 0; offset < expected.size(); offset += size) {
          var single = index.searchLabelPage("cell", scope, branch, offset, size, 99, null);
          assertEquals(expected.subList(offset, offset + size), distinctLabels(single.hits()));
          for (boolean facets : List.of(false, true)) {
            var pair = index.searchLabelPages("cell", scope, offset, size, 99, null, null, facets);
            assertEquals(single, branch ? pair.branches() : pair.classes());
          }
        }
      }
    }
  }

  private static List<String> distinctLabels(List<SearchIndexStore.IndexHit> hits) {
    return hits.stream().map(hit -> hit.term().prefLabel()).distinct().toList();
  }

  @Test
  public void anExactNameOutranksALongerOneThatMerelyContainsIt() throws Exception {
    // The cap truncates before a caller can reorder, so this ranking decides which candidates a
    // caller ever sees. Ordering by label length alone would lead with a coded vocabulary's "49".
    index.replaceOntology("CODED", "hash-c1", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("CODED", "http://coded/49", "49", false, null, false, 0),
            new SearchIndexStore.IndexedTerm("CODED", "http://coded/m", "melanoma of skin", false, null, false, 0)),
        Map.of("http://coded/49", List.of(new SearchIndexStore.IndexedName("synonym", "en", "melanoma stage 49"))));
    index.rebuildFullText();

    List<SearchIndexStore.IndexHit> hits = index.search("melanoma", List.of(), 10);
    assertEquals("melanoma", hits.get(0).term().prefLabel(), "the exact name first");
    assertEquals("49", hits.get(hits.size() - 1).term().prefLabel(), "the coded one last, not first");
  }

  @Test
  public void aQueryOfPurePunctuationMatchesNothingRatherThanThrowing() throws Exception {
    assertEquals(0, index.search("---", List.of(), 20).size());
    assertEquals(0, index.search("", List.of(), 20).size());
  }

  /**
   * Opening the index to serve it never creates the file. A mistyped path used to leave an empty
   * index there, and the server then reported corpus-wide search as enabled and found nothing.
   */
  @Test
  public void openingForReadRefusesAMissingFileAndCreatesNothing(@TempDir Path dir) {
    Path missing = dir.resolve("search-index.sqlite");

    assertThrows(SQLException.class, () -> SearchIndexStore.openForRead(missing.toString()));
    assertFalse(Files.exists(missing), "opening for read created the missing file");
  }

  @Test
  public void concurrentPagesShareOnlyOverlappingReadsOfTheSameVersion(@TempDir Path dir) throws Exception {
    String url = "jdbc:sqlite:" + dir.resolve("reads.sqlite");
    try (var owner = java.sql.DriverManager.getConnection(url);
         var reader = java.sql.DriverManager.getConnection(url);
         var writer = java.sql.DriverManager.getConnection(url);
         var changes = writer.createStatement()) {
      changes.execute("PRAGMA journal_mode=WAL");
      changes.execute("CREATE TABLE changes (id INTEGER PRIMARY KEY)");
      var pages = new SearchIndexStore.ConcurrentPages<String, String>();
      for (String scenario : List.of("stable", "changed", "failure", "interrupted")) {
        var waiting = new FutureTask<>(() -> pages.read("same", reader, () -> "independent"));
        var thread = new Thread(waiting);
        thread.setDaemon(true);
        SearchIndexStore.PageRead<String> work = () -> {
          thread.start();
          // Hold the owner until the other request is blocked on the result, without
          // assuming a particular scheduler delay or query duration.
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
          while (thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline && !waiting.isDone()) {
            java.util.concurrent.locks.LockSupport.parkNanos(100_000);
          }
          assertEquals(Thread.State.WAITING, thread.getState());
          assertEquals("other", pages.read("next", owner, () -> "other"));
          if ("changed".equals(scenario)) changes.execute("INSERT INTO changes DEFAULT VALUES");
          if ("failure".equals(scenario)) throw new SQLException("test read failed");
          if ("interrupted".equals(scenario)) {
            thread.interrupt();
            try {
              var thrown = assertThrows(java.util.concurrent.ExecutionException.class,
                  () -> waiting.get(5, TimeUnit.SECONDS));
              assertTrue(thrown.getCause() instanceof SQLException);
            } finally {
              assertTrue(waiting.isDone());
            }
          }
          return "first";
        };
        if ("failure".equals(scenario)) {
          assertThrows(SQLException.class, () -> pages.read("same", owner, work));
        } else {
          assertEquals("first", pages.read("same", owner, work));
        }
        if (!"interrupted".equals(scenario)) {
          assertEquals("stable".equals(scenario) ? "first" : "independent", waiting.get(5, TimeUnit.SECONDS));
        }
        assertEquals("fresh", pages.read("same", owner, () -> "fresh"));
      }
    }
  }

  @Test
  public void concurrentRankingsKeepSeparateCapsNamesAndBranchEligibility(@TempDir Path dir) throws Exception {
    String path = dir.resolve("ranked.sqlite").toString();
    try (var writer = SearchIndexStore.openFile(path)) {
      writer.initSchema();
      for (String acronym : List.of("A", "B", "C")) {
        writer.replaceOntology(acronym, "v1", "now", List.of(
            new SearchIndexStore.IndexedTerm(acronym, acronym, "Cell", false, null, !"C".equals(acronym), 3)),
            Map.of(acronym, List.of(new SearchIndexStore.IndexedName("label", "en", "Cell"))));
      }
      writer.rebuildLabelOrder();
    }
    try (var reader = SearchIndexStore.openForRead(path)) {
      var forward = java.util.Comparator.comparing((SearchIndexStore.IndexHit h) -> h.term().iri());
      var workers = java.util.concurrent.Executors.newFixedThreadPool(4);
      try {
        var barrier = new java.util.concurrent.CyclicBarrier(4);
        var calls = new java.util.ArrayList<java.util.concurrent.Future<SearchIndexStore.LabelPages>>();
        for (int i = 0; i < 4; i++) {
          boolean reverse = i % 2 != 0;
          calls.add(workers.submit(() -> {
            barrier.await(5, TimeUnit.SECONDS);
            return reader.searchLabelPages("cell", List.of("A", "B", "C"), 0, 1, reverse ? 1 : 10,
                reverse ? forward.reversed() : forward, reverse ? forward : forward.reversed(), true);
          }));
        }
        for (int i = 0; i < calls.size(); i++) {
          var pages = calls.get(i).get(10, TimeUnit.SECONDS);
          boolean reverse = i % 2 != 0;
          assertEquals(reverse ? List.of("C", "B", "A") : List.of("A", "B", "C"), orderedIris(pages.classes().hits()));
          assertEquals(reverse ? List.of("A", "B") : List.of("B", "A"), orderedIris(pages.branches().hits()));
          assertEquals(reverse ? 1 : 3, pages.classes().terms());
          assertEquals(reverse ? 1 : 2, pages.branches().terms());
          for (var hit : pages.classes().hits()) {
            assertEquals(2, hit.matched().size());
            hit.matched().clear();
          }
        }
      } finally {
        workers.shutdownNow();
      }
    }
  }

  @Test
  public void fileReadersSeeReplacedGroupsAndFacetCountsOnEveryConnection(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("search-index.sqlite");
    writeIndex(file);
    try (var served = SearchIndexStore.openForRead(file.toString());
         var writer = SearchIndexStore.openFile(file.toString())) {
      var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
      try {
        java.util.concurrent.Callable<SearchIndexStore.LabelPages> page =
            () -> served.searchLabelPages("melanoma", List.of(), 0, 10, 100, null, null, true);
        var before = page.call();
        assertEquals(List.of(new SearchIndexStore.VocabularyMatch("EX", 1)), before.vocabulary());
        assertEquals(0, before.branches().terms());
        assertEquals(before, worker.submit(page).get());

        writer.replaceOntology("EX", "hash-v2", "2026-08-14T00:00:00Z", List.of(
            new SearchIndexStore.IndexedTerm("EX", "root", "Melanoma", false, null, true, 2),
            new SearchIndexStore.IndexedTerm("EX", "leaf", "Melanoma", false, null, false, 0)),
            Map.of("root", List.of(new SearchIndexStore.IndexedName("synonym", "en", "Melanoma type"))));
        var after = worker.submit(page).get();
        assertEquals(after, page.call());
        assertEquals(List.of(new SearchIndexStore.VocabularyMatch("EX", 2)), after.vocabulary());
        assertEquals(1, after.classes().labels());
        assertEquals(2, after.classes().terms());
        assertEquals(1, after.branches().terms());
        assertEquals("root", after.branches().hits().get(0).term().iri());
        assertEquals(2, after.branches().hits().get(0).matched().size());
      } finally {
        worker.shutdownNow();
      }
    }
  }

  /** An index opened to serve it cannot be written, on whichever connection a thread reads. */
  @Test
  public void anIndexOpenedForReadRefusesWrites(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("search-index.sqlite");
    writeIndex(file);
    try (SearchIndexStore served = SearchIndexStore.openForRead(file.toString())) {
      assertThrows(SQLException.class, () -> served.replaceOntology(
          "EX", "hash-v2", "2026-08-14T00:00:00Z", List.of(), Map.of()));
      assertEquals("hash-v1", served.indexedVersion("EX").orElseThrow());
    }
  }

  /**
   * The server checks the schema of the index it opens before serving it. On an index already at
   * the current schema every statement of that check changes nothing, so it passes read-only.
   */
  @Test
  public void theStartupSchemaCheckPassesOnAnIndexOpenedForRead(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("search-index.sqlite");
    writeIndex(file);
    try (SearchIndexStore served = SearchIndexStore.openForRead(file.toString())) {
      served.initSchema();
      assertEquals(1, served.indexedOntologyCount());
      assertEquals(1, served.termCount());
      assertEquals("melanoma", served.term("EX", "http://ex/melanoma").orElseThrow().prefLabel());
    }
  }

  @Test
  public void searchByLabelRangeAppliesIntraFoldComparatorWithoutChangingLabelOrder() throws Exception {
    index.replaceOntology("ZTOP", "hash-z1", "2026-08-13T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("ZTOP", "http://ztop/melanoma", "melanoma",
            false, null, false, 0, null, null, "Authoritative melanoma")),
        Map.of());
    index.rebuildFullText();

    // Default null comparator stays alphabetical inside the fold.
    var alpha = index.searchByLabelRange("melanoma", List.of("EX", "OTHER", "ZTOP"), false, 0, 10);
    assertEquals(List.of("EX", "OTHER", "ZTOP"), alpha.stream().map(h -> h.term().acronym()).toList());

    // With a TermFoldComparator, ZTOP (higher prior + defining) leads the fold.
    var ranking = new CatalogStore.RankingSnapshot(
        Map.of(
            "EX", new CatalogStore.OntologyPrior("EX", 0.20, false, "{}", "v1", "2026-12-11T00:00:00Z"),
            "OTHER", new CatalogStore.OntologyPrior("OTHER", 0.50, false, "{}", "v1", "2026-12-11T00:00:00Z"),
            "ZTOP", new CatalogStore.OntologyPrior("ZTOP", 0.95, false, "{}", "v1", "2026-12-11T00:00:00Z")),
        Map.of(
            "EX", java.util.Set.of("http://ex/"),
            "OTHER", java.util.Set.of("http://other/"),
            "ZTOP", java.util.Set.of("http://ztop/")),
        "v1", "2026-12-11T00:00:00Z");
    var ranked = index.searchByLabelRange("melanoma", List.of("EX", "OTHER", "ZTOP"), false, 0, 10,
        new TermFoldComparator(ranking).forIndexHits("melanoma"));
    assertEquals(List.of("ZTOP", "OTHER", "EX"), ranked.stream().map(h -> h.term().acronym()).toList());
  }

  @Test
  public void searchByLabelRangeBreaksInterLabelTiesByOntologyConsensusWhenRanked() throws Exception {
    // Two distinct labels tying on (rank, obsolete, len=6): "a cell" (1 ontology) vs "b cell" (3 ontologies).
    index.replaceOntology("ONT1", "h1", "2026-12-11T00:00:00Z", List.of(
        new SearchIndexStore.IndexedTerm("ONT1", "http://o1/a", "a cell", false, null, false, 0),
        new SearchIndexStore.IndexedTerm("ONT1", "http://o1/b", "b cell", false, null, false, 0)), Map.of());
    index.replaceOntology("ONT2", "h2", "2026-12-11T00:00:00Z", List.of(
        new SearchIndexStore.IndexedTerm("ONT2", "http://o2/b", "b cell", false, null, false, 0)), Map.of());
    index.replaceOntology("ONT3", "h3", "2026-12-11T00:00:00Z", List.of(
        new SearchIndexStore.IndexedTerm("ONT3", "http://o3/b", "b cell", false, null, false, 0)), Map.of());
    index.rebuildFullText();

    var scope = List.of("ONT1", "ONT2", "ONT3");
    // Unranked (null intraFoldOrder) preserves alphabetical label tie-breaking: "a cell" before "b cell".
    var unranked = index.searchByLabelRange("cell", scope, false, 0, 10);
    assertEquals("a cell", unranked.get(0).term().prefLabel());

    // Ranked (non-null intraFoldOrder) breaks the (rank, obsolete, len) tie by distinct ontology count: "b cell" leads.
    var ranked = index.searchByLabelRange("cell", scope, false, 0, 10,
        new TermFoldComparator(CatalogStore.RankingSnapshot.EMPTY).forIndexHits("cell"));
    assertEquals("b cell", ranked.get(0).term().prefLabel());
  }

  @Test
  public void notationRoundTripsMigratesAndMatchesAsIdentifier() throws Exception {
    index.replaceOntology("ICD", "hash-icd1", "2026-12-18T00:00:00Z", List.of(
        new SearchIndexStore.IndexedTerm("ICD", "http://icd/e11_9", "Type 2 diabetes mellitus",
            false, null, true, 5, null, null, "Diabetes without complications", "E11.9"),
        new SearchIndexStore.IndexedTerm("ICD", "http://icd/other", "E11.9 note",
            false, null, false, 0, "http://icd/e11_9", "Type 2 diabetes mellitus", null, "Z99"),
        new SearchIndexStore.IndexedTerm("ICD", "http://icd/punct", "Dash code",
            false, null, false, 0, null, null, null, "---")), Map.of());
    index.rebuildFullText();

    assertEquals("E11.9", index.term("ICD", "http://icd/e11_9").orElseThrow().notation());
    assertEquals("E11.9", index.ancestors("ICD", "http://icd/other", 5).get(0).notation());

    var hits = index.search("e11.9", List.of("ICD"), 10);
    assertEquals("http://icd/e11_9", hits.get(0).term().iri(), "exact notation ranks ahead of label match");
    assertTrue(hits.get(0).identifier());
    assertEquals("E11.9", hits.get(0).term().notation());
    assertTrue(hits.get(0).matched().isEmpty());

    var paired = index.searchLabelPages("e11.9", List.of(), 0, 10, 100, null, null, true);
    assertEquals(1, paired.branches().hits().size());
    assertEquals("E11.9", paired.branches().hits().get(0).term().notation());
    assertTrue(paired.branches().hits().get(0).identifier());
    var vocab = java.util.Objects.requireNonNull(paired.vocabulary());
    assertEquals(1, vocab.size());
    assertEquals("ICD", vocab.get(0).acronym());
    assertEquals(2, vocab.get(0).matchCount());

    var punctHits = index.searchLabelPages("---", List.of("ICD"), 0, 10, 100, null, null, false);
    assertEquals(1, punctHits.classes().hits().size());
    assertEquals("http://icd/punct", punctHits.classes().hits().get(0).term().iri());
    assertTrue(punctHits.classes().hits().get(0).identifier());
    assertEquals(1, index.matchCount("---", List.of("ICD"), false, 100));
  }

  @Test
  public void initSchemaMigratesLegacyTermTableWithoutNotationColumn(@TempDir Path dir) throws Exception {
    Path legacyFile = dir.resolve("legacy-index.sqlite");
    try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + legacyFile);
         var st = conn.createStatement()) {
      st.executeUpdate("""
          CREATE TABLE term (
            term_id INTEGER PRIMARY KEY, acronym TEXT NOT NULL, iri TEXT NOT NULL, pref_label TEXT,
            obsolete INTEGER NOT NULL DEFAULT 0, replaced_by TEXT, has_children INTEGER NOT NULL DEFAULT 0,
            descendant_count INTEGER NOT NULL DEFAULT 0, parent_iri TEXT, parent_label TEXT, definition TEXT
          )""");
      st.executeUpdate("INSERT INTO term (acronym, iri, pref_label) VALUES ('EX', 'http://ex/a', 'Alpha')");
    }
    try (SearchIndexStore migrated = SearchIndexStore.openForServing(legacyFile.toString())) {
      assertEquals("Alpha", migrated.term("EX", "http://ex/a").orElseThrow().prefLabel());
      assertEquals(null, migrated.term("EX", "http://ex/a").orElseThrow().notation());
    }
  }

  @Test
  public void compositeSourceKeyIsolatesCollidingAcronymsAcrossTermsAndProperties() throws Exception {
    SourceKey bpCao = SourceKey.bioPortal("CAO");
    SourceKey apCao = SourceKey.of("agroportal", "CAO");
    index.replaceOntology(bpCao, "v-bp", "2026-01-01T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("CAO", "http://bp/cao/1", "Cell growth", false, null,
            true, 3, null, null, "BioPortal cell growth", "BP-1", "bioportal")),
        Map.of(),
        List.of(new SnapshotProperties.Property("http://bp/prop/p1", "object", "part of",
            false, List.of(), List.of())));
    index.replaceOntology(apCao, "v-ap", "2026-01-02T00:00:00Z",
        List.of(new SearchIndexStore.IndexedTerm("CAO", "http://ap/cao/1", "Cell growth", false, null,
            false, 0, null, null, "AgroPortal crop cell growth", "AP-1", "agroportal")),
        Map.of(),
        List.of(new SnapshotProperties.Property("http://ap/prop/p1", "object", "part of",
            false, List.of(), List.of())));

    assertEquals(java.util.Optional.of("v-bp"), index.indexedVersion("bioportal", "CAO"));
    assertEquals(java.util.Optional.of("v-ap"), index.indexedVersion("agroportal", "CAO"));
    assertTrue(index.indexedVersionsByKey().keySet().containsAll(List.of(bpCao, apCao)));

    // Scoped searches isolate bioportal:CAO from agroportal:CAO
    var bpHits = index.searchByKey("cell growth", List.of(bpCao), false, 10);
    assertEquals(1, bpHits.size());
    assertEquals("bioportal", bpHits.get(0).term().sourceSystem());
    assertEquals("http://bp/cao/1", bpHits.get(0).term().iri());

    var apHits = index.searchByKey("cell growth", List.of(apCao), false, 10);
    assertEquals(1, apHits.size());
    assertEquals("agroportal", apHits.get(0).term().sourceSystem());
    assertEquals("http://ap/cao/1", apHits.get(0).term().iri());

    // Unscoped paired search and vocabulary facet distinguish both authorities
    var paired = index.searchLabelPagesByKey("cell growth", List.of(), 0, 10, 100, null, null, true);
    assertEquals(2, paired.classes().hits().size());
    assertEquals(1, paired.branches().hits().size());
    assertEquals("bioportal", paired.branches().hits().get(0).term().sourceSystem());
    var pairedVocab = java.util.Objects.requireNonNull(paired.vocabulary());
    assertEquals(2, pairedVocab.size());
    assertEquals(List.of(apCao, bpCao),
        pairedVocab.stream().map(SearchIndexStore.VocabularyMatch::sourceKey).toList());

    // Label order rebuild preserves source_system isolation
    index.rebuildLabelOrder();
    var afterFold = index.searchLabelPageByKey("cell growth", List.of(apCao), false, 0, 10, 100, null);
    assertEquals(1, afterFold.hits().size());
    assertEquals("agroportal", afterFold.hits().get(0).term().sourceSystem());

    // Property search isolates colliding acronyms by sourceSystem
    var apProps = index.properties().searchByKey("part of", List.of(apCao), List.of(), 0, 10);
    assertEquals(1, apProps.total());
    assertEquals("agroportal", apProps.items().get(0).sourceSystem());
    assertEquals("http://ap/prop/p1", apProps.items().get(0).property().iri());
  }

  private static void writeIndex(Path file) throws Exception {
    try (SearchIndexStore writer = SearchIndexStore.openFile(file.toString())) {
      writer.initSchema();
      writer.replaceOntology("EX", "hash-v1", "2026-08-13T00:00:00Z",
          List.of(new SearchIndexStore.IndexedTerm("EX", "http://ex/melanoma", "melanoma", false, null, false, 0)),
          Map.of());
    }
  }
}
