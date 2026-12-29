package org.metadatacenter.terms.search;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.metadatacenter.constant.HttpConstants;
import io.swagger.v3.oas.annotations.media.Schema;
import org.metadatacenter.util.http.LinkHeaderUtil;
import org.metadatacenter.util.http.PagedListResponse;
import java.sql.SQLException;
import java.util.*;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.paging.PageLimits;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.*;
import org.jspecify.annotations.Nullable;

/**
 * Properties resolve through the same catalog, version identifiers and snapshot provider as
 * classes.
 */
public final class VersionedPropertyService {
  public record Source(@Nullable String sourceSystem, String sourceAcronym, @Nullable String versionId) {
    public Source(String sourceAcronym, @Nullable String versionId) {
      this(null, sourceAcronym, versionId);
    }
  }

  /**
   * A property search, paged by {@code limit} and {@code offset}.
   */
  @JsonIgnoreProperties(ignoreUnknown = false)
  @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record Request(
      String query, @Nullable List<Source> sources, @Nullable List<String> kinds,
      @Schema(description = "How many properties to return, from 1 to " + PageLimits.MAX_LIMIT + ". Defaults to "
          + PageLimits.DEFAULT_LIMIT + "; a larger limit is refused with 400.",
          minimum = "1", maximum = "500", defaultValue = "100")
      @Nullable Integer limit,
      @Schema(description = "How many properties to skip. Defaults to 0. A page must end within the first "
          + "20,000 properties. The response carries no paging links: ask for the next page by sending the offset.",
          minimum = "0", defaultValue = "0")
      @Nullable Integer offset) {

    /** A search paged by {@code limit} and {@code offset}. */
    public static Request paged(String query, @Nullable List<Source> sources, @Nullable List<String> kinds, @Nullable Integer limit,
                                @Nullable Integer offset) {
      return new Request(query, sources, kinds, limit, offset);
    }
  }

  /**
   * A page of properties: {@code totalCount} counts every match, and {@code request} and
   * {@code currentOffset} state the page as CEDAR's paging does. A POST has no URL to link to, so
   * there are no links: the next page is asked for by sending the offset.
   */
  @Schema(requiredProperties = {"totalCount", "request", "currentOffset", "items"})
  public record Result(List<PropertySearchIndex.Hit> items, long totalCount, PagedListResponse.PageRequest request,
                       long currentOffset) {

    static Result at(long total, int offset, int limit, List<PropertySearchIndex.Hit> items) {
      return new Result(items, total, new PagedListResponse.PageRequest(limit, offset), offset);
    }
  }

  public record Detail(
      String sourceSystem, String sourceAcronym, String versionId, SnapshotProperties.Property property) {
    public Detail(String sourceAcronym, String versionId, SnapshotProperties.Property property) {
      this(SourceKey.DEFAULT_SYSTEM, sourceAcronym, versionId, property);
    }
  }

  /**
   * Where a property sits. The children are paged, and nothing counts them, so {@code totalCount} is
   * a lower bound and {@code countCapped} is always true: everything up to this page, and one more
   * when the page came back full.
   */
  public record Hierarchy(
      Detail selected,
      List<SnapshotProperties.Property> ancestors,
      List<SnapshotProperties.Summary> children,
      PagedListResponse.PageRequest request,
      long totalCount,
      long currentOffset,
      boolean countCapped,
      @Nullable Map<String, String> paging) {

    public Hierarchy paged(String requestUrl) {
      return new Hierarchy(selected, ancestors, children, request, totalCount, currentOffset,
          countCapped, links(requestUrl, totalCount, request));
    }
  }

  /** A page of root properties, counted as {@link Hierarchy} counts its children. */
  public record Roots(
      String sourceSystem, String sourceAcronym, String versionId, List<SnapshotProperties.Summary> items,
      PagedListResponse.PageRequest request, long totalCount, long currentOffset, boolean countCapped,
      @Nullable Map<String, String> paging) {

    public Roots(String sourceAcronym, String versionId, List<SnapshotProperties.Summary> items,
                 PagedListResponse.PageRequest request, long totalCount, long currentOffset, boolean countCapped,
                 @Nullable Map<String, String> paging) {
      this(SourceKey.DEFAULT_SYSTEM, sourceAcronym, versionId, items, request, totalCount, currentOffset,
          countCapped, paging);
    }

    public Roots paged(String requestUrl) {
      return new Roots(sourceSystem, sourceAcronym, versionId, items, request, totalCount, currentOffset,
          countCapped, links(requestUrl, totalCount, request));
    }
  }

  /**
   * The most children or roots one request may ask for, and how many it gets by default. The bound
   * is the store's page bound, so a limit the route accepts is one the store can read.
   */
  public static final int MAX_CHILD_LIMIT = SnapshotProperties.MAX_PAGE_SIZE;
  public static final int DEFAULT_CHILD_LIMIT = PageLimits.DEFAULT_LIMIT;

  private static @Nullable Map<String, String> links(String requestUrl, long totalCount,
                                           PagedListResponse.PageRequest request) {
    if (requestUrl == null) {
      return null;
    }
    Map<String, String> links =
        LinkHeaderUtil.getPagingLinkHeaders(requestUrl, totalCount, request.limit(), request.offset());
    links.remove(HttpConstants.HEADER_LINK_TYPE_LAST);
    return links;
  }

  /** The least a page's total can be when nothing counts it. */
  private static long lowerBound(int offset, int returned, int limit) {
    return (long) offset + returned + (returned >= limit ? 1 : 0);
  }

  public record Version(
      String id, @Nullable String declaredVersion, @Nullable String effectiveDate, boolean propertiesAvailable) {}

  public static class NotHeld extends RuntimeException {
    public NotHeld(String message) {
      super(message);
    }
  }

  private record Resolved(String sourceSystem, String acronym, String version, SnapshotProperties properties) {}

  private final CatalogSnapshotProvider provider;
  private final @Nullable SearchIndexStore index;

  public VersionedPropertyService(CatalogSnapshotProvider provider, @Nullable SearchIndexStore index) {
    this.provider = provider;
    this.index = index;
  }

  private Resolved resolve(@Nullable String sourceSystem, @Nullable String acronym, @Nullable String requested)
      throws SQLException {
    if (acronym == null || acronym.isBlank())
      throw new IllegalArgumentException("source_acronym is required");
    String sys = SourceKey.normalizeSystem(sourceSystem);
    var info =
        provider
            // Text in the form of a content identity resolves exactly or not at all.
            .releaseInfo(sys, acronym, ReleaseSelector.parse(requested))
            .orElseThrow(() -> new NotHeld("Ontology release not held for " + acronym));
    var snapshot =
        provider
            .forOntology(sys, acronym, info.versionId())
            .orElseThrow(() -> new NotHeld("Ontology snapshot unavailable for " + acronym));
    if (!snapshot.properties().available())
      throw new IllegalStateException(
          "Properties were not extracted for ontology version " + info.versionId());
    return new Resolved(sys, acronym, info.versionId(), snapshot.properties());
  }

  public Result search(Request request) throws SQLException {
    if (request == null) throw new IllegalArgumentException("A search needs a JSON body");
    SnapshotProperties.queryTokens(request.query());
    int size = request.limit() == null ? PageLimits.DEFAULT_LIMIT : request.limit();
    int start = request.offset() == null ? 0 : request.offset();
    if (size < 1 || size > PageLimits.MAX_LIMIT || start < 0 || start + size > 20_000)
      throw new IllegalArgumentException("limit must be 1–" + PageLimits.MAX_LIMIT + ", offset must not be "
          + "negative, and a page must end within the first 20,000 properties");
    List<String> kinds = request.kinds() == null ? List.of() : request.kinds();
    SnapshotProperties.validateKinds(kinds);
    List<Source> sources = request.sources() == null ? List.of() : request.sources();
    if (sources.size() > 20)
      throw new IllegalArgumentException("At most 20 sources may be searched");
    if (sources.isEmpty()) {
      if (index == null || !index.properties().available())
        throw new IllegalStateException(
            "Corpus-wide property search needs the property tables in the search index");
      List<SourceKey> allowed = new ArrayList<>();
      for (var ontology : provider.catalog().listOntologies())
        if (provider.servesForCorpusSearch(ontology.key())) allowed.add(ontology.key());
      var results =
          index.properties().searchByKey(request.query(), allowed, kinds, start, size);
      return Result.at(results.total(), start, size, named(results.items()));
    }
    List<PropertySearchIndex.Hit> all = new ArrayList<>();
    long total = 0;
    Set<String> seen = new HashSet<>();
    for (Source source : sources) {
      if (source == null) throw new IllegalArgumentException("A source must not be null");
      Resolved resolved = resolve(source.sourceSystem(), source.sourceAcronym(), source.versionId());
      if (!seen.add(resolved.sourceSystem() + "\n" + resolved.acronym() + "\n" + resolved.version())) continue;
      // Snapshot reads for explicitly selected releases. Fetch just enough per source to form the
      // global page.
      long count = 0;
      int chunk = SnapshotProperties.MAX_PAGE_SIZE;
      for (int offset = 0; offset < start + size; offset += chunk) {
        var result =
            resolved
                .properties()
                .search(request.query(), kinds, offset, Math.min(chunk, start + size - offset));
        count = result.total();
        for (var property : result.items())
          all.add(new PropertySearchIndex.Hit(resolved.sourceSystem(), resolved.acronym(), resolved.version(), property));
        if (offset + result.items().size() >= count) break;
      }
      total += count;
    }
    all.sort(
        Comparator.comparing(PropertySearchIndex.Hit::property, PropertyRank.comparator(request.query()))
            .thenComparing(h -> h.property().iri())
            .thenComparing(PropertySearchIndex.Hit::sourceSystem)
            .thenComparing(PropertySearchIndex.Hit::sourceAcronym)
            .thenComparing(h -> h.property().kind())
            .thenComparing(PropertySearchIndex.Hit::versionId));
    return Result.at(total, start, size, named(all.stream().skip(start).limit(size).toList()));
  }

  /** A page of hits with the name the catalog records for each ontology, read once an ontology. */
  private List<PropertySearchIndex.Hit> named(List<PropertySearchIndex.Hit> hits) throws SQLException {
    Map<SourceKey, @Nullable String> names = new HashMap<>();
    List<PropertySearchIndex.Hit> out = new ArrayList<>(hits.size());
    for (var hit : hits) {
      SourceKey key = hit.sourceKey();
      if (!names.containsKey(key))
        names.put(key, provider.catalog().ontologyName(hit.sourceSystem(), hit.sourceAcronym()));
      out.add(hit.named(names.get(key)));
    }
    return out;
  }

  public List<Version> versions(String acronym) throws SQLException {
    return versions(null, acronym);
  }

  public List<Version> versions(@Nullable String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (acronym == null || !provider.serves(sys, acronym))
      throw new NotHeld("Ontology not served locally");
    List<Version> out = new ArrayList<>();
    for (var s : provider.catalog().listSnapshots(sys, acronym)) {
      var snapshot = provider.forOntology(sys, acronym, s.versionId());
      out.add(
          new Version(
              s.versionId(),
              s.declaredVersion(),
              s.effectiveDate(),
              snapshot.isPresent() && snapshot.get().properties().available()));
    }
    return out;
  }

  public Detail find(String acronym, @Nullable String version, String iri, String kind) throws SQLException {
    return find(null, acronym, version, iri, kind);
  }

  public Detail find(@Nullable String sourceSystem, String acronym, @Nullable String version, String iri, String kind)
      throws SQLException {
    if (iri == null || iri.isBlank()) throw new IllegalArgumentException("property_iri is required");
    if (kind == null) throw new IllegalArgumentException("kind is required");
    SnapshotProperties.validateKinds(List.of(kind));
    Resolved r = resolve(sourceSystem, acronym, version);
    return new Detail(
        r.sourceSystem(),
        acronym,
        r.version(),
        r.properties()
            .property(iri, kind)
            .orElseThrow(() -> new NotHeld("Property not in the selected ontology release")));
  }

  public Hierarchy hierarchy(String acronym, String version, String iri, String kind, int offset)
      throws SQLException {
    return hierarchy(null, acronym, version, iri, kind, offset, DEFAULT_CHILD_LIMIT);
  }

  public Hierarchy hierarchy(String acronym, String version, String iri, String kind, int offset, int limit)
      throws SQLException {
    return hierarchy(null, acronym, version, iri, kind, offset, limit);
  }

  public Hierarchy hierarchy(@Nullable String sourceSystem, String acronym, @Nullable String version, String iri,
                             String kind, int offset, int limit) throws SQLException {
    Detail detail = find(sourceSystem, acronym, version, iri, kind);
    Resolved r = resolve(sourceSystem, acronym, detail.versionId());
    List<SnapshotProperties.Property> ancestors = new ArrayList<>();
    for (var parent : r.properties().ancestors(iri, kind)) {
      ancestors.add(r.properties().property(parent.iri(), kind).orElseThrow());
    }
    List<SnapshotProperties.Summary> children = r.properties().children(iri, kind, offset, limit);
    return new Hierarchy(detail, ancestors, children, new PagedListResponse.PageRequest(limit, offset),
        lowerBound(offset, children.size(), limit), offset, true, null);
  }

  public Roots roots(String acronym, String version, String kind, int offset) throws SQLException {
    return roots(null, acronym, version, kind, offset, DEFAULT_CHILD_LIMIT);
  }

  public Roots roots(String acronym, String version, String kind, int offset, int limit) throws SQLException {
    return roots(null, acronym, version, kind, offset, limit);
  }

  public Roots roots(@Nullable String sourceSystem, String acronym, @Nullable String version, String kind, int offset,
                     int limit) throws SQLException {
    if (kind == null) throw new IllegalArgumentException("kind is required");
    SnapshotProperties.validateKinds(List.of(kind));
    Resolved r = resolve(sourceSystem, acronym, version);
    List<SnapshotProperties.Summary> items = r.properties().roots(kind, offset, limit);
    return new Roots(r.sourceSystem(), acronym, r.version(), items, new PagedListResponse.PageRequest(limit, offset),
        lowerBound(offset, items.size(), limit), offset, true, null);
  }
}
