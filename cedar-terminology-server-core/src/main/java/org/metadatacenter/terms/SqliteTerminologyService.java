package org.metadatacenter.terms;

import static java.util.Objects.requireNonNull;

import java.util.Locale;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.BranchValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ClassValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.OntologyValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueSetValueConstraint;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.paging.PageLimits;
import org.metadatacenter.terms.domainObjects.*;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.SnapshotDiff;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.TermIdentifiers;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.util.ObjectConverter;
import org.metadatacenter.terms.util.Util;
import org.metadatacenter.terms.util.ValueSetIds;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * An {@link ITerminologyService} served from local, version-pinned {@link SnapshotStore} snapshots.
 *
 * This is a partial implementation: it serves the ontology-scoped class hierarchy and lookup
 * operations ("Bucket A") that the snapshot store can answer, and throws
 * {@link UnsupportedOperationException} for everything else. {@link RoutingTerminologyService} is
 * expected to catch that and fall back to the remote backend, so coverage can grow one operation
 * at a time without breaking any request.
 *
 * A {@link SnapshotProvider} maps an ontology acronym to the {@link SnapshotStore} that currently
 * serves it (typically its {@code latest} snapshot, resolved via the catalog). An ontology with no
 * provider entry is not served locally.
 *
 * Legacy class responses include the hierarchy, preferred labels, synonyms and definitions
 * captured by the snapshot. Their completeness depends on the source and extractor.
 */
public class SqliteTerminologyService implements ITerminologyService {

  /** Resolves the snapshot store that currently serves an ontology, if any. */
  @FunctionalInterface
  public interface SnapshotProvider {
    /** The snapshot serving an ontology at its current ("latest") version, if any. */
    Optional<SnapshotStore> forOntology(@Nullable String ontology);

    /**
     * The snapshot serving an ontology at a specific version (a {@code version_id} or a tag such as
     * {@code latest}). A null/blank/{@code latest} version means the current one. Default: ignore the
     * version and serve latest — a bare provider is not version-aware.
     */
    default Optional<SnapshotStore> forOntology(@Nullable String ontology, @Nullable String version) {
      return forOntology(ontology);
    }

    /** Source-explicit counterpart of {@link #forOntology(String, String)}. */
    default Optional<SnapshotStore> forOntology(@Nullable String sourceSystem, @Nullable String ontology,
                                                @Nullable String version) {
      String sys = SourceKey.normalizeSystem(sourceSystem);
      return SourceKey.DEFAULT_SYSTEM.equals(sys) ? forOntology(ontology, version) : Optional.empty();
    }

    /**
     * As {@link #forOntology(String, String, String)}, with the source and release the snapshot holds. A provider
     * that keeps no catalog knows neither, and returns the snapshot unattributed.
     */
    default Optional<ServedSnapshot> serve(@Nullable String sourceSystem, @Nullable String ontology,
                                           @Nullable String version) {
      return forOntology(sourceSystem, ontology, version).map(ServedSnapshot::unattributed);
    }

    /**
     * The snapshot a release selector names. An exact selector is served only by the snapshot of that identity in
     * that source. Default: the selector's request text through {@link #forOntology(String, String, String)}, which a
     * bare provider reads as latest.
     */
    default Optional<SnapshotStore> forRelease(@Nullable String sourceSystem, @Nullable String ontology,
                                               ReleaseSelector selector) {
      return forOntology(sourceSystem, ontology, selector.requestText());
    }

    /** Selector counterpart of {@link #serve(String, String, String)}. */
    default Optional<ServedSnapshot> serveRelease(@Nullable String sourceSystem, @Nullable String ontology,
                                                  ReleaseSelector selector) {
      return serve(sourceSystem, ontology, selector.requestText());
    }

    /**
     * The canonical IRI the catalog records for a source, whether or not it is served. Empty by default, and for a
     * source the catalog does not know.
     */
    default Optional<String> sourceIri(@Nullable String sourceSystem, @Nullable String ontology) {
      return Optional.empty();
    }

    /** Exact verification must not trust a legacy provider that ignores the requested release. */
    default boolean supportsVersionPins() { return false; }

    /**
     * The versions of an ontology the provider knows. Empty by default. Answers a "what versions
     * exist" query.
     */
    default List<OntologyVersion> versions(String ontology) {
      return List.of();
    }

    default List<OntologyVersion> pinnedVersion(@Nullable String sourceSystem, String ontology, String versionId) {
      return List.of();
    }

    /** Source-explicit counterpart of {@link #versions(String)}. */
    default List<OntologyVersion> versions(@Nullable String sourceSystem, String ontology) {
      String sys = SourceKey.normalizeSystem(sourceSystem);
      return SourceKey.DEFAULT_SYSTEM.equals(sys) ? versions(ontology) : List.of();
    }

    /**
     * The version triple of an ontology's current ("latest") snapshot, or empty when the provider
     * does not serve it. Empty by default. This is the "resolve current" capability the publish
     * pipeline calls to freeze a value constraint.
     */
    default Optional<VersionTriple> currentVersion(String ontology) {
      return Optional.empty();
    }

    /** Source-explicit counterpart of {@link #currentVersion(String)}. */
    default Optional<VersionTriple> currentVersion(@Nullable String sourceSystem, String ontology) {
      String sys = SourceKey.normalizeSystem(sourceSystem);
      return SourceKey.DEFAULT_SYSTEM.equals(sys) ? currentVersion(ontology) : Optional.empty();
    }

    /**
     * The acronym of the served ontology that owns a concept/class IRI (by its namespace), or empty
     * when it cannot be determined unambiguously or is not served. Empty by default. Lets a
     * class-valued constraint be frozen without naming its ontology.
     */
    default Optional<String> ontologyForConceptIri(String conceptIri) {
      return Optional.empty();
    }

    /** Source-explicit counterpart of {@link #ontologyForConceptIri(String)}. */
    default Optional<SourceKey> sourceKeyForConceptIri(String conceptIri) {
      return ontologyForConceptIri(conceptIri).map(SourceKey::bioPortal);
    }

    /**
     * The version triple of a value-set collection's current ("latest") snapshot, or empty when the
     * provider does not serve it as a value-set collection. Empty by default. The value-set analogue
     * of {@link #currentVersion}: it lets a value-set-valued constraint be frozen on publish.
     */
    default Optional<VersionTriple> currentVersionForValueSetCollection(String vsCollection) {
      return Optional.empty();
    }

    /** Source-explicit counterpart of {@link #currentVersionForValueSetCollection(String)}. */
    default Optional<VersionTriple> currentVersionForValueSetCollection(@Nullable String sourceSystem,
                                                                        String vsCollection) {
      String sys = SourceKey.normalizeSystem(sourceSystem);
      return SourceKey.DEFAULT_SYSTEM.equals(sys)
          ? currentVersionForValueSetCollection(vsCollection) : Optional.empty();
    }

    /**
     * Metadata for the ontologies this provider serves locally — the catalog's own registry, used to
     * answer the ontology-list endpoint without crawling BioPortal. Each carries the class count of
     * its current release, when the catalog records one. Empty by default (a bare provider that only
     * resolves snapshot stores).
     */
    default List<Ontology> ontologies() {
      return List.of();
    }
  }

  private final SnapshotProvider provider;

  SnapshotProvider snapshotProvider() { return provider; }

  @Override
  public TermVerification verifyTerm(String iri, ValueConstraints constraints, String apiKey) {
    return new TermMembershipVerifier(provider, null).verify(iri, constraints, apiKey);
  }

  /** The cross-snapshot index, or {@code null} where none is configured. */
  private final @Nullable SearchIndexStore index;

  /**
   * The size at which an ontology is answered from the index rather than from its snapshot.
   *
   * A snapshot has no text index, so it answers by comparing every concept's label and costs what
   * the ontology is large. The index costs what the query matches, which since the ontology is
   * indexed alongside the text is bounded by the ontology too. The two cross around here. Measured
   * 2026-08-26 on the served corpus with the probe "acid": NCBITAXON 971 ms against 65, DDSS 206
   * against 74, MEDGEN 328 against 72, and going the other way DOID 9 ms against 42 and MONDO 23
   * against 47. Below the line the snapshot is simply quicker, and routing everything would make
   * the common small ontology four times slower to spare the rare large one.
   */
  static final long INDEX_ROUTING_TERMS = 250_000L;

  /**
   * How many matches a routed answer carries, and so how high its reported total can go.
   *
   * The snapshot path counts exactly, because it has already compared every label and can afford
   * to. The index stops at a cap, so an ontology answering more matches than this reports the cap
   * instead of the true figure — the page an author reads is unaffected, the count above it is.
   * Set high enough that paging is not what runs out first.
   */
  static final int INDEX_ROUTING_CAP = 10_000;

  private final String bpApiBase;

  @Override
  public String bioPortalBase() {
    return bpApiBase;
  }

  public SqliteTerminologyService(SnapshotProvider provider, @Nullable SearchIndexStore index, String bpApiBase) {
    this(provider, index, INDEX_ROUTING_TERMS, bpApiBase);
  }

  public SqliteTerminologyService(SnapshotProvider provider) {
    this(provider, null);
  }

  public SqliteTerminologyService(SnapshotProvider provider, @Nullable SearchIndexStore index) {
    this(provider, index, INDEX_ROUTING_TERMS);
  }

  /**
   * As above, with the size at which an ontology is answered from the index given rather than
   * assumed. A test cannot build an ontology of a quarter of a million terms to cross the real one.
   */
  SqliteTerminologyService(SnapshotProvider provider, @Nullable SearchIndexStore index, long routeAbove) {
    this(provider, index, routeAbove, org.metadatacenter.cedar.terminology.util.Constants.DEFAULT_BP_API_BASE);
  }

  private SqliteTerminologyService(SnapshotProvider provider, @Nullable SearchIndexStore index, long routeAbove,
                                   String bpApiBase) {
    this.bpApiBase = bpApiBase;
    this.provider = provider;
    this.index = index;
    this.routeAbove = routeAbove;
  }

  /** The size this instance routes above, which is {@link #INDEX_ROUTING_TERMS} unless given. */
  private final long routeAbove;

  @Override
  public boolean servesUnversioned(@Nullable String system, String acronym) {
    return provider instanceof CatalogSnapshotProvider catalog && catalog.currentDistribution(system, acronym)
        && isAvailable(org.metadatacenter.terms.store.UnversionedSource.SYSTEM, acronym);
  }

  /** Whether this backend currently serves the given BioPortal ontology. */
  public boolean isAvailable(@Nullable String ontology) {
    return isAvailable(SourceKey.DEFAULT_SYSTEM, ontology);
  }

  /** Whether this backend currently serves {@code (sourceSystem, ontology)}. */
  public boolean isAvailable(@Nullable String sourceSystem, @Nullable String ontology) {
    return ontology != null && provider.forOntology(sourceSystem, ontology, null).isPresent();
  }

  private SnapshotStore store(@Nullable String ontology) {
    return store(SourceKey.DEFAULT_SYSTEM, ontology, null);
  }

  private SnapshotStore store(@Nullable String ontology, @Nullable String version) {
    return store(SourceKey.DEFAULT_SYSTEM, ontology, version);
  }

  private SnapshotStore store(@Nullable String sourceSystem, @Nullable String ontology, @Nullable String version) {
    Optional<SnapshotStore> snapshot = provider.forOntology(sourceSystem, ontology, version);
    if (snapshot.isPresent()) {
      return snapshot.get();
    }
    throw notServed(sourceSystem, ontology, version);
  }

  /**
   * As {@link #store(String, String, String)}, with the source and release the snapshot holds, so that a hit
   * read from it can say where it came from.
   */
  private ServedSnapshot served(@Nullable String sourceSystem, @Nullable String ontology, @Nullable String version) {
    Optional<ServedSnapshot> snapshot = provider.serve(sourceSystem, ontology, version);
    if (snapshot.isPresent()) {
      return snapshot.get();
    }
    throw notServed(sourceSystem, ontology, version);
  }

  /** As {@link #served(String, String, String)}, for a release named by a selector. */
  private ServedSnapshot served(@Nullable String sourceSystem, @Nullable String ontology, ReleaseSelector release) {
    Optional<ServedSnapshot> snapshot = provider.serveRelease(sourceSystem, ontology, release);
    if (snapshot.isPresent()) {
      return snapshot.get();
    }
    throw notServed(sourceSystem, ontology, release);
  }

  private static RuntimeException notServed(@Nullable String sourceSystem, @Nullable String ontology,
                                            ReleaseSelector release) {
    String label = ontology == null ? "null" : SourceKey.of(sourceSystem, ontology).format();
    if (!(release instanceof ReleaseSelector.Latest)) {
      return new PinnedVersionUnavailableException("Pinned version not served locally: " + label + "@"
          + release.requestText());
    }
    return new UnsupportedOperationException("Ontology not served locally: " + label);
  }

  private static RuntimeException notServed(@Nullable String sourceSystem, @Nullable String ontology,
                                            @Nullable String version) {
    String label = ontology == null ? "null" : SourceKey.of(sourceSystem, ontology).format();
    if (isExplicitPin(version)) {
      return new PinnedVersionUnavailableException("Pinned version not served locally: " + label + "@" + version);
    }
    return new UnsupportedOperationException("Ontology not served locally: " + label);
  }

  /** A page of hits read from one snapshot, each recording the source and release that snapshot holds. */
  private static PagedResults<SearchResult> attributed(PagedResults<SearchResult> page, ServedSnapshot snapshot) {
    snapshot.attribute(page.getCollection());
    return page;
  }

  /** A version request is an explicit pin unless it is null, blank, or the "latest" sentinel. */
  private static boolean isExplicitPin(@Nullable String version) {
    return version != null && !version.isBlank() && !CatalogStore.TAG_LATEST.equalsIgnoreCase(version);
  }

  private OntologyClass toClass(SnapshotStore.Concept c, @Nullable String ontology) {
    OntologyClass converted = new OntologyClass(Util.getShortIdentifier(c.iri()), c.iri(), c.prefLabel(), null,
        ontology, null, null, null, null, false, null, c.hasChildren());
    converted.setObsolete(c.obsolete());
    return converted;
  }

  /** As {@link #toClass(SnapshotStore.Concept, String)} but also fills the captured synonyms (altLabels
   *  and OBO synonym scopes) and, when {@code lang} is given, the label in that language (falling back to
   *  the served pref_label) — used on the class-detail path. */
  private OntologyClass toClass(SnapshotStore st, SnapshotStore.Concept c, @Nullable String ontology, @Nullable String lang)
      throws SQLException {
    List<String> synonyms = st.synonyms(c.iri());
    String label = st.labelInLang(c.iri(), lang).orElse(c.prefLabel());
    String notation = SnapshotStore.servedNotation(st.notations(c.iri()));
    OntologyClass converted = new OntologyClass(Util.getShortIdentifier(c.iri()), c.iri(), label, notation, null,
        ontology, st.definitions(c.iri()).stream().map(SnapshotStore.DefinitionEntry::value).distinct().toList(),
        synonyms.isEmpty() ? null : synonyms, null, null, false, null, c.hasChildren());
    converted.setObsolete(c.obsolete());
    return converted;
  }

  private PagedResults<OntologyClass> paginate(List<SnapshotStore.Concept> rows, String ontology,
                                               int page, int pageSize) {
    int total = rows.size();
    int pageCount = pageSize <= 0 ? 1 : Math.max(1, (int) Math.ceil((double) total / pageSize));
    int from = pageSize <= 0 ? 0 : Math.max(0, (page - 1) * pageSize);
    int to = pageSize <= 0 ? total : Math.min(total, from + pageSize);
    List<OntologyClass> slice = new ArrayList<>();
    for (int i = from; i < to; i++) {
      slice.add(toClass(rows.get(i), ontology));
    }
    return new PagedResults<>(total, page < pageCount, slice);
  }

  /**
   * The ontology's matches from the index, or {@code null} where the snapshot should answer.
   *
   * A snapshot carries no text index, so it answers by comparing every label it holds and costs
   * what the ontology is large. The index costs what the query matches, and since the ontology is
   * indexed alongside the text that is bounded by the ontology too. Past a size the second is much
   * the cheaper; below it the first still wins, which is why this is a threshold and not a switch.
   *
   * Only an unpinned constraint qualifies. The index keeps one version an ontology, so a constraint
   * naming an older release must be answered from the snapshot holding it. A constraint naming none
   * is still checked against what the index actually indexed, because a re-ingest can move the
   * current version before the index catches up, and answering from the stale one would attribute
   * terms to a release that did not produce them.
   *
   * Matching differs: a snapshot finds every query word anywhere in one label or captured name;
   * the index matches tokens by prefix. Both rank exact and whole-word matches before word parts
   * and put live text matches ahead of obsolete ones. The index also ranks by the matched name's
   * property, while a snapshot ranks by the preferred label and puts synonym-only matches last.
   */
  private @Nullable PagedResults<SearchResult> indexAnswer(OntologyValueConstraint ont, String query,
                                                int page, int pageSize, @Nullable String lang,
                                                boolean includeInactive)
      throws SQLException {
    if (index == null || query.isEmpty() || !(ConstraintReleases.of(ont) instanceof ReleaseSelector.Latest)
        || query.contains(":") || query.matches("[A-Za-z]+[_]?[0-9]+")) {
      return null;
    }
    // A request naming a language is answered from the snapshot, which is where the languages are.
    // The index keeps one label a term, the one the store serves, so answering from it would return
    // the default label and say nothing about having done so — the multilingual read path silently
    // absent for exactly the largest ontologies. Slower and right beats faster and quietly wrong.
    if (lang != null && !lang.isBlank()) {
      return null;
    }
    String sourceSystem = SourceKey.normalizeSystem(ont.getSourceSystem());
    String acronym = ont.getAcronym();
    SourceKey key = SourceKey.of(sourceSystem, acronym);
    if (index.indexedTermCount(sourceSystem, acronym) < routeAbove) {
      return null;
    }
    Optional<String> indexed = index.indexedVersion(sourceSystem, acronym);
    Optional<VersionTriple> current = provider.currentVersion(sourceSystem, acronym);
    if (indexed.isEmpty() || current.isEmpty() || !indexed.get().equals(current.get().id())) {
      return null;
    }
    // The index pages and counts every match, obsolete ones included, and cannot leave them out. A field
    // that admits no inactive term is answered from the index only when the snapshot has none to leave out.
    Optional<ServedSnapshot> served = provider.serve(sourceSystem, acronym, null);
    if (!includeInactive && (served.isPresent() ? served.get().store() : store(sourceSystem, acronym, null))
        .hasObsoleteConcepts()) {
      return null;
    }
    // The index holds the release the catalog serves, checked above. A snapshot resolved since then that holds
    // another release says nothing about these hits, so they are credited only with its source.
    String indexedVersion = indexed.get();
    Optional<ServedSnapshot> credited = served.map(snapshot -> snapshot.version() != null
        && indexedVersion.equals(snapshot.version().id())
        ? snapshot : new ServedSnapshot(snapshot.store(), snapshot.sourceIri(), null));
    int size = pageSize <= 0 ? DEFAULT_PAGE_SIZE : pageSize;
    int offset = Math.max(page - 1, 0) * size;
    List<SearchResult> slice = new ArrayList<>();
    for (SearchIndexStore.IndexHit hit
        : index.searchLabelPageByKey(query, List.of(key), false, offset, size, Integer.MAX_VALUE, null).hits()) {
      if (slice.size() >= size) {
        break;
      }
      SearchIndexStore.IndexedTerm t = hit.term();
      SearchResult result = ObjectConverter.toSearchResult(toClass(
          new SnapshotStore.Concept(t.iri(), requireNonNull(t.prefLabel()), t.obsolete(), t.hasChildren()), acronym));
      result.setSourceSystem(t.sourceSystem());
      result.setObsolete(t.obsolete());
      result.setDefinition(t.definition());
      result.setNotation(t.notation());
      result.setMatchedSynonyms(hit.matched().stream().map(SearchIndexStore.IndexedName::value)
          .filter(name -> !name.equalsIgnoreCase(t.prefLabel())).distinct().toList());
      credited.ifPresent(snapshot -> snapshot.attribute(result));
      slice.add(result);
    }
    int total = index.matchCountByKey(query, List.of(key), false, false, INDEX_ROUTING_CAP);
    int pageCount = total == 0 ? 0 : (int) Math.ceil((double) total / size);
    return new PagedResults<>(total, page < pageCount, slice);
  }

  /** What a page holds when the caller names no size, the routes' own default. */
  private static final int DEFAULT_PAGE_SIZE = PageLimits.DEFAULT_LIMIT;

  /** Whether a constraint names a release, rather than taking whichever is current. */
  private static boolean isPinned(@Nullable String version) {
    return version != null && !version.isBlank() && !"latest".equalsIgnoreCase(version.trim());
  }

  /**
   * Paginates a flat list of matched concepts into a {@link SearchResult} page: {@code totalCount}
   * is the full match count, and the source holds a next page when this one does not reach it.
   */
  private PagedResults<SearchResult> pagedSearchResults(List<SnapshotStore.Concept> rows, String ontology,
                                                        int page, int pageSize) {
    try {
      return pagedSearchResults(rows, ontology, page, pageSize, null, null, null);
    } catch (SQLException impossible) {
      // The store is read only when lang is non-null; with lang null it is never touched.
      throw new RuntimeException(impossible);
    }
  }

  /**
   * As above, but when {@code lang} is given re-labels each returned row in that language (falling back
   * to its served pref_label), reading from {@code st}. Only the paginated slice is re-labelled, so the
   * per-row label lookup runs at most {@code pageSize} times, not over the whole result set.
   * Matching aliases travel with each result so clients can retain a synonym or identifier match
   * even when its displayed preferred label does not contain the query.
   */
  private PagedResults<SearchResult> pagedSearchResults(List<SnapshotStore.Concept> rows, @Nullable String ontology,
                                                        int page, int pageSize, @Nullable SnapshotStore st, @Nullable String lang,
                                                        @Nullable String query) throws SQLException {
    return pagedSearchResults(rows, SourceKey.DEFAULT_SYSTEM, ontology, page, pageSize, st, lang, query);
  }

  private PagedResults<SearchResult> pagedSearchResults(List<SnapshotStore.Concept> rows, @Nullable String sourceSystem,
                                                        @Nullable String ontology, int page, int pageSize,
                                                        @Nullable SnapshotStore st, @Nullable String lang,
                                                        @Nullable String query)
      throws SQLException {
    int total = rows.size();
    if (total == 0) {
      return new PagedResults<>(0, false, new ArrayList<>());
    }
    String normalizedSystem = SourceKey.normalizeSystem(sourceSystem);
    int reqSize = pageSize <= 0 ? total : pageSize;
    int pageCount = (int) Math.ceil((double) total / reqSize);
    int from = Math.max(0, (page - 1) * reqSize);
    int to = Math.min(total, from + reqSize);
    String relabelLang = st != null && lang != null && !lang.isBlank() ? lang : null;
    List<SearchResult> slice = new ArrayList<>();
    for (int i = from; i < to; i++) {
      SnapshotStore.Concept c = rows.get(i);
      if (st != null && relabelLang != null) {
        String label = st.labelInLang(c.iri(), relabelLang).orElse(c.prefLabel());
        c = new SnapshotStore.Concept(c.iri(), label, c.obsolete(), c.hasChildren());
      }
      SearchResult result = ObjectConverter.toSearchResult(st == null ? toClass(c, ontology) : toClass(st, c, ontology, lang));
      result.setSourceSystem(normalizedSystem);
      result.setObsolete(c.obsolete());
      if (st != null && query != null && !query.isBlank()) {
        String displayedLabel = c.prefLabel();
        result.setMatchedSynonyms(st.matchingLabels(c.iri(), query).stream()
            .map(SnapshotStore.LabelEntry::value)
            .filter(name -> !name.equalsIgnoreCase(displayedLabel)).distinct().toList());
      }
      slice.add(result);
    }
    return new PagedResults<>(total, page < pageCount, slice);
  }

  private static void requireSupportedBranch(ServedSnapshot served, BranchValueConstraint branch) {
    if (served.unversioned() && "HHEARVS".equals(branch.getAcronym())
        && ConstraintSemantics.operator(branch) == org.metadatacenter.terms.store.BranchOperator.DESCENDANT_LEAF)
      throw new UnsupportedConstraintException("Incomplete HHEARVS coverage cannot establish leaf status.");
  }

  private static void requireRoot(SnapshotStore snapshot, @Nullable String ontology, @Nullable String iri) throws SQLException {
    if (snapshot.get(iri).isEmpty()) throw new UnresolvedConstraintException(ontology, iri);
  }

  private static UnsupportedOperationException unsupported(String op) {
    return new UnsupportedOperationException("Not served by the local snapshot backend: " + op);
  }

  /** Accept raw JSON IRIs and once-encoded transport identifiers without changing RDF identity. */
  private static String decodeIri(String id) {
    return Util.decodeIriIfEncoded(id);
  }

  /**
   * The snapshot acronym for a value-set collection. A vsCollection is usually the bare acronym
   * ({@code NLMVS}, {@code CADSR-VS}) but is sometimes the full registry URL
   * ({@code http://data.bioontology.org/ontologies/CEDARVS}); take the last path segment in that case.
   */
  private static @Nullable String vsCollectionAcronym(String vsCollection) {
    if (vsCollection == null) {
      return null;
    }
    int slash = vsCollection.lastIndexOf('/');
    return slash >= 0 ? vsCollection.substring(slash + 1) : vsCollection;
  }

  /* --------------------------------------------------------------------------------------------
   * Bucket A — implemented from the snapshot store.
   * ------------------------------------------------------------------------------------------ */

  @Override
  public List<OntologyVersion> getPinnedVersion(@Nullable String sourceSystem, String ontology, String versionId) {
    return provider.pinnedVersion(sourceSystem, ontology, versionId);
  }

  @Override
  public List<OntologyVersion> getVersions(String ontology) {
    return getVersions(SourceKey.DEFAULT_SYSTEM, ontology);
  }

  @Override
  public List<OntologyVersion> getVersions(@Nullable String sourceSystem, String ontology) {
    return provider.versions(sourceSystem, ontology);
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersion(String ontology) {
    return resolveCurrentVersion(SourceKey.DEFAULT_SYSTEM, ontology);
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersion(@Nullable String sourceSystem, String ontology) {
    return provider.currentVersion(sourceSystem, ontology).orElse(null);
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersionForClass(String classIri) {
    // classIri -> owning source key (by namespace) -> that source's current triple.
    return provider.sourceKeyForConceptIri(classIri)
        .flatMap(k -> provider.currentVersion(k.sourceSystem(), k.acronym()))
        .orElse(null);
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersionForClass(@Nullable String sourceSystem, String ontology,
                                                               String classIri) throws IOException {
    // The store and its release come from one catalog row, so a refresh between two reads cannot pair the
    // term of one release with the ID of another.
    ServedSnapshot served = provider.serveRelease(SourceKey.normalizeSystem(sourceSystem), ontology,
        ReleaseSelector.LATEST).orElse(null);
    TermVersion release = served == null || served.unversioned() ? null : served.version();
    if (served == null || release == null) {
      return null;
    }
    try {
      return served.store().contains(classIri)
          ? new VersionTriple(release.id(), release.effectiveDate(), release.declaredVersion()) : null;
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersionForValueSetCollection(String vsCollection) {
    return resolveCurrentVersionForValueSetCollection(SourceKey.DEFAULT_SYSTEM, vsCollection);
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersionForValueSetCollection(@Nullable String sourceSystem,
                                                                            String vsCollection) {
    return provider.currentVersionForValueSetCollection(sourceSystem, vsCollection).orElse(null);
  }

  @Override
  public @Nullable VersionDiff diffVersions(String ontology, String fromVersion, String toVersion) throws IOException {
    return diffVersions(SourceKey.DEFAULT_SYSTEM, ontology, fromVersion, toVersion);
  }

  @Override
  public @Nullable VersionDiff diffVersions(@Nullable String sourceSystem, String ontology,
                                            String fromVersion, String toVersion) throws IOException {
    Optional<SnapshotStore> from = provider.forOntology(sourceSystem, ontology, fromVersion);
    Optional<SnapshotStore> to = provider.forOntology(sourceSystem, ontology, toVersion);
    if (from.isEmpty() || to.isEmpty()) {
      return null; // unknown ontology or version — the resource turns this into a 404
    }
    try {
      SnapshotDiff.Diff d = new SnapshotDiff().diff(from.get(), to.get());
      int cap = 25;
      return new VersionDiff(fromVersion, toVersion,
          d.fromConcepts(), d.toConcepts(), d.addedConcepts().size(), d.removedConcepts().size(),
          d.changedConcepts().size(),
          d.fromEdges(), d.toEdges(), d.addedEdges().size(), d.removedEdges().size(),
          d.fromRelations(), d.toRelations(), d.addedRelations().size(), d.removedRelations().size(),
          d.newlyObsoleted().size(),
          d.addedConcepts().stream().limit(cap).toList(),
          d.removedConcepts().stream().limit(cap).toList(),
          d.changedConcepts().stream().limit(cap).toList(),
          d.summary());
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  @Override
  public @Nullable OntologyClass findClass(String id, String ontology, String apiKey, @Nullable String lang) throws IOException {
    try {
      SnapshotStore st = store(ontology);
      Optional<SnapshotStore.Concept> c = st.get(decodeIri(id));
      return c.isPresent() ? toClass(st, c.get(), ontology, lang) : null;
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  @Override
  public @Nullable OntologyClass findClassAtVersion(String id, String ontology, @Nullable String version, String apiKey,
                                                    @Nullable String lang)
      throws IOException {
    try {
      SnapshotStore st = retrievalStore(ontology, version);
      var concept = st.get(decodeIri(id));
      return concept.isPresent() ? toClass(st, concept.get(), ontology, lang) : null;
    } catch (SQLException e) { throw new IOException(e); }
  }

  @Override
  public @Nullable OntologyClass findRegularClass(String id, String ontology, String apiKey) throws IOException {
    // All classes in a snapshot are "regular" (non-provisional).
    return findClass(id, ontology, apiKey);
  }

  @Override
  public List<OntologyClass> getRootClasses(String ontologyId, boolean isFlat, String apiKey) throws IOException {
    try {
      List<OntologyClass> out = new ArrayList<>();
      for (SnapshotStore.Concept c : store(ontologyId).rootsDetailed()) {
        out.add(toClass(c, ontologyId));
      }
      return out;
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  @Override
  public PagedResults<OntologyClass> getClassChildren(String id, String ontology, int page, int pageSize,
                                                      String apiKey) throws IOException {
    try {
      return paginate(store(ontology).childrenDetailed(decodeIri(id)), ontology, page, pageSize);
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  @Override
  public PagedResults<OntologyClass> getClassDescendants(String id, String ontology, int page, int pageSize,
                                                         String apiKey) throws IOException {
    try {
      return paginate(store(ontology).descendantsDetailed(decodeIri(id)), ontology, page, pageSize);
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  @Override
  public List<OntologyClass> getClassParents(String id, String ontology, String apiKey) throws IOException {
    try {
      List<OntologyClass> out = new ArrayList<>();
      for (SnapshotStore.Concept c : store(ontology).parentsDetailed(decodeIri(id))) {
        out.add(toClass(c, ontology));
      }
      return out;
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  /* --------------------------------------------------------------------------------------------
   * Remaining operations — unsupported ones throw so the router falls back to the remote backend.
   * ------------------------------------------------------------------------------------------ */

  @Override
  public List<TreeNode> getClassTree(String id, String ontology, boolean isFlat, String apiKey) {
    throw unsupported("getClassTree");
  }

  @Override
  public Ontology findOntology(String id, boolean includeDetails, String apiKey) {
    // The ontology's own metadata, from the catalog. A non-served ontology throws so the router can
    // fall back to the remote backend (e.g. for its BioPortal isFlat flag).
    return provider.ontologies().stream()
        .filter(o -> id != null && id.equals(o.getId()))
        .findFirst()
        .orElseThrow(() -> unsupported("findOntology: " + id));
  }

  @Override
  public List<Ontology> findAllOntologies(boolean includeDetails, String apiKey) {
    // The ontologies this server versions — reported from the catalog, not by crawling BioPortal.
    return provider.ontologies();
  }

  @Override
  public PagedResults<OntologyClass> findAllClassesInOntology(String ontology, int page, int pageSize, String apiKey)
      throws IOException {
    // Whole-ontology enumeration — backs the picker's "select the whole ontology" dropdown, which
    // opens with an empty query. Ordered by IRI for a deterministic page sequence.
    try {
      return paginate(store(ontology).allConceptsDetailed(), ontology, page, pageSize);
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  @Override
  public List<OntologyProperty> getRootProperties(String ontologyId, String apiKey) {
    throw unsupported("getRootProperties");
  }

  @Override
  public OntologyProperty findProperty(String id, String ontology, String apiKey) {
    throw unsupported("findProperty");
  }

  @Override
  public List<OntologyProperty> findAllPropertiesInOntology(String ontology, String apiKey) {
    throw unsupported("findAllPropertiesInOntology");
  }

  @Override
  public List<TreeNode> getPropertyTree(String id, String ontology, String apiKey) {
    throw unsupported("getPropertyTree");
  }

  @Override
  public List<OntologyProperty> getPropertyChildren(String id, String ontology, String apiKey) {
    throw unsupported("getPropertyChildren");
  }

  @Override
  public List<OntologyProperty> getPropertyDescendants(String id, String ontology, String apiKey) {
    throw unsupported("getPropertyDescendants");
  }

  @Override
  public List<OntologyProperty> getPropertyParents(String id, String ontology, String apiKey) {
    throw unsupported("getPropertyParents");
  }

  @Override
  public Value findRegularValue(String id, String ontology, String apiKey) {
    throw unsupported("findRegularValue");
  }

  @Override
  public Value findValue(String id, String ontology, String apiKey) {
    throw unsupported("findValue");
  }

  @Override
  public PagedResults<Value> findAllValuesInValueSetByValue(String id, String ontology, int page, int pageSize,
                                                            String apiKey) {
    throw unsupported("findAllValuesInValueSetByValue");
  }

  /**
   * Class search over a single locally-served ontology — the primitive behind the picker's term
   * search and the type-ahead autocomplete. Two shapes are served:
   * <ul>
   *   <li>ontology-scoped: a single acronym in {@code sources}, matching labels across the ontology;</li>
   *   <li>branch-scoped: {@code source} + {@code subtreeRootId}, matching labels within that class
   *       and its descendants.</li>
   * </ul>
   * Everything else falls through to the remote backend by throwing {@link UnsupportedOperationException}:
   * non-class scopes (value sets, values, properties), multi-source searches, and the {@code all}
   * scope (which would also need value sets).
   *
   * <p>Matching finds every query word, case-insensitively, anywhere in one preferred label or
   * captured name. Exact labels and whole words rank ahead of word parts, with synonym-only
   * matches last within each live or obsolete group. This is not BioPortal's Solr behaviour:
   * {@code suggest} is treated the same as a normal search, and {@code maxDepth} is not honoured —
   * a branch search returns the whole subtree. The route defaults it to 1, so honouring it here would
   * narrow every caller that leaves it out; integrated search honours the depth a constraint states.
   */
  @Override
  public PagedResults<SearchResult> search(String q, List<String> scope, List<String> sources, boolean suggest,
                                           @Nullable String source, @Nullable String subtreeRootId, int maxDepth, int page, int pageSize,
                                           boolean displayContext, boolean displayLinks, String apiKey,
                                           ValueSetIds valueSetIds) throws IOException {
    boolean classOnly = scope != null && !scope.isEmpty()
        && scope.stream().allMatch(s -> s.equalsIgnoreCase("classes"));
    if (!classOnly) {
      throw unsupported("search (only class-scoped search is served locally)");
    }
    String query = normalizeSearchText(q);
    try {
      List<SnapshotStore.Concept> rows;
      String ontology;
      if (subtreeRootId != null && !subtreeRootId.isEmpty()) {
        ontology = source;
        SnapshotStore snapshot = store(ontology);
        requireRoot(snapshot, ontology, decodeIri(subtreeRootId));
        rows = snapshot.searchByLabelUnderRoot(decodeIri(subtreeRootId), query, false, 0);
      } else {
        if (sources == null || sources.size() != 1) {
          throw unsupported("search (expects a single ontology source)");
        }
        ontology = sources.get(0);
        rows = store(ontology).searchByLabel(query, false, 0);
      }
      return pagedSearchResults(rows, ontology, page, pageSize, store(ontology), null, query);
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  @Override
  public PagedResults<SearchResult> propertySearch(String q, List<String> sources, boolean exactMatch,
                                                   boolean requireDefinitions, int page, int pageSize,
                                                   boolean displayContext, boolean displayLinks, String apiKey) {
    throw unsupported("propertySearch");
  }

  /**
   * The CEDAR Embeddable Editor's single terminology call: search for conforming values given a
   * controlled-term field's {@code valueConstraints} and any typed text. Served locally for the
   * single-source shapes the snapshot can answer:
   * <ul>
   *   <li>a single value set — enumerate or search the direct children of the value-set class in
   *       its collection snapshot;</li>
   *   <li>a single ontology — enumerate on empty text, else label search;</li>
   *   <li>a single branch (class + descendants to the branch's depth) — label search within it;</li>
   *   <li>an explicit set of enumerated classes — filtered and sorted by preferred label
   *       (self-contained, needs no snapshot);</li>
   *   <li>anything else, as the combined answers to each of its parts, where every part is served
   *       locally.</li>
   * </ul>
   * A part whose source is not served locally throws, so the router falls back to BioPortal.
   */
  @Override
  public PagedResults<SearchResult> integratedSearch(Optional<String> q, ValueConstraints valueConstraints, int page,
                                                     int pageSize, String apiKey, @Nullable String lang) throws IOException {
    if (valueConstraints == null) {
      throw unsupported("integratedSearch (no value constraints)");
    }
    if (valueConstraints.isComposed()) {
      return composedResults(q, valueConstraints, page, pageSize, apiKey, lang);
    }
    List<OntologyValueConstraint> ontologies = valueConstraints.getOntologies();
    List<BranchValueConstraint> branches = valueConstraints.getBranches();
    List<ValueSetValueConstraint> valueSets = valueConstraints.getValueSets();
    List<ClassValueConstraint> classes = valueConstraints.getClasses();
    boolean hasOntologies = ontologies != null && !ontologies.isEmpty();
    boolean hasBranches = branches != null && !branches.isEmpty();
    boolean hasValueSets = valueSets != null && !valueSets.isEmpty();
    boolean hasClasses = classes != null && !classes.isEmpty();

    // A single value set: its values are the children of the value-set class in its vsCollection
    // snapshot — BioPortal serves the same via GET /ontologies/{vsCollection}/classes/{vsId}/children.
    // Enumerate (empty text) or match the snapshot's names, including synonyms and identifiers.
    // The direct-member restriction is shared with exact membership verification.
    if (hasValueSets && valueSets.size() == 1 && !hasOntologies && !hasBranches && !hasClasses) {
      ValueSetValueConstraint vs = valueSets.get(0);
      String acronym = vsCollectionAcronym(vs.getVsCollection());
      String sys = SourceKey.normalizeSystem(vs.getSourceSystem());
      try {
        ServedSnapshot served = served(sys, acronym, ConstraintReleases.of(vs));
        SnapshotStore st = served.store();
        requireRoot(st, acronym, decodeIri(vs.getUri()));
        String query = normalizeSearchText(q.orElse(""));
        List<SnapshotStore.Concept> values = new ArrayList<>(query.isEmpty()
            ? st.childrenDetailed(decodeIri(vs.getUri()))
            : st.searchByLabelUnderRoot(decodeIri(vs.getUri()), query, false, 0, 1));
        values.removeIf(c -> vs.getExclusions().contains(c.iri())
            || (!valueConstraints.isIncludeInactive() && c.obsolete()));
        var iris = TermIdentifiers.exactIris(query);
        values.sort(Comparator.comparing((SnapshotStore.Concept c) -> !iris.contains(c.iri()))
            .thenComparing(SnapshotStore.Concept::obsolete)
            .thenComparing(c -> c.prefLabel() == null ? "" : c.prefLabel(), String.CASE_INSENSITIVE_ORDER));
        return attributed(pagedSearchResults(values, sys, acronym, page, pageSize, st, lang, query), served);
      } catch (SQLException e) {
        throw new IOException(e);
      }
    }
    // Enumerated classes on their own — self-contained, no snapshot needed.
    if (hasClasses && !hasOntologies && !hasBranches && !hasValueSets) {
      return integratedSearchEnumeratedClasses(q, admittedClasses(classes, valueConstraints.isIncludeInactive()),
          page, pageSize);
    }
    // A single ontology — enumerate on empty text, else label-search — served at the constraint's
    // pinned version (null = latest). Resolved here rather than via the public search() so the version
    // can be honored; the picker's live search() stays latest.
    if (hasOntologies && ontologies.size() == 1 && !hasBranches && !hasClasses && !hasValueSets) {
      OntologyValueConstraint ont = ontologies.get(0);
      String sys = SourceKey.normalizeSystem(ont.getSourceSystem());
      String query = normalizeSearchText(q.orElse(""));
      try {
        // Index answers have already been paged. Apply source restrictions to the complete snapshot first.
        boolean includeInactive = valueConstraints.isIncludeInactive();
        PagedResults<SearchResult> fromIndex = ont.getExclusions().isEmpty()
            ? indexAnswer(ont, query, page, pageSize, lang, includeInactive) : null;
        if (fromIndex != null) {
          return fromIndex;
        }
        ServedSnapshot served = served(sys, ont.getAcronym(), ConstraintReleases.of(ont));
        SnapshotStore st = served.store();
        List<SnapshotStore.Concept> rows;
        if (query.isEmpty()) {
          rows = new ArrayList<>(st.allConceptsDetailed(includeInactive));
          rows.sort(Comparator.comparing(SnapshotStore.Concept::obsolete));
        } else {
          rows = st.searchByLabel(query, false, 0, includeInactive);
        }
        return attributed(pagedSearchResults(included(rows, ont.getExclusions()), sys, ont.getAcronym(), page,
            pageSize, st, lang, query), served);
      } catch (SQLException e) {
        throw new IOException(e);
      }
    }
    // A single branch at the constraint's pinned version, read as its operator says: the class and its
    // descendants (is-a), its descendants (descendant-of), or its leaf descendants (descendant-leaf), to the
    // branch's depth. The branch root IRI is decoded first: some ontologies (e.g. GDMT) store it
    // percent-encoded and BioPortal decodes before matching; a normal IRI has nothing to decode.
    if (hasBranches && branches.size() == 1 && !hasOntologies && !hasClasses && !hasValueSets) {
      BranchValueConstraint branch = branches.get(0);
      String sys = SourceKey.normalizeSystem(branch.getSourceSystem());
      String query = normalizeSearchText(q.orElse(""));
      try {
        ServedSnapshot served = served(sys, branch.getAcronym(), ConstraintReleases.of(branch));
        SnapshotStore st = served.store();
        requireSupportedBranch(served, branch);
        requireRoot(st, branch.getAcronym(), decodeIri(branch.getUri()));
        List<SnapshotStore.Concept> rows = st.searchBranchByLabel(decodeIri(branch.getUri()), query, false, 0,
            ConstraintSemantics.maxDepth(branch), ConstraintSemantics.operator(branch),
            valueConstraints.isIncludeInactive());
        return attributed(pagedSearchResults(rows, sys, branch.getAcronym(), page, pageSize, st, lang, query), served);
      } catch (SQLException e) {
        throw new IOException(e);
      }
    }
    return integratedSearchCombined(q, valueConstraints, page, pageSize, apiKey, lang);
  }

  /**
   * A field with several constraints, or constraints of several kinds, as the union of each one's own
   * answer.
   *
   * These went to BioPortal, which cannot honour a pinned release, so a pinned field failed, and does
   * not honour a branch's depth, so a field offered terms its own membership check refused. Each part
   * is now answered here at its own release and depth. A term two parts reach is offered once, and
   * the whole is ordered as the BioPortal path orders several sources: closest match first for typed
   * text, by label for a browse. Each part is read up to the window the BioPortal path reads, and an
   * answer that met it says its count is capped.
   */
  private PagedResults<SearchResult> integratedSearchCombined(Optional<String> q, ValueConstraints vc, int page,
                                                              int pageSize, String apiKey, @Nullable String lang)
      throws IOException {
    // Each part admits inactive terms exactly when the field does.
    boolean includeInactive = vc.isIncludeInactive();
    List<ValueConstraints> parts = new ArrayList<>();
    for (OntologyValueConstraint ontology : listOf(vc.getOntologies())) {
      parts.add(ValueConstraints.part(List.of(ontology), List.of(), List.of(), List.of(), includeInactive));
    }
    for (BranchValueConstraint branch : listOf(vc.getBranches())) {
      parts.add(ValueConstraints.part(List.of(), List.of(branch), List.of(), List.of(), includeInactive));
    }
    for (ValueSetValueConstraint valueSet : listOf(vc.getValueSets())) {
      parts.add(ValueConstraints.part(List.of(), List.of(), List.of(valueSet), List.of(), includeInactive));
    }
    if (!listOf(vc.getClasses()).isEmpty()) {
      parts.add(ValueConstraints.part(List.of(), List.of(), List.of(), vc.getClasses(), includeInactive));
    }
    if (parts.size() < 2) {
      throw unsupported("integratedSearch (a constraint shape the local store does not serve)");
    }
    List<IntegratedSearchWindow.Source> sources = new ArrayList<>();
    for (ValueConstraints part : parts) {
      sources.add((p, size) -> integratedSearch(q, part, p, size, apiKey, lang));
    }
    IntegratedSearchWindow.Window window = IntegratedSearchWindow.collect(sources);
    Map<String, SearchResult> once = new LinkedHashMap<>();
    for (SearchResult result : window.results()) {
      once.merge(result.getLdId() != null ? result.getLdId() : result.getId(), result,
          (first, next) -> first.isObsolete() && !next.isObsolete() ? next : first);
    }
    List<SearchResult> ordered = new ArrayList<>(once.values());
    String query = normalizeSearchText(q.orElse(""));
    if (query.isEmpty()) {
      ordered.sort(Comparator.comparing(r -> r.getPrefLabel() == null ? "" : r.getPrefLabel(),
          String.CASE_INSENSITIVE_ORDER));
    } else {
      Util.sortByClosestMatch(query, ordered);
    }
    // Stable partition after the cross-source sort, before slicing the merged page.
    var iris = TermIdentifiers.exactIris(query);
    ordered.sort(Comparator.comparing((SearchResult r) -> r.getLdId() == null || !iris.contains(r.getLdId()))
        .thenComparing(SearchResult::isObsolete));
    PagedResults<SearchResult> results = Util.generatePaginatedResults(ordered, page, pageSize, Optional.empty());
    if (window.truncated()) {
      results.setCountCapped(true);
    }
    return results;
  }

  /**
   * The terms a composed rule admits that match the typed text, from locally served snapshots.
   *
   * <p>Every operand is checked first: an unresolved reference, an unserved source or release, or an absent branch
   * base term refuses the request, so an exclusion or an intersection operand is never skipped because it could not
   * be read. Candidates then come from the positive operands only, each searched by the typed text and read up to
   * the window integrated search reads. An intersection contributes the candidates of its narrowest operand, and a
   * resolved reference those of its own positive operands. Each distinct candidate is then decided exactly for the
   * whole rule, intersections, exclusions and every level's {@code includeInactive} included, by the membership
   * check verification uses, so search, retrieval and verification admit the same terms.
   *
   * <p>The answer lists each term once, exact identifier matches first, then active before inactive terms, then the
   * closest match to the text, or by label for a browse. When any operand holds more candidates than the window, the
   * answer says its count is capped.
   */
  private PagedResults<SearchResult> composedResults(Optional<String> q, ValueConstraints constraints, int page,
                                                     int pageSize, String apiKey, @Nullable String lang)
      throws IOException {
    TermMembershipVerifier verifier = new TermMembershipVerifier(provider, null);
    verifier.requireLocal(constraints);
    String query = normalizeSearchText(q.orElse(""));
    List<IntegratedSearchWindow.Source> sources = new ArrayList<>();
    candidateSources(ComposedRule.of(constraints), query, apiKey, lang, sources);
    IntegratedSearchWindow.Window window = IntegratedSearchWindow.collect(sources);
    Map<String, SearchResult> admitted = new LinkedHashMap<>();
    java.util.Set<String> refused = new java.util.HashSet<>();
    for (SearchResult candidate : window.results()) {
      String iri = candidate.getLdId() != null ? candidate.getLdId() : candidate.getId();
      if (iri == null || refused.contains(iri)) {
        continue;
      }
      SearchResult known = admitted.get(iri);
      if (known != null) {
        if (known.isObsolete() && !candidate.isObsolete()) {
          admitted.put(iri, candidate);
        }
        continue;
      }
      TermVerification verdict = verifier.verify(iri, constraints, apiKey);
      switch (verdict.status()) {
        case "passed" -> admitted.put(iri, candidate);
        case "failed" -> refused.add(iri);
        default -> throw new UnsupportedConstraintException(verdict.message());
      }
    }
    List<SearchResult> ordered = new ArrayList<>(admitted.values());
    if (query.isEmpty()) {
      ordered.sort(Comparator.comparing(r -> r.getPrefLabel() == null ? "" : r.getPrefLabel(),
          String.CASE_INSENSITIVE_ORDER));
    } else {
      Util.sortByClosestMatch(query, ordered);
    }
    var iris = TermIdentifiers.exactIris(query);
    ordered.sort(Comparator.comparing((SearchResult r) -> r.getLdId() == null || !iris.contains(r.getLdId()))
        .thenComparing(SearchResult::isObsolete));
    PagedResults<SearchResult> results = Util.generatePaginatedResults(ordered, page, pageSize, Optional.empty());
    if (window.truncated()) {
      results.setCountCapped(true);
    }
    return results;
  }

  /** The candidate sources of a rule's positive operands; its exclusions remove terms and offer none. */
  private void candidateSources(ComposedRule rule, String query, String apiKey, @Nullable String lang,
                                List<IntegratedSearchWindow.Source> sources) {
    for (org.metadatacenter.cedar.terminology.validation.integratedsearch.CodedOperand operand : rule.values()) {
      candidateSource(narrowest(operand.atoms()), query, apiKey, lang, sources);
    }
  }

  /**
   * The operand whose candidates an intersection reads: every member of the intersection is a member of each
   * operand, so the one likely to hold fewest terms does: a class, then a branch, then a reference, then an
   * ontology.
   */
  private static org.metadatacenter.cedar.terminology.validation.integratedsearch.AtomicCodedOperand narrowest(
      List<org.metadatacenter.cedar.terminology.validation.integratedsearch.AtomicCodedOperand> atoms) {
    org.metadatacenter.cedar.terminology.validation.integratedsearch.AtomicCodedOperand best = atoms.get(0);
    for (var atom : atoms) {
      if (breadth(atom) < breadth(best)) {
        best = atom;
      }
    }
    return best;
  }

  private static int breadth(org.metadatacenter.cedar.terminology.validation.integratedsearch.AtomicCodedOperand atom) {
    return switch (atom) {
      case org.metadatacenter.cedar.terminology.validation.integratedsearch.ClassOperand ignored -> 0;
      case org.metadatacenter.cedar.terminology.validation.integratedsearch.BranchOperand ignored -> 1;
      case org.metadatacenter.cedar.terminology.validation.integratedsearch.ReferenceOperand ignored -> 2;
      case org.metadatacenter.cedar.terminology.validation.integratedsearch.OntologyOperand ignored -> 3;
    };
  }

  private void candidateSource(org.metadatacenter.cedar.terminology.validation.integratedsearch.AtomicCodedOperand atom,
                               String query, String apiKey, @Nullable String lang,
                               List<IntegratedSearchWindow.Source> sources) {
    switch (atom) {
      case org.metadatacenter.cedar.terminology.validation.integratedsearch.ReferenceOperand reference -> {
        ComposedRule nested = ComposedRule.resolved(reference);
        if (nested == null) {
          throw new UnresolvedReferenceException(reference);
        }
        candidateSources(nested, query, apiKey, lang, sources);
      }
      case org.metadatacenter.cedar.terminology.validation.integratedsearch.ClassOperand term ->
          sources.add((p, size) -> p == 1 ? classCandidate(term, query) : new PagedResults<>(0, false, List.of()));
      default -> {
        // Inactive terms are read too: a referenced rule may admit them, and the exact check decides.
        ValueConstraints part = ComposedRule.part(atom, true);
        Optional<String> text = query.isEmpty() ? Optional.empty() : Optional.of(query);
        sources.add((p, size) -> integratedSearch(text, part, p, size, apiKey, lang));
      }
    }
  }

  /** A named term, read from its release so that its label and activity are the release's, when the text matches. */
  private PagedResults<SearchResult> classCandidate(
      org.metadatacenter.cedar.terminology.validation.integratedsearch.ClassOperand term, String query)
      throws IOException {
    try {
      String sys = SourceKey.normalizeSystem(term.getSourceSystem());
      String acronym = term.getSourceAcronym();
      ServedSnapshot served = retrievalServed(sys, acronym, ConstraintReleases.of(term));
      SnapshotStore st = served.store();
      Optional<SnapshotStore.Concept> concept = st.get(term.getTermIri());
      String lower = query.toLowerCase(Locale.ROOT);
      boolean matches = query.isEmpty() || query.equals(term.getTermIri())
          || term.getTermLabel().toLowerCase(Locale.ROOT).contains(lower)
          || concept.map(c -> c.prefLabel() != null && c.prefLabel().toLowerCase(Locale.ROOT).contains(lower)).orElse(false);
      if (concept.isEmpty() || !matches) {
        return new PagedResults<>(0, false, List.of());
      }
      SearchResult result = ObjectConverter.toSearchResult(toClass(st, concept.get(), acronym, null));
      result.setSourceSystem(sys);
      result.setObsolete(concept.get().obsolete());
      served.attribute(result);
      return new PagedResults<>(1, false, List.of(result));
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  private static <T> List<T> listOf(List<T> list) {
    return list == null ? List.of() : list;
  }

  /**
   * The enumerated classes a field admits. A field that admits no inactive term leaves out a class its
   * source's snapshot marks obsolete, at the release the class names. A class whose source this
   * backend does not serve keeps its place, since nothing here says it is inactive.
   */
  private List<ClassValueConstraint> admittedClasses(List<ClassValueConstraint> classes, boolean includeInactive)
      throws IOException {
    List<ClassValueConstraint> admitted = new ArrayList<>();
    for (ClassValueConstraint c : classes) {
      String acronym = c.getSource() == null ? null : Util.getShortIdentifier(c.getSource());
      var release = ConstraintReleases.of(c);
      if (!(release instanceof ReleaseSelector.Latest)
          || org.metadatacenter.terms.store.UnversionedSource.current(c.getSourceSystem())
          || (acronym != null && servesUnversioned(c.getSourceSystem(), acronym))) {
        requireHeldByCurrentDistribution(c, retrievalServed(c.getSourceSystem(), acronym, release));
      }
      if (includeInactive || !knownObsolete(c)) {
        admitted.add(c);
      }
    }
    return admitted;
  }

  /** Refuses a listed class its current distribution does not hold; a versioned snapshot is not checked. */
  private static void requireHeldByCurrentDistribution(ClassValueConstraint c, ServedSnapshot snapshot)
      throws IOException {
    try {
      if (snapshot.unversioned() && (c.getUri() == null || !snapshot.store().contains(decodeIri(c.getUri()))))
        throw new UnsupportedConstraintException("The selected class is absent from the current distribution.");
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  /** Whether the snapshot an enumerated class names marks it obsolete; false when no snapshot is served. */
  private boolean knownObsolete(ClassValueConstraint c) throws IOException {
    String acronym = c.getSource() == null ? null : Util.getShortIdentifier(c.getSource());
    if (acronym == null || c.getUri() == null) {
      return false;
    }
    Optional<SnapshotStore> snapshot = provider.forRelease(SourceKey.normalizeSystem(c.getSourceSystem()), acronym,
        ConstraintReleases.of(c));
    if (snapshot.isEmpty()) {
      return false;
    }
    try {
      return snapshot.get().conceptMeta(decodeIri(c.getUri())).map(SnapshotStore.ConceptMeta::obsolete).orElse(false);
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  /**
   * Return exact, case-sensitive IRIs first. Keep label substring matching and alphabetical
   * order for the remaining offers. A saved offer is not a release membership verdict.
   */
  private PagedResults<SearchResult> integratedSearchEnumeratedClasses(Optional<String> q,
                                                                       List<ClassValueConstraint> classes,
                                                                       int page, int pageSize) throws IOException {
    String identifier = normalizeSearchText(q.orElse(""));
    String query = identifier.toLowerCase(Locale.ROOT);
    List<ClassValueConstraint> offered = classes.stream()
        .filter(c -> c.getPrefLabel() != null && (identifier.equals(c.getUri())
            || c.getPrefLabel().toLowerCase(Locale.ROOT).contains(query)))
        .sorted(Comparator.comparing((ClassValueConstraint c) -> !identifier.equals(c.getUri()))
            .thenComparing(ClassValueConstraint::getPrefLabel, String.CASE_INSENSITIVE_ORDER))
        .toList();
    List<SearchResult> all = new ArrayList<>(offered.size());
    for (ClassValueConstraint c : offered) {
      all.add(ObjectConverter.toSearchResult(c, bpApiBase));
    }
    PagedResults<SearchResult> results = pageOf(all, page, pageSize);
    // Only the page is attributed, since each class costs a snapshot lookup. The page is a sublist of the
    // offered classes in order, so its first hit is the offered class at the page's start.
    int from = pageSize <= 0 ? 0 : Math.max(0, (page - 1) * pageSize);
    List<SearchResult> slice = results.getCollection();
    for (int i = 0; i < slice.size(); i++) {
      ClassValueConstraint named = offered.get(from + i);
      SearchResult hit = slice.get(i);
      hit.setSourceSystem(SourceKey.normalizeSystem(named.getSourceSystem()));
      attributeEnumerated(hit, named);
    }
    return results;
  }

  /**
   * Records where an enumerated class comes from, when the snapshot of the release it names holds it.
   *
   * <p>The hit is the constraint's own copy of the class, so nothing has been read. A snapshot that holds the class
   * supplies the release and the class's notation, and one that does not leaves the hit as it was, since the
   * constraint alone does not say which release its copy was taken from.
   */
  private void attributeEnumerated(SearchResult hit, ClassValueConstraint c) throws IOException {
    String acronym = c.getSource() == null ? null : Util.getShortIdentifier(c.getSource());
    if (acronym == null || c.getUri() == null) {
      return;
    }
    Optional<ServedSnapshot> snapshot = provider.serveRelease(SourceKey.normalizeSystem(c.getSourceSystem()), acronym,
        ConstraintReleases.of(c));
    if (snapshot.isEmpty()) {
      return;
    }
    try {
      String iri = decodeIri(c.getUri());
      if (snapshot.get().store().conceptMeta(iri).isEmpty()) {
        return;
      }
      if (hit.getNotation() == null) {
        hit.setNotation(SnapshotStore.servedNotation(snapshot.get().store().notations(iri)));
      }
      snapshot.get().attribute(hit);
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }

  /**
   * Some BioPortal preferred labels retain a JSON-style escaped quote (notably CHEBI). Accept
   * that spelling as text without rewriting the stored label or interpreting other escape syntax.
   * URI/CURIE queries retain their exact bytes; they are identifiers rather than label text.
   */
  static String normalizeSearchText(String text) {
    String query = text == null ? "" : text.trim();
    if (query.matches("^[A-Za-z][A-Za-z0-9+.-]*:.*")) {
      return query;
    }
    StringBuilder normalized = new StringBuilder(query.length());
    for (int i = 0; i < query.length(); i++) {
      if (query.charAt(i) == '\\' && i + 1 < query.length() && query.charAt(i + 1) == '"'
          && (i == 0 || query.charAt(i - 1) != '\\')) {
        normalized.append('"');
        i++;
      } else {
        normalized.append(query.charAt(i));
      }
    }
    return normalized.toString();
  }

  /** Paginates an already-built, ordered result list using BioPortal's single-source contract. */
  private PagedResults<SearchResult> pageOf(List<SearchResult> all, int page, int pageSize) {
    int total = all.size();
    if (total == 0) {
      return new PagedResults<>(0, false, new ArrayList<>());
    }
    int reqSize = pageSize <= 0 ? total : pageSize;
    int pageCount = (int) Math.ceil((double) total / reqSize);
    int from = Math.min(Math.max(0, (page - 1) * reqSize), total);
    int to = Math.min(total, from + reqSize);
    List<SearchResult> slice = new ArrayList<>(all.subList(from, to));
    return new PagedResults<>(total, page < pageCount, slice);
  }

  @Override
  public PagedResults<SearchResult> integratedRetrieve(ValueConstraints valueConstraints, int page, int pageSize,
                                                       String apiKey) throws IOException {
    if (valueConstraints.isComposed()) {
      // A composed rule admits a set, so retrieval lists it as a browse lists it: once each, ordered by label.
      return composedResults(Optional.empty(), valueConstraints, page, pageSize, apiKey, null);
    }
    List<org.metadatacenter.terms.util.OffsetPaging.PageSource<SearchResult>> sources = new ArrayList<>();
    for (ValueConstraints part : RetrievalSources.parts(valueConstraints)) {
      sources.add((p, size) -> retrievePart(part, p, size));
    }
    return RetrievalSources.page(sources, page, pageSize);
  }

  private static List<SnapshotStore.Concept> included(List<SnapshotStore.Concept> rows, java.util.Set<String> excluded) {
    return excluded.isEmpty() ? rows : rows.stream().filter(c -> !excluded.contains(c.iri())).toList();
  }

  private SnapshotStore retrievalStore(@Nullable String acronym, @Nullable String version) {
    return retrievalStore(SourceKey.DEFAULT_SYSTEM, acronym, version);
  }

  private SnapshotStore retrievalStore(@Nullable String sourceSystem, @Nullable String acronym, @Nullable String version) {
    if (RetrievalSources.pinned(version) && !provider.supportsVersionPins())
      throw new PinnedVersionUnavailableException("The snapshot provider cannot honor a version pin.");
    return store(sourceSystem, acronym, version);
  }

  /** As {@link #retrievalServed(String, String, String)}, for a release named by a selector. */
  private ServedSnapshot retrievalServed(@Nullable String sourceSystem, @Nullable String acronym,
                                         ReleaseSelector release) {
    if (!(release instanceof ReleaseSelector.Latest) && !provider.supportsVersionPins())
      throw new PinnedVersionUnavailableException("The snapshot provider cannot honor a version pin.");
    return served(sourceSystem, acronym, release);
  }

  /** As {@link #retrievalStore(String, String, String)}, with the source and release the snapshot holds. */
  private ServedSnapshot retrievalServed(@Nullable String sourceSystem, @Nullable String acronym,
                                         @Nullable String version) {
    if (RetrievalSources.pinned(version) && !provider.supportsVersionPins())
      throw new PinnedVersionUnavailableException("The snapshot provider cannot honor a version pin.");
    return served(sourceSystem, acronym, version);
  }

  private PagedResults<SearchResult> retrievePart(ValueConstraints part, int page, int pageSize) throws IOException {
    try {
      boolean includeInactive = part.isIncludeInactive();
      if (!listOf(part.getClasses()).isEmpty()) {
        List<SearchResult> classes = new ArrayList<>();
        for (ClassValueConstraint c : part.getClasses()) {
          String sys = SourceKey.normalizeSystem(c.getSourceSystem());
          if (!RetrievalSources.pinned(c.getVersion())) {
            if (org.metadatacenter.terms.store.UnversionedSource.current(sys)) {
              requireHeldByCurrentDistribution(c, retrievalServed(sys,
                  c.getSource() == null ? null : Util.getShortIdentifier(c.getSource()), ConstraintReleases.of(c)));
            }
            if (!includeInactive && knownObsolete(c)) {
              continue;
            }
            SearchResult sr = ObjectConverter.toSearchResult(c, bpApiBase);
            sr.setSourceSystem(sys);
            attributeEnumerated(sr, c);
            classes.add(sr);
          } else {
            String acronym = Util.getShortIdentifier(c.getSource());
            ServedSnapshot served = retrievalServed(sys, acronym, ConstraintReleases.of(c));
            SnapshotStore st = served.store();
            var concept = st.get(decodeIri(c.getUri()));
            if (concept.isPresent() && (includeInactive || !concept.get().obsolete())) {
              SearchResult sr = ObjectConverter.toSearchResult(toClass(st, concept.get(), acronym, null));
              sr.setSourceSystem(sys);
              served.attribute(sr);
              classes.add(sr);
            }
          }
        }
        return pageOf(classes, page, pageSize);
      }
      ServedSnapshot served;
      SnapshotStore st;
      String sys;
      String acronym;
      List<SnapshotStore.Concept> rows;
      if (!listOf(part.getOntologies()).isEmpty()) {
        var c = part.getOntologies().get(0); acronym = c.getAcronym();
        sys = SourceKey.normalizeSystem(c.getSourceSystem());
        served = retrievalServed(sys, acronym, ConstraintReleases.of(c));
        st = served.store();
        rows = included(st.allConceptsDetailed(includeInactive), c.getExclusions());
      } else if (!listOf(part.getBranches()).isEmpty()) {
        var c = part.getBranches().get(0); acronym = c.getAcronym();
        sys = SourceKey.normalizeSystem(c.getSourceSystem());
        served = retrievalServed(sys, acronym, ConstraintReleases.of(c));
        st = served.store();
        String root = decodeIri(c.getUri());
        requireRoot(st, acronym, root);
        requireSupportedBranch(served, c);
        rows = st.branchMembers(root, ConstraintSemantics.maxDepth(c), ConstraintSemantics.operator(c), includeInactive);
      } else {
        var c = part.getValueSets().get(0); acronym = vsCollectionAcronym(c.getVsCollection());
        sys = SourceKey.normalizeSystem(c.getSourceSystem());
        served = retrievalServed(sys, acronym, ConstraintReleases.of(c));
        st = served.store();
        requireRoot(st, acronym, decodeIri(c.getUri()));
        rows = included(st.childrenDetailed(decodeIri(c.getUri())), c.getExclusions());
        if (!includeInactive) {
          rows = rows.stream().filter(term -> !term.obsolete()).toList();
        }
      }
      return attributed(pagedSearchResults(rows, sys, acronym, page, pageSize, st, null, ""), served);
    } catch (SQLException e) { throw new IOException(e); }
  }

  @Override
  public OntologyClass findProvisionalClass(String id, String apiKey) {
    throw unsupported("findProvisionalClass");
  }

  @Override
  public PagedResults<OntologyClass> findAllProvisionalClasses(@Nullable String ontology, int page, int pageSize, String apiKey) {
    throw unsupported("findAllProvisionalClasses");
  }

  @Override
  public Relation findProvisionalRelation(String id, String apiKey) {
    throw unsupported("findProvisionalRelation");
  }

  @Override
  public ValueSet findProvisionalValueSet(String id, String apiKey) {
    throw unsupported("findProvisionalValueSet");
  }

  @Override
  public ValueSet findRegularValueSet(String id, String vsCollection, String apiKey) {
    throw unsupported("findRegularValueSet");
  }

  @Override
  public ValueSet findValueSet(String id, String vsCollection, String apiKey) {
    throw unsupported("findValueSet");
  }

  @Override
  public ValueSet findValueSetByValue(String id, String vsCollection, String apiKey) {
    throw unsupported("findValueSetByValue");
  }

  @Override
  public PagedResults<ValueSet> findValueSetsByVsCollection(String vsCollection, int page, int pageSize, String apiKey) {
    throw unsupported("findValueSetsByVsCollection");
  }

  @Override
  public List<ValueSet> findAllValueSets(String apiKey) {
    throw unsupported("findAllValueSets");
  }

  @Override
  public PagedResults<Value> findValuesByValueSet(String vsId, String vsCollection, int page, int pageSize,
                                                  String apiKey) {
    throw unsupported("findValuesByValueSet");
  }

  @Override
  public List<ValueSetCollection> findAllVSCollections(boolean includeDetails, String apiKey) {
    throw unsupported("findAllVSCollections");
  }

  @Override
  public Value findProvisionalValue(String id, String apiKey) {
    throw unsupported("findProvisionalValue");
  }

  @Override
  public TreeNode getValueTree(String id, String vsCollection, String apiKey) {
    throw unsupported("getValueTree");
  }

  @Override
  public TreeNode getValueSetTree(String id, String vsCollection, String apiKey) {
    throw unsupported("getValueSetTree");
  }
}
