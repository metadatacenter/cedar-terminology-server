package org.metadatacenter.terms.research;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SnapshotStore;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Set;

/**
 * Strict JSON parsing, canonical serialization, unsigned UTF-8 ordering, SHA-256 helpers,
 * owner-only file permissions, and SQLite read-only URI / direct-edge helpers for research replay.
 */
final class ResearchJson {
  private ResearchJson() {}

  private static final Set<PosixFilePermission> OWNER_DIR_PERMS = EnumSet.of(
      PosixFilePermission.OWNER_READ,
      PosixFilePermission.OWNER_WRITE,
      PosixFilePermission.OWNER_EXECUTE
  );

  private static final Set<PosixFilePermission> OWNER_FILE_PERMS = EnumSet.of(
      PosixFilePermission.OWNER_READ,
      PosixFilePermission.OWNER_WRITE
  );

  /** Unsigned UTF-8 byte comparator matching SQLite BINARY collation and Python str sorting. */
  static final Comparator<String> UTF8_UNSIGNED_ORDER = (a, b) -> {
    if (a == b) return 0;
    if (a == null) return -1;
    if (b == null) return 1;
    return Arrays.compareUnsigned(
        a.getBytes(StandardCharsets.UTF_8),
        b.getBytes(StandardCharsets.UTF_8)
    );
  };

  private static final ObjectMapper STRICT_MAPPER = createMapper(false);
  private static final ObjectMapper CANONICAL_MAPPER = createMapper(true);

  private static ObjectMapper createMapper(boolean sortKeys) {
    JsonFactory factory = JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();
    JsonMapper.Builder builder = JsonMapper.builder(factory)
        .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    if (sortKeys) {
      builder.configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
      builder.configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);
    }
    return builder.build();
  }

  static ObjectMapper mapper() {
    return STRICT_MAPPER;
  }

  /**
   * Matches {@code SnapshotStore.DIRECT_EDGE} using {@link SnapshotStore#GENUS_PREDICATE},
   * parameterized by optional attached schema prefix (e.g. {@code "snap."}).
   */
  static String directEdgePredicate(String schemaPrefix, String edgeAlias) {
    return "(" + edgeAlias + ".source_pred IS NOT '" + SnapshotStore.GENUS_PREDICATE + "' OR NOT EXISTS ("
        + "SELECT 1 FROM " + schemaPrefix + "edge o "
        + "JOIN " + schemaPrefix + "closure up ON up.descendant_id = o.parent_id AND up.ancestor_id = " + edgeAlias + ".parent_id "
        + "WHERE o.child_id = " + edgeAlias + ".child_id AND o.parent_id <> " + edgeAlias + ".parent_id "
        + "AND NOT EXISTS (SELECT 1 FROM " + schemaPrefix + "closure cy "
        + "WHERE cy.ancestor_id = " + edgeAlias + ".child_id AND cy.descendant_id = o.parent_id)))";
  }

  /** Builds a SQLite URI string for read-only ATTACH DATABASE, percent-encoding special URI chars. */
  static String readOnlySqliteUri(Path filePath) {
    return filePath.toUri().toASCIIString() + "?mode=ro";
  }

  static JsonNode readTreeStrict(Path file) {
    try {
      return readTreeStrict(Files.readAllBytes(file));
    } catch (IOException e) {
      throw new ImpactLimits.OperationalFailureException("Failed to read JSON file: " + file.getFileName(), e);
    }
  }

  static JsonNode readTreeStrict(byte[] utf8Bytes) {
    String text;
    try {
      text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(utf8Bytes)).toString();
    } catch (IOException e) {
      throw new ImpactLimits.InvalidInputException("Input is not valid UTF-8", e);
    }
    return readTreeStrict(text);
  }

  static JsonNode readTreeStrict(String text) {
    try (JsonParser parser = STRICT_MAPPER.getFactory().createParser(text)) {
      JsonNode node = STRICT_MAPPER.readTree(parser);
      if (node == null) {
        throw new ImpactLimits.InvalidInputException("Empty JSON input");
      }
      if (parser.nextToken() != null) {
        throw new ImpactLimits.InvalidInputException("Trailing content after JSON value");
      }
      return node;
    } catch (ImpactLimits.ImpactException e) {
      throw e;
    } catch (IOException e) {
      String msg = e instanceof JsonProcessingException jpe ? jpe.getOriginalMessage() : e.getMessage();
      throw new ImpactLimits.InvalidInputException("Malformed JSON or duplicate key: " + msg, e);
    }
  }

  static String toCanonicalJson(Object value) {
    try {
      JsonNode tree = value instanceof JsonNode jn ? jn : CANONICAL_MAPPER.valueToTree(value);
      return CANONICAL_MAPPER.writeValueAsString(sortRecursively(tree));
    } catch (JsonProcessingException e) {
      throw new ImpactLimits.OperationalFailureException("Failed to serialize canonical JSON", e);
    }
  }

  static String toCompactJson(Object value) {
    try {
      return STRICT_MAPPER.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new ImpactLimits.OperationalFailureException("Failed to serialize JSON", e);
    }
  }

  static String toPrettyJson(Object value) {
    try {
      return STRICT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n";
    } catch (JsonProcessingException e) {
      throw new ImpactLimits.OperationalFailureException("Failed to serialize JSON", e);
    }
  }

  private static JsonNode sortRecursively(JsonNode node) {
    if (node == null || node.isValueNode() || node.isMissingNode()) {
      return node;
    }
    if (node.isArray()) {
      ArrayNode arr = CANONICAL_MAPPER.createArrayNode();
      for (JsonNode child : node) {
        arr.add(sortRecursively(child));
      }
      return arr;
    }
    if (node.isObject()) {
      ObjectNode sorted = CANONICAL_MAPPER.createObjectNode();
      var names = new ArrayList<String>();
      node.fieldNames().forEachRemaining(names::add);
      names.sort(UTF8_UNSIGNED_ORDER);
      for (String name : names) {
        sorted.set(name, sortRecursively(node.get(name)));
      }
      return sorted;
    }
    return node;
  }

  static MessageDigest newSha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  static String sha256Hex(byte[] data) {
    MessageDigest md = newSha256();
    md.update(data);
    return toHex(md.digest());
  }

  static String sha256Hex(String utf8) {
    return sha256Hex(utf8.getBytes(StandardCharsets.UTF_8));
  }

  static String sha256File(Path path) throws IOException {
    MessageDigest md = newSha256();
    byte[] buffer = new byte[65_536];
    try (InputStream in = Files.newInputStream(path)) {
      int read;
      while ((read = in.read(buffer)) != -1) {
        md.update(buffer, 0, read);
      }
    }
    return toHex(md.digest());
  }

  private static String toHex(byte[] digest) {
    char[] hex = new char[digest.length * 2];
    final char[] digits = "0123456789abcdef".toCharArray();
    for (int i = 0; i < digest.length; i++) {
      int v = digest[i] & 0xFF;
      hex[i * 2] = digits[v >>> 4];
      hex[i * 2 + 1] = digits[v & 0x0F];
    }
    return new String(hex);
  }

  static @Nullable String codeSourceSha256(Class<?> clazz) {
    ProtectionDomain domain = clazz.getProtectionDomain();
    if (domain == null) return null;
    CodeSource source = domain.getCodeSource();
    if (source == null) return null;
    URL location = source.getLocation();
    if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) return null;
    try {
      Path path = Path.of(location.toURI()).toAbsolutePath().normalize();
      if (!Files.isRegularFile(path)) return null;
      return sha256File(path);
    } catch (URISyntaxException | IllegalArgumentException | IOException e) {
      return null;
    }
  }

  static void setOwnerOnlyDir(Path dir) throws IOException {
    try {
      Files.setPosixFilePermissions(dir, OWNER_DIR_PERMS);
    } catch (UnsupportedOperationException ignored) {
      // Non-POSIX filesystem fallback
    }
  }

  static void setOwnerOnlyFile(Path file) throws IOException {
    try {
      Files.setPosixFilePermissions(file, OWNER_FILE_PERMS);
    } catch (UnsupportedOperationException ignored) {
      // Non-POSIX filesystem fallback
    }
  }
}
