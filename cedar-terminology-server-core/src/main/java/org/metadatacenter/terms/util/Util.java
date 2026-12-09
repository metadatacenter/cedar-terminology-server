package org.metadatacenter.terms.util;

import jakarta.ws.rs.BadRequestException;
import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.util.http.CedarResponse;

import java.io.UnsupportedEncodingException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.*;

import static org.metadatacenter.cedar.terminology.util.Constants.*;
import org.jspecify.annotations.Nullable;

public class Util {

  /** A list BioPortal or a caller may leave out, read as empty. */
  public static <T> List<T> orEmpty(@Nullable List<T> values) {
    return values == null ? List.of() : values;
  }

  /**
   * The ontology a BioPortal resource links to. BioPortal sends one with every class, property and
   * tree node; a resource without it is refused with a message that names it.
   */
  public static String linkedOntology(org.metadatacenter.terms.bioportal.domainObjects.@Nullable BpLinks links,
                                      @Nullable String resourceId) {
    String ontology = links == null ? null : links.getOntology();
    if (ontology == null)
      throw new IllegalStateException("BioPortal returned " + resourceId + " without an ontology link");
    return ontology;
  }

  /**
   * A refusal of the request in the shared error body, with the message naming what is wrong. A
   * BadRequestException without an entity reached the client as a 400 whose body carried no message.
   */
  public static BadRequestException badRequest(String message) {
    return new BadRequestException(message, CedarResponse.badRequest().message(message).build());
  }

  public static String getBioPortalAuthHeader(String apikey) {
    return "apikey token=" + apikey;
  }

  /**
   * JSON supplies raw absolute IRIs; their plus signs and percent escapes are identity, not form
   * encoding. Older callers and @Encoded path parameters supply a fully encoded IRI instead.
   * Decode only that transport form, once. A scheme followed by ':' identifies the raw form.
   */
  public static String decodeIriIfEncoded(String iri) {
    if (iri.matches("^[A-Za-z][A-Za-z0-9+.-]*:.*")) return iri;
    return URLDecoder.decode(iri, java.nio.charset.StandardCharsets.UTF_8);
  }

  public static String encodeIfNeeded(String uri) throws UnsupportedEncodingException {
    return URLEncoder.encode(decodeIriIfEncoded(uri), "UTF-8");
  }

  public static String encodePathSegment(String segment) {
    return URLEncoder.encode(segment, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
  }

  /**
   * Check that the value set collection is appropriate. Currently, creation is restricted to
   * the CEDARVS collection
   */
  public static boolean validVsCollection(String vsCollection, boolean creation) {
    if ((vsCollection == null) || (vsCollection.length() == 0)) {
      return false;
    }
    // Reading is unrestricted: a value set from any collection may be read. (The historical
    // CEDARVS/NLMVS/CADSR-VS allow-list was removed.) Creation of provisional value sets stays
    // restricted to CEDAR's own collection — you cannot write into a third party's BioPortal ontology.
    if (!creation) {
      return true;
    }
    for (String vc : BP_VS_COLLECTIONS_WRITE) {
      if ((vsCollection.compareTo(vc) == 0) || (vsCollection.compareTo(BP_API_BASE + BP_VS_COLLECTIONS + vc) == 0)) {
        return true;
      }
    }
    return false;
  }

  // TODO: This is not a good practice. Use org.apache.commons.validator.routines.UrlValidator instead.
  public static boolean isUrl(@Nullable String url) {
    try {
      new URL(url);
    } catch (MalformedURLException e) {
      return false;
    }
    return true;
  }

  /**
   * This method checks if a resource identifier is in the short format expected by the BioPortal API (i.e.,
   * a909bab0-b0d1-0133-981f-005056010074 instead of http://data.bioontology
   * .org/provisional_classes/a909bab0-b0d1-0133-981f-005056010074". If the id is expressed in long format, the
   * method returns the short version of it.
   */
  public static String getShortIdentifier(String id) {
    if (isUrl(id)) {
      String shortId = id.substring(id.lastIndexOf("/") + 1);
      if (shortId.contains("#")) {
        shortId = shortId.substring(shortId.lastIndexOf("#") + 1);
      }
      return shortId;
    }
    return id;
  }

  /**
   * http://www.w3.org/2002/07/owl#ObjectProperty" -> ObjectProperty
   */
  public static String getShortType(String type) {
    if (isUrl(type)) {
      return type.substring(type.lastIndexOf("#") + 1);
    }
    return type;
  }

  /**
   * Generates  property preferred label from a JsonNode that contains a property tree node
   */
  public static @Nullable String generatePreferredLabel(JsonNode propertyNode) {
    final String prefLabelProperty = "prefLabel";
    final String labelsProperty = "label";
    final String idProperty = "@id";
    if (propertyNode.hasNonNull(prefLabelProperty) && propertyNode.get(prefLabelProperty).asText().length() > 0) {
      return propertyNode.get(prefLabelProperty).asText();
    }
    if (propertyNode.hasNonNull(labelsProperty) && propertyNode.get(labelsProperty).size() > 0) {
      return propertyNode.get(labelsProperty).get(0).asText();
    } else if (propertyNode.hasNonNull(idProperty)) {
      return Util.getShortIdentifier(propertyNode.get(idProperty).asText());
    } else {
      return "Label not available";
    }
  }

  public static boolean isProperty(String type) {
    type = getShortType(type);
    if (OBJECT_PROPERTY.equals(type) || ANNOTATION_PROPERTY.equals(type) || DATATYPE_PROPERTY.equals(type)) {
      return true;
    } else {
      return false;
    }
  }

  // Generation of paginated results
  public static <T> PagedResults<T> generatePaginatedResults(@Nullable List<T> allResults, Integer page, Integer pageSize,
                                                             Optional<Integer> totalCount) {
    List<T> relevantResults = new ArrayList<>();
    boolean hasNextPage = false;
    allResults = orEmpty(allResults);
    if (allResults.size() > 0) {
      int startIndex = (page * pageSize) - pageSize;
      // A page past the end is empty. It used to be reset to page 1 while keeping the end index it
      // had already computed, which answered every result at once — and a caller walking the pages
      // until an empty one never found it.
      if (startIndex < allResults.size()) {
        int endIndex = Math.min(startIndex + pageSize, allResults.size());
        relevantResults = allResults.subList(startIndex, endIndex); // Note that endIndex is exclusive
      }
      // Strictly less: a total that fills its last page exactly has no page after it.
      hasNextPage = page * pageSize < allResults.size();
    }

    Integer total = totalCount.isPresent() ? totalCount.get() : allResults.size();

    return new PagedResults<>(total, hasNextPage, relevantResults);
  }

  public static boolean isProvisionalClass(String classId) {
    if (classId.toLowerCase(Locale.ROOT).contains("provisional_classes")) {
      return true;
    }
    if (!classId.contains("http")) { // Id in the form "5e785190-5cb9-0138-e099-005056010088"
      return true;
    } else {
      return false;
    }
  }

  public static List<SearchResult> filterByQuery(String query, List<SearchResult> results) {
    List<SearchResult> selectedResults = new ArrayList<>();
    for (SearchResult result : results) {
      String label = result.getPrefLabel();
      if (label != null && label.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT))) { // Label contains the query
        selectedResults.add(result);
      }
    }
    return selectedResults;
  }

  /**
   * Sorts by prefLabel length
   *
   * @param results
   * @return
   */
//  public static List<SearchResult> sortByPrefLabelLength(List<SearchResult> results) {
//    Collections.sort(results,
//        Comparator.comparing(SearchResult::getPrefLabel, Comparator.comparing(String::length)));
//    return results;
//  }

  public static List<SearchResult> sortByClosestMatch(String query, List<SearchResult> results) {
    if (results.size() > 1) {
      results.sort(new SearchResultComparator(query));
    }
    return results;
  }

  public static String getOntologyAcronymFromOntologyUri(String ontologyUri) {
    String prefix = BP_API_BASE + BP_ONTOLOGIES;
    if (ontologyUri != null && ontologyUri.startsWith(prefix)) {
      return ontologyUri.substring(prefix.length());
    } else {
      throw badRequest("Malformed ontology URI: " + ontologyUri);
    }
  }

  public static List<SearchResult> sortByPrefLabel(@Nullable List<SearchResult> results) {
    if (results == null)
      return new ArrayList<>();
    results.sort(Comparator.comparing(SearchResult::getPrefLabel, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
    return results;
  }

  public static PagedResults<SearchResult> sortByPrefLabel(PagedResults<SearchResult> pagedResults) {
    List<SearchResult> results = pagedResults.getCollection();
    pagedResults.setCollection(sortByPrefLabel(results));
    // Sorting one page leaves no next page that continues its order, so none is reported.
    pagedResults.setHasNextPage(false);
    return pagedResults;
  }

}
