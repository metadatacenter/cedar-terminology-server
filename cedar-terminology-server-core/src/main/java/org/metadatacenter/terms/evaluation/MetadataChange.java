package org.metadatacenter.terms.evaluation;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/** A term both sides of a semantic diff admit whose obsolete flag or replacement differs between them. */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(name = "MetadataChange", description = "A term both sides of a semantic diff admit whose "
    + "obsolete flag or replacement differs between them.")
public record MetadataChange(
    @Schema(description = "The term's IRI.", requiredMode = Schema.RequiredMode.REQUIRED) String iri,
    @Schema(description = "The term's code on the after side.") @Nullable String code,
    @Schema(description = "The term's label on the after side.") @Nullable String display,
    @Schema(description = "The canonical URI of the term's code system, else the vocabulary's acronym.")
    @Nullable String system,
    @Schema(description = "Whether the before release marks the term obsolete.",
        requiredMode = Schema.RequiredMode.REQUIRED) boolean beforeInactive,
    @Schema(description = "Whether the after release marks the term obsolete.",
        requiredMode = Schema.RequiredMode.REQUIRED) boolean afterInactive,
    @Schema(description = "The term the before release names as its replacement.") @Nullable String beforeReplacedBy,
    @Schema(description = "The term the after release names as its replacement.") @Nullable String afterReplacedBy) {
}
