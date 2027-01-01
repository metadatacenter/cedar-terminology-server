package org.metadatacenter.terms.paging;

/**
 * How much text a search accepts.
 *
 * <p>SQLite limits the length of a {@code LIKE} pattern and the depth of an expression. A query past
 * either limit fails as an SQL error, so both are kept out of reach here. The limits leave room for
 * the longest names the ontologies hold, which run to about 6,300 characters.
 */
public final class QueryLimits {

  /** The longest query a search accepts, in characters. A longer one is refused with a 400. */
  public static final int MAX_QUERY_LENGTH = 8192;

  /**
   * The most words a snapshot matches a query by. A name matches a query of several words when it holds
   * each of them. A query of more words than this matches a name that holds the query as it was typed.
   * The cross-snapshot index matches every word of a query of any length, and ranks a query of more
   * words than this without regard to whole words.
   */
  public static final int MAX_MATCHED_WORDS = 300;

  /** The message a query longer than {@link #MAX_QUERY_LENGTH} is refused with. */
  public static final String QUERY_TOO_LONG = "A query can hold at most " + MAX_QUERY_LENGTH + " characters.";

  private QueryLimits() {
  }
}
