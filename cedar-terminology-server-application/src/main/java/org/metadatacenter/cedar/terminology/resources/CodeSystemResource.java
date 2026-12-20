package org.metadatacenter.cedar.terminology.resources;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.terms.codesystem.CodeSystemRegistry;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;

import java.sql.SQLException;

import static org.metadatacenter.constant.CedarQueryParameters.QP_INCLUDE_CATALOG;

/**
 * Authoritative CodeSystem registry translating between canonical FHIR {@code (system, version,
 * code)} triples and CEDAR terminology identities.
 */
@Path("/code-systems")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "CodeSystems")
public class CodeSystemResource {

  private static volatile CodeSystemRegistry registry = CodeSystemRegistry.loadDefault();

  public static void injectRegistry(@Nullable CodeSystemRegistry value) {
    registry = value == null ? CodeSystemRegistry.loadDefault() : value;
  }

  @AnonymousAccess
  @GET
  @Timed
  @Operation(
      operationId = "listCodeSystems",
      summary = "List authoritative CodeSystem mappings",
      description = "Returns the versioned curated CodeSystem registry table (SNOMED CT, LOINC, NCIt, "
          + "ICD-10, RxNorm, UCUM, OBO Foundry, and standard authorities) with local availability. "
          + "Pass include_catalog=true to also include locally ingested catalog CodeSystems (such as HL7/FHIR packages).")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Authoritative CodeSystem mappings",
          content = @Content(schema = @Schema(implementation = CodeSystemRegistry.RegistryListing.class))),
      @ApiResponse(responseCode = "500", description = "Could not read the local terminology catalog",
          content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response list(
      @Parameter(description = "Include locally ingested catalog CodeSystems in addition to the curated table.")
      @QueryParam(QP_INCLUDE_CATALOG) @DefaultValue("false") boolean includeCatalog) {
    try {
      return Response.ok(JsonMapper.STRICT_MAPPER.valueToTree(registry.list(includeCatalog))).build();
    } catch (SQLException e) {
      return CedarResponse.internalServerError()
          .message("Could not read the terminology catalog")
          .exception(e)
          .build();
    }
  }

  @AnonymousAccess
  @POST
  @Timed
  @Path("/resolve")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      operationId = "resolveCodeSystems",
      summary = "Resolve FHIR CodeSystem triples and CEDAR terminology identities",
      description = "Batch bidirectional translation between canonical FHIR (system, version, code) — "
          + "including inline system|version canonicals — and CEDAR (sourceSystem, sourceAcronym, sourceIri, "
          + "version, termIri). Prefers locally held snapshot notations when available and reports explicit "
          + "unheld diagnostics for unheld release pins without substituting latest.")
  @RequestBody(required = true,
      content = @Content(schema = @Schema(implementation = CodeSystemRegistry.ResolveRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Per-item resolution outcomes in request order",
          content = @Content(schema = @Schema(implementation = CodeSystemRegistry.ResolveResponse.class))),
      @ApiResponse(responseCode = "400", description = "Missing body, empty batch, or batch size exceeds limit",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "415", description = "The request Content-Type is not application/json",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", description = "Could not read the local terminology store",
          content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response resolve(CodeSystemRegistry.@Nullable ResolveRequest request) {
    try {
      return Response.ok(JsonMapper.STRICT_MAPPER.valueToTree(registry.resolveBatch(request))).build();
    } catch (IllegalArgumentException e) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .message(e.getMessage())
          .build();
    } catch (SQLException e) {
      return CedarResponse.internalServerError()
          .message("Could not read the terminology store")
          .exception(e)
          .build();
    }
  }
}
