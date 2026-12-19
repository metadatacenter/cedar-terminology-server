package org.metadatacenter.terms;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * A semantic check is separate from structural validity and from the caller's save policy.
 *
 * <p>{@code iri} is the term that was checked: the identifier the caller sent, spelled as sent, or the term a
 * {@code (system, code)} pair resolved to. It is null only when a code resolved to no term.
 */
public record TermVerification(String status, String code, String message,
                               @Schema(description = "The term that was checked: the termIri as sent, or the term a "
                                   + "system and code resolved to. Null when the code resolved to no term.",
                                   nullable = true)
                               @Nullable String iri) {
  public static TermVerification unavailable(@Nullable String iri, String message) {
    return new TermVerification("unavailable", "semanticUnavailable", message, iri);
  }
}
