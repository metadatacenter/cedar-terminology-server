package org.metadatacenter.terms.ingest;

import java.io.InputStream;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.TagHistory;
import org.jspecify.annotations.Nullable;

/**
 * Offline enrichment of the same ontology snapshot model. Existing pinned files are never modified.
 */
public final class PropertyBackfillJob {
  static String sha256(Path file) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    // retainByHash compresses originally plain downloads as <source-hash>.gz. A .raw file
    // instead holds an already-compressed download, whose compressed bytes were hashed.
    try (InputStream original = Files.newInputStream(file);
        InputStream in =
            file.getFileName().toString().endsWith(".gz")
                ? new java.util.zip.GZIPInputStream(original)
                : original) {
      byte[] b = new byte[65536];
      int n;
      while ((n = in.read(b)) != -1) md.update(b, 0, n);
    }
    return HexFormat.of().formatHex(md.digest());
  }

  /**
   * The retained download named for {@code hash} that verifies against it ({@link IngestJob#verifyRetainedArchive}),
   * or null.
   */
  static @Nullable Path raw(Path directory, String hash) throws Exception {
    if (hash == null || !Files.isDirectory(directory)) return null;
    try (var files = Files.list(directory)) {
      for (Path p :
          files
              .filter(Files::isRegularFile)
              .filter(
                  p -> !p.toString().contains(".expanded") && !p.toString().contains(".stripped"))
              .sorted()
              .toList()) {
        if (!p.getFileName().toString().startsWith(hash)) continue;
        try {
          IngestJob.verifyRetainedArchive(p, hash, null);
          return p;
        } catch (java.io.IOException otherBytes) {
          // Named for the release, holding other bytes: never used.
        }
      }
    }
    return null;
  }

  public static String enrich(CatalogStore catalog, CatalogStore.SnapshotInfo old, Path raw)
      throws Exception {
    String startedAt = Instant.now().toString();
    String sys = old.sourceSystem();
    IngestJob.VerifiedArchive archive;
    try {
      archive = IngestJob.verifyRetainedArchive(raw, old.fileHash(), null);
    } catch (java.io.IOException otherBytes) {
      throw new IllegalArgumentException("Archive hash does not match the catalog release", otherBytes);
    }
    Path base = catalog.baseDir().orElseThrow();
    Path original = base.resolve(old.filePath());
    if (!Files.isRegularFile(original))
      throw new IllegalArgumentException("Snapshot file missing: " + original);
    try (SnapshotStore preflight = SnapshotStore.openForRead(original.toString())) {
      if (!preflight.isNonEmptyRelease()) {
        throw new IllegalArgumentException("Snapshot holds no concepts or properties: " + original);
      }
      String actual = preflight.normalizedContentHash(true);
      if (!actual.equals(old.versionId())) {
        throw new IllegalArgumentException("Snapshot hashes to " + actual + ", not to catalog version_id "
            + old.versionId());
      }
    }
    Path temp = Files.createTempFile(original.getParent(), "property-enrichment-", ".sqlite.tmp");
    try {
      Files.copy(original, temp, StandardCopyOption.REPLACE_EXISTING);
      String version;
      try (SnapshotStore snapshot = SnapshotStore.openFile(temp.toString())) {
        snapshot.initSchema();
        // Relative IRIs resolve against the base the release was extracted under, not the archive's file name.
        String documentIri =
            DocumentBase.forReplay(snapshot, sys, old.acronym(), old.fileHash()).documentIri();
        snapshot
            .properties()
            .write(
                new PropertyExtractor()
                    .extract(IngestJob.stripOboImports(archive.expanded()), documentIri));
        snapshot.setMeta("properties_from_version", old.versionId());
        // The enriched release is a new snapshot, so its identity is computed in the current canonical form.
        snapshot.selectContentFormat(SnapshotStore.CURRENT_CONTENT_FORMAT);
        version = snapshot.normalizedContentHash(true);
      }
      Path enriched = original.resolveSibling(version + ".sqlite");
      // Use the same writer reservation as ingestion and orphan cleanup.
      catalog.inSnapshotTransaction(
          () -> {
            var existing = catalog.resolveVersion(sys, old.acronym(), version);
            if (existing.isPresent()) {
              Path held = base.resolve(existing.get().requireFilePath());
              if (!Files.isRegularFile(held))
                throw new java.io.IOException("Existing enriched snapshot is missing; restore it first");
              try (SnapshotStore reused = SnapshotStore.openForRead(held.toString())) {
                if (!reused.isNonEmptyRelease() || !version.equals(reused.normalizedContentHash(true))
                    || !reused.damagedNotationMaps().isEmpty()) {
                  throw new java.io.IOException("Invalid registered property destination " + held);
                }
              }
            } else {
              if (Files.exists(enriched))
                throw new java.io.IOException("Unregistered property destination requires review: " + enriched);
              Files.move(temp, enriched, StandardCopyOption.ATOMIC_MOVE);
            }
            var provenance = catalog.snapshotProvenance(old.versionId(), sys, old.acronym())
                .orElse(new CatalogStore.SnapshotProvenance(null, null, null));
            catalog.addSnapshot(
                new CatalogStore.SnapshotInfo(
                    version,
                    old.acronym(),
                    old.declaredVersion(),
                    old.releasedAt(),
                    Instant.now().toString(),
                    old.format(),
                    old.hierarchyStatus(),
                    old.classCount(),
                    old.edgeCount(),
                    base.relativize(enriched).toString(),
                    old.fileHash(),
                    old.licenseTier(),
                    sys), provenance);
            catalog.recordPropertyEnrichment(sys, old.acronym(), old.versionId(), version);
            var current = catalog.resolveLatest(sys, old.acronym());
            if (current.isPresent() && current.get().versionId().equals(old.versionId()))
              catalog.setTag(sys, old.acronym(), CatalogStore.TAG_LATEST, version,
                  TagHistory.Reason.PROPERTY_BACKFILL);
            catalog.recordIngestEvent(new CatalogStore.IngestEvent(UUID.randomUUID().toString(),
                old.acronym(), version, "reextract", "succeeded", provenance.backend(),
                provenance.submissionId(), old.declaredVersion(), old.releasedAt(), provenance.sourceDate(),
                startedAt, null, Instant.now().toString(), base.relativize(raw.toAbsolutePath()).toString(),
                old.fileHash(), null, sys));
          });
      return version;
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length < 1)
      throw new IllegalArgumentException(
          "Usage: PropertyBackfillJob catalog.sqlite [--apply] [ACRONYM | SYSTEM:ACRONYM ...]");
    boolean apply = Arrays.asList(args).contains("--apply");
    Set<String> only = new HashSet<>(Arrays.asList(args).subList(1, args.length));
    only.remove("--apply");
    Path catalogPath = Path.of(args[0]).toAbsolutePath();
    int found = 0, missing = 0, done = 0, skipped = 0, failed = 0;
    if (!Files.isRegularFile(catalogPath))
      throw new IllegalArgumentException("Catalog missing: " + catalogPath);
    // An applying run registers snapshots, moves tags and records events, so it needs the writing
    // open. A report reads only.
    try (CatalogStore catalog =
        apply
            ? CatalogStore.openFile(catalogPath.toString())
            : CatalogStore.openForRead(catalogPath.toString())) {
      if (apply) catalog.setBusyTimeoutMillis(60_000); // wait out a live server's brief read locks
      for (CatalogStore.OntologyInfo ontology : catalog.listOntologies()) {
        String acronym = ontology.acronym();
        String sys = ontology.sourceSystem();
        if (!IngestJob.selects(only, ontology.key())) continue;
        // Materialize before writing: enriched versions must not be processed again in this run.
        for (CatalogStore.SnapshotInfo snapshot : catalog.listSnapshots(sys, acronym)) {
          try {
            if (catalog.propertyEnrichment(sys, acronym, snapshot.versionId()).isPresent()) {
              skipped++;
              continue;
            }
            Path file = IngestFiles.directoryOf(catalogPath).resolve(snapshot.filePath());
            if (!Files.isRegularFile(file))
              throw new IllegalArgumentException("Snapshot file missing: " + file);
            try (SnapshotStore existing = SnapshotStore.openForRead(file.toString())) {
              if (existing.properties().available()) {
                skipped++;
                continue;
              }
            }
            Path raw =
                raw(
                    IngestJob.ontologyDirectory(IngestFiles.directoryOf(catalogPath).resolve("snapshots"), sys,
                        acronym).resolve("raw"),
                    snapshot.fileHash());
            if (raw == null) {
              missing++;
              System.out.println("MISSING\t" + ontology.key().format() + "\t" + snapshot.versionId());
              continue;
            }
            found++;
            if (!apply) {
              System.out.println("AVAILABLE\t" + ontology.key().format() + "\t" + snapshot.versionId());
              continue;
            }
            String version = enrich(catalog, snapshot, raw);
            done++;
            System.out.println("STORED\t" + ontology.key().format() + "\t" + snapshot.versionId() + "\t" + version);
          } catch (Exception e) {
            failed++;
            System.err.println("FAILED\t" + ontology.key().format() + "\t" + snapshot.versionId() + "\t" + e);
          }
        }
      }
    }
    System.out.printf(
        "SUMMARY available=%d missing=%d stored=%d skipped=%d failed=%d%n",
        found, missing, done, skipped, failed);
    if (failed > 0 || (apply && missing > 0)) System.exit(1);
  }
}
