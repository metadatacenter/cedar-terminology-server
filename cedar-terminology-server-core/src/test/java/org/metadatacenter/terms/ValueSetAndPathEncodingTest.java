package org.metadatacenter.terms;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.bioportal.IBioPortalService;
import org.metadatacenter.terms.bioportal.domainObjects.BpProvisionalClass;
import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.terms.util.Util;

import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Regressions for malformed/edge-case terminology lookups uncovered by OpenAPI fuzzing:
 * provisional values with no parent value set, and non-ASCII/space path segments.
 */
class ValueSetAndPathEncodingTest {

  @Test
  void findValueSetByValueReturnsNotFoundWhenProvisionalValueHasNoParent() {
    IBioPortalService bioPortal = (IBioPortalService) Proxy.newProxyInstance(
        ValueSetAndPathEncodingTest.class.getClassLoader(),
        new Class<?>[]{IBioPortalService.class},
        (proxy, method, args) -> {
          if (!"findBpProvisionalClassById".equals(method.getName())) {
            throw new UnsupportedOperationException(method.getName());
          }
          return new BpProvisionalClass(
              "http://data.bioontology.org/provisional_classes/d822a300-7c4e-013f-37b0-005056010126",
              "http://data.bioontology.org/metadata/ProvisionalClass",
              "Orphan provisional value",
              "http://data.bioontology.org/users/test",
              "http://data.bioontology.org/ontologies/CEDARVS",
              List.of(),
              List.of(),
              null,
              List.of(),
              true,
              "2026-12-05T00:00:00Z");
        });

    TerminologyService service = new TerminologyService(bioPortal);
    HTTPException ex = assertThrows(
        HTTPException.class,
        () -> service.findValueSetByValue(
            "d822a300-7c4e-013f-37b0-005056010126", "CEDARVS", "key"));
    assertEquals(404, ex.getStatusCode());
  }

  @Test
  void encodePathSegmentPreservesAcronymsAndEncodesSpacesAndNonAscii() {
    assertEquals("NCIT", Util.encodePathSegment("NCIT"));
    assertEquals("CADSR-VS", Util.encodePathSegment("CADSR-VS"));
    assertEquals("CEDAR%20Value%20Sets", Util.encodePathSegment("CEDAR Value Sets"));
    assertEquals("%E0%A0%82", Util.encodePathSegment("\u0802"));
    assertEquals("%C4%A0", Util.encodePathSegment("\u0120"));
  }
}
