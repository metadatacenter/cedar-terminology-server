package org.metadatacenter.terms.ingest;

import java.util.Comparator;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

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
 * Of two equally ranked literals, the one the source states first is chosen ({@link SourceOrder}).
 * OWLAPI hands an extractor a source's labels in no fixed order, so keeping whichever arrived first
 * could give the same release two labels, and so two version ids, on two extractions. The source
 * order is fixed by the bytes, so one release always gives one label. Where the position of either literal is unknown, or both share one, the name that comes first in Unicode
 * code-point order is chosen.
 *
 * The chosen label enters a snapshot's content hash, so a change to this rule can give a release a
 * new version id at its next ingest.
 */
final class LabelChoice {

  /**
   * The revision of this rule, recorded with every extraction ({@link ExtractionProvenance}). A change to the rule
   * that can choose a different label for the same document takes a new revision.
   */
  // Revision 2 treats Manchester Syntax positions as unknown (see SourceOrder).
  static final String REVISION = "2";

  static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
  static final String SKOS_PREF_LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel";

  /**
   * The order that decides between equally ranked names at one position in the source: Unicode
   * code-point order, the smaller winning. {@link String#compareTo} compares UTF-16 code units
   * instead, which places a character outside the Basic Multilingual Plane before one from U+E000 to
   * U+FFFF.
   */
  static final Comparator<String> NAME_ORDER = LabelChoice::compareCodePoints;

  private LabelChoice() {
  }

  /**
   * The best label among literals offered one at a time, by {@link #rank} and then by
   * {@link #precedes}, so the label chosen does not depend on the order they are offered in.
   */
  static final class Best {
    private int rank = -1;
    private long position = SourceOrder.UNKNOWN;
    private @Nullable String name;

    /**
     * @param position the literal's position in the source ({@link SourceOrder#position}), or
     *     {@link SourceOrder#UNKNOWN}
     */
    void offer(String predicate, String lang, String literal, long position) {
      int offered = rank(predicate, lang, literal);
      if (offered < 0) {
        return;
      }
      String offeredName = Names.nameOf(literal);
      String held = name;
      if (offeredName == null) {
        return; // rank has already refused a literal that offers no name
      }
      if (offered > rank || offered == rank && held != null && precedes(position, offeredName, this.position, held)) {
        rank = offered;
        this.position = position;
        name = offeredName;
      }
    }

    /** The chosen label, or {@code null} when no literal offered one. */
    @Nullable String name() {
      return name;
    }
  }

  /**
   * Whether the first of two equally ranked names is chosen over the second: it comes earlier in the
   * source, or, at one position, it comes first in {@link #NAME_ORDER}. An unknown position comes
   * after every known one.
   */
  static boolean precedes(long position, String name, long otherPosition, String otherName) {
    return position != otherPosition ? position < otherPosition : NAME_ORDER.compare(name, otherName) < 0;
  }

  /**
   * How good a label a literal offers, higher being better, or {@code -1} when it offers none.
   *
   * Two literals of equal rank are equally good by this rule, and {@link #precedes} decides between
   * them.
   *
   * @param predicate the IRI of the annotation property asserting the literal
   * @param lang the literal's language tag, empty or {@code null} when it has none
   * @param literal the literal's text
   */
  static int rank(String predicate, @Nullable String lang, @Nullable String literal) {
    int property = RDFS_LABEL.equals(predicate) ? 1 : SKOS_PREF_LABEL.equals(predicate) ? 0 : -1;
    if (property < 0 || literal == null || Names.nameOf(literal) == null) {
      return -1;
    }
    return property * 6 + langRank(lang) * 2 + (Names.hasBreak(literal) ? 0 : 1);
  }

  private static int compareCodePoints(String a, String b) {
    int i = 0;
    while (i < a.length() && i < b.length()) {
      int ca = a.codePointAt(i);
      int cb = b.codePointAt(i);
      if (ca != cb) {
        return Integer.compare(ca, cb);
      }
      i += Character.charCount(ca);
    }
    return Integer.compare(a.length() - i, b.length() - i);
  }

  /** English, including a regional English such as {@code en-GB}, then untagged, then any other. */
  private static int langRank(@Nullable String lang) {
    if (lang == null || lang.isEmpty()) {
      return 1;
    }
    String lower = lang.toLowerCase(Locale.ROOT);
    return lower.equals("en") || lower.startsWith("en-") ? 2 : 0;
  }
}
