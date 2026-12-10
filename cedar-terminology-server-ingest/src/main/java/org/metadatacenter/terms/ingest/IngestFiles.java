package org.metadatacenter.terms.ingest;

import java.nio.file.Path;

/** Paths the ingest tools derive from the files they are given. */
final class IngestFiles {

  private IngestFiles() {
  }

  /** The directory holding a file. Every absolute path to a file has one. */
  static Path directoryOf(Path file) {
    Path directory = file.toAbsolutePath().getParent();
    if (directory == null)
      throw new IllegalArgumentException("A file needs a directory: " + file);
    return directory;
  }
}
