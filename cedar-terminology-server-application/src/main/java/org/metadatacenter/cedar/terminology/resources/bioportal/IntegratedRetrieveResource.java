package org.metadatacenter.cedar.terminology.resources.bioportal;

import org.metadatacenter.util.http.CedarResponse;

import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.terms.util.SearchBudget;
import org.metadatacenter.terms.util.SearchBudgetExceededException;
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
import org.metadatacenter.exception.CedarDependencyUnavailableException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.json.JsonMapper;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.time.Duration;

@Path("/bioportal")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Classes")
@SecurityRequirement(name = "api_key")
public class IntegratedRetrieveResource extends AbstractTerminologyServerResource {

  private final Duration retrievalLimit;

  public IntegratedRetrieveResource(CedarConfig cedarConfig) {
    super(cedarConfig);
    retrievalLimit = Duration.ofMillis(cedarConfig.getTerminologyConfig().getBioPortal().getSearchTimeout());
  }

  /**
   * Get all values for a specified value constraint
   */
  @POST
  @Timed
  @Path("/integrated-retrieve")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Retrieve classes and values based on CEDAR value constraints", description = "Retrieve terms based on CEDAR value constraints. This endpoint " +
          "JSON term IRIs preserve literal plus signs and percent escapes; fully transport-encoded IRIs remain accepted. " +
          "This endpoint takes a controlled term field specification and any user-supplied initial characters and returns " +
          "conforming values. <br /> <br /> Some sample calls in Insomnia (https://insomnia.rest/) format are " +
          "available at https://github.com/metadatacenter/cedar-terminology-server/blob/develop/examples/" +
          "integrated-search.insomnia.json. <br /> <br />The results are paged by limit (1 to " + PageLimits.MAX_LIMIT +
          ", default " + PageLimits.DEFAULT_LIMIT + "; a larger limit is refused with 400) and offset, sent in the " +
          "body. Offsets address the concatenated sources, including windows that cross a source boundary. " +
          "Source order and overlapping terms are preserved. A branch's operator states which terms of its subtree it " +
          "admits: is-a (the default) admits the branch class and every class below it, descendant-of every class below " +
          "it, and descendant-leaf the classes below it that have no subclasses. Branch maxDepth limits descendants " +
          "before counting and paging; omitted or zero depth is unlimited. Unless includeInactive is true, obsolete " +
          "terms are left out. A descendant-leaf branch whose ontology is not served locally returns 422, since " +
          "BioPortal cannot list a branch's leaves. Explicit version pins read their local snapshots; " +
          "an unavailable pin returns 422 pinnedVersionUnavailable and never falls back to latest. <br /> <br />A credential is optional. The route has served anonymous callers in every " +
          "release since it was introduced in 2024. " +
          "<br /> <br />Each result identifies the system its vocabulary is addressed in as sourceSystem, and the " +
          "vocabulary's canonical IRI as sourceIri where the server's catalog records one. A result read from a " +
          "reviewed unversioned distribution carries mode=unversioned and a warning, with no version. Other " +
          "local snapshots supply version, the release of that snapshot: its content hash as id, its release " +
          "date as effectiveDate and the version its source declares as declaredVersion. The last two are present " +
          "only when known. A result proxied from BioPortal carries no version, since BioPortal identifies no " +
          "release. notation is null when the term has none. " +
          "<br /> <br />A composed rule states values and, optionally, exclude in place of the grouped ontologies, " +
          "branches and classes, and admits the union of its values minus the union of its exclusions. An " +
          "intersection admits what each of its operands admits. A reference is evaluated from the resolved rules it " +
          "carries, under its own includeInactive. A composed rule is answered only from locally served snapshots. An " +
          "operand naming an unserved vocabulary or release returns 422, and a reference without resolved rules " +
          "returns 422 with the reason unresolved-reference. An unknown operand type returns 400 with the reason " +
          "unsupported-operator. Values or exclude beside a non-empty grouped list return 400 with the reason " +
          "malformed-snapshot.", tags = {"Classes"})
  @RequestBody(description = "The `valueConstraints` object is based on a controlled-term field's " +
          "`_valueConstraints`. See [Controlled Terms in the CEDAR JSON Schema Specification]" +
          "(https://metadatacenter.readthedocs.io/en/latest/json-schema-spec/controlled-terms/).",
      required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.terminology.resources.bioportal.swaggermodel.IntegratedRetrieveRequestBody.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of results" + PAGED_POST_ENVELOPE, content = @Content(schema = @Schema(implementation = IntegratedRetrieveResults.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request, including a composed rule that cannot be read"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The request Content-Type is not application/json"),
      @ApiResponse(responseCode = "422", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A pinned release or an explicitly named non-BioPortal source cannot be served, a descendant-leaf branch's ontology is not served locally, or a composed rule names an unserved source or an unresolved reference"),
      @ApiResponse(responseCode = "429", content = @Content(schema = @Schema(implementation = CedarError.class)), description = BIOPORTAL_RATE_LIMITED),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "BioPortal did not answer, or the retrieval did not finish within the server's time limit, which is 25 seconds by default")
  })
  @AnonymousAccess
  @SecurityRequirement(combine = @SecurityRequirementEntry(name = ""))
  public Response cedarIntegratedRetrieve(@NotNull @Valid IntegratedRetrieveBody body) throws CedarException {

    buildAnonymousRequestContext();
    chargeBioPortalAllowance();

    try {
      OffsetPaging.Request paging = OffsetPaging.resolve(body.getLimit(), body.getOffset());

      // An offset inside an upstream page takes two retrievals, and they share the one limit.
      PagedResults<?> results = SearchBudget.within("retrieval", retrievalLimit, () ->
          OffsetPaging.fetch(paging, (p, s) -> {
            SearchBudget.check();
            return terminologyService().integratedRetrieve(body.getValueConstraints(), p, s, apiKey);
          })).envelope(paging.limit(), paging.offset(), null);

      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(results)).build();

    } catch (org.metadatacenter.terms.PinnedVersionUnavailableException e) {
      return org.metadatacenter.util.http.CedarResponse.status(org.metadatacenter.http.CedarResponseStatus.UNPROCESSABLE_ENTITY)
          .errorKey(org.metadatacenter.error.CedarErrorKey.PINNED_VERSION_UNAVAILABLE).message(e.getMessage()).build();
    } catch (org.metadatacenter.terms.UnresolvedReferenceException e) {
      // A referenced revision whose rules the request does not carry cannot be evaluated, so nothing is answered.
      return CedarResponse.status(org.metadatacenter.http.CedarResponseStatus.UNPROCESSABLE_ENTITY)
          .errorReasonKey(org.metadatacenter.error.CedarErrorReasonKey.UNRESOLVED_REFERENCE)
          .message(e.getMessage())
          .build();
    } catch (org.metadatacenter.terms.UnsupportedConstraintException e) {
      // The request is well formed and names a real source, but no backend serving it can apply it.
      return org.metadatacenter.util.http.CedarResponse.status(org.metadatacenter.http.CedarResponseStatus.UNPROCESSABLE_ENTITY)
          .message(e.getMessage()).build();
    } catch (org.metadatacenter.terms.UnresolvedConstraintException e) {
      return CedarResponse.notFound().message(e.getMessage()).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (SearchBudgetExceededException e) {
      throw new CedarDependencyUnavailableException(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }

}
