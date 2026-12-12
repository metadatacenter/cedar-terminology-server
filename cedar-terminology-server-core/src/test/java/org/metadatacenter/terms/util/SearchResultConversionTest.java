package org.metadatacenter.terms.util;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.BpClass;
import org.metadatacenter.terms.bioportal.domainObjects.BpLinks;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.SearchResult;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SearchResultConversionTest {

  private static final String HEART = "http://purl.obolibrary.org/obo/UBERON_0000948";

  private static BpClass hit(String ontology, String label, @Nullable List<String> synonyms, @Nullable String matchType) {
    BpLinks links = new BpLinks(HEART, "https://data.bioontology.org/ontologies/" + ontology,
        null, null, null, null, null, null, null, null, null);
    return new BpClass(HEART, "http://www.w3.org/2002/07/owl#Class", label, null, synonyms, false, links, false,
        null, matchType);
  }

  private static List<SearchResult> convert(BpClass... hits) throws Exception {
    BpPagedResults<BpClass> page = new BpPagedResults<>(1, 1, hits.length, null, null, List.of(hits));
    PagedResults<SearchResult> results = ObjectConverter.toPagedSearchResults(page, ValueSetIds.NONE, "UBERON:0000948");
    return results.getCollection();
  }

  /**
   * BioPortal answered `UBERON:0000948` across all ontologies with 67 hits on 2026-12-08, two of them
   * (the NPOKB and NAMO copies of heart) without a matchType. Every hit must still be returned.
   */
  @Test
  void aHitWithoutAMatchTypeIsKept() throws Exception {
    List<SearchResult> results = convert(
        hit("UBERON", "heart", List.of("cardium"), "notation"),
        hit("NPOKB", "heart", List.of("cardium"), null),
        hit("NAMO", "HEART", null, null));

    assertEquals(3, results.size());
    assertEquals("notation", results.get(0).getMatchType());
    assertNull(results.get(1).getMatchType());
    assertEquals(List.of(), results.get(1).getMatchedSynonyms());
    assertEquals(List.of(), results.get(2).getMatchedSynonyms());
  }

  @Test
  void aSynonymMatchWithoutSynonymsHasNoMatchedSynonyms() throws Exception {
    List<SearchResult> results = convert(hit("NAMO", "HEART", null, "synonym"));

    assertEquals(List.of(), results.get(0).getMatchedSynonyms());
  }
}
