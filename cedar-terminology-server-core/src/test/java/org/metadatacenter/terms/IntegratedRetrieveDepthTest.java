package org.metadatacenter.terms;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.bioportal.IBioPortalService;
import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.BpClass;
import org.metadatacenter.terms.bioportal.domainObjects.BpLinks;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.util.OffsetPaging;
import java.lang.reflect.Proxy;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class IntegratedRetrieveDepthTest {
  private static final String BASE = "http://depth/";
  private static final Map<String, String> PARENTS = Map.of("childA", "root", "childB", "root",
      "grandA", "childA", "grandB", "childB", "great", "grandA");
  private static final List<String> ORDER = List.of("root", "childA", "childB", "grandA", "grandB", "great");

  @ParameterizedTest
  @ValueSource(ints = {-1, 0, 1, 2, 3})
  void depthIsAppliedBeforeCountingAndPagingAndAgreesWithMembership(int depth) throws Exception {
    var service = service();
    var constraints = constraints(depth, false);
    // The is-a branch is its root, read on its own, then BioPortal's descendants within the depth.
    var expected = ORDER.stream().filter(term -> depth <= 0 || distance(term) <= depth).map(term -> BASE + term).toList();
    for (int limit : List.of(1, 2, 3, 7)) {
      List<String> walked = new ArrayList<>();
      for (int offset = 0; offset <= expected.size() + 1; offset++) {
        var result = OffsetPaging.fetch(new OffsetPaging.Request(offset, limit),
            (page, size) -> service.integratedRetrieve(constraints, page, size, "fixture"));
        assertEquals(expected.size(), result.getTotalCount());
        var ids = result.getCollection().stream().map(SearchResult::getLdId).toList();
        assertEquals(expected.subList(Math.min(offset, expected.size()), Math.min(offset + limit, expected.size())), ids);
        for (String id : ids) assertEquals("passed", new TermMembershipVerifier(null, service).verify(id, constraints, "fixture").status());
        if (offset % limit == 0) walked.addAll(ids);
      }
      assertEquals(expected, walked);
    }
    assertEquals(depth == 1 ? "failed" : "passed",
        new TermMembershipVerifier(null, service).verify(BASE + "grandA", constraints, "fixture").status());
    var mixed = constraints(depth, true);
    var union = new ArrayList<>(List.of(BASE + "explicit")); union.addAll(expected);
    for (int offset = 0; offset <= union.size(); offset++) {
      var page = OffsetPaging.fetch(new OffsetPaging.Request(offset, 2),
          (number, size) -> service.integratedRetrieve(mixed, number, size, "fixture"));
      assertEquals(union.size(), page.getTotalCount());
      assertEquals(union.subList(offset, Math.min(offset + 2, union.size())), page.getCollection().stream().map(SearchResult::getLdId).toList());
    }
  }

  private static int distance(String term) {
    int depth = 0;
    while (PARENTS.containsKey(term)) { term = PARENTS.get(term); depth++; }
    return depth;
  }

  private static ValueConstraints constraints(int depth, boolean mixed) throws Exception {
    var mapper = new ObjectMapper(); var root = mapper.createObjectNode();
    for (String name : List.of("ontologies", "valueSets", "actions", "classes")) root.putArray(name);
    var branch = root.putArray("branches").addObject().put("uri", BASE + "root").put("acronym", "TREE");
    if (depth >= 0) branch.put("maxDepth", depth);
    if (mixed) ((com.fasterxml.jackson.databind.node.ArrayNode) root.path("classes")).addObject()
        .put("uri", BASE + "explicit").put("prefLabel", "Explicit").put("label", "Explicit").put("source", "TREE").put("type", "OntologyClass");
    return mapper.treeToValue(root, ValueConstraints.class);
  }

  private static TerminologyService service() {
    return new TerminologyService((IBioPortalService) Proxy.newProxyInstance(IntegratedRetrieveDepthTest.class.getClassLoader(),
        new Class<?>[]{IBioPortalService.class}, (proxy, method, args) -> {
          String term = ((String) args[0]).substring(BASE.length());
          return switch (method.getName()) {
            case "findBpClassById" -> term(term);
            case "getClassParents" -> PARENTS.containsKey(term) ? List.of(term(PARENTS.get(term))) : List.of();
            case "getClassChildren" -> page(ORDER.stream().filter(t -> term.equals(PARENTS.get(t))).map(IntegratedRetrieveDepthTest::term).toList(), (int) args[2], (int) args[3]);
            case "getClassDescendants" -> page(ORDER.stream().skip(1).map(IntegratedRetrieveDepthTest::term).toList(), (int) args[2], (int) args[3]);
            default -> throw new AssertionError(method.getName());
          };
        }));
  }

  private static BpClass term(String id) {
    var links = new BpLinks(); links.setOntology("http://data.bioontology.org/ontologies/TREE");
    return new BpClass(BASE + id, "http://www.w3.org/2002/07/owl#Class", id, null, List.of(), false, links,
        PARENTS.containsValue(id), null, "prefLabel");
  }

  private static BpPagedResults<BpClass> page(List<BpClass> all, int page, int size) {
    int from = Math.min((page - 1) * size, all.size()), to = Math.min(page * size, all.size());
    return new BpPagedResults<>(page, (all.size() + size - 1) / size, all.size(), page > 1 ? page - 1 : null,
        to < all.size() ? page + 1 : null, new ArrayList<>(all.subList(from, to)));
  }
}
