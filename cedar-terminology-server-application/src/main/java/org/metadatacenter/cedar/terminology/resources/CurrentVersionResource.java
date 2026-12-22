package org.metadatacenter.cedar.terminology.resources;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.terms.domainObjects.VersionTriple;
import org.metadatacenter.terms.store.UnversionedSource;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;
import java.io.IOException;
import static org.metadatacenter.constant.CedarQueryParameters.QP_SOURCE_ACRONYM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_SOURCE_SYSTEM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_TERM_IRI;
import static org.metadatacenter.constant.CedarQueryParameters.QP_COLLECTION;
import org.jspecify.annotations.Nullable;

/** One current-version lookup for every kind of constraint frozen on publication. */
@Path("/versions/current")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Versions")
public class CurrentVersionResource extends AbstractTerminologyServerResource {
  public CurrentVersionResource(CedarConfig config) { super(config); }

  @Schema(description = "A reviewed current distribution. No version ID or replay guarantee.",
      requiredProperties = {"mode", "sourceSystem", "sourceAcronym", "warning"},
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record CurrentDistribution(String mode, String sourceSystem, String sourceAcronym, String warning) {}

  @AnonymousAccess
  @GET
  @Timed
  @Operation(summary = "Resolve a current terminology version",
      description = "Supply one of source_acronym (ontology), term_iri (its owning ontology), "
          + "or collection (value-set collection). Returns the latest local version triple or, for a reviewed "
          + "unversioned source acronym, a distribution key and warning without a version ID. "
          + "Supply source_acronym with term_iri to resolve the named source's latest local version only when that "
          + "version holds exactly that term. A term it lacks, or an unversioned source, returns 404. "
          + "An unavailable or ambiguous source returns 404; no remote version is substituted.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Current local release or unversioned distribution",
          content = @Content(schema = @Schema(oneOf = {VersionTriple.class, CurrentDistribution.class}))),
      @ApiResponse(responseCode = "400", description = "Supply one nonblank selector, or source_acronym with term_iri",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "404", description = "Source is not resolvable locally",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", description = "Internal server error",
          content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response resolve(
      @Parameter(description = "Source authority (defaults to bioportal)") @QueryParam(QP_SOURCE_SYSTEM) @Nullable String sourceSystem,
      @Parameter(description = "Ontology acronym") @QueryParam(QP_SOURCE_ACRONYM) @Nullable String source,
      @Parameter(description = "IRI of a term whose ontology should be resolved, or that source_acronym must hold") @QueryParam(QP_TERM_IRI) @Nullable String term,
      @Parameter(description = "Value-set collection acronym") @QueryParam(QP_COLLECTION) @Nullable String collection)
      throws CedarException {
    var selectors = java.util.stream.Stream.of(source, term, collection).filter(java.util.Objects::nonNull).toList();
    boolean termInSource = source != null && term != null && collection == null;
    if (selectors.size() != 1 && !termInSource || selectors.stream().anyMatch(String::isBlank)) {
      return CedarResponse.badRequest().message("Supply exactly one nonblank source_acronym, term_iri or collection, "
          + "or source_acronym together with term_iri").build();
    }
    try {
      if (source != null && term != null) {
        VersionTriple held = terminologyService().resolveCurrentVersionForClass(sourceSystem, source, term);
        return held == null ? CedarResponse.notFound().build()
            : Response.ok(JsonMapper.STRICT_MAPPER.valueToTree(held)).build();
      }
      if (source != null && terminologyService().servesUnversioned(sourceSystem, source)) {
        return Response.ok(new CurrentDistribution("unversioned", UnversionedSource.SYSTEM,
            source, UnversionedSource.warning(source))).build();
      }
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
