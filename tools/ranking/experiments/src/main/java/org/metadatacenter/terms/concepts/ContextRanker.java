package org.metadatacenter.terms.concepts;

import java.text.Normalizer;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Offline contextual disambiguation layered on top of ConceptRanker.Variant.REFINED.
 *
 * Uses field and template metadata strings to selectively promote contextually relevant existing
 * groups via informative tokens in labels and active defining ontology evidence (parent labels and
 * definitions). Field clues outweigh template clues and resolve opposing context. Abstains on
 * empty, boilerplate-only, or query-only context; never alters first place, protected tiers
 * (0, 1, 3), or qualifier-penalized groups; reason codes never disclose context text.
 */
public final class ContextRanker {
  private ContextRanker() {}

  private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");
  private static final int MAX_CANDIDATE_INDEX = 20;
  private static final int MAX_CROSS_STEPS = 6;
  private static final int MAX_FIELD_LIFT = 20;
  private static final int MAX_TEMPLATE_LIFT = 12;
  private static final double FIELD_WEIGHT = 2.5;
  private static final double TEMPLATE_WEIGHT = 1.0;
  private static final double MIN_TEMPLATE_SCORE = 1.8;
  private static final double MIN_SCORE_MARGIN = 0.75;

  // Domain-neutral English function words and generic metadata-form boilerplate only.
  private static final Set<String> BOILERPLATE = Set.of(
      "about", "after", "again", "against", "also", "among", "another", "attribute", "attributes",
      "based", "because", "been", "before", "being", "between", "both", "category", "categories",
      "choose", "class", "classes", "code", "codes", "column", "columns", "controlled", "data",
      "dataset", "datasets", "default", "describe", "describes", "description", "descriptions",
      "during", "each", "element", "elements", "enter", "entries", "entry", "field", "fields",
      "form", "forms", "from", "general", "given", "group", "groups", "have", "having", "here",
      "identifier", "identifiers", "indicate", "indicates", "information", "input", "inputs",
      "into", "item", "items", "label", "labels", "list", "lists", "metadata", "more", "most",
      "must", "name", "names", "none", "number", "only", "ontology", "ontologies", "optional",
      "other", "output", "over", "please", "properties", "property", "provide", "provides",
      "record", "records", "required", "same", "schema", "schemas", "section", "sections",
      "select", "selected", "selection", "should", "some", "specify", "specifies", "standard",
      "standards", "string", "such", "table", "tables", "template", "templates", "term", "terms",
      "text", "than", "that", "their", "them", "then", "there", "these", "they", "this", "those",
      "through", "title", "titles", "type", "types", "under", "unknown", "used", "using", "value",
      "values", "very", "vocabularies", "vocabulary", "were", "what", "when", "where", "which",
      "while", "will", "with", "within", "without", "would");

  record CandidateText(Set<String> labelTokens, Set<String> parent0Tokens,
                               Set<String> parent1Tokens, Set<String> defTokens) {
    Set<String> allTokens() {
      Set<String> all = new HashSet<>(labelTokens);
      all.addAll(parent0Tokens);
      all.addAll(parent1Tokens);
      all.addAll(defTokens);
      return all;
    }
  }

  private record Match(double fieldScore, double templateScore) {}

  public static Map<Integer, SemanticRanker.Decision> decide(
      String query,
      List<ConceptRanker.Score> refined,
      Map<Integer, List<SemanticRanker.Evidence>> evidence,
      String field,
      String template) {
    if (query == null || query.isBlank()) {
      throw new IllegalArgumentException("Blank query");
    }
    if (refined == null || refined.size() < 2) {
      return Map.of();
    }

    List<String> queryWords = words(query);
    Set<String> fieldTokens = extractContextTokens(field, queryWords);
    Set<String> templateTokens = extractContextTokens(template, queryWords);
    // Avoid double-counting field terms echoed in template metadata.
    templateTokens.removeIf(t -> matchesAny(t, fieldTokens));

    if (fieldTokens.isEmpty() && templateTokens.isEmpty()) {
      return Map.of();
    }

    int limit = Math.min(refined.size(), MAX_CANDIDATE_INDEX + 1);
    CandidateText[] texts = new CandidateText[limit];
    Map<String, Integer> docFreq = new HashMap<>();
    int eligibleCount = 0;

    for (int i = 0; i < limit; i++) {
      ConceptRanker.Score s = refined.get(i);
      if (s.tier() != 2) {
        texts[i] = new CandidateText(Set.of(), Set.of(), Set.of(), Set.of());
        continue;
      }
      eligibleCount++;
      List<SemanticRanker.Evidence> entries = evidence == null ? List.of() : safeList(evidence.get(s.position()));
      texts[i] = extractCandidateText(s.group().label(), entries, queryWords);
      for (String tok : texts[i].allTokens()) {
        docFreq.merge(tok, 1, Integer::sum);
      }
    }
    if (eligibleCount < 2) {
      return Map.of();
    }

    // Score each eligible candidate against field and template context tokens using pool specificity.
    Match[] matches = new Match[limit];
    boolean anyFieldMatch = false;
    for (int i = 0; i < limit; i++) {
      ConceptRanker.Score s = refined.get(i);
      if (s.tier() != 2 || s.qualifier() > 0) {
        matches[i] = new Match(0.0, 0.0);
        continue;
      }
      double fScore = Math.min(12.0, scoreAgainst(texts[i], fieldTokens, docFreq, eligibleCount));
      double tScore = Math.min(6.0, scoreAgainst(texts[i], templateTokens, docFreq, eligibleCount));
      // A broad template is a weak clue. Require a label match or more than
      // one clue in the evidence before allowing it to move a group by itself.
      if (tScore > 0 && fScore == 0 && !supportsTemplate(texts[i], templateTokens)) tScore = 0;
      matches[i] = new Match(fScore, tScore);
      if (i > 0 && fScore > 0.0) {
        anyFieldMatch = true;
      }
    }

    // If field context matches at least one candidate, field takes precedence over opposing template-only hits.
    double[] effective = new double[limit];
    for (int i = 0; i < limit; i++) {
      Match m = matches[i];
      if (anyFieldMatch) {
        effective[i] = m.fieldScore() > 0.0
            ? FIELD_WEIGHT * m.fieldScore() + TEMPLATE_WEIGHT * m.templateScore()
            : 0.0;
      } else {
        effective[i] = m.templateScore() >= MIN_TEMPLATE_SCORE
            ? TEMPLATE_WEIGHT * m.templateScore()
            : 0.0;
      }
    }

    ConceptRanker.Score winner = refined.get(0);
    Map<Integer, SemanticRanker.Decision> decisions = new LinkedHashMap<>();
    // Scan against immutable costs. Following an earlier promotion could
    // otherwise pull a second candidate across a protected or distant group.
    for (int i = 1; i < limit; i++) {
      ConceptRanker.Score curr = refined.get(i);
      if (curr.tier() != 2 || curr.qualifier() > 0 || effective[i] <= 0.0) {
        continue;
      }

      boolean fieldBacked = matches[i].fieldScore() > 0.0;
      int maxLift = fieldBacked
          ? Math.min(MAX_FIELD_LIFT, Math.max(5, (int) Math.round(4.0 * effective[i])))
          : Math.min(MAX_TEMPLATE_LIFT, Math.max(5, (int) Math.round(3.0 * effective[i])));

      // Hard floor to guarantee refined.get(0) can never be displaced even when winner is in tier 2.
      int minAllowedCost = Integer.MIN_VALUE;
      if (winner.tier() == 2) {
        minAllowedCost = curr.position() < winner.position() ? winner.cost() + 1 : winner.cost();
      }

      int bestAdjustment = 0;
      for (int j = i - 1; j >= Math.max(1, i - MAX_CROSS_STEPS); j--) {
        ConceptRanker.Score prev = refined.get(j);
        if (prev.tier() != 2 || prev.qualifier() > 0) break;
        if (effective[i] < effective[j] + MIN_SCORE_MARGIN) break;

        int targetCost = prev.cost() - 1;
        if (targetCost < minAllowedCost) {
          // If winner floor allows tying winner's cost when curr.position() > winner.position(), check below prev.
          if (minAllowedCost < prev.cost()) {
            targetCost = minAllowedCost;
          } else {
            break;
          }
        }
        int candidateAdj = targetCost - curr.cost();
        if (candidateAdj >= 0 || -candidateAdj > maxLift) break;

        // Avoid accidentally overtaking refined.get(j - 1) unless it is also strictly weaker and crossable.
        if (j > 1) {
          ConceptRanker.Score before = refined.get(j - 1);
          if (before.tier() == 2) {
            boolean wouldPassBefore = targetCost < before.cost()
                || (targetCost == before.cost() && curr.position() < before.position());
            if (wouldPassBefore) {
              if (before.qualifier() == 0 && effective[i] >= effective[j - 1] + MIN_SCORE_MARGIN) {
                continue;
              }
              break;
            }
          }
        }
        bestAdjustment = candidateAdj;
      }

      if (bestAdjustment < 0) {
        String reason = reasonCode(matches[i]);
        decisions.put(curr.position(), new SemanticRanker.Decision(bestAdjustment, reason));
      }
    }

    return decisions.isEmpty() ? Map.of() : Collections.unmodifiableMap(decisions);
  }

  // Opaque structural reason codes: never disclose field or template strings.
  private static String reasonCode(Match m) {
    if (m.fieldScore() > 0.0 && m.templateScore() > 0.0) return "context-field+template";
    if (m.fieldScore() > 0.0) return "context-field";
    return "context-template";
  }

  static CandidateText extractCandidateText(
      String label,
      List<SemanticRanker.Evidence> entries,
      List<String> queryWords) {
    Set<String> labelTokens = extractInformativeTokens(label, queryWords);
    Set<String> parent0 = new HashSet<>();
    Set<String> parent1 = new HashSet<>();
    Set<String> defTokens = new HashSet<>();
    Set<String> seenDefiningIris = new HashSet<>();

    // Use active defining evidence only; deduplicate by IRI so imports/duplicates never inflate support.
    for (SemanticRanker.Evidence e : entries) {
      if (!isValidDefining(e)) continue;
      String iri = e.iri().trim();
      if (!seenDefiningIris.add(iri)) continue;
      if (e.definition() != null && !e.definition().isBlank()) {
        defTokens.addAll(extractInformativeTokens(e.definition(), queryWords));
      }
      List<String> ancLabels = e.ancestorLabels();
      if (ancLabels != null && !ancLabels.isEmpty()) {
        String p0 = ancLabels.get(0);
        if (p0 != null && !p0.isBlank()) {
          parent0.addAll(extractInformativeTokens(p0, queryWords));
        }
        if (ancLabels.size() > 1) {
          String p1 = ancLabels.get(1);
          if (p1 != null && !p1.isBlank()) {
            parent1.addAll(extractInformativeTokens(p1, queryWords));
          }
        }
      }
    }
    return new CandidateText(labelTokens, parent0, parent1, defTokens);
  }

  static boolean supportsTemplate(CandidateText candidate, Set<String> tokens) {
    int matches = 0;
    for (String token : tokens) {
      if (matchesAny(token, candidate.labelTokens())) return true;
      if (matchesAny(token, candidate.parent0Tokens()) || matchesAny(token, candidate.parent1Tokens())
          || matchesAny(token, candidate.defTokens())) {
        if (++matches >= 2) return true;
      }
    }
    return false;
  }

  private static double scoreAgainst(
      CandidateText text,
      Set<String> contextTokens,
      Map<String, Integer> docFreq,
      int eligibleCount) {
    return scoreAgainst(text, contextTokens, docFreq, eligibleCount, Map.of());
  }

  static double scoreAgainst(CandidateText text, Set<String> contextTokens,
                             Map<String, Integer> docFreq, int eligibleCount, Map<String, Integer> repetitions) {
    if (contextTokens.isEmpty()) return 0.0;
    double score = 0.0;
    for (String ctx : contextTokens) {
      double locWeight = 0.0;
      if (matchesAny(ctx, text.labelTokens())) {
        locWeight = 1.5;
      } else if (matchesAny(ctx, text.parent0Tokens())) {
        locWeight = 1.2;
      } else if (matchesAny(ctx, text.defTokens())) {
        locWeight = 1.0;
      } else if (matchesAny(ctx, text.parent1Tokens())) {
        locWeight = 0.6;
      }
      if (locWeight == 0.0) continue;

      int df = countMatchingDocFreq(ctx, docFreq);
      if (df <= 0) continue;
      // Ignore tokens too ubiquitous in this candidate pool to disambiguate meaningfully.
      if (eligibleCount >= 4 && df * 2 > eligibleCount) continue;
      if (eligibleCount < 4 && df >= eligibleCount) continue;

      double idf = Math.log(1.0 + (double) Math.max(eligibleCount, 4) / df);
      double weight = Math.min(1.5, 1.0 + 0.25 * (repetitions.getOrDefault(ctx, 1) - 1));
      score += locWeight * idf * weight;
    }
    return score;
  }

  private static int countMatchingDocFreq(String ctx, Map<String, Integer> docFreq) {
    int maxDf = 0;
    for (var entry : docFreq.entrySet()) {
      if (tokensMatch(ctx, entry.getKey())) {
        maxDf = Math.max(maxDf, entry.getValue());
      }
    }
    return maxDf;
  }

  static boolean matchesAny(String tok, Set<String> set) {
    for (String other : set) {
      if (tokensMatch(tok, other)) return true;
    }
    return false;
  }

  private static boolean tokensMatch(String a, String b) {
    if (a.equals(b)) return true;
    if (a.equals(b + "s") || b.equals(a + "s")) return true;
    int minLen = Math.min(a.length(), b.length());
    if (minLen >= 5 && (a.startsWith(b) || b.startsWith(a))) return true;
    int prefix = commonPrefixLen(a, b);
    return prefix >= 6 && minLen - prefix <= 1;
  }

  private static int commonPrefixLen(String a, String b) {
    int n = Math.min(a.length(), b.length());
    int i = 0;
    while (i < n && a.charAt(i) == b.charAt(i)) i++;
    return i;
  }

  private static Set<String> extractContextTokens(String text, List<String> queryWords) {
    if (text == null || text.isBlank()) return new HashSet<>();
    return extractInformativeTokens(text, queryWords);
  }

  static Set<String> extractInformativeTokens(String text, List<String> queryWords) {
    Set<String> out = new HashSet<>();
    if (text == null || text.isBlank()) return out;
    String normalized = Normalizer.normalize(text, Normalizer.Form.NFC);
    var matcher = WORD.matcher(normalized);
    while (matcher.find()) {
      String raw = matcher.group();
      if (!hasLetter(raw)) continue;
      String tok = raw.toLowerCase(Locale.ROOT);
      boolean shortAcronym = raw.length() >= 2 && raw.length() <= 3 && isAllUpperLetters(raw);
      if (!shortAcronym && tok.length() < 4) continue;
      if (BOILERPLATE.contains(tok)) continue;
      if (matchesQueryStem(tok, queryWords)) continue;
      out.add(tok);
    }
    return out;
  }

  private static boolean isAllUpperLetters(String raw) {
    return raw.codePoints().allMatch(cp -> Character.isLetter(cp) && Character.isUpperCase(cp));
  }

  private static boolean matchesQueryStem(String token, List<String> queryWords) {
    for (String qw : queryWords) {
      if (token.equals(qw) || token.equals(qw + "s") || qw.equals(token + "s")) return true;
      if (qw.length() >= 4 && token.startsWith(qw)) return true;
      if (token.length() >= 4 && qw.startsWith(token)) return true;
    }
    return false;
  }

  static List<String> words(String text) {
    return WORD.matcher(Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT))
        .results().map(m -> m.group()).toList();
  }

  private static boolean hasLetter(String text) {
    return text.codePoints().anyMatch(Character::isLetter);
  }

  static boolean isValidDefining(SemanticRanker.Evidence e) {
    return e != null && e.defining()
        && e.iri() != null && !e.iri().isBlank()
        && e.source() != null && !e.source().isBlank();
  }

  static List<SemanticRanker.Evidence> safeList(List<SemanticRanker.Evidence> list) {
    return list == null ? List.of() : list;
  }
}
