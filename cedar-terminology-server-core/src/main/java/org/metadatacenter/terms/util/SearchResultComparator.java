package org.metadatacenter.terms.util;

import java.util.Locale;
import java.util.Objects;

import org.apache.commons.text.similarity.LevenshteinDistance;
import org.metadatacenter.terms.domainObjects.SearchResult;

import java.util.Comparator;

public class SearchResultComparator implements Comparator<SearchResult> {

  private static final LevenshteinDistance LEVENSHTEIN_DISTANCE = LevenshteinDistance.getDefaultInstance();

  private final String query;
  private final String identifier;

  public SearchResultComparator(String query) {
    this.identifier = query.trim();
    this.query = identifier.toLowerCase(Locale.ROOT);
  }

  @Override
  public int compare(SearchResult r1, SearchResult r2) {
    if (!identifier.isEmpty()) {
      int exact = Boolean.compare(identifier.equals(r2.getLdId()), identifier.equals(r1.getLdId()));
      if (exact != 0) return exact;
    }
    // A result without a label sorts as if its label were empty, so it never ranks as a match.
    String prefLabel1 = Objects.requireNonNullElse(r1.getPrefLabel(), "").toLowerCase(Locale.ROOT);
    String prefLabel2 = Objects.requireNonNullElse(r2.getPrefLabel(), "").toLowerCase(Locale.ROOT);

    if (prefLabel1.contains(query) && !prefLabel2.contains(query)) {
      return -1;
    }
    else if (!prefLabel1.contains(query) && prefLabel2.contains(query)) {
      return 1;
    }
    else { // both contain the query. Use Levenshtein
      Integer distance1 = LEVENSHTEIN_DISTANCE.apply(prefLabel1, query);
      Integer distance2 = LEVENSHTEIN_DISTANCE.apply(prefLabel2, query);
      return distance1.compareTo(distance2);
    }
  }

}