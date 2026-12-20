package org.metadatacenter.terms;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.codesystem.CodeMapping;
import org.metadatacenter.terms.domainObjects.VersionTriple;

/**
 * What a code was resolved from and under: the code system and code as submitted, the release that answered and the
 * code mapping applied. With the release pin and the mapping, a resolution can be replayed and gives the same term.
 *
 * @param system    the code system as submitted, or its canonical URI
 * @param code      the code as submitted, trimmed
 * @param release   the release the code was resolved in; null when no release was read
 * @param matchedBy how the term was found: {@code notation}, {@code notationIgnoringCase}, {@code derived} or
 *                  {@code derivedIgnoringCase}; null unless the code resolved
 * @param codeMapping the code mapping the code was resolved under; null when none applied
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "What a code was resolved from and under. Send the release id as version and the codeMapping "
    + "back to resolve the code the same way again.")
public record CodeEvidence(
    @Schema(description = "The code system as submitted, or its canonical URI.") String system,
    @Schema(description = "The code as submitted.") String code,
    @Schema(description = "The release the code was resolved in.", nullable = true) @Nullable VersionTriple release,
    @Schema(description = "How the term was found: notation, notationIgnoringCase, derived or derivedIgnoringCase.",
        nullable = true) @Nullable String matchedBy,
    @Schema(description = "The code mapping the code was resolved under.", nullable = true)
    @Nullable CodeMapping codeMapping) {
}
