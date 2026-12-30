package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.ws.rs.core.Response;
import org.metadatacenter.cedar.terminology.CodedCompositionRefusalMapper;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.CodedCompositionException;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.model.validation.IriReference;
import org.metadatacenter.terms.store.BranchOperator;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.net.URISyntaxException;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads the field value constraints a request body carries and refuses a shape the server cannot check. The routes
 * that verify a term, expand a field's constraints or compare two of them share these rules, so each refuses exactly
 * what the others refuse.
 */
public final class ValueConstraintsInput {

  /** A request the server refuses, with the 400 answer that says why. */
  public static final class Refused extends Exception {
    private static final long serialVersionUID = 1L;
    private final transient Response response;

    Refused(Response response) {
      super(null, null, false, false);
      this.response = response;
    }

    public Response response() {
      return response;
    }
  }

  private static final ObjectMapper MAPPER = JsonMapper.STRICT_MAPPER.copy()
      .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
      .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
  private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();
  private static final Set<String> ARRAYS = Set.of("ontologies", "branches", "classes");
  // What a field states about values that are not terms: the literals it lists, and its rules for text, numbers and
  // dates. None of them changes which terms the field admits.
  private static final Set<String> NOT_TERM_RULES = Set.of(ModelNodeNames.VALUE_CONSTRAINTS_LITERALS,
      ModelNodeNames.VALUE_CONSTRAINTS_DATATYPE, ModelNodeNames.VALUE_CONSTRAINTS_MIN_STRING_LENGTH,
      ModelNodeNames.VALUE_CONSTRAINTS_MAX_STRING_LENGTH, ModelNodeNames.VALUE_CONSTRAINTS_REGEX,
      ModelNodeNames.VALUE_CONSTRAINTS_NUMBER_TYPE, ModelNodeNames.VALUE_CONSTRAINTS_MIN_NUMBER_VALUE,
      ModelNodeNames.VALUE_CONSTRAINTS_MAX_NUMBER_VALUE, ModelNodeNames.VALUE_CONSTRAINTS_DECIMAL_PLACE,
      ModelNodeNames.VALUE_CONSTRAINTS_DECIMAL_PLACES, ModelNodeNames.VALUE_CONSTRAINTS_UNIT_OF_MEASURE,
      ModelNodeNames.VALUE_CONSTRAINTS_UNIT, ModelNodeNames.VALUE_CONSTRAINTS_TEMPORAL_TYPE,
      ModelNodeNames.VALUE_CONSTRAINTS_TEMPORAL_GRANULARITY, ModelNodeNames.VALUE_CONSTRAINTS_FINEST_GRANULARITY,
      ModelNodeNames.VALUE_CONSTRAINTS_COARSEST_GRANULARITY, ModelNodeNames.VALUE_CONSTRAINTS_TIMEZONE_ENABLED,
      ModelNodeNames.VALUE_CONSTRAINTS_DURATION_TYPE, ModelNodeNames.VALUE_CONSTRAINTS_BOOLEAN_TYPE);
  // The shape of a BCP-47 tag: a primary subtag and optional subtags, such as fr, pt-BR or zh-Hant-TW.
  private static final Pattern LANGUAGE_TAG = Pattern.compile("[A-Za-z]{1,8}(-[A-Za-z0-9]{1,8})*");

  private ValueConstraintsInput() {
  }

  /**
   * What {@code input} states about terms. A caller sends a field's complete constraints, as the field stores them,
   * so the keys that say nothing about terms are left out here. A key no field declares stays, and is refused.
   */
  public static JsonNode termRules(JsonNode input) {
    if (!(input instanceof ObjectNode object)) return input;
    ObjectNode rules = object.deepCopy();
    rules.remove(NOT_TERM_RULES);
    return rules;
  }

  /**
   * The constraints {@code input} states.
   *
   * @param fallback the message of the refusal when the reader rejects the constraints without naming a reason
   * @throws Refused when the constraints are malformed or name a composed rule the server cannot read
   */
  public static ValueConstraints read(JsonNode input, String fallback) throws Refused {
    try {
      return check(input);
    } catch (IOException | URISyntaxException | IllegalArgumentException e) {
      throw refusal(e, fallback);
    }
  }

  /**
   * The refusal for an exception a reader threw: the reason a composed rule was refused when it carries one, else
   * {@code fallback}.
   */
  public static Refused refusal(Exception e, String fallback) {
    CodedCompositionException refusal = CodedCompositionException.find(e);
    return new Refused(refusal != null ? CodedCompositionRefusalMapper.refusal(refusal) : invalid(fallback));
  }

  /** Refuses a request with 400 and {@code message}. */
  public static Refused refused(String message) {
    return new Refused(invalid(message));
  }

  /** Whether {@code tag} has the shape of a BCP-47 language tag. */
  public static boolean isLanguageTag(String tag) {
    return LANGUAGE_TAG.matcher(tag).matches();
  }

  private static Response invalid(String message) {
    return CedarResponse.badRequest().message(message).build();
  }

  private static ValueConstraints check(JsonNode node) throws Refused, IOException, URISyntaxException {
    if (!node.isObject()) {
      throw refused("The value constraints must be an object.");
    }
    ObjectNode input = termRules(node).deepCopy();
    JsonNode reserved = input.remove("valueSets");
    if (reserved != null && (!reserved.isArray() || !reserved.isEmpty()))
      throw refused("Expected valueSets to be an empty array.");
    for (String array : ARRAYS) {
      if (!input.has(array)) input.putArray(array);
      if (!input.path(array).isArray() || input.path(array).size() > 1000) {
        throw refused(array + " must be an array of at most 1000 constraints.");
      }
      for (JsonNode entry : input.path(array)) {
        if (!entry.isObject()) throw refused("Each constraint must be an object.");
        for (String key : Set.of("uri", "iri")) {
          if (entry.has(key) && (!entry.path(key).isTextual()
              || !IriReference.toUri(entry.path(key).textValue()).isAbsolute())) {
            throw refused("Constraint identifiers must be absolute IRIs.");
          }
        }
        if ("classes".equals(array) && !Set.of("OntologyClass", "Value").contains(entry.path("type").asText())) {
          throw refused("A class constraint must name an OntologyClass or Value.");
        }
      }
    }
    if (input.has("actions")) {
      if (!input.path("actions").isArray() || input.path("actions").size() > 1000) {
        throw refused("actions must be an array of at most 1000 actions.");
      }
      for (JsonNode action : input.path("actions")) {
        if (!action.isObject()) throw refused("Each action must be an object.");
        if (!action.path("termUri").isTextual() || !IriReference.toUri(action.path("termUri").textValue()).isAbsolute()) {
          throw refused("Action termUri must be an absolute IRI.");
        }
        if (!Set.of("OntologyClass", "Value").contains(action.path("type").asText())) {
          throw refused("An action must name an OntologyClass or Value.");
        }
        if ("move".equals(action.path("action").asText()) && !nonnegativeInt(action.path("to"))) {
          throw refused("A move action requires a nonnegative integer position.");
        }
      }
    }
    for (JsonNode branch : input.path("branches")) {
      if (branch.has("maxDepth") && !nonnegativeInt(branch.path("maxDepth"))) {
        throw refused("maxDepth must be a nonnegative integer.");
      }
      if (branch.has("operator") && BranchOperator.fromText(branch.path("operator").textValue()).isEmpty()) {
        throw refused("A branch operator must be one of is-a, descendant-of or descendant-leaf.");
      }
    }
    if (input.has("includeInactive") && !input.path("includeInactive").isBoolean()) {
      throw refused("includeInactive must be a Boolean.");
    }
    if (!absoluteOperands(input.path("values")) || !absoluteOperands(input.path("exclude"))) {
      throw refused("Constraint identifiers must be absolute IRIs.");
    }
    ValueConstraints constraints = MAPPER.treeToValue(input, ValueConstraints.class);
    if (!VALIDATOR.validate(constraints).isEmpty()) {
      throw refused("The value constraints are incomplete or malformed.");
    }
    return constraints;
  }

  private static boolean nonnegativeInt(JsonNode value) {
    return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0;
  }

  /** The terms a composed rule names, at any depth, must be identified by absolute IRIs, as grouped ones must. */
  private static boolean absoluteOperands(JsonNode operands) throws URISyntaxException {
    // A shape the reader refuses is reported by the reader, with its reason.
    if (!operands.isArray()) return true;
    for (JsonNode operand : operands) {
      for (String key : Set.of("termIri", "termBaseIri")) {
        JsonNode identifier = operand.path(key);
        if (identifier.isTextual() && !IriReference.toUri(identifier.textValue()).isAbsolute()) return false;
      }
      JsonNode resolved = operand.path("resolved");
      if (!absoluteOperands(operand.path("of")) || !absoluteOperands(resolved.path("values"))
          || !absoluteOperands(resolved.path("exclude"))) return false;
    }
    return true;
  }
}
