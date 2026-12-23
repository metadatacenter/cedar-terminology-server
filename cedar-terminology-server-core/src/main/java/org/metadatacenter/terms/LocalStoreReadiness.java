package org.metadatacenter.terms;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.UnversionedSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

/**
 * Whether an opened catalog and search index can answer anything for the configured sources.
 *
 * <p>SQLite opens a blank file without complaint, so a successful open is no evidence of content. Both checks
 * run once at startup, write nothing, and stop at the first usable source, so a sound store costs one snapshot
 * open. They establish that the store is usable at all. Finding every damaged snapshot is the job of the
 * offline integrity check.
 */
public final class LocalStoreReadiness {

  private LocalStoreReadiness() {}

  /**
   * Refuses a catalog from which no configured source can be served.
   *
   * <p>Current releases are tried first. A retained release also counts, because a saved pin can be answered from
   * it when its source has no current one. An unversioned distribution takes no pins, so only its current
   * snapshot counts.
   */
  public static void requireServableCatalog(CatalogSnapshotProvider provider) throws SQLException {
    CatalogStore catalog = provider.catalog();
    List<SourceKey> served = catalog.listOntologies().stream()
        .map(CatalogStore.OntologyInfo::key).filter(key -> provider.serves(key)).toList();
    for (SourceKey key : served) {
      var latest = catalog.resolveLatest(key.sourceSystem(), key.acronym());
      if (latest.isPresent() && holdsContent(latest.get())) return;
    }
    for (SourceKey key : served) {
      if (UnversionedSource.current(key.sourceSystem())) continue;
      for (CatalogStore.SnapshotInfo snapshot : catalog.listSnapshots(key.sourceSystem(), key.acronym())) {
        if (holdsContent(snapshot)) return;
      }
    }
    throw new SQLException("No configured source has a readable snapshot with content ("
        + served.size() + " configured sources are in the catalog)");
  }

  /**
   * Refuses an index that holds no searchable content for any release the catalog serves.
   *
   * <p>Corpus-wide search drops every indexed release the catalog does not hold, so such an index answers each
   * query with zero results rather than an error.
   */
  public static void requireSearchableIndex(SearchIndexStore index, CatalogSnapshotProvider provider)
      throws SQLException {
    CatalogStore catalog = provider.catalog();
    for (var entry : index.indexedVersionsByKey().entrySet()) {
      SourceKey key = entry.getKey();
      if (!provider.serves(key)) continue;
      var held = UnversionedSource.current(key.sourceSystem())
          ? catalog.resolveLatest(key.sourceSystem(), key.acronym())
              .filter(latest -> latest.versionId().equals(entry.getValue()))
          : catalog.resolveVersion(key.sourceSystem(), key.acronym(), entry.getValue());
      if (held.isPresent() && index.hasSearchableContent(key, entry.getValue()) && holdsContent(held.get())) return;
    }
    throw new SQLException("The index holds no searchable content for a release the catalog serves");
  }

  private static boolean isReadable(CatalogStore.SnapshotInfo snapshot) {
    String file = snapshot.filePath();
    return file != null && Files.isRegularFile(Path.of(file)) && Files.isReadable(Path.of(file));
  }

  /** A concept, or for a versioned release a property alone, as ingest and the integrity check define content. */
  private static boolean holdsContent(CatalogStore.SnapshotInfo snapshot) {
    if (!isReadable(snapshot)) return false;
    try (SnapshotStore store = SnapshotStore.openForRead(snapshot.requireFilePath())) {
      // One row rather than a count, which would scan a vocabulary of millions of terms.
      return !store.conceptStatesAfter(null, 1).isEmpty()
          || !UnversionedSource.current(snapshot.sourceSystem()) && store.properties().count() > 0;
    } catch (SQLException unreadable) {
      return false;
    }
  }
}
