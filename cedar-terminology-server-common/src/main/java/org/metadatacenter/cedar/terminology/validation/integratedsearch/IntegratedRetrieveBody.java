package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

@JsonIgnoreProperties(ignoreUnknown = false)
public class IntegratedRetrieveBody
{

  @Valid
  @NotNull
  private ValueConstraints valueConstraints;
  /** How many results to return. */
  private Integer limit;
  /** How many results to skip. */
  private Integer offset;

  public IntegratedRetrieveBody() { }

  public ValueConstraints getValueConstraints() {
    return valueConstraints;
  }

  public Integer getLimit() {
    return limit;
  }

  public Integer getOffset() {
    return offset;
  }

}