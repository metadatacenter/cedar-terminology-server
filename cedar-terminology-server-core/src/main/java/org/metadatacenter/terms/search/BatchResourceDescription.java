package org.metadatacenter.terms.search;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.util.http.CedarError;

import java.util.List;

/**
 * Closed wire contract for {@code POST /resources/describe}: a bounded batch of correlated CEDAR
 * constraint references returning one independent descriptor or {@link CedarError} per key in
 * deterministic request order.
 */
public final class BatchResourceDescription {
  /** Maximum number of correlated reference items permitted in a single batch request. */
  public static final int MAX_ITEMS = 100;
  /** Maximum length (in UTF-16 code units) of an opaque client correlation key. */
  public static final int MAX_KEY_LENGTH = 128;
  /** Maximum raw HTTP request body size accepted by {@code POST /resources/describe}. */
  public static final int MAX_REQUEST_BYTES = 256 * 1024;
  /** Maximum serialized HTTP response body size emitted by {@code POST /resources/describe}. */
  public static final int MAX_RESPONSE_BYTES = 512 * 1024;
  /** Maximum length of IRI fields inside an individual constraint reference. */
  public static final int MAX_IRI_LENGTH = 2048;
  /** Maximum length of non-IRI scalar token fields inside an individual constraint reference. */
  public static final int MAX_TOKEN_LENGTH = 256;

  private BatchResourceDescription() {}

  /** Bounded batch request envelope carrying correlated constraint references. */
  @Schema(
      name = "BatchResourceDescriptionRequest",
      description = "Bounded batch of CEDAR constraint references with opaque client correlation keys.",
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record Request(
      @ArraySchema(
          minItems = 1,
          maxItems = MAX_ITEMS,
          arraySchema = @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              description = "Ordered list of 1 to 100 reference items. Correlation keys must be unique, "
                  + "non-blank, at most 128 characters, and free of control characters or surrounding whitespace."))
      List<Item> items) {}

  /** One correlated reference entry inside a batch describe request. */
  @Schema(
      name = "BatchResourceDescriptionItem",
      description = "One correlated CEDAR constraint reference in a batch describe request.",
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record Item(
      @Schema(
          requiredMode = Schema.RequiredMode.REQUIRED,
          minLength = 1,
          maxLength = MAX_KEY_LENGTH,
          description = "Opaque client correlation key echoed verbatim in the corresponding result entry.")
      String key,
      @Schema(
          requiredMode = Schema.RequiredMode.REQUIRED,
          implementation = ResourceDescription.Reference.class,
          description = "CEDAR constraint reference using the same contract as POST /resources/description.")
      ResourceDescription.Reference reference) {}

  /** Batch describe response preserving deterministic request order. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  @Schema(
      name = "BatchResourceDescriptionResponse",
      description = "Independent per-key resolution outcomes in deterministic request order.",
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record Response(
      @ArraySchema(
          arraySchema = @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              description = "One result per valid request key in exact request order."))
      List<Result> results) {}

  /** Independent outcome for one client correlation key: either a normal description or a CEDAR error. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  @Schema(
      name = "BatchResourceDescriptionResult",
      description = "Independent outcome for one correlation key: either description or error is present, never both.",
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record Result(
      @Schema(
          requiredMode = Schema.RequiredMode.REQUIRED,
          description = "Opaque client correlation key echoed verbatim from the request item.")
      String key,
      @Schema(
          description = "Resolved constraint identity and optional public links when resolution succeeded.")
      @Nullable ResourceDescription description,
      @Schema(
          description = "Standard CEDAR error when this reference is malformed, missing, or could not be resolved.")
      @Nullable CedarError error) {

    public static Result ofDescription(String key, ResourceDescription description) {
      return new Result(key, description, null);
    }

    public static Result ofError(String key, CedarError error) {
      return new Result(key, null, error);
    }
  }

  /** Validated batch item holding either a parsed constraint reference or a per-item validation error. */
  public record ParsedItem(
      String key,
      ResourceDescription.@Nullable Reference reference,
      @Nullable String validationError) {

    public static ParsedItem valid(String key, ResourceDescription.Reference reference) {
      return new ParsedItem(key, reference, null);
    }

    public static ParsedItem invalid(String key, String message) {
      return new ParsedItem(key, null, message);
    }
  }
}
