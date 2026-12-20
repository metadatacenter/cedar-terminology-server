package org.metadatacenter.terms.ingest;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLAnnotationAssertionAxiom;
import org.semanticweb.owlapi.model.OWLLiteral;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyCreationException;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.model.OWLOntologyManager;
import org.semanticweb.owlapi.model.parameters.Imports;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The properties under which a source declares a concept's local code / notation.
 *
 * Capturing these verbatim avoids guessing codes by slicing IRIs and preserves the exact local
 * code that ontologies and FHIR CodeSystems publish (for example ICD-10-CM {@code E11.9},
 * LOINC {@code 29463-7}, or OBO {@code DOID:530}).
 */
final class NotationProperties {

  private static final String SKOS = "http://www.w3.org/2004/02/skos/core#";
  private static final String OBO_IN_OWL = "http://www.geneontology.org/formats/oboInOwl#";

  private static final Map<IRI, String> CURIES = Map.of(
      IRI.create(SKOS + "notation"), "skos:notation",
      IRI.create(OBO_IN_OWL + "id"), "oboInOwl:id");

  private static final String[] MARKERS = {"notation", "oboinowl", "format-version:"};
  private static final String[] IMPORT_OR_ESCAPE_MARKERS = {
      "imports", "import(", "import (", "<import", "import:", "<!entity", "&#"
  };
  private static final int OVERLAP = 32;

  private NotationProperties() {}

  static @Nullable String curieFor(IRI property) {
    return CURIES.get(property);
  }

  /**
   * Fast ASCII streaming pre-scan so backfill skips OWLAPI only on plain single-document files that cannot
   * declare {@code skos:notation}, {@code oboInOwl:id}, or OBO flat-file {@code id:} statements.
   */
  static boolean mayContainNotation(Path file) throws IOException {
    return scanMarkers(file, MARKERS, false);
  }

  /**
   * Conservative pre-scan used before certifying an empty notation map without parsing: returns {@code true}
   * whenever the document may declare notations, may declare imports (OWL/RDF, Functional, OWL/XML, Manchester,
   * OBO), uses XML entities/character escapes that could obscure predicates or imports, or contains NUL bytes /
   * UTF-16 encoding where ASCII scanning is not safe.
   */
  static boolean mayContainNotationOrImports(Path file) throws IOException {
    String[] all = new String[MARKERS.length + IMPORT_OR_ESCAPE_MARKERS.length];
    System.arraycopy(MARKERS, 0, all, 0, MARKERS.length);
    System.arraycopy(IMPORT_OR_ESCAPE_MARKERS, 0, all, MARKERS.length, IMPORT_OR_ESCAPE_MARKERS.length);
    return scanMarkers(file, all, true);
  }

  private static boolean scanMarkers(Path file, String[] markers, boolean rejectBinaryOrUtf16) throws IOException {
    byte[] buf = new byte[64 * 1024];
    String carry = "";
    boolean firstChunk = true;
    try (InputStream in = Files.newInputStream(file)) {
      int n;
      while ((n = in.read(buf)) >= 0) {
        if (n == 0) continue;
        if (rejectBinaryOrUtf16) {
          if (firstChunk && n >= 2) {
            int b0 = buf[0] & 0xFF;
            int b1 = buf[1] & 0xFF;
            if ((b0 == 0xFE && b1 == 0xFF) || (b0 == 0xFF && b1 == 0xFE)) {
              return true;
            }
          }
          for (int i = 0; i < n; i++) {
            if (buf[i] == 0) {
              return true;
            }
          }
        }
        firstChunk = false;
        String chunk = carry + new String(buf, 0, n, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
        for (String marker : markers) {
          if (chunk.indexOf(marker) >= 0) {
            return true;
          }
        }
        carry = chunk.length() > OVERLAP ? chunk.substring(chunk.length() - OVERLAP) : chunk;
      }
    }
    return false;
  }

  /**
   * Extracts only {@code skos:notation} and {@code oboInOwl:id} literals without running label,
   * definition, edge, relation, source-order, or transitive-closure extraction. The document is read under the
   * context's base, and its imports, whose notations are read too, are answered by the context's session.
   */
  static List<SnapshotStore.NotationRow> extractFromFile(Path file, ExtractionContext context)
      throws OWLOntologyCreationException, IOException {
    OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
    try {
      OWLOntologyLoaderConfiguration config = new OWLOntologyLoaderConfiguration()
          .setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT);
      OWLOntology ont = context.imports().load(manager, file, context.base().documentIri(), config);
      List<SnapshotStore.NotationRow> out = new ArrayList<>();
      for (OWLAnnotationAssertionAxiom ax : ont.getAxioms(AxiomType.ANNOTATION_ASSERTION, Imports.INCLUDED)) {
        if (!(ax.getSubject() instanceof IRI subject) || !(ax.getValue() instanceof OWLLiteral literal)) {
          continue;
        }
        String curie = curieFor(ax.getProperty().getIRI());
        if (curie == null) continue;
        String text = literal.getLiteral().trim();
        if (!text.isEmpty()) {
          out.add(new SnapshotStore.NotationRow(subject.toString(), curie, text));
        }
      }
      for (var ax : ont.getAxioms(AxiomType.DATA_PROPERTY_ASSERTION, Imports.INCLUDED)) {
        if (ax.getSubject().isAnonymous() || ax.getProperty().isAnonymous()) continue;
        String curie = curieFor(ax.getProperty().asOWLDataProperty().getIRI());
        if (curie == null) continue;
        String text = ax.getObject().getLiteral().trim();
        if (!text.isEmpty()) {
          out.add(new SnapshotStore.NotationRow(
              ax.getSubject().asOWLNamedIndividual().getIRI().toString(), curie, text));
        }
      }
      return out;
    } finally {
      for (OWLOntology loaded : new ArrayList<>(manager.getOntologies())) {
        manager.removeOntology(loaded);
      }
    }
  }
}
