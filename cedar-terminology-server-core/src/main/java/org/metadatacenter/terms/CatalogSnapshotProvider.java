package org.metadatacenter.terms;

import org.metadatacenter.terms.domainObjects.Ontology;
import org.metadatacenter.terms.domainObjects.OntologyDetails;
import org.metadatacenter.terms.domainObjects.OntologyVersion;
import org.metadatacenter.terms.domainObjects.TermVersion;
import org.metadatacenter.terms.domainObjects.VersionTriple;
import org.metadatacenter.terms.search.ResourceDescriptionService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.UnversionedSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Resolves a terminology source {@code (sourceSystem, acronym)} to the {@link SnapshotStore} that
 * serves it, backed by a {@link CatalogStore} and gated by an explicit allowlist.
 *
 * <p>Allowlist tokens are either bare acronyms (defaulting to {@code bioportal}, e.g. {@code DOID}),
 * explicit {@code sourceSystem:acronym} pairs (e.g. {@code agroportal:AGROVOC}, {@code epa:EPA-PFAS}),
 * or whole-system wildcards ({@code fhir:*}).
 */
public class CatalogSnapshotProvider implements SqliteTerminologyService.SnapshotProvider, AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(CatalogSnapshotProvider.class);

  /** Source system for HL7/FHIR packaged CodeSystems, excluded from default unscoped corpus search. */
  public static final String FHIR_SYSTEM = "fhir";

  /** Source system for curated external standards (UCUM, BCP-47, ISO-3166, NUCC, CVX), excluded from default unscoped corpus search. */
  public static final String EXTERNAL_SYSTEM = "external";

  private final CatalogStore catalog;
  private final Set<SourceKey> allowedKeys;
  private final Set<String> allowedSystems;
  // Cached open stores keyed by snapshot file path (unique per snapshot), not by version_id: two
  // ontologies can share a content-hash version_id (INCENTIVE / INCENTIVE-VARS) yet have distinct
  // files, so keying on version_id alone would hand back the wrong ontology's store.
  private final ConcurrentHashMap<String, SnapshotStore> openByFile = new ConcurrentHashMap<>();

  public CatalogSnapshotProvider(CatalogStore catalog, Set<String> allowed) {
    this.catalog = catalog;
    Set<SourceKey> keys = new LinkedHashSet<>();
    Set<String> systems = new LinkedHashSet<>();
    for (String token : allowed) {
      if (token == null || token.isBlank()) continue;
      String trimmed = token.trim();
      if (trimmed.endsWith(":*") && trimmed.length() > 2) {
        systems.add(SourceKey.normalizeSystem(trimmed.substring(0, trimmed.length() - 2)));
      } else {
        keys.add(SourceKey.parse(trimmed));
      }
    }
    this.allowedKeys = Set.copyOf(keys);
    this.allowedSystems = Set.copyOf(systems);
  }

  @Override
  public Optional<SnapshotStore> forOntology(@Nullable String ontology) {
    return openForOntology(SourceKey.DEFAULT_SYSTEM, ontology, null);
  }

  @Override
  public boolean supportsVersionPins() { return true; }

  @Override
  public Optional<SnapshotStore> forOntology(@Nullable String ontology, @Nullable String version) {
    return openForOntology(SourceKey.DEFAULT_SYSTEM, ontology, version);
  }

  @Override
  public Optional<SnapshotStore> forOntology(@Nullable String sourceSystem, @Nullable String ontology,
                                             @Nullable String version) {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (SourceKey.DEFAULT_SYSTEM.equals(sys)) {
      return version == null ? forOntology(ontology) : forOntology(ontology, version);
    }
    return openForOntology(sys, ontology, version);
  }

  @Override
  public Optional<ServedSnapshot> serve(@Nullable String sourceSystem, @Nullable String ontology,
                                        @Nullable String version) {
    return opened(SourceKey.normalizeSystem(sourceSystem), ontology, version)
        .map(opened -> UnversionedSource.current(opened.info().sourceSystem())
            ? new ServedSnapshot(opened.store(), null, null, true)
            : new ServedSnapshot(opened.store(), sourceIriOf(opened.info()),
            TermVersion.of(toTriple(opened.info()))));
  }

  @Override
  public Optional<String> sourceIri(@Nullable String sourceSystem, @Nullable String ontology) {
    if (ontology == null || ontology.isBlank()) {
      return Optional.empty();
    }
    String sys = SourceKey.normalizeSystem(sourceSystem);
    try {
      if (UnversionedSource.current(sys)) return Optional.empty();
      return catalog.ontologyIri(filedUnder(sys, ontology), ontology).filter(iri -> !iri.isBlank());
    } catch (SQLException e) {
      log.warn("Catalog iri lookup failed for {}", SourceKey.of(sys, ontology), e);
      return Optional.empty();
    }
  }

  /**
   * The canonical IRI of the vocabulary a snapshot holds: the identity recorded for that release, which differs
   * from the current one where an acronym has named different ontologies, else the source's.
   */
  private @Nullable String sourceIriOf(CatalogStore.SnapshotInfo info) {
    Release key = new Release(info.sourceKey(), info.versionId());
    String known = sourceIris.get(key);
    if (known != null) {
      return known;
    }
    String iri;
    try {
      iri = catalog.snapshotIdentity(info.sourceSystem(), info.acronym(), info.versionId())
          .map(CatalogStore.SnapshotIdentity::iri)
          .filter(value -> value != null && !value.isBlank())
          .orElse(null);
    } catch (SQLException e) {
      log.warn("Catalog identity lookup failed for {}@{}", info.sourceKey(), info.versionId(), e);
      return null;
    }
    if (iri != null) {
      sourceIris.put(key, iri);
    }
    return iri;
  }

  /**
   * The canonical IRI of each release already asked for. A release's identity is fixed once recorded, and the map
   * holds at most one entry for each snapshot. A release with none is asked about again, since a backfill can
   * record one while the server runs.
   */
  private final ConcurrentHashMap<Release, String> sourceIris = new ConcurrentHashMap<>();

  /** One release of one source. */
  private record Release(SourceKey source, String versionId) {}

  /** An open snapshot, the catalog row it was resolved from, and any observed notation-map digest. */
  private record Opened(SnapshotStore store, CatalogStore.SnapshotInfo info, @Nullable String notationMapDigest) {}

  private Optional<SnapshotStore> openForOntology(String sys, @Nullable String ontology, @Nullable String version) {
    return opened(sys, ontology, version).map(Opened::store);
  }

  private Optional<Opened> opened(String sys, @Nullable String ontology, @Nullable String version) {
    return opened(sys, ontology, ReleaseSelector.parse(version));
  }

  private Optional<Opened> opened(String sys, @Nullable String ontology, ReleaseSelector selector) {
    if (ontology == null || ontology.isBlank() || !serves(sys, ontology)) {
      return Optional.empty();
    }
    try {
      Optional<CatalogStore.ResolvedRelease> resolved = selected(sys, ontology, selector);
      if (resolved.isEmpty()) {
        return Optional.empty();
      }
      if (resolved.get().ambiguous()) {
        CatalogStore.SnapshotInfo chosen = resolved.get().snapshot();
        log.warn("{} of {} is ambiguous: {} releases match; serving the newest ({}, released {}). "
                + "Pin a content hash for a reproducible reference.",
            selector.describe(), SourceKey.of(sys, ontology), resolved.get().candidates(),
            chosen.versionId(), chosen.releasedAt());
      }
      CatalogStore.SnapshotInfo info = resolved.get().snapshot();
      String file = info.filePath();
      // Handing out a store and recording its use happen as one step, under the same lock the
      // closing below takes for that file. Done apart, a store could be closed between the two and
      // handed out closed.
      SnapshotStore store = openByFile.compute(file, (key, current) -> {
        SnapshotStore served = current != null ? current : open(key);
        if (served != null) {
          lastUsed.put(key, System.nanoTime());
        }
        return served;
      });
      closeStoresGoneQuiet(file);
      return store == null ? Optional.empty()
          : Optional.of(new Opened(store, info, resolved.get().notationMapDigest()));
    } catch (SQLException e) {
      log.warn("Catalog lookup failed for {} at {}; falling back to remote",
          SourceKey.of(sys, ontology), selector.describe(), e);
      return Optional.empty();
    }
  }

  /** Whether this provider is allowed to serve a BioPortal ontology at all, before any version is resolved. */
  public boolean serves(String ontology) {
    return ontology != null && !ontology.isBlank() && serves(SourceKey.bioPortal(ontology));
  }

  /** An explicitly configured distribution can answer legacy floating sources only.
   * No release, alias or failed lookup can redirect a pin into this namespace. */
  public boolean currentDistribution(@Nullable String system, String acronym) {
    if (!UnversionedSource.approved(acronym) ||
        !allowedKeys.contains(SourceKey.of(UnversionedSource.SYSTEM, acronym))) return false;
    if (UnversionedSource.current(system)) return true;
    if (!SourceKey.DEFAULT_SYSTEM.equals(SourceKey.normalizeSystem(system))) return false;
    try {
      return catalog.resolveLatest(UnversionedSource.SYSTEM, acronym).isPresent()
          && catalog.resolveLatest(SourceKey.DEFAULT_SYSTEM, acronym).isEmpty();
    } catch (SQLException ex) {
      throw new IllegalStateException("Unable to check current vocabulary distribution", ex);
    }
  }

  private Optional<CatalogStore.ResolvedRelease> selected(String system, String acronym, ReleaseSelector selector)
      throws SQLException {
    if (selector instanceof ReleaseSelector.Latest && currentDistribution(system, acronym)) {
      return catalog.resolveRelease(UnversionedSource.SYSTEM, acronym, selector);
    }
    if (UnversionedSource.current(system) || !serves(SourceKey.of(system, acronym))) return Optional.empty();
    return catalog.resolveRelease(filedUnder(system, acronym), acronym, selector);
  }

  /**
   * The system whose catalog rows hold {@code (system, acronym)}. A catalog written before sources carried their
   * authority files every one of them under BioPortal, and the snapshot records whose it is. A source filed that
   * way answers under its own system too, since that is the system a saved field names. Rows filed under the
   * system itself always come first.
   */
  public String filedUnder(String system, String acronym) throws SQLException {
    if (SourceKey.DEFAULT_SYSTEM.equals(system) || UnversionedSource.current(system)
        || catalog.resolveLatest(system, acronym).isPresent()) {
      return system;
    }
    Optional<SnapshotStore> underBioPortal = forOntology(acronym);
    return underBioPortal.isPresent() && ResourceDescriptionService.presentation(underBioPortal.get())
        .filter(profile -> system.equals(profile.sourceSystem())).isPresent() ? SourceKey.DEFAULT_SYSTEM : system;
  }

  /** Whether this provider is allowed to serve {@code (sourceSystem, ontology)}. */
  public boolean serves(@Nullable String sourceSystem, @Nullable String ontology) {
    if (ontology == null || ontology.isBlank()) {
      return false;
    }
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (SourceKey.DEFAULT_SYSTEM.equals(sys)) {
      return serves(ontology) || currentDistribution(sys, ontology);
    }
    return serves(SourceKey.of(sys, ontology));
  }

  /** Whether this provider is allowed to serve {@code key}. */
  public boolean serves(SourceKey key) {
    if (UnversionedSource.current(key.sourceSystem()))
      return UnversionedSource.approved(key.acronym()) && allowedKeys.contains(key);
    return allowedKeys.contains(key) || allowedSystems.contains(key.sourceSystem());
  }

  /**
   * Whether {@code key} participates in default un-scoped corpus-wide search.
   * FHIR wire-protocol CodeSystems ({@code source_system = "fhir"}) and curated external
   * standards ({@code source_system = "external"}) are excluded from un-scoped corpus search so
   * protocol/unit/language codes do not pollute ontology picker hits, while remaining fully
   * searchable when explicitly requested in {@code sources[]}.
   */
  public boolean servesForCorpusSearch(SourceKey key) {
    return serves(key) && !FHIR_SYSTEM.equals(key.sourceSystem()) && !EXTERNAL_SYSTEM.equals(key.sourceSystem());
  }

  /**
   * The snapshot a version request resolves to, without opening it.
   */
  public Optional<CatalogStore.SnapshotInfo> snapshotInfo(String ontology, @Nullable String version) throws SQLException {
    return resolveSnapshotInfo(SourceKey.DEFAULT_SYSTEM, ontology, version);
  }

  /** Source-explicit counterpart of {@link #snapshotInfo(String, String)}. */
  public Optional<CatalogStore.SnapshotInfo> snapshotInfo(@Nullable String sourceSystem, String ontology,
                                                          @Nullable String version) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (SourceKey.DEFAULT_SYSTEM.equals(sys)) {
      return snapshotInfo(ontology, version);
    }
    return resolveSnapshotInfo(sys, ontology, version);
  }

  private Optional<CatalogStore.SnapshotInfo> resolveSnapshotInfo(String sys, String ontology, @Nullable String version)
      throws SQLException {
    if (!serves(sys, ontology)) {
      return Optional.empty();
    }
    return resolveInfo(sys, ontology, version);
  }

  /** The catalog behind this provider, for metadata a snapshot does not carry. */
  public CatalogStore catalog() {
    return catalog;
  }

  /** Identity of the resolved release, including historical uses of a reused acronym. */
  public Optional<CatalogStore.SnapshotIdentity> sourceIdentity(String ontology, @Nullable String version) throws SQLException {
    return resolveSourceIdentity(SourceKey.DEFAULT_SYSTEM, ontology, version);
  }

  /** Source-explicit counterpart of {@link #sourceIdentity(String, String)}. */
  public Optional<CatalogStore.SnapshotIdentity> sourceIdentity(@Nullable String sourceSystem, String ontology,
                                                                @Nullable String version) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (SourceKey.DEFAULT_SYSTEM.equals(sys)) {
      return sourceIdentity(ontology, version);
    }
    return resolveSourceIdentity(sys, ontology, version);
  }

  private Optional<CatalogStore.SnapshotIdentity> resolveSourceIdentity(String sys, String ontology,
                                                                        @Nullable String version) throws SQLException {
    var info = snapshotInfo(sys, ontology, version);
    return info.isEmpty() ? Optional.empty()
        : catalog.snapshotIdentity(filedUnder(sys, ontology), ontology, info.get().versionId());
  }

  private Optional<CatalogStore.SnapshotInfo> resolveInfo(String sourceSystem, String ontology, @Nullable String version)
      throws SQLException {
    return resolveInfo(sourceSystem, ontology, ReleaseSelector.parse(version));
  }

  /**
   * Resolves a selector within one source. Free text with the form of a content identity is exact and never falls
   * through: a missing pin is unavailable even when a tag, a release date or a declared version reads the same.
   * Other free text is a discovery request and may match several releases, in which case the newest is served and
   * the ambiguity logged.
   */
  private Optional<CatalogStore.SnapshotInfo> resolveInfo(String sourceSystem, String ontology,
                                                          ReleaseSelector selector) throws SQLException {
    Optional<CatalogStore.ResolvedRelease> resolved = selected(sourceSystem, ontology, selector);
    if (resolved.isPresent() && resolved.get().ambiguous()) {
      CatalogStore.SnapshotInfo chosen = resolved.get().snapshot();
      log.warn("{} of {} is ambiguous: {} releases match; serving the newest ({}, released {}). "
              + "Pin a content hash for a reproducible reference.",
          selector.describe(), SourceKey.of(sourceSystem, ontology), resolved.get().candidates(),
          chosen.versionId(), chosen.releasedAt());
    }
    return resolved.map(CatalogStore.ResolvedRelease::snapshot);
  }

  /** How {@code selector} resolves within one served source, with the match kind and candidate count. */
  public Optional<CatalogStore.ResolvedRelease> resolveRelease(@Nullable String sourceSystem, String ontology,
                                                               ReleaseSelector selector) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!serves(sys, ontology)) {
      return Optional.empty();
    }
    return selected(sys, ontology, selector);
  }

  /** The snapshot a selector resolves to within one served source, without opening it. */
  public Optional<CatalogStore.SnapshotInfo> releaseInfo(@Nullable String sourceSystem, String ontology,
                                                         ReleaseSelector selector) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (!serves(sys, ontology)) {
      return Optional.empty();
    }
    return resolveInfo(sys, ontology, selector);
  }

  /** The open snapshot a selector resolves to within one served source. */
  @Override
  public Optional<SnapshotStore> forRelease(@Nullable String sourceSystem, @Nullable String ontology,
                                            ReleaseSelector selector) {
    return opened(SourceKey.normalizeSystem(sourceSystem), ontology, selector).map(Opened::store);
  }

  /** Selector counterpart of {@link #serve(String, String, String)}. */
  @Override
  public Optional<ServedSnapshot> serveRelease(@Nullable String sourceSystem, @Nullable String ontology,
                                               ReleaseSelector selector) {
    return opened(SourceKey.normalizeSystem(sourceSystem), ontology, selector)
        .map(opened -> UnversionedSource.current(opened.info().sourceSystem())
            ? new ServedSnapshot(opened.store(), null, null, true)
            : new ServedSnapshot(opened.store(), sourceIriOf(opened.info()),
            TermVersion.of(toTriple(opened.info()))));
  }

  /**
   * The open snapshot and catalog row a selector resolves to, resolved once, so callers that need both the store
   * and the identity of the release it holds read them from one catalog row.
   */
  public Optional<OpenedRelease> openRelease(@Nullable String sourceSystem, @Nullable String ontology,
                                             ReleaseSelector selector) {
    return opened(SourceKey.normalizeSystem(sourceSystem), ontology, selector)
        .map(opened -> new OpenedRelease(opened.store(), opened.info(), opened.notationMapDigest()));
  }

  /** An open snapshot, the catalog row it was resolved from, and any observed notation-map digest. */
  public record OpenedRelease(SnapshotStore store, CatalogStore.SnapshotInfo info,
                              @Nullable String notationMapDigest) {
    public OpenedRelease(SnapshotStore store, CatalogStore.SnapshotInfo info) {
      this(store, info, null);
    }
  }

  /** Selector counterpart of {@link #sourceIdentity(String, String, String)}. */
  public Optional<CatalogStore.SnapshotIdentity> releaseIdentity(@Nullable String sourceSystem, String ontology,
                                                                 ReleaseSelector selector) throws SQLException {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    var info = releaseInfo(sys, ontology, selector);
    return info.isEmpty() ? Optional.empty()
        : catalog.snapshotIdentity(filedUnder(sys, ontology), ontology, info.get().versionId());
  }

  /**
   * If {@code version} begins with an ISO calendar date ({@code YYYY-MM-DD}, optionally followed by a
   * time or anything else), returns that date; otherwise empty.
   */
  static Optional<String> asOfDate(@Nullable String version) {
    return CatalogStore.isoDatePrefix(version);
  }

  @Override
  public Optional<String> ontologyForConceptIri(@Nullable String conceptIri) {
    return sourceKeyForConceptIri(conceptIri).map(SourceKey::acronym);
  }

  @Override
  public Optional<SourceKey> sourceKeyForConceptIri(@Nullable String conceptIri) {
    if (conceptIri == null) {
      return Optional.empty();
    }
    try {
      return catalog.sourceKeyForNamespace(SnapshotStore.idspace(conceptIri))
          .filter(key -> !UnversionedSource.current(key.sourceSystem())).filter(this::serves);
    } catch (SQLException e) {
      log.warn("Catalog namespace lookup failed for concept {}", conceptIri, e);
      return Optional.empty();
    }
  }

  @Override
  public Optional<VersionTriple> currentVersion(@Nullable String ontology) {
    return currentVersion(SourceKey.DEFAULT_SYSTEM, ontology);
  }

  @Override
  public Optional<VersionTriple> currentVersion(@Nullable String sourceSystem, @Nullable String ontology) {
    if (ontology == null || ontology.isBlank() || !serves(sourceSystem, ontology)) {
      return Optional.empty();
    }
    String sys = SourceKey.normalizeSystem(sourceSystem);
    try {
      if (UnversionedSource.current(sys)) return Optional.empty();
      return catalog.resolveLatest(filedUnder(sys, ontology), ontology).map(CatalogSnapshotProvider::toTriple);
    } catch (SQLException e) {
      log.warn("Catalog current-version lookup failed for {}", SourceKey.of(sys, ontology), e);
      return Optional.empty();
    }
  }

  @Override
  public Optional<VersionTriple> currentVersionForValueSetCollection(@Nullable String vsCollection) {
    return currentVersionForValueSetCollection(SourceKey.DEFAULT_SYSTEM, vsCollection);
  }

  @Override
  public Optional<VersionTriple> currentVersionForValueSetCollection(@Nullable String sourceSystem,
                                                                     @Nullable String vsCollection) {
    if (vsCollection == null || vsCollection.isBlank()) {
      return Optional.empty();
    }
    String sys = SourceKey.normalizeSystem(sourceSystem);
    try {
      if (UnversionedSource.current(sys)) return Optional.empty();
      String filed = filedUnder(sys, vsCollection);
      if (!catalog.isValueSetCollection(filed, vsCollection)) {
        return Optional.empty();
      }
      return catalog.resolveLatest(filed, vsCollection).map(CatalogSnapshotProvider::toTriple);
    } catch (SQLException e) {
      log.warn("Catalog current-version lookup failed for value-set collection {}",
          SourceKey.of(sys, vsCollection), e);
      return Optional.empty();
    }
  }

  /**
   * Builds the {@link VersionTriple} for a snapshot: content-hash id, effective date (the source's
   * release date, or the ingest date when the source records none), and the declared-version label
   * as-is (may be null).
   */
  static VersionTriple toTriple(CatalogStore.SnapshotInfo s) {
    return new VersionTriple(s.versionId(), s.effectiveDate(), s.declaredVersion());
  }

  @Override
  public List<OntologyVersion> pinnedVersion(@Nullable String sourceSystem, String ontology, String versionId) {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (ontology.isBlank() || UnversionedSource.current(sys) || !serves(SourceKey.of(sys, ontology))
        || versionId.isBlank() || !versionId.equals(versionId.strip()) || "latest".equalsIgnoreCase(versionId))
      return List.of();
    try {
      // Release discovery drops older extractions of the same submission. A saved ID
      // may still refer to any of them. Verify it through the exact serving path.
      String filed = filedUnder(sys, ontology);
      var snapshot = catalog.resolveVersion(filed, ontology, versionId);
      if (snapshot.isEmpty() || !hasFile(snapshot.get())
          || opened(sys, ontology, new ReleaseSelector.Exact(versionId)).isEmpty()) return List.of();
      var s = snapshot.get();
      boolean latest = catalog.resolveLatest(filed, ontology).map(v -> versionId.equals(v.versionId())).orElse(false);
      return List.of(new OntologyVersion(versionId, s.declaredVersion(), s.releasedAt(), s.effectiveDate(), latest));
    } catch (SQLException failure) {
      log.warn("Catalog pin check failed for {}", SourceKey.of(sys, ontology), failure);
      return List.of();
    }
  }

  private static boolean hasFile(CatalogStore.SnapshotInfo snapshot) {
    String path = snapshot.filePath();
    if (path == null) return false;
    var file = new java.io.File(path);
    return file.isFile() && file.length() > 0;
  }

  @Override
  public List<OntologyVersion> versions(String ontology) {
    return versions(SourceKey.DEFAULT_SYSTEM, ontology);
  }

  @Override
  public List<OntologyVersion> versions(@Nullable String sourceSystem, String ontology) {
    if (ontology == null || ontology.isBlank()) return List.of();
    String sys = SourceKey.normalizeSystem(sourceSystem);
    if (UnversionedSource.current(sys) || !serves(SourceKey.of(sys, ontology))) return List.of();
    try {
      String filed = filedUnder(sys, ontology);
      String latest = catalog.resolveLatest(filed, ontology).map(CatalogStore.SnapshotInfo::versionId).orElse(null);
      List<OntologyVersion> out = new ArrayList<>();
      for (CatalogStore.SnapshotInfo s : catalog.listCurrentSnapshots(filed, ontology)) {
        if (!hasFile(s)) continue;
        out.add(new OntologyVersion(
            s.versionId(), s.declaredVersion(), s.releasedAt(), s.effectiveDate(), s.versionId().equals(latest)));
      }
      return out;
    } catch (SQLException e) {
      log.warn("Catalog version listing failed for {}", SourceKey.of(sys, ontology), e);
      return List.of();
    }
  }

  /**
   * The catalog's BioPortal ontologies that are also allowlisted — the ones this server serves
   * locally on the legacy BioPortal ontology-list endpoint.
   */
  @Override
  public List<Ontology> ontologies() {
    try {
      // One query for every count, rather than one for each ontology.
      Map<String, Integer> classCounts = new HashMap<>();
      for (CatalogStore.OntologyRankingMetadata current : catalog.listOntologyRankingMetadata()) {
        if (SourceKey.DEFAULT_SYSTEM.equals(current.sourceSystem()) && current.classCount() != null) {
          classCounts.put(current.acronym(), current.classCount());
        }
      }
      List<Ontology> out = new ArrayList<>();
      for (CatalogStore.OntologyInfo o : catalog.listOntologies()) {
        if (o.key().isBioPortal() && serves(o.key())) {
          OntologyDetails details = new OntologyDetails();
          details.setHasSubmissions(true);
          Integer classes = classCounts.get(o.acronym());
          if (classes != null) {
            details.recordClassCount(classes);
          }
          out.add(new Ontology(o.acronym(), BP_ONTOLOGY_BASE + o.acronym(), o.name(), false, details));
        }
      }
      return out;
    } catch (SQLException e) {
      log.warn("Catalog ontology listing failed; serving no local ontology list", e);
      return List.of();
    }
  }

  private static final String BP_ONTOLOGY_BASE = "https://data.bioontology.org/ontologies/";

  /** How many snapshots stay open before the quiet ones are closed. */
  private final int maxOpenSnapshots =
      Integer.getInteger("cedar.terminology.openSnapshots.max", 64);

  /**
   * How long a snapshot must have gone unasked-for before it may be closed.
   *
   * A store is handed to a caller and used after this method returns, so closing one still in use
   * would fail that request. Nothing holds a store for anything like this long — the slowest lookup
   * measured is about a second — so a store untouched for a minute is one nobody is reading.
   */
  private final long quietNanos = 1_000_000L
      * Long.getLong("cedar.terminology.openSnapshots.quietMillis", 60_000L);

  private final ConcurrentHashMap<String, Long> lastUsed = new ConcurrentHashMap<>();

  /**
   * Closes snapshots nobody has asked for lately, once too many are open.
   *
   * Without this every snapshot ever resolved stays open for the life of the process, and the
   * ceiling is the corpus rather than the working set: a pinned constraint opens a superseded
   * snapshot beside the current one, and every re-ingest strands the store it replaced. Each one
   * holds connections, so the cost is not only a file handle.
   *
   * The one just handed out is never a candidate, whatever its age.
   */
  private void closeStoresGoneQuiet(@Nullable String justUsed) {
    if (openByFile.size() <= maxOpenSnapshots) {
      return;
    }
    long now = System.nanoTime();
    List<String> quiet = lastUsed.entrySet().stream()
        .filter(e -> !e.getKey().equals(justUsed))
        .filter(e -> now - e.getValue() > quietNanos)
        .sorted(java.util.Map.Entry.comparingByValue())
        .map(java.util.Map.Entry::getKey)
        .toList();
    for (String file : quiet) {
      if (openByFile.size() <= maxOpenSnapshots) {
        return;
      }
      // Whether the store is still quiet is decided again under the lock that hands it out. A
      // request may have asked for it since the list was drawn up, and that request holds it now.
      SnapshotStore[] going = new SnapshotStore[1];
      openByFile.computeIfPresent(file, (key, store) -> {
        Long used = lastUsed.get(key);
        if (used != null && System.nanoTime() - used <= quietNanos) {
          return store;
        }
        lastUsed.remove(key);
        going[0] = store;
        return null;
      });
      if (going[0] == null) {
        continue;
      }
      try {
        going[0].close();
      } catch (SQLException e) {
        log.warn("Error closing quiet snapshot store {}", file, e);
      }
    }
  }

  /** How many snapshot stores are open, which is what the bound above governs. */
  int openSnapshotCount() {
    return openByFile.size();
  }

  private @Nullable SnapshotStore open(String path) {
    try {
      return SnapshotStore.openForRead(path);
    } catch (SQLException e) {
      log.warn("Failed to open snapshot file {}; falling back to remote", path, e);
      return null;
    }
  }

  @Override
  public void close() {
    for (SnapshotStore store : openByFile.values()) {
      try {
        store.close();
      } catch (SQLException e) {
        log.warn("Error closing snapshot store", e);
      }
    }
    openByFile.clear();
    lastUsed.clear();
    try {
      catalog.close();
    } catch (SQLException e) {
      log.warn("Error closing catalog store", e);
    }
  }
}
