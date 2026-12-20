package org.metadatacenter.terms;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.domainObjects.SearchResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A field's result actions applied to a list of results, independent of which store produced it. Only a
 * 'delete' changes them; a stored 'move' is ignored.
 */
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

  private static String delete(int term) {
    return "{\"action\":\"delete\",\"termUri\":\"" + BASE + term
        + "\",\"source\":\"EX\",\"type\":\"OntologyClass\"}";
  }

  @Test
  void aDeleteRemovesItsTermAndKeepsTheOrderOfTheRest() throws Exception {
    List<SearchResult> kept = ResultActions.apply(results(4), actions("[" + delete(2) + "]"));
    assertEquals(List.of(BASE + 0, BASE + 1, BASE + 3), ids(kept));
  }

  @Test
  void aStoredMoveLeavesTheResultsInTheOrderTheyCame() throws Exception {
    List<SearchResult> all = results(5);
    List<SearchResult> kept = ResultActions.apply(all, actions("[" + move(3, 1) + "," + move(4, 0) + "]"));
    assertEquals(ids(all), ids(kept));
    assertSame(all.get(3), kept.get(3));
  }

  @Test
  void aStoredMoveOfATermOutsideTheResultsAddsNothing() throws Exception {
    List<SearchResult> kept = ResultActions.apply(results(3), actions("[" + move(9, 0) + "]"));
    assertEquals(List.of(BASE + 0, BASE + 1, BASE + 2), ids(kept));
  }

  @Test
  void aStoredMoveOfATermTheFieldEnumeratesAddsNothing() throws Exception {
    ValueConstraints constraints = MAPPER.readValue("{\"classes\":[{\"uri\":\"" + BASE + "9\",\"prefLabel\":\"Nine\","
        + "\"type\":\"OntologyClass\",\"source\":\"EX\"}],\"actions\":[" + move(9, 0) + "]}", ValueConstraints.class);
    assertEquals(List.of(BASE + 0, BASE + 1), ids(ResultActions.apply(results(2), constraints)));
  }

  @Test
  void aStoredMoveDoesNotRestoreATermADeleteRemoves() throws Exception {
    List<SearchResult> kept = ResultActions.apply(results(3), actions("[" + move(1, 0) + "," + delete(1) + "]"));
    assertEquals(List.of(BASE + 0, BASE + 2), ids(kept));
  }

  @Test
  void onlyADeleteCountsAsAnActionThatChangesTheResults() throws Exception {
    assertFalse(ResultActions.present(actions("[" + move(1, 0) + "]")));
    assertFalse(ResultActions.present(actions("[]")));
    assertTrue(ResultActions.present(actions("[" + move(1, 0) + "," + delete(2) + "]")));
    assertEquals(Set.of(BASE + 2), ResultActions.deletedTerms(actions("[" + move(1, 0) + "," + delete(2) + "]")));
  }
}
