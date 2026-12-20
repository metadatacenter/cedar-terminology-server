package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;

/**
 * How a request names one release of one source.
 *
 * <p>An exact selector names a content identity ({@code version_id}). It resolves to the snapshot row of that
 * identity within the addressed source, or to nothing. It never falls through to a tag, a date, a declared version
 * or the latest release, because a published constraint that pins a release must keep meaning that release.
 *
 * <p>The other selectors are for discovery. A tag is movable. A declared version is publisher text that can repeat
 * across distinct releases. A calendar date selects the newest release published on or before it. Latest follows
 * the {@code latest} tag, which an operator may hold back or revert. A free-text discovery selector tries the text
 * as a release identifier, then as a tag, then as a date, then as a declared version, in that order. Free text in the
 * form of a content identity is never a discovery selector, so a missing pin cannot fall through.
 */
public sealed interface ReleaseSelector {

  /** The release the {@code latest} tag points to. */
  record Latest() implements ReleaseSelector {}

  /** Exactly the snapshot whose content identity is {@code versionId}, within the addressed source. */
  record Exact(String versionId) implements ReleaseSelector {
    public Exact {
      if (versionId == null || versionId.isBlank()) {
        throw new IllegalArgumentException("An exact release selector needs a version id");
      }
    }
  }

  /** The release a movable tag points to. */
  record Tag(String tag) implements ReleaseSelector {}

  /** The newest release with a publication date on or before {@code date} (ISO {@code YYYY-MM-DD}). */
  record AsOfDate(String date) implements ReleaseSelector {}

  /** The newest release observed under a publisher's declared version string. */
  record Declared(String declaredVersion) implements ReleaseSelector {}

  /** Free text from a discovery request: an identifier, then a tag, then a calendar date, then a declared version. */
  record Discovery(String text) implements ReleaseSelector {}

  Latest LATEST = new Latest();

  /**
   * Whether {@code text} has the form of a content identity: 64 hexadecimal digits. Upper-case digits count, so an
   * upper-cased pin is treated as exact and reported missing; the catalog records identities in lower case and
   * compares them literally.
   */
  static boolean isContentHash(@Nullable String text) {
    if (text == null || text.length() != 64) {
      return false;
    }
    for (int i = 0; i < 64; i++) {
      char c = text.charAt(i);
      if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F')) {
        return false;
      }
    }
    return true;
  }

  /**
   * The selector for a stored pin's {@code version.id}. Only an absent ({@code null}) id selects the latest
   * release, as an unpinned constraint does. Any non-null value is an exact content-identity pin compared literally,
   * never trimmed and never interpreted as the movable {@code latest} tag; a blank string is rejected as invalid.
   */
  static ReleaseSelector pin(@Nullable String versionId) {
    if (versionId == null) {
      return LATEST;
    }
    if (versionId.isBlank()) {
      throw new IllegalArgumentException("An exact release pin id must not be blank");
    }
    return new Exact(versionId);
  }

  /**
   * The selector for free text, such as a {@code version} query parameter or a legacy string pin. Text with the
   * form of a content identity is exact, so a missing pin is reported missing rather than matched against a tag or
   * a declared version that happens to read the same. Other text is a discovery selector.
   */
  static ReleaseSelector parse(@Nullable String text) {
    if (text == null || text.isBlank() || CatalogStore.TAG_LATEST.equalsIgnoreCase(text.trim())) {
      return LATEST;
    }
    String trimmed = text.trim();
    return isContentHash(trimmed) ? new Exact(trimmed) : new Discovery(trimmed);
  }

  /** A short description for logs and diagnostics. */
  default String describe() {
    if (this instanceof Exact e) {
      return "release " + e.versionId();
    }
    if (this instanceof Tag t) {
      return "tag " + t.tag();
    }
    if (this instanceof AsOfDate d) {
      return "the release current on " + d.date();
    }
    if (this instanceof Declared d) {
      return "declared version " + d.declaredVersion();
    }
    if (this instanceof Discovery d) {
      return "'" + d.text() + "'";
    }
    return "latest";
  }

  /**
   * The selector as request text: null for latest, else the identity, tag, date, declared version or free text.
   * For handing a selector to an interface that takes text; such an interface reads hash-shaped text as exact.
   */
  default @Nullable String requestText() {
    if (this instanceof Exact e) {
      return e.versionId();
    }
    if (this instanceof Tag t) {
      return t.tag();
    }
    if (this instanceof AsOfDate d) {
      return d.date();
    }
    if (this instanceof Declared d) {
      return d.declaredVersion();
    }
    if (this instanceof Discovery d) {
      return d.text();
    }
    return null;
  }

  /** Whether this selector names a content identity, as a published pin does. */
  default boolean exact() {
    return this instanceof Exact;
  }
}
