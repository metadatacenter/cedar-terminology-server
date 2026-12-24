package org.metadatacenter.cedar.cache;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.ITerminologyService;
import org.metadatacenter.terms.domainObjects.Ontology;
import org.metadatacenter.terms.domainObjects.OntologyDetails;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** When {@link ClassCounts} asks for the counts, and what a list shows before, during and after. */
class ClassCountsTest {

  private static final String KEY = "key";

  private final AtomicLong now = new AtomicLong(1_000_000L);
  /** Fetches started and not yet run. */
  private final Queue<Runnable> started = new ArrayDeque<>();
  private final ClassCounts counts = new ClassCounts(started::add, now::get);
  private Map<String, Integer> answer = Map.of("HEAO", 709);
  private @Nullable IOException failure;

  private final ITerminologyService service = (ITerminologyService) Proxy.newProxyInstance(
      ITerminologyService.class.getClassLoader(), new Class<?>[]{ITerminologyService.class}, (proxy, method, args) -> {
        assertEquals("findClassCounts", method.getName());
        assertEquals(KEY, args[0]);
        if (failure != null) {
          throw failure;
        }
        return answer;
      });

  private static Ontology ontology(String acronym, boolean hasSubmissions, @Nullable Integer classes) {
    OntologyDetails details = new OntologyDetails();
    details.setHasSubmissions(hasSubmissions);
    if (classes != null) {
      details.recordClassCount(classes);
    }
    return new Ontology(acronym, "https://data.bioontology.org/ontologies/" + acronym, acronym, false, details);
  }

  /** What a list shows for an ontology that arrives without a count. */
  private String shown(String acronym) {
    Ontology ontology = ontology(acronym, true, null);
    counts.fill(List.of(ontology), service, KEY);
    OntologyDetails details = requireNonNull(ontology.getDetails());
    return details.getMetricsAvailable() ? String.valueOf(details.getNumberOfClasses()) : "n/a";
  }

  private void runTheFetch() {
    requireNonNull(started.poll(), "no fetch was started").run();
  }

  @Test
  void theListDoesNotWaitAndIsFilledOnceTheCountsAreIn() {
    assertEquals("n/a", shown("HEAO"));
    assertEquals("n/a", shown("HEAO"));
    assertEquals(1, started.size(), "lists read during a fetch do not start another");
    runTheFetch();
    assertEquals("709", shown("HEAO"));
    assertEquals("n/a", shown("NEW"), "an ontology BioPortal has no metrics for");
    assertEquals(0, started.size());
  }

  @Test
  void heldCountsStayInUseWhileNewerOnesAreFetched() {
    shown("HEAO");
    runTheFetch();
    answer = Map.of("HEAO", 710);
    now.addAndGet(ClassCounts.TTL_MS - 1);
    assertEquals("709", shown("HEAO"));
    assertEquals(0, started.size(), "within the day nothing is fetched");
    now.addAndGet(1);
    assertEquals("709", shown("HEAO"), "the older count is shown until the newer one is in");
    runTheFetch();
    assertEquals("710", shown("HEAO"));
  }

  @Test
  void aFailedFetchKeepsTheHeldCountsAndIsLeftAWhile() {
    shown("HEAO");
    runTheFetch();
    now.addAndGet(ClassCounts.TTL_MS);
    failure = new IOException("BioPortal did not answer");
    shown("HEAO");
    runTheFetch();
    now.addAndGet(ClassCounts.RETRY_MS - 1);
    assertEquals("709", shown("HEAO"));
    assertEquals(0, started.size(), "a failure is not retried on every list");
    now.addAndGet(1);
    shown("HEAO");
    assertEquals(1, started.size());
  }

  @Test
  void aFetchThatCannotStartLeavesTheListIntactAndIsTriedAgain() {
    AtomicLong attempts = new AtomicLong();
    ClassCounts refused = new ClassCounts(fetch -> {
      attempts.incrementAndGet();
      throw new RejectedExecutionException("no thread");
    }, now::get);
    refused.fill(List.of(ontology("HEAO", true, null)), service, KEY);
    refused.fill(List.of(ontology("HEAO", true, null)), service, KEY);
    assertEquals(1, attempts.get());
    now.addAndGet(ClassCounts.RETRY_MS);
    refused.fill(List.of(ontology("HEAO", true, null)), service, KEY);
    assertEquals(2, attempts.get());
  }

  @Test
  void nothingIsFetchedWhenNoCountIsMissing() {
    Ontology local = ontology("CL", true, 21322);
    counts.fill(List.of(local, ontology("SUMMARY", false, null)), service, KEY);
    assertEquals(0, started.size());
    assertEquals(21322, requireNonNull(local.getDetails()).getNumberOfClasses());
  }
}
