package org.metadatacenter.terms.evaluation;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * How the terms one value constraint admits differ from those another admits, each read from local snapshots. The
 * counts are exact; each list holds at most the diff ceiling, and {@code truncated} says one was cut.
 */
@Schema(name = "ValueConstraintDiffResponse", description = "How the terms the after value constraints admit differ "
    + "from those the before value constraints admit, each read from local snapshots alone. The counts are exact. "
    + "Each list holds at most 5,000 entries, and truncated says one was cut.")
public record ValueConstraintDiffResponse(
    @Schema(description = "complete when both sides were expanded completely. unavailable when either side cannot be "
        + "read locally or exceeds the expansion ceiling; the lists are then empty and diagnostics says why.",
        allowableValues = {"complete", "unavailable"}, requiredMode = Schema.RequiredMode.REQUIRED) String status,
    @Schema(description = "How many terms the before side admits.", requiredMode = Schema.RequiredMode.REQUIRED)
    int beforeTotal,
    @Schema(description = "How many terms the after side admits.", requiredMode = Schema.RequiredMode.REQUIRED)
    int afterTotal,
    @Schema(description = "How many terms both sides admit.", requiredMode = Schema.RequiredMode.REQUIRED)
    int sharedCount,
    @Schema(description = "Whether a side holds more terms than the expansion ceiling of 50,000. A diff of a capped "
        + "expansion would report terms as added or removed that are not, so it is unavailable.",
        requiredMode = Schema.RequiredMode.REQUIRED) boolean totalCapped,
    @Schema(description = "Whether any list was cut at 5,000 entries. The counts still count every entry.",
        requiredMode = Schema.RequiredMode.REQUIRED) boolean truncated,
    @Schema(description = "How many terms only the after side admits.", requiredMode = Schema.RequiredMode.REQUIRED)
    int addedCount,
    @Schema(description = "How many terms only the before side admits.", requiredMode = Schema.RequiredMode.REQUIRED)
    int removedCount,
    @Schema(description = "How many terms both sides admit that are active before and obsolete after.",
        requiredMode = Schema.RequiredMode.REQUIRED) int newlyObsoleteCount,
    @Schema(description = "How many terms both sides admit whose label changed.",
        requiredMode = Schema.RequiredMode.REQUIRED) int labelsChangedCount,
    @Schema(description = "How many terms both sides admit through a different hierarchy path or source.",
        requiredMode = Schema.RequiredMode.REQUIRED) int pathsChangedCount,
    @Schema(description = "How many terms both sides admit whose obsolete flag or replacement changed.",
        requiredMode = Schema.RequiredMode.REQUIRED) int metadataChangedCount,
    @ArraySchema(arraySchema = @Schema(description = "The terms only the after side admits.",
        requiredMode = Schema.RequiredMode.REQUIRED), schema = @Schema(implementation = DiffMember.class))
    List<DiffMember> added,
    @ArraySchema(arraySchema = @Schema(description = "The terms only the before side admits.",
        requiredMode = Schema.RequiredMode.REQUIRED), schema = @Schema(implementation = DiffMember.class))
    List<DiffMember> removed,
    @ArraySchema(arraySchema = @Schema(description = "The terms both sides admit that are active before and obsolete "
        + "after. Each also appears in metadataChanged.", requiredMode = Schema.RequiredMode.REQUIRED),
        schema = @Schema(implementation = DiffMember.class))
    List<DiffMember> newlyObsolete,
    @ArraySchema(arraySchema = @Schema(description = "The terms both sides admit whose label changed.",
        requiredMode = Schema.RequiredMode.REQUIRED), schema = @Schema(implementation = LabelChange.class))
    List<LabelChange> labelsChanged,
    @ArraySchema(arraySchema = @Schema(description = "The IRIs of the terms both sides admit through a different "
        + "hierarchy path or source.", requiredMode = Schema.RequiredMode.REQUIRED))
    List<String> pathsChanged,
    @ArraySchema(arraySchema = @Schema(description = "The terms both sides admit whose obsolete flag or replacement "
        + "changed.", requiredMode = Schema.RequiredMode.REQUIRED),
        schema = @Schema(implementation = MetadataChange.class))
    List<MetadataChange> metadataChanged,
    @ArraySchema(arraySchema = @Schema(description = "Why the diff is unavailable, each reason prefixed with the side "
        + "it concerns, and anything noticed while reading either side.", requiredMode = Schema.RequiredMode.REQUIRED))
    List<String> diagnostics) {

  public ValueConstraintDiffResponse {
    added = List.copyOf(added);
    removed = List.copyOf(removed);
    newlyObsolete = List.copyOf(newlyObsolete);
    labelsChanged = List.copyOf(labelsChanged);
    pathsChanged = List.copyOf(pathsChanged);
    metadataChanged = List.copyOf(metadataChanged);
    diagnostics = List.copyOf(diagnostics);
  }

  public static ValueConstraintDiffResponse unavailable(int beforeTotal, int afterTotal, boolean totalCapped,
                                                 List<String> diagnostics) {
    return new ValueConstraintDiffResponse(ValueConstraintExpansionResponse.UNAVAILABLE, beforeTotal, afterTotal, 0,
        totalCapped, false, 0, 0, 0, 0, 0, 0, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
        diagnostics);
  }
}
