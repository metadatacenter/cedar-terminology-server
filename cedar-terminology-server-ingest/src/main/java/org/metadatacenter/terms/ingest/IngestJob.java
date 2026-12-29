package org.metadatacenter.terms.ingest;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotLabelIndex;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SnapshotReferences;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.TagHistory;
import org.metadatacenter.terms.store.UnversionedSource;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
  private ImportFetcher importFetcher = new ImportFetcher();
  private boolean legacyLiveImports;

  public IngestJob(@Nullable SubmissionSource source) {
    this.source = source;
  }

  /** Overrides the addressing {@code source_system} under which ingested snapshots are registered. */
  public IngestJob withSourceSystem(@Nullable String sourceSystem) {
    this.sourceSystemOverride = sourceSystem == null || sourceSystem.isBlank()
        ? null : SourceKey.normalizeSystem(sourceSystem);
    return this;
  }

  /** Fetches the imports a download does not bundle through {@code fetcher}, for a test's limits or server. */
  IngestJob withImportFetcher(ImportFetcher fetcher) {
    this.importFetcher = fetcher;
    return this;
  }

  /**
   * Lets a backfill of a snapshot extracted before import manifests existed fetch the imports its download does not
   * bundle, unarchived, instead of refusing it ({@link ImportSession.Mode#LEGACY_LIVE}).
   */
  public IngestJob withLegacyLiveImports(boolean live) {
    this.legacyLiveImports = live;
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
   * Ingests the latest release of a value-set collection and points {@code latest} at it. A
   * collection is fetched, hashed, and snapshotted through the exact same content-hash mechanism as
   * an ontology ({@link #ingestSubmission}); the only difference is that the catalog row is marked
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
    for (int n = 0; n < submissions.size(); n++) {
      Submission sub = submissions.get(n);
      try {
        results.add(ingestSubmission(catalog, acronym, sub, snapshotDir, n == submissions.size() - 1));
      } catch (Exception e) {
        log.warn("Skipping {} submission {} (version {}): {}",
            acronym, sub.submissionId(), sub.version(), e.getMessage());
      }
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
    SourceKey key = SourceKey.of(sourceSystem, acronym);
    var declaration = SourceDeclaration.read(prep.loadable(), sub.format(), acronym);
    String headerIri = declaration.iri();
    boolean publisherMondo = key.equals(SourceKey.bioPortal("MONDO")) && "obofoundry".equals(source().backendId());
    if (publisherMondo && !"http://purl.obolibrary.org/obo/mondo.owl".equals(headerIri)) {
      throw new IOException("Expected the full MONDO ontology declaration from OBO Foundry");
    }

    if (key.equals(SourceKey.bioPortal("MARC-LANGUAGES")) && "loc".equals(source().backendId())
        && (!"SKOS".equals(sub.format()) || !MARC_SCHEME.equals(headerIri))) {
      throw new IOException("Expected the Library of Congress MARC language scheme");
    }
    boolean vivoCore = key.equals(SourceKey.bioPortal("VIVO")) && "vivo-core".equals(source().backendId());
    if (vivoCore && (!VIVO_SHA256.equals(rawHash) || !"http://vivoweb.org/ontology/core".equals(headerIri))) {
      throw new IOException("Expected the reviewed VIVO Core 1.8.0 release");
    }

    Path tempFile = Files.createTempFile(ontoDir, rawHash + "-", ".sqlite.tmp");
    HierarchyExtractor.Result extracted;
    String versionId;
    Submission observed;
    List<SnapshotStore.NotationRow> observedNotations = List.of();
    boolean observedCaptured = false;
    Boolean observedCaseSensitive = null;
    String observedNotationDigest = null;
    try (SnapshotStore store = SnapshotStore.openFile(tempFile.toString());
         ExtractionContext context = captureContext(sourceSystem, acronym, sub, prep)) {
      store.initSchema();
      Extraction ex = extractInto(store, acronym, sub, prep.loadable(), context);
      if (vivoCore) {
        observed = new Submission(sub.submissionId(), "1.8.0", sub.released(), sub.format(), sub.masterFileName());
      } else {
        observed = publisherMondo ? mondoRelease(sub, context.imports().rootVersionIri()) : sub;
      }
      recordCurrentEnrichment(store, rawHash, context.notationProperties());
      long hazards = store.v1FramingHazards();
      if (hazards > 0) {
        // The identity is computed in the length-prefixed form, which frames these values unambiguously. The count
        // records how many values the original form would have framed ambiguously.
        store.setMeta("content_v1_framing_hazards", Long.toString(hazards));
        log.info("{} submission {}: {} values hold a tab, line feed or NUL; the length-prefixed identity frames them "
            + "unambiguously", SourceKey.of(sourceSystem, acronym), sub.submissionId(), hazards);
      }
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
      observedNotations = store.allNotations();
      observedCaptured = store.notationsCaptured();
      observedCaseSensitive = store.codeCaseSensitive();
      observedNotationDigest = store.notationMapDigest();
    } catch (Throwable e) {
      Files.deleteIfExists(tempFile);
      throw new IOException("Extraction failed for " + SourceKey.of(sourceSystem, acronym)
          + " submission " + sub.submissionId(), e);
    }
    if (!nonEmptyRelease(tempFile)) {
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
    var decision = SourceOwnership.assess(new SourceOwnership.Claim(key, versionId, rawHash, headerIri, declaration.issue()));
    String incomingIri = decision.iri();
    if (incomingIri == null) log.warn("Captured {} without a publishable source identity: {}", key, decision.reason());
    List<SnapshotStore.NotationRow> observedNotationsFinal = observedNotations;
    boolean observedCapturedFinal = observedCaptured;
    Boolean observedCaseSensitiveFinal = observedCaseSensitive;
    String observedNotationDigestFinal = observedNotationDigest;
    String displayName = access.name() != null && !access.name().isBlank() ? access.name()
        : OntologyHeaderTitle.fromFile(prep.loadable()).filter(t -> !t.isBlank()).orElse(acronym);
    try {
      catalog.inSnapshotTransaction(() -> {
        var current = catalog.resolveLatest(sourceSystem, acronym);
        var held = catalog.ontologyIri(sourceSystem, acronym);
        // A capture may keep an unresolved source for inspection. A refresh must never
        // advance a bound source to an unverified identity, even on an equal-content retry.
        var existing = catalog.resolveVersion(sourceSystem, acronym, versionId);
        if (setAsLatest && current.isEmpty() && held.isPresent()
            && (!held.get().equals(incomingIri) || SourceOwnership.hasPeer(catalog, key, held.get()))) {
          throw new IOException("Existing source identity requires review for " + key);
        }
        if (setAsLatest && current.isPresent()) {
          var prior = catalog.snapshotIdentity(sourceSystem, acronym, current.get().versionId()).orElseThrow();
          if (!java.util.Objects.equals(held.orElse(null), prior.iri())
              || held.isEmpty() && !versionId.equals(current.get().versionId())
              || held.isPresent() && (!held.get().equals(incomingIri) || SourceOwnership.hasPeer(catalog, key, held.get()))) {
            throw new IOException("Ontology identity changed or disputed for " + key + ". Review before promotion");
          }
        }
        if (setAsLatest && existing.isPresent()) {
          var old = catalog.snapshotIdentity(sourceSystem, acronym, versionId).orElseThrow();
          String expected = current.isEmpty() ? incomingIri : held.orElse(null);
          if (!java.util.Objects.equals(expected, old.iri())) {
            throw new IOException("Frozen identity disagrees with current source for " + key);
          }
        }
        if (!setAsLatest) {
          if (incomingIri == null || SourceOwnership.hasPeer(catalog, key, incomingIri)
              || existing.isPresent() && !incomingIri.equals(
                  catalog.snapshotIdentity(sourceSystem, acronym, versionId).orElseThrow().iri())) {
            throw new IOException("Historical identity requires review for " + key);
          }
        }
        if (existing.isPresent()) {
          publishedFile[0] = Path.of(existing.get().filePath());
          if (!Files.isRegularFile(publishedFile[0]))
            throw new IOException("Existing snapshot file is missing; restore it before ingesting "
                + SourceKey.of(sourceSystem, acronym));
          if (observedNotationDigestFinal != null) {
            boolean needsArchive;
            try (SnapshotStore heldRead = SnapshotStore.openForRead(publishedFile[0].toString())) {
              needsArchive = !observedNotationDigestFinal.equals(heldRead.notationMapDigest())
                  && heldRead.notationMap(observedNotationDigestFinal).isEmpty();
            }
            if (needsArchive) {
              try (SnapshotStore heldWrite = SnapshotStore.openFile(publishedFile[0].toString())) {
                heldWrite.archiveNotationMap(observedNotationsFinal, observedCapturedFinal,
                    observedCaseSensitiveFinal, "extract:" + NotationProperties.forSource(key).revision() + ":" + rawHash,
                    Instant.now().toString());
              }
            }
          }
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
            versionId, acronym, observed.version(), observed.released(), Instant.now().toString(),
            sub.format(), "subsumption", extracted.classCount(), extracted.edgeCount(),
            catalogRelativePath(catalog, publishedFile[0]), rawHash,
            access.viewingRestriction() == null ? "public" : access.viewingRestriction(),
            sourceSystem),
            new CatalogStore.SnapshotProvenance(source().backendId(), sub.submissionId(),
                CatalogStore.SnapshotProvenance.sourceDateFromDeclaredVersion(observed.version())));
        if (setAsLatest) {
          if (current.isEmpty() && incomingIri != null && held.isEmpty()) {
            // Current aliases can belong to a legacy peer even if the literal IRI is new.
            if (SourceOwnership.identifiers(key, incomingIri).size() == 1
                || !SourceOwnership.hasPeer(catalog, key, incomingIri)) {
              catalog.captureSourceClaim(key, versionId, incomingIri);
            }
          }
          catalog.setTag(sourceSystem, acronym, CatalogStore.TAG_LATEST, versionId, TagHistory.Reason.INGEST);
        } else if (existing.isEmpty()) {
          // A historical import must neither establish the source's current identity
          // nor inherit today's declaration. Store the one its own release declared.
          String historical = java.util.Objects.requireNonNull(incomingIri);
          catalog.recordSnapshotIdentity(sourceSystem, acronym, versionId,
              new CatalogStore.SnapshotIdentity(displayName, historical, null));
        }
        catalog.recordIngestEvent(attempt.event(catalog, sourceSystem, acronym, observed, source().backendId(), versionId,
            "succeeded", null));
        if (observedNotationDigestFinal != null) {
          catalog.recordEventNotationMap(attempt.id, observedNotationDigestFinal);
        }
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

  /**
   * A downloaded, parse-ready submission: the loadable file, its raw-bytes hash, its access info, and the directory
   * its retained download and archived imports live in.
   */
  private record Prepared(Path loadable, String rawHash, OntologyAccess access, Path rawDir) {}

  /**
   * The context a new ingest of a prepared submission extracts under: the submission's document base, a session that
   * fetches and archives every import the download does not bundle, and the current canonical form.
   */
  private ExtractionContext captureContext(String sourceSystem, String acronym, Submission sub, Prepared prep)
      throws IOException {
    DocumentBase base = DocumentBase.forSubmission(source().backendId(), sourceSystem, acronym, sub.submissionId(),
        source().retrievalUrl(acronym, sub), prep.rawHash());
    return new ExtractionContext(base, ImportSession.capture(prep.rawDir(), prep.rawHash(), importFetcher),
        SnapshotStore.CURRENT_CONTENT_FORMAT, NotationProperties.forSource(SourceKey.of(sourceSystem, acronym)));
  }

  /**
   * The context a re-extraction of an existing snapshot runs under: the base the snapshot recorded, its import
   * manifest replayed without the network (or, for a snapshot that predates manifests, a legacy session), and the
   * canonical form it was identified in, so the recomputed identity can be compared with the stored one.
   *
   * @throws IOException when the snapshot's manifest or an import it names is missing or holds other bytes
   */
  private ExtractionContext replayContext(SnapshotStore snapshot, SourceKey key, String fileHash, Path rawDir,
                                          boolean legacyLive) throws IOException, SQLException {
    DocumentBase base = DocumentBase.forReplay(snapshot, key.sourceSystem(), key.acronym(), fileHash);
    ImportSession imports = ImportSession.forSnapshot(snapshot, rawDir, fileHash, legacyLive, importFetcher);
    return new ExtractionContext(base, imports, snapshot.contentFormat(), NotationProperties.forSource(key));
  }

  /**
   * A re-extraction of a download retained before import manifests met an import the download does not bundle, which
   * the original extraction fetched from the web. Nothing proves what it read, so the result is refused.
   */
  static final class UnarchivedImportsException extends IOException {
    UnarchivedImportsException(List<String> imports) {
      super("the retained download predates import manifests and imports " + imports.size()
          + " ontologies it does not bundle (" + String.join(", ", imports.subList(0, Math.min(3, imports.size())))
          + (imports.size() > 3 ? ", ..." : "") + "); rerun with --legacy-live-imports to fetch them unarchived");
    }
  }

  /** Refuses the result of a legacy offline replay that met an unbundled import. */
  private static void refuseUnarchived(ExtractionContext context) throws UnarchivedImportsException {
    List<String> refused = context.imports().refused();
    if (!refused.isEmpty()) {
      throw new UnarchivedImportsException(refused);
    }
  }

  private record Extraction(HierarchyExtractor.Result result, String versionId) {}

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
    Path rawDir = raw.toAbsolutePath().getParent();
    return new Prepared(loadable, rawHash, access, rawDir == null ? ontoDir.resolve("raw") : rawDir);
  }

  /**
   * Extracts a prepared submission into {@code store} with the exact post-processing ingest applies —
   * prune dead-end import roots, then IRI-fragment fallback labels — and returns the counts, the
   * content-hash version id. Shared so {@link #backfillLabels} reproduces a
   * snapshot's identity byte-for-byte; the label backfill gates on the returned version id matching.
   */
  private Extraction extractInto(SnapshotStore store, String acronym, Submission sub, Path loadable,
                                 ExtractionContext context) throws Exception {
    // The canonical form is named before anything is hashed: the current form for a new snapshot, the stored form
    // for a replay of an existing one.
    store.selectContentFormat(context.contentFormat());
    if (EpaPfasSource.FORMAT.equals(sub.format())) {
      HierarchyExtractor.Result extracted = EpaPfasExtractor.extract(loadable, store);
      return new Extraction(extracted, store.normalizedContentHash(true));
    }
    if (sub.masterFileName() != null && !sub.masterFileName().isBlank()) {
      store.setMeta("archive_master_file", sub.masterFileName());
    }
    HierarchyExtractor extractor = extractorFor(acronym, sub.format());
    HierarchyExtractor.Result extracted = extractor.extractFromFile(loadable.toFile(), context, store);
    // Drop dead-end import references from the roots: unlabeled foreign classes with no labeled
    // descendant are unresolved-owl:imports dangling references, not real tree entry points.
    store.pruneDeadEndImportRoots(acronym);
    // Then give any still-unlabeled class a fallback label from its IRI fragment (matching BioPortal),
    // so label-less ontologies are searchable/browsable rather than blank. After the prune, which keys
    // on the genuinely-unlabeled state.
    store.fillMissingLabelsFromIri();
    store.properties().write(new PropertyExtractor().extract(loadable, context.base().documentIri()));
    ExtractionProvenance.record(store, extractor.provenance(), context.base());
    // Identity includes the classes and properties of this ontology release.
    String versionId = store.normalizedContentHash(true);
    return new Extraction(extracted, versionId);
  }

  /**
   * Marks a freshly extracted snapshot as current for every raw-file backfill, and records how its notations were
   * captured. Ingest runs the current extractors, so a backfill of the same revision would find nothing to add.
   */
  private static void recordCurrentEnrichment(SnapshotStore store, String rawHash, NotationProperties properties)
      throws SQLException {
    store.recordNotationCapture("extract:" + properties.revision(), null);
    store.setMeta(BACKFILLED_MARKER, LABEL_REVISION + ":" + rawHash);
    store.setMeta(DEFINED_MARKER, DEFINITION_REVISION + ":" + rawHash);
    store.setMeta(NOTATED_MARKER, properties.revision() + ":" + rawHash);
  }

  /**
   * Extracts a file into {@code store} as ingest does, read under the deterministic base of its bytes with every import it does not
   * bundle answered as missing ({@link ExtractionContext#offline}), and returns its version id in the current form.
   */
  String extract(SnapshotStore store, String acronym, Submission sub, Path loadable) throws Exception {
    try (ExtractionContext context = ExtractionContext.offline(loadable)) {
      return extract(store, acronym, sub, loadable, context);
    }
  }

  /** Extracts a retained download into {@code store} as ingest does, under {@code context}, and returns its version id. */
  String extract(SnapshotStore store, String acronym, Submission sub, Path loadable, ExtractionContext context)
      throws Exception {
    return extractInto(store, acronym, sub, loadable, context).versionId();
  }

  private static boolean nonEmptyRelease(Path snapshot) throws SQLException {
    try (SnapshotStore store = SnapshotStore.openForRead(snapshot.toString())) {
      return store.isNonEmptyRelease();
    }
  }

  /**
   * Tally of a backfill run, by snapshot. {@code alreadyLabeled} counts snapshots already current, and
   * {@code labelsAdded} the rows written. {@code rejectedArchive} counts retained downloads that failed verification
   * against the snapshot's {@code file_hash}; {@code identityLabels} snapshots whose identity covers every name and
   * which are therefore never given labels in place; {@code reprocessed} snapshots that held rows or an earlier
   * marker and were processed again; {@code drifted} snapshots whose recomputed identity differed from the stored
   * one; {@code sources} the sources considered.
   */
  public record BackfillSummary(int filled, int alreadyLabeled, int otherBackend, int noSubmission,
                                int mismatched, int failed, long labelsAdded, int rejectedArchive,
                                int identityLabels, int reprocessed, int drifted, int sources,
                                int unarchivedImports) {

    public BackfillSummary(int filled, int alreadyLabeled, int otherBackend, int noSubmission, int mismatched,
                           int failed, long labelsAdded) {
      this(filled, alreadyLabeled, otherBackend, noSubmission, mismatched, failed, labelsAdded, 0, 0, 0, 0, 0, 0);
    }

    public BackfillSummary(int filled, int alreadyLabeled, int otherBackend, int noSubmission, int mismatched,
                           int failed, long labelsAdded, int unarchivedImports) {
      this(filled, alreadyLabeled, otherBackend, noSubmission, mismatched, failed, labelsAdded, 0, 0, 0, 0, 0,
          unarchivedImports);
    }
  }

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
    int filled = 0, already = 0, otherBackend = 0, noSub = 0, mismatched = 0, failed = 0, unarchived = 0;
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
          try (SnapshotStore tmp = SnapshotStore.openFile(tempFile.toString());
               ExtractionContext context = refetchContext(file, SourceKey.of(effectiveSourceSystem(), acronym), snap,
                   prep.rawDir())) {
            tmp.initSchema();
            recomputed = extractInto(tmp, acronym, sub, prep.loadable(), context).versionId();
            refuseUnarchived(context);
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
          if (unarchivedImports(e)) {
            unarchived++;
          }
          log.warn("[{}/{}] {} {}: backfill failed: {}", idx, acronyms.size(), acronym, snap.versionId(),
              e.toString());
          System.err.printf("FAIL %s %s: %s%n", acronym, snap.versionId(), e);
        }
      }
    }
    return new BackfillSummary(filled, already, otherBackend, noSub, mismatched, failed, labelsAdded, unarchived);
  }

  /**
   * The context a refetched download of an existing snapshot is extracted under, read from that snapshot: the base
   * it recorded, the imports it archived, and the form its identity is computed in. The snapshot's own file hash
   * identifies them, whatever bytes the source handed back this time; the identity gate rejects any difference.
   */
  private ExtractionContext refetchContext(Path snapshotFile, SourceKey key, CatalogStore.SnapshotInfo snap,
                                           Path rawDir) throws IOException, SQLException {
    try (SnapshotStore existing = SnapshotStore.openForRead(snapshotFile.toString())) {
      return replayContext(existing, key, snap.fileHash(), rawDir, legacyLiveImports);
    }
  }

  /** Whether {@code e}, or anything that caused it, refused a legacy replay for its unarchived imports. */
  private static boolean unarchivedImports(@Nullable Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof UnarchivedImportsException) {
        return true;
      }
    }
    return false;
  }

  /**
   * One snapshot a maintenance job considers: its source, its catalog row, its file and the directory its retained
   * downloads live in.
   */
  record MaintenanceTarget(SourceKey source, CatalogStore.SnapshotInfo snapshot, @Nullable Path file, Path rawDir) {}

  /**
   * The snapshots a maintenance job considers, source by source, in source order. Every source system is
   * enumerated. A bare token in {@code only} names an acronym in every source system and {@code system:acronym} names
   * one source; an empty set names every source. {@code currentOnly} keeps each source's latest release.
   */
  static List<MaintenanceTarget> maintenanceTargets(CatalogStore catalog, Path snapshotDir, Set<String> only,
                                                    boolean currentOnly) throws SQLException {
    java.util.Optional<Path> base = catalog.baseDir();
    List<MaintenanceTarget> out = new ArrayList<>();
    for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
      SourceKey key = o.key();
      if (!selects(only, key)) {
        continue;
      }
      List<CatalogStore.SnapshotInfo> snapshots = currentOnly
          ? catalog.resolveLatest(key.sourceSystem(), key.acronym()).map(List::of).orElse(List.of())
          : catalog.listSnapshots(key.sourceSystem(), key.acronym());
      Path rawDir = ontologyDirectory(snapshotDir, key.sourceSystem(), key.acronym()).resolve("raw");
      for (CatalogStore.SnapshotInfo snap : snapshots) {
        String path = snap.filePath();
        Path file = path == null ? null : base.map(b -> b.resolve(path)).orElse(Path.of(path));
        out.add(new MaintenanceTarget(key, snap, file, rawDir));
      }
    }
    return out;
  }

  /**
   * Whether a maintenance selection names a source. An empty selection names every source. A token
   * {@code system:acronym} names exactly that source; a bare token names that acronym in every source system, so a
   * selection written before sources other than BioPortal existed still reaches what it reached.
   */
  static boolean selects(Set<String> only, SourceKey key) {
    if (only.isEmpty() || only.contains(key.acronym())) {
      return true;
    }
    for (String token : only) {
      int colon = token.indexOf(':');
      if (colon > 0 && colon < token.length() - 1
          && SourceKey.normalizeSystem(token.substring(0, colon)).equals(key.sourceSystem())
          && token.substring(colon + 1).equals(key.acronym())) {
        return true;
      }
    }
    return false;
  }

  /** How a retained download matched a snapshot's raw identity. */
  enum ArchiveForm {
    /** The bytes as downloaded, which may themselves be a compressed archive. */
    ORIGINAL,
    /** An uncompressed download that retention wrapped in one layer of gzip. */
    ARCHIVAL_GZIP
  }

  /** A retained download verified against a snapshot's {@code file_hash}, and the file to extract from it. */
  record VerifiedArchive(Path raw, ArchiveForm form, Path expanded) {}

  /**
   * Verifies that {@code raw} holds exactly the bytes a snapshot was built from, and expands it for extraction.
   *
   * <p>The bytes as downloaded hash to {@code fileHash}, whatever their compression: retention keeps a compressed
   * download as it arrived. An uncompressed download is kept wrapped in one layer of gzip, so a {@code .gz} file
   * whose single decompressed layer hashes to {@code fileHash} also matches. Nothing else does; a file is never
   * trusted for its name. Every backfill that reads a retained download verifies it here first.
   *
   * @throws IOException when the file holds other bytes
   */
  static VerifiedArchive verifyRetainedArchive(Path raw, String fileHash, @Nullable String archiveRoot)
      throws IOException {
    if (sha256(raw).equals(fileHash)) {
      return new VerifiedArchive(raw, ArchiveForm.ORIGINAL, decompress(raw, archiveRoot));
    }
    if (raw.getFileName().toString().endsWith(".gz") && fileHash.equals(sha256OfOneGzipLayer(raw))) {
      return new VerifiedArchive(raw, ArchiveForm.ARCHIVAL_GZIP, decompress(raw, archiveRoot));
    }
    throw new IOException("Retained download " + raw.getFileName() + " does not hold the bytes with file_hash "
        + fileHash);
  }

  /** The SHA-256 of a gzip file's single decompressed layer, or null when it is not gzip. */
  static @Nullable String sha256OfOneGzipLayer(Path file) throws IOException {
    try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] buf = new byte[1 << 16];
      int n;
      while ((n = in.read(buf)) > 0) {
        digest.update(buf, 0, n);
      }
      StringBuilder sb = new StringBuilder();
      for (byte b : digest.digest()) {
        sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
      }
      return sb.toString();
    } catch (java.util.zip.ZipException notGzip) {
      return null;
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Prepared enrichment computed completely read-only (after archive verification, extraction and import-closure
   * checks) before the target snapshot is opened for writing.
   */
  @FunctionalInterface
  private interface EnrichmentWriter {
    long apply(SnapshotStore existing) throws Exception;
  }

  /**
   * Extracts enrichment rows for one snapshot strictly read-only, returning the transactional writer to run only
   * after preflight, archive verification and import-closure verification have all succeeded.
   */
  @FunctionalInterface
  private interface Enrichment {
    EnrichmentWriter prepare(MaintenanceTarget target, VerifiedArchive archive, @Nullable String archiveRoot,
                             ExtractionContext context, SnapshotStore existingReadOnly) throws Exception;
  }

  /** The tally of one raw-file backfill, by snapshot. */
  private static final class RawTally {
    int filled, current, noRaw, none, failed, rejectedArchive, identityLabels, reprocessed, drifted,
        unarchivedImports;
    long rows;
    final java.util.Set<SourceKey> sources = new java.util.LinkedHashSet<>();

    BackfillSummary summary(int mismatchedColumn) {
      return new BackfillSummary(filled, current, 0, noRaw, mismatchedColumn, failed, rows, rejectedArchive,
          identityLabels, reprocessed, drifted, sources.size(), unarchivedImports);
    }
  }

  /**
   * The loop every raw-file backfill shares. A snapshot is skipped only when its marker records the current
   * revision for its own raw bytes; one that holds rows without that marker, or a marker from another revision, is
   * processed again and counted as reprocessed. The retained download must verify against the snapshot's
   * {@code file_hash}. The rows and the marker are written in one transaction, so a failure leaves the snapshot as
   * it was. A snapshot whose identity covers every name is never given labels in place.
   *
   * <p>Every re-extraction reads the snapshot's recorded document base and replays its import manifest without the
   * network, verifying each archived import before it is loaded. A snapshot extracted before manifests existed is
   * replayed with every unbundled import refused; when any is met the snapshot is left as it was and counted, unless
   * the job was told to fetch them ({@link #withLegacyLiveImports}).
   */
  private RawTally rawBackfill(String kind, CatalogStore catalog, Path snapshotDir, Set<String> only,
                               boolean currentOnly, String marker, java.util.function.Function<SourceKey, String> revision,
                               boolean labels,
                               Enrichment enrichment) throws SQLException {
    RawTally tally = new RawTally();
    List<MaintenanceTarget> targets = maintenanceTargets(catalog, snapshotDir, only, currentOnly);
    int idx = 0;
    for (MaintenanceTarget target : targets) {
      idx++;
      CatalogStore.SnapshotInfo snap = target.snapshot();
      tally.sources.add(target.source());
      String current = revision.apply(target.source()) + ":" + snap.fileHash();
      Path file = target.file();
      try {
        if (file == null || !Files.isRegularFile(file)) {
          throw new IOException("the snapshot file is missing: " + file);
        }
        boolean hadRows;
        String archiveRoot;
        // Phase A1: strict read-only preflight before any write open. Missing, corrupt, empty or hash-mismatched
        // targets are refused untouched; already-current and HASH_ALL_NAMES snapshots are skipped byte-identical.
        try (SnapshotStore existing = SnapshotStore.openForRead(file.toString())) {
          if (!existing.isNonEmptyRelease()) {
            throw new IOException("the snapshot holds no concepts or properties");
          }
          String actualId = existing.normalizedContentHash(true);
          if (!actualId.equals(snap.versionId())) {
            throw new IOException("the snapshot hashes to " + actualId + ", not to its catalog version_id "
                + snap.versionId());
          }
          if (labels && "true".equals(existing.getMeta(SnapshotStore.HASH_ALL_NAMES).orElse(null))) {
            // Every name is part of this release's identity: adding one in place would change what the pin means.
            tally.identityLabels++;
            continue;
          }
          String recorded = existing.getMeta(marker).orElse(null);
          if (current.equals(recorded)) {
            tally.current++;
            continue;
          }
          hadRows = recorded != null || rowCount(kind, existing) > 0;
          archiveRoot = existing.getMeta("archive_master_file").orElse(null);
        }
        Path raw = findRawByHash(target.rawDir(), snap.fileHash());
        if (raw == null) {
          tally.noRaw++;
          log.warn("[{}/{}] {} {}: no retained download matches file_hash {}", idx, targets.size(),
              target.source().format(), snap.versionId(), snap.fileHash());
          continue;
        }
        VerifiedArchive archive;
        try {
          archive = verifyRetainedArchive(raw, snap.fileHash(), archiveRoot);
        } catch (IOException mismatch) {
          // A file can carry the expected name and other bytes. Another file in the directory may still hold them.
          Path byContent = findRawByContent(target.rawDir(), snap.fileHash(), raw);
          if (byContent == null) {
            tally.rejectedArchive++;
            tally.failed++;
            log.warn("[{}/{}] {} {}: {}; nothing written", idx, targets.size(), target.source().format(),
                snap.versionId(), mismatch.getMessage());
            System.err.printf("FAIL %s %s: %s%n", target.source().format(), snap.versionId(), mismatch.getMessage());
            continue;
          }
          archive = verifyRetainedArchive(byContent, snap.fileHash(), archiveRoot);
        }
        VerifiedArchive verified = archive;
        // Phase A2: extract and verify import closure strictly read-only before opening the target for writing.
        EnrichmentWriter writer;
        try (SnapshotStore existingRead = SnapshotStore.openForRead(file.toString());
             ExtractionContext context = replayContext(existingRead, target.source(), snap.fileHash(),
                 target.rawDir(), legacyLiveImports)) {
          writer = enrichment.prepare(target, verified, archiveRoot, context, existingRead);
        }
        // Phase B: open target for writing only after preflight, archive verification and extraction succeeded.
        long[] written = new long[1];
        try (SnapshotStore existing = SnapshotStore.openFile(file.toString())) {
          existing.setBusyTimeoutMillis(60_000); // wait out the live server's brief read locks
          existing.inTransaction(() -> {
            // SQLite DDL is transactional too. Do not leave schema upgrades behind on a failed replay.
            existing.initSchema();
            try {
              written[0] = writer.apply(existing);
            } catch (SQLException e) {
              throw e;
            } catch (Exception e) {
              throw new SQLException(kind + " extraction failed: " + e.getMessage(), e);
            }
            existing.setMeta(marker, current);
          });
        }
        if (hadRows) {
          tally.reprocessed++;
        }
        if (written[0] == 0) {
          tally.none++;
        } else {
          tally.filled++;
          tally.rows += written[0];
        }
        log.info("[{}/{}] {} {}: {} {} rows from the verified retained download", idx, targets.size(),
            target.source().format(), snap.versionId(), written[0], kind);
      } catch (Throwable e) {
        tally.failed++;
        if (unarchivedImports(e)) {
          tally.unarchivedImports++;
        }
        log.warn("[{}/{}] {} {}: {} backfill failed: {}", idx, targets.size(), target.source().format(),
            snap.versionId(), kind, e.toString());
        System.err.printf("FAIL %s %s: %s%n", target.source().format(), snap.versionId(), e);
      }
    }
    return tally;
  }

  /**
   * Re-extracts a held snapshot from its verified retained download into {@code into}, under the document base the
   * snapshot recorded and with its imports replayed as its manifest records them, without the network, and returns
   * the recomputed version id in the snapshot's own canonical form. Nothing held is written.
   *
   * @throws IOException when no retained download verifies, an archived import is missing or holds other bytes, or a
   *     legacy replay meets an import the download does not bundle
   */
  String replayInto(MaintenanceTarget target, SnapshotStore into) throws Exception {
    CatalogStore.SnapshotInfo snap = target.snapshot();
    Path file = target.file();
    if (file == null) throw new IOException("the catalog records no file for this snapshot");
    Path raw = findRawByHash(target.rawDir(), snap.fileHash());
    if (raw == null) throw new IOException("no retained download matches file_hash " + snap.fileHash());
    try (SnapshotStore existing = SnapshotStore.openForRead(file.toString());
         ExtractionContext context = replayContext(existing, target.source(), snap.fileHash(), target.rawDir(),
             legacyLiveImports)) {
      String archiveRoot = existing.getMeta("archive_master_file").orElse(null);
      VerifiedArchive archive = verifyRetainedArchive(raw, snap.fileHash(), archiveRoot);
      into.initSchema();
      String versionId = extractInto(into, target.source().acronym(),
          new Submission(0, "", "", snap.format(), archiveRoot), stripOboImports(archive.expanded()), context)
          .versionId();
      refuseUnarchived(context);
      return versionId;
    }
  }

  private static long rowCount(String kind, SnapshotStore store) throws SQLException {
    return switch (kind) {
      case "label" -> store.labelCount();
      case "definition" -> store.definitionCount();
      default -> store.notationCount();
    };
  }

  // Bump on changes to supported label predicates or extraction semantics.
  private static final String LABEL_REVISION = "1";

  /**
   * Like {@link #backfillLabels}, but re-extracts each snapshot's labels from the <b>retained local raw
   * download</b>, the file under the source's {@code raw/} directory that verifies against the snapshot's stored
   * {@code file_hash} ({@link #verifyRetainedArchive}), instead of re-fetching from the source. Labels attach by
   * concept IRI and are outside content identity, so they are added even where today's extractor computes a
   * different model hash than the stored one; such drift is counted. A snapshot whose identity covers every name is
   * skipped and counted, since a label added in place would change what its pin means. Every source system is
   * covered; {@code only} limits the run as {@link #maintenanceTargets} describes.
   */
  public BackfillSummary backfillLabelsFromRaw(CatalogStore catalog, Path snapshotDir, Set<String> only)
      throws SQLException {
    int[] drifted = new int[1];
    RawTally tally = rawBackfill("label", catalog, snapshotDir, only, false, BACKFILLED_MARKER,
        key -> LABEL_REVISION, true,
        (target, archive, archiveRoot, context, existing) -> {
          Path loadable = stripOboImports(archive.expanded());
          Submission sub = new Submission(0, "", "", target.snapshot().format());
          Path tempFile = Files.createTempFile(target.rawDir().getParent() == null ? target.rawDir()
              : target.rawDir().getParent(), target.snapshot().versionId(), ".rawbackfill.tmp");
          List<SnapshotStore.LabelRow> rows;
          String recomputed;
          try (SnapshotStore tmp = SnapshotStore.openFile(tempFile.toString())) {
            tmp.initSchema();
            recomputed = extractInto(tmp, target.source().acronym(), sub, loadable, context).versionId();
            refuseUnarchived(context);
            rows = tmp.allLabels();
          } finally {
            Files.deleteIfExists(tempFile);
          }
          if (!recomputed.equals(target.snapshot().versionId())) {
            drifted[0]++;
            log.info("{}: extractor drift (recomputed {} vs stored {}); labels still authentic (raw verified)",
                target.source().format(), recomputed, target.snapshot().versionId());
          }
          return writable -> {
            writable.addLabels(rows);
            return writable.labelCount();
          };
        });
    // mismatched carries the count whose recomputed identity drifted; they were filled all the same.
    tally.drifted = drifted[0];
    return tally.summary(tally.drifted);
  }

  /** Marks a snapshot whose definitions have been considered, so a resume skips it. */
  private static final String DEFINED_MARKER = "definitionsBackfilled";

  /**
   * Fills in definitions for snapshots already written, from the raw download each was built from.
   *
   * The same route the label backfill takes, for the same reason: the raw verified against the file hash is
   * the exact bytes the snapshot came from, so what is extracted from it is authentic even where
   * today's extractor computes a different model hash than the one stored. Definitions attach by
   * concept IRI, so a drift in the hierarchy does not misplace them.
   *
   * The definition table is outside content identity, so no version id moves and no pin is disturbed. The
   * extracted definitions replace those held, so a revision that narrows the predicates removes what it no longer
   * admits. Resumable: a snapshot marked with the current revision for its raw bytes is skipped.
   */
  public BackfillSummary backfillDefinitionsFromRaw(CatalogStore catalog, Path snapshotDir, Set<String> only)
      throws SQLException {
    return backfillDefinitionsFromRaw(catalog, snapshotDir, only, false);
  }

  // Bump on changes to supported definition predicates or extraction semantics.
  static final String DEFINITION_REVISION = "6";

  public BackfillSummary backfillDefinitionsFromRaw(CatalogStore catalog, Path snapshotDir, Set<String> only,
                                                    boolean currentOnly) throws SQLException {
    RawTally tally = rawBackfill("definition", catalog, snapshotDir, only, currentOnly, DEFINED_MARKER,
        key -> DEFINITION_REVISION, false, (target, archive, archiveRoot, context, existing) -> {
          Path loadable = stripOboImports(archive.expanded());
          Submission sub = new Submission(0, "", "", target.snapshot().format());
          Path tempFile = Files.createTempFile(target.rawDir().getParent() == null ? target.rawDir()
              : target.rawDir().getParent(), target.snapshot().versionId(), ".defbackfill.tmp");
          List<SnapshotStore.DefinitionRow> definitions;
          try (SnapshotStore tmp = SnapshotStore.openFile(tempFile.toString())) {
            tmp.initSchema();
            // The context carries the snapshot's document base, so a relative subject in the retained download
            // resolves as it did when the snapshot was extracted, whatever the download's file is called.
            extractInto(tmp, target.source().acronym(), sub, loadable, context);
            refuseUnarchived(context);
            definitions = tmp.allDefinitions();
          } finally {
            Files.deleteIfExists(tempFile);
          }
          return writable -> {
            writable.replaceDefinitions(definitions);
            long written = writable.definitionCount();
            if (written == 0 && !definitions.isEmpty()) {
              throw new IOException("No extracted definition matched a stored concept IRI");
            }
            return written;
          };
        });
    // noSubmission carries no-matching-raw; mismatched carries the count that legitimately have none.
    return tally.summary(tally.none);
  }

  /** Marks a snapshot whose notations have been considered, so a resume skips it. */
  private static final String NOTATED_MARKER = SnapshotStore.META_LEGACY_NOTATION_BACKFILL;

  /**
   * Fills in declared notations ({@link NotationProperties}) for snapshots already
   * written, from the retained raw download each was built from.
   *
   * The notation table is outside content identity, so no version id moves. It is not outside code resolution: a
   * code can name a different term once notations arrive. The extracted notations therefore replace the held map
   * through {@link SnapshotStore#replaceNotations}, which archives the map it replaces, so a code resolution recorded
   * under the earlier code mapping can still be replayed. Resumable: a snapshot marked with the current revision for
   * its raw bytes is skipped; one that holds notations without that marker is processed again.
   */
  public BackfillSummary backfillNotationsFromRaw(CatalogStore catalog, Path snapshotDir, Set<String> only)
      throws SQLException {
    return backfillNotationsFromRaw(catalog, snapshotDir, only, false);
  }

  public BackfillSummary backfillNotationsFromRaw(CatalogStore catalog, Path snapshotDir, Set<String> only,
                                                  boolean currentOnly) throws SQLException {
    String recordedAt = java.time.Instant.now().toString();
    RawTally tally = rawBackfill("notation", catalog, snapshotDir, only, currentOnly, NOTATED_MARKER,
        key -> NotationProperties.forSource(key).revision(), false, (target, archive, archiveRoot, context, existing) -> {
          CatalogStore.SnapshotInfo snap = target.snapshot();
          Path loadable = stripOboImports(archive.expanded());
          Path expanded = archive.expanded();
          boolean unpackedArchive = expanded.getParent() != null
              && expanded.getParent().getFileName() != null
              && expanded.getParent().getFileName().toString().endsWith(".unpacked");
          List<SnapshotStore.NotationRow> notations;
          if (EpaPfasSource.FORMAT.equals(snap.format())) {
            notations = List.of();
          } else if (archiveRoot == null && !unpackedArchive
              && ImportSession.recordedManifest(existing) == null
              && !context.notationProperties().mayContainNotationOrImports(loadable)) {
            notations = List.of();
          } else {
            notations = NotationProperties.extractFromFile(loadable, context);
            refuseUnarchived(context);
          }
          List<SnapshotStore.NotationRow> extractedNotations = notations;
          return writable -> {
            writable.replaceNotations(extractedNotations,
                "backfill:" + context.notationProperties().revision() + ":" + snap.fileHash(),
                writable.codeCaseSensitive(), recordedAt);
            long written = writable.notationCount();
            if (written == 0 && !extractedNotations.isEmpty()) {
              // Notation-only extraction reads every IRI subject (including headers/properties),
              // so non-zero extracted rows can legitimately match zero stored concept IRIs.
              log.warn("{} {}: {} extracted notations matched no stored concept IRI", target.source().format(),
                  snap.versionId(), extractedNotations.size());
            }
            return written;
          };
        });
    return tally.summary(tally.none);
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
  static @Nullable Path findRawByHash(Path rawDir, String wantHash) throws IOException {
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

  /** A retained download other than {@code except} whose own bytes hash to {@code wantHash}, or null. */
  private static @Nullable Path findRawByContent(Path rawDir, String wantHash, Path except) throws IOException {
    if (!Files.isDirectory(rawDir)) {
      return null;
    }
    try (java.util.stream.Stream<Path> entries = Files.list(rawDir)) {
      for (Path p : (Iterable<Path>) entries.sorted()::iterator) {
        if (!p.equals(except) && Files.isRegularFile(p) && wantHash.equals(sha256(p))) {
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
    int filled = 0, already = 0, otherBackend = 0, noSub = 0, drifted = 0, failed = 0, unarchived = 0;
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
          try (SnapshotStore tmp = SnapshotStore.openFile(tempFile.toString());
               ExtractionContext context = refetchContext(file, SourceKey.of(effectiveSourceSystem(), acronym), snap,
                   prep.rawDir())) {
            tmp.initSchema();
            recomputed = extractInto(tmp, acronym, sub, prep.loadable(), context).versionId();
            refuseUnarchived(context);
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
          if (unarchivedImports(e)) {
            unarchived++;
          }
          log.warn("[{}/{}] {}: refetch failed: {}", idx, acronyms.size(), acronym, e.toString());
        }
      }
    }
    return new BackfillSummary(filled, already, otherBackend, noSub, drifted, failed, added, unarchived);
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

  /**
   * Tally of a store integrity check. {@code emptyConcepts} counts snapshots holding neither a concept nor a
   * property ({@link SnapshotStore#isNonEmptyRelease}); {@code propertyOnly} counts releases holding properties and no
   * concept, which are valid and were checked like any other; {@code notationMapMismatch} counts snapshots, checked
   * deeply, holding a notation map whose rows no longer give its digest; {@code hashChecked} counts the snapshots
   * whose identity a deep check recomputed.
   */
  public record VerifySummary(int snapshots, int ok, int missingFile, int unreadable, int emptyConcepts,
                              int hashMismatch, int unresolvableLatest, int orphanFiles, int propertyOnly,
                              int notationMapMismatch, int hashChecked, int currentForm) {

    public VerifySummary(int snapshots, int ok, int missingFile, int unreadable, int emptyConcepts, int hashMismatch,
                         int unresolvableLatest, int orphanFiles) {
      this(snapshots, ok, missingFile, unreadable, emptyConcepts, hashMismatch, unresolvableLatest, orphanFiles, 0, 0,
          0, 0);
    }

    public boolean clean() {
      return missingFile + unreadable + emptyConcepts + hashMismatch + unresolvableLatest + orphanFiles
          + notationMapMismatch == 0;
    }
  }

  /**
   * Read-only integrity check of the store. The reproducibility guarantee is only as good as snapshot
   * retention, and nothing else verifies it: this confirms every catalog snapshot row resolves to a
   * present, readable file that holds a release by the definition ingest applies (a concept or a property); that
   * every served ontology's {@code latest} resolves to a present snapshot. Retained BioPortal history can
   * omit this tag only when its approved current distribution passes verification. Reports any {@code .sqlite} on disk
   * no checked catalog references (an orphan). With {@code deep}, it also recomputes the content hash of every
   * non-empty snapshot, property-only releases included, and asserts it equals the stored {@code version_id}, and
   * checks that every notation map still gives its digest. This reads every snapshot in full (28&nbsp;GB+), so it is
   * opt-in. Mutates nothing; problems are logged with a leading tag (MISSING FILE / UNREADABLE / EMPTY / HASH
   * MISMATCH / NOTATION MAP / NO LATEST / ORPHAN FILE) and tallied.
   */
  public VerifySummary verifyStore(CatalogStore catalog, Path snapshotDir, boolean deep)
      throws SQLException, IOException {
    int total = 0, ok = 0, missingFile = 0, unreadable = 0, emptyConcepts = 0, hashMismatch = 0,
        unresolvableLatest = 0, propertyOnly = 0, notationMapMismatch = 0, hashChecked = 0, currentForm = 0;
    java.util.Optional<Path> base = catalog.baseDir();
    Set<String> verifiedCurrent = new HashSet<>();
    List<SourceKey> historyWithoutLatest = new ArrayList<>();
    for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
      Optional<CatalogStore.SnapshotInfo> latest = catalog.resolveLatest(o.sourceSystem(), o.acronym());
      List<CatalogStore.SnapshotInfo> snapshots = catalog.listSnapshots(o.sourceSystem(), o.acronym());
      for (CatalogStore.SnapshotInfo snap : snapshots) {
        total++;
        Path file = base.map(b -> b.resolve(snap.filePath())).orElse(Path.of(snap.filePath()));
        if (!Files.isRegularFile(file)) {
          missingFile++;
          log.error("MISSING FILE   {} {} -> {}", o.key(), snap.versionId(), snap.filePath());
          continue;
        }
        try (SnapshotStore s = SnapshotStore.openForRead(file.toString())) {
          // conceptCount throws below if the concept table is absent (malformed store).
          if (!s.isNonEmptyRelease()) {
            emptyConcepts++;
            log.warn("EMPTY          {} {} (0 concepts, 0 properties)", o.key(), snap.versionId());
            continue;
          }
          boolean hasConcepts = s.conceptCount() > 0;
          if (!hasConcepts) {
            propertyOnly++;
          }
          if (deep) {
            hashChecked++;
            // Each snapshot is recomputed in the canonical form its metadata names, so both forms verify.
            if (SnapshotStore.CURRENT_CONTENT_FORMAT.equals(s.contentFormat())) {
              currentForm++;
            }
            String recomputed = s.normalizedContentHash(true);
            if (!recomputed.equals(snap.versionId())) {
              hashMismatch++;
              log.error("HASH MISMATCH  {} recomputed {} != stored {}", o.key(), recomputed,
                  snap.versionId());
              continue;
            }
            List<String> damaged = s.damagedNotationMaps();
            if (!damaged.isEmpty()) {
              notationMapMismatch++;
              log.error("NOTATION MAP   {} {}: maps {} no longer give their digest", o.key(), snap.versionId(),
                  damaged);
              continue;
            }
          }
          if (hasConcepts && UnversionedSource.current(o.sourceSystem()) && UnversionedSource.approved(o.acronym())
              && latest.isPresent() && latest.get().versionId().equals(snap.versionId())) {
            verifiedCurrent.add(o.acronym());
          }
        } catch (Exception e) {
          unreadable++;
          log.error("UNREADABLE     {} {} ({}): {}", o.key(), snap.versionId(), file, e.toString());
          continue;
        }
        ok++;
      }
      if (latest.isEmpty()) {
        if (SourceKey.DEFAULT_SYSTEM.equals(o.sourceSystem()) && UnversionedSource.approved(o.acronym())
            && !snapshots.isEmpty() && !catalog.hasLatestTag(o.key())) {
          historyWithoutLatest.add(o.key());
          continue;
        }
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
    // Ordinary history may sort before its replacement. Require the selected file itself to have passed.
    for (SourceKey key : historyWithoutLatest) {
      if (!verifiedCurrent.contains(key.acronym())) {
        unresolvableLatest++;
        log.error("NO LATEST      {} (no verified current distribution)", key);
      }
    }
    int orphanFiles = pruneOrphans(catalog, snapshotDir, false).orphans();
    return new VerifySummary(total, ok, missingFile, unreadable, emptyConcepts, hashMismatch,
        unresolvableLatest, orphanFiles, propertyOnly, notationMapMismatch, hashChecked, currentForm);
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
   * Restore an absent current identity only from its own verified capture. Examine peers
   * before filtering targets. Never download a different release or edit historical files.
   */
  public HeaderIriSummary backfillHeaderIris(CatalogStore catalog, Path snapshotDir, Set<String> only)
      throws SQLException, IOException {
    int targets = 0, found = 0, identified = 0;
    var decisions = DeriveOntologyIriBackfill.review(catalog);
    for (var decision : decisions) {
      var claim = decision.claim();
      var key = claim.key();
      String sys = key.sourceSystem(), a = key.acronym();
      if (!sys.equals(effectiveSourceSystem()) || !only.isEmpty() && !only.contains(a)
          || catalog.ontologyIri(sys, a).isPresent()) continue;
      targets++;
      if (claim.declaration() != null) found++;
      String iri = decision.iri();
      if (iri == null) continue;
      catalog.inSnapshotTransaction(() -> {
        var latest = catalog.resolveLatest(sys, a).orElseThrow();
        if (!latest.versionId().equals(claim.version()) || !latest.fileHash().equals(claim.fileHash())
            || catalog.listSnapshots(sys, a).size() != 1 || catalog.ontologyIri(sys, a).isPresent()) {
          throw new IOException("Source changed during review: " + key);
        }
        var frozen = catalog.snapshotIdentity(sys, a, latest.versionId()).orElseThrow();
        if (SourceOwnership.hasPeer(catalog, key, iri) || frozen.iri() != null && !iri.equals(frozen.iri())) return;
        catalog.setOntologyIri(sys, a, iri, null);
      });
      if (catalog.ontologyIri(sys, a).isPresent()) identified++;
    }
    return new HeaderIriSummary(targets, found, targets - found, 0, identified, targets - identified);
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

  // Only the default latest route changes. Explicit providers, historical submissions,
  // value sets and other authorities retain their own distribution and provenance.
  static final String MONDO_PUBLISHER = "https://purl.obolibrary.org/obo/mondo.owl";

  static final String MARC_SCHEME = "http://id.loc.gov/vocabulary/languages";
  private static final String VIVO_SHA256 = "67ca3a9faff7c0f636d945020c479b2daf4c3ab187f3f98204194e1c92fb6d1c";

  record Publisher(String url, String format, String backend) {
    SubmissionSource source() {
      return new DirectUrlSubmissionSource(url, format, backend);
    }
  }

  static @Nullable Publisher defaultPublisher(boolean defaultLatest, @Nullable String system, String acronym) {
    if (!defaultLatest || (system != null && !system.isBlank()
        && !SourceKey.DEFAULT_SYSTEM.equals(SourceKey.normalizeSystem(system)))) return null;
    return switch (acronym) {
      case "MONDO" -> new Publisher(MONDO_PUBLISHER, "OWL", "obofoundry");
      case "MARC-LANGUAGES" -> new Publisher("https://id.loc.gov/vocabulary/languages.rdf", "SKOS", "loc");
      // The upstream development branch contains a snapshot. Review a new tag and digest together.
      case "VIVO" -> new Publisher("https://raw.githubusercontent.com/vivo-ontologies/vivo-ontology/"
          + "vivo-ontology-1.8.0/vivo.owl", "OWL", "vivo-core");
      default -> null;
    };
  }

  // Direct downloads have a synthetic submission number. Preserve the date only when
  // the root's own version IRI has the publisher's exact dated release form.
  static Submission mondoRelease(Submission sub, @Nullable String versionIri) {
    if (sub.version() != null || versionIri == null) return sub;
    String date = CatalogStore.SnapshotProvenance.sourceDateFromDeclaredVersion(versionIri);
    if (date == null || !versionIri.equals("http://purl.obolibrary.org/obo/mondo/releases/" + date + "/mondo.owl")) {
      return sub;
    }
    return new Submission(sub.submissionId(), date, sub.released() == null ? date : sub.released(),
        sub.format(), sub.masterFileName());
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
      "               [--all] [--submission <id>] [--presentation <public-resource-profile.json>]",
      "  Default latest uses full MONDO, Library of Congress MARC-LANGUAGES and reviewed VIVO Core 1.8.0.",
      "  Explicit sources retain their own editions.",
      "  Maintenance: --backfill-labels | --backfill-labels-from-raw | --backfill-definitions-from-raw [--current-only]",
      "               | --backfill-notations-from-raw [--current-only] | --backfill-source-systems [--apply]",
      "               | --refetch-definitions [--current-only] | --retain-raw-by-hash | --backfill-header-iri",
      "               | --verify [--deep] | --prune-orphans [--apply] [--protect-catalog <file> ...]",
      "               | --freeze-snapshot-identities [--apply]",
      "               | --content-format-cutover --mapping <file.json> [--all-releases] [--apply]",
      "  Raw backfills of snapshots extracted before import manifests: [--legacy-live-imports]");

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
    boolean freezeIdentities = false;
    boolean contentFormatCutover = false;
    boolean allReleases = false;
    boolean legacyLiveImports = false;
    String cutoverMapping = null;
    boolean apply = false;
    boolean includeExamples = false;
    boolean setLatest = false;
    List<Path> fhirPackages = new ArrayList<>();
    List<Path> fhirFiles = new ArrayList<>();
    String sourceName = "bioportal";
    boolean explicitSource = false;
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
        } else if ("--freeze-snapshot-identities".equals(args[i])) {
          freezeIdentities = true;
        } else if ("--content-format-cutover".equals(args[i])) {
          contentFormatCutover = true;
        } else if ("--all-releases".equals(args[i])) {
          allReleases = true;
        } else if ("--mapping".equals(args[i]) && i + 1 < args.length) {
          cutoverMapping = args[++i];
        } else if ("--legacy-live-imports".equals(args[i])) {
          legacyLiveImports = true;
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
        } else if ("--file".equals(args[i]) && i + 1 < args.length) {
          fhirFiles.add(Path.of(args[++i]));
        } else if ("--include-examples".equals(args[i])) {
          includeExamples = true;
        } else if ("--set-latest".equals(args[i])) {
          setLatest = true;
        } else if ("--source".equals(args[i]) && i + 1 < args.length) {
          explicitSource = true;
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
    boolean defaultLatest = !explicitSource && baseUrl == null && backend == null && oboRelease == null
        && url == null && format == null && !all && submissionIds.isEmpty()
        && !backfillLabels && !refetchDefinitions && !retainRawByHash;
    // A publisher-only batch must not require credentials for an unused BioPortal client.
    Map<String, Publisher> publishers = new HashMap<>();
    for (String key : acronyms) {
      Publisher publisher = defaultPublisher(defaultLatest, sourceSystem, key);
      if (publisher != null) publishers.put(key, publisher);
    }
    boolean publisherOnly = !acronyms.isEmpty() && publishers.keySet().containsAll(acronyms);
    boolean fhirPackageMode = "fhir-package".equalsIgnoreCase(sourceName);
    boolean fhirCodeSystemMode = "fhir-codesystem".equalsIgnoreCase(sourceName);
    SubmissionSource source = (backfillLabelsFromRaw || backfillDefinitionsFromRaw || backfillNotationsFromRaw
        || backfillSourceSystems || backfillHeaderIri || verify || pruneOrphans || fhirPackageMode
        || fhirCodeSystemMode || freezeIdentities || contentFormatCutover || publisherOnly)
        ? null : selectSource(sourceName, oboRelease, url, format, backend, baseUrl);
    // The EPA lists are the one collection of value sets this job builds, so the source decides the kind.
    boolean valuesets = source instanceof EpaPfasSource;
    IngestJob job = new IngestJob(source).withSourceSystem(sourceSystem).withLegacyLiveImports(legacyLiveImports);
    if (verify) {
      if (apply || freezeIdentities || contentFormatCutover || pruneOrphans || backfillSourceSystems
          || backfillLabels || backfillLabelsFromRaw || backfillDefinitionsFromRaw || backfillNotationsFromRaw
          || backfillHeaderIri || refetchDefinitions || retainRawByHash || all || currentOnly
          || !acronyms.isEmpty() || !submissionIds.isEmpty() || fhirPackageMode || !fhirPackages.isEmpty()
          || fhirCodeSystemMode || !fhirFiles.isEmpty()) {
        throw new IllegalArgumentException("Run --verify separately from other operations");
      }
      if (!Files.isRegularFile(catalogPath) || !Files.isDirectory(snapshotDir)) {
        throw new IOException("Verification requires an existing catalog and snapshot directory");
      }
      job.protectedCatalogs.addAll(protectedCatalogs);
      try (CatalogStore catalog = CatalogStore.openForRead(catalogPath.toString())) {
        catalog.setBusyTimeoutMillis(60_000);
        IngestJob.VerifySummary v = job.verifyStore(catalog, snapshotDir, deep);
        System.out.printf(
            "verify%s: %d snapshots — %d ok (%d property-only), %d missing-file, %d unreadable, %d empty, "
                + "%d identities recomputed (%d in the current form), %d hash-mismatch, %d notation-map-mismatch, "
                + "%d unresolvable-latest, %d orphan-files%n",
            deep ? " (deep)" : "", v.snapshots(), v.ok(), v.propertyOnly(), v.missingFile(), v.unreadable(),
            v.emptyConcepts(), v.hashChecked(), v.currentForm(), v.hashMismatch(), v.notationMapMismatch(),
            v.unresolvableLatest(), v.orphanFiles());
        if (!v.clean()) {
          System.err.println("STORE INTEGRITY: problems found (see the tagged lines above); exit 1.");
          System.exit(1);
        }
      }
      return;
    }
    if (freezeIdentities || contentFormatCutover) {
      if (freezeIdentities && contentFormatCutover) {
        throw new IllegalArgumentException("Run --freeze-snapshot-identities and --content-format-cutover separately");
      }
      if (!Files.isRegularFile(catalogPath) || !Files.isDirectory(snapshotDir)) {
        throw new IOException("This operation requires an existing catalog and snapshot directory");
      }
      try (CatalogStore catalog = apply ? CatalogStore.openFile(catalogPath.toString())
          : CatalogStore.openForRead(catalogPath.toString())) {
        catalog.setBusyTimeoutMillis(60_000);
        if (freezeIdentities) {
          CatalogStore.IdentityFreezeSummary f = catalog.freezeMissingSnapshotIdentities(apply);
          System.out.printf("freeze-snapshot-identities %s: %d snapshots, %d already frozen, %d %s, "
                  + "%d left to their source (no ontology IRI yet), %d without a source row%n", f.applied() ? "APPLIED" : "dry-run",
              f.totalSnapshots(), f.alreadyFrozen(), f.newlyFrozen(), f.applied() ? "newly frozen" : "to freeze",
              f.withoutIri(), f.unfreezable());
          return;
        }
        if (cutoverMapping == null) {
          throw new IllegalArgumentException("--content-format-cutover requires --mapping <file.json>");
        }
        ContentFormatCutover.Report r = new ContentFormatCutover(catalog, snapshotDir)
            .run(new java.util.HashSet<>(acronyms), allReleases, apply, Path.of(cutoverMapping));
        System.out.printf("content-format-cutover %s: %d snapshots considered, %d already current, %d %s, "
                + "%d earlier cutovers kept, %d latest moved, %d failed; mapping %s (%d entries)%n",
            r.applied() ? "APPLIED" : "dry-run", r.considered(), r.alreadyCurrent(), r.converted(),
            r.applied() ? "converted" : "to convert", r.reused(), r.latestMoved(), r.failed(), cutoverMapping,
            r.mapping().size());
        if (r.failed() > 0) {
          System.exit(1);
        }
      }
      return;
    }
    if (!protectedCatalogs.isEmpty() && !pruneOrphans) {
      throw new IllegalArgumentException("--protect-catalog requires --prune-orphans or --verify");
    }
    job.protectedCatalogs.addAll(protectedCatalogs);
    if (pruneOrphans) {
      if (verify || deep || backfillLabels || backfillLabelsFromRaw || backfillDefinitionsFromRaw
          || backfillNotationsFromRaw || backfillHeaderIri || refetchDefinitions || retainRawByHash || all
          || currentOnly || !acronyms.isEmpty() || !submissionIds.isEmpty()) {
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
        if (sum.failed() > 0) throw new IOException("Label backfill incomplete");
        return;
      }
      if (backfillLabelsFromRaw) {
        IngestJob.BackfillSummary sum =
            job.backfillLabelsFromRaw(catalog, snapshotDir, new java.util.HashSet<>(acronyms));
        System.out.printf(
            "backfill-labels-from-raw: %d sources; %d filled (+%d labels; %d of them despite extractor-drift), "
                + "%d reprocessed, %d already current, %d names in identity (skipped), %d no-matching-raw, "
                + "%d failed (%d rejected archive, %d unarchived imports)%n",
            sum.sources(), sum.filled(), sum.labelsAdded(), sum.mismatched(), sum.reprocessed(),
            sum.alreadyLabeled(), sum.identityLabels(), sum.noSubmission(), sum.failed(), sum.rejectedArchive(),
            sum.unarchivedImports());
        if (sum.failed() > 0 || sum.noSubmission() > 0)
          throw new IOException("Label backfill incomplete, including missing retained inputs");
        return;
      }
      if (backfillDefinitionsFromRaw) {
        IngestJob.BackfillSummary sum =
            job.backfillDefinitionsFromRaw(catalog, snapshotDir, new java.util.HashSet<>(acronyms), currentOnly);
        System.out.printf(
            "backfill-definitions-from-raw: %d sources; %d filled (+%d definitions), %d reprocessed, %d already current, "
                + "%d assert none, %d no-matching-raw, %d failed (%d rejected archive, %d unarchived imports)%n",
            sum.sources(), sum.filled(), sum.labelsAdded(), sum.reprocessed(), sum.alreadyLabeled(),
            sum.mismatched(), sum.noSubmission(), sum.failed(), sum.rejectedArchive(), sum.unarchivedImports());
        if (sum.failed() > 0 || sum.noSubmission() > 0)
          throw new IOException("Definition backfill incomplete, including missing retained inputs");
        return;
      }
      if (backfillNotationsFromRaw) {
        IngestJob.BackfillSummary sum =
            job.backfillNotationsFromRaw(catalog, snapshotDir, new java.util.HashSet<>(acronyms), currentOnly);
        System.out.printf(
            "backfill-notations-from-raw: %d sources; %d filled (+%d notations), %d reprocessed, %d already current, "
                + "%d assert none, %d no-matching-raw, %d failed (%d rejected archive, %d unarchived imports)%n",
            sum.sources(), sum.filled(), sum.labelsAdded(), sum.reprocessed(), sum.alreadyLabeled(),
            sum.mismatched(), sum.noSubmission(), sum.failed(), sum.rejectedArchive(), sum.unarchivedImports());
        if (sum.failed() > 0 || sum.noSubmission() > 0)
          throw new IOException("Notation backfill incomplete, including missing retained inputs");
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
        if (sum.failed() > 0) throw new IOException("Definition refetch incomplete");
        return;
      }
      if (retainRawByHash) {
        IngestJob.RetainSummary sum = job.retainRawByHash(snapshotDir);
        System.out.printf("retain-raw-by-hash: %d renamed, %d already named, %d failed; %.1f GB -> %.1f GB%n",
            sum.renamed(), sum.alreadyNamed(), sum.failed(),
            sum.bytesBefore() / 1073741824.0, sum.bytesAfter() / 1073741824.0);
        if (sum.failed() > 0) throw new IOException("Raw retention incomplete");
        return;
      }
      if (backfillHeaderIri) {
        catalog.setBusyTimeoutMillis(60_000);
        IngestJob.HeaderIriSummary sum =
            job.backfillHeaderIris(catalog, snapshotDir, new java.util.HashSet<>(acronyms));
        System.out.printf(
            "backfill-header-iri: %d acronym-only targets — %d header found, %d no header, %d failed; "
                + "after ownership review: %d now identified, %d still acronym-only%n",
            sum.targets(), sum.headerFound(), sum.noHeader(), sum.failed(),
            sum.nowIdentified(), sum.stillAcronymOnly());
        return;
      }
      if (fhirCodeSystemMode) {
        if (fhirFiles.isEmpty()) {
          throw new IllegalArgumentException("--source fhir-codesystem requires at least one --file <path.json>");
        }
        if (acronyms.size() > 1 || (acronyms.size() == 1 && fhirFiles.size() > 1)) {
          throw new IllegalArgumentException("Specify at most one positional acronym when ingesting a single --file");
        }
        FhirPackageCodeSystemIngestor ingestor = new FhirPackageCodeSystemIngestor(
            catalog, snapshotDir, includeExamples, setLatest);
        String explicitAcronym = acronyms.isEmpty() ? null : acronyms.get(0);
        for (Path file : fhirFiles) {
          FhirPackageCodeSystemIngestor.SingleFileReport r =
              ingestor.ingestCodeSystemFile(file, sourceSystem, explicitAcronym);
          System.out.printf("fhir-codesystem %s:%s (%s): version=%s, concepts=%d, edges=%d, reused=%s%n",
              r.sourceSystem(), r.acronym(), r.canonicalUrl(), r.versionId(), r.conceptCount(), r.edgeCount(), r.reused());
        }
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
          IngestJob selected = job;
          Publisher publisher = publishers.get(acronym);
          if (publisher != null) {
            selected = new IngestJob(publisher.source()).withSourceSystem(sourceSystem);
            selected.presentationOverride = job.presentationOverride;
          }
          IngestResult r = valuesets
              ? selected.ingestValueSetCollectionLatest(catalog, acronym, snapshotDir)
              : selected.ingestLatest(catalog, acronym, snapshotDir);
          System.out.printf("%s%s: version %s, %d classes, %d edges -> %s%n",
              valuesets ? "[value-set collection] " : "", acronym, r.versionId(), r.classCount(),
              r.edgeCount(), r.snapshotFile());
        }
      }
    }
  }
}
