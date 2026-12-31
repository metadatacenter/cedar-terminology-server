package org.metadatacenter.terms.evaluation;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

import java.util.List;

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
 * @param sourceAcronym the acronym of the vocabulary the term was read from, or the list provenance for an answer the value
 *                      constraint defines itself, which has no code, code system or release
 * @param synonyms      alternate labels and synonym terms the release declares for the term, populated only when
 *                      requested with {@code includeSynonyms}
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
    @Schema(description = "The acronym of the vocabulary the term was read from.") @Nullable String sourceAcronym,
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @Schema(description = "Distinct alternate labels and synonym terms declared by the release for this term, "
        + "included only when includeSynonyms is true.") @Nullable List<String> synonyms) {

  public ExpandedMember(String iri, @Nullable String code, @Nullable String display, @Nullable String system,
                        @Nullable String version, boolean inactive, @Nullable String sourceAcronym) {
    this(iri, code, display, system, version, inactive, sourceAcronym, null);
  }
}
