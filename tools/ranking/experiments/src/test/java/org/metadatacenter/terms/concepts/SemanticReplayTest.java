package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.concepts.EvidenceCapture.Member;
import org.metadatacenter.terms.concepts.SemanticReplay.Mode;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class SemanticReplayTest {
  private static Member member(String id, boolean defining) {
    return new Member("src", id, defining, List.of("p" + id), List.of("parent"), "text " + id);
  }

  @Test void controlsPreserveTheAnchorAndGroupOwnership() {
    var row = new EvidenceCapture.Row("id", "term", Map.of(1, List.of(member("A", true)),
        2, List.of(member("B", true), member("C", false)), 3, List.of(member("D", true))));
    var original = SemanticReplay.inputs(Mode.FULL, row, 1, 15);
    var shuffled = SemanticReplay.inputs(Mode.SHUFFLED, row, 1, 15);
    assertEquals(shuffled, SemanticReplay.inputs(Mode.SHUFFLED, row, 1, 15));
    assertEquals(original.get(1), shuffled.get(1));
    assertEquals(original.get(2).get(1), shuffled.get(2).get(1));
    assertEquals("B", shuffled.get(2).get(0).iri());
    assertTrue(SemanticReplay.inputs(Mode.EMPTY, row, 1, 15).isEmpty());
    assertTrue(SemanticReplay.inputs(Mode.HIERARCHY, row, 1, 15).get(2).get(0).definition().isEmpty());
    assertTrue(SemanticReplay.inputs(Mode.DEFINITIONS, row, 1, 15).get(2).get(0).ancestors().isEmpty());
  }

  @Test void pathChallengerCountsDistinctChildrenAndSources() {
    var groups = List.of(new ConceptRanker.Group("cell", false, false, false, 2, 2),
        new ConceptRanker.Group("other", false, false, true, 1, 1),
        new ConceptRanker.Group("plant cell", false, false, true, 2, 2));
    var base = ConceptRanker.rank("cell", groups, ConceptRanker.Variant.REFINED);
    var a = new SemanticRanker.Evidence("X", "a", true, List.of(), List.of(), "");
    var b = new SemanticRanker.Evidence("Y", "b", true, List.of(), List.of(), "");
    var child = new SemanticRanker.Evidence("X", "c", true, List.of("a"), List.of("cell"), "");
    for (String id : List.of("c", "d")) {
      var second = new SemanticRanker.Evidence("Y", id, true, List.of("a"), List.of("cell"), "");
      var evidence = Map.of(1, List.of(a, b), 2, List.of(
          new SemanticRanker.Evidence("X", "other", true, List.of(), List.of(), "")),
          3, List.of(child, second));
      assertEquals(id.equals("d"), SemanticRanker.decide("cell", base, evidence, true).containsKey(3));
      assertTrue(SemanticRanker.decide("cell", base, evidence).isEmpty());
      var withId = new java.util.ArrayList<>(groups);
      withId.add(new ConceptRanker.Group("identifier match", true, true, false, 1, 1));
      var identifierFirst = ConceptRanker.rank("cell", withId, ConceptRanker.Variant.REFINED);
      assertTrue(SemanticRanker.decide("cell", identifierFirst, evidence, true).isEmpty());
    }
  }

  @Test void rejectsUnknownPositionAndDisplacement() {
    var groups = List.of(new ConceptRanker.Group("first", false, false, false, 0, 1),
        new ConceptRanker.Group("second", false, false, false, 0, 1));
    var base = ConceptRanker.rank("query", groups, ConceptRanker.Variant.REFINED);
    var decision = new SemanticRanker.Decision(-10, "test");
    assertThrows(IllegalArgumentException.class, () -> SemanticReplay.apply(base, Map.of(2, decision)));
    assertThrows(IllegalArgumentException.class, () -> SemanticReplay.apply(base, Map.of(3, decision)));
  }
}
