package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLOntologyCreationException;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class QudtRootTest {
  private static final String HEADER = """
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      @prefix vaem: <http://www.linkedmodel.org/schema/vaem#> .
      <http://qudt.org/2.1/schema/qudt>
        a owl:Ontology ;
        vaem:hasGraphMetadata vaem:GMD_QUDT-SCHEMA ;
        rdfs:isDefinedBy <http://qudt.org/2.1/schema/qudt> ;
        owl:imports <http://qudt.org/2.1/schema/extensions/imports> ;
        owl:imports <http://www.linkedmodel.org/schema/dtype> ;
        owl:imports <http://www.linkedmodel.org/schema/vaem> ;
        owl:imports <http://www.w3.org/2004/02/skos/core> ;
        owl:versionIRI <http://qudt.org/2.1/schema/qudt> .
      <urn:other> a owl:Class ;
        rdfs:isDefinedBy <http://qudt.org/2.1/schema/qudt> ;
      .
      """;

  @Test void onlyTheReviewedDocumentCanTriggerDeferral(@TempDir Path dir) throws Exception {
    Path different = Files.writeString(dir.resolve("similar.ttl"), HEADER);
    assertNull(QudtRoot.prepare(different, dir));
    Files.writeString(different, HEADER + " ".repeat(129787 - HEADER.length()));
    assertNull(QudtRoot.prepare(different, dir));
    assertThrows(IOException.class, () -> QudtRoot.defer(HEADER + HEADER));
    assertThrows(IOException.class, () -> QudtRoot.defer("unrelated"));
  }

  @Test void restoresOnlyTheSelfAnnotationKeepingVersionAndAllRefusals(@TempDir Path dir) throws Exception {
    String deferred = QudtRoot.defer(HEADER);
    assertTrue(deferred.contains("<urn:other> a owl:Class ;\n  rdfs:isDefinedBy"));
    var document = Files.writeString(dir.resolve("root.ttl"), deferred);
    var manager = OWLManager.createOWLOntologyManager();
    var config = new OWLOntologyLoaderConfiguration()
        .setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT);
    try (var session = ImportSession.legacy(false, null)) {
      var root = session.load(manager, document, "cedar-ingest:/test/document", config);
      QudtRoot.restore(root);
      var expected = IRI.create("http://qudt.org/2.1/schema/qudt");
      assertEquals(expected, root.getOntologyID().getOntologyIRI().orElseThrow());
      assertEquals(expected, root.getOntologyID().getVersionIRI().orElseThrow());
      var factory = manager.getOWLDataFactory();
      var property = factory.getOWLAnnotationProperty(IRI.create("http://www.w3.org/2000/01/rdf-schema#isDefinedBy"));
      var annotation = factory.getOWLAnnotation(property, expected);
      assertTrue(root.getAnnotations().contains(annotation));
      assertTrue(root.annotationAssertionAxioms(IRI.create("urn:other")).anyMatch(a -> a.getAnnotation().equals(annotation)));
      assertEquals(4, session.refused().size());
      assertEquals(4, root.getImportsDeclarations().size());
      var wrong = manager.createOntology(IRI.create("urn:wrong"));
      assertThrows(OWLOntologyCreationException.class, () -> QudtRoot.restore(wrong));
    }
  }
}
