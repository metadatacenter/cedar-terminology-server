package org.metadatacenter.terms.domainObjects;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * The release a term hit was read from, as an instance value records it.
 *
 * <p>The members are those of {@link VersionTriple}: {@code id} is the content hash of the snapshot that answered,
 * {@code effectiveDate} its release date and {@code declaredVersion} the label the source declares. Unlike the
 * triple, an absent member is left out rather than written as null, because a value copied from a hit must not
 * carry a null key.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonPropertyOrder({"id", "effectiveDate", "declaredVersion"})
@Schema(name = "TermVersion", description = "The release of the snapshot that answered: its content hash, its "
    + "release date and the version its source declares. Only a hit served from a local snapshot carries one.")
public record TermVersion(
    @Schema(description = "The content hash of the snapshot.", requiredMode = Schema.RequiredMode.REQUIRED) String id,
    @Schema(description = "The snapshot's release date, YYYY-MM-DD. Absent when unknown.") @Nullable String effectiveDate,
    @Schema(description = "The version the source declares. Absent when it declares none.")
    @Nullable String declaredVersion) {

  public TermVersion {
    if (id == null || id.isBlank()) {
      throw new IllegalArgumentException("A term version needs a content hash");
    }
    effectiveDate = blankToNull(effectiveDate);
    declaredVersion = blankToNull(declaredVersion);
  }

  /** The release a version triple identifies. */
  public static TermVersion of(VersionTriple triple) {
    return new TermVersion(triple.id(), triple.effectiveDate(), triple.declaredVersion());
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
