package org.metadatacenter.cedar.terminology.resources;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.terms.search.BatchResourceDescription;
import org.metadatacenter.terms.search.ResourceDescription;
import org.metadatacenter.terms.search.ResourceDescriptionService;
import org.metadatacenter.terms.search.TerminologyLinksContract;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.http.CedarResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.sql.SQLException;
import org.jspecify.annotations.Nullable;

/** Read-only single and batched lookups using CEDAR constraint identity and the core model links schema. */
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
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      operationId = "describeTerminologyResources",
      summary = "Resolve public links for a bounded batch of CEDAR constraint references",
      description = "Resolves 1 to 100 correlated CEDAR constraint references in deterministic request order using "
          + "the same authority, type, IRI and version resolution contract as POST /resources/description. Exact "
          + "duplicate references are deduplicated within the batch. Each valid correlation key receives either a "
          + "resolved ResourceDescription or an independent CedarError; one malformed reference, missing pin, or "
          + "transient store failure does not discard other results.")
  @RequestBody(
      required = true,
      description = "Bounded batch of 1 to 100 correlated constraint references (at most 256 KiB).",
      content = @Content(
          schema = @Schema(implementation = BatchResourceDescription.Request.class),
          examples = @ExampleObject(
              name = "mixedBatch",
              summary = "Pinned class and latest value set in one request",
              value = "{\"items\":[{\"key\":\"k1\",\"reference\":{\"type\":\"class\",\"sourceSystem\":\"bioportal\","
                  + "\"sourceAcronym\":\"DOID\",\"termIri\":\"http://purl.obolibrary.org/obo/DOID_9351\","
                  + "\"version\":{\"id\":\"e1dc041e\"}}},{\"key\":\"k2\",\"reference\":{\"type\":\"valueSet\","
                  + "\"sourceSystem\":\"epa\",\"sourceAcronym\":\"EPA-PFAS\","
                  + "\"termBaseIri\":\"https://cdxapps.epa.gov/oms-substance-registry-services/substance-list-details/477\","
                  + "\"version\":\"latest\"}}]}")))
  @io.swagger.v3.oas.annotations.responses.ApiResponses({
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "200",
          description = "Per-key descriptions and independent item errors in deterministic request order",
          content = @Content(schema = @Schema(implementation = BatchResourceDescription.Response.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "400",
          description = "Invalid batch envelope, malformed JSON, empty or oversized items array, or invalid, duplicate, or ambiguous correlation keys",
          content = @Content(schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "413",
          description = "Batch request or serialized response exceeds maximum allowed size",
          content = @Content(schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "415",
          description = "Unsupported media type",
          content = @Content(schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class))),
      @io.swagger.v3.oas.annotations.responses.ApiResponse(
          responseCode = "500",
          description = "Unexpected error encoding the batch response; response carries errorId",
          content = @Content(schema = @Schema(implementation = org.metadatacenter.util.http.CedarError.class)))
  })
  public Response describeBatch(@io.swagger.v3.oas.annotations.Parameter(hidden = true) @Nullable InputStream input) {
    final byte[] body;
    try {
      body = readBounded(input, maxRequestBytes);
    } catch (TerminologyLinksContract.InvalidBatchRequestException e) {
      return CedarResponse.status(e.statusCode()).message(e.getMessage()).build();
    } catch (IOException e) {
      return CedarResponse.status(400).message("Could not read batch request body").build();
    }
    return describeBatchBytes(body);
  }

  Response describeBatchBytes(byte @Nullable [] body) {
    try {
      if (body == null || body.length == 0) {
        return CedarResponse.status(400).message("A JSON batch request body with an items array is required").build();
      }
      if (body.length > maxRequestBytes) {
        return CedarResponse.status(413)
            .message("Batch request exceeds the maximum allowed size of " + maxRequestBytes + " bytes").build();
      }
      var items = TerminologyLinksContract.readBatchRequest(body);
      BatchResourceDescription.Response result = service.describeBatch(items);
      byte[] payload = JsonMapper.STRICT_MAPPER.writeValueAsBytes(result);
      if (payload.length > maxResponseBytes) {
        return CedarResponse.status(413)
            .message("Batch response exceeds the maximum allowed size; request fewer items per batch").build();
      }
      return Response.ok(payload, MediaType.APPLICATION_JSON_TYPE)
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
