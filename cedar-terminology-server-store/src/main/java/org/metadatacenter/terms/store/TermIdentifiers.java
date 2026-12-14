package org.metadatacenter.terms.store;

import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** Literal lookup keys. An acronym is a search scope, never evidence that it owns an IRI. */
public final class TermIdentifiers {
  private static final Pattern SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9+.\\-]*:\\S+");
  private static final Pattern OBO = Pattern.compile("([A-Za-z][A-Za-z0-9]*)[:_]([0-9]+)");

  private TermIdentifiers() {}

  /**
   * Preserve case, escaping and leading zeroes. Numeric OBO spellings have one conventional
   * expansion. Also keep the literal in case a source actually stores it. No suffix scan,
   * URL decoding, namespace guessing or substitution of an ontology for its imports.
   */
  public static List<String> exactIris(@Nullable String query) {
    if (query == null || (query.indexOf(':') < 0 && query.indexOf('_') < 0)) return List.of();
    var compact = OBO.matcher(query);
    if (compact.matches()) {
      return List.of(query, "http://purl.obolibrary.org/obo/" + compact.group(1) + "_" + compact.group(2));
    }
    return SCHEME.matcher(query).matches() ? List.of(query) : List.of();
  }
}
