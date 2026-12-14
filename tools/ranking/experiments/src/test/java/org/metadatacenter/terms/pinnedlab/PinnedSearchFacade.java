package org.metadatacenter.terms.pinnedlab;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.TermFoldComparator;
import org.metadatacenter.terms.store.TermIdentifiers;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Self-contained pinned-release facade mirroring the exact pinned behaviors of
 * {@code CatalogSnapshotProvider}, {@code VersionAwareSearchService.snapshotPage},
 * {@code TermIdentifiers}, and {@code TermMembershipVerifier} (branch root vs search distinction,
 * no fallback to {@code latest}, exact identifier precedence across pages, multilingual display
 * labels, tie-break ranking, and pagination).
 */
public final class PinnedSearchFacade {

  public static final int COUNT_CAP = 1000;

  public record PinnedHit(
      String sourceAcronym,
      String versionId,
      String authority,
      String termIri,
      String displayLabel,
      String matchType,
      boolean obsolete,
      boolean hasChildren,
      int descendantCount,
      List<String> matchedLabels
  ) {}

  public record PinnedPage(
      String status,
      String versionId,
      String authority,
      int totalCount,
      boolean countCapped,
      int offset,
      int limit,
      List<PinnedHit> hits
  ) {}

  public record MembershipVerdict(String status, String reason, String versionId) {}

  private PinnedSearchFacade() {}

  /**
   * Resolves an explicit pinned release from {@link CatalogStore} without EVER falling back to {@code latest}.
   */
  public static Optional<CatalogStore.SnapshotInfo> resolvePinnedExact(
      CatalogStore catalog, String acronym, String pinnedVersionId, String expectedAuthority) throws SQLException {
    if (pinnedVersionId == null || pinnedVersionId.isBlank()
        || CatalogStore.TAG_LATEST.equalsIgnoreCase(pinnedVersionId)) {
      throw new IllegalArgumentException("Expected an explicit pinned versionId, not latest");
    }
    Optional<CatalogStore.SnapshotInfo> info = catalog.resolveVersion(acronym, pinnedVersionId);
    if (info.isEmpty()) return Optional.empty();
    if (expectedAuthority != null && !expectedAuthority.isBlank()) {
      String backend = catalog.snapshotProvenance(info.get().versionId(), acronym)
          .map(CatalogStore.SnapshotProvenance::backend).orElse(null);
      if (backend != null && !expectedAuthority.equalsIgnoreCase(backend)) {
        return Optional.empty();
      }
    }
    return info;
  }

  /**
   * Mirrors {@code VersionAwareSearchService.snapshotPage} for one pinned release using either
   * unmodified {@link SnapshotStore} or {@link AcceleratedSnapshotReader}, preserving exact identifier
   * precedence ({@link TermIdentifiers#exactIris}), multilingual display re-labeling, tie-breaking
   * via {@link TermFoldComparator}, and pagination caps.
   */
  public static PinnedPage searchPinnedPage(
      CatalogStore catalog,
      String acronym,
      String pinnedVersionId,
      String authority,
      String query,
      boolean branches,
      String lang,
      int offset,
      int limit,
      boolean rankingEnabled,
      StrategyKind strategy,
      Path auxDir,
      AuxBuildConfig config
  ) throws SQLException {
    Optional<CatalogStore.SnapshotInfo> resolved = resolvePinnedExact(catalog, acronym, pinnedVersionId, authority);
    if (resolved.isEmpty()) {
      return new PinnedPage("versionNotHeld", null, null, 0, false, offset, limit, List.of());
    }
    CatalogStore.SnapshotInfo snap = resolved.get();
    Path snapPath = Path.of(snap.requireFilePath());
    String snapAuthority = catalog.snapshotProvenance(snap.versionId(), acronym)
        .map(CatalogStore.SnapshotProvenance::backend).orElse("bioportal");

    List<SnapshotStore.Concept> found;
    try (SnapshotStore metaStore = SnapshotStore.openForRead(snapPath.toString())) {
      if (strategy.usesCustomAux()) {
        AuxIdentity id = new AuxIdentity(snapAuthority, acronym, snap.versionId(), strategy, AuxIdentity.CURRENT_SCHEMA_VERSION);
        try (AcceleratedSnapshotReader acc = AcceleratedSnapshotReader.open(snapPath, auxDir, id, config, false)) {
          found = branches ? acc.searchBranchesByLabel(query, false, COUNT_CAP + 1)
              : acc.searchByLabel(query, false, COUNT_CAP);
        }
      } else {
        found = branches ? metaStore.searchBranchesByLabel(query, false, COUNT_CAP + 1)
            : metaStore.searchByLabel(query, false, COUNT_CAP);
      }

      boolean truncated = found.size() > COUNT_CAP;
      var exactIris = TermIdentifiers.exactIris(query);
      record MatchRow(SnapshotStore.Concept concept, String displayLabel, boolean identifier) {}

      List<MatchRow> rows = new ArrayList<>();
      for (var c : found.subList(0, Math.min(COUNT_CAP, found.size()))) {
        String shown = (lang == null || lang.isBlank())
            ? c.prefLabel()
            : metaStore.labelInLang(c.iri(), lang).orElse(c.prefLabel());
        rows.add(new MatchRow(c, shown, exactIris.contains(c.iri())));
      }

      int total = rows.size();
      int from = Math.min(offset, total);
      int to = Math.min(from + limit, total);
      boolean capped = branches ? truncated : total >= COUNT_CAP;
      if (from == to) {
        return new PinnedPage("local", snap.versionId(), snapAuthority, total, capped, offset, limit, List.of());
      }

      Comparator<MatchRow> identifierFirst = Comparator.comparing(MatchRow::identifier).reversed();
      String needle = query.toLowerCase(Locale.ROOT);
      if (rankingEnabled) {
        Comparator<MatchRow> order = identifierFirst
            .thenComparing(m -> m.concept().obsolete())
            .thenComparingInt(m -> labelRank(m.displayLabel(), needle))
            .thenComparingInt(m -> m.displayLabel() == null ? Integer.MAX_VALUE : m.displayLabel().length())
            .thenComparing(m -> m.displayLabel() == null ? "" : m.displayLabel().toLowerCase(Locale.ROOT));
        rows.sort(order);
        var ranking = catalog.loadRankingSnapshot();
        var fold = new TermFoldComparator(ranking, false, branches ? 0.06 : 0.12, branches ? 0.15 : 0.0);
        int start = from;
        while (start > 0 && order.compare(rows.get(start - 1), rows.get(start)) == 0) start--;
        while (start < to) {
          int end = start + 1;
          while (end < total && order.compare(rows.get(start), rows.get(end)) == 0) end++;
          if (end > start + 1) {
            List<MatchRow> tied = rows.subList(start, end);
            Map<MatchRow, TermFoldComparator.Candidate> ranks = new LinkedHashMap<>();
            for (var m : tied) {
              String iri = m.concept().iri();
              boolean direct = m.identifier() || matchedLabels(metaStore, iri, query, m.displayLabel()).isEmpty();
              String def = SnapshotStore.servedDefinition(metaStore.definitions(iri));
              ranks.put(m, new TermFoldComparator.Candidate(acronym, iri, m.concept().obsolete(),
                  direct ? 0 : 2, def != null && !def.isBlank(), branches ? metaStore.descendantCount(iri) : 0));
            }
            tied.sort(Comparator.comparing(m -> Objects.requireNonNull(ranks.get(m)), fold));
          }
          start = end;
        }
      } else {
        rows.sort(identifierFirst
            .thenComparing(m -> m.concept().obsolete())
            .thenComparingInt(m -> labelRank(m.displayLabel(), needle))
            .thenComparingInt(m -> m.displayLabel() == null ? Integer.MAX_VALUE : m.displayLabel().length())
            .thenComparing(m -> m.displayLabel() == null ? "" : m.displayLabel())
            .thenComparing(m -> m.concept().iri()));
      }

      List<PinnedHit> hits = new ArrayList<>();
      for (var m : rows.subList(from, to)) {
        String iri = m.concept().iri();
        List<String> matched = m.identifier() ? List.of() : matchedLabels(metaStore, iri, query, m.displayLabel());
        String matchType = m.identifier() ? "identifier" : matched.isEmpty() ? "termLabel" : "synonym";
        hits.add(new PinnedHit(acronym, snap.versionId(), snapAuthority, iri, m.displayLabel(),
            matchType, m.concept().obsolete(), m.concept().hasChildren(), metaStore.descendantCount(iri), matched));
      }
      return new PinnedPage("local", snap.versionId(), snapAuthority, total, capped, offset, limit, List.copyOf(hits));
    }
  }

  /**
   * Exact pinned branch membership check mirroring {@code TermMembershipVerifier.inBranch}:
   * NEVER consults any auxiliary text index, NEVER falls back to {@code latest}, and ACCEPTS
   * the branch root itself (unlike {@code searchByLabelUnderRoot}, which excludes the root!).
   */
  public static MembershipVerdict verifyPinnedBranchMembership(
      CatalogStore catalog,
      String acronym,
      String pinnedVersionId,
      String rootIri,
      String termIri,
      int maxDepth,
      boolean valueSetMode
  ) throws SQLException {
    Optional<CatalogStore.SnapshotInfo> resolved = resolvePinnedExact(catalog, acronym, pinnedVersionId, null);
    if (resolved.isEmpty()) {
      return new MembershipVerdict("unavailable", "pinnedVersionUnavailable", null);
    }
    CatalogStore.SnapshotInfo snap = resolved.get();
    try (SnapshotStore store = SnapshotStore.openForRead(snap.requireFilePath())) {
      if (!store.contains(rootIri)) {
        return new MembershipVerdict("unavailable", "branchRootAbsent", snap.versionId());
      }
      if (!store.contains(termIri)) {
        return new MembershipVerdict("failed", "termAbsent", snap.versionId());
      }
      if (rootIri.equals(termIri)) {
        // Value sets exclude the root node; ontology branches accept the root node in membership verification.
        return valueSetMode
            ? new MembershipVerdict("failed", "valueSetRootExcluded", snap.versionId())
            : new MembershipVerdict("passed", "branchRootAccepted", snap.versionId());
      }
      boolean admitted;
      int effectiveDepth = valueSetMode ? 1 : maxDepth;
      if (effectiveDepth <= 0) {
        admitted = store.subsumes(rootIri, termIri);
      } else {
        admitted = reachesRoot(store, rootIri, termIri, effectiveDepth);
      }
      return new MembershipVerdict(admitted ? "passed" : "failed",
          admitted ? "controlledTermVerified" : "controlledTermMembership", snap.versionId());
    }
  }

  private static boolean reachesRoot(SnapshotStore store, String root, String iri, int maxDepth) throws SQLException {
    Set<String> seen = new HashSet<>();
    List<String> level = List.of(iri);
    for (int d = 1; !level.isEmpty() && d <= maxDepth; d++) {
      List<String> next = new ArrayList<>();
      for (String node : level) {
        if (!seen.add(node)) continue;
        for (String parent : store.parents(node)) {
          if (root.equals(parent)) return true;
          if (!seen.contains(parent)) next.add(parent);
        }
      }
      level = next;
    }
    return false;
  }

  private static List<String> matchedLabels(SnapshotStore store, String iri, String query, String shown)
      throws SQLException {
    if (query.isEmpty() || (shown != null && shown.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT)))) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (var entry : store.matchingLabels(iri, query)) out.add(entry.value());
    return out;
  }

  private static int labelRank(String label, String needle) {
    if (label == null || needle.isEmpty()) return 3;
    String lower = label.toLowerCase(Locale.ROOT);
    if (lower.equals(needle)) return 0;
    if (lower.startsWith(needle)) return 1;
    return 2;
  }
}
