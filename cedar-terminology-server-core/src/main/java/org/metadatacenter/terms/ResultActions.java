package org.metadatacenter.terms;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.Action;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.util.Util;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.metadatacenter.cedar.terminology.util.Constants.CEDAR_VALUE_ARRANGEMENTS_ACTION_DELETE;
import static org.metadatacenter.cedar.terminology.util.Constants.CEDAR_VALUE_ARRANGEMENTS_ACTION_MOVE;

/**
 * A field's result actions, applied to the results its constraints admit.
 *
 * <p>Only a 'delete' action is applied: every term one names is removed. The list is the whole set of
 * results about to be paged, not one page of them, so a removed term leaves no hole.
 *
 * <p>A 'move' action is read and ignored. Its position referred to one query's window of results
 * rather than to the field, so it could not mean what it said, and authoring no longer writes one.
 * Stored fields still carry moves, so a request holding one is accepted, but a move neither reorders
 * the results nor adds a term the constraints do not admit.
 *
 * <p>Both paths that serve integrated search apply actions here, the BioPortal path and the local
 * store, so a field means the same thing whichever answers it.
 */
final class ResultActions {

  private ResultActions() {}

  /** The terms the field's 'delete' actions remove. A 'move' contributes nothing. */
  static Set<String> deletedTerms(ValueConstraints valueConstraints) {
    Set<String> deleted = new HashSet<>();
    if (valueConstraints == null) {
      return deleted;
    }
    for (Action action : Util.orEmpty(valueConstraints.getActions())) {
      String name = action.getAction();
      if (CEDAR_VALUE_ARRANGEMENTS_ACTION_DELETE.equals(name)) {
        deleted.add(action.getTermUri());
      } else if (!CEDAR_VALUE_ARRANGEMENTS_ACTION_MOVE.equals(name)) {
        throw Util.badRequest("Invalid action: " + name);
      }
    }
    return deleted;
  }

  /** Whether the field has an action that changes its results, which only a 'delete' does. */
  static boolean present(ValueConstraints valueConstraints) {
    return !deletedTerms(valueConstraints).isEmpty();
  }

  /** The results less every term a 'delete' action names, in the order they came. */
  static List<SearchResult> apply(List<SearchResult> results, ValueConstraints valueConstraints) {
    Set<String> deleted = deletedTerms(valueConstraints);
    List<SearchResult> kept = new ArrayList<>(results.size());
    for (SearchResult result : results) {
      if (!deleted.contains(result.getLdId())) {
        kept.add(result);
      }
    }
    return kept;
  }
}
