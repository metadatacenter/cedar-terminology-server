package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;

/**
 * A separate, non-pinnable distribution. Never assign this namespace based on a failed lookup.
 * The ordinary provider key remains available for historical pins.
 */
public final class UnversionedSource {
  public static final String SYSTEM = "bioportal-current";

  private UnversionedSource() {}

  public static boolean current(@Nullable String system) {
    return SYSTEM.equals(SourceKey.normalizeSystem(system));
  }

  public static boolean approved(@Nullable String acronym) {
    return "GAZ".equals(acronym) || "HHEARVS".equals(acronym);
  }

  public static String warning(String acronym) {
    String scope = switch (acronym) {
      case "GAZ" -> "Branches follow subclasses only. Geographic containment is excluded.";
      case "HHEARVS" -> "Coverage is partial. Some institutions and parent links are missing.";
      default -> throw new IllegalArgumentException("Unreviewed current distribution");
    };
    return "Unversioned. Available terms may change after publication. " + scope;
  }
}
