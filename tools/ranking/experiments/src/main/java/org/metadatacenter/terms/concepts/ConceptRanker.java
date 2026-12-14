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

  /** Three cumulative variants and one conservative alternative. */
  public enum Variant { LEXICAL, QUALIFIERS, SUPPORT, GUARDED }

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

  private static List<String> words(String text) {
    return WORD.matcher(Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT))
        .results().map(m -> m.group()).toList();
  }

  private static boolean hasQualifier(List<String> label, List<String> needle) {
    return label.stream().anyMatch(w -> QUALIFIERS.contains(w) && !needle.contains(w));
  }

  /**
   * One cost unit is a quarter of an original position. The bounded adjustments keep weak
   * lexical clues from lifting arbitrary tail hits. Original position resolves every tie.
   */
  public static List<Score> rank(String query, List<Group> groups, Variant variant) {
    if (query.isBlank()) throw new IllegalArgumentException("Blank query");
    var needle = words(query);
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
