package org.metadatacenter.terms;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.BranchValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ClassValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.OntologyValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueSetValueConstraint;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.*;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.util.Util;
import org.metadatacenter.terms.util.ValueSetIds;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.jspecify.annotations.Nullable;

/**
 * An {@link ITerminologyService} that dispatches each call to either a local, version-aware
 * backend (e.g. a SQLite-backed store) or a remote backend (BioPortal), one ontology at a time.
 *
 * This is the seam for the incremental migration away from the BioPortal proxy: an ontology is
 * served locally once it has been ingested and {@link LocalAvailability#isLocal(String)} reports
 * it as available. Local backends may be partial — a routed call that the local backend answers
 * with {@link UnsupportedOperationException} falls through to the remote backend, so local coverage
 * can grow one operation at a time without breaking any request.
 *
 * Supported ontology-scoped searches, hierarchy and lookups can be served locally. Unsupported
 * search shapes and provisional reads use the remote backend.
 */
public class RoutingTerminologyService implements ITerminologyService {

  /**
   * Decides whether a given ontology (or {@code (sourceSystem, ontology)} pair) is currently served
   * by the local backend.
   */
  @FunctionalInterface
  public interface LocalAvailability {
    boolean isLocal(String ontology);

    default boolean isLocal(@Nullable String sourceSystem, String ontology) {
      return (sourceSystem == null || sourceSystem.isBlank() || "bioportal".equalsIgnoreCase(sourceSystem))
          && isLocal(ontology);
    }
  }

  @FunctionalInterface
  private interface Call<T> {
    T apply(ITerminologyService service) throws IOException;
  }

  /** A composed search or retrieval, already bound to the backend that answers it. */
  @FunctionalInterface
  private interface ComposedCall {
    PagedResults<SearchResult> run() throws IOException;
  }

  /** A call whose answer may be null, such as a lookup of a term the backend does not hold. */
  @FunctionalInterface
  private interface NullableCall<T> {
    @Nullable T apply(ITerminologyService service) throws IOException;
  }

  private final ITerminologyService remote;
  private final @Nullable ITerminologyService local;
  private final LocalAvailability availability;
  private final LocalAvailability browseAvailability;
  private final boolean localOnly;

  @Override
  public String bioPortalBase() {
    return remote.bioPortalBase();
  }

  @Override
  public TermVerification verifyTerm(String iri, ValueConstraints constraints, String apiKey) {
    SqliteTerminologyService.SnapshotProvider provider = local instanceof SqliteTerminologyService sqlite
        ? sqlite.snapshotProvider() : null;
    return new TermMembershipVerifier(provider, localOnly ? null : remote,
        (system, ontology) -> availability.isLocal(system, ontology)).verify(iri, constraints, apiKey);
  }

  /**
   * Remote-only: every call is delegated to {@code remote}. Behavior is identical to using the
   * remote backend directly. Use this until a local backend exists.
   */
  public RoutingTerminologyService(ITerminologyService remote) {
    this(remote, null, ontology -> false, ontology -> false, false);
  }

  public RoutingTerminologyService(ITerminologyService remote, @Nullable ITerminologyService local,
                                   LocalAvailability availability) {
    this(remote, local, availability, availability, false);
  }

  public RoutingTerminologyService(ITerminologyService remote, ITerminologyService local,
                                   LocalAvailability availability, boolean localOnly) {
    this(remote, local, availability, availability, localOnly);
  }

  /**
   * Per-endpoint routing. {@code availability} governs the search and point-lookup operations
   * (integrated-search, class/children/descendants) — the paths the equivalence gate proves against
   * BioPortal. {@code browseAvailability} governs the tree-browse entry points (root classes and the
   * class tree): a locally-served ontology is browsed locally only when its roots are also proven
   * equivalent, otherwise those calls go to BioPortal. This lets an ontology whose integrated-search
   * is equivalent but whose local roots still diverge (orphan/import overcount) be cut over for the
   * high-value search path without regressing the picker's tree. Pass the same availability for both
   * to serve everything locally.
   *
   * When {@code localOnly} is true, a call for a locally-served ontology is never allowed to fall
   * back to the remote backend: a local {@link UnsupportedOperationException} propagates instead of
   * being masked by a remote result. This is the strict mode the equivalence harness runs under.
   */
  public RoutingTerminologyService(ITerminologyService remote, @Nullable ITerminologyService local,
                                   LocalAvailability availability, LocalAvailability browseAvailability,
                                   boolean localOnly) {
    this.remote = remote;
    this.local = local;
    this.availability = availability;
    this.browseAvailability = browseAvailability;
    this.localOnly = localOnly;
  }

  /**
   * Serves an ontology-scoped call from the local backend when it is present and reports the
   * ontology as available, falling back to the remote backend if the local backend is absent or
   * does not implement the operation. In {@code localOnly} mode a locally-served ontology does not
   * fall back — an unimplemented operation propagates.
   */
  private <T> T dispatch(@Nullable String ontology, Call<T> call) throws IOException {
    return dispatchWith(availability, ontology, call);
  }

  /** Like {@link #dispatch}, for a call whose answer may be null. */
  private <T> @Nullable T dispatchOrNull(@Nullable String ontology, NullableCall<T> call) throws IOException {
    ITerminologyService local = this.local;
    if (local != null && ontology != null && availability.isLocal(ontology)) {
      if (localOnly) {
        return call.apply(local);
      }
      try {
        return call.apply(local);
      } catch (UnsupportedOperationException notImplementedLocally) {
        // Fall through to remote: local coverage is partial by design.
      }
    }
    return call.apply(remote);
  }

  /** Like {@link #dispatch}, but gated on {@link #browseAvailability} — for the tree-browse entry
   *  points (root classes, class tree) that require roots equivalence, not just search equivalence. */
  private <T> T dispatchBrowse(String ontology, Call<T> call) throws IOException {
    return dispatchWith(browseAvailability, ontology, call);
  }

  private <T> T dispatchWith(LocalAvailability avail, @Nullable String ontology, Call<T> call) throws IOException {
    ITerminologyService local = this.local;
    if (local != null && ontology != null && avail.isLocal(ontology)) {
      if (localOnly) {
        return call.apply(local);
      }
      try {
        return call.apply(local);
      } catch (UnsupportedOperationException notImplementedLocally) {
        // Fall through to remote: local coverage is partial by design.
      }
    }
    return call.apply(remote);
  }

  /* ---------------------------------------------------------------------------------------------
   * Bucket B — search. Routed to local when the search targets a single locally-served ontology
   * (a class search scoped to one ontology, or a branch search); anything the local backend cannot
   * answer (multi-source, non-class scopes, value sets) throws and falls through to remote.
   * ------------------------------------------------------------------------------------------- */

  @Override
  public PagedResults<SearchResult> search(String q, List<String> scope, List<String> sources, boolean suggest,
                                           @Nullable String source, @Nullable String subtreeRootId, int maxDepth, int page, int pageSize,
                                           boolean displayContext, boolean displayLinks, String apiKey,
                                           ValueSetIds valueSetIds) throws IOException {
    String localOntology = singleLocalSearchOntology(sources, source, subtreeRootId);
    if (local != null && localOntology != null) {
      if (localOnly) {
        return local.search(q, scope, sources, suggest, source, subtreeRootId, maxDepth, page, pageSize,
            displayContext, displayLinks, apiKey, valueSetIds);
      }
      try {
        return local.search(q, scope, sources, suggest, source, subtreeRootId, maxDepth, page, pageSize,
            displayContext, displayLinks, apiKey, valueSetIds);
      } catch (UnsupportedOperationException notImplementedLocally) {
        // Fall through to remote.
      }
    }
    PagedResults<SearchResult> answer = remote.search(q, scope, sources, suggest, source, subtreeRootId, maxDepth, page, pageSize, displayContext,
        displayLinks, apiKey, valueSetIds);
    // The legacy Values picker requests classes AND values. Keep BioPortal's answer whenever it
    // has matches (including an empty page beyond the last result), but do not hide locally served
    // classes when its search index has no matches at all, as happens for LC-MEDIA.
    if (local != null && localOntology != null && sources != null && sources.size() == 1
        && (subtreeRootId == null || subtreeRootId.isEmpty()) && classesAndValues(scope)
        && answer != null && Integer.valueOf(0).equals(answer.getTotalCount())
        && answer.getCollection() != null && answer.getCollection().isEmpty()
        && !answer.hasNextPage() && !Boolean.TRUE.equals(answer.getCountCapped())) {
      try {
        return local.search(q, List.of("classes"), sources, suggest, source, subtreeRootId, maxDepth,
            page, pageSize, displayContext, displayLinks, apiKey, valueSetIds);
      } catch (UnsupportedOperationException notImplementedLocally) {
        // Preserve the remote answer if this backend cannot serve the class search either.
      }
    }
    return answer;
  }

  private static @Nullable boolean classesAndValues(List<String> scope) {
    return scope != null && scope.size() == 2
        && scope.stream().anyMatch("classes"::equalsIgnoreCase)
        && scope.stream().anyMatch("values"::equalsIgnoreCase);
  }

  /**
   * The single locally-served ontology a search targets, or {@code null} if it is not a candidate
   * for local routing. A branch search names its ontology in {@code source}; an ontology-scoped
   * search names exactly one acronym in {@code sources}.
   */
  private @Nullable String singleLocalSearchOntology(List<String> sources, @Nullable String source, @Nullable String subtreeRootId) {
    if (subtreeRootId != null && !subtreeRootId.isEmpty()) {
      return source != null && availability.isLocal(source) ? source : null;
    }
    if (sources != null && sources.size() == 1 && availability.isLocal(sources.get(0))) {
      return sources.get(0);
    }
    return null;
  }

  @Override
  public PagedResults<SearchResult> propertySearch(String q, List<String> sources, boolean exactMatch,
                                                   boolean requireDefinitions, int page, int pageSize,
                                                   boolean displayContext, boolean displayLinks, String apiKey)
      throws IOException {
    return remote.propertySearch(q, sources, exactMatch, requireDefinitions, page, pageSize, displayContext,
        displayLinks, apiKey);
  }

  @Override
  public PagedResults<SearchResult> integratedSearch(Optional<String> q, ValueConstraints valueConstraints, int page,
                                                     int pageSize, String apiKey, @Nullable String lang) throws IOException {
    if (valueConstraints != null && valueConstraints.isComposed()) {
      ITerminologyService composed = composedBackend(valueConstraints);
      return composedCall(() -> composed.integratedSearch(q, valueConstraints, page, pageSize, apiKey, lang));
    }
    ITerminologyService local = this.local;
    if (local != null && integratedSearchServedLocally(valueConstraints)) {
      if (localOnly) {
        return localIntegratedSearch(local, q, valueConstraints, page, pageSize, apiKey, lang);
      }
      try {
        return localIntegratedSearch(local, q, valueConstraints, page, pageSize, apiKey, lang);
      } catch (UnsupportedOperationException notImplementedLocally) {
        if (notImplementedLocally instanceof UnsupportedConstraintException) throw notImplementedLocally;
        // The local backend cannot serve this search *shape* (e.g. multi-source or mixed constraints).
        // Routing to the remote adapter is fine for an unpinned request, but never for a pinned one:
        // BioPortal serves latest, which would silently break the freeze. (A pinned *version* miss is a
        // PinnedVersionUnavailableException — not an UnsupportedOperationException — so it is not caught
        // here; it propagates and fails loud.)
        if (hasExplicitVersionPin(valueConstraints)) {
          throw new PinnedVersionUnavailableException(
              "A constraint pins a version, but the local backend cannot serve this search; refusing to "
                  + "serve latest from the remote adapter.");
        }
        // Fall through to remote.
      }
    } else if (hasExplicitVersionPin(valueConstraints)) {
      // The pinned source is not served locally at all; the remote adapter would serve latest, breaking
      // the freeze. Fail loud instead of silently resolving against current content.
      throw new PinnedVersionUnavailableException(
          "A constraint pins a version, but its source is not served locally; refusing to serve latest "
              + "from the remote adapter.");
    }
    // A constraint that names a non-BioPortal source is served from the local store or not at all — it is
    // never proxied to BioPortal. Identity is source-independent, so a locally-served snapshot already
    // answered above; reaching here means it is not served locally. Return no results rather than
    // BioPortal's content for a different source.
    if (hasNonBioPortalSource(valueConstraints)) {
      return emptyResults();
    }
    return proxied(remote.integratedSearch(q, valueConstraints, page, pageSize, apiKey, lang), valueConstraints);
  }

  /**
   * Records on each hit the remote backend answered which source it came from.
   *
   * <p>BioPortal answers for BioPortal sources alone, since a constraint naming another system is never proxied,
   * so a hit's system is BioPortal unless it is an enumerated class whose constraint names another. Its source's
   * canonical IRI is recorded where the local catalog knows the source, whether or not it serves it. No release is
   * recorded: BioPortal serves whatever it currently holds, and nothing in its answer identifies that content.
   */
  private PagedResults<SearchResult> proxied(PagedResults<SearchResult> page, @Nullable ValueConstraints constraints) {
    java.util.Map<String, String> classSystems = new java.util.HashMap<>();
    if (constraints != null && constraints.getClasses() != null) {
      for (ClassValueConstraint c : constraints.getClasses()) {
        if (c.getUri() != null) {
          classSystems.putIfAbsent(c.getUri(), SourceKey.normalizeSystem(c.getSourceSystem()));
        }
      }
    }
    SqliteTerminologyService.SnapshotProvider provider = local instanceof SqliteTerminologyService sqlite
        ? sqlite.snapshotProvider() : null;
    java.util.Map<SourceKey, Optional<String>> iris = new java.util.HashMap<>();
    for (SearchResult hit : page.getCollection()) {
      String system = hit.getSourceSystem();
      if (system == null) {
        String ldId = hit.getLdId();
        system = ldId == null ? SourceKey.DEFAULT_SYSTEM : classSystems.getOrDefault(ldId, SourceKey.DEFAULT_SYSTEM);
        hit.setSourceSystem(system);
      }
      String source = hit.getSource();
      if (provider != null && hit.getSourceIri() == null && source != null && !source.isBlank()) {
        SourceKey key = SourceKey.of(system, Util.getShortIdentifier(source));
        hit.setSourceIri(iris.computeIfAbsent(key, k -> provider.sourceIri(k.sourceSystem(), k.acronym()))
            .orElse(null));
      }
    }
    return page;
  }

  /**
   * The backend that answers a composed rule: the local store, when it serves every source the rule names at any
   * depth.
   *
   * <p>BioPortal has no query for an intersection, an exclusion or a reference, and its adapter reads only grouped
   * entries, which a composed rule leaves empty. Answering from it would return terms the rule excludes, or none
   * at all, without saying so. A composed rule is therefore never routed to it and never falls back to it.
   */
  private ITerminologyService composedBackend(ValueConstraints constraints) {
    ITerminologyService local = this.local;
    if (local == null) {
      throw new UnsupportedConstraintException("A composed value constraint is evaluated only against locally "
          + "served snapshots, and this server serves none.");
    }
    for (var atom : ComposedRule.of(constraints).sources()) {
      String acronym = ComposedRule.acronym(atom);
      if (!availability.isLocal(ComposedRule.sourceSystem(atom), acronym)) {
        String version = ComposedRule.version(atom);
        if (!(ConstraintReleases.of(atom) instanceof org.metadatacenter.terms.store.ReleaseSelector.Latest)) {
          throw new PinnedVersionUnavailableException("Pinned version not served locally: " + acronym + "@" + version);
        }
        throw new UnsupportedConstraintException("The vocabulary " + acronym + " is not served locally. A composed "
            + "value constraint is evaluated only against locally served snapshots, so it cannot be answered.");
      }
    }
    return local;
  }

  /** A call only the local store may answer, whose every refusal reaches the caller: a coverage gap is no fallback. */
  private static PagedResults<SearchResult> composedCall(ComposedCall call) throws IOException {
    try {
      return call.run();
    } catch (UnsupportedConstraintException refused) {
      throw refused;
    } catch (UnsupportedOperationException notServed) {
      throw new UnsupportedConstraintException(String.valueOf(notServed.getMessage()));
    }
  }

  /** Whether any ontology / branch / value-set constraint names a source system other than BioPortal (a
   *  non-null, non-blank {@code sourceSystem} that is not {@code "bioportal"}). Such a constraint must be
   *  served locally or reported unavailable — never proxied to BioPortal. */
  private static boolean hasNonBioPortalSource(ValueConstraints vc) {
    if (vc == null) {
      return false;
    }
    if (vc.getClasses() != null) {
      for (ClassValueConstraint c : vc.getClasses()) {
        if (isNonBioPortalSource(c.getSourceSystem())) return true;
      }
    }
    if (vc.getOntologies() != null) {
      for (OntologyValueConstraint o : vc.getOntologies()) {
        if (isNonBioPortalSource(o.getSourceSystem())) {
          return true;
        }
      }
    }
    if (vc.getBranches() != null) {
      for (BranchValueConstraint b : vc.getBranches()) {
        if (isNonBioPortalSource(b.getSourceSystem())) {
          return true;
        }
      }
    }
    if (vc.getValueSets() != null) {
      for (ValueSetValueConstraint v : vc.getValueSets()) {
        if (isNonBioPortalSource(v.getSourceSystem())) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isNonBioPortalSource(@Nullable String sourceSystem) {
    return sourceSystem != null && !sourceSystem.isBlank() && !"bioportal".equalsIgnoreCase(sourceSystem);
  }

  private static PagedResults<SearchResult> emptyResults() {
    return new PagedResults<>(0, false, java.util.List.of());
  }

  /** Whether any ontology / branch / value-set constraint carries an explicit version pin. */
  private static boolean hasExplicitVersionPin(ValueConstraints vc) {
    if (vc == null) {
      return false;
    }
    if (vc.getClasses() != null) {
      for (ClassValueConstraint c : vc.getClasses()) {
        if (!(ConstraintReleases.of(c) instanceof org.metadatacenter.terms.store.ReleaseSelector.Latest)) return true;
      }
    }
    if (vc.getOntologies() != null) {
      for (OntologyValueConstraint o : vc.getOntologies()) {
        if (!(ConstraintReleases.of(o) instanceof org.metadatacenter.terms.store.ReleaseSelector.Latest)) {
          return true;
        }
      }
    }
    if (vc.getBranches() != null) {
      for (BranchValueConstraint b : vc.getBranches()) {
        if (!(ConstraintReleases.of(b) instanceof org.metadatacenter.terms.store.ReleaseSelector.Latest)) {
          return true;
        }
      }
    }
    if (vc.getValueSets() != null) {
      for (ValueSetValueConstraint v : vc.getValueSets()) {
        if (!(ConstraintReleases.of(v) instanceof org.metadatacenter.terms.store.ReleaseSelector.Latest)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * An integrated search answered by the local store, with the field's 'delete' actions applied.
   *
   * The local store answers a constraint and knows nothing of actions, so a field served from it lost
   * its exclusions without any sign that it had. They are applied here as the BioPortal path applies
   * them: the local results are read into the same window, the terms the actions name are removed
   * from the whole of it, and the page is cut from what is left. A field without a 'delete', one
   * carrying only stored moves included, is paged by the local store directly.
   */
  private PagedResults<SearchResult> localIntegratedSearch(ITerminologyService local, Optional<String> q, ValueConstraints valueConstraints,
                                                           int page, int pageSize, String apiKey, @Nullable String lang)
      throws IOException {
    if (!ResultActions.present(valueConstraints)) {
      return local.integratedSearch(q, valueConstraints, page, pageSize, apiKey, lang);
    }
    IntegratedSearchWindow.Window window = IntegratedSearchWindow.collect(List.of(
        (p, size) -> local.integratedSearch(q, valueConstraints, p, size, apiKey, lang)));
    List<SearchResult> arranged = ResultActions.apply(window.results(), valueConstraints);
    PagedResults<SearchResult> results = Util.generatePaginatedResults(arranged, page, pageSize, Optional.empty());
    if (window.truncated()) {
      results.setCountCapped(true);
    }
    return results;
  }

  /**
   * Whether an integrated search can be served locally: it names at least one source and every
   * source it names — the ontology of each ontology/branch constraint, the collection of each
   * value-set constraint, and the source ontology of each enumerated class — is locally served.
   * This is conservative on purpose: a search touching any non-local source goes wholly to BioPortal.
   */
  private boolean integratedSearchServedLocally(ValueConstraints vc) {
    if (vc == null) {
      return false;
    }
    record SourcePair(@Nullable String sourceSystem, @Nullable String acronym) {}
    List<SourcePair> pairs = new ArrayList<>();
    if (vc.getOntologies() != null) {
      for (OntologyValueConstraint o : vc.getOntologies()) {
        pairs.add(new SourcePair(o.getSourceSystem(), o.getAcronym()));
      }
    }
    if (vc.getBranches() != null) {
      for (BranchValueConstraint b : vc.getBranches()) {
        pairs.add(new SourcePair(b.getSourceSystem(), b.getAcronym()));
      }
    }
    if (vc.getClasses() != null) {
      for (ClassValueConstraint c : vc.getClasses()) {
        pairs.add(new SourcePair(c.getSourceSystem(),
            c.getSource() == null ? null : Util.getShortIdentifier(c.getSource())));
      }
    }
    // A value-set constraint is served locally when its collection is served locally: the collection
    // is a snapshot and the values are the value-set class's children.
    if (vc.getValueSets() != null) {
      for (ValueSetValueConstraint v : vc.getValueSets()) {
        pairs.add(new SourcePair(v.getSourceSystem(), vsCollectionAcronym(v.getVsCollection())));
      }
    }
    if (pairs.isEmpty()) {
      return false;
    }
    for (SourcePair pair : pairs) {
      if (pair.acronym() == null || !availability.isLocal(pair.sourceSystem(), pair.acronym())) {
        return false;
      }
    }
    return true;
  }

  /** The snapshot acronym for a value-set collection: the bare acronym, or the last path segment
   *  when it is given as the full registry URL (e.g. .../ontologies/CEDARVS -> CEDARVS). */
  private static @Nullable String vsCollectionAcronym(String vsCollection) {
    if (vsCollection == null) {
      return null;
    }
    int slash = vsCollection.lastIndexOf('/');
    return slash >= 0 ? vsCollection.substring(slash + 1) : vsCollection;
  }

  @Override
  public PagedResults<SearchResult> integratedRetrieve(ValueConstraints valueConstraints, int page, int pageSize,
                                                       String apiKey) throws IOException {
    if (valueConstraints.isComposed()) {
      ITerminologyService composed = composedBackend(valueConstraints);
      return composedCall(() -> composed.integratedRetrieve(valueConstraints, page, pageSize, apiKey));
    }
    // Splitting the request would discard its delete actions. Reject them consistently with the remote
    // adapter, including on pinned and leaf-only requests. A stored move is harmless for unordered retrieval.
    if (ResultActions.present(valueConstraints))
      throw Util.badRequest("Retrieval does not support result actions.");
    if (!RetrievalSources.pinned(valueConstraints) && !RetrievalSources.restricted(valueConstraints)
        && !ConstraintSemantics.needsLeaves(valueConstraints) && !RetrievalSources.namesAnotherSystem(valueConstraints)) {
      return proxied(remote.integratedRetrieve(valueConstraints, page, pageSize, apiKey), valueConstraints);
    }
    List<org.metadatacenter.terms.util.OffsetPaging.PageSource<SearchResult>> sources = new ArrayList<>();
    for (ValueConstraints part : RetrievalSources.parts(valueConstraints)) {
      if ((RetrievalSources.restricted(part) || ConstraintSemantics.needsLeaves(part))
          && local != null && integratedSearchServedLocally(part)) {
        // Filtering a remote page loses the total and shifts subsequent offsets. Prefer the full snapshot.
        ITerminologyService snapshot = local;
        sources.add((p, size) -> snapshot.integratedRetrieve(part, p, size, apiKey));
      } else if (RetrievalSources.pinned(part)) {
        if (local == null) throw new PinnedVersionUnavailableException("Pinned retrieval requires a local snapshot.");
        // Listed classes share a part, so a pinned one can stand beside an unpinned one from another system.
        for (ClassValueConstraint c : part.getClasses()) {
          ValueConstraints listed = ValueConstraints.part(List.of(), List.of(), List.of(), List.of(c));
          if (!RetrievalSources.pinned(listed) && RetrievalSources.namesAnotherSystem(listed)) servedLocally(listed);
        }
        sources.add((p, size) -> {
          try { return local.integratedRetrieve(part, p, size, apiKey); }
          catch (UnsupportedConstraintException refused) { throw refused; }
          catch (UnsupportedOperationException unavailable) {
            throw new PinnedVersionUnavailableException("The pinned retrieval source cannot be served locally.");
          }
        });
      } else {
        for (ValueConstraints piece : RetrievalSources.bySystem(part)) {
          if (RetrievalSources.namesAnotherSystem(piece)) {
            ITerminologyService snapshot = servedLocally(piece);
            sources.add((p, size) -> composedCall(() -> snapshot.integratedRetrieve(piece, p, size, apiKey)));
          } else {
            sources.add((p, size) -> proxied(remote.integratedRetrieve(piece, p, size, apiKey), piece));
          }
        }
      }
    }
    return RetrievalSources.page(sources, page, pageSize);
  }

  /**
   * The local store, when it serves every source these entries name under the system each names.
   *
   * <p>BioPortal holds only its own sources, and its copy of an acronym is not another system's. An entry naming
   * another system is therefore answered from that system's snapshot or refused.
   */
  private ITerminologyService servedLocally(ValueConstraints entries) {
    ITerminologyService local = this.local;
    if (local == null || !integratedSearchServedLocally(entries)) {
      throw new UnsupportedConstraintException("A value constraint names a source outside BioPortal that is not "
          + "served locally, so it cannot be retrieved.");
    }
    return local;
  }

  /* ---------------------------------------------------------------------------------------------
   * Bucket A — ontologies, classes, properties. Ontology-scoped reads route to local when ready.
   * ------------------------------------------------------------------------------------------- */

  @Override
  public boolean isLocalOnly() {
    return localOnly;
  }

  @Override
  public List<Ontology> findAllOntologies(boolean includeDetails, String apiKey) throws IOException {
    // Only under localOnly (a fully offline deployment) does the server report just the ontologies it
    // versions locally. Otherwise the local store is a partial, incremental cutover and BioPortal is
    // still the source for everything not migrated, so the list must be the full remote registry, plus
    // any locally-served ontology BioPortal happens to omit — reporting only the allowlist would drop
    // every not-yet-migrated ontology from the picker. Local and remote share the same ontology @id
    // (https://data.bioontology.org/ontologies/ACRONYM), so the merge dedups cleanly. The remote entry
    // wins for an ontology present in both: its list metadata (full display name, submission details)
    // is richer than the catalog's, and the picker shows that name — overwriting DOID's
    // "Human Disease Ontology" with the bare acronym would degrade every migrated ontology's label.
    // The class count is the exception. It comes from the local release, whose classes are the ones
    // this server offers as values.
    if (local != null) {
      List<Ontology> served = local.findAllOntologies(includeDetails, apiKey);
      if (localOnly) {
        return served;
      }
      if (!served.isEmpty()) {
        LinkedHashMap<String, Ontology> merged = new LinkedHashMap<>();
        for (Ontology o : remote.findAllOntologies(includeDetails, apiKey)) {
          merged.put(o.getId(), o);
        }
        for (Ontology o : served) {   // add only ontologies BioPortal omits; never clobber its metadata
          Ontology registered = merged.putIfAbsent(o.getId(), o);
          if (registered != null) {
            takeClassCount(registered, o.getDetails());
          }
        }
        return new ArrayList<>(merged.values());
      }
    }
    return remote.findAllOntologies(includeDetails, apiKey);
  }

  private static void takeClassCount(Ontology registered, @Nullable OntologyDetails local) {
    if (local == null || !local.getMetricsAvailable()) {
      return;
    }
    OntologyDetails details = registered.getDetails();
    if (details == null) {
      registered.setDetails(local);
    } else {
      details.recordClassCount(local.getNumberOfClasses());
    }
  }

  @Override
  public Map<String, Integer> findClassCounts(String apiKey) throws IOException {
    // The ontologies served locally already carry their counts in the list.
    return localOnly ? Map.of() : remote.findClassCounts(apiKey);
  }

  @Override
  public List<OntologyVersion> getPinnedVersion(@Nullable String sourceSystem, String ontology, String versionId)
      throws IOException {
    // A retained exact pin does not depend on availability of a latest release. The local
    // provider checks the exact source allowlist and opens the specified snapshot.
    return local == null ? List.of() : local.getPinnedVersion(sourceSystem, ontology, versionId);
  }

  @Override
  public List<OntologyVersion> getVersions(String ontology) throws IOException {
    // Versions are a local-store concept; a locally-served ontology reports its versions, everything
    // else reports none (the remote backend returns an empty list).
    return dispatch(ontology, s -> s.getVersions(ontology));
  }

  @Override
  public List<OntologyVersion> getVersions(@Nullable String sourceSystem, String ontology) throws IOException {
    if (!isNonBioPortalSource(sourceSystem)) {
      return getVersions(ontology);
    }
    ITerminologyService local = this.local;
    if (local != null && availability.isLocal(sourceSystem, ontology)) {
      return local.getVersions(sourceSystem, ontology);
    }
    return List.of();
  }

  @Override
  public boolean servesUnversioned(@Nullable String system, String acronym) {
    ITerminologyService target = local;
    return target != null && availability.isLocal(org.metadatacenter.terms.store.UnversionedSource.SYSTEM, acronym)
        && target.servesUnversioned(system, acronym);
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersion(String ontology) throws IOException {
    // A local-store concept: a locally-served ontology resolves its current triple; everything else
    // returns null (the remote backend has no content-hash triple), signalling "cannot freeze here".
    return dispatchOrNull(ontology, s -> s.resolveCurrentVersion(ontology));
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersion(@Nullable String sourceSystem, String ontology) throws IOException {
    if (!isNonBioPortalSource(sourceSystem)) {
      return resolveCurrentVersion(ontology);
    }
    ITerminologyService local = this.local;
    if (local != null && availability.isLocal(sourceSystem, ontology)) {
      return local.resolveCurrentVersion(sourceSystem, ontology);
    }
    return null;
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersionForClass(String classIri) throws IOException {
    // Only the local store can map a class IRI's namespace to an ontology and resolve its triple; the
    // remote backend has none. The ontology is derived inside, so this cannot go through dispatch(ontology).
    return local != null ? local.resolveCurrentVersionForClass(classIri) : null;
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersionForClass(@Nullable String sourceSystem, String ontology,
                                                               String classIri) throws IOException {
    // Never dispatched to the remote backend: a term BioPortal finds is not evidence about a local release.
    ITerminologyService local = this.local;
    return local != null && availability.isLocal(SourceKey.normalizeSystem(sourceSystem), ontology)
        ? local.resolveCurrentVersionForClass(sourceSystem, ontology, classIri) : null;
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersionForValueSetCollection(String vsCollection) throws IOException {
    // Only the local store has content-hash snapshots of value-set collections; BioPortal has none.
    // The collection is not one of the routed ontologies, so this bypasses dispatch(ontology).
    return local != null ? local.resolveCurrentVersionForValueSetCollection(vsCollection) : null;
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersionForValueSetCollection(@Nullable String sourceSystem,
                                                                            String vsCollection) throws IOException {
    if (!isNonBioPortalSource(sourceSystem)) {
      return resolveCurrentVersionForValueSetCollection(vsCollection);
    }
    return local != null ? local.resolveCurrentVersionForValueSetCollection(sourceSystem, vsCollection) : null;
  }

  @Override
  public @Nullable VersionDiff diffVersions(String ontology, String fromVersion, String toVersion) throws IOException {
    return dispatchOrNull(ontology, s -> s.diffVersions(ontology, fromVersion, toVersion));
  }

  @Override
  public @Nullable VersionDiff diffVersions(@Nullable String sourceSystem, String ontology,
                                            String fromVersion, String toVersion) throws IOException {
    if (!isNonBioPortalSource(sourceSystem)) {
      return diffVersions(ontology, fromVersion, toVersion);
    }
    ITerminologyService local = this.local;
    if (local != null && availability.isLocal(sourceSystem, ontology)) {
      return local.diffVersions(sourceSystem, ontology, fromVersion, toVersion);
    }
    return null;
  }

  @Override
  public Ontology findOntology(String id, boolean includeDetails, String apiKey) throws IOException {
    return dispatch(id, s -> s.findOntology(id, includeDetails, apiKey));
  }

  @Override
  public List<OntologyClass> getRootClasses(String ontologyId, boolean isFlat, String apiKey) throws IOException {
    return dispatchBrowse(ontologyId, s -> s.getRootClasses(ontologyId, isFlat, apiKey));
  }

  @Override
  public List<OntologyProperty> getRootProperties(String ontologyId, String apiKey) throws IOException {
    return dispatchBrowse(ontologyId, s -> s.getRootProperties(ontologyId, apiKey));
  }

  @Override
  public @Nullable OntologyClass findRegularClass(String id, String ontology, String apiKey) throws IOException {
    return dispatchOrNull(ontology, s -> s.findRegularClass(id, ontology, apiKey));
  }

  @Override
  public @Nullable OntologyClass findClass(String id, String ontology, String apiKey, @Nullable String lang) throws IOException {
    return dispatchOrNull(ontology, s -> s.findClass(id, ontology, apiKey, lang));
  }

  @Override
  public PagedResults<OntologyClass> findAllClassesInOntology(String ontology, int page, int pageSize, String apiKey)
      throws IOException {
    return dispatch(ontology, s -> s.findAllClassesInOntology(ontology, page, pageSize, apiKey));
  }

  @Override
  public List<TreeNode> getClassTree(String id, String ontology, boolean isFlat, String apiKey) throws IOException {
    return dispatchBrowse(ontology, s -> s.getClassTree(id, ontology, isFlat, apiKey));
  }

  @Override
  public PagedResults<OntologyClass> getClassChildren(String id, String ontology, int page, int pageSize, String apiKey)
      throws IOException {
    return dispatch(ontology, s -> s.getClassChildren(id, ontology, page, pageSize, apiKey));
  }

  @Override
  public PagedResults<OntologyClass> getClassDescendants(String id, String ontology, int page, int pageSize,
                                                         String apiKey) throws IOException {
    return dispatch(ontology, s -> s.getClassDescendants(id, ontology, page, pageSize, apiKey));
  }

  @Override
  public List<OntologyClass> getClassParents(String id, String ontology, String apiKey) throws IOException {
    return dispatch(ontology, s -> s.getClassParents(id, ontology, apiKey));
  }

  @Override
  public OntologyProperty findProperty(String id, String ontology, String apiKey) throws IOException {
    return dispatch(ontology, s -> s.findProperty(id, ontology, apiKey));
  }

  @Override
  public List<OntologyProperty> findAllPropertiesInOntology(String ontology, String apiKey) throws IOException {
    return dispatch(ontology, s -> s.findAllPropertiesInOntology(ontology, apiKey));
  }

  @Override
  public List<TreeNode> getPropertyTree(String id, String ontology, String apiKey) throws IOException {
    return dispatchBrowse(ontology, s -> s.getPropertyTree(id, ontology, apiKey));
  }

  @Override
  public List<OntologyProperty> getPropertyChildren(String id, String ontology, String apiKey) throws IOException {
    return dispatch(ontology, s -> s.getPropertyChildren(id, ontology, apiKey));
  }

  @Override
  public List<OntologyProperty> getPropertyDescendants(String id, String ontology, String apiKey) throws IOException {
    return dispatch(ontology, s -> s.getPropertyDescendants(id, ontology, apiKey));
  }

  @Override
  public List<OntologyProperty> getPropertyParents(String id, String ontology, String apiKey) throws IOException {
    return dispatch(ontology, s -> s.getPropertyParents(id, ontology, apiKey));
  }

  /* ---------------------------------------------------------------------------------------------
   * Values scoped to an ontology — Bucket A.
   * ------------------------------------------------------------------------------------------- */

  @Override
  public Value findRegularValue(String id, String ontology, String apiKey) throws IOException {
    return dispatch(ontology, s -> s.findRegularValue(id, ontology, apiKey));
  }

  @Override
  public Value findValue(String id, String ontology, String apiKey) throws IOException {
    return dispatch(ontology, s -> s.findValue(id, ontology, apiKey));
  }

  @Override
  public PagedResults<Value> findAllValuesInValueSetByValue(String id, String ontology, int page, int pageSize,
                                                            String apiKey) throws IOException {
    return dispatch(ontology, s -> s.findAllValuesInValueSetByValue(id, ontology, page, pageSize, apiKey));
  }

  /* ---------------------------------------------------------------------------------------------
   * Value sets and value-set collections. Keyed by value-set collection, not ontology; local
   * routing for these is a later decision, so they are served remotely for now.
   * ------------------------------------------------------------------------------------------- */

  @Override
  public ValueSet findRegularValueSet(String id, String vsCollection, String apiKey) throws IOException {
    return remote.findRegularValueSet(id, vsCollection, apiKey);
  }

  @Override
  public ValueSet findValueSet(String id, String vsCollection, String apiKey) throws IOException {
    return remote.findValueSet(id, vsCollection, apiKey);
  }

  @Override
  public ValueSet findValueSetByValue(String id, String vsCollection, String apiKey) throws IOException {
    return remote.findValueSetByValue(id, vsCollection, apiKey);
  }

  @Override
  public PagedResults<ValueSet> findValueSetsByVsCollection(String vsCollection, int page, int pageSize, String apiKey)
      throws IOException {
    return remote.findValueSetsByVsCollection(vsCollection, page, pageSize, apiKey);
  }

  @Override
  public List<ValueSet> findAllValueSets(String apiKey) throws IOException {
    return remote.findAllValueSets(apiKey);
  }

  @Override
  public PagedResults<Value> findValuesByValueSet(String vsId, String vsCollection, int page, int pageSize,
                                                  String apiKey) throws IOException {
    return remote.findValuesByValueSet(vsId, vsCollection, page, pageSize, apiKey);
  }

  @Override
  public List<ValueSetCollection> findAllVSCollections(boolean includeDetails, String apiKey) throws IOException {
    return remote.findAllVSCollections(includeDetails, apiKey);
  }

  @Override
  public TreeNode getValueTree(String id, String vsCollection, String apiKey) throws IOException {
    return remote.getValueTree(id, vsCollection, apiKey);
  }

  @Override
  public TreeNode getValueSetTree(String id, String vsCollection, String apiKey) throws IOException {
    return remote.getValueSetTree(id, vsCollection, apiKey);
  }

  /* ---------------------------------------------------------------------------------------------
   * Bucket C — provisional reads. The local store does not hold BioPortal provisional terms, so
   * these are always served remotely.
   * ------------------------------------------------------------------------------------------- */

  @Override
  public OntologyClass findProvisionalClass(String id, String apiKey) throws IOException {
    return remote.findProvisionalClass(id, apiKey);
  }

  @Override
  public PagedResults<OntologyClass> findAllProvisionalClasses(@Nullable String ontology, int page, int pageSize, String apiKey)
      throws IOException {
    return remote.findAllProvisionalClasses(ontology, page, pageSize, apiKey);
  }

  @Override
  public Relation findProvisionalRelation(String id, String apiKey) throws IOException {
    return remote.findProvisionalRelation(id, apiKey);
  }

  @Override
  public ValueSet findProvisionalValueSet(String id, String apiKey) throws IOException {
    return remote.findProvisionalValueSet(id, apiKey);
  }

  @Override
  public Value findProvisionalValue(String id, String apiKey) throws IOException {
    return remote.findProvisionalValue(id, apiKey);
  }

}
