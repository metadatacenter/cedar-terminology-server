package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.Nullable;

@JsonIgnoreProperties(ignoreUnknown = false)
public class IntegratedSearchBody {

  @Valid
  @NotNull
  private ValueConstraints valueConstraints;
  private @Nullable String inputText;
  /** How many results to return. */
  private @Nullable Integer limit;
  /** How many results to skip. */
  private @Nullable Integer offset;

  public IntegratedSearchBody() { }

  public ValueConstraints getValueConstraints() {
    return valueConstraints;
  }

  public @Nullable String getInputText() {
    return inputText;
  }

  public @Nullable Integer getLimit() {
    return limit;
  }

  public @Nullable Integer getOffset() {
    return offset;
  }

}