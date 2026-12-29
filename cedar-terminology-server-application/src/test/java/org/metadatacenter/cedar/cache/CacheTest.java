package org.metadatacenter.cedar.cache;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.resources.AbstractTerminologyServerResource;
import org.metadatacenter.terms.ITerminologyService;
import org.metadatacenter.terms.domainObjects.Ontology;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two answers {@link Cache} holds for an hour: whether an ontology is flat, and the identifiers of every value set.
 * Each is held only once fetched cleanly, and fetched again once the hour has passed.
 */
class CacheTest {

  private static final long HOUR = 60 * 60 * 1000L;
  private static final String API_KEY = "cache-test-key";

  private final AtomicLong now = new AtomicLong(1_000_000L);
  /** What the terminology service is asked, in order: the method and its first argument. */
  private final List<String> asked = new ArrayList<>();
  /** The API key each of those calls carried, which every method takes last. */
  private final List<Object> keys = new ArrayList<>();
  private @Nullable ITerminologyService saved;
  private @Nullable RuntimeException ontologyFailure;
  private boolean flat;

  @BeforeEach
  void useAFakeServiceAndClock() {
    saved = AbstractTerminologyServerResource.terminologyService;
    AbstractTerminologyServerResource.injectTerminologyService((ITerminologyService) Proxy.newProxyInstance(
        ITerminologyService.class.getClassLoader(), new Class<?>[]{ITerminologyService.class}, (proxy, method, args) -> {
          keys.add(args[args.length - 1]);
          switch (method.getName()) {
            case "findOntology" -> {
              asked.add("findOntology " + args[0]);
              if (ontologyFailure != null) {
                throw ontologyFailure;
              }
              Ontology ontology = new Ontology();
              ontology.setIsFlat(flat);
              return ontology;
            }
            default -> throw new UnsupportedOperationException(method.getName());
          }
        }));
    Cache.clear();
    Cache.injectBioPortalApiKey(API_KEY);
    Cache.useClock(now::get);
  }

  @AfterEach
  void restore() {
    Cache.useClock(System::currentTimeMillis);
    Cache.clear();
    AbstractTerminologyServerResource.injectTerminologyService(saved);
  }

  @Test
  void aFailedFlatnessLookupIsAskedAgainOnTheNextCall() throws Exception {
    ontologyFailure = new IllegalStateException("BioPortal did not answer");
    assertFalse(Cache.isFlat("EX"), "a failed lookup falls back to hierarchical");
    ontologyFailure = null;
    flat = true;
    assertTrue(Cache.isFlat("EX"), "the fallback was held instead of asking again");
    assertEquals(List.of("findOntology EX", "findOntology EX"), asked);
  }

  @Test
  void flatnessIsHeldForAnHourAndThenFetchedAgain() throws Exception {
    flat = true;
    assertTrue(Cache.isFlat("EX"));
    flat = false;
    now.addAndGet(HOUR - 1);
    assertTrue(Cache.isFlat("EX"), "within the hour the held answer is served");
    assertEquals(1, asked.size());
    now.addAndGet(1);
    assertFalse(Cache.isFlat("EX"), "after the hour the answer is fetched again");
    assertEquals(2, asked.size());
  }

  @Test
  void everyReadSendsTheInjectedKey() throws Exception {
    Cache.isFlat("EX");
    Cache.getOntology("EX");
    assertEquals(Collections.nCopies(2, API_KEY), keys);
  }

  @Test
  void clearingDropsTheHeldFlatness() throws Exception {
    flat = true;
    Cache.isFlat("EX");
    Cache.clear();
    Cache.isFlat("EX");
    assertEquals(List.of("findOntology EX", "findOntology EX"), asked);
  }
}
