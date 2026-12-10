package org.metadatacenter.terms.search;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.metadatacenter.artifacts.model.core.fields.constraints.ConstraintLinks;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/** CEDAR constraint identity plus provider-independent public links. */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public record ResourceDescription(Reference constraint, @Nullable ConstraintLinks links) {
  @JsonInclude(JsonInclude.Include.NON_NULL)
  @Schema(name = "ConstraintReference", additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record Reference(
      @Schema(allowableValues = {"class", "branch", "ontology", "valueSet", "property"}) String type,
      String sourceSystem, String sourceAcronym, @Nullable String sourceIri,
      @Nullable String termIri, @Nullable String termBaseIri, SearchResponse.@Nullable VersionInfo version) {}

}
