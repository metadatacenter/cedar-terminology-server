package org.metadatacenter.terms.codesystem;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.domainObjects.VersionTriple;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.UnversionedSource;

import java.io.IOException;
import java.io.InputStream;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authoritative, versioned CodeSystem registry translating bidirectionally between canonical FHIR
 * {@code (system, version, code)} triples and CEDAR {@code (sourceSystem, sourceAcronym, sourceIri,
 * VersionTriple, termIri)} identities.
 *
 * <p>Uses a two-tier lookup:
 * <ol>
 *   <li><b>Tier 1 (Curated versioned table):</b> {@code registry.json} covering major biomedical
 *       authorities (SNOMED CT, LOINC, NCIt + OID alias, ICD-10/CM/PCS, RxNorm, UCUM, DICOM, MeSH,
 *       ATC, CPT, NUCC, CVX, NDC, ISO/BCP standards, and OBO Foundry ontologies) plus a generic
 *       OBO PURL fallback rule.</li>
 *   <li><b>Tier 2 (Catalog-backed lookup):</b> {@link CatalogStore#listSourcesByIri(String)} so
 *       every ingested HL7/FHIR CodeSystem ({@code source_system = "fhir"}) and catalog ontology
 *       resolves automatically without hand-maintained rows.</li>
 * </ol>
 *
 * <p>When a local snapshot is held, code ↔ IRI translation prefers captured
 * declared notation rows before falling back to deterministic IRI rules.
 * Explicit unheld release pins never downgrade to {@code latest} and never fabricate content hashes.
 */
public final class CodeSystemRegistry {

  private static final Logger LOG = LoggerFactory.getLogger(CodeSystemRegistry.class);
  public static final int MAX_BATCH_ITEMS = 200;
  private static final String RESOURCE_PATH = "/org/metadatacenter/terms/codesystem/registry.json";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern OBO_SYSTEM_PURL = Pattern.compile(
      "^https?://purl\\.obolibrary\\.org/obo/([a-z][a-z0-9_-]*?)(?:\\.owl)?$", Pattern.CASE_INSENSITIVE);

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record RegistryFile(String registryVersion, List<RawEntry> entries) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record RawEntry(
      String canonicalSystem,
      @Nullable List<String> aliases,
      String name,
      String authority,
      String sourceSystem,
      String sourceAcronym,
      @Nullable String sourceIri,
      String iriPrefix,
      String codeStyle,
      String versionStyle) {}

  private static final RegistryData DEFAULT_DATA = loadFromClasspath();

  private record RegistryData(
      String registryVersion,
      List<CodeSystemEntry> entries,
      Map<String, CodeSystemEntry> bySystemUri,
      Map<SourceKey, CodeSystemEntry> bySourceKey,
      Map<String, CodeSystemEntry> bySourceIri) {}

  /**
   * Optional live remote verifier for unpinned unheld BioPortal sources (such as SNOMED CT),
   * invoked only when a resolve request explicitly sets {@code verifyUnheldLive = true}.
   */
  @FunctionalInterface
  public interface LiveTermVerifier {
    record Verification(boolean found, @Nullable String prefLabel, @Nullable Boolean obsolete, @Nullable String error) {
      public static Verification found(@Nullable String prefLabel, @Nullable Boolean obsolete) {
        return new Verification(true, prefLabel, obsolete, null);
      }

      public static Verification notFound() {
        return new Verification(false, null, null, null);
      }

      public static Verification unavailable(String error) {
        return new Verification(false, null, null, error);
      }
    }

    Verification verify(String sourceAcronym, String termIri);
  }

  private final RegistryData data;
  private final @Nullable CatalogSnapshotProvider provider;
  private final @Nullable CatalogStore catalog;
  private final @Nullable LiveTermVerifier liveVerifier;

  private CodeSystemRegistry(RegistryData data, @Nullable CatalogSnapshotProvider provider,
                             @Nullable CatalogStore catalog, @Nullable LiveTermVerifier liveVerifier) {
    this.data = data;
    this.provider = provider;
    this.catalog = catalog != null ? catalog : (provider == null ? null : provider.catalog());
    this.liveVerifier = liveVerifier;
  }

  /** Registry backed only by the versioned curated table (no local catalog). */
  public static CodeSystemRegistry loadDefault() {
    return new CodeSystemRegistry(DEFAULT_DATA, null, null, null);
  }

  /** Registry backed by the curated table plus an optional live BioPortal verifier. */
  public static CodeSystemRegistry withLiveVerifier(@Nullable LiveTermVerifier liveVerifier) {
    return new CodeSystemRegistry(DEFAULT_DATA, null, null, liveVerifier);
  }

  /** Registry backed by the curated table plus a live {@link CatalogSnapshotProvider}. */
  public static CodeSystemRegistry withProvider(@Nullable CatalogSnapshotProvider provider) {
    return withProviderAndLiveVerifier(provider, null);
  }

  /** Registry backed by the curated table, a live {@link CatalogSnapshotProvider}, and an optional live verifier. */
  public static CodeSystemRegistry withProviderAndLiveVerifier(
      @Nullable CatalogSnapshotProvider provider, @Nullable LiveTermVerifier liveVerifier) {
    return new CodeSystemRegistry(DEFAULT_DATA, provider, provider == null ? null : provider.catalog(), liveVerifier);
  }

  /** Registry backed by the curated table plus a {@link CatalogStore} (for tests/offline tools). */
  public static CodeSystemRegistry withCatalog(@Nullable CatalogStore catalog) {
    return withCatalogAndLiveVerifier(catalog, null);
  }

  /** Registry backed by the curated table, a {@link CatalogStore}, and an optional live verifier. */
  public static CodeSystemRegistry withCatalogAndLiveVerifier(
      @Nullable CatalogStore catalog, @Nullable LiveTermVerifier liveVerifier) {
    return new CodeSystemRegistry(DEFAULT_DATA, null, catalog, liveVerifier);
  }

  public String registryVersion() {
    return data.registryVersion();
  }

  public List<CodeSystemEntry> curatedEntries() {
    return data.entries();
  }

  /* ----------------------------------------------------------------------------------------------
   * API DTOs
   * ------------------------------------------------------------------------------------------- */

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RegistryEntryView(
      String canonicalSystem,
      List<String> aliases,
      String name,
      String authority,
      String sourceSystem,
      String sourceAcronym,
      @Nullable String sourceIri,
      String iriPrefix,
      String codeStyle,
      String versionStyle,
      String tier,
      boolean held,
      @Nullable VersionTriple latestVersion) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RegistryListing(
      String registryVersion,
      int curatedCount,
      int catalogCount,
      List<RegistryEntryView> entries) {}

  @JsonIgnoreProperties(ignoreUnknown = false)
  @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record FhirToCedarRequest(
      String system,
      @Nullable String version,
      @Nullable String code,
      @Schema(description = "A code mapping a previous resolution returned, as its identifier or whole. The code is "
          + "then resolved under that mapping, or reported unavailable when it is not held.", nullable = true,
          implementation = Object.class, oneOf = {String.class, CodeMapping.class})
      @Nullable JsonNode codeMapping) {

    public FhirToCedarRequest(String system, @Nullable String version, @Nullable String code) {
      this(system, version, code, null);
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record FhirToCedarResult(
      String status,
      @Nullable String canonicalSystem,
      @Nullable String requestedVersion,
      @Nullable String code,
      @Nullable String sourceSystem,
      @Nullable String sourceAcronym,
      @Nullable String sourceIri,
      @Nullable String tier,
      boolean sourceHeld,
      @Nullable VersionTriple version,
      @Nullable Boolean versionAmbiguous,
      @Nullable String versionMatchKind,
      @Nullable List<VersionTriple> heldVersions,
      @Nullable String termIri,
      @Nullable String termLabel,
      @Nullable String notation,
      @Nullable Boolean termVerified,
      @Nullable String reason,
      @Nullable String detail,
      @Schema(description = "When the code names several terms: each of them, in IRI order.", nullable = true)
      @Nullable List<String> candidates,
      @Schema(description = "How the term was found: notation, notationIgnoringCase, derived or "
          + "derivedIgnoringCase.", nullable = true)
      @Nullable String matchedBy,
      @Schema(description = "The code mapping the code was resolved under.", nullable = true)
      @Nullable CodeMapping codeMapping) {

    public FhirToCedarResult(String status, @Nullable String canonicalSystem, @Nullable String requestedVersion,
                             @Nullable String code, @Nullable String sourceSystem, @Nullable String sourceAcronym,
                             @Nullable String sourceIri, @Nullable String tier, boolean sourceHeld,
                             @Nullable VersionTriple version, @Nullable Boolean versionAmbiguous,
                             @Nullable String versionMatchKind, @Nullable List<VersionTriple> heldVersions,
                             @Nullable String termIri, @Nullable String termLabel, @Nullable String notation,
                             @Nullable Boolean termVerified, @Nullable String reason, @Nullable String detail) {
      this(status, canonicalSystem, requestedVersion, code, sourceSystem, sourceAcronym, sourceIri, tier, sourceHeld,
          version, versionAmbiguous, versionMatchKind, heldVersions, termIri, termLabel, notation, termVerified,
          reason, detail, null, null, null);
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = false)
  @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record CedarToFhirRequest(
      @Nullable String sourceSystem,
      @Nullable String sourceAcronym,
      @Nullable String sourceIri,
      @Nullable String versionId,
      @Nullable String termIri,
      @Schema(description = "Mapping identifier or complete mapping for this pinned release.",
          implementation = Object.class, oneOf = {String.class, CodeMapping.class})
      @Nullable JsonNode codeMapping,
      @Schema(description = "List held mappings for versionId. Omit termIri and codeMapping when listing.")
      @Nullable Boolean includeCodeMappings) {
    public CedarToFhirRequest(@Nullable String sourceSystem, @Nullable String sourceAcronym,
                              @Nullable String sourceIri, @Nullable String versionId, @Nullable String termIri,
                              @Nullable JsonNode codeMapping) {
      this(sourceSystem, sourceAcronym, sourceIri, versionId, termIri, codeMapping, null);
    }
    public CedarToFhirRequest(@Nullable String sourceSystem, @Nullable String sourceAcronym,
                              @Nullable String sourceIri, @Nullable String versionId, @Nullable String termIri) {
      this(sourceSystem, sourceAcronym, sourceIri, versionId, termIri, null);
    }
  }

  /** Public provenance excludes capture paths and other operator metadata. */
  public record MappingOption(CodeMapping codeMapping, boolean current, int entries, String origin) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record CedarToFhirResult(
      String status,
      @Nullable String sourceSystem,
      @Nullable String sourceAcronym,
      @Nullable String sourceIri,
      @Nullable String canonicalSystem,
      @Nullable String version,
      @Nullable String code,
      @Nullable String display,
      @Nullable String tier,
      @Nullable Boolean codeFromNotation,
      @Nullable String reason,
      @Nullable String detail,
      @Nullable CodeMapping codeMapping,
      @Nullable List<MappingOption> availableCodeMappings) {
    public CedarToFhirResult(String status, @Nullable String sourceSystem, @Nullable String sourceAcronym,
                             @Nullable String sourceIri, @Nullable String canonicalSystem, @Nullable String version,
                             @Nullable String code, @Nullable String display, @Nullable String tier,
                             @Nullable Boolean codeFromNotation, @Nullable String reason, @Nullable String detail) {
      this(status, sourceSystem, sourceAcronym, sourceIri, canonicalSystem, version, code, display, tier,
          codeFromNotation, reason, detail, null, null);
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = false)
  @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record ResolveRequest(
      @Nullable List<FhirToCedarRequest> fhirToCedar,
      @Nullable List<CedarToFhirRequest> cedarToFhir,
      @Schema(description = "When true, verify unpinned unheld BioPortal terms (such as SNOMED CT) live against BioPortal without storing local snapshots.", nullable = true)
      @Nullable Boolean verifyUnheldLive) {
    public ResolveRequest(
        @Nullable List<FhirToCedarRequest> fhirToCedar,
        @Nullable List<CedarToFhirRequest> cedarToFhir) {
      this(fhirToCedar, cedarToFhir, null);
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record ResolveResponse(
      String registryVersion,
      List<FhirToCedarResult> fhirToCedar,
      List<CedarToFhirResult> cedarToFhir) {}

  /* ----------------------------------------------------------------------------------------------
   * Listing
   * ------------------------------------------------------------------------------------------- */

  public RegistryListing list(boolean includeCatalog) throws SQLException {
    List<RegistryEntryView> views = new ArrayList<>();
    Map<SourceKey, CodeSystemEntry> seenKeys = new LinkedHashMap<>();
    for (CodeSystemEntry entry : data.entries()) {
      Optional<CatalogStore.SnapshotInfo> latest = resolveLatest(entry.sourceKey());
      views.add(toView(entry, latest.isPresent(), latest.map(CodeSystemVersionResolver::toTriple).orElse(null)));
      seenKeys.put(entry.sourceKey(), entry);
    }
    int catalogAdded = 0;
    if (includeCatalog && catalog != null) {
      for (CatalogStore.OntologyInfo info : catalog.listOntologies()) {
        if (UnversionedSource.current(info.sourceSystem()) || seenKeys.containsKey(info.key())) {
          continue;
        }
        Optional<String> iri = catalog.ontologyIri(info.sourceSystem(), info.acronym());
        if (iri.isEmpty() || iri.get().isBlank()) {
          continue;
        }
        Optional<CatalogStore.SnapshotInfo> latest = resolveLatest(info.key());
        CodeSystemEntry catEntry = CodeSystemEntry.fromCatalog(iri.get(), info.sourceSystem(), info.acronym(), info.name());
        views.add(toView(catEntry, latest.isPresent(), latest.map(CodeSystemVersionResolver::toTriple).orElse(null)));
        catalogAdded++;
      }
    }
    return new RegistryListing(data.registryVersion(), data.entries().size(), catalogAdded, List.copyOf(views));
  }

  private static RegistryEntryView toView(CodeSystemEntry e, boolean held, @Nullable VersionTriple latest) {
    return new RegistryEntryView(
        e.canonicalSystem(), e.aliases(), e.name(), e.authority(),
        e.sourceSystem(), e.sourceAcronym(), e.sourceIri(), e.iriPrefix(),
        e.codeStyle(), e.versionStyle(), e.tier(), held, latest);
  }

  /* ----------------------------------------------------------------------------------------------
   * Batch resolution
   * ------------------------------------------------------------------------------------------- */

  public ResolveResponse resolveBatch(@Nullable ResolveRequest request) throws SQLException {
    if (request == null) {
      throw new IllegalArgumentException("A resolve request needs a JSON body.");
    }
    List<FhirToCedarRequest> f2c = request.fhirToCedar() == null ? List.of() : request.fhirToCedar();
    List<CedarToFhirRequest> c2f = request.cedarToFhir() == null ? List.of() : request.cedarToFhir();
    if (f2c.isEmpty() && c2f.isEmpty()) {
      throw new IllegalArgumentException("Supply at least one item in fhirToCedar or cedarToFhir.");
    }
    if (f2c.size() > MAX_BATCH_ITEMS || c2f.size() > MAX_BATCH_ITEMS) {
      throw new IllegalArgumentException("At most " + MAX_BATCH_ITEMS + " items per direction may be resolved in one request.");
    }
    boolean verifyLive = Boolean.TRUE.equals(request.verifyUnheldLive());
    List<FhirToCedarResult> f2cOut = new ArrayList<>(f2c.size());
    for (FhirToCedarRequest item : f2c) {
      f2cOut.add(fhirToCedar(item, verifyLive));
    }
    List<CedarToFhirResult> c2fOut = new ArrayList<>(c2f.size());
    for (CedarToFhirRequest item : c2f) {
      c2fOut.add(cedarToFhir(item));
    }
    return new ResolveResponse(data.registryVersion(), List.copyOf(f2cOut), List.copyOf(c2fOut));
  }

  /* ----------------------------------------------------------------------------------------------
   * FHIR -> CEDAR
   * ------------------------------------------------------------------------------------------- */

  public FhirToCedarResult fhirToCedar(@Nullable FhirToCedarRequest request) throws SQLException {
    return fhirToCedar(request, false);
  }

  public FhirToCedarResult fhirToCedar(@Nullable FhirToCedarRequest request, boolean verifyUnheldLive) throws SQLException {
    if (request == null) {
      return invalidFhir(null, null, null, "invalidRequest", "Request item must not be null.");
    }
    CodeMapping.Requested mapping;
    try {
      mapping = CodeMapping.Requested.read(request.codeMapping());
    } catch (IllegalArgumentException e) {
      return invalidFhir(request.system(), request.version(), request.code(), "invalidCodeMapping",
          String.valueOf(e.getMessage()));
    }
    return fhirToCedar(request, mapping, verifyUnheldLive);
  }

  /**
   * As {@link #fhirToCedar(FhirToCedarRequest)}, under a code mapping already read. A whole mapping names the release
   * when the request names none.
   */
  public FhirToCedarResult fhirToCedar(FhirToCedarRequest request, CodeMapping.@Nullable Requested mapping)
      throws SQLException {
    return fhirToCedar(request, mapping, false);
  }

  private FhirToCedarResult fhirToCedar(
      FhirToCedarRequest request, CodeMapping.@Nullable Requested mapping, boolean verifyUnheldLive)
      throws SQLException {
    String code = blankToNull(request.code());
    FhirCanonical.ParseResult parsed = FhirCanonical.parse(request.system(), request.version());
    if (parsed instanceof FhirCanonical.Invalid inv) {
      return invalidFhir(request.system(), request.version(), code, inv.reason(), inv.detail());
    }
    FhirCanonical.Parsed canonical = (FhirCanonical.Parsed) parsed;
    String systemUri = canonical.system();
    String requestedVersion = canonical.version();
    CodeMapping full = mapping == null ? null : mapping.full();
    if (requestedVersion == null && full != null) {
      requestedVersion = full.release();
    }

    // Resolve candidate CodeSystem entries (Tier 1 curated, Tier 2 catalog, generic OBO)
    List<CodeSystemEntry> candidates = lookupBySystemUri(systemUri);
    if (candidates.isEmpty()) {
      return new FhirToCedarResult(
          "unmapped", systemUri, requestedVersion, code,
          null, null, null, null, false,
          null, null, null, null,
          null, null, null, null,
          "unknownCodeSystem", "No authoritative mapping or catalog source found for " + systemUri + ".");
    }

    // Pick the best candidate: evaluate every candidate whose resolved release's frozen identity matches systemUri.
    // Prefer the curated authority, then FHIR. Multiple matches within one authority are ambiguous.
    record CandidateMatch(CodeSystemEntry entry, CodeSystemVersionResolver.VersionResolution res) {}
    List<CandidateMatch> resolvedMatches = new ArrayList<>();
    CodeSystemEntry fallbackEntry = candidates.get(0);
    CodeSystemVersionResolver.VersionResolution fallbackRes = null;
    String preferredReleaseId = full == null ? null : full.release();
    for (CodeSystemEntry candidate : candidates) {
      var res = CodeSystemVersionResolver.resolve(
          catalog, candidate.sourceKey(), candidate.canonicalSystem(), candidate.versionStyle(),
          requestedVersion, preferredReleaseId);
      if (res instanceof CodeSystemVersionResolver.Resolved r
          && !releaseMatchesSystemUri(candidate, r.version().id(), systemUri)) {
        res = new CodeSystemVersionResolver.Unheld(
            systemUri,
            requestedVersion,
            List.of(),
            "versionNotHeld",
            "Release '" + r.version().id() + "' of " + candidate.sourceKey().format()
                + " is frozen under a different canonical URI than '" + systemUri + "'.");
      } else if (res instanceof CodeSystemVersionResolver.Latest l
          && !releaseMatchesSystemUri(candidate, l.version().id(), systemUri)) {
        res = new CodeSystemVersionResolver.Unheld(
            systemUri,
            requestedVersion,
            List.of(),
            "versionNotHeld",
            "The latest release of " + candidate.sourceKey().format()
                + " is frozen under a different canonical URI than '" + systemUri + "'.");
      }
      if (fallbackRes == null) {
        fallbackEntry = candidate;
        fallbackRes = res;
      }
      if (res instanceof CodeSystemVersionResolver.Resolved || res instanceof CodeSystemVersionResolver.Latest) {
        resolvedMatches.add(new CandidateMatch(candidate, res));
      } else if (fallbackRes instanceof CodeSystemVersionResolver.Unheld u1 && u1.heldVersions().isEmpty()
          && res instanceof CodeSystemVersionResolver.Unheld u2 && !u2.heldVersions().isEmpty()) {
        fallbackEntry = candidate;
        fallbackRes = res;
      }
    }
    CodeSystemEntry chosen = fallbackEntry;
    CodeSystemVersionResolver.VersionResolution chosenRes = fallbackRes;
    if (!resolvedMatches.isEmpty()) {
      List<CandidateMatch> curatedHits = resolvedMatches.stream()
          .filter(m -> CodeSystemEntry.TIER_CURATED.equals(m.entry().tier())).toList();
      List<CandidateMatch> fhirHits = resolvedMatches.stream()
          .filter(m -> "fhir".equals(m.entry().sourceSystem())).toList();
      // A curated alias selects an authority. It cannot choose between two held
      // releases in that authority, including a peer using the alias as its source IRI.
      List<CandidateMatch> selectedPool = !curatedHits.isEmpty()
          ? resolvedMatches.stream().filter(m -> m.entry().sourceSystem()
              .equals(curatedHits.get(0).entry().sourceSystem())).toList()
          : (!fhirHits.isEmpty() ? fhirHits : resolvedMatches);
      if (selectedPool.size() > 1) {
        String competing = selectedPool.stream().map(m -> m.entry().sourceKey().format()).sorted()
            .collect(java.util.stream.Collectors.joining(", "));
        return new FhirToCedarResult(
            "ambiguous", systemUri, requestedVersion, code,
            null, null, systemUri, null, true,
            null, null, null, null,
            null, null, null, null,
            "ambiguousSourceIri",
            "Multiple catalog sources match canonical URI '" + systemUri + "' (" + competing
                + "); specify sourceSystem and sourceAcronym explicitly.");
      }
      chosen = selectedPool.get(0).entry();
      chosenRes = selectedPool.get(0).res();
    }
    CodeSystemVersionResolver.VersionResolution resolved = java.util.Objects.requireNonNull(chosenRes);
    if (resolved instanceof CodeSystemVersionResolver.Unheld unheld) {
      // Explicit pin unheld (or unpinned source not held): NEVER fabricate a VersionTriple.id or substitute latest.
      boolean sourceHeld = !unheld.heldVersions().isEmpty();
      if (mapping != null || (code != null && !chosen.acceptsCode(code))) {
        return new FhirToCedarResult(mapping != null ? "unavailable" : "unmapped", chosen.canonicalSystem(),
            requestedVersion, code, chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(), chosen.tier(),
            sourceHeld, null, null, null, unheld.heldVersions(), null, null, null, false,
            mapping != null ? "codeMappingUnavailable" : "codeSourceMismatch",
            "The requested code or mapping cannot be verified under this code system.");
      }
      String termIri = code == null || requestedVersion != null ? null : chosen.codeToIri(code);
      String status = requestedVersion != null ? "unheld" : "resolvedUnheld";
      if (verifyUnheldLive && liveVerifier != null && requestedVersion == null && code != null && termIri != null
          && SourceKey.DEFAULT_SYSTEM.equals(chosen.sourceSystem())) {
        LiveTermVerifier.Verification v = liveVerifier.verify(chosen.sourceAcronym(), termIri);
        if (v.found()) {
          return new FhirToCedarResult(
              "resolvedUnheld", chosen.canonicalSystem(), null, code,
              chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(), chosen.tier(),
              sourceHeld, null, null, null, unheld.heldVersions(),
              termIri, v.prefLabel(), code, Boolean.TRUE,
              "verifiedLiveBioPortal",
              "Verified live against BioPortal (" + chosen.sourceAcronym() + "); no local snapshot held.",
              null, "liveBioPortal", null);
        }
        if (v.error() == null) {
          return new FhirToCedarResult(
              "unmapped", chosen.canonicalSystem(), null, code,
              chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(), chosen.tier(),
              sourceHeld, null, null, null, unheld.heldVersions(),
              termIri, null, null, Boolean.FALSE,
              "codeNotFoundInLiveSource",
              "Code '" + code + "' was not found live in BioPortal " + chosen.sourceAcronym() + ".");
        }
        return new FhirToCedarResult(
            "resolvedUnheld", chosen.canonicalSystem(), null, code,
            chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(), chosen.tier(),
            sourceHeld, null, null, null, unheld.heldVersions(),
            termIri, null, null, Boolean.FALSE,
            "liveVerificationUnavailable", v.error());
      }
      return new FhirToCedarResult(
          status, chosen.canonicalSystem(), requestedVersion, code,
          chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(), chosen.tier(),
          sourceHeld, null, null, null, unheld.heldVersions(),
          termIri, null, null, code == null ? null : Boolean.FALSE,
          unheld.reason(), unheld.detail());
    }

    VersionTriple version;
    Boolean ambiguous;
    String matchKind;
    String observedNotationDigest = null;
    if (resolved instanceof CodeSystemVersionResolver.Resolved r) {
      version = r.version();
      ambiguous = r.ambiguous() ? Boolean.TRUE : Boolean.FALSE;
      matchKind = r.matchKind();
      observedNotationDigest = r.notationMapDigest();
    } else {
      version = ((CodeSystemVersionResolver.Latest) resolved).version();
      ambiguous = Boolean.FALSE;
      matchKind = "latest";
    }

    // Compare resolved IDs so a publisher version that selects the same release remains valid.
    // A contradictory mapping is an item error. Keep the other batch results in request order.
    if (full != null && !full.release().equals(version.id())) {
      return invalidFhir(systemUri, requestedVersion, code, "invalidCodeMapping",
          "The code mapping belongs to a different release from the resolved version.");
    }

    String frozenIri = frozenIdentityIri(chosen.sourceKey(), version.id());
    CodeSystemEntry effectiveEntry = chosen;
    if (frozenIri != null && CodeSystemEntry.TIER_CATALOG.equals(chosen.tier())
        && !frozenIri.equals(chosen.canonicalSystem())) {
      effectiveEntry = CodeSystemEntry.fromCatalog(frozenIri, chosen.sourceSystem(), chosen.sourceAcronym(),
          chosen.name());
    }
    String effectiveSourceIri = frozenIri != null ? frozenIri : effectiveEntry.sourceIri();

    // Resolve code -> termIri (preferring local snapshot notation lookup!)
    String termIri = null;
    String termLabel = null;
    String notation = null;
    Boolean termVerified = null;
    String reason = null;
    String detail = null;
    String status = "resolved";
    List<String> termCandidates = null;
    String matchedBy = null;
    CodeMapping codeMapping = null;
    if (code != null) {
      TermMatch match = resolveCodeInSnapshot(effectiveEntry, version.id(), code, observedNotationDigest, mapping);
      termIri = match.termIri();
      termLabel = match.termLabel();
      notation = match.notation();
      termVerified = match.verified();
      matchedBy = match.matchedBy();
      codeMapping = match.mapping();
      if (match.outcome() == CodeResolver.Outcome.AMBIGUOUS) {
        status = "ambiguous";
        termCandidates = match.candidates();
        reason = "ambiguousCode";
        detail = match.message();
      } else if (match.outcome() == CodeResolver.Outcome.UNAVAILABLE) {
        status = "unavailable";
        termIri = null;
        termVerified = Boolean.FALSE;
        reason = match.mapping() == null && match.message().startsWith("Release") ? "snapshotUnavailable"
            : "codeMappingUnavailable";
        detail = match.message();
      } else if (!match.verified()) {
        status = "unmapped";
        reason = "codeNotFoundInRelease";
        detail = "Code '" + code + "' was not found in release " + version.id() + " of "
            + effectiveEntry.sourceKey().format() + ".";
      }
    } else if (mapping != null) {
      try (OpenedSnapshot opened = openSnapshot(effectiveEntry.sourceKey(), version.id())) {
        if (opened == null) {
          status = "unavailable";
          reason = "snapshotUnavailable";
          detail = "Release " + version.id() + " of " + effectiveEntry.sourceKey().format() + " could not be opened.";
        } else {
          CodeResolver.Match probe = CodeResolver.resolve(opened.store(), version.id(), effectiveEntry, "",
              observedNotationDigest, mapping);
          if (probe.outcome() == CodeResolver.Outcome.UNAVAILABLE) {
            status = "unavailable";
            reason = "codeMappingUnavailable";
            detail = probe.message();
          } else {
            codeMapping = probe.mapping();
          }
        }
      }
    }

    return new FhirToCedarResult(
        status, effectiveEntry.canonicalSystem(), requestedVersion, code,
        effectiveEntry.sourceSystem(), effectiveEntry.sourceAcronym(), effectiveSourceIri, effectiveEntry.tier(),
        true, version, ambiguous, matchKind, null,
        termIri, termLabel, notation, termVerified, reason, detail, termCandidates, matchedBy, codeMapping);
  }

  private record TermMatch(CodeResolver.Outcome outcome, @Nullable String termIri, @Nullable String termLabel,
                           @Nullable String notation, boolean verified, List<String> candidates,
                           @Nullable String matchedBy, @Nullable CodeMapping mapping, String message) {}

  /**
   * The term a code names in one release, by {@link CodeResolver}. A snapshot that cannot be opened is unavailable,
   * not evidence that the code is absent.
   */
  private TermMatch resolveCodeInSnapshot(CodeSystemEntry entry, String versionId, String code,
                                          @Nullable String observedNotationDigest,
                                          CodeMapping.@Nullable Requested mapping) throws SQLException {
    try (OpenedSnapshot opened = openSnapshot(entry.sourceKey(), versionId)) {
      if (opened == null) {
        return new TermMatch(CodeResolver.Outcome.UNAVAILABLE, null, null, null, false, List.of(), null, null,
            "Release " + versionId + " of " + entry.sourceKey().format() + " could not be opened.");
      }
      SnapshotStore store = opened.store();
      CodeResolver.Match match = CodeResolver.resolve(store, versionId, entry, code, observedNotationDigest, mapping);
      if (match.outcome() == CodeResolver.Outcome.RESOLVED && match.iri() != null) {
        String iri = match.iri();
        if (!entry.acceptsTerm(iri) || !entry.acceptsCode(code)) {
          return new TermMatch(CodeResolver.Outcome.NOT_FOUND, null, null, null, false, List.of(), null,
              match.mapping(), "The term or code belongs to a different OBO source.");
        }
        Optional<SnapshotStore.Concept> hit = store.get(iri);
        String served = match.mapping() != null
            ? CodeResolver.codeFor(store, match.mapping(), entry, iri)
            : CodeResolver.codeFor(store, versionId, entry, iri);
        return new TermMatch(match.outcome(), iri, hit.map(SnapshotStore.Concept::prefLabel).orElse(null),
            served != null ? served : code.trim(), true, List.of(), match.matchedBy(), match.mapping(),
            match.message());
      }
      return new TermMatch(match.outcome(), null, null, null, false, match.candidates(), null, match.mapping(),
          match.message());
    }
  }

  /* ----------------------------------------------------------------------------------------------
   * CEDAR -> FHIR
   * ------------------------------------------------------------------------------------------- */

  public CedarToFhirResult cedarToFhir(@Nullable CedarToFhirRequest request) throws SQLException {
    if (request == null) {
      return new CedarToFhirResult("invalid", null, null, null, null, null, null, null, null, null,
          "invalidRequest", "Request item must not be null.");
    }
    String acronym = blankToNull(request.sourceAcronym());
    String sourceIri = blankToNull(request.sourceIri());
    if (acronym == null && sourceIri == null) {
      return new CedarToFhirResult("invalid", request.sourceSystem(), null, null, null, null, null, null, null, null,
          "missingSource", "Supply sourceAcronym or sourceIri.");
    }
    boolean explicitSystem = blankToNull(request.sourceSystem()) != null;
    String sys = SourceKey.normalizeSystem(request.sourceSystem());
    if (UnversionedSource.current(sys))
      return new CedarToFhirResult("unavailable", sys, acronym, null, null, null, null, null, null, null,
          "unversioned", "An unversioned vocabulary cannot verify a code mapping.");
    String versionId = request.versionId();
    if (versionId != null && (versionId.isBlank() || !versionId.equals(versionId.strip()))) {
      return new CedarToFhirResult("invalid", sys, acronym, sourceIri, null, null, null, null, null, null,
          "invalidVersion", "An explicit release ID cannot be blank or padded.");
    }
    String termIri = blankToNull(request.termIri());

    CodeMapping.Requested requested;
    try {
      requested = CodeMapping.Requested.read(request.codeMapping());
    } catch (IllegalArgumentException e) {
      return new CedarToFhirResult("invalid", sys, acronym, sourceIri, null, null, null, null, null, null,
          "invalidCodeMapping", e.getMessage());
    }
    boolean describe = Boolean.TRUE.equals(request.includeCodeMappings());
    if (describe && (versionId == null || termIri != null || requested != null)) {
      return new CedarToFhirResult("invalid", sys, acronym, sourceIri, null, null, null, null, null, null,
          "invalidCodeMapping", "List mappings with versionId alone.");
    }
    if (requested != null && (versionId == null || termIri == null)) {
      return new CedarToFhirResult("invalid", sys, acronym, sourceIri, null, null, null, null, null, null,
          "invalidCodeMapping", "Specify both versionId and termIri with codeMapping.");
    }

    CedarLookup lookedUp = lookupByCedarChecked(sys, explicitSystem, acronym, sourceIri, versionId);
    if (lookedUp.ambiguousSources() != null) {
      return new CedarToFhirResult("ambiguous", sys, null, sourceIri, null, null, null, null, null, null,
          "ambiguousSourceIri", "Multiple catalog sources match sourceIri '" + sourceIri + "' ("
              + String.join(", ", lookedUp.ambiguousSources()) + "); supply sourceAcronym to disambiguate.");
    }
    CodeSystemEntry entry = lookedUp.entry();
    if (entry == null) {
      return new CedarToFhirResult("unmapped", sys, acronym, sourceIri, null, null, null, null, null, null,
          "unknownSource", "No canonical FHIR CodeSystem mapping found for "
              + (acronym != null ? SourceKey.of(sys, acronym).format() : sourceIri) + ".");
    }

    // Resolve version string if locally held; an explicit pin must resolve exactly and never fall through.
    String fhirVersion = null;
    Optional<CatalogStore.SnapshotInfo> snap = Optional.empty();
    if (versionId != null) {
      if (catalog == null) {
        return new CedarToFhirResult("unheld", entry.sourceSystem(), entry.sourceAcronym(), entry.sourceIri(),
            entry.canonicalSystem(), null, null, null, entry.tier(), null,
            "versionNotHeld", "Release '" + versionId + "' of " + entry.sourceKey().format() + " is not held locally.");
      }
      snap = catalog.resolveVersion(entry.sourceSystem(), entry.sourceAcronym(), versionId);
      if (snap.isEmpty()) {
        return new CedarToFhirResult("unheld", entry.sourceSystem(), entry.sourceAcronym(),
            sourceIri != null ? sourceIri : entry.sourceIri(),
            sourceIri != null && CodeSystemEntry.TIER_CATALOG.equals(entry.tier()) ? sourceIri : entry.canonicalSystem(),
            null, null, null, entry.tier(), null,
            "versionNotHeld", "Release '" + versionId + "' of " + entry.sourceKey().format() + " is not held locally.");
      }
    } else if (catalog != null) {
      snap = catalog.resolveLatest(entry.sourceSystem(), entry.sourceAcronym());
    }

    String resolvedVersionId = snap.map(CatalogStore.SnapshotInfo::versionId).orElse(null);
    String frozenIri = resolvedVersionId != null ? frozenIdentityIri(entry.sourceKey(), resolvedVersionId) : null;
    CodeSystemEntry effectiveEntry = entry;
    if (frozenIri != null && CodeSystemEntry.TIER_CATALOG.equals(entry.tier())
        && !frozenIri.equals(entry.canonicalSystem())) {
      effectiveEntry = CodeSystemEntry.fromCatalog(frozenIri, entry.sourceSystem(), entry.sourceAcronym(),
          entry.name());
    }
    String effectiveSourceIri = frozenIri != null ? frozenIri : effectiveEntry.sourceIri();

    // Verify sourceSystem, acronym, and frozen/current IRI together whenever sourceIri is supplied.
    if (sourceIri != null && !matchesCedarSourceIri(effectiveEntry, frozenIri, sourceIri)) {
      return new CedarToFhirResult("invalid", effectiveEntry.sourceSystem(), effectiveEntry.sourceAcronym(), sourceIri,
          null, null, null, null, null, null, "sourceIdentityConflict",
          "Supplied sourceIri '" + sourceIri + "' does not match " + effectiveEntry.sourceKey().format()
              + (resolvedVersionId != null ? "@" + resolvedVersionId : "") + ".");
    }

    if (snap.isPresent()) {
      fhirVersion = CodeSystemVersionResolver.toFhirVersion(effectiveEntry.versionStyle(), snap.get().declaredVersion());
    }

    if (!(FhirCanonical.parse(effectiveEntry.canonicalSystem(), null) instanceof FhirCanonical.Parsed parsed)
        || parsed.inlineVersion() || !parsed.system().equals(effectiveEntry.canonicalSystem())) {
      return new CedarToFhirResult("invalid", effectiveEntry.sourceSystem(), effectiveEntry.sourceAcronym(),
          effectiveSourceIri, null, null, null, null, null, null,
          "invalidSystemUri", "The held source does not have a valid CodeSystem URI.");
    }

    // Resolve code + display (preferring local snapshot notation + prefLabel).
    // When a catalog release was resolved, the snapshot MUST open; never fall back to derived codes on absent files.
    String code = null;
    String display = null;
    Boolean fromNotation = null;
    CodeMapping selected = null;
    List<MappingOption> options = null;
    if (resolvedVersionId != null && (termIri != null || describe)) {
      try (OpenedSnapshot opened = openSnapshot(effectiveEntry.sourceKey(), resolvedVersionId)) {
        if (opened == null) {
          return new CedarToFhirResult("unavailable", effectiveEntry.sourceSystem(), effectiveEntry.sourceAcronym(),
              effectiveSourceIri, effectiveEntry.canonicalSystem(), fhirVersion, null, null, effectiveEntry.tier(),
              null, "snapshotUnavailable",
              "Release " + resolvedVersionId + " of " + effectiveEntry.sourceKey().format() + " could not be opened.");
        }
        SnapshotStore store = opened.store();
        if (termIri == null) {
          options = new ArrayList<>();
          for (var map : store.notationMaps()) {
            var mapping = CodeMapping.of(resolvedVersionId, map.digest(), map.captured(), map.caseSensitive(),
                CodeResolver.POLICY, CodeResolver.derivationOf(effectiveEntry));
            String origin = map.capture() != null && map.capture().startsWith("root-assertions-v1:")
                ? "root-assertions-v1" : map.captured() ? "captured" : "uncaptured";
            options.add(new MappingOption(mapping, map.current(), map.entries(), origin));
          }
        } else {
          selected = CodeResolver.select(store, resolvedVersionId, effectiveEntry, requested);
          if (selected == null) {
            return new CedarToFhirResult("unavailable", sys, acronym, effectiveSourceIri,
                effectiveEntry.canonicalSystem(), fhirVersion, null, null, effectiveEntry.tier(), null,
                "codeMappingUnavailable", "The mapping is not held for this source and release.");
          }
          var concept = store.get(termIri);
          if (concept.isPresent() && effectiveEntry.acceptsTerm(termIri)) {
            display = concept.get().prefLabel();
            String served = CodeResolver.codeFor(store, selected, effectiveEntry, termIri);
            if (served != null && !served.isBlank() && effectiveEntry.acceptsCode(served)) {
              code = served;
              fromNotation = CodeResolver.notations(store, selected, termIri).stream()
                  .anyMatch(n -> n.value().equals(served));
            }
          }
        }
      }
    } else if (termIri != null && effectiveEntry.acceptsTerm(termIri)) {
      code = effectiveEntry.iriToCode(termIri);
      if (code != null) fromNotation = Boolean.FALSE;
    }

    if (termIri != null && code == null) {
      return new CedarToFhirResult("unmapped", effectiveEntry.sourceSystem(), effectiveEntry.sourceAcronym(),
          effectiveSourceIri, effectiveEntry.canonicalSystem(), fhirVersion, null, display, effectiveEntry.tier(),
          null, "noVerifiedCode", "No unique code resolves back to the requested term.");
    }
    return new CedarToFhirResult(
        "resolved", effectiveEntry.sourceSystem(), effectiveEntry.sourceAcronym(), effectiveSourceIri,
        effectiveEntry.canonicalSystem(), fhirVersion, code, display, effectiveEntry.tier(), fromNotation, null, null, selected, options);
  }

  /* ----------------------------------------------------------------------------------------------
   * Lookup helpers
   * ------------------------------------------------------------------------------------------- */

  /**
   * The CodeSystem a CEDAR source belongs to: the curated row for {@code (sourceSystem, acronym)} or for its
   * vocabulary IRI, else a catalog-backed entry for an ingested source with a known IRI, else the generic OBO
   * Foundry rule. Empty when none applies. Nothing is opened, so this is cheap enough to ask once per source.
   */
  public Optional<CodeSystemEntry> entryFor(@Nullable String sourceSystem, @Nullable String acronym,
                                            @Nullable String sourceIri) throws SQLException {
    String named = blankToNull(acronym);
    String identity = blankToNull(sourceIri);
    if (named == null && identity == null) {
      return Optional.empty();
    }
    return Optional.ofNullable(lookupByCedar(SourceKey.normalizeSystem(sourceSystem),
        blankToNull(sourceSystem) != null, named, identity, null));
  }

  /** Apply the release's historical derivation rule to a source-qualified code lookup too. */
  public Optional<CodeSystemEntry> entryForRelease(SourceKey key, String versionId) throws SQLException {
    String frozen = frozenIdentityIri(key, versionId);
    var entry = entryFor(key.sourceSystem(), key.acronym(), frozen);
    if (frozen != null && (entry.isEmpty() || CodeSystemEntry.TIER_CATALOG.equals(entry.get().tier()))) {
      return Optional.of(CodeSystemEntry.fromCatalog(frozen, key.sourceSystem(), key.acronym(),
          entry.map(CodeSystemEntry::name).orElse(key.acronym())));
    }
    return entry;
  }

  private @Nullable String frozenIdentityIri(SourceKey key, String versionId) throws SQLException {
    if (catalog == null) {
      return null;
    }
    return catalog.snapshotIdentity(key.sourceSystem(), key.acronym(), versionId)
        .map(CatalogStore.SnapshotIdentity::iri)
        .filter(v -> v != null && !v.isBlank())
        .orElse(null);
  }

  private boolean releaseMatchesSystemUri(CodeSystemEntry candidate, String versionId, String systemUri)
      throws SQLException {
    if (catalog == null) {
      return true;
    }
    String frozen = frozenIdentityIri(candidate.sourceKey(), versionId);
    if (CodeSystemEntry.TIER_CATALOG.equals(candidate.tier())) {
      String authoritative = frozen != null ? frozen
          : catalog.ontologyIri(candidate.sourceSystem(), candidate.sourceAcronym())
              .filter(v -> !v.isBlank()).orElse(candidate.sourceIri());
      return systemUri.equals(authoritative);
    }
    if (frozen == null) {
      return true;
    }
    return frozen.equals(systemUri)
        || frozen.equals(candidate.canonicalSystem())
        || frozen.equals(candidate.sourceIri())
        || candidate.aliases().contains(frozen);
  }

  private static boolean matchesCedarSourceIri(CodeSystemEntry entry, @Nullable String frozenIri, String suppliedIri) {
    if (CodeSystemEntry.TIER_CATALOG.equals(entry.tier())) {
      String expected = frozenIri != null ? frozenIri
          : (entry.sourceIri() != null ? entry.sourceIri() : entry.canonicalSystem());
      return suppliedIri.equals(expected);
    }
    if (frozenIri != null) {
      if (suppliedIri.equals(frozenIri)) {
        return true;
      }
      boolean frozenIsCurated = frozenIri.equals(entry.canonicalSystem())
          || frozenIri.equals(entry.sourceIri())
          || entry.aliases().contains(frozenIri);
      if (!frozenIsCurated) {
        return false;
      }
    }
    return suppliedIri.equals(entry.canonicalSystem())
        || suppliedIri.equals(entry.sourceIri())
        || entry.aliases().contains(suppliedIri);
  }

  private List<CodeSystemEntry> lookupBySystemUri(String systemUri) throws SQLException {
    List<CodeSystemEntry> out = new ArrayList<>();
    Map<SourceKey, Boolean> seen = new LinkedHashMap<>();

    // 1. Tier 1 curated table (canonical URI or alias)
    CodeSystemEntry curated = data.bySystemUri().get(systemUri);
    if (curated == null) curated = data.bySourceIri().get(systemUri);
    if (curated != null) {
      out.add(curated);
      seen.put(curated.sourceKey(), Boolean.TRUE);
    }

    // 2. Tier 2 catalog lookup by current ontology_source.iri and historical frozen snapshot_identity.iri
    if (catalog != null) {
      List<CatalogStore.OntologyInfo> catalogMatches = new ArrayList<>(catalog.listSourcesByIri(systemUri));
      if (catalogMatches.isEmpty() && curated != null && curated.sourceIri() != null
          && !curated.sourceIri().equals(systemUri)) {
        catalogMatches.addAll(catalog.listSourcesByIri(curated.sourceIri()));
      }
      catalogMatches.addAll(catalog.listSourcesByHistoricalIri(systemUri));
      // Prefer fhir sources before other non-curated catalog sources
      catalogMatches.sort((a, b) -> {
        int ra = "fhir".equals(a.sourceSystem()) ? 0 : 1;
        int rb = "fhir".equals(b.sourceSystem()) ? 0 : 1;
        int cmp = Integer.compare(ra, rb);
        return cmp != 0 ? cmp : a.key().compareTo(b.key());
      });
      for (CatalogStore.OntologyInfo info : catalogMatches) {
        if (!UnversionedSource.current(info.sourceSystem()) && !seen.containsKey(info.key())) {
          out.add(CodeSystemEntry.fromCatalog(systemUri, info.sourceSystem(), info.acronym(), info.name()));
          seen.put(info.key(), Boolean.TRUE);
        }
      }
    }

    // 3. Generic OBO Foundry rule when not in curated table or catalog
    if (out.isEmpty()) {
      CodeSystemEntry obo = genericOboEntry(systemUri);
      if (obo != null) {
        out.add(obo);
      }
    }

    return out;
  }

  private record CedarLookup(@Nullable CodeSystemEntry entry, @Nullable List<String> ambiguousSources) {
    static CedarLookup single(@Nullable CodeSystemEntry entry) { return new CedarLookup(entry, null); }
    static CedarLookup ambiguous(List<String> sources) { return new CedarLookup(null, sources); }
  }

  private @Nullable CodeSystemEntry lookupByCedar(
      String sourceSystem, boolean explicitSystem, @Nullable String acronym, @Nullable String sourceIri,
      @Nullable String versionId) throws SQLException {
    return lookupByCedarChecked(sourceSystem, explicitSystem, acronym, sourceIri, versionId).entry();
  }

  private CedarLookup lookupByCedarChecked(
      String sourceSystem, boolean explicitSystem, @Nullable String acronym, @Nullable String sourceIri,
      @Nullable String versionId) throws SQLException {
    if (acronym != null) {
      // 1. Exact Tier 1 match by (sourceSystem, acronym)
      CodeSystemEntry byKey = data.bySourceKey().get(SourceKey.of(sourceSystem, acronym));
      if (byKey != null) {
        return CedarLookup.single(byKey);
      }
      // 2. Tier 2 catalog lookup by (sourceSystem, acronym), honoring frozen release identity if pinned
      if (catalog != null) {
        String frozen = versionId != null ? frozenIdentityIri(SourceKey.of(sourceSystem, acronym), versionId) : null;
        String iri = frozen != null ? frozen
            : catalog.ontologyIri(sourceSystem, acronym).filter(v -> !v.isBlank()).orElse(null);
        if (iri != null) {
          CodeSystemEntry curated = data.bySystemUri().get(iri);
          if (curated != null && curated.sourceKey().equals(SourceKey.of(sourceSystem, acronym))) {
            return CedarLookup.single(curated);
          }
          String name = catalog.ontologyName(sourceSystem, acronym);
          return CedarLookup.single(CodeSystemEntry.fromCatalog(iri, sourceSystem, acronym, name));
        }
      }
      // 3. Do not cross authorities when acronym was explicitly supplied, unless a Tier 1/OBO fallback matches the same sourceSystem+acronym.
      if (sourceIri != null) {
        CodeSystemEntry byIri = data.bySourceIri().get(sourceIri);
        if (byIri == null) {
          byIri = data.bySystemUri().get(sourceIri);
        }
        if (byIri != null && byIri.sourceKey().equals(SourceKey.of(sourceSystem, acronym))) {
          return CedarLookup.single(byIri);
        }
        CodeSystemEntry obo = genericOboEntry(sourceIri);
        if (obo != null && obo.sourceKey().equals(SourceKey.of(sourceSystem, acronym))) {
          return CedarLookup.single(obo);
        }
      }
      return CedarLookup.single(null);
    }

    // No acronym supplied — look up by sourceIri scoped to sourceSystem (if explicitly given).
    if (sourceIri != null) {
      CodeSystemEntry curated = data.bySourceIri().get(sourceIri);
      if (curated == null) curated = data.bySystemUri().get(sourceIri);
      if (curated != null && explicitSystem && !curated.sourceSystem().equals(sourceSystem)) curated = null;
      if (curated != null) {
        return lookupCuratedSource(curated, sourceIri, versionId);
      }
      if (catalog != null) {
        List<CatalogStore.OntologyInfo> matches = new ArrayList<>();
        for (CatalogStore.OntologyInfo info : catalog.listSourcesByIri(sourceIri)) {
          if (!explicitSystem || info.sourceSystem().equals(sourceSystem)) {
            matches.add(info);
          }
        }
        for (CatalogStore.OntologyInfo info : catalog.listSourcesByHistoricalIri(sourceIri)) {
          if ((!explicitSystem || info.sourceSystem().equals(sourceSystem))
              && matches.stream().noneMatch(m -> m.key().equals(info.key()))) {
            matches.add(info);
          }
        }
        if (versionId != null) {
          List<CatalogStore.OntologyInfo> holding = new ArrayList<>();
          for (CatalogStore.OntologyInfo info : matches) {
            if (catalog.resolveVersion(info.sourceSystem(), info.acronym(), versionId).isPresent()) {
              String frozen = frozenIdentityIri(info.key(), versionId);
              if (frozen == null || frozen.equals(sourceIri)) {
                holding.add(info);
              }
            }
          }
          if (holding.size() > 1) {
            return CedarLookup.ambiguous(holding.stream().map(o -> o.key().format()).sorted().toList());
          }
          if (holding.size() == 1) {
            CatalogStore.OntologyInfo hit = holding.get(0);
            return CedarLookup.single(CodeSystemEntry.fromCatalog(sourceIri, hit.sourceSystem(), hit.acronym(),
                hit.name()));
          }
        }
        if (matches.size() > 1) {
          return CedarLookup.ambiguous(matches.stream().map(o -> o.key().format()).sorted().toList());
        }
        if (matches.size() == 1) {
          CatalogStore.OntologyInfo first = matches.get(0);
          return CedarLookup.single(CodeSystemEntry.fromCatalog(sourceIri, first.sourceSystem(), first.acronym(),
              first.name()));
        }
      }
      if (!explicitSystem || SourceKey.DEFAULT_SYSTEM.equals(sourceSystem)) {
        return CedarLookup.single(genericOboEntry(sourceIri));
      }
    }
    return CedarLookup.single(null);
  }

  /** Check an alias against current and frozen peers before applying registry precedence. */
  private CedarLookup lookupCuratedSource(CodeSystemEntry owner, String iri, @Nullable String versionId)
      throws SQLException {
    if (catalog == null) return CedarLookup.single(owner);
    Map<SourceKey, CodeSystemEntry> held = new LinkedHashMap<>();
    for (var candidate : lookupBySystemUri(iri)) {
      if (!candidate.sourceSystem().equals(owner.sourceSystem())) continue;
      var snap = versionId == null ? resolveLatest(candidate.sourceKey())
          : catalog.resolveVersion(candidate.sourceSystem(), candidate.sourceAcronym(), versionId);
      if (snap.isPresent() && releaseMatchesSystemUri(candidate, snap.get().versionId(), iri)) {
        held.put(candidate.sourceKey(), candidate);
      }
    }
    if (held.size() > 1) return CedarLookup.ambiguous(held.keySet().stream().map(SourceKey::format).sorted().toList());
    return CedarLookup.single(held.isEmpty() ? owner : held.values().iterator().next());
  }

  private static @Nullable CodeSystemEntry genericOboEntry(String uri) {
    Matcher m = OBO_SYSTEM_PURL.matcher(uri);
    if (!m.matches()) {
      return null;
    }
    String lower = m.group(1).toLowerCase(Locale.ROOT);
    // These BioPortal source keys and OBO prefixes differ from the uppercased PURL stem.
    String prefix = switch (lower) {
      case "fbbt" -> "FBbt";
      case "fbbi" -> "FBbi";
      case "fbcv" -> "FBcv";
      default -> lower.toUpperCase(Locale.ROOT);
    };
    String acronym = switch (lower) {
      case "fbbt" -> "FB-BT";
      case "fbcv" -> "FB-CV";
      default -> prefix;
    };
    String canonical = "http://purl.obolibrary.org/obo/" + lower + ".owl";
    return new CodeSystemEntry(
        canonical,
        List.of("http://purl.obolibrary.org/obo/" + lower),
        acronym,
        "OBO Foundry",
        SourceKey.DEFAULT_SYSTEM,
        acronym,
        canonical,
        "http://purl.obolibrary.org/obo/" + prefix + "_",
        CodeSystemEntry.CODE_STYLE_OBO_CURIE,
        CodeSystemEntry.VERSION_STYLE_OBO_DATE,
        CodeSystemEntry.TIER_OBO_GENERIC);
  }

  private Optional<CatalogStore.SnapshotInfo> resolveLatest(SourceKey key) throws SQLException {
    if (catalog == null) {
      return Optional.empty();
    }
    return catalog.resolveLatest(key.sourceSystem(), key.acronym());
  }

  private record OpenedSnapshot(SnapshotStore store, boolean owned) implements AutoCloseable {
    @Override
    public void close() {
      if (owned) {
        try {
          store.close();
        } catch (SQLException e) {
          LOG.debug("Failed to close temporary snapshot store", e);
        }
      }
    }
  }

  private @Nullable OpenedSnapshot openSnapshot(SourceKey key, String versionId) throws SQLException {
    if (provider != null) {
      Optional<SnapshotStore> opened = provider.forRelease(key.sourceSystem(), key.acronym(),
          ReleaseSelector.pin(versionId));
      if (opened.isPresent()) {
        return new OpenedSnapshot(opened.get(), false);
      }
    }
    if (catalog != null) {
      Optional<CatalogStore.SnapshotInfo> info = catalog.resolveVersion(key.sourceSystem(), key.acronym(), versionId);
      if (info.isPresent() && info.get().filePath() != null) {
        java.nio.file.Path path = java.nio.file.Path.of(info.get().filePath());
        if (java.nio.file.Files.isRegularFile(path) && java.nio.file.Files.isReadable(path)) {
          return new OpenedSnapshot(SnapshotStore.openForRead(path.toString()), true);
        }
      }
    }
    return null;
  }

  private static FhirToCedarResult invalidFhir(
      @Nullable String system, @Nullable String version, @Nullable String code, String reason, String detail) {
    return new FhirToCedarResult(
        "invalid", system, version, code,
        null, null, null, null, false,
        null, null, null, null,
        null, null, null, null,
        reason, detail);
  }

  private static @Nullable String blankToNull(@Nullable String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }

  private static RegistryData loadFromClasspath() {
    try (InputStream in = CodeSystemRegistry.class.getResourceAsStream(RESOURCE_PATH)) {
      if (in == null) {
        throw new IllegalStateException("Missing CodeSystem registry resource: " + RESOURCE_PATH);
      }
      RegistryFile file = JSON.readValue(in, RegistryFile.class);
      List<CodeSystemEntry> entries = new ArrayList<>();
      Map<String, CodeSystemEntry> bySystemUri = new LinkedHashMap<>();
      Map<SourceKey, CodeSystemEntry> bySourceKey = new LinkedHashMap<>();
      Map<String, CodeSystemEntry> bySourceIri = new LinkedHashMap<>();
      for (RawEntry raw : file.entries()) {
        CodeSystemEntry entry = new CodeSystemEntry(
            raw.canonicalSystem(), raw.aliases() == null ? List.of() : raw.aliases(),
            raw.name(), raw.authority(), raw.sourceSystem(), raw.sourceAcronym(),
            raw.sourceIri(), raw.iriPrefix(), raw.codeStyle(), raw.versionStyle(),
            CodeSystemEntry.TIER_CURATED);
        entries.add(entry);
        bySystemUri.put(entry.canonicalSystem(), entry);
        for (String alias : entry.aliases()) {
          bySystemUri.putIfAbsent(alias, entry);
        }
        bySourceKey.putIfAbsent(entry.sourceKey(), entry);
        if (entry.sourceIri() != null && !entry.sourceIri().isBlank()) {
          bySourceIri.putIfAbsent(entry.sourceIri(), entry);
        }
      }
      return new RegistryData(
          file.registryVersion(),
          List.copyOf(entries),
          Collections.unmodifiableMap(bySystemUri),
          Collections.unmodifiableMap(bySourceKey),
          Collections.unmodifiableMap(bySourceIri));
    } catch (IOException e) {
      throw new IllegalStateException("Failed to load CodeSystem registry from " + RESOURCE_PATH, e);
    }
  }
}
