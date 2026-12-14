package org.metadatacenter.terms.pinnedlab;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Exact SQLite {@code LIKE} / {@code SnapshotStore} ASCII-only case folding, NUL truncation,
 * Unicode code-point gram extraction, UTF-8 prefix bounds, and whole-word tokenization.
 *
 * <p>Critical SQLite contract: SQLite's built-in {@code LIKE} and {@code lower()} fold ONLY ASCII
 * {@code A-Z -> a-z}. Non-ASCII characters (e.g. {@code É} vs {@code é}, {@code Σ} vs {@code σ})
 * and supplementary code points ({@code 🧬}) are compared literally by code point, and strings stop
 * at embedded NUL ({@code '\0'}) inside {@code LIKE}/{@code GLOB}.
 */
public final class TextFolding {
  /** Exact separator set from {@code SnapshotStore.WORD_SEPARATORS}. */
  public static final String WORD_SEPARATORS = ",-()/;:.'[]";

  private TextFolding() {}

  /** Truncates at the first NUL character, matching SQLite LIKE's C-string behavior. */
  public static String beforeNul(String s) {
    if (s == null) return "";
    int nul = s.indexOf('\0');
    return nul < 0 ? s : s.substring(0, nul);
  }

  /** Folds only ASCII A-Z to a-z, preserving all non-ASCII and supplementary code points verbatim. */
  public static String asciiLower(String s) {
    if (s == null || s.isEmpty()) return "";
    StringBuilder out = null;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c >= 'A' && c <= 'Z') {
        if (out == null) {
          out = new StringBuilder(s.length());
          out.append(s, 0, i);
        }
        out.append((char) (c + ('a' - 'A')));
      } else if (out != null) {
        out.append(c);
      }
    }
    return out == null ? s : out.toString();
  }

  /** Reverses a string by Unicode code points (keeping UTF-16 surrogate pairs valid). */
  public static String reverseCodePoints(String s) {
    return new StringBuilder(s).reverse().toString();
  }

  /** Truncates to at most {@code maxCodePoints} Unicode code points without splitting surrogate pairs. */
  public static String truncateCodePoints(String s, int maxCodePoints) {
    if (s.isEmpty() || maxCodePoints <= 0) return "";
    int cpCount = 0;
    int offset = 0;
    while (offset < s.length() && cpCount < maxCodePoints) {
      offset += Character.charCount(s.codePointAt(offset));
      cpCount++;
    }
    return offset == s.length() ? s : s.substring(0, offset);
  }

  /** Returns the first Unicode code point of {@code s} (already ASCII-lowercased), or empty string. */
  public static String firstCodePoint(String s) {
    if (s == null || s.isEmpty()) return "";
    int cp = s.codePointAt(0);
    return new String(Character.toChars(cp));
  }

  /**
   * Computes the tight exclusive upper bound for a SQLite {@code BINARY} (UTF-8 byte order =
   * Unicode code point order) prefix range scan {@code key >= prefix AND key < upper}.
   * Returns {@code null} only if every code point in {@code prefix} is {@code U+10FFFF}.
   */
  public static String nextUtf8PrefixBound(String prefix) {
    if (prefix.isEmpty()) return null;
    int[] cps = prefix.codePoints().toArray();
    for (int i = cps.length - 1; i >= 0; i--) {
      int cp = cps[i];
      if (cp < Character.MAX_CODE_POINT) {
        int nextCp = (cp == 0xD7FF) ? 0xE000 : cp + 1;
        StringBuilder sb = new StringBuilder();
        for (int j = 0; j < i; j++) sb.appendCodePoint(cps[j]);
        sb.appendCodePoint(nextCp);
        return sb.toString();
      }
    }
    return null;
  }

  /** Adds all unique 1-codepoint and 2-codepoint substrings of {@code asciiLower(beforeNul(text))}. */
  public static void collectGrams(String text, Set<String> out1, Set<String> out2) {
    if (text == null || text.isEmpty()) return;
    String folded = asciiLower(beforeNul(text));
    if (folded.isEmpty()) return;
    int[] cps = folded.codePoints().toArray();
    for (int i = 0; i < cps.length; i++) {
      out1.add(new String(Character.toChars(cps[i])));
      if (i + 1 < cps.length) {
        out2.add(new String(cps, i, 2));
      }
    }
  }

  /**
   * Extracts distinct ASCII lowercase whole-word tokens of length 1 or 2 from {@code prefLabel}
   * using the exact boundary rule of {@code SnapshotStore.shortRank}: only space and
   * {@link #WORD_SEPARATORS} are boundaries, scanning stops at NUL, and NUL is NOT a word boundary.
   */
  public static Set<String> extractShortWholeWords(String prefLabel) {
    Set<String> out = new LinkedHashSet<>();
    if (prefLabel == null || prefLabel.isEmpty()) return out;
    boolean boundary = true;
    int len = prefLabel.length();
    for (int start = 0; start < len; start++) {
      char ch = prefLabel.charAt(start);
      if (ch == 0) break;
      if (boundary && isAsciiAlnum(ch)) {
        int end = start + 1;
        boolean hitNul = false;
        while (end < len && end - start <= 2) {
          char next = prefLabel.charAt(end);
          if (next == 0) {
            hitNul = true;
            break;
          }
          if (isAsciiAlnum(next)) end++;
          else break;
        }
        if (!hitNul && end - start <= 2 && (end == len || wordBoundary(prefLabel.charAt(end)))) {
          out.add(asciiLower(prefLabel.substring(start, end)));
        }
      }
      boundary = wordBoundary(ch);
    }
    return out;
  }

  public static boolean wordBoundary(char ch) {
    return ch == ' ' || WORD_SEPARATORS.indexOf(ch) >= 0;
  }

  private static boolean isAsciiAlnum(char ch) {
    return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9');
  }
}
