package org.metadatacenter.terms.ingest;

import java.util.Locale;

/**
 * The rule that chooses the one label a concept or a property is served under.
 *
 * Only {@code rdfs:label} and {@code skos:prefLabel} offer a label, and {@code rdfs:label} wins over
 * {@code skos:prefLabel} whatever their languages. Among literals of the same property, English is
 * best, then an untagged literal, then any other language, because BioPortal serves the English
 * label and diverging on which language names a term is the larger error. Among literals of equally
 * good language, one holding no line break is preferred: it is a name as asserted, where the other
 * has to be reduced to its first line to become one. The label served is the chosen literal's name
 * as {@link Names#nameOf} reduces it, and a literal that offers no name is never chosen.
 *
 * The chosen label enters a snapshot's content hash, so a change to this rule can give a release a
 * new version id at its next ingest.
 */
final class LabelChoice {

  static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
  static final String SKOS_PREF_LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel";

  private LabelChoice() {
  }

  /**
   * How good a label a literal offers, higher being better, or {@code -1} when it offers none.
   *
   * Two literals of equal rank are equally good by this rule. A caller that has to choose between
   * them decides how.
   *
   * @param predicate the IRI of the annotation property asserting the literal
   * @param lang the literal's language tag, empty or {@code null} when it has none
   * @param literal the literal's text
   */
  static int rank(String predicate, String lang, String literal) {
    int property = RDFS_LABEL.equals(predicate) ? 1 : SKOS_PREF_LABEL.equals(predicate) ? 0 : -1;
    if (property < 0 || Names.nameOf(literal) == null) {
      return -1;
    }
    return property * 6 + langRank(lang) * 2 + (Names.hasBreak(literal) ? 0 : 1);
  }

  /** English, including a regional English such as {@code en-GB}, then untagged, then any other. */
  private static int langRank(String lang) {
    if (lang == null || lang.isEmpty()) {
      return 1;
    }
    String lower = lang.toLowerCase(Locale.ROOT);
    return lower.equals("en") || lower.startsWith("en-") ? 2 : 0;
  }
}
