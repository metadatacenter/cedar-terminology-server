package org.metadatacenter.terms.ingest;

import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLAxiom;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyCreationException;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;

/**
 * OWLAPI can absorb an imported RDF document without an ontology header into the importing
 * graph and remove the import declaration. Preserve the axioms seen by the importing parser
 * before that happens. Only direct, nonempty leaves can use this evidence.
 */
record AnonymousImport(Set<OWLAxiom> axioms) {
  private static final Logger log = LoggerFactory.getLogger(AnonymousImport.class);

  static boolean isLeaf(OWLOntology document) {
    return document.isAnonymous() && document.getAxiomCount() > 0
        && document.getAnnotations().isEmpty() && document.getImportsDeclarations().isEmpty();
  }

  boolean verifiedIn(OWLOntology root, Path file, ImportSession.Request request) {
    if (request.sha256() == null || !("archived-fetch".equals(request.origin()) || "local".equals(request.origin()))
        || axioms.isEmpty() || !axioms.stream().allMatch(root::containsAxiom)) return false;
    try {
      if (!request.sha256().equals(ImportArchive.sha256(file))) return false;
      var isolated = OWLManager.createOWLOntologyManager();
      // An independent parse may never resolve another document, including a file: IRI.
      isolated.getIRIMappers().add(iri -> {
        throw new IllegalStateException("Unexpected dependency in anonymous import");
      });
      var config = new OWLOntologyLoaderConfiguration()
          .setMissingImportHandlingStrategy(MissingImportHandlingStrategy.THROW_EXCEPTION);
      var source = new LocatedDocumentSource(file, IRI.create(request.requestedIri()));
      OWLOntology parsed = isolated.loadOntologyFromOntologyDocument(source, config);
      return isLeaf(parsed) && axioms.equals(parsed.getAxioms());
    } catch (IOException | OWLOntologyCreationException | RuntimeException e) {
      log.warn("Cannot confirm merged import {}: {}", request.requestedIri(), e.toString());
      return false;
    }
  }
}
