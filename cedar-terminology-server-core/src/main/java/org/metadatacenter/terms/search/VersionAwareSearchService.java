package org.metadatacenter.terms.search;

import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SearchRequest.SourceSelector;
import org.metadatacenter.terms.search.SearchResponse.BranchHit;
import org.metadatacenter.terms.search.SearchResponse.ClassHit;
import org.metadatacenter.terms.search.SearchResponse.Hit;
import org.metadatacenter.terms.search.SearchResponse.MatchedLabel;
import org.metadatacenter.terms.search.SearchResponse.OntologyHit;
import org.metadatacenter.terms.search.SearchResponse.SourceBlock;
import org.metadatacenter.terms.search.SearchResponse.TermRef;
import org.metadatacenter.terms.search.SearchResponse.TypeResults;
import org.metadatacenter.terms.search.SearchResponse.ValueSetHit;
import org.metadatacenter.terms.search.SearchResponse.VersionInfo;
import org.metadatacenter.terms.paging.PageLimits;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.CatalogStore.RankingSnapshot;
import org.metadatacenter.terms.store.DefiningOntologyMatcher;
import org.metadatacenter.terms.store.PickerTelemetryStore.SelectionEvent;
import org.metadatacenter.terms.store.TermFoldComparator;
import org.metadatacenter.terms.store.TermIdentifiers;
import org.metadatacenter.terms.util.OffsetPaging;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.UnversionedSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Searches the local terminology store at a named version or the current one, across the constraint
 * types a controlled-term field can carry.
 *
 * The design, and why this is not a parameter on {@code /bioportal/search}, is in
 * {@code cedar-development/ops/VERSIONING-ROADMAP.md}, "The Search API". In short: that route takes no version, so
 * an author who pins a constraint to an older ontology and then searches is searching the current
 * one, and can select a term the pinned version does not contain.
 *
 * <p>Two limits of this implementation, both reported rather than hidden:
 * <ul>
 *   <li>Only locally-served sources are searched. A source the store does not hold is reported
 *       {@code unavailable}, never quietly omitted — proxying it to BioPortal is designed but not
 *       built, and reporting it as {@code proxied} while returning none of its terms would be the
 *       silent wrong answer this endpoint exists to prevent.</li>
 *   <li>Without a cross-snapshot index, a search must name its sources. Searching the whole served
 *       corpus would otherwise mean opening and querying every snapshot in the catalog, one SQLite
 *       file at a time; when an index is configured, corpus-wide queries run against it.</li>
 * </ul>
 */
public class VersionAwareSearchService {

  /** How many matches of one type are counted before the count becomes a ceiling. */
  static final int COUNT_CAP = 1000;

  /**
   * Where counting a corpus-wide match stops.
   *
   * Exact below it, "more than" above. Counting every match of a broad query means deduplicating a
   * large part of the corpus — "cell" takes 3.2 seconds unbounded and 40 milliseconds here, measured
   * 2026-08-13 — and nobody acts on the difference between ten thousand rows and three hundred
   * thousand.
   */
  static final int FACET_CAP = 10_000;

  /**
   * The shortest corpus-wide query the server will answer.
   *
   * A single character matches a large fraction of 24 million names, and the cost is in reaching the
   * cap rather than in the cap itself: "a" took 18.6 seconds where "melanoma" takes 0.11, measured
   * 2026-08-13. Two characters is not a filter on what an author can look for — it is the point at
   * which a search of everything is a search rather than an enumeration.
   */
  static final int MIN_CORPUS_QUERY_LENGTH = 2;

  /** Deep enough for any vocabulary the store holds, and a bound on a hierarchy that cycles. */
  private static final int MAX_ANCESTOR_DEPTH = 32;

  /** Children shown at once. A SNOMED node can have hundreds; the count says how many were left. */
  public static final int CHILD_LIMIT = PageLimits.DEFAULT_LIMIT;
  /** The most children one request may ask for. */
  public static final int MAX_CHILD_LIMIT = PageLimits.MAX_LIMIT;

  /** How many descendants a branch row illustrates. */
  private static final int EXAMPLE_COUNT = 3;


  /** Default soft bonus added to {@code ontology_prior} when a matched concept has a textual definition. */
  public static final double DEFAULT_DEFINITION_BONUS = 0.12;
  /** Default soft definition bonus for folded branch rows (which display descendant counts rather than definitions). */
  public static final double DEFAULT_BRANCH_DEFINITION_BONUS = 0.06;
  /** Default capped logarithmic branch-breadth bonus (saturates at 1,000 descendants). */
  public static final double DEFAULT_BRANCH_BREADTH_BONUS = 0.15;

  private final CatalogSnapshotProvider provider;
  private final @Nullable SearchIndexStore index;
  private final boolean rankingEnabled;
  private final boolean definitionBeforePrior;
  private final double definitionBonus;
  private final double branchDefinitionBonus;
  private final double branchBreadthBonus;

  private static final long RANKING_REFRESH_INTERVAL_NANOS = 60_000_000_000L;
  private final Object rankingLock = new Object();
  private volatile @Nullable RankingSnapshot cachedRanking;
  private volatile @Nullable String cachedRankingComputedAt;
  private volatile long rankingCheckedAtNanos;

  public VersionAwareSearchService(CatalogSnapshotProvider provider) {
    this(provider, null, true, false, DEFAULT_DEFINITION_BONUS);
  }

  /**
   * @param index the cross-snapshot index, or null when none is configured. Without it a search must
   *              name its sources: the alternative is opening every snapshot in the catalog per query.
   */
  public VersionAwareSearchService(CatalogSnapshotProvider provider, @Nullable SearchIndexStore index) {
    this(provider, index, true, false, DEFAULT_DEFINITION_BONUS);
  }

  public VersionAwareSearchService(CatalogSnapshotProvider provider, @Nullable SearchIndexStore index,
                                   boolean rankingEnabled, boolean definitionBeforePrior) {
    this(provider, index, rankingEnabled, definitionBeforePrior, DEFAULT_DEFINITION_BONUS);
  }

  public VersionAwareSearchService(CatalogSnapshotProvider provider, @Nullable SearchIndexStore index,
                                   boolean rankingEnabled, boolean definitionBeforePrior,
                                   double definitionBonus) {
    this(provider, index, rankingEnabled, definitionBeforePrior, definitionBonus,
        DEFAULT_BRANCH_DEFINITION_BONUS, DEFAULT_BRANCH_BREADTH_BONUS);
  }

  public VersionAwareSearchService(CatalogSnapshotProvider provider, @Nullable SearchIndexStore index,
                                   boolean rankingEnabled, boolean definitionBeforePrior,
                                   double definitionBonus, double branchDefinitionBonus,
                                   double branchBreadthBonus) {
    this.provider = provider;
    this.index = index;
    this.rankingEnabled = rankingEnabled;
    this.definitionBeforePrior = definitionBeforePrior;
    this.definitionBonus = Math.max(0.0, definitionBonus);
    this.branchDefinitionBonus = Math.max(0.0, branchDefinitionBonus);
    this.branchBreadthBonus = Math.max(0.0, branchBreadthBonus);
  }

  /**
   * Current ranking snapshot from the catalog, cached in memory and refreshed when
   * {@code ontology_prior.computed_at} advances. Returns {@link RankingSnapshot#EMPTY} when ranking
   * is disabled or the catalog has no ranking tables yet.
   */
  private RankingSnapshot rankingSnapshot() throws SQLException {
    if (!rankingEnabled) {
      return RankingSnapshot.EMPTY;
    }
    long now = System.nanoTime();
    RankingSnapshot current = cachedRanking;
    if (current != null && (now - rankingCheckedAtNanos) < RANKING_REFRESH_INTERVAL_NANOS) {
      return current;
    }
    synchronized (rankingLock) {
      current = cachedRanking;
      if (current != null && (System.nanoTime() - rankingCheckedAtNanos) < RANKING_REFRESH_INTERVAL_NANOS) {
        return current;
      }
      String latestComputedAt = provider.catalog().latestPriorComputedAt().orElse(null);
      if (current == null || !Objects.equals(latestComputedAt, cachedRankingComputedAt)) {
        current = provider.catalog().loadRankingSnapshot();
        cachedRanking = current;
        cachedRankingComputedAt = latestComputedAt;
      }
      rankingCheckedAtNanos = System.nanoTime();
      return current;
    }
  }

  /**
   * Validates a client selection event and enriches omitted {@code isDefining} and
   * {@code formulaVersion} fields from the server's active ranking snapshot.
   */
  public SelectionEvent enrichSelectionEvent(SelectionEventRequest request) throws SQLException {
    RankingSnapshot ranking = rankingSnapshot();
    Boolean serverDefining = null;
    if (request.isDefining() == null && request.termIri() != null && !request.termIri().isBlank()
        && request.sourceAcronym() != null && !request.sourceAcronym().isBlank()) {
      serverDefining = DefiningOntologyMatcher.isDefining(
          request.sourceAcronym().trim(), request.termIri().trim(), ranking.basePrefixes());
    }
    return request.toValidatedEvent(java.time.Instant.now(), serverDefining, ranking.formulaVersion());
  }

  /** The cross-snapshot index, which a caller asks for only once {@code useIndex} has found one. */
  private SearchIndexStore index() {
    SearchIndexStore index = this.index;
    if (index == null)
      throw new IllegalStateException("No cross-snapshot index is configured");
    return index;
  }

  /** A request the server will not answer, as opposed to one whose answer is empty. */
  public static class BadSearchRequestException extends RuntimeException {
    public BadSearchRequestException(String message) {
      super(message);
    }
  }

  public SearchResponse search(SearchRequest request) throws SQLException {
    List<String> types = validatedTypes(request.typesOrAll());
    String query = request.queryOrEmpty();
    int[] range = pagingOf(request);
    int offset = range[0];
    int limit = range[1];

    List<Resolved> resolved = resolveSources(request.sourcesOrEmpty(), request.wantsVersions());
    // Keyed by (sourceSystem, acronym) so an ontology hit can add the source it names without
    // duplicating a block the request already asked for, while allowing same-acronym coexistence
    // across distinct authorities.
    Map<SourceKey, SourceBlock> blocks = new LinkedHashMap<>();
    for (Resolved r : resolved) {
      blocks.putIfAbsent(r.displayKey(), r.block());
    }
    List<Resolved> searchable = resolved.stream().filter(Resolved::isLocal).toList();

    // The index answers whenever nothing is pinned and it holds what the catalog serves. Narrowing
    // to an ontology is not a different kind of search — it is the same search over less — so it
    // keeps the index's matching, its label paging and its counts. These cases force the snapshot
    // path instead: a pinned version, because the index holds current versions and no others; and a
    // named source the index is behind on or has never indexed, because answering it from the index
    // would credit hits to the catalog-current version its block reports — or return none for a
    // source that is served — and a named snapshot is affordable in a way the whole corpus is not.
    // The corpus-wide case has no such escape, so it reports the indexed version on each block
    // instead (see the hit loop below).
    boolean pinned = request.sourcesOrEmpty().stream().anyMatch(s -> s.version() != null);
    boolean namedSources = !request.sourcesOrEmpty().isEmpty();
    // An empty query browses explicitly named sources. The text index requires a search term;
    // snapshots already provide bounded browsing, including the branch eligibility predicate.
    boolean browse = query.isEmpty() && namedSources;
    boolean useIndex = index != null && !pinned && !browse && resolved.stream().allMatch(Resolved::isLocal);
    if (useIndex && namedSources) {
      for (Resolved source : searchable) {
        String current = source.block().version() == null ? null : source.block().version().id();
        Optional<String> indexedVer = index().indexedVersion(source.catalogSystem(), source.acronym());
        if (indexedVer.isEmpty() || !indexedVer.get().equals(current)) {
          useIndex = false;
          break;
        }
      }
    }
    boolean corpusWide = useIndex && !namedSources;
    if (corpusWide && query.length() < MIN_CORPUS_QUERY_LENGTH) {
      throw new BadSearchRequestException(query.isEmpty()
          ? "A corpus-wide search needs a query."
          : "A corpus-wide search needs at least " + MIN_CORPUS_QUERY_LENGTH
              + " characters. Name a source to search it with fewer.");
    }
    Map<SourceKey, CatalogStore.IndexedRelease> indexed = corpusWide ? servedIndexReleases() : Map.of();
    List<SourceKey> scope = corpusWide
        ? List.copyOf(indexed.keySet())
        : searchable.stream().map(Resolved::catalogKey).toList();
    var descriptions = ResourceDescriptionService.forSearchResponse(provider);
    if (!useIndex && searchable.isEmpty() && needsASource(types) && request.sourcesOrEmpty().isEmpty()) {
      throw new BadSearchRequestException(needsASourceMessage(types));
    }
    // A value set is reached through the collection that holds it, which the index does not record.
    // A corpus-wide request therefore searches every collection the catalog knows — a bounded set,
    // and one the author should not have to name to be shown what is in it.
    List<Resolved> collections = corpusWide && types.contains(SearchRequest.TYPE_VALUE_SET)
        ? valueSetCollections()
        : List.of();
    for (Resolved collection : collections) {
      blocks.putIfAbsent(collection.displayKey(), collection.block());
    }

    boolean bothLabels = types.contains(SearchRequest.TYPE_CLASS) && types.contains(SearchRequest.TYPE_BRANCH);
    // Keep the two bounded SQL queries for browsing, where every concept matches.
    Map<Resolved, SnapshotStore.LabelMatches> snapshotLabels = new LinkedHashMap<>();
    if (!useIndex && bothLabels && !query.isEmpty()) {
      for (Resolved source : searchable) {
        snapshotLabels.put(source, source.servedStore().searchClassAndBranchLabels(query, COUNT_CAP, COUNT_CAP + 1));
      }
    }
    RankingSnapshot ranking = useIndex && (types.contains(SearchRequest.TYPE_CLASS)
        || types.contains(SearchRequest.TYPE_BRANCH)) && !scope.isEmpty() ? rankingSnapshot() : RankingSnapshot.EMPTY;
    SearchIndexStore.LabelPages pages = useIndex && !scope.isEmpty() && bothLabels
        ? index().searchLabelPagesByKey(query, scope, offset, limit, FACET_CAP,
            foldOrder(query, false, ranking), foldOrder(query, true, ranking),
            types.contains(SearchRequest.TYPE_ONTOLOGY)) : null;
    // A named source already resolved its addressing namespace. Falling back to the
    // catalog default here could give an indexed hit a different system from its block.
    Map<SourceKey, String> systems = new LinkedHashMap<>();
    for (Resolved source : searchable) systems.putIfAbsent(source.catalogKey(), source.block().sourceSystem());
    Map<String, TypeResults> results = new LinkedHashMap<>();
    for (String type : SearchRequest.ALL_TYPES) {
      if (!types.contains(type)) {
        continue;
      }
      if (!useIndex && (SearchRequest.TYPE_CLASS.equals(type) || SearchRequest.TYPE_BRANCH.equals(type))) {
        results.put(type, snapshotPage(query, searchable, snapshotLabels, request.lang(),
            SearchRequest.TYPE_BRANCH.equals(type), offset, limit));
        continue;
      }
      boolean branch = SearchRequest.TYPE_BRANCH.equals(type);
      SearchIndexStore.LabelPage page = null;
      if (branch || SearchRequest.TYPE_CLASS.equals(type)) {
        if (scope.isEmpty()) {
          page = new SearchIndexStore.LabelPage(List.of(), 0, 0);
        } else if (pages != null) {
          page = branch ? pages.branches() : pages.classes();
        } else {
          page = index().searchLabelPageByKey(query, scope, branch, offset, limit, FACET_CAP, foldOrder(query, branch, ranking));
        }
      }
      List<? extends Hit> all = switch (type) {
        case SearchRequest.TYPE_ONTOLOGY -> ontologyHits(query, resolved, useIndex, request.ordersOntologiesByMatches(),
            scope, systems, pages == null ? null : pages.vocabulary());
        case SearchRequest.TYPE_CLASS, SearchRequest.TYPE_BRANCH ->
            corpusHits(query, branch, scope, ranking, Objects.requireNonNull(page).hits(), systems);
        case SearchRequest.TYPE_VALUE_SET -> valueSetHits(query, corpusWide ? collections : searchable);
        default -> List.of();
      };
      // Ontology hits need a block even when they only matched by catalog name. For indexed
      // hits use the exact release that admitted them into the scope, even if latest has moved.
      if (useIndex || SearchRequest.TYPE_ONTOLOGY.equals(type)) {
        for (Hit hit : all) {
          SourceKey displayKey = SourceKey.of(hit.sourceSystem(), hit.sourceAcronym());
          if (blocks.containsKey(displayKey)) continue;
          CatalogStore.IndexedRelease release = indexed.get(displayKey);
          if (release == null && !displayKey.isBioPortal()) {
            release = indexed.get(SourceKey.bioPortal(hit.sourceAcronym()));
          }
          blocks.put(displayKey, release == null
              ? resolveSource(new SourceSelector(hit.sourceSystem(), hit.sourceAcronym(), null)).block()
              : indexedSourceBlock(release, hit.sourceSystem(), descriptions));
        }
      }
      results.put(type, page != null
          ? facetedPage(all, offset, limit, page)
          : paged(all, offset, limit,
              !SearchRequest.TYPE_ONTOLOGY.equals(type) && all.size() >= COUNT_CAP));
    }
    return describeResponse(new SearchResponse(query, List.copyOf(blocks.values()), results), descriptions, searchable);
  }

  private SearchResponse describeResponse(SearchResponse response, ResourceDescriptionService descriptions,
                                          List<Resolved> searchable)
      throws SQLException {
    Map<SourceKey, SourceBlock> sources = new LinkedHashMap<>();
    for (var source : response.sources()) {
      if (SourceBlock.SERVED_LOCAL.equals(source.served())) {
        var ref = reference(source, "ontology", source.sourceIri());
        source = source.withLinks(descriptions.linksFor(ref));
        var profile = descriptions.presentationFor(ref);
        if (profile.isPresent() && Objects.equals(source.authority(), profile.get().sourceSystem()))
          source = source.withAuthorityLabel(profile.get().authorityLabel());
      }
      sources.put(SourceKey.of(source.sourceSystem(), source.sourceAcronym()), source);
    }
    Map<String, TypeResults> results = new LinkedHashMap<>();
    for (var entry : response.results().entrySet()) {
      var page = entry.getValue();
      List<Hit> hits = new ArrayList<>();
      for (var hit : page.collection()) {
        var source = sources.get(SourceKey.of(hit.sourceSystem(), hit.sourceAcronym()));
        if (source == null || !SourceBlock.SERVED_LOCAL.equals(source.served())) { hits.add(hit); continue; }
        switch (hit) {
          case ClassHit h -> {
            // Expanded constraints look up one IRI in one resolved release. Keep the navigation
            // path separate and avoid snapshot reads for ordinary label and corpus searches.
            if (searchable.size() == 1
                && searchable.get(0).displayKey().equals(SourceKey.of(h.sourceSystem(), h.sourceAcronym()))
                && SearchResponse.MATCH_IDENTIFIER.equals(h.matchType())) {
              h = h.withParents(directParents(searchable.get(0).servedStore(), h.termIri()));
            }
            hits.add(h.withLinks(descriptions.linksFor(reference(source, "class", h.termIri()))));
          }
          case BranchHit h ->
              hits.add(h.withLinks(descriptions.linksFor(reference(source, "branch", h.termBaseIri()))));
          case ValueSetHit h ->
              hits.add(h.withLinks(descriptions.linksFor(reference(source, "valueSet", h.termBaseIri()))));
          case OntologyHit h -> hits.add(h.withLinks(source.links()));
          default -> hits.add(hit);
        }
      }
      results.put(entry.getKey(), new TypeResults(page.totalCount(), page.countCapped(), page.distinctLabelCount(),
          page.distinctLabelCountCapped(), hits, page.request(), page.currentOffset()));
    }
    return new SearchResponse(response.query(), List.copyOf(sources.values()), results);
  }

  private static ResourceDescription.Reference reference(SourceBlock source, String type, @Nullable String iri) {
    boolean base = "branch".equals(type) || "valueSet".equals(type);
    return new ResourceDescription.Reference(type, source.sourceSystem(), source.sourceAcronym(), source.sourceIri(),
        base || "ontology".equals(type) ? null : iri, base ? iri : null, source.version());
  }

  /* ----------------------------------------------------------------------------------------------
   * Sources
   * ------------------------------------------------------------------------------------------- */

  /** A requested source, resolved to what will answer for it — or to why nothing will. */
  private record Resolved(SourceBlock block, String catalogSystem, String acronym, @Nullable SnapshotStore store) {
    boolean isLocal() {
      return store != null;
    }

    SourceKey catalogKey() {
      return SourceKey.of(catalogSystem, acronym);
    }

    SourceKey displayKey() {
      return SourceKey.of(block.sourceSystem(), acronym);
    }

    /** The snapshot of a source served here. Only a local source has one. */
    SnapshotStore servedStore() {
      if (store == null)
        throw new IllegalStateException("Source " + acronym + " is not served locally");
      return store;
    }
  }

  private List<Resolved> resolveSources(List<SourceSelector> selectors, boolean withVersions)
      throws SQLException {
    List<Resolved> out = new ArrayList<>();
    java.util.Set<String> seen = new java.util.LinkedHashSet<>();
    for (SourceSelector selector : selectors) {
      if (selector == null) {
        throw new BadSearchRequestException("A source must not be null.");
      }
      // One version per source per request. A hit names its source with the system and acronym pair
      // and nothing else, so the same acronym at two versions would leave every hit from it unable to
      // say which of the two it came from. Refused rather than collapsed, because collapsing would
      // quietly answer a different question than the one asked.
      String key = SourceKey.normalizeSystem(selector.sourceSystem()) + "/" + selector.sourceAcronym();
      if (!seen.add(key)) {
        throw new BadSearchRequestException(
            "Source " + key + " is named more than once. A search can ask a source for one version.");
      }
      out.add(resolveSource(selector, withVersions));
    }
    return out;
  }

  private Resolved resolveSource(SourceSelector selector) throws SQLException {
    return resolveSource(selector, false);
  }

  private Resolved resolveSource(SourceSelector selector, boolean withVersions) throws SQLException {
    String acronym = selector.sourceAcronym();
    String pinned = selector.version() == null ? null : selector.version().id();
    // A search names a release by its identifier, or by a tag, date or declared version. Text in the form of a
    // content identity resolves exactly or not at all.
    ReleaseSelector release = ReleaseSelector.parse(pinned);

    if (acronym == null || acronym.isBlank()) {
      throw new BadSearchRequestException("A source needs a sourceAcronym.");
    }

    boolean explicitSystem = selector.sourceSystem() != null && !selector.sourceSystem().isBlank();
    String requestedSystem = explicitSystem ? SourceKey.normalizeSystem(selector.sourceSystem()) : SourceKey.DEFAULT_SYSTEM;
    String catalogSystem = requestedSystem;
    if (provider.currentDistribution(requestedSystem, acronym) && pinned == null) {
      String system = UnversionedSource.SYSTEM;
      String name = provider.catalog().ontologyName(system, acronym);
      var held = provider.forRelease(system, acronym, ReleaseSelector.LATEST);
      if (held.isEmpty()) return unavailable(system, system, acronym, name, null,
          SourceBlock.REASON_SOURCE_NOT_SERVED, null);
      SourceBlock block = new SourceBlock(system, acronym, name, null, SourceBlock.SERVED_LOCAL,
          null, false, null, null, null, null, null);
      return new Resolved(block, system, acronym, held.get());
    }
    if (UnversionedSource.current(requestedSystem)) {
      return unavailable(requestedSystem, catalogSystem, acronym, null, null,
          pinned == null ? SourceBlock.REASON_SOURCE_NOT_SERVED : SourceBlock.REASON_VERSION_NOT_HELD,
          selector.version());
    }

    CatalogStore catalog = provider.catalog();
    // Pre-backfill catalog compatibility: if a non-BioPortal system was explicitly requested and
    // is not registered under that source_system yet, check whether ("bioportal", acronym) holds a
    // snapshot whose stored SourcePresentation explicitly declares requestedSystem (e.g. EPA-PFAS).
    if (explicitSystem && !SourceKey.DEFAULT_SYSTEM.equals(requestedSystem)
        && !provider.serves(requestedSystem, acronym)
        && provider.serves(SourceKey.DEFAULT_SYSTEM, acronym)) {
      var legacyHeld = provider.forRelease(SourceKey.DEFAULT_SYSTEM, acronym, release);
      if (legacyHeld.isPresent() && ResourceDescriptionService.presentation(legacyHeld.get())
          .filter(profile -> requestedSystem.equals(profile.sourceSystem())).isPresent()) {
        catalogSystem = SourceKey.DEFAULT_SYSTEM;
      }
    }

    String name = catalog.ontologyName(catalogSystem, acronym);
    String iri = catalog.ontologyIri(catalogSystem, acronym).orElse(null);

    if (!provider.serves(catalogSystem, acronym)) {
      // Whether the catalog has never heard of it or simply does not serve it are different facts to
      // an operator: one is a typo, the other an allowlist.
      String reason = name == null && iri == null
          ? SourceBlock.REASON_SOURCE_UNKNOWN
          : SourceBlock.REASON_SOURCE_NOT_SERVED;
      return unavailable(requestedSystem, catalogSystem, acronym, name, iri, reason, selector.version());
    }

    Optional<CatalogStore.SnapshotInfo> info = provider.releaseInfo(catalogSystem, acronym, release);
    if (info.isEmpty()) {
      // Served, but not at what was asked for. With a pin that is the pin's fault; without one the
      // ontology has no snapshot at all, which is an allowlist that outran the catalog.
      String reason = pinned == null
          ? SourceBlock.REASON_SOURCE_NOT_SERVED
          : SourceBlock.REASON_VERSION_NOT_HELD;
      return unavailable(requestedSystem, catalogSystem, acronym, name, iri, reason, selector.version());
    }

    Optional<SnapshotStore> store = provider.forOntology(catalogSystem, acronym, info.get().versionId());
    if (store.isEmpty()) {
      return unavailable(requestedSystem, catalogSystem, acronym, name, iri, SourceBlock.REASON_SOURCE_NOT_SERVED,
          selector.version());
    }

    var presentation = ResourceDescriptionService.presentation(store.get());
    String displaySystem = explicitSystem ? requestedSystem
        : presentation.map(org.metadatacenter.terms.store.SourcePresentation::sourceSystem).orElse(catalogSystem);
    if (explicitSystem && presentation.isPresent() && !requestedSystem.equals(presentation.get().sourceSystem())) {
      return unavailable(requestedSystem, catalogSystem, acronym, name, iri, SourceBlock.REASON_SOURCE_UNKNOWN,
          selector.version());
    }

    CatalogStore.SnapshotInfo snapshot = info.get();
    var identity = catalog.snapshotIdentity(catalogSystem, acronym, snapshot.versionId());
    if (identity.isPresent()) {
      name = identity.get().name();
      iri = identity.get().iri();
    }
    // Only asked of a pinned version: without a pin the answer is the current extraction by
    // construction, and asking would be a query a search runs once an ontology.
    Boolean superseded = pinned == null || !provider.catalog().isSuperseded(snapshot.versionId(), catalogSystem, acronym)
        ? null : Boolean.TRUE;
    VersionInfo version = new VersionInfo(snapshot.versionId(), snapshot.effectiveDate(),
        snapshot.declaredVersion(), superseded);
    List<VersionInfo> history = versionsOf(catalogSystem, acronym);
    SourceBlock block = new SourceBlock(displaySystem, acronym, name, iri,
        SourceBlock.SERVED_LOCAL, authorityOf(catalogSystem, acronym, snapshot.versionId()), true, version, history.size(),
        withVersions ? history : null, null, null);
    return new Resolved(block, catalogSystem, acronym, store.get());
  }

  private static Resolved unavailable(String displaySystem, String catalogSystem, String acronym,
                                      @Nullable String name, @Nullable String iri, String reason,
                                      SearchRequest.@Nullable VersionSelector requested) {
    // No authority on a source that was not served: it names where a release came from, and there
    // is no release here.
    SourceBlock block = new SourceBlock(displaySystem, acronym, name, iri,
        SourceBlock.SERVED_UNAVAILABLE, null, false, null, null, null, reason, requested);
    return new Resolved(block, catalogSystem, acronym, null);
  }

  /* ----------------------------------------------------------------------------------------------
   * Types
   * ------------------------------------------------------------------------------------------- */

  /**
   * Ontologies whose acronym or name matches in the catalog, merged with vocabularies whose terms
   * match in the cross-snapshot index when the search uses the index (corpus-wide or narrowed to
   * indexed sources). Without an index (or when pinned to a snapshot release), only catalog
   * name/acronym matches are returned and {@code matchCount} is omitted.
   */
  private List<OntologyHit> ontologyHits(String query, List<Resolved> resolved, boolean useIndex, boolean byMatches,
                                          List<SourceKey> indexScope, Map<SourceKey, String> systems,
                                          @Nullable List<SearchIndexStore.VocabularyMatch> shared)
      throws SQLException {
    if (query.isEmpty()) {
      return List.of();
    }
    String needle = query.toLowerCase(Locale.ROOT);
    List<OntologyHit> hits = new ArrayList<>();
    // A name that begins with the query is a strong match; one that merely contains it is not.
    java.util.Set<SourceKey> startsWithName = new java.util.LinkedHashSet<>();
    Map<SourceKey, String> nameByKey = new LinkedHashMap<>();
    java.util.Set<SourceKey> eligible = java.util.Set.copyOf(indexScope);
    boolean countMatches = useIndex && index != null && !eligible.isEmpty();
    Map<SourceKey, Integer> matches = !countMatches
        ? Map.of()
        : (shared == null ? index().vocabularyFacetByKey(query, indexScope) : shared).stream()
            .filter(match -> eligible.contains(match.key()))
            .collect(java.util.stream.Collectors.toMap(
                SearchIndexStore.VocabularyMatch::key, SearchIndexStore.VocabularyMatch::matchCount,
                (a, b) -> a, LinkedHashMap::new));

    Map<SourceKey, String> latest = resolved.isEmpty() ? provider.catalog().latestSnapshotPathsByKey() : Map.of();
    for (CatalogStore.OntologyInfo ontology : provider.catalog().listOntologies()) {
      SourceKey key = ontology.key();
      if (!resolved.isEmpty() && resolved.stream().noneMatch(r -> r.isLocal() && r.catalogKey().equals(key))) {
        continue;
      }
      if (resolved.isEmpty() ? !provider.servesForCorpusSearch(key) : !provider.serves(key)) continue;
      String acronym = ontology.acronym() == null ? "" : ontology.acronym();
      String name = resolved.stream().filter(r -> r.catalogKey().equals(key))
          .map(r -> r.block().sourceName()).filter(java.util.Objects::nonNull).findFirst()
          .orElse(ontology.name() == null ? "" : ontology.name());
      boolean byAcronym = acronym.toLowerCase(Locale.ROOT).contains(needle);
      boolean byName = name.toLowerCase(Locale.ROOT).contains(needle);
      if (!byAcronym && !byName && !matches.containsKey(key)) continue;
      String path = resolved.isEmpty() ? latest.get(key)
          : provider.snapshotInfo(key.sourceSystem(), acronym, null).map(CatalogStore.SnapshotInfo::filePath).orElse(null);
      if (!readableSnapshot(path)) continue;
      String displaySystem = defaultSystem(key, systems);
      SourceKey displayKey = SourceKey.of(displaySystem, acronym);
      nameByKey.put(displayKey, name);
      if (!byAcronym && !byName) continue;
      hits.add(new OntologyHit(SearchRequest.TYPE_ONTOLOGY, displaySystem, acronym, null,
          byAcronym ? SearchResponse.MATCH_SOURCE_ACRONYM : SearchResponse.MATCH_SOURCE_NAME, null));
      if (name.toLowerCase(Locale.ROOT).startsWith(needle)) {
        startsWithName.add(displayKey);
      }
    }
    // The two halves are ranked together rather than one after the other. Segregating them looks
    // tidy and fails on the queries this tab exists for: "disease" appears in 39 vocabulary names,
    // so a names-first list spends its whole first page alphabetically — ABD, AD-CDO, AD-DROP —
    // and never reaches the vocabularies that actually hold disease terms.
    //
    // So a name match earns its place only when it is strong: an exact acronym, or a name that
    // starts with the query. A name that merely contains the query ranks by how many of its terms
    // matched, like every other vocabulary.
    List<OntologyHit> withCounts = new ArrayList<>();
    java.util.Set<SourceKey> named = new java.util.LinkedHashSet<>();
    for (OntologyHit hit : hits) {
      SourceKey displayKey = SourceKey.of(hit.sourceSystem(), hit.sourceAcronym());
      named.add(displayKey);
      Integer matchCount = null;
      if (countMatches) {
        Integer found = matches.get(displayKey);
        if (found == null && !displayKey.isBioPortal()) {
          found = matches.get(SourceKey.bioPortal(hit.sourceAcronym()));
        }
        matchCount = found == null ? 0 : found;
      }
      withCounts.add(new OntologyHit(hit.type(), hit.sourceSystem(), hit.sourceAcronym(),
          hit.termCount(), hit.matchType(), matchCount));
    }
    for (Map.Entry<SourceKey, Integer> found : matches.entrySet()) {
      SourceKey catalogKey = found.getKey();
      String displaySystem = defaultSystem(catalogKey, systems);
      SourceKey displayKey = SourceKey.of(displaySystem, catalogKey.acronym());
      if (!named.contains(displayKey)) {
        withCounts.add(new OntologyHit(SearchRequest.TYPE_ONTOLOGY, displaySystem,
            catalogKey.acronym(), null, SearchResponse.MATCH_TERMS, found.getValue()));
      }
    }
    Comparator<OntologyHit> byMatchCount = Comparator
        .comparingInt((OntologyHit h) -> h.matchCount() == null ? 0 : h.matchCount()).reversed()
        .thenComparing(OntologyHit::sourceAcronym)
        .thenComparing(OntologyHit::sourceSystem);
    // Ranking by name first is right for browsing and wrong for narrowing: a vocabulary aptly named
    // after the query may hold almost none of its terms, and narrowing to it hides the answer.
    if (byMatches) {
      withCounts.sort(byMatchCount);
    } else if (rankingEnabled) {
      org.metadatacenter.terms.store.OntologyRankingComparator ranker =
          new org.metadatacenter.terms.store.OntologyRankingComparator(rankingSnapshot(), query);
      withCounts.sort(Comparator.comparing(
          (OntologyHit h) -> new org.metadatacenter.terms.store.OntologyRankingComparator.Candidate(
              h.sourceAcronym(), nameByKey.get(SourceKey.of(h.sourceSystem(), h.sourceAcronym())),
              h.matchCount() == null ? 0 : h.matchCount()),
          ranker));
    } else {
      withCounts.sort(Comparator.comparingInt((OntologyHit h) -> strength(h, needle, startsWithName))
          .thenComparing(byMatchCount));
    }
    return withCounts;
  }

  /**
   * How strongly an ontology answers the query: 0 for a name that is the query or begins with it,
   * 1 for everything else. Two tiers rather than a gradient, because past "this vocabulary is named
   * after what you typed" the useful ordering is how much of it matched.
   */
  private static int strength(OntologyHit hit, String needle, java.util.Set<SourceKey> strongNames) {
    if (!SearchResponse.MATCH_TERMS.equals(hit.matchType())) {
      String acronym = hit.sourceAcronym().toLowerCase(Locale.ROOT);
      if (acronym.equals(needle) || acronym.startsWith(needle)
          || strongNames.contains(SourceKey.of(hit.sourceSystem(), hit.sourceAcronym()))) {
        return 0;
      }
    }
    return 1;
  }

  private record SnapshotMatch(Resolved source, SnapshotStore.Concept concept, String label, boolean identifier,
                               int rank) {
    LabelGroup group() {
      return new LabelGroup(identifier, concept.obsolete(), label == null ? null : label.toLowerCase(Locale.ROOT));
    }
  }

  /** The rows a client folds into one label. */
  private record LabelGroup(boolean identifier, boolean obsolete, @Nullable String label) {}

  /**
   * Snapshot results page individual terms, ranked as {@link SnapshotStore#searchByLabel} ranks them
   * but on the label shown, which a language can change. A name equal to the query lifts every row of
   * its label, as it does in the index, so the rows of one label stay together. Most terms can be
   * ordered on that alone. Resolve the more expensive tie-breaks across the full tied group,
   * including any members outside the page, then load display details only for the winners.
   */
  private TypeResults snapshotPage(String query, List<Resolved> sources,
                                   Map<Resolved, SnapshotStore.LabelMatches> snapshotLabels,
                                   @Nullable String lang, boolean branches, int offset, int limit) throws SQLException {
    List<SnapshotMatch> matches = new ArrayList<>();
    var iris = TermIdentifiers.exactIris(query);
    var exactNames = new java.util.HashSet<LabelGroup>();
    boolean truncated = false;
    for (Resolved source : sources) {
      SnapshotStore store = source.servedStore();
      var ranked = snapshotLabels.get(source);
      if (ranked == null) ranked = store.searchLabels(query, branches, branches ? COUNT_CAP + 1 : COUNT_CAP);
      List<SnapshotStore.Concept> found = branches ? ranked.branches() : ranked.classes();
      truncated |= found.size() > COUNT_CAP;
      for (var concept : found.subList(0, Math.min(COUNT_CAP, found.size()))) {
        boolean identifier = iris.contains(concept.iri()) || store.matchesNotation(concept.iri(), query);
        String label = displayLabel(store, concept, lang);
        var match = new SnapshotMatch(source, concept, label, identifier, SnapshotStore.labelRank(label, query));
        matches.add(match);
        if (ranked.exactNames().contains(concept.iri())) exactNames.add(match.group());
      }
    }
    if (!exactNames.isEmpty()) {
      matches.replaceAll(m -> m.rank() > SnapshotStore.RANK_EXACT_NAME && exactNames.contains(m.group())
          ? new SnapshotMatch(m.source(), m.concept(), m.label(), m.identifier(), SnapshotStore.RANK_EXACT_NAME) : m);
    }
    int total = matches.size();
    int from = Math.min(offset, total);
    int to = Math.min(from + limit, total);
    // Only the branch query has a lookahead row to distinguish exactly COUNT_CAP from truncation.
    boolean capped = branches ? truncated : total >= COUNT_CAP;
    if (from == to) return TypeResults.at(total, capped, offset, limit, List.of());

    RankingSnapshot ranking = rankingEnabled ? rankingSnapshot() : RankingSnapshot.EMPTY;
    // Snapshot SQL already puts identifiers first. Preserve that precedence when merging
    // multiple sources, translating labels and applying the final page boundary.
    Comparator<SnapshotMatch> byMatch = Comparator.comparing(SnapshotMatch::identifier).reversed()
        .thenComparing(m -> m.concept().obsolete())
        .thenComparingInt(SnapshotMatch::rank)
        .thenComparingInt(m -> m.label() == null ? Integer.MAX_VALUE : m.label().length());
    if (rankingEnabled) {
      Comparator<SnapshotMatch> order = byMatch
          .thenComparing(m -> m.label() == null ? "" : m.label().toLowerCase(Locale.ROOT));
      matches.sort(order);
      var fold = new TermFoldComparator(ranking, definitionBeforePrior,
          branches ? branchDefinitionBonus : definitionBonus, branches ? branchBreadthBonus : 0);
      int start = from;
      while (start > 0 && order.compare(matches.get(start - 1), matches.get(start)) == 0) start--;
      while (start < to) {
        int end = start + 1;
        while (end < total && order.compare(matches.get(start), matches.get(end)) == 0) end++;
        if (end > start + 1) rankTiedMatches(matches.subList(start, end), query, branches, fold);
        start = end;
      }
    } else {
      matches.sort(byMatch.thenComparing(m -> m.label() == null ? "" : m.label())
          .thenComparing(m -> m.concept().iri())
          .thenComparing(m -> m.source().acronym())
          .thenComparing(m -> m.source().block().sourceSystem()));
    }
    List<Hit> page = new ArrayList<>();
    for (var match : matches.subList(from, to)) page.add(snapshotHit(match, query, branches, ranking));
    return TypeResults.at(total, capped, offset, limit, List.copyOf(page));
  }

  private static void rankTiedMatches(List<SnapshotMatch> tied, String query, boolean branches,
                                      TermFoldComparator fold) throws SQLException {
    Map<SnapshotMatch, TermFoldComparator.Candidate> ranks = new LinkedHashMap<>();
    for (var match : tied) {
      var store = match.source().servedStore();
      var concept = match.concept();
      String iri = concept.iri();
      boolean direct = match.identifier() || matchedLabels(store, concept, query, match.label()).isEmpty();
      String definition = SnapshotStore.servedDefinition(store.definitions(iri));
      ranks.put(match, new TermFoldComparator.Candidate(match.source().acronym(), iri, concept.obsolete(),
          direct ? 0 : 2, definition != null && !definition.isBlank(), branches ? store.descendantCount(iri) : 0));
    }
    // The fold order ends at the acronym and IRI, which two authorities can share.
    tied.sort(Comparator.comparing((SnapshotMatch m) -> Objects.requireNonNull(ranks.get(m)), fold)
        .thenComparing(m -> m.source().block().sourceSystem()));
  }

  private static Hit snapshotHit(SnapshotMatch match, String query, boolean branches, RankingSnapshot ranking)
      throws SQLException {
    var source = match.source();
    var store = source.servedStore();
    var concept = match.concept();
    String iri = concept.iri();
    String label = match.label();
    List<MatchedLabel> matched = match.identifier() ? List.of() : matchedLabels(store, concept, query, label);
    String kind = match.identifier() ? SearchResponse.MATCH_IDENTIFIER
        : matched.isEmpty() ? SearchResponse.MATCH_TERM_LABEL : SearchResponse.MATCH_SYNONYM;
    Boolean imported = DefiningOntologyMatcher.isImported(
        source.acronym(), iri, ranking.basePrefixes()) ? Boolean.TRUE : null;
    String notation = SnapshotStore.servedNotation(store.notations(iri));
    if (branches) {
      return new BranchHit(SearchRequest.TYPE_BRANCH, source.block().sourceSystem(), source.acronym(),
          iri, label, store.descendantCount(iri), kind, matched.isEmpty() ? null : matched, concept.obsolete(),
          path(store, iri), examples(store, iri), snapshotNames(store.labels(iri), label))
          .withImported(imported).withNotation(notation);
    }
    return new ClassHit(SearchRequest.TYPE_CLASS, source.block().sourceSystem(), source.acronym(),
        iri, SearchRequest.TYPE_CLASS, label, kind, matched.isEmpty() ? null : matched, concept.obsolete(),
        replacedBy(store, concept), concept.hasChildren(), store.descendantCount(iri), path(store, iri),
        snapshotNames(store.labels(iri), label), SnapshotStore.servedDefinition(store.definitions(iri)))
        .withImported(imported).withNotation(notation);
  }

  /**
   * Value sets, from the collections among the named sources.
   *
   * A value-set collection is ingested exactly as an ontology and differs only in the catalog's kind
   * discriminator, so inside a snapshot a value set is a concept with values beneath it and a value
   * is a leaf. A match on a value therefore surfaces the value set that holds it, which is the thing
   * a field can actually be constrained to.
   */
  private List<ValueSetHit> valueSetHits(String query, List<Resolved> sources) throws SQLException {
    Map<String, ValueSetHit> byIri = new LinkedHashMap<>();
    for (Resolved source : sources) {
      if (!provider.catalog().isValueSetCollection(source.catalogSystem(), source.acronym())) {
        continue;
      }
      SnapshotStore store = source.servedStore();
      for (SnapshotStore.Concept concept : store.searchByLabel(query, false, COUNT_CAP)) {
        if (concept.hasChildren()) {
          byIri.putIfAbsent(concept.iri(), new ValueSetHit(SearchRequest.TYPE_VALUE_SET,
              source.block().sourceSystem(), source.acronym(), concept.iri(), concept.prefLabel(),
              store.children(concept.iri()).size(), SearchResponse.MATCH_TERM_BASE_LABEL, null));
          continue;
        }
        // A matched value, credited to each value set that holds it.
        for (String parent : store.parents(concept.iri())) {
          ValueSetHit existing = byIri.get(parent);
          List<TermRef> matched = new ArrayList<>(
              existing == null || existing.matchedTerms() == null ? List.of() : existing.matchedTerms());
          matched.add(new TermRef(concept.iri(), concept.prefLabel()));
          if (existing != null && SearchResponse.MATCH_TERM_BASE_LABEL.equals(existing.matchType())) {
            byIri.put(parent, new ValueSetHit(existing.type(), existing.sourceSystem(), existing.sourceAcronym(),
                existing.termBaseIri(), existing.termBaseLabel(), existing.termCount(),
                existing.matchType(), matched));
            continue;
          }
          byIri.put(parent, new ValueSetHit(SearchRequest.TYPE_VALUE_SET, source.block().sourceSystem(),
              source.acronym(), parent, store.prefLabel(parent).orElse(null),
              store.children(parent).size(), SearchResponse.MATCH_MEMBER, matched));
        }
      }
    }
    List<ValueSetHit> hits = new ArrayList<>(byIri.values());
    hits.sort(hitOrder(query, ValueSetHit::termBaseLabel, h -> false, ValueSetHit::termBaseIri));
    return hits;
  }

  private @Nullable Comparator<SearchIndexStore.IndexHit> foldOrder(String query, boolean branchesOnly,
                                                                     RankingSnapshot ranking) {
    if (!rankingEnabled) return null;
    return new TermFoldComparator(ranking, definitionBeforePrior,
        branchesOnly ? branchDefinitionBonus : definitionBonus, branchesOnly ? branchBreadthBonus : 0.0)
        .forIndexHits(query);
  }

  /**
   * Class or branch results from the cross-snapshot index, across every ontology it holds.
   *
   * Two things a source-scoped snapshot search gives that the index cannot, because they need the
   * snapshot rather than the index: a branch row carries no examples (and corpus-wide hits carry
   * only a one-step parent path rather than the full ancestor chain), and {@code lang} does not
   * choose the label. Absent fields rather than wrong ones — a client can tell the difference, and
   * an author who has narrowed to a source gets the full chain back.
   */
  private List<? extends Hit> corpusHits(String query, boolean branchesOnly, List<SourceKey> scope,
                                         RankingSnapshot ranking,
                                         List<SearchIndexStore.IndexHit> found,
                                         Map<SourceKey, String> systems) throws SQLException {
    if (found.isEmpty()) return List.of();
    List<Hit> hits = new ArrayList<>();
    Map<String, List<SearchIndexStore.IndexedName>> namesByTerm =
        index().namesOf(found.stream().map(hit -> hit.term().iri()).toList());
    for (SearchIndexStore.IndexHit hit : found) {
      SearchIndexStore.IndexedTerm term = hit.term();
      // The label-page join excludes null labels, even when their names match.
      String label = Objects.requireNonNull(term.prefLabel());
      // What matched, and only when the label on screen does not already say it — the same rule the
      // snapshot path applies, for the same reason. A search reaches a concept through every name it
      // captured, so a term whose preferred label answers the query answers it through the synonyms
      // too: reporting one of those beside a row that reads "melanoma" explains a row that needs no
      // explaining, and picks an arbitrary synonym to do it with. The inner test is not covered by
      // the outer one, because matching folds diacritics: `aquifere` reaches a term labelled
      // `aquifère`, whose label does not contain the query but whose matched names include itself.
      List<MatchedLabel> matched = new ArrayList<>();
      if (!SnapshotStore.labelHolds(label, query)) {
        for (SearchIndexStore.IndexedName name : hit.matched()) {
          if (name.value() != null && !name.value().equalsIgnoreCase(label)) {
            matched.add(new MatchedLabel(name.value(), blankToNull(name.lang())));
          }
        }
      }
      String matchType = hit.identifier() ? SearchResponse.MATCH_IDENTIFIER
          : matched.isEmpty() ? SearchResponse.MATCH_TERM_LABEL : SearchResponse.MATCH_SYNONYM;
      // A one-step path, which is what the index holds and what a label often needs: fifteen classes
      // labelled "Disease" in one vocabulary are told apart by their parent and by nothing else on
      // the row, and a vocabulary can label two of its own classes the same. Classes carry it for
      // the same reason branches do.
      //
      // A search naming one source gets the whole chain instead. It costs a recursive query a hit
      // and is affordable at a page of them, and it is what lets a client draw the page as the
      // ontology's own tree: the union of the chains is rooted by construction, so no separate call
      // for the roots and no walk down from them to find where the matches are.
      List<TermRef> parent = scope.size() == 1
          ? chainOf(term)
          : (term.parentLabel() == null || term.parentIri() == null
              ? null
              : List.of(new TermRef(term.parentIri(), term.parentLabel())));
      List<MatchedLabel> names = otherNames(
          namesByTerm.get(SearchIndexStore.nameKey(term.sourceSystem(), term.acronym(), term.iri())), label);
      Boolean imported = DefiningOntologyMatcher.isImported(
          term.acronym(), term.iri(), ranking.basePrefixes()) ? Boolean.TRUE : null;
      String displaySystem = defaultSystem(term.key(), systems);
      if (branchesOnly) {
        hits.add(new BranchHit(SearchRequest.TYPE_BRANCH, displaySystem, term.acronym(),
            term.iri(), label, term.descendantCount(), matchType,
            matched.isEmpty() ? null : matched, term.obsolete(), parent, null,
            names.isEmpty() ? null : names).withImported(imported).withNotation(term.notation()));
      } else {
        hits.add(new ClassHit(SearchRequest.TYPE_CLASS, displaySystem, term.acronym(),
            term.iri(), SearchRequest.TYPE_CLASS, label, matchType,
            matched.isEmpty() ? null : matched, term.obsolete(),
            term.replacedBy() == null ? null : new TermRef(term.replacedBy(), null),
            term.hasChildren(), term.descendantCount(), parent, names.isEmpty() ? null : names,
            term.definition()).withImported(imported).withNotation(term.notation()));
      }
    }
    return hits;
  }

  /**
   * What an ontology can be pinned to, newest first.
   *
   * Ordered for stepping rather than for storage: an author steps back from what is current, so the
   * list reads the way the walk does. Every entry carries the content hash that pins it and the
   * dates that name it, because a hash is what makes a pin reproducible and never what an author
   * recognises.
   */
  private List<VersionInfo> versionsOf(String sourceSystem, String acronym) throws SQLException {
    // Releases, not snapshots: re-extracting a release mints a second version id for bytes that did
    // not change, and offering both says the ontology was released twice. The superseded ones stay
    // in the catalog and stay resolvable — a pin written before one was superseded has to keep
    // meaning what it meant — they are only not offered.
    List<VersionInfo> versions = new ArrayList<>();
    for (CatalogStore.SnapshotInfo snapshot : provider.catalog().listCurrentSnapshots(sourceSystem, acronym)) {
      versions.add(new VersionInfo(snapshot.versionId(), snapshot.effectiveDate(), snapshot.declaredVersion()));
    }
    java.util.Collections.reverse(versions);
    return versions;
  }

  /** Every value-set collection the catalog knows, resolved as if the request had named them. */
  private List<Resolved> valueSetCollections() throws SQLException {
    List<Resolved> out = new ArrayList<>();
    for (SourceKey key : provider.catalog().listValueSetCollectionKeys()) {
      if (!provider.servesForCorpusSearch(key)) {
        continue;
      }
      // Pass null for BioPortal-stored collections so pre-backfill SourcePresentation (e.g. epa) still wins.
      Resolved resolved = resolveSource(
          new SourceSelector(key.isBioPortal() ? null : key.sourceSystem(), key.acronym(), null));
      if (resolved.isLocal()) {
        out.add(resolved);
      }
    }
    return out;
  }

  private static TypeResults facetedPage(List<? extends Hit> hits, int offset, int limit, SearchIndexStore.LabelPage page) {
    int labels = page.labels();
    int total = page.terms();
    // Already the page: it holds every hit of the page's labels, which is more rows than limit on
    // purpose. Slicing again would cut a label in half and leave a client folding a partial group.
    return TypeResults.at(total, total >= FACET_CAP,
        labels, labels >= FACET_CAP,
        offset, limit, List.copyOf(hits));
  }

  /**
   * Where a term sits in its ontology.
   *
   * A hierarchy is a property of a release, not of an ontology: a term's parent can move between
   * two of them. So it is always read from one release's snapshot. A request naming a version reads
   * that release, and one naming none reads the release an unpinned search of the source reads.
   *
   * The index answered unpinned requests until it was found to draw a different tree. It holds one
   * parent a term, which is enough for the step a search row names and not for a tree: a term with
   * several parents appeared under one of them and was missing from the rest. In DOID's current
   * release, "disease of anatomical entity" has 9,161 descendants and 13 children, and the index gave
   * it none. Pinning that same release then changed the tree the author saw.
   *
   * The ways this can fail to produce a tree are told apart in the answer, because they are
   * different things to tell an author and some of them are not about the term at all. See
   * {@link HierarchyLookup}.
   */
  public HierarchyLookup hierarchy(String acronym, String termIri, @Nullable String versionId,
                                   int offset) throws SQLException {
    return hierarchy(acronym, termIri, versionId, offset, CHILD_LIMIT);
  }

  /** The hierarchy, with at most {@code limit} children from {@code offset} on. */
  public HierarchyLookup hierarchy(String acronym, String termIri, @Nullable String versionId,
                                   int offset, int limit) throws SQLException {
    return hierarchy(acronym, termIri, versionId, offset, limit, false);
  }

  /**
   * The hierarchy, or with {@code valueSet} the value set and its values.
   *
   * A value set is a concept with values beneath it, in a source the catalog records as a value-set
   * collection, which is how the search finds one. Read as a tree, any concept of the release is
   * found, so a value, or a class of an ontology, passed for a value set. A value-set constraint
   * pinned to such a release resolves to no values for everyone who reads it later.
   */
  public HierarchyLookup hierarchy(String acronym, String termIri, @Nullable String versionId,
                                   int offset, int limit, boolean valueSet) throws SQLException {
    return hierarchy(null, acronym, termIri, versionId, offset, limit, valueSet);
  }

  /** Source-explicit counterpart of {@link #hierarchy(String, String, String, int, int, boolean)}. */
  public HierarchyLookup hierarchy(@Nullable String sourceSystem, String acronym, String termIri,
                                   @Nullable String versionId, int offset, int limit, boolean valueSet)
      throws SQLException {
    if (acronym == null || acronym.isBlank() || termIri == null || termIri.isBlank()) {
      return new HierarchyLookup.TermNotHeld(acronym, termIri);
    }
    String pin = blankToNull(versionId);
    Resolved resolved = pin != null ? resolveSource(
        new SourceSelector(sourceSystem, acronym, new SearchRequest.VersionSelector(pin)))
        : currentRelease(sourceSystem, acronym);
    if (valueSet) {
      String checkSystem = resolved.isLocal() ? resolved.catalogSystem() : SourceKey.normalizeSystem(sourceSystem);
      if (!provider.catalog().isValueSetCollection(checkSystem, acronym)) {
        return new HierarchyLookup.NotValueSetCollection(acronym, termIri);
      }
    }
    if (!resolved.isLocal()) {
      // Either no release answers to this identifier or the source is proxied. Nothing was read,
      // so nothing is known here about whether the term exists.
      return pin != null ? new HierarchyLookup.ReleaseNotHeld(acronym, pin)
          : new HierarchyLookup.TermNotHeld(acronym, termIri);
    }
    SnapshotStore store = resolved.servedStore();
    Optional<String> label = store.prefLabel(termIri);
    if (label.isEmpty() && !store.contains(termIri) || valueSet && store.childCount(termIri) == 0) {
      // The release was read and does not contain the term. A newer one may: ICO's 2020 release
      // predates its import of MONDO, so `MONDO_0000001` is absent there and present in the three
      // releases after it. A concept with no values beneath it is a value, so a release holding only
      // that holds no value set of that IRI.
      return pin != null ? new HierarchyLookup.TermNotInRelease(acronym, termIri, pin)
          : new HierarchyLookup.TermNotHeld(acronym, termIri);
    }
    int from = Math.max(0, offset);
    // By label and limited in one query. Taking the first CHILD_LIMIT by IRI and sorting those for
    // display gave an arbitrary subset of a large node's children, presented as though it were the
    // alphabetical head of them: ABD's "Disease" has 280 children, and the 50 that came back skipped
    // "African horse sickness" while showing "African swine fever" two rows on.
    var descriptions = new ResourceDescriptionService(provider);
    List<HierarchyResponse.Child> children = new ArrayList<>();
    for (SnapshotStore.LabelledConcept child : store.childrenByLabel(termIri, from, limit)) {
      children.add(new HierarchyResponse.Child(child.iri(), child.prefLabel(),
          !store.children(child.iri()).isEmpty(), store.descendantCount(child.iri()),
          SnapshotStore.servedDefinition(store.definitions(child.iri())))
          .withNotation(SnapshotStore.servedNotation(store.notations(child.iri())))
          .withLinks(descriptions.describe(reference(resolved.block(), "class", child.iri())).links()));
    }
    List<TermRef> path = path(store, termIri);
    return new HierarchyLookup.Found(new HierarchyResponse(resolved.block().sourceSystem(), acronym,
        resolved.block(), path, termIri, label.orElse(null), children.isEmpty() ? null : children,
        store.descendantCount(termIri),
        SnapshotStore.servedDefinition(store.definitions(termIri)), null, (long) store.childCount(termIri), (long) from, null)
        .withNotation(SnapshotStore.servedNotation(store.notations(termIri)))
        .withLinks(descriptions.describe(reference(resolved.block(),
            valueSet ? SearchRequest.TYPE_VALUE_SET : "branch", termIri)).links()).paged(limit, null));
  }

  /**
   * The release an unpinned search of the source reads: the one the index holds, where it holds
   * the source, and otherwise the catalog's current one.
   *
   * The two differ while a re-ingested ontology waits for the index to catch up. The author opened
   * the tree from a search row, and the row came from the index's release.
   */
  private Resolved currentRelease(@Nullable String sourceSystem, String acronym) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (provider.currentDistribution(sys, acronym)) return resolveSource(new SourceSelector(sys, acronym, null));
    Optional<String> indexed = index == null ? Optional.empty() : index.indexedVersion(sys, acronym);
    if (indexed.isEmpty() && index != null && !SourceKey.DEFAULT_SYSTEM.equals(sys)) {
      indexed = index.indexedVersion(SourceKey.DEFAULT_SYSTEM, acronym);
    }
    if (indexed.isPresent()) {
      Resolved resolved = resolveSource(
          new SourceSelector(sourceSystem, acronym, new SearchRequest.VersionSelector(indexed.get())));
      if (resolved.isLocal()) {
        return resolved;
      }
    }
    return resolveSource(new SourceSelector(sourceSystem, acronym, null));
  }

  /** The whole chain above an indexed term, root first, or null where it is a root itself. */
  private @Nullable List<TermRef> chainOf(SearchIndexStore.IndexedTerm term) throws SQLException {
    List<TermRef> chain = new ArrayList<>();
    for (SearchIndexStore.IndexedTerm step : index().ancestors(term.sourceSystem(), term.acronym(), term.iri(),
        MAX_ANCESTOR_DEPTH)) {
      chain.add(new TermRef(step.iri(), step.prefLabel()));
    }
    return chain.isEmpty() ? null : chain;
  }

  /**
   * The index is an inventory, not permission to serve its sources. Apply the allowlist and check
   * that each indexed content hash is still held before SQL counts, ranks or pages any results.
   * Metadata and file checks avoid opening every snapshot for every corpus-wide request.
   */
  private Map<SourceKey, CatalogStore.IndexedRelease> servedIndexReleases() throws SQLException {
    var versions = index().indexedVersionsByKey();
    versions.keySet().removeIf(key -> !provider.servesForCorpusSearch(key));
    // Never serve a stale current-only index under a new distribution's description.
    for (var iterator = versions.entrySet().iterator(); iterator.hasNext();) {
      var entry = iterator.next();
      var key = entry.getKey();
      if (UnversionedSource.current(key.sourceSystem()) && provider.catalog()
          .resolveLatest(key.sourceSystem(), key.acronym()).filter(i -> i.versionId().equals(entry.getValue())).isEmpty())
        iterator.remove();
    }
    var releases = provider.catalog().indexedReleasesByKey(versions);
    releases.values().removeIf(release -> !readableSnapshot(release.snapshot().filePath()));
    return releases;
  }

  private static boolean readableSnapshot(@Nullable String file) {
    if (file == null) return false;
    Path path = Path.of(file);
    return Files.isRegularFile(path) && Files.isReadable(path);
  }

  private String defaultSystem(SourceKey key, Map<SourceKey, String> systems) throws SQLException {
    String system = systems.get(key);
    if (system == null) {
      system = sourceSystemOf(key);
      systems.put(key, system);
    }
    return system;
  }

  private SourceBlock indexedSourceBlock(CatalogStore.IndexedRelease release, String system,
                                          ResourceDescriptionService descriptions) throws SQLException {
    var snapshot = release.snapshot();
    String catalogSystem = snapshot.sourceSystem();
    String acronym = snapshot.acronym();
    if (UnversionedSource.current(catalogSystem))
      return resolveSource(new SourceSelector(catalogSystem, acronym, null)).block();
    var held = provider.forOntology(catalogSystem, acronym, snapshot.versionId());
    var profile = held.isEmpty() ? Optional.<org.metadatacenter.terms.store.SourcePresentation>empty()
        : ResourceDescriptionService.presentation(held.get());
    if (held.isEmpty() || profile.filter(p -> !system.equals(p.sourceSystem())).isPresent()) {
      // Preserve the usual unavailability reason and the requested pin.
      return resolveSource(new SourceSelector(system, acronym,
          new SearchRequest.VersionSelector(snapshot.versionId()))).block();
    }
    descriptions.remember(release, profile);
    var version = new VersionInfo(snapshot.versionId(), snapshot.effectiveDate(), snapshot.declaredVersion(),
        release.superseded() ? Boolean.TRUE : null);
    return new SourceBlock(system, acronym, release.name(), release.iri(), SourceBlock.SERVED_LOCAL,
        release.authority(), true, version, release.versionCount(), null, null, null);
  }

  private String sourceSystemOf(SourceKey key) throws SQLException {
    if (!key.isBioPortal()) {
      return key.sourceSystem();
    }
    var store = provider.forOntology(key.sourceSystem(), key.acronym(), null);
    // The original addressing namespace remains the request default. It supplies no public URLs.
    return store.isEmpty() ? key.sourceSystem() : ResourceDescriptionService.presentation(store.get())
        .map(org.metadatacenter.terms.store.SourcePresentation::sourceSystem).orElse(key.sourceSystem());
  }

  /**
   * Which repository a release's bytes came from, or {@code null} where the catalog does not say.
   *
   * Recorded per snapshot rather than per ontology, because the same ontology can be harvested from
   * more than one — the content hash makes those the same release, and this says which of them
   * supplied the copy being served.
   */
  private @Nullable String authorityOf(String sourceSystem, String acronym, String versionId) throws SQLException {
    if (versionId == null) {
      return null;
    }
    return provider.catalog().snapshotProvenance(versionId, sourceSystem, acronym)
        .map(CatalogStore.SnapshotProvenance::backend)
        .orElse(null);
  }

  private static @Nullable String blankToNull(@Nullable String s) {
    return s == null || s.isBlank() ? null : s;
  }

  private static String needsASourceMessage(List<String> types) {
    return "Searching for " + String.join(", ", types) + " needs at least one locally-served source, "
        + "because no cross-snapshot index is configured. Without one, a corpus-wide search would "
        + "have to open every snapshot in the catalog.";
  }

  /* ----------------------------------------------------------------------------------------------
   * Hit detail
   * ------------------------------------------------------------------------------------------- */

  private static String displayLabel(SnapshotStore store, SnapshotStore.Concept concept, @Nullable String lang)
      throws SQLException {
    if (lang == null || lang.isBlank()) {
      return concept.prefLabel();
    }
    return store.labelInLang(concept.iri(), lang).orElse(concept.prefLabel());
  }

  /**
   * Every name a term carries other than the one on screen.
   *
   * What tells an author whether a concept is the one they meant, when its preferred label is a
   * word several vocabularies use differently. Deduplicated on the value: an ontology can record
   * one string as both an exact and a related synonym, and that distinction is not one a picker
   * can act on.
   */
  private static List<MatchedLabel> otherNames(@Nullable List<SearchIndexStore.IndexedName> names, String shown) {
    if (names == null) {
      return List.of();
    }
    Map<String, MatchedLabel> byValue = new LinkedHashMap<>();
    for (SearchIndexStore.IndexedName name : names) {
      if (name.value() != null && !name.value().equalsIgnoreCase(shown)) {
        byValue.putIfAbsent(name.value(), new MatchedLabel(name.value(), blankToNull(name.lang())));
      }
    }
    return List.copyOf(byValue.values());
  }

  /** The same, over what a snapshot records. */
  private static @Nullable List<MatchedLabel> snapshotNames(List<SnapshotStore.LabelEntry> labels, String shown) {
    Map<String, MatchedLabel> byValue = new LinkedHashMap<>();
    for (SnapshotStore.LabelEntry entry : labels) {
      if (entry.value() != null && !entry.value().equalsIgnoreCase(shown)) {
        byValue.putIfAbsent(entry.value(), new MatchedLabel(entry.value(), entry.lang()));
      }
    }
    return byValue.isEmpty() ? null : List.copyOf(byValue.values());
  }


  /**
   * What matched, when it was not the label on screen. A search reaches a concept through any
   * captured name, so a row labelled "melanoma" can be a French or synonym hit; without this the
   * result reads as a defect rather than as recall. The label on screen is never listed.
   */
  private static List<MatchedLabel> matchedLabels(SnapshotStore store, SnapshotStore.Concept concept,
                                                  String query, String shown) throws SQLException {
    if (query.isEmpty() || SnapshotStore.labelHolds(shown, query)) {
      return List.of();
    }
    List<MatchedLabel> out = new ArrayList<>();
    for (SnapshotStore.LabelEntry entry : store.matchingLabels(concept.iri(), query)) {
      if (!entry.value().equalsIgnoreCase(shown)) {
        out.add(new MatchedLabel(entry.value(), entry.lang()));
      }
    }
    return out;
  }

  private static @Nullable TermRef replacedBy(SnapshotStore store, SnapshotStore.Concept concept) throws SQLException {
    if (!concept.obsolete()) {
      return null;
    }
    Optional<SnapshotStore.ConceptMeta> meta = store.conceptMeta(concept.iri());
    if (meta.isEmpty() || meta.get().replacedBy() == null) {
      return null;
    }
    String iri = meta.get().replacedBy();
    return new TermRef(iri, store.prefLabel(iri).orElse(null));
  }

  private static List<TermRef> directParents(SnapshotStore store, String iri) throws SQLException {
    List<TermRef> result = new ArrayList<>();
    for (String parent : new java.util.LinkedHashSet<>(store.parents(iri))) {
      if (!parent.equals(iri)) result.add(new TermRef(parent, store.prefLabel(parent).orElse(null)));
    }
    return List.copyOf(result);
  }

  /** The chain from a root down to the term, which is what separates one "disease" from another. */
  private static @Nullable List<TermRef> path(SnapshotStore store, String iri) throws SQLException {
    List<TermRef> path = new ArrayList<>();
    String current = iri;
    // Bounded rather than recursive: a broader/narrower cycle, which some SKOS vocabularies carry,
    // would otherwise walk forever.
    for (int depth = 0; depth < 32; depth++) {
      List<String> parents = store.parents(current);
      if (parents.isEmpty()) {
        break;
      }
      // The first by IRI, the step the index records for a term too (SnapshotStore.pathParents).
      String parent = parents.get(0);
      if (parent.equals(current) || path.stream().anyMatch(step -> step.termIri().equals(parent))) {
        break;
      }
      path.add(0, new TermRef(parent, store.prefLabel(parent).orElse(null)));
      current = parent;
    }
    return path.isEmpty() ? null : path;
  }

  /** A few of what lies beneath, so an author can see whether the subtree is the one they pictured. */
  private static @Nullable List<TermRef> examples(SnapshotStore store, String iri) throws SQLException {
    List<TermRef> examples = new ArrayList<>();
    for (String child : store.children(iri)) {
      if (examples.size() == EXAMPLE_COUNT) {
        break;
      }
      examples.add(new TermRef(child, store.prefLabel(child).orElse(null)));
    }
    return examples.isEmpty() ? null : examples;
  }

  /* ----------------------------------------------------------------------------------------------
   * Ordering and paging
   * ------------------------------------------------------------------------------------------- */

  /**
   * The order of value sets. An exact label first, then a label that starts with the query, then the
   * shortest, with obsolete terms demoted and the IRI breaking every remaining tie so the same query
   * never returns two different orders. Classes and branches are ordered by {@link #snapshotPage}.
   */
  private static <H> Comparator<H> hitOrder(String query, java.util.function.Function<H, String> label,
                                            java.util.function.Predicate<H> obsolete,
                                            java.util.function.Function<H, String> iri) {
    String needle = query.toLowerCase(Locale.ROOT);
    return Comparator
        .comparing((H h) -> obsolete.test(h))
        .thenComparingInt(h -> labelRank(label.apply(h), needle))
        .thenComparingInt(h -> label.apply(h) == null ? Integer.MAX_VALUE : label.apply(h).length())
        .thenComparing(h -> label.apply(h) == null ? "" : label.apply(h))
        .thenComparing(h -> iri.apply(h) == null ? "" : iri.apply(h));
  }

  private static int labelRank(String label, String needle) {
    if (label == null || needle.isEmpty()) {
      return 3;
    }
    String lower = label.toLowerCase(Locale.ROOT);
    if (lower.equals(needle)) {
      return 0;
    }
    if (lower.startsWith(needle)) {
      return 1;
    }
    return 2;
  }

  private static TypeResults paged(List<? extends Hit> all, int offset, int limit, boolean capped) {
    int total = all.size();
    int from = Math.min(offset, total);
    int to = Math.min(from + limit, total);
    return TypeResults.at(total, capped, offset, limit, List.copyOf(all.subList(from, to)));
  }

  /**
   * The offset and limit a request asks for, defaulting to {@code offset = 0} and
   * {@link PageLimits#DEFAULT_LIMIT} and refusing out-of-range values.
   */
  private static int[] pagingOf(SearchRequest request) {
    int limit = request.limit() == null ? PageLimits.DEFAULT_LIMIT : request.limit();
    if (limit < 1 || limit > PageLimits.MAX_LIMIT) {
      throw new BadSearchRequestException("limit must be between 1 and " + PageLimits.MAX_LIMIT + ".");
    }
    int offset = request.offset() == null ? 0 : request.offset();
    if (offset < 0) {
      throw new BadSearchRequestException("offset must not be negative.");
    }
    return new int[]{offset, limit};
  }

  /* ----------------------------------------------------------------------------------------------
   * Validation
   * ------------------------------------------------------------------------------------------- */

  private static List<String> validatedTypes(List<String> types) {
    for (String type : types) {
      if (type == null || !SearchRequest.ALL_TYPES.contains(type)) {
        throw new BadSearchRequestException(
            "Unknown type '" + type + "'. Accepted: " + String.join(", ", SearchRequest.ALL_TYPES) + ".");
      }
    }
    return types;
  }

  /** Every type but {@code ontology}, which reads the catalog rather than a snapshot. */
  private static boolean needsASource(List<String> types) {
    return types.stream().anyMatch(t -> !SearchRequest.TYPE_ONTOLOGY.equals(t));
  }
}
