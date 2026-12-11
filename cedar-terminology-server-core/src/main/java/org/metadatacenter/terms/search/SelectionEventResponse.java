package org.metadatacenter.terms.search;

import io.swagger.v3.oas.annotations.media.Schema;

/** Response payload for {@code POST /search/events}. */
@Schema(description = "Acknowledgement of a shadow-logged picker selection event.")
public record SelectionEventResponse(
    @Schema(description = "Whether the event passed validation and was accepted.", requiredMode = Schema.RequiredMode.REQUIRED)
    boolean accepted,
    @Schema(description = "Whether the event was queued for asynchronous persistence (false only under queue saturation).",
        requiredMode = Schema.RequiredMode.REQUIRED)
    boolean queued) {}
