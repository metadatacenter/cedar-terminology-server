package org.metadatacenter.terms.ingest;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Measurement for the hash-basis decision (TERMINOLOGY-ROADMAP, "The Model"), read-only. For every snapshot of the
 * chosen sources it computes the normalized content hash, structure-only and structure with labels, beside the
 * snapshot's raw identity, and reports where they diverge.
 *
 * <p>The raw identity of a download is the SHA-256 of its bytes: a snapshot's {@code file_hash}, and the
 * {@code raw_file_hash} of each successful ingest event that observed it. A snapshot's {@code version_id} is no raw
 * identity: since the cutover to content identity it is the normalized content hash itself, so counting distinct
 * version ids measures nothing about the bytes. Downloads with the same content are one snapshot row, and the
 * downloads after the first appear only in the ingest history, which is why both are read.
 *
 * <p>Two questions it answers:
 * <ul>
 *   <li><b>Does raw-byte identity over-split?</b> Distinct downloads that share a normalized hash are byte-different
 *       but content-identical, such as a re-serialization from OBO to OWL. Raw identity would count them as two
 *       releases; content identity counts one.</li>
 *   <li><b>How much do labels and replacement pointers move on their own?</b> The gap between the count of distinct
 *       structure-only hashes ({@code normalizedContentHashV2(false)}) and distinct full hashes
 *       ({@code normalizedContentHashV2(true)}) is the number of states that differ only in the fields excluded by
 *       structure-only mode: preferred labels ({@code pref_label}), replacement pointers ({@code replaced_by}), and
 *       for {@code content_hash_all_names} snapshots, auxiliary names in the {@code label} table.</li>
 * </ul>
 * It also counts snapshots whose recomputed full hash differs from the stored version id.
 *
 * <p>Usage: {@code ContentHashReport <catalogPath> [acronym | system:acronym ...]}. With none, every source with more
 * than one snapshot is reported.
 */
public final class ContentHashReport {

  public static void main(String[] args) throws Exception {
    if (args.length < 1) {
      System.err.println("Usage: ContentHashReport <catalogPath> [acronym | system:acronym ...]");
      System.exit(2);
    }
    Path catalogPath = Path.of(args[0]);
    java.util.Set<String> only = new java.util.HashSet<>(java.util.Arrays.asList(args).subList(1, args.length));

    try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString())) {
      java.util.Optional<Path> base = catalog.baseDir();
      List<SourceKey> sources = new ArrayList<>();
      for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
        List<CatalogStore.SnapshotInfo> snaps = catalog.listSnapshots(o.sourceSystem(), o.acronym());
        boolean wanted = only.isEmpty() ? snaps.size() > 1 : IngestJob.selects(only, o.key());
        if (wanted) {
          sources.add(o.key());
        }
      }

      System.out.printf("%-20s %5s %5s %6s %6s %6s %5s %5s   %s%n",
          "SOURCE", "vers", "raw", "stored", "struct", "full", "merge", "drift", "note");
      long totVers = 0, totOverSplit = 0, totDrift = 0;
      for (SourceKey source : sources) {
        List<CatalogStore.SnapshotInfo> snaps = catalog.listSnapshots(source.sourceSystem(), source.acronym());
        java.util.Set<String> raw = new java.util.HashSet<>();
        java.util.Set<String> stored = new java.util.HashSet<>();
        java.util.Set<String> byStruct = new java.util.HashSet<>();
        Map<String, java.util.Set<String>> rawByFull = new LinkedHashMap<>();
        int failed = 0, drift = 0;
        Map<String, java.util.Set<String>> observed = new LinkedHashMap<>();
        for (CatalogStore.IngestEvent e : catalog.ingestHistory(source.sourceSystem(), source.acronym())) {
          if (e.versionId() != null && e.rawFileHash() != null && !"failed".equals(e.status())) {
            observed.computeIfAbsent(e.versionId(), k -> new java.util.HashSet<>()).add(e.rawFileHash());
          }
        }
        for (CatalogStore.SnapshotInfo s : snaps) {
          java.util.Set<String> downloads = new java.util.HashSet<>(observed.getOrDefault(s.versionId(), Set.of()));
          downloads.add(s.fileHash());
          raw.addAll(downloads);
          stored.add(s.versionId());
          String path = s.requireFilePath();
          Path file = base.map(b -> b.resolve(path)).orElse(Path.of(path));
          try (SnapshotStore store = SnapshotStore.openForRead(file.toString())) {
            // The partitions are computed in one canonical form, so a release identified in the original form and
            // its cutover copy in the current form fall into the same group. Drift compares each snapshot with its
            // stored identity in the form its metadata names.
            byStruct.add(store.normalizedContentHashV2(false));
            String full = store.normalizedContentHashV2(true);
            rawByFull.computeIfAbsent(full, k -> new java.util.HashSet<>()).addAll(downloads);
            String recomputed = SnapshotStore.CONTENT_FORMAT_V2.equals(store.contentFormat()) ? full
                : store.normalizedContentHash(true);
            if (!recomputed.equals(s.versionId())) {
              drift++;
            }
          } catch (Exception e) {
            failed++;
          }
        }
        // Over-split: distinct downloads that share one full content hash. Each group of n downloads would merge
        // n - 1 of them away.
        int mergeAway = rawByFull.values().stream().mapToInt(g -> g.size() - 1).sum();
        List<String> notes = new ArrayList<>();
        if (mergeAway > 0) notes.add(mergeAway + " download(s) re-serialize another");
        if (drift > 0) notes.add(drift + " recomputed hash(es) differ from the stored version id");
        if (failed > 0) notes.add(failed + " snapshot(s) unreadable");
        System.out.printf("%-20s %5d %5d %6d %6d %6d %5d %5d   %s%n",
            source.format(), snaps.size(), raw.size(), stored.size(), byStruct.size(), rawByFull.size(), mergeAway,
            drift, String.join("; ", notes));
        totVers += snaps.size();
        totOverSplit += mergeAway;
        totDrift += drift;
      }
      System.out.printf("%nTotals: %d snapshots across %d ontologies; %d downloads that normalized (full) identity "
          + "merges; %d recomputed hashes that differ from the stored version id.%n", totVers, sources.size(),
          totOverSplit, totDrift);
      System.out.println("Columns: raw=distinct downloads, by file_hash and ingest raw_file_hash; stored=distinct "
          + "version_ids; struct=distinct structure-only hashes (omitting pref_label, replaced_by, and "
          + "content_hash_all_names auxiliary names); full=distinct full normalized content hashes. "
          + "full-struct = states differing only in preferred labels, replacement pointers, or opted-in auxiliary names.");
    }
  }

  private ContentHashReport() {}
}
