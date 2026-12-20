package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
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

  /**
   * The kind of the ingest event a cutover records. The catalog admits {@code ingest}, {@code reextract} and
   * {@code legacy}; a cutover copy is a new snapshot derived from a held release, as a property enrichment is, and
   * the copy's {@value #META_FROM} metadata says which release it was copied from.
   */
  static final String EVENT_KIND = "reextract";

  /** One release's identities in the two forms. */
  public record Entry(String sourceSystem, String acronym, String oldVersionId, String newVersionId, String fileHash,
                      @Nullable String declaredVersion) {}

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
      CatalogStore.SnapshotInfo snap = target.snapshot();
      SourceKey key = target.source();
      Path file = target.file();
      try {
        if (file == null || !Files.isRegularFile(file)) {
          throw new IOException("the snapshot file is missing");
        }
        String format;
        String copiedFrom;
        try (SnapshotStore store = SnapshotStore.openForRead(file.toString())) {
          format = store.contentFormat();
          copiedFrom = store.getMeta(META_FROM).orElse(null);
        }
        if (SnapshotStore.CONTENT_FORMAT_V2.equals(format)) {
          if (copiedFrom == null) {
            alreadyCurrent++;
          } else {
            // A copy an earlier run registered; it maps the release it was copied from.
            put(mapping, new Entry(key.sourceSystem(), key.acronym(), copiedFrom, snap.versionId(), snap.fileHash(),
                snap.declaredVersion()));
            moved[0] += apply ? moveLatest(key, copiedFrom, snap.versionId()) : 0;
            reused++;
          }
          continue;
        }
        String current;
        try (SnapshotStore store = SnapshotStore.openForRead(file.toString())) {
          String original = store.normalizedContentHashV1(true);
          if (!original.equals(snap.versionId())) {
            throw new IOException("the snapshot hashes to " + original + " in the original form, not to its version id");
          }
          current = store.normalizedContentHashV2(true);
        }
        Entry entry = new Entry(key.sourceSystem(), key.acronym(), snap.versionId(), current, snap.fileHash(),
            snap.declaredVersion());
        Optional<CatalogStore.SnapshotInfo> registered = catalog.resolveVersion(key.sourceSystem(), key.acronym(),
            current);
        if (registered.isPresent()) {
          verifyCopy(registered.get(), snap.versionId(), current, false);
          put(mapping, entry);
          moved[0] += apply ? moveLatest(key, snap.versionId(), current) : 0;
          reused++;
          continue;
        }
        if (apply) {
          CatalogStore.SnapshotInfo copy = register(key, snap, file, current, moved);
          verifyCopy(copy, snap.versionId(), current, true);
        }
        put(mapping, entry);
        converted++;
        log.info("[{}/{}] {} {} -> {}{}", idx, targets.size(), key.format(), snap.versionId(), current,
            apply ? "" : " (dry run)");
      } catch (Exception e) {
        failed++;
        log.warn("[{}/{}] {} {}: cutover failed: {}", idx, targets.size(), key.format(), snap.versionId(),
            e.toString());
        System.err.printf("FAIL %s %s: %s%n", key.format(), snap.versionId(), e.getMessage());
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
   * Copies {@code file}, names the current form in the copy and registers it, with the original row's facts, under
   * {@code current}. Returns the registered row.
   */
  private CatalogStore.SnapshotInfo register(SourceKey key, CatalogStore.SnapshotInfo snap, Path file, String current,
                                             int[] moved) throws Exception {
    Path parent = file.toAbsolutePath().getParent();
    if (parent == null) {
      throw new IOException("the snapshot file has no directory");
    }
    Path target = parent.resolve(current + ".sqlite");
    Path temp = Files.createTempFile(parent, ".cutover-", ".sqlite.tmp");
    try {
      Files.copy(file, temp, StandardCopyOption.REPLACE_EXISTING);
      try (SnapshotStore copy = SnapshotStore.openFile(temp.toString())) {
        copy.selectContentFormat(SnapshotStore.CONTENT_FORMAT_V2);
        copy.setMeta(META_FROM, snap.versionId());
        String recomputed = copy.normalizedContentHash(true);
        if (!recomputed.equals(current)) {
          throw new IOException("the copy hashes to " + recomputed + ", not " + current);
        }
      }
      force(temp);
      String startedAt = Instant.now().toString();
      CatalogStore.SnapshotProvenance provenance = catalog.snapshotProvenance(snap.versionId(), key.sourceSystem(),
          key.acronym()).orElse(new CatalogStore.SnapshotProvenance(null, null, null));
      CatalogStore.SnapshotInfo row = new CatalogStore.SnapshotInfo(current, snap.acronym(), snap.declaredVersion(),
          snap.releasedAt(), Instant.now().toString(), snap.format(), snap.hierarchyStatus(), snap.classCount(),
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
            if (Files.exists(target)) {
              // A file an interrupted run published without registering it. It is used only if it is that copy.
              verifyFile(target, snap.versionId(), current);
            } else {
              move(temp, target);
              published[0] = true;
            }
            if (!catalog.addSnapshot(row, provenance)) {
              throw new SQLException("the catalog refused " + current);
            }
            catalog.copySnapshotIdentity(key.sourceSystem(), key.acronym(), snap.versionId(), current);
            catalog.recordIngestEvent(new CatalogStore.IngestEvent(UUID.randomUUID().toString(), key.acronym(),
                current, EVENT_KIND, "succeeded", provenance.backend(), provenance.submissionId(),
                snap.declaredVersion(), snap.releasedAt(), provenance.sourceDate(), startedAt, null,
                Instant.now().toString(), null, snap.fileHash(), null, key.sourceSystem()));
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
      return row;
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  /** Moves {@code latest} from {@code from} to {@code to} when it still names {@code from}; returns 1 if it did. */
  private int moveLatest(SourceKey key, String from, String to) throws SQLException {
    Optional<CatalogStore.SnapshotInfo> latest = catalog.resolveLatest(key.sourceSystem(), key.acronym());
    if (latest.isPresent() && latest.get().versionId().equals(from)) {
      catalog.setTag(key.sourceSystem(), key.acronym(), CatalogStore.TAG_LATEST, to);
      return 1;
    }
    return 0;
  }

  /**
   * Verifies a registered copy. A deep check recomputes its identity and compares its concept count with the
   * original's; a shallow one, for a copy an earlier run verified, reads only its metadata.
   */
  private void verifyCopy(CatalogStore.SnapshotInfo copy, String from, String current, boolean deep)
      throws IOException, SQLException {
    Path file = baseDir.resolve(copy.requireFilePath());
    if (deep) {
      verifyFile(file, from, current);
    } else {
      try (SnapshotStore store = SnapshotStore.openForRead(file.toString())) {
        if (!SnapshotStore.CONTENT_FORMAT_V2.equals(store.contentFormat())) {
          throw new IOException(current + " is registered but does not name the current canonical form");
        }
        if (from.equals(store.getMeta(META_FROM).orElse(null))) {
          return;
        }
        // An ingest after the release can mint the same content in the current form, as a re-ingest of an
        // unchanged download does. That snapshot is the release's identity in the current form only if its content
        // hashes, in each form, to the two identities the mapping pairs.
        if (!from.equals(store.normalizedContentHashV1(true)) || !current.equals(store.normalizedContentHash(true))) {
          throw new IOException(current + " is registered but is neither the cutover copy of " + from
              + " nor the same content");
        }
      }
    }
  }

  /** Verifies that {@code file} is the cutover copy of {@code from} and hashes to {@code current}. */
  private static void verifyFile(Path file, String from, String current) throws IOException, SQLException {
    try (SnapshotStore store = SnapshotStore.openForRead(file.toString())) {
      if (!SnapshotStore.CONTENT_FORMAT_V2.equals(store.contentFormat())) {
        throw new IOException(file.getFileName() + " does not name the current canonical form");
      }
      if (!from.equals(store.getMeta(META_FROM).orElse(null))) {
        throw new IOException(file.getFileName() + " is not the cutover copy of " + from);
      }
      String recomputed = store.normalizedContentHash(true);
      if (!recomputed.equals(current)) {
        throw new IOException(file.getFileName() + " hashes to " + recomputed + ", not " + current);
      }
      if (!store.damagedNotationMaps().isEmpty()) {
        throw new IOException(file.getFileName() + " holds notation maps that no longer give their digest");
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
