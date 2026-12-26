package org.metadatacenter.terms.evaluation;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * One term a value constraint admits, as the local release it was read from holds it.
 *
 * @param iri           the term's IRI
 * @param code          the notation the release declares for the term, else the code its code system derives from
 *                      the IRI
 * @param display       the term's label in the requested language, else its preferred label
 * @param system        the canonical URI of the term's code system, else the vocabulary's acronym
 * @param version       the identifier of the release the term was read from
 * @param inactive      whether the release marks the term obsolete or retired
 * @param sourceAcronym the acronym of the vocabulary the term was read from, or LOCAL for an answer the value
 *                      constraint defines itself, which has no code, code system or release
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(name = "ExpandedMember", description = "One term a value constraint admits, as the local release it was read "
    + "from holds it.")
public record ExpandedMember(
    @Schema(description = "The term's IRI.", requiredMode = Schema.RequiredMode.REQUIRED) String iri,
    @Schema(description = "The notation the release declares for the term (skos:notation, oboInOwl:id or an NCIT code), else the "
        + "code the term's code system derives from its IRI.") @Nullable String code,
    @Schema(description = "The term's label in the requested language when the release holds one, else its preferred "
        + "label.") @Nullable String display,
    @Schema(description = "The canonical URI of the term's code system, else the vocabulary's acronym.")
    @Nullable String system,
    @Schema(description = "The identifier of the release the term was read from.") @Nullable String version,
    @Schema(description = "Whether the release marks the term obsolete or retired.",
        requiredMode = Schema.RequiredMode.REQUIRED) boolean inactive,
    @Schema(description = "The acronym of the vocabulary the term was read from.") @Nullable String sourceAcronym) {
}
