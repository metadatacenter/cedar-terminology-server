package org.metadatacenter.terms.concepts;

import java.text.Normalizer;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Conservative offline semantic adjustments layered on top of ConceptRanker.Variant.REFINED.
 *
 * Uses only direct, inspectable ontology evidence (defining IRI identity, parent or grandparent IRI,
 * and corroborated definition overlap) anchored on the exact active query
 * group. Abstains on weak, missing, import-only, or ambiguous evidence; never alters protected
 * tiers (0, 1, 3), qualifier-penalized hits, or the top-1 winner.
 */
public final class SemanticRanker {
  private SemanticRanker() {}

  public record Evidence(String source, String iri, boolean defining,
                         List<String> ancestors, List<String> ancestorLabels,
                         String definition) {}

  public record Decision(int adjustment, String reason) {}

  private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");
  private static final int MAX_CANDIDATE_INDEX = 15;
  private static final int MAX_CROSS_STEPS = 6;
  private static final int MAX_PROMOTION = 28;
  private static final int MIN_TOKEN_LENGTH = 5;
  private static final int MIN_TOKEN_OVERLAP = 2;

  private record Profile(int strength, String reason, boolean weakContext, int definingSources) {}

  public static Map<Integer, Decision> decide(
      String query,
      List<ConceptRanker.Score> refined,
      Map<Integer, List<Evidence>> evidence) {
    return decide(query, refined, evidence, false);
  }

  // Diagnostic challenger: allow replicated paths alone to anchor a move.
  static Map<Integer, Decision> decide(String query, List<ConceptRanker.Score> refined,
                                      Map<Integer, List<Evidence>> evidence, boolean pathsOnly) {
    if (query == null || query.isBlank()) {
      throw new IllegalArgumentException("Blank query");
    }
    if (refined == null || refined.size() < 2 || evidence == null || evidence.isEmpty()) {
      return Map.of();
    }

    ConceptRanker.Score anchor = refined.get(0);
    if (anchor.tier() != 1) {
      return Map.of();
    }

    List<String> queryWords = words(query);
    if (queryWords.isEmpty()) return Map.of();
    List<Evidence> anchors = defining(evidence.get(anchor.position()));
    if (anchors.isEmpty()) return Map.of();
    Set<String> anchorIris = new HashSet<>();
    Set<String> anchorSources = new HashSet<>();
    for (var e : anchors) {
      anchorIris.add(e.iri());
      anchorSources.add(e.source());
    }

    // Compare individual definitions, never all words pooled across possible senses.
    var contexts = anchors.stream().map(e -> context(e, queryWords))
        .filter(t -> !t.isEmpty()).distinct().toList();
    boolean corroborated = anchorSources.size() >= 2 && anchorIris.size() >= 2;
    int limit = Math.min(refined.size(), MAX_CANDIDATE_INDEX + 1);
    Profile[] profiles = new Profile[limit];
    for (int i = 0; i < limit; i++) {
      var s = refined.get(i);
      profiles[i] = profile(s, evidence.get(s.position()), anchorIris, contexts, queryWords, corroborated, pathsOnly);
    }

    Map<Integer, Decision> decisions = new LinkedHashMap<>();
    for (int i = 1; i < limit; i++) {
      ConceptRanker.Score curr = refined.get(i);
      Profile cp = profiles[i];
      if (curr.tier() != 2 || curr.qualifier() > 0 || cp.strength() <= 0) {
        continue;
      }

      int bestAdjustment = 0;
      for (int j = i - 1; j >= Math.max(0, i - MAX_CROSS_STEPS); j--) {
        ConceptRanker.Score prev = refined.get(j);
        Profile pp = profiles[j];
        // Never cross protected tiers, qualifier-penalized items, or corroborated/unknown items.
        if (prev.tier() != 2 || prev.qualifier() > 0) break;
        if (!crossable(prev, pp, queryWords, curr, cp)) break;

        int targetCost = prev.cost() - 1;
        int candidateAdj = targetCost - curr.cost();
        if (candidateAdj >= 0 || -candidateAdj > MAX_PROMOTION) break;

        // Ensure landing at targetCost does not inadvertently leapfrog refined.get(j - 1).
        if (j > 0) {
          ConceptRanker.Score before = refined.get(j - 1);
          if (before.tier() == 2) {
            boolean wouldPassBefore = targetCost < before.cost()
                || (targetCost == before.cost() && curr.position() < before.position());
            if (wouldPassBefore) {
              // Only continue scanning if `before` itself is also weak and crossable.
              if (before.qualifier() == 0 && crossable(before, profiles[j - 1], queryWords, curr, cp)) {
                continue;
              }
              break;
            }
          }
        }
        bestAdjustment = candidateAdj;
      }

      if (bestAdjustment < 0) {
        decisions.put(curr.position(), new Decision(bestAdjustment, cp.reason()));
      }
    }

    return decisions.isEmpty() ? Map.of() : Collections.unmodifiableMap(decisions);
  }

  private static boolean crossable(ConceptRanker.Score score, Profile profile, List<String> query,
                                   ConceptRanker.Score moving, Profile candidate) {
    if (!profile.weakContext() || profile.strength() != 0 || profile.definingSources() > 1
        || score.group().owners() > 1) return false;
    if (candidate.strength() == 3) return true;
    if (score.group().exactAlias() && !moving.group().exactAlias()
        && (candidate.strength() < 2 || moving.group().owners() < 2)) return false;
    var label = words(score.group().label());
    // Keep an unspecified form, spelling variant or reordered query ahead of a subtype.
    if (label.contains("nos") || label.containsAll(query) && label.size() <= query.size() + 1) return false;
    if (label.size() == query.size() && label.get(label.size()-1).equals(query.get(query.size()-1) + "s")
        && label.subList(0, label.size()-1).equals(query.subList(0, query.size()-1))) return false;
    return true;
  }

  private static List<Evidence> defining(List<Evidence> entries) {
    if (entries == null) return List.of();
    return entries.stream().filter(SemanticRanker::isValid).filter(Evidence::defining).toList();
  }

  private static Set<String> context(Evidence e, List<String> query) {
    Set<String> result = new HashSet<>();
    if (e.definition() != null) addInformativeTokens(result, e.definition(), query);
    return result;
  }

  private static Profile profile(ConceptRanker.Score score, List<Evidence> entries,
      Set<String> anchorIris, List<Set<String>> contexts, List<String> query, boolean corroborated, boolean pathsOnly) {
    if (score.tier() != 2 || entries == null || entries.isEmpty()) return new Profile(0, "", false, 0);
    Set<String> sources = new HashSet<>(), iris = new HashSet<>();
    Set<String> linkedSources = new HashSet<>(), linkedIris = new HashSet<>();
    int linkedOverlap = 0, shared = 0;
    int bestDefinition = 0;
    for (var e : defining(entries)) {
      if (anchorIris.contains(e.iri())) return new Profile(3, "same-iri", true, 1);
      sources.add(e.source());
      iris.add(e.iri());
      var path = e.ancestors();
      boolean linked = path != null && path.stream().limit(2).anyMatch(anchorIris::contains);
      if (linked) {
        linkedSources.add(e.source());
        linkedIris.add(e.iri());
      }
      var text = context(e, query);
      if (text.size() < MIN_TOKEN_OVERLAP) continue;
      for (var other : contexts) {
        int overlap = 0;
        for (var word : text) if (other.contains(word)) overlap++;
        shared = Math.max(shared, overlap);
        // Avoid incidental overlap between long descriptions.
        if (4 * overlap < Math.min(text.size(), other.size())) continue;
        // Never use the definition of one member as corroboration for another member's path.
        if (linked) linkedOverlap = Math.max(linkedOverlap, overlap);
        bestDefinition = Math.max(bestDefinition, overlap);
      }
    }
    int owners = Math.min(sources.size(), iris.size());
    int links = Math.min(linkedSources.size(), linkedIris.size());
    if (corroborated && pathsOnly && links >= 2) {
      return new Profile(2, "multiple-paths", true, owners);
    }
    if (corroborated && linkedOverlap >= 3) {
      return new Profile(2, "path+definition(" + linkedOverlap + ")", true, owners);
    }
    if (corroborated && links >= 2 && linkedOverlap >= 2 && score.group().exactAlias()) {
      return new Profile(2, "multiple-paths+definition", true, owners);
    }
    if (corroborated && owners >= 2 && bestDefinition >= 4 && score.group().exactAlias()) {
      return new Profile(1, "definition(" + bestDefinition + ")", true, owners);
    }
    // A plausible alternative is a barrier even if it cannot earn a promotion.
    return new Profile(0, "", shared < 2 && links == 0, owners);
  }

  private static void addInformativeTokens(Set<String> out, String text, List<String> queryWords) {
    for (String tok : words(text)) {
      if (tok.length() < MIN_TOKEN_LENGTH) continue;
      if (!hasLetter(tok)) continue;
      if (matchesQueryStem(tok, queryWords)) continue;
      out.add(tok);
    }
  }

  private static boolean matchesQueryStem(String token, List<String> queryWords) {
    for (String qw : queryWords) {
      if (token.equals(qw) || token.equals(qw + "s") || qw.equals(token + "s")) {
        return true;
      }
      // Exclude direct morphological derivatives of a query word (e.g., cell -> cellular).
      if (qw.length() >= 4 && token.startsWith(qw)) {
        return true;
      }
    }
    return false;
  }

  private static List<String> words(String text) {
    return WORD.matcher(Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT))
        .results().map(m -> m.group()).toList();
  }

  private static boolean hasLetter(String text) {
    return text.codePoints().anyMatch(Character::isLetter);
  }

  private static boolean isValid(Evidence e) {
    return e != null && e.iri() != null && !e.iri().isBlank()
        && e.source() != null && !e.source().isBlank();
  }

}
