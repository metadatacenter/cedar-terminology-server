package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.TagHistory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Registers every release identified in the original canonical form again under its identity in the current form.
 *
 * <p>A release's {@code version_id} is the hash of its content in a canonical form. The original form framed values
 * with tabs and line feeds, so a value holding one of those could make two different releases frame alike; the
 * current form prefixes every value with its length. Before versioned terms are released, every snapshot the store
 * serves is given its identity in the current form, so every pin published from then on uses it.
 *
 * <p>The cutover never rewrites a snapshot. For each selected release identified in the original form it
 * <ol>
 *   <li>verifies that the stored snapshot still hashes to its {@code version_id} in the original form,</li>
 *   <li>copies the file, names the current form in the copy's metadata and records the version it was copied from,
 *       and checks that the copy hashes to the identity computed from the original,</li>
 *   <li>registers the copy under that identity with the original row's release facts, provenance, file hash and any
 *       identity frozen for it, records a {@code reextract} event, and moves {@code latest} to it when {@code latest}
 *       still names the original, all in one catalog transaction, and</li>
 *   <li>reads the registered copy back and verifies its identity, its form, its notation maps and its concept
 *       count.</li>
 * </ol>
 * The original row and file stay, so every pin already recorded resolves as before. A second run finds the copies
 * and changes nothing; the mapping it writes is identical. A release whose content an ingest has since registered in
 * the current form, as a re-ingest of an unchanged download does, is paired with that snapshot rather than copied,
 * once its content is shown to hash to both identities. A dry run computes the same mapping and writes nothing but
 * the mapping file.
 *
 * <p>The mapping is a JSON document, {@value #MAPPING_FORMAT}, with one entry per release in
 * {@code (sourceSystem, acronym, oldVersionId)} order: {@code sourceSystem}, {@code acronym}, {@code oldVersionId},
 * {@code newVersionId}, {@code fileHash} and {@code declaredVersion}. It records no time, so two runs over the same
 * catalog write the same bytes. Patching stored templates once from it moves their pins to the current form.
 */
public final class ContentFormatCutover {

  private static final Logger log = LoggerFactory.getLogger(ContentFormatCutover.class);

  /** The format of the mapping document. */
  static final String MAPPING_FORMAT = "CEDAR-content-cutover-v1";

  /** The metadata key a cutover copy records the version it was copied from under. */
  static final String META_FROM = "content_format_cutover_from";

  /** The metadata key a cutover copy records its separate conversion timestamp under. */
  static final String META_CUTOVER_AT = "content_format_cutover_at";

  /** Rewrite policy for format-equivalent v1 -> v2 cutover pairs eligible for automated pin rewrite. */
  public static final String POLICY_FORMAT_EQUIVALENT = "format_equivalent";

  /** Rewrite policy for pairs whose concept IRIs or re-extracted content require explicit migration review. */
  public static final String POLICY_REVIEW_REQUIRED = "review_required";

  /**
   * The kind of the ingest event a cutover records. The catalog admits {@code ingest}, {@code reextract} and
   * {@code legacy}; a cutover copy is a new snapshot derived from a held release, as a property enrichment is, and
   * the copy's {@value #META_FROM} metadata says which release it was copied from.
   */
  static final String EVENT_KIND = "reextract";

  /** One release's identities in the two forms, with explicit rewrite safety classification. */
  public record Entry(String sourceSystem, String acronym, String oldVersionId, String newVersionId, String fileHash,
                      @Nullable String declaredVersion, String rewritePolicy, @Nullable String reviewReason,
                      long workstationFileIris, @Nullable String reingestedVersionId) {
    public Entry(String sourceSystem, String acronym, String oldVersionId, String newVersionId, String fileHash,
                 @Nullable String declaredVersion) {
      this(sourceSystem, acronym, oldVersionId, newVersionId, fileHash, declaredVersion,
          POLICY_FORMAT_EQUIVALENT, null, 0L, null);
    }
  }

  /**
   * What a run did. {@code considered} counts the selected snapshot rows; {@code alreadyCurrent} those minted in the
   * current form; {@code converted} the releases copied by this run (or, in a dry run, that would be);
   * {@code reused} the rows already paired with the other form: a copy an earlier run registered, and a release
   * whose identity in the current form is already registered, by an earlier run or by an ingest of the same
   * content; {@code latestMoved} the {@code latest} tags moved;
   * {@code failed} the releases left as they were because a check failed.
   */
  public record Report(int considered, int alreadyCurrent, int converted, int reused, int latestMoved, int failed,
                       boolean applied, List<Entry> mapping) {}

  private final CatalogStore catalog;
  private final Path snapshotDir;
  private final Path baseDir;

  public ContentFormatCutover(CatalogStore catalog, Path snapshotDir) throws SQLException {
    this.catalog = catalog;
    this.snapshotDir = snapshotDir;
    this.baseDir = catalog.baseDir().orElseThrow(() -> new IllegalStateException("The catalog has no directory"))
        .toAbsolutePath();
  }

  /**
   * Runs the cutover over the selected sources and writes the mapping to {@code mappingFile}.
   *
   * @param only        the sources to consider, as {@link IngestJob#selects} reads them; empty selects all
   * @param allReleases every release of each source rather than only the one {@code latest} names
   * @param apply       whether to register the copies; otherwise nothing but the mapping file is written
   */
  public Report run(Set<String> only, boolean allReleases, boolean apply, Path mappingFile)
      throws SQLException, IOException {
    List<IngestJob.MaintenanceTarget> targets = IngestJob.maintenanceTargets(catalog, snapshotDir, only, !allReleases);
    Map<String, Entry> mapping = new TreeMap<>();
    int alreadyCurrent = 0, converted = 0, reused = 0, failed = 0;
    int[] moved = new int[1];
    int idx = 0;
    for (IngestJob.MaintenanceTarget target : targets) {
      idx++;
      SourceKey key = target.source();
      try {
        // Only an original may authorize publication. When latest already names its destination,
        // follow the recorded pair back, including a destination minted independently of cutover.
        CatalogStore.SnapshotInfo snap = allReleases ? target.snapshot() : originForLatest(target);
        Path file = snap.filePath() == null ? null : baseDir.resolve(snap.filePath());
        if (file == null || !Files.isRegularFile(file)) {
          throw new IOException("the snapshot file is missing");
        }
        String format;
        String copiedFrom;
        long origConcepts;
        long origProperties;
        long workstationFileIris;
        List<SnapshotStore.NotationMapRecord> notationMaps;
        String current = null;
        try (SnapshotStore store = SnapshotStore.openForRead(file.toString())) {
          if (!store.isNonEmptyRelease()) {
            throw new IOException("the snapshot holds no concepts or properties");
          }
          if (!store.damagedNotationMaps().isEmpty()) {
            throw new IOException("the snapshot holds notation maps that no longer give their digest");
          }
          format = store.contentFormat();
          copiedFrom = store.getMeta(META_FROM).orElse(null);
          origConcepts = store.conceptCount();
          origProperties = store.properties().count();
          workstationFileIris = workstationFileIriCount(store);
          notationMaps = store.notationMaps();
          if (SnapshotStore.CONTENT_FORMAT_V2.equals(format)) {
            String recomputed = store.normalizedContentHash(true);
            if (!recomputed.equals(snap.versionId())) {
              throw new IOException("the snapshot hashes to " + recomputed + " in the current form, not to its version id");
            }
            if (copiedFrom != null) {
              String originHash = store.normalizedContentHashV1(true);
              if (!originHash.equals(copiedFrom)) {
                throw new IOException("the snapshot hashes to " + originHash + " in the original form, not to its origin " + copiedFrom);
              }
            }
          } else {
            String original = store.normalizedContentHashV1(true);
            if (!original.equals(snap.versionId())) {
              throw new IOException("the snapshot hashes to " + original + " in the original form, not to its version id");
            }
            current = store.normalizedContentHashV2(true);
          }
        }
        if (SnapshotStore.CONTENT_FORMAT_V2.equals(format)) {
          if (copiedFrom == null) {
            alreadyCurrent++;
          } else {
            // The v1 iteration owns this mapping. Never publish on the strength of a copy alone.
            if (catalog.resolveVersion(key.sourceSystem(), key.acronym(), copiedFrom).isEmpty()) {
              throw new IOException("Missing cutover origin " + copiedFrom);
            }
            reused++;
          }
          continue;
        }
        String version = java.util.Objects.requireNonNull(current);
        Optional<String> recorded = catalog.contentCutoverTarget(key.sourceSystem(), key.acronym(), snap.versionId());
        if (recorded.isPresent() && !recorded.get().equals(version)) {
          throw new IOException("Recorded cutover disagrees with the original release");
        }
        var registered = catalog.resolveVersion(key.sourceSystem(), key.acronym(), version);
        Path destination = registered.isPresent() ? baseDir.resolve(registered.get().requireFilePath())
            : file.resolveSibling(version + ".sqlite");
        if (recorded.isPresent() && registered.isEmpty()) {
          throw new IOException("Recorded destination is absent from the catalog");
        }
        boolean differs = false;
        String checkedDestination = null;
        if (registered.isPresent() || Files.exists(destination)) {
          checkedDestination = IngestJob.sha256(destination);
          verifyFile(destination, snap.versionId(), version, origConcepts, origProperties, registered.isEmpty());
          try (SnapshotStore dest = SnapshotStore.openForRead(destination.toString());
               SnapshotStore source = SnapshotStore.openForRead(file.toString())) {
            differs = !notationMaps.equals(dest.notationMaps()) || !source.sameAuxiliaryContent(dest);
          }
          if (differs && registered.isEmpty()) {
            throw new IOException("Unregistered destination has different auxiliary data");
          }
          if (registered.isPresent()) {
            var copy = registered.get();
            differs |= !java.util.Objects.equals(snap.fileHash(), copy.fileHash())
                || !java.util.Objects.equals(identity(snap), identity(copy));
          }
        }
        String verifiedDestination = checkedDestination;
        boolean holdTag = differs;
        Entry entry = classifyEntry(key, snap.versionId(), version, snap.fileHash(), snap.declaredVersion(),
            workstationFileIris, differs);
        if (registered.isPresent()) {
          if (apply) {
            catalog.inSnapshotTransaction(() -> {
              if (recorded.isEmpty()) {
                catalog.recordContentCutover(key.sourceSystem(), key.acronym(), snap.versionId(), version,
                    Instant.now().toString());
              }
              if (!IngestJob.sha256(destination).equals(verifiedDestination)) {
                throw new IOException("Reused destination changed during verification");
              }
              recordVerification(snap, entry, file, destination);
              if (!holdTag) moved[0] += moveLatest(key, snap.versionId(), version);
            });
          }
          reused++;
        } else {
          if (apply) register(key, snap, file, version, origConcepts, origProperties, moved, entry, verifiedDestination);
          converted++;
        }
        put(mapping, entry);
        log.info("[{}/{}] {} {} -> {}{}", idx, targets.size(), key.format(), snap.versionId(), current,
            apply ? "" : " (dry run)");
      } catch (Exception e) {
        failed++;
        log.warn("[{}/{}] {} {}: cutover failed: {}", idx, targets.size(), key.format(), target.snapshot().versionId(),
            e.toString());
        System.err.printf("FAIL %s %s: %s%n", key.format(), target.snapshot().versionId(), e.getMessage());
      }
    }
    List<Entry> entries = List.copyOf(mapping.values());
    writeMapping(entries, mappingFile);
    return new Report(targets.size(), alreadyCurrent, converted, reused, moved[0], failed, apply, entries);
  }

  private static void put(Map<String, Entry> mapping, Entry entry) {
    mapping.put(entry.sourceSystem() + "\u0000" + entry.acronym() + "\u0000" + entry.oldVersionId(), entry);
  }

  /**
   * Copies {@code file}, names the current form in the copy, deeply verifies the candidate before opening any catalog
   * transaction, and registers it with the original row's facts under {@code current}. Returns the registered row.
   */
  private void register(SourceKey key, CatalogStore.SnapshotInfo snap, Path file, String current,
                                             long origConcepts, long origProperties, int[] moved, Entry entry,
                                             @Nullable String checkedDestination) throws Exception {
    Path parent = file.toAbsolutePath().getParent();
    if (parent == null) {
      throw new IOException("the snapshot file has no directory");
    }
    Path target = parent.resolve(current + ".sqlite");
    Path temp = Files.createTempFile(parent, ".cutover-", ".sqlite.tmp");
    String cutoverAt = Instant.now().toString();
    try {
      Files.copy(file, temp, StandardCopyOption.REPLACE_EXISTING);
      try (SnapshotStore copy = SnapshotStore.openFile(temp.toString())) {
        copy.selectContentFormat(SnapshotStore.CONTENT_FORMAT_V2);
        copy.setMeta(META_FROM, snap.versionId());
        copy.setMeta(META_CUTOVER_AT, cutoverAt);
      }
      force(temp);
      // Verify the prepared candidate completely before entering the catalog transaction or moving latest.
      verifyFile(temp, snap.versionId(), current, origConcepts, origProperties, true);
      CatalogStore.SnapshotProvenance provenance = catalog.snapshotProvenance(snap.versionId(), key.sourceSystem(),
          key.acronym()).orElse(new CatalogStore.SnapshotProvenance(null, null, null));
      // Preserve snap.ingestedAt() verbatim so historical as-of-date tie-breaking and undated effective dates
      // never shift with conversion time; conversion time lives separately in META_CUTOVER_AT, snapshot_content_cutover
      // and ingest_event.completed_at.
      CatalogStore.SnapshotInfo row = new CatalogStore.SnapshotInfo(current, snap.acronym(), snap.declaredVersion(),
          snap.releasedAt(), snap.ingestedAt(), snap.format(), snap.hierarchyStatus(), snap.classCount(),
          snap.edgeCount(), baseDir.relativize(target.toAbsolutePath()).toString(), snap.fileHash(), snap.licenseTier(),
          key.sourceSystem());
      boolean[] published = new boolean[1];
      int[] movedHere = new int[1];
      try {
        catalog.inSnapshotTransaction(() -> {
          try {
            if (catalog.resolveVersion(key.sourceSystem(), key.acronym(), current).isPresent()) {
              throw new IOException("another writer registered " + current + " first");
            }
            if (checkedDestination != null) {
              if (!IngestJob.sha256(target).equals(checkedDestination)) {
                throw new IOException("Interrupted copy changed after verification");
              }
            } else {
              if (Files.exists(target)) throw new IOException("Destination appeared after verification");
              move(temp, target);
              published[0] = true;
            }
            // Within this transaction the insert must already be identifiable as a format copy.
            // A new extraction of the same download would invalidate earlier verification receipts.
            catalog.recordContentCutover(key.sourceSystem(), key.acronym(), snap.versionId(), current, cutoverAt);
            if (!catalog.addSnapshot(row, provenance)) {
              throw new SQLException("the catalog refused " + current);
            }
            catalog.copySnapshotIdentity(key.sourceSystem(), key.acronym(), snap.versionId(), current);
            catalog.recordIngestEvent(new CatalogStore.IngestEvent(UUID.randomUUID().toString(), key.acronym(),
                current, EVENT_KIND, "succeeded", provenance.backend(), provenance.submissionId(),
                snap.declaredVersion(), snap.releasedAt(), provenance.sourceDate(), cutoverAt, null,
                Instant.now().toString(), null, snap.fileHash(), null, key.sourceSystem()));
            recordVerification(snap, entry, file, target);
            movedHere[0] = moveLatest(key, snap.versionId(), current);
          } catch (SQLException | IOException e) {
            throw e;
          } catch (Exception e) {
            throw new IOException(e);
          }
        });
      } catch (SQLException | IOException | RuntimeException e) {
        // The catalog rolled back, so the file this attempt published names nothing; it goes too.
        if (published[0]) {
          Files.deleteIfExists(target);
        }
        throw e;
      }
      moved[0] += movedHere[0];
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  /** Moves {@code latest} from {@code from} to {@code to} when it still names {@code from}; returns 1 if it did. */
  private int moveLatest(SourceKey key, String from, String to) throws SQLException {
    Optional<CatalogStore.SnapshotInfo> latest = catalog.resolveLatest(key.sourceSystem(), key.acronym());
    if (latest.isPresent() && latest.get().versionId().equals(from)) {
      catalog.setTag(key.sourceSystem(), key.acronym(), CatalogStore.TAG_LATEST, to,
          TagHistory.Reason.CONTENT_FORMAT_CUTOVER);
      return 1;
    }
    return 0;
  }

  private CatalogStore.SnapshotInfo originForLatest(IngestJob.MaintenanceTarget target)
      throws SQLException, IOException {
    var latest = target.snapshot();
    String sys = latest.sourceSystem();
    String acronym = latest.acronym();
    String origin = null;
    for (var pair : catalog.contentCutoverMap(sys, acronym).entrySet()) {
      if (!pair.getValue().equals(latest.versionId())) continue;
      if (origin != null) throw new IOException("Multiple origins for current release");
      origin = pair.getKey();
    }
    // Older cutovers recorded the relationship only on the copy.
    Path file = target.file();
    if (origin == null && file != null && Files.isRegularFile(file)) {
      try (var store = SnapshotStore.openForRead(file.toString())) {
        origin = store.getMeta(META_FROM).orElse(null);
      }
    }
    if (origin == null) return latest;
    var original = catalog.resolveVersion(sys, acronym, origin)
        .orElseThrow(() -> new IOException("Missing original for " + latest.versionId()));
    try (var store = SnapshotStore.openForRead(original.requireFilePath())) {
      if (!SnapshotStore.CONTENT_FORMAT_V1.equals(store.contentFormat())
          || !latest.versionId().equals(store.normalizedContentHashV2(true))) {
        throw new IOException("Current release differs from its recorded origin");
      }
    }
    return original;
  }

  private @Nullable String identity(CatalogStore.SnapshotInfo row) throws SQLException {
    var frozen = catalog.snapshotIdentity(row.sourceSystem(), row.acronym(), row.versionId());
    return frozen.isPresent() ? frozen.get().iri()
        : catalog.ontologyIri(row.sourceSystem(), row.acronym()).orElse(null);
  }

  private void recordVerification(CatalogStore.SnapshotInfo original, Entry entry, Path from, Path to)
      throws SQLException, IOException {
    catalog.recordCutoverVerification(original.sourceKey(), entry.oldVersionId(), entry.newVersionId(),
        entry.rewritePolicy(), IngestJob.sha256(from), IngestJob.sha256(to), identity(original));
  }

  /**
   * Deeply verifies {@code file} read-only: readability, non-empty content, current canonical form, both v1 and v2
   * hashes, notation-map digests, concept/property counts, and cutover-origin metadata when required or present.
   */
  private static void verifyFile(Path file, String from, String current, long expectedConcepts,
                                 long expectedProperties, boolean requireOriginMeta) throws IOException, SQLException {
    if (!Files.isRegularFile(file)) {
      throw new IOException(file.getFileName() + " is missing");
    }
    try (SnapshotStore store = SnapshotStore.openForRead(file.toString())) {
      if (!store.isNonEmptyRelease()) {
        throw new IOException(file.getFileName() + " holds no concepts or properties");
      }
      if (!SnapshotStore.CONTENT_FORMAT_V2.equals(store.contentFormat())) {
        throw new IOException(file.getFileName() + " does not name the current canonical form");
      }
      String origin = store.getMeta(META_FROM).orElse(null);
      if (requireOriginMeta && !from.equals(origin)) {
        throw new IOException(file.getFileName() + " is not the cutover copy of " + from);
      }
      if (origin != null && !from.equals(origin)) {
        throw new IOException(file.getFileName() + " names cutover origin " + origin + ", not " + from);
      }
      String v1 = store.normalizedContentHashV1(true);
      if (!from.equals(v1)) {
        throw new IOException(file.getFileName() + " hashes to " + v1 + " in the original form, not " + from);
      }
      String recomputed = store.normalizedContentHash(true);
      if (!recomputed.equals(current)) {
        throw new IOException(file.getFileName() + " hashes to " + recomputed + ", not " + current);
      }
      if (!store.damagedNotationMaps().isEmpty()) {
        throw new IOException(file.getFileName() + " holds notation maps that no longer give their digest");
      }
      if (store.conceptCount() != expectedConcepts || store.properties().count() != expectedProperties) {
        throw new IOException(file.getFileName() + " concept/property counts (" + store.conceptCount() + "/"
            + store.properties().count() + ") do not match original (" + expectedConcepts + "/" + expectedProperties + ")");
      }
    }
  }

  private static void force(Path file) throws IOException {
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
      channel.force(true);
    }
  }

  private static void move(Path temp, Path target) throws IOException {
    try {
      Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(temp, target);
    }
  }

  private static long workstationFileIriCount(SnapshotStore store) throws SQLException {
    long allFile = store.countConceptsWithIriPrefix("file:");
    if (allFile == 0) {
      return 0;
    }
    long repoFile = store.countConceptsWithIriPrefix("file:/srv/ncbo/repository/");
    return Math.max(0L, allFile - repoFile);
  }

  private Entry classifyEntry(SourceKey key, String oldVersionId, String newVersionId, String fileHash,
                              @Nullable String declaredVersion, long workstationFileIris, boolean reusedDiffers)
      throws SQLException {
    String reingested = findFreshReingestedV2(key, oldVersionId, newVersionId, fileHash);
    List<String> reasons = new ArrayList<>();
    if (workstationFileIris > 0) {
      reasons.add("workstation_file_iris");
    }
    if (reingested != null) {
      reasons.add(workstationFileIris > 0 ? "reingested_release" : "reingested_same_file_hash");
    }
    if (reusedDiffers) {
      reasons.add("reused_destination_differs");
    }
    if (!reasons.isEmpty()) {
      return new Entry(key.sourceSystem(), key.acronym(), oldVersionId, newVersionId, fileHash, declaredVersion,
          POLICY_REVIEW_REQUIRED, String.join("_and_", reasons), workstationFileIris, reingested);
    }
    return new Entry(key.sourceSystem(), key.acronym(), oldVersionId, newVersionId, fileHash, declaredVersion,
        POLICY_FORMAT_EQUIVALENT, null, 0L, null);
  }

  /**
   * Returns the version_id of a freshly extracted v2 release for the same source and {@code fileHash} whose content
   * differs from {@code newVersionId} (excluding cutover copies and property-enrichment descendants), or null.
   */
  private @Nullable String findFreshReingestedV2(SourceKey key, String oldVersionId, String newVersionId,
                                                 String fileHash) throws SQLException {
    if (fileHash == null || fileHash.isBlank()) {
      return null;
    }
    String enriched = catalog.propertyEnrichment(key.sourceSystem(), key.acronym(), oldVersionId).orElse(null);
    List<CatalogStore.SnapshotInfo> candidates = new ArrayList<>();
    for (CatalogStore.SnapshotInfo other : catalog.listSnapshots(key.sourceSystem(), key.acronym())) {
      if (!fileHash.equals(other.fileHash())) continue;
      if (other.versionId().equals(oldVersionId) || other.versionId().equals(newVersionId)) continue;
      if (other.versionId().equals(enriched)) continue;
      String p = other.filePath();
      if (p == null) continue;
      Path f = baseDir.resolve(p);
      if (!Files.isRegularFile(f)) continue;
      try (SnapshotStore s = SnapshotStore.openForRead(f.toString())) {
        if (SnapshotStore.CONTENT_FORMAT_V2.equals(s.contentFormat()) && s.getMeta(META_FROM).isEmpty()) {
          candidates.add(other);
        }
      } catch (SQLException ignored) {
        // Ignore unreadable unrelated rows during advisory classification.
      }
    }
    if (candidates.isEmpty()) {
      return null;
    }
    candidates.sort(Comparator.comparing(CatalogStore.SnapshotInfo::ingestedAt,
        Comparator.nullsFirst(Comparator.<String>naturalOrder())).thenComparing(CatalogStore.SnapshotInfo::versionId).reversed());
    return candidates.get(0).versionId();
  }

  /** Writes the mapping atomically, entries in key order, with no time in it. */
  static void writeMapping(List<Entry> entries, Path mappingFile) throws IOException {
    Path absolute = mappingFile.toAbsolutePath();
    Path parent = absolute.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    List<Entry> sorted = new ArrayList<>(entries);
    sorted.sort(Comparator.comparing(Entry::sourceSystem).thenComparing(Entry::acronym)
        .thenComparing(Entry::oldVersionId));
    Path temp = Files.createTempFile(parent == null ? Path.of(".") : parent, ".mapping-", ".json.tmp");
    try {
      try (OutputStream out = Files.newOutputStream(temp);
           JsonGenerator json = new JsonFactory().createGenerator(out, JsonEncoding.UTF8)) {
        json.useDefaultPrettyPrinter();
        json.writeStartObject();
        json.writeStringField("format", MAPPING_FORMAT);
        json.writeStringField("fromFormat", SnapshotStore.CONTENT_FORMAT_V1);
        json.writeStringField("toFormat", SnapshotStore.CONTENT_FORMAT_V2);
        json.writeArrayFieldStart("entries");
        for (Entry e : sorted) {
          json.writeStartObject();
          json.writeStringField("sourceSystem", e.sourceSystem());
          json.writeStringField("acronym", e.acronym());
          json.writeStringField("oldVersionId", e.oldVersionId());
          json.writeStringField("newVersionId", e.newVersionId());
          json.writeStringField("fileHash", e.fileHash());
          if (e.declaredVersion() == null) {
            json.writeNullField("declaredVersion");
          } else {
            json.writeStringField("declaredVersion", e.declaredVersion());
          }
          json.writeStringField("rewritePolicy", e.rewritePolicy());
          if (e.reviewReason() == null) {
            json.writeNullField("reviewReason");
          } else {
            json.writeStringField("reviewReason", e.reviewReason());
          }
          json.writeNumberField("workstationFileIris", e.workstationFileIris());
          if (e.reingestedVersionId() == null) {
            json.writeNullField("reingestedVersionId");
          } else {
            json.writeStringField("reingestedVersionId", e.reingestedVersionId());
          }
          json.writeEndObject();
        }
        json.writeEndArray();
        json.writeEndObject();
        json.writeRaw('\n');
      }
      force(temp);
      move(temp, absolute);
    } finally {
      Files.deleteIfExists(temp);
    }
  }
}
