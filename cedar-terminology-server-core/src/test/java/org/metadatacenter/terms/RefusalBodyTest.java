package org.metadatacenter.terms;

import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.metadatacenter.terms.util.Util;
import org.metadatacenter.util.http.CedarError;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A refusal of an integrated search keeps its message in the shared error body.
 *
 * <p>Each was a BadRequestException without an entity, which reached the client as a 400 whose body
 * carried no message, so a client could not tell which part of its constraint was refused.
 */
class RefusalBodyTest {

  @Test
  void aMalformedOntologyUriIsRefusedWithTheUri() {
    assertRefused("Malformed ontology URI: not-an-ontology",
        () -> Util.getOntologyAcronymFromOntologyUri("not-an-ontology", "https://example.org/"));
  }

  private static void assertRefused(String message, Executable call) {
    BadRequestException refusal = assertThrows(BadRequestException.class, call);
    CedarError body = assertInstanceOf(CedarError.class, refusal.getResponse().getEntity());
    assertEquals(400, body.statusCode);
    assertEquals(message, body.message);
  }
}
