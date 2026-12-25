package org.metadatacenter.terms;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.terms.bioportal.IBioPortalService;
import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.BpClass;
import org.metadatacenter.terms.bioportal.domainObjects.BpLinks;
import org.metadatacenter.terms.domainObjects.ValueSet;
import org.metadatacenter.terms.util.HTTPException;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Reading every value set when BioPortal refuses one collection. A refusal because the key cannot see the collection
 * leaves that collection out. Any other failure fails the read, so an outage never looks like a shorter list.
 */
class UnreadableValueSetCollectionTest {

  private static final String PRIVATE_COLLECTION = "CADSR-VS";

  @ParameterizedTest
  @ValueSource(ints = {403, 422})
  void aCollectionTheKeyCannotReadIsLeftOut(int status) throws IOException {
    List<String> read = answering(status).findAllValueSets("key").stream().map(ValueSet::getId).toList();
    assertEquals(List.of("CEDARVS-1", "NLMVS-1"), read);
  }

  @ParameterizedTest
  @ValueSource(ints = {401, 404, 429, 500, 503})
  void anyOtherFailureFailsTheRead(int status) {
    HTTPException failure = assertThrows(HTTPException.class, () -> answering(status).findAllValueSets("key"));
    assertEquals(status, failure.getStatusCode());
  }

  @Test
  void everyReadableCollectionIsRead() throws IOException {
    List<String> read = answering(200).findAllValueSets("key").stream().map(ValueSet::getId).toList();
    assertEquals(List.of("CEDARVS-1", "NLMVS-1", "CADSR-VS-1"), read);
  }

  /** A service over a BioPortal holding one value set per collection, which answers the private one with the status. */
  private static TerminologyService answering(int status) {
    return new TerminologyService((IBioPortalService) Proxy.newProxyInstance(
        UnreadableValueSetCollectionTest.class.getClassLoader(), new Class<?>[]{IBioPortalService.class},
        (proxy, method, args) -> {
          if (!method.getName().equals("findValueSetsByValueSetCollection")) {
            throw new UnsupportedOperationException(method.getName());
          }
          String collection = (String) args[0];
          if (collection.equals(PRIVATE_COLLECTION) && status != 200) {
            throw new HTTPException(status);
          }
          return new BpPagedResults<>(1, 1, 1, null, null, List.of(valueSet(collection)));
        }));
  }

  private static BpClass valueSet(String collection) {
    BpLinks links = new BpLinks();
    links.setOntology("https://data.bioontology.org/ontologies/" + collection);
    return new BpClass("http://example.org/" + collection + "-1", "http://www.w3.org/2002/07/owl#Class", collection,
        null, List.of(), false, links, false, null, null);
  }
}
