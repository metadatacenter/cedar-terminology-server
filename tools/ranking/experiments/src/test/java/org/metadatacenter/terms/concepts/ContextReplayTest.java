package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ContextReplayTest {
  private static ConceptRanker.Group group(String label) {
    return new ConceptRanker.Group(label, false, false, false, 1, 1);
  }

  @Test void loneTemplateClueInDefinitionCannotDisplaceAlternative() {
    var scores = ConceptRanker.rank("sample", List.of(group("sample"), group("first"), group("second")),
        ConceptRanker.Variant.REFINED);
    var row = new SemanticRanker.Evidence("A", "iri", true, List.of(), List.of(), "Clinical observation.");
    var replay = new ContextReplay("sample", scores, Map.of(3, List.of(row)));
    assertEquals(List.of(1, 2, 3), replay.score("", "clinical").order());
    assertEquals(List.of(1, 3, 2), replay.score("", "clinical observation").order());
    assertThrows(IllegalArgumentException.class, () -> new ContextReplay("other", scores, Map.of()));
  }

  @Test void tiedAndAdjacentPromotionsCannotChainBeyondSixPlaces() {
    for (int mask = 0; mask < 256; mask++) {
      var groups = new ArrayList<ConceptRanker.Group>();
      groups.add(group("sample"));
      for (int i = 0; i < 8; i++) {
        groups.add(group(((mask & (1 << i)) == 0 ? "other " : "plasma ") + i));
      }
      var base = ConceptRanker.rank("sample", groups, ConceptRanker.Variant.REFINED);
      var replay = new ContextReplay("sample", base, Map.of());
      var order = replay.score("plasma", "").order();
      assertEquals(1, order.get(0));
      for (int i = 0; i < order.size(); i++) assertTrue(order.get(i) - (i + 1) <= 6);
    }
  }
}
