package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;

import java.util.Iterator;
import java.util.Optional;

/**
 * Reads a composed operand's release, as the artifact library reads it: a mapping that pins the release, or the
 * literal string {@code latest}, which selects the current one, as an absent version does.
 *
 * <p>A grouped entry also accepts a bare release identifier. A composed operand does not: only a mapping pins a
 * release, so a misspelt tag cannot pass for a pin.
 */
final class CodedVersion {

  static final String LATEST = "latest";

  private CodedVersion() { }

  /** The mapping that pins a release, as the API documents it; {@link #read} reads it. */
  @Schema(name = "CodedVersionPin", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
      description = "A mapping that pins one release of a vocabulary. Omit the version, or send the string latest, "
          + "to read the latest release.")
  public record Pin(
      @Schema(description = "The release identifier.", requiredMode = Schema.RequiredMode.REQUIRED) String id,
      @Schema(description = "The date the release took effect.") @Nullable String effectiveDate,
      @Schema(description = "The version the vocabulary declares for the release.") @Nullable String declaredVersion) {
  }

  /** The pinned release, or null for the latest one. */
  static @Nullable VersionSpec read(JsonNode value) {
    if (value.isTextual() && LATEST.equals(value.textValue())) {
      return null;
    }
    if (!value.isObject()) {
      throw new IllegalArgumentException(
          "A coded operand's version is a mapping that pins it or the string \"latest\"; omit it for the latest");
    }
    Iterator<String> fields = value.fieldNames();
    while (fields.hasNext()) {
      String field = fields.next();
      if (!ConstraintVersionDeserializer.VERSION_FIELDS.contains(field)) {
        throw new IllegalArgumentException("Unknown version field: " + field);
      }
    }
    JsonNode id = value.path("id");
    if (!id.isTextual() || id.textValue().isBlank()) {
      throw new IllegalArgumentException("A version mapping states a non-blank string id");
    }
    return new VersionSpec(id.textValue(), text(value, "effectiveDate"), text(value, "declaredVersion"));
  }

  private static Optional<String> text(JsonNode version, String field) {
    JsonNode value = version.get(field);
    if (value == null || value.isNull()) {
      return Optional.empty();
    }
    if (!value.isTextual()) {
      throw new IllegalArgumentException(field + " must be a string");
    }
    return Optional.of(value.textValue());
  }
}
