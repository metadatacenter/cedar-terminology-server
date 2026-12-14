package org.metadatacenter.terms.concepts;

import static org.metadatacenter.terms.concepts.ContextRanker.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Offline neighborhood disambiguation layered on top of ContextRanker.decide.
 *
 * Combines informative sibling field names (`neighbors`) and explicit sibling ontology source
 * acronyms (`sources`, repeated once per sibling using that source) to selectively promote
 * contextually aligned defining groups without hardcoding query, ontology, or domain assumptions.
 *
 * Guarantees:
 * - Exact reproduction of ContextRanker.decide when neighbors/sources carry no informative signal.
 * - Preserves baseline winner, protected tiers (0, 1, 3), qualifier-penalized groups, and
 *   ContextRanker promotions; returns TOTAL cost adjustments keyed by original Score.position().
 * - Emits only opaque structural reason codes (never discloses field, template, neighbor, or source text).
 */
public final class NeighborRanker {
  private NeighborRanker() {}

  private static final int MAX_CANDIDATE_INDEX = 20;
  private static final int MAX_CROSS_STEPS = 5;
  private static final int MAX_SINGLE_SIGNAL_LIFT = 12;
  private static final int MAX_COMBINED_LIFT = 16;
  private static final int MAX_TOTAL_LIFT = 20;
  private static final double MIN_TEXT_SCORE = 1.8;
  private static final double MIN_SOURCE_SCORE = 1.25;
  private static final double MIN_SCORE_MARGIN = 0.75;

  private record CandidateSignals(CandidateText text, Set<String> definingSources) {}

  private record RankedSlot(ConceptRanker.Score score, int baseAdj, int contextCost) {}

  private record NeighborMatch(double textScore, double sourceScore) {
    double total() {
      return textScore + sourceScore;
    }
  }

  public static Map<Integer, SemanticRanker.Decision> decide(
      String query,
      List<ConceptRanker.Score> refined,
      Map<Integer, List<SemanticRanker.Evidence>> evidence,
      String field,
      String template,
      List<String> neighbors,
      List<String> sources) {
    Map<Integer, SemanticRanker.Decision> baseDecisions =
        ContextRanker.decide(query, refined, evidence, field, template);

    if (refined == null || refined.size() < 2) {
      return baseDecisions;
    }

    List<String> queryWords = words(query);
    Set<String> directContextTokens = extractInformativeTokens(field, queryWords);
    directContextTokens.addAll(extractInformativeTokens(template, queryWords));

    // Extract deduplicated neighbor tokens (excluding words already captured by field/template).
    Map<String, Integer> neighborSiblingCounts = extractNeighborTokens(neighbors, queryWords, directContextTokens);
    Map<String, Integer> sourceSiblingCounts = extractSourceCounts(sources);

    if (neighborSiblingCounts.isEmpty() && sourceSiblingCounts.isEmpty()) {
      return baseDecisions;
    }

    // Build immutable post-ContextRanker ordering so we layer cleanly on top of ContextRanker.
    List<RankedSlot> slots = new ArrayList<>(refined.size());
    for (ConceptRanker.Score s : refined) {
      SemanticRanker.Decision d = baseDecisions.get(s.position());
      int adj = d == null ? 0 : d.adjustment();
      slots.add(new RankedSlot(s, adj, Math.addExact(s.cost(), adj)));
    }
    slots.sort(Comparator.comparingInt((RankedSlot r) -> r.score().tier())
        .thenComparingInt(RankedSlot::contextCost)
        .thenComparingInt(r -> r.score().position()));

    int limit = Math.min(slots.size(), MAX_CANDIDATE_INDEX + 1);
    CandidateSignals[] signals = new CandidateSignals[limit];
    Map<String, Integer> tokenDf = new HashMap<>();
    Map<String, Integer> sourceDf = new HashMap<>();
    int eligibleCount = 0;

    for (int i = 0; i < limit; i++) {
      ConceptRanker.Score s = slots.get(i).score();
      if (s.tier() != 2) {
        signals[i] = new CandidateSignals(new CandidateText(Set.of(), Set.of(), Set.of(), Set.of()), Set.of());
        continue;
      }
      eligibleCount++;
      List<SemanticRanker.Evidence> entries = evidence == null ? List.of() : safeList(evidence.get(s.position()));
      signals[i] = extractCandidateSignals(s.group().label(), entries, queryWords);
      for (String tok : signals[i].text().allTokens()) {
        tokenDf.merge(tok, 1, Integer::sum);
      }
      for (String src : signals[i].definingSources()) {
        sourceDf.merge(src, 1, Integer::sum);
      }
    }
    if (eligibleCount < 2) {
      return baseDecisions;
    }

    NeighborMatch[] matches = new NeighborMatch[limit];
    double[] effective = new double[limit];
    for (int i = 0; i < limit; i++) {
      ConceptRanker.Score s = slots.get(i).score();
      if (s.tier() != 2 || s.qualifier() > 0) {
        matches[i] = new NeighborMatch(0.0, 0.0);
        effective[i] = 0.0;
        continue;
      }
      double tScore = scoreAgainst(signals[i].text(), neighborSiblingCounts.keySet(), tokenDf, eligibleCount, neighborSiblingCounts);
      if (tScore < MIN_TEXT_SCORE || !supportsTemplate(signals[i].text(), neighborSiblingCounts.keySet())) {
        tScore = 0.0;
      }
      double sScore = scoreSourceAffinity(signals[i].definingSources(), sourceSiblingCounts, sourceDf, eligibleCount);
      if (sScore < MIN_SOURCE_SCORE) {
        sScore = 0.0;
      }
      matches[i] = new NeighborMatch(Math.min(6.0, tScore), Math.min(6.0, sScore));
      effective[i] = matches[i].total();
    }

    RankedSlot winner = slots.get(0);
    Map<Integer, SemanticRanker.Decision> totalDecisions = new LinkedHashMap<>(baseDecisions);
    boolean changed = false;

    // Scan against immutable post-ContextRanker costs so promotions stay bounded and never cascade.
    for (int i = 1; i < limit; i++) {
      RankedSlot currSlot = slots.get(i);
      ConceptRanker.Score curr = currSlot.score();
      NeighborMatch cm = matches[i];
      if (curr.tier() != 2 || curr.qualifier() > 0 || effective[i] <= 0.0) {
        continue;
      }

      boolean bothSignals = cm.textScore() > 0.0 && cm.sourceScore() > 0.0;
      int extraCap = bothSignals ? MAX_COMBINED_LIFT : MAX_SINGLE_SIGNAL_LIFT;
      int remainingTotalCap = MAX_TOTAL_LIFT - Math.abs(currSlot.baseAdj());
      int maxExtraLift = Math.min(extraCap, Math.min(remainingTotalCap,
          Math.max(5, (int) Math.round(3.0 * effective[i]))));
      if (maxExtraLift <= 0) {
        continue;
      }

      // Hard floor guarantees refined.get(0) (== slots.get(0)) can never be displaced.
      int minAllowedCost = Integer.MIN_VALUE;
      if (winner.score().tier() == 2) {
        minAllowedCost = curr.position() < winner.score().position()
            ? winner.contextCost() + 1
            : winner.contextCost();
      }

      int bestExtraAdj = 0;
      for (int j = i - 1; j >= Math.max(1, i - MAX_CROSS_STEPS); j--) {
        RankedSlot prevSlot = slots.get(j);
        ConceptRanker.Score prev = prevSlot.score();
        // Never cross protected tiers, qualifier-penalized items, or direct ContextRanker promotions.
        if (prev.tier() != 2 || prev.qualifier() > 0 || prevSlot.baseAdj() < 0) break;
        if (effective[i] < effective[j] + MIN_SCORE_MARGIN) break;

        int targetCost = prevSlot.contextCost() - 1;
        if (targetCost < minAllowedCost) {
          if (minAllowedCost < prevSlot.contextCost()) {
            targetCost = minAllowedCost;
          } else {
            break;
          }
        }
        int candidateExtra = targetCost - currSlot.contextCost();
        if (candidateExtra >= 0 || -candidateExtra > maxExtraLift) break;

        // Avoid inadvertently passing slots.get(j - 1) unless it is also strictly weaker and crossable.
        if (j > 1) {
          RankedSlot beforeSlot = slots.get(j - 1);
          ConceptRanker.Score before = beforeSlot.score();
          if (before.tier() == 2) {
            boolean wouldPassBefore = targetCost < beforeSlot.contextCost()
                || (targetCost == beforeSlot.contextCost() && curr.position() < before.position());
            if (wouldPassBefore) {
              if (before.qualifier() == 0 && beforeSlot.baseAdj() == 0
                  && effective[i] >= effective[j - 1] + MIN_SCORE_MARGIN) {
                continue;
              }
              break;
            }
          }
        }
        bestExtraAdj = candidateExtra;
      }

      if (bestExtraAdj < 0) {
        int combinedAdj = currSlot.baseAdj() + bestExtraAdj;
        if (combinedAdj != 0) {
          String reason = composeReason(baseDecisions.get(curr.position()), cm);
          totalDecisions.put(curr.position(), new SemanticRanker.Decision(combinedAdj, reason));
          changed = true;
        }
      }
    }

    if (!changed) {
      return baseDecisions;
    }
    return totalDecisions.isEmpty() ? Map.of() : Collections.unmodifiableMap(totalDecisions);
  }

  // Opaque structural reason codes only: never disclose field, template, neighbor, or source strings.
  private static String composeReason(SemanticRanker.Decision base, NeighborMatch match) {
    String nReason;
    if (match.textScore() > 0.0 && match.sourceScore() > 0.0) {
      nReason = "neighbor-text+source";
    } else if (match.textScore() > 0.0) {
      nReason = "neighbor-text";
    } else {
      nReason = "neighbor-source";
    }
    return base == null ? nReason : base.reason() + "+" + nReason;
  }

  private static Map<String, Integer> extractNeighborTokens(
      List<String> neighbors,
      List<String> queryWords,
      Set<String> directContextTokens) {
    if (neighbors == null || neighbors.isEmpty()) return Map.of();
    Map<String, Integer> counts = new HashMap<>();
    for (String sibling : neighbors) {
      if (sibling == null || sibling.isBlank()) continue;
      // Deduplicate within each sibling name so repetition inside one sibling does not double-count.
      Set<String> siblingTokens = extractInformativeTokens(sibling, queryWords);
      for (String tok : siblingTokens) {
        if (matchesAny(tok, directContextTokens)) continue;
        counts.merge(tok, 1, Integer::sum);
      }
    }
    return counts;
  }

  private static Map<String, Integer> extractSourceCounts(List<String> sources) {
    if (sources == null || sources.isEmpty()) return Map.of();
    Map<String, Integer> counts = new HashMap<>();
    for (String src : sources) {
      if (src == null || src.isBlank()) continue;
      counts.merge(normalizeSource(src), 1, Integer::sum);
    }
    return counts;
  }

  private static CandidateSignals extractCandidateSignals(
      String label,
      List<SemanticRanker.Evidence> entries,
      List<String> queryWords) {
    var sources = new HashSet<String>();
    for (var entry : entries) {
      if (isValidDefining(entry)) sources.add(normalizeSource(entry.source()));
    }
    return new CandidateSignals(extractCandidateText(label, entries, queryWords), sources);
  }

  private static double scoreSourceAffinity(
      Set<String> candDefiningSources,
      Map<String, Integer> sourceSiblingCounts,
      Map<String, Integer> sourceDf,
      int eligibleCount) {
    if (candDefiningSources.isEmpty() || sourceSiblingCounts.isEmpty()) return 0.0;
    double score = 0.0;
    for (String src : candDefiningSources) {
      Integer sibCount = sourceSiblingCounts.get(src);
      if (sibCount == null || sibCount <= 0) continue;
      int df = sourceDf.getOrDefault(src, 0);
      if (df <= 0) continue;
      // Dynamically exclude ubiquitous sources covering over half the pool (no hardcoded ontology names).
      if (eligibleCount >= 4 && df * 2 > eligibleCount) continue;
      if (eligibleCount < 4 && df >= eligibleCount) continue;

      double idf = Math.log(1.0 + (double) Math.max(eligibleCount, 4) / df);
      double sibWeight = Math.min(2.0, 1.0 + 0.5 * Math.log(sibCount));
      score += idf * sibWeight;
    }
    return score;
  }

  private static String normalizeSource(String source) {
    return source.trim().toUpperCase(Locale.ROOT);
  }
}
