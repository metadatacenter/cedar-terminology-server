package org.metadatacenter.terms.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The {@link HTTPException} built by {@link BioPortalFailure#relay} carries BioPortal's raw status
 * code unchanged, so callers and resource handlers can inspect and classify it accurately.
 */
public class BioPortalFailureTest {

  @Test
  public void relayCarriesTheUpstreamStatusUnchanged() {
    for (int status : new int[] {400, 401, 403, 404, 429, 500, 502, 503}) {
      HTTPException relayed = BioPortalFailure.relay(status, "https://data.bioontology.org/ontologies/DOID");
      assertEquals(status, relayed.getStatusCode(),
          "the relayed exception must carry BioPortal's own status");
    }
  }

  @Test
  public void aSuccessStatusIsRelayedToo() {
    // Non-error statuses (such as 204) also pass through unchanged if relayed here.
    assertEquals(204, BioPortalFailure.relay(204, "https://data.bioontology.org/provisional_classes/x")
        .getStatusCode());
  }
}
