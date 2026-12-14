package org.metadatacenter.terms.concepts;

import java.util.List;
import org.metadatacenter.terms.concepts.ConceptReplay.SourceRow;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SourceReplayTest {
  private static SourceReplay.Group group(String match, String version, boolean defining) {
    return SourceReplay.align("term", "Term",
        List.of(new SourceRow("A", "a", "v1", "termLabel", false, false),
            new SourceRow("B", "b", version, match, false, !defining),
            new SourceRow("B", "c", "v2", "termLabel", false, false)),
        List.of(member("A", "a", true), member("B", "b", defining), member("B", "c", true)));
  }

  private static EvidenceCapture.Member member(String name, String iri, boolean defining) {
    return new EvidenceCapture.Member(name, iri, defining, List.of(), List.of(), "");
  }

  private static List<Integer> order(SourceReplay.Group group, String... votes) {
    var input = new NeighborReplay.Input("", "", List.of(), List.of(votes), List.of());
    return SourceReplay.rank(group, input, input, SourceReplay.Mode.FOCUSED);
  }

  @Test void stablePromotionAndTies() {
    var group = group("termLabel", "v2", true);
    assertEquals(List.of(1, 0, 2), order(group, "B"));
    assertEquals(group.base(), order(group, "A", "B"));
    assertEquals(group.base(), order(group, "B", "X", "Y"));
    assertEquals(List.of(1, 0, 2), order(group, "B", "b", "X", "Y"));
    assertEquals(group.base(), order(group));
  }

  @Test void abstainForIdentifierMissingReleaseAndImports() {
    for (var group : List.of(group("identifier", "v2", true), group("termLabel", null, true),
        group("termLabel", "v2", false), group("synonym", "v2", true))) {
      assertEquals(group.base(), order(group, "B", "B"));
    }
  }

  @Test void depthLimitCountsOriginalRowsIncludingRepeatedSources() {
    var rows = new java.util.ArrayList<SourceRow>();
    var facts = new java.util.ArrayList<EvidenceCapture.Member>();
    for (int i = 0; i < 6; i++) {
      String src = i == 5 ? "B" : "A";
      rows.add(new SourceRow(src, "id"+i, "v", "termLabel", false, false));
      facts.add(member(src, "id"+i, true));
    }
    var g = SourceReplay.align("query", "label", rows, facts);
    var input = new NeighborReplay.Input("", "", List.of(), List.of("B"), List.of());
    assertEquals(g.base(), SourceReplay.rank(g, input, input, SourceReplay.Mode.FOCUSED_NEAR));
    assertEquals(5, SourceReplay.rank(g, input, input, SourceReplay.Mode.FOCUSED).get(0));
  }

  @Test void rejectShiftedEvidence() {
    var original = group("termLabel", "v2", true);
    assertThrows(IllegalArgumentException.class, () -> SourceReplay.align("q", "label", original.rows(),
        List.of(member("B", "b", true))));
  }
}
