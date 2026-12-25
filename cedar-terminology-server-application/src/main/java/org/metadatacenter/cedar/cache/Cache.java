package org.metadatacenter.cedar.cache;

import org.metadatacenter.cedar.terminology.resources.AbstractTerminologyServerResource;
import org.metadatacenter.terms.ITerminologyService;
import org.metadatacenter.terms.domainObjects.Ontology;
import org.metadatacenter.terms.domainObjects.OntologyDetails;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;

/**
 * Live pass-through to the terminology service for ontology metadata.
 *
 * <p>This previously warmed and periodically refreshed an in-memory cache of every BioPortal
 * ontology: on startup (or on first access) the server crawled ~1300 ontologies
 * ({@code loaded (n/1317)…}), which was slow and meant it could not start offline. That startup and
 * periodic full-catalogue cache has been removed — the ontology accessors fetch on
 * demand, while {@link #isFlat} holds clean answers for an hour, and {@link ClassCounts} holds the
 * class counts BioPortal is slow to give for a day. The accessors still declare
 * {@link ExecutionException} so the existing call sites, which catch it, compile unchanged.
 */
public class Cache {

  /**
   * The floor below which an ontology list is treated as a failed load rather than a real one.
   * BioPortal serves ~1300 ontologies; a cold or rate-limited fetch has been seen to come back with a
   * tiny fraction (single digits), with names collapsed to the bare acronym. Serving that silently
   * makes the picker show "DOID (DOID)" instead of "Human Disease Ontology (DOID)". The floor is well
   * below a full load and well above any such degraded partial, so a short list becomes a loud failure
   * here rather than plausible-looking wrong data. A genuinely small local-only deployment is exempt:
   * {@link #getOntologies()} skips this floor when the backend {@link ITerminologyService#isLocalOnly()
   * is local-only}, because then a short list is the authoritative catalogue, not a degraded fetch.
   */
  public static final int MIN_EXPECTED_ONTOLOGIES = 100;

  /**
   * How long an ontology's flatness is held before it is fetched again.
   *
   * <p>Whether an ontology has a hierarchy is a property of its structure, so it changes only when
   * someone publishes a new submission of it, never within an authoring session.
   */
  private static final long IS_FLAT_TTL_MS = 60 * 60 * 1000L;

  /** An ontology's flatness and when it was fetched. */
  private record Flatness(boolean isFlat, long fetchedAt) {
  }

  /**
   * Flatness by ontology acronym. Bounded by the size of the registry, around 1300 entries of two
   * fields each, and only for ontologies someone has actually browsed.
   */
  private static final ConcurrentHashMap<String, Flatness> flatness = new ConcurrentHashMap<>();

  /** The clock the holds are timed by, in milliseconds. A test replaces it to move past an hour. */
  private static volatile LongSupplier clock = System::currentTimeMillis;

  /** Times the holds by the given clock. */
  static void useClock(LongSupplier millis) {
    clock = millis;
  }

  /** The key every read here sends to BioPortal, which the application injects from its configuration. */
  private static volatile @Nullable String bioPortalApiKey;

  /** Sends the given BioPortal key with every read. */
  public static void injectBioPortalApiKey(String apiKey) {
    bioPortalApiKey = apiKey;
  }

  /** The injected key. Asked for before the application injects one, it refuses. */
  private static String bioPortalApiKey() {
    String apiKey = bioPortalApiKey;
    if (apiKey == null)
      throw new IllegalStateException("No BioPortal API key has been injected");
    return apiKey;
  }

  private static ClassCounts newClassCounts() {
    return new ClassCounts(fetch -> Thread.ofPlatform().daemon().name("ontology-class-counts").start(fetch),
        () -> clock.getAsLong());
  }

  /** The class counts {@link #getOntologies()} fills in for the ontologies BioPortal serves. */
  private static volatile ClassCounts classCounts = newClassCounts();

  /**
   * Drops every hold. An application clears them when it starts, so a server never answers from what an earlier start
   * in the same JVM fetched from another BioPortal.
   */
  public static void clear() {
    flatness.clear();
    // A new object, so a fetch still running for an earlier start has nowhere to put its answer.
    classCounts = newClassCounts();
  }

  /**
   * Whether an ontology is flat (has no hierarchy). Defaults to {@code false} (hierarchical) when
   * metadata is unavailable — e.g. an ontology served from a local snapshot, which carries no
   * BioPortal-style {@code isFlat} flag.
   *
   * <p>Held for {@link #IS_FLAT_TTL_MS} between fetches. The two callers are the hierarchy-browsing
   * endpoints, class tree and root classes, so without this every expansion in the picker spent a
   * whole round trip on one boolean before it could ask for the classes the reader wanted. For an
   * ontology the local store serves, that round trip is a local query; for every ontology still
   * served by BioPortal, it is a remote one.
   *
   * <p>Only a clean answer is held. The fallback covers a backend that could not answer at all, and
   * pinning an hour of {@code false} to a moment when BioPortal was unreachable would turn a
   * transient failure into a lasting wrong answer about the ontology's shape.
   */
  public static boolean isFlat(String ontology) throws IOException, ExecutionException {
    Flatness held = flatness.get(ontology);
    if (held != null && clock.getAsLong() - held.fetchedAt() < IS_FLAT_TTL_MS) {
      return held.isFlat();
    }
    try {
      Ontology o = AbstractTerminologyServerResource.terminologyService().findOntology(ontology, false, bioPortalApiKey());
      if (o == null) {
        return false;
      }
      flatness.put(ontology, new Flatness(o.getIsFlat(), clock.getAsLong()));
      return o.getIsFlat();
    } catch (RuntimeException metadataUnavailable) {
      return false;
    }
  }

  /**
   * Every ontology, keyed by id, fetched live from the terminology service. Uses
   * {@code includeDetails=false}: the list only needs id/name/isFlat and a class count (for the
   * picker), so this is a single call — the remote path no longer makes a per-ontology detail call
   * for all ~1300 (the {@code loaded (n/1317)} crawl); the catalog-backed local path ignores the
   * flag and gives its own counts. {@link ClassCounts} supplies the remote ones. Wraps any
   * {@link IOException} in {@link ExecutionException} to preserve the exception contract the call
   * sites expect (they used to read through a Guava cache, whose {@code get} threw ExecutionException).
   */
  public static LinkedHashMap<String, Ontology> getOntologies() throws ExecutionException {
    try {
      LinkedHashMap<String, Ontology> map = new LinkedHashMap<>();
      for (Ontology o : AbstractTerminologyServerResource.terminologyService().findAllOntologies(false, bioPortalApiKey())) {
        // Backstop for the picker, which drops any ontology whose details are null. The BioPortal list
        // path already sets details.hasSubmissions from summaryOnly upstream; this covers the
        // locally-served (catalog) path, whose ontologies are always browsable.
        if (o.getDetails() == null) {
          OntologyDetails details = new OntologyDetails();
          details.setHasSubmissions(true);
          o.setDetails(details);
        }
        map.put(o.getId(), o);
      }
      // Refuse to serve a partial list. A fetch that comes back far short of the full catalogue is a
      // failed load (cold BioPortal, a rate-limited key), not a real answer; surfacing it as an error
      // is better than handing the picker a plausible-looking but wrong list. This guards the remote
      // fetch only: a local-only backend has no BioPortal call to degrade, and its list is
      // authoritatively small (just the versioned ontologies), so the floor must not apply there.
      if (!AbstractTerminologyServerResource.terminologyService().isLocalOnly()
          && map.size() < MIN_EXPECTED_ONTOLOGIES) {
        throw new ExecutionException(new IllegalStateException(
            "Ontology list came back with only " + map.size() + " entries (expected at least "
                + MIN_EXPECTED_ONTOLOGIES + "); treating it as a failed load rather than serving a partial list."));
      }
      classCounts.fill(map.values(), AbstractTerminologyServerResource.terminologyService(), bioPortalApiKey());
      return map;
    } catch (IOException e) {
      throw new ExecutionException(e);
    }
  }

  /** A single ontology by id, fetched live. Wraps {@link IOException} in {@link ExecutionException}. */
  public static Ontology getOntology(String id) throws ExecutionException {
    try {
      return AbstractTerminologyServerResource.terminologyService().findOntology(id, true, bioPortalApiKey());
    } catch (IOException e) {
      throw new ExecutionException(e);
    }
  }
}
