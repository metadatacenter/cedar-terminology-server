package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which literal IRIs an identifier-shaped query is looked up as. */
public class TermIdentifiersTest {

  @Test
  public void aCompactOboIdentifierIsTriedLiterallyAndAsItsPurl() {
    assertEquals(List.of("GO:0008150", "http://purl.obolibrary.org/obo/GO_0008150"),
        TermIdentifiers.exactIris("GO:0008150"));
    assertEquals(List.of("NCBITaxon_9606", "http://purl.obolibrary.org/obo/NCBITaxon_9606"),
        TermIdentifiers.exactIris("NCBITaxon_9606"));
    // Case and leading zeroes are preserved, never normalized.
    assertEquals(List.of("doid:0001816", "http://purl.obolibrary.org/obo/doid_0001816"),
        TermIdentifiers.exactIris("doid:0001816"));
  }

  @Test
  public void anyOtherSchemeIsTriedOnlyLiterally() {
    assertEquals(List.of("http://purl.bioontology.org/ontology/MESH/D008545"),
        TermIdentifiers.exactIris("http://purl.bioontology.org/ontology/MESH/D008545"));
    assertEquals(List.of("urn:uuid:1234"), TermIdentifiers.exactIris("urn:uuid:1234"));
    assertEquals(List.of("HP:0000118a"), TermIdentifiers.exactIris("HP:0000118a"));
  }

  @Test
  public void textThatIsNotAnIdentifierIsNotLookedUp() {
    assertEquals(List.of(), TermIdentifiers.exactIris(null));
    assertEquals(List.of(), TermIdentifiers.exactIris(""));
    assertEquals(List.of(), TermIdentifiers.exactIris("melanoma"));
    assertEquals(List.of(), TermIdentifiers.exactIris("skin_cancer"));
    assertEquals(List.of(), TermIdentifiers.exactIris("note: a free-text query"));
    assertEquals(List.of(), TermIdentifiers.exactIris(":0008150"));
  }
}
