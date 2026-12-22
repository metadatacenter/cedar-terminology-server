package org.metadatacenter.terms.ingest;

import org.semanticweb.owlapi.io.OWLOntologyDocumentSourceBase;
import org.semanticweb.owlapi.model.IRI;

import java.util.Optional;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A document read from a local file under a document IRI chosen by the extraction rather than the file's location.
 *
 * <p>OWLAPI resolves a relative IRI against the document IRI of the source it reads. A {@code FileDocumentSource}
 * takes that IRI from the file's path, so the same bytes read from two directories gave two sets of concept IRIs and
 * two identities. This source reads the same file, opened afresh for each parser OWLAPI tries, as that source does,
 * but reports the IRI the extraction chose ({@link DocumentBase}). No format or MIME type is declared, so OWLAPI tries
 * its parsers in the order it always has.
 */
final class LocatedDocumentSource extends OWLOntologyDocumentSourceBase {

  private final Path file;
  private final IRI documentIri;

  LocatedDocumentSource(Path file, IRI documentIri) {
    super(documentIri, null, null);
    this.file = file;
    this.documentIri = documentIri;
  }

  @Override
  public Optional<InputStream> getInputStream() {
    try {
      return Optional.of(Files.newInputStream(file));
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @Override
  public Optional<Reader> getReader() {
    return getInputStream().map(in -> new BufferedReader(new InputStreamReader(
        org.semanticweb.owlapi.io.DocumentSources.wrap(in), StandardCharsets.UTF_8)));
  }

  @Override
  public String toString() {
    return documentIri + " (" + file.getFileName() + ")";
  }
}
