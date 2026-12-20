package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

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
