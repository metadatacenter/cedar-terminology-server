package org.metadatacenter.terms.concepts;

import static org.metadatacenter.terms.concepts.ContextRanker.extractInformativeTokens;
import static org.metadatacenter.terms.concepts.ContextRanker.matchesAny;
import static org.metadatacenter.terms.concepts.ContextRanker.words;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Offline within-label ontology reranker for folded same-label search results.
 *
 * Uses informative overlap of member definitions and parent labels with field, template, and
 * sibling field names plus repeated sibling ontology source votes to improve which ontology comes
 * first within each contiguous homogeneous live band.
 *
 * Guarantees:
 * - Returns an exact permutation of 0..ordered.size()-1 without changing membership or labels.
 * - Preserves exact identifier placement, obsolete placement, defining vs. imported boundaries,
 *   and the relative order of rows belonging to the same ontology source.
 * - Falls back deterministically to exact baseline order on missing, weak, ambiguous, or generic
 *   evidence; caps text influence; avoids hardcoded domain or ontology assumptions.
 */
public final class SourceRanker {
  private SourceRanker() {}

  public record Member(String source, String iri, boolean defining, boolean obsolete,
                       boolean identifier, List<String> ancestorLabels, String definition) {}

  private static final int MAX_SOURCE_WINDOW = 12;
  private static final int MAX_CROSS_STEPS = 6;
  private static final int MAX_TEXT_LIFT = 13;
  private static final int MAX_SOURCE_LIFT = 21;
  private static final int MAX_COMBINED_LIFT = 25;
  private static final double MAX_TEXT_SCORE = 3.0;
  private static final double MAX_SOURCE_SCORE = 4.5;
  private static final double MIN_PROMOTE_SCORE = 1.5;
  private static final double MIN_MARGIN = 1.0;

  private record MemberText(Set<String> parent0Tokens, Set<String> parent1Tokens, Set<String> defTokens) {
    Set<String> allTokens() {
      Set<String> all = new HashSet<>(parent0Tokens);
      all.addAll(parent1Tokens);
      all.addAll(defTokens);
      return all;
    }
  }

  private record SourceEvidence(double textScore, double sourceScore) {
    double total() {
      return textScore + sourceScore;
    }
  }

  public static List<Integer> rank(
      String query,
      String label,
      List<Member> ordered,
      String field,
      String template,
      List<String> neighbors,
      List<String> sources) {
    if (query == null || query.isBlank()) {
      throw new IllegalArgumentException("Blank query");
    }
    if (ordered == null || ordered.isEmpty()) {
      return List.of();
    }
    int n = ordered.size();
    if (n == 1) {
      return List.of(0);
    }

    // Suppress both query stems and shared label stems (every row has the same label).
    List<String> suppressedWords = new ArrayList<>(words(query));
    if (label != null && !label.isBlank()) {
      suppressedWords.addAll(words(label));
    }

    Set<String> fieldTokens = extractInformativeTokens(field, suppressedWords);
    Set<String> templateTokens = extractInformativeTokens(template, suppressedWords);
    templateTokens.removeIf(t -> matchesAny(t, fieldTokens));

    Set<String> directTokens = new HashSet<>(fieldTokens);
    directTokens.addAll(templateTokens);
    Map<String, Integer> neighborCounts = extractNeighborCounts(neighbors, suppressedWords, directTokens);
    Map<String, Integer> sourceVotes = extractSourceVotes(sources);

    if (fieldTokens.isEmpty() && templateTokens.isEmpty()
        && neighborCounts.isEmpty() && sourceVotes.isEmpty()) {
      return identityOrder(n);
    }

    // Process contiguous homogeneous live bands independently; pin identifiers and obsolete rows.
    List<Integer> result = new ArrayList<>(n);
    int i = 0;
    while (i < n) {
      Member m = ordered.get(i);
      if (m == null || m.identifier() || m.obsolete()) {
        result.add(i);
        i++;
        continue;
      }
      boolean bandDefining = m.defining();
      int start = i;
      while (i < n) {
        Member cur = ordered.get(i);
        if (cur == null || cur.identifier() || cur.obsolete() || cur.defining() != bandDefining) {
          break;
        }
        i++;
      }
      result.addAll(rankBand(ordered, start, i, suppressedWords,
          fieldTokens, templateTokens, neighborCounts, sourceVotes));
    }
    return Collections.unmodifiableList(result);
  }

  private static List<Integer> rankBand(
      List<Member> ordered,
      int start,
      int end,
      List<String> suppressedWords,
      Set<String> fieldTokens,
      Set<String> templateTokens,
      Map<String, Integer> neighborCounts,
      Map<String, Integer> sourceVotes) {
    int len = end - start;
    if (len < 2) {
      return range(start, end);
    }

    // Identify each distinct source's representative (first) row in this band.
    Map<String, Integer> firstLocalBySource = new LinkedHashMap<>();
    String[] rowSources = new String[len];
    for (int k = 0; k < len; k++) {
      String src = normalizeSource(ordered.get(start + k).source());
      rowSources[k] = src;
      if (!src.isEmpty()) {
        firstLocalBySource.putIfAbsent(src, k);
      }
    }
    int distinctSources = firstLocalBySource.size();
    if (distinctSources < 2) {
      return range(start, end);
    }

    // Collect text tokens across source representatives so one multi-row source does not skew DF.
    Map<String, MemberText> textBySource = new HashMap<>();
    Map<String, Integer> tokenDf = new HashMap<>();
    int sourceRank = 0;
    for (var entry : firstLocalBySource.entrySet()) {
      if (sourceRank++ >= MAX_SOURCE_WINDOW) break;
      Member rep = ordered.get(start + entry.getValue());
      MemberText mt = extractMemberText(rep, suppressedWords);
      textBySource.put(entry.getKey(), mt);
      for (String tok : mt.allTokens()) {
        tokenDf.merge(tok, 1, Integer::sum);
      }
    }
    int windowSources = textBySource.size();

    // Score each distinct source inside the window.
    Map<String, Double> fieldTextBySource = new HashMap<>();
    Map<String, Double> secondaryTextBySource = new HashMap<>();
    boolean anyFieldTextMatch = false;
    for (var entry : textBySource.entrySet()) {
      String src = entry.getKey();
      MemberText mt = entry.getValue();
      double fScore = scoreText(mt, fieldTokens, Map.of(), tokenDf, windowSources, 1.5, false);
      double tScore = scoreText(mt, templateTokens, Map.of(), tokenDf, windowSources, 0.8, true);
      double nScore = scoreText(mt, neighborCounts.keySet(), neighborCounts, tokenDf, windowSources, 0.7, true);
      fieldTextBySource.put(src, fScore);
      secondaryTextBySource.put(src, tScore + nScore);
      if (fScore > 0.0) {
        anyFieldTextMatch = true;
      }
    }

    // Count how many sources in the window have repeated sibling votes (suppress generic all-voted ties).
    Map<String, SourceEvidence> evidenceBySource = new HashMap<>();
    for (String src : textBySource.keySet()) {
      double fScore = fieldTextBySource.getOrDefault(src, 0.0);
      double secScore = secondaryTextBySource.getOrDefault(src, 0.0);
      // If field text discriminates within this band, suppress opposing template/neighbor-only text.
      double rawText = anyFieldTextMatch
          ? (fScore > 0.0 ? fScore + 0.5 * secScore : 0.0)
          : secScore;
      double cappedText = Math.min(MAX_TEXT_SCORE, rawText);
      if (cappedText < 1.0) {
        cappedText = 0.0;
      }
      double srcScore = scoreSourceVotes(sourceVotes.getOrDefault(src, 0));
      evidenceBySource.put(src, new SourceEvidence(cappedText, srcScore));
    }

    int[] baseCost = new int[len];
    int[] adjCost = new int[len];
    double[] rowTotal = new double[len];
    for (int k = 0; k < len; k++) {
      baseCost[k] = 4 * k;
      adjCost[k] = baseCost[k];
      SourceEvidence ev = evidenceBySource.get(rowSources[k]);
      rowTotal[k] = ev == null ? 0.0 : ev.total();
    }

    boolean changed = false;
    // Only a source's first row in the band may promote (guarantees same-source relative order!).
    for (var entry : firstLocalBySource.entrySet()) {
      String src = entry.getKey();
      int k = entry.getValue();
      if (k == 0) continue;
      SourceEvidence ev = evidenceBySource.get(src);
      if (ev == null || ev.total() < MIN_PROMOTE_SCORE) continue;

      int maxLift;
      if (ev.textScore() > 0.0 && ev.sourceScore() >= 1.5) {
        maxLift = MAX_COMBINED_LIFT;
      } else if (ev.sourceScore() >= 1.5) {
        maxLift = MAX_SOURCE_LIFT;
      } else {
        maxLift = MAX_TEXT_LIFT;
      }
      maxLift = Math.min(maxLift, Math.max(5, (int) Math.round(4.0 * ev.total()) + 1));

      int bestAdj = 0;
      for (int p = k - 1; p >= Math.max(0, k - MAX_CROSS_STEPS); p--) {
        if (rowSources[p].equals(src)) break;
        if (rowTotal[k] < rowTotal[p] + MIN_MARGIN) break;

        int targetCost = baseCost[p] - 1;
        int candidateAdj = targetCost - baseCost[k];
        if (candidateAdj >= 0 || -candidateAdj > maxLift) break;

        if (p > 0 && targetCost < baseCost[p - 1]) {
          // Only keep scanning if p - 1 is also strictly weaker and a different source.
          if (!rowSources[p - 1].equals(src) && rowTotal[k] >= rowTotal[p - 1] + MIN_MARGIN) {
            continue;
          }
          break;
        }
        bestAdj = candidateAdj;
      }

      if (bestAdj < 0) {
        adjCost[k] = baseCost[k] + bestAdj;
        changed = true;
      }
    }

    if (!changed) {
      return range(start, end);
    }

    List<Integer> localOrder = new ArrayList<>(len);
    for (int k = 0; k < len; k++) localOrder.add(k);
    // Unpromoted rows have adjCost ≡ 0 (mod 4); promoted rows have adjCost ≡ 3 (mod 4).
    // Equal-cost promoted rows are always distinct sources: prefer higher total evidence, then baseline.
    localOrder.sort((a, b) -> {
      int cmp = Integer.compare(adjCost[a], adjCost[b]);
      if (cmp != 0) return cmp;
      cmp = Double.compare(rowTotal[b], rowTotal[a]);
      if (cmp != 0) return cmp;
      return Integer.compare(a, b);
    });

    List<Integer> globalOrder = new ArrayList<>(len);
    for (int k : localOrder) {
      globalOrder.add(start + k);
    }
    return globalOrder;
  }

  private static double scoreSourceVotes(int votes) {
    if (votes <= 0) return 0.0;
    // Single unrepeated vote acts only as mild corroboration (below MIN_PROMOTE_SCORE on its own).
    if (votes == 1) return 0.5;
    return Math.min(MAX_SOURCE_SCORE, 1.0 + 1.5 * Math.log(votes));
  }

  private static double scoreText(
      MemberText text,
      Set<String> tokens,
      Map<String, Integer> repetitions,
      Map<String, Integer> tokenDf,
      int windowSources,
      double channelWeight,
      boolean requireStrongSupport) {
    if (tokens.isEmpty() || windowSources < 2) return 0.0;
    double score = 0.0;
    int matchedCount = 0;
    boolean matchedParent0 = false;

    for (String tok : tokens) {
      double locWeight = 0.0;
      if (matchesAny(tok, text.parent0Tokens())) {
        locWeight = 1.2;
        matchedParent0 = true;
      } else if (matchesAny(tok, text.defTokens())) {
        locWeight = 1.0;
      } else if (matchesAny(tok, text.parent1Tokens())) {
        locWeight = 0.6;
      }
      if (locWeight == 0.0) continue;

      int df = countMatchingDf(tok, tokenDf);
      if (df <= 0) continue;
      // Drop generic tokens shared across more than half (or all in small pools) of sources.
      if (windowSources >= 4 && df * 2 > windowSources) continue;
      if (windowSources < 4 && df >= windowSources) continue;

      matchedCount++;
      double idf = Math.log(1.0 + (double) Math.max(windowSources, 4) / df);
      double rep = Math.min(1.5, 1.0 + 0.25 * (repetitions.getOrDefault(tok, 1) - 1));
      score += channelWeight * locWeight * idf * rep;
    }

    if (requireStrongSupport && !matchedParent0 && matchedCount < 2) {
      return 0.0;
    }
    return score;
  }

  private static int countMatchingDf(String tok, Map<String, Integer> tokenDf) {
    int maxDf = 0;
    for (var entry : tokenDf.entrySet()) {
      if (matchesAny(tok, Set.of(entry.getKey()))) {
        maxDf = Math.max(maxDf, entry.getValue());
      }
    }
    return maxDf;
  }

  private static MemberText extractMemberText(Member m, List<String> suppressedWords) {
    Set<String> parent0 = new HashSet<>();
    Set<String> parent1 = new HashSet<>();
    Set<String> defTokens = new HashSet<>();
    if (m.definition() != null && !m.definition().isBlank()) {
      defTokens.addAll(extractInformativeTokens(m.definition(), suppressedWords));
    }
    List<String> ancLabels = m.ancestorLabels();
    if (ancLabels != null && !ancLabels.isEmpty()) {
      String p0 = ancLabels.get(0);
      if (p0 != null && !p0.isBlank()) {
        parent0.addAll(extractInformativeTokens(p0, suppressedWords));
      }
      if (ancLabels.size() > 1) {
        String p1 = ancLabels.get(1);
        if (p1 != null && !p1.isBlank()) {
          parent1.addAll(extractInformativeTokens(p1, suppressedWords));
        }
      }
    }
    return new MemberText(parent0, parent1, defTokens);
  }

  private static Map<String, Integer> extractNeighborCounts(
      List<String> neighbors,
      List<String> suppressedWords,
      Set<String> directTokens) {
    if (neighbors == null || neighbors.isEmpty()) return Map.of();
    Map<String, Integer> counts = new HashMap<>();
    for (String sibling : neighbors) {
      if (sibling == null || sibling.isBlank()) continue;
      for (String tok : extractInformativeTokens(sibling, suppressedWords)) {
        if (matchesAny(tok, directTokens)) continue;
        counts.merge(tok, 1, Integer::sum);
      }
    }
    return counts;
  }

  private static Map<String, Integer> extractSourceVotes(List<String> sources) {
    if (sources == null || sources.isEmpty()) return Map.of();
    Map<String, Integer> votes = new HashMap<>();
    for (String src : sources) {
      String norm = normalizeSource(src);
      if (!norm.isEmpty()) {
        votes.merge(norm, 1, Integer::sum);
      }
    }
    return votes;
  }

  private static String normalizeSource(String source) {
    return source == null ? "" : source.trim().toUpperCase(Locale.ROOT);
  }

  private static List<Integer> identityOrder(int n) {
    return range(0, n);
  }

  private static List<Integer> range(int start, int end) {
    List<Integer> out = new ArrayList<>(end - start);
    for (int i = start; i < end; i++) out.add(i);
    return Collections.unmodifiableList(out);
  }
}
