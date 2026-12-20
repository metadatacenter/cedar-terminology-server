package org.metadatacenter.cedar.terminology.resources.bioportal.swaggermodel;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.CodedOperand;
import org.metadatacenter.terms.paging.PageLimits;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for the request body of the integrated-search endpoint:
 * required {@code valueConstraints}, optional {@code inputText}, and optional {@code limit}/{@code offset}.
 */
@Schema(name = "IntegratedSearchRequestBody", description = "Object that encapsulates the information needed to " +
    "run the integrated-search query.",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public class IntegratedSearchRequestBody {

  @Schema(description = "The value constraints field specification. Based on CEDAR's '_valueConstraints' " +
      "field.", requiredMode = Schema.RequiredMode.REQUIRED)
  private @Nullable ValueConstraints valueConstraints;

  @Schema(description = "The user-supplied initial characters used to filter the conforming values.")
  private @Nullable String inputText;

  @Schema(description = "How many results to return, from 1 to " + PageLimits.MAX_LIMIT + ". Defaults to "
      + PageLimits.DEFAULT_LIMIT + ". A larger limit is refused with 400.",
      minimum = "1", maximum = "500", defaultValue = "100")
  private @Nullable Integer limit;

  @Schema(description = "How many results to skip. Defaults to 0. The answer carries no paging links: ask for "
      + "the next page by sending the next offset.",
      minimum = "0", defaultValue = "0")
  private @Nullable Integer offset;

  public @Nullable ValueConstraints getValueConstraints() {
    return valueConstraints;
  }

  public void setValueConstraints(ValueConstraints valueConstraints) {
    this.valueConstraints = valueConstraints;
  }

  public @Nullable String getInputText() {
    return inputText;
  }

  public void setInputText(String inputText) {
    this.inputText = inputText;
  }

  public @Nullable Integer getLimit() {
    return limit;
  }

  public void setLimit(Integer limit) {
    this.limit = limit;
  }

  public @Nullable Integer getOffset() {
    return offset;
  }

  public void setOffset(Integer offset) {
    this.offset = offset;
  }

  @Schema(name = "IntegratedSearchValueConstraints")
  public static class ValueConstraints {

    @ArraySchema(arraySchema = @Schema(description = "List of ontology classes used to constrain the values. Required in a "
        + "grouped rule. A composed rule, which states values instead, leaves it out or states it empty."))
    private @Nullable List<ConstraintClass> classes;

    @ArraySchema(arraySchema = @Schema(description = "List of ontologies used to constrain the values. Required in a "
        + "grouped rule. A composed rule, which states values instead, leaves it out or states it empty."))
    private @Nullable List<ConstraintOntology> ontologies;

    @ArraySchema(arraySchema = @Schema(description = "List of ontology branches used to constrain the values. Required in a "
        + "grouped rule. A composed rule, which states values instead, leaves it out or states it empty."))
    private @Nullable List<ConstraintBranch> branches;

    @ArraySchema(arraySchema = @Schema(description = "List of value sets used to constrain the values. Required in a "
        + "grouped rule. A composed rule, which states values instead, leaves it out or states it empty."))
    private @Nullable List<ConstraintValueSet> valueSets;

    @ArraySchema(arraySchema = @Schema(description = "List of actions applied to the value constraints. A composed "
        + "rule states none."))
    private @Nullable List<ConstraintAction> actions;

    @ArraySchema(arraySchema = @Schema(description = "The operands of a composed rule, which admits the union of "
        + "what they admit. Stated in place of the grouped lists, never beside a non-empty one. An operand of an "
        + "unknown type is refused with 400 and the reason unsupported-operator."),
        schema = @Schema(implementation = CodedOperand.class), minItems = 1)
    private @Nullable List<CodedOperand> values;

    @ArraySchema(arraySchema = @Schema(description = "The operands whose terms a composed rule removes from what its "
        + "values admit. Requires values."), schema = @Schema(implementation = CodedOperand.class), minItems = 1)
    private @Nullable List<CodedOperand> exclude;

    @Schema(description = "Whether the field admits inactive terms, such as obsolete or deprecated ones. When "
        + "false or absent, a term its source marks obsolete is left out. Must be a Boolean.", defaultValue = "false")
    private @Nullable Boolean includeInactive;

    public @Nullable List<ConstraintClass> getClasses() {
      return classes;
    }

    public void setClasses(List<ConstraintClass> classes) {
      this.classes = classes;
    }

    public @Nullable List<ConstraintOntology> getOntologies() {
      return ontologies;
    }

    public void setOntologies(List<ConstraintOntology> ontologies) {
      this.ontologies = ontologies;
    }

    public @Nullable List<ConstraintBranch> getBranches() {
      return branches;
    }

    public void setBranches(List<ConstraintBranch> branches) {
      this.branches = branches;
    }

    public @Nullable List<ConstraintValueSet> getValueSets() {
      return valueSets;
    }

    public void setValueSets(List<ConstraintValueSet> valueSets) {
      this.valueSets = valueSets;
    }

    public @Nullable List<ConstraintAction> getActions() {
      return actions;
    }

    public void setActions(List<ConstraintAction> actions) {
      this.actions = actions;
    }

    public @Nullable List<CodedOperand> getValues() {
      return values;
    }

    public void setValues(List<CodedOperand> values) {
      this.values = values;
    }

    public @Nullable List<CodedOperand> getExclude() {
      return exclude;
    }

    public void setExclude(List<CodedOperand> exclude) {
      this.exclude = exclude;
    }

    public @Nullable Boolean getIncludeInactive() {
      return includeInactive;
    }

    public void setIncludeInactive(Boolean includeInactive) {
      this.includeInactive = includeInactive;
    }
  }

  @Schema(name = "IntegratedSearchConstraintClass")
  public static class ConstraintClass {

    @Schema(description = "Class URI.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String uri;

    @Schema(description = "Preferred label of the class.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String prefLabel;

    @Schema(description = "Type of the class.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String type;

    @Schema(description = "Source of the class.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String source;

    public @Nullable String getUri() {
      return uri;
    }

    public void setUri(String uri) {
      this.uri = uri;
    }

    public @Nullable String getPrefLabel() {
      return prefLabel;
    }

    public void setPrefLabel(String prefLabel) {
      this.prefLabel = prefLabel;
    }

    public @Nullable String getType() {
      return type;
    }

    public void setType(String type) {
      this.type = type;
    }

    public @Nullable String getSource() {
      return source;
    }

    public void setSource(String source) {
      this.source = source;
    }
  }

  @Schema(name = "IntegratedSearchConstraintOntology")
  public static class ConstraintOntology {

    @Schema(description = "Ontology acronym.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String acronym;

    public @Nullable String getAcronym() {
      return acronym;
    }

    public void setAcronym(String acronym) {
      this.acronym = acronym;
    }
  }

  @Schema(name = "IntegratedSearchConstraintBranch")
  public static class ConstraintBranch {

    @Schema(description = "Branch URI.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String uri;

    @Schema(description = "Ontology acronym.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String acronym;

    @Schema(description = "Which terms of the subtree the branch admits: is-a admits the branch class and every "
        + "class below it, descendant-of every class below it, and descendant-leaf the classes below it that have no "
        + "subclasses. Absent means is-a; any other value is refused with 400.",
        allowableValues = {"is-a", "descendant-of", "descendant-leaf"}, defaultValue = "is-a")
    private @Nullable String operator;

    @Schema(description = "How many levels below the branch class the branch reaches. Absent or 0 means every level.",
        minimum = "0")
    private @Nullable Integer maxDepth;

    public @Nullable String getUri() {
      return uri;
    }

    public void setUri(String uri) {
      this.uri = uri;
    }

    public @Nullable String getAcronym() {
      return acronym;
    }

    public void setAcronym(String acronym) {
      this.acronym = acronym;
    }

    public @Nullable String getOperator() {
      return operator;
    }

    public void setOperator(String operator) {
      this.operator = operator;
    }

    public @Nullable Integer getMaxDepth() {
      return maxDepth;
    }

    public void setMaxDepth(Integer maxDepth) {
      this.maxDepth = maxDepth;
    }
  }

  @Schema(name = "IntegratedSearchConstraintValueSet")
  public static class ConstraintValueSet {

    @Schema(description = "Value set URI.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String uri;

    @Schema(description = "Value set collection.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String vsCollection;

    public @Nullable String getUri() {
      return uri;
    }

    public void setUri(String uri) {
      this.uri = uri;
    }

    public @Nullable String getVsCollection() {
      return vsCollection;
    }

    public void setVsCollection(String vsCollection) {
      this.vsCollection = vsCollection;
    }
  }

  @Schema(name = "IntegratedSearchConstraintAction")
  public static class ConstraintAction {

    @Schema(description = "Action to be applied.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String action;

    @Schema(description = "Term URI the action applies to.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String termUri;

    @Schema(description = "Type of the term.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String type;

    @Schema(description = "Source of the term.", requiredMode = Schema.RequiredMode.REQUIRED)
    private @Nullable String source;

    public @Nullable String getAction() {
      return action;
    }

    public void setAction(String action) {
      this.action = action;
    }

    public @Nullable String getTermUri() {
      return termUri;
    }

    public void setTermUri(String termUri) {
      this.termUri = termUri;
    }

    public @Nullable String getType() {
      return type;
    }

    public void setType(String type) {
      this.type = type;
    }

    public @Nullable String getSource() {
      return source;
    }

    public void setSource(String source) {
      this.source = source;
    }
  }
}
