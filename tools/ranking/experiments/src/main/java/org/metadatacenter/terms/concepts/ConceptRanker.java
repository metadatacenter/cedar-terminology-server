package org.metadatacenter.terms.concepts;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Offline ordering of whole Terms groups. No ontology selection, membership or paging decisions. */
public final class ConceptRanker {
  private ConceptRanker() {}

  /** Three cumulative variants, one conservative alternative, and one refined qualifier variant. */
  public enum Variant { LEXICAL, QUALIFIERS, SUPPORT, GUARDED, REFINED }

  public record Group(String label, boolean identifier, boolean obsolete, boolean exactAlias,
                      int owners, int members) {}
  public record Score(Group group, int position, int tier, int lexical, int qualifier,
                      int support, int cost) {}

  private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");
  // Only charge for an extra noun introducing a different kind of object. Never remove a hit.
  private static final Set<String> QUALIFIERS = Set.of(
      "pathway", "pathways", "terminology", "ontology", "classification", "questionnaire",
      "measurement", "assay", "screening", "staging", "score", "scale", "panel", "model",
      "protocol", "registry", "guideline", "dataset", "database", "history");
  private static final Set<String> LEADING_NEGATIONS = Set.of("no", "without", "absent", "non");
  private static final List<String> SERVICE_TYPE = List.of("service", "type");

  private static List<String> words(String text) {
    return WORD.matcher(Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT))
        .results().map(m -> m.group()).toList();
  }

  private static boolean hasLetter(String text) {
    return text.codePoints().anyMatch(Character::isLetter);
  }

  private static boolean hasQualifier(List<String> label, List<String> needle) {
    return label.stream().anyMatch(w -> QUALIFIERS.contains(w) && !needle.contains(w));
  }

  private static boolean hasRefinedQualifier(List<String> label, List<String> needle) {
    // Method names often end in "assay". Respect a request for a category in either number.
    if (label.size() >= 2 && label.subList(label.size() - 2, label.size()).equals(SERVICE_TYPE)
        && !needle.contains("service") && !needle.contains("type")) return true;
    for (String word : label) {
      String singular = word.endsWith("s") ? word.substring(0, word.length() - 1) : word;
      if (!singular.equals("assay") && QUALIFIERS.contains(singular)
          && !needle.contains(singular) && !needle.contains(singular + "s")) return true;
    }
    return false;
  }

  private static boolean isNegated(List<String> label, List<String> needle) {
    if (label.isEmpty()) return false;
    String first = label.get(0);
    if (LEADING_NEGATIONS.contains(first) && !needle.contains(first)) return true;
    if (label.size() > 1 && first.equals("absence") && label.get(1).equals("of")
        && !needle.contains(first)) return true;
    return "negative".equals(label.get(label.size() - 1)) && !needle.contains("negative");
  }

  // Corroboration can separate competing senses of a common word. Only promote a
  // short, literal alias across a contiguous run of weak aliases or penalized labels.
  private static int broadSupport(List<Score> earlier, Group group, List<String> label,
                                  List<String> needle, int at) {
    if (!group.exactAlias() || group.owners() < 3 || label.isEmpty()) return 0;
    boolean plural = label.size() == 1 && label.get(0).equals(needle.get(0) + "s");
    // A strongly supported suffix may still be a much narrower subtype.
    if (!plural && !(label.size() == 2 && at == 0)) return 0;
    int adjustment = 0;
    for (int i = earlier.size() - 1; i >= Math.max(0, earlier.size() - 6); i--) {
      Score prev = earlier.get(i);
      if (prev.tier() != 2) break;
      if (prev.qualifier() == 0 && prev.group().owners() >= 2) {
        // Preserve the order among corroborated labels, but let a simple plural
        // precede a compound. Never leapfrog a well-supported plain synonym.
        List<String> tokens = words(prev.group().label());
        if (!plural || tokens.size() != 2 || !tokens.contains(needle.get(0))) break;
      }
      adjustment = -4 * (earlier.size() - i) - (plural ? 2 : 1);
    }
    return adjustment;
  }

  /**
   * One cost unit is a quarter of an original position. The bounded adjustments keep weak
   * lexical clues from lifting arbitrary tail hits. Original position resolves every tie.
   */
  public static List<Score> rank(String query, List<Group> groups, Variant variant) {
    if (query.isBlank()) throw new IllegalArgumentException("Blank query");
    var needle = words(query);
    boolean refined = variant == Variant.REFINED;
    boolean queryHasLetter = refined && hasLetter(query);
    boolean hasExact = refined && groups.stream().anyMatch(g ->
        !g.obsolete() && g.label().equalsIgnoreCase(query));
    boolean broad = hasExact && needle.size() == 1 && query.length() >= 4
        && !groups.isEmpty() && groups.get(0).label().equalsIgnoreCase(query)
        && !groups.get(0).obsolete() && groups.get(0).owners() >= 5;
    List<Score> result = new ArrayList<>();
    int position = 0;
    for (Group g : groups) {
      position++;
      int tier = g.identifier() ? 0 : g.obsolete() ? 3 : g.label().equalsIgnoreCase(query) ? 1 : 2;
      int lexical = 0, qualifier = 0, support = 0;
      if (tier == 2 && !needle.isEmpty()) {
        var label = words(g.label());
        int at = java.util.Collections.indexOfSubList(label, needle);
        if (variant == Variant.GUARDED) {
          // Only cross an immediately preceding run of unrequested categories. A suffix
          // alone cannot elevate a related term over an alias such as Metre for meter.
          if (at > 0 && at + needle.size() == label.size() && g.exactAlias() && g.owners() >= 2
              && !hasQualifier(label, needle)) {
            for (int j = result.size() - 1; j >= Math.max(0, result.size() - 5); j--) {
              Score previous = result.get(j);
              if (previous.tier() != 2 || !hasQualifier(words(previous.group().label()), needle)) break;
              qualifier = -4 * (position - previous.position()) - 1;
            }
          }
        } else if (refined) {
          // Do not reward a subtype merely for ending in the query. Retain
          // punctuation variants only when the exact label is unavailable.
          if (!hasExact && label.equals(needle) &&
              (needle.size() > 1 || g.label().equalsIgnoreCase("'" + query + "'"))) {
            lexical = -5;
          }
          if (queryHasLetter && !hasLetter(g.label()) && g.label().codePoints().anyMatch(Character::isDigit)) {
            qualifier = 28;
          } else if (at >= 0 && (isNegated(label, needle)
              || ((hasExact || g.exactAlias()) && hasRefinedQualifier(label, needle)))) {
            // Unanchored matches can be partial input. A different category
            // alone is too weak a reason to displace them in that case.
            qualifier = 20;
          } else if (broad && !label.isEmpty() && label.get(0).equals("has") && !needle.contains("has")
              && g.owners() == 0) {
            qualifier = 20;
          } else if (broad && lexical == 0 && position <= 10) {
            support = broadSupport(result, g, label, needle, at);
          }
        } else if (at >= 0) {
          int extra = label.size() - needle.size();
          // Retain punctuation distinctions for exact identity. Word boundaries are soft evidence.
          lexical = Math.min(6, extra) - (at + needle.size() == label.size() ? 5 : 0);
          if (g.exactAlias()) lexical -= 4;
          if (variant != Variant.LEXICAL && hasQualifier(label, needle)) qualifier = 20;
          if (variant == Variant.SUPPORT) support = -Math.min(4, Math.max(0, g.owners() - 1));
        }
      }
      result.add(new Score(g, position, tier, lexical, qualifier, support,
          4 * position + lexical + qualifier + support));
    }
    result.sort(Comparator.comparingInt(Score::tier).thenComparingInt(Score::cost)
        .thenComparingInt(Score::position));
    return List.copyOf(result);
  }
}
