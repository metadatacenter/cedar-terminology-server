package org.metadatacenter.terms.domainObjects;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * The version triple that identifies a pinned vocabulary state:
 * <ul>
 *   <li>{@code id} — the content hash of the ingested snapshot. <b>Identity</b>: an exact pin resolves only by this,
 *       so a pin is reproducible even when the declared version is stale or repeated, and it is unavailable rather
 *       than answered by another release when this identity is not held.</li>
 *   <li>{@code effectiveDate} — the day the state entered circulation: the source's release date, or the day CEDAR
 *       first ingested it when the source records none. A calendar date ({@code YYYY-MM-DD}); the source's
 *       timestamps are day-granular. <b>Display and ordering</b> only. A date selector chooses by release date
 *       alone, so a release with no release date is never chosen by date.</li>
 *   <li>{@code declaredVersion} — the source's self-declared version string. <b>Label</b>: it may be empty and it can
 *       repeat across genuinely different releases. A selector that names a declared version resolves to the newest
 *       release that declared it and reports how many did.</li>
 * </ul>
 *
 * {@code latest} is a tag, not a date: it names whatever release an ingest or an operator last promoted, and adding
 * a release with a newer date does not move it. A published template stores this triple to freeze a value constraint
 * against ontology drift; a draft template stores no triple and floats to {@code latest}. A branch, class, or
 * value-set entry inherits its ontology's triple — the snapshot is pinned per ontology, not per sub-entry.
 */
public record VersionTriple(
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String id,
    @Schema(nullable = true) @Nullable String effectiveDate,
    @Schema(nullable = true) @Nullable String declaredVersion) {
}
