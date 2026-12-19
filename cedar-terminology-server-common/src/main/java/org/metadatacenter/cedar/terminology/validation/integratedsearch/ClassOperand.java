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
 * One named term, in the keys a composed operand uses. It admits the term when the term resolves in its source's
 * release and, unless the constraint admits inactive terms, is active there.
 */
@JsonDeserialize(using = JsonDeserializer.None.class)
@Schema(name = "CodedClassOperand", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
    description = "One named term. Admitted when it resolves in its source's release and, unless inactive terms "
        + "are admitted, is active there.")
public final class ClassOperand extends AbstractCodedOperand implements AtomicCodedOperand {

  @NotEmpty
  @Schema(description = "Acronym of the vocabulary that defines the term.", requiredMode = Schema.RequiredMode.REQUIRED)
  private String sourceAcronym;
  @Schema(description = "Canonical IRI of the vocabulary. When present, the served release must have this identity.")
  private @Nullable String sourceIri;
  @Schema(description = "The system the vocabulary comes from. Absent means BioPortal.")
  private @Nullable String sourceSystem;
  @NotEmpty
  @Schema(description = "IRI of the term.", format = "uri", requiredMode = Schema.RequiredMode.REQUIRED)
  private String termIri;
  @NotEmpty
  @Schema(description = "Whether the term is an ontology class or a value-set value.",
      allowableValues = {"class", "value"}, requiredMode = Schema.RequiredMode.REQUIRED)
  private String termType;
  @NotEmpty
  @Schema(description = "The vocabulary's preferred label for the term.", requiredMode = Schema.RequiredMode.REQUIRED)
  private String termLabel;
  @Schema(description = "A label of the template's own for the term.")
  private @Nullable String termDisplayLabel;
  @Schema(implementation = CodedVersion.Pin.class)
  private @Nullable VersionSpec version;
  @JsonDeserialize(using = ConstraintLinksDeserializer.class)
  private @Nullable ConstraintLinks links;

  public ClassOperand() { }

  @Override
  @JsonProperty("type")
  @Schema(allowableValues = CLASS, requiredMode = Schema.RequiredMode.REQUIRED)
  public String getType() { return CLASS; }

  public String getSourceAcronym() { return sourceAcronym; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getSourceIri() { return sourceIri; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getSourceSystem() { return sourceSystem; }

  public String getTermIri() { return termIri; }

  public String getTermType() { return termType; }

  public String getTermLabel() { return termLabel; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getTermDisplayLabel() { return termDisplayLabel; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable VersionSpec getVersion() { return version; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable ConstraintLinks getLinks() { return links; }

  /** Reads the term type, refusing anything but {@code class} or {@code value}. */
  @JsonSetter(value = "termType", nulls = Nulls.FAIL)
  private void readTermType(JsonNode value) {
    if (!value.isTextual() || !(CLASS.equals(value.textValue()) || "value".equals(value.textValue()))) {
      throw new IllegalArgumentException("A class operand's termType is class or value");
    }
    termType = value.textValue();
  }

  /** Reads the release: a pinning mapping, or the string latest. */
  @JsonSetter(value = "version", nulls = Nulls.FAIL)
  private void readVersion(JsonNode value) {
    version = CodedVersion.read(value);
  }

  /**
   * The same term as a grouped class entry, which every terminology backend already answers. The display label is
   * what a grouped entry calls its label; the vocabulary's label is its preferred label.
   */
  public ClassValueConstraint asConstraint() {
    return ClassValueConstraint.of(termIri, termLabel, "value".equals(termType) ? "Value" : "OntologyClass",
        termDisplayLabel, sourceAcronym, sourceIri, sourceSystem, version, links);
  }
}
