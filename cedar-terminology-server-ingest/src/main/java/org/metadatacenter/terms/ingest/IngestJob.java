package org.metadatacenter.terms.ingest;

import static java.util.Objects.requireNonNull;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.OntologyIri;
import org.metadatacenter.terms.store.SnapshotLabelIndex;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SnapshotReferences;
import org.metadatacenter.terms.store.SourceKey;
import org.semanticweb.owlapi.model.IRI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import org.jspecify.annotations.Nullable;

/**
 * Ingests ontology submissions into version-pinned SQLite snapshots and registers them in the
 * catalog.
 *
 * For each ontology it downloads a submission's raw file (kept as the archival source of truth and
 * hashed for {@code file_hash} provenance), extracts the hierarchy and properties into a
 * per-snapshot SQLite file, derives a reproducible {@code version_id} from the normalized content
 * hash, and records the snapshot in the catalog with the {@code latest} tag pointed at it.
 *
 * Ingestion is a batch process, deliberately separate from the running server: nothing here is on
 * the server's runtime path, so the OWL toolchain stays out of the deployed service.
 */
public class IngestJob {

  private static final Logger log = LoggerFactory.getLogger(IngestJob.class);

  /** Result of ingesting one snapshot. */
  public record IngestResult(int submissionId, String versionId, Path snapshotFile, int classCount, int edgeCount) {}

  private final @Nullable SubmissionSource source;
  private @Nullable String sourceSystemOverride;
  private org.metadatacenter.terms.store.@Nullable SourcePresentation presentationOverride;
  private final List<Path> protectedCatalogs = new ArrayList<>();
  private final OwlHierarchyExtractor owlExtractor = new OwlHierarchyExtractor();
  private final SkosHierarchyExtractor skosExtractor = new SkosHierarchyExtractor();

  public IngestJob(@Nullable SubmissionSource source) {
    this.source = source;
  }

  /** Overrides the addressing {@code source_system} under which ingested snapshots are registered. */
  public IngestJob withSourceSystem(@Nullable String sourceSystem) {
    this.sourceSystemOverride = sourceSystem == null || sourceSystem.isBlank()
        ? null : SourceKey.normalizeSystem(sourceSystem);
    return this;
  }

  String effectiveSourceSystem() {
    if (sourceSystemOverride != null) {
      return sourceSystemOverride;
    }
    return source == null ? SourceKey.DEFAULT_SYSTEM : SourceKey.normalizeSystem(source.sourceSystem());
  }

  static Path ontologyDirectory(Path snapshotDir, String sourceSystem, String acronym) {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    return SourceKey.DEFAULT_SYSTEM.equals(sys)
        ? snapshotDir.resolve(acronym)
        : snapshotDir.resolve(sys).resolve(acronym);
  }

  /** The source to download from. A job built without one serves only the modes that read local files. */
  private SubmissionSource source() {
    SubmissionSource source = this.source;
    if (source == null)
      throw new IllegalStateException("This ingest mode needs a source to download from");
    return source;
  }

  /**
   * Selects the extractor for an ontology: a per-ontology hierarchy override if one is registered
   * (e.g. RxNorm's isa backbone), otherwise the format default (SKOS relations vs OWL/OBO subClassOf).
   */
  private HierarchyExtractor extractorFor(String acronym, @Nullable String format) {
    if ("LC-MEDIA".equalsIgnoreCase(acronym)) return new LcMediaHierarchyExtractor();
    if ("KTAO".equalsIgnoreCase(acronym)) return new OwlHierarchyExtractor(Set.of(), true);
    Optional<HierarchyConfig> override = HierarchyConfigs.forOntology(acronym);
    if (override.isPresent()) {
      return new RelationHierarchyExtractor(override.get());
    }
    Optional<Set<IRI>> owlHierarchyProperties = HierarchyConfigs.owlHierarchyProperties(acronym);
    if (owlHierarchyProperties.isPresent()) {
      // A partonomy ontology (e.g. BTO): subsumption plus the configured relation restrictions.
      return new OwlHierarchyExtractor(owlHierarchyProperties.get());
    }
    return "SKOS".equalsIgnoreCase(format) ? skosExtractor : owlExtractor;
  }

  /**
   * Ingests the latest submission of an ontology and points {@code latest} at it.
   */
  public IngestResult ingestLatest(CatalogStore catalog, String acronym, Path snapshotDir)
      throws IOException, InterruptedException, SQLException {
    return ingestSubmission(catalog, acronym, source().latestSubmission(acronym), snapshotDir, true);
  }

  /**
   * Ingests the latest submission of a BioPortal value-set collection and points {@code latest} at
   * it. A collection is an ontology of type {@code VALUE_SET_COLLECTION} in BioPortal — fetched,
   * downloaded, hashed, and snapshotted through the exact same content-hash mechanism as an ontology
   * ({@link #ingestSubmission}); the only difference is that the catalog row is marked
   * {@link CatalogStore#KIND_VALUE_SET_COLLECTION} so its version resolves separately. This is what
   * lets a value-set-valued constraint be frozen on publish.
   */
  public IngestResult ingestValueSetCollectionLatest(CatalogStore catalog, String acronym, Path snapshotDir)
      throws IOException, InterruptedException, SQLException {
    IngestResult r = ingestLatest(catalog, acronym, snapshotDir);
    catalog.setOntologyKind(effectiveSourceSystem(), acronym, CatalogStore.KIND_VALUE_SET_COLLECTION);
    return r;
  }

  /**
   * Ingests every submission (version) of a value-set collection and marks the collection's row as
   * {@link CatalogStore#KIND_VALUE_SET_COLLECTION}. The value-set-collection analogue of
   * {@link #ingestAll}, giving the collection real version history to resolve and diff.
   */
  public List<IngestResult> ingestAllValueSetCollection(CatalogStore catalog, String acronym, Path snapshotDir)
      throws IOException, InterruptedException, SQLException {
    List<IngestResult> results = ingestAll(catalog, acronym, snapshotDir);
    if (!results.isEmpty()) {
      catalog.setOntologyKind(effectiveSourceSystem(), acronym, CatalogStore.KIND_VALUE_SET_COLLECTION);
    }
    return results;
  }

  /**
   * Ingests every submission (version) of an ontology as its own snapshot, then points
   * {@code latest} at the newest (highest submission id). Older versions remain resolvable by their
   * content-hash version id. Submissions that fail to download or extract are logged and skipped so
   * one bad historical submission does not abort the whole backfill.
   */
  public List<IngestResult> ingestAll(CatalogStore catalog, String acronym, Path snapshotDir)
      throws IOException, InterruptedException, SQLException {
    List<Submission> submissions = new ArrayList<>(source().listSubmissions(acronym));
    submissions.sort(Comparator.comparingInt(Submission::submissionId));
    List<IngestResult> results = new ArrayList<>();
    for (Submission sub : submissions) {
      try {
        results.add(ingestSubmission(catalog, acronym, sub, snapshotDir, false));
      } catch (Exception e) {
        log.warn("Skipping {} submission {} (version {}): {}",
            acronym, sub.submissionId(), sub.version(), e.getMessage());
      }
    }
    if (!submissions.isEmpty()) {
      Submission newest = submissions.get(submissions.size() - 1);
      results.stream()
          .filter(r -> r.submissionId() == newest.submissionId())
          .findFirst()
          .ifPresent(r -> setLatestQuietly(catalog, effectiveSourceSystem(), acronym, r.versionId()));
    }
    return results;
  }

  /**
   * Ingests one submission into a new snapshot under {@code snapshotDir}, registering it in the
   * catalog and optionally pointing {@code latest} at it. OWL/OBO submissions are extracted via
   * OWLAPI; the hierarchy status is recorded as {@code subsumption}.
   */
  public IngestResult ingestSubmission(CatalogStore catalog, String acronym, Submission sub,
                                       Path snapshotDir, boolean setAsLatest)
      throws IOException, InterruptedException, SQLException {
    Attempt attempt = new Attempt();
    try {
      return ingestSubmission(catalog, acronym, sub, snapshotDir, setAsLatest, attempt);
    } catch (IOException | InterruptedException | SQLException | RuntimeException | Error failure) {
      if (!attempt.recorded) {
        try {
          catalog.recordIngestEvent(attempt.event(catalog, effectiveSourceSystem(), acronym, sub,
              source().backendId(), null, "failed", failure.getClass().getSimpleName()));
        } catch (SQLException auditFailure) {
          failure.addSuppressed(auditFailure);
        }
      }
      throw failure;
    }
  }

  private IngestResult ingestSubmission(CatalogStore catalog, String acronym, Submission sub,
      Path snapshotDir, boolean setAsLatest, Attempt attempt)
      throws IOException, InterruptedException, SQLException {
    String sourceSystem = effectiveSourceSystem();
    log.info("Ingesting {} submission {} (version {}, format {})",
        SourceKey.of(sourceSystem, acronym), sub.submissionId(), sub.version(), sub.format());

    Path ontoDir = ontologyDirectory(snapshotDir, sourceSystem, acronym);
    Files.createDirectories(ontoDir);
    Prepared prep = prepareSubmission(acronym, sub, ontoDir, attempt);
    OntologyAccess access = prep.access();
    String rawHash = prep.rawHash();     // hash of the archival download, kept as file_hash provenance
    // The ontology's self-declared owl:Ontology IRI, read cheaply from the file head. A fallback
    // identity for when the class namespace is a file/host base or a merely-imported namespace that
    // de-confliction declines (VERSIONING item 6).
    String headerIri = EpaPfasSource.FORMAT.equals(sub.format()) ? EpaPfasSource.COLLECTION_IRI
        : OntologyHeaderIri.fromFile(prep.loadable()).orElse(null);

    Path tempFile = Files.createTempFile(ontoDir, rawHash + "-", ".sqlite.tmp");
    HierarchyExtractor.Result extracted;
    String versionId;
    String ownNamespace; // this snapshot's dominant own ID-space, for the canonical iri
    try (SnapshotStore store = SnapshotStore.openFile(tempFile.toString())) {
      store.initSchema();
      Extraction ex = extractInto(store, acronym, sub, prep.loadable());
      var presentation = presentationOverride != null ? presentationOverride : source().presentation(acronym);
      if (sourceSystemOverride != null && !sourceSystemOverride.equals(presentation.sourceSystem())) {
        presentation = new org.metadatacenter.terms.store.SourcePresentation(
            sourceSystemOverride, presentation.authorityLabel(), presentation.links(), presentation.resourceLinks());
      }
      store.setMeta(org.metadatacenter.terms.store.SourcePresentation.META_KEY,
          new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(presentation));
      if (headerIri != null) {
        store.setMeta("ontology_iri", headerIri); // record the declared IRI in the snapshot
      }
      extracted = ex.result();
      versionId = ex.versionId();
      // Index only large new releases. Published files, including an existing pin seen
      // again during a re-ingest, retain their original bytes.
      if (extracted.classCount() >= SnapshotLabelIndex.MIN_CLASSES
          && catalog.resolveVersion(sourceSystem, acronym, versionId).isEmpty()) {
        store.buildLabelIndex();
      }
      ownNamespace = ex.ownNamespace();
    } catch (Throwable e) {
      Files.deleteIfExists(tempFile);
      throw new IOException("Extraction failed for " + SourceKey.of(sourceSystem, acronym)
          + " submission " + sub.submissionId(), e);
    }
    if (extracted.classCount() == 0 && exPropertyCount(tempFile) == 0) {
      Files.deleteIfExists(tempFile);
      throw new IOException("Extraction produced 0 classes and 0 properties for "
          + SourceKey.of(sourceSystem, acronym) + " submission " + sub.submissionId()
          + "; refusing to overwrite the existing snapshot with an empty one");
    }
    Path snapshotFile = ontoDir.resolve(versionId + ".sqlite");

    // Publish a new content hash only once. Existing catalog metadata AND file bytes belong to the
    // first observation; later downloads live in the audit history. The writer reservation also
    // excludes orphan cleanup and competing ingests during the existence check and publication.
    Path[] publishedFile = {snapshotFile};
    String ownNamespaceFinal = ownNamespace; // effectively-final copy for the transaction lambda
    String displayName = access.name() != null && !access.name().isBlank() ? access.name()
        : OntologyHeaderTitle.fromFile(prep.loadable()).filter(t -> !t.isBlank()).orElse(acronym);
    try {
      catalog.inSnapshotTransaction(() -> {
        var current = catalog.resolveLatest(sourceSystem, acronym);
        String incomingIri = ownNamespaceFinal != null ? OntologyIri.canonical(ownNamespaceFinal)
            : headerIri == null ? null : requireNonNull(OntologyIri.canonical(headerIri));
        if (setAsLatest && current.isPresent() && !current.get().versionId().equals(versionId)) {
          var previousIdentity = catalog.snapshotIdentity(sourceSystem, acronym, current.get().versionId());
          var previousSource = catalog.snapshotProvenance(current.get().versionId(), sourceSystem, acronym);
          if (previousSource.isPresent() && !source().backendId().equals(previousSource.get().backend())
              && previousIdentity.isPresent() && previousIdentity.get().iri() != null && incomingIri != null
              && !previousIdentity.get().iri().equals(incomingIri)) {
            throw new IOException("Cross-provider ontology identity collision for " + SourceKey.of(sourceSystem, acronym)
                + "; ingest an explicit submission for review and preserve historical identities before promotion");
          }
        }
        var existing = catalog.resolveVersion(sourceSystem, acronym, versionId);
        if (existing.isPresent()) {
          publishedFile[0] = Path.of(existing.get().filePath());
          if (!Files.isRegularFile(publishedFile[0]))
            throw new IOException("Existing snapshot file is missing; restore it before ingesting "
                + SourceKey.of(sourceSystem, acronym));
        } else {
          // A different catalog (or a case alias on a case-insensitive volume) can own the
          // default path. The content hash does not cover every annotation or source metadata.
          // Link the complete, closed file atomically without clobbering an existing directory entry.
          try {
            Files.createLink(snapshotFile, tempFile);
          } catch (java.nio.file.FileAlreadyExistsException collision) {
            Path isolated = Files.createDirectory(ontoDir.resolve(attempt.id)).resolve(snapshotFile.getFileName());
            Files.move(tempFile, isolated, StandardCopyOption.ATOMIC_MOVE);
            publishedFile[0] = isolated;
          }
        }
        if (setAsLatest || catalog.ontologyName(sourceSystem, acronym) == null) {
          catalog.upsertOntology(new CatalogStore.OntologyInfo(sourceSystem, acronym, displayName, null, sub.format()));
        }
        catalog.addSnapshot(new CatalogStore.SnapshotInfo(
            versionId, acronym, sub.version(), sub.released(), Instant.now().toString(),
            sub.format(), "subsumption", extracted.classCount(), extracted.edgeCount(),
            catalogRelativePath(catalog, publishedFile[0]), rawHash,
            access.viewingRestriction() == null ? "public" : access.viewingRestriction(),
            sourceSystem),
            new CatalogStore.SnapshotProvenance(source().backendId(), sub.submissionId(),
                CatalogStore.SnapshotProvenance.sourceDateFromDeclaredVersion(sub.version())));
        if (setAsLatest) {
          catalog.setTag(sourceSystem, acronym, CatalogStore.TAG_LATEST, versionId);
        }
        if (ownNamespaceFinal != null && (setAsLatest || catalog.ontologyIri(sourceSystem, acronym).isEmpty())) {
          String canonicalIri = requireNonNull(OntologyIri.canonical(ownNamespaceFinal));
          catalog.setOntologyIri(sourceSystem, acronym, canonicalIri, ownNamespaceFinal);
          IriDeconfliction.reconcile(catalog, canonicalIri);
          catalog.pruneOrphanIdentities();
        }
        if (headerIri != null && catalog.ontologyIri(sourceSystem, acronym).isEmpty()) {
          String headerCanonical = requireNonNull(OntologyIri.canonical(headerIri));
          catalog.setOntologyIri(sourceSystem, acronym, headerCanonical, headerIri);
          IriDeconfliction.reconcile(catalog, headerCanonical);
          catalog.pruneOrphanIdentities();
        }
        catalog.recordIngestEvent(attempt.event(catalog, sourceSystem, acronym, sub, source().backendId(), versionId,
            "succeeded", null));
      });
      attempt.recorded = true;
    } finally {
      Files.deleteIfExists(tempFile);
    }

    log.info("Ingested {} submission {} -> {} ({} classes, {} edges)",
        SourceKey.of(sourceSystem, acronym), sub.submissionId(), versionId, extracted.classCount(), extracted.edgeCount());
    return new IngestResult(sub.submissionId(), versionId, publishedFile[0], extracted.classCount(), extracted.edgeCount());
  }

  /** Mutable only while this attempt runs, so even a parse failure retains its downloaded archive. */
  private static final class Attempt {
    final String id = java.util.UUID.randomUUID().toString();
    final String startedAt = Instant.now().toString();
    @Nullable String retrievedAt;
    @Nullable Path raw;
    @Nullable String rawHash;
    boolean recorded;

    CatalogStore.IngestEvent event(CatalogStore catalog, String sourceSystem, String acronym, Submission sub,
        String backend, @Nullable String version, String status, @Nullable String errorType) {
      return new CatalogStore.IngestEvent(id, acronym, version, "ingest", status, backend,
          sub.submissionId(), sub.version(), sub.released(),
          CatalogStore.SnapshotProvenance.sourceDateFromDeclaredVersion(sub.version()), startedAt,
          retrievedAt, Instant.now().toString(), raw == null ? null : catalogRelativePath(catalog, raw),
          rawHash, errorType, sourceSystem);
    }
  }

  /** A downloaded, parse-ready submission: the loadable file, its raw-bytes hash, and its access info. */
  private record Prepared(Path loadable, String rawHash, OntologyAccess access) {}

  /** The result of extracting a submission into a store: the counts, the content-hash version id, and
   *  the ontology's dominant own ID-space (for the canonical iri). */
  private record Extraction(HierarchyExtractor.Result result, String versionId, @Nullable String ownNamespace) {}

  /**
   * Applies the licensing guard, downloads the submission, and expands/normalizes it to a parse-ready
   * file (decompress {@code .gz}/{@code .zip}, strip OBO {@code import:} lines). Shared by
   * {@link #ingestSubmission} and {@link #backfillLabels} so both feed the extractor identical bytes.
   */
  private Prepared prepareSubmission(String acronym, Submission sub, Path ontoDir)
      throws IOException, InterruptedException {
    return prepareSubmission(acronym, sub, ontoDir, null);
  }

  private Prepared prepareSubmission(String acronym, Submission sub, Path ontoDir, @Nullable Attempt attempt)
      throws IOException, InterruptedException {
    // Licensing guard: never download or ingest content BioPortal marks as restricted/licensed.
    OntologyAccess access = source().accessInfo(acronym);
    if (!access.isPublic()) {
      throw new IOException("Refusing to ingest restricted ontology " + acronym
          + " (viewingRestriction=" + access.viewingRestriction() + "); licensed content is not ingested");
    }
    Path raw = source().download(acronym, sub.submissionId(), ontoDir.resolve("raw"));
    if (attempt != null) attempt.retrievedAt = Instant.now().toString();
    String rawHash = sha256(raw);
    raw = retainByHash(raw, rawHash);     // keep every download, named by what it is
    if (attempt != null) {
      attempt.raw = raw;
      attempt.rawHash = rawHash;
    }
    Path loadable = decompress(raw, sub.masterFileName()); // .zip/.gz submissions must be expanded before parsing
    loadable = stripOboImports(loadable); // OBO import: declarations must be dropped before parsing
    return new Prepared(loadable, rawHash, access);
  }

  /**
   * Extracts a prepared submission into {@code store} with the exact post-processing ingest applies —
   * prune dead-end import roots, then IRI-fragment fallback labels — and returns the counts, the
   * content-hash version id, and the own ID-space. Shared so {@link #backfillLabels} reproduces a
   * snapshot's identity byte-for-byte; the label backfill gates on the returned version id matching.
   */
  private Extraction extractInto(SnapshotStore store, String acronym, Submission sub, Path loadable)
      throws Exception {
    if (EpaPfasSource.FORMAT.equals(sub.format())) {
      HierarchyExtractor.Result extracted = EpaPfasExtractor.extract(loadable, store);
      return new Extraction(extracted, store.normalizedContentHash(true), EpaPfasSource.COLLECTION_IRI);
    }
    if (sub.masterFileName() != null && !sub.masterFileName().isBlank()) {
      store.setMeta("archive_master_file", sub.masterFileName());
    }
    HierarchyExtractor.Result extracted =
        extractorFor(acronym, sub.format()).extractFromFile(loadable.toFile(), store);
    // Drop dead-end import references from the roots: unlabeled foreign classes with no labeled
    // descendant are unresolved-owl:imports dangling references, not real tree entry points.
    store.pruneDeadEndImportRoots(acronym);
    // Then give any still-unlabeled class a fallback label from its IRI fragment (matching BioPortal),
    // so label-less ontologies are searchable/browsable rather than blank. After the prune, which keys
    // on the genuinely-unlabeled state.
    store.fillMissingLabelsFromIri();
    store.properties().write(new PropertyExtractor().extract(loadable));
    // Identity includes the classes and properties of this ontology release.
    String versionId = store.normalizedContentHash(true);
    String ownNamespace = store.dominantOwnIdspace(acronym).orElse(null);
    return new Extraction(extracted, versionId, ownNamespace);
  }

  /** Extracts a retained download into {@code store} as ingest does, and returns its version id. */
  String extract(SnapshotStore store, String acronym, Submission sub, Path loadable) throws Exception {
    return extractInto(store, acronym, sub, loadable).versionId();
  }

  private static long exPropertyCount(Path snapshot) throws SQLException {
    try (SnapshotStore store = SnapshotStore.openForRead(snapshot.toString())) {
      return store.properties().count();
    }
  }

  /** Tally of a label backfill run. */
  public record BackfillSummary(int filled, int alreadyLabeled, int otherBackend, int noSubmission,
                                int mismatched, int failed, long labelsAdded) {}

  /** Marks a snapshot whose labels have been backfilled, so a resume skips it. */
  private static final String BACKFILLED_MARKER = "labels_backfilled";

  /**
   * Backfills the multilingual {@code label} table of already-ingested snapshots that predate label
   * capture. For each snapshot served from this run's source (matched by backend), re-fetches the exact
   * submission, re-extracts it into a throwaway store, and — only if the recomputed content-hash
   * version id equals the snapshot's — copies the captured labels into the existing snapshot file. The
   * version-id gate makes it fail-safe: a snapshot is enriched in place with identity-preserving labels,
   * or skipped, never rewritten with different content. Snapshots that already carry labels are skipped,
   * so the run is resumable and idempotent. {@code only} limits the run to the given acronyms (empty =
   * all). The catalog is never mutated.
   */
  public BackfillSummary backfillLabels(CatalogStore catalog, Path snapshotDir, Set<String> only)
      throws SQLException {
    int filled = 0, already = 0, otherBackend = 0, noSub = 0, mismatched = 0, failed = 0;
    long labelsAdded = 0;
    String myBackend = source().backendId();
    List<String> acronyms = new ArrayList<>();
    for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
      if (only.isEmpty() || only.contains(o.acronym())) {
        acronyms.add(o.acronym());
      }
    }
    java.util.Optional<Path> base = catalog.baseDir();
    int idx = 0;
    for (String acronym : acronyms) {
      idx++;
      for (CatalogStore.SnapshotInfo snap : catalog.listSnapshots(acronym)) {
        Path file = base.map(b -> b.resolve(snap.filePath())).orElse(Path.of(snap.filePath()));
        try {
          // Skip snapshots already processed (resumable/idempotent): either they carry captured labels,
          // or a prior backfill marked them done (a label-less ontology legitimately has zero labels).
          // initSchema migrates a pre-label snapshot to the empty label/meta tables.
          try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
            existing.initSchema();
            if (existing.labelCount() > 0 || existing.getMeta(BACKFILLED_MARKER).isPresent()) {
              already++;
              continue;
            }
          }
          // Only backfill snapshots this source can re-fetch (matched by backend).
          java.util.Optional<CatalogStore.SnapshotProvenance> prov =
              catalog.snapshotProvenance(snap.versionId(), acronym);
          String backend = prov.map(CatalogStore.SnapshotProvenance::backend).orElse("bioportal");
          if (!myBackend.equals(backend)) {
            otherBackend++;
            continue;
          }
          // Prefer the exact submission when its id was recorded; otherwise fall back to the source's
          // current latest. Either way the version-id gate below rejects any content drift, so the
          // fallback can only ever enrich the identical snapshot, never a different one.
          Integer submissionId = prov.map(CatalogStore.SnapshotProvenance::submissionId).orElse(null);
          Submission sub;
          if (submissionId != null) {
            sub = source().listSubmissions(acronym).stream()
                .filter(s -> s.submissionId() == submissionId).findFirst().orElse(null);
          } else {
            sub = source().latestSubmission(acronym);
          }
          if (sub == null) {
            noSub++;
            log.warn("[{}/{}] {}: no re-fetchable submission (id {})", idx, acronyms.size(),
                acronym, submissionId);
            continue;
          }
          Path ontoDir = snapshotDir.resolve(acronym);
          Prepared prep = prepareSubmission(acronym, sub, ontoDir);
          Path tempFile = ontoDir.resolve(prep.rawHash() + ".backfill.tmp");
          Files.deleteIfExists(tempFile);
          List<SnapshotStore.LabelRow> labels;
          String recomputed;
          try (SnapshotStore tmp = SnapshotStore.openFile(tempFile.toString())) {
            tmp.initSchema();
            recomputed = extractInto(tmp, acronym, sub, prep.loadable()).versionId();
            labels = tmp.allLabels();
          } finally {
            Files.deleteIfExists(tempFile);
          }
          if (!recomputed.equals(snap.versionId())) {
            mismatched++;
            log.warn("[{}/{}] {}: re-extraction hashed to {} not {}; leaving snapshot untouched",
                idx, acronyms.size(), acronym, recomputed, snap.versionId());
            continue;
          }
          try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
            existing.setBusyTimeoutMillis(60_000); // wait out the live server's brief read locks
            existing.initSchema();
            existing.addLabels(labels);
            existing.setMeta(BACKFILLED_MARKER, recomputed); // mark done even when there were 0 labels
          }
          filled++;
          labelsAdded += labels.size();
          log.info("[{}/{}] {} {}: +{} labels", idx, acronyms.size(), acronym, snap.versionId(), labels.size());
        } catch (Throwable e) {
          failed++;
          log.warn("[{}/{}] {} {}: backfill failed: {}", idx, acronyms.size(), acronym, snap.versionId(),
              e.toString());
          System.err.printf("FAIL %s %s: %s%n", acronym, snap.versionId(), e);
        }
      }
    }
    return new BackfillSummary(filled, already, otherBackend, noSub, mismatched, failed, labelsAdded);
  }

  /**
   * Like {@link #backfillLabels}, but re-extracts each snapshot's labels from the <b>retained local raw
   * download</b> — the file under {@code <snapshotDir>/<acronym>/raw/} whose SHA-256 equals the
   * snapshot's stored {@code file_hash} — instead of re-fetching from the source. This is the reliable
   * path once a source has drifted: BioPortal no longer serves the exact bytes a snapshot was built from
   * (its live submission moved on, or the ontology was withdrawn), so a re-download hashes to a different
   * version and the identity gate declines it (the {@code hash-mismatch} case). The retained raw is by
   * definition that exact content, so the recomputed hash matches and the labels attach. Needs no network
   * and no source credentials. Resumable/idempotent (skips snapshots already labeled or marked);
   * {@code only} limits the run to the given acronyms (empty = all).
   */
  public BackfillSummary backfillLabelsFromRaw(CatalogStore catalog, Path snapshotDir, Set<String> only)
      throws SQLException {
    int filled = 0, already = 0, noRaw = 0, drifted = 0, failed = 0;
    long labelsAdded = 0;
    List<String> acronyms = new ArrayList<>();
    for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
      if (only.isEmpty() || only.contains(o.acronym())) {
        acronyms.add(o.acronym());
      }
    }
    java.util.Optional<Path> base = catalog.baseDir();
    int idx = 0;
    for (String acronym : acronyms) {
      idx++;
      for (CatalogStore.SnapshotInfo snap : catalog.listSnapshots(acronym)) {
        Path file = base.map(b -> b.resolve(snap.filePath())).orElse(Path.of(snap.filePath()));
        try {
          try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
            existing.initSchema();
            if (existing.labelCount() > 0 || existing.getMeta(BACKFILLED_MARKER).isPresent()) {
              already++;
              continue;
            }
          }
          Path rawDir = snapshotDir.resolve(acronym).resolve("raw");
          Path raw = findRawByHash(rawDir, snap.fileHash());
          if (raw == null) {
            noRaw++;
            log.warn("[{}/{}] {}: no retained raw matches file_hash {}", idx, acronyms.size(),
                acronym, snap.fileHash());
            continue;
          }
          String archiveRoot;
          try (SnapshotStore existing = SnapshotStore.openForRead(file.toString())) {
            archiveRoot = existing.getMeta("archive_master_file").orElse(null);
          }
          Path loadable = stripOboImports(decompress(raw, archiveRoot));
          // extractInto only reads the format off the Submission; the rest is display metadata we don't need.
          Submission sub = new Submission(0, "", "", snap.format());
          Path tempFile = rawDir.resolveSibling(snap.versionId() + ".rawbackfill.tmp");
          Files.deleteIfExists(tempFile);
          List<SnapshotStore.LabelRow> labels;
          String recomputed;
          try (SnapshotStore tmp = SnapshotStore.openFile(tempFile.toString())) {
            tmp.initSchema();
            recomputed = extractInto(tmp, acronym, sub, loadable).versionId();
            labels = tmp.allLabels();
          } finally {
            Files.deleteIfExists(tempFile);
          }
          // No version-id gate here (unlike the source-refetch path): the matched file_hash already
          // proves this raw is the exact bytes the snapshot was built from, and labels are keyed by
          // concept IRI (addLabels is INSERT-OR-IGNORE on c.iri), so authentic labels attach to the right
          // concepts even when today's extractor derives a different model hash than the stored snapshot
          // (extractor evolution since ingest). A drift is noted, not fatal.
          if (!recomputed.equals(snap.versionId())) {
            drifted++;
            log.info("[{}/{}] {}: extractor drift (recomputed {} vs stored {}); labels still authentic "
                + "(raw hash matched)", idx, acronyms.size(), acronym, recomputed, snap.versionId());
          }
          try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
            existing.setBusyTimeoutMillis(60_000); // wait out the live server's brief read locks
            existing.initSchema();
            existing.addLabels(labels);
            existing.setMeta(BACKFILLED_MARKER, recomputed);
          }
          filled++;
          labelsAdded += labels.size();
          log.info("[{}/{}] {} {}: +{} labels (from local raw)", idx, acronyms.size(), acronym,
              snap.versionId(), labels.size());
        } catch (Throwable e) {
          failed++;
          log.warn("[{}/{}] {} {}: raw backfill failed: {}", idx, acronyms.size(), acronym,
              snap.versionId(), e.toString());
          System.err.printf("FAIL %s %s: %s%n", acronym, snap.versionId(), e);
        }
      }
    }
    // otherBackend is unused here (no source involved); noSubmission carries no-matching-raw, mismatched
    // carries the drift count (those were still filled — informational only).
    return new BackfillSummary(filled, already, 0, noRaw, drifted, failed, labelsAdded);
  }

  /** Marks a snapshot whose definitions have been considered, so a resume skips it. */
  private static final String DEFINED_MARKER = "definitionsBackfilled";

  /**
   * Fills in definitions for snapshots already written, from the raw download each was built from.
   *
   * The same route the label backfill takes, for the same reason: the raw matched by file hash is
   * the exact bytes the snapshot came from, so what is extracted from it is authentic even where
   * today's extractor computes a different model hash than the one stored. Definitions attach by
   * concept IRI, so a drift in the hierarchy does not misplace them.
   *
   * Additive throughout — the definition table is outside content identity, so no version id moves
   * and no pin is disturbed. Resumable: a snapshot that already holds definitions is skipped.
   */
  public BackfillSummary backfillDefinitionsFromRaw(CatalogStore catalog, Path snapshotDir, Set<String> only)
      throws SQLException {
    return backfillDefinitionsFromRaw(catalog, snapshotDir, only, false);
  }

  // Bump on changes to supported definition predicates or extraction semantics.
  private static final String DEFINITION_REVISION = "6";

  public BackfillSummary backfillDefinitionsFromRaw(CatalogStore catalog, Path snapshotDir, Set<String> only,
                                                    boolean currentOnly) throws SQLException {
    int filled = 0, already = 0, noRaw = 0, none = 0, failed = 0;
    long added = 0;
    List<String> acronyms = new ArrayList<>();
    for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
      if (only.isEmpty() || only.contains(o.acronym())) {
        acronyms.add(o.acronym());
      }
    }
    java.util.Optional<Path> base = catalog.baseDir();
    int idx = 0;
    for (String acronym : acronyms) {
      idx++;
      List<CatalogStore.SnapshotInfo> snapshots = currentOnly
          ? catalog.resolveLatest(acronym).map(List::of).orElse(List.of())
          : catalog.listSnapshots(acronym);
      for (CatalogStore.SnapshotInfo snap : snapshots) {
        String revision = DEFINITION_REVISION + ":" + snap.fileHash();
        Path file = base.map(b -> b.resolve(snap.filePath())).orElse(Path.of(snap.filePath()));
        try {
          try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
            existing.initSchema();
            if (existing.definitionCount() > 0 || revision.equals(existing.getMeta(DEFINED_MARKER).orElse(null))) {
              already++;
              continue;
            }
          }
          Path rawDir = snapshotDir.resolve(acronym).resolve("raw");
          Path raw = findRawByHash(rawDir, snap.fileHash());
          if (raw == null) {
            noRaw++;
            continue;
          }
          String archiveRoot;
          Optional<String> document;
          try (SnapshotStore existing = SnapshotStore.openForRead(file.toString())) {
            archiveRoot = existing.getMeta("archive_master_file").orElse(null);
            document = existing.uniqueFileDocumentIri();
          }
          // Retention may wrap the original file in gzip. Never trust the filename alone.
          boolean original = sha256(raw).equals(snap.fileHash());
          if (!original && !raw.toString().endsWith(".gz")) {
            throw new IOException("Retained download hash mismatch");
          }
          Path expanded = decompress(raw, archiveRoot);
          if (!original && !sha256(expanded).equals(snap.fileHash())) {
            throw new IOException("Expanded download hash mismatch");
          }
          Path loadable = stripOboImports(expanded);
          Submission sub = new Submission(0, "", "", snap.format());
          Path tempFile = Files.createTempFile(rawDir.getParent(), snap.versionId(), ".defbackfill.tmp");
          List<SnapshotStore.DefinitionRow> definitions;
          try (SnapshotStore tmp = SnapshotStore.openFile(tempFile.toString())) {
            tmp.initSchema();
            HierarchyExtractor extractor = extractorFor(acronym, sub.format());
            if (document.isPresent() && extractor instanceof OwlHierarchyExtractor owl) {
              // The retained download can have a different name. Resolve relative RDF subjects
              // against the original document IRI while reading only the hash-verified bytes.
              owl.extractWithDocumentIri(loadable.toFile(), document.get(), tmp);
            } else {
              extractInto(tmp, acronym, sub, loadable);
            }
            definitions = tmp.allDefinitions();
          } finally {
            Files.deleteIfExists(tempFile);
          }
          int written;
          try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
            existing.setBusyTimeoutMillis(60_000);
            existing.initSchema();
            existing.addDefinitions(definitions);
            written = existing.definitionCount();
            if (written == 0 && !definitions.isEmpty()) {
              throw new IOException("No extracted definition matched a stored concept IRI");
            }
            // Marked either way, so an ontology that genuinely asserts none is not retried for ever.
            existing.setMeta(DEFINED_MARKER, revision);
          }
          if (definitions.isEmpty()) {
            none++;
          } else {
            filled++;
            added += written;
          }
          log.info("[{}/{}] {} {}: +{} definitions ({} extracted from local raw)", idx, acronyms.size(), acronym,
              snap.versionId(), written, definitions.size());
        } catch (Throwable e) {
          failed++;
          log.warn("[{}/{}] {} {}: definition backfill failed: {}", idx, acronyms.size(), acronym,
              snap.versionId(), e.toString());
        }
      }
    }
    // noSubmission carries no-matching-raw; mismatched carries the count that legitimately have none.
    return new BackfillSummary(filled, already, 0, noRaw, none, failed, added);
  }

  /** Marks a snapshot whose notations have been considered, so a resume skips it. */
  private static final String NOTATED_MARKER = "notationsBackfilled";

  // Bump on changes to supported notation predicates or extraction semantics.
  private static final String NOTATION_REVISION = "1";

  /**
   * Fills in declared notations ({@code skos:notation}, {@code oboInOwl:id}) for snapshots already
   * written, from the retained raw download each was built from.
   *
   * Additive throughout — the notation table is outside content identity, so no version id moves
   * and no pin is disturbed. Resumable via {@code notationsBackfilled} in {@code meta}.
   */
  public BackfillSummary backfillNotationsFromRaw(CatalogStore catalog, Path snapshotDir, Set<String> only)
      throws SQLException {
    return backfillNotationsFromRaw(catalog, snapshotDir, only, false);
  }

  public BackfillSummary backfillNotationsFromRaw(CatalogStore catalog, Path snapshotDir, Set<String> only,
                                                  boolean currentOnly) throws SQLException {
    int filled = 0, already = 0, noRaw = 0, none = 0, failed = 0;
    long added = 0;
    List<String> acronyms = new ArrayList<>();
    for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
      if (only.isEmpty() || only.contains(o.acronym())) {
        acronyms.add(o.acronym());
      }
    }
    java.util.Optional<Path> base = catalog.baseDir();
    int idx = 0;
    for (String acronym : acronyms) {
      idx++;
      List<CatalogStore.SnapshotInfo> snapshots = currentOnly
          ? catalog.resolveLatest(acronym).map(List::of).orElse(List.of())
          : catalog.listSnapshots(acronym);
      for (CatalogStore.SnapshotInfo snap : snapshots) {
        String revision = NOTATION_REVISION + ":" + snap.fileHash();
        Path file = base.map(b -> b.resolve(snap.filePath())).orElse(Path.of(snap.filePath()));
        try {
          try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
            existing.initSchema();
            if (existing.notationCount() > 0 || revision.equals(existing.getMeta(NOTATED_MARKER).orElse(null))) {
              already++;
              continue;
            }
          }
          Path rawDir = snapshotDir.resolve(acronym).resolve("raw");
          Path raw = findRawByHash(rawDir, snap.fileHash());
          if (raw == null) {
            noRaw++;
            continue;
          }
          String archiveRoot;
          Optional<String> document;
          try (SnapshotStore existing = SnapshotStore.openForRead(file.toString())) {
            archiveRoot = existing.getMeta("archive_master_file").orElse(null);
            document = existing.uniqueFileDocumentIri();
          }
          boolean original = sha256(raw).equals(snap.fileHash());
          if (!original && !raw.toString().endsWith(".gz")) {
            throw new IOException("Retained download hash mismatch");
          }
          Path expanded = decompress(raw, archiveRoot);
          if (!original && !sha256(expanded).equals(snap.fileHash())) {
            throw new IOException("Expanded download hash mismatch");
          }
          Path loadable = stripOboImports(expanded);
          boolean unpackedArchive = expanded.getParent() != null
              && expanded.getParent().getFileName() != null
              && expanded.getParent().getFileName().toString().endsWith(".unpacked");
          List<SnapshotStore.NotationRow> notations;
          if (EpaPfasSource.FORMAT.equals(snap.format())) {
            notations = List.of();
          } else if (archiveRoot == null && !unpackedArchive && !NotationProperties.mayContainNotation(loadable)) {
            notations = List.of();
          } else {
            notations = NotationProperties.extractFromFile(loadable, document.orElse(null));
          }
          int written;
          try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
            existing.setBusyTimeoutMillis(60_000);
            existing.initSchema();
            existing.addNotations(notations);
            written = existing.notationCount();
            if (written == 0 && !notations.isEmpty()) {
              // Notation-only extraction reads every IRI subject (including headers/properties),
              // so non-zero extracted rows can legitimately match zero stored concept IRIs.
              log.warn("[{}/{}] {} {}: {} extracted notations matched no stored concept IRI",
                  idx, acronyms.size(), acronym, snap.versionId(), notations.size());
            }
            existing.setMeta(NOTATED_MARKER, revision);
          }
          if (written == 0) {
            none++;
          } else {
            filled++;
            added += written;
          }
          log.info("[{}/{}] {} {}: +{} notations ({} extracted from local raw)", idx, acronyms.size(), acronym,
              snap.versionId(), written, notations.size());
        } catch (Throwable e) {
          failed++;
          log.warn("[{}/{}] {} {}: notation backfill failed: {}", idx, acronyms.size(), acronym,
              snap.versionId(), e.toString());
        }
      }
    }
    return new BackfillSummary(filled, already, 0, noRaw, none, failed, added);
  }

  /**
   * Stores a download under the hash of its own bytes, compressed.
   *
   * The name was the source's — {@code doid.owl} — and BioPortal reuses a filename across releases,
   * so each download landed on the one before it. Nothing was deleted on purpose; DOID has fifteen
   * snapshots and six surviving files, and about a quarter of the store's snapshots have lost the
   * bytes they were built from. A content hash cannot collide with a different download, and it is
   * also what a lookup asks for, so finding one no longer means hashing a directory.
   *
   * Compressed on the way in, because these are XML and OBO text: measured on the store's own files,
   * gzip takes them to a tenth to a fifteenth of their size. What arrives already compressed is
   * stored as it came. Either way {@link #decompress} reads it back by its magic bytes.
   */
  static Path retainByHash(Path raw, String hash) throws IOException {
    if (hash == null || hash.isBlank()) {
      return raw;
    }
    boolean compressed = isCompressed(raw);
    Path kept = raw.resolveSibling(hash + (compressed ? ".raw" : ".gz"));
    if (Files.exists(kept)) {
      // The same bytes are already held: this is a re-download of a release we have.
      Files.deleteIfExists(raw);
      return kept;
    }
    if (compressed) {
      Files.move(raw, kept, StandardCopyOption.REPLACE_EXISTING);
      return kept;
    }
    Path temp = raw.resolveSibling(hash + ".gz.tmp");
    try (InputStream in = Files.newInputStream(raw);
         java.util.zip.GZIPOutputStream out =
             new java.util.zip.GZIPOutputStream(Files.newOutputStream(temp))) {
      in.transferTo(out);
    }
    Files.move(temp, kept, StandardCopyOption.REPLACE_EXISTING);
    Files.deleteIfExists(raw);
    return kept;
  }

  private static @Nullable boolean isCompressed(Path file) throws IOException {
    byte[] magic = new byte[4];
    try (InputStream in = Files.newInputStream(file)) {
      if (in.read(magic) < 4) {
        return false;
      }
    }
    boolean gz = (magic[0] & 0xff) == 0x1f && (magic[1] & 0xff) == 0x8b;
    boolean zip = magic[0] == 'P' && magic[1] == 'K' && magic[2] == 3 && magic[3] == 4;
    return gz || zip;
  }

  /**
   * The retained download a snapshot was built from, or null.
   *
   * By name first, which is the hash itself and so costs a stat. Falling back to hashing the
   * directory for downloads retained before that was the rule — those keep working, and the
   * migration renames them.
   */
  private static @Nullable Path findRawByHash(Path rawDir, String wantHash) throws IOException {
    if (wantHash == null || wantHash.isBlank() || !Files.isDirectory(rawDir)) {
      return null;
    }
    for (String suffix : new String[]{".gz", ".raw"}) {
      Path named = rawDir.resolve(wantHash + suffix);
      if (Files.isRegularFile(named)) {
        return named;
      }
    }
    try (java.util.stream.Stream<Path> entries = Files.list(rawDir)) {
      for (Path p : (Iterable<Path>) entries.sorted()::iterator) {
        if (Files.isRegularFile(p) && wantHash.equals(sha256(p))) {
          return p;
        }
      }
    }
    return null;
  }

  /**
   * Fills in definitions by fetching the source again, where the download was not retained.
   *
   * The raw-file pass is the cheap route and covers most of the corpus; it cannot help a snapshot
   * whose bytes are gone, and 284 of the 1,215 releases the index serves are in that position —
   * downloads lost to the filename collision that content-hash naming has since closed.
   *
   * Gated on identity, as the label refetch is. A source that has moved on hands back a different
   * release, and a definition is a property of the release that asserts it: attaching next year's
   * wording to this year's snapshot would put words in its mouth. So the fetch is re-extracted, its
   * version id compared with the snapshot's, and anything that does not match is left alone and
   * counted.
   *
   * What it fetches is retained on the way past, which is the lasting half of this: the next
   * extractor fix will find the bytes where this run could not.
   */
  public BackfillSummary refetchDefinitions(CatalogStore catalog, Path snapshotDir, Set<String> only,
                                            boolean currentOnly) throws SQLException {
    int filled = 0, already = 0, otherBackend = 0, noSub = 0, drifted = 0, failed = 0;
    long added = 0;
    String myBackend = source().backendId();
    List<String> acronyms = new ArrayList<>();
    for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
      if (only.isEmpty() || only.contains(o.acronym())) {
        acronyms.add(o.acronym());
      }
    }
    java.util.Optional<Path> base = catalog.baseDir();
    int idx = 0;
    for (String acronym : acronyms) {
      idx++;
      // The releases the index serves are what an author sees; an older one only matters to a pin.
      List<CatalogStore.SnapshotInfo> snapshots = currentOnly
          ? catalog.resolveLatest(acronym).map(List::of).orElse(List.of())
          : catalog.listSnapshots(acronym);
      for (CatalogStore.SnapshotInfo snap : snapshots) {
        Path file = base.map(b -> b.resolve(snap.filePath())).orElse(Path.of(snap.filePath()));
        try {
          try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
            existing.initSchema();
            if (existing.definitionCount() > 0) {
              already++;
              continue;
            }
          }
          // Only where the raw is genuinely gone. Anything still held was handled by the raw pass,
          // and a snapshot that asserts no definitions must not be re-downloaded for ever.
          Path rawDir = snapshotDir.resolve(acronym).resolve("raw");
          if (findRawByHash(rawDir, snap.fileHash()) != null) {
            already++;
            continue;
          }
          java.util.Optional<CatalogStore.SnapshotProvenance> prov =
              catalog.snapshotProvenance(snap.versionId(), acronym);
          String backend = prov.map(CatalogStore.SnapshotProvenance::backend).orElse("bioportal");
          if (!myBackend.equals(backend)) {
            otherBackend++;
            continue;
          }
          Integer submissionId = prov.map(CatalogStore.SnapshotProvenance::submissionId).orElse(null);
          Submission sub;
          if (submissionId != null) {
            sub = source().listSubmissions(acronym).stream()
                .filter(s -> s.submissionId() == submissionId).findFirst().orElse(null);
          } else {
            sub = source().latestSubmission(acronym);
          }
          if (sub == null) {
            noSub++;
            continue;
          }
          // prepareSubmission retains the download by hash on the way past.
          Prepared prep = prepareSubmission(acronym, sub, snapshotDir.resolve(acronym));
          Path tempFile = snapshotDir.resolve(acronym).resolve(prep.rawHash() + ".refetch.tmp");
          Files.deleteIfExists(tempFile);
          List<SnapshotStore.DefinitionRow> definitions;
          String recomputed;
          try (SnapshotStore tmp = SnapshotStore.openFile(tempFile.toString())) {
            tmp.initSchema();
            recomputed = extractInto(tmp, acronym, sub, prep.loadable()).versionId();
            definitions = tmp.allDefinitions();
          } finally {
            Files.deleteIfExists(tempFile);
          }
          if (!recomputed.equals(snap.versionId())) {
            drifted++;
            log.info("[{}/{}] {}: source has moved on (hashed {} not {}); left alone",
                idx, acronyms.size(), acronym, recomputed.substring(0, 12),
                snap.versionId().substring(0, 12));
            continue;
          }
          try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
            existing.setBusyTimeoutMillis(60_000);
            existing.initSchema();
            existing.addDefinitions(definitions);
            existing.setMeta(DEFINED_MARKER, String.valueOf(definitions.size()));
          }
          filled++;
          added += definitions.size();
          log.info("[{}/{}] {} {}: +{} definitions (refetched)", idx, acronyms.size(), acronym,
              snap.versionId().substring(0, 12), definitions.size());
        } catch (Throwable e) {
          failed++;
          log.warn("[{}/{}] {}: refetch failed: {}", idx, acronyms.size(), acronym, e.toString());
        }
      }
    }
    return new BackfillSummary(filled, already, otherBackend, noSub, drifted, failed, added);
  }

  /**
   * Renames every retained download to the hash of its bytes and compresses it.
   *
   * One pass over what is already on disk, so the collision that lost a quarter of the store's
   * sources cannot happen again and the space they take drops by an order of magnitude. Hashes once
   * per file — the name is the answer from then on. A file already named for its hash is left alone,
   * so this can be run again.
   */
  public RetainSummary retainRawByHash(Path snapshotDir) throws IOException {
    int renamed = 0, already = 0, failed = 0;
    long before = 0, after = 0;
    try (java.util.stream.Stream<Path> dirs = Files.list(snapshotDir)) {
      for (Path ontoDir : (Iterable<Path>) dirs.sorted()::iterator) {
        Path rawDir = ontoDir.resolve("raw");
        if (!Files.isDirectory(rawDir)) {
          continue;
        }
        List<Path> files;
        try (java.util.stream.Stream<Path> s = Files.list(rawDir)) {
          files = s.filter(Files::isRegularFile).sorted().toList();
        }
        for (Path file : files) {
          String name = file.getFileName().toString();
          if (name.matches("[0-9a-f]{64}\\.(gz|raw)")) {
            already++;
            after += Files.size(file);
            continue;
          }
          try {
            long was = Files.size(file);
            Path kept = retainByHash(file, sha256(file));
            renamed++;
            before += was;
            after += Files.size(kept);
          } catch (Exception e) {
            failed++;
            log.warn("{}: could not retain {}: {}", ontoDir.getFileName(), name, e.toString());
          }
        }
      }
    }
    return new RetainSummary(renamed, already, failed, before, after);
  }

  /** What the retention pass did, and what it saved. */
  public record RetainSummary(int renamed, int alreadyNamed, int failed, long bytesBefore, long bytesAfter) {}

  /** Tally of a store integrity check. */
  public record VerifySummary(int snapshots, int ok, int missingFile, int unreadable, int emptyConcepts,
                              int hashMismatch, int unresolvableLatest, int orphanFiles) {
    public boolean clean() {
      return missingFile + unreadable + emptyConcepts + hashMismatch + unresolvableLatest + orphanFiles == 0;
    }
  }

  /**
   * Read-only integrity check of the store. The reproducibility guarantee is only as good as snapshot
   * retention, and nothing else verifies it: this confirms every catalog snapshot row resolves to a
   * present, readable file that holds concepts; that every ontology's {@code latest} resolves to a
   * present snapshot; and reports any snapshot {@code .sqlite} on disk no checked catalog references (an
   * orphan). With {@code deep}, it also recomputes each snapshot's content hash and asserts it equals the
   * stored {@code version_id} — this reads every snapshot in full (28&nbsp;GB+), so it is opt-in. Mutates
   * nothing; problems are logged with a leading tag (MISSING FILE / UNREADABLE / EMPTY / HASH MISMATCH /
   * NO LATEST / ORPHAN FILE) and tallied.
   */
  public VerifySummary verifyStore(CatalogStore catalog, Path snapshotDir, boolean deep)
      throws SQLException, IOException {
    int total = 0, ok = 0, missingFile = 0, unreadable = 0, emptyConcepts = 0, hashMismatch = 0,
        unresolvableLatest = 0;
    java.util.Optional<Path> base = catalog.baseDir();
    for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
      for (CatalogStore.SnapshotInfo snap : catalog.listSnapshots(o.sourceSystem(), o.acronym())) {
        total++;
        Path file = base.map(b -> b.resolve(snap.filePath())).orElse(Path.of(snap.filePath()));
        if (!Files.isRegularFile(file)) {
          missingFile++;
          log.error("MISSING FILE   {} {} -> {}", o.key(), snap.versionId(), snap.filePath());
          continue;
        }
        try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
          if (s.conceptCount() == 0) { // throws below if the concept table is absent (malformed store)
            emptyConcepts++;
            log.warn("EMPTY          {} {} (0 concepts)", o.key(), snap.versionId());
            continue;
          }
          if (deep) {
            String recomputed = s.normalizedContentHash(true);
            if (!recomputed.equals(snap.versionId())) {
              hashMismatch++;
              log.error("HASH MISMATCH  {} recomputed {} != stored {}", o.key(), recomputed,
                  snap.versionId());
              continue;
            }
          }
        } catch (Exception e) {
          unreadable++;
          log.error("UNREADABLE     {} {} ({}): {}", o.key(), snap.versionId(), file, e.toString());
          continue;
        }
        ok++;
      }
      // Every served ontology should have a latest that resolves to a present snapshot file.
      java.util.Optional<CatalogStore.SnapshotInfo> latest = catalog.resolveLatest(o.sourceSystem(), o.acronym());
      if (latest.isEmpty()) {
        unresolvableLatest++;
        log.error("NO LATEST      {} (latest tag missing or dangling)", o.key());
      } else {
        Path lf = base.map(b -> b.resolve(latest.get().filePath())).orElse(Path.of(latest.get().filePath()));
        if (!Files.isRegularFile(lf)) {
          unresolvableLatest++;
          log.error("LATEST MISSING {} -> {} (file absent)", o.key(), latest.get().filePath());
        }
      }
    }
    int orphanFiles = pruneOrphans(catalog, snapshotDir, false).orphans();
    return new VerifySummary(total, ok, missingFile, unreadable, emptyConcepts, hashMismatch,
        unresolvableLatest, orphanFiles);
  }

  /** Shared files are counted separately from the active catalog and never enter the deletion list. */
  public record PruneSummary(int orphans, long bytes, int referencedPresent, boolean applied,
                             int otherCatalogs, int protectedFiles, long protectedBytes) {}

  /** Dry-run by default. Applying reserves the active and every discovered catalog before deletion. */
  public PruneSummary pruneOrphans(CatalogStore catalog, Path snapshotDir, boolean apply)
      throws SQLException, IOException {
    if (!apply) return scanOrphans(catalog, snapshotDir, false);
    PruneSummary[] result = new PruneSummary[1];
    catalog.inSnapshotTransaction(() -> result[0] = scanOrphans(catalog, snapshotDir, true));
    return result[0];
  }

  private PruneSummary scanOrphans(CatalogStore catalog, Path snapshotDir, boolean apply)
      throws SQLException, IOException {
    try (SnapshotReferences references = new SnapshotReferences()) {
      references.collect(catalog, snapshotDir, protectedCatalogs, apply);
      List<Path> orphans = new ArrayList<>();
      long bytes = 0, protectedBytes = 0;
      int referencedPresent = 0, protectedFiles = 0;
      if (Files.isDirectory(snapshotDir)) {
        Path root = snapshotDir.toRealPath();
        if (catalog.databaseFile().filter(file -> file.startsWith(root)).isPresent()) {
          throw new IOException("Snapshot directory contains the active catalog: " + root);
        }
        try (var walk = Files.walk(root)) {
          for (Path p : (Iterable<Path>) walk::iterator) {
            if (!p.getFileName().toString().endsWith(".sqlite") || p.toString().contains("/raw/")
                || !Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
            Path file = p.toRealPath();
            if (references.active(file)) {
              referencedPresent++;
            } else if (references.shared(file)) {
              protectedFiles++;
              protectedBytes += Files.size(p);
            } else {
              orphans.add(p);
              bytes += Files.size(p);
            }
          }
        }
      }
      if (apply) {
        if (!orphans.isEmpty() && referencedPresent == 0) {
          throw new IOException("refusing to prune: no catalog-referenced snapshot found under " + snapshotDir
              + " — check the catalog and snapshot paths");
        }
        // A misplaced catalog or index can also end in .sqlite. Check the entire list before
        // removing the first file so an unexpected database aborts the whole prune.
        for (Path candidate : orphans) {
          try (var snapshot = SnapshotStore.openForRead(candidate.toString())) {
            snapshot.conceptCount();
          } catch (SQLException e) {
            throw new IOException("Cannot verify snapshot before pruning: " + candidate, e);
          }
        }
        references.checkCatalogsUnchanged();
      }
      for (Path p : orphans) {
        long size = Files.size(p);
        if (apply) Files.delete(p);
        log.warn("{} {} ({} bytes)", apply ? "DELETED ORPHAN" : "ORPHAN FILE", p, size);
      }
      return new PruneSummary(orphans.size(), bytes, referencedPresent, apply,
          references.otherCatalogs(), protectedFiles, protectedBytes);
    }
  }

  /** Tally of a header-IRI backfill run. */
  public record HeaderIriSummary(int targets, int headerFound, int noHeader, int failed,
                                 int nowIdentified, int stillAcronymOnly) {}

  /**
   * Restores identity for acronym-only ontologies (item 6) from the {@code owl:Ontology} header. For
   * every ontology the catalog leaves without a canonical iri, downloads its latest submission, reads
   * the declared header IRI ({@link OntologyHeaderIri}) — cheaply, a file-head scan, not a full parse —
   * and sets it as the ontology's identity, also recording it in the served snapshot's {@code meta}.
   * A single de-confliction pass then settles collisions (a header IRI two content-distinct ontologies
   * both declare is still not a merge), so an ontology can end still acronym-only if it has no header or
   * its header collides. The catalog is written in place; {@code only} limits the run to given acronyms.
   */
  public HeaderIriSummary backfillHeaderIris(CatalogStore catalog, Path snapshotDir, Set<String> only)
      throws SQLException {
    List<String> targets = new ArrayList<>();
    for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
      if (!only.isEmpty() && !only.contains(o.acronym())) {
        continue;
      }
      if (catalog.ontologyIri(o.acronym()).isEmpty()) {
        targets.add(o.acronym());
      }
    }
    int headerFound = 0, noHeader = 0, failed = 0, i = 0;
    java.util.Optional<Path> base = catalog.baseDir();
    for (String acronym : targets) {
      i++;
      try {
        Submission sub = source().latestSubmission(acronym); // the header IRI is stable across versions
        Prepared prep = prepareSubmission(acronym, sub, snapshotDir.resolve(acronym));
        java.util.Optional<String> header = OntologyHeaderIri.fromFile(prep.loadable());
        if (header.isEmpty()) {
          noHeader++;
          log.info("[{}/{}] {}: no owl:Ontology header IRI", i, targets.size(), acronym);
          continue;
        }
        catalog.setOntologyIri(acronym, requireNonNull(OntologyIri.canonical(header.get())), header.get());
        // Persist the declared IRI in the served snapshot too, so a later re-derivation keeps it.
        for (CatalogStore.SnapshotInfo snap : catalog.listSnapshots(acronym)) {
          Path file = base.map(b -> b.resolve(snap.filePath())).orElse(Path.of(snap.filePath()));
          try (SnapshotStore s = SnapshotStore.openFile(file.toString())) {
            s.setBusyTimeoutMillis(60_000);
            s.initSchema();
            s.setMeta("ontology_iri", header.get());
          }
        }
        headerFound++;
        log.info("[{}/{}] {}: header IRI {}", i, targets.size(), acronym, header.get());
      } catch (Throwable e) {
        failed++;
        log.warn("[{}/{}] {}: header backfill failed: {}", i, targets.size(), acronym, e.toString());
        System.err.printf("FAIL %s: %s%n", acronym, e);
      }
    }
    // Settle collisions among the newly-set header IRIs, and against existing identities.
    IriDeconfliction.run(catalog, true);
    int stillAcronymOnly = 0;
    for (String acronym : targets) {
      if (catalog.ontologyIri(acronym).isEmpty()) {
        stillAcronymOnly++;
      }
    }
    return new HeaderIriSummary(targets.size(), headerFound, noHeader, failed,
        targets.size() - stillAcronymOnly, stillAcronymOnly);
  }

  /**
   * The path to record for a snapshot: relative to the catalog's directory when possible, so the
   * store (catalog + snapshots) can be copied anywhere and served without rewriting paths. Uses
   * forward slashes so the stored value is portable across operating systems. Falls back to the
   * absolute path for an in-memory catalog (no base directory to relativize against).
   */
  private static String catalogRelativePath(CatalogStore catalog, Path snapshotFile) {
    Path abs = snapshotFile.toAbsolutePath().normalize();
    return catalog.baseDir()
        .map(base -> base.toAbsolutePath().normalize().relativize(abs).toString()
            .replace(java.io.File.separatorChar, '/'))
        .orElse(abs.toString());
  }

  private static void setLatestQuietly(CatalogStore catalog, String sourceSystem, String acronym, String versionId) {
    try {
      catalog.setTag(sourceSystem, acronym, CatalogStore.TAG_LATEST, versionId);
    } catch (SQLException e) {
      throw new RuntimeException("Failed to set latest tag for " + SourceKey.of(sourceSystem, acronym), e);
    }
  }

  /**
   * BioPortal sometimes serves a submission as a {@code .gz} or {@code .zip} archive. OWLAPI does
   * not expand those (it feeds the archive bytes to the XML parser and fails with "Content is not
   * allowed in prolog"). Detect the archive by its magic bytes and expand the ontology to a sibling
   * file, which is what the extractor parses. ZIP members and import catalogs are retained;
   * multi-document archives require the submission's declared master file.
   */
  static Path decompress(Path raw) throws IOException {
    return decompress(raw, null);
  }

  static Path decompress(Path raw, @Nullable String masterFileName) throws IOException {
    byte[] magic = new byte[4];
    try (InputStream in = Files.newInputStream(raw)) { in.read(magic); }
    boolean gz = (magic[0] & 0xff) == 0x1f && (magic[1] & 0xff) == 0x8b;
    boolean zip = magic[0] == 'P' && magic[1] == 'K' && magic[2] == 3 && magic[3] == 4;
    if (!gz && !zip) return raw;
    Path out = raw.resolveSibling(raw.getFileName() + ".expanded");
    if (gz) {
      try (InputStream in = new GZIPInputStream(Files.newInputStream(raw))) {
        Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
      }
      return out;
    }
    return OntologyArchive.expand(raw, masterFileName);
  }

  /**
   * Removes {@code import:} declarations from an OBO file before it is parsed. OWLAPI's OBO→OWL
   * converter ({@code OWLAPIObo2Owl}) resolves each {@code import:} over the network with a
   * hardcoded default loader configuration, so the {@link org.semanticweb.owlapi.model.MissingImportHandlingStrategy#SILENT}
   * the extractors set on their own load is ignored: an unreachable import (e.g. PECO's
   * {@code exposure-envo_pattern.owl}, a GitHub 404) aborts the whole load with an
   * {@code UnloadableImportException}. Stripping the declarations is the OBO equivalent of the
   * SILENT policy the RDF/XML path already applies — each ontology's own asserted hierarchy is
   * extracted; imported reference ontologies (ChEBI, ENVO, …) are out of scope and would otherwise
   * flood the snapshot with foreign classes. IRIs referenced as parents survive as bare, parentless
   * concept endpoints, exactly as an unresolved import leaves them on the OWL path.
   *
   * Only OBO input (identified by a {@code format-version:} header) that actually carries
   * {@code import:} lines is rewritten, to a sibling {@code .noimports} file; anything else is
   * returned unchanged.
   */
  static Path stripOboImports(Path loadable) throws IOException {
    // Ontology downloads can exceed a gigabyte; detection must not retain every line in memory.
    boolean isObo = false;
    boolean hasImport = false;
    try (var reader = Files.newBufferedReader(loadable)) {
      for (String line; (line = reader.readLine()) != null;) {
        if (line.startsWith("format-version:")) isObo = true;
        else if (line.startsWith("import:")) hasImport = true;
        if (isObo && hasImport) break;
      }
    }
    if (!isObo || !hasImport) return loadable;
    Path out = loadable.resolveSibling(loadable.getFileName() + ".noimports");
    try (var reader = Files.newBufferedReader(loadable); var writer = Files.newBufferedWriter(out)) {
      for (String line; (line = reader.readLine()) != null;) {
        if (!line.startsWith("import:")) { writer.write(line); writer.newLine(); }
      }
    }
    return out;
  }

  static String sha256(Path file) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      try (InputStream in = Files.newInputStream(file)) {
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) {
          digest.update(buf, 0, n);
        }
      }
      StringBuilder sb = new StringBuilder();
      for (byte b : digest.digest()) {
        sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
      }
      return sb.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /**
   * The ingest source named by {@code --source}: {@code bioportal} (default; needs
   * {@code BIOPORTAL_API_KEY}), {@code obofoundry} (public; {@code release} targets a dated PURL,
   * or null for the current release), or {@code epa-pfas} (needs {@code CEDAR_COMP_TOX_API_KEY}).
   * Exits the process on an unknown name or a missing BioPortal key. Package-visible for testing
   * the selection without the network.
   */
  static SubmissionSource selectSource(String sourceName, @Nullable String release) {
    if ("epa-pfas".equals(sourceName)) {
      return new EpaPfasSource(System.getenv("CEDAR_COMP_TOX_API_KEY"));
    }
    if ("obofoundry".equals(sourceName)) {
      return new OboFoundrySubmissionSource(release);
    }
    if ("bioportal".equals(sourceName)) {
      String apiKey = System.getenv("BIOPORTAL_API_KEY");
      if (apiKey == null || apiKey.isBlank()) {
        System.err.println("BIOPORTAL_API_KEY environment variable is not set");
        System.exit(2);
      }
      return new BioPortalDownloader(apiKey);
    }
    System.err.println("Unknown --source '" + sourceName + "' (expected bioportal, obofoundry, url, or epa-pfas)");
    System.exit(2);
    throw new IllegalStateException("unreachable"); // System.exit does not return
  }

  /**
   * Overload adding two source options: {@code --source url} downloads from {@code --url <URL>} with an
   * optional {@code --format} ({@code OWL} default, or {@code SKOS}) and {@code --backend} label; and a
   * {@code --base-url} pointing {@code --source bioportal} at any OntoPortal instance (AgroPortal,
   * EcoPortal, …) instead of BioPortal — same REST API, its own {@code BIOPORTAL_API_KEY}. Any other
   * combination delegates to {@link #selectSource(String, String)}.
   */
  static SubmissionSource selectSource(String sourceName, @Nullable String release, @Nullable String url, @Nullable String format,
                                       @Nullable String backend, @Nullable String baseUrl) {
    if ("url".equals(sourceName)) {
      if (url == null || url.isBlank()) {
        System.err.println("--source url requires --url <URL>");
        System.exit(2);
        throw new AssertionError("System.exit returned");
      }
      return new DirectUrlSubmissionSource(url, format, backend);
    }
    if ("bioportal".equals(sourceName) && ((baseUrl != null && !baseUrl.isBlank()) || (backend != null && !backend.isBlank()))) {
      String apiKey = System.getenv("BIOPORTAL_API_KEY");
      if (apiKey == null || apiKey.isBlank()) {
        System.err.println("BIOPORTAL_API_KEY environment variable is not set (the OntoPortal instance's key)");
        System.exit(2);
      }
      String resolvedBase = baseUrl != null && !baseUrl.isBlank() ? baseUrl : "https://data.bioontology.org";
      return new BioPortalDownloader(apiKey, resolvedBase, backend);
    }
    return selectSource(sourceName, release);
  }

  /** Every option {@link #main} reads, so a refused one can be checked against the whole list. */
  static final String USAGE = String.join("\n",
      "Usage: IngestJob <catalogPath> <snapshotDir> [options] <acronym> [acronym...]",
      "  Ingest:      [--source bioportal|obofoundry|url|epa-pfas] [--source-system <name>] [--url <URL>]",
      "               [--format OWL|SKOS] [--backend <name>] [--base-url <ontoportal-api>] [--release <date>]",
      "               [--all] [--valuesets] [--submission <id>] [--presentation <public-resource-profile.json>]",
      "  Maintenance: --backfill-labels | --backfill-labels-from-raw | --backfill-definitions-from-raw [--current-only]",
      "               | --backfill-notations-from-raw [--current-only] | --backfill-source-systems [--apply]",
      "               | --refetch-definitions [--current-only] | --retain-raw-by-hash | --backfill-header-iri",
      "               | --verify [--deep] | --prune-orphans [--apply] [--protect-catalog <file> ...]");

  /**
   * An argument the options did not consume is an acronym, unless it looks like an option. Before
   * this check a mistyped option, such as --valueset, was taken for an acronym: the run tried to
   * ingest an ontology by that name, and the operation the operator meant never ran.
   */
  static String acronymOrRefuse(String argument) {
    if (argument.startsWith("-")) {
      throw new IllegalArgumentException("Unrecognized option, or an option missing its value: " + argument);
    }
    return argument;
  }

  public static void main(String[] args) throws Exception {
    if (args.length < 3) {
      System.err.println(USAGE);
      System.exit(2);
    }
    Path catalogPath = Path.of(args[0]);
    Path snapshotDir = Path.of(args[1]);
    List<Path> protectedCatalogs = new ArrayList<>();

    boolean all = false;
    boolean valuesets = false;
    boolean backfillLabels = false;
    boolean backfillLabelsFromRaw = false;
    boolean backfillDefinitionsFromRaw = false;
    boolean backfillNotationsFromRaw = false;
    boolean retainRawByHash = false;
    boolean refetchDefinitions = false;
    boolean currentOnly = false;
    boolean backfillHeaderIri = false;
    boolean backfillSourceSystems = false;
    boolean verify = false;
    boolean deep = false;
    boolean pruneOrphans = false;
    boolean apply = false;
    boolean includeExamples = false;
    boolean setLatest = false;
    List<Path> fhirPackages = new ArrayList<>();
    String sourceName = "bioportal";
    String sourceSystem = null;
    String oboRelease = null;
    String url = null;
    String format = null;
    String backend = null;
    String baseUrl = null;
    String presentationFile = null;
    List<Integer> submissionIds = new ArrayList<>();
    List<String> acronyms = new ArrayList<>();
    try {
      for (int i = 2; i < args.length; i++) {
        if ("--all".equals(args[i])) {
          all = true;
        } else if ("--valuesets".equals(args[i])) {
          valuesets = true;
        } else if ("--backfill-labels".equals(args[i])) {
          backfillLabels = true;
        } else if ("--backfill-labels-from-raw".equals(args[i])) {
          backfillLabelsFromRaw = true;
        } else if ("--backfill-definitions-from-raw".equals(args[i])) {
          backfillDefinitionsFromRaw = true;
        } else if ("--backfill-notations-from-raw".equals(args[i])) {
          backfillNotationsFromRaw = true;
        } else if ("--retain-raw-by-hash".equals(args[i])) {
          retainRawByHash = true;
        } else if ("--refetch-definitions".equals(args[i])) {
          refetchDefinitions = true;
        } else if ("--current-only".equals(args[i])) {
          currentOnly = true;
        } else if ("--verify".equals(args[i])) {
          verify = true;
        } else if ("--deep".equals(args[i])) {
          deep = true;
        } else if ("--prune-orphans".equals(args[i])) {
          pruneOrphans = true;
        } else if ("--protect-catalog".equals(args[i]) && i + 1 < args.length) {
          protectedCatalogs.add(Path.of(args[++i]));
        } else if ("--apply".equals(args[i])) {
          apply = true;
        } else if ("--backfill-header-iri".equals(args[i])) {
          backfillHeaderIri = true;
        } else if ("--backfill-source-systems".equals(args[i])) {
          backfillSourceSystems = true;
        } else if ("--package".equals(args[i]) && i + 1 < args.length) {
          fhirPackages.add(Path.of(args[++i]));
        } else if ("--include-examples".equals(args[i])) {
          includeExamples = true;
        } else if ("--set-latest".equals(args[i])) {
          setLatest = true;
        } else if ("--source".equals(args[i]) && i + 1 < args.length) {
          sourceName = args[++i];
        } else if ("--source-system".equals(args[i]) && i + 1 < args.length) {
          sourceSystem = args[++i];
        } else if ("--release".equals(args[i]) && i + 1 < args.length) {
          oboRelease = args[++i];
        } else if ("--url".equals(args[i]) && i + 1 < args.length) {
          url = args[++i];
        } else if ("--format".equals(args[i]) && i + 1 < args.length) {
          format = args[++i];
        } else if ("--backend".equals(args[i]) && i + 1 < args.length) {
          backend = args[++i];
        } else if ("--presentation".equals(args[i]) && i + 1 < args.length) {
          presentationFile = args[++i];
        } else if ("--base-url".equals(args[i]) && i + 1 < args.length) {
          baseUrl = args[++i];
        } else if ("--submission".equals(args[i]) && i + 1 < args.length) {
          submissionIds.add(Integer.parseInt(args[++i]));
        } else {
          acronyms.add(acronymOrRefuse(args[i]));
        }
      }
    } catch (IllegalArgumentException refused) {
      // A malformed --submission value lands here too, as a NumberFormatException.
      System.err.println(refused.getMessage());
      System.err.println(USAGE);
      System.exit(2);
    }

    // A raw-file backfill, the integrity check, and the orphan prune read only local files, so they need
    // no source or credentials.
    boolean fhirPackageMode = "fhir-package".equalsIgnoreCase(sourceName);
    SubmissionSource source = (backfillLabelsFromRaw || backfillDefinitionsFromRaw || backfillNotationsFromRaw
        || backfillSourceSystems || verify || pruneOrphans || fhirPackageMode)
        ? null : selectSource(sourceName, oboRelease, url, format, backend, baseUrl);
    if (source instanceof EpaPfasSource) valuesets = true;
    IngestJob job = new IngestJob(source).withSourceSystem(sourceSystem);
    if (!protectedCatalogs.isEmpty() && !pruneOrphans && !verify) {
      throw new IllegalArgumentException("--protect-catalog requires --prune-orphans or --verify");
    }
    job.protectedCatalogs.addAll(protectedCatalogs);
    if (pruneOrphans) {
      if (verify || deep || backfillLabels || backfillLabelsFromRaw || backfillDefinitionsFromRaw
          || backfillNotationsFromRaw || backfillHeaderIri || refetchDefinitions || retainRawByHash || all
          || valuesets || currentOnly || !acronyms.isEmpty() || !submissionIds.isEmpty()) {
        throw new IllegalArgumentException("Run --prune-orphans separately from other operations");
      }
      if (!Files.isRegularFile(catalogPath) || !Files.isDirectory(snapshotDir)) {
        throw new IOException("Pruning requires an existing catalog and snapshot directory");
      }
      try (CatalogStore catalog = apply ? CatalogStore.openFile(catalogPath.toString())
          : CatalogStore.openForRead(catalogPath.toString())) {
        catalog.setBusyTimeoutMillis(60_000);
        PruneSummary p = job.pruneOrphans(catalog, snapshotDir, apply);
        System.out.printf("prune-orphans %s: %d active, %d protected by %d other catalogs (%d bytes), "
                + "%d orphan files (%d bytes)%n", p.applied() ? "APPLIED" : "dry-run",
            p.referencedPresent(), p.protectedFiles(), p.otherCatalogs(), p.protectedBytes(), p.orphans(), p.bytes());
      }
      return;
    }
    Files.createDirectories(snapshotDir);
    if (presentationFile != null) {
      job.presentationOverride = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
          Path.of(presentationFile).toFile(), org.metadatacenter.terms.store.SourcePresentation.class);
    }
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.setBusyTimeoutMillis(60_000); // wait out a live server's brief catalog read locks
      catalog.initSchema();
      if (backfillLabels) {
        IngestJob.BackfillSummary sum =
            job.backfillLabels(catalog, snapshotDir, new java.util.HashSet<>(acronyms));
        System.out.printf(
            "backfill-labels: %d filled (+%d labels), %d already labeled, %d other-backend, "
                + "%d no-submission, %d hash-mismatch, %d failed%n",
            sum.filled(), sum.labelsAdded(), sum.alreadyLabeled(), sum.otherBackend(),
            sum.noSubmission(), sum.mismatched(), sum.failed());
        return;
      }
      if (backfillLabelsFromRaw) {
        IngestJob.BackfillSummary sum =
            job.backfillLabelsFromRaw(catalog, snapshotDir, new java.util.HashSet<>(acronyms));
        System.out.printf(
            "backfill-labels-from-raw: %d filled (+%d labels; %d of them despite extractor-drift), "
                + "%d already labeled, %d no-matching-raw, %d failed%n",
            sum.filled(), sum.labelsAdded(), sum.mismatched(), sum.alreadyLabeled(),
            sum.noSubmission(), sum.failed());
        return;
      }
      if (backfillDefinitionsFromRaw) {
        IngestJob.BackfillSummary sum =
            job.backfillDefinitionsFromRaw(catalog, snapshotDir, new java.util.HashSet<>(acronyms), currentOnly);
        System.out.printf(
            "backfill-definitions-from-raw: %d filled (+%d definitions), %d already done, "
                + "%d assert none, %d no-matching-raw, %d failed%n",
            sum.filled(), sum.labelsAdded(), sum.alreadyLabeled(), sum.mismatched(),
            sum.noSubmission(), sum.failed());
        if (sum.failed() > 0) throw new IOException("Definition backfill incomplete");
        return;
      }
      if (backfillNotationsFromRaw) {
        IngestJob.BackfillSummary sum =
            job.backfillNotationsFromRaw(catalog, snapshotDir, new java.util.HashSet<>(acronyms), currentOnly);
        System.out.printf(
            "backfill-notations-from-raw: %d filled (+%d notations), %d already done, "
                + "%d assert none, %d no-matching-raw, %d failed%n",
            sum.filled(), sum.labelsAdded(), sum.alreadyLabeled(), sum.mismatched(),
            sum.noSubmission(), sum.failed());
        if (sum.failed() > 0) throw new IOException("Notation backfill incomplete");
        return;
      }
      if (refetchDefinitions) {
        IngestJob.BackfillSummary sum = job.refetchDefinitions(
            catalog, snapshotDir, new java.util.HashSet<>(acronyms), currentOnly);
        System.out.printf(
            "refetch-definitions: %d filled (+%d definitions), %d already held or still have raw, "
                + "%d other-backend, %d no-submission, %d source moved on, %d failed%n",
            sum.filled(), sum.labelsAdded(), sum.alreadyLabeled(), sum.otherBackend(),
            sum.noSubmission(), sum.mismatched(), sum.failed());
        return;
      }
      if (retainRawByHash) {
        IngestJob.RetainSummary sum = job.retainRawByHash(snapshotDir);
        System.out.printf("retain-raw-by-hash: %d renamed, %d already named, %d failed; %.1f GB -> %.1f GB%n",
            sum.renamed(), sum.alreadyNamed(), sum.failed(),
            sum.bytesBefore() / 1073741824.0, sum.bytesAfter() / 1073741824.0);
        return;
      }
      if (verify) {
        IngestJob.VerifySummary v = job.verifyStore(catalog, snapshotDir, deep);
        System.out.printf(
            "verify%s: %d snapshots — %d ok, %d missing-file, %d unreadable, %d empty, %d hash-mismatch, "
                + "%d unresolvable-latest, %d orphan-files%n",
            deep ? " (deep)" : "", v.snapshots(), v.ok(), v.missingFile(), v.unreadable(),
            v.emptyConcepts(), v.hashMismatch(), v.unresolvableLatest(), v.orphanFiles());
        if (!v.clean()) {
          System.err.println("STORE INTEGRITY: problems found (see the tagged lines above); exit 1.");
          System.exit(1);
        }
        return;
      }
      if (backfillHeaderIri) {
        catalog.setBusyTimeoutMillis(60_000); // write identity while the server reads the catalog
        IngestJob.HeaderIriSummary sum =
            job.backfillHeaderIris(catalog, snapshotDir, new java.util.HashSet<>(acronyms));
        System.out.printf(
            "backfill-header-iri: %d acronym-only targets — %d header found, %d no header, %d failed; "
                + "after de-confliction: %d now identified, %d still acronym-only%n",
            sum.targets(), sum.headerFound(), sum.noHeader(), sum.failed(),
            sum.nowIdentified(), sum.stillAcronymOnly());
        return;
      }
      if (fhirPackageMode) {
        if (fhirPackages.isEmpty()) {
          throw new IllegalArgumentException("--source fhir-package requires at least one --package <path.tgz>");
        }
        FhirPackageCodeSystemIngestor ingestor = new FhirPackageCodeSystemIngestor(
            catalog, snapshotDir, includeExamples, setLatest);
        for (Path pkg : fhirPackages) {
          FhirPackageCodeSystemIngestor.Report r = ingestor.ingestPackage(pkg);
          System.out.printf("fhir-package %s@%s: scanned=%d, ingested=%d, reused=%d, skipped=%d, failed=%d%n",
              r.packageName(), r.packageVersion(), r.scannedCodeSystems(), r.ingested(),
              r.reused(), r.skipped(), r.failed());
          if (r.failed() > 0) {
            throw new IOException("FHIR package ingest had " + r.failed() + " failure(s) for " + pkg);
          }
        }
        return;
      }
      if (backfillSourceSystems) {
        int candidates = 0;
        int reassigned = 0;
        for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
          if (!SourceKey.DEFAULT_SYSTEM.equals(o.sourceSystem())) continue;
          if (!acronyms.isEmpty() && !acronyms.contains(o.acronym())) continue;
          var latest = catalog.resolveLatest(o.sourceSystem(), o.acronym());
          if (latest.isEmpty()) continue;
          Path snapFile = catalog.baseDir().map(b -> b.resolve(latest.get().filePath()))
              .orElse(Path.of(latest.get().filePath()));
          String targetSystem = null;
          if (Files.isRegularFile(snapFile)) {
            try (SnapshotStore s = SnapshotStore.openForRead(snapFile.toString())) {
              var presJson = s.getMeta(org.metadatacenter.terms.store.SourcePresentation.META_KEY);
              if (presJson.isPresent()) {
                var pres = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(presJson.get(), org.metadatacenter.terms.store.SourcePresentation.class);
                String sys = SourceKey.normalizeSystem(pres.sourceSystem());
                if (!SourceKey.DEFAULT_SYSTEM.equals(sys)) {
                  targetSystem = sys;
                }
              }
            }
          }
          if (targetSystem == null && sourceSystem != null && !sourceSystem.isBlank()) {
            targetSystem = SourceKey.normalizeSystem(sourceSystem);
          }
          if (targetSystem == null || SourceKey.DEFAULT_SYSTEM.equals(targetSystem)) continue;
          candidates++;
          System.out.printf("%s %s -> %s%n", apply ? "REASSIGN" : "DRY-RUN ", o.key(),
              SourceKey.of(targetSystem, o.acronym()));
          if (apply && catalog.reassignSourceSystem(o.sourceSystem(), o.acronym(), targetSystem)) {
            reassigned++;
          }
        }
        System.out.printf("backfill-source-systems %s: %d candidates, %d reassigned%n",
            apply ? "APPLIED" : "dry-run", candidates, reassigned);
        return;
      }
      for (String acronym : acronyms) {
        if (!submissionIds.isEmpty()) {
          // Ingest specific historical submissions without moving the latest tag.
          List<Submission> subs = job.source().listSubmissions(acronym);
          for (int id : submissionIds) {
            Submission sub = subs.stream().filter(s -> s.submissionId() == id).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No submission " + id + " for " + acronym));
            IngestResult r = job.ingestSubmission(catalog, acronym, sub, snapshotDir, false);
            System.out.printf("%s submission %d (%s): version %s, %d classes, %d edges%n",
                acronym, id, sub.format(), r.versionId(), r.classCount(), r.edgeCount());
          }
          if (valuesets) {
            catalog.setOntologyKind(job.effectiveSourceSystem(), acronym, CatalogStore.KIND_VALUE_SET_COLLECTION);
          }
        } else if (all) {
          List<IngestResult> rs = valuesets
              ? job.ingestAllValueSetCollection(catalog, acronym, snapshotDir)
              : job.ingestAll(catalog, acronym, snapshotDir);
          System.out.printf("%s%s: ingested %d versions (latest -> %s)%n",
              valuesets ? "[value-set collection] " : "", acronym, rs.size(),
              rs.stream().max(Comparator.comparingInt(IngestResult::submissionId))
                  .map(IngestResult::versionId).orElse("none"));
        } else {
          IngestResult r = valuesets
              ? job.ingestValueSetCollectionLatest(catalog, acronym, snapshotDir)
              : job.ingestLatest(catalog, acronym, snapshotDir);
          System.out.printf("%s%s: version %s, %d classes, %d edges -> %s%n",
              valuesets ? "[value-set collection] " : "", acronym, r.versionId(), r.classCount(),
              r.edgeCount(), r.snapshotFile());
        }
      }
    }
  }
}
