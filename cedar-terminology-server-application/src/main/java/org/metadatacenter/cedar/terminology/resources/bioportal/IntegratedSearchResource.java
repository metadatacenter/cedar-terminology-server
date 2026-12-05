package org.metadatacenter.cedar.terminology.resources.bioportal;

import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.terms.paging.PageLimits;
import org.metadatacenter.terms.util.OffsetPaging;
import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirementEntry;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.cedar.terminology.resources.AbstractTerminologyServerResource;
import org.metadatacenter.cedar.terminology.resources.bioportal.swaggermodel.IntegratedSearchResults;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.IntegratedSearchBody;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.terms.PinnedVersionUnavailableException;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;

import jakarta.validation.Valid;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.util.Optional;

import static org.metadatacenter.constant.CedarQueryParameters.QP_LANG;

@Path("/bioportal")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Classes")
@SecurityRequirement(name = "api_key")
public class IntegratedSearchResource extends AbstractTerminologyServerResource {

  public IntegratedSearchResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  /**
   * Search for classes, value sets and values
   */
  @POST
  @Timed
  @Path("/integrated-search")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Search for classes and values based on CEDAR value constraints", description = "Search for ontology classes, value sets, and values based on CEDAR value constraints. This endpoint " +
          "JSON term IRIs preserve literal plus signs and percent escapes; fully transport-encoded IRIs remain accepted. " +
          "This endpoint takes a controlled term field specification and any user-supplied initial characters and returns " +
          "conforming values. Moved terms looked up outside the matching results use their source constraint's " +
          "release; terms absent from that release are not inserted. An unavailable or ambiguous fallback release " +
          "returns 422 pinnedVersionUnavailable. <br /> <br /> Some sample calls in Insomnia (https://insomnia.rest/) format are " +
          "available at https://github.com/metadatacenter/cedar-terminology-server/blob/develop/examples/" +
          "integrated-search.insomnia.json. <br /> <br />When the server reorders what BioPortal returns (several " +
          "sources sorted together, one source listed without a query and sorted by label, or a field's actions " +
          "applied), it reads up to the first 1,000 results of each source, reorders them as one list and pages " +
          "that list exactly. A source holding more is truncated, and the answer then carries countCapped: true, " +
          "with totalCount counting what was read. <br /> <br />The results are paged by limit (1 to " +
          PageLimits.MAX_LIMIT + ", default " + PageLimits.DEFAULT_LIMIT + "; a larger limit is refused with 400) and " +
          "offset, sent in the body. A body's page and pageSize are ignored when page is absent or 1, and a body " +
          "with any other page is refused with 400. <br /> <br />A credential is optional. The route serves " +
          "anonymous callers because the CEDAR Embeddable Editor calls it from the browser, often on pages hosted " +
          "outside CEDAR, and holds no CEDAR credential to send.", tags = {"Classes", "Value sets", "Values"})
  @RequestBody(description = "Object that encapsulates the information needed to run the " +
          "search query. The \"valueConstraints\" field specification is based on CEDAR's \"_valueConstraints\" " +
          "field. See https://more.metadatacenter.org/tools-training/outreach/cedar-template-model for more details.", required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.terminology.resources.bioportal.swaggermodel.IntegratedSearchRequestBody.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of results" + PAGED_POST_ENVELOPE, content = @Content(schema = @Schema(implementation = IntegratedSearchResults.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "422", description = "A constraint pins a vocabulary version that cannot be served", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  // swagger-core gives every method the class's api_key requirement. An entry with a blank name adds
  // the empty alternative beside it, which is how OpenAPI says that a credential is optional.
  @SecurityRequirement(combine = @SecurityRequirementEntry(name = ""))
  @AnonymousAccess
  public Response cedarIntegratedSearch(@Valid IntegratedSearchBody body,
      @Parameter(description = "Optional BCP-47 language for result labels (e.g. fr). Honored for "
          + "locally-served, single-source constraints; ignored for BioPortal-proxied ones.")
      @QueryParam(QP_LANG) String lang) throws CedarException {

    // Anonymous by decision, not by omission. Third-party deployments of the embeddable editor reach
    // this route without a CEDAR session. The price is that the BioPortal lookups it performs run on
    // the API key this server holds, so an anonymous caller spends CEDAR's BioPortal quota. Nothing
    // here bounds that. The anonymous context reads no credential, so an invalid one is ignored, as
    // it was before the route built a context.
    buildAnonymousRequestContext();

    try {
      OffsetPaging.Request paging = OffsetPaging.resolveBody(body.getPage(), body.getLimit(), body.getOffset());
      String inputText = extractInputText(body);
      Optional<String> q = inputText != null? Optional.of(inputText) : Optional.empty();

      // A POST has no URL to link to, so the envelope carries no links: the next page is asked for by
      // sending the offset.
      PagedResults<?> results = OffsetPaging.fetch(paging, (p, s) ->
          terminologyService.integratedSearch(q, body.getParameterObject().getValueConstraints(),
              p, s, apiKey, lang)).envelope(paging.limit(), paging.offset(), null);

      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(results)).build();

    } catch (PinnedVersionUnavailableException e) {
      // A frozen constraint pins a vocabulary version that cannot be served; the server fails the read
      // rather than resolving against latest. 422 Unprocessable Entity: the request is well-formed but
      // the pinned snapshot is unavailable.
      // errorKey is how a client recognizes this failure.
      return CedarResponse.status(org.metadatacenter.http.CedarResponseStatus.UNPROCESSABLE_ENTITY)
          .errorKey(CedarErrorKey.PINNED_VERSION_UNAVAILABLE)
          .message(e.getMessage())
          .build();
    } catch (org.metadatacenter.terms.UnresolvedConstraintException e) {
      return CedarResponse.notFound().message(e.getMessage()).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }

  /**
   * Utility Methods
   **/


  public String extractInputText(IntegratedSearchBody body) {
    String inputText = body.getParameterObject().getInputText();
    if (inputText != null && inputText.trim().length() > 0) {
      return inputText;
    } else {
      return null;
    }
  }

}
