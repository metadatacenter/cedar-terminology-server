package org.metadatacenter.terms;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

import java.util.List;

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
                               @Nullable String iri,
                               @Schema(description = "When a code names several terms: each of them, with the status "
                                   + "it would receive. Absent otherwise.", nullable = true)
                               @JsonInclude(JsonInclude.Include.NON_NULL)
                               @Nullable List<Candidate> candidates,
                               @Schema(description = "When a system and code were checked: what the code was "
                                   + "resolved from and under, for replaying the resolution. Absent otherwise.",
                                   nullable = true)
                               @JsonInclude(JsonInclude.Include.NON_NULL)
                               @Nullable CodeEvidence resolution) {

  public TermVerification(String status, String code, String message, @Nullable String iri) {
    this(status, code, message, iri, null, null);
  }

  public static TermVerification unavailable(@Nullable String iri, String message) {
    return new TermVerification("unavailable", "semanticUnavailable", message, iri);
  }

  /** This verification with candidates and resolution evidence attached. */
  public TermVerification with(@Nullable List<Candidate> candidates, @Nullable CodeEvidence resolution) {
    return new TermVerification(status, code, message, iri, candidates == null ? null : List.copyOf(candidates),
        resolution);
  }

  /**
   * One of several terms a code names.
   *
   * @param iri    the term
   * @param status the status the term itself would receive against the constraints
   */
  public record Candidate(String iri, String status) {}
}
