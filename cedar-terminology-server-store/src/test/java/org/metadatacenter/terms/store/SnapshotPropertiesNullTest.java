package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The properties section of the content hash frames each string as its four-byte length and its bytes, as every
 * published identity has, and a null as the length -1, so a null label or language no longer throws and differs from
 * the empty string.
 */
class SnapshotPropertiesNullTest {

  /** The frame every published identity wrote for a string, computed independently of the store. */
  private static void frame(MessageDigest md, String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    md.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
    md.update(bytes);
  }

  private static byte[] digest(List<SnapshotProperties.Property> properties) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    SnapshotProperties.updateHash(md, properties);
    return md.digest();
  }

  @Test
  void aPropertyWithEveryValueHashesToTheBytesEveryPublishedIdentityUsed() throws Exception {
    var property = new SnapshotProperties.Property("http://x/p", "annotation", "Label \u00e9\t", false,
        List.of(new SnapshotProperties.Literal("rdfs:comment", "en", "A comment")), List.of("http://x/q"));
    MessageDigest expected = MessageDigest.getInstance("SHA-256");
    for (String value : List.of("CEDAR-ontology-properties-v1", "property", "http://x/p", "annotation",
        "Label \u00e9\t", "false", "literal", "rdfs:comment", "en", "A comment", "parent", "http://x/q")) {
      frame(expected, value);
    }
    assertArrayEquals(expected.digest(), digest(List.of(property)));
  }

  @Test
  void aNullLabelOrLanguageIsFramedAsNullAndDiffersFromAnEmptyOne() throws Exception {
    var nullLabel = new SnapshotProperties.Property("http://x/p", "annotation", null, false,
        List.of(new SnapshotProperties.Literal("rdfs:comment", null, "A comment")), List.of());
    var emptyLabel = new SnapshotProperties.Property("http://x/p", "annotation", "", false,
        List.of(new SnapshotProperties.Literal("rdfs:comment", "", "A comment")), List.of());
    byte[] withNulls = digest(List.of(nullLabel));
    assertFalse(java.util.Arrays.equals(withNulls, digest(List.of(emptyLabel))));

    MessageDigest expected = MessageDigest.getInstance("SHA-256");
    for (String value : List.of("CEDAR-ontology-properties-v1", "property", "http://x/p", "annotation")) {
      frame(expected, value);
    }
    expected.update(ByteBuffer.allocate(4).putInt(-1).array());
    frame(expected, "false");
    frame(expected, "literal");
    frame(expected, "rdfs:comment");
    expected.update(ByteBuffer.allocate(4).putInt(-1).array());
    frame(expected, "A comment");
    assertArrayEquals(expected.digest(), withNulls);
  }
}
