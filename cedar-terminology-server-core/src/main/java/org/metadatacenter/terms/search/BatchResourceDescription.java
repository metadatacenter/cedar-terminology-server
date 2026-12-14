package org.metadatacenter.terms.search;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.util.http.CedarError;

import java.util.List;
import java.util.SortedMap;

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

  /**
   * One correlated reference in a revalidation request, sent with the negotiated
   * {@value ResourceRevisions#MEDIA_TYPE} content type.
   */
  @Schema(
      name = "BatchResourceRevalidationItem",
      description = "One correlated CEDAR constraint reference, optionally with the validator of the description "
          + "the client holds for it.",
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record RevalidationItem(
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
      ResourceDescription.Reference reference,
      @Schema(
          maxLength = ResourceRevisions.MAX_TOKEN_LENGTH,
          pattern = "^[A-Za-z0-9._-]+$",
          description = "Validator the server returned with the description the client holds. The reference is "
              + "always resolved again; a malformed or outdated validator is answered with the full description.")
      @Nullable String ifNoneMatch) {}

  /** Revalidation request envelope for the negotiated revision extension. */
  @Schema(
      name = "BatchResourceRevalidationRequest",
      description = "Bounded batch of CEDAR constraint references with correlation keys and optional validators.",
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record RevalidationRequest(
      @ArraySchema(
          minItems = 1,
          maxItems = MAX_ITEMS,
          arraySchema = @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              description = "Ordered list of 1 to 100 reference items under the same key rules as the plain request."))
      List<RevalidationItem> items) {}

  /** Batch response of the negotiated revision extension, in deterministic request order. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  @Schema(
      name = "BatchResourceRevisionResponse",
      description = "Independent per-key outcomes with validators, and the revision of every source the valid "
          + "references name.",
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record RevisionResponse(
      @ArraySchema(
          arraySchema = @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              description = "One result per valid request key in exact request order."))
      List<RevisionResult> results,
      @Schema(
          requiredMode = Schema.RequiredMode.REQUIRED,
          description = "Source acronym to opaque source revision, read before the items were resolved. A source "
              + "whose catalog state could not be read is omitted.")
      SortedMap<String, String> sources) {}

  /**
   * Independent outcome for one correlation key in the revision extension: a description with its
   * validator, an unchanged marker with the validator it confirmed, or a CEDAR error.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  @Schema(
      name = "BatchResourceRevisionResult",
      description = "Exactly one of description, unchanged or error is present. A validator accompanies a "
          + "description or an unchanged marker, never an error.",
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record RevisionResult(
      @Schema(
          requiredMode = Schema.RequiredMode.REQUIRED,
          description = "Opaque client correlation key echoed verbatim from the request item.")
      String key,
      // The same wording as the plain result, because the generator gives the shared component the
      // description of whichever property names it last.
      @Schema(
          description = "Resolved constraint identity and optional public links when resolution succeeded.")
      @Nullable ResourceDescription description,
      @Schema(description = "Present and true when the reference resolved again to exactly the description the "
          + "client's validator names.")
      @Nullable Boolean unchanged,
      @Schema(
          maxLength = ResourceRevisions.MAX_TOKEN_LENGTH,
          description = "Opaque validator of the current description for this reference.")
      @Nullable String validator,
      @Schema(description = "Standard CEDAR error when this reference is malformed, missing, or could not be resolved.")
      @Nullable CedarError error) {

    public static RevisionResult ofDescription(String key, ResourceDescription description, String validator) {
      return new RevisionResult(key, description, null, validator, null);
    }

    public static RevisionResult ofUnchanged(String key, String validator) {
      return new RevisionResult(key, null, Boolean.TRUE, validator, null);
    }

    public static RevisionResult ofError(String key, CedarError error) {
      return new RevisionResult(key, null, null, null, error);
    }
  }

  /**
   * Validated batch item holding either a parsed constraint reference or a per-item validation error,
   * and, in a revalidation request, the well-formed validator the client sent.
   */
  public record ParsedItem(
      String key,
      ResourceDescription.@Nullable Reference reference,
      @Nullable String validationError,
      @Nullable String ifNoneMatch) {

    public static ParsedItem valid(String key, ResourceDescription.Reference reference) {
      return new ParsedItem(key, reference, null, null);
    }

    public static ParsedItem valid(String key, ResourceDescription.Reference reference, @Nullable String ifNoneMatch) {
      return new ParsedItem(key, reference, null, ifNoneMatch);
    }

    public static ParsedItem invalid(String key, String message) {
      return new ParsedItem(key, null, message, null);
    }
  }
}
