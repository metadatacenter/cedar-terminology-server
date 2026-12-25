package org.metadatacenter.terms.util;

/**
 * An HTTP exchange that failed, with the status code that answers for it.
 *
 * <p>A DAO throws it with the status BioPortal returned, through {@link BioPortalFailure#relay},
 * and the service throws it with a status of its own for a request it rejects. Resources handle
 * {@link #getStatusCode()} via {@code relayedBioPortalFailure}, relaying client statuses (such as
 * 400 and 404), answering a rate-limit refusal (429) with a Retry-After, and translating upstream
 * faults (401/403/5xx) into 502 with an error body.
 */
public class HTTPException extends RuntimeException {

  private final int statusCode;

  public HTTPException(int statusCode) {
    this.statusCode = statusCode;
  }

  public int getStatusCode() {
    return statusCode;
  }
}
