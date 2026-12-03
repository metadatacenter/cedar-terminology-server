package org.metadatacenter.cedar.terminology.resources.bioportal;

import static org.metadatacenter.constant.CedarPathParameters.PP_ACRONYM;

import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.terms.util.OffsetPaging;
import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectWriter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirementEntry;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.cedar.cache.Cache;
import org.metadatacenter.cedar.terminology.resources.AbstractTerminologyServerResource;
import org.metadatacenter.cedar.terminology.resources.bioportal.swaggermodel.PagedOntologyClasses;
import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.OntologyClass;
import org.metadatacenter.terms.domainObjects.TreeNode;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.util.json.JsonMapper;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.concurrent.ExecutionException;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.constant.CedarPathParameters.PP_ONTOLOGY;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LANG;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LIMIT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_OFFSET;

@Path("/bioportal")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Classes")
@SecurityRequirement(name = "api_key")
public class ClassResource extends AbstractTerminologyServerResource {

  public ClassResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @GET
  @Timed
  @Path("ontologies/{acronym}/classes/{id}")
  @Operation(summary = "Find class", description = "Find class (either regular or provisional) by ontology and class id. "
      + "A missing class returns 404 with a CedarError, including for locally served ontologies. Upstream failures "
      + "remain distinguishable from absence.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The class", content = @Content(schema = @Schema(implementation = OntologyClass.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findClass(
      @Parameter(description = "Full class IRI, percent-encoded once as one path segment. A literal percent sign is encoded as %25; " +
          "literal plus signs and percent escapes retain their RDF identity after transport decoding. Examples: http://data.bioontology.org/provisional_classes/" +
          "4f82a7f0-bbba-0133-b23e-005056010074 (provisional class). " +
          "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224 (regular class).", required = true)
      @PathParam(PP_ID) @Encoded String id,
      @Parameter(description = "BioPortal ontology identifier. Examples: NCIT, FMA, OBI.", required = true)
      @PathParam(PP_ACRONYM) String ontology,
      @Parameter(description = "Optional BCP-47 language for the returned label (e.g. fr). Honored for "
          + "locally-served ontologies; ignored for BioPortal-proxied ones.")
      @QueryParam(QP_LANG) String lang) throws
      CedarException {
    CedarRequestContext ctx = buildRequestContext();
    ctx.must(ctx.user()).be(LoggedIn);
    try {
      OntologyClass c = terminologyService.findClass(id, ontology, apiKey, lang);
      if (c == null) {
        return CedarResponse.notFound().errorKey(CedarErrorKey.INVALID_INPUT)
            .message("The ontology " + ontology + " does not contain the requested class.").build();
      }
      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(c)).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }

  @GET
  @Timed
  @Path("ontologies/{acronym}/classes")
  @Operation(summary = "Get classes", description = "Get all classes from a specific ontology (including both regular and provisional classes).")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of the ontology's classes" + PAGED_GET_ENVELOPE, content = @Content(schema = @Schema(implementation = PagedOntologyClasses.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findAllClassesForOntology(
      @Parameter(description = "BioPortal ontology identifier. Examples: NCIT, FMA, OBI.", required = true)
      @PathParam(PP_ACRONYM) String ontology,
      @Parameter(description = LIMIT_DESCRIPTION)
      @QueryParam(QP_LIMIT) Integer limit,
      @Parameter(description = OFFSET_DESCRIPTION)
      @QueryParam(QP_OFFSET) Integer offset) throws CedarException {
    CedarRequestContext ctx = buildRequestContext();
    ctx.must(ctx.user()).be(LoggedIn);
    OffsetPaging.Request paging = pagingOf(limit, offset);
    try {
      PagedResults<OntologyClass> classes =
          enveloped(OffsetPaging.fetch(paging, (p, s) ->
          terminologyService.findAllClassesInOntology(ontology, p, s, apiKey)), paging);
      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(classes)).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }

  @GET
  @Timed
  @Path("ontologies/{acronym}/classes/{id}/tree")
  @Operation(summary = "Get class tree", description = "Get class tree (only for regular classes).")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The paths from the ontology's roots down to the class", content = @Content(array = @ArraySchema(schema = @Schema(implementation = TreeNode.class)))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findClassTree(
      @Parameter(description = "Class identifier. Example: http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224.", required = true)
      @PathParam(PP_ID) @Encoded String id,
      @Parameter(description = "BioPortal ontology identifier. Examples: NCIT, FMA, OBI.", required = true)
      @PathParam(PP_ACRONYM) String ontology) throws
      CedarException {
    CedarRequestContext ctx = buildRequestContext();
    ctx.must(ctx.user()).be(LoggedIn);
    try {
      boolean isFlat = Cache.isFlat(ontology);
      List<TreeNode> tree = terminologyService.getClassTree(id, ontology, isFlat, apiKey);
      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(tree)).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    } catch (ExecutionException e) {
      throw bioPortalUnusable(e);
    }
  }

  @GET
  @Timed
  @Path("ontologies/{acronym}/classes/{id}/children")
  @Operation(summary = "Get class children", description = "Get class children (only for regular classes).")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of the class's children" + PAGED_GET_ENVELOPE, content = @Content(schema = @Schema(implementation = PagedOntologyClasses.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findClassChildren(
      @Parameter(description = "Class identifier. Example: http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224.", required = true)
      @PathParam(PP_ID) @Encoded String id,
      @Parameter(description = "BioPortal ontology identifier. Examples: NCIT, FMA, OBI.", required = true)
      @PathParam(PP_ACRONYM) String ontology,
      @Parameter(description = LIMIT_DESCRIPTION)
      @QueryParam(QP_LIMIT) Integer limit,
      @Parameter(description = OFFSET_DESCRIPTION)
      @QueryParam(QP_OFFSET) Integer offset) throws CedarException {
    CedarRequestContext ctx = buildRequestContext();
    ctx.must(ctx.user()).be(LoggedIn);
    OffsetPaging.Request paging = pagingOf(limit, offset);
    try {
      PagedResults<OntologyClass> children = enveloped(OffsetPaging.fetch(paging, (p, s) ->
          terminologyService.getClassChildren(id, ontology, p,
          s, apiKey)), paging);
      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(children)).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }


  @GET
  @Timed
  @Path("ontologies/{acronym}/classes/{id}/descendants")
  @Operation(summary = "Get class descendants", description = "Get class descendants. <br /> <br />A credential is "
      + "optional. The route was opened to anonymous callers in 2019 for CEDAR's public metadata viewer, and it "
      + "has served them in every release since.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of the class's descendants" + PAGED_GET_ENVELOPE, content = @Content(schema = @Schema(implementation = PagedOntologyClasses.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  // swagger-core gives every method the class's api_key requirement. An entry with a blank name adds
  // the empty alternative beside it, which is how OpenAPI says that a credential is optional.
  @SecurityRequirement(combine = @SecurityRequirementEntry(name = ""))
  @AnonymousAccess
  public Response findClassDescendants(
      @Parameter(description = "Full class IRI, percent-encoded once as one path segment. A literal percent sign is encoded as %25; " +
          "literal plus signs and percent escapes retain their RDF identity after transport decoding. Examples: http://data.bioontology.org/provisional_classes/" +
          "4f82a7f0-bbba-0133-b23e-005056010074 (provisional class). " +
          "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224 (regular class).", required = true)
      @PathParam(PP_ID) @Encoded String id,
      @Parameter(description = "BioPortal ontology identifier. Examples: NCIT, FMA, OBI.", required = true)
      @PathParam(PP_ACRONYM) String ontology,
      @Parameter(description = LIMIT_DESCRIPTION)
      @QueryParam(QP_LIMIT) Integer limit,
      @Parameter(description = OFFSET_DESCRIPTION)
      @QueryParam(QP_OFFSET) Integer offset)
      throws CedarException {
    CedarRequestContext ctx = buildAnonymousRequestContext();
    OffsetPaging.Request paging = pagingOf(limit, offset);
    try {
      PagedResults<OntologyClass> descendants = enveloped(OffsetPaging.fetch(paging, (p, s) ->
          terminologyService.getClassDescendants(id, ontology,
          p, s, apiKey)), paging);
      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(descendants)).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }

  @GET
  @Timed
  @Path("ontologies/{acronym}/classes/{id}/parents")
  @Operation(summary = "Get class parents", description = "Get class parents.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The class's parents", content = @Content(array = @ArraySchema(schema = @Schema(implementation = OntologyClass.class)))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findClassParents(
      @Parameter(description = "Class identifier. Example: http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224.", required = true)
      @PathParam(PP_ID) @Encoded String id,
      @Parameter(description = "BioPortal ontology identifier. Examples: NCIT, FMA, OBI.", required = true)
      @PathParam(PP_ACRONYM) String ontology)
      throws CedarException {
    CedarRequestContext ctx = buildRequestContext();
    ctx.must(ctx.user()).be(LoggedIn);
    try {
      List<OntologyClass> descendants = terminologyService.getClassParents(id, ontology, apiKey);
      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(descendants)).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }

  @GET
  @Timed
  @Path("classes/provisional")
  @Operation(summary = "Get provisional classes", description = "Get provisional classes (including provisional value sets and provisional values).")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of provisional classes" + PAGED_GET_ENVELOPE, content = @Content(schema = @Schema(implementation = PagedOntologyClasses.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findAllProvisionalClasses(
      @Parameter(description = LIMIT_DESCRIPTION)
      @QueryParam(QP_LIMIT) Integer limit,
      @Parameter(description = OFFSET_DESCRIPTION)
      @QueryParam(QP_OFFSET) Integer offset) throws CedarException {
    CedarRequestContext ctx = buildRequestContext();
    ctx.must(ctx.user()).be(LoggedIn);
    OffsetPaging.Request paging = pagingOf(limit, offset);
    try {
      PagedResults<OntologyClass> classes = enveloped(OffsetPaging.fetch(paging, (p, s) ->
          terminologyService.findAllProvisionalClasses(null, p, s, apiKey)), paging);
      // This line ensures that @class type annotations are included for each element in the list
      //ObjectWriter writer = JsonMapper.STRICT_MAPPER.writerFor(new TypeReference<PagedResults<OntologyClass>>() {});
      //return Response.ok().entity(JsonMapper.STRICT_MAPPER.readTree(writer.writeValueAsString(classes))).build();
      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(classes)).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }

  @GET
  @Timed
  @Path("ontologies/{acronym}/classes/provisional")
  @Operation(summary = "Get all provisional classes in a particular ontology", description = "Get all provisional classes in a particular ontology (including provisional value sets and " +
          "provisional values)")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of the ontology's provisional classes" + PAGED_GET_ENVELOPE, content = @Content(schema = @Schema(implementation = PagedOntologyClasses.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findAllProvisionalClassesForOntology(
      @Parameter(description = "BioPortal ontology identifier. Examples: NCIT, FMA, OBI.", required = true)
      @PathParam(PP_ACRONYM) String ontology,
      @Parameter(description = LIMIT_DESCRIPTION)
      @QueryParam(QP_LIMIT) Integer limit,
      @Parameter(description = OFFSET_DESCRIPTION)
      @QueryParam(QP_OFFSET) Integer offset) throws CedarException {
    CedarRequestContext ctx = buildRequestContext();
    ctx.must(ctx.user()).be(LoggedIn);
    OffsetPaging.Request paging = pagingOf(limit, offset);
    try {
      PagedResults<OntologyClass> classes =
          enveloped(OffsetPaging.fetch(paging, (p, s) ->
          terminologyService.findAllProvisionalClasses(ontology, p, s, apiKey)), paging);
      // This line ensures that @class type annotations are included for each element in the list
      ObjectWriter writer = JsonMapper.STRICT_MAPPER.writerFor(new TypeReference<PagedResults<OntologyClass>>() {
      });
      return Response.ok().entity(JsonMapper.STRICT_MAPPER.readTree(writer.writeValueAsString(classes))).build();
    } catch (HTTPException e) {
      return relayedBioPortalFailure(e);
    } catch (IOException e) {
      throw bioPortalUnusable(e);
    }
  }

}
