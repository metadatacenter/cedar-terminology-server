package org.metadatacenter.terms.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Records what BioPortal answered, and builds the exception that carries its status onward.
 *
 * <p>Every DAO turns a non-200 BioPortal response into an {@link HTTPException} carrying BioPortal's
 * raw status code, which the resource layer then translates into a structured error response
 * (relayed as 400/404 for client-side conditions and as 429 for a rate-limit refusal, or 502 for
 * upstream auth/5xx faults).
 * Logging here leaves the server-side evidence of which upstream call failed and with what status.
 */
public final class BioPortalFailure {

  private static final Logger log = LoggerFactory.getLogger(BioPortalFailure.class);

  private BioPortalFailure() {
  }

  /**
   * Log BioPortal's answer and return the exception that relays its status.
   *
   * <p>Thrown rather than returned by the caller so the control flow stays where it was:
   * {@code throw BioPortalFailure.relay(statusCode, url)}.
   *
   * <p>A status below 400 is not a failure, so it is logged at debug level rather than as a warning.
   */
  public static HTTPException relay(int statusCode, String url) {
    if (statusCode >= 400) {
      log.warn("BioPortal answered {} for {}; relaying that status to the caller", statusCode, url);
    } else {
      log.debug("BioPortal answered {} for {}", statusCode, url);
    }
    return new HTTPException(statusCode);
  }
}
