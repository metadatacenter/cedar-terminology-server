package org.metadatacenter.terms.codesystem;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SourceKey;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * One authoritative CodeSystem mapping between a canonical FHIR system URI and its CEDAR
 * {@code (sourceSystem, sourceAcronym, sourceIri)} identity plus deterministic code ↔ IRI rules.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CodeSystemEntry(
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
    String tier) {

  public static final String CODE_STYLE_SUFFIX = "suffix";
  public static final String CODE_STYLE_URL_ENCODED_SUFFIX = "urlEncodedSuffix";
  public static final String CODE_STYLE_OBO_CURIE = "oboCurie";
  public static final String CODE_STYLE_HASH_FRAGMENT = "hashFragment";

  public static final String VERSION_STYLE_EXACT = "exact";
  public static final String VERSION_STYLE_LOINC = "loinc";
  public static final String VERSION_STYLE_SNOMED = "snomed";
  public static final String VERSION_STYLE_OBO_DATE = "oboDate";
  public static final String VERSION_STYLE_FHIR = "fhir";

  public static final String TIER_CURATED = "curated";
  public static final String TIER_CATALOG = "catalog";
  public static final String TIER_OBO_GENERIC = "obo-generic";

  public CodeSystemEntry {
    aliases = aliases == null ? List.of() : List.copyOf(aliases);
    sourceSystem = SourceKey.normalizeSystem(sourceSystem);
    codeStyle = codeStyle == null || codeStyle.isBlank() ? CODE_STYLE_HASH_FRAGMENT : codeStyle;
    versionStyle = versionStyle == null || versionStyle.isBlank() ? VERSION_STYLE_EXACT : versionStyle;
    tier = tier == null || tier.isBlank() ? TIER_CURATED : tier;
  }

  public SourceKey sourceKey() {
    return SourceKey.of(sourceSystem, sourceAcronym);
  }

  /**
   * Computes the deterministic CEDAR concept IRI for a FHIR code under this CodeSystem.
   * Callers should prefer local snapshot declared notation lookup when a
   * snapshot is held, falling back to this rule when unheld or when notation capture is absent.
   */
  public String codeToIri(String code) {
    String trimmed = code.trim();
    return switch (codeStyle) {
      case CODE_STYLE_OBO_CURIE -> oboCodeToIri(trimmed);
      case CODE_STYLE_URL_ENCODED_SUFFIX, CODE_STYLE_HASH_FRAGMENT -> iriPrefix + encodeCode(trimmed);
      default -> iriPrefix + trimmed;
    };
  }

  /**
   * Extracts the FHIR code from a CEDAR concept IRI using this CodeSystem's deterministic rule,
   * or {@code null} if {@code termIri} does not match this CodeSystem's prefix/fragment pattern.
   */
  public @Nullable String iriToCode(@Nullable String termIri) {
    if (termIri == null || termIri.isBlank()) {
      return null;
    }
    String trimmed = termIri.trim();
    if (CODE_STYLE_OBO_CURIE.equals(codeStyle)) {
      if (trimmed.startsWith(iriPrefix)) {
        String local = trimmed.substring(iriPrefix.length());
        if (local.isEmpty()) return null;
        String oboPrefix = oboPrefixFromIriPrefix();
        return oboPrefix != null ? oboPrefix + ":" + local : local;
      }
      return null;
    }
    if (trimmed.startsWith(iriPrefix)) {
      String tail = trimmed.substring(iriPrefix.length());
      if (tail.isEmpty()) {
        return null;
      }
      if (CODE_STYLE_URL_ENCODED_SUFFIX.equals(codeStyle) || CODE_STYLE_HASH_FRAGMENT.equals(codeStyle)) {
        return decodeCode(tail);
      }
      return tail;
    }
    int hash = trimmed.lastIndexOf('#');
    if (hash >= 0 && hash + 1 < trimmed.length() && trimmed.substring(0, hash).equals(canonicalSystem)) {
      return decodeCode(trimmed.substring(hash + 1));
    }
    return null;
  }

  /** An OBO CURIE cannot name another vocabulary. Bare local codes are allowed. */
  boolean acceptsCode(String code) {
    if (!CODE_STYLE_OBO_CURIE.equals(codeStyle)) return true;
    String prefix = oboPrefixFromIriPrefix();
    if (prefix == null || code.isBlank()) return false;
    String local = code;
    if (code.regionMatches(true, 0, prefix + ":", 0, prefix.length() + 1)
        || code.regionMatches(true, 0, prefix + "_", 0, prefix.length() + 1)) {
      local = code.substring(prefix.length() + 1);
    } else if (code.contains("_")) {
      return false;
    }
    return !local.isBlank() && !local.contains(":") && !local.contains("/") && !local.contains("#");
  }

  boolean acceptsTerm(String iri) {
    if (!CODE_STYLE_OBO_CURIE.equals(codeStyle)) return true;
    String code = iriToCode(iri);
    return code != null && acceptsCode(code) && iri.equals(codeToIri(code));
  }

  private String oboCodeToIri(String code) {
    // Accept "HP:0001250", "HP_0001250", or bare "0001250"
    String oboPrefix = oboPrefixFromIriPrefix();
    if (oboPrefix != null) {
      String colonPrefix = oboPrefix + ":";
      if (code.regionMatches(true, 0, colonPrefix, 0, colonPrefix.length())) {
        return iriPrefix + code.substring(colonPrefix.length());
      }
      String underPrefix = oboPrefix + "_";
      if (code.regionMatches(true, 0, underPrefix, 0, underPrefix.length())) {
        return iriPrefix + code.substring(underPrefix.length());
      }
    }
    int colon = code.indexOf(':');
    if (colon > 0 && colon + 1 < code.length() && iriPrefix.endsWith("/obo/" + code.substring(0, colon) + "_")) {
      return iriPrefix + code.substring(colon + 1);
    }
    return iriPrefix + code;
  }

  private @Nullable String oboPrefixFromIriPrefix() {
    int slash = iriPrefix.lastIndexOf('/');
    if (slash >= 0 && iriPrefix.endsWith("_") && slash + 1 < iriPrefix.length() - 1) {
      return iriPrefix.substring(slash + 1, iriPrefix.length() - 1);
    }
    return null;
  }

  /** Standard percent-encoding for FHIR codes in IRI fragments (spaces as %20, never '+'). */
  public static String encodeCode(String code) {
    return URLEncoder.encode(code, StandardCharsets.UTF_8)
        .replace("+", "%20")
        .replace("%2D", "-")
        .replace("%2E", ".")
        .replace("%5F", "_")
        .replace("%7E", "~");
  }

  public static String decodeCode(String encoded) {
    try {
      return URLDecoder.decode(encoded.replace("+", "%2B"), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException ignored) {
      return encoded;
    }
  }

  /** Creates a Tier 2 catalog-backed entry for any ingested HL7/FHIR or catalog CodeSystem. */
  public static CodeSystemEntry fromCatalog(String canonicalSystem, String sourceSystem, String sourceAcronym,
                                            @Nullable String name) {
    String sys = SourceKey.normalizeSystem(sourceSystem);
    String authority = "fhir".equals(sys) ? "HL7 FHIR" : sys.toUpperCase(Locale.ROOT);
    String versionStyle = "fhir".equals(sys) ? VERSION_STYLE_FHIR : VERSION_STYLE_EXACT;
    String iriPrefix = canonicalSystem.endsWith("/") || canonicalSystem.endsWith("#")
        ? canonicalSystem
        : canonicalSystem + "#";
    return new CodeSystemEntry(
        canonicalSystem,
        List.of(),
        name == null || name.isBlank() ? sourceAcronym : name,
        authority,
        sys,
        sourceAcronym,
        canonicalSystem,
        iriPrefix,
        CODE_STYLE_HASH_FRAGMENT,
        versionStyle,
        TIER_CATALOG);
  }
}
