package org.metadatacenter.terms;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.bioportal.IBioPortalService;
import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.BpClass;
import org.metadatacenter.terms.bioportal.domainObjects.BpLinks;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.util.OffsetPaging;
import org.metadatacenter.terms.util.SearchBudget;
import org.metadatacenter.terms.util.SearchBudgetExceededException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

class IntegratedRetrievePagingTest {
  @Test
  void windowsAcrossUnequalSourcesRetainEverySourceRelativeOffset() throws Exception {
    var sources = Map.of("A", terms("A", 3), "B", terms("B", 4), "EMPTY", List.<BpClass>of());
    var service = service(sources);
    var constraints = constraints("EMPTY", "A", "EMPTY", "B", "EMPTY");
    var expected = List.of("A0", "A1", "A2", "B0", "B1", "B2", "B3");
    for (int limit : List.of(1, 2, 3, 4, 5, 8)) {
      List<String> walked = new ArrayList<>();
      for (int offset = 0; offset <= expected.size() + 2; offset++) {
        var page = OffsetPaging.fetch(new OffsetPaging.Request(offset, limit),
            (number, size) -> service.integratedRetrieve(constraints, number, size, "fixture"));
        var actual = page.getCollection().stream().map(SearchResult::getPrefLabel).toList();
        assertEquals(expected.subList(Math.min(offset, expected.size()), Math.min(offset + limit, expected.size())),
            actual, "offset=" + offset + ", limit=" + limit);
        assertEquals(7, page.getTotalCount());
        assertEquals(offset + actual.size() < 7, page.hasNextPage());
        if (offset % limit == 0) walked.addAll(actual);
      }
      assertEquals(expected, walked, "walking pages neither duplicates nor omits a term");
    }
  }

  @Test
  void overlappingSourcesKeepTheirExistingMultiplicity() throws Exception {
    var service = service(Map.of("A", terms("A", 3)));
    var constraints = constraints("A", "A");
    List<String> walked = new ArrayList<>();
    for (int page = 1; page <= 3; page++) {
      var result = service.integratedRetrieve(constraints, page, 2, "fixture");
      assertEquals(6, result.getTotalCount());
      walked.addAll(result.getCollection().stream().map(SearchResult::getPrefLabel).toList());
    }
    assertEquals(List.of("A0", "A1", "A2", "A0", "A1", "A2"), walked);
  }

  @Test
  void aRetrievalOutOfTimeReadsNoFurtherSource() {
    List<String> read = new ArrayList<>();
    OffsetPaging.PageSource<SearchResult> slow = (page, size) -> {
      long until = System.nanoTime() + Duration.ofMillis(60).toNanos();
      while (System.nanoTime() < until) {
        Thread.onSpinWait();
      }
      read.add("slow");
      return new PagedResults<>(0, false, List.of());
    };
    OffsetPaging.PageSource<SearchResult> next = (page, size) -> {
      read.add("next");
      return new PagedResults<>(0, false, List.of());
    };

    var refused = assertThrows(SearchBudgetExceededException.class, () -> SearchBudget.within("retrieval",
        Duration.ofMillis(50), () -> RetrievalSources.page(List.of(slow, next), 1, 10)));

    assertEquals("The retrieval did not finish within 0.05 seconds", refused.getMessage());
    assertEquals(List.of("slow"), read);
  }

  private static TerminologyService service(Map<String, List<BpClass>> sources) {
    return new TerminologyService((IBioPortalService) Proxy.newProxyInstance(IntegratedRetrievePagingTest.class.getClassLoader(),
        new Class<?>[]{IBioPortalService.class}, (proxy, method, args) -> {
          if (!method.getName().equals("findAllClassesInOntology")) throw new AssertionError(method.getName());
          var all = sources.get((String) args[0]);
          int page = (int) args[1], size = (int) args[2];
          assertTrue(page >= 1);
          int from = Math.min((page - 1) * size, requireNonNull(all).size()), to = Math.min(page * size, all.size());
          return new BpPagedResults<>(page, (all.size() + size - 1) / size, all.size(), page > 1 ? page - 1 : null,
              to < all.size() ? page + 1 : null, new ArrayList<>(all.subList(from, to)));
        }));
  }

  private static List<BpClass> terms(String acronym, int count) {
    List<BpClass> terms = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      var links = new BpLinks(); links.setOntology("http://data.bioontology.org/ontologies/" + acronym);
      terms.add(new BpClass("http://fixture/" + acronym + i, "http://www.w3.org/2002/07/owl#Class", acronym + i,
          null, List.of(), false, links, false, null, "prefLabel"));
    }
    return terms;
  }

  private static ValueConstraints constraints(String... sources) throws Exception {
    var mapper = new ObjectMapper();
    var root = mapper.createObjectNode();
    for (String name : List.of("classes", "branches", "valueSets", "actions")) root.putArray(name);
    var ontologies = root.putArray("ontologies");
    for (String acronym : sources) ontologies.addObject().put("uri", "http://data.bioontology.org/ontologies/" + acronym)
        .put("acronym", acronym).put("name", acronym);
    return mapper.treeToValue(root, ValueConstraints.class);
  }

  @Test void remoteExclusionsKeepCountsAndFillPagesAcrossSources() throws Exception {
    var service = service(Map.of("A", terms("A", 4), "B", terms("B", 3)));
    var vc = new ObjectMapper().readValue("""
        {"ontologies":[{"acronym":"A","exclusions":["http://fixture/A0","http://fixture/A2"]},
                        {"acronym":"B"}],"branches":[],"classes":[],"valueSets":[]}
        """, ValueConstraints.class);
    var first = service.integratedRetrieve(vc, 1, 3, "fixture");
    assertEquals(5, first.requireTotalCount());
    assertEquals(List.of("A1", "A3", "B0"), first.getCollection().stream().map(SearchResult::getPrefLabel).toList());
    var last = service.integratedSearch(java.util.Optional.empty(), vc, 2, 3, "fixture", null);
    assertEquals(5, last.requireTotalCount());
    assertEquals(List.of("B1", "B2"), last.getCollection().stream().map(SearchResult::getPrefLabel).toList());
  }
}
