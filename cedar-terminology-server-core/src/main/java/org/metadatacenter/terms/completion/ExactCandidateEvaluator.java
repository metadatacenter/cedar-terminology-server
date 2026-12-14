package org.metadatacenter.terms.completion;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.DiskBackedFoldGrouper.FoldGroup;
import org.metadatacenter.terms.completion.DiskBackedFoldGrouper.MatchedTerm;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.EvaluatedQuery;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.ProjectedSuggestions;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SuggestionGroup;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SuggestionMember;
import org.metadatacenter.terms.completion.PartitionedJobManifest.ShardWorkStats;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.CancellationSignal;
import org.metadatacenter.terms.search.ResourceDescriptionService;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.SearchResponse.MatchedLabel;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.CatalogStore.IndexedRelease;
import org.metadatacenter.terms.store.CatalogStore.RankingSnapshot;
import org.metadatacenter.terms.store.DefiningOntologyMatcher;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SearchIndexStore.IndexHit;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedName;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedTerm;
import org.metadatacenter.terms.store.SearchIndexStore.LabelPage;
import org.metadatacenter.terms.store.SearchIndexStore.LabelPages;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;
import org.metadatacenter.terms.store.TermFoldComparator;
import org.metadatacenter.terms.store.TermIdentifiers;
import org.sqlite.SQLiteOpenMode;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Proven-equivalent bounded-work evaluator for partitioned grouped suggestions builds.
 *
 * <p>Avoids redundant full-corpus search executions only where exact equivalence with
 * {@link VersionAwareSearchService} is mathematically established:
 * <ol>
 *   <li>Immutable serving-context reuse across a quiescent build (avoiding per-query catalog scans,
 *       snapshot probes, unused synonym fetches, and HATEOAS link generation).</li>
 *   <li>Exact case-variant reuse for non-identifier queries whose folded query matches.</li>
 *   <li>Exact empty-prefix ancestor pruning for pure-ASCII non-identifier prefix chains.</li>
 *   <li>Exact prefix-subtree candidate reuse with disk-backed label-fold grouping
 *       ({@link DiskBackedFoldGrouper}) for bounded pure-ASCII candidate sets.</li>
 *   <li>Proven-equivalent window-10 derivation from window-25 when no null preferred labels or
 *       non-ASCII uppercase fold divergences exist.</li>
 * </ol>
 *
 * <p>Whenever exact equivalence cannot be proven (for example non-ASCII uppercase fold divergence
 * across the window-10 boundary, null preferred labels, source presentation mismatches, or disabled
 * reuse), the evaluator falls back directly to unrestricted {@link VersionAwareSearchService}
 * reference replay.
 */
final class ExactCandidateEvaluator {

  private static final int FACET_CAP = 10_000;
  private static final int MIN_SELECTIVE_LENGTH = 3;
  private static final int DRIVING_LENGTH = 8;
  private static final int IO_BUFFER_BYTES = 16 * 1024;
  private static final int CASE_CACHE_MAX_ENTRIES = 64;
  private static final long READ_MAP_BYTES = 2L << 30;
  private static final String WORD_SEPARATORS = ",-()/;:.'[]";

  private ExactCandidateEvaluator() {}

  /** Pre-captured release metadata for one served indexed ontology. */
  record ServedReleaseInfo(
      String sourceSystem,
      String acronym,
      @Nullable String authority,
      String versionId,
      String effectiveDate,
      @Nullable String declaredVersion,
      @Nullable Boolean superseded) {}

  /** Shared immutable evaluation context captured once per quiescent build. */
  record BuildEvaluationContext(
      Path indexPath,
      RankingConfig rankingConfig,
      RankingSnapshot rankingSnapshot,
      Map<String, ServedReleaseInfo> servedReleases,
      List<String> servedScope,
      Set<String> allIndexedAcronyms,
      boolean canUseDirectIndexEngine,
      boolean indexHasNullPrefLabels,
      boolean indexHasPrefCopyColumn,
      boolean indexHasOntColumn,
      @Nullable TermFoldComparator classFoldComparator,
      @Nullable TermFoldComparator branchFoldComparator,
      boolean countVotes) {

    static BuildEvaluationContext capture(Path indexPath,
                                          CatalogSnapshotProvider provider,
                                          SearchIndexStore index,
                                          RankingConfig rankingConfig) throws SQLException {
      Map<String, SearchIndexStore.IndexEntry> fullInventory = new TreeMap<>(index.indexInventory());
      Map<String, String> allowedVersions = new LinkedHashMap<>();
      for (var entry : fullInventory.entrySet()) {
        if (provider.serves(entry.getKey())) {
          allowedVersions.put(entry.getKey(), entry.getValue().versionId());
        }
      }
      Map<String, IndexedRelease> releases = provider.catalog().indexedReleases(allowedVersions);
      Map<String, ServedReleaseInfo> served = new TreeMap<>();
      boolean directOk = true;

      for (var entry : releases.entrySet()) {
        String acronym = entry.getKey();
        IndexedRelease release = entry.getValue();
        CatalogStore.SnapshotInfo snap = release.snapshot();
        String filePath = snap.filePath();
        if (filePath == null || !Files.isRegularFile(Path.of(filePath)) || !Files.isReadable(Path.of(filePath))) {
          continue;
        }
        String latestSystem = SearchRequest.BIOPORTAL;
        Optional<SnapshotStore> latestStore = provider.forOntology(acronym);
        if (latestStore.isPresent()) {
          latestSystem = ResourceDescriptionService.presentation(latestStore.get())
              .map(SourcePresentation::sourceSystem)
              .orElse(SearchRequest.BIOPORTAL);
        }
        Optional<SnapshotStore> indexedStore = provider.forOntology(acronym, snap.versionId());
        if (indexedStore.isEmpty()) {
          directOk = false;
          continue;
        }
        String indexedSystem = ResourceDescriptionService.presentation(indexedStore.get())
            .map(SourcePresentation::sourceSystem)
            .orElse(SearchRequest.BIOPORTAL);
        if (!latestSystem.equals(indexedSystem)) {
          directOk = false;
        }
        served.put(acronym, new ServedReleaseInfo(
            latestSystem,
            acronym,
            release.authority(),
            snap.versionId(),
            snap.effectiveDate(),
            snap.declaredVersion(),
            release.superseded() ? Boolean.TRUE : null));
      }

      List<String> servedScope = List.copyOf(served.keySet());
      RankingSnapshot rankingSnapshot = rankingConfig.rankingEnabled()
          ? provider.catalog().loadRankingSnapshot()
          : RankingSnapshot.EMPTY;

      boolean hasNullPref = false;
      boolean hasPrefCopy = false;
      boolean hasOnt = false;
      try (Connection probe = openReadOnlyIndexConnection(indexPath)) {
        try (Statement st = probe.createStatement()) {
          hasPrefCopy = hasColumn(st, "name", "pref_copy");
          hasOnt = hasColumn(st, "name_fts", "ont");
        }
        if (!servedScope.isEmpty()) {
          String sql = "SELECT EXISTS(SELECT 1 FROM term WHERE pref_label IS NULL AND acronym IN ("
              + String.join(",", Collections.nCopies(servedScope.size(), "?")) + "))";
          try (PreparedStatement ps = probe.prepareStatement(sql)) {
            for (int i = 0; i < servedScope.size(); i++) {
              ps.setString(i + 1, servedScope.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
              hasNullPref = rs.next() && rs.getInt(1) != 0;
            }
          }
        }
      }

      TermFoldComparator classComp = rankingConfig.rankingEnabled()
          ? new TermFoldComparator(rankingSnapshot, rankingConfig.definitionBeforePrior(),
              rankingConfig.definitionBonus(), 0.0)
          : null;
      TermFoldComparator branchComp = rankingConfig.rankingEnabled()
          ? new TermFoldComparator(rankingSnapshot, rankingConfig.definitionBeforePrior(),
              rankingConfig.branchDefinitionBonus(), rankingConfig.branchBreadthBonus())
          : null;
      boolean countVotes = rankingConfig.rankingEnabled() && servedScope.size() != 1;

      return new BuildEvaluationContext(
          indexPath,
          rankingConfig,
          rankingSnapshot,
          Collections.unmodifiableMap(served),
          servedScope,
          Set.copyOf(fullInventory.keySet()),
          directOk,
          hasNullPref,
          hasPrefCopy,
          hasOnt,
          classComp,
          branchComp,
          countVotes);
    }
  }

  /** Evaluation output for one query ready to write into a private shard SQLite artifact. */
  record QueryEvaluation(
      EvaluatedQuery evaluated,
      int classGroupCount,
      int branchGroupCount,
      boolean hasWindow10) {}

  /** Per-worker bounded evaluation session holding read-only index access and prefix stacks. */
  static final class WorkerSession implements AutoCloseable {

    private final BuildEvaluationContext ctx;
    private final SearchIndexStore index;
    private final VersionAwareSearchService referenceSearch;
    private final BuildBounds bounds;
    private final boolean allowEquivalenceReuse;
    private final long workerWorkingBytes;
    private final int candidateRowCap;
    private final Path workerSpillDir;
    private final SpillBudget spillBudget;
    private final CancellationSignal cancel;
    private final long startedNanos;

    private final @Nullable Connection directConn;
    private final Deque<List<String>> emptyPrefixStack = new ArrayDeque<>();
    private final Deque<CandidateFrame> candidateStack = new ArrayDeque<>();
    private final Map<String, QueryEvaluation> caseVariantCache;
    private long currentStackRamBytes = 0L;
    private long currentCaseCacheBytes = 0L;
    private final long stackRamBudget;
    private final long caseCacheBudget;
    private final long grouperRamBudget;

    private long directIndexSearchCalls = 0L;
    private long candidateCaptureQueries = 0L;
    private long fallbackReferenceCalls = 0L;
    private long avoidedWindow10Calls = 0L;
    private long avoidedCaseVariantCalls = 0L;
    private long avoidedEmptyPrefixCalls = 0L;
    private long avoidedPrefixSubsetCalls = 0L;
    private long diskSpilledGroupings = 0L;
    private long candidateStackSpills = 0L;
    private long peakWorkingBytes = 0L;

    WorkerSession(BuildEvaluationContext ctx,
                  SearchIndexStore index,
                  VersionAwareSearchService referenceSearch,
                  BuildBounds bounds,
                  boolean allowEquivalenceReuse,
                  long workerWorkingBytes,
                  Path workerSpillDir,
                  SpillBudget spillBudget,
                  CancellationSignal cancel,
                  long startedNanos) throws SQLException {
      this.ctx = ctx;
      this.index = index;
      this.referenceSearch = referenceSearch;
      this.bounds = bounds;
      this.allowEquivalenceReuse = allowEquivalenceReuse;
      this.workerWorkingBytes = Math.max(32L * 1024L, workerWorkingBytes);
      this.stackRamBudget = Math.max(16L * 1024L, this.workerWorkingBytes / 2L);
      this.grouperRamBudget = Math.max(16L * 1024L, this.workerWorkingBytes / 3L);
      this.caseCacheBudget = Math.max(8L * 1024L, this.workerWorkingBytes / 8L);
      this.candidateRowCap = (int) Math.min(8_192L, Math.max(256L, this.workerWorkingBytes / 256L));
      this.workerSpillDir = workerSpillDir;
      this.spillBudget = spillBudget;
      this.cancel = cancel;
      this.startedNanos = startedNanos;
      this.directConn = (allowEquivalenceReuse && ctx.canUseDirectIndexEngine())
          ? openReadOnlyIndexConnection(ctx.indexPath())
          : null;
      this.caseVariantCache = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, QueryEvaluation> eldest) {
          if (size() > CASE_CACHE_MAX_ENTRIES || currentCaseCacheBytes > caseCacheBudget) {
            currentCaseCacheBytes = Math.max(0L, currentCaseCacheBytes - estimateEvalBytes(eldest.getValue()));
            return true;
          }
          return false;
        }
      };
    }

    QueryEvaluation evaluate(String query, @Nullable String nextQuery) throws IOException, SQLException {
      ExternalQueryPlanner.checkBudget(cancel, bounds, startedNanos);

      if (!allowEquivalenceReuse || !ctx.canUseDirectIndexEngine() || directConn == null) {
        return evaluateReferenceFallback(query);
      }
      if (ctx.servedScope().isEmpty()) {
        avoidedEmptyPrefixCalls += 2;
        return emptyQueryEvaluation();
      }

      boolean isIdentifier = !TermIdentifiers.exactIris(query).isEmpty();
      String lowerKey = isIdentifier ? null : query.toLowerCase(Locale.ROOT);
      if (lowerKey != null) {
        QueryEvaluation cached = caseVariantCache.get(lowerKey);
        if (cached != null) {
          avoidedCaseVariantCalls += 2;
          return cached;
        }
      }

      if (!isIdentifier && isPureAsciiPrintable(query)) {
        List<String> tokens = asciiMatchTokens(query);
        if (tokens.isEmpty()) {
          avoidedEmptyPrefixCalls += 2;
          QueryEvaluation empty = emptyQueryEvaluation();
          cacheCaseVariant(lowerKey, empty);
          return empty;
        }

        popNonAncestors(tokens);

        if (!emptyPrefixStack.isEmpty()) {
          avoidedEmptyPrefixCalls += 2;
          QueryEvaluation empty = emptyQueryEvaluation();
          cacheCaseVariant(lowerKey, empty);
          return empty;
        }

        if (!ctx.indexHasNullPrefLabels() && !candidateStack.isEmpty()) {
          CandidateFrame ancestor = candidateStack.peek();
          if (ancestor != null) {
            QueryEvaluation derived = evaluateFromAncestorFrame(query, tokens, nextQuery, ancestor);
            avoidedPrefixSubsetCalls += 2;
            cacheCaseVariant(lowerKey, derived);
            return derived;
          }
        }

        // Capture a bounded pure-ASCII candidate set when the next query is a direct prefix descendant.
        if (!ctx.indexHasNullPrefLabels()
            && nextQuery != null
            && isPureAsciiNonIdDescendant(tokens, nextQuery)) {
          CaptureResult captured = tryCaptureAsciiCandidates(query, tokens);
          if (captured.usable) {
            if (captured.rows.isEmpty()) {
              emptyPrefixStack.push(tokens);
              avoidedWindow10Calls++;
              QueryEvaluation empty = emptyQueryEvaluation();
              cacheCaseVariant(lowerKey, empty);
              return empty;
            }
            pushCandidateFrame(tokens, captured.rows);
            QueryEvaluation fromCaptured = evaluateFromCapturedRows(query, captured.rows);
            avoidedWindow10Calls++;
            cacheCaseVariant(lowerKey, fromCaptured);
            return fromCaptured;
          }
        }
      } else {
        // Non-ASCII or identifier query cannot reuse ASCII stacks, but do not clear stacks
        // needlessly unless lexicographical order moved past them (only pop on pure ASCII tokens).
      }

      // Direct single-pass read-only SearchIndexStore.searchLabelPages + proven-equivalent window-10 check.
      QueryEvaluation direct = evaluateDirectSearchLabelPages(query, isIdentifier);
      cacheCaseVariant(lowerKey, direct);
      return direct;
    }

    ShardWorkStats stats() {
      return new ShardWorkStats(
          directIndexSearchCalls,
          candidateCaptureQueries,
          fallbackReferenceCalls,
          avoidedWindow10Calls,
          avoidedCaseVariantCalls,
          avoidedEmptyPrefixCalls,
          avoidedPrefixSubsetCalls,
          diskSpilledGroupings,
          candidateStackSpills,
          peakWorkingBytes);
    }

    @Override
    public void close() {
      while (!candidateStack.isEmpty()) {
        releaseFrame(candidateStack.pop());
      }
      emptyPrefixStack.clear();
      caseVariantCache.clear();
      currentCaseCacheBytes = 0L;
      if (directConn != null) {
        try {
          directConn.close();
        } catch (SQLException ignored) {
          // Best-effort cleanup.
        }
      }
    }

    private QueryEvaluation evaluateReferenceFallback(String query) throws IOException, SQLException {
      SearchResponse resp25 = referenceSearch.search(SearchRequest.paged(
          query, GroupedSuggestionsContract.SUPPORTED_TYPES, List.of(), null,
          GroupedSuggestionsContract.LIMIT_LARGE, 0));
      fallbackReferenceCalls++;
      ProjectedSuggestions proj25 = GroupedSuggestionsBuilder.project(resp25);

      SearchResponse resp10 = referenceSearch.search(SearchRequest.paged(
          query, GroupedSuggestionsContract.SUPPORTED_TYPES, List.of(), null,
          GroupedSuggestionsContract.LIMIT_SMALL, 0));
      fallbackReferenceCalls++;
      ProjectedSuggestions proj10 = GroupedSuggestionsBuilder.project(resp10);
      if (proj10.classes().equals(GroupedSuggestionsBuilder.prefix(proj25.classes(), GroupedSuggestionsContract.LIMIT_SMALL))
          && proj10.branches().equals(GroupedSuggestionsBuilder.prefix(proj25.branches(), GroupedSuggestionsContract.LIMIT_SMALL))) {
        proj10 = null;
      }
      return serializeSingleQuery(proj25, proj10);
    }

    private QueryEvaluation evaluateDirectSearchLabelPages(String query, boolean isIdentifier)
        throws IOException, SQLException {
      Comparator<IndexHit> classOrder = ctx.classFoldComparator() == null
          ? null : ctx.classFoldComparator().forIndexHits(query);
      Comparator<IndexHit> branchOrder = ctx.branchFoldComparator() == null
          ? null : ctx.branchFoldComparator().forIndexHits(query);

      LabelPages pages = index.searchLabelPages(
          query, ctx.servedScope(), 0, GroupedSuggestionsContract.LIMIT_LARGE, FACET_CAP,
          classOrder, branchOrder, false);
      directIndexSearchCalls++;

      ProjectedSuggestions proj25 = projectLabelPages(query, pages);

      if (!isIdentifier
          && isPureAsciiPrintable(query)
          && !ctx.indexHasNullPrefLabels()
          && pages.classes().terms() == 0
          && pages.branches().terms() == 0) {
        List<String> tokens = asciiMatchTokens(query);
        if (!tokens.isEmpty()) {
          popNonAncestors(tokens);
          emptyPrefixStack.push(tokens);
        }
      }

      boolean window10ProvenSame = !ctx.indexHasNullPrefLabels()
          && ((proj25.classes().size() <= GroupedSuggestionsContract.LIMIT_SMALL
               && proj25.branches().size() <= GroupedSuggestionsContract.LIMIT_SMALL)
              || !hasUnicodeCaseFoldDivergence(proj25));

      ProjectedSuggestions proj10 = null;
      if (window10ProvenSame) {
        avoidedWindow10Calls++;
      } else {
        // Equivalence cannot be proved (e.g. non-ASCII uppercase fold divergence across limit=10 or
        // null preferred labels): preserve unrestricted reference replay for window 10.
        SearchResponse resp10 = referenceSearch.search(SearchRequest.paged(
            query, GroupedSuggestionsContract.SUPPORTED_TYPES, List.of(), null,
            GroupedSuggestionsContract.LIMIT_SMALL, 0));
        fallbackReferenceCalls++;
        proj10 = GroupedSuggestionsBuilder.project(resp10);
        if (proj10.classes().equals(GroupedSuggestionsBuilder.prefix(proj25.classes(), GroupedSuggestionsContract.LIMIT_SMALL))
            && proj10.branches().equals(GroupedSuggestionsBuilder.prefix(proj25.branches(), GroupedSuggestionsContract.LIMIT_SMALL))) {
          proj10 = null;
        }
      }

      return serializeSingleQuery(proj25, proj10);
    }

    private QueryEvaluation evaluateFromAncestorFrame(String query, List<String> tokens,
                                                      @Nullable String nextQuery,
                                                      CandidateFrame ancestor) throws IOException {
      boolean captureChild = nextQuery != null && isPureAsciiNonIdDescendant(tokens, nextQuery);
      int childCap = captureChild ? Math.max(1, (ancestor.rowCount * 3) / 4) : 0;
      List<CandidateRow> childRows = captureChild ? new ArrayList<>() : null;
      boolean childOverflow = false;

      AsciiQueryRanker ranker = new AsciiQueryRanker(query);
      try (DiskBackedFoldGrouper grouper = new DiskBackedFoldGrouper(
          grouperRamBudget, bounds.maxMembersPerGroup(), workerSpillDir, spillBudget)) {

        TermAccumulator acc = new TermAccumulator(ranker, grouper);
        int matchedRows = 0;

        if (ancestor.inMemoryRows != null) {
          for (CandidateRow row : ancestor.inMemoryRows) {
            ExternalQueryPlanner.checkBudget(cancel, bounds, startedNanos);
            if (!asciiMatchesTokens(row.value(), tokens)) {
              continue;
            }
            matchedRows++;
            acc.accept(row);
            if (childRows != null && !childOverflow) {
              if (childRows.size() < childCap) {
                childRows.add(row);
              } else {
                childOverflow = true;
                childRows.clear();
              }
            }
          }
        } else if (ancestor.spillFile != null) {
          try (DataInputStream in = new DataInputStream(
              new BufferedInputStream(Files.newInputStream(ancestor.spillFile), IO_BUFFER_BYTES))) {
            CandidateRow row;
            while ((row = readCandidateRow(in)) != null) {
              ExternalQueryPlanner.checkBudget(cancel, bounds, startedNanos);
              if (!asciiMatchesTokens(row.value(), tokens)) {
                continue;
              }
              matchedRows++;
              acc.accept(row);
              if (childRows != null && !childOverflow) {
                if (childRows.size() < childCap) {
                  childRows.add(row);
                } else {
                  childOverflow = true;
                  childRows.clear();
                }
              }
            }
          }
        }
        acc.flush();

        if (matchedRows == 0) {
          emptyPrefixStack.push(tokens);
          return emptyQueryEvaluation();
        }
        if (childRows != null && !childOverflow && !childRows.isEmpty()) {
          pushCandidateFrame(tokens, childRows);
        }

        DiskBackedFoldGrouper.Result grouped = grouper.finish(
            GroupedSuggestionsContract.MAX_GROUP_DEPTH, ctx.countVotes(), ctx.countVotes());
        recordGrouperStats(grouped);
        return serializeFoldResult(query, grouped);
      }
    }

    private QueryEvaluation evaluateFromCapturedRows(String query, List<CandidateRow> rows) throws IOException {
      AsciiQueryRanker ranker = new AsciiQueryRanker(query);
      try (DiskBackedFoldGrouper grouper = new DiskBackedFoldGrouper(
          grouperRamBudget, bounds.maxMembersPerGroup(), workerSpillDir, spillBudget)) {
        TermAccumulator acc = new TermAccumulator(ranker, grouper);
        for (CandidateRow row : rows) {
          ExternalQueryPlanner.checkBudget(cancel, bounds, startedNanos);
          acc.accept(row);
        }
        acc.flush();
        DiskBackedFoldGrouper.Result grouped = grouper.finish(
            GroupedSuggestionsContract.MAX_GROUP_DEPTH, ctx.countVotes(), ctx.countVotes());
        recordGrouperStats(grouped);
        return serializeFoldResult(query, grouped);
      }
    }

    private void recordGrouperStats(DiskBackedFoldGrouper.Result grouped) {
      if (grouped.spillRunsWritten() > 0) {
        diskSpilledGroupings++;
      }
      long totalMem = currentStackRamBytes + currentCaseCacheBytes + grouped.peakWorkingBytes();
      if (totalMem > peakWorkingBytes) {
        peakWorkingBytes = totalMem;
      }
    }

    private QueryEvaluation serializeFoldResult(String query, DiskBackedFoldGrouper.Result grouped)
        throws IOException {
      List<FoldGroup> classFolds = grouped.classFolds();
      List<FoldGroup> branchFolds = grouped.branchFolds();

      // Enforce exact per-group check order (classes 0..k-1, then branches 0..m-1),
      // matching GroupedSuggestionsBuilder.serializeAndCheckBounds.
      List<SuggestionGroup> classGroups = new ArrayList<>(classFolds.size());
      for (FoldGroup fold : classFolds) {
        if (fold.exceededMemberLimit()) {
          EvaluatedQuery partialCheck = GroupedSuggestionsBuilder.serializeAndCheckBounds(
              new ProjectedSuggestions(List.copyOf(classGroups), List.of()), null, bounds, 0L);
          if (partialCheck.unsupportedReason() != null) {
            return new QueryEvaluation(partialCheck, 0, 0, false);
          }
          return new QueryEvaluation(
              EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_MEMBER_LIMIT),
              0, 0, false);
        }
        SuggestionGroup group = toSuggestionGroup(query, false, fold);
        if (group.members().size() > bounds.maxMembersPerGroup()) {
          EvaluatedQuery partialCheck = GroupedSuggestionsBuilder.serializeAndCheckBounds(
              new ProjectedSuggestions(List.copyOf(classGroups), List.of()), null, bounds, 0L);
          if (partialCheck.unsupportedReason() != null) {
            return new QueryEvaluation(partialCheck, 0, 0, false);
          }
          return new QueryEvaluation(
              EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_MEMBER_LIMIT),
              0, 0, false);
        }
        classGroups.add(group);
      }
      List<SuggestionGroup> branchGroups = new ArrayList<>(branchFolds.size());
      for (FoldGroup fold : branchFolds) {
        if (fold.exceededMemberLimit()) {
          // Verify earlier class groups first so GROUP_BYTE_LIMIT precedence matches serial.
          EvaluatedQuery partialCheck = GroupedSuggestionsBuilder.serializeAndCheckBounds(
              new ProjectedSuggestions(List.copyOf(classGroups), List.copyOf(branchGroups)),
              null, bounds, 0L);
          if (partialCheck.unsupportedReason() != null) {
            return new QueryEvaluation(partialCheck, 0, 0, false);
          }
          return new QueryEvaluation(
              EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_MEMBER_LIMIT),
              0, 0, false);
        }
        SuggestionGroup group = toSuggestionGroup(query, true, fold);
        if (group.members().size() > bounds.maxMembersPerGroup()) {
          return new QueryEvaluation(
              EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_MEMBER_LIMIT),
              0, 0, false);
        }
        branchGroups.add(group);
      }

      ProjectedSuggestions proj25 = new ProjectedSuggestions(
          List.copyOf(classGroups), List.copyOf(branchGroups));
      return serializeSingleQuery(proj25, null);
    }

    private SuggestionGroup toSuggestionGroup(String query, boolean branch, FoldGroup fold) {
      List<IndexHit> hits = new ArrayList<>(fold.members().size());
      for (MatchedTerm mt : fold.members()) {
        IndexedTerm term = new IndexedTerm(
            mt.acronym(), mt.iri(), mt.prefLabel(), mt.obsolete(), null,
            mt.hasChildren(), mt.descendantCount(), null, null, mt.definition());
        hits.add(new IndexHit(term, mt.matchedNames(), false));
      }
      TermFoldComparator comp = branch ? ctx.branchFoldComparator() : ctx.classFoldComparator();
      Comparator<IndexHit> withinLabel = comp != null
          ? comp.forIndexHits(query)
          : Comparator.comparing((IndexHit h) -> h.term().obsolete())
              .thenComparing(h -> h.term().acronym())
              .thenComparing(h -> h.term().iri());
      hits.sort(withinLabel);

      List<SuggestionMember> members = new ArrayList<>(hits.size());
      for (IndexHit hit : hits) {
        members.add(toSuggestionMember(query, branch, hit));
      }
      return new SuggestionGroup(fold.labelKey(), List.copyOf(members));
    }

    private ProjectedSuggestions projectLabelPages(String query, LabelPages pages) {
      List<SuggestionGroup> classes = projectLabelPage(query, false, pages.classes());
      List<SuggestionGroup> branches = projectLabelPage(query, true, pages.branches());
      return new ProjectedSuggestions(classes, branches);
    }

    private List<SuggestionGroup> projectLabelPage(String query, boolean branch, LabelPage page) {
      if (page.hits().isEmpty()) {
        return List.of();
      }
      Map<String, List<SuggestionMember>> grouped = new LinkedHashMap<>();
      for (IndexHit hit : page.hits()) {
        SuggestionMember member = toSuggestionMember(query, branch, hit);
        String key = GroupedSuggestionsContract.labelKey(member.termLabel());
        grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(member);
      }
      List<SuggestionGroup> out = new ArrayList<>(grouped.size());
      for (var entry : grouped.entrySet()) {
        out.add(new SuggestionGroup(entry.getKey(), List.copyOf(entry.getValue())));
      }
      if (out.size() > GroupedSuggestionsContract.MAX_GROUP_DEPTH) {
        throw new IllegalStateException(
            "Projected group count " + out.size() + " exceeded max depth "
                + GroupedSuggestionsContract.MAX_GROUP_DEPTH);
      }
      return List.copyOf(out);
    }

    private SuggestionMember toSuggestionMember(String query, boolean branch, IndexHit hit) {
      IndexedTerm term = hit.term();
      String label = Objects.requireNonNull(term.prefLabel());
      ServedReleaseInfo release = ctx.servedReleases().get(term.acronym());
      if (release == null) {
        throw new IllegalStateException("Unbound served ontology release for acronym: " + term.acronym());
      }
      List<MatchedLabel> matched = new ArrayList<>();
      if (!containsIgnoreCase(label, query)) {
        for (IndexedName name : hit.matched()) {
          if (name.value() != null && !name.value().equalsIgnoreCase(label)) {
            matched.add(new MatchedLabel(name.value(), blankToNull(name.lang())));
          }
        }
      }
      String matchType = hit.identifier() ? SearchResponse.MATCH_IDENTIFIER
          : matched.isEmpty() ? SearchResponse.MATCH_TERM_LABEL : SearchResponse.MATCH_SYNONYM;
      Boolean imported = DefiningOntologyMatcher.isImported(
          term.acronym(), term.iri(), ctx.rankingSnapshot().basePrefixes()) ? Boolean.TRUE : null;
      return new SuggestionMember(
          branch ? SearchRequest.TYPE_BRANCH : SearchRequest.TYPE_CLASS,
          release.sourceSystem(),
          term.acronym(),
          release.authority(),
          release.versionId(),
          release.effectiveDate(),
          release.declaredVersion(),
          release.superseded(),
          term.iri(),
          label,
          matchType,
          matched.isEmpty() ? null : List.copyOf(matched),
          term.obsolete(),
          imported,
          branch || term.hasChildren(),
          term.descendantCount());
    }

    private QueryEvaluation serializeSingleQuery(ProjectedSuggestions proj25,
                                                 @Nullable ProjectedSuggestions proj10) throws IOException {
      // Check per-query bounds + single-query storage cap (global cumulative storage is enforced
      // deterministically in PartitionedShardMerger).
      EvaluatedQuery evaluated = GroupedSuggestionsBuilder.serializeAndCheckBounds(
          proj25, proj10, bounds, 0L);
      if (evaluated.unsupportedReason() != null) {
        return new QueryEvaluation(evaluated, 0, 0, false);
      }
      return new QueryEvaluation(
          evaluated,
          proj25.classes().size(),
          proj25.branches().size(),
          proj10 != null);
    }

    private CaptureResult tryCaptureAsciiCandidates(String query, List<String> tokens)
        throws IOException, SQLException {
      Connection conn = Objects.requireNonNull(directConn);
      boolean canDrive = tokens.stream().anyMatch(t -> t.length() >= DRIVING_LENGTH);
      List<String> ftsTokens = new ArrayList<>();
      List<String> residual = new ArrayList<>();
      for (String token : tokens) {
        if (canDrive && token.length() < MIN_SELECTIVE_LENGTH) {
          residual.add(token);
        } else {
          ftsTokens.add(token);
        }
      }
      String ftsExpr = scopedFtsMatch(prefixExpr(ftsTokens));
      String prefCopySelect = ctx.indexHasPrefCopyColumn() ? "n.pref_copy" : "0";
      String sql = "SELECT n.name_id, n.term_id, n.property, n.lang, n.value, " + prefCopySelect
          + ", t.acronym, t.iri, t.pref_label, t.obsolete, t.has_children, t.descendant_count, t.definition"
          + " FROM name_fts f JOIN name n ON n.name_id = f.rowid JOIN term t ON t.term_id = n.term_id"
          + " WHERE name_fts MATCH ? AND t.acronym IN ("
          + String.join(",", Collections.nCopies(ctx.servedScope().size(), "?")) + ")";

      candidateCaptureQueries++;
      List<CandidateRow> rows = new ArrayList<>();
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, ftsExpr);
        for (int i = 0; i < ctx.servedScope().size(); i++) {
          ps.setString(i + 2, ctx.servedScope().get(i));
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            ExternalQueryPlanner.checkBudget(cancel, bounds, startedNanos);
            String value = rs.getString(5);
            String prefLabel = rs.getString(9);
            if (value == null || prefLabel == null
                || !isPureAsciiPrintable(value) || !isPureAsciiPrintable(prefLabel)) {
              return CaptureResult.notUsable();
            }
            if (!residual.isEmpty() && !asciiMatchesTokens(value, residual)) {
              continue;
            }
            if (rows.size() >= candidateRowCap) {
              return CaptureResult.notUsable();
            }
            rows.add(new CandidateRow(
                rs.getLong(1),
                rs.getLong(2),
                rs.getString(3),
                rs.getString(4),
                value,
                rs.getInt(6) != 0,
                rs.getString(7),
                rs.getString(8),
                prefLabel,
                rs.getInt(10) != 0,
                rs.getInt(11) != 0,
                rs.getInt(12),
                rs.getString(13)));
          }
        }
      }
      // Sort by (termId, nameId) so descendant streaming aggregates each term in O(1) RAM.
      rows.sort(Comparator.comparingLong(CandidateRow::termId).thenComparingLong(CandidateRow::nameId));
      return new CaptureResult(true, rows);
    }

    private String scopedFtsMatch(String match) {
      if (!ctx.indexHasOntColumn() || ctx.servedScope().isEmpty()) {
        return "value: (" + match + ")";
      }
      boolean exclude = ctx.servedScope().size() > ctx.allIndexedAcronyms().size() / 2;
      CollectionScope scopeSelection = selectScope(exclude);
      if (scopeSelection.acronyms.isEmpty()) {
        return "value: (" + match + ")";
      }
      StringBuilder ontExpr = new StringBuilder();
      for (String acronym : scopeSelection.acronyms) {
        if (!ontExpr.isEmpty()) {
          ontExpr.append(" OR ");
        }
        ontExpr.append(ontToken(acronym));
      }
      return scopeSelection.exclude
          ? "value: (" + match + ") NOT ont: (" + ontExpr + ")"
          : "ont: (" + ontExpr + ") AND value: (" + match + ")";
    }

    private CollectionScope selectScope(boolean exclude) {
      if (!exclude) {
        return new CollectionScope(false, ctx.servedScope());
      }
      Set<String> omitted = new LinkedHashSet<>(ctx.allIndexedAcronyms());
      omitted.removeAll(ctx.servedScope());
      return new CollectionScope(true, List.copyOf(omitted));
    }

    private void popNonAncestors(List<String> currentTokens) {
      while (!emptyPrefixStack.isEmpty() && !isTokenPrefix(emptyPrefixStack.peek(), currentTokens)) {
        emptyPrefixStack.pop();
      }
      while (!candidateStack.isEmpty() && !isTokenPrefix(candidateStack.peek().tokens, currentTokens)) {
        releaseFrame(candidateStack.pop());
      }
    }

    private void pushCandidateFrame(List<String> tokens, List<CandidateRow> rows) throws IOException {
      long estBytes = estimateCandidateFrameBytes(rows);
      CandidateFrame frame = new CandidateFrame(tokens, rows.size(), estBytes, rows, null, 0L);
      candidateStack.push(frame);
      currentStackRamBytes += estBytes;

      // Spill oldest in-memory frames to disk if stack exceeds worker RAM budget.
      if (currentStackRamBytes > stackRamBudget) {
        spillOldestInMemoryFrames();
      }
      long totalMem = currentStackRamBytes + currentCaseCacheBytes;
      if (totalMem > peakWorkingBytes) {
        peakWorkingBytes = totalMem;
      }
    }

    private void spillOldestInMemoryFrames() throws IOException {
      // Iterate from oldest (tail) to newest (head), spilling until within RAM budget.
      List<CandidateFrame> oldestFirst = new ArrayList<>(candidateStack);
      Collections.reverse(oldestFirst);
      for (CandidateFrame frame : oldestFirst) {
        if (currentStackRamBytes <= stackRamBudget) {
          break;
        }
        if (frame.inMemoryRows == null) {
          continue;
        }
        Files.createDirectories(workerSpillDir);
        Path spillFile = workerSpillDir.resolve("cand-frame-" + UUID.randomUUID() + ".bin");
        try (DataOutputStream out = new DataOutputStream(
            new BufferedOutputStream(Files.newOutputStream(spillFile,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), IO_BUFFER_BYTES))) {
          for (CandidateRow row : frame.inMemoryRows) {
            writeCandidateRow(out, row);
          }
          out.flush();
        }
        long diskBytes = Files.size(spillFile);
        try {
          spillBudget.reserve(diskBytes, "candidate-stack-spill");
        } catch (IOException e) {
          Files.deleteIfExists(spillFile);
          throw e;
        }
        frame.spillFile = spillFile;
        frame.spillBytes = diskBytes;
        frame.inMemoryRows = null;
        currentStackRamBytes = Math.max(0L, currentStackRamBytes - frame.estimatedRamBytes);
        candidateStackSpills++;
      }
    }

    private void releaseFrame(CandidateFrame frame) {
      if (frame.inMemoryRows != null) {
        currentStackRamBytes = Math.max(0L, currentStackRamBytes - frame.estimatedRamBytes);
        frame.inMemoryRows = null;
      }
      if (frame.spillFile != null) {
        try {
          Files.deleteIfExists(frame.spillFile);
        } catch (IOException ignored) {
          // Best-effort cleanup.
        }
        spillBudget.release(frame.spillBytes);
        frame.spillFile = null;
        frame.spillBytes = 0L;
      }
    }

    private void cacheCaseVariant(@Nullable String lowerKey, QueryEvaluation eval) {
      if (lowerKey == null) {
        return;
      }
      long est = estimateEvalBytes(eval);
      if (est > caseCacheBudget) {
        return;
      }
      QueryEvaluation prev = caseVariantCache.put(lowerKey, eval);
      if (prev != null) {
        currentCaseCacheBytes = Math.max(0L, currentCaseCacheBytes - estimateEvalBytes(prev));
      }
      currentCaseCacheBytes += est;
      long totalMem = currentStackRamBytes + currentCaseCacheBytes;
      if (totalMem > peakWorkingBytes) {
        peakWorkingBytes = totalMem;
      }
    }

    private static QueryEvaluation emptyQueryEvaluation() {
      return new QueryEvaluation(
          new EvaluatedQuery(null, List.of(), List.of(), List.of(), List.of(), 0L, 0L),
          0, 0, false);
    }
  }

  /** Streams sorted {@code (termId, nameId)} rows into per-term {@link MatchedTerm} records. */
  private static final class TermAccumulator {
    private final AsciiQueryRanker ranker;
    private final DiskBackedFoldGrouper grouper;

    private long currentTermId = -1L;
    private @Nullable CandidateRow termMeta;
    private int bestScore = Integer.MAX_VALUE;
    private int minLen = Integer.MAX_VALUE;
    private boolean hasPrimaryMatch = false;
    private @Nullable String matchedPrefLabelValue;
    private final List<CandidateRow> termRows = new ArrayList<>();

    TermAccumulator(AsciiQueryRanker ranker, DiskBackedFoldGrouper grouper) {
      this.ranker = ranker;
      this.grouper = grouper;
    }

    void accept(CandidateRow row) throws IOException {
      if (currentTermId != -1L && row.termId() != currentTermId) {
        flush();
      }
      currentTermId = row.termId();
      if (termMeta == null) {
        termMeta = row;
      }
      termRows.add(row);
      if (!row.prefCopy()) {
        hasPrimaryMatch = true;
        int score = ranker.score(row.property(), row.value());
        if (score < bestScore) {
          bestScore = score;
        }
        int len = row.value().length();
        if (len < minLen) {
          minLen = len;
        }
        if ("prefLabel".equals(row.property())) {
          matchedPrefLabelValue = row.value();
        }
      }
    }

    void flush() throws IOException {
      if (termMeta == null || !hasPrimaryMatch) {
        reset();
        return;
      }
      // Expand matched names in exact name_id ascending order (mirroring SearchIndexStore.pageNames).
      List<IndexedName> matched = new ArrayList<>(termRows.size());
      for (CandidateRow row : termRows) {
        if (!row.prefCopy()
            || (matchedPrefLabelValue != null && matchedPrefLabelValue.equals(row.value()))) {
          String prop = row.property() == null ? "" : row.property();
          matched.add(new IndexedName(prop, row.lang(), row.value()));
        }
      }
      CandidateRow meta = termMeta;
      String labelKey = GroupedSuggestionsContract.labelKey(meta.prefLabel());
      grouper.add(new MatchedTerm(
          labelKey,
          meta.termId(),
          meta.acronym(),
          meta.iri(),
          meta.prefLabel(),
          meta.obsolete(),
          meta.hasChildren(),
          meta.descendantCount(),
          meta.definition(),
          bestScore,
          minLen,
          List.copyOf(matched)));
      reset();
    }

    private void reset() {
      currentTermId = -1L;
      termMeta = null;
      bestScore = Integer.MAX_VALUE;
      minLen = Integer.MAX_VALUE;
      hasPrimaryMatch = false;
      matchedPrefLabelValue = null;
      termRows.clear();
    }
  }

  /**
   * Exact Java implementation of SQLite {@code SearchIndexStore.MATCH_RANK} for pure ASCII inputs.
   */
  static final class AsciiQueryRanker {
    private final String needle;
    private final List<String> searchWords;

    AsciiQueryRanker(String query) {
      this.needle = asciiLower(query.trim());
      this.searchWords = splitSearchWords(this.needle);
    }

    int score(@Nullable String property, String value) {
      String prop = property == null ? "" : property;
      if ("skos:hiddenLabel".equals(prop)) {
        return 9;
      }
      String lower = asciiLower(value);
      if (lower.equals(needle)) {
        if ("prefLabel".equals(prop)) {
          return 0;
        }
        if (asciiLower(prop).endsWith("exactsynonym")) {
          return 1;
        }
        return 2;
      }
      if (!searchWords.isEmpty() && matchesAllWholeWords(lower)) {
        return "prefLabel".equals(prop) ? 3 : 4;
      }
      if (lower.startsWith(needle)) {
        return "prefLabel".equals(prop) ? 5 : 6;
      }
      return "prefLabel".equals(prop) ? 7 : 8;
    }

    private boolean matchesAllWholeWords(String lowerValue) {
      String wordForm = toWordForm(lowerValue);
      for (String w : searchWords) {
        if (!wordForm.contains(" " + w + " ")) {
          return false;
        }
      }
      return true;
    }

    private static String toWordForm(String lowerValue) {
      StringBuilder sb = new StringBuilder(lowerValue.length() + 2);
      sb.append(' ');
      for (int i = 0; i < lowerValue.length(); i++) {
        char ch = lowerValue.charAt(i);
        sb.append(WORD_SEPARATORS.indexOf(ch) >= 0 ? ' ' : ch);
      }
      sb.append(' ');
      return sb.toString();
    }

    private static List<String> splitSearchWords(String lowerQuery) {
      List<String> out = new ArrayList<>();
      int n = lowerQuery.length();
      int start = -1;
      for (int i = 0; i < n; i++) {
        char ch = lowerQuery.charAt(i);
        boolean sep = Character.isWhitespace(ch) || WORD_SEPARATORS.indexOf(ch) >= 0;
        if (sep) {
          if (start >= 0) {
            out.add(lowerQuery.substring(start, i));
            start = -1;
          }
        } else if (start < 0) {
          start = i;
        }
      }
      if (start >= 0) {
        out.add(lowerQuery.substring(start));
      }
      return List.copyOf(out);
    }
  }

  /** Raw candidate name/term row captured from {@code search-index.sqlite}. */
  private record CandidateRow(
      long nameId,
      long termId,
      @Nullable String property,
      @Nullable String lang,
      String value,
      boolean prefCopy,
      String acronym,
      String iri,
      String prefLabel,
      boolean obsolete,
      boolean hasChildren,
      int descendantCount,
      @Nullable String definition) {}

  private record CaptureResult(boolean usable, List<CandidateRow> rows) {
    static CaptureResult notUsable() {
      return new CaptureResult(false, List.of());
    }
  }

  private record CollectionScope(boolean exclude, List<String> acronyms) {}

  private static final class CandidateFrame {
    final List<String> tokens;
    final int rowCount;
    final long estimatedRamBytes;
    @Nullable List<CandidateRow> inMemoryRows;
    @Nullable Path spillFile;
    long spillBytes;

    CandidateFrame(List<String> tokens, int rowCount, long estimatedRamBytes,
                   @Nullable List<CandidateRow> inMemoryRows,
                   @Nullable Path spillFile, long spillBytes) {
      this.tokens = tokens;
      this.rowCount = rowCount;
      this.estimatedRamBytes = estimatedRamBytes;
      this.inMemoryRows = inMemoryRows;
      this.spillFile = spillFile;
      this.spillBytes = spillBytes;
    }
  }

  static boolean hasUnicodeCaseFoldDivergence(ProjectedSuggestions proj) {
    for (SuggestionGroup group : proj.classes()) {
      for (SuggestionMember member : group.members()) {
        if (hasUnicodeCaseFoldDivergence(member.termLabel())) {
          return true;
        }
      }
    }
    for (SuggestionGroup group : proj.branches()) {
      for (SuggestionMember member : group.members()) {
        if (hasUnicodeCaseFoldDivergence(member.termLabel())) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean hasUnicodeCaseFoldDivergence(String label) {
    return !GroupedSuggestionsContract.labelKey(label).equals(label.toLowerCase(Locale.ROOT));
  }

  static boolean isPureAsciiPrintable(String s) {
    for (int i = 0; i < s.length(); i++) {
      char ch = s.charAt(i);
      if (ch < 0x20 || ch > 0x7E) {
        return false;
      }
    }
    return true;
  }

  static String asciiLower(String s) {
    return GroupedSuggestionsContract.labelKey(s);
  }

  /** Exact SQLite FTS5 {@code unicode61} tokenization on pure ASCII strings. */
  static List<String> asciiMatchTokens(String ascii) {
    List<String> out = new ArrayList<>();
    int n = ascii.length();
    int start = -1;
    for (int i = 0; i < n; i++) {
      char ch = ascii.charAt(i);
      boolean isTokenChar = (ch >= 'a' && ch <= 'z')
          || (ch >= 'A' && ch <= 'Z')
          || (ch >= '0' && ch <= '9');
      if (isTokenChar) {
        if (start < 0) {
          start = i;
        }
      } else if (start >= 0) {
        out.add(asciiLower(ascii.substring(start, i)));
        start = -1;
      }
    }
    if (start >= 0) {
      out.add(asciiLower(ascii.substring(start)));
    }
    return out;
  }

  static boolean asciiMatchesTokens(String asciiValue, List<String> requiredPrefixes) {
    List<String> valueTokens = asciiMatchTokens(asciiValue);
    if (valueTokens.isEmpty()) {
      return false;
    }
    for (String req : requiredPrefixes) {
      boolean found = false;
      for (String vt : valueTokens) {
        if (vt.startsWith(req)) {
          found = true;
          break;
        }
      }
      if (!found) {
        return false;
      }
    }
    return true;
  }

  /**
   * Returns {@code true} iff every token in {@code ancestor} is a prefix of some token in
   * {@code descendant} (guaranteeing {@code Matches(descendant) ⊆ Matches(ancestor)}).
   */
  static boolean isTokenPrefix(List<String> ancestor, List<String> descendant) {
    if (ancestor.isEmpty() || descendant.isEmpty()) {
      return false;
    }
    for (String a : ancestor) {
      boolean covered = false;
      for (String d : descendant) {
        if (d.startsWith(a)) {
          covered = true;
          break;
        }
      }
      if (!covered) {
        return false;
      }
    }
    return true;
  }

  private static boolean isPureAsciiNonIdDescendant(List<String> ancestorTokens, String nextQuery) {
    if (!TermIdentifiers.exactIris(nextQuery).isEmpty() || !isPureAsciiPrintable(nextQuery)) {
      return false;
    }
    List<String> nextTokens = asciiMatchTokens(nextQuery);
    return isTokenPrefix(ancestorTokens, nextTokens);
  }

  private static String prefixExpr(List<String> tokens) {
    StringBuilder out = new StringBuilder();
    for (String token : tokens) {
      if (!out.isEmpty()) {
        out.append(' ');
      }
      out.append('"').append(token).append("\"*");
    }
    return out.toString();
  }

  private static String ontToken(String acronym) {
    StringBuilder out = new StringBuilder("o");
    for (byte b : acronym.getBytes(StandardCharsets.UTF_8)) {
      out.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
    }
    return out.toString();
  }

  private static Connection openReadOnlyIndexConnection(Path indexPath) throws SQLException {
    String url = "jdbc:sqlite:" + indexPath.toAbsolutePath().normalize()
        + "?open_mode=" + SQLiteOpenMode.READONLY.flag;
    Connection conn = DriverManager.getConnection(url);
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA query_only = ON");
      st.execute("PRAGMA main.mmap_size = " + READ_MAP_BYTES);
    } catch (SQLException | RuntimeException e) {
      try {
        conn.close();
      } catch (SQLException ignored) {
        // Best-effort cleanup.
      }
      throw e;
    }
    return conn;
  }

  private static boolean hasColumn(Statement st, String table, String column) throws SQLException {
    try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equals(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static boolean containsIgnoreCase(String haystack, String needle) {
    return haystack.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
  }

  private static @Nullable String blankToNull(@Nullable String s) {
    return s == null || s.isBlank() ? null : s;
  }

  private static long estimateCandidateFrameBytes(List<CandidateRow> rows) {
    long total = 64L;
    for (CandidateRow r : rows) {
      total += 160L
          + (r.property() == null ? 0L : r.property().length() * 2L)
          + (r.lang() == null ? 0L : r.lang().length() * 2L)
          + r.value().length() * 2L
          + r.acronym().length() * 2L
          + r.iri().length() * 2L
          + r.prefLabel().length() * 2L
          + (r.definition() == null ? 0L : r.definition().length() * 2L);
    }
    return total;
  }

  private static long estimateEvalBytes(QueryEvaluation eval) {
    return 128L + eval.evaluated().totalBlobBytes();
  }

  private static void writeCandidateRow(DataOutputStream out, CandidateRow row) throws IOException {
    out.writeLong(row.nameId());
    out.writeLong(row.termId());
    writeNullableString(out, row.property());
    writeNullableString(out, row.lang());
    writeString(out, row.value());
    out.writeBoolean(row.prefCopy());
    writeString(out, row.acronym());
    writeString(out, row.iri());
    writeString(out, row.prefLabel());
    out.writeBoolean(row.obsolete());
    out.writeBoolean(row.hasChildren());
    out.writeInt(row.descendantCount());
    writeNullableString(out, row.definition());
  }

  private static @Nullable CandidateRow readCandidateRow(DataInputStream in) throws IOException {
    long nameId;
    try {
      nameId = in.readLong();
    } catch (EOFException eof) {
      return null;
    }
    long termId = in.readLong();
    String property = readNullableString(in);
    String lang = readNullableString(in);
    String value = readString(in);
    boolean prefCopy = in.readBoolean();
    String acronym = readString(in);
    String iri = readString(in);
    String prefLabel = readString(in);
    boolean obsolete = in.readBoolean();
    boolean hasChildren = in.readBoolean();
    int descendantCount = in.readInt();
    String definition = readNullableString(in);
    return new CandidateRow(nameId, termId, property, lang, value, prefCopy, acronym, iri,
        prefLabel, obsolete, hasChildren, descendantCount, definition);
  }

  private static void writeString(DataOutputStream out, String value) throws IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static void writeNullableString(DataOutputStream out, @Nullable String value) throws IOException {
    if (value == null) {
      out.writeInt(-1);
    } else {
      writeString(out, value);
    }
  }

  private static String readString(DataInputStream in) throws IOException {
    int len = in.readInt();
    if (len < 0) {
      throw new IOException("Corrupt candidate spill string length: " + len);
    }
    byte[] bytes = in.readNBytes(len);
    if (bytes.length != len) {
      throw new EOFException("Truncated candidate spill string");
    }
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private static @Nullable String readNullableString(DataInputStream in) throws IOException {
    int len = in.readInt();
    if (len < 0) {
      return null;
    }
    byte[] bytes = in.readNBytes(len);
    if (bytes.length != len) {
      throw new EOFException("Truncated candidate spill nullable string");
    }
    return new String(bytes, StandardCharsets.UTF_8);
  }
}
