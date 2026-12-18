package org.metadatacenter.terms.ingest;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.FileDocumentSource;
import org.semanticweb.owlapi.io.StreamDocumentSource;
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
  private static final int OVERLAP = 32;

  private NotationProperties() {}

  static @Nullable String curieFor(IRI property) {
    return CURIES.get(property);
  }

  /**
   * Fast ASCII streaming pre-scan so backfill skips OWLAPI entirely on files that cannot contain
   * {@code skos:notation}, {@code oboInOwl:id}, or OBO flat-file {@code id:} declarations.
   */
  static boolean mayContainNotation(Path file) throws IOException {
    byte[] buf = new byte[64 * 1024];
    String carry = "";
    try (InputStream in = Files.newInputStream(file)) {
      int n;
      while ((n = in.read(buf)) >= 0) {
        if (n == 0) continue;
        String chunk = carry + new String(buf, 0, n, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
        for (String marker : MARKERS) {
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
   * definition, edge, relation, source-order, or transitive-closure extraction.
   */
  static List<SnapshotStore.NotationRow> extractFromFile(Path file, @Nullable String documentIri)
      throws OWLOntologyCreationException, IOException {
    OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
    try {
      OntologyArchive.configure(manager, file);
      OWLOntologyLoaderConfiguration config = new OWLOntologyLoaderConfiguration()
          .setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT);
      OWLOntology ont;
      if (documentIri != null && !documentIri.isBlank()) {
        try (InputStream input = Files.newInputStream(file)) {
          ont = manager.loadOntologyFromOntologyDocument(
              new StreamDocumentSource(input, IRI.create(documentIri)), config);
        }
      } else {
        ont = manager.loadOntologyFromOntologyDocument(new FileDocumentSource(file.toFile()), config);
      }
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
