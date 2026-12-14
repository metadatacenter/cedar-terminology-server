package org.metadatacenter.cedar.terminology.resources;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SearchSuggestionsRequest;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SearchSuggestionsResponse;
import org.metadatacenter.terms.completion.GroupedSuggestionsReader;
import org.metadatacenter.terms.completion.GroupedSuggestionsRequestValidator;
import org.metadatacenter.terms.completion.GroupedSuggestionsRequestValidator.BadRequestException;
import org.metadatacenter.terms.completion.GroupedSuggestionsRequestValidator.ValidatedRequest;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;

import java.util.Optional;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

/**
 * Opt-in grouped search completion endpoint ({@code POST /search/suggestions}).
 *
 * <p>Registered only when explicitly opted into via local server properties. Reuses CEDAR's
 * {@link LoggedIn} authorization boundary (strictly narrower than anonymous {@code POST /search}).
 * Never invokes full search on a miss; valid unsupported requests, unknown queries, and absent or
 * stale generations return {@code 204 No Content} so callers fall back to {@code POST /search}.
 */
@Path("/search/suggestions")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Search")
@SecurityRequirement(name = "api_key")
public class SearchSuggestionsResource extends AbstractTerminologyServerResource {

  private static final String CACHE_CONTROL_NO_STORE = "no-store";

  private final @Nullable GroupedSuggestionsReader reader;

  public SearchSuggestionsResource(CedarConfig cedarConfig, @Nullable GroupedSuggestionsReader reader) {
    super(cedarConfig);
    this.reader = reader;
  }

  @POST
  @Timed
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      operationId = "searchGroupedSuggestions",
      summary = "Provisional grouped class and branch suggestions (opt-in)",
      description = "Returns bounded, provisional first-page grouped suggestions for class and branch "
          + "matches at 10 or 25 groups from a verified immutable offline SQLite generation. "
          + "Registered only via explicit local opt-in (defaults to off). Requires authentication. "
          + "Never executes full search synchronously on a miss and never fabricates complete "
          + "responses, facet counts, pagination links, or final selections. Valid unsupported "
          + "requests (scoped, pinned, localized, version-history, alternate-order, non-first-page, "
          + "or unsupported limits/types), unknown queries, and stale or unavailable generations "
          + "return 204 No Content with no body.",
      tags = {"Search"})
  @RequestBody(
      description = "Strictly validated first-page suggestion request using the POST /search field vocabulary. "
          + "Unknown fields are rejected with 400.",
      required = true,
      content = @Content(schema = @Schema(implementation = SearchSuggestionsRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Verified provisional grouped class and branch suggestions",
          content = @Content(schema = @Schema(implementation = SearchSuggestionsResponse.class))),
      @ApiResponse(responseCode = "204",
          description = "Miss: valid unsupported request shape, unknown or unsupported query, or absent/stale generation. Fall back to POST /search."),
      @ApiResponse(responseCode = "400", description = "Malformed JSON, unknown fields, wrong types, or invalid parameters",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", description = "Missing or invalid credentials",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "406", description = "The caller asked for a representation other than application/json",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "415", description = "The request Content-Type is not application/json",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", description = "Unexpected internal server error; details are logged under errorId",
          content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response suggest(@Parameter(hidden = true) @Nullable String rawBody) throws CedarException {
    CedarRequestContext context = buildRequestContext();
    context.must(context.user()).be(LoggedIn);

    ValidatedRequest validated;
    try {
      validated = GroupedSuggestionsRequestValidator.parseAndValidate(rawBody);
    } catch (BadRequestException e) {
      Response error = CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .message(e.getMessage())
          .build();
      return Response.fromResponse(error)
          .header("Cache-Control", CACHE_CONTROL_NO_STORE)
          .build();
    }

    if (validated instanceof ValidatedRequest.Unsupported) {
      return noContentMiss();
    }

    ValidatedRequest.Supported supported = (ValidatedRequest.Supported) validated;
    GroupedSuggestionsReader activeReader = this.reader;
    if (activeReader == null) {
      return noContentMiss();
    }
    Optional<SearchSuggestionsResponse> found = activeReader.lookup(supported.query(), supported.limit());
    if (found.isEmpty()) {
      return noContentMiss();
    }
    return Response.ok()
        .entity(JsonMapper.STRICT_MAPPER.valueToTree(found.get()))
        .header("Cache-Control", CACHE_CONTROL_NO_STORE)
        .build();
  }

  private static Response noContentMiss() {
    return Response.noContent()
        .header("Cache-Control", CACHE_CONTROL_NO_STORE)
        .build();
  }
}
