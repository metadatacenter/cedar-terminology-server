package org.metadatacenter.terms.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SearchIndexStore.VocabularyMatch;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Simultaneous vocabulary facets share one read. Each test holds a read in flight and gives it a
 * result the index could never produce, so a caller that receives that result must have shared it.
 */
public class SearchIndexFacetSharingTest {

  private static final SourceKey EX = SourceKey.bioPortal("EX");
  private static final SourceKey SAME_ACRONYM = SourceKey.of("agroportal", "EX");
  private static final List<VocabularyMatch> HELD = List.of(new VocabularyMatch("HELD", 99));

  private String path;
  private SearchIndexStore served;
  private Connection owner;

  @BeforeEach
  public void setUp(@TempDir Path dir) throws Exception {
    path = dir.resolve("search-index.sqlite").toString();
    try (var writer = SearchIndexStore.openFile(path)) {
      writer.initSchema();
      replace(writer, EX, "v1", 2);
      replace(writer, SAME_ACRONYM, "v1", 1);
    }
    served = SearchIndexStore.openForRead(path);
    owner = DriverManager.getConnection("jdbc:sqlite:" + path);
  }

  @AfterEach
  public void tearDown() throws Exception {
    owner.close();
    served.close();
  }

  @Test
  public void overlappingCallersShareOneReadButNotOneList() throws Exception {
    var first = facetCall("melanoma", List.of(EX));
    var second = facetCall("melanoma", List.of(EX));
    hold("melanoma", List.of(EX), () -> {
      awaitJoined(first);
      awaitJoined(second);
      return HELD;
    });
    var mine = first.result();
    assertEquals(HELD, mine);
    mine.clear();
    assertEquals(HELD, second.result());
    // Nothing outlives the overlapping calls.
    assertEquals(List.of(new VocabularyMatch("EX", 2)), served.vocabularyFacetByKey("melanoma", List.of(EX)));
  }

  @Test
  public void anotherQueryScopeAuthorityOrResultKindReadsForItself() throws Exception {
    var ex = new VocabularyMatch("EX", 2);
    var sameAcronym = new VocabularyMatch("agroportal", "EX", 1);
    hold("melanoma", List.of(EX), () -> {
      assertEquals(List.of(sameAcronym), start(facetCall("melanoma", List.of(SAME_ACRONYM))).result());
      assertEquals(List.of(ex, sameAcronym), start(facetCall("melanoma", List.of(EX, SAME_ACRONYM))).result());
      assertEquals(List.of(ex, sameAcronym), start(facetCall("melanoma", List.of())).result());
      assertEquals(List.of(new VocabularyMatch("EX", 1)), start(facetCall("aquifer", List.of(EX))).result());
      var pages = start(new Call<>(
          () -> served.searchLabelPagesByKey("melanoma", List.of(EX), 0, 1, 10, null, null, true)));
      assertEquals(List.of(ex), pages.result().vocabulary());
      return HELD;
    });
  }

  @Test
  public void aCommitDuringTheReadSendsWaitingCallersToTheNewRows() throws Exception {
    var waiting = facetCall("melanoma", List.of(EX));
    hold("melanoma", List.of(EX), () -> {
      awaitJoined(waiting);
      try (var writer = SearchIndexStore.openFile(path)) {
        replace(writer, EX, "v2", 3);
      }
      return HELD;
    });
    assertEquals(List.of(new VocabularyMatch("EX", 3)), waiting.result());
  }

  @Test
  public void aFailedReadIsNotSharedWithWaitingCallers() throws Exception {
    var waiting = facetCall("melanoma", List.of(EX));
    var failure = assertThrows(SQLException.class, () -> hold("melanoma", List.of(EX), () -> {
      awaitJoined(waiting);
      throw new SQLException("test read failed");
    }));
    assertEquals("test read failed", failure.getMessage());
    assertEquals(List.of(new VocabularyMatch("EX", 2)), waiting.result());
  }

  @Test
  public void interruptingOneCallerLeavesTheReadAndOtherCallersAlone() throws Exception {
    var interrupted = facetCall("melanoma", List.of(EX));
    var patient = facetCall("melanoma", List.of(EX));
    hold("melanoma", List.of(EX), () -> {
      awaitJoined(interrupted);
      awaitJoined(patient);
      interrupted.thread.interrupt();
      var thrown = assertThrows(ExecutionException.class, interrupted::result);
      assertInstanceOf(SQLException.class, thrown.getCause());
      return HELD;
    });
    assertEquals(HELD, patient.result());
  }

  /** Occupies the key a facet call uses while {@code during} runs, then completes it with that result. */
  private void hold(String query, List<SourceKey> scope, Callable<List<VocabularyMatch>> during) throws SQLException {
    var key = SearchIndexStore.facetKey(query, scope, served.planForByKey(query, scope));
    served.facets.read(key, owner, () -> {
      try {
        return during.call();
      } catch (SQLException e) {
        throw e;
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    });
  }

  private Call<List<VocabularyMatch>> facetCall(String query, List<SourceKey> scope) {
    return new Call<>(() -> served.vocabularyFacetByKey(query, scope));
  }

  private static <T> Call<T> start(Call<T> call) {
    call.thread.start();
    return call;
  }

  /** Starts a call and returns once it is blocked on the held read. */
  private static void awaitJoined(Call<?> call) {
    start(call);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (call.thread.getState() != Thread.State.WAITING && !call.task.isDone() && System.nanoTime() < deadline) {
      LockSupport.parkNanos(100_000);
    }
    assertEquals(Thread.State.WAITING, call.thread.getState(), "the call did not join the read in flight");
  }

  private static final class Call<T> {
    private final FutureTask<T> task;
    private final Thread thread;

    Call(Callable<T> work) {
      task = new FutureTask<>(work);
      thread = new Thread(task);
      thread.setDaemon(true);
    }

    T result() throws Exception {
      return task.get(10, TimeUnit.SECONDS);
    }
  }

  /** One aquifer term, and the given number of terms that match "melanoma". */
  private static void replace(SearchIndexStore writer, SourceKey key, String version, int melanomas)
      throws SQLException {
    var terms = new java.util.ArrayList<SearchIndexStore.IndexedTerm>();
    terms.add(term(key, "aquifer", "aquifer"));
    for (int i = 0; i < melanomas; i++) {
      terms.add(term(key, "melanoma-" + i, "melanoma type " + i));
    }
    writer.replaceOntology(key, version, "2026-12-22T00:00:00Z", terms, Map.of());
  }

  private static SearchIndexStore.IndexedTerm term(SourceKey key, String id, String label) {
    return new SearchIndexStore.IndexedTerm(key.acronym(), "http://" + key.sourceSystem() + "/" + id, label,
        false, null, false, 0);
  }
}
