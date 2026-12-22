package org.metadatacenter.terms.ingest;

import org.obolibrary.obo2owl.OWLAPIObo2Owl;
import org.obolibrary.oboformat.model.Clause;
import org.obolibrary.oboformat.model.Frame;
import org.obolibrary.oboformat.model.OBODoc;
import org.obolibrary.oboformat.parser.OBOFormatParser;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.rio.RDFHandler;
import org.eclipse.rdf4j.rio.RDFHandlerException;
import org.eclipse.rdf4j.rio.helpers.RDFHandlerWrapper;
import org.semanticweb.owlapi.annotations.HasPriority;
import org.semanticweb.owlapi.formats.FunctionalSyntaxDocumentFormat;
import org.semanticweb.owlapi.formats.OBODocumentFormat;
import org.semanticweb.owlapi.formats.OWLXMLDocumentFormat;
import org.semanticweb.owlapi.formats.RDFXMLDocumentFormat;
import org.semanticweb.owlapi.formats.RioTurtleDocumentFormat;
import org.semanticweb.owlapi.formats.RioTurtleDocumentFormatFactory;
import org.semanticweb.owlapi.formats.TurtleDocumentFormat;
import org.semanticweb.owlapi.io.OWLOntologyDocumentSource;
import org.semanticweb.owlapi.io.DocumentSources;
import org.semanticweb.owlapi.io.OWLOntologyInputSourceException;
import org.semanticweb.owlapi.io.OWLParser;
import org.semanticweb.owlapi.io.OWLParserException;
import org.semanticweb.owlapi.io.OWLParserFactory;
import org.semanticweb.owlapi.model.AddAxiom;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.NodeID;
import org.semanticweb.owlapi.model.OWLAnnotationAssertionAxiom;
import org.semanticweb.owlapi.model.OWLAxiom;
import org.semanticweb.owlapi.model.OWLClassExpression;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLDocumentFormat;
import org.semanticweb.owlapi.model.OWLLiteral;
import org.semanticweb.owlapi.model.OWLNamedObject;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyChange;
import org.semanticweb.owlapi.model.OWLOntologyFactory;
import org.semanticweb.owlapi.model.OWLOntologyID;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.model.OWLOntologyManager;
import org.semanticweb.owlapi.model.parameters.ChangeApplied;
import org.semanticweb.owlapi.oboformat.OBOFormatOWLAPIParser;
import org.semanticweb.owlapi.oboformat.OBOFormatOWLAPIParserFactory;
import org.semanticweb.owlapi.rdf.rdfxml.parser.OWLRDFConsumer;
import org.semanticweb.owlapi.rdf.rdfxml.parser.OWLRDFXMLParserException;
import org.semanticweb.owlapi.rdf.rdfxml.parser.RDFParser;
import org.semanticweb.owlapi.rdf.rdfxml.parser.RDFParserException;
import org.semanticweb.owlapi.rdf.rdfxml.parser.RDFXMLParser;
import org.semanticweb.owlapi.rdf.rdfxml.parser.RDFXMLParserFactory;
import org.semanticweb.owlapi.rdf.turtle.parser.OWLRDFConsumerAdapter;
import org.semanticweb.owlapi.rdf.turtle.parser.TurtleOntologyParser;
import org.semanticweb.owlapi.rdf.turtle.parser.TurtleOntologyParserFactory;
import org.semanticweb.owlapi.rdf.turtle.parser.TurtleParser;
import org.semanticweb.owlapi.rio.RioParserImpl;
import org.semanticweb.owlapi.rio.RioTurtleParserFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import uk.ac.manchester.cs.owl.owlapi.OWLOntologyFactoryImpl;
import uk.ac.manchester.cs.owl.owlapi.OWLOntologyImpl;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Where each label literal appears in the source an ontology was read from, so that the first of
 * several equally ranked labels can be chosen ({@link LabelChoice}).
 *
 * OWLAPI's ontology model keeps no record of the order a document states its axioms in. The RDF
 * parsers index triples in hash tables and build annotation assertions from them at the end of the
 * parse, and the OBO translator gathers a frame's clauses into hash sets. So the order is recorded
 * while the document is read. A {@link Recorder} installed on a manager before it loads a file
 * replaces four of its parsers with copies that report every {@code rdfs:label} and
 * {@code skos:prefLabel} literal in the order the document states it: OWLAPI's RDF/XML parser, the
 * RDF4J and OWLAPI Turtle parsers, and the OBO parser. The OWL/XML and Functional Syntax parsers
 * add axioms in document order, so for those the recorder uses the order of addition. OWLAPI 5's
 * Manchester parser batches axioms in a HashSet. Its insertion callbacks cannot establish a
 * position. Manchester and other untracked formats use the code-point fallback for tied labels.
 *
 * A position is counted within one document. Labels from the document loaded come before labels
 * from any document it imports, and imported documents are ordered among themselves by their
 * document IRI in code-point order, since OWLAPI does not keep the order of import declarations
 * either.
 */
public final class SourceOrder {

  private static final Logger log = LoggerFactory.getLogger(SourceOrder.class);

  /** The position of a literal whose place in the source is not known: after every known one. */
  static final long UNKNOWN = Long.MAX_VALUE;

  /** The order of a source read without a recorder: every position is unknown. */
  public static final SourceOrder NONE = new SourceOrder(Map.of(), Map.of());

  private static final IRI RDFS_LABEL = IRI.create(LabelChoice.RDFS_LABEL);
  private static final IRI SKOS_PREF_LABEL = IRI.create(LabelChoice.SKOS_PREF_LABEL);

  /** Room for 2^40 positions in one document, below the document's rank. */
  private static final int POSITION_BITS = 40;

  private record Key(IRI subject, IRI predicate, OWLLiteral value) {}

  private final Map<OWLOntology, Map<Key, Long>> positions;
  private final Map<OWLOntology, Long> ranks;

  private SourceOrder(Map<OWLOntology, Map<Key, Long>> positions, Map<OWLOntology, Long> ranks) {
    this.positions = positions;
    this.ranks = ranks;
  }

  /**
   * The position of a label literal in the source, smaller being earlier, or {@link #UNKNOWN}.
   *
   * @param document the ontology whose document asserts the literal
   */
  long position(OWLOntology document, IRI subject, IRI predicate, OWLLiteral value) {
    Map<Key, Long> inDocument = positions.get(document);
    Long rank = ranks.get(document);
    if (inDocument == null || rank == null) {
      return UNKNOWN;
    }
    Long position = inDocument.get(new Key(subject, predicate, value));
    return position == null ? UNKNOWN : (rank << POSITION_BITS) | position;
  }

  /** Installs a recorder on a manager. Install it before loading anything with the manager. */
  static Recorder recordOn(OWLOntologyManager manager) {
    Recorder recorder = new Recorder();
    // Each replacement takes the place of the parser it replaces, since a manager tries its parsers
    // in the order it holds them and does not sort what is added later.
    List<OWLParserFactory> parsers = new ArrayList<>();
    for (OWLParserFactory factory : manager.getOntologyParsers()) {
      if (factory instanceof RDFXMLParserFactory) {
        parsers.add(new RdfXmlFactory(recorder));
      } else if (factory instanceof RioTurtleParserFactory) {
        parsers.add(new RioTurtleFactory(recorder));
      } else if (factory instanceof TurtleOntologyParserFactory) {
        parsers.add(new TurtleFactory(recorder));
      } else if (factory instanceof OBOFormatOWLAPIParserFactory) {
        parsers.add(new OboFactory(recorder));
      } else {
        parsers.add(factory);
      }
    }
    manager.getOntologyParsers().set((Iterable<OWLParserFactory>) parsers);
    // Changes are not broadcast to listeners while a manager loads, so the order axioms are added in
    // is taken from the ontologies themselves.
    List<OWLOntologyFactory> factories = new ArrayList<>();
    for (OWLOntologyFactory factory : manager.getOntologyFactories()) {
      factories.add(factory instanceof OWLOntologyFactoryImpl
          ? new OWLOntologyFactoryImpl((m, id) -> new RecordingOntology(m, id, recorder))
          : factory);
    }
    manager.getOntologyFactories().set((Iterable<OWLOntologyFactory>) factories);
    return recorder;
  }

  /**
   * Records the positions of label literals while a manager loads documents. Single-threaded, as an
   * OWLAPI load is.
   */
  static final class Recorder {
    /** Positions reported by a replaced parser, which sees statements in document order. */
    private final Map<OWLOntology, Map<Key, Long>> read = new IdentityHashMap<>();
    /** Positions in the order axioms were added, for parsers that add them as they read them. */
    private final Map<OWLOntology, Map<Key, Long>> added = new IdentityHashMap<>();

    private Recorder() {
    }

    /**
     * The order of the source {@code root} was loaded from, with its imports. A document is ordered
     * by what its parser reported if a replaced parser read it, by the order its axioms were added
     * if its syntax adds them in document order, and not at all otherwise.
     */
    SourceOrder orderOf(OWLOntology root) {
      OWLOntologyManager manager = root.getOWLOntologyManager();
      Map<OWLOntology, Map<Key, Long>> chosen = new IdentityHashMap<>();
      for (OWLOntology o : root.getImportsClosure()) {
        OWLDocumentFormat format = manager.getOntologyFormat(o);
        Map<Key, Long> inDocument = null;
        if (format instanceof RDFXMLDocumentFormat || format instanceof TurtleDocumentFormat
            || format instanceof RioTurtleDocumentFormat || format instanceof OBODocumentFormat) {
          inDocument = read.get(o);
        } else if (format instanceof OWLXMLDocumentFormat || format instanceof FunctionalSyntaxDocumentFormat) {
          inDocument = added.get(o);
        }
        if (inDocument != null) {
          chosen.put(o, inDocument);
        } else {
          log.info("No label source order recorded for {} ({}); equally ranked labels fall back to"
              + " code-point order", manager.getOntologyDocumentIRI(o),
              format == null ? "no format" : format.getKey());
        }
      }
      List<OWLOntology> imported = new ArrayList<>(chosen.keySet());
      imported.remove(root);
      imported.sort(Comparator.comparing(
          (OWLOntology o) -> String.valueOf(manager.getOntologyDocumentIRI(o)), LabelChoice.NAME_ORDER));
      Map<OWLOntology, Long> ranks = new IdentityHashMap<>();
      ranks.put(root, 0L);
      for (int i = 0; i < imported.size(); i++) {
        ranks.put(imported.get(i), i + 1L);
      }
      read.clear();
      added.clear();
      return new SourceOrder(chosen, ranks);
    }

    /** A replaced parser begins reading a document into {@code ontology}. */
    private Map<Key, Long> begin(OWLOntology ontology) {
      Map<Key, Long> fresh = new HashMap<>();
      read.put(ontology, fresh);
      return fresh;
    }

    /** A replaced parser failed, so another may yet read the document into the same ontology. */
    private void abandon(OWLOntology ontology) {
      read.remove(ontology);
    }

    private static void record(Map<Key, Long> into, IRI subject, IRI predicate, OWLLiteral value) {
      if (predicate.equals(RDFS_LABEL) || predicate.equals(SKOS_PREF_LABEL)) {
        into.putIfAbsent(new Key(subject, predicate, value), (long) into.size());
      }
    }

    private void added(OWLOntology ontology, OWLOntologyChange change) {
      if (change instanceof AddAxiom
          && change.getAxiom() instanceof OWLAnnotationAssertionAxiom ax
          && ax.getSubject() instanceof IRI subject
          && ax.getValue() instanceof OWLLiteral value
          // A document a replaced parser is reading is ordered by what that parser reports.
          && !read.containsKey(ontology)) {
        record(added.computeIfAbsent(ontology, o -> new HashMap<>()), subject, ax.getProperty().getIRI(),
            value);
      }
    }

    /**
     * Records a literal triple as an RDF parser reports it. The literal is built as
     * {@link OWLRDFConsumer} builds it, so that it equals the value of the axiom the triple becomes.
     */
    private static void triple(Map<Key, Long> into, OWLDataFactory df, String subject, String predicate,
                               String object, String language, @Nullable String datatype) {
      if (!predicate.equals(LabelChoice.RDFS_LABEL) && !predicate.equals(LabelChoice.SKOS_PREF_LABEL)
          || NodeID.isAnonymousNodeIRI(subject)) {
        return;
      }
      OWLLiteral value = datatype != null
          ? df.getOWLLiteral(object, df.getOWLDatatype(IRI.create(datatype)))
          : df.getOWLLiteral(object, language);
      record(into, IRI.create(subject), IRI.create(predicate), value);
    }
  }

  /** An ontology that reports each axiom added to it, in the order it is added. */
  private static final class RecordingOntology extends OWLOntologyImpl {
    private static final long serialVersionUID = 1L;
    private final transient Recorder recorder;

    RecordingOntology(OWLOntologyManager manager, OWLOntologyID id, Recorder recorder) {
      super(manager, id);
      this.recorder = recorder;
    }

    @Override
    public ChangeApplied applyDirectChange(OWLOntologyChange change) {
      recorder.added(this, change);
      return super.applyDirectChange(change);
    }

    @Override
    public org.semanticweb.owlapi.model.ChangeDetails applyChangesAndGetDetails(List<? extends OWLOntologyChange> changes) {
      for (OWLOntologyChange change : changes) {
        recorder.added(this, change);
      }
      return super.applyChangesAndGetDetails(changes);
    }
  }

  /** {@link RDFXMLParserFactory}, reporting label literals to a recorder. */
  @HasPriority(0)
  private static final class RdfXmlFactory extends RDFXMLParserFactory {
    private static final long serialVersionUID = 1L;
    private final transient Recorder recorder;

    RdfXmlFactory(Recorder recorder) {
      this.recorder = recorder;
    }

    @Override
    public OWLParser createParser() {
      return new RecordingRdfXmlParser(recorder);
    }
  }

  /** {@link RDFXMLParser#parse}, with a consumer that reports each literal triple as it is read. */
  private static final class RecordingRdfXmlParser extends RDFXMLParser {
    private static final long serialVersionUID = 1L;
    private final transient Recorder recorder;

    RecordingRdfXmlParser(Recorder recorder) {
      this.recorder = recorder;
    }

    @Override
    public OWLDocumentFormat parse(OWLOntologyDocumentSource documentSource, OWLOntology ontology,
                                   OWLOntologyLoaderConfiguration configuration) {
      Map<Key, Long> into = recorder.begin(ontology);
      boolean parsed = false;
      InputSource is = null;
      try {
        RDFXMLDocumentFormat format = new RDFXMLDocumentFormat();
        RDFParser parser = new RDFParser() {
          @Override
          public void startPrefixMapping(String prefix, String uri) throws SAXException {
            super.startPrefixMapping(prefix, uri);
            format.setPrefix(prefix, uri);
          }
        };
        OWLRDFConsumer consumer = new OWLRDFConsumer(ontology, configuration) {
          {
            setIRIProvider(parser);
          }

          @Override
          public void statementWithLiteralValue(String subject, String predicate, String object,
                                                String language, String datatype) {
            Recorder.triple(into, getDataFactory(), subject, predicate, object, language, datatype);
            super.statementWithLiteralValue(subject, predicate, object, language, datatype);
          }
        };
        consumer.setOntologyFormat(format);
        is = getInputSource(documentSource, configuration);
        parser.parse(is, consumer);
        parsed = true;
        return format;
      } catch (RDFParserException | IOException | OWLOntologyInputSourceException e) {
        throw new OWLRDFXMLParserException(e);
      } catch (SAXException e) {
        throw new OWLRDFXMLParserException(e);
      } finally {
        if (!parsed) {
          recorder.abandon(ontology);
        }
        if (is != null) {
          try (InputStream bytes = is.getByteStream(); Reader chars = is.getCharacterStream()) {
          } catch (IOException e) {
            throw new OWLRDFXMLParserException(e);
          }
        }
      }
    }
  }

  /**
   * {@link RioTurtleParserFactory}, reporting label literals to a recorder. A manager tries the
   * RDF4J Turtle parser before OWLAPI's own, so it is the one that reads a Turtle source.
   */
  @HasPriority(3)
  private static final class RioTurtleFactory extends RioTurtleParserFactory {
    private static final long serialVersionUID = 1L;
    private final transient Recorder recorder;

    RioTurtleFactory(Recorder recorder) {
      this.recorder = recorder;
    }

    @Override
    public OWLParser createParser() {
      return new RecordingRioParser(new RioTurtleDocumentFormatFactory(), recorder);
    }
  }

  /**
   * {@link RioParserImpl}, with each statement the RDF4J parser reads reported before it reaches
   * OWLAPI's consumer.
   */
  private static final class RecordingRioParser extends RioParserImpl {
    private static final long serialVersionUID = 1L;
    private final transient Recorder recorder;
    private transient @Nullable OWLOntology ontology;
    private transient @Nullable Map<Key, Long> into;

    RecordingRioParser(RioTurtleDocumentFormatFactory format, Recorder recorder) {
      super(format);
      this.recorder = recorder;
    }

    @Override
    public OWLDocumentFormat parse(OWLOntologyDocumentSource documentSource, OWLOntology ontology,
                                   OWLOntologyLoaderConfiguration configuration) {
      this.ontology = ontology;
      into = recorder.begin(ontology);
      boolean parsed = false;
      try {
        OWLDocumentFormat format = super.parse(documentSource, ontology, configuration);
        parsed = true;
        return format;
      } finally {
        if (!parsed) {
          recorder.abandon(ontology);
        }
      }
    }

    @Override
    protected void parseDocumentSource(OWLOntologyDocumentSource documentSource, String baseUri,
                                       RDFHandler handler, OWLOntologyLoaderConfiguration config)
        throws IOException, OWLOntologyInputSourceException {
      // parse sets both before it hands the document to this method.
      OWLOntology ontology = this.ontology;
      Map<Key, Long> into = this.into;
      if (ontology == null || into == null)
        throw new IllegalStateException("A document is parsed only within parse");
      OWLDataFactory df = ontology.getOWLOntologyManager().getOWLDataFactory();
      super.parseDocumentSource(documentSource, baseUri, new RDFHandlerWrapper(handler) {
        @Override
        public void handleStatement(Statement st) throws RDFHandlerException {
          // As RioOWLRDFConsumerAdapter passes a literal statement on to the consumer.
          if (st.getSubject() instanceof org.eclipse.rdf4j.model.IRI subject
              && st.getObject() instanceof Literal literal) {
            var language = literal.getLanguage();
            Recorder.triple(into, df, subject.stringValue(), st.getPredicate().stringValue(),
                literal.stringValue(), language.orElse(""),
                language.isPresent() ? null : literal.getDatatype().stringValue());
          }
          super.handleStatement(st);
        }
      }, config);
    }
  }

  /** {@link TurtleOntologyParserFactory}, reporting label literals to a recorder. */
  @HasPriority(12)
  private static final class TurtleFactory extends TurtleOntologyParserFactory {
    private static final long serialVersionUID = 1L;
    private final transient Recorder recorder;

    TurtleFactory(Recorder recorder) {
      this.recorder = recorder;
    }

    @Override
    public OWLParser createParser() {
      return new RecordingTurtleParser(recorder);
    }
  }

  /**
   * {@link TurtleOntologyParser#parse}, with a consumer that reports each literal triple as it is
   * read. A source that has to be fetched by IRI is left to the stock parser, unrecorded.
   */
  private static final class RecordingTurtleParser extends TurtleOntologyParser {
    private static final long serialVersionUID = 1L;
    private final transient Recorder recorder;

    RecordingTurtleParser(Recorder recorder) {
      this.recorder = recorder;
    }

    @Override
    public OWLDocumentFormat parse(OWLOntologyDocumentSource documentSource, OWLOntology ontology,
                                   OWLOntologyLoaderConfiguration configuration) {
      Map<Key, Long> into = recorder.begin(ontology);
      boolean parsed = false;
      try (Reader reader = DocumentSources.wrapInputAsReader(documentSource, configuration)) {
        OWLRDFConsumerAdapter consumer = new OWLRDFConsumerAdapter(ontology, configuration) {
          @Override
          public void statementWithLiteralValue(IRI subject, IRI predicate, String object,
                                                String language, IRI datatype) {
            Recorder.triple(into, getDataFactory(), subject.toString(), predicate.toString(), object,
                language, datatype == null ? null : datatype.toString());
            super.statementWithLiteralValue(subject, predicate, object, language, datatype);
          }
        };
        TurtleParser parser = new TurtleParser(reader, consumer, documentSource.getDocumentIRI());
        TurtleDocumentFormat format = new TurtleDocumentFormat();
        consumer.setOntologyFormat(format);
        consumer.startModel(documentSource.getDocumentIRI());
        parser.parseDocument();
        for (String prefixName : parser.getPrefixManager().getPrefixNames()) {
          format.setPrefix(prefixName, parser.getPrefixManager().getPrefix(prefixName));
        }
        parsed = true;
        return format;
      } catch (RuntimeException e) {
        throw e;
      } catch (Exception e) {
        // The stock parser's ParseException and TurtleParserException are not public. A parse
        // failure is reported as the OWLParserException that lets the manager try another parser.
        throw new OWLParserException(e);
      } finally {
        if (!parsed) {
          recorder.abandon(ontology);
        }
      }
    }
  }

  /** {@link OBOFormatOWLAPIParserFactory}, reporting label literals to a recorder. */
  @HasPriority(13)
  private static final class OboFactory extends OBOFormatOWLAPIParserFactory {
    private static final long serialVersionUID = 1L;
    private final transient Recorder recorder;

    OboFactory(Recorder recorder) {
      this.recorder = recorder;
    }

    @Override
    public OWLParser createParser() {
      return new RecordingOboParser(recorder);
    }
  }

  /**
   * {@link OBOFormatOWLAPIParser#parse}, with a translator that reports the label clauses of each
   * frame in the order the frame states them. The stock translator gathers a frame's clauses into
   * hash sets before adding them, so the order axioms are added in is not the document's. A source
   * that has to be fetched by IRI is left to the stock parser, unrecorded.
   */
  private static final class RecordingOboParser extends OBOFormatOWLAPIParser {
    private static final long serialVersionUID = 1L;
    private final transient Recorder recorder;

    RecordingOboParser(Recorder recorder) {
      this.recorder = recorder;
    }

    @Override
    public OWLDocumentFormat parse(OWLOntologyDocumentSource documentSource, OWLOntology ontology,
                                   OWLOntologyLoaderConfiguration configuration) {
      Map<Key, Long> into = recorder.begin(ontology);
      boolean parsed = false;
      // A malformed document throws OBOFormatParserException, an OWLParserException, which lets the
      // manager try another parser.
      try (Reader reader = DocumentSources.wrapInputAsReader(documentSource, configuration)) {
        OBODoc obodoc = new OBOFormatParser().parse(reader);
        new RecordingObo2Owl(ontology.getOWLOntologyManager(), into).convert(obodoc, ontology);
        parsed = true;
        return new OBODocumentFormat();
      } catch (IOException | OWLOntologyInputSourceException e) {
        throw new OWLParserException(e);
      } finally {
        if (!parsed) {
          recorder.abandon(ontology);
        }
      }
    }
  }

  /** The OBO translator, reporting each frame's name and property-value clauses in order first. */
  private static final class RecordingObo2Owl extends OWLAPIObo2Owl {
    private static final Set<String> LABEL_TAGS = Set.of("name", "property_value");
    private final Map<Key, Long> into;

    RecordingObo2Owl(OWLOntologyManager manager, Map<Key, Long> into) {
      super(manager);
      this.into = into;
    }

    // OWLAPI 5.5.1 caches both namespace choices under a single string key.
    // A qualifier and an unprefixed term can have the same spelling.
    @Override
    public IRI oboIdToIRI(String id, boolean oboInOwlDefault) {
      return oboInOwlDefault ? loadOboToIRI(id, true) : super.oboIdToIRI(id, false);
    }

    // Check references and qualifiers too. OWLAPI 5.5.1 URL-encodes local IDs
    // with US-ASCII, replacing non-ASCII characters with a question mark.
    @Override
    public IRI loadOboToIRI(String id, boolean oboInOwlDefault) {
      IRI resolved = super.loadOboToIRI(id, oboInOwlDefault);
      String value = resolved.toString();
      if (!value.equals(id) && value.contains("%3F")
          && id.substring(id.indexOf(':') + 1).chars().anyMatch(ch -> ch > 127)) {
        throw new IllegalArgumentException("Lossy OBO identifier conversion");
      }
      return resolved;
    }

    private final Map<IRI, String> declaredTerms = new HashMap<>();

    @Override
    public OWLClassExpression trTermFrame(Frame termFrame) {
      String id = termFrame.getId();
      if (id != null) {
        IRI resolved = oboIdToIRI(id);
        String previous = declaredTerms.putIfAbsent(resolved, id);
        if (previous != null && !previous.equals(id)) {
          throw new IllegalArgumentException("Two declared OBO term IDs share an IRI");
        }
      }
      report(termFrame);
      return super.trTermFrame(termFrame);
    }

    @Override
    public OWLNamedObject trTypedefFrame(Frame typedefFrame) {
      report(typedefFrame);
      return super.trTypedefFrame(typedefFrame);
    }

    private void report(Frame frame) {
      String id = frame.getId();
      if (id == null) {
        return;
      }
      IRI subject = oboIdToIRI(id);
      for (Clause clause : frame.getClauses()) {
        if (LABEL_TAGS.contains(clause.getTag())) {
          OWLAxiom ax = trGenericClause(subject, clause.getTag(), clause);
          if (ax instanceof OWLAnnotationAssertionAxiom a && a.getValue() instanceof OWLLiteral value) {
            Recorder.record(into, subject, a.getProperty().getIRI(), value);
          }
        }
      }
    }
  }
}
