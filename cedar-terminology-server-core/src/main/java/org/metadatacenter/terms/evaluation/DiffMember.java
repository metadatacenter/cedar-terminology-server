package org.metadatacenter.terms.evaluation;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * A term one side of a semantic diff admits, as that side's release holds it: the after side for an added or newly
 * obsolete term, the before side for a removed one.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(name = "DiffMember", description = "A term one side of a semantic diff admits, as that side's "
    + "release holds it: the after side for an added or newly obsolete term, the before side for a removed one.")
public record DiffMember(
    @Schema(description = "The term's IRI.", requiredMode = Schema.RequiredMode.REQUIRED) String iri,
    @Schema(description = "The notation the release declares for the term, else the code its code system derives "
        + "from its IRI.") @Nullable String code,
    @Schema(description = "The term's label in the requested language when the release holds one, else its preferred "
        + "label.") @Nullable String display,
    @Schema(description = "The canonical URI of the term's code system, else the vocabulary's acronym.")
    @Nullable String system,
    @Schema(description = "The identifier of the release the term was read from.") @Nullable String version,
    @Schema(description = "Whether the release marks the term obsolete or retired.",
        requiredMode = Schema.RequiredMode.REQUIRED) boolean inactive) {
}
