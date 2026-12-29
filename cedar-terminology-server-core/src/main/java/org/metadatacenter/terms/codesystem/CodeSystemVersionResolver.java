package org.metadatacenter.terms.codesystem;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.domainObjects.VersionTriple;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.SourceKey;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authority-aware version normalization and release-pin resolution against a local
 * {@link CatalogStore}.
 *
 * <p>Never downgrades an explicit unheld version pin to {@code latest} and never fabricates a
 * content-hash {@link VersionTriple#id()}.
 */
public final class CodeSystemVersionResolver {

  public static final String SNOMED_INTERNATIONAL_EDITION = "900000000000207008";
  public static final String SNOMED_US_EDITION = "731000124108";

  private static final Pattern ISO_DATE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})");
  private static final Pattern COMPACT_DATE = Pattern.compile("^(\\d{4})(\\d{2})(\\d{2})$");
  private static final Pattern LOINC_DOT = Pattern.compile("^(\\d+)\\.(\\d{2})$");
  private static final Pattern LOINC_COMPACT = Pattern.compile("^(\\d)(\\d{2})$");
  private static final Pattern SNOMED_URI = Pattern.compile(
      "^https?://snomed\\.info/sct/(\\d+)(?:/version/(\\d{8}))?$", Pattern.CASE_INSENSITIVE);
  /** A whole run of digits longer than a compact date. */
  private static final Pattern SNOMED_EDITION_ID = Pattern.compile("\\d{9,}");
  /** {@code yyyyMMddHHmm} with optional seconds, which is a date rather than an edition identifier. */
  private static final Pattern COMPACT_TIMESTAMP = Pattern.compile(
      "(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])(?:[01]\\d|2[0-3])[0-5]\\d(?:[0-5]\\d)?");

  private CodeSystemVersionResolver() {}

  public sealed interface VersionResolution permits Resolved, Latest, Unheld {}

  /** Explicit version pin resolved to a locally held snapshot (and optional observed notation-map digest). */
  public record Resolved(VersionTriple version, boolean ambiguous, String matchKind,
                         @Nullable String notationMapDigest) implements VersionResolution {
    public Resolved(VersionTriple version, boolean ambiguous, String matchKind) {
      this(version, ambiguous, matchKind, null);
    }
  }

  /** Unpinned request resolved to the current ({@code latest}) local snapshot. */
  public record Latest(VersionTriple version) implements VersionResolution {}

  /**
   * Requested source or explicit release pin is not held locally. Carries every currently held
   * release of that source so callers can render an actionable diagnostic.
   */
  public record Unheld(
      String canonicalSystem,
      @Nullable String requestedVersion,
      List<VersionTriple> heldVersions,
      String reason,
      String detail) implements VersionResolution {}

  /**
   * Resolves {@code requestedVersion} (or latest when {@code null}) against {@code catalog} for
   * {@code key}.
   */
  public static VersionResolution resolve(
      @Nullable CatalogStore catalog,
      SourceKey key,
      String canonicalSystem,
      String versionStyle,
      @Nullable String requestedVersion) throws SQLException {
    return resolve(catalog, key, canonicalSystem, versionStyle, requestedVersion, null);
  }

  /**
   * Resolves {@code requestedVersion} (or latest when {@code null}) against {@code catalog} for
   * {@code key}. When {@code preferredReleaseId} is supplied (for example from a saved
   * {@link CodeMapping}) and matches one of multiple snapshots carrying the same declared version,
   * that snapshot is selected unambiguously; if {@code preferredReleaseId} does not match
   * {@code requestedVersion}, normal resolution proceeds unchanged so callers can reject conflicts.
   */
  public static VersionResolution resolve(
      @Nullable CatalogStore catalog,
      SourceKey key,
      String canonicalSystem,
      String versionStyle,
      @Nullable String requestedVersion,
      @Nullable String preferredReleaseId) throws SQLException {
    String req = requestedVersion;
    if (req != null && (req.isBlank() || !req.equals(req.strip()))) {
      return new Unheld(canonicalSystem, req, List.of(), "invalidVersion",
          "An explicit version cannot be blank or padded.");
    }
    if (catalog == null) {
      return new Unheld(canonicalSystem, req, List.of(), "sourceNotHeld",
          "No local terminology catalog is configured.");
    }

    List<CatalogStore.SnapshotInfo> current = catalog.listCurrentSnapshots(key.sourceSystem(), key.acronym());
    List<VersionTriple> held = current.stream().map(CodeSystemVersionResolver::toTriple).toList();

    if (req == null) {
      Optional<CatalogStore.SnapshotInfo> latest = catalog.resolveLatest(key.sourceSystem(), key.acronym());
      if (latest.isEmpty()) {
        return new Unheld(canonicalSystem, null, held, "sourceNotHeld",
            "No local snapshot is held for " + canonicalSystem + " (" + key.format() + ").");
      }
      return new Latest(toTriple(latest.get()));
    }

    if (held.isEmpty()) {
      // Check if an exact historical/superseded content hash was requested even with no current tag
      Optional<CatalogStore.SnapshotInfo> exactHash = catalog.resolveVersion(key.sourceSystem(), key.acronym(), req);
      if (exactHash.isPresent()) {
        return new Resolved(toTriple(exactHash.get()), false, "contentHash");
      }
      return new Unheld(canonicalSystem, req, List.of(), "sourceNotHeld",
          "No local snapshots are held for " + canonicalSystem + " (" + key.format() + ").");
    }

    // 1. Exact content-hash version_id match (supports superseded snapshots too)
    Optional<CatalogStore.SnapshotInfo> byHash = catalog.resolveVersion(key.sourceSystem(), key.acronym(), req);
    if (byHash.isPresent()) {
      return new Resolved(toTriple(byHash.get()), false, "contentHash");
    }
    // A version in the form of a content identity is a pin. A missing pin is not held, however a declared version or
    // a date might otherwise read it.
    if (ReleaseSelector.isContentHash(req)) {
      return new Unheld(canonicalSystem, req, held, "versionNotHeld",
          "Release " + req + " of " + canonicalSystem + " is not held locally.");
    }

    // 2. Authority-specific and unified matching over all observed declared versions (snapshots + event aliases)
    List<CatalogStore.SnapshotInfo> newestFirst = new ArrayList<>(current);
    java.util.Collections.reverse(newestFirst);
    List<CatalogStore.DeclaredObservation> observations =
        catalog.listDeclaredObservations(key.sourceSystem(), key.acronym());

    if (CodeSystemEntry.VERSION_STYLE_SNOMED.equals(versionStyle)) {
      return resolveSnomed(canonicalSystem, req, observations, newestFirst, held, preferredReleaseId);
    }
    if (CodeSystemEntry.VERSION_STYLE_LOINC.equals(versionStyle)) {
      return resolveLoinc(canonicalSystem, req, observations, held, preferredReleaseId);
    }
    if (CodeSystemEntry.VERSION_STYLE_OBO_DATE.equals(versionStyle)) {
      return resolveOboDate(canonicalSystem, req, observations, newestFirst, held, preferredReleaseId);
    }

    // 3. Exact / FHIR version matching (unified over snapshots and release-event aliases)
    List<CatalogStore.DeclaredObservation> exactDeclared = observations.stream()
        .filter(o -> o.declaredVersion().trim().equalsIgnoreCase(req))
        .toList();
    if (!exactDeclared.isEmpty()) {
      return resolvedObservation(exactDeclared, "declaredVersion", preferredReleaseId);
    }

    // 4. Pure ISO date (YYYY-MM-DD) match on releasedAt
    if (req.matches("^\\d{4}-\\d{2}-\\d{2}$")) {
      List<CatalogStore.SnapshotInfo> byDate = newestFirst.stream()
          .filter(s -> s.releasedAt() != null && s.releasedAt().startsWith(req))
          .toList();
      if (!byDate.isEmpty()) {
        return resolvedSnapshot(byDate, "releaseDate", preferredReleaseId);
      }
    }

    return new Unheld(canonicalSystem, req, held, "versionNotHeld",
        "Requested version '" + req + "' of " + canonicalSystem + " is not held locally.");
  }

  private static Resolved resolvedSnapshot(
      List<CatalogStore.SnapshotInfo> matches, String matchKind, @Nullable String preferredReleaseId) {
    if (preferredReleaseId != null) {
      for (CatalogStore.SnapshotInfo snap : matches) {
        if (preferredReleaseId.equals(snap.versionId())) {
          return new Resolved(toTriple(snap), false, matchKind);
        }
      }
    }
    return new Resolved(toTriple(matches.get(0)), matches.size() > 1, matchKind);
  }

  private static Resolved resolvedObservation(
      List<CatalogStore.DeclaredObservation> matches, String matchKind, @Nullable String preferredReleaseId) {
    if (preferredReleaseId != null) {
      List<CatalogStore.DeclaredObservation> matchingRelease = matches.stream()
          .filter(obs -> preferredReleaseId.equals(obs.snapshot().versionId()))
          .toList();
      if (!matchingRelease.isEmpty()) {
        CatalogStore.DeclaredObservation chosen = matchingRelease.get(0);
        VersionTriple triple = new VersionTriple(chosen.snapshot().versionId(),
            chosen.snapshot().effectiveDate(), chosen.declaredVersion());
        return new Resolved(triple, false, matchKind, chosen.notationMapDigest());
      }
    }
    CatalogStore.DeclaredObservation chosen = matches.get(0);
    java.util.LinkedHashSet<String> distinctTargets = new java.util.LinkedHashSet<>();
    for (CatalogStore.DeclaredObservation obs : matches) {
      String mapKey = obs.notationMapDigest() == null ? "" : obs.notationMapDigest();
      distinctTargets.add(obs.snapshot().versionId() + "\u0000" + mapKey);
    }
    VersionTriple triple = new VersionTriple(chosen.snapshot().versionId(),
        chosen.snapshot().effectiveDate(), chosen.declaredVersion());
    return new Resolved(triple, distinctTargets.size() > 1, matchKind, chosen.notationMapDigest());
  }

  private static VersionResolution resolveLoinc(
      String canonicalSystem, String req, List<CatalogStore.DeclaredObservation> observations,
      List<VersionTriple> held, @Nullable String preferredReleaseId) {
    String normReq = normalizeLoincVersion(req);
    List<CatalogStore.DeclaredObservation> matches = observations.stream()
        .filter(o -> normalizeLoincVersion(o.declaredVersion()).equalsIgnoreCase(normReq))
        .toList();
    if (!matches.isEmpty()) {
      String matchKind = matches.get(0).declaredVersion().trim().equalsIgnoreCase(req)
          ? "declaredVersion" : "normalizedLoincVersion";
      return resolvedObservation(matches, matchKind, preferredReleaseId);
    }
    return new Unheld(canonicalSystem, req, held, "versionNotHeld",
        "Requested LOINC version '" + req + "' is not held locally.");
  }

  private static VersionResolution resolveOboDate(
      String canonicalSystem, String req, List<CatalogStore.DeclaredObservation> observations,
      List<CatalogStore.SnapshotInfo> newestFirst, List<VersionTriple> held, @Nullable String preferredReleaseId) {
    // Exact declared match first (including event aliases)
    List<CatalogStore.DeclaredObservation> exact = observations.stream()
        .filter(o -> o.declaredVersion().trim().equalsIgnoreCase(req))
        .toList();
    if (!exact.isEmpty()) {
      return resolvedObservation(exact, "declaredVersion", preferredReleaseId);
    }
    String reqDate = extractIsoDate(req);
    if (reqDate != null) {
      List<CatalogStore.DeclaredObservation> byObsDate = observations.stream()
          .filter(o -> {
            String declDate = extractIsoDate(o.declaredVersion());
            if (reqDate.equals(declDate)) {
              return true;
            }
            return o.releasedAt() != null && o.releasedAt().startsWith(reqDate);
          })
          .toList();
      if (!byObsDate.isEmpty()) {
        return resolvedObservation(byObsDate, "normalizedOboDate", preferredReleaseId);
      }
      List<CatalogStore.SnapshotInfo> byDate = newestFirst.stream()
          .filter(s -> s.releasedAt() != null && s.releasedAt().startsWith(reqDate))
          .toList();
      if (!byDate.isEmpty()) {
        return resolvedSnapshot(byDate, "normalizedOboDate", preferredReleaseId);
      }
    }
    return new Unheld(canonicalSystem, req, held, "versionNotHeld",
        "Requested OBO release '" + req + "' of " + canonicalSystem + " is not held locally.");
  }

  private static VersionResolution resolveSnomed(
      String canonicalSystem, String req, List<CatalogStore.DeclaredObservation> observations,
      List<CatalogStore.SnapshotInfo> newestFirst, List<VersionTriple> held, @Nullable String preferredReleaseId) {
    Matcher m = SNOMED_URI.matcher(req);
    if (m.matches()) {
      String editionId = m.group(1);
      String compactDate = m.group(2);
      String isoDate = compactDate == null ? null : compactToIsoDate(compactDate);
      Map<String, Set<String>> named = snomedEditionsBySnapshot(observations);

      List<CatalogStore.DeclaredObservation> editionMatches = observations.stream()
          .filter(o -> declaredMatchesSnomedEdition(o.declaredVersion(), editionId,
              named.getOrDefault(o.snapshot().versionId(), Set.of())))
          .toList();
      if (editionMatches.isEmpty()) {
        List<CatalogStore.SnapshotInfo> snapEditions = newestFirst.stream()
            .filter(s -> declaredMatchesSnomedEdition(s.declaredVersion(), editionId,
                named.getOrDefault(s.versionId(), Set.of())))
            .toList();
        if (snapEditions.isEmpty()) {
          return new Unheld(canonicalSystem, req, held, "editionNotHeld",
              "Requested SNOMED CT edition " + editionId + " is not held locally; refusing to substitute another edition.");
        }
        if (compactDate == null) {
          return resolvedSnapshot(snapEditions, "snomedEdition", preferredReleaseId);
        }
        List<CatalogStore.SnapshotInfo> dateMatches = snapEditions.stream()
            .filter(s -> snapshotMatchesDate(s, compactDate, isoDate))
            .toList();
        if (!dateMatches.isEmpty()) {
          return resolvedSnapshot(dateMatches, "snomedEditionVersion", preferredReleaseId);
        }
        return new Unheld(canonicalSystem, req, held, "versionNotHeld",
            "Requested SNOMED CT edition " + editionId + " version " + compactDate + " is not held locally.");
      }
      if (compactDate == null) {
        return resolvedObservation(editionMatches, "snomedEdition", preferredReleaseId);
      }
      List<CatalogStore.DeclaredObservation> dateMatches = editionMatches.stream()
          .filter(o -> observationMatchesDate(o, compactDate, isoDate))
          .toList();
      if (!dateMatches.isEmpty()) {
        return resolvedObservation(dateMatches, "snomedEditionVersion", preferredReleaseId);
      }
      return new Unheld(canonicalSystem, req, held, "versionNotHeld",
          "Requested SNOMED CT edition " + editionId + " version " + compactDate + " is not held locally.");
    }

    // Bare SNOMED version string (e.g. "20250901", "2025-09-01", "2025AB")
    List<CatalogStore.DeclaredObservation> exact = observations.stream()
        .filter(o -> o.declaredVersion().trim().equalsIgnoreCase(req))
        .toList();
    if (!exact.isEmpty()) {
      return resolvedObservation(exact, "declaredVersion", preferredReleaseId);
    }
    Matcher compact = COMPACT_DATE.matcher(req);
    if (compact.matches()) {
      String iso = compactToIsoDate(req);
      List<CatalogStore.DeclaredObservation> byObsDate = observations.stream()
          .filter(o -> observationMatchesDate(o, req, iso))
          .toList();
      if (!byObsDate.isEmpty()) {
        return resolvedObservation(byObsDate, "snomedDate", preferredReleaseId);
      }
      List<CatalogStore.SnapshotInfo> byDate = newestFirst.stream()
          .filter(s -> snapshotMatchesDate(s, req, iso))
          .toList();
      if (!byDate.isEmpty()) {
        return resolvedSnapshot(byDate, "snomedDate", preferredReleaseId);
      }
    }
    return new Unheld(canonicalSystem, req, held, "versionNotHeld",
        "Requested SNOMED CT version '" + req + "' is not held locally.");
  }

  /**
   * Whether a declared version may satisfy a request for {@code editionId}. A version that names an edition satisfies
   * only that edition, and one that names several satisfies none. A version that names no edition is read as
   * International, unless another declared version of the same snapshot names a different edition.
   */
  private static boolean declaredMatchesSnomedEdition(
      @Nullable String declared, String editionId, Set<String> snapshotEditions) {
    Set<String> named = namedSnomedEditions(declared);
    if (!named.isEmpty()) {
      return named.equals(Set.of(editionId));
    }
    return SNOMED_INTERNATIONAL_EDITION.equals(editionId)
        && Set.of(SNOMED_INTERNATIONAL_EDITION).containsAll(snapshotEditions);
  }

  /**
   * The editions a declared version names: every edition identifier in it or, when it has none, the US Edition for a
   * US label. Empty when it names none.
   */
  private static Set<String> namedSnomedEditions(@Nullable String declared) {
    String decl = declared == null ? "" : declared.trim();
    Set<String> editions = new HashSet<>();
    Matcher digits = SNOMED_EDITION_ID.matcher(decl);
    while (digits.find()) {
      if (!COMPACT_TIMESTAMP.matcher(digits.group()).matches()) {
        editions.add(digits.group());
      }
    }
    if (editions.isEmpty()) {
      String upper = decl.toUpperCase(Locale.ROOT);
      if (upper.contains("US1000124") || upper.startsWith("US_") || upper.contains("US EDITION")) {
        editions.add(SNOMED_US_EDITION);
      }
    }
    return editions;
  }

  /** The editions named by any observed declared version of each snapshot, by content hash. */
  private static Map<String, Set<String>> snomedEditionsBySnapshot(
      List<CatalogStore.DeclaredObservation> observations) {
    Map<String, Set<String>> editions = new HashMap<>();
    for (CatalogStore.DeclaredObservation o : observations) {
      editions.computeIfAbsent(o.snapshot().versionId(), id -> new HashSet<>())
          .addAll(namedSnomedEditions(o.declaredVersion()));
    }
    return editions;
  }

  private static boolean observationMatchesDate(
      CatalogStore.DeclaredObservation o, String compactDate, @Nullable String isoDate) {
    String decl = o.declaredVersion().trim();
    if (decl.contains(compactDate) || (isoDate != null && decl.contains(isoDate))) {
      return true;
    }
    return isoDate != null && o.releasedAt() != null && o.releasedAt().startsWith(isoDate);
  }

  private static boolean snapshotMatchesDate(CatalogStore.SnapshotInfo s, String compactDate, @Nullable String isoDate) {
    String decl = s.declaredVersion() == null ? "" : s.declaredVersion().trim();
    if (decl.contains(compactDate) || (isoDate != null && decl.contains(isoDate))) {
      return true;
    }
    return isoDate != null && s.releasedAt() != null && s.releasedAt().startsWith(isoDate);
  }

  /** Normalizes LOINC release labels so {@code "281"} and {@code "2.81"} compare equal. */
  public static String normalizeLoincVersion(String raw) {
    String trimmed = raw.trim();
    Matcher dot = LOINC_DOT.matcher(trimmed);
    if (dot.matches()) {
      return dot.group(1) + "." + dot.group(2);
    }
    Matcher compact = LOINC_COMPACT.matcher(trimmed);
    if (compact.matches()) {
      return compact.group(1) + "." + compact.group(2);
    }
    return trimmed;
  }

  /** Extracts an ISO {@code YYYY-MM-DD} date from an OBO version string or IRI, if present. */
  public static @Nullable String extractIsoDate(String raw) {
    Matcher m = ISO_DATE.matcher(raw);
    return m.find() ? m.group(1) : null;
  }

  private static String compactToIsoDate(String yyyymmdd) {
    return yyyymmdd.substring(0, 4) + "-" + yyyymmdd.substring(4, 6) + "-" + yyyymmdd.substring(6, 8);
  }

  /**
   * Formats a locally stored {@code declaredVersion} into its canonical FHIR version string
   * according to {@code versionStyle} (e.g. LOINC {@code "281"} -> {@code "2.81"}, OBO
   * {@code "releases/2025-05-06"} -> {@code "2025-05-06"}).
   */
  public static @Nullable String toFhirVersion(String versionStyle, @Nullable String declaredVersion) {
    if (declaredVersion == null || declaredVersion.isBlank()) {
      return null;
    }
    String trimmed = declaredVersion.trim();
    if (CodeSystemEntry.VERSION_STYLE_LOINC.equals(versionStyle)) {
      return normalizeLoincVersion(trimmed);
    }
    if (CodeSystemEntry.VERSION_STYLE_OBO_DATE.equals(versionStyle)) {
      String date = extractIsoDate(trimmed);
      return date != null ? date : trimmed;
    }
    return trimmed;
  }

  public static VersionTriple toTriple(CatalogStore.SnapshotInfo s) {
    return new VersionTriple(s.versionId(), s.effectiveDate(), s.declaredVersion());
  }
}
