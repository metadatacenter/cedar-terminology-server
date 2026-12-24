package org.metadatacenter.terms.ingest;

import org.jspecify.annotations.Nullable;
import org.semanticweb.owlapi.model.AddOntologyAnnotation;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyCreationException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * OWLAPI 5 excludes ontology annotation values when choosing between candidate ontology IRIs.
 * In the QUDT 2.1.8 Turtle document, the ontology's own rdfs:isDefinedBy value is its IRI,
 * so the reader can name the root after an import. Defer precisely that assertion until the
 * root is named. Restrict the workaround to the exact reviewed bytes and keep imports visible.
 */
final class QudtRoot {
  private QudtRoot() {}

  private static final String SHA = "75cf5009414e04583e794ac8a328e446a8c8c54d662f7b1266df57d35dfb1fa3";
  private static final String ROOT = "http://qudt.org/2.1/schema/qudt";
  private static final String HEADER = "<" + ROOT + ">\n  a owl:Ontology ;\n"
      + "  vaem:hasGraphMetadata vaem:GMD_QUDT-SCHEMA ;\n";
  private static final String SELF = "  rdfs:isDefinedBy <" + ROOT + "> ;\n";
  private static final Set<String> IMPORTS = Set.of("http://qudt.org/2.1/schema/extensions/imports",
      "http://www.linkedmodel.org/schema/dtype", "http://www.linkedmodel.org/schema/vaem",
      "http://www.w3.org/2004/02/skos/core");

  static @Nullable Path prepare(Path file, Path work) throws IOException {
    if (Files.size(file) != 129787) return null;
    byte[] bytes = Files.readAllBytes(file);
    if (!SHA.equals(org.metadatacenter.terms.store.CanonicalFrames.hex(
        org.metadatacenter.terms.store.CanonicalFrames.sha256().digest(bytes)))) return null;
    String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    return Files.writeString(Files.createTempFile(work, "qudt-", ".ttl"), defer(text));
  }

  static String defer(String text) throws IOException {
    int start = text.indexOf(HEADER + SELF);
    if (start < 0 || text.lastIndexOf(HEADER) != start) throw new IOException("Unexpected QUDT header");
    int at = start + HEADER.length();
    return text.substring(0, at) + text.substring(at + SELF.length());
  }

  static void restore(OWLOntology ontology) throws OWLOntologyCreationException {
    var id = ontology.getOntologyID();
    IRI root = IRI.create(ROOT);
    if (!root.equals(id.getOntologyIRI().orElse(null)) || !root.equals(id.getVersionIRI().orElse(null))
        || !IMPORTS.equals(ontology.importsDeclarations().map(d -> d.getIRI().toString()).collect(Collectors.toSet())))
      throw new OWLOntologyCreationException("Unexpected QUDT root, version or imports");
    var manager = ontology.getOWLOntologyManager();
    var factory = manager.getOWLDataFactory();
    var property = factory.getOWLAnnotationProperty(IRI.create("http://www.w3.org/2000/01/rdf-schema#isDefinedBy"));
    var annotation = factory.getOWLAnnotation(property, root);
    manager.applyChange(new AddOntologyAnnotation(ontology, annotation));
    if (!ontology.getAnnotations().contains(annotation))
      throw new OWLOntologyCreationException("QUDT self-reference was not restored");
  }
}
