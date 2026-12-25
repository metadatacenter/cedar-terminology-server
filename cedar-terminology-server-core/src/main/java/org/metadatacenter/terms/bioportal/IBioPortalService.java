package org.metadatacenter.terms.bioportal;

import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.*;

import java.io.IOException;
import java.util.List;
import org.jspecify.annotations.Nullable;

public interface IBioPortalService {

  /**
   * Search
   **/

  BpPagedResults<BpClass> search(String q, List<String> scope, List<String> sources, boolean suggest, @Nullable String source,
                                 @Nullable String subtreeRootId, int maxDepth, int page, int pageSize, boolean displayContext,
                                 boolean displayLinks, String apiKey) throws IOException;

  BpPagedResults<BpProperty> propertySearch(String q, List<String> sources, boolean exactMatch, boolean
      requireDefinitions, int page, int pageSize, boolean displayContext, boolean displayLinks, String apiKey) throws
      IOException;

  /**
   * Ontologies
   **/

  BpOntology findBpOntologyById(String id, String apiKey) throws IOException;

  BpOntologySubmission getOntologyLatestSubmission(@Nullable String id, String apiKey) throws IOException;

  List<BpOntology> findAllOntologies(String apiKey) throws IOException;

  BpOntologyMetrics findOntologyMetrics(String id, String apiKey) throws IOException;

  /** The metrics of every ontology, in one request. BioPortal takes about 20 seconds to answer it. */
  List<BpOntologyMetrics> findAllOntologyMetrics(String apiKey) throws IOException;

  List<BpOntologyCategory> findOntologyCategories(@Nullable String id, String apiKey) throws IOException;

  /** Every category BioPortal sorts its ontologies into. */
  List<BpOntologyCategory> findAllCategories(String apiKey) throws IOException;

  List<BpClass> getRootClasses(String ontologyId, String apiKey) throws IOException;

  List<BpProperty> getRootProperties(String ontologyId, String apiKey) throws IOException;

  /**
   * Classes
   **/

  BpClass findBpClassById(String id, String ontology, String apiKey) throws IOException;

  BpPagedResults<BpClass> findAllClassesInOntology(String ontology, int page, int pageSize, String apiKey) throws
      IOException;

  List<BpTreeNode> getClassTree(String id, String ontology, String apiKey) throws IOException;

  BpPagedResults<BpClass> findValueSetsByValueSetCollection(String vsCollection, int page, int pageSize, String
      apiKey) throws IOException;

  BpPagedResults<BpClass> findValuesByValueSet(String vsId, String vsCollection, int page, int pageSize, String
      apiKey) throws IOException;

  BpPagedResults<BpClass> getClassChildren(String id, String ontology, int page, int pageSize, String apiKey) throws
      IOException;

  BpPagedResults<BpClass> getClassDescendants(String id, String ontology, int page, int pageSize, String apiKey)
      throws IOException;

  List<BpClass> getClassParents(String id, String ontology, String apiKey) throws IOException;

  /**
   * Provisional Classes
   **/

  BpProvisionalClass findBpProvisionalClassById(String id, String apiKey) throws IOException;

  BpPagedResults<BpProvisionalClass> findAllProvisionalClasses(@Nullable String ontology, int page, int pageSize, String
      apiKey) throws IOException;

  /**
   * Provisional Relations
   **/

  BpProvisionalRelation findProvisionalRelationById(String id, String apiKey) throws IOException;

  /**
   * Properties
   */

  BpProperty findBpPropertyById(String id, String ontology, String apiKey) throws IOException;

  List<BpProperty> findAllPropertiesInOntology(String ontology, String apiKey) throws IOException;

  List<BpTreeNode> getPropertyTree(String id, String ontology, String apiKey) throws IOException;

  List<BpProperty> getPropertyChildren(String id, String ontology, String apiKey) throws
      IOException;

  List<BpProperty> getPropertyDescendants(String id, String ontology, String apiKey)
      throws IOException;

  List<BpProperty> getPropertyParents(String id, String ontology, String apiKey) throws IOException;

}
