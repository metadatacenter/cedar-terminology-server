package org.metadatacenter.terms;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.*;
import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.terms.util.IntegratedSearchUtil.SourceType;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.terms.bioportal.BioPortalService;
import org.metadatacenter.terms.bioportal.IBioPortalService;
import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.*;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.*;
import org.metadatacenter.terms.store.BranchOperator;
import org.metadatacenter.terms.util.IntegratedSearchUtil;
import org.metadatacenter.terms.util.ObjectConverter;
import org.metadatacenter.terms.util.Util;
import org.metadatacenter.terms.util.ValueSetIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.metadatacenter.cedar.terminology.util.Constants.*;
import org.jspecify.annotations.Nullable;

public class TerminologyService implements ITerminologyService {

  private static final Logger log = LoggerFactory.getLogger(TerminologyService.class);

  /** What BioPortal answers a read of an ontology the key cannot see. */
  private static final int FORBIDDEN = 403;
  /** What BioPortal answers a search that names only ontologies the key cannot see. */
  private static final int UNPROCESSABLE = 422;

  /** The identifier of an ontology's metrics, which holds its acronym. */
  private static final Pattern METRICS_ID = Pattern.compile("/ontologies/([^/]+)/submissions/[^/]+/metrics$");

  private final IBioPortalService bpService;
  private final String bpApiBase;

  @Override
  public String bioPortalBase() {
    return bpApiBase;
  }

  public TerminologyService(String bpApiBasePath, int connectTimeout, int socketTimeout) {
    this.bpApiBase = bpApiBasePath;
    this.bpService = new BioPortalService(bpApiBasePath, connectTimeout, socketTimeout);
  }

  /** A service answering from the given BioPortal, so a test can supply one it scripts. */
  TerminologyService(IBioPortalService bpService) {
    this.bpApiBase = DEFAULT_BP_API_BASE;
    this.bpService = bpService;
  }

  /**
   * Search
   */

  public PagedResults<SearchResult> search(String q, List<String> scope, List<String> sources, boolean suggest,
                                           @Nullable String source, @Nullable String subtreeRootId, int maxDepth, int page, int pageSize,
                                           boolean displayContext, boolean displayLinks, String apiKey,
                                           ValueSetIds valueSetIds) throws IOException {
    BpPagedResults<BpClass> results = bpService.search(q, scope, sources, suggest, source, subtreeRootId, maxDepth,
        page, pageSize, displayContext, displayLinks, apiKey);

    return ObjectConverter.toPagedSearchResults(results, valueSetIds, q);
  }

  public PagedResults<SearchResult> propertySearch(String q, List<String> sources, boolean exactMatch, boolean
      requireDefinitions, int page, int pageSize, boolean displayContext, boolean displayLinks, String apiKey) throws
      IOException {

    BpPagedResults<BpProperty> results =
        bpService.propertySearch(q, sources, exactMatch, requireDefinitions, page, pageSize, displayContext,
            displayLinks, apiKey);

    return ObjectConverter.toPagedSearchResults(results);
  }

  private PagedResults<SearchResult> searchValuesByValueSet(String q, String vsId, String vsCollection, int page,
                                                            int pageSize, String apiKey) throws IOException {

    // Check that vsCollection is a valid Value Set Collection
    if (Util.validVsCollection(vsCollection, false, bpApiBase)) {
      PagedResults<SearchResult> results = null;
      // Find the value set and check if it is regular or provisional
      ValueSet vs = findValueSet(vsId, vsCollection, apiKey);

      if (!vs.isProvisional()) { // Regular value set
        // In this case, the value set is just an ontology branch. The value set corresponds to the root of the branch
        // and the values are all the branch subclasses. Therefore, we can use the branch search endpoint to find all
        // the values.
        results = search(q, List.of(BP_SEARCH_SCOPE_VALUES), new ArrayList<>(), true, vsCollection,
            vsId, 0, page, pageSize, false, true, apiKey, ValueSetIds.NONE);
      } else { // Provisional value set
        List<SearchResult> values = new ArrayList<>();
        // Get all provisional classes in the vsCollection
        List<OntologyClass> classes = findAllProvisionalClasses(vsCollection, apiKey);
        // Keep those provisional classes that are subclass of the given vs and that match the search query
        for (OntologyClass c : classes) {
          if (c.getSubclassOf() != null) {
            String encSubclassOf = Util.encodeIfNeeded(c.getSubclassOf());
            String encVsId = Util.encodeIfNeeded(vsId);
            if (encSubclassOf.compareTo(encVsId) == 0) {
              String label = c.getPrefLabel();
              if (label != null && label.toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT))) {
                values.add(ObjectConverter.toSearchResult(c));
              }
            }
          }
        }
        values = Util.sortByClosestMatch(q, values);
        // Generate paginated results
        results = Util.generatePaginatedResults(values, page, pageSize, Optional.empty());
      }
      return results;
    } else {
      // Bad request
      throw new HTTPException(CedarResponseStatus.BAD_REQUEST.getStatusCode());
    }
  }

  /**
   * CEDAR Integrated Search
   */
  // lang is honored only on the local path; BioPortal returns labels in its own default language.
  public PagedResults<SearchResult> integratedSearch(Optional<String> q, ValueConstraints valueConstraints,
                                                     int page, int pageSize, String apiKey, @Nullable String lang) throws IOException {
    refuseComposed(valueConstraints);
    requireAnswerableBranches(valueConstraints);
    boolean includeInactive = valueConstraints.isIncludeInactive();
    boolean multipleSources = IntegratedSearchUtil.hasMultipleSources(valueConstraints);
    // Only a 'delete' changes the results. A stored 'move' is accepted and ignored.
    boolean hasActions = ResultActions.present(valueConstraints);
    boolean classesOnly = valueConstraints.getOntologies().isEmpty() && valueConstraints.getBranches().isEmpty()
        && valueConstraints.getValueSets().isEmpty();

    // A single source searched by name, or a list of enumerated classes, keeps the order its source
    // gives it, so the source's own paging is exact.
    if (!multipleSources && !hasActions && !RetrievalSources.restricted(valueConstraints) && (q.isPresent() || classesOnly)) {
      return admittedPage(integratedSearchSingleSource(q, valueConstraints, page, pageSize, apiKey), includeInactive);
    }

    // Everything else is reordered: several sources are sorted together, a source listed without a
    // query is sorted alphabetically, and 'delete' actions remove terms. A page is cut from the
    // whole reordered window, never from one upstream page. An inactive term the field does not admit
    // leaves the window before it is paged, so every page is full.
    IntegratedSearchWindow.Window window = IntegratedSearchWindow.collect(windowSources(q, valueConstraints, apiKey));
    List<SearchResult> ordered = new ArrayList<>(ConstraintSemantics.admitted(
        onceEach(window.results(), branchRoots(valueConstraints)), includeInactive));
    if (q.isEmpty()) {
      ordered = Util.sortByPrefLabel(ordered);
    } else if (multipleSources) {
      ordered = Util.sortByClosestMatch(q.get(), ordered);
    }
    if (hasActions) {
      ordered = ResultActions.apply(ordered, valueConstraints);
    }
    PagedResults<SearchResult> results = Util.generatePaginatedResults(ordered, page, pageSize, Optional.empty());
    if (window.truncated()) {
      results.setCountCapped(true);
    }
    return results;
  }

  /**
   * Refuses a composed rule. BioPortal has no query for an intersection, an exclusion or a reference, and this
   * adapter reads only grouped entries, which a composed rule leaves empty, so any answer would be wrong.
   */
  private static void refuseComposed(ValueConstraints valueConstraints) {
    if (valueConstraints.isComposed()) {
      throw new UnsupportedConstraintException("BioPortal cannot evaluate a composed value constraint: it has no "
          + "query for an intersection, an exclusion or a reference. A composed constraint is answered only from "
          + "locally served snapshots.");
    }
  }

  /**
   * Every source a constraint draws on, each read a page at a time for the window. Several
   * ontologies searched by name are one source, since BioPortal searches them in one request.
   */
  private List<IntegratedSearchWindow.Source> windowSources(Optional<String> q, ValueConstraints valueConstraints,
                                                           String apiKey) {
    List<IntegratedSearchWindow.Source> sources = new ArrayList<>();
    if (!valueConstraints.getClasses().isEmpty()) {
      sources.add((page, size) -> integratedSearchEnumeratedClasses(q, valueConstraints.getClasses(), page, size));
    }
    if (!valueConstraints.getOntologies().isEmpty()) {
      var ontologies = valueConstraints.getOntologies();
      if (q.isPresent() && ontologies.stream().allMatch(c -> c.getExclusions().isEmpty())) {
        sources.add((page, size) -> integratedSearchOntologies(q, ontologies, page, size, apiKey));
      } else {
        for (OntologyValueConstraint ontology : ontologies) {
          sources.add(IntegratedSearchWindow.excluding(ontology.getExclusions(), (page, size) ->
              q.isPresent() ? integratedSearchOntologies(q, List.of(ontology), page, size, apiKey)
                  : integratedRetrieveOntologies(ontology, page, size, apiKey)));
        }
      }
    }
    for (BranchValueConstraint branch : valueConstraints.getBranches()) {
      if (ConstraintSemantics.operator(branch) == BranchOperator.IS_A) {
        sources.add(branchRoot(branch, q, apiKey)::page);
      }
      // A subtree search can answer with its root. The root is a member only under is-a, and then
      // the source above supplies it.
      Set<String> root = Set.of(branch.getUri());
      if (q.isPresent()) {
        sources.add(IntegratedSearchWindow.excluding(root,
            (page, size) -> integratedSearchBranches(q, branch, page, size, apiKey)));
      } else {
        sources.add(IntegratedSearchWindow.excluding(root, (page, size) -> ObjectConverter.classResultsToSearchResults(
            getClassDescendants(branch.getUri(), branch.getAcronym(), page, size, apiKey))));
      }
    }
    for (ValueSetValueConstraint valueSet : valueConstraints.getValueSets()) {
      sources.add(IntegratedSearchWindow.excluding(valueSet.getExclusions(), (page, size) ->
          q.isPresent() ? searchValuesByValueSet(q.get(), valueSet.getUri(), valueSet.getVsCollection(), page, size, apiKey)
              : integratedRetrieveValueSets(valueSet, page, size, apiKey)));
    }
    return sources;
  }

  /**
   * CEDAR Integrated Retrieve
   *
   * Get unsorted results from for a value constraint that may include multiple sources.
   */
  public PagedResults<SearchResult> integratedRetrieve(ValueConstraints valueConstraints,
    int page, int pageSize, String apiKey) throws IOException
  {
    refuseComposed(valueConstraints);
    // Retrieval applies no action. A stored 'move' changes nothing and is accepted; a 'delete' would.
    if (ResultActions.present(valueConstraints))
      throw new HTTPException(CedarResponseStatus.BAD_REQUEST.getStatusCode());
    requireAnswerableBranches(valueConstraints);
    boolean includeInactive = valueConstraints.isIncludeInactive();
    if (!RetrievalSources.restricted(valueConstraints) && branchRoots(valueConstraints).isEmpty())
      return admittedPage(integratedRetrieveMultipleSources(valueConstraints, page, pageSize, apiKey), includeInactive);

    // An is-a branch is its root followed by BioPortal's descendants, the root read once on its own.
    List<org.metadatacenter.terms.util.OffsetPaging.PageSource<SearchResult>> sources = new ArrayList<>();
    for (var part : RetrievalSources.parts(valueConstraints)) {
      if (!RetrievalSources.restricted(part)) {
        Set<String> roots = branchRoots(part);
        for (BranchValueConstraint branch : part.getBranches()) {
          if (roots.contains(branch.getUri())) {
            sources.add(branchRoot(branch, Optional.empty(), apiKey)::page);
          }
        }
        sources.add((p, size) -> withoutTerms(integratedRetrieveMultipleSources(part, p, size, apiKey), roots));
        continue;
      }
      var filtered = IntegratedSearchWindow.collect(windowSources(Optional.empty(), part, apiKey));
      // Retrieval promises an exact total. Never report a truncated remote search as a full population.
      if (filtered.truncated())
        throw Util.badRequest("This source needs a local snapshot for retrieval with exclusions.");
      sources.add((p, size) -> Util.generatePaginatedResults(filtered.results(), p, size, Optional.empty()));
    }
    return admittedPage(RetrievalSources.page(sources, page, pageSize), includeInactive);
  }

  /**
   * Refuses a field naming a {@code descendant-leaf} branch.
   *
   * BioPortal answers a branch with every descendant and has no query for its leaves. Offering every
   * descendant would offer terms the field's own membership check refuses.
   */
  private static void requireAnswerableBranches(ValueConstraints constraints) {
    for (BranchValueConstraint branch : constraints.getBranches()) {
      if (ConstraintSemantics.operator(branch) == BranchOperator.DESCENDANT_LEAF) {
        throw ConstraintSemantics.leavesUnsupported(branch);
      }
    }
  }

  /** The base terms of the field's is-a branches, which BioPortal's descendant queries leave out. */
  private static Set<String> branchRoots(ValueConstraints constraints) {
    Set<String> roots = new LinkedHashSet<>();
    for (BranchValueConstraint branch : constraints.getBranches()) {
      if (ConstraintSemantics.operator(branch) == BranchOperator.IS_A) {
        roots.add(branch.getUri());
      }
    }
    return roots;
  }

  /** A branch's base term as a source of one result, or none; read from BioPortal once. */
  private IntegratedSearchWindow.Source branchRoot(BranchValueConstraint branch, Optional<String> q, String apiKey) {
    List<SearchResult> memo = new ArrayList<>();
    boolean[] read = {false};
    return (page, size) -> {
      if (!read[0]) {
        SearchResult root = rootResult(branch, apiKey);
        if (root != null && (q.isEmpty() || !Util.filterByQuery(q.get(), List.of(root)).isEmpty())) {
          memo.add(root);
        }
        read[0] = true;
      }
      List<SearchResult> slice = page == 1 ? List.copyOf(memo) : List.of();
      return new PagedResults<>(memo.size(), false, new ArrayList<>(slice));
    };
  }

  /** The base term of a branch, or null when BioPortal says it has no such class. */
  private @Nullable SearchResult rootResult(BranchValueConstraint branch, String apiKey) throws IOException {
    try {
      OntologyClass root = findClass(branch.getUri(), branch.getAcronym(), apiKey);
      return root == null ? null : ObjectConverter.toSearchResult(root);
    } catch (HTTPException e) {
      if (definitiveNotFound(e)) {
        return null;
      }
      throw e;
    }
  }

  /** Whether a lookup failed only because BioPortal does not have the class, with no fault behind it. */
  private static boolean definitiveNotFound(HTTPException failure) {
    if (failure.getStatusCode() != 404) {
      return false;
    }
    for (Throwable earlier : failure.getSuppressed()) {
      if (!(earlier instanceof HTTPException http) || http.getStatusCode() != 404) {
        return false;
      }
    }
    return true;
  }

  /** The results with the first occurrence of each of {@code terms} kept and every later one left out. */
  private static List<SearchResult> onceEach(List<SearchResult> results, Set<String> terms) {
    if (terms.isEmpty()) {
      return results;
    }
    Set<String> seen = new HashSet<>();
    List<SearchResult> out = new ArrayList<>();
    for (SearchResult result : results) {
      String iri = result.getLdId();
      if (iri == null || !terms.contains(iri) || seen.add(iri)) {
        out.add(result);
      }
    }
    return out;
  }

  /** The page without {@code terms}, which another source already answers. Its count is BioPortal's. */
  private static PagedResults<SearchResult> withoutTerms(PagedResults<SearchResult> page, Set<String> terms) {
    if (terms.isEmpty()) {
      return page;
    }
    page.setCollection(new ArrayList<>(page.getCollection().stream()
        .filter(r -> r.getLdId() == null || !terms.contains(r.getLdId())).toList()));
    return page;
  }

  /**
   * The page with the inactive terms a field does not admit left out.
   *
   * The page keeps the positions and the count BioPortal gave it, so paging stays stable and the count
   * is at most what was left out too many. BioPortal's search leaves obsolete classes out unless asked
   * for them, and its class listings report no obsolete flag, so this removes a term only where
   * BioPortal marked one.
   */
  private static PagedResults<SearchResult> admittedPage(PagedResults<SearchResult> page, boolean includeInactive) {
    if (!includeInactive) {
      page.setCollection(new ArrayList<>(ConstraintSemantics.admitted(page.getCollection(), false)));
    }
    return page;
  }

  private PagedResults<SearchResult> integratedSearchSingleSource(Optional<String> q, ValueConstraints valueConstraints,
                                                                  int page, int pageSize, String apiKey) throws IOException {

    // Reached only for a source searched by name, or for enumerated classes, whose order is the
    // source's own; everything reordered goes through the window.
    PagedResults<SearchResult> results = null;
    /* Class constraints */
    if (valueConstraints.getClasses().size() > 0) {
      results = integratedSearchEnumeratedClasses(q, valueConstraints.getClasses(), page, pageSize);
    }
    /* Ontology constraints */
    if (valueConstraints.getOntologies().size() > 0) {
      results = integratedSearchOntologies(q, valueConstraints.getOntologies(), page, pageSize, apiKey);
    }
    /* Branch constraints */
    if (valueConstraints.getBranches().size() > 0) {
      BranchValueConstraint branch = valueConstraints.getBranches().get(0);
      Set<String> root = Set.of(branch.getUri());
      if (ConstraintSemantics.operator(branch) == BranchOperator.IS_A) {
        // The base term, when its label matches, ahead of BioPortal's descendants in BioPortal's own
        // order. Each is paged on its own count, so paging stays exact.
        List<org.metadatacenter.terms.util.OffsetPaging.PageSource<SearchResult>> parts = List.of(
            branchRoot(branch, q, apiKey)::page,
            (p, size) -> withoutTerms(integratedSearchBranches(q, branch, p, size, apiKey), root));
        results = RetrievalSources.page(parts, page, pageSize);
      } else {
        // A subtree search can answer with its root, which descendant-of leaves out.
        results = withoutTerms(integratedSearchBranches(q, branch, page, pageSize, apiKey), root);
      }
    }
    /* Value set constraints */
    if (valueConstraints.getValueSets().size() > 0) {
      results = integratedSearchValueSets(q, valueConstraints.getValueSets().get(0), page, pageSize, apiKey);
    }
    // Constraints that name no source admit no term.
    return results == null ? new PagedResults<>(0, false, new ArrayList<>()) : results;
  }

  // The order of the following array determines the order in which the sources will be queried
  private SourceType[] sourceTypes = { SourceType.CLASSES, SourceType.ONTOLOGIES, SourceType.BRANCHES,
    SourceType.VALUE_SETS };

  /**
   * Retrieves unsorted results across all constrained sources, paginated across source boundaries.
   * <p>
   * Requested start/end indexes: the range of results requested.
   * Effective start/end indexes: the range covered by each source.
   */
  private PagedResults<SearchResult> integratedRetrieveMultipleSources(ValueConstraints valueConstraints,
                                                                               int page, int pageSize, String
                                                                               apiKey) throws IOException
  {
    List<SearchResult> allResults = new ArrayList<>();
    int requestedStartIndex = (page - 1) * pageSize;
    int currentIndex = 0;
    int numberOfRemainingResultsInPage = pageSize;
    int totalNumberOfResults = 0;

    for (SourceType sourceType : sourceTypes) {
      int numberOfSourcesOfType = IntegratedSearchUtil.getNumberOfSources(sourceType, valueConstraints);

      for (int currentSourceTypeIndex = 0; currentSourceTypeIndex < numberOfSourcesOfType; currentSourceTypeIndex++) {
        int numberOfResultsInSource = 0;
        List<SearchResult> depthLimited = null;
        if (sourceType.equals(SourceType.CLASSES)) {
          numberOfResultsInSource = valueConstraints.getClasses().size();
          totalNumberOfResults += numberOfResultsInSource;
        } else if (sourceType.equals(SourceType.ONTOLOGIES)) {
          numberOfResultsInSource = integratedSearchOntologiesEmptyQuery(
            valueConstraints.getOntologies().get(currentSourceTypeIndex), 1, apiKey).requireTotalCount();
          totalNumberOfResults += numberOfResultsInSource;
        } else if (sourceType.equals(SourceType.BRANCHES)) {
          BranchValueConstraint branch = valueConstraints.getBranches().get(currentSourceTypeIndex);
          Integer maxDepth = branch.getMaxDepth();
          if (maxDepth != null && maxDepth > 0) {
            depthLimited = depthLimitedBranch(branch, maxDepth, apiKey);
            numberOfResultsInSource = depthLimited.size();
          } else {
            numberOfResultsInSource = integratedSearchBranches(Optional.empty(), branch, 1, 1, apiKey).requireTotalCount();
          }
          totalNumberOfResults += numberOfResultsInSource;
        } else if (sourceType.equals(SourceType.VALUE_SETS)) {
          numberOfResultsInSource = integratedSearchValueSets(Optional.empty(),
            valueConstraints.getValueSets().get(currentSourceTypeIndex), 1, 1, apiKey).requireTotalCount();
          totalNumberOfResults += numberOfResultsInSource;
        }

        int effectiveStartIndexForSource = currentIndex;
        int effectiveEndIndexForSource = currentIndex + numberOfResultsInSource - 1;

        if (numberOfRemainingResultsInPage > 0 && requestedStartIndex <= effectiveEndIndexForSource) {
          int sourceOffset = Math.max(0, requestedStartIndex - effectiveStartIndexForSource);
          int effectivePageForSource = sourceOffset / pageSize + 1;
          int skipInSourcePage = sourceOffset % pageSize;
          boolean finishedWithSource = false;
          int expectedMaximumNumberOfResultsForSource = Math.min(numberOfResultsInSource - sourceOffset,
              numberOfRemainingResultsInPage);
          int numberOfResultsForSourceSoFar = 0;

          while (!finishedWithSource) {
            PagedResults<SearchResult> pageOfResultsForSource = null;
            if (sourceType.equals(SourceType.CLASSES))
              pageOfResultsForSource = integratedRetrieveEnumeratedClasses(valueConstraints.getClasses(),
                effectivePageForSource, pageSize);
            else if (sourceType.equals(SourceType.ONTOLOGIES))
              pageOfResultsForSource = integratedRetrieveOntologies(
                valueConstraints.getOntologies().get(currentSourceTypeIndex), effectivePageForSource, pageSize, apiKey);
            else if (sourceType.equals(SourceType.BRANCHES))
              pageOfResultsForSource = depthLimited == null ? integratedRetrieveBranches(
                valueConstraints.getBranches().get(currentSourceTypeIndex), effectivePageForSource, pageSize, apiKey)
                  : Util.generatePaginatedResults(depthLimited, effectivePageForSource, pageSize, Optional.empty());
            else if (sourceType.equals(SourceType.VALUE_SETS))
              pageOfResultsForSource = integratedRetrieveValueSets(
                valueConstraints.getValueSets().get(currentSourceTypeIndex), effectivePageForSource, pageSize, apiKey);
            else
              throw new IllegalStateException("Unknown source type " + sourceType);

            int numberOfResultsInPageForSource = pageOfResultsForSource.getCollection().size();
            int from = Math.min(skipInSourcePage, numberOfResultsInPageForSource);
            int numberOfRelevantResultsInPageForSource = Math.min(
                expectedMaximumNumberOfResultsForSource - numberOfResultsForSourceSoFar,
                numberOfResultsInPageForSource - from);
            List<SearchResult> resultsForSourceInPage = pageOfResultsForSource.getCollection()
              .subList(from, from + numberOfRelevantResultsInPageForSource);
            skipInSourcePage = 0;

            numberOfResultsForSourceSoFar += numberOfRelevantResultsInPageForSource;
            numberOfRemainingResultsInPage -= numberOfRelevantResultsInPageForSource;

            allResults.addAll(resultsForSourceInPage);

            if (numberOfResultsForSourceSoFar == expectedMaximumNumberOfResultsForSource || !pageOfResultsForSource.hasNextPage())
              finishedWithSource = true;
            else
              effectivePageForSource++;
          }
        }
        currentIndex += numberOfResultsInSource;
      }
    }
    boolean hasNextPage = page * pageSize < totalNumberOfResults;

    return new PagedResults<>(totalNumberOfResults, hasNextPage, allResults);
  }

  private PagedResults<SearchResult> integratedSearchEnumeratedClasses(Optional<String> q,
                                                                       List<ClassValueConstraint> classValueConstraints,
                                                                       int page, int pageSize) {
    PagedResults<SearchResult> results;
    // Convert enumerated classes to search results
    List<SearchResult> searchResults = new ArrayList<>();

    for (ClassValueConstraint cvc : classValueConstraints) {
      searchResults.add(ObjectConverter.toSearchResult(cvc, bpApiBase));
    }

    if (q.isPresent()) { // Find classes by name

      // Filter by query and sort by closest match
      searchResults = Util.filterByQuery(q.get(), searchResults);
      List<SearchResult> selectedResults = Util.sortByClosestMatch(q.get(), searchResults);
      results = Util.generatePaginatedResults(selectedResults, page, pageSize, Optional.empty());

    } else { // Retrieve all classes

      searchResults = Util.sortByPrefLabel(searchResults);
      results = Util.generatePaginatedResults(searchResults, page, pageSize, Optional.empty());

    }
    return results;
  }

  // Find classes by name in a given list of ontologies
  private PagedResults<SearchResult> integratedSearchOntologies(Optional<String> q,
                                                                List<OntologyValueConstraint> ontologyValueConstraints,
                                                                int page, int pageSize, String apiKey) throws IOException {
    return search(q.get(), List.of(BP_SEARCH_SCOPE_CLASSES),
        IntegratedSearchUtil.extractOntologyAcronyms(ontologyValueConstraints), true, null,
        null, 1, page, pageSize,
        false, true, apiKey, ValueSetIds.NONE);
  }

  /**
   * Retrieve all classes from an ontology. Note that this method does not accept a 'page' parameter
   * because page will always be 1.
   * <p>
   * We will sort the results by prefLabel before returning them so proper pagination cannot be used. Therefore, we
   * will always set page to 1, independently of the user's request. This limitation could be addressed if BioPortal
   * had an option to return results sorted by prefLabel.
   */
  private PagedResults<SearchResult> integratedSearchOntologiesEmptyQuery(OntologyValueConstraint ontologyValueConstraint,
                                                                          int pageSize, String apiKey) throws IOException {

    int page = 1;

    String ontologyAcronym = ontologyValueConstraint.getAcronym();
    PagedResults<OntologyClass> pagedClassResults = findAllClassesInOntology(ontologyAcronym, page, pageSize,
        apiKey);
    PagedResults<SearchResult> results = ObjectConverter.classResultsToSearchResults(pagedClassResults);
    // Sort by prefLabel
    return Util.sortByPrefLabel(results);
  }

  private PagedResults<SearchResult> integratedRetrieveOntologies(OntologyValueConstraint ontologyValueConstraint,
    int page, int pageSize, String apiKey) throws IOException
  {
    String ontologyAcronym = ontologyValueConstraint.getAcronym();
    PagedResults<OntologyClass> pagedClassResults = findAllClassesInOntology(ontologyAcronym, page, pageSize, apiKey);
    return ObjectConverter.classResultsToSearchResults(pagedClassResults);
  }

  private PagedResults<SearchResult> integratedRetrieveEnumeratedClasses(List<ClassValueConstraint> classValueConstraints,
    int page, int pageSize)
  {
    List<SearchResult> searchResults = new ArrayList<>(); // Convert enumerated classes to search results

    for (ClassValueConstraint cvc : classValueConstraints)
      searchResults.add(ObjectConverter.toSearchResult(cvc, bpApiBase));

    return Util.generatePaginatedResults(searchResults, page, pageSize, Optional.empty());
  }

  /** Collect depth-eligible identifiers, then retain the upstream descendant order before paging. */
  private List<SearchResult> depthLimitedBranch(BranchValueConstraint branch, int maxDepth, String apiKey) throws IOException {
    Set<String> seen = new HashSet<>();
    seen.add(branch.getUri()); // Descendant retrieval excludes the branch root, including cycles back to it.
    Set<String> eligible = new HashSet<>();
    List<String> level = List.of(branch.getUri());
    final int batchSize = 500;
    for (int depth = 1; depth <= maxDepth && !level.isEmpty(); depth++) {
      List<String> next = new ArrayList<>();
      for (String parent : level) {
        int page = 1;
        PagedResults<OntologyClass> children;
        do {
          children = getClassChildren(parent, branch.getAcronym(), page++, batchSize, apiKey);
          for (OntologyClass child : children.getCollection()) {
            if (seen.add(child.getLdId())) {
              eligible.add(child.getLdId());
              next.add(child.getLdId());
            }
          }
        } while (children.hasNextPage());
      }
      level = next;
    }
    List<SearchResult> ordered = new ArrayList<>();
    int page = 1;
    while (!eligible.isEmpty()) {
      PagedResults<SearchResult> descendants = integratedRetrieveBranches(branch, page++, batchSize, apiKey);
      for (SearchResult descendant : descendants.getCollection()) {
        if (eligible.remove(descendant.getLdId())) ordered.add(descendant);
      }
      if (!descendants.hasNextPage()) break;
    }
    if (!eligible.isEmpty()) throw new IOException("Branch children and descendants returned inconsistent membership.");
    return ordered;
  }

  private PagedResults<SearchResult> integratedRetrieveBranches(BranchValueConstraint branchValueConstraint, int page, int pageSize, String apiKey) throws IOException
  {
    String rootClassUri = branchValueConstraint.getUri();
    String ontologyAcronym = branchValueConstraint.getAcronym();

    PagedResults<OntologyClass> pagedClassResults = getClassDescendants(rootClassUri, ontologyAcronym, page, pageSize,
      apiKey);

    return ObjectConverter.classResultsToSearchResults(pagedClassResults);
  }

  private PagedResults<SearchResult> integratedRetrieveValueSets(ValueSetValueConstraint valueSetValueConstraint,
    int page, int pageSize, String apiKey) throws IOException
  {
    String vsId = valueSetValueConstraint.getUri();
    String vsCollection = valueSetValueConstraint.getVsCollection();

    PagedResults<Value> pagedValueResults = findValuesByValueSet(vsId, vsCollection, page, pageSize, apiKey);
    return ObjectConverter.valueResultsToSearchResults(pagedValueResults);
  }

  /**
   * Search or retrieve classes from an ontology branch. When {@code q} is empty, results are sorted by
   * prefLabel and {@code page} is forced to 1.
   */
  private PagedResults<SearchResult> integratedSearchBranches(Optional<String> q,
                                                              BranchValueConstraint branchValueConstraint,
                                                              int page, int pageSize, String apiKey) throws IOException {
    PagedResults<SearchResult> results = null;

    String rootClassUri = branchValueConstraint.getUri();
    String ontologyAcronym = branchValueConstraint.getAcronym();

    if (q.isPresent()) { // Find classes by name in the ontology branch

      results = search(q.get(), List.of(BP_SEARCH_SCOPE_CLASSES),
          new ArrayList<>(), true, ontologyAcronym,
          rootClassUri, 0, page, pageSize,
          false, true, apiKey, ValueSetIds.NONE);

    } else { // Retrieve all classes from the ontology branch

      // We will sort the results by prefLabel so proper pagination cannot be used. We will always set page to 1.
      page = 1;

      PagedResults<OntologyClass> pagedClassResults =
          getClassDescendants(rootClassUri, ontologyAcronym, page, pageSize, apiKey);
      results = ObjectConverter.classResultsToSearchResults(pagedClassResults);
      // Sort by prefLabel
      results = Util.sortByPrefLabel(results);

    }
    return results;
  }

  private PagedResults<SearchResult> integratedSearchValueSets(Optional<String> q,
                                                               ValueSetValueConstraint valueSetValueConstraint,
                                                               int page, int pageSize, String apiKey) throws IOException {
    PagedResults<SearchResult> results = null;
    String vsId = valueSetValueConstraint.getUri();
    String vsCollection = valueSetValueConstraint.getVsCollection();

    if (q.isPresent()) { // Find values by name in the value set

      results = searchValuesByValueSet(q.get(), vsId, vsCollection, page, pageSize, apiKey);

    } else { // Retrieve all values from a given value set

      PagedResults<Value> pagedValueResults =
          findValuesByValueSet(vsId, vsCollection, page, pageSize, apiKey);
      results = ObjectConverter.valueResultsToSearchResults(pagedValueResults);
      // Sort by prefLabel
      results = Util.sortByPrefLabel(results);


    }
    return results;
  }

  /**
   * Ontologies
   */

  @Override
  public List<OntologyVersion> getVersions(String ontology) {
    // BioPortal has submissions, not the local store's content-hash versions; report none so the
    // versions surface reflects only what is version-pinned locally.
    return java.util.Collections.emptyList();
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersion(String ontology) {
    return null; // BioPortal has no content-hash triple to freeze; only the local store can resolve one
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersionForClass(String classIri) {
    return null; // requires the local catalog's namespace map; BioPortal cannot resolve a triple
  }

  @Override
  public @Nullable VersionTriple resolveCurrentVersionForValueSetCollection(String vsCollection) {
    return null; // requires a local content-hash snapshot of the collection; BioPortal has none
  }

  @Override
  public @Nullable VersionDiff diffVersions(String ontology, String fromVersion, String toVersion) {
    return null; // diffing local content-hash versions is not a BioPortal capability
  }

  public List<Ontology> findAllOntologies(boolean includeDetails, String apiKey) throws IOException {
    List<BpOntology> bpOntologies = bpService.findAllOntologies(apiKey);
    Map<String, String> categoryNames = includeDetails ? Map.of() : findCategoryNames(apiKey);
    List<Ontology> ontologies = new ArrayList<>();
    int i = 1;
    int total = bpOntologies.size();
    for (BpOntology o : bpOntologies) {
      // Only keep ontologies. Value set collections will be excluded
      if (o.getType() == null || o.getType().compareTo(bpApiBase + BP_ONTOLOGY_TYPE_VS_COLLECTION) != 0) {
        Ontology ont = ObjectConverter.toOntology(o);
        if (includeDetails) {
          try {
            ont.setDetails(getOntologyDetails(o.getAcronym(), apiKey));
          } catch (Exception e) {
            log.error("Error retrieving ontology details for: " + ont.getId(), e);
          }
        } else {
          // Lightweight details for the ontology picker: derive hasSubmissions from the list payload's
          // summaryOnly flag (BioPortal sets summaryOnly=true for metadata-only ontologies with no
          // parsed submission). This is free — it avoids the per-ontology latest_submission crawl that
          // includeDetails=true performs — and lets the template editor keep browsable ontologies.
          // The payload also identifies each ontology's categories, whose names take one more request.
          OntologyDetails details = new OntologyDetails();
          details.setHasSubmissions(!o.getSummaryOnly());
          details.setCategories(o.getHasDomain().stream().map(categoryNames::get).filter(Objects::nonNull).toList());
          ont.setDetails(details);
        }
        ontologies.add(ont);
        String message = ont.getId() + " loaded (" + i + "/" + total + ")";
        log.info(message);
        i++;
      }
    }
    return ontologies;
  }

  /** The name of each category by its identifier. The list is worth serving without them, so a failure gives none. */
  private Map<String, String> findCategoryNames(String apiKey) {
    Map<String, String> names = new HashMap<>();
    try {
      for (BpOntologyCategory category : bpService.findAllCategories(apiKey)) {
        names.put(category.getId(), category.getName());
      }
    } catch (IOException | RuntimeException e) {
      log.warn("Category names could not be fetched; the ontology list goes without categories", e);
    }
    return names;
  }

  @Override
  public Map<String, Integer> findClassCounts(String apiKey) throws IOException {
    Map<String, Integer> counts = new HashMap<>();
    for (BpOntologyMetrics metrics : bpService.findAllOntologyMetrics(apiKey)) {
      // The identifier names the ontology. The entry's own ontology link is blank for some of them.
      Matcher ontology = METRICS_ID.matcher(metrics.getId() == null ? "" : metrics.getId());
      if (ontology.find() && metrics.getClasses() != null) {
        counts.put(ontology.group(1), Integer.parseInt(metrics.getClasses()));
      }
    }
    return counts;
  }

  public Ontology findOntology(String id, boolean includeDetails, String apiKey) throws IOException {
    BpOntology ontology = bpService.findBpOntologyById(id, apiKey);
    Ontology o = ObjectConverter.toOntology(ontology);
    // Get details
    if (includeDetails) {
      o.setDetails(getOntologyDetails(id, apiKey));
    }
    return o;
  }

  private OntologyDetails getOntologyDetails(String ontologyId, String apiKey) throws IOException {
    OntologyDetails details = new OntologyDetails();
    boolean hasSubmissions = true;
    boolean metricsAvailable = true;
    // Get number of classes
    try {
      // CEDARPC has only one level so the number of classes will be the number of root classes
      if (ontologyId.compareTo(CEDAR_PROVISIONAL_CLASSES_ONTOLOGY) == 0) {
        int numClasses = getRootClasses(ontologyId, false, apiKey).size();
        details.setNumberOfClasses(numClasses);
      } else {
        BpOntologyMetrics metrics = bpService.findOntologyMetrics(ontologyId, apiKey);
        if (metrics.getId() != null && metrics.getClasses() != null) {
          details.setNumberOfClasses(Integer.parseInt(metrics.getClasses()));
        } else {
          metricsAvailable = false; // Metrics not available for that ontology
        }
      }
    } catch (HTTPException e) {
      if (e.getStatusCode() == CedarResponseStatus.NOT_FOUND.getStatusCode()) {
        // When the metrics are not found, we also assume that it is because either there are no submissions for the
        // ontology or the latest submission failed to process, so submissions are not available either.
        hasSubmissions = false;
        metricsAvailable = false;
      } else {
        throw (e);
      }
    }
    // Get categories
    try {
      List<String> categories = new ArrayList<>();
      List<BpOntologyCategory> bpCategories = bpService.findOntologyCategories(ontologyId, apiKey);
      for (BpOntologyCategory c : bpCategories) {
        categories.add(c.getName());
      }
      details.setCategories(categories);
    } catch (HTTPException e) {
      if (e.getStatusCode() == CedarResponseStatus.NOT_FOUND.getStatusCode()) {
        log.error("Categories not found for " + ontologyId + " ontology");
      } else {
        throw (e);
      }
    }
    // Get latest submission details
    try {
      BpOntologySubmission bpSubmission = bpService.getOntologyLatestSubmission(ontologyId, apiKey);
      details.setDescription(bpSubmission.getDescription());
      details.setHasOntologyLanguage(bpSubmission.getHasOntologyLanguage());
      details.setReleased(bpSubmission.getReleased());
      details.setCreationDate(bpSubmission.getCreationDate());
      details.setHomepage(bpSubmission.getHomepage());
      details.setPublication(bpSubmission.getPublication());
      details.setDocumentation(bpSubmission.getDocumentation());
      details.setVersion(bpSubmission.getVersion());
    } catch (HTTPException e) {
      if (e.getStatusCode() == CedarResponseStatus.NOT_FOUND.getStatusCode()) {
        log.error("Latest submission not found for " + ontologyId + " ontology");
      } else {
        throw (e);
      }
    }
    // What the metrics said holds whether or not the latest submission could be read.
    details.setHasSubmissions(hasSubmissions);
    details.setMetricsAvailable(metricsAvailable);
    if (!hasSubmissions) {
      log.warn("No submissions available for " + ontologyId);
    }
    if (!metricsAvailable) {
      log.warn("No metrics available for " + ontologyId);
    }
    return details;
  }

  public List<OntologyClass> getRootClasses(String ontologyId, boolean isFlat, String apiKey) throws IOException {
    List<OntologyClass> roots = new ArrayList<>();
    // If it is a flat ontology BioPortal will return a timeout. An empty list will be returned to avoid calling
    // BioPortal
    if (isFlat) {
      return roots;
    }
    // If CEDARPC ontology
    if (ontologyId.compareTo(CEDAR_PROVISIONAL_CLASSES_ONTOLOGY) == 0) {
      // Iterate to retrieve all provisional classes
      boolean finished = false;
      int page = FIRST_PAGE;
      int pageSize = PAGE_SIZE;
      while (!finished) {
        BpPagedResults<BpProvisionalClass> provClasses = bpService.findAllProvisionalClasses(ontologyId, page,
            pageSize, apiKey);
        for (BpProvisionalClass c : provClasses.getCollection()) {
          OntologyClass oc = ObjectConverter.toOntologyClass(c);
          oc.setHasChildren(false);
          roots.add(oc);
        }
        if (reachedLastPage(provClasses)) {
          finished = true;
        } else {
          page++;
        }
      }
    }
    // If any other ontology
    else {
      List<BpClass> bpRoots = bpService.getRootClasses(ontologyId, apiKey);
      for (BpClass c : bpRoots) {
        roots.add(ObjectConverter.toOntologyClass(c));
      }
    }
    return roots;
  }

  public List<OntologyProperty> getRootProperties(String ontologyId, String apiKey) throws IOException {
    List<OntologyProperty> roots = new ArrayList<>();
    List<BpProperty> bpRoots = bpService.getRootProperties(ontologyId, apiKey);
    for (BpProperty property : bpRoots) {
      roots.add(ObjectConverter.toOntologyProperty(property));
    }
    return roots;
  }

  /**
   * Classes
   **/

  public OntologyClass findProvisionalClass(String id, String apiKey) throws IOException {
    BpProvisionalClass pc = bpService.findBpProvisionalClassById(id, apiKey);
    return ObjectConverter.toOntologyClass(pc);
  }

  public OntologyClass findRegularClass(String id, String ontology, String apiKey) throws IOException {
    BpClass c = bpService.findBpClassById(id, ontology, apiKey);
    return ObjectConverter.toOntologyClass(c);
  }

  /**
   * Ends a lookup BioPortal refused for asking too often. The refusal says nothing about the term, so
   * going on to the provisional lookup could answer 404 for a term BioPortal holds.
   */
  private static void throwIfRateLimited(HTTPException failure) {
    if (failure.getStatusCode() == CedarResponseStatus.TOO_MANY_REQUESTS.getStatusCode()) {
      throw failure;
    }
  }

  // lang is honored only on the local path; BioPortal returns its own default label here.
  public @Nullable OntologyClass findClass(String id, String ontology, String apiKey, @Nullable String lang) throws IOException {
    OntologyClass c;
    try {
      c = findRegularClass(id, ontology, apiKey);
    } catch (HTTPException e) {
      throwIfRateLimited(e);
      // The regular lookup failing is why the provisional one is tried, and the provisional one
      // failing is what the caller is told about. Without this the first failure left no trace: a
      // 500 from BioPortal followed by an ordinary 404 for a term that is simply not provisional
      // was reported, and recorded, as nothing but a 404.
      try {
        c = findProvisionalClass(id, apiKey);
      } catch (HTTPException e2) {
        log.warn("Regular class lookup for {} in {} failed with {}; the provisional lookup then "
            + "failed with {}, which is the status the caller receives",
            id, ontology, e.getStatusCode(), e2.getStatusCode());
        e2.addSuppressed(e);
        throw e2;
      }
    }
    return c;
  }

  public PagedResults<OntologyClass> findAllClassesInOntology(String ontology, int page, int pageSize, String apiKey)
      throws IOException {
    BpPagedResults<BpClass> classes = bpService.findAllClassesInOntology(ontology, page, pageSize, apiKey);
    return ObjectConverter.toClassResults(classes);
  }

  public PagedResults<OntologyClass> findAllProvisionalClasses(@Nullable String ontology, int page, int pageSize, String
      apiKey) throws IOException {
    BpPagedResults<BpProvisionalClass> provClasses = bpService.findAllProvisionalClasses(ontology, page, pageSize,
        apiKey);
    return ObjectConverter.toClassResultsFromProvClassResults(provClasses);
  }

  public List<OntologyClass> findAllProvisionalClasses(String ontology, String apiKey) throws IOException {
    List<OntologyClass> result = new ArrayList<>();
    boolean finished = false;
    int page = FIRST_PAGE;
    int pageSize = LARGE_PAGE_SIZE;
    while (!finished) {
      BpPagedResults<BpProvisionalClass> provClasses = bpService.findAllProvisionalClasses(ontology, page, pageSize,
          apiKey);
      PagedResults<OntologyClass> classes = ObjectConverter.toClassResultsFromProvClassResults(provClasses);
      result.addAll(classes.getCollection());
      if (reachedLastPage(provClasses)) {
        finished = true;
      } else {
        page++;
      }
    }
    return result;
  }

  private static boolean reachedLastPage(BpPagedResults<?> results) {
    Integer currentPage = results.getPage();
    Integer pageCount = results.getPageCount();
    return currentPage == null || pageCount == null || currentPage >= pageCount;
  }


  public List<TreeNode> getClassTree(String id, String ontology, boolean isFlat, String apiKey) throws IOException {
    // If it is a flat ontology BioPortal will return a timeout. An empty list will be returned to avoid calling
    // BioPortal
    if (isFlat) {
      return new ArrayList<>();
    }
    List<TreeNode> nodes = new ArrayList<>();
    // If it is a class in the CEDARPC ontology...
    if (ontology.compareTo(CEDAR_PROVISIONAL_CLASSES_ONTOLOGY) == 0) {
      // Get all classes in the ontology and build tree nodes from them
      List<OntologyClass> classes = findAllProvisionalClasses(ontology, apiKey);
      for (OntologyClass c : classes) {
        nodes.add(ObjectConverter.toTreeNodeNoChildren(c));
      }
    } else {
      List<BpTreeNode> bpNodes = bpService.getClassTree(id, ontology, apiKey);
      for (BpTreeNode n : bpNodes) {
        nodes.add(ObjectConverter.toTreeNode(n));
      }
    }
    return nodes;
  }

  public PagedResults<OntologyClass> getClassChildren(String id, String ontology, int page, int pageSize, String
      apiKey) throws IOException {
    BpPagedResults<BpClass> bpChildren = bpService.getClassChildren(id, ontology, page, pageSize, apiKey);
    return ObjectConverter.toClassResults(bpChildren);
  }

  public PagedResults<OntologyClass> getClassDescendants(String id, String ontology, int page, int pageSize, String
      apiKey) throws IOException {
    BpPagedResults<BpClass> bpDescendants = bpService.getClassDescendants(id, ontology, page, pageSize, apiKey);
    return ObjectConverter.toClassResults(bpDescendants);
  }

  public List<OntologyClass> getClassParents(String id, String ontology, String apiKey) throws IOException {
    List<BpClass> bpParents = bpService.getClassParents(id, ontology, apiKey);
    List<OntologyClass> parents = new ArrayList<>();
    for (BpClass p : bpParents) {
      parents.add(ObjectConverter.toOntologyClass(p));
    }
    return parents;
  }

  /**
   * Relations
   **/

  public Relation findProvisionalRelation(String id, String apiKey) throws IOException {
    BpProvisionalRelation pr = bpService.findProvisionalRelationById(id, apiKey);
    return ObjectConverter.toRelation(pr);
  }

  /**
   * Value Sets
   **/

  public ValueSet findProvisionalValueSet(String id, String apiKey) throws IOException {
    BpProvisionalClass pc = bpService.findBpProvisionalClassById(Util.encodeIfNeeded(id), apiKey);
    return ObjectConverter.toValueSet(pc);
  }

  public ValueSet findRegularValueSet(String id, String vsCollection, String apiKey) throws IOException {
    BpClass c = bpService.findBpClassById(Util.encodeIfNeeded(id), vsCollection, apiKey);
    return ObjectConverter.toValueSet(c);
  }

  public ValueSet findValueSet(String id, String vsCollection, String apiKey) throws IOException {
    ValueSet vs;
    try {
      vs = findRegularValueSet(id, vsCollection, apiKey);
    } catch (HTTPException e) {
      throwIfRateLimited(e);
      try {
        vs = findProvisionalValueSet(id, apiKey);
      } catch (HTTPException e2) {
        log.warn("Regular value-set lookup for {} in {} failed with {}; the provisional lookup then "
            + "failed with {}, which is the status the caller receives",
            id, vsCollection, e.getStatusCode(), e2.getStatusCode());
        e2.addSuppressed(e);
        throw e2;
      }
    }
    return vs;
  }

  /**
   * The value set holding a value. A provisional value names its value set, as {@link #findValue} reads it; a
   * published value is a class whose parent is its value set, in CEDARVS as in every other collection.
   */
  public ValueSet findValueSetByValue(String id, String vsCollection, String apiKey) throws IOException {
    if (Util.isProvisionalClass(id)) {
      Value v = findProvisionalValue(id, apiKey);
      if (v.getVsId() == null || v.getVsId().isBlank()) {
        // A provisional value with no parent belongs to no value set.
        throw new HTTPException(CedarResponseStatus.NOT_FOUND.getStatusCode());
      }
      return findValueSet(v.getVsId(), vsCollection, apiKey);
    }
    List<BpClass> bpParents = bpService.getClassParents(id, vsCollection, apiKey);
    if (bpParents.isEmpty()) {
      // A class with no parent belongs to no value set.
      throw new HTTPException(CedarResponseStatus.NOT_FOUND.getStatusCode());
    }
    return ObjectConverter.toValueSet(bpParents.get(0));
  }

  public PagedResults<ValueSet> findValueSetsByVsCollection(String vsCollection, int page, int pageSize, String
      apiKey) throws IOException {
    // Check that vsCollection is a valid Value Set Collection
    if (Util.validVsCollection(vsCollection, false, bpApiBase)) {
      BpPagedResults<BpClass> bpResults = bpService.findValueSetsByValueSetCollection(vsCollection, page, pageSize,
          apiKey);
      return ObjectConverter.toValueSetResults(bpResults);
    } else {
      // Bad request
      throw new HTTPException(CedarResponseStatus.BAD_REQUEST.getStatusCode());
    }
  }

  public PagedResults<Value> findValuesByValueSet(String vsId, String vsCollection, int page, int pageSize, String
      apiKey) throws IOException {
    // Check that vsCollection is a valid Value Set Collection
    if (Util.validVsCollection(vsCollection, false, bpApiBase)) {
      PagedResults<Value> results = null;
      // Check whether the value set is regular or provisional from its identifier
      boolean isProvisional = Util.isProvisionalClass(vsId);

      if (!isProvisional) {
        BpPagedResults<BpClass> bpResults = bpService.findValuesByValueSet(vsId, vsCollection, page, pageSize,
            apiKey);
        results = ObjectConverter.toValueResults(bpResults);
      } else {
        List<Value> values = new ArrayList<>();
        // Get all provisional classes in the vsCollection
        List<OntologyClass> classes = findAllProvisionalClasses(vsCollection, apiKey);
        // Keep those provisional classes that are subclass of the given vs
        for (OntologyClass c : classes) {
          if (c.getSubclassOf() != null) {
            String encSubclassOf = Util.encodeIfNeeded(c.getSubclassOf());
            String encVsId = Util.encodeIfNeeded(vsId);
            if (encSubclassOf.compareTo(encVsId) == 0) {
              values.add(ObjectConverter.toValue(c));
            }
          }
        }
        // Generate paginated results
        results = Util.generatePaginatedResults(values, page, pageSize, Optional.empty());
      }
      return results;
    } else {
      // Bad request
      throw new HTTPException(CedarResponseStatus.BAD_REQUEST.getStatusCode());
    }
  }

  public List<ValueSetCollection> findAllVSCollections(boolean includeDetails, String apiKey) throws IOException {
    List<BpOntology> bpOntologies = bpService.findAllOntologies(apiKey);
    List<ValueSetCollection> vsCollections = new ArrayList<>();
    for (BpOntology o : bpOntologies) {
      if (o.getType() != null && o.getType().compareTo(bpApiBase + BP_ONTOLOGY_TYPE_VS_COLLECTION) == 0) {
        ValueSetCollection c = ObjectConverter.toVSCollection(ObjectConverter.toOntology(o));
        if (includeDetails) {
          c.setDetails(ObjectConverter.toVSCollectionDetails(getOntologyDetails(o.getAcronym(), apiKey)));
        }
        vsCollections.add(c);
      }
    }
    return vsCollections;
  }

  /**
   * Every value set in every readable collection.
   *
   * <p>Paging follows BioPortal's own {@code nextPage}, so a collection that fits in one page costs
   * one call. Reading on until a page came back empty cost a second call per collection to learn
   * what the first answer had already said.
   *
   * <p>A collection can be private in BioPortal, as CADSR-VS is, and a key without access to it is
   * refused with 403 or 422. That collection is left out with a warning. Any other failure still
   * fails the whole read, since it says nothing about what the key can see.
   */
  public List<ValueSet> findAllValueSets(String apiKey) throws IOException {
    List<ValueSet> valueSets = new ArrayList<>();
    for (String vsCollection : BP_VS_COLLECTIONS_READ) {
      try {
        Integer page = FIRST_PAGE;
        while (page != null) {
          PagedResults<ValueSet> results = findValueSetsByVsCollection(vsCollection, page, LARGE_PAGE_SIZE, apiKey);
          valueSets.addAll(results.getCollection());
          page = results.hasNextPage() ? page + 1 : null;
        }
      } catch (HTTPException e) {
        if (e.getStatusCode() != FORBIDDEN && e.getStatusCode() != UNPROCESSABLE) {
          throw e;
        }
        log.warn("BioPortal answered {} for value-set collection {}; its value sets are left out because the "
            + "configured key cannot read it", e.getStatusCode(), vsCollection);
      }
    }
    return valueSets;
  }

  /**
   * Values
   */

  public Value findProvisionalValue(String id, String apiKey) throws IOException {
    BpProvisionalClass pc = bpService.findBpProvisionalClassById(id, apiKey);
    return ObjectConverter.toValue(pc);
  }

  public Value findRegularValue(String id, String vsCollection, String apiKey) throws IOException {
    BpClass c = bpService.findBpClassById(id, vsCollection, apiKey);
    return ObjectConverter.toValue(c);
  }

  public Value findValue(String id, String vsCollection, String apiKey) throws IOException {
    Value v;
    if (!Util.isProvisionalClass(id)) { // Non-provisional value
      v = findRegularValue(id, vsCollection, apiKey);
    } else {
      v = findProvisionalValue(id, apiKey);
    }
    return v;
  }

  public TreeNode getValueTree(String id, String vsCollection, String apiKey) throws IOException {
    int page = FIRST_PAGE;
    int pageSize = LARGE_PAGE_SIZE;
    ValueSet vs = findValueSetByValue(id, vsCollection, apiKey);
    List<Value> values =
        findValuesByValueSet(Util.encodeIfNeeded(valueSetIri(vs)), vsCollection, page, pageSize, apiKey).getCollection();
    return ObjectConverter.toTreeNode(vs, values);
  }

  public TreeNode getValueSetTree(String id, String vsCollection, String apiKey) throws IOException {
    int page = FIRST_PAGE;
    int pageSize = LARGE_PAGE_SIZE;
    ValueSet vs = findValueSet(id, vsCollection, apiKey);
    List<Value> values =
        findValuesByValueSet(Util.encodeIfNeeded(valueSetIri(vs)), vsCollection, page, pageSize, apiKey).getCollection();
    return ObjectConverter.toTreeNode(vs, values);
  }

  public PagedResults<Value> findAllValuesInValueSetByValue(String id, String vsCollection, int page, int pageSize,
                                                            String apiKey) throws IOException {
    ValueSet vs = findValueSetByValue(id, vsCollection, apiKey);
    return findValuesByValueSet(Util.encodeIfNeeded(valueSetIri(vs)), vsCollection, page, pageSize, apiKey);
  }

  /** A value set's IRI. Every value set read from BioPortal carries one, taken from the class's {@code @id}. */
  private static String valueSetIri(ValueSet vs) {
    String iri = vs.getLdId();
    if (iri == null)
      throw new IllegalStateException("Value set " + vs.getId() + " has no IRI");
    return iri;
  }

  /**
   * Properties
   */

  public OntologyProperty findProperty(String id, String ontology, String apiKey) throws IOException {
    BpProperty bp = bpService.findBpPropertyById(id, ontology, apiKey);
    return ObjectConverter.toOntologyProperty(bp);
  }

  public List<OntologyProperty> findAllPropertiesInOntology(String ontology, String apiKey) throws IOException {
    List<BpProperty> properties = bpService.findAllPropertiesInOntology(ontology, apiKey);
    return ObjectConverter.toPropertyListResults(properties);
  }

  public List<TreeNode> getPropertyTree(String id, String ontology, String apiKey) throws IOException {
    List<TreeNode> nodes = new ArrayList<>();
    List<BpTreeNode> bpNodes = bpService.getPropertyTree(id, ontology, apiKey);
    for (BpTreeNode n : bpNodes) {
      nodes.add(ObjectConverter.toTreeNode(n));
    }
    return nodes;
  }

  public List<OntologyProperty> getPropertyChildren(String id, String ontology, String apiKey) throws IOException {
    List<BpProperty> bpChildren = bpService.getPropertyChildren(id, ontology, apiKey);
    return ObjectConverter.toPropertyListResults(bpChildren);
  }

  public List<OntologyProperty> getPropertyDescendants(String id, String ontology, String apiKey) throws IOException {
    List<BpProperty> bpDescendants = bpService.getPropertyDescendants(id, ontology, apiKey);
    return ObjectConverter.toPropertyListResults(bpDescendants);
  }

  public List<OntologyProperty> getPropertyParents(String id, String ontology, String apiKey) throws IOException {
    List<BpProperty> bpParents = bpService.getPropertyParents(id, ontology, apiKey);
    List<OntologyProperty> parents = new ArrayList<>();
    for (BpProperty property : bpParents) {
      parents.add(ObjectConverter.toOntologyProperty(property));
    }
    return parents;
  }

}
