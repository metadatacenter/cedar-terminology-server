package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.search.SearchResponse.ClassHit;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedTerm;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EvidenceCaptureTest {
  private static final ClassHit HIT = new ClassHit("class", "bioportal", "X", "x", "class",
      "Anchor", "termLabel", null, false, null, false, 0, null, null, null);

  private IndexedTerm term(String iri, boolean obsolete) {
    return new IndexedTerm("X", iri, "name " + iri, obsolete, null, true, 1);
  }

  @Test void preservesNearestParentFirstAndStopsAtCyclesOrObsoleteEdges() {
    var nearest = term("p", false);
    var remote = term("r", false);
    var row = EvidenceCapture.member(HIT, true, List.of(remote, nearest));
    assertEquals(List.of("p", "r"), row.ancestors());
    assertEquals(List.of("name p", "name r"), row.ancestorLabels());
    assertEquals("", row.definition());
    for (var cut : List.of(term("x", false), term("old", true), nearest)) {
      var truncated = EvidenceCapture.member(HIT, false, List.of(remote, cut, nearest));
      assertEquals(List.of("p"), truncated.ancestors());
      assertFalse(truncated.defining());
    }
  }
}
