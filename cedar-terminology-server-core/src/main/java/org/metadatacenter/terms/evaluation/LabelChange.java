package org.metadatacenter.terms.evaluation;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/** A term both sides of a semantic diff admit whose label differs between them. */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(name = "LabelChange", description = "A term both sides of a semantic diff admit whose label "
    + "differs between them.")
public record LabelChange(
    @Schema(description = "The term's IRI.", requiredMode = Schema.RequiredMode.REQUIRED) String iri,
    @Schema(description = "The term's code on the after side.") @Nullable String code,
    @Schema(description = "The canonical URI of the term's code system, else the vocabulary's acronym.")
    @Nullable String system,
    @Schema(description = "The term's label on the before side.") @Nullable String beforeDisplay,
    @Schema(description = "The term's label on the after side.") @Nullable String afterDisplay) {
}
