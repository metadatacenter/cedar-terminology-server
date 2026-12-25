package org.metadatacenter.cedar.terminology.resources;

import jakarta.ws.rs.core.Response;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.util.http.CedarError;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A relayed BioPortal failure carries a body.
 *
 * <p>Thirty-three catch blocks answered a bare status and nothing else, so a caller could not tell that
 * the condition came from BioPortal rather than from CEDAR. The most confusing case is this server's own
 * API key expiring, which reached the client as a bodiless 401 about a credential it does not hold.
 */
class RelayedFailureBodyTest {

  private static Response relay(int upstreamStatus) throws Exception {
    Method m = AbstractTerminologyServerResource.class
        .getDeclaredMethod("relayedBioPortalFailure", HTTPException.class);
    m.setAccessible(true);
    return (Response) m.invoke(null, new HTTPException(upstreamStatus));
  }

  @Test
  @DisplayName("A refused key or an upstream outage becomes 502, not the caller's problem")
  void upstreamFaultsBecomeBadGateway() throws Exception {
    assertEquals(502, relay(401).getStatus(),
        "a 401 here means BioPortal refused CEDAR's key; telling the caller to authenticate is wrong");
    assertEquals(502, relay(403).getStatus());
    assertEquals(502, relay(500).getStatus());
    assertEquals(502, relay(503).getStatus());
  }

  @Test
  @DisplayName("A status that is genuinely the caller's answer is relayed")
  void callerAnswersAreRelayed() throws Exception {
    assertEquals(404, relay(404).getStatus(), "the term really was not found");
    assertEquals(400, relay(400).getStatus(), "usually reflects a parameter the caller supplied");
  }

  @Test
  @DisplayName("The body names BioPortal and the status it gave")
  void bodyNamesTheUpstream() throws Exception {
    Response response = relay(401);
    assertNotNull(response.getEntity(), "the point of the change is that there is a body");
    CedarError error = (CedarError) response.getEntity();
    assertTrue(requireNonNull(error.message).contains("BioPortal"), "the body should name the upstream: " + error.message);
    assertEquals(401, error.parameters.get("upstreamStatusCode"),
        "the body should carry the upstream status in its structured parameters");
  }

  @Test
  @DisplayName("A rate-limit refusal stays a 429 and says how long to wait")
  void rateLimitRefusalIsRelayedWithItsWait() throws Exception {
    Response response = relay(429);
    assertEquals(429, response.getStatus(), "a client that waits on a 429 would report a 502 as a failure");
    assertEquals("1", response.getHeaderString("Retry-After"));
    CedarError error = (CedarError) response.getEntity();
    assertEquals(CedarErrorKey.RATE_LIMIT_EXCEEDED.getValue(), error.errorKey);
    assertEquals(1, error.parameters.get("retryAfterSeconds"));
    assertEquals(429, error.parameters.get("upstreamStatusCode"));
    assertEquals("BioPortal", error.parameters.get("upstreamService"),
        "the body should say the limit is BioPortal's rather than CEDAR's");
  }

  @Test
  @DisplayName("A status CEDAR does not model becomes a gateway failure rather than a null")
  void unmodelledStatusFallsBack() throws Exception {
    Response response = relay(418);
    assertNotNull(response);
    assertEquals(502, response.getStatus());
  }

  @Test
  @DisplayName("No resource class relays a bare status any more")
  void noBareRelaysRemain() throws Exception {
    List<String> offenders = new ArrayList<>();
    for (Path file : BioPortalResourceSources.files()) {
      if (Files.readString(file).contains("Response.status(e.getStatusCode()).build()")) {
        offenders.add(file.getFileName().toString());
      }
    }
    assertEquals(List.of(), offenders, "these still answer a bare relayed status with no body");
  }
}
