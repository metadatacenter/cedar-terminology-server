package org.metadatacenter.terms.search;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The closed API contract, also used to generate the browser types. Not an artifact schema. The schema
 * validator reads Jackson 3 trees, so a value is handed to it as text.
 */
public final class TerminologyLinksContract {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final tools.jackson.databind.ObjectMapper JACKSON_3 = new tools.jackson.databind.ObjectMapper();
  private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7);
  private static final JsonNode DOCUMENT = load();
  private static final Map<String, Schema> SCHEMAS = new ConcurrentHashMap<>();

  private TerminologyLinksContract() {}

  private static JsonNode load() {
    try (var in = TerminologyLinksContract.class.getResourceAsStream("/contracts/terminology-links.schema.json")) {
      if (in == null) throw new IllegalStateException("Missing terminology links contract");
      return JSON.readTree(in);
    } catch (java.io.IOException e) { throw new ExceptionInInitializerError(e); }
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
    if (input == null || !violations("ConstraintReference", input).isEmpty())
      throw new IllegalArgumentException("Expected a CEDAR constraint reference with only type, source, term and version fields");
    if (input.path("version").isObject() && input.path("version").path("id").asText().isBlank())
      throw new IllegalArgumentException("A version id must not be blank");
    ObjectNode reference = input.deepCopy();
    if (reference.path("version").isTextual()) reference.remove("version"); // the schema permits only "latest"
    try { return JSON.treeToValue(reference, ResourceDescription.Reference.class); }
    catch (java.io.IOException e) { throw new IllegalArgumentException("Invalid constraint reference", e); }
  }
}
