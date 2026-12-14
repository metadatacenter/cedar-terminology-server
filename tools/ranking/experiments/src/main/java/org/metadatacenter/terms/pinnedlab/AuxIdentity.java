package org.metadatacenter.terms.pinnedlab;

import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Objects;

/**
 * Exact provenance and identity binding for an external auxiliary index built outside an immutable snapshot.
 * Every auxiliary artifact is tied to its exact release content hash, authority, acronym, algorithm,
 * schema version, and exact snapshot byte digest (checked by {@link PinnedAuxIndex}).
 */
public record AuxIdentity(
    String authority,
    String acronym,
    String versionId,
    StrategyKind algorithm,
    int schemaVersion
) {
  public static final int CURRENT_SCHEMA_VERSION = 1;

  public AuxIdentity {
    authority = requireToken(authority, "authority");
    acronym = requireToken(acronym, "acronym");
    versionId = requireToken(versionId, "versionId");
    Objects.requireNonNull(algorithm, "algorithm");
    if (schemaVersion <= 0) throw new IllegalArgumentException("schemaVersion must be positive");
  }

  public static AuxIdentity forSnapshot(Path snapshotFile, String authority, String acronym, StrategyKind algorithm)
      throws SQLException {
    try (SnapshotStore store = SnapshotStore.openForRead(snapshotFile.toString())) {
      return new AuxIdentity(authority, acronym, store.normalizedContentHash(true), algorithm, CURRENT_SCHEMA_VERSION);
    }
  }

  /** Safe filesystem segment derived from identity fields without leaking arbitrary separators. */
  public String fileStem() {
    return sanitize(authority) + "__" + sanitize(acronym) + "__" + sanitize(versionId)
        + "__" + algorithm.id() + "__v" + schemaVersion;
  }

  private static String requireToken(String value, String name) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must be non-blank");
    return value.trim();
  }

  private static String sanitize(String s) {
    return s.replaceAll("[^A-Za-z0-9._-]", "_");
  }
}
