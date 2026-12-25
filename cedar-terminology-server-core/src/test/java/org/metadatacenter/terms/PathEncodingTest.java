package org.metadatacenter.terms;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.util.Util;


import static org.junit.jupiter.api.Assertions.assertEquals;

/** Regressions for lookups with non-ASCII or space path segments, uncovered by OpenAPI fuzzing. */
class PathEncodingTest {

  @Test
  void encodePathSegmentPreservesAcronymsAndEncodesSpacesAndNonAscii() {
    assertEquals("NCIT", Util.encodePathSegment("NCIT"));
    assertEquals("CADSR-VS", Util.encodePathSegment("CADSR-VS"));
    assertEquals("CEDAR%20Value%20Sets", Util.encodePathSegment("CEDAR Value Sets"));
    assertEquals("%E0%A0%82", Util.encodePathSegment("\u0802"));
    assertEquals("%C4%A0", Util.encodePathSegment("\u0120"));
  }
}
