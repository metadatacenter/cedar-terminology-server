package org.metadatacenter.terms.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * Appends each move of a version tag to {@code version_tag_event}, in the transaction that moves the tag.
 *
 * <p>Writers record moves explicitly. A trigger on {@code version_tag} could not know the reason.
 * {@link CatalogStore} records its own moves. A writer that updates {@code version_tag} through another
 * connection, as refresh activation does through an attached catalog, calls {@link #record} itself.
 * {@code ops/terminology/cedar_tag_history.py} writes the same table and must keep the same columns.
 *
 * <p>The first recorded move creates the table. Schema initialization leaves it out, because the server
 * initializes a catalog it may hold on a read-only mount. A tag set before history was recorded has no event
 * for that move, and the first later event states the version it had. History is never updated or deleted.
 */
public final class TagHistory {

  public static final String TABLE = "version_tag_event";

  /** Why a tag moved, stored as {@link #text()}. */
  public enum Reason {
    /** The caller gave no reason. */
    UNSPECIFIED,
    /** An ingest selected the release it registered, for a first release or a later one. */
    INGEST,
    /** An approved refresh candidate was activated. */
    REFRESH_ACTIVATION,
    /** A reviewed identity repair selected its target. */
    IDENTITY_REVIEW,
    /** The source moved to another source system, and its tags with it. */
    SOURCE_REASSIGNMENT,
    /** Version identifiers were rewritten from download hashes to content hashes. */
    CONTENT_HASH_CUTOVER,
    /** The release was registered again in the current canonical form. */
    CONTENT_FORMAT_CUTOVER,
    /** The release was registered again with its properties. */
    PROPERTY_BACKFILL,
    /** The release was registered again without concepts declared as properties. */
    PROPERTY_CONCEPT_REPAIR,
    /** A reviewed current distribution was installed in an offline copy. */
    UNVERSIONED_INSTALL;

    public String text() {
      return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
  }

  /**
   * One recorded move. {@code previousVersionId} is null when the tag was first set and {@code versionId} is null
   * when it was removed. {@code recordedAt} is the UTC instant of the move, never a provider's date. {@code reason}
   * is text, so a reader can show a reason a newer writer introduced.
   */
  public record Event(String sourceSystem, String acronym, String tag, @Nullable String previousVersionId,
                      @Nullable String versionId, String reason, String recordedAt) {}

  private TagHistory() {}

  /**
   * Appends the move of {@code tag} from {@code previous} to {@code current} in the database {@code schema}. Equal
   * versions are not a move and write nothing.
   *
   * @throws SQLException when the connection has no open transaction to share with the tag's own write
   */
  public static void record(Connection connection, String schema, SourceKey key, String tag,
                            @Nullable String previous, @Nullable String current, Reason reason) throws SQLException {
    if (Objects.equals(previous, current)) return;
    if (connection.getAutoCommit()) {
      throw new SQLException("A tag move and its history must share a transaction");
    }
    try (Statement st = connection.createStatement()) {
      st.executeUpdate("CREATE TABLE IF NOT EXISTS " + schema + "." + TABLE + """
           (
            id                  INTEGER PRIMARY KEY,
            source_system       TEXT NOT NULL,
            acronym             TEXT NOT NULL,
            tag                 TEXT NOT NULL,
            previous_version_id TEXT,
            version_id          TEXT,
            reason              TEXT NOT NULL,
            recorded_at         TEXT NOT NULL,
            CHECK (previous_version_id IS NOT version_id)
          )""");
    }
    try (PreparedStatement ps = connection.prepareStatement("INSERT INTO " + schema + "." + TABLE
        + " (source_system, acronym, tag, previous_version_id, version_id, reason, recorded_at)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?)")) {
      ps.setString(1, key.sourceSystem());
      ps.setString(2, key.acronym());
      ps.setString(3, tag);
      ps.setString(4, previous);
      ps.setString(5, current);
      ps.setString(6, reason.text());
      ps.setString(7, Instant.now().toString());
      ps.executeUpdate();
    }
  }
}
