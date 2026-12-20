package org.metadatacenter.cedar.terminology.util;

import java.util.List;

/**
 * Constants of general utility.
 */
public class Constants
{
  public static final int FIRST_PAGE = 1;
  public static final int PAGE_SIZE = 500;
  public static final int LARGE_PAGE_SIZE = 5000;

  /** BioPortal API endpoints */
  public static final String DEFAULT_BP_API_BASE = "https://data.bioontology.org/";
  public static final String BP_SEARCH = "search";
  public static final String BP_PROPERTY_SEARCH = "property_search";
  public static final String BP_ONTOLOGIES = "ontologies/";
  public static final String BP_CLASSES = "classes/";
  public static final String BP_PROPERTIES = "properties/";
  public static final String BP_PROVISIONAL_CLASSES = "provisional_classes/";
  public static final String BP_PROVISIONAL_RELATIONS = "provisional_relations/";

  /** Search endpoint - Search scopes */
  public static final String BP_SEARCH_SCOPE_ALL = "all";
  public static final String BP_SEARCH_SCOPE_CLASSES = "classes";
  public static final String BP_SEARCH_SCOPE_VALUE_SETS = "value_sets";
  public static final String BP_SEARCH_SCOPE_VALUES = "values";

  /** Legacy pagination parameters (withdrawn in favor of limit/offset) */
  public static final String BP_PAGE_PARAM = "page";
  public static final String BP_PAGE_SIZE_PARAM = "pageSize";

  /** CEDAR Integrated Search - Request */
  // Legacy wrapper field; current integrated-search request bodies are flat.
  public static final String BP_INTEGRATED_SEARCH_PARAMS_FIELD = "parameterObject";
  public static final String BP_INTEGRATED_SEARCH_PARAM_VALUE_CONSTRAINTS = "valueConstraints";
  public static final String BP_INTEGRATED_SEARCH_PARAM_INPUT_TEXT = "inputText";

  /** CEDAR Integrated Retrieve - Request **/
  public static final String BP_INTEGRATED_RETRIEVE_VALUE_CONSTRAINTS = "valueConstraints";

  /** BioPortal API endpoint parameters **/
  public static final String BP_INCLUDE_ALL = "include=all";

  /** Other constants **/
  public static final String BP_VS_COLLECTIONS = BP_ONTOLOGIES;
  public static final String CEDAR_PROVISIONAL_CLASSES_ONTOLOGY = "CEDARPC";
  public static final String CEDAR_VALUE_SETS_ONTOLOGY = "CEDARVS";
  public static final String NLM_VALUE_SETS_ONTOLOGY = "NLMVS";
  public static final String CADSR_VALUE_SETS_ONTOLOGY = "CADSR-VS";
  // BioPortal VS collections
  public static final List<String> BP_VS_COLLECTIONS_READ = List.of(CEDAR_VALUE_SETS_ONTOLOGY, NLM_VALUE_SETS_ONTOLOGY, CADSR_VALUE_SETS_ONTOLOGY);
  // Creation of value sets is restricted to this VS collections
  public static final List<String> BP_VS_COLLECTIONS_WRITE = List.of(CEDAR_VALUE_SETS_ONTOLOGY);
  // Used by the values in the CADSR value sets ontology
  public static final String SKOS_IRI = "http://www.w3.org/2004/02/skos/core#";
  public static final String SKOS_NOTATION_IRI = SKOS_IRI + "notation";
  public static final String SKOS_RELATEDMATCH_IRI = SKOS_IRI + "relatedMatch";
  // Value arrangements
  public static final String CEDAR_VALUE_ARRANGEMENTS_ACTION_MOVE = "move";
  public static final String CEDAR_VALUE_ARRANGEMENTS_ACTION_DELETE = "delete";

  public static final String CEDAR_VALUE_ARRANGEMENTS_ACTIONS_REGEX =
      CEDAR_VALUE_ARRANGEMENTS_ACTION_MOVE + "|" + CEDAR_VALUE_ARRANGEMENTS_ACTION_DELETE;

  /** Resource types **/
  public static final String CEDAR_TYPE_CLASS = "OntologyClass";
  public static final String CEDAR_TYPE_VALUE = "Value";
  public static final String BP_ONTOLOGY_TYPE_VS_COLLECTION = "ontology_types/VALUE_SET_COLLECTION";
  public static final String BP_TYPE_BASE = "http://data.bioontology.org/metadata/";
  public static final String BP_TYPE_CLASS = "OntologyClass";
  public static final String BP_TYPE_PROPERTY = "OntologyProperty";
  public static final String BP_TYPE_VS = "ValueSet";
  public static final String BP_TYPE_VALUE = "Value";
  public static final String BP_TYPE_ONTOLOGY = "Ontology";
  public static final String BP_TYPE_VS_COLLECTION = "ValueSetCollection";
  public static final String BP_TYPE_RELATION = "Relation";

  /** Object Types **/
  public static final String DATATYPE_PROPERTY = "DatatypeProperty";
  public static final String OBJECT_PROPERTY = "ObjectProperty";
  public static final String ANNOTATION_PROPERTY = "AnnotationProperty";

  // PRIVATE //

  /**
   * Utility class holding static constants; prevent instantiation.
   */
  private Constants()
  {
    // This restricts instantiation
    throw new AssertionError();
  }
}
