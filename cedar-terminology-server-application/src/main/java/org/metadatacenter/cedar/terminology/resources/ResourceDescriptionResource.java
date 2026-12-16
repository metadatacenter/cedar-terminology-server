package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.terms.search.BatchResourceDescription;
import org.metadatacenter.terms.search.ResourceDescription;
import org.metadatacenter.terms.search.ResourceDescriptionService;
import org.metadatacenter.terms.search.ResourceRevisions;
import org.metadatacenter.terms.search.TerminologyLinksContract;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.http.CedarResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

import static org.metadatacenter.constant.CedarQueryParameters.QP_SOURCE;

/**
 * Read-only single and batched lookups using CEDAR constraint identity and the core model links schema.
 *
 * <p>The batch route has a negotiated revision extension. A client that lists
 * {@value ResourceRevisions#MEDIA_TYPE} in {@code Accept} receives a validator with each description
 * and the revision of each source; the plain request body is unchanged, so the first request of a new
 * client is one an older server also accepts. A client may then send that media type as the request
 * content type, giving each item the validator it holds, and receives {@code unchanged} in place of a
 * description that has not changed. The answer is always HTTP 200 with independent item outcomes. A
 * server without the extension answers the first request with the plain shape and the second with 415,
 * from which the client falls back. {@code GET /resources/revision} reports source revisions alone, with
 * an entity tag, for a client that only needs to learn whether anything it shows has changed.
 */
@Path("/resources")
@Produces(MediaType.APPLICATION_JSON)
public class ResourceDescriptionResource {
  private static ResourceDescriptionService service = new ResourceDescriptionService(null);
  private final int maxRequestBytes;
  private final int maxResponseBytes;

  public ResourceDescriptionResource() {
    this(BatchResourceDescription.MAX_REQUEST_BYTES, BatchResourceDescription.MAX_RESPONSE_BYTES);
  }

  ResourceDescriptionResource(int maxRequestBytes, int maxResponseBytes) {
    this.maxRequestBytes = maxRequestBytes;
    this.maxResponseBytes = maxResponseBytes;
  }

  public static void injectService(ResourceDescriptionService value) { service = value; }

  @AnonymousAccess
  @POST
  @Path("/description")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(operationId = "describeTerminologyResource", summary = "Resolve public links for a CEDAR constraint reference")
  @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ResourceDescription.Reference.class)))
  @io.swagger.v3.oas.annotations.responses.ApiResponses({
      @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Constraint identity and optional public links",
          content = @Content(schema = @Schema(implementation = ResourceDescription.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "Invalid constraint reference",
          content = @Content(schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "Source, resource or exact version unavailable",
          content = @Content(schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "415", description = "Unsupported media type",
          content = @Content(schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class)))
  })
  public Response describe(@io.swagger.v3.oas.annotations.Parameter(hidden = true) @Nullable JsonNode input) {
    try {
      return Response.ok(JsonMapper.STRICT_MAPPER.valueToTree(service.describe(
          TerminologyLinksContract.readReference(input))))
          .header("Cache-Control", "private, no-cache").build();
    } catch (ResourceDescriptionService.NotFoundException e) {
      return CedarResponse.status(404).message(e.getMessage()).build();
    } catch (IllegalArgumentException e) {
      return CedarResponse.status(400).message(e.getMessage()).build();
    } catch (SQLException e) {
      return CedarResponse.internalServerError().message("Could not describe the terminology resource").exception(e).build();
    }
  }

  @AnonymousAccess
  @POST
  @Path("/describe")
  @Consumes({MediaType.APPLICATION_JSON, ResourceRevisions.MEDIA_TYPE})
  @Produces({MediaType.APPLICATION_JSON, ResourceRevisions.MEDIA_TYPE})
  @Operation(
      operationId = "describeTerminologyResources",
      summary = "Resolve public links for a bounded batch of CEDAR constraint references",
      description = "Resolves 1 to 100 correlated CEDAR constraint references in deterministic request order using "
          + "the same authority, type, IRI and version resolution contract as POST /resources/description. Exact "
          + "duplicate references are deduplicated within the batch. Each valid correlation key receives either a "
          + "resolved ResourceDescription or an independent CedarError; one malformed reference, missing pin, or "
          + "transient store failure does not discard other results. A client that accepts "
          + ResourceRevisions.MEDIA_TYPE + " receives the revision extension: a validator with each description "
          + "and the revision of each named source. Sending that media type as the request content type lets each "
          + "item carry ifNoneMatch; every reference is resolved again under current rules, and one whose "
          + "description is unchanged is answered with unchanged and its validator instead of the description. "
          + "The extension never answers 304.")
  @RequestBody(
      required = true,
      description = "Bounded batch of 1 to 100 correlated constraint references (at most 256 KiB).",
      content = {
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = BatchResourceDescription.Request.class),
              examples = @ExampleObject(
                  name = "mixedBatch",
                  summary = "Pinned class and latest value set in one request",
                  value = "{\"items\":[{\"key\":\"k1\",\"reference\":{\"type\":\"class\",\"sourceSystem\":\"bioportal\","
                      + "\"sourceAcronym\":\"DOID\",\"termIri\":\"http://purl.obolibrary.org/obo/DOID_9351\","
                      + "\"version\":{\"id\":\"e1dc041e\"}}},{\"key\":\"k2\",\"reference\":{\"type\":\"valueSet\","
                      + "\"sourceSystem\":\"epa\",\"sourceAcronym\":\"EPA-PFAS\","
                      + "\"termBaseIri\":\"https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/477\","
                      + "\"version\":\"latest\"}}]}")),
          @Content(
              mediaType = ResourceRevisions.MEDIA_TYPE,
              schema = @Schema(implementation = BatchResourceDescription.RevalidationRequest.class),
              examples = @ExampleObject(
                  name = "revalidation",
                  summary = "Revalidate a held description and resolve a new reference",
                  value = "{\"items\":[{\"key\":\"k1\",\"reference\":{\"type\":\"class\",\"sourceSystem\":\"bioportal\","
                      + "\"sourceAcronym\":\"DOID\",\"termIri\":\"http://purl.obolibrary.org/obo/DOID_9351\"},"
                      + "\"ifNoneMatch\":\"v1-3q2YvG0bHn0y4N8xJxQ1aA\"},{\"key\":\"k2\",\"reference\":{\"type\":\"ontology\","
                      + "\"sourceAcronym\":\"DOID\"}}]}"))
      })
  @io.swagger.v3.oas.annotations.responses.ApiResponses({
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "200",
          description = "Per-key descriptions and independent item errors in deterministic request order",
          content = {
              @Content(
                  mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = BatchResourceDescription.Response.class)),
              @Content(
                  mediaType = ResourceRevisions.MEDIA_TYPE,
                  schema = @Schema(implementation = BatchResourceDescription.RevisionResponse.class))
          }),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "400",
          description = "Invalid batch envelope, malformed JSON, empty or oversized items array, or invalid, duplicate, or ambiguous correlation keys",
          content = @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "413",
          description = "Batch request or serialized response exceeds maximum allowed size",
          content = @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "415",
          description = "Unsupported media type; an older server also answers a revalidation request this way",
          content = @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "500",
          description = "Unexpected error encoding the batch response; response carries errorId",
          content = @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class)))
  })
  public Response describeBatch(@Context @Nullable HttpHeaders headers,
                                @io.swagger.v3.oas.annotations.Parameter(hidden = true) @Nullable InputStream input) {
    final byte[] body;
    try {
      body = readBounded(input, maxRequestBytes);
    } catch (TerminologyLinksContract.InvalidBatchRequestException e) {
      return CedarResponse.status(e.statusCode()).message(e.getMessage()).build();
    } catch (IOException e) {
      return CedarResponse.status(400).message("Could not read batch request body").build();
    }
    return describeBatchBytes(body, BatchMode.of(
        headers == null ? null : headers.getMediaType(),
        headers == null ? null : headers.getHeaderString(HttpHeaders.ACCEPT)));
  }

  /** A batch request without negotiation headers, as an older client sends it. */
  public Response describeBatch(@Nullable InputStream input) {
    return describeBatch(null, input);
  }

  /** Which shape a batch request and its answer take. */
  enum BatchMode {
    /** The plain request and answer every client and server understand. */
    LEGACY,
    /** A plain request from a client that accepts the revision extension. */
    NEGOTIATED,
    /** A request whose items may carry validators; only the revision extension can answer it. */
    REVALIDATION;

    static BatchMode of(@Nullable MediaType contentType, @Nullable String accept) {
      if (contentType != null && isRevisionType(contentType)) return REVALIDATION;
      return acceptsRevisions(accept) ? NEGOTIATED : LEGACY;
    }

    boolean revisions() { return this != LEGACY; }

    // Only an explicit listing negotiates the extension. A wildcard is what an older client sends, and
    // it must keep receiving the plain shape.
    static boolean acceptsRevisions(@Nullable String accept) {
      if (accept == null) return false;
      for (String range : accept.split(",")) {
        try {
          MediaType type = MediaType.valueOf(range.trim());
          if (!isRevisionType(type)) continue;
          String quality = type.getParameters().get("q");
          if (quality == null || Double.parseDouble(quality.trim()) > 0) return true;
        } catch (IllegalArgumentException ignored) {
          // An unparsable range negotiates nothing.
        }
      }
      return false;
    }

    private static boolean isRevisionType(MediaType type) {
      MediaType revision = MediaType.valueOf(ResourceRevisions.MEDIA_TYPE);
      return revision.getType().equalsIgnoreCase(type.getType())
          && revision.getSubtype().equalsIgnoreCase(type.getSubtype());
    }
  }

  Response describeBatchBytes(byte @Nullable [] body) {
    return describeBatchBytes(body, BatchMode.LEGACY);
  }

  Response describeBatchBytes(byte @Nullable [] body, BatchMode mode) {
    try {
      if (body == null || body.length == 0) {
        return CedarResponse.status(400).message("A JSON batch request body with an items array is required").build();
      }
      if (body.length > maxRequestBytes) {
        return CedarResponse.status(413)
            .message("Batch request exceeds the maximum allowed size of " + maxRequestBytes + " bytes").build();
      }
      var items = TerminologyLinksContract.readBatchRequest(body, mode == BatchMode.REVALIDATION);
      byte[] payload = mode.revisions()
          ? JsonMapper.STRICT_MAPPER.writeValueAsBytes(service.describeBatchWithRevisions(items))
          : JsonMapper.STRICT_MAPPER.writeValueAsBytes(service.describeBatch(items));
      if (payload.length > maxResponseBytes) {
        return CedarResponse.status(413)
            .message("Batch response exceeds the maximum allowed size; request fewer items per batch").build();
      }
      return Response.ok(payload, mode.revisions()
              ? MediaType.valueOf(ResourceRevisions.MEDIA_TYPE) : MediaType.APPLICATION_JSON_TYPE)
          .header("Cache-Control", "private, no-cache").build();
    } catch (TerminologyLinksContract.InvalidBatchRequestException e) {
      return CedarResponse.status(e.statusCode()).message(e.getMessage()).build();
    } catch (IllegalArgumentException e) {
      return CedarResponse.status(400).message(e.getMessage()).build();
    } catch (IOException e) {
      return CedarResponse.internalServerError()
          .message("Could not encode the terminology resource batch response").exception(e).build();
    }
  }

  @AnonymousAccess
  @GET
  @Path("/revision")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      operationId = "describeTerminologyResourceRevisions",
      summary = "Report the current revision of terminology sources whose descriptions a client holds",
      description = "Returns an opaque revision for each named source acronym, at most 100. A revision changes "
          + "when the source starts or stops being served, a release is added or removed, latest moves, or the "
          + "current release's identity or stored public-link presentation changes. A client compares them with "
          + "the revisions it received from POST /resources/describe and revalidates descriptions only from "
          + "sources that changed. The answer carries a strong entity tag and answers If-None-Match with 304, "
          + "so an unchanged poll transfers no body. Revisions are computed from public catalog data and reused "
          + "for at most two seconds.")
  @io.swagger.v3.oas.annotations.responses.ApiResponses({
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "200",
          description = "Revision of each named source",
          content = @Content(schema = @Schema(implementation = ResourceRevisions.Signal.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "304",
          description = "The revisions are those the entity tag in If-None-Match names"),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "400",
          description = "More than 100 sources, or a blank, oversized or control-character acronym",
          content = @Content(schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class)))
  })
  public Response revisions(
      @Parameter(
          name = QP_SOURCE,
          in = ParameterIn.QUERY,
          description = "Source acronym, repeated for each source; duplicates are answered once.",
          array = @ArraySchema(maxItems = ResourceRevisions.MAX_SOURCES,
              schema = @Schema(type = "string", minLength = 1, maxLength = BatchResourceDescription.MAX_TOKEN_LENGTH)))
      @QueryParam(QP_SOURCE) @Nullable List<String> sources,
      @Parameter(
          name = "If-None-Match",
          in = ParameterIn.HEADER,
          description = "Entity tag of a previous answer for the same sources.")
      @HeaderParam(HttpHeaders.IF_NONE_MATCH) @Nullable String ifNoneMatch) {
    Set<String> acronyms = new LinkedHashSet<>();
    if (sources != null) {
      for (String source : sources) {
        if (source == null || source.isBlank() || source.length() > BatchResourceDescription.MAX_TOKEN_LENGTH
            || !source.equals(source.trim()) || source.chars().anyMatch(Character::isISOControl)) {
          return CedarResponse.status(400).message("Each source must be a nonblank acronym of at most "
              + BatchResourceDescription.MAX_TOKEN_LENGTH + " characters").build();
        }
        acronyms.add(source);
      }
    }
    if (acronyms.size() > ResourceRevisions.MAX_SOURCES) {
      return CedarResponse.status(400).message("At most " + ResourceRevisions.MAX_SOURCES + " sources may be named").build();
    }
    final byte[] payload;
    try {
      payload = JsonMapper.STRICT_MAPPER.writeValueAsBytes(service.sourceRevisions(acronyms));
    } catch (IOException e) {
      return CedarResponse.internalServerError().message("Could not encode the terminology source revisions")
          .exception(e).build();
    }
    String tag = ResourceRevisions.entityTag(payload);
    if (ResourceRevisions.matchesIfNoneMatch(ifNoneMatch, tag)) {
      return Response.notModified(new EntityTag(tag)).header("Cache-Control", "private, no-cache").build();
    }
    return Response.ok(payload, MediaType.APPLICATION_JSON_TYPE).tag(new EntityTag(tag))
        .header("Cache-Control", "private, no-cache").build();
  }

  private static byte[] readBounded(@Nullable InputStream input, int maxBytes) throws IOException {
    if (input == null) {
      return new byte[0];
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[Math.min(8192, Math.max(1, maxBytes + 1))];
    int total = 0;
    int read;
    while ((read = input.read(buffer)) != -1) {
      total += read;
      if (total > maxBytes) {
        throw new TerminologyLinksContract.InvalidBatchRequestException(413,
            "Batch request exceeds the maximum allowed size of " + maxBytes + " bytes");
      }
      out.write(buffer, 0, read);
    }
    return out.toByteArray();
  }
}
