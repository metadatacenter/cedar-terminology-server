package org.metadatacenter.cedar.terminology.resources;

import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.terms.evaluation.ExpansionOptions;
import org.metadatacenter.terms.evaluation.ValueConstraintDiffResponse;
import org.metadatacenter.terms.evaluation.ValueConstraintEvaluationService;
import org.metadatacenter.terms.evaluation.ValueConstraintExpansionResponse;
import org.metadatacenter.util.http.CedarError;

import java.util.List;
import java.util.Set;

/**
 * Expands a field's value constraints into the terms they admit, and compares the terms two value constraints admit.
 * Both read local terminology snapshots alone and never ask BioPortal, so a source that is not held and served
 * locally makes the answer unavailable rather than partial.
 */
@Path("/value-constraints")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "ValueConstraints")
public class ValueConstraintEvaluationResource {

  @Schema(name = "ValueConstraintExpansionRequest", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
      description = "A field's value constraints and the page of the terms they admit to return.")
  public record ExpansionRequest(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ValueConstraints valueConstraints,
      @Schema(description = "Keeps only the terms whose displayed label, IRI or code contains this text, ignoring "
          + "case.", nullable = true)
      @Nullable String filter,
      @Schema(description = "The most members to return, from 1 to 200. Defaults to 50.", minimum = "1",
          maximum = "200", nullable = true)
      @Nullable Integer limit,
      @Schema(description = "Another name for limit, from 1 to 200. A request that sends both must give them the same "
          + "value.", minimum = "1", maximum = "200", nullable = true)
      @Nullable Integer count,
      @Schema(description = "How many members of the ordered expansion to skip. Defaults to 0.", minimum = "0",
          nullable = true)
      @Nullable Integer offset,
      @Schema(description = "Leaves out every term its source marks obsolete. It can only narrow what the value "
          + "constraints admit, never widen it. Defaults to false.", nullable = true)
      @Nullable Boolean activeOnly,
      @Schema(description = "A BCP-47 language tag, such as fr. Each member displays its label in that language when "
          + "its release holds one, and its preferred label otherwise. The filter reads the label displayed.",
          nullable = true)
      @Nullable String lang,
      @Schema(description = "When true, each returned member includes alternate labels and synonyms its release "
          + "declares for that term. Defaults to false.", nullable = true)
      @Nullable Boolean includeSynonyms) {}

  @Schema(name = "ValueConstraintDiffRequest", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
      description = "Two value constraints to compare, typically one field's constraints before and after an edit or a "
          + "release upgrade.")
  public record DiffRequest(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ValueConstraints before,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ValueConstraints after,
      @Schema(description = "A BCP-47 language tag, such as fr. Labels are compared, and reported, in that language "
          + "where the release holds one.", nullable = true)
      @Nullable String lang) {}

  private static final Set<String> EXPANSION_KEYS =
      Set.of("valueConstraints", "filter", "limit", "count", "offset", "activeOnly", "lang", "includeSynonyms");
  private static final Set<String> DIFF_KEYS = Set.of("before", "after", "lang");
  private static final String EXPANSION_SHAPE = "Expected an object containing valueConstraints (object) and, "
      + "optionally, filter (string), limit or count (integer), offset (integer), activeOnly (Boolean), lang (string) "
      + "and includeSynonyms (Boolean).";
  private static final String DIFF_SHAPE = "Expected an object containing before (object), after (object) and, "
      + "optionally, lang (string).";
  private static final String LIMIT = "limit must be an integer from 1 to " + ExpansionOptions.MAX_LIMIT + ".";
  private static final String NOT_CONFIGURED = "Value constraints are evaluated only from a local terminology store, "
      + "and none is configured.";

  private static volatile @Nullable ValueConstraintEvaluationService service;

  public static void injectService(@Nullable ValueConstraintEvaluationService value) {
    service = value;
  }

  @AnonymousAccess
  @POST
  @Timed
  @Path("/expand")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      operationId = "expandValueConstraints",
      summary = "List the terms a field's value constraints admit",
      description = "Expands grouped value constraints (ontologies, branches, classes, valueSets and actions) and "
          + "composed ones (values, exclude, intersection and resolved references) from local terminology snapshots "
          + "alone. Each source is read at the release it pins, or at the latest release held when it pins none. A "
          + "branch admits what its operator and maxDepth state, and a term its source marks obsolete is admitted "
          + "only where includeInactive is true. Nothing is ever asked of BioPortal: a source this server does not hold "
          + "and serve, a pinned release it does not hold, or a reference without resolved rules makes the answer "
          + "unavailable, with no members and diagnostics that say why. Members are ordered active before inactive, "
          + "then by display label ignoring case, then by IRI, and a page is a slice of that order. An expansion stops "
          + "at a ceiling of 50,000 terms and then reports totalCapped. A field's complete constraints are accepted: "
          + "literals and the rules for text, numbers and dates admit no term and are ignored.")
  @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ExpansionRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The page of the expansion, or why it is unavailable",
          content = @Content(schema = @Schema(implementation = ValueConstraintExpansionResponse.class))),
      @ApiResponse(responseCode = "400", description = "A malformed body or value-constraint shape, an unknown key, "
          + "limit or count outside 1 to 200, limit and count with different values, a negative offset or a "
          + "malformed lang. A composed rule the server cannot read names its reason, such as unsupported-operator "
          + "for an unknown operand type.",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "415", description = "The request Content-Type is not application/json",
          content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response expand(@Parameter(hidden = true) @Nullable JsonNode body) {
    try {
      if (body == null || !body.isObject() || !body.path("valueConstraints").isObject()) {
        throw ValueConstraintsInput.refused(EXPANSION_SHAPE);
      }
      knownKeys(body, EXPANSION_KEYS, EXPANSION_SHAPE);
      JsonNode constraints = ValueConstraintsInput.termRules(body.path("valueConstraints"));
      ValueConstraintsInput.read(constraints, "The value constraints are malformed.");
      Integer limit = optionalInt(body, "limit", LIMIT);
      Integer count = optionalInt(body, "count", LIMIT.replace("limit", "count"));
      if (limit != null && count != null && !limit.equals(count)) {
        throw ValueConstraintsInput.refused("limit and count name the same bound, so a request that sends both must "
            + "give them the same value.");
      }
      int size = limit != null ? limit : (count != null ? count : ExpansionOptions.DEFAULT_LIMIT);
      if (size < 1 || size > ExpansionOptions.MAX_LIMIT) {
        throw ValueConstraintsInput.refused(limit != null ? LIMIT : LIMIT.replace("limit", "count"));
      }
      Integer offset = optionalInt(body, "offset", "offset must be a nonnegative integer.");
      int from = offset == null ? 0 : offset;
      if (from < 0) throw ValueConstraintsInput.refused("offset must be a nonnegative integer.");
      ExpansionOptions options = new ExpansionOptions(optionalText(body, "filter"), size, from,
          optionalBoolean(body, "activeOnly"), language(body), optionalBoolean(body, "includeSynonyms"));
      ValueConstraintEvaluationService evaluation = service;
      if (evaluation == null) {
        return Response.ok(ValueConstraintExpansionResponse.unavailable(from, size, List.of(NOT_CONFIGURED))).build();
      }
      return Response.ok(evaluation.expand(constraints, options)).build();
    } catch (ValueConstraintsInput.Refused refused) {
      return refused.response();
    } catch (IllegalArgumentException e) {
      return ValueConstraintsInput.refusal(e, "The value constraints are malformed.").response();
    }
  }

  @AnonymousAccess
  @POST
  @Timed
  @Path("/diff")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      operationId = "diffValueConstraints",
      summary = "Compare the terms two value constraints admit",
      description = "Expands before and after in full from local terminology snapshots alone, as the expand route "
          + "does, and reports the terms after admits that before does not (added), those before admits that after "
          + "does not (removed), and, among the terms both admit, those that became obsolete, whose display label "
          + "changed, whose path to the base of their branch changed, or whose obsolete flag or replacement changed. "
          + "Each list holds at most 5,000 entries; its count counts every entry, and truncated reports a cut. A side "
          + "that cannot be read locally, or that holds more than the expansion ceiling of 50,000 terms, makes the "
          + "diff unavailable, with diagnostics that say why. As on the expand route, literals and the rules for text, "
          + "numbers and dates are ignored.")
  @RequestBody(required = true, content = @Content(schema = @Schema(implementation = DiffRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The difference between the two expansions, or why it is "
          + "unavailable", content = @Content(schema = @Schema(implementation = ValueConstraintDiffResponse.class))),
      @ApiResponse(responseCode = "400", description = "A malformed body or value-constraint shape, an unknown key or "
          + "a malformed lang. A composed rule the server cannot read names its reason, such as unsupported-operator "
          + "for an unknown operand type.",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "415", description = "The request Content-Type is not application/json",
          content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response diff(@Parameter(hidden = true) @Nullable JsonNode body) {
    try {
      if (body == null || !body.isObject() || !body.path("before").isObject() || !body.path("after").isObject()) {
        throw ValueConstraintsInput.refused(DIFF_SHAPE);
      }
      knownKeys(body, DIFF_KEYS, DIFF_SHAPE);
      JsonNode before = ValueConstraintsInput.termRules(body.path("before"));
      JsonNode after = ValueConstraintsInput.termRules(body.path("after"));
      ValueConstraintsInput.read(before, "The before value constraints are malformed.");
      ValueConstraintsInput.read(after, "The after value constraints are malformed.");
      String lang = language(body);
      ValueConstraintEvaluationService evaluation = service;
      if (evaluation == null) {
        return Response.ok(ValueConstraintDiffResponse.unavailable(0, 0, false, List.of(NOT_CONFIGURED))).build();
      }
      return Response.ok(evaluation.diff(before, after, lang)).build();
    } catch (ValueConstraintsInput.Refused refused) {
      return refused.response();
    } catch (IllegalArgumentException e) {
      return ValueConstraintsInput.refusal(e, "The value constraints are malformed.").response();
    }
  }

  private static void knownKeys(JsonNode body, Set<String> keys, String shape) throws ValueConstraintsInput.Refused {
    for (var names = body.fieldNames(); names.hasNext(); ) {
      if (!keys.contains(names.next())) throw ValueConstraintsInput.refused(shape);
    }
  }

  /** The integer {@code key} holds, or null when the body omits it or sends null. */
  private static @Nullable Integer optionalInt(JsonNode body, String key, String message)
      throws ValueConstraintsInput.Refused {
    JsonNode value = body.path(key);
    if (value.isMissingNode() || value.isNull()) return null;
    if (!value.isIntegralNumber() || !value.canConvertToInt()) throw ValueConstraintsInput.refused(message);
    return value.intValue();
  }

  private static @Nullable String optionalText(JsonNode body, String key) throws ValueConstraintsInput.Refused {
    JsonNode value = body.path(key);
    if (value.isMissingNode() || value.isNull()) return null;
    if (!value.isTextual()) throw ValueConstraintsInput.refused(key + " must be a string.");
    return value.textValue();
  }

  private static boolean optionalBoolean(JsonNode body, String key) throws ValueConstraintsInput.Refused {
    JsonNode value = body.path(key);
    if (value.isMissingNode() || value.isNull()) return false;
    if (!value.isBoolean()) throw ValueConstraintsInput.refused(key + " must be a Boolean.");
    return value.booleanValue();
  }

  private static @Nullable String language(JsonNode body) throws ValueConstraintsInput.Refused {
    String lang = optionalText(body, "lang");
    if (lang == null || lang.isBlank()) return null;
    if (!ValueConstraintsInput.isLanguageTag(lang.trim())) {
      throw ValueConstraintsInput.refused("lang must be a BCP-47 language tag, such as fr or pt-BR.");
    }
    return lang.trim();
  }
}
