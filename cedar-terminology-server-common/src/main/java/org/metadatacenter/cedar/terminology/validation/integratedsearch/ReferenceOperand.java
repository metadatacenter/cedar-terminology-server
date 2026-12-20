package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import org.hibernate.validator.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.core.Version;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintReference;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * A reference to one exact published coded value constraint.
 *
 * <p>A bound field's snapshot carries the referenced revision's rules under {@code resolved}, so the snapshot can
 * be evaluated without the revision. A terminology call is stateless and has no access to revisions, so a
 * reference without {@code resolved} cannot be evaluated here. It is reported as unresolved, never treated as
 * admitting nothing or everything.
 */
@JsonDeserialize(using = JsonDeserializer.None.class)
@Schema(name = "CodedReferenceOperand", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
    description = "A reference to one exact published coded value constraint. The terms it admits are those its "
        + "resolved rules admit, evaluated with their own includeInactive. Without resolved rules the reference is "
        + "unresolved: search and retrieval answer 422 unresolved-reference and verification answers unavailable.")
public final class ReferenceOperand extends AbstractCodedOperand implements AtomicCodedOperand {

  @NotEmpty
  @Schema(description = "IRI of the referenced value-constraint revision.", format = "uri",
      requiredMode = Schema.RequiredMode.REQUIRED)
  private String id;
  @NotEmpty
  @Schema(description = "The referenced revision's exact version, such as 1.2.0.",
      requiredMode = Schema.RequiredMode.REQUIRED)
  private String version;
  @Valid
  @Schema(description = "The referenced revision's rules, as a bound field's snapshot carries them.")
  private @Nullable ResolvedRules resolved;

  public ReferenceOperand() { }

  @Override
  @JsonProperty("type")
  @Schema(allowableValues = REFERENCE, requiredMode = Schema.RequiredMode.REQUIRED)
  public String getType() { return REFERENCE; }

  public String getId() { return id; }

  public String getVersion() { return version; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable ResolvedRules getResolved() { return resolved; }

  /** The reference as people read it: the revision's IRI and version. */
  public String label() { return id + "@" + version; }

  /** Reads the revision's IRI, refusing one that does not identify a value-constraint revision. */
  @JsonSetter(value = "id", nulls = Nulls.FAIL)
  private void readId(JsonNode value) {
    if (!value.isTextual()) {
      throw CodedCompositionException.malformedReference("A reference's id is an IRI string");
    }
    try {
      if (!ValueConstraintReference.isValueConstraintIri(new URI(value.textValue()))) {
        throw new CodedCompositionException(
            org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintFailure.WRONG_REFERENCE_KIND,
            "A reference's id identifies a value-constraint revision, not " + value.textValue());
      }
    } catch (URISyntaxException e) {
      throw CodedCompositionException.malformedReference("A reference's id is an absolute IRI");
    }
    id = value.textValue();
  }

  /** Reads the revision's version, refusing anything but one exact version such as 1.2.0. */
  @JsonSetter(value = "version", nulls = Nulls.FAIL)
  private void readVersion(JsonNode value) {
    if (!value.isTextual() || !Version.isValidVersion(value.textValue())) {
      throw CodedCompositionException.malformedReference(
          "A reference names one exact version such as 1.2.0");
    }
    version = value.textValue();
  }
}
