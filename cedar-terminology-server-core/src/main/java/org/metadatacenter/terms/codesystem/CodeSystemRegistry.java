package org.metadatacenter.terms.codesystem;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.domainObjects.VersionTriple;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.UnversionedSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authoritative, versioned CodeSystem registry mapping canonical code system URIs to CEDAR
 * {@code (sourceSystem, sourceAcronym, sourceIri, VersionTriple, termIri)} identities.
 *
 * <p>Uses a two-tier lookup:
 * <ol>
 *   <li><b>Tier 1 (Curated versioned table):</b> {@code registry.json} covering major biomedical
 *       authorities (SNOMED CT, LOINC, NCIt + OID alias, ICD-10/CM/PCS, RxNorm, UCUM, DICOM, MeSH,
 *       ATC, CPT, NUCC, CVX, NDC, ISO/BCP standards, and OBO Foundry ontologies) plus a generic
 *       OBO PURL fallback rule.</li>
 *   <li><b>Tier 2 (Catalog-backed lookup):</b> {@link CatalogStore#listSourcesByIri(String)} so
 *       every ingested catalog ontology resolves automatically without hand-maintained rows.</li>
 * </ol>
 *
 * <p>When a local snapshot is held, code resolution prefers captured declared notation rows before
 * falling back to deterministic IRI rules. Explicit unheld release pins never downgrade to
 * {@code latest} and never fabricate content hashes.
 */
public final class CodeSystemRegistry {

  private static final Logger LOG = LoggerFactory.getLogger(CodeSystemRegistry.class);
  private static final String RESOURCE_PATH = "/org/metadatacenter/terms/codesystem/registry.json";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern OBO_SYSTEM_PURL = Pattern.compile(
      "^https?://purl\\.obolibrary\\.org/obo/([a-z][a-z0-9_-]*?)(?:\\.owl)?$", Pattern.CASE_INSENSITIVE);
  private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*$");
  private static final Pattern URN = Pattern.compile("^urn:[A-Za-z0-9][A-Za-z0-9-]{0,31}:\\S+$", Pattern.CASE_INSENSITIVE);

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
      @Nullable String preferredSystem,
      List<CodeSystemEntry> entries,
      Map<String, CodeSystemEntry> bySystemUri,
      Map<SourceKey, CodeSystemEntry> bySourceKey,
      Map<String, CodeSystemEntry> bySourceIri) {}

  public sealed interface SystemUriParseResult permits ParsedSystemUri, InvalidSystemUri {}

  public record ParsedSystemUri(String system, @Nullable String version, boolean inlineVersion)
      implements SystemUriParseResult {}

  public record InvalidSystemUri(String reason, String detail) implements SystemUriParseResult {}

  /**
   * Parses a canonical code system URI (which may carry an inline {@code |version} suffix) combined
   * with an optional explicit {@code version} field.
   */
  public static SystemUriParseResult parseSystemUri(@Nullable String rawSystem, @Nullable String explicitVersion) {
    if (rawSystem == null || rawSystem.isBlank()) {
      return new InvalidSystemUri("missingSystemUri", "CodeSystem URI is required.");
    }
    if (explicitVersion != null && (explicitVersion.isBlank() || !explicitVersion.equals(explicitVersion.strip()))) {
      return new InvalidSystemUri("invalidVersion", "An explicit version cannot be blank or padded.");
    }
    String trimmed = rawSystem.trim();
    String baseSystem = trimmed;
    String inlineVer = null;
    int pipe = trimmed.indexOf('|');
    if (pipe >= 0) {
      baseSystem = trimmed.substring(0, pipe).trim();
      String suffix = rawSystem.substring(rawSystem.indexOf('|') + 1);
      if (suffix.isBlank() || !suffix.equals(suffix.strip())) {
        return new InvalidSystemUri("invalidVersion", "An inline version cannot be blank or padded.");
      }
      inlineVer = suffix;
    }
    if (baseSystem.isEmpty()) {
      return new InvalidSystemUri("missingSystemUri", "CodeSystem URI before '|' must not be blank.");
    }
    InvalidSystemUri uriFailure = validateAbsoluteUri(baseSystem);
    if (uriFailure != null) {
      return uriFailure;
    }
    if (inlineVer != null && explicitVersion != null && !inlineVer.equals(explicitVersion)) {
      return new InvalidSystemUri("conflictingVersion",
          "Inline canonical version '" + inlineVer + "' conflicts with explicit version '" + explicitVersion + "'.");
    }
    String effectiveVersion = inlineVer != null ? inlineVer : explicitVersion;
    return new ParsedSystemUri(baseSystem, effectiveVersion, inlineVer != null);
  }

  private static @Nullable InvalidSystemUri validateAbsoluteUri(String candidate) {
    if (candidate.startsWith("#")) {
      return new InvalidSystemUri("relativeSystemUri", "Relative fragment URI is not a valid CodeSystem URI: " + candidate);
    }
    for (int i = 0; i < candidate.length(); i++) {
      char c = candidate.charAt(i);
      if (Character.isWhitespace(c) || c < 0x20 || c == 0x7f) {
        return new InvalidSystemUri("invalidSystemUri", "CodeSystem URI contains whitespace or control characters: " + candidate);
      }
    }
    URI uri;
    try {
      uri = new URI(candidate);
    } catch (URISyntaxException e) {
      return new InvalidSystemUri("invalidSystemUri", "Invalid CodeSystem URI syntax: " + candidate);
    }
    String scheme = uri.getScheme();
    if (scheme == null || !SCHEME.matcher(scheme).matches()) {
      return new InvalidSystemUri("relativeSystemUri", "CodeSystem URI must be an absolute URI with a scheme: " + candidate);
    }
    String lowerScheme = scheme.toLowerCase(Locale.ROOT);
    if ("http".equals(lowerScheme) || "https".equals(lowerScheme)) {
      if (uri.getHost() == null || uri.getHost().isBlank()) {
        return new InvalidSystemUri("invalidSystemUri", "HTTP(S) CodeSystem URI must include a host: " + candidate);
      }
      if (uri.getFragment() != null) {
        return new InvalidSystemUri("invalidSystemUri", "CodeSystem URI must not contain a '#' fragment: " + candidate);
      }
    } else if ("urn".equals(lowerScheme)) {
      if (!URN.matcher(candidate).matches()) {
        return new InvalidSystemUri("invalidSystemUri", "URN CodeSystem URI must follow urn:<nid>:<nss>: " + candidate);
      }
    } else if (uri.getRawSchemeSpecificPart() == null || uri.getRawSchemeSpecificPart().isBlank()) {
      return new InvalidSystemUri("invalidSystemUri", "CodeSystem URI has an empty scheme-specific part: " + candidate);
    }
    return null;
  }

  /**
   * Optional live remote verifier for unpinned unheld BioPortal sources (such as SNOMED CT),
   * invoked only when explicitly requested.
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

  /** Result of resolving a canonical code system URI (and optional version and code) against the registry and catalog. */
  public record SystemCodeResolution(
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
      @Nullable List<String> candidates,
      @Nullable String matchedBy,
      @Nullable CodeMapping codeMapping) {

    public SystemCodeResolution(String status, @Nullable String canonicalSystem, @Nullable String requestedVersion,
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

  /**
   * An offline reader with the caller's own curated identities and aliases. A held curated source has
   * precedence. Otherwise prefer the supplied authority among held candidates, if present. Multiple
   * candidates within the selected authority still yield an ambiguity.
   */
  public static CodeSystemRegistry withCatalog(CatalogStore catalog, String version, List<CodeSystemEntry> entries,
                                               @Nullable String preferredSystem) {
    return new CodeSystemRegistry(index(version, entries, preferredSystem), null, catalog, null);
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
   * Canonical system + code resolution
   * ------------------------------------------------------------------------------------------- */

  public SystemCodeResolution resolveSystemCode(@Nullable String system, @Nullable String version, @Nullable String code)
      throws SQLException {
    return resolveSystemCode(system, version, code, null, false);
  }

  public SystemCodeResolution resolveSystemCode(@Nullable String system, @Nullable String version, @Nullable String code,
                                                CodeMapping.@Nullable Requested mapping) throws SQLException {
    return resolveSystemCode(system, version, code, mapping, false);
  }

  public SystemCodeResolution resolveSystemCode(@Nullable String system, @Nullable String version, @Nullable String code,
                                                CodeMapping.@Nullable Requested mapping, boolean verifyUnheldLive)
      throws SQLException {
    String wantedCode = blankToNull(code);
    SystemUriParseResult parsed = parseSystemUri(system, version);
    if (parsed instanceof InvalidSystemUri inv) {
      return invalidResolution(system, version, wantedCode, inv.reason(), inv.detail());
    }
    ParsedSystemUri canonical = (ParsedSystemUri) parsed;
    String systemUri = canonical.system();
    String requestedVersion = canonical.version();
    CodeMapping full = mapping == null ? null : mapping.full();
    if (requestedVersion == null && full != null) {
      requestedVersion = full.release();
    }

    List<CodeSystemEntry> candidates = lookupBySystemUri(systemUri);
    if (candidates.isEmpty()) {
      return new SystemCodeResolution(
          "unmapped", systemUri, requestedVersion, wantedCode,
          null, null, null, null, false,
          null, null, null, null,
          null, null, null, null,
          "unknownCodeSystem", "No authoritative mapping or catalog source found for " + systemUri + ".");
    }

    // Evaluate every candidate whose resolved release's frozen identity matches systemUri.
    // Prefer the curated authority. Multiple matches within one authority are ambiguous.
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
      String authority = resolvedMatches.stream()
          .filter(m -> CodeSystemEntry.TIER_CURATED.equals(m.entry().tier()))
          .map(m -> m.entry().sourceSystem()).findFirst().orElse(data.preferredSystem());
      List<CandidateMatch> selectedPool = resolvedMatches;
      if (authority != null) {
        var preferred = resolvedMatches.stream().filter(m -> authority.equals(m.entry().sourceSystem())).toList();
        if (!preferred.isEmpty()) selectedPool = preferred;
      }
      if (selectedPool.size() > 1) {
        String competing = selectedPool.stream().map(m -> m.entry().sourceKey().format()).sorted()
            .collect(java.util.stream.Collectors.joining(", "));
        return new SystemCodeResolution(
            "ambiguous", systemUri, requestedVersion, wantedCode,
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
      boolean sourceHeld = !unheld.heldVersions().isEmpty();
      if (mapping != null || (wantedCode != null && !chosen.acceptsCode(wantedCode))) {
        return new SystemCodeResolution(mapping != null ? "unavailable" : "unmapped", chosen.canonicalSystem(),
            requestedVersion, wantedCode, chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(),
            chosen.tier(), sourceHeld, null, null, null, unheld.heldVersions(), null, null, null, false,
            mapping != null ? "codeMappingUnavailable" : "codeSourceMismatch",
            "The requested code or mapping cannot be verified under this code system.");
      }
      String termIri = wantedCode == null || requestedVersion != null ? null : chosen.codeToIri(wantedCode);
      String status = requestedVersion != null ? "unheld" : "resolvedUnheld";
      if (verifyUnheldLive && liveVerifier != null && requestedVersion == null && wantedCode != null && termIri != null
          && SourceKey.DEFAULT_SYSTEM.equals(chosen.sourceSystem())) {
        LiveTermVerifier.Verification v = liveVerifier.verify(chosen.sourceAcronym(), termIri);
        if (v.found()) {
          return new SystemCodeResolution(
              "resolvedUnheld", chosen.canonicalSystem(), null, wantedCode,
              chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(), chosen.tier(),
              sourceHeld, null, null, null, unheld.heldVersions(),
              termIri, v.prefLabel(), wantedCode, Boolean.TRUE,
              "verifiedLiveBioPortal",
              "Verified live against BioPortal (" + chosen.sourceAcronym() + "); no local snapshot held.",
              null, "liveBioPortal", null);
        }
        if (v.error() == null) {
          return new SystemCodeResolution(
              "unmapped", chosen.canonicalSystem(), null, wantedCode,
              chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(), chosen.tier(),
              sourceHeld, null, null, null, unheld.heldVersions(),
              termIri, null, null, Boolean.FALSE,
              "codeNotFoundInLiveSource",
              "Code '" + wantedCode + "' was not found live in BioPortal " + chosen.sourceAcronym() + ".");
        }
        return new SystemCodeResolution(
            "resolvedUnheld", chosen.canonicalSystem(), null, wantedCode,
            chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(), chosen.tier(),
            sourceHeld, null, null, null, unheld.heldVersions(),
            termIri, null, null, Boolean.FALSE,
            "liveVerificationUnavailable", v.error());
      }
      return new SystemCodeResolution(
          status, chosen.canonicalSystem(), requestedVersion, wantedCode,
          chosen.sourceSystem(), chosen.sourceAcronym(), chosen.sourceIri(), chosen.tier(),
          sourceHeld, null, null, null, unheld.heldVersions(),
          termIri, null, null, wantedCode == null ? null : Boolean.FALSE,
          unheld.reason(), unheld.detail());
    }

    VersionTriple resolvedVersion;
    Boolean ambiguous;
    String matchKind;
    String observedNotationDigest = null;
    if (resolved instanceof CodeSystemVersionResolver.Resolved r) {
      resolvedVersion = r.version();
      ambiguous = r.ambiguous() ? Boolean.TRUE : Boolean.FALSE;
      matchKind = r.matchKind();
      observedNotationDigest = r.notationMapDigest();
    } else {
      resolvedVersion = ((CodeSystemVersionResolver.Latest) resolved).version();
      ambiguous = Boolean.FALSE;
      matchKind = "latest";
    }

    if (full != null && !full.release().equals(resolvedVersion.id())) {
      return invalidResolution(systemUri, requestedVersion, wantedCode, "invalidCodeMapping",
          "The code mapping belongs to a different release from the resolved version.");
    }

    String frozenIri = frozenIdentityIri(chosen.sourceKey(), resolvedVersion.id());
    CodeSystemEntry effectiveEntry = chosen;
    if (frozenIri != null && CodeSystemEntry.TIER_CATALOG.equals(chosen.tier())
        && !frozenIri.equals(chosen.canonicalSystem())) {
      effectiveEntry = CodeSystemEntry.fromCatalog(frozenIri, chosen.sourceSystem(), chosen.sourceAcronym(),
          chosen.name());
    }
    String effectiveSourceIri = frozenIri != null ? frozenIri : effectiveEntry.sourceIri();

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
    if (wantedCode != null) {
      TermMatch match = resolveCodeInSnapshot(effectiveEntry, resolvedVersion.id(), wantedCode, observedNotationDigest, mapping);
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
        detail = "Code '" + wantedCode + "' was not found in release " + resolvedVersion.id() + " of "
            + effectiveEntry.sourceKey().format() + ".";
      }
    } else if (mapping != null) {
      try (OpenedSnapshot opened = openSnapshot(effectiveEntry.sourceKey(), resolvedVersion.id())) {
        if (opened == null) {
          status = "unavailable";
          reason = "snapshotUnavailable";
          detail = "Release " + resolvedVersion.id() + " of " + effectiveEntry.sourceKey().format() + " could not be opened.";
        } else {
          CodeResolver.Match probe = CodeResolver.resolve(opened.store(), resolvedVersion.id(), effectiveEntry, "",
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

    return new SystemCodeResolution(
        status, effectiveEntry.canonicalSystem(), requestedVersion, wantedCode,
        effectiveEntry.sourceSystem(), effectiveEntry.sourceAcronym(), effectiveSourceIri, effectiveEntry.tier(),
        true, resolvedVersion, ambiguous, matchKind, null,
        termIri, termLabel, notation, termVerified, reason, detail, termCandidates, matchedBy, codeMapping);
  }

  private record TermMatch(CodeResolver.Outcome outcome, @Nullable String termIri, @Nullable String termLabel,
                           @Nullable String notation, boolean verified, List<String> candidates,
                           @Nullable String matchedBy, @Nullable CodeMapping mapping, String message) {}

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
   * Lookup helpers
   * ------------------------------------------------------------------------------------------- */

  /**
   * The CodeSystem a CEDAR source belongs to: the curated row for {@code (sourceSystem, acronym)} or for its
   * vocabulary IRI, else a catalog-backed entry for an ingested source with a known IRI, else the generic OBO
   * Foundry rule. Empty when none applies. Nothing is opened, so this is cheap enough to ask once per source.
   */
  public Optional<CodeSystemEntry> entryFor(@Nullable String sourceSystem, @Nullable String acronym,
                                            @Nullable String sourceIri) throws SQLException {
    return Optional.ofNullable(lookupSource(sourceSystem, acronym, sourceIri, null).entry());
  }

  /** Resolve a source identity, retaining ambiguous candidates and honoring a release's frozen identity. */
  public CedarLookup lookupSource(@Nullable String sourceSystem, @Nullable String acronym, @Nullable String sourceIri,
                                  @Nullable String versionId) throws SQLException {
    return lookupByCedarChecked(SourceKey.normalizeSystem(sourceSystem), blankToNull(sourceSystem) != null,
        blankToNull(acronym), blankToNull(sourceIri), versionId);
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
      catalogMatches.sort(Comparator.comparing(CatalogStore.OntologyInfo::key));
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

  public record CedarLookup(@Nullable CodeSystemEntry entry, @Nullable List<String> ambiguousSources) {
    static CedarLookup single(@Nullable CodeSystemEntry entry) { return new CedarLookup(entry, null); }
    static CedarLookup ambiguous(List<String> sources) { return new CedarLookup(null, sources); }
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

  private static SystemCodeResolution invalidResolution(
      @Nullable String system, @Nullable String version, @Nullable String code, String reason, String detail) {
    return new SystemCodeResolution(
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
      List<CodeSystemEntry> entries = file.entries().stream().map(raw -> new CodeSystemEntry(
          raw.canonicalSystem(), raw.aliases() == null ? List.of() : raw.aliases(), raw.name(), raw.authority(),
          raw.sourceSystem(), raw.sourceAcronym(), raw.sourceIri(), raw.iriPrefix(), raw.codeStyle(), raw.versionStyle(),
          CodeSystemEntry.TIER_CURATED)).toList();
      return index(file.registryVersion(), entries, null);
    } catch (IOException e) {
      throw new IllegalStateException("Failed to load CodeSystem registry from " + RESOURCE_PATH, e);
    }
  }

  private static RegistryData index(String version, List<CodeSystemEntry> entries, @Nullable String preferredSystem) {
    Map<String, CodeSystemEntry> bySystemUri = new LinkedHashMap<>();
    Map<SourceKey, CodeSystemEntry> bySourceKey = new LinkedHashMap<>();
    Map<String, CodeSystemEntry> bySourceIri = new LinkedHashMap<>();
    for (CodeSystemEntry entry : entries) {
      bySystemUri.put(entry.canonicalSystem(), entry);
      for (String alias : entry.aliases()) bySystemUri.putIfAbsent(alias, entry);
      bySourceKey.putIfAbsent(entry.sourceKey(), entry);
      if (entry.sourceIri() != null && !entry.sourceIri().isBlank()) {
        bySourceIri.putIfAbsent(entry.sourceIri(), entry);
      }
    }
    return new RegistryData(version, preferredSystem, List.copyOf(entries), Collections.unmodifiableMap(bySystemUri),
        Collections.unmodifiableMap(bySourceKey), Collections.unmodifiableMap(bySourceIri));
  }
}
