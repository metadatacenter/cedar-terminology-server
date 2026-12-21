package org.metadatacenter.terms.ingest;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.jspecify.annotations.Nullable;
import org.openrdf.model.Statement;
import org.openrdf.rio.RDFHandlerException;
import org.openrdf.rio.RDFParseException;
import org.openrdf.rio.helpers.RDFHandlerBase;
import org.openrdf.rio.turtle.TurtleParser;

/**
 * Evidence from the root document only. Never treat a term namespace, an import, a
 * retrieval URL or a generated anonymous ontology ID as a publisher declaration.
 */
record SourceDeclaration(@Nullable String iri, @Nullable String issue) {
  private static final String RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
  private static final String OWL = "http://www.w3.org/2002/07/owl#";
  private static final String SKOS = "http://www.w3.org/2004/02/skos/core#";
  private static final String SCHEME = SKOS + "ConceptScheme";
  private static final String MADS_SCHEME = LcMediaHierarchyExtractor.MADS + "MADSScheme";
  private static final SourceDeclaration MISSING = new SourceDeclaration(null, "missingDeclaration");
  private static final SourceDeclaration AMBIGUOUS = new SourceDeclaration(null, "ambiguousDeclaration");
  private static final SourceDeclaration INVALID = new SourceDeclaration(null, "invalidDeclaration");

  // A SKOS release can declare a scheme without declaring an OWL ontology. LC-MEDIA
  // explicitly extracts just the Library of Congress media scheme, even in a mixed file.
  private static final class Subjects {
    final Set<String> ontologies = new HashSet<>();
    final Set<String> schemes = new HashSet<>();
    final Set<String> memberships = new HashSet<>();
    boolean media;

    void add(String type, String id) {
      if ((OWL + "Ontology").equals(type)) ontologies.add(id);
      if (SCHEME.equals(type)) schemes.add(id);
      if (MADS_SCHEME.equals(type) && LcMediaHierarchyExtractor.SCHEME.toString().equals(id)) media = true;
    }

    SourceDeclaration result(@Nullable String format, String acronym) {
      Set<String> ids = ontologies;
      if (ids.isEmpty() && "SKOS".equalsIgnoreCase(format)) {
        if (media && "LC-MEDIA".equalsIgnoreCase(acronym)) {
          return new SourceDeclaration(LcMediaHierarchyExtractor.SCHEME.toString(), null);
        }
        ids = schemes;
        if (!ids.isEmpty() && !ids.containsAll(memberships)) return AMBIGUOUS;
      }
      if (ids.isEmpty()) return MISSING;
      if (ids.size() > 1) return AMBIGUOUS;
      String iri = ids.iterator().next();
      return iri.isBlank() ? INVALID : new SourceDeclaration(iri, null);
    }
  }

  static SourceDeclaration read(Path file, @Nullable String format, String acronym) throws IOException {
    if (EpaPfasSource.FORMAT.equals(format)) return new SourceDeclaration(EpaPfasSource.COLLECTION_IRI, null);
    String start;
    try (var stream = Files.newInputStream(file)) {
      start = new String(stream.readNBytes(4096), StandardCharsets.UTF_8).replaceFirst("^\ufeff", "").stripLeading();
    }
    if (start.startsWith("format-version:") || "OBO".equalsIgnoreCase(format) && !start.startsWith("<")) {
      return obo(file);
    }
    Subjects declarations = new Subjects();
    try (var stream = Files.newInputStream(file)) {
      if (start.startsWith("<") && !start.startsWith("<http") || start.indexOf(0) >= 0) {
        xml(stream, declarations);
      } else {
        // No default publisher base. A relative subject must have an explicit base.
        var parser = new TurtleParser();
        parser.setRDFHandler(new RDFHandlerBase() {
          @Override public void handleStatement(Statement s) {
            String predicate = s.getPredicate().stringValue();
            if ((RDF + "type").equals(predicate) && s.getObject() instanceof org.openrdf.model.URI) {
              declarations.add(s.getObject().stringValue(),
                  s.getSubject() instanceof org.openrdf.model.URI ? s.getSubject().stringValue() : "");
            } else if ((SKOS + "inScheme").equals(predicate)) {
              declarations.memberships.add(s.getObject() instanceof org.openrdf.model.URI ? s.getObject().stringValue() : "");
            }
          }
        });
        parser.parse(stream, "urn:cedar:unresolved:");
      }
    } catch (XMLStreamException | RDFParseException | RDFHandlerException | IllegalArgumentException e) {
      return new SourceDeclaration(null, "declarationReadFailure");
    }
    return declarations.result(format, acronym);
  }

  // Stream the entire document. A second declaration may follow the class definitions.
  private static void xml(InputStream stream, Subjects declarations) throws XMLStreamException {
    XMLInputFactory xml = XMLInputFactory.newDefaultFactory();
    xml.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    xml.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    xml.setXMLResolver((publicID, systemID, base, namespace) -> {
      throw new XMLStreamException("External identity dependency");
    });
    XMLStreamReader reader = xml.createXMLStreamReader(stream);
    try {
      int depth = 0;
      String base = null;
      String subject = null;
      boolean rdf = false;
      while (reader.hasNext()) {
        int event = reader.next();
        if (event == XMLStreamConstants.END_ELEMENT) depth--;
        if (event != XMLStreamConstants.START_ELEMENT) continue;
        depth++;
        if (depth == 1) {
          base = reader.getAttributeValue(XMLConstants.XML_NS_URI, "base");
          rdf = RDF.equals(reader.getNamespaceURI()) && "RDF".equals(reader.getLocalName());
        }
        int subjectDepth = rdf ? 2 : 1;
        if (depth == subjectDepth) {
          subject = reader.getAttributeValue(RDF, "about");
          if (subject != null && subject.isEmpty()) {
            String local = reader.getAttributeValue(XMLConstants.XML_NS_URI, "base");
            subject = local == null ? base : local;
          }
        }
        String ns = reader.getNamespaceURI();
        String local = reader.getLocalName();
        if (SKOS.equals(ns) && "inScheme".equals(local)) {
          String scheme = reader.getAttributeValue(RDF, "resource");
          declarations.memberships.add(scheme == null ? "" : scheme);
        }
        boolean typed = RDF.equals(ns) && "type".equals(local);
        String type;
        if (typed) type = reader.getAttributeValue(RDF, "resource");
        else if (OWL.equals(ns) && "Ontology".equals(local)) type = OWL + "Ontology";
        else if (SKOS.equals(ns) && "ConceptScheme".equals(local)) type = SCHEME;
        else if (LcMediaHierarchyExtractor.MADS.equals(ns) && "MADSScheme".equals(local)) type = MADS_SCHEME;
        else continue;
        if (!(OWL + "Ontology").equals(type) && !SCHEME.equals(type) && !MADS_SCHEME.equals(type)) continue;
        if (depth != subjectDepth + (typed ? 1 : 0)) {
          declarations.add(type, ""); // Unsupported nested declaration. Never accept just the first one.
          continue;
        }
        String id = subject;
        if (id == null && depth == 1) id = reader.getAttributeValue(null, "ontologyIRI");
        declarations.add(type, id != null && URI.create(id).isAbsolute() ? id : "");
      }
    } finally {
      reader.close();
    }
  }

  private static SourceDeclaration obo(Path file) throws IOException {
    String id = null;
    try (var lines = Files.newBufferedReader(file)) {
      for (String line; (line = lines.readLine()) != null;) {
        line = line.strip();
        if (line.startsWith("[")) break;
        if (!line.startsWith("ontology:")) continue;
        if (id != null) return AMBIGUOUS;
        id = line.substring("ontology:".length()).split("!", 2)[0].strip();
      }
    }
    if (id == null) return MISSING;
    // Some distributions use a file-name form in the ontology tag (e.g. hp.obo).
    // Never accept paths, versioned file names or a data-version in lieu of the tag.
    if (id.endsWith(".obo")) id = id.substring(0, id.length() - 4);
    if (!id.matches("[a-zA-Z][a-zA-Z0-9_-]*")) return INVALID;
    return new SourceDeclaration("http://purl.obolibrary.org/obo/" + id.toLowerCase(Locale.ROOT) + ".owl", null);
  }
}
