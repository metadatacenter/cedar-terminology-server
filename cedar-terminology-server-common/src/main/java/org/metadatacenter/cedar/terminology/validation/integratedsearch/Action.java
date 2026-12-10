package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import org.hibernate.validator.constraints.NotEmpty;

import jakarta.validation.constraints.Pattern;

import static org.metadatacenter.cedar.terminology.util.Constants.CEDAR_VALUE_ARRANGEMENTS_ACTIONS_REGEX;
import org.jspecify.annotations.Nullable;

/**
 * See the validation schema at cedar-model-validation-library/schema/valueConstraintsActionsFieldItemContent.json
 * for a reference on how the original schema must look like
 */
public class Action extends RejectUnknownFields {

  private @Nullable Integer to; // Optional
  @NotEmpty
  @Pattern(regexp = CEDAR_VALUE_ARRANGEMENTS_ACTIONS_REGEX) // Checks that the action is valid
  private String action;
  @NotEmpty
  private String termUri;
  @NotEmpty
  private String type;
  @NotEmpty
  private String source;
  private @Nullable String sourceUri; // Optional

  public Action() {
  }

  public @Nullable Integer getTo() {
    return to;
  }

  public String getAction() {
    return action;
  }

  public String getTermUri() {
    return termUri;
  }

  public String getType() {
    return type;
  }

  public String getSource() {
    return source;
  }

  public @Nullable String getSourceUri() {
    return sourceUri;
  }
}
