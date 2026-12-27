package org.metadatacenter.terms.store;

import java.util.Comparator;
import java.util.List;

/**
 * The order of the properties a search finds: the best match of the label first, then the shortest
 * label, then alphabetically.
 *
 * <p>Alphabetical order alone put "name" 200 places down its own search, below every "alternate name"
 * and "common name". The rank is stated twice, as SQL for the two property tables and as a comparator
 * for a search that merges several releases. Both fold case as SQLite's {@code lower} does, which is
 * ASCII only, so a merged page holds the properties the pages it was merged from put first.
 */
public final class PropertyRank {

  /** A label as it is ranked: underscores and hyphens separate words, as spaces do. */
  private static final String LABEL = "trim(replace(replace(lower(p.label),'_',' '),'-',' '))";

  /** The ordering expressions for a property table aliased {@code p}, bound by {@link #bindings}. */
  static final String SQL =
      "CASE WHEN p.iri=? OR " + LABEL + "=? THEN 0"
          + " WHEN instr(" + LABEL + "||' ',?)=1 THEN 1"
          + " WHEN instr(' '||" + LABEL + "||' ',?)>0 THEN 2"
          + " WHEN instr(" + LABEL + ",?)=1 THEN 3"
          + " WHEN instr(" + LABEL + ",?)>0 THEN 4"
          + " ELSE 5 END,length(p.label),lower(p.label)";

  private PropertyRank() {}

  static List<String> bindings(String query) {
    String text = folded(query);
    return List.of(query.trim(), text, text + " ", " " + text + " ", text, text);
  }

  /** The order of {@link #SQL} over properties already read. */
  public static Comparator<SnapshotProperties.Summary> comparator(String query) {
    return Comparator.comparingInt((SnapshotProperties.Summary p) -> rank(p, query))
        .thenComparingInt(p -> p.label().codePointCount(0, p.label().length()))
        .thenComparing(p -> lower(p.label()));
  }

  private static int rank(SnapshotProperties.Summary property, String query) {
    String text = folded(query);
    String label = folded(property.label());
    if (property.iri().equals(query.trim()) || label.equals(text)) return 0;
    if (label.startsWith(text + " ")) return 1;
    if ((" " + label + " ").contains(" " + text + " ")) return 2;
    if (label.startsWith(text)) return 3;
    return label.contains(text) ? 4 : 5;
  }

  private static String folded(String text) {
    return lower(text).replace('_', ' ').replace('-', ' ').strip();
  }

  private static String lower(String text) {
    StringBuilder out = new StringBuilder(text);
    for (int i = 0; i < out.length(); i++) {
      char c = out.charAt(i);
      if (c >= 'A' && c <= 'Z') out.setCharAt(i, (char) (c + 32));
    }
    return out.toString();
  }
}
