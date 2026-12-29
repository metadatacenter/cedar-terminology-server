package org.metadatacenter.terms.evaluation;

import org.jspecify.annotations.Nullable;

/**
 * Which page of an expansion to return, and how to narrow and label it.
 *
 * @param filter          a case-insensitive substring a member's display label, IRI or code must contain; null keeps
 *                        every member
 * @param limit           the most members one page returns, from 1 to {@value #MAX_LIMIT}
 * @param offset          the position of the first member returned, from 0
 * @param activeOnly      whether to leave out every inactive member, even where the constraints admit inactive terms
 * @param lang            the BCP-47 language whose label a member displays when its release holds one; null displays
 *                        the preferred label
 * @param includeSynonyms whether each returned member carries alternate labels and synonyms from its release
 */
public record ExpansionOptions(@Nullable String filter, int limit, int offset, boolean activeOnly,
                               @Nullable String lang, boolean includeSynonyms) {

  public static final int DEFAULT_LIMIT = 50;
  public static final int MAX_LIMIT = 200;

  public ExpansionOptions {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new IllegalArgumentException("limit must be from 1 to " + MAX_LIMIT + ".");
    }
    if (offset < 0) {
      throw new IllegalArgumentException("offset must not be negative.");
    }
    filter = filter == null || filter.isBlank() ? null : filter.trim();
    lang = lang == null || lang.isBlank() ? null : lang.trim();
  }

  public ExpansionOptions(@Nullable String filter, int limit, int offset, boolean activeOnly, @Nullable String lang) {
    this(filter, limit, offset, activeOnly, lang, false);
  }

  /** The first page of {@value #DEFAULT_LIMIT} members, unfiltered, with preferred labels. */
  public static ExpansionOptions firstPage() {
    return new ExpansionOptions(null, DEFAULT_LIMIT, 0, false, null, false);
  }
}
