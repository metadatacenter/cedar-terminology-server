package org.metadatacenter.cedar.terminology.resources.bioportal;

import org.metadatacenter.util.http.CedarResponse;

import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.terms.paging.PageLimits;
import org.metadatacenter.terms.util.OffsetPaging;
import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirementEntry;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.cedar.terminology.resources.AbstractTerminologyServerResource;
import org.metadatacenter.cedar.terminology.resources.bioportal.swaggermodel.IntegratedRetrieveResults;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.IntegratedRetrieveBody;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.json.JsonMapper;

import jakarta.validation.Valid;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;

@Path("/bioportal")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Classes")
@SecurityRequirement(name = "api_key")
public class IntegratedRetrieveResource extends AbstractTerminologyServerResource {

  public IntegratedRetrieveResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  /**
   * Get all values for a specified value constraint
   */
  @POST
  @Timed
  @Path("/integrated-retrieve")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Retrieve classes and values based on CEDAR value constraints", description = "Retrieve ontology classes, value sets, and values based on CEDAR value constraints. This endpoint " +
          "JSON term IRIs preserve literal plus signs and percent escapes; fully transport-encoded IRIs remain accepted. " +
          "This endpoint takes a controlled term field specification and any user-supplied initial characters and returns " +
          "conforming values. <br /> <br /> Some sample calls in Insomnia (https://insomnia.rest/) format are " +
          "available at https://github.com/metadatacenter/cedar-terminology-server/blob/develop/examples/" +
          "integrated-search.insomnia.json. <br /> <br />The results are paged by limit (1 to " + PageLimits.MAX_LIMIT +
          ", default " + PageLimits.DEFAULT_LIMIT + "; a larger limit is refused with 400) and offset, sent in the " +
          "body. Offsets address the concatenated sources, including windows that cross a source boundary. " +
          "Source order and overlapping terms are preserved. Branch maxDepth limits descendants before counting and paging; " +
          "the root is excluded, and omitted or zero depth is unlimited. Explicit version pins read their local snapshots; " +
          "an unavailable pin returns 422 pinnedVersionUnavailable and never falls back to latest. A body with a page other than 1 is refused with 400. <br /> <br />A credential is optional. The route has served anonymous callers in every " +
          "release since it was introduced in 2024.", tags = {"Classes", "Value sets", "Values"})
  @RequestBody(description = "Object that encapsulates the information needed to run the " +
          "search query. The \"valueConstraints\" field specification is based on CEDAR's \"_valueConstraints\" " +
          "field. See https://more.metadatacenter.org/tools-training/outreach/cedar-template-model for more details.", required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.terminology.resources.bioportal.swaggermodel.IntegratedRetrieveRequestBody.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of results" + PAGED_POST_ENVELOPE, content = @Content(schema = @Schema(implementation = IntegratedRetrieveResults.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "422", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A pinned release cannot be served"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  // swagger-core gives every method the class's api_key requirement. An entry with a blank name adds
  // the empty alternative beside it, which is how OpenAPI says that a credential is optional.
  @SecurityRequirement(combine = @SecurityRequirementEntry(name = ""))
  @AnonymousAccess
  public Response cedarIntegratedRetrieve(@Valid IntegratedRetrieveBody body) throws CedarException {

    // This route is anonymous because it always has been, not because a client needs it. The credential
    // check was disabled when the route was written, and the route has answered anonymous callers in
    // every release since. The embeddable editor, whose third-party hosts are why integrated-search is
    // anonymous, never calls it, and the one CEDAR client that does, the artifact library, sends an API
    // key. Restoring the check would therefore refuse only callers outside CEDAR, whom nothing here can
    // count. The BioPortal lookups the route performs run on the API key this server holds, so an
    // anonymous caller spends CEDAR's BioPortal quota, and nothing here bounds that. The anonymous
    // context reads no credential, so an invalid one is ignored, as it was before the route built one.
    buildAnonymousRequestContext();

    try {
      OffsetPaging.Request paging = OffsetPaging.resolveBody(body.getPage(), body.getLimit(), body.getOffset());

      PagedResults<?> results = OffsetPaging.fetch(paging, (p, s) ->
          terminologyService.integratedRetrieve(body.getValueConstraints(), p, s, apiKey))
          .envelope(paging.limit(), paging.offset(), null);

      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(results)).build();

    } catch (org.metadatacenter.terms.PinnedVersionUnavailableException e) {
      return org.metadatacenter.util.http.CedarResponse.status(org.metadatacenter.http.CedarResponseStatus.UNPROCESSABLE_ENTITY)
          .errorKey(org.metadatacenter.error.CedarErrorKey.PINNED_VERSION_UNAVAILABLE).message(e.getMessage()).build();
    } catch (org.metadatacenter.terms.UnresolvedConstraintException e) {
      return CedarResponse.notFound().message(e.getMessage()).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }

}
