package org.metadatacenter.cedar.terminology.resources.bioportal;

import static org.metadatacenter.constant.CedarQueryParameters.QP_SOURCE_ACRONYM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_TERM_IRI;

import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.terms.util.OffsetPaging;
import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirementEntry;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.hibernate.validator.constraints.NotEmpty;
import org.metadatacenter.cedar.terminology.resources.AbstractTerminologyServerResource;
import org.metadatacenter.cedar.terminology.resources.bioportal.swaggermodel.PagedSearchResults;
import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import static org.metadatacenter.cedar.terminology.util.Constants.*;
import static org.metadatacenter.constant.CedarQueryParameters.QP_EXACT_MATCH;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LIMIT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_MAX_DEPTH;
import static org.metadatacenter.constant.CedarQueryParameters.QP_OFFSET;
import static org.metadatacenter.constant.CedarQueryParameters.QP_Q;
import static org.metadatacenter.constant.CedarQueryParameters.QP_REQUIRE_DEFINITIONS;
import static org.metadatacenter.constant.CedarQueryParameters.QP_SCOPE;
import static org.metadatacenter.constant.CedarQueryParameters.QP_SOURCES;
import static org.metadatacenter.constant.CedarQueryParameters.QP_SUGGEST;

@Path("/bioportal")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Classes")
public class SearchResource extends AbstractTerminologyServerResource {

  private static final List<String> SEARCH_SCOPES = List.of(BP_SEARCH_SCOPE_ALL, BP_SEARCH_SCOPE_CLASSES);

  public SearchResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  /**
   * Search for classes
   */
  @GET
  @Timed
  @Path("/search")
  @Operation(summary = "Search", description = "Search for ontology classes. <br /> <br />"
      + "A credential is optional. This legacy route serves the Template Editor "
      + "and anonymous callers.", tags = {"Classes"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of matching classes" + PAGED_GET_ENVELOPE, content = @Content(schema = @Schema(implementation = PagedSearchResults.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "429", content = @Content(schema = @Schema(implementation = CedarError.class)), description = BIOPORTAL_RATE_LIMITED),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @AnonymousAccess
  @SecurityRequirement(name = "api_key")
  @SecurityRequirement(combine = @SecurityRequirementEntry(name = ""))
  public Response search(
      @Parameter(description = "Search query. Example: melanoma.", required = true)
      @QueryParam(QP_Q) @NotEmpty String q,
      @Parameter(description = "Comma-separated list of search scopes. Accepted values={all, classes}. Both search " +
          "ontology classes. Default: all.")
      @QueryParam(QP_SCOPE) @DefaultValue("all") String scope,
      @Parameter(description = "Comma-separated list of target ontologies. Example: 'NCIT,DOID'. By default, all " +
          "BioPortal ontologies are considered.")
      @QueryParam(QP_SOURCES) String sources,
      @Parameter(description = "Will perform a search specifically geared towards type-ahead suggestions. Default: false.")
      @QueryParam(QP_SUGGEST) boolean suggest,
      @Parameter(description = "Ontology for which the subtree search will be performed. Example: NCIT.")
      @QueryParam(QP_SOURCE_ACRONYM) String source,
      @Parameter(description = "Class identifier that limits the search to the branch rooted on that class. It must be URL " +
          "encoded. Example: http%3A%2F%2Fncicb.nci.nih.gov%2Fxml%2Fowl%2FEVS%2FThesaurus.owl%23C3224.")
      @QueryParam(QP_TERM_IRI) String subtreeRootId,
      @Parameter(description = "Subtree depth.")
      @QueryParam(QP_MAX_DEPTH) @DefaultValue("1") int maxDepth,
      @Parameter(description = LIMIT_DESCRIPTION, schema = @Schema(minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Integer limit,
      @Parameter(description = OFFSET_DESCRIPTION, schema = @Schema(minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Integer offset) throws CedarException {

    CedarRequestContext c = buildAnonymousRequestContext();
    chargeBioPortalAllowance();
    if (uriInfo.getQueryParameters().containsKey("source")
        || uriInfo.getQueryParameters().containsKey("subtree_root_id")) {
      return CedarResponse.badRequest().message("Use source_acronym and term_iri for subtree searches").build();
    }

    try {
      OffsetPaging.Request paging = pagingOf(limit, offset);
      for (String s : scope.split("\\s*,\\s*")) {
        if (!SEARCH_SCOPES.contains(s)) {
          return CedarResponse.badRequest()
              .errorKey(CedarErrorKey.INVALID_INPUT)
              .message("Wrong scope. Accepted values = {all, classes}")
              .build();
        }
      }
      // Sources list
      List<String> sourcesList = new ArrayList<>();
      if (sources != null && !sources.isEmpty()) {
        sourcesList = Arrays.asList(sources.split("\\s*,\\s*"));
      }
      List<String> sourceNames = sourcesList;
      PagedResults results = enveloped(OffsetPaging.fetch(paging, (p, s) ->
          terminologyService().search(q, sourceNames, suggest, source, subtreeRootId,
          maxDepth, p, s, false, true, apiKey)), paging);
      JsonNode output = JsonMapper.STRICT_MAPPER.valueToTree(results);
      return Response.ok().entity(output).build();
    } catch (org.metadatacenter.terms.UnresolvedConstraintException e) {
      return CedarResponse.notFound().message(e.getMessage()).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }

  /**
   * Search for properties
   */
  @GET
  @Timed
  @Path("/property-search")
  @SecurityRequirement(name = "api_key")
  @Operation(summary = "Property search", description = "Search for properties.", tags = {"Properties"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of matching properties" + PAGED_GET_ENVELOPE, content = @Content(schema = @Schema(implementation = PagedSearchResults.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response propertySearch(
      @Parameter(description = "Search query. Example: title.", required = true)
      @QueryParam(QP_Q) @NotEmpty String q,
      @Parameter(description = "Comma-separated list of target ontologies. Example: 'ontologies=BIBFRAME'. By default, all " +
          "BioPortal ontologies are considered.")
      @QueryParam(QP_SOURCES) String sources,
      @Parameter(description = "Restricts results only to the exact matches of the query in the property id, label, or the " +
          "generated label (a label, auto-generated from the id). Default: false.")
      @QueryParam(QP_EXACT_MATCH) boolean exactMatch,
      @Parameter(description = "Filter results only to those that include definitions.")
      @QueryParam(QP_REQUIRE_DEFINITIONS) boolean requireDefinitions,
      @Parameter(description = LIMIT_DESCRIPTION, schema = @Schema(minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Integer limit,
      @Parameter(description = OFFSET_DESCRIPTION, schema = @Schema(minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Integer offset) throws CedarException {

    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    try {
      OffsetPaging.Request paging = pagingOf(limit, offset);
      // Sources list
      List<String> sourcesList = new ArrayList<>();
      if (sources != null && sources.length() > 0) {
        sourcesList = Arrays.asList(sources.split("\\s*,\\s*"));
      }
      List<String> sourceNames = sourcesList;
      PagedResults results = enveloped(OffsetPaging.fetch(paging, (p, s) ->
          terminologyService().propertySearch(q, sourceNames, exactMatch, requireDefinitions,
          p, s, false, true, apiKey)), paging);
      JsonNode output = JsonMapper.STRICT_MAPPER.valueToTree(results);
      return Response.ok().entity(output).build();
    } catch (org.metadatacenter.terms.UnresolvedConstraintException e) {
      return CedarResponse.notFound().message(e.getMessage()).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }
}
