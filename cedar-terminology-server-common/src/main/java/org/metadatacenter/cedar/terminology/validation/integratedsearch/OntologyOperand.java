package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.swagger.v3.oas.annotations.media.Schema;
import org.hibernate.validator.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.core.fields.constraints.ConstraintLinks;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;

/**
 * A whole vocabulary, in the keys a composed operand uses.
 *
 * <p>A grouped ontology entry may list terms it excludes. A composed operand may not: a composed constraint
 * removes terms with {@code exclude}, which applies to the whole selection, and a second, per-source mechanism
 * would let two documents that admit the same terms differ in form.
 */
@JsonDeserialize(using = JsonDeserializer.None.class)
@Schema(name = "CodedOntologyOperand", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
    description = "A whole vocabulary. Per-source exclusions are refused; a composed constraint removes terms "
        + "with exclude.")
public final class OntologyOperand extends AbstractCodedOperand implements AtomicCodedOperand {

  @NotEmpty
  @Schema(description = "Acronym of the vocabulary.", requiredMode = Schema.RequiredMode.REQUIRED)
  private String sourceAcronym;
  @NotEmpty
  @Schema(description = "Name of the vocabulary.", requiredMode = Schema.RequiredMode.REQUIRED)
  private String sourceName;
  @Schema(description = "Service address of the vocabulary, which an entry may leave out. A lookup finds the vocabulary by its acronym and source system.", format = "uri")
  private @Nullable String sourceUri;
  @Schema(description = "Canonical IRI of the vocabulary. When present, the served release must have this identity.")
  private @Nullable String sourceIri;
  @Schema(description = "The system the vocabulary comes from. Absent means BioPortal.")
  private @Nullable String sourceSystem;
  @Schema(description = "How many terms the vocabulary holds, as recorded when the constraint was written.")
  private @Nullable Integer termCount;
  @Schema(implementation = CodedVersion.Pin.class)
  private @Nullable VersionSpec version;
  @JsonDeserialize(using = ConstraintLinksDeserializer.class)
  private @Nullable ConstraintLinks links;

  public OntologyOperand() { }

  @Override
  @JsonProperty("type")
  @Schema(allowableValues = ONTOLOGY, requiredMode = Schema.RequiredMode.REQUIRED)
  public String getType() { return ONTOLOGY; }

  public String getSourceAcronym() { return sourceAcronym; }

  public String getSourceName() { return sourceName; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getSourceUri() { return sourceUri; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getSourceIri() { return sourceIri; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getSourceSystem() { return sourceSystem; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable Integer getTermCount() { return termCount; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable VersionSpec getVersion() { return version; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable ConstraintLinks getLinks() { return links; }

  /** Refuses per-source exclusions, which a composed constraint states with {@code exclude} instead. */
  @JsonSetter("exclusions")
  @Schema(hidden = true)
  private void refuseExclusions(@Nullable JsonNode ignored) {
    throw CodedCompositionException.malformedSnapshot(
        "A composed constraint removes terms with exclude; per-source exclusions belong to a grouped ontology entry");
  }

  /** Reads the release: a pinning mapping, or the string latest. */
  @JsonSetter(value = "version", nulls = Nulls.FAIL)
  private void readVersion(JsonNode value) {
    version = CodedVersion.read(value);
  }

  /** The same vocabulary as a grouped ontology entry, which every terminology backend already answers. */
  public OntologyValueConstraint asConstraint() {
    return OntologyValueConstraint.of(sourceUri, sourceAcronym, sourceName, termCount, sourceIri, version,
        sourceSystem, links);
  }
}
