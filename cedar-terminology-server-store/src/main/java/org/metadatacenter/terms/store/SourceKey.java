package org.metadatacenter.terms.store;

import java.util.Locale;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The composite addressing key for a terminology source: {@code (sourceSystem, acronym)}.
 *
 * <p>An acronym only has a guaranteed meaning inside the addressing system that assigned it.
 * Absent or blank {@code sourceSystem} defaults to {@value #DEFAULT_SYSTEM}, matching CEDAR's
 * versioned value-constraint contract. {@code sourceSystem} is canonicalized to lowercase;
 * {@code acronym} preserves its case as declared by the authority.
 */
public record SourceKey(String sourceSystem, String acronym) implements Comparable<SourceKey> {

  public static final String DEFAULT_SYSTEM = "bioportal";

  public SourceKey {
    sourceSystem = normalizeSystem(sourceSystem);
    Objects.requireNonNull(acronym, "acronym");
    acronym = acronym.trim();
    if (acronym.isEmpty()) {
      throw new IllegalArgumentException("Source acronym must not be blank");
    }
  }

  /** Normalizes an optional source system name; null or blank becomes {@value #DEFAULT_SYSTEM}. */
  public static String normalizeSystem(@Nullable String sourceSystem) {
    if (sourceSystem == null || sourceSystem.isBlank()) {
      return DEFAULT_SYSTEM;
    }
    return sourceSystem.trim().toLowerCase(Locale.ROOT);
  }

  /** Creates a key using {@value #DEFAULT_SYSTEM} when {@code sourceSystem} is null or blank. */
  public static SourceKey of(@Nullable String sourceSystem, String acronym) {
    return new SourceKey(normalizeSystem(sourceSystem), acronym);
  }

  /** Creates a BioPortal-addressed key. */
  public static SourceKey bioPortal(String acronym) {
    return new SourceKey(DEFAULT_SYSTEM, acronym);
  }

  /**
   * Parses an allowlist / CLI token: either {@code "sourceSystem:acronym"} (for example
   * {@code "agroportal:AGROVOC"} or {@code "fhir:tho-v2-0006"}) or a bare {@code "acronym"}
   * (which defaults to {@value #DEFAULT_SYSTEM}).
   */
  public static SourceKey parse(String token) {
    Objects.requireNonNull(token, "token");
    String trimmed = token.trim();
    int colon = trimmed.indexOf(':');
    if (colon > 0 && colon < trimmed.length() - 1) {
      return new SourceKey(trimmed.substring(0, colon), trimmed.substring(colon + 1));
    }
    return new SourceKey(DEFAULT_SYSTEM, trimmed);
  }

  public boolean isBioPortal() {
    return DEFAULT_SYSTEM.equals(sourceSystem);
  }

  /** Human-readable form: bare acronym for BioPortal, {@code sourceSystem:acronym} otherwise. */
  public String format() {
    return isBioPortal() ? acronym : sourceSystem + ":" + acronym;
  }

  /** Compact internal map/SQL key that never collides with any acronym containing punctuation. */
  public String compoundKey() {
    return sourceSystem + '\u0000' + acronym;
  }

  @Override
  public int compareTo(SourceKey other) {
    int cmp = sourceSystem.compareTo(other.sourceSystem);
    return cmp != 0 ? cmp : acronym.compareTo(other.acronym);
  }

  @Override
  public String toString() {
    return format();
  }
}
