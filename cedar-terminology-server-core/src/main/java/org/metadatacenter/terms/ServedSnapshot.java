package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.domainObjects.TermVersion;
import org.metadatacenter.terms.store.SnapshotStore;

import java.util.List;

/**
 * A snapshot together with the source and release it holds, resolved in one step.
 *
 * <p>The two come from one catalog lookup so that a hit is never credited to a release other than the one that
 * answered it: resolving {@code latest} twice could straddle a re-ingest.
 *
 * @param store     the snapshot
 * @param sourceIri the canonical IRI of the vocabulary the snapshot holds, or null where the catalog records none
 * @param version   the snapshot's release, or null where the provider does not know it
 */
public record ServedSnapshot(SnapshotStore store, @Nullable String sourceIri, @Nullable TermVersion version,
                             boolean unversioned) {

  public ServedSnapshot(SnapshotStore store, @Nullable String sourceIri, @Nullable TermVersion version) {
    this(store, sourceIri, version, false);
  }

  /** A snapshot whose source and release are unknown. */
  public static ServedSnapshot unattributed(SnapshotStore store) {
    return new ServedSnapshot(store, null, null);
  }

  /** Records on each hit the source and release this snapshot holds, leaving anything unknown absent. */
  public void attribute(List<SearchResult> hits) {
    for (SearchResult hit : hits) {
      attribute(hit);
    }
  }

  /** As {@link #attribute(List)}, for one hit. */
  public void attribute(SearchResult hit) {
    if (unversioned) {
      hit.setSourceSystem(org.metadatacenter.terms.store.UnversionedSource.SYSTEM);
      hit.setSourceIri(null);
      hit.setVersion(null);
      return;
    }
    if (sourceIri != null) {
      hit.setSourceIri(sourceIri);
    }
    if (version != null) {
      hit.setVersion(version);
    }
  }
}
