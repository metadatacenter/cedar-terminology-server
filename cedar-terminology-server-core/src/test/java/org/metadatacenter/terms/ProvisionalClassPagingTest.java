package org.metadatacenter.terms;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.bioportal.IBioPortalService;
import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.BpProvisionalClass;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.OntologyClass;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.metadatacenter.cedar.terminology.util.Constants.CEDAR_PROVISIONAL_CLASSES_ONTOLOGY;

/**
 * Pagination termination for provisional classes, including page counts above Java's {@code Integer}
 * cache ceiling (127) where boxed {@code ==} comparisons previously looped past the last page.
 */
class ProvisionalClassPagingTest {

  private static final int PAGES_ABOVE_INTEGER_CACHE = 130;

  private static TerminologyService serviceWithPages(int pageCount, List<Integer> requestedPages) {
    IBioPortalService bioPortal = (IBioPortalService) Proxy.newProxyInstance(
        ProvisionalClassPagingTest.class.getClassLoader(),
        new Class<?>[]{IBioPortalService.class},
        (proxy, method, args) -> {
          if (!"findAllProvisionalClasses".equals(method.getName())) {
            throw new UnsupportedOperationException(method.getName());
          }
          String ontology = (String) args[0];
          int page = (int) args[1];
          requestedPages.add(page);
          if (pageCount > 0 && page > pageCount) {
            throw new AssertionError("Requested page " + page + " past pageCount " + pageCount);
          }
          List<BpProvisionalClass> items = pageCount == 0
              ? List.of()
              : List.of(provisionalClass(ontology, page));
          Integer next = page < pageCount ? page + 1 : null;
          Integer prev = page > 1 ? page - 1 : null;
          return new BpPagedResults<>(page, pageCount, pageCount, prev, next, items);
        });
    return new TerminologyService(bioPortal);
  }

  private static BpProvisionalClass provisionalClass(String ontology, int index) {
    return new BpProvisionalClass(
        "http://data.bioontology.org/provisional_classes/term-" + index,
        "http://data.bioontology.org/metadata/ProvisionalClass",
        "Term " + index,
        "http://data.bioontology.org/users/test",
        "http://data.bioontology.org/ontologies/" + ontology,
        List.of(),
        List.of(),
        null,
        List.of(),
        true,
        "2026-12-05T00:00:00Z");
  }

  @Test
  void findAllProvisionalClassesStopsPastIntegerCacheCeiling() throws Exception {
    List<Integer> requestedPages = new ArrayList<>();
    TerminologyService service = serviceWithPages(PAGES_ABOVE_INTEGER_CACHE, requestedPages);

    List<OntologyClass> classes = service.findAllProvisionalClasses(CEDAR_PROVISIONAL_CLASSES_ONTOLOGY, "key");

    assertEquals(PAGES_ABOVE_INTEGER_CACHE, classes.size());
    assertEquals(PAGES_ABOVE_INTEGER_CACHE, requestedPages.size());
    assertEquals(1, requestedPages.get(0));
    assertEquals(PAGES_ABOVE_INTEGER_CACHE, requestedPages.get(requestedPages.size() - 1));
  }

  @Test
  void getRootClassesForProvisionalOntologyStopsPastIntegerCacheCeiling() throws Exception {
    List<Integer> requestedPages = new ArrayList<>();
    TerminologyService service = serviceWithPages(PAGES_ABOVE_INTEGER_CACHE, requestedPages);

    List<OntologyClass> roots = service.getRootClasses(CEDAR_PROVISIONAL_CLASSES_ONTOLOGY, false, "key");

    assertEquals(PAGES_ABOVE_INTEGER_CACHE, roots.size());
    assertEquals(PAGES_ABOVE_INTEGER_CACHE, requestedPages.size());
    assertTrue(roots.stream().allMatch(c -> Boolean.FALSE.equals(c.getHasChildren())));
  }

  @Test
  void emptyProvisionalOntologyStopsAfterFirstPage() throws Exception {
    List<Integer> requestedPages = new ArrayList<>();
    TerminologyService service = serviceWithPages(0, requestedPages);

    assertTrue(service.findAllProvisionalClasses(CEDAR_PROVISIONAL_CLASSES_ONTOLOGY, "key").isEmpty());
    assertEquals(List.of(1), requestedPages);
  }

  @Test
  void singlePageProvisionalLookupReturnsConvertedPage() throws Exception {
    List<Integer> requestedPages = new ArrayList<>();
    TerminologyService service = serviceWithPages(2, requestedPages);

    PagedResults<OntologyClass> page = service.findAllProvisionalClasses(
        CEDAR_PROVISIONAL_CLASSES_ONTOLOGY, 2, 50, "key");

    assertEquals(List.of(2), requestedPages);
    assertEquals(2, page.getTotalCount());
    assertFalse(page.hasNextPage());
    assertEquals(1, page.getCollection().size());
    assertEquals("Term 2", page.getCollection().get(0).getPrefLabel());
  }
}
