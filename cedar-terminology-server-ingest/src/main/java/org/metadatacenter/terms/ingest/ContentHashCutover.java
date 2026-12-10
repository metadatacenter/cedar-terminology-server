package org.metadatacenter.terms.ingest;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Cuts snapshot identity over from the raw-file hash to the normalized content hash
 * (VERSIONING-ROADMAP "The Model" §4.3), computed from the snapshots already on disk — no re-download.
 *
 * For every snapshot it computes {@code normalizedContentHash(includeLabels=true)} and groups an
 * ontology's snapshots by that hash. A group with more than one snapshot is a set of
 * byte-different-but-content-identical uploads (e.g. a same-day re-upload); one survives and the
 * rest are merged away. The surviving row (and any tag) takes the content hash; the raw hash stays
 * in {@code file_hash} as provenance and files keep their names ({@code file_path} is authoritative).
 * A merged-away snapshot's now-orphaned file is deleted.
 *
 * Default is a dry run (report only). Pass {@code --apply} to perform it. Because this is
 * identity-level and merges rows, back up the catalog before {@code --apply}.
 *
 * Usage: {@code ContentHashCutover <catalogPath> [--apply]}.
 */
public final class ContentHashCutover {

  private record Snap(String acronym, String oldVid, @Nullable String released, boolean isLatest,
                      @Nullable String filePath, String content) {}

  public static void main(String[] args) throws Exception {
    if (args.length < 1) {
      System.err.println("Usage: ContentHashCutover <catalogPath> [--apply]");
      System.exit(2);
    }
    Path catalogPath = Path.of(args[0]);
    boolean apply = args.length > 1 && "--apply".equals(args[1]);

    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      // Compute content hashes and note which snapshot each ontology's latest tag points at.
      List<Snap> all = new ArrayList<>();
      int unreadable = 0;
      for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
        String latestVid = catalog.resolveLatest(o.acronym())
            .map(CatalogStore.SnapshotInfo::versionId).orElse(null);
        for (CatalogStore.SnapshotInfo s : catalog.listSnapshots(o.acronym())) {
          try (SnapshotStore store = SnapshotStore.openFile(s.requireFilePath())) {
            all.add(new Snap(s.acronym(), s.versionId(), s.releasedAt(),
                s.versionId().equals(latestVid), s.filePath(), store.normalizedContentHash(true)));
          } catch (Exception e) {
            unreadable++;
            System.out.printf("SKIP %s %s: unreadable (%s)%n", s.acronym(), s.versionId(), e.getMessage());
          }
        }
      }

      // Group by (acronym, content); pick a survivor per group; build the remap + the loser files.
      Map<String, List<Snap>> groups = new LinkedHashMap<>();
      for (Snap s : all) {
        groups.computeIfAbsent(s.acronym() + "\0" + s.content(), k -> new ArrayList<>()).add(s);
      }
      List<CatalogStore.VersionRemap> remaps = new ArrayList<>();
      List<String> loserFiles = new ArrayList<>();
      int merges = 0;
      for (List<Snap> group : groups.values()) {
        Snap survivor = group.stream()
            .max((a, b) -> {
              if (a.isLatest() != b.isLatest()) return a.isLatest() ? 1 : -1;     // prefer the latest-tagged
              int byDate = nullSafe(a.released()).compareTo(nullSafe(b.released())); // else the newest
              return byDate != 0 ? byDate : b.oldVid().compareTo(a.oldVid());        // else deterministic
            })
            .orElseThrow();
        String content = survivor.content();
        for (Snap s : group) {
          boolean keep = s == survivor;
          remaps.add(new CatalogStore.VersionRemap(s.acronym(), s.oldVid(), content, keep));
          if (!keep) {
            merges++;
            loserFiles.add(s.filePath());
          }
        }
      }

      long changed = remaps.stream().filter(r -> !r.newVersionId().equals(r.oldVersionId())).count();
      System.out.printf("%nPlan: %d snapshots; %d version_ids change; %d merged-away duplicates; "
          + "%d unreadable.%n", all.size(), changed, merges, unreadable);
      for (CatalogStore.VersionRemap r : remaps) {
        if (!r.keep()) {
          System.out.printf("  MERGE %-14s %s -> %s (drop duplicate)%n",
              r.acronym(), r.oldVersionId().substring(0, 12), r.newVersionId().substring(0, 12));
        }
      }

      if (!apply) {
        System.out.println("\nDry run. Re-run with --apply to perform the cutover (back up the catalog first).");
        return;
      }

      catalog.cutoverToContentHash(remaps);
      int filesDeleted = 0;
      for (String f : loserFiles) {
        try {
          if (Files.deleteIfExists(Path.of(f))) {
            filesDeleted++;
          }
        } catch (Exception e) {
          System.out.printf("  (could not delete orphaned file %s: %s)%n", f, e.getMessage());
        }
      }
      System.out.printf("%nApplied: %d version_ids rewritten to their content hash; %d duplicates "
          + "merged; %d orphaned files deleted.%n", changed, merges, filesDeleted);
    }
  }

  private static String nullSafe(@Nullable String s) {
    return s == null ? "" : s;
  }

  private ContentHashCutover() {}
}
