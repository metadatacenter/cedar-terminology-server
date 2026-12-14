package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildCounters;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.Manifest;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SuggestionGroup;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.SuggestionMember;
import org.metadatacenter.terms.completion.ServingContextFingerprint.LiveContext;
import org.metadatacenter.terms.completion.ServingContextFingerprint.SnapshotWatch;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Production offline builder for grouped search completion generations.
 *
 * <p>Reads only authorized local sources through {@link CatalogStore#openForRead},
 * {@link SearchIndexStore#openForRead}, {@link CatalogSnapshotProvider}, and
 * {@link VersionAwareSearchService} — never writing to the catalog, search index, or snapshots.
 * Bounds inputs, group depth, per-group membership/bytes, per-query totals, cumulative storage,
 * and build work. Any query whose groups cannot fit is marked {@code UNSUPPORTED} rather than
 * truncated. Stages, fully validates, and atomically publishes generations to a dedicated output
 * directory while preserving any prior generation on failure.
 */
public final class GroupedSuggestionsBuilder {

  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

  private static final DefaultPrettyPrinter CANONICAL_PRINTER = new DefaultPrettyPrinter()
      .withObjectIndenter(new DefaultIndenter("  ", "\n"));

  private GroupedSuggestionsBuilder() {}

  /** Full immutable configuration for one offline build invocation. */
  public record BuildConfig(
      Path catalogPath,
      Path indexPath,
      Set<String> allowedOntologies,
      @Nullable Path queryListPath,
      @Nullable List<String> literalQueries,
      Path outputDir,
      RankingConfig rankingConfig,
      BuildBounds bounds) {

    public BuildConfig {
      Objects.requireNonNull(catalogPath, "catalogPath");
      Objects.requireNonNull(indexPath, "indexPath");
      Objects.requireNonNull(allowedOntologies, "allowedOntologies");
      Objects.requireNonNull(outputDir, "outputDir");
      Objects.requireNonNull(rankingConfig, "rankingConfig");
      Objects.requireNonNull(bounds, "bounds");
      if (allowedOntologies.isEmpty()) {
        throw new IllegalArgumentException("At least one authorized ontology acronym is required");
      }
      if ((queryListPath == null) == (literalQueries == null)) {
        throw new IllegalArgumentException("Supply exactly one of queryListPath or literalQueries");
      }
      allowedOntologies = Set.copyOf(allowedOntologies);
      literalQueries = literalQueries == null ? null : List.copyOf(literalQueries);
    }

    public static BuildConfig fromQueryFile(Path catalogPath, Path indexPath, Set<String> allowedOntologies,
                                            Path queryListPath, Path outputDir,
                                            RankingConfig rankingConfig, BuildBounds bounds) {
      return new BuildConfig(catalogPath, indexPath, allowedOntologies, queryListPath, null,
          outputDir, rankingConfig, bounds);
    }

    public static BuildConfig fromQueries(Path catalogPath, Path indexPath, Set<String> allowedOntologies,
                                          List<String> literalQueries, Path outputDir,
                                          RankingConfig rankingConfig, BuildBounds bounds) {
      return new BuildConfig(catalogPath, indexPath, allowedOntologies, null, literalQueries,
          outputDir, rankingConfig, bounds);
    }
  }

  /** Summary returned after staged validation and atomic publication succeed. */
  public record BuildResult(Manifest manifest, Path generationDir, Path currentPointerFile) {}

  /** Projection of one {@link SearchResponse} into ordered class and branch suggestion groups. */
  public record ProjectedSuggestions(List<SuggestionGroup> classes, List<SuggestionGroup> branches) {}

  /**
   * Builds, validates, and atomically publishes one reproducible grouped suggestions generation.
   */
  public static BuildResult build(BuildConfig config) throws IOException, SQLException {
    long startedNanos = System.nanoTime();
    Path catalogPath = config.catalogPath().toAbsolutePath().normalize();
    Path indexPath = config.indexPath().toAbsolutePath().normalize();
    Path outputDir = config.outputDir().toAbsolutePath().normalize();
    Path queryListPath = config.queryListPath() == null
        ? null : config.queryListPath().toAbsolutePath().normalize();

    if (!Files.isRegularFile(catalogPath) || !Files.isReadable(catalogPath)) {
      throw new IllegalArgumentException("Catalog file is missing or unreadable: " + catalogPath);
    }
    if (!Files.isRegularFile(indexPath) || !Files.isReadable(indexPath)) {
      throw new IllegalArgumentException("Search index file is missing or unreadable: " + indexPath);
    }
    if (queryListPath != null && (!Files.isRegularFile(queryListPath) || !Files.isReadable(queryListPath))) {
      throw new IllegalArgumentException("Query list file is missing or unreadable: " + queryListPath);
    }
    rejectUnsafeOutputOverlap(outputDir, catalogPath, indexPath, queryListPath, List.of());

    PreparedInputs inputs;
    if (queryListPath == null) {
      inputs = prepareInputs(Objects.requireNonNull(config.literalQueries()), config.bounds());
    } else {
      if (Files.size(queryListPath) > 64L * 1024 * 1024) {
        throw new IllegalArgumentException("Reviewed query file exceeds 64 MiB");
      }
      try (var lines = Files.lines(queryListPath, StandardCharsets.UTF_8)) {
        inputs = prepareInputs(lines::iterator, config.bounds());
      }
    }

    // Open catalog and search index strictly read-only so inputs are never mutated.
    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString());
         SearchIndexStore index = SearchIndexStore.openForRead(indexPath.toString());
         CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, config.allowedOntologies())) {

      LiveContext before = ServingContextFingerprint.capture(
          catalogPath, indexPath, provider, index, config.rankingConfig());
      rejectUnsafeOutputOverlap(outputDir, catalogPath, indexPath, queryListPath, before.allSnapshots());

      VersionAwareSearchService searchService = new VersionAwareSearchService(
          provider,
          index,
          config.rankingConfig().rankingEnabled(),
          config.rankingConfig().definitionBeforePrior(),
          config.rankingConfig().definitionBonus(),
          config.rankingConfig().branchDefinitionBonus(),
          config.rankingConfig().branchBreadthBonus());

      Path stagingRoot = outputDir.resolve(GroupedSuggestionsContract.STAGING_DIR);
      Path generationsRoot = outputDir.resolve(GroupedSuggestionsContract.GENERATIONS_DIR);
      if (Files.isSymbolicLink(stagingRoot) || Files.isSymbolicLink(generationsRoot)) {
        throw new IOException("Refusing linked suggestions subdirectories");
      }
      Files.createDirectories(stagingRoot);
      Files.createDirectories(generationsRoot);

      Path stagingDir = Files.createDirectory(stagingRoot.resolve("build-" + UUID.randomUUID()));
      boolean moved = false;
      try {
        Path stagedDb = stagingDir.resolve(GroupedSuggestionsContract.ARTIFACT_FILE);
        Path stagedManifest = stagingDir.resolve(GroupedSuggestionsContract.MANIFEST_FILE);

        BuildOutcome outcome = populateStagedDatabase(
            stagedDb, searchService, inputs, before, config.bounds(), startedNanos);

        long artifactBytes = Files.size(stagedDb);
        String artifactSha256 = ServingContextFingerprint.sha256File(stagedDb);
        Manifest manifest = new Manifest(
            GroupedSuggestionsContract.SCHEMA_VERSION,
            GroupedSuggestionsContract.FORMAT,
            outcome.generationId(),
            GroupedSuggestionsContract.ARTIFACT_FILE,
            artifactBytes,
            artifactSha256,
            outcome.payloadDigest(),
            inputs.inputListSha256(),
            GroupedSuggestionsContract.ALLOWED_LIMITS,
            GroupedSuggestionsContract.MAX_GROUP_DEPTH,
            config.bounds(),
            outcome.counters(),
            before.servingContext());

        byte[] manifestBytes = writeCanonicalManifest(manifest);
        Files.write(stagedManifest, manifestBytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);

        // Full staging validation: re-open read-only, check PRAGMA quick_check, meta, payload digest,
        // and deserialize every stored SuggestionGroup blob.
        try (GroupedSuggestionsStore validator = GroupedSuggestionsStore.openReadOnly(stagedDb, 1)) {
          validator.verifyIntegrity(manifest, true);
        }

        // Verify inputs did not change while building.
        LiveContext after = ServingContextFingerprint.capture(
            catalogPath, indexPath, provider, index, config.rankingConfig());
        if (!before.equals(after)) {
          throw new IOException("Catalog, search index, or served snapshots changed during build; aborting publication");
        }

        // Publish immutable generation directory without disturbing any prior generation.
        Path targetGenDir = generationsRoot.resolve(manifest.generationId());
        if (Files.isSymbolicLink(targetGenDir)) throw new IOException("Refusing linked generation");
        if (Files.exists(targetGenDir)) {
          verifyExistingGenerationMatches(targetGenDir, manifest, manifestBytes);
        } else {
          moveDirectoryAtomically(stagingDir, targetGenDir);
          moved = true;
        }

        // Atomically update CURRENT pointer.
        Path currentPointer = outputDir.resolve(GroupedSuggestionsContract.CURRENT_POINTER_FILE);
        publishPointerAtomically(stagingRoot, currentPointer, manifest.generationId());

        return new BuildResult(manifest, targetGenDir, currentPointer);
      } finally {
        if (!moved) {
          deleteRecursivelyQuietly(stagingDir);
        }
      }
    }
  }

  /**
   * Projects a corpus-wide {@link SearchResponse} into ordered class and branch suggestion groups,
   * preserving exact release binding, source system, authority, match evidence, and flags.
   */
  public static ProjectedSuggestions project(SearchResponse response) {
    Map<SourceKey, SearchResponse.SourceBlock> releases = new HashMap<>();
    for (SearchResponse.SourceBlock source : response.sources()) {
      if (!SearchResponse.SourceBlock.SERVED_LOCAL.equals(source.served())
          || source.version() == null
          || source.version().id() == null
          || source.version().id().isBlank()) {
        throw new IllegalStateException("Non-local or unversioned source in search response: "
            + source.sourceAcronym());
      }
      SourceKey key = new SourceKey(source.sourceSystem(), source.sourceAcronym());
      if (releases.put(key, source) != null) {
        throw new IllegalStateException("Duplicate source block in search response: " + key);
      }
    }
    List<SuggestionGroup> classes = projectGroups(response, SearchRequest.TYPE_CLASS, releases);
    List<SuggestionGroup> branches = projectGroups(response, SearchRequest.TYPE_BRANCH, releases);
    return new ProjectedSuggestions(classes, branches);
  }

  private static List<SuggestionGroup> projectGroups(SearchResponse response, String kind,
                                                     Map<SourceKey, SearchResponse.SourceBlock> releases) {
    SearchResponse.TypeResults block = response.results().get(kind);
    if (block == null) {
      throw new IllegalStateException("Missing '" + kind + "' results block in search response");
    }
    Map<String, List<SuggestionMember>> grouped = new LinkedHashMap<>();
    for (SearchResponse.Hit hit : block.collection()) {
      if (!kind.equals(hit.type())) {
        throw new IllegalStateException("Unexpected hit type '" + hit.type() + "' in '" + kind + "' block");
      }
      SearchResponse.SourceBlock release = releases.get(new SourceKey(hit.sourceSystem(), hit.sourceAcronym()));
      if (release == null || release.version() == null) {
        throw new IllegalStateException("Unbound hit source: " + hit.sourceSystem() + "/" + hit.sourceAcronym());
      }
      SearchResponse.VersionInfo version = release.version();
      SuggestionMember member;
      if (hit instanceof SearchResponse.ClassHit c) {
        member = new SuggestionMember(
            SearchRequest.TYPE_CLASS,
            release.sourceSystem(),
            c.sourceAcronym(),
            release.authority(),
            version.id(),
            version.effectiveDate(),
            version.declaredVersion(),
            version.superseded(),
            c.termIri(),
            c.termLabel(),
            c.matchType(),
            c.matchedLabels() == null || c.matchedLabels().isEmpty() ? null : List.copyOf(c.matchedLabels()),
            c.obsolete(),
            c.imported(),
            c.hasChildren(),
            c.descendantCount());
      } else if (hit instanceof SearchResponse.BranchHit b) {
        member = new SuggestionMember(
            SearchRequest.TYPE_BRANCH,
            release.sourceSystem(),
            b.sourceAcronym(),
            release.authority(),
            version.id(),
            version.effectiveDate(),
            version.declaredVersion(),
            version.superseded(),
            b.termBaseIri(),
            b.termBaseLabel(),
            b.matchType(),
            b.matchedLabels() == null || b.matchedLabels().isEmpty() ? null : List.copyOf(b.matchedLabels()),
            b.obsolete(),
            b.imported(),
            true,
            b.descendantCount());
      } else {
        throw new IllegalStateException("Unsupported hit implementation: " + hit.getClass().getName());
      }
      String key = GroupedSuggestionsContract.labelKey(member.termLabel());
      grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(member);
    }
    List<SuggestionGroup> out = new ArrayList<>(grouped.size());
    for (var entry : grouped.entrySet()) {
      out.add(new SuggestionGroup(entry.getKey(), List.copyOf(entry.getValue())));
    }
    if (out.size() > GroupedSuggestionsContract.MAX_GROUP_DEPTH) {
      throw new IllegalStateException(
          "Projected group count " + out.size() + " exceeded max depth " + GroupedSuggestionsContract.MAX_GROUP_DEPTH);
    }
    return List.copyOf(out);
  }

  private static BuildOutcome populateStagedDatabase(Path stagedDb, VersionAwareSearchService searchService,
                                                     PreparedInputs inputs, LiveContext liveContext,
                                                     BuildBounds bounds, long startedNanos)
      throws IOException, SQLException {
    Files.createFile(stagedDb);
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + stagedDb)) {
      try (Statement st = db.createStatement()) {
        st.execute("PRAGMA page_size = 4096");
        st.execute("PRAGMA journal_mode = DELETE");
        st.execute("PRAGMA synchronous = FULL");
        st.execute("PRAGMA temp_store = MEMORY");
      }
      db.setAutoCommit(false);
      try (Statement st = db.createStatement()) {
        st.execute("""
            CREATE TABLE meta (
              key   TEXT PRIMARY KEY,
              value TEXT NOT NULL
            ) WITHOUT ROWID""");
        st.execute("""
            CREATE TABLE query_entry (
              q              TEXT PRIMARY KEY,
              status         TEXT NOT NULL,
              reason         TEXT,
              class_groups   INTEGER NOT NULL,
              branch_groups  INTEGER NOT NULL,
              has_window_10  INTEGER NOT NULL DEFAULT 0
            ) WITHOUT ROWID""");
        st.execute("""
            CREATE TABLE head (
              q        TEXT NOT NULL,
              kind     TEXT NOT NULL,
              window   INTEGER NOT NULL,
              pos      INTEGER NOT NULL,
              members  BLOB NOT NULL,
              PRIMARY KEY (q, kind, window, pos)
            ) WITHOUT ROWID""");
      }

      int materialized = 0;
      int emptyMaterialized = 0;
      int unsupported = 0;
      int unsupportedOversizedGroup = 0;
      int unsupportedQueryBudget = 0;
      int unsupportedStorageBudget = 0;
      long totalClassGroups = 0;
      long totalBranchGroups = 0;
      long totalMembers = 0;
      long cumulativePayloadBytes = 0;

      try (PreparedStatement insQuery = db.prepareStatement(
               "INSERT INTO query_entry(q, status, reason, class_groups, branch_groups, has_window_10) VALUES (?,?,?,?,?,?)");
           PreparedStatement insHead = db.prepareStatement(
               "INSERT INTO head(q, kind, window, pos, members) VALUES (?,?,?,?,?)")) {

        for (String query : inputs.sortedQueries()) {
          if (bounds.maxWorkMillis() > 0) {
            long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L;
            if (elapsedMs > bounds.maxWorkMillis()) {
              throw new IOException("Build exceeded maxWorkMillis budget (" + bounds.maxWorkMillis() + " ms)");
            }
          }

          SearchResponse resp25 = searchService.search(SearchRequest.paged(
              query, GroupedSuggestionsContract.SUPPORTED_TYPES, List.of(), null,
              GroupedSuggestionsContract.LIMIT_LARGE, 0));
          ProjectedSuggestions proj25 = project(resp25);

          // Rank each supported page independently. Only deduplicate after proving that
          // both windows have identical prefixes, including order within each group.
          ProjectedSuggestions proj10 = project(searchService.search(SearchRequest.paged(
              query, GroupedSuggestionsContract.SUPPORTED_TYPES, List.of(), null,
              GroupedSuggestionsContract.LIMIT_SMALL, 0)));
          if (proj10.classes().equals(prefix(proj25.classes(), GroupedSuggestionsContract.LIMIT_SMALL))
              && proj10.branches().equals(prefix(proj25.branches(), GroupedSuggestionsContract.LIMIT_SMALL))) {
            proj10 = null;
          }

          EvaluatedQuery evaluated = serializeAndCheckBounds(proj25, proj10, bounds, cumulativePayloadBytes);
          if (evaluated.unsupportedReason() != null) {
            insQuery.setString(1, query);
            insQuery.setString(2, GroupedSuggestionsContract.STATUS_UNSUPPORTED);
            insQuery.setString(3, evaluated.unsupportedReason());
            insQuery.setInt(4, 0);
            insQuery.setInt(5, 0);
            insQuery.setInt(6, 0);
            insQuery.executeUpdate();
            unsupported++;
            switch (evaluated.unsupportedReason()) {
              case GroupedSuggestionsContract.REASON_GROUP_MEMBER_LIMIT,
                   GroupedSuggestionsContract.REASON_GROUP_BYTE_LIMIT -> unsupportedOversizedGroup++;
              case GroupedSuggestionsContract.REASON_QUERY_BUDGET_LIMIT -> unsupportedQueryBudget++;
              case GroupedSuggestionsContract.REASON_STORAGE_BUDGET_LIMIT -> unsupportedStorageBudget++;
              default -> { }
            }
            continue;
          }

          insQuery.setString(1, query);
          insQuery.setString(2, GroupedSuggestionsContract.STATUS_READY);
          insQuery.setNull(3, java.sql.Types.VARCHAR);
          insQuery.setInt(4, proj25.classes().size());
          insQuery.setInt(5, proj25.branches().size());
          insQuery.setInt(6, proj10 != null ? 1 : 0);
          insQuery.executeUpdate();

          writeHeads(insHead, query, SearchRequest.TYPE_CLASS, GroupedSuggestionsContract.LIMIT_LARGE,
              evaluated.classBlobs25());
          writeHeads(insHead, query, SearchRequest.TYPE_BRANCH, GroupedSuggestionsContract.LIMIT_LARGE,
              evaluated.branchBlobs25());
          if (proj10 != null) {
            writeHeads(insHead, query, SearchRequest.TYPE_CLASS, GroupedSuggestionsContract.LIMIT_SMALL,
                evaluated.classBlobs10());
            writeHeads(insHead, query, SearchRequest.TYPE_BRANCH, GroupedSuggestionsContract.LIMIT_SMALL,
                evaluated.branchBlobs10());
          }

          materialized++;
          if (proj25.classes().isEmpty() && proj25.branches().isEmpty()) {
            emptyMaterialized++;
          }
          totalClassGroups += proj25.classes().size();
          totalBranchGroups += proj25.branches().size();
          totalMembers += evaluated.primaryMembers();
          cumulativePayloadBytes += evaluated.totalBlobBytes();
        }
      }

      String payloadDigest = computePayloadDigestFromDb(db);
      String generationId = computeGenerationId(
          liveContext.servingContext().contextDigest(), payloadDigest, inputs, bounds);

      try (PreparedStatement insMeta = db.prepareStatement("INSERT INTO meta(key, value) VALUES (?,?)")) {
        insertMeta(insMeta, GroupedSuggestionsStore.META_SCHEMA_VERSION,
            Integer.toString(GroupedSuggestionsContract.SCHEMA_VERSION));
        insertMeta(insMeta, GroupedSuggestionsStore.META_FORMAT, GroupedSuggestionsContract.FORMAT);
        insertMeta(insMeta, GroupedSuggestionsStore.META_GENERATION_ID, generationId);
        insertMeta(insMeta, GroupedSuggestionsStore.META_CONTEXT_DIGEST,
            liveContext.servingContext().contextDigest());
        insertMeta(insMeta, GroupedSuggestionsStore.META_PAYLOAD_DIGEST, payloadDigest);
        insertMeta(insMeta, GroupedSuggestionsStore.META_MATERIALIZED_QUERIES, Integer.toString(materialized));
        insertMeta(insMeta, GroupedSuggestionsStore.META_UNSUPPORTED_QUERIES, Integer.toString(unsupported));
      }
      db.commit();

      BuildCounters counters = new BuildCounters(
          inputs.rawLines(),
          inputs.blankLines(),
          inputs.duplicateInputs(),
          inputs.excludedInvalid(),
          inputs.sortedQueries().size(),
          materialized,
          emptyMaterialized,
          unsupported,
          unsupportedOversizedGroup,
          unsupportedQueryBudget,
          unsupportedStorageBudget,
          totalClassGroups,
          totalBranchGroups,
          totalMembers);
      return new BuildOutcome(generationId, payloadDigest, counters);
    }
  }

  static byte[] writeCanonicalManifest(Manifest manifest) throws IOException {
    return (JSON.writer(CANONICAL_PRINTER).writeValueAsString(manifest) + "\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  static EvaluatedQuery serializeAndCheckBounds(ProjectedSuggestions proj25,
                                                @Nullable ProjectedSuggestions proj10,
                                                BuildBounds bounds,
                                                long cumulativePayloadBytes) throws IOException {
    List<byte[]> classBlobs25 = new ArrayList<>(proj25.classes().size());
    List<byte[]> branchBlobs25 = new ArrayList<>(proj25.branches().size());
    List<byte[]> classBlobs10 = proj10 == null ? List.of() : new ArrayList<>(proj10.classes().size());
    List<byte[]> branchBlobs10 = proj10 == null ? List.of() : new ArrayList<>(proj10.branches().size());

    long primaryMembers = 0;
    long totalQueryMembers = 0;
    long totalQueryBytes = 0;

    for (SuggestionGroup group : proj25.classes()) {
      if (group.members().size() > bounds.maxMembersPerGroup()) {
        return EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_MEMBER_LIMIT);
      }
      byte[] blob = JSON.writeValueAsBytes(group);
      if (blob.length > bounds.maxGroupBytes()) {
        return EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_BYTE_LIMIT);
      }
      classBlobs25.add(blob);
      primaryMembers += group.members().size();
      totalQueryMembers += group.members().size();
      totalQueryBytes += blob.length;
    }
    for (SuggestionGroup group : proj25.branches()) {
      if (group.members().size() > bounds.maxMembersPerGroup()) {
        return EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_MEMBER_LIMIT);
      }
      byte[] blob = JSON.writeValueAsBytes(group);
      if (blob.length > bounds.maxGroupBytes()) {
        return EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_BYTE_LIMIT);
      }
      branchBlobs25.add(blob);
      primaryMembers += group.members().size();
      totalQueryMembers += group.members().size();
      totalQueryBytes += blob.length;
    }
    if (proj10 != null) {
      for (SuggestionGroup group : proj10.classes()) {
        if (group.members().size() > bounds.maxMembersPerGroup()) {
          return EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_MEMBER_LIMIT);
        }
        byte[] blob = JSON.writeValueAsBytes(group);
        if (blob.length > bounds.maxGroupBytes()) {
          return EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_BYTE_LIMIT);
        }
        classBlobs10.add(blob);
        totalQueryMembers += group.members().size();
        totalQueryBytes += blob.length;
      }
      for (SuggestionGroup group : proj10.branches()) {
        if (group.members().size() > bounds.maxMembersPerGroup()) {
          return EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_MEMBER_LIMIT);
        }
        byte[] blob = JSON.writeValueAsBytes(group);
        if (blob.length > bounds.maxGroupBytes()) {
          return EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_GROUP_BYTE_LIMIT);
        }
        branchBlobs10.add(blob);
        totalQueryMembers += group.members().size();
        totalQueryBytes += blob.length;
      }
    }

    if (totalQueryMembers > bounds.maxTotalMembersPerQuery() || totalQueryBytes > bounds.maxQueryBytes()) {
      return EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_QUERY_BUDGET_LIMIT);
    }
    if (cumulativePayloadBytes + totalQueryBytes > bounds.maxTotalPayloadBytes()) {
      return EvaluatedQuery.unsupported(GroupedSuggestionsContract.REASON_STORAGE_BUDGET_LIMIT);
    }
    return new EvaluatedQuery(null, classBlobs25, branchBlobs25, classBlobs10, branchBlobs10,
        primaryMembers, totalQueryBytes);
  }

  static List<SuggestionGroup> prefix(List<SuggestionGroup> groups, int limit) {
    return groups.size() <= limit ? groups : groups.subList(0, limit);
  }

  static void writeHeads(PreparedStatement insHead, String query, String kind, int window,
                         List<byte[]> blobs) throws SQLException {
    int pos = 0;
    for (byte[] blob : blobs) {
      insHead.setString(1, query);
      insHead.setString(2, kind);
      insHead.setInt(3, window);
      insHead.setInt(4, pos++);
      insHead.setBytes(5, blob);
      insHead.executeUpdate();
    }
  }

  static String computePayloadDigestFromDb(Connection db) throws SQLException {
    MessageDigest md = ServingContextFingerprint.sha256();
    try (Statement st = db.createStatement();
         ResultSet rs = st.executeQuery(
             "SELECT q, status, reason, class_groups, branch_groups, has_window_10 FROM query_entry ORDER BY q")) {
      while (rs.next()) {
        GroupedSuggestionsStore.updateQueryEntryDigest(md,
            rs.getString(1), rs.getString(2), rs.getString(3),
            rs.getInt(4), rs.getInt(5), rs.getInt(6));
      }
    }
    try (Statement st = db.createStatement();
         ResultSet rs = st.executeQuery(
             "SELECT q, kind, window, pos, members FROM head ORDER BY q, kind, window, pos")) {
      while (rs.next()) {
        GroupedSuggestionsStore.updateHeadRowDigest(md,
            rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getBytes(5));
      }
    }
    return ServingContextFingerprint.hex(md);
  }

  private static String computeGenerationId(String contextDigest, String payloadDigest, PreparedInputs inputs, BuildBounds bounds) {
    return computeGenerationId(
        contextDigest, payloadDigest, inputs.inputListSha256(), bounds,
        inputs.blankLines(), inputs.duplicateInputs(), inputs.excludedInvalid());
  }

  static String computeGenerationId(String contextDigest, String payloadDigest, String inputListSha256,
                                    BuildBounds bounds, int blankLines, int duplicateInputs, int excludedInvalid) {
    MessageDigest md = ServingContextFingerprint.sha256();
    ServingContextFingerprint.updateField(md, GroupedSuggestionsContract.FORMAT);
    ServingContextFingerprint.updateField(md, Integer.toString(GroupedSuggestionsContract.SCHEMA_VERSION));
    ServingContextFingerprint.updateField(md, contextDigest);
    ServingContextFingerprint.updateField(md, payloadDigest);
    ServingContextFingerprint.updateField(md, inputListSha256);
    ServingContextFingerprint.updateField(md, bounds.toString());
    ServingContextFingerprint.updateField(md, Integer.toString(blankLines));
    ServingContextFingerprint.updateField(md, Integer.toString(duplicateInputs));
    ServingContextFingerprint.updateField(md, Integer.toString(excludedInvalid));
    return "gen-" + ServingContextFingerprint.hex(md).substring(0, 32);
  }

  static void insertMeta(PreparedStatement ps, String key, String value) throws SQLException {
    ps.setString(1, key);
    ps.setString(2, value);
    ps.executeUpdate();
  }

  private static PreparedInputs prepareInputs(Iterable<String> rawLines, BuildBounds bounds) {
    int rawCount = 0;
    int blankLines = 0;
    int duplicateInputs = 0;
    int excludedInvalid = 0;
    Set<String> unique = new TreeSet<>();
    for (String line : rawLines) {
      rawCount++;
      if (line == null || line.trim().isEmpty()) {
        blankLines++;
        continue;
      }
      String trimmed = line.trim();
      if (!GroupedSuggestionsRequestValidator.isValidCorpusQuery(trimmed, bounds.maxQueryLength())) {
        excludedInvalid++;
        continue;
      }
      if (unique.size() == bounds.maxInputs() && !unique.contains(trimmed)) {
        throw new IllegalArgumentException("Distinct valid queries exceed maxInputs bound (" + bounds.maxInputs() + ")");
      }
      if (!unique.add(trimmed)) {
        duplicateInputs++;
      }
    }
    if (unique.isEmpty()) {
      throw new IllegalArgumentException("Input query list contains no valid literal queries");
    }
    List<String> sorted = List.copyOf(unique);
    MessageDigest md = ServingContextFingerprint.sha256();
    for (String q : sorted) {
      ServingContextFingerprint.updateField(md, q);
    }
    return new PreparedInputs(rawCount, blankLines, duplicateInputs, excludedInvalid,
        sorted, ServingContextFingerprint.hex(md));
  }

  /**
   * Rejects unsafe overlap between the dedicated output directory and any input file or input
   * store directory (resolving symlinks via existing ancestors).
   */
  static void rejectUnsafeOutputOverlap(Path outputDir, Path catalogPath, Path indexPath,
                                        @Nullable Path queryListPath,
                                        List<SnapshotWatch> snapshots) throws IOException {
    if (Files.exists(outputDir) && !Files.isDirectory(outputDir)) {
      throw new IllegalArgumentException("Output path exists and is not a directory: " + outputDir);
    }
    Path resolvedOutput = resolveRealOrNormalized(outputDir);
    Path resolvedCatalog = resolveRealOrNormalized(catalogPath);
    Path resolvedIndex = resolveRealOrNormalized(indexPath);

    rejectFileOverlap(resolvedOutput, resolvedCatalog, "catalog file");
    rejectFileOverlap(resolvedOutput, resolvedIndex, "search index file");
    if (resolvedCatalog.getParent() != null && resolvedOutput.equals(resolvedCatalog.getParent())) {
      throw new IllegalArgumentException(
          "Output directory must be a dedicated directory separate from the catalog directory: " + outputDir);
    }
    if (resolvedIndex.getParent() != null && resolvedOutput.equals(resolvedIndex.getParent())) {
      throw new IllegalArgumentException(
          "Output directory must be a dedicated directory separate from the search index directory: " + outputDir);
    }
    if (queryListPath != null) {
      Path resolvedQueries = resolveRealOrNormalized(queryListPath);
      rejectFileOverlap(resolvedOutput, resolvedQueries, "query list file");
    }
    for (SnapshotWatch snapshot : snapshots) {
      Path resolvedSnap = resolveRealOrNormalized(snapshot.path());
      rejectFileOverlap(resolvedOutput, resolvedSnap, "snapshot file for " + snapshot.acronym());
    }
    // Reject pointing output at an existing terminology store root containing catalog/index files.
    if (Files.exists(resolvedOutput.resolve("catalog.sqlite"))
        || Files.exists(resolvedOutput.resolve("search-index.sqlite"))) {
      throw new IllegalArgumentException(
          "Output directory contains catalog.sqlite or search-index.sqlite; use a dedicated destination: " + outputDir);
    }
  }

  static void rejectFileOverlap(Path resolvedOutput, Path resolvedInput, String description) {
    if (resolvedOutput.equals(resolvedInput)
        || resolvedInput.startsWith(resolvedOutput)
        || resolvedOutput.startsWith(resolvedInput)) {
      throw new IllegalArgumentException(
          "Unsafe overlap between output directory (" + resolvedOutput + ") and " + description + " (" + resolvedInput + ")");
    }
  }

  static Path resolveRealOrNormalized(Path path) throws IOException {
    Path abs = path.toAbsolutePath().normalize();
    if (Files.exists(abs)) {
      return abs.toRealPath();
    }
    List<Path> tail = new ArrayList<>();
    Path cur = abs;
    while (cur != null && !Files.exists(cur)) {
      Path fileName = cur.getFileName();
      if (fileName != null) {
        tail.add(fileName);
      }
      cur = cur.getParent();
    }
    Path base = cur == null ? abs : cur.toRealPath();
    for (int i = tail.size() - 1; i >= 0; i--) {
      base = base.resolve(tail.get(i));
    }
    return base.normalize();
  }

  static void verifyExistingGenerationMatches(Path existingDir, Manifest expected, byte[] expectedManifestBytes)
      throws IOException {
    Path existingArtifact = existingDir.resolve(GroupedSuggestionsContract.ARTIFACT_FILE);
    Path existingManifest = existingDir.resolve(GroupedSuggestionsContract.MANIFEST_FILE);
    if (!Files.isRegularFile(existingArtifact) || !Files.isRegularFile(existingManifest)) {
      throw new IOException("Existing generation directory is incomplete: " + existingDir);
    }
    String existingSha = ServingContextFingerprint.sha256File(existingArtifact);
    byte[] existingManifestBytes = Files.readAllBytes(existingManifest);
    if (!expected.artifactSha256().equals(existingSha)
        || !java.util.Arrays.equals(expectedManifestBytes, existingManifestBytes)) {
      throw new IOException("Existing generation directory disagrees with reproducible build output: " + existingDir);
    }
  }

  static void moveDirectoryAtomically(Path source, Path target) throws IOException {
    try {
      Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(source, target);
    }
  }

  static void publishPointerAtomically(Path stagingRoot, Path currentPointer, String generationId)
      throws IOException {
    Path tmpPointer = stagingRoot.resolve("CURRENT." + UUID.randomUUID() + ".tmp");
    byte[] content = (generationId + "\n").getBytes(StandardCharsets.UTF_8);
    try {
      try (FileChannel channel = FileChannel.open(tmpPointer,
          StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        ByteBuffer buf = ByteBuffer.wrap(content);
        while (buf.hasRemaining()) {
          channel.write(buf);
        }
        channel.force(true);
      }
      try {
        Files.move(tmpPointer, currentPointer, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmpPointer, currentPointer, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(tmpPointer);
    }
  }

  static void deleteRecursivelyQuietly(Path dir) {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    } catch (IOException ignored) {
      // Best-effort cleanup of failed staging directory.
    }
  }

  private record SourceKey(String system, String acronym) {}

  private record PreparedInputs(
      int rawLines,
      int blankLines,
      int duplicateInputs,
      int excludedInvalid,
      List<String> sortedQueries,
      String inputListSha256) {}

  private record BuildOutcome(String generationId, String payloadDigest, BuildCounters counters) {}

  record EvaluatedQuery(
      @Nullable String unsupportedReason,
      List<byte[]> classBlobs25,
      List<byte[]> branchBlobs25,
      List<byte[]> classBlobs10,
      List<byte[]> branchBlobs10,
      long primaryMembers,
      long totalBlobBytes) {
    static EvaluatedQuery unsupported(String reason) {
      return new EvaluatedQuery(reason, List.of(), List.of(), List.of(), List.of(), 0, 0);
    }
  }
}
