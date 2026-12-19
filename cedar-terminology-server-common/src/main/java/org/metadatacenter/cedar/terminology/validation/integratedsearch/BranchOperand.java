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
import org.metadatacenter.artifacts.model.core.fields.constraints.BranchOperator;
import org.metadatacenter.artifacts.model.core.fields.constraints.ConstraintLinks;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;

/**
 * A subtree of one vocabulary, in the keys a composed operand uses. Its operator states which terms of the subtree
 * it admits, and its depth how far below the base term it reaches.
 */
@JsonDeserialize(using = JsonDeserializer.None.class)
@Schema(name = "CodedBranchOperand", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
    description = "A subtree of one vocabulary. The operator states which of its terms are admitted, and "
        + "termMaxDepth how far below the base term it reaches.")
public final class BranchOperand extends AbstractCodedOperand implements AtomicCodedOperand {

  @NotEmpty
  @Schema(description = "Acronym of the vocabulary.", requiredMode = Schema.RequiredMode.REQUIRED)
  private String sourceAcronym;
  @NotEmpty
  @Schema(description = "Name of the vocabulary.", requiredMode = Schema.RequiredMode.REQUIRED)
  private String sourceName;
  @Schema(description = "Canonical IRI of the vocabulary. When present, the served release must have this identity.")
  private @Nullable String sourceIri;
  @Schema(description = "The system the vocabulary comes from. Absent means BioPortal.")
  private @Nullable String sourceSystem;
  @NotEmpty
  @Schema(description = "IRI of the branch's base term.", format = "uri", requiredMode = Schema.RequiredMode.REQUIRED)
  private String termBaseIri;
  @NotEmpty
  @Schema(description = "Label of the branch's base term.", requiredMode = Schema.RequiredMode.REQUIRED)
  private String termBaseLabel;
  @Schema(description = "How many levels below the base term the branch reaches. Absent or 0 means every level.",
      minimum = "0")
  private @Nullable Integer termMaxDepth;
  @Schema(allowableValues = {"is-a", "descendant-of", "descendant-leaf"},
      description = "Which terms of the subtree the branch admits: is-a admits the base term and every term below "
          + "it, descendant-of every term below it, and descendant-leaf the terms below it that have no subterms. "
          + "Absent means is-a.")
  private @Nullable String operator;
  @Schema(implementation = CodedVersion.Pin.class)
  private @Nullable VersionSpec version;
  @JsonDeserialize(using = ConstraintLinksDeserializer.class)
  private @Nullable ConstraintLinks links;

  public BranchOperand() { }

  @Override
  @JsonProperty("type")
  @Schema(allowableValues = BRANCH, requiredMode = Schema.RequiredMode.REQUIRED)
  public String getType() { return BRANCH; }

  public String getSourceAcronym() { return sourceAcronym; }

  public String getSourceName() { return sourceName; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getSourceIri() { return sourceIri; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getSourceSystem() { return sourceSystem; }

  public String getTermBaseIri() { return termBaseIri; }

  public String getTermBaseLabel() { return termBaseLabel; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable Integer getTermMaxDepth() { return termMaxDepth; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable String getOperator() { return operator; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable VersionSpec getVersion() { return version; }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public @Nullable ConstraintLinks getLinks() { return links; }

  /** Reads the depth, refusing anything but a non-negative integer. */
  @JsonSetter(value = "termMaxDepth", nulls = Nulls.FAIL)
  private void readTermMaxDepth(JsonNode value) {
    if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
      throw CodedCompositionException.invalidRule("A branch depth must be zero, for unrestricted, or greater");
    }
    termMaxDepth = value.intValue();
  }

  /** Reads the operator, refusing anything but one of the three tokens, as a grouped branch entry does. */
  @JsonSetter(value = "operator", nulls = Nulls.FAIL)
  private void readOperator(JsonNode value) {
    if (!value.isTextual() || BranchOperator.fromText(value.textValue()).isEmpty()) {
      throw new IllegalArgumentException("A branch operator must be one of is-a, descendant-of or descendant-leaf");
    }
    operator = value.textValue();
  }

  /** Reads the release: a pinning mapping, or the string latest. */
  @JsonSetter(value = "version", nulls = Nulls.FAIL)
  private void readVersion(JsonNode value) {
    version = CodedVersion.read(value);
  }

  /** The same subtree as a grouped branch entry, which every terminology backend already answers. */
  public BranchValueConstraint asConstraint() {
    return BranchValueConstraint.of(termBaseIri, sourceAcronym, sourceName, termBaseLabel, termMaxDepth, sourceIri,
        version, sourceSystem, operator, links);
  }
}
