package org.metadatacenter.terms.concepts;

import org.metadatacenter.terms.concepts.ContextReplay.Order;
import java.util.*;

/** Paired neighborhood experiment. Swap only the two new inputs, keeping the target field fixed. */
final class NeighborReplay {
  record Input(String field, String template, List<String> neighbors, List<String> sources, List<Integer> swaps) {}
  record Batch(String id, String query, List<Input> items) {}
  record Result(Order baseline, Order names, Order sources, Order selected, List<List<Integer>> controls) {}
  record Output(String id, List<Result> results) {}
  record Clues(List<String> names, List<String> sources) {}

  enum Policy { NEIGHBORS, REPEATED, REPEATED_WITH_NAMES, REPEATED_NEAR, REPEATED_ONE, REPEATED_TWO, REPEATED_THREE, ANY_SOURCE }

  // No retrieval expansion. Take up to four already returned groups with a defining
  // source selected by different siblings. Keep protected slots and both stable orders.
  static Order promote(ContextReplay replay, Order before, List<String> sources, Policy policy) {
    int minimum = policy == Policy.ANY_SOURCE ? 1 : 2;
    int limit = switch (policy) {
      case REPEATED_ONE -> 1;
      case REPEATED_TWO -> 2;
      case REPEATED_THREE -> 3;
      default -> 4;
    };
    int depth = policy == Policy.REPEATED_NEAR ? 20 : before.order().size();
    Map<String, Integer> counts = new HashMap<>();
    for (String source : sources) {
      if (source != null && !source.isBlank()) counts.merge(source.trim().toUpperCase(Locale.ROOT), 1, Integer::sum);
    }
    if (counts.values().stream().noneMatch(n -> n >= minimum)) return before;
    List<Integer> slots = new ArrayList<>(), preferred = new ArrayList<>(), rest = new ArrayList<>();
    for (int i = 1; i < Math.min(depth, before.order().size()); i++) {
      int rank = before.order().get(i);
      var score = replay.base.get(rank - 1);
      if (score.tier() != 2 || score.qualifier() > 0) continue;
      slots.add(i);
      var members = replay.evidence.getOrDefault(score.position(), List.of());
      boolean match = preferred.size() < limit && members.stream().anyMatch(m ->
          ContextRanker.isValidDefining(m) && counts.getOrDefault(m.source().trim().toUpperCase(Locale.ROOT), 0) >= minimum);
      (match ? preferred : rest).add(rank);
    }
    var order = new ArrayList<>(before.order());
    var combined = new ArrayList<>(preferred);
    combined.addAll(rest);
    for (int i = 0; i < slots.size(); i++) order.set(slots.get(i), combined.get(i));
    // Cost decisions describe the pre-partition order. Rank movement is recorded separately.
    return new Order(List.copyOf(order), before.decisions());
  }

  private static Order score(ContextReplay replay, Input target, Clues clues, Policy policy) {
    if (policy != Policy.NEIGHBORS) {
      var before = clues.names().isEmpty() ? replay.score(target.field(), target.template()) :
          score(replay, target, new Clues(clues.names(), List.of()), Policy.NEIGHBORS);
      return promote(replay, before, clues.sources(), policy);
    }
    return replay.apply(NeighborRanker.decide(replay.query, replay.base, replay.evidence, target.field(),
        target.template(), clues.names(), clues.sources()));
  }

  static Output compare(ContextReplay replay, Batch batch, Policy policy) {
    var results = new ArrayList<Result>();
    for (Input target : batch.items()) {
      var baseline = replay.score(target.field(), target.template());
      var cache = new HashMap<Clues, Order>();
      var empty = new Clues(List.of(), List.of());
      if (!score(replay, target, empty, policy).equals(baseline)) throw new IllegalArgumentException("Fallback changed");
      cache.put(empty, baseline);
      var names = cache.computeIfAbsent(new Clues(target.neighbors(), List.of()), c -> score(replay, target, c, policy));
      var sources = cache.computeIfAbsent(new Clues(List.of(), target.sources()), c -> score(replay, target, c, policy));
      boolean withNames = policy == Policy.NEIGHBORS || policy == Policy.REPEATED_WITH_NAMES;
      var selected = withNames ? cache.computeIfAbsent(new Clues(target.neighbors(), target.sources()),
          c -> score(replay, target, c, policy)) : sources;
      var controls = new ArrayList<List<Integer>>();
      for (int index : target.swaps()) {
        var other = batch.items().get(index);
        var clues = new Clues(withNames ? other.neighbors() : List.of(), other.sources());
        controls.add(cache.computeIfAbsent(clues, c -> score(replay, target, c, policy)).order());
      }
      results.add(new Result(baseline, names, sources, selected, controls));
    }
    return new Output(batch.id(), results);
  }
}
