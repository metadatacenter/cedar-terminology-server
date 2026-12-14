package org.metadatacenter.terms.concepts;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.concepts.NeighborReplay.Policy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class NeighborReplayTest {
  @Test void promotionLimitsAndDepthAreIndependent() {
    var groups = new ArrayList<ConceptRanker.Group>();
    for (int i = 1; i <= 24; i++) {
      groups.add(new ConceptRanker.Group("item " + i, false, false, false, 1, 1));
    }
    var base = ConceptRanker.rank("item", groups, ConceptRanker.Variant.REFINED);
    var member = new SemanticRanker.Evidence("A", "iri", true, List.of(), List.of(), "");
    var evidence = new java.util.HashMap<Integer, List<SemanticRanker.Evidence>>();
    for (int i = 21; i <= 24; i++) evidence.put(i, List.of(member));
    var replay = new ContextReplay("item", base, evidence);
    var before = replay.score("", "");
    var sources = List.of("A", "A");
    assertEquals(before, NeighborReplay.promote(replay, before, sources, Policy.REPEATED_NEAR));
    assertEquals(List.of(1, 21, 22, 2, 3),
        NeighborReplay.promote(replay, before, sources, Policy.REPEATED_TWO).order().subList(0, 5));
    assertEquals(List.of(1, 21, 22, 23, 2),
        NeighborReplay.promote(replay, before, sources, Policy.REPEATED_THREE).order().subList(0, 5));
  }

  @Test void repeatedSourceRequiresDefiningMembersAndKeepsProtectedSlots() {
    var groups = new ArrayList<ConceptRanker.Group>();
    for (String label : List.of("sample", "second", "third", "fourth", "fifth", "sixth", "seventh", "obsolete")) {
      groups.add(new ConceptRanker.Group(label, false, label.equals("obsolete"), false, 1, 1));
    }
    var base = ConceptRanker.rank("sample", groups, ConceptRanker.Variant.REFINED);
    var member = new SemanticRanker.Evidence("X", "iri", true, List.of(), List.of(), "");
    var imported = new SemanticRanker.Evidence("X", "imp", false, List.of(), List.of(), "");
    var replay = new ContextReplay("sample", base, Map.of(3, List.of(imported), 6, List.of(member),
        7, List.of(member), 8, List.of(member)));
    var initial = replay.score("", "");
    assertEquals(initial, NeighborReplay.promote(replay, initial, List.of("X"), Policy.REPEATED));
    var sources = List.of("X", "x");
    assertEquals(List.of(1, 6, 7, 2, 3, 4, 5, 8),
        NeighborReplay.promote(replay, initial, sources, Policy.REPEATED).order());
    assertEquals(List.of(1, 6, 2, 3, 4, 5, 7, 8),
        NeighborReplay.promote(replay, initial, sources, Policy.REPEATED_ONE).order());
  }
}
