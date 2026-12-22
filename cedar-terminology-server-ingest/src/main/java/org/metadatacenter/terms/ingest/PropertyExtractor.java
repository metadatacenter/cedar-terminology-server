package org.metadatacenter.terms.ingest;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.ToLongFunction;
import org.metadatacenter.terms.store.SnapshotProperties;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.rio.*;
import org.eclipse.rdf4j.rio.helpers.AbstractRDFHandler;
import org.eclipse.rdf4j.rio.helpers.XMLParserSettings;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.*;

/**
 * Extract property signatures and asserted superproperties from retained bytes, without fetching
 * imports.
 */
public final class PropertyExtractor {
  // Earlier snapshots predate property policy tracking. This revision omits SWRL identity atoms.
  static final String POLICY = "owl-properties-2";

  /**
   * Extracts the properties of {@code file} read under a URN of its own bytes. Ingest and every backfill call
   * {@link #extract(Path, String)} with the document base of the release instead ({@link DocumentBase}).
   */
  public List<SnapshotProperties.Property> extract(Path file) throws Exception {
    return extract(file, DocumentBase.deterministic("local", "file", IngestJob.sha256(file)).documentIri());
  }

  /**
   * Extracts the properties of {@code file}, resolving its relative IRIs against {@code documentIri} rather than the
   * file's location, so a property's IRI does not depend on where the download sits.
   */
  public List<SnapshotProperties.Property> extract(Path file, String documentIri) throws Exception {
    String head;
    try (InputStream in = Files.newInputStream(file)) {
      head =
          new String(in.readNBytes(8192), java.nio.charset.StandardCharsets.UTF_8).stripLeading();
    }
    // Keep RDF/XML on the native OWLAPI path. Whitespace in annotation text affects property hashes.
    if (head.contains("<rdf:RDF") || head.contains("<RDF")) return extractOwl(file, documentIri);
    if (head.startsWith("@prefix")
        || head.startsWith("@base")
        || head.startsWith("PREFIX")
        || head.startsWith("BASE")
        || head.startsWith("<http")) {
      try {
        return extractRdf(file, RDFFormat.TURTLE, documentIri);
      } catch (RDFParseException failure) {
        // Only these reviewed Turtle documents may use the same native reader as class
        // extraction. Never relax validation on new submissions or load huge files on error.
        if (!reviewedTurtle(file)) throw failure;
        return extractOwl(file, documentIri);
      }
    }
    // OBO, OWL/XML and functional syntax use OWLAPI's native parsers.
    return extractOwl(file, documentIri);
  }

  private static boolean reviewedTurtle(Path file) throws IOException {
    long size = Files.size(file);
    // BIN 2 has a date-only ontology version. DRMO 1 has a malformed annotation language tag.
    return (size == 236889 && IngestJob.sha256(file).equals(
        "b1b00eccf5aae021fff7aa12b32c4755177b9ded4c6597c7aaeda05a55ef8f6d"))
        || (size == 295118 && IngestJob.sha256(file).equals(
        "5caf3459e015adc69fc1177718bf4acbce248472fe21f1deac40989562164694"));
  }

  private static final String RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
  private static final String OWL = "http://www.w3.org/2002/07/owl#";
  private static final String SUBPROPERTY = "http://www.w3.org/2000/01/rdf-schema#subPropertyOf";

  private static final Set<String> SYNTAX_IRIS = new HashSet<>();

  static {
    for (var value : org.semanticweb.owlapi.vocab.OWLRDFVocabulary.values())
      SYNTAX_IRIS.add(value.getIRI().toString());
    for (var value : org.semanticweb.owlapi.vocab.OWLFacet.values())
      SYNTAX_IRIS.add(value.getIRI().toString());
    for (var value : org.semanticweb.owlapi.vocab.SWRLVocabulary.values())
      SYNTAX_IRIS.add(value.getIRI().toString());
  }

  private static boolean vocabulary(String iri) {
    return SYNTAX_IRIS.contains(iri);
  }

  private static void stream(Path file, RDFFormat format, RDFHandler handler, String documentIri) throws Exception {
    RDFParser parser = Rio.createParser(format);
    // Anonymous restriction identifiers must be identical across the two passes.
    parser.setPreserveBNodeIDs(true);
    parser.setValueFactory(
        new org.eclipse.rdf4j.model.impl.SimpleValueFactory() {
          private long next;

          @Override
          public synchronized org.eclipse.rdf4j.model.BNode createBNode() {
            return super.createBNode("generated-" + next++);
          }

          @Override
          public org.eclipse.rdf4j.model.BNode createBNode(String id) {
            return super.createBNode("named-" + id);
          }
        });
    parser.getParserConfig().set(XMLParserSettings.LOAD_EXTERNAL_DTD, false);
    parser.getParserConfig().set(XMLParserSettings.SECURE_PROCESSING, true);
    parser.getParserConfig().set(org.eclipse.rdf4j.rio.helpers.BasicParserSettings.VERIFY_DATATYPE_VALUES, true);
    parser.getParserConfig().set(org.eclipse.rdf4j.rio.helpers.BasicParserSettings.VERIFY_LANGUAGE_TAGS, true);
    parser.setRDFHandler(handler);
    try (InputStream in = Files.newInputStream(file)) {
      parser.parse(in, documentIri);
    }
  }

  /**
   * Two Turtle/NTriples streaming passes retain the property subgraph and a bounded set of usage
   * witnesses. OWLAPI still interprets property kinds and axioms, but never loads the millions of
   * class annotations in files such as MEDGEN. Witness subjects retain their types so undeclared
   * annotation properties are interpreted in the same context as in the full ontology.
   */
  private List<SnapshotProperties.Property> extractRdf(Path file, RDFFormat format, String documentIri)
      throws Exception {
    Set<String> properties = new HashSet<>();
    Map<String, Statement> witnesses = new HashMap<>();
    Set<org.eclipse.rdf4j.model.Resource> witnessSubjects = new HashSet<>();
    Set<org.eclipse.rdf4j.model.Resource> restrictions = new HashSet<>();
    stream(
        file,
        format,
        new AbstractRDFHandler() {
          @Override
          public void handleStatement(Statement st) {
            String predicate = st.getPredicate().stringValue();
            String object = st.getObject().stringValue();
            if (!vocabulary(predicate)) {
              properties.add(predicate);
              String key =
                  predicate + (st.getObject() instanceof Literal ? " literal" : " resource");
              if (!witnesses.containsKey(key)) {
                witnesses.put(key, st);
                witnessSubjects.add(st.getSubject());
              }
            }
            if (predicate.equals(RDF_TYPE)
                && st.getSubject() instanceof org.eclipse.rdf4j.model.IRI
                && (object.equals(OWL + "ObjectProperty")
                    || object.equals(OWL + "DatatypeProperty")
                    || object.equals(OWL + "AnnotationProperty")
                    || object.equals(OWL + "TransitiveProperty")
                    || object.equals(OWL + "FunctionalProperty")
                    || object.equals(OWL + "InverseFunctionalProperty")
                    || object.equals(OWL + "SymmetricProperty")
                    || object.equals(OWL + "AsymmetricProperty")
                    || object.equals(OWL + "ReflexiveProperty")
                    || object.equals(OWL + "IrreflexiveProperty")
                    || object.equals("http://www.w3.org/1999/02/22-rdf-syntax-ns#Property")))
              properties.add(st.getSubject().stringValue());
            if (predicate.equals(SUBPROPERTY)
                || predicate.equals(OWL + "inverseOf")
                || predicate.equals(OWL + "equivalentProperty")) {
              if (st.getSubject() instanceof org.eclipse.rdf4j.model.IRI) properties.add(st.getSubject().stringValue());
              if (st.getObject() instanceof org.eclipse.rdf4j.model.IRI) properties.add(object);
            }
            if (predicate.equals(OWL + "onProperty") && st.getObject() instanceof org.eclipse.rdf4j.model.IRI) {
              properties.add(object);
              // One restriction witness per property; its filler distinguishes data and object use.
              String key = predicate + object;
              if (!witnesses.containsKey(key)) {
                witnesses.put(key, st);
                restrictions.add(st.getSubject());
              }
            }
          }
        },
        documentIri);
    Path reduced =
        Files.createTempFile(
            "cedar-property-subgraph-", format.equals(RDFFormat.RDFXML) ? ".rdf" : ".nt");
    try {
      try (OutputStream out = Files.newOutputStream(reduced)) {
        RDFWriter writer =
            Rio.createWriter(
                format.equals(RDFFormat.RDFXML) ? RDFFormat.RDFXML : RDFFormat.NTRIPLES, out);
        writer.startRDF();
        var values = org.eclipse.rdf4j.model.impl.SimpleValueFactory.getInstance();
        var context = values.createIRI("urn:cedar:property-extraction-context");
        writer.handleStatement(
            values.createStatement(
                context, values.createIRI(RDF_TYPE), values.createIRI(OWL + "Class")));
        for (Statement st : witnesses.values()) {
          // Blank-node annotation axioms need their entire reification to be reparsed. Their
          // predicates can instead be witnessed as annotations on a synthetic class.
          writer.handleStatement(
              st.getSubject() instanceof org.eclipse.rdf4j.model.IRI || vocabulary(st.getPredicate().stringValue())
                  ? st
                  : values.createStatement(context, st.getPredicate(), st.getObject()));
        }
        for (var restriction : restrictions)
          writer.handleStatement(
              values.createStatement(
                  context,
                  values.createIRI("http://www.w3.org/2000/01/rdf-schema#subClassOf"),
                  restriction));
        stream(
            file,
            format,
            new AbstractRDFHandler() {
              @Override
              public void handleStatement(Statement st) throws RDFHandlerException {
                String predicate = st.getPredicate().stringValue();
                boolean property =
                    st.getSubject() instanceof org.eclipse.rdf4j.model.IRI
                        && properties.contains(st.getSubject().stringValue())
                        && (st.getObject() instanceof Literal
                            || (st.getObject() instanceof org.eclipse.rdf4j.model.IRI
                                && (predicate.equals(RDF_TYPE)
                                    || predicate.equals(SUBPROPERTY)
                                    || predicate.equals(OWL + "inverseOf")
                                    || predicate.equals(OWL + "equivalentProperty"))));
                boolean witnessType =
                    st.getSubject() instanceof org.eclipse.rdf4j.model.IRI
                        && witnessSubjects.contains(st.getSubject())
                        && predicate.equals(RDF_TYPE)
                        && !st.getObject().stringValue().equals(OWL + "Axiom");
                boolean restriction =
                    restrictions.contains(st.getSubject())
                        && (st.getObject() instanceof org.eclipse.rdf4j.model.IRI || st.getObject() instanceof Literal);
                if (property || witnessType || restriction) writer.handleStatement(st);
              }
            },
            documentIri);
        writer.endRDF();
      }
      // Every IRI in the reduced document was resolved against documentIri when it was written.
      return extractOwl(reduced, documentIri);
    } finally {
      Files.deleteIfExists(reduced);
    }
  }

  List<SnapshotProperties.Property> extractOwl(Path file) throws Exception {
    return extractOwl(file, DocumentBase.deterministic("local", "file", IngestJob.sha256(file)).documentIri());
  }

  List<SnapshotProperties.Property> extractOwl(Path file, String documentIri) throws Exception {
    OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
    // Mapping every import to an empty local document prevents even attempted network retrieval.
    Path empty = Files.createTempFile("cedar-property-import-", ".owl");
    try {
      Files.writeString(
          empty,
          "<?xml version=\"1.0\"?><rdf:RDF"
              + " xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"/>");
      manager.getIRIMappers().add(iri -> IRI.create(empty.toUri()));
      SourceOrder.Recorder recorder = SourceOrder.recordOn(manager);
      OWLOntology ontology =
          manager.loadOntologyFromOntologyDocument(
              new LocatedDocumentSource(file, IRI.create(documentIri)),
              new OWLOntologyLoaderConfiguration()
                  // Preserve the asserted property kinds; repairing punning can sort enormous
                  // class signatures even though this extractor only needs properties.
                  .setRepairIllegalPunnings(false)
                  .setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT));
      return extract(ontology, recorder.orderOf(ontology));
    } finally {
      Files.deleteIfExists(empty);
    }
  }

  /**
   * The label a property is served under: the concept rule, {@link LabelChoice}, applied to the
   * literals it asserts, so a property and a concept asserting the same labels are served under the
   * same one. Of two equally ranked literals the one the source states first wins, so that extracting
   * the same release twice chooses the same label whatever order the axioms are read in. A property
   * with no label is named by the last segment of its IRI.
   *
   * @param position each literal's position in the source, or {@link SourceOrder#UNKNOWN}
   */
  static String labelOf(String iri, List<SnapshotProperties.Literal> literals,
                        ToLongFunction<SnapshotProperties.Literal> position) {
    LabelChoice.Best best = new LabelChoice.Best();
    for (SnapshotProperties.Literal l : literals) {
      best.offer(l.predicate(), l.lang(), l.value(), position.applyAsLong(l));
    }
    String name = best.name();
    return name != null
        ? name
        : iri.substring(Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/')) + 1);
  }

  /** Extracts with no source order: equally ranked labels are decided by code-point order. */
  public List<SnapshotProperties.Property> extract(OWLOntology ontology) {
    return extract(ontology, SourceOrder.NONE);
  }

  /**
   * Extracts the properties an ontology declares, deciding between equally ranked labels by the
   * order of the source it was read from.
   *
   * A Turtle source reaches here as the reduced document {@link #extractRdf} writes, and its order
   * decides. That keeps the source's order between the labels of one property: they are written in
   * source order, and a label written ahead of them as a witness is the source's first literal of
   * its predicate, so it comes first in the source as well.
   */
  public List<SnapshotProperties.Property> extract(OWLOntology ontology, SourceOrder order) {
    List<SnapshotProperties.Property> out = new ArrayList<>();
    for (OWLEntity entity : ontology.getSignature()) {
      String kind =
          entity.isOWLObjectProperty()
              ? "object"
              : entity.isOWLDataProperty()
                  ? "datatype"
                  : entity.isOWLAnnotationProperty() ? "annotation" : null;
      if (kind == null || entity.isBuiltIn() || isRuleIdentityPredicate(ontology, entity)) continue;
      List<SnapshotProperties.Literal> literals = new ArrayList<>();
      Map<SnapshotProperties.Literal, Long> positions = new HashMap<>();
      boolean obsolete = false;
      for (OWLAnnotationAssertionAxiom ax :
          ontology.getAnnotationAssertionAxioms(entity.getIRI())) {
        if (ax.getValue() instanceof OWLLiteral literal) {
          String predicate = ax.getProperty().getIRI().toString();
          SnapshotProperties.Literal l =
              new SnapshotProperties.Literal(predicate, literal.getLang(), literal.getLiteral());
          literals.add(l);
          positions.merge(
              l,
              order.position(ontology, entity.getIRI(), ax.getProperty().getIRI(), literal),
              Math::min);
          if (predicate.equals("http://www.w3.org/2002/07/owl#deprecated")
              && (literal.getLiteral().equals("true") || literal.getLiteral().equals("1")))
            obsolete = true;
        }
      }
      OwlHierarchyExtractor.requireNamedIdentifier(entity.getIRI());
      String iri = entity.getIRI().toString();
      String label =
          labelOf(iri, literals, l -> positions.getOrDefault(l, SourceOrder.UNKNOWN));
      Set<String> parents = new TreeSet<>();
      if (entity.isOWLObjectProperty())
        for (OWLSubObjectPropertyOfAxiom ax :
            ontology.getObjectSubPropertyAxiomsForSubProperty(entity.asOWLObjectProperty())) {
          if (!ax.getSuperProperty().isAnonymous())
            parents.add(ax.getSuperProperty().asOWLObjectProperty().getIRI().toString());
        }
      if (entity.isOWLDataProperty())
        for (OWLSubDataPropertyOfAxiom ax :
            ontology.getDataSubPropertyAxiomsForSubProperty(entity.asOWLDataProperty())) {
          parents.add(ax.getSuperProperty().asOWLDataProperty().getIRI().toString());
        }
      if (entity.isOWLAnnotationProperty())
        for (OWLSubAnnotationPropertyOfAxiom ax :
            ontology.getSubAnnotationPropertyOfAxioms(entity.asOWLAnnotationProperty())) {
          parents.add(ax.getSuperProperty().getIRI().toString());
        }
      out.add(
          new SnapshotProperties.Property(
              iri,
              kind,
              label,
              obsolete,
              literals.stream().distinct().toList(),
              List.copyOf(parents)));
    }
    out.sort(
        Comparator.comparing(SnapshotProperties.Property::iri)
            .thenComparing(SnapshotProperties.Property::kind));
    return out;
  }

  // OWLAPI 5 includes the predicates of SWRL equality and inequality atoms in the signature.
  // Only suppress those synthetic uses. An explicit declaration or property atom still counts.
  private static boolean isRuleIdentityPredicate(OWLOntology ontology, OWLEntity entity) {
    if (!entity.isOWLObjectProperty()) return false;
    String iri = entity.getIRI().toString();
    if (!iri.equals(OWL + "sameAs") && !iri.equals(OWL + "differentFrom")) return false;
    var uses = ontology.getReferencingAxioms(entity);
    if (uses.isEmpty()) return false;
    for (var use : uses) {
      if (!(use instanceof SWRLRule rule)) return false;
      if (java.util.stream.Stream.concat(rule.body(), rule.head())
          .anyMatch(atom -> atom instanceof SWRLObjectPropertyAtom property
              && property.getPredicate().getNamedProperty().equals(entity))) return false;
    }
    return true;
  }
}
