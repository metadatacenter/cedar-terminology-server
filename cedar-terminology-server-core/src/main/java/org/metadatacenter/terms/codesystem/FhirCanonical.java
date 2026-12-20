package org.metadatacenter.terms.codesystem;

import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Parses and validates FHIR canonical CodeSystem references, including {@code system|version}
 * inline version pins.
 *
 * <p>Rejects relative references (such as {@code #hacked} or {@code sample-security-structural-roles})
 * and conflicting inline vs. explicit version pins explicitly rather than guessing.
 */
public final class FhirCanonical {

  private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*$");
  private static final Pattern URN = Pattern.compile("^urn:[A-Za-z0-9][A-Za-z0-9-]{0,31}:\\S+$", Pattern.CASE_INSENSITIVE);

  private FhirCanonical() {}

  public sealed interface ParseResult permits Parsed, Invalid {}

  public record Parsed(String system, @Nullable String version, boolean inlineVersion) implements ParseResult {}

  public record Invalid(String reason, String detail) implements ParseResult {}

  /**
   * Parses a FHIR system URI (which may carry an inline {@code |version} suffix) combined with an
   * optional explicit {@code version} field.
   */
  public static ParseResult parse(@Nullable String rawSystem, @Nullable String explicitVersion) {
    if (rawSystem == null || rawSystem.isBlank()) {
      return new Invalid("missingSystemUri", "CodeSystem URI is required.");
    }
    if (explicitVersion != null && (explicitVersion.isBlank() || !explicitVersion.equals(explicitVersion.strip()))) {
      return new Invalid("invalidVersion", "An explicit version cannot be blank or padded.");
    }
    String trimmed = rawSystem.trim();
    String baseSystem = trimmed;
    String inlineVer = null;
    int pipe = trimmed.indexOf('|');
    if (pipe >= 0) {
      baseSystem = trimmed.substring(0, pipe).trim();
      String suffix = rawSystem.substring(rawSystem.indexOf('|') + 1);
      if (suffix.isBlank() || !suffix.equals(suffix.strip())) {
        return new Invalid("invalidVersion", "An inline version cannot be blank or padded.");
      }
      inlineVer = suffix;
    }
    if (baseSystem.isEmpty()) {
      return new Invalid("missingSystemUri", "CodeSystem URI before '|' must not be blank.");
    }
    Invalid uriFailure = validateAbsoluteUri(baseSystem);
    if (uriFailure != null) {
      return uriFailure;
    }
    String explicit = explicitVersion;
    if (inlineVer != null && explicit != null && !inlineVer.equals(explicit)) {
      return new Invalid("conflictingVersion",
          "Inline canonical version '" + inlineVer + "' conflicts with explicit version '" + explicit + "'.");
    }
    String effectiveVersion = inlineVer != null ? inlineVer : explicit;
    return new Parsed(baseSystem, effectiveVersion, inlineVer != null);
  }

  /** Splits {@code url|version} cleanly for ingest normalization (no explicit version conflict check). */
  public static Parsed splitUrl(@Nullable String rawUrl) {
    ParseResult result = parse(rawUrl, null);
    if (result instanceof Parsed parsed) {
      return parsed;
    }
    Invalid inv = (Invalid) result;
    throw new IllegalArgumentException(inv.reason() + ": " + inv.detail());
  }

  private static @Nullable Invalid validateAbsoluteUri(String candidate) {
    if (candidate.startsWith("#")) {
      return new Invalid("relativeSystemUri", "Relative fragment URI is not a valid CodeSystem URI: " + candidate);
    }
    for (int i = 0; i < candidate.length(); i++) {
      char c = candidate.charAt(i);
      if (Character.isWhitespace(c) || c < 0x20 || c == 0x7f) {
        return new Invalid("invalidSystemUri", "CodeSystem URI contains whitespace or control characters: " + candidate);
      }
    }
    URI uri;
    try {
      uri = new URI(candidate);
    } catch (URISyntaxException e) {
      return new Invalid("invalidSystemUri", "Invalid CodeSystem URI syntax: " + candidate);
    }
    String scheme = uri.getScheme();
    if (scheme == null || !SCHEME.matcher(scheme).matches()) {
      return new Invalid("relativeSystemUri", "CodeSystem URI must be an absolute URI with a scheme: " + candidate);
    }
    String lowerScheme = scheme.toLowerCase(Locale.ROOT);
    if ("http".equals(lowerScheme) || "https".equals(lowerScheme)) {
      if (uri.getHost() == null || uri.getHost().isBlank()) {
        return new Invalid("invalidSystemUri", "HTTP(S) CodeSystem URI must include a host: " + candidate);
      }
      if (uri.getFragment() != null) {
        return new Invalid("invalidSystemUri", "CodeSystem URI must not contain a '#' fragment: " + candidate);
      }
    } else if ("urn".equals(lowerScheme)) {
      if (!URN.matcher(candidate).matches()) {
        return new Invalid("invalidSystemUri", "URN CodeSystem URI must follow urn:<nid>:<nss>: " + candidate);
      }
    } else if (uri.getRawSchemeSpecificPart() == null || uri.getRawSchemeSpecificPart().isBlank()) {
      return new Invalid("invalidSystemUri", "CodeSystem URI has an empty scheme-specific part: " + candidate);
    }
    return null;
  }
}
