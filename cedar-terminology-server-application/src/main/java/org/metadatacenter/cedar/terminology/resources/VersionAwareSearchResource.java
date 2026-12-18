package org.metadatacenter.cedar.terminology.resources;

import io.swagger.v3.oas.annotations.Parameter;
import com.codahale.metrics.MetricRegistry;
import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.terms.paging.PageLimits;
import org.metadatacenter.terms.search.HierarchyLookup;
import org.metadatacenter.terms.search.HierarchyResponse;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.SelectionEventRequest;
import org.metadatacenter.terms.search.SelectionEventResponse;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.AsyncPickerTelemetryWriter;
import org.metadatacenter.terms.store.PickerTelemetryStore.SelectionEvent;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;

import java.sql.SQLException;

import static org.metadatacenter.constant.CedarQueryParameters.QP_KIND;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LIMIT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_OFFSET;
import static org.metadatacenter.constant.CedarQueryParameters.QP_SOURCE_ACRONYM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_SOURCE_SYSTEM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_TERM_IRI;
import static org.metadatacenter.constant.CedarQueryParameters.QP_VERSION_ID;
import org.jspecify.annotations.Nullable;

/**
 * Version-aware search, at a new root path rather than under {@code /bioportal}.
 *
 * That namespace exists because CEDAR proxied BioPortal, and this is not a BioPortal client: it
 * searches the local versioned store at a named version or the current one, and reports per source
 * which version answered and whether a constraint on it can be pinned. It replaces
 * {@code /bioportal/search} once that route's consumers have moved.
 *
 * The request and response shapes are designed in
 * {@code cedar-development/ops/VERSIONING-ROADMAP.md}, "The Search API".
 */
@Path("/search")
@Produces(MediaType.APPLICATION_JSON)
public class VersionAwareSearchResource extends AbstractTerminologyServerResource {

  private static @Nullable VersionAwareSearchService searchService;
  private static @Nullable AsyncPickerTelemetryWriter telemetryWriter;

  private final MetricRegistry metrics;

  public VersionAwareSearchResource(CedarConfig cedarConfig) {
    this(cedarConfig, new MetricRegistry());
  }

  public VersionAwareSearchResource(CedarConfig cedarConfig, MetricRegistry metrics) {
    super(cedarConfig);
    this.metrics = metrics;
  }

  /**
   * The service, or null when no catalog is configured. Null is the whole point: this endpoint
   * assumes the local store and reports that it is unavailable rather than answering from BioPortal,
   * so a caller is never handed unpinnable results believing that pinning was available.
   */
  public static void injectSearchService(@Nullable VersionAwareSearchService service) {
    VersionAwareSearchResource.searchService = service;
  }

  /** Optional asynchronous writer for shadow-logged picker selection events, or null when disabled. */
  public static void injectTelemetryWriter(@Nullable AsyncPickerTelemetryWriter writer) {
    VersionAwareSearchResource.telemetryWriter = writer;
  }

  @AnonymousAccess
  @POST
  @Timed
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(operationId = "versionAwareSearch",
      summary = "Version-aware search",
      description = "Search the local terminology store at a named version or the current one, across the "
          + "constraint types a controlled-term field can carry: ontology, branch, class and valueSet. "
          + "Returns per-type counts and each type's first page, and describes every source it searched — "
          + "the version that answered, and whether a constraint on it can be pinned. Each type's block is paged by "
          + "limit (1 to " + PageLimits.MAX_LIMIT + ", default " + PageLimits.DEFAULT_LIMIT + "; a larger limit is "
          + "refused with 400) and offset, and carries totalCount, countCapped, request and currentOffset. A POST "
          + "has no URL to link to, so a block carries no paging links: ask for the next page by sending the next "
          + "offset. Snapshot branch searches retain at most "
          + "1,000 matching branches per named source; leaves do not consume that budget. Their countCapped is true "
          + "only when at least one source has additional matching branches beyond that window. An empty or omitted "
          + "query browses explicitly named sources through their snapshots, including indexed current sources. "
          + "Empty corpus-wide searches are refused.",
      tags = {"Search"})
  @RequestBody(description = "The query, the constraint types to answer, and the sources to search. A source "
      + "names the version to search it at, or none to search the current one. Keys are the versioned "
      + "value-constraint specification's, so a result can become a constraint entry without translation.",
      required = true, content = @Content(schema = @Schema(implementation = SearchRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Results, and the sources that produced them", content = @Content(schema = @Schema(implementation = SearchResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A request the server will not answer"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The request Content-Type is not application/json"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No local terminology store is configured")
  })
  public Response search(SearchRequest request) throws CedarException {
    if (searchService == null) {
      return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
          .message("Version-aware search needs the local terminology store, and no catalog is configured.")
          .build();
    }
    if (request == null) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .message("A search needs a JSON body.")
          .build();
    }
    try {
      SearchResponse response = searchService.search(request);
      countPinnedLabelRequest(request);
      return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(response)).build();
    } catch (VersionAwareSearchService.BadSearchRequestException e) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .message(e.getMessage())
          .build();
    } catch (SQLException e) {
      throw new CedarProcessingException(e);
    }
  }

  // Count requests, including those without a picker selection. Keep metric names
  // fixed and independent of the query text, user, ontology and version ID.
  private void countPinnedLabelRequest(SearchRequest request) {
    String query = request.queryOrEmpty();
    if (query.isEmpty() || request.sourcesOrEmpty().stream().noneMatch(s -> s.version() != null)) return;
    var types = request.typesOrAll();
    if (!types.contains(SearchRequest.TYPE_CLASS) && !types.contains(SearchRequest.TYPE_BRANCH)) return;
    String bucket = switch (query.codePointCount(0, query.length())) {
      case 1 -> "one";
      case 2 -> "two";
      case 3 -> "three";
      default -> "longer";
    };
    metrics.counter("terminology.search.pinnedLabels." + bucket).inc();
  }

  @AnonymousAccess
  @POST
  @Timed
  @Path("/selections")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(operationId = "recordSearchSelection",
      summary = "Record a shadow-logged picker selection",
      description = "Queues a non-PII ontology/term selection together with its shown position "
          + "into the asynchronous picker telemetry store for offline ranking evaluation and future "
          + "calibration. Never blocks search or mutates the ontology catalog.",
      tags = {"Search"})
  @RequestBody(description = "Selection context including query, picker surface, sourceAcronym, 0-based shownRank, and 0-based offset.",
      required = true, content = @Content(schema = @Schema(implementation = SelectionEventRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "202", description = "Event validated and handed to the asynchronous telemetry writer",
          content = @Content(schema = @Schema(implementation = SelectionEventResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Missing or invalid selection event fields"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The caller asked for a representation other than application/json"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The request Content-Type is not application/json"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The local ranking store could not be read; the detail is logged under errorId"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Picker telemetry is not configured or disabled")
  })
  public Response recordSelectionEvent(@Nullable SelectionEventRequest request) throws CedarException {
    AsyncPickerTelemetryWriter writer = telemetryWriter;
    if (writer == null) {
      return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
          .message("Picker selection telemetry is not configured on this server.")
          .build();
    }
    if (request == null) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .message("A selection event needs a JSON body.")
          .build();
    }
    try {
      VersionAwareSearchService svc = searchService;
      SelectionEvent event = svc != null
          ? svc.enrichSelectionEvent(request)
          : request.toValidatedEvent(java.time.Instant.now(), null, null);
      boolean queued = writer.enqueue(event);
      return Response.accepted()
          .entity(JsonMapper.STRICT_MAPPER.valueToTree(new SelectionEventResponse(true, queued)))
          .build();
    } catch (VersionAwareSearchService.BadSearchRequestException e) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .message(e.getMessage())
          .build();
    } catch (SQLException e) {
      throw new CedarProcessingException(e);
    }
  }

  @AnonymousAccess
  @GET
  @Timed
  @Path("/hierarchy")
  @Operation(operationId = "versionAwareSearchHierarchy",
      summary = "Where a term sits in its ontology",
      description = "The chain of ancestors above a term, root first, and what hangs directly below it. "
          + "A search result names a term; whether it is the right term is a question about its "
          + "neighbourhood, and two concepts with one label are told apart by nothing else. "
          + "Always answered from one release's snapshot, because a hierarchy belongs to a release "
          + "and a term's parent can move between two of them. With version_id, the release is that one. "
          + "Without it, the release is the one an unpinned search of the source reads. "
          + "Children are alphabetical and paged by limit and offset; the answer carries totalCount, request, "
          + "currentOffset and paging, which holds links to the first, previous, next and last pages of children. "
          + "With kind=valueSet, the term is a value set and the children are its values. The source must be "
          + "a value-set collection, and a release holds the value set only where values hang below it.",
      tags = {"Search"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The term's ancestors and children", content = @Content(schema = @Schema(implementation = HierarchyResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A request naming no term, or a kind other than class, branch or valueSet"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such release, a release without that term, a term the current release does not hold, or a value set asked of a source that is not a value-set collection"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No local terminology store is configured")
  })
  public Response hierarchy(@Parameter(description = "Source authority (defaults to bioportal).")
                            @QueryParam(QP_SOURCE_SYSTEM) @Nullable String sourceSystem,
                            @QueryParam(QP_SOURCE_ACRONYM) String sourceAcronym,
                            @QueryParam(QP_TERM_IRI) String termIri,
                            @QueryParam(QP_VERSION_ID) String versionId,
                            @Parameter(description = "How many children to skip. Defaults to 0.",
                                schema = @Schema(minimum = "0", defaultValue = "0"))
                            @QueryParam(QP_OFFSET) @DefaultValue("0") int offset,
                            @Parameter(description = "How many children to return, from 1 to "
                                + VersionAwareSearchService.MAX_CHILD_LIMIT + ". Defaults to "
                                + VersionAwareSearchService.CHILD_LIMIT + ". A larger limit is refused with 400.",
                                schema = @Schema(minimum = "1", maximum = "500", defaultValue = "100"))
                            @QueryParam(QP_LIMIT) Integer limit,
                            @Parameter(description = "The constraint kind the term is asked about: class, branch or "
                                + "valueSet. Defaults to a class or branch, which read the same tree.",
                                schema = @Schema(allowableValues = {"class", "branch", "valueSet"}))
                            @QueryParam(QP_KIND) String kind) throws CedarException {
    if (searchService == null) {
      return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
          .message("A hierarchy comes from the local terminology store, and no catalog is configured.")
          .build();
    }
    if (sourceAcronym == null || sourceAcronym.isBlank() || termIri == null || termIri.isBlank()) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .message("A hierarchy needs source_acronym and term_iri. An IRI addresses a term only within a source.")
          .build();
    }
    try {
      refusePageNumbers();
      int childLimit = limit == null ? VersionAwareSearchService.CHILD_LIMIT : limit;
      if (childLimit < 1 || childLimit > VersionAwareSearchService.MAX_CHILD_LIMIT || offset < 0) {
        return CedarResponse.badRequest()
            .errorKey(CedarErrorKey.INVALID_INPUT)
            .message("limit must be between 1 and " + VersionAwareSearchService.MAX_CHILD_LIMIT
                + ", and offset must not be negative.")
            .build();
      }
      boolean valueSet = SearchRequest.TYPE_VALUE_SET.equals(kind);
      if (kind != null && !kind.isBlank() && !valueSet
          && !SearchRequest.TYPE_CLASS.equals(kind) && !SearchRequest.TYPE_BRANCH.equals(kind)) {
        return CedarResponse.badRequest()
            .errorKey(CedarErrorKey.INVALID_INPUT)
            .message("kind must be class, branch or valueSet.")
            .parameter(QP_KIND, kind)
            .build();
      }
      HierarchyLookup lookup = searchService.hierarchy(sourceSystem, sourceAcronym, termIri, versionId, offset,
          childLimit, valueSet);
      if (lookup instanceof HierarchyLookup.Found found) {
        return Response.ok().entity(JsonMapper.STRICT_MAPPER.valueToTree(
            found.hierarchy().paged(childLimit, uriInfo.getRequestUri().toString()))).build();
      }
      if (lookup instanceof HierarchyLookup.ReleaseNotHeld unheld) {
        return CedarResponse.notFound()
            .errorKey(CedarErrorKey.RESOURCE_NOT_FOUND)
            .message("No release of " + unheld.acronym() + " held locally answers to "
                + unheld.versionId() + ", so nothing was read. A release is named by the whole "
                + "content hash the catalog reports, not an abbreviation of it.")
            .build();
      }
      if (lookup instanceof HierarchyLookup.TermNotInRelease absent) {
        return CedarResponse.notFound()
            .errorKey(CedarErrorKey.RESOURCE_NOT_FOUND)
            .message("Release " + absent.versionId() + " of " + absent.acronym()
                + " does not contain " + absent.termIri()
                + ". Another release of the same source may contain it.")
            .build();
      }
      if (lookup instanceof HierarchyLookup.TermNotHeld absent) {
        return CedarResponse.notFound()
            .errorKey(CedarErrorKey.RESOURCE_NOT_FOUND)
            .message("The store holds no term " + absent.termIri() + " in "
                + absent.acronym() + ".")
            .build();
      }
      if (lookup instanceof HierarchyLookup.NotValueSetCollection notCollection) {
        return CedarResponse.notFound()
            .errorKey(CedarErrorKey.RESOURCE_NOT_FOUND)
            .message(notCollection.acronym() + " is not a value-set collection, so no release of it holds "
                + "the value set " + notCollection.termIri() + ".")
            .build();
      }
      // Every permitted case is handled above, so this is a case added to the sealed type without a
      // message of its own. A guard for each rather than a cast for the last: the cast would compile
      // for exactly as long as the assumption held and then fail here at runtime instead.
      throw new CedarProcessingException(
          new IllegalStateException("unhandled hierarchy lookup: " + lookup));
    } catch (SQLException e) {
      throw new CedarProcessingException(e);
    }
  }
}
