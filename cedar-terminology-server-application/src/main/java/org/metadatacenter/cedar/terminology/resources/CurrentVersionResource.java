package org.metadatacenter.cedar.terminology.resources;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.terms.domainObjects.VersionTriple;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;
import java.io.IOException;
import static org.metadatacenter.constant.CedarQueryParameters.QP_SOURCE_ACRONYM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_SOURCE_SYSTEM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_TERM_IRI;
import static org.metadatacenter.constant.CedarQueryParameters.QP_COLLECTION;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import org.jspecify.annotations.Nullable;

/** One current-version lookup for every kind of constraint frozen on publication. */
@Path("/versions/current")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Versions")
@SecurityRequirement(name = "api_key")
public class CurrentVersionResource extends AbstractTerminologyServerResource {
  public CurrentVersionResource(CedarConfig config) { super(config); }

  @GET
  @Timed
  @Operation(summary = "Resolve a current terminology version",
      description = "Supply exactly one of source_acronym (ontology), term_iri (its owning ontology), "
          + "or collection (value-set collection). Returns the latest local content-hash version triple. "
          + "An unavailable or ambiguous source returns 404; no remote version is substituted.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Current local version triple",
          content = @Content(schema = @Schema(implementation = VersionTriple.class))),
      @ApiResponse(responseCode = "400", description = "Supply exactly one nonblank selector",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", description = "Unauthorized",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "404", description = "Source is not resolvable locally",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", description = "Internal server error",
          content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response resolve(
      @Parameter(description = "Source authority (defaults to bioportal)") @QueryParam(QP_SOURCE_SYSTEM) @Nullable String sourceSystem,
      @Parameter(description = "Ontology acronym") @QueryParam(QP_SOURCE_ACRONYM) @Nullable String source,
      @Parameter(description = "IRI of a term whose ontology should be resolved") @QueryParam(QP_TERM_IRI) @Nullable String term,
      @Parameter(description = "Value-set collection acronym") @QueryParam(QP_COLLECTION) @Nullable String collection)
      throws CedarException {
    var context = buildRequestContext();
    context.must(context.user()).be(LoggedIn);
    var selectors = java.util.stream.Stream.of(source, term, collection).filter(java.util.Objects::nonNull).toList();
    if (selectors.size() != 1 || selectors.get(0).isBlank()) {
      return CedarResponse.badRequest().message("Supply exactly one nonblank source_acronym, term_iri or collection")
          .build();
    }
    try {
      VersionTriple triple = source != null ? terminologyService().resolveCurrentVersion(sourceSystem, source)
          : term != null ? terminologyService().resolveCurrentVersionForClass(term)
          : collection != null ? terminologyService().resolveCurrentVersionForValueSetCollection(sourceSystem, collection) : null;
      return triple == null ? CedarResponse.notFound().build()
          : Response.ok(JsonMapper.STRICT_MAPPER.valueToTree(triple)).build();
    } catch (IOException error) {
      throw bioPortalUnusable(error);
    }
  }
}
