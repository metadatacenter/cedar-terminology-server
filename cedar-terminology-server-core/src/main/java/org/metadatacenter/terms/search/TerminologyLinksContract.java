package org.metadatacenter.terms.search;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The closed API contract, also used to generate the browser types. Not an artifact schema. The schema
 * validator reads Jackson 3 trees, so a value is handed to it as text.
 */
public final class TerminologyLinksContract {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final ObjectMapper STRICT_JSON = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  private static final tools.jackson.databind.ObjectMapper JACKSON_3 = new tools.jackson.databind.ObjectMapper();
  private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7);
  private static final JsonNode DOCUMENT = load();
  private static final Map<String, Schema> SCHEMAS = new ConcurrentHashMap<>();
  private static final Set<String> IRI_FIELDS = Set.of("sourceIri", "termIri", "termBaseIri");
  private static final Set<String> TOKEN_FIELDS = Set.of("type", "sourceSystem", "sourceAcronym");
  private static final Set<String> VERSION_TOKEN_FIELDS = Set.of("id", "effectiveDate", "declaredVersion");

  private TerminologyLinksContract() {}

  /** Envelope-level refusal for {@code POST /resources/describe}, carrying the HTTP status (400 or 413). */
  public static final class InvalidBatchRequestException extends IllegalArgumentException {
    private final int statusCode;

    public InvalidBatchRequestException(int statusCode, String message) {
      super(message);
      this.statusCode = statusCode;
    }

    public int statusCode() {
      return statusCode;
    }
  }

  private static JsonNode load() {
    try (var in = TerminologyLinksContract.class.getResourceAsStream("/contracts/terminology-links.schema.json")) {
      if (in == null) throw new IllegalStateException("Missing terminology links contract");
      return JSON.readTree(in);
    } catch (IOException e) { throw new ExceptionInInitializerError(e); }
  }

  /** What makes {@code value} not conform to the contract's definition {@code name}; empty when it conforms. */
  public static List<Error> violations(String name, JsonNode value) {
    Schema schema = SCHEMAS.computeIfAbsent(name, key -> {
      ObjectNode document = DOCUMENT.deepCopy();
      document.put("$ref", "#/$defs/" + key);
      return REGISTRY.getSchema(JACKSON_3.readTree(document.toString()));
    });
    return schema.validate(JACKSON_3.readTree(value.toString()));
  }

  public static ResourceDescription.Reference readReference(@Nullable JsonNode input) {
    if (input == null) {
      throw new IllegalArgumentException("Expected a CEDAR constraint reference with only type, source, term and version fields");
    }
    checkReferenceLengthBounds(input);
    if (!violations("ConstraintReference", input).isEmpty())
      throw new IllegalArgumentException("Expected a CEDAR constraint reference with only type, source, term and version fields");
    if (input.path("version").isObject() && input.path("version").path("id").asText().isBlank())
      throw new IllegalArgumentException("A version id must not be blank");
    ObjectNode reference = input.deepCopy();
    if (reference.path("version").isTextual()) reference.remove("version"); // the schema permits only "latest"
    try { return JSON.treeToValue(reference, ResourceDescription.Reference.class); }
    catch (IOException e) { throw new IllegalArgumentException("Invalid constraint reference", e); }
  }

  /**
   * Parses and validates a raw JSON batch request for {@code POST /resources/describe}. Enforces byte
   * size, duplicate JSON property rejection, closed envelope fields, item count bounds, and unique
   * unambiguous correlation keys. Individual malformed references become per-item errors so one bad
   * reference never discards the other results.
   */
  public static List<BatchResourceDescription.ParsedItem> readBatchRequest(byte @Nullable [] rawBody) {
    return readBatchRequest(rawBody, BatchResourceDescription.MAX_REQUEST_BYTES, false);
  }

  /**
   * As {@link #readBatchRequest(byte[])}, except that a revalidation request, sent with the negotiated
   * {@value ResourceRevisions#MEDIA_TYPE} content type, may give each item an {@code ifNoneMatch}
   * validator. The plain request keeps its closed shape.
   */
  public static List<BatchResourceDescription.ParsedItem> readBatchRequest(byte @Nullable [] rawBody, boolean revalidation) {
    return readBatchRequest(rawBody, BatchResourceDescription.MAX_REQUEST_BYTES, revalidation);
  }

  static List<BatchResourceDescription.ParsedItem> readBatchRequest(byte @Nullable [] rawBody, int maxRequestBytes) {
    return readBatchRequest(rawBody, maxRequestBytes, false);
  }

  static List<BatchResourceDescription.ParsedItem> readBatchRequest(byte @Nullable [] rawBody, int maxRequestBytes,
                                                                  boolean revalidation) {
    if (rawBody == null || rawBody.length == 0) {
      throw new InvalidBatchRequestException(400, "A JSON batch request body with an items array is required");
    }
    if (rawBody.length > maxRequestBytes) {
      throw new InvalidBatchRequestException(413,
          "Batch request exceeds the maximum allowed size of " + maxRequestBytes + " bytes");
    }
    final JsonNode root;
    try {
      root = STRICT_JSON.readTree(rawBody);
    } catch (IOException e) {
      throw new InvalidBatchRequestException(400, "Malformed JSON batch request or duplicate object property");
    }
    return readBatchRequest(root, revalidation);
  }

  public static List<BatchResourceDescription.ParsedItem> readBatchRequest(@Nullable JsonNode root) {
    return readBatchRequest(root, false);
  }

  public static List<BatchResourceDescription.ParsedItem> readBatchRequest(@Nullable JsonNode root, boolean revalidation) {
    if (root == null || !root.isObject()) {
      throw new InvalidBatchRequestException(400, "Expected a JSON object containing only an items array");
    }
    if (root.size() != 1 || !root.has("items")) {
      throw new InvalidBatchRequestException(400, "Expected a JSON object containing only an items array");
    }
    JsonNode itemsNode = root.get("items");
    if (itemsNode == null || !itemsNode.isArray()) {
      throw new InvalidBatchRequestException(400, "items must be a JSON array");
    }
    int count = itemsNode.size();
    if (count < 1) {
      throw new InvalidBatchRequestException(400, "items must contain at least 1 reference");
    }
    if (count > BatchResourceDescription.MAX_ITEMS) {
      throw new InvalidBatchRequestException(400,
          "items must contain at most " + BatchResourceDescription.MAX_ITEMS + " references");
    }

    Set<String> seenExact = new HashSet<>(count * 2);
    Set<String> seenCanonical = new HashSet<>(count * 2);
    List<BatchResourceDescription.ParsedItem> parsed = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      JsonNode entry = itemsNode.get(index);
      if (entry == null || !entry.isObject()) {
        throw new InvalidBatchRequestException(400, "Each batch item must be a JSON object with key and reference");
      }
      for (Iterator<String> names = entry.fieldNames(); names.hasNext(); ) {
        String field = names.next();
        if (!"key".equals(field) && !"reference".equals(field) && !(revalidation && "ifNoneMatch".equals(field))) {
          throw new InvalidBatchRequestException(400, revalidation
              ? "Revalidation items permit only key, reference and ifNoneMatch properties"
              : "Batch items permit only key and reference properties");
        }
      }
      JsonNode keyNode = entry.get("key");
      if (keyNode == null || !keyNode.isTextual()) {
        throw new InvalidBatchRequestException(400, "Each batch item requires a string correlation key");
      }
      String key = validateCorrelationKey(keyNode.textValue());
      if (!seenExact.add(key)) {
        throw new InvalidBatchRequestException(400, "Duplicate correlation key in batch request");
      }
      String canonical = Normalizer.normalize(key, Normalizer.Form.NFC);
      if (!seenCanonical.add(canonical)) {
        throw new InvalidBatchRequestException(400, "Ambiguous correlation key collides with another key in batch request");
      }
      JsonNode referenceNode = entry.get("reference");
      if (referenceNode == null || referenceNode.isNull()) {
        parsed.add(BatchResourceDescription.ParsedItem.invalid(key,
            "Expected a CEDAR constraint reference with only type, source, term and version fields"));
        continue;
      }
      // A validator is only a hint: one that this server could not have issued can never match, so the
      // item is answered with its full description rather than refused.
      JsonNode validatorNode = entry.get("ifNoneMatch");
      String ifNoneMatch = validatorNode != null && validatorNode.isTextual()
          && ResourceRevisions.isWellFormedToken(validatorNode.textValue()) ? validatorNode.textValue() : null;
      try {
        parsed.add(BatchResourceDescription.ParsedItem.valid(key, readReference(referenceNode), ifNoneMatch));
      } catch (IllegalArgumentException e) {
        String message = e.getMessage();
        parsed.add(BatchResourceDescription.ParsedItem.invalid(key,
            message == null || message.isBlank() ? "Invalid constraint reference" : message));
      }
    }
    return List.copyOf(parsed);
  }

  private static String validateCorrelationKey(String key) {
    if (key.isEmpty()) {
      throw new InvalidBatchRequestException(400, "Correlation key must not be empty");
    }
    if (key.length() > BatchResourceDescription.MAX_KEY_LENGTH) {
      throw new InvalidBatchRequestException(400,
          "Correlation key exceeds maximum length of " + BatchResourceDescription.MAX_KEY_LENGTH + " characters");
    }
    int first = key.codePointAt(0);
    int last = key.codePointBefore(key.length());
    if (isBlankCodePoint(first) || isBlankCodePoint(last)) {
      throw new InvalidBatchRequestException(400, "Correlation key must not have leading or trailing whitespace");
    }
    for (int i = 0; i < key.length(); ) {
      int cp = key.codePointAt(i);
      int type = Character.getType(cp);
      if (Character.isISOControl(cp)
          || type == Character.FORMAT
          || type == Character.LINE_SEPARATOR
          || type == Character.PARAGRAPH_SEPARATOR) {
        throw new InvalidBatchRequestException(400, "Correlation key must not contain control or invisible format characters");
      }
      i += Character.charCount(cp);
    }
    return key;
  }

  private static boolean isBlankCodePoint(int cp) {
    return Character.isWhitespace(cp) || Character.isSpaceChar(cp);
  }

  private static void checkReferenceLengthBounds(JsonNode input) {
    if (!input.isObject()) {
      return;
    }
    for (String field : IRI_FIELDS) {
      JsonNode value = input.get(field);
      if (value != null && value.isTextual() && value.textValue().length() > BatchResourceDescription.MAX_IRI_LENGTH) {
        throw new IllegalArgumentException(field + " exceeds maximum length of " + BatchResourceDescription.MAX_IRI_LENGTH);
      }
    }
    for (String field : TOKEN_FIELDS) {
      JsonNode value = input.get(field);
      if (value != null && value.isTextual() && value.textValue().length() > BatchResourceDescription.MAX_TOKEN_LENGTH) {
        throw new IllegalArgumentException(field + " exceeds maximum length of " + BatchResourceDescription.MAX_TOKEN_LENGTH);
      }
    }
    JsonNode version = input.get("version");
    if (version != null && version.isObject()) {
      for (String field : VERSION_TOKEN_FIELDS) {
        JsonNode value = version.get(field);
        if (value != null && value.isTextual() && value.textValue().length() > BatchResourceDescription.MAX_TOKEN_LENGTH) {
          throw new IllegalArgumentException("version." + field + " exceeds maximum length of " + BatchResourceDescription.MAX_TOKEN_LENGTH);
        }
      }
    }
  }
}
