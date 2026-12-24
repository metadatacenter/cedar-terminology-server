package org.metadatacenter.terms.ingest;

import org.metadatacenter.terms.store.SnapshotStore;

import java.io.IOException;
import java.nio.file.Path;

/**
 * What an extraction reads besides the bytes of the download, fixed before it starts: the IRI the document is read
 * under ({@link DocumentBase}), the session that answers its imports ({@link ImportSession}), and the canonical form
 * the result is identified in ({@link SnapshotStore#META_CONTENT_FORMAT}). A new ingest reads under the submission's
 * base, captures its imports and identifies the result in {@link SnapshotStore#CURRENT_CONTENT_FORMAT}; a replay of an
 * existing snapshot reads under the base it recorded, replays the imports it archived and identifies the result in
 * the form the snapshot was identified in, so the two identities can be compared.
 */
record ExtractionContext(DocumentBase base, ImportSession imports, String contentFormat,
                         NotationProperties notationProperties) implements AutoCloseable {

  ExtractionContext(DocumentBase base, ImportSession imports, String contentFormat) {
    this(base, imports, contentFormat, NotationProperties.STANDARD);
  }

  /**
   * A context for a file with no download behind it: read under the deterministic base of its bytes, with every import the file does
   * not bundle answered as missing and nothing fetched, identified in the current form.
   */
  static ExtractionContext offline(Path file) throws IOException {
    return new ExtractionContext(DocumentBase.deterministic("local", "file", IngestJob.sha256(file)),
        ImportSession.legacy(false, null), SnapshotStore.CURRENT_CONTENT_FORMAT);
  }

  /** Closes the import session, removing its work files. */
  @Override
  public void close() {
    imports.close();
  }
}
