package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.paging.PageLimits;
import org.metadatacenter.terms.search.SearchRequest;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Strictly parses and validates {@code POST /search/suggestions} bodies.
 *
 * <p>Distinguishes malformed input (which throws {@link BadRequestException} for HTTP 400) from
 * valid search requests outside the bounded grouped-suggestions envelope (which return
 * {@link ValidatedRequest.Unsupported} for HTTP 204). Unknown fields and invalid scalar types are
 * always refused; scoped, pinned, localized, paged, or alternate-order requests are never relaxed
 * into unrestricted lookups.
 */
public final class GroupedSuggestionsRequestValidator {

  private static final Set<String> TOP_LEVEL_FIELDS = Set.of(
      "query", "types", "sources", "lang", "includeVersions", "ontologyOrder", "limit", "offset");
  private static final Set<String> SOURCE_FIELDS = Set.of("sourceSystem", "sourceAcronym", "version");
  private static final Set<String> VERSION_FIELDS = Set.of("id");
  private static final Set<String> VALID_ONTOLOGY_ORDERS = Set.of("relevance", SearchRequest.ORDER_BY_MATCHES);

  private static final ObjectMapper STRICT_JSON = JsonMapper.builder()
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
      .build();

  private GroupedSuggestionsRequestValidator() {}

  /** Outcome of validating a syntactically well-formed request body. */
  public sealed interface ValidatedRequest permits ValidatedRequest.Supported, ValidatedRequest.Unsupported {
    record Supported(String query, int limit) implements ValidatedRequest {}
    record Unsupported(String reason) implements ValidatedRequest {}
  }

  /** Malformed JSON, unknown fields, wrong types, or invalid parameter values (HTTP 400). */
  public static final class BadRequestException extends RuntimeException {
    public BadRequestException(String message) {
      super(message);
    }
  }

  public static ValidatedRequest parseAndValidate(@Nullable String rawBody) {
    if (rawBody == null || rawBody.isBlank()) {
      throw new BadRequestException("A suggestions request needs a JSON body.");
    }
    JsonNode root;
    try {
      root = STRICT_JSON.readTree(rawBody);
    } catch (JsonProcessingException e) {
      throw new BadRequestException("Malformed JSON request body.");
    }
    if (root == null || !root.isObject()) {
      throw new BadRequestException("Request body must be a JSON object.");
    }
    validateAllowedKeys(root, TOP_LEVEL_FIELDS, "request");

    String query = parseQuery(root.get("query"));
    List<String> types = parseTypes(root.get("types"));
    boolean hasSources = parseSources(root.get("sources"));
    String lang = parseLang(root.get("lang"));
    Boolean includeVersions = parseIncludeVersions(root.get("includeVersions"));
    String ontologyOrder = parseOntologyOrder(root.get("ontologyOrder"));
    Integer limit = parseLimit(root.get("limit"));
    Integer offset = parseOffset(root.get("offset"));

    if (!hasSources && query.length() < GroupedSuggestionsContract.MIN_QUERY_LENGTH) {
      throw new BadRequestException("A corpus-wide suggestions query needs at least "
          + GroupedSuggestionsContract.MIN_QUERY_LENGTH + " characters.");
    }

    if (hasSources) {
      return new ValidatedRequest.Unsupported("scopedOrPinnedRequest");
    }
    if (lang != null) {
      return new ValidatedRequest.Unsupported("localeNotSupported");
    }
    if (Boolean.TRUE.equals(includeVersions)) {
      return new ValidatedRequest.Unsupported("versionHistoryNotSupported");
    }
    if (ontologyOrder != null) {
      return new ValidatedRequest.Unsupported("alternateOrderNotSupported");
    }
    if (offset != null && offset != 0) {
      return new ValidatedRequest.Unsupported("nonFirstPageNotSupported");
    }
    if (types == null
        || types.size() != 2
        || !types.contains(SearchRequest.TYPE_CLASS)
        || !types.contains(SearchRequest.TYPE_BRANCH)) {
      return new ValidatedRequest.Unsupported("unsupportedTypes");
    }
    if (limit == null || !GroupedSuggestionsContract.ALLOWED_LIMIT_SET.contains(limit)) {
      return new ValidatedRequest.Unsupported("unsupportedLimit");
    }
    return new ValidatedRequest.Supported(query, limit);
  }

  /** Validates a literal query string for offline build input lists as well as HTTP requests. */
  public static boolean isValidCorpusQuery(@Nullable String raw, int maxLength) {
    if (raw == null) {
      return false;
    }
    String trimmed = raw.trim();
    if (trimmed.length() < GroupedSuggestionsContract.MIN_QUERY_LENGTH || trimmed.length() > maxLength) {
      return false;
    }
    return !containsControlCharacters(trimmed);
  }

  private static String parseQuery(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      throw new BadRequestException("query is required.");
    }
    if (!node.isTextual()) {
      throw new BadRequestException("query must be a string.");
    }
    String trimmed = node.asText().trim();
    if (trimmed.isEmpty()) {
      throw new BadRequestException("query must not be blank.");
    }
    if (trimmed.length() > GroupedSuggestionsContract.MAX_QUERY_LENGTH) {
      throw new BadRequestException(
          "query must not exceed " + GroupedSuggestionsContract.MAX_QUERY_LENGTH + " characters.");
    }
    if (containsControlCharacters(trimmed)) {
      throw new BadRequestException("query must not contain control characters.");
    }
    return trimmed;
  }

  private static @Nullable List<String> parseTypes(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (!node.isArray()) {
      throw new BadRequestException("types must be an array of strings.");
    }
    List<String> out = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (JsonNode element : node) {
      if (element == null || !element.isTextual()) {
        throw new BadRequestException("Each entry in types must be a string.");
      }
      String type = element.asText();
      if (!SearchRequest.ALL_TYPES.contains(type)) {
        throw new BadRequestException(
            "Unknown type '" + type + "'. Accepted: " + String.join(", ", SearchRequest.ALL_TYPES) + ".");
      }
      if (!seen.add(type)) {
        throw new BadRequestException("Duplicate type '" + type + "' in types.");
      }
      out.add(type);
    }
    return out;
  }

  private static boolean parseSources(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      return false;
    }
    if (!node.isArray()) {
      throw new BadRequestException("sources must be an array.");
    }
    Set<String> seen = new LinkedHashSet<>();
    for (JsonNode item : node) {
      if (item == null || !item.isObject()) {
        throw new BadRequestException("Each entry in sources must be a JSON object.");
      }
      validateAllowedKeys(item, SOURCE_FIELDS, "sources[]");
      String system = parseOptionalString(item.get("sourceSystem"), "sourceSystem");
      String effectiveSystem = (system == null || system.isBlank()) ? SearchRequest.BIOPORTAL : system.trim();

      JsonNode acronymNode = item.get("sourceAcronym");
      if (acronymNode == null || acronymNode.isNull() || !acronymNode.isTextual()
          || acronymNode.asText().isBlank()) {
        throw new BadRequestException("Each entry in sources requires a non-blank sourceAcronym.");
      }
      String acronym = acronymNode.asText().trim();

      JsonNode versionNode = item.get("version");
      if (versionNode != null && !versionNode.isNull()) {
        if (versionNode.isTextual()) {
          if (versionNode.asText().isBlank()) {
            throw new BadRequestException("source version must not be blank.");
          }
        } else if (versionNode.isObject()) {
          validateAllowedKeys(versionNode, VERSION_FIELDS, "sources[].version");
          parseOptionalString(versionNode.get("id"), "sources[].version.id");
        } else {
          throw new BadRequestException("sources[].version must be a string or an object with id.");
        }
      }

      String key = effectiveSystem + "/" + acronym;
      if (!seen.add(key)) {
        throw new BadRequestException(
            "Source " + key + " is named more than once. A search can ask a source for one version.");
      }
    }
    return !node.isEmpty();
  }

  private static @Nullable String parseLang(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (!node.isTextual()) {
      throw new BadRequestException("lang must be a string.");
    }
    String trimmed = node.asText().trim();
    if (trimmed.isEmpty() || containsControlCharacters(trimmed)) {
      throw new BadRequestException("lang must be a non-blank language tag.");
    }
    return trimmed;
  }

  private static @Nullable Boolean parseIncludeVersions(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (!node.isBoolean()) {
      throw new BadRequestException("includeVersions must be a boolean.");
    }
    return node.booleanValue();
  }

  private static @Nullable String parseOntologyOrder(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (!node.isTextual()) {
      throw new BadRequestException("ontologyOrder must be a string.");
    }
    String trimmed = node.asText().trim();
    if (!VALID_ONTOLOGY_ORDERS.contains(trimmed.toLowerCase(Locale.ROOT))) {
      throw new BadRequestException("ontologyOrder must be 'relevance' or 'matches'.");
    }
    return trimmed;
  }

  private static @Nullable Integer parseLimit(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    int limit = parseStrictInt(node, "limit");
    if (limit < 1 || limit > PageLimits.MAX_LIMIT) {
      throw new BadRequestException("limit must be between 1 and " + PageLimits.MAX_LIMIT + ".");
    }
    return limit;
  }

  private static @Nullable Integer parseOffset(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    int offset = parseStrictInt(node, "offset");
    if (offset < 0) {
      throw new BadRequestException("offset must not be negative.");
    }
    return offset;
  }

  private static int parseStrictInt(JsonNode node, String field) {
    if (!node.isIntegralNumber() || !node.canConvertToInt()) {
      throw new BadRequestException(field + " must be an integer.");
    }
    return node.intValue();
  }

  private static @Nullable String parseOptionalString(@Nullable JsonNode node, String field) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (!node.isTextual()) {
      throw new BadRequestException(field + " must be a string.");
    }
    return node.asText();
  }

  private static void validateAllowedKeys(JsonNode object, Set<String> allowed, String location) {
    for (Map.Entry<String, JsonNode> entry : object.properties()) {
      String key = entry.getKey();
      if (!allowed.contains(key)) {
        throw new BadRequestException("Unknown field '" + key + "' in " + location + ".");
      }
    }
  }

  private static boolean containsControlCharacters(String value) {
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch < 0x20 || ch == 0x7F) {
        return true;
      }
    }
    return false;
  }
}
