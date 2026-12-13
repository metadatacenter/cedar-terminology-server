package org.metadatacenter.terms;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.refresh.RefreshManager;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One consistent, short-lived report for the inventory and its drill-downs. No remote calls. */
public final class TerminologyMonitor {
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record TerminologyReport(String measuredAt, boolean indexAvailable, long indexedTerms,
      List<String> indexOnly, List<String> uncataloguedRoutes, List<TerminologyAttempt> failedIngests,
      @Nullable String lastSuccess, TerminologyStorage storage, List<TerminologySource> sources,
      boolean refreshEnabled, Map<String, RefreshManager.TerminologyCheck> checks) {
    public TerminologyReport withChecks(RefreshManager manager) {
      return new TerminologyReport(measuredAt, indexAvailable, indexedTerms, indexOnly, uncataloguedRoutes,
          failedIngests, lastSuccess, storage, sources, true, manager.statuses());
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record TerminologySource(String acronym, @Nullable String name, String kind, @Nullable String authority,
      boolean search, boolean browse, int releases, int snapshots, long bytes, int missingFiles,
      @Nullable String currentId, @Nullable String version, @Nullable String releasedAt,
      @Nullable String lastSnapshot, @Nullable String lastSuccess, @Nullable String lastAttempt,
      @Nullable String indexedId, @Nullable String indexedAt, @Nullable Long terms) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record TerminologyAttempt(String acronym, String completedAt, @Nullable String errorType) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record TerminologySnapshot(String versionId, @Nullable String version, @Nullable String authority,
      @Nullable String releasedAt, String ingestedAt, boolean current, @Nullable Integer classes,
      @Nullable Integer edges, @Nullable Long bytes) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record TerminologyEvent(String kind, String status, @Nullable String completedAt,
      @Nullable String retrievedAt, @Nullable String versionId, @Nullable String errorType) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record TerminologyHistory(String acronym, List<TerminologySnapshot> snapshots, List<TerminologyEvent> events) {}

  private final CatalogStore catalog;
  private final @Nullable SearchIndexStore index;
  private final Set<String> search;
  private final Set<String> browse;
  private final Path catalogFile;
  private final @Nullable Path indexFile;
  private final Path telemetryFile;
  private final Clock clock;
  private record Measurement(Instant expires, TerminologyReport report, Map<String, List<TerminologySnapshot>> versions) {}
  private @Nullable Measurement cached;

  public TerminologyMonitor(CatalogStore catalog, @Nullable SearchIndexStore index, Set<String> search,
      Set<String> browse, Path catalogFile, @Nullable Path indexFile, Path telemetryFile, Clock clock) {
    this.catalog = catalog;
    this.index = index;
    this.search = Set.copyOf(search);
    this.browse = browse.isEmpty() ? this.search : Set.copyOf(browse);
    this.catalogFile = catalogFile.toAbsolutePath().normalize();
    this.indexFile = indexFile;
    this.telemetryFile = telemetryFile;
    this.clock = clock;
  }

  public TerminologyReport report() throws SQLException {
    return measurement().report();
  }

  public @Nullable TerminologyHistory history(String acronym) throws SQLException {
    var versions = measurement().versions().get(acronym);
    if (versions == null) return null;
    // Never expose local paths, raw download URLs or arbitrary exception messages.
    var events = catalog.ingestHistory(acronym).stream()
        .map(e -> new TerminologyEvent(e.kind(), e.status(), e.completedAt(), e.retrievedAt(), e.versionId(), e.errorType()))
        .toList();
    return new TerminologyHistory(acronym, versions, events);
  }

  private synchronized Measurement measurement() throws SQLException {
    Instant now = clock.instant();
    if (cached != null && now.isBefore(cached.expires())) return cached;

    var metadata = new HashMap<String, CatalogStore.OntologyRankingMetadata>();
    for (var row : catalog.listOntologyRankingMetadata()) metadata.put(row.acronym(), row);
    var inventory = catalog.snapshotInventory();
    var indexed = index == null ? new LinkedHashMap<String, SearchIndexStore.IndexEntry>() : index.indexInventory();
    long terms = indexed.values().stream().mapToLong(SearchIndexStore.IndexEntry::terms).sum();
    var routes = new java.util.TreeSet<>(search);
    routes.addAll(browse);
    routes.removeAll(metadata.keySet());

    Map<String, CatalogStore.Retrieval> attempts = new LinkedHashMap<>();
    Map<String, String> successes = new LinkedHashMap<>();
    for (var event : catalog.retrievals()) {
      attempts.putIfAbsent(event.acronym(), event);
      if ("succeeded".equals(event.status())) successes.putIfAbsent(event.acronym(), event.completedAt());
    }
    var failures = attempts.values().stream().filter(e -> "failed".equals(e.status()))
        .map(e -> new TerminologyAttempt(e.acronym(), e.completedAt(), e.errorType())).toList();

    var storage = new TerminologyStorage.Collector();
    var sources = new ArrayList<TerminologySource>();
    var versions = new HashMap<String, List<TerminologySnapshot>>();
    for (var info : catalog.listOntologies()) {
      String key = info.acronym();
      var meta = metadata.get(key);
      var entry = indexed.remove(key);
      // Both lists read ontology_source; one added between the two reads is reported next time.
      if (meta == null) continue;
      var snapshots = new ArrayList<TerminologySnapshot>();
      var releases = new HashSet<String>();
      String lastSnapshot = null;
      CatalogStore.SnapshotInfo current = null;
      long bytes = 0;
      int missing = 0;
      for (var row : inventory.getOrDefault(key, List.of())) {
        var s = row.snapshot();
        releases.add(s.fileHash());
        if (row.current()) current = s;
        if (lastSnapshot == null || s.ingestedAt().compareTo(lastSnapshot) > 0) lastSnapshot = s.ingestedAt();
        Long size = storage.snapshot(s.filePath());
        if (size == null) missing++;
        else bytes += size;
        snapshots.add(new TerminologySnapshot(s.versionId(), s.declaredVersion(), row.backend(), s.releasedAt(),
            s.ingestedAt(), row.current(), s.classCount(), s.edgeCount(), size));
      }
      versions.put(key, List.copyOf(snapshots));
      sources.add(new TerminologySource(key, info.name(), meta.kind(), meta.backend(), search.contains(key),
          browse.contains(key), releases.size(), snapshots.size(), bytes, missing,
          current == null ? null : current.versionId(), current == null ? null : current.declaredVersion(),
          meta.releasedAt(), lastSnapshot, successes.get(key), attempts.containsKey(key) ? attempts.get(key).status() : null,
          entry == null ? null : entry.versionId(), entry == null ? null : entry.indexedAt(),
          entry == null ? null : entry.terms()));
    }
    var report = new TerminologyReport(now.toString(), index != null, terms, List.copyOf(indexed.keySet()),
        List.copyOf(routes), failures, successes.values().stream().findFirst().orElse(null),
        storage.measure(catalogFile, indexFile, telemetryFile), List.copyOf(sources), false, Map.of());
    cached = new Measurement(now.plusSeconds(300), report, versions);
    return cached;
  }
}
