package org.metadatacenter.terms.util;

import java.util.Locale;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ClassValueConstraint;
import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.*;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.metadatacenter.cedar.terminology.util.Constants.*;
import static org.metadatacenter.util.json.JsonMapper.TOLERANT_MAPPER;
import org.jspecify.annotations.Nullable;

public class ObjectConverter {

  public static List<BpTreeNode> toBpTreeNodeList(JsonNode nodes) {
    List<BpTreeNode> treeNodes = new ArrayList<>();
    for (JsonNode node : nodes) {
      treeNodes.add(TOLERANT_MAPPER.convertValue(node, BpTreeNode.class));
    }
    return treeNodes;
  }

  /**
   * From BioPortal objects to Terminology Server objects
   **/

  public static Ontology toOntology(BpOntology o) {
    // Note that some BioPortal ontologies have the "flat" parameter set to null. In those cases isFlat will be set to false
    boolean isFlat = o.getIsFlat()? true : false;
    return new Ontology(o.getAcronym(), o.getId(), o.getName(), isFlat, null);
  }

  public static OntologyClass toOntologyClass(BpProvisionalClass pc) {
    boolean provisional = true;
    List<Relation> relations = new ArrayList<>();
    if (pc.getRelations() != null) {
      for (BpProvisionalRelation pr : pc.getRelations()) {
        relations.add(toRelation(pr));
      }
    }
    // We don't know if the provisional class has any children
    Boolean hasChildren = null;
    return new OntologyClass(Util.getShortIdentifier(pc.getId()), pc.getId(), pc.getLabel(), pc.getCreator(), pc
        .getOntology(), pc.getDefinition(),
        pc.getSynonym(), pc.getSubclassOf(), relations, provisional, pc.getCreated(), hasChildren);
  }

  public static OntologyClass toOntologyClass(BpClass c) {
    String notation = null;
    if (c.getProperties() != null && c.getProperties().containsKey(SKOS_NOTATION_IRI)
        && !c.getProperties().get(SKOS_NOTATION_IRI).isEmpty()) {
      notation = c.getProperties().get(SKOS_NOTATION_IRI).get(0);
    }
    OntologyClass converted = new OntologyClass(Util.getShortIdentifier(c.getId()), c.getId(), c.getPrefLabel(),
        notation, null, Util.linkedOntology(c.getLinks(), c.getId()), toListOfString(c.getDefinition()),
        c.getSynonym(), null, null, c.isProvisional(), null, c.getHasChildren());
    converted.setObsolete(c.isObsolete());
    return converted;
  }

  public static Relation toRelation(BpProvisionalRelation pr) {
    return new Relation(Util.getShortIdentifier(pr.getId()), pr.getId(), pr.getSource(), pr.getRelationType(), pr
        .getTargetClassId(),
        pr.getTargetClassOntology(), pr.getCreated(), pr.getCreator());
  }

  public static OntologyProperty toOntologyProperty(BpProperty p) {
    String ontology = Util.linkedOntology(p.getLinks(), p.getId());
    // Note that for null lists, we return an empty list
    return new OntologyProperty(p.getId(), p.getId(), p.getType(), Util.getShortType(p.getType()),
        p.getPrefLabel(),
        p.getLabel() == null ? new ArrayList<>() : p.getLabel(),
        p.getDefinition() == null ? new ArrayList<>() : p.getDefinition(), ontology, p.getHasChildren());
  }

  public static PagedResults<OntologyClass> toClassResults(BpPagedResults<BpClass> bpr) {
    List<OntologyClass> classes = new ArrayList<>();
    for (BpClass c : bpr.getCollection()) {
      if (isValid(c)) {
        classes.add(toOntologyClass(c));
      }
    }
    return new PagedResults<>(bpr.getTotalCount(), bpr.getNextPage() != null, classes);
  }

  public static PagedResults<OntologyClass> toClassResultsFromProvClassResults(BpPagedResults<BpProvisionalClass> bpr) {
    List<OntologyClass> classes = new ArrayList<>();
    for (BpProvisionalClass c : bpr.getCollection()) {
      classes.add(toOntologyClass(c));
    }
    return new PagedResults<>(bpr.getTotalCount(), bpr.getNextPage() != null, classes);
  }

  /** Converts BioPortal search results, each of which is an ontology class. */
  public static PagedResults<SearchResult> toPagedSearchResults(BpPagedResults<BpClass> bpr, String query) {
    List<SearchResult> results = new ArrayList<>();
    for (BpClass c : bpr.getCollection()) {
      String definition = null;
      if (c.getDefinition() != null && c.getDefinition().size() > 0) {
        definition = toListOfString(c.getDefinition()).get(0);
      }

      String source = Util.linkedOntology(c.getLinks(), c.getId());
      List<String> matchedSynonyms = new ArrayList<>();
      // BioPortal omits matchType from some hits, such as other ontologies' copies of a class.
      if (query != null && "synonym".equals(c.getMatchType())) {
        matchedSynonyms = calculateMatchedSynonyms(c.getPrefLabel(), c.getSynonym(), query);
      }
      SearchResult r = new SearchResult(c.getId(), c.getId(), BP_TYPE_BASE + BP_TYPE_CLASS, BP_TYPE_CLASS,
          c.getPrefLabel(), null, definition, source, c.getMatchType(), matchedSynonyms);
      r.setObsolete(c.isObsolete());
      results.add(r);
    }
    return new PagedResults<>(bpr.getTotalCount(), bpr.getNextPage() != null, results);
  }

  public static PagedResults<SearchResult> toPagedSearchResults(BpPagedResults<BpProperty> bpProperties) {
    List<SearchResult> results = new ArrayList<>();
    for (BpProperty bpProperty : bpProperties.getCollection()) {
      String definition = null;
      if (bpProperty.getDefinition() != null && bpProperty.getDefinition().size() > 0) {
        definition = bpProperty.getDefinition().get(0);
      }
      String source = Util.linkedOntology(bpProperty.getLinks(), bpProperty.getId());
      SearchResult searchResult = new SearchResult(bpProperty.getId(), bpProperty.getId(), bpProperty.getType(),
          Util.getShortType(bpProperty.getType()), bpProperty.getPrefLabel(), null, definition, source, null, new ArrayList<>());
      results.add(searchResult);
    }
    return new PagedResults<>(bpProperties.getTotalCount(), bpProperties.getNextPage() != null, results);
  }

  public static List<OntologyProperty> toPropertyListResults(List<BpProperty> bpr) {
    List<OntologyProperty> results = new ArrayList<>();
    for (BpProperty p : bpr) {
      OntologyProperty r = toOntologyProperty(p);
      results.add(r);
    }
    return results;
  }

  public static TreeNode toTreeNode(BpTreeNode bpTreeNode) {
    List<TreeNode> children = new ArrayList<>();
    if (bpTreeNode.getHasChildren()) {
      for (BpTreeNode child : Util.orEmpty(bpTreeNode.getChildren())) {
        children.add(toTreeNode(child));
      }
    }
    String ldType = bpTreeNode.getType();
    String type = Util.getShortType(ldType);
    if ("Class".equals(type)) {
      type = BP_TYPE_CLASS;
    }
    return new TreeNode(bpTreeNode.getId(), bpTreeNode.getId(), ldType, type, bpTreeNode.getPrefLabel(), Util.linkedOntology(bpTreeNode.getLinks(), bpTreeNode.getId()), bpTreeNode.getHasChildren(), children, bpTreeNode.isObsolete());
  }

  public static TreeNode toTreeNodeNoChildren(OntologyClass c) {
    List<TreeNode> children = new ArrayList<>();
    return new TreeNode(c.getId(), c.getLdId(), c.getLdType(), c.getType(), c.getPrefLabel(), c.getOntology(),  false, children, false);
  }

  /**
   * From Terminology Server object to a different Terminology Server object
   */

  public static SearchResult toSearchResult(OntologyClass c) {

    String definition = null;
    if (c.getDefinitions() != null && c.getDefinitions().size() > 0) {
      definition = c.getDefinitions().get(0);
    }

    SearchResult result = new SearchResult(c.getId(), c.getLdId(), c.getLdType(), c.getType(), c.getPrefLabel(),
        c.getNotation(), definition, c.getOntology(), null, new ArrayList<>());
    result.setObsolete(c.isObsolete());
    return result;
  }

  public static SearchResult toSearchResult(ClassValueConstraint c, String bpApiBase) {

    String ldType = c.getType();
    String source = c.getSource();

    if (!Util.isUrl(ldType)) {
      ldType = BP_TYPE_BASE + ldType;
    }
    if (!Util.isUrl(source)) {
      source = bpApiBase + BP_ONTOLOGIES + source;
    }

    return new SearchResult(Util.getShortIdentifier(c.getUri()), c.getUri(), ldType, c.getType(), c.getPrefLabel(), null,
        null, source, null, new ArrayList<>());
  }

  public static PagedResults<SearchResult> classResultsToSearchResults(PagedResults<OntologyClass> classPagedResults) {

    List<SearchResult>  results = new ArrayList<>();
    for (OntologyClass c : classPagedResults.getCollection()) {
      results.add(toSearchResult(c));
    }

    return new PagedResults<>(classPagedResults.getTotalCount(), classPagedResults.hasNextPage(), results);
  }

  /**
   * Utils
   */

  public static List<String> toListOfString(@Nullable List<Object> objects) {
    List<String> strings = new ArrayList<>();
    if (objects != null) {
      for (Object object : objects) {
        strings.add(Objects.toString(object, null));
      }
    }
    return strings;
  }

  // Checks if the class is valid to be accepted by CEDAR. For instance, classes with null values are considered invalid
  // (BiPortal issue: https://github.com/ncbo/ontologies_linked_data/issues/81)
  public static boolean isValid(BpClass c) {
    if (c.getPrefLabel() == null) {
      return false;
    }
    else {
      return true;
    }
  }

  private static List<String> calculateMatchedSynonyms(@Nullable String prefLabel, @Nullable List<String> synonyms, String searchQuery) {
    searchQuery = searchQuery.trim();
    List<String> matchedSynonyms = new ArrayList<>();
    if (synonyms == null) {
      return matchedSynonyms;
    }
    for (String synonym : synonyms) {
      if (!synonym.equalsIgnoreCase(prefLabel) && synonym.toLowerCase(Locale.ROOT).contains(searchQuery.toLowerCase(Locale.ROOT))) {
        matchedSynonyms.add(synonym);
      }
    }
    return matchedSynonyms;
  }

}
