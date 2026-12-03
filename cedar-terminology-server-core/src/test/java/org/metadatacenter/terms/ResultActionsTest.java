package org.metadatacenter.terms;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.domainObjects.SearchResult;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/** A field's result actions applied to a list of results, independent of which store produced it. */
class ResultActionsTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String BASE = "http://actions/";

  private static List<SearchResult> results(int n) {
    List<SearchResult> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(new SearchResult(BASE + i, BASE + i, null, "OntologyClass", "Term " + i, null, null, "EX",
          null, List.of()));
    }
    return out;
  }

  private static ValueConstraints actions(String json) throws Exception {
    return MAPPER.readValue("{\"ontologies\":[{\"uri\":\"https://data.bioontology.org/ontologies/EX\","
        + "\"acronym\":\"EX\",\"name\":\"EX\"}],\"actions\":" + json + "}", ValueConstraints.class);
  }

  private static String move(int term, int to) {
    return "{\"action\":\"move\",\"to\":" + to + ",\"termUri\":\"" + BASE + term
        + "\",\"source\":\"EX\",\"type\":\"OntologyClass\"}";
  }

  private static List<String> ids(List<SearchResult> results) {
    return results.stream().map(SearchResult::getLdId).toList();
  }

  @Test
  void movesAreAppliedFromTheLowestPositionUpWhateverOrderTheFieldListsThem() throws Exception {
    List<SearchResult> moved = ResultActions.apply(results(5),
        actions("[" + move(3, 1) + "," + move(4, 0) + "]"), action -> null);
    assertEquals(List.of(BASE + 4, BASE + 3, BASE + 0, BASE + 1, BASE + 2), ids(moved));
  }

  @Test
  void aMovedTermAmongTheResultsIsThatResultItself() throws Exception {
    List<SearchResult> all = results(4);
    List<SearchResult> moved = ResultActions.apply(all, actions("[" + move(2, 0) + "]"), action -> null);
    assertEquals(List.of(BASE + 2, BASE + 0, BASE + 1, BASE + 3), ids(moved));
    assertSame(all.get(2), moved.get(0));
  }

  @Test
  void aMovedTermTheSourceNoLongerHasCostsOnlyItsOwnMove() throws Exception {
    List<SearchResult> moved = ResultActions.apply(results(3), actions("[" + move(9, 0) + "]"), action -> null);
    assertEquals(List.of(BASE + 0, BASE + 1, BASE + 2), ids(moved));
  }

  @Test
  void aMovedTermOutsideTheResultsIsLookedUpAndInserted() throws Exception {
    SearchResult found = new SearchResult(BASE + 9, BASE + 9, null, "OntologyClass", "Term 9", null, null, "EX",
        null, List.of());
    List<SearchResult> moved = ResultActions.apply(results(3), actions("[" + move(9, 1) + "]"), action -> found);
    assertEquals(List.of(BASE + 0, BASE + 9, BASE + 1, BASE + 2), ids(moved));
  }

  @Test
  void aMovedTermTheFieldEnumeratesIsTakenFromItsClassList() throws Exception {
    ValueConstraints constraints = MAPPER.readValue("{\"classes\":[{\"uri\":\"" + BASE + "9\",\"prefLabel\":\"Nine\","
        + "\"type\":\"OntologyClass\",\"source\":\"EX\"}],\"actions\":[" + move(9, 0) + "]}", ValueConstraints.class);
    List<SearchResult> moved = ResultActions.apply(results(2), constraints, action -> {
      throw new AssertionError("an enumerated class needs no lookup");
    });
    assertEquals(List.of(BASE + 9, BASE + 0, BASE + 1), ids(moved));
    assertEquals("Nine", moved.get(0).getPrefLabel());
  }
}
