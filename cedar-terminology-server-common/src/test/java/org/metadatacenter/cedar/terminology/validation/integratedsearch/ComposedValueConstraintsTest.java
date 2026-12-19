package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintFailure;

import java.util.List;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

/**
 * How a composed coded constraint is read: every operand type the server evaluates, and a refusal with the
 * artifact library's reason for everything else. A refusal is never a silent reading that admits more terms.
 */
class ComposedValueConstraintsTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  /** The HTTP mapper ignores unknown properties; the wire model must refuse them all the same. */
  private static final ObjectMapper PERMISSIVE = new ObjectMapper()
      .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
  private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

  private static final String VC = "https://repo.metadatacenter.org/value-constraints/";
  private static final String BRANCH = "{'type':'branch','sourceAcronym':'CL','sourceName':'Cell Ontology',"
      + "'termBaseIri':'http://purl.obolibrary.org/obo/CL_0000066','termBaseLabel':'epithelial cell',"
      + "'termMaxDepth':0}";
  private static final String CLASS = "{'type':'class','sourceAcronym':'CL',"
      + "'termIri':'http://purl.obolibrary.org/obo/CL_0000540','termType':'class','termLabel':'neuron'}";
  private static final String ONTOLOGY = "{'type':'ontology','sourceAcronym':'CL','sourceName':'Cell Ontology'}";
  private static final String REFERENCE = "{'type':'reference','id':'" + VC + "a','version':'2.0.0'}";

  private static String json(String text) {
    return text.replace('\'', '"');
  }

  private static ValueConstraints read(String text) throws Exception {
    return JSON.readValue(json(text), ValueConstraints.class);
  }

  private static ValueConstraintFailure refusal(String text) {
    Exception thrown = assertThrows(Exception.class, () -> PERMISSIVE.readValue(json(text), ValueConstraints.class));
    CodedCompositionException refusal = CodedCompositionException.find(thrown);
    assertNotNull(refusal, () -> "no composition refusal for " + text + ": " + thrown);
    return refusal.failure();
  }

  @Test
  void theContractFragmentReadsAsAnIntersectionAClassAndAnExcludedReference() throws Exception {
    ValueConstraints constraints = read("{'values':[{'type':'intersection','of':[" + BRANCH + "," + REFERENCE
        + "]}," + CLASS + "],'exclude':[{'type':'reference','id':'" + VC + "b','version':'1.1.0'}]}");
    assertTrue(constraints.isComposed());
    assertTrue(VALIDATOR.validate(constraints).isEmpty(), "a composed rule needs no grouped list");
    assertEquals(List.of(), constraints.getOntologies());
    assertEquals(List.of(), constraints.getBranches());
    assertEquals(List.of(), constraints.getValueSets());
    assertEquals(List.of(), constraints.getClasses());
    IntersectionOperand intersection = (IntersectionOperand) constraints.getValues().get(0);
    assertEquals(CodedOperand.INTERSECTION, intersection.getType());
    assertEquals(intersection.getOf(), intersection.atoms());
    BranchOperand branch = (BranchOperand) intersection.getOf().get(0);
    assertEquals(0, branch.getTermMaxDepth());
    assertNull(branch.getOperator());
    ReferenceOperand reference = (ReferenceOperand) intersection.getOf().get(1);
    assertEquals(VC + "a@2.0.0", reference.label());
    assertNull(reference.getResolved());
    ClassOperand neuron = (ClassOperand) constraints.getValues().get(1);
    assertEquals(List.of(neuron), neuron.atoms());
    assertEquals("http://purl.obolibrary.org/obo/CL_0000540", neuron.getTermIri());
    assertEquals(VC + "b", ((ReferenceOperand) constraints.getExclude().get(0)).getId());
    assertEquals("1.1.0", ((ReferenceOperand) constraints.getExclude().get(0)).getVersion());
  }

  @Test
  void eachAtomicOperandReadsAsTheGroupedEntryTheBackendsAnswer() throws Exception {
    ValueConstraints constraints = read("{'values':["
        + "{'type':'class','sourceAcronym':'CL','sourceIri':'http://purl.obolibrary.org/obo/cl.owl',"
        + "'sourceSystem':'bioportal','termIri':'urn:t:1','termType':'value','termLabel':'one',"
        + "'termDisplayLabel':'One','version':{'id':'v1'},'links':{'landingPage':'https://example.org/one'}},"
        + "{'type':'branch','sourceAcronym':'CL','sourceName':'Cell','sourceIri':'urn:cl','sourceSystem':'bioportal',"
        + "'termBaseIri':'urn:t:root','termBaseLabel':'root','termMaxDepth':2,'operator':'descendant-leaf',"
        + "'version':'latest','links':{'icon':'https://example.org/icon.svg'}},"
        + "{'type':'ontology','sourceAcronym':'CL','sourceName':'Cell','sourceUri':'https://data.bioontology.org/ontologies/CL',"
        + "'sourceIri':'urn:cl','sourceSystem':'bioportal','termCount':7,'version':{'id':'v2'},"
        + "'links':{'landingPage':'https://example.org/cl'}}]}");

    ClassOperand classOperand = (ClassOperand) constraints.getValues().get(0);
    ClassValueConstraint asClass = classOperand.asConstraint();
    assertEquals("urn:t:1", asClass.getUri());
    assertEquals("one", asClass.getPrefLabel());
    assertEquals("One", asClass.getLabel());
    assertEquals("Value", asClass.getType());
    assertEquals("CL", asClass.getSource());
    assertEquals("http://purl.obolibrary.org/obo/cl.owl", asClass.getIri());
    assertEquals("bioportal", asClass.getSourceSystem());
    assertEquals("v1", asClass.getVersion());
    assertEquals("https://example.org/one", requireNonNull(asClass.getLinks()).landingPage());
    assertEquals("value", classOperand.getTermType());
    assertEquals("One", classOperand.getTermDisplayLabel());
    assertEquals("urn:t:1", classOperand.getTermIri());
    assertEquals("one", classOperand.getTermLabel());
    assertEquals("CL", classOperand.getSourceAcronym());
    assertNotNull(classOperand.getSourceIri());
    assertNotNull(classOperand.getSourceSystem());
    assertNotNull(classOperand.getVersion());
    assertNotNull(classOperand.getLinks());

    BranchOperand branchOperand = (BranchOperand) constraints.getValues().get(1);
    BranchValueConstraint asBranch = branchOperand.asConstraint();
    assertEquals("urn:t:root", asBranch.getUri());
    assertEquals("CL", asBranch.getAcronym());
    assertEquals("Cell", asBranch.getSource());
    assertEquals("root", asBranch.getName());
    assertEquals(2, asBranch.getMaxDepth());
    assertEquals("descendant-leaf", asBranch.effectiveOperator());
    assertEquals("urn:cl", asBranch.getIri());
    assertNull(asBranch.getVersion(), "the literal latest selects the current release");
    assertEquals("https://example.org/icon.svg", requireNonNull(asBranch.getLinks()).icon());
    assertEquals("Cell", branchOperand.getSourceName());
    assertEquals("root", branchOperand.getTermBaseLabel());
    assertEquals("urn:t:root", branchOperand.getTermBaseIri());
    assertEquals("CL", branchOperand.getSourceAcronym());
    assertEquals("descendant-leaf", branchOperand.getOperator());
    assertNotNull(branchOperand.getSourceIri());
    assertNotNull(branchOperand.getSourceSystem());
    assertNull(branchOperand.getVersion());
    assertNotNull(branchOperand.getLinks());

    OntologyOperand ontologyOperand = (OntologyOperand) constraints.getValues().get(2);
    OntologyValueConstraint asOntology = ontologyOperand.asConstraint();
    assertEquals("CL", asOntology.getAcronym());
    assertEquals("Cell", asOntology.getName());
    assertEquals("https://data.bioontology.org/ontologies/CL", asOntology.getUri());
    assertEquals(7, asOntology.getNumTerms());
    assertEquals("urn:cl", asOntology.getIri());
    assertEquals("v2", asOntology.getVersion());
    assertEquals("bioportal", asOntology.getSourceSystem());
    assertEquals(java.util.Set.of(), asOntology.getExclusions());
    assertNotNull(asOntology.getLinks());
    assertEquals("Cell", ontologyOperand.getSourceName());
    assertEquals(7, ontologyOperand.getTermCount());
    assertNotNull(ontologyOperand.getSourceUri());
    assertNotNull(ontologyOperand.getSourceIri());
    assertNotNull(ontologyOperand.getSourceSystem());
    assertNotNull(ontologyOperand.getVersion());
    assertNotNull(ontologyOperand.getLinks());
    assertEquals("CL", ontologyOperand.getSourceAcronym());
  }

  @Test
  void aResolvedReferenceCarriesItsOwnRulesAndFlag() throws Exception {
    ValueConstraints constraints = read("{'includeInactive':true,'values':[{'type':'reference','id':'" + VC + "a',"
        + "'version':'1.0.0','resolved':{'includeInactive':false,'values':[" + BRANCH + "],'exclude':[" + CLASS
        + "]}}]}");
    assertTrue(constraints.isIncludeInactive());
    ResolvedRules rules = requireNonNull(((ReferenceOperand) constraints.getValues().get(0)).getResolved());
    assertFalse(rules.isIncludeInactive());
    assertEquals(CodedOperand.BRANCH, rules.getValues().get(0).getType());
    assertEquals(CodedOperand.CLASS, rules.getExclude().get(0).getType());
    ResolvedRules bare = requireNonNull(((ReferenceOperand) read("{'values':[{'type':'reference','id':'" + VC + "a',"
        + "'version':'1.0.0','resolved':{'values':[" + CLASS + "]}}]}").getValues().get(0)).getResolved());
    assertFalse(bare.isIncludeInactive(), "an absent flag admits no inactive term");
    assertEquals(List.of(), bare.getExclude());
  }

  @Test
  void aComposedRuleRoundTripsThroughItsOwnWriter() throws Exception {
    String text = "{'values':[{'type':'intersection','of':[" + BRANCH + "," + ONTOLOGY + "]},{'type':'reference',"
        + "'id':'" + VC + "a','version':'1.0.0','resolved':{'includeInactive':true,'values':[" + CLASS + "],"
        + "'exclude':[" + CLASS + "]}}],'exclude':[" + CLASS + "]}";
    ValueConstraints first = read(text);
    ValueConstraints second = JSON.readValue(JSON.writeValueAsString(first), ValueConstraints.class);
    assertEquals(JSON.valueToTree(first), JSON.valueToTree(second));
    assertEquals(2, second.getValues().size());
    assertEquals(1, second.getExclude().size());
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{'values':[{'type':'union','of':[]}]}",
      "{'values':[{'sourceAcronym':'CL'}]}",
      "{'values':[{'type':7}]}",
      "{'values':[" + CLASS + "],'exclude':[{'type':'complement'}]}",
      "{'values':[{'type':'intersection','of':[" + BRANCH + ",{'type':'not'}]}]}",
      "{'values':[{'type':'intersection','of':[" + BRANCH + ",{'type':'intersection','of':[" + CLASS + "," + CLASS
          + "]}]}]}",
      "{'values':[{'type':'reference','id':'" + VC + "a','version':'1.0.0','resolved':{'values':[{'type':'xor'}]}}]}",
      "{'values':[{'type':'reference','id':'" + VC + "a','version':'1.0.0','resolved':{'values':[" + CLASS + "],"
          + "'exclude':[{'type':'minus'}]}}]}"})
  void anOperatorTheServerDoesNotEvaluateIsRefusedRatherThanReadAsAUnion(String text) {
    assertEquals(ValueConstraintFailure.UNSUPPORTED_OPERATOR, refusal(text));
  }

  @Test
  void aClassReadDirectlyRefusesAnotherType() {
    Exception thrown = assertThrows(Exception.class, () -> JSON.readValue(json(BRANCH), ClassOperand.class));
    assertEquals(ValueConstraintFailure.UNSUPPORTED_OPERATOR, requireNonNull(CodedCompositionException.find(thrown)).failure());
    assertThrows(Exception.class, () -> JSON.readValue(json(CLASS.replace("'class'", "7")), ClassOperand.class));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{'values':[" + CLASS + "],'ontologies':[" + "{'acronym':'CL'}]}",
      "{'ontologies':[{'acronym':'CL'}],'values':[" + CLASS + "]}",
      "{'branches':[{'acronym':'CL','uri':'urn:root'}],'exclude':[" + CLASS + "],'values':[" + CLASS + "]}",
      "{'values':[" + CLASS + "],'classes':[{'uri':'urn:a','prefLabel':'a','type':'OntologyClass','source':'CL'}]}",
      "{'values':[" + CLASS + "],'valueSets':[{'uri':'urn:vs','vsCollection':'VS'}]}",
      "{'values':[" + CLASS + "],'actions':[{'action':'delete','termUri':'urn:a','type':'OntologyClass','source':'CL'}]}",
      "{'exclude':[" + CLASS + "]}",
      "{'ontologies':[],'branches':[],'valueSets':[],'classes':[],'exclude':[" + CLASS + "]}",
      "{'values':[{'type':'reference','id':'" + VC + "a','version':'1.0.0','resolved':{'includeInactive':true}}]}",
      "{'values':[" + CLASS + "],'exclude':[{'type':'intersection','of':[" + CLASS + ",{'type':'reference','id':'"
          + VC + "a','version':'1.0.0','resolved':{'exclude':[" + CLASS + "]}}]}]}",
      "{'values':[{'type':'ontology','sourceAcronym':'CL','sourceName':'Cell','exclusions':['urn:a']}]}"})
  void composedOperandsNeverShareAnObjectWithGroupedEntriesOrStandAlone(String text) {
    assertEquals(ValueConstraintFailure.MALFORMED_SNAPSHOT, refusal(text));
  }

  @Test
  void emptyGroupedListsBesideComposedOperandsSayNothingAndAreAccepted() throws Exception {
    ValueConstraints constraints = read("{'ontologies':[],'branches':[],'valueSets':[],'classes':[],'actions':[],"
        + "'values':[" + CLASS + "]}");
    assertTrue(constraints.isComposed());
    assertEquals(1, constraints.getValues().size());
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{'values':[]}",
      "{'values':[" + CLASS + "],'exclude':[]}",
      "{'values':[{'type':'intersection','of':[" + CLASS + "]}]}",
      "{'values':[{'type':'branch','sourceAcronym':'CL','sourceName':'Cell','termBaseIri':'urn:r',"
          + "'termBaseLabel':'r','termMaxDepth':-1}]}",
      "{'values':[{'type':'branch','sourceAcronym':'CL','sourceName':'Cell','termBaseIri':'urn:r',"
          + "'termBaseLabel':'r','termMaxDepth':1.5}]}",
      "{'values':[7]}"})
  void anIncompleteRuleIsRefusedAsInvalid(String text) {
    assertEquals(ValueConstraintFailure.INVALID_RULE, refusal(text));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{'values':[{'type':'reference','id':7,'version':'1.0.0'}]}",
      "{'values':[{'type':'reference','id':'not an iri','version':'1.0.0'}]}",
      "{'values':[{'type':'reference','id':'" + VC + "a','version':'latest'}]}",
      "{'values':[{'type':'reference','id':'" + VC + "a','version':1}]}"})
  void aMalformedReferenceIsRefused(String text) {
    assertEquals(ValueConstraintFailure.MALFORMED_REFERENCE, refusal(text));
  }

  @Test
  void aReferenceMustIdentifyAValueConstraintRevision() {
    assertEquals(ValueConstraintFailure.WRONG_REFERENCE_KIND,
        refusal("{'values':[{'type':'reference','id':'https://repo.metadatacenter.org/templates/a','version':'1.0.0'}]}"));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{'values':[{'type':'class','sourceAcronym':'CL','termIri':'urn:a','termType':'OntologyClass','termLabel':'a'}]}",
      "{'values':[{'type':'class','sourceAcronym':'CL','termIri':'urn:a','termType':'class','termLabel':'a',"
          + "'version':'v1'}]}",
      "{'values':[{'type':'class','sourceAcronym':'CL','termIri':'urn:a','termType':'class','termLabel':'a',"
          + "'version':null}]}",
      "{'values':[{'type':'branch','sourceAcronym':'CL','sourceName':'Cell','termBaseIri':'urn:r',"
          + "'termBaseLabel':'r','operator':'descendent-of'}]}",
      "{'values':[{'type':'class','sourceAcronym':'CL','termIri':'urn:a','termType':'class','termLabel':'a',"
          + "'futureKey':1}]}",
      "{'values':[{'type':'intersection','of':[" + CLASS + "," + CLASS + "],'futureKey':1}]}",
      "{'values':[{'type':'reference','id':'" + VC + "a','version':'1.0.0','resolved':{'values':[" + CLASS + "],"
          + "'includeInactive':'true'}}]}",
      "{'values':[{'type':'reference','id':'" + VC + "a','version':'1.0.0','resolved':{'values':[" + CLASS + "],"
          + "'futureKey':1}}]}",
      "{'values':[null]}",
      "{'values':[{'type':'class','sourceAcronym':'CL','termIri':'urn:a','termType':'class','termLabel':'a',"
          + "'version':{'id':'v1','future':'x'}}]}",
      "{'values':[{'type':'class','sourceAcronym':'CL','termIri':'urn:a','termType':'class','termLabel':'a',"
          + "'version':{'id':' '}}]}",
      "{'values':[{'type':'class','sourceAcronym':'CL','termIri':'urn:a','termType':'class','termLabel':'a',"
          + "'version':{'id':'v1','effectiveDate':1}}]}",
      "{'values':[{'type':'class','sourceAcronym':'CL','termIri':'urn:a','termType':7,'termLabel':'a'}]}"})
  void aMalformedOperandIsRefused(String text) {
    assertThrows(Exception.class, () -> PERMISSIVE.readValue(json(text), ValueConstraints.class));
  }

  @Test
  void aGroupedRuleNamesEveryListAndAComposedRuleNeedsNone() throws Exception {
    assertFalse(read("{}").isComposed());
    assertEquals(1, VALIDATOR.validate(read("{'ontologies':[],'branches':[],'valueSets':[]}")).size());
    assertTrue(VALIDATOR.validate(read("{'ontologies':[],'branches':[],'valueSets':[],'classes':[]}")).isEmpty());
    assertEquals(List.of(), read("{'ontologies':[],'branches':[],'valueSets':[],'classes':[]}").getValues());
    assertEquals(List.of(), read("{'ontologies':[],'branches':[],'valueSets':[],'classes':[]}").getExclude());
    assertTrue(VALIDATOR.validate(read("{'values':[" + CLASS + "]}")).isEmpty());
    assertFalse(VALIDATOR.validate(read("{}")).isEmpty());
  }

  @Test
  void requiredOperandKeysAreValidatedLikeGroupedEntries() throws Exception {
    assertFalse(VALIDATOR.validate(read("{'values':[{'type':'class','sourceAcronym':'CL','termType':'class',"
        + "'termLabel':'a'}]}")).isEmpty(), "a class without its IRI");
    assertFalse(VALIDATOR.validate(read("{'values':[{'type':'branch','sourceAcronym':'CL','termBaseIri':'urn:r',"
        + "'termBaseLabel':'r'}]}")).isEmpty(), "a branch without its source name");
    assertFalse(VALIDATOR.validate(read("{'values':[{'type':'reference','id':'" + VC + "a','version':'1.0.0',"
        + "'resolved':{'values':[{'type':'ontology','sourceName':'Cell'}]}}]}")).isEmpty(),
        "a resolved ontology without its acronym");
    assertFalse(VALIDATOR.validate(read("{'values':[{'type':'intersection','of':[" + CLASS
        + ",{'type':'class','sourceAcronym':'CL','termIri':'urn:a','termType':'class'}]}]}")).isEmpty(),
        "an intersection operand without its label");
  }

  @Test
  void aPinnedReleaseKeepsItsWholeMapping() throws Exception {
    ClassOperand pinned = (ClassOperand) read("{'values':[{'type':'class','sourceAcronym':'CL','termIri':'urn:a',"
        + "'termType':'class','termLabel':'a','version':{'id':'v1','effectiveDate':'2026-01-01',"
        + "'declaredVersion':null}}]}").getValues().get(0);
    assertEquals("v1", requireNonNull(pinned.getVersion()).id());
    assertEquals("2026-01-01", pinned.getVersion().effectiveDate().orElseThrow());
    assertTrue(pinned.getVersion().declaredVersion().isEmpty());
  }

  @Test
  void findWalksTheCauseChainAndStopsAtItsEnd() {
    CodedCompositionException refusal = CodedCompositionException.unsupportedOperator("no");
    assertSame(refusal, CodedCompositionException.find(new RuntimeException(new IllegalStateException(refusal))));
    assertNull(CodedCompositionException.find(new RuntimeException("plain")));
    assertNull(CodedCompositionException.find(null));
  }
}
