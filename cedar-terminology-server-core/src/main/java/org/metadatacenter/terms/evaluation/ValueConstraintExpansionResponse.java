package org.metadatacenter.terms.evaluation;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * One page of the terms a value constraint admits, read from local snapshots.
 *
 * @param status      {@code complete} when every source was read, {@code unavailable} when one could not be
 * @param total       how many terms match, after the filter and {@code activeOnly}, counting at most the ceiling
 * @param totalCapped whether the expansion stopped at the ceiling, so more terms may match than {@code total}
 * @param offset      the position of the first member returned
 * @param limit       the most members one page returns
 * @param members     the page, in the expansion's order
 * @param diagnostics why the expansion is unavailable or capped, and anything noticed while reading it
 */
@Schema(name = "ValueConstraintExpansionResponse", description = "One page of the terms a value constraint admits, "
    + "read from local snapshots alone.")
public record ValueConstraintExpansionResponse(
    @Schema(description = "complete when every source was read locally. unavailable when a source, release or "
        + "reference cannot be read locally; members is then empty and diagnostics says why.",
        allowableValues = {"complete", "unavailable"}, requiredMode = Schema.RequiredMode.REQUIRED) String status,
    @Schema(description = "How many terms match after the filter and activeOnly, counting at most the ceiling of "
        + "50,000. 0 when the expansion is unavailable.", requiredMode = Schema.RequiredMode.REQUIRED) int total,
    @Schema(description = "Whether the expansion stopped at the ceiling, so that more terms may match than total "
        + "counts.", requiredMode = Schema.RequiredMode.REQUIRED) boolean totalCapped,
    @Schema(description = "The position of the first member returned.", requiredMode = Schema.RequiredMode.REQUIRED)
    int offset,
    @Schema(description = "The most members one page returns.", requiredMode = Schema.RequiredMode.REQUIRED) int limit,
    @ArraySchema(arraySchema = @Schema(description = "The page. Members are ordered active before inactive, then by "
        + "display label ignoring case, then by IRI.", requiredMode = Schema.RequiredMode.REQUIRED),
        schema = @Schema(implementation = ExpandedMember.class))
    List<ExpandedMember> members,
    @ArraySchema(arraySchema = @Schema(description = "Why the expansion is unavailable or capped, and anything noticed "
        + "while reading it, such as a cycle in a hierarchy.", requiredMode = Schema.RequiredMode.REQUIRED))
    List<String> diagnostics) {

  public static final String COMPLETE = "complete";
  public static final String UNAVAILABLE = "unavailable";

  public ValueConstraintExpansionResponse {
    members = List.copyOf(members);
    diagnostics = List.copyOf(diagnostics);
  }

  public static ValueConstraintExpansionResponse unavailable(int offset, int limit, List<String> diagnostics) {
    return new ValueConstraintExpansionResponse(UNAVAILABLE, 0, false, offset, limit, List.of(), diagnostics);
  }
}
