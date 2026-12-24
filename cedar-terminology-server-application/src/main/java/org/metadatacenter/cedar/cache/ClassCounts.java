package org.metadatacenter.cedar.cache;

import org.metadatacenter.terms.ITerminologyService;
import org.metadatacenter.terms.domainObjects.Ontology;
import org.metadatacenter.terms.domainObjects.OntologyDetails;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * The class counts of the ontologies BioPortal serves, for the ontology list.
 *
 * <p>BioPortal's list carries no counts, and the one request that returns them all takes it about 20
 * seconds. The list therefore never waits for them. The first list that lacks a count starts a fetch
 * in the background and is answered without it, and later lists are filled from what the fetch found.
 * Held counts stay in use while a newer set is fetched, and when that fetch fails.
 */
final class ClassCounts {

  private static final Logger log = LoggerFactory.getLogger(ClassCounts.class);

  /** A count changes only when someone publishes a new submission. */
  static final long TTL_MS = 24 * 60 * 60 * 1000L;

  /** How long a failed fetch is left before another is tried. */
  static final long RETRY_MS = 10 * 60 * 1000L;

  private final Executor background;
  private final LongSupplier clock;
  private final AtomicBoolean fetching = new AtomicBoolean();
  private volatile Map<String, Integer> held = Map.of();
  private volatile long nextFetchAt = Long.MIN_VALUE;

  ClassCounts(Executor background, LongSupplier clock) {
    this.background = background;
    this.clock = clock;
  }

  /** Fills in the held count of each ontology whose details lack one, and fetches the counts when they are due. */
  void fill(Collection<Ontology> ontologies, ITerminologyService service, String apiKey) {
    boolean incomplete = false;
    Map<String, Integer> counts = held;
    for (Ontology ontology : ontologies) {
      OntologyDetails details = ontology.getDetails();
      // An ontology without a submission has no classes to count.
      if (details == null || details.getMetricsAvailable() || !details.getHasSubmissions()) {
        continue;
      }
      incomplete = true;
      Integer count = counts.get(ontology.getId());
      if (count != null) {
        details.recordClassCount(count);
      }
    }
    if (incomplete && clock.getAsLong() >= nextFetchAt && fetching.compareAndSet(false, true)) {
      fetchInBackground(service, apiKey);
    }
  }

  private void fetchInBackground(ITerminologyService service, String apiKey) {
    // Set first, so a fetch that ends in any way but success is not tried again at once.
    nextFetchAt = clock.getAsLong() + RETRY_MS;
    try {
      background.execute(() -> {
        try {
          held = Map.copyOf(service.findClassCounts(apiKey));
          nextFetchAt = clock.getAsLong() + TTL_MS;
          log.info("Fetched the class counts of {} ontologies", held.size());
        } catch (Exception e) {
          log.warn("Class counts could not be fetched; the ontology list goes without the missing ones", e);
        } finally {
          fetching.set(false);
        }
      });
    } catch (RuntimeException notStarted) {
      fetching.set(false);
      log.warn("The fetch of class counts could not be started", notStarted);
    }
  }
}
