package org.metadatacenter.terms.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.UnversionedSource;
import org.metadatacenter.terms.store.SourcePresentation;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.util.http.CedarError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import org.metadatacenter.artifacts.model.core.fields.constraints.ConstraintLinks;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.*;
import org.jspecify.annotations.Nullable;

/** Public presentation from CEDAR constraint identity. Never substitutes a missing pin. */
public final class ResourceDescriptionService {
  private static final Logger log = LoggerFactory.getLogger(ResourceDescriptionService.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private final @Nullable CatalogSnapshotProvider provider;
  private static @Nullable String publicBase;
  public static void configurePublicBase(String base) { publicBase = base == null ? null : base.replaceAll("/+$", ""); }
  static @Nullable String publicBase() { return publicBase; }


  private record Release(String sourceSystem, String acronym, String version) {}
  private record Metadata(Optional<SourcePresentation> profile, @Nullable String iri, CatalogStore.SnapshotInfo info) {}
  private record CanonicalLookupKey(
      String type,
      @Nullable String sourceSystem,
      String sourceAcronym,
      @Nullable String sourceIri,
      @Nullable String termIri,
      @Nullable String termBaseIri,
      @Nullable String versionId) {}
  /** A description together with the release it was resolved from, which a validator needs. */
  private record Resolved(ResourceDescription description, CatalogStore.SnapshotInfo release) {}
  private record ItemOutcome(@Nullable ResourceDescription description, @Nullable String validator,
                             @Nullable CedarError error) {
    BatchResourceDescription.Result toResult(String key) {
      return description != null
          ? BatchResourceDescription.Result.ofDescription(key, description)
          : BatchResourceDescription.Result.ofError(key, Objects.requireNonNull(error));
    }

    // An item is reported unchanged only after it resolved again under the current catalog and access
    // rules; a validator is never compared with anything a failed resolution produced.
    BatchResourceDescription.RevisionResult toRevisionResult(String key, @Nullable String ifNoneMatch) {
      if (description == null) return BatchResourceDescription.RevisionResult.ofError(key, Objects.requireNonNull(error));
      String current = Objects.requireNonNull(validator);
      return current.equals(ifNoneMatch)
          ? BatchResourceDescription.RevisionResult.ofUnchanged(key, current)
          : BatchResourceDescription.RevisionResult.ofDescription(key, description, current);
    }
  }

  // Only a search response or single batch call can reuse immutable release metadata. Always ask
  // the provider for the live store when checking a member, since an idle snapshot can be evicted
  // between lookups.
  private final @Nullable Map<Release, Metadata> releases;

  private final boolean bindBatchAliases;
  private final ResourceRevisions revisions;

  public ResourceDescriptionService(@Nullable CatalogSnapshotProvider provider) {
    this(provider, new ResourceRevisions(provider));
  }

  /** A service whose revision signals come from the given tracker, which tests use to control its clock. */
  public ResourceDescriptionService(@Nullable CatalogSnapshotProvider provider, ResourceRevisions revisions) {
    this(provider, null, false, revisions);
  }

  private ResourceDescriptionService(@Nullable CatalogSnapshotProvider provider, @Nullable Map<Release, Metadata> releases,
                                     boolean bindBatchAliases, ResourceRevisions revisions) {
    this.bindBatchAliases = bindBatchAliases;
    this.provider = provider;
    this.releases = releases;
    this.revisions = revisions;
  }

  static ResourceDescriptionService forSearchResponse(CatalogSnapshotProvider provider) {
    return new ResourceDescriptionService(provider, new HashMap<>(), false, new ResourceRevisions(provider));
  }

  void remember(CatalogStore.IndexedRelease release, Optional<SourcePresentation> profile) {
    var snapshot = release.snapshot();
    if (releases != null) {
      releases.put(new Release(snapshot.sourceSystem(), snapshot.acronym(), snapshot.versionId()),
          new Metadata(profile, release.iri(), snapshot));
    }
  }

  private @Nullable Metadata cached(String sourceSystem, String acronym, @Nullable String version) {
    return releases == null || version == null ? null
        : releases.get(new Release(SourceKey.normalizeSystem(sourceSystem), acronym, version));
  }

  Optional<SourcePresentation> presentationFor(ResourceDescription.Reference source) throws SQLException {
    String version = source.version() == null ? null : source.version().id();
    String requestedSystem = SourceKey.normalizeSystem(source.sourceSystem());
    Metadata known = cached(requestedSystem, source.sourceAcronym(), version);
    if (known != null) return known.profile();
    if (provider == null) return Optional.empty();
    var store = provider.forOntology(requestedSystem, source.sourceAcronym(), version);
    if (store.isPresent()) {
      return presentation(store.get());
    }
    if (!SourceKey.DEFAULT_SYSTEM.equals(requestedSystem)) {
      var legacy = provider.forOntology(SourceKey.DEFAULT_SYSTEM, source.sourceAcronym(), version);
      if (legacy.isPresent()) {
        var profile = presentation(legacy.get());
        if (profile.isPresent() && requestedSystem.equals(profile.get().sourceSystem())) {
          return profile;
        }
      }
    }
    return Optional.empty();
  }

  public static Optional<SourcePresentation> presentation(SnapshotStore store) throws SQLException {
    var encoded = store.getMeta(SourcePresentation.META_KEY);
    if (encoded.isEmpty()) return Optional.empty();
    try {
      return Optional.ofNullable(JSON.readValue(encoded.get(), SourcePresentation.class));
    } catch (java.io.IOException e) {
      throw new SQLException("Invalid stored resource presentation", e);
    }
  }

  public ResourceDescription describe(ResourceDescription.Reference requested) throws SQLException {
    return resolve(requested).description();
  }

  private Resolved resolve(ResourceDescription.Reference requested) throws SQLException {
    String type = requested.type();
    if (type == null || !Set.of("class", "branch", "ontology", "valueSet", "property").contains(type))
      throw new IllegalArgumentException("Unknown constraint type");
    String acronym = requested.sourceAcronym();
    if (acronym == null || acronym.isBlank()) throw new IllegalArgumentException("sourceAcronym is required");
    String iri = switch (type) {
      case "ontology" -> requested.sourceIri();
      case "branch", "valueSet" -> requested.termBaseIri();
      default -> requested.termIri();
    };
    if (!type.equals("ontology") && (iri == null || iri.isBlank()))
      throw new IllegalArgumentException("The constraint needs its termIri or termBaseIri");
    String version = requested.version() == null ? null : requested.version().id();
    boolean pinned = version != null && !version.isBlank() && !"latest".equalsIgnoreCase(version.trim());
    if (provider == null) {
      throw new NotFoundException(pinned ? "The requested version is not held" : "The source is not served");
    }
    // Bind a moving alias once per batch. Opening "latest" and resolving its metadata in
    // separate lookups could pair a term from one release with another release's identity.
    String selector = pinned ? Objects.requireNonNull(version) : CatalogStore.TAG_LATEST;
    String requestedSystem = SourceKey.normalizeSystem(requested.sourceSystem());
    boolean currentOnly = provider.currentDistribution(requestedSystem, acronym);
    if (UnversionedSource.current(requestedSystem) && (!currentOnly || version != null))
      throw new NotFoundException("The requested release is unavailable");
    if (currentOnly && !pinned) requestedSystem = UnversionedSource.SYSTEM;
    String catalogSystem = requestedSystem;
    Metadata metadata = cached(requestedSystem, acronym, selector);
    CatalogStore.SnapshotInfo resolvedInfo;
    SnapshotStore snapshot;
    if (metadata != null) {
      resolvedInfo = metadata.info();
      catalogSystem = resolvedInfo.sourceSystem();
      snapshot = provider.forOntology(catalogSystem, acronym, UnversionedSource.current(catalogSystem) ? null : resolvedInfo.versionId())
          .orElseThrow(() -> new NotFoundException(pinned ? "The requested version is not held" : "The source is not served"));
    } else {
      // Hash-shaped text resolves exactly or not at all; other text is a selector (see ReleaseSelector.parse).
      var directInfo = provider.snapshotInfo(requestedSystem, acronym, selector);
      if (directInfo.isPresent()) {
        resolvedInfo = directInfo.get();
        snapshot = provider.forOntology(requestedSystem, acronym, UnversionedSource.current(requestedSystem) ? null : resolvedInfo.versionId())
            .orElseThrow(() -> new NotFoundException(pinned ? "The requested version is not held" : "The source is not served"));
      } else if (!SourceKey.DEFAULT_SYSTEM.equals(requestedSystem)) {
        // Pre-backfill catalog compatibility: a snapshot stored under bioportal whose stored
        // SourcePresentation explicitly declares requestedSystem (e.g. epa for EPA-PFAS).
        var legacyInfo = provider.snapshotInfo(SourceKey.DEFAULT_SYSTEM, acronym, selector)
            .orElseThrow(() -> new NotFoundException(pinned ? "The requested version is not held" : "The source is not served"));
        var legacySnapshot = provider.forOntology(SourceKey.DEFAULT_SYSTEM, acronym, legacyInfo.versionId())
            .orElseThrow(() -> new NotFoundException(pinned ? "The requested version is not held" : "The source is not served"));
        var legacyProfile = presentation(legacySnapshot);
        if (legacyProfile.isEmpty() || !requestedSystem.equals(legacyProfile.get().sourceSystem())) {
          throw new NotFoundException("The source identity does not match");
        }
        catalogSystem = SourceKey.DEFAULT_SYSTEM;
        resolvedInfo = legacyInfo;
        snapshot = legacySnapshot;
      } else {
        throw new NotFoundException(pinned ? "The requested version is not held" : "The source is not served");
      }
      metadata = cached(catalogSystem, acronym, resolvedInfo.versionId());
      if (metadata == null) {
        var profile = presentation(snapshot);
        String sourceIri = provider.sourceIdentity(catalogSystem, acronym, resolvedInfo.versionId())
            .map(CatalogStore.SnapshotIdentity::iri).orElse(null);
        metadata = new Metadata(profile, sourceIri, resolvedInfo);
      }
      if (releases != null) {
        releases.put(new Release(catalogSystem, acronym, resolvedInfo.versionId()), metadata);
        if (bindBatchAliases) releases.put(new Release(requestedSystem, acronym, selector), metadata);
      }
    }
    var profile = metadata.profile();
    String sourceIri = metadata.iri();
    if (requested.sourceSystem() != null && profile.isPresent()
        && !requestedSystem.equals(profile.get().sourceSystem()))
      throw new NotFoundException("The source identity does not match");
    if (requested.sourceIri() != null && !requested.sourceIri().equals(sourceIri))
      throw new NotFoundException("The source identity does not match");
    var info = metadata.info();
    var resolved = UnversionedSource.current(catalogSystem) ? null : new SearchResponse.VersionInfo(info.versionId(), info.effectiveDate(), info.declaredVersion());
    var constraint = new ResourceDescription.Reference(type,
        UnversionedSource.current(catalogSystem) ? catalogSystem : profile.map(SourcePresentation::sourceSystem).orElse(requested.sourceSystem()), acronym, sourceIri,
        requested.termIri(), requested.termBaseIri(), resolved);
    if (type.equals("property")) {
      boolean found = false;
      if (snapshot.properties().available()) {
        for (String propertyKind : List.of("object", "datatype", "annotation"))
          if (snapshot.properties().property(iri, propertyKind).isPresent()) { found = true; break; }
      }
      if (!found) throw new NotFoundException("The property is not held in this version");
    } else if (!type.equals("ontology") && snapshot.get(iri).isEmpty()) {
      throw new NotFoundException("The resource is not held in this version");
    }
    return new Resolved(new ResourceDescription(constraint,
        profile.map(p -> landingPage(p, type, acronym, iri, info.versionId())).orElse(null)), info);
  }

  /**
   * Resolves a bounded list of correlated references in exact request order, deduplicating exact
   * duplicate references within the request and isolating per-item validation, missing-pin,
   * not-found, and transient store failures without discarding other results.
   */
  public BatchResourceDescription.Response describeBatch(List<BatchResourceDescription.ParsedItem> items) {
    List<ItemOutcome> outcomes = resolveBatch(items, false);
    List<BatchResourceDescription.Result> results = new ArrayList<>(items.size());
    for (int i = 0; i < items.size(); i++) {
      results.add(outcomes.get(i).toResult(items.get(i).key()));
    }
    return new BatchResourceDescription.Response(List.copyOf(results));
  }

  /**
   * The negotiated revision extension of {@link #describeBatch}: the same resolution, plus a validator
   * for every description and the revision of every source a valid reference names. An item whose
   * {@code ifNoneMatch} equals the validator of its fresh resolution is reported unchanged instead of
   * carrying the description again. Source revisions are read before any item is resolved, so a change
   * landing during the batch makes the client revalidate once more rather than miss the change.
   */
  public BatchResourceDescription.RevisionResponse describeBatchWithRevisions(
      List<BatchResourceDescription.ParsedItem> items) {
    if (items.size() > BatchResourceDescription.MAX_ITEMS) {
      throw new IllegalArgumentException(
          "items must contain at most " + BatchResourceDescription.MAX_ITEMS + " references");
    }
    Set<String> acronyms = new TreeSet<>();
    for (BatchResourceDescription.ParsedItem item : items) {
      ResourceDescription.Reference reference = item.reference();
      if (item.validationError() == null && reference != null && reference.sourceAcronym() != null) {
        acronyms.add(reference.sourceAcronym());
      }
    }
    var sources = revisions.sourceRevisions(acronyms);
    List<ItemOutcome> outcomes = resolveBatch(items, true);
    List<BatchResourceDescription.RevisionResult> results = new ArrayList<>(items.size());
    for (int i = 0; i < items.size(); i++) {
      var item = items.get(i);
      results.add(outcomes.get(i).toRevisionResult(item.key(), item.ifNoneMatch()));
    }
    return new BatchResourceDescription.RevisionResponse(List.copyOf(results), sources);
  }

  /** Current revision of each named source, for {@code GET /resources/revision}. */
  public ResourceRevisions.Signal sourceRevisions(Collection<String> acronyms) {
    return new ResourceRevisions.Signal(revisions.sourceRevisions(acronyms));
  }

  private List<ItemOutcome> resolveBatch(List<BatchResourceDescription.ParsedItem> items, boolean withValidators) {
    if (items.size() > BatchResourceDescription.MAX_ITEMS) {
      throw new IllegalArgumentException(
          "items must contain at most " + BatchResourceDescription.MAX_ITEMS + " references");
    }
    var scoped = new ResourceDescriptionService(provider, new HashMap<>(), true, revisions);
    Map<CanonicalLookupKey, ItemOutcome> outcomes = new HashMap<>(items.size() * 2);
    List<ItemOutcome> results = new ArrayList<>(items.size());
    for (BatchResourceDescription.ParsedItem item : items) {
      String validationError = item.validationError();
      ResourceDescription.Reference reference = item.reference();
      if (validationError != null || reference == null) {
        String message = validationError == null || validationError.isBlank()
            ? "Invalid constraint reference" : validationError;
        results.add(new ItemOutcome(null, null, cedarError(CedarResponseStatus.BAD_REQUEST, message, null)));
        continue;
      }
      CanonicalLookupKey lookupKey = canonicalKey(reference);
      ItemOutcome outcome = outcomes.get(lookupKey);
      if (outcome == null) {
        outcome = resolveSingleOutcome(scoped, reference, withValidators ? lookupKey : null);
        outcomes.put(lookupKey, outcome);
      }
      results.add(outcome);
    }
    return results;
  }

  private static ItemOutcome resolveSingleOutcome(ResourceDescriptionService scoped,
                                                  ResourceDescription.Reference reference,
                                                  @Nullable CanonicalLookupKey validatedIdentity) {
    try {
      Resolved resolved = scoped.resolve(reference);
      String validator = validatedIdentity == null ? null : validatorOf(validatedIdentity, resolved);
      return new ItemOutcome(resolved.description(), validator, null);
    } catch (NotFoundException e) {
      String message = e.getMessage();
      return new ItemOutcome(null, null, cedarError(CedarResponseStatus.NOT_FOUND,
          message == null || message.isBlank() ? "The resource is not available" : message, null));
    } catch (IllegalArgumentException e) {
      String message = e.getMessage();
      return new ItemOutcome(null, null, cedarError(CedarResponseStatus.BAD_REQUEST,
          message == null || message.isBlank() ? "Invalid constraint reference" : message, null));
    } catch (SQLException | java.io.IOException e) {
      String errorId = UUID.randomUUID().toString();
      log.error("Could not describe terminology resource in batch (errorId={})", errorId, e);
      return new ItemOutcome(null, null, cedarError(CedarResponseStatus.INTERNAL_SERVER_ERROR,
          "Could not describe the terminology resource", errorId));
    }
  }

  // The requested identity is bound into the validator, so a validator issued for an exact release
  // never confirms the moving alias that happens to resolve to it, or the other way round.
  private static String validatorOf(CanonicalLookupKey requested, Resolved resolved) throws java.io.IOException {
    List<@Nullable String> identity = Arrays.asList(requested.type(), requested.sourceSystem(),
        requested.sourceAcronym(), requested.sourceIri(), requested.termIri(), requested.termBaseIri(),
        requested.versionId() == null ? "alias:latest" : "pin:" + requested.versionId());
    return ResourceRevisions.validator(identity, resolved.release().licenseTier(),
        JSON.writeValueAsBytes(resolved.description()));
  }

  private static CanonicalLookupKey canonicalKey(ResourceDescription.Reference ref) {
    String versionId = ref.version() == null ? null : ref.version().id();
    if (versionId != null && "latest".equalsIgnoreCase(versionId.trim())) {
      versionId = null;
    }
    return new CanonicalLookupKey(
        ref.type(),
        ref.sourceSystem(),
        ref.sourceAcronym(),
        ref.sourceIri(),
        ref.termIri(),
        ref.termBaseIri(),
        versionId);
  }

  private static CedarError cedarError(CedarResponseStatus status, String message, @Nullable String errorId) {
    CedarErrorPack pack = new CedarErrorPack()
        .status(status)
        .message(message);
    return CedarError.from(pack, errorId, status.getStatusCode());
  }

  /** Optional enrichment must not turn an otherwise usable search result into a failed search. */
  public @Nullable ConstraintLinks linksFor(ResourceDescription.Reference reference) throws SQLException {
    try { return describe(reference).links(); }
    catch (NotFoundException e) { return null; }
  }

  public static final class NotFoundException extends RuntimeException {
    public NotFoundException(String message) { super(message); }
  }

  static @Nullable ConstraintLinks landingPage(SourcePresentation profile, String type, String acronym, @Nullable String iri,
                                               @Nullable String version) {
    var pattern = profile.links() == null ? null : profile.links().get(type);
    if (iri != null && profile.resourceLinks() != null && profile.resourceLinks().containsKey(iri))
      pattern = profile.resourceLinks().get(iri);
    if (pattern == null) return null;
    String page = expand(pattern.landingPage(), type, acronym, iri, version);
    String icon = expand(pattern.icon(), type, acronym, iri, version);
    return page == null && icon == null ? null : new ConstraintLinks(page, icon);
  }

  private static @Nullable String expand(@Nullable String pattern, String type, String acronym, @Nullable String iri,
                                         @Nullable String version) {
    if (pattern == null || pattern.contains("{serviceBase}") && publicBase == null
        || version == null && pattern.contains("{version.id}")) return null;
    String href = pattern.replace("{sourceAcronym}", encode(acronym))
        .replace("{sourceIri}", "ontology".equals(type) ? encode(iri) : "")
        .replace("{termIri}", encode(iri)).replace("{termBaseIri}", encode(iri))
        .replace("{termIriRaw}", iri == null ? "" : iri).replace("{version.id}", encode(version))
        .replace("{serviceBase}", publicBase == null ? "" : publicBase);
    try {
      URI uri = URI.create(href);
      if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
          || uri.getHost() == null || uri.getUserInfo() != null) return null;
      return uri.toASCIIString();
    } catch (IllegalArgumentException ignored) { return null; }
  }

  private static String encode(@Nullable String text) {
    return URLEncoder.encode(text == null ? "" : text, StandardCharsets.UTF_8).replace("+", "%20");
  }
}
