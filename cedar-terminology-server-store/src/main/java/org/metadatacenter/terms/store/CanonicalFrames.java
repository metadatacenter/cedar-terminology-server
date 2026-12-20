package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;

/**
 * The length-prefixed field encoding CEDAR digests use where a value may hold any character.
 *
 * <p>Each field is a four-byte big-endian length followed by the field's UTF-8 bytes. A null field is the length
 * {@code -1} with no bytes, so null, the empty string and every other string are distinct, and no value can imitate
 * a field boundary. A digest names its format with a first field such as {@code CEDAR-notation-map-v1}, so a later
 * format is a different stream rather than a reinterpretation of this one.
 */
public final class CanonicalFrames {

  private static final byte[] NULL_FIELD = ByteBuffer.allocate(4).putInt(-1).array();

  /**
   * Unicode scalar / code-point order (identical to unsigned UTF-8 byte order and SQLite {@code BINARY} collation),
   * avoiding Java's UTF-16 code-unit inversion between BMP {@code U+E000..U+FFFF} and astral {@code U+10000..U+10FFFF}.
   */
  public static final Comparator<String> CODE_POINT_ORDER = (left, right) -> {
    if (left == right) return 0;
    if (left == null) return -1;
    if (right == null) return 1;
    int i = 0, j = 0;
    int n1 = left.length(), n2 = right.length();
    while (i < n1 && j < n2) {
      int cp1 = left.codePointAt(i);
      int cp2 = right.codePointAt(j);
      if (cp1 != cp2) {
        return Integer.compare(cp1, cp2);
      }
      i += Character.charCount(cp1);
      j += Character.charCount(cp2);
    }
    return Integer.compare(n1 - i, n2 - j);
  };

  private CanonicalFrames() { }

  /** A fresh SHA-256 digest. */
  public static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e); // guaranteed present on every JVM
    }
  }

  /** Writes one field. */
  public static void field(MessageDigest md, @Nullable String value) {
    if (value == null) {
      md.update(NULL_FIELD);
      return;
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    md.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
    md.update(bytes);
  }

  /** The digest in lower-case hexadecimal. */
  public static String hex(byte[] digest) {
    StringBuilder hex = new StringBuilder(digest.length * 2);
    for (byte b : digest) {
      hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
    }
    return hex.toString();
  }
}
