package org.metadatacenter.terms.codesystem;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.TerminologyService;
import org.metadatacenter.terms.domainObjects.OntologyClass;
import org.metadatacenter.terms.util.HTTPException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Live BioPortal verifier for unpinned unheld BioPortal code systems (such as SNOMED CT).
 *
 * <p>Checks term existence and preferred label live via BioPortal's regular class endpoint without
 * storing any local terminology snapshots. Caches definitive found/not-found answers in a bounded
 * in-memory map to avoid redundant BioPortal round-trips across repeated term verification requests;
 * transient network or upstream errors are never cached.
 */
public final class BioPortalLiveTermVerifier implements CodeSystemRegistry.LiveTermVerifier {

  private static final Logger LOG = LoggerFactory.getLogger(BioPortalLiveTermVerifier.class);
  private static final int MAX_CACHE_ENTRIES = 4096;

  private final TerminologyService bioPortalService;
  private final String apiKey;
  private final ConcurrentHashMap<String, Verification> cache = new ConcurrentHashMap<>();

  public BioPortalLiveTermVerifier(TerminologyService bioPortalService, String apiKey) {
    this.bioPortalService = Objects.requireNonNull(bioPortalService, "bioPortalService");
    this.apiKey = Objects.requireNonNull(apiKey, "apiKey");
  }

  @Override
  public Verification verify(String sourceAcronym, String termIri) {
    if (apiKey.isBlank()) {
      return Verification.unavailable("BioPortal API key is not configured for live term verification.");
    }
    String key = sourceAcronym + "\0" + termIri;
    Verification cached = cache.get(key);
    if (cached != null) {
      return cached;
    }
    try {
      OntologyClass found = bioPortalService.findRegularClass(termIri, sourceAcronym, apiKey);
      Verification result = Verification.found(found.getPrefLabel(), found.isObsolete());
      remember(key, result);
      return result;
    } catch (HTTPException e) {
      if (e.getStatusCode() == 404) {
        Verification result = Verification.notFound();
        remember(key, result);
        return result;
      }
      LOG.warn("BioPortal live verification failed for {} {} (HTTP {})", sourceAcronym, termIri, e.getStatusCode());
      return Verification.unavailable("BioPortal live verification returned HTTP " + e.getStatusCode() + ".");
    } catch (IOException e) {
      LOG.warn("BioPortal live verification failed for {} {}: {}", sourceAcronym, termIri, e.getMessage());
      return Verification.unavailable("BioPortal live verification failed: " + e.getMessage());
    }
  }

  private void remember(String key, Verification value) {
    if (cache.size() >= MAX_CACHE_ENTRIES) {
      cache.clear();
    }
    cache.put(key, value);
  }
}
