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
 * {@code skos:notation}/{@code oboInOwl:id} rows before falling back to deterministic IRI rules.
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

  private final RegistryData data;
  private final @Nullable CatalogSnapshotProvider provider;
  private final @Nullable CatalogStore catalog;

  private CodeSystemRegistry(RegistryData data, @Nullable CatalogSnapshotProvider provider, @Nullable CatalogStore catalog) {
    this.data = data;
    this.provider = provider;
    this.catalog = catalog != null ? catalog : (provider == null ? null : provider.catalog());
  }

  /** Registry backed only by the versioned curated table (no local catalog). */
  public static CodeSystemRegistry loadDefault() {
    return new CodeSystemRegistry(DEFAULT_DATA, null, null);
  }

  /** Registry backed by the curated table plus a live {@link CatalogSnapshotProvider}. */
  public static CodeSystemRegistry withProvider(@Nullable CatalogSnapshotProvider provider) {
    return new CodeSystemRegistry(DEFAULT_DATA, provider, provider == null ? null : provider.catalog());
  }

  /** Registry backed by the curated table plus a {@link CatalogStore} (for tests/offline tools). */
  public static CodeSystemRegistry withCatalog(@Nullable CatalogStore catalog) {
    return new CodeSystemRegistry(DEFAULT_DATA, null, catalog);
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
      @Nullable String termIri) {}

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
      @Nullable String detail) {}

  @JsonIgnoreProperties(ignoreUnknown = false)
  @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record ResolveRequest(
      @Nullable List<FhirToCedarRequest> fhirToCedar,
      @Nullable List<CedarToFhirRequest> cedarToFhir) {}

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
        if (seenKeys.containsKey(info.key())) {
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
    List<FhirToCedarResult> f2cOut = new ArrayList<>(f2c.size());
    for (FhirToCedarRequest item : f2c) {
      f2cOut.add(fhirToCedar(item));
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
    return fhirToCedar(request, mapping);
  }

  /**
   * As {@link #fhirToCedar(FhirToCedarRequest)}, under a code mapping already read. A whole mapping names the release
   * when the request names none.
   */
  public FhirToCedarResult fhirToCedar(FhirToCedarRequest request, CodeMapping.@Nullable Requested mapping)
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

    // Pick the best candidate: when multiple authorities hold the same canonical IRI (e.g.
    // bioportal:DCM + fhir:dicom-dcim), prefer one that satisfies the requested version pin,
    // otherwise prefer a locally held candidate (Tier 1 first, then Tier 2).
    CodeSystemEntry chosen = candidates.get(0);
    CodeSystemVersionResolver.VersionResolution chosenRes = null;
    for (CodeSystemEntry candidate : candidates) {
      var res = CodeSystemVersionResolver.resolve(
          catalog, candidate.sourceKey(), candidate.canonicalSystem(), candidate.versionStyle(), requestedVersion);
      if (chosenRes == null) {
        chosen = candidate;
        chosenRes = res;
      }
      if (res instanceof CodeSystemVersionResolver.Resolved || res instanceof CodeSystemVersionResolver.Latest) {
        chosen = candidate;
        chosenRes = res;
        break;
      }
      if (chosenRes instanceof CodeSystemVersionResolver.Unheld u1 && u1.heldVersions().isEmpty()
          && res instanceof CodeSystemVersionResolver.Unheld u2 && !u2.heldVersions().isEmpty()) {
        chosen = candidate;
        chosenRes = res;
      }
    }
    CodeSystemVersionResolver.VersionResolution resolved = java.util.Objects.requireNonNull(chosenRes);
    if (resolved instanceof CodeSystemVersionResolver.Unheld unheld) {
      // Explicit pin unheld (or unpinned source not held): NEVER fabricate a VersionTriple.id or substitute latest.
      boolean sourceHeld = !unheld.heldVersions().isEmpty();
      String termIri = code == null ? null : chosen.codeToIri(code);
      String status = requestedVersion != null ? "unheld" : "resolvedUnheld";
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
    if (resolved instanceof CodeSystemVersionResolver.Resolved r) {
      version = r.version();
      ambiguous = r.ambiguous() ? Boolean.TRUE : Boolean.FALSE;
      matchKind = r.matchKind();
    } else {
      version = ((CodeSystemVersionResolver.Latest) resolved).version();
      ambiguous = Boolean.FALSE;
      matchKind = "latest";
    }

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
      TermMatch match = resolveCodeInSnapshot(chosen, version.id(), code, mapping);
      termIri = match.termIri();
      termLabel = match.termLabel();
      notation = match.notation();
      termVerified = match.verified();
      matchedBy = match.matchedBy();
      codeMapping = match.mapping();
      if (match.outcome() == CodeResolver.Outcome.AMBIGUOUS) {
        status = "ambiguous";
        termCandidates = match.candidates();
        reason = "codeAmbiguousInRelease";
        detail = match.message();
      } else if (match.outcome() == CodeResolver.Outcome.UNAVAILABLE) {
        reason = match.mapping() == null && match.message().startsWith("Release") ? "snapshotUnavailable"
            : "codeMappingUnavailable";
        detail = match.message();
      } else if (!match.verified()) {
        reason = "codeNotFoundInRelease";
        detail = "Code '" + code + "' was not found in release " + version.id() + " of " + chosen.sourceKey().format() + ".";
      }
    }

    return new FhirToCedarResult(
        status, chosen.canonicalSystem(), requestedVersion, code,
        chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(), chosen.tier(),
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
                                          CodeMapping.@Nullable Requested mapping) throws SQLException {
    try (OpenedSnapshot opened = openSnapshot(entry.sourceKey(), versionId)) {
      if (opened == null) {
        return new TermMatch(CodeResolver.Outcome.UNAVAILABLE, null, null, null, false, List.of(), null, null,
            "Release " + versionId + " of " + entry.sourceKey().format() + " could not be opened.");
      }
      SnapshotStore store = opened.store();
      CodeResolver.Match match = CodeResolver.resolve(store, versionId, entry, code, mapping);
      if (match.outcome() == CodeResolver.Outcome.RESOLVED && match.iri() != null) {
        String iri = match.iri();
        Optional<SnapshotStore.Concept> hit = store.get(iri);
        String served = CodeResolver.codeFor(store, versionId, entry, iri);
        return new TermMatch(match.outcome(), iri, hit.map(SnapshotStore.Concept::prefLabel).orElse(null),
            served != null ? served : code.trim(), true, List.of(), match.matchedBy(), match.mapping(),
            match.message());
      }
      String fallbackIri = match.outcome() == CodeResolver.Outcome.NOT_FOUND ? entry.codeToIri(code) : null;
      return new TermMatch(match.outcome(), fallbackIri, null, null, false, match.candidates(), null, match.mapping(),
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
    String sys = SourceKey.normalizeSystem(request.sourceSystem());
    String versionId = blankToNull(request.versionId());
    String termIri = blankToNull(request.termIri());

    CodeSystemEntry entry = lookupByCedar(sys, acronym, sourceIri);
    if (entry == null) {
      return new CedarToFhirResult("unmapped", sys, acronym, sourceIri, null, null, null, null, null, null,
          "unknownSource", "No canonical FHIR CodeSystem mapping found for "
              + (acronym != null ? SourceKey.of(sys, acronym).format() : sourceIri) + ".");
    }

    // Resolve version string if locally held
    String fhirVersion = null;
    String resolvedVersionId = versionId;
    if (catalog != null) {
      Optional<CatalogStore.SnapshotInfo> snap = versionId != null
          ? catalog.resolveVersion(entry.sourceSystem(), entry.sourceAcronym(), versionId)
          : catalog.resolveLatest(entry.sourceSystem(), entry.sourceAcronym());
      if (snap.isPresent()) {
        resolvedVersionId = snap.get().versionId();
        fhirVersion = CodeSystemVersionResolver.toFhirVersion(entry.versionStyle(), snap.get().declaredVersion());
      } else {
        // A release that is not held is not read; no other release stands in for it.
        resolvedVersionId = null;
      }
    }

    // Resolve code + display (preferring local snapshot notation + prefLabel)
    String code = null;
    String display = null;
    Boolean fromNotation = null;
    boolean readRelease = false;
    if (termIri != null) {
      if (resolvedVersionId != null) {
        try (OpenedSnapshot opened = openSnapshot(entry.sourceKey(), resolvedVersionId)) {
          if (opened != null) {
            readRelease = true;
            SnapshotStore store = opened.store();
            Optional<SnapshotStore.Concept> concept = store.get(termIri);
            if (concept.isPresent()) {
              display = concept.get().prefLabel();
            }
            // Only a code that resolves back to this term is offered; a code shared with another term is not.
            String served = CodeResolver.codeFor(store, resolvedVersionId, entry, termIri);
            if (served != null && !served.isBlank()) {
              code = served;
              fromNotation = store.notations(termIri).stream().anyMatch(n -> n.value().equals(served));
            }
          }
        }
      }
      // Without a release to read, the code system's rule is the only evidence. With one, a code the release does
      // not resolve back to the term is not offered.
      if (code == null && !readRelease) {
        code = entry.iriToCode(termIri);
        if (code != null) {
          fromNotation = Boolean.FALSE;
        }
      }
    }

    return new CedarToFhirResult(
        "resolved", entry.sourceSystem(), entry.sourceAcronym(), entry.sourceIri(),
        entry.canonicalSystem(), fhirVersion, code, display, entry.tier(), fromNotation, null, null);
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
    return Optional.ofNullable(lookupByCedar(SourceKey.normalizeSystem(sourceSystem), named, identity));
  }

  private List<CodeSystemEntry> lookupBySystemUri(String systemUri) throws SQLException {
    List<CodeSystemEntry> out = new ArrayList<>();
    Map<SourceKey, Boolean> seen = new LinkedHashMap<>();

    // 1. Tier 1 curated table (canonical URI or alias)
    CodeSystemEntry curated = data.bySystemUri().get(systemUri);
    if (curated != null) {
      out.add(curated);
      seen.put(curated.sourceKey(), Boolean.TRUE);
    }

    // 2. Tier 2 catalog lookup by ontology.iri (preferring source_system = "fhir" first!)
    if (catalog != null) {
      List<CatalogStore.OntologyInfo> catalogMatches = catalog.listSourcesByIri(systemUri);
      if (catalogMatches.isEmpty() && curated != null && curated.sourceIri() != null
          && !curated.sourceIri().equals(systemUri)) {
        catalogMatches = catalog.listSourcesByIri(curated.sourceIri());
      }
      // Prefer fhir sources before other non-curated catalog sources
      List<CatalogStore.OntologyInfo> sorted = new ArrayList<>(catalogMatches);
      sorted.sort((a, b) -> {
        int ra = "fhir".equals(a.sourceSystem()) ? 0 : 1;
        int rb = "fhir".equals(b.sourceSystem()) ? 0 : 1;
        int cmp = Integer.compare(ra, rb);
        return cmp != 0 ? cmp : a.key().compareTo(b.key());
      });
      for (CatalogStore.OntologyInfo info : sorted) {
        if (!seen.containsKey(info.key())) {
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

  private @Nullable CodeSystemEntry lookupByCedar(
      String sourceSystem, @Nullable String acronym, @Nullable String sourceIri) throws SQLException {
    // 1. Exact Tier 1 match by (sourceSystem, acronym)
    if (acronym != null) {
      CodeSystemEntry byKey = data.bySourceKey().get(SourceKey.of(sourceSystem, acronym));
      if (byKey != null) {
        return byKey;
      }
    }
    // 2. Tier 1 match by sourceIri or canonical system URI
    if (sourceIri != null) {
      CodeSystemEntry byIri = data.bySourceIri().get(sourceIri);
      if (byIri != null) {
        return byIri;
      }
      CodeSystemEntry bySys = data.bySystemUri().get(sourceIri);
      if (bySys != null) {
        return bySys;
      }
    }
    // 3. Tier 2 catalog lookup by (sourceSystem, acronym) -> ontology.iri
    if (catalog != null && acronym != null) {
      Optional<String> iri = catalog.ontologyIri(sourceSystem, acronym);
      if (iri.isPresent() && !iri.get().isBlank()) {
        // If catalog IRI maps to a Tier 1 canonical system (e.g. bioportal:DCM or an OBO ontology),
        // prefer the canonical URI while preserving this source's (sourceSystem, acronym).
        CodeSystemEntry curated = data.bySystemUri().get(iri.get());
        if (curated != null && curated.sourceKey().equals(SourceKey.of(sourceSystem, acronym))) {
          return curated;
        }
        String name = catalog.ontologyName(sourceSystem, acronym);
        return CodeSystemEntry.fromCatalog(iri.get(), sourceSystem, acronym, name);
      }
    }
    // 4. Generic OBO rule on sourceIri
    if (sourceIri != null) {
      return genericOboEntry(sourceIri);
    }
    return null;
  }

  private static @Nullable CodeSystemEntry genericOboEntry(String uri) {
    Matcher m = OBO_SYSTEM_PURL.matcher(uri);
    if (!m.matches()) {
      return null;
    }
    String lower = m.group(1).toLowerCase(Locale.ROOT);
    String upper = lower.toUpperCase(Locale.ROOT);
    String canonical = "http://purl.obolibrary.org/obo/" + lower + ".owl";
    return new CodeSystemEntry(
        canonical,
        List.of("http://purl.obolibrary.org/obo/" + lower),
        upper,
        "OBO Foundry",
        SourceKey.DEFAULT_SYSTEM,
        upper,
        canonical,
        "http://purl.obolibrary.org/obo/" + upper + "_",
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
