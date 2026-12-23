package org.metadatacenter.terms.ingest;


import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLAnnotation;
import org.semanticweb.owlapi.model.OWLAnnotationAssertionAxiom;
import org.semanticweb.owlapi.model.OWLAnnotationProperty;
import org.semanticweb.owlapi.model.OWLAnnotationValue;
import org.semanticweb.owlapi.model.OWLClass;
import org.semanticweb.owlapi.model.OWLClassExpression;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLEquivalentClassesAxiom;
import org.semanticweb.owlapi.model.OWLLiteral;
import org.semanticweb.owlapi.model.OWLObjectIntersectionOf;
import org.semanticweb.owlapi.model.OWLObjectSomeValuesFrom;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyCreationException;
import org.semanticweb.owlapi.model.OWLOntologyManager;
import org.semanticweb.owlapi.model.OWLSubClassOfAxiom;
import org.semanticweb.owlapi.model.parameters.Imports;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayDeque;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Extracts a subsumption hierarchy from an OWL (or OBO-in-OWL) ontology into a {@link SnapshotStore}.
 *
 * A hierarchy edge is drawn to each <em>named</em> superclass, matching how BioPortal renders an
 * OWL tree. Two asserted forms contribute:
 * <ul>
 *   <li>a plain {@code rdfs:subClassOf} to a named class;</li>
 *   <li>the named <em>genus</em> of a definition — a named class appearing as a conjunct of an
 *       {@code owl:intersectionOf}, whether that intersection is the superclass of a
 *       {@code subClassOf} axiom or the definiens of an {@code owl:equivalentClass} axiom. This is
 *       the ubiquitous OBO genus-differentia pattern (e.g. {@code assay measuring X ≡ assay and
 *       (has_specified_input some X)}); the genus {@code assay} is the parent.</li>
 * </ul>
 * A genus edge is recorded even where another parent of the class already sits below the genus.
 * The snapshot leaves such an edge out of its reads of direct edges rather than this extractor
 * leaving it out of the snapshot, because edges enter a release's content hash.
 * Restriction fillers (the {@code X} in {@code part_of some X}) are not edges, so compositional
 * relations do not pollute the {@code is_a} tree. {@code owl:Thing} and {@code owl:Nothing} are not
 * materialized, so classes with no named superclass become roots.
 *
 * Only asserted axioms are read; no reasoner is invoked (the genus is taken structurally from the
 * intersection, not inferred). Concept labels come from {@code rdfs:label}, falling back to
 * {@code skos:prefLabel} ({@link LabelChoice}).
 */
public class OwlHierarchyExtractor implements HierarchyExtractor {

  private static final Logger log = LoggerFactory.getLogger(OwlHierarchyExtractor.class);

  /** OBO "term replaced by": links an obsolete term to its successor. */
  private static final IRI TERM_REPLACED_BY = IRI.create("http://purl.obolibrary.org/obo/IAO_0100001");

  /** obo2owl renders an OBO {@code relationship: is_a X} clause (a non-standard way some ontologies write
   *  subsumption, e.g. BSAO) as {@code is_a some X} on its TEMP# placeholder namespace rather than as
   *  {@code rdfs:subClassOf}. It is still subsumption, so this property is always a hierarchy edge. */
  private static final IRI OBO_RELATIONSHIP_IS_A = IRI.create("http://purl.obolibrary.org/obo/TEMP#is_a");


  /**
   * Object properties whose {@code some Filler} restriction superclasses count as hierarchy edges,
   * in addition to {@code rdfs:subClassOf}. Empty by default (pure subsumption). A partonomy
   * ontology whose BioPortal browse tree is built from object properties — e.g. BTO, where the tree
   * is {@code part_of} + {@code develops_from}, not the near-empty {@code is_a} — supplies them here.
   */
  private final Set<IRI> hierarchyProperties;
  private final boolean expandNamedEquivalences;

  /** Default extractor: only {@code rdfs:subClassOf} and named genera form the hierarchy. */
  public OwlHierarchyExtractor() {
    this(Set.of());
  }

  /**
   * Extractor that also treats {@code SubClassOf(C, p some D)} as a hierarchy edge {@code C -> D}
   * when {@code p} is in {@code hierarchyProperties} (the named filler {@code D} becomes a parent).
   */
  public OwlHierarchyExtractor(Set<IRI> hierarchyProperties) {
    this(hierarchyProperties, false);
  }

  /** Opt-in compatibility for sources whose browse hierarchy substitutes equivalent named classes. */
  public OwlHierarchyExtractor(Set<IRI> hierarchyProperties, boolean expandNamedEquivalences) {
    this.hierarchyProperties = hierarchyProperties;
    this.expandNamedEquivalences = expandNamedEquivalences;
  }

  /**
   * Extracts the hierarchy from an already-loaded ontology into the store and materializes the
   * closure. The store should be freshly initialized ({@link SnapshotStore#initSchema()}). With no
   * source order, equally ranked labels are decided by code-point order.
   */
  @Override
  public Result extract(OWLOntology ont, SnapshotStore store) throws SQLException {
    return extract(ont, SourceOrder.NONE, store);
  }

  /**
   * Extracts the hierarchy as {@link #extract(OWLOntology, SnapshotStore)} does, deciding between
   * equally ranked labels by the order of the source the ontology was read from.
   */
  public Result extract(OWLOntology ont, SourceOrder order, SnapshotStore store) throws SQLException {
    return extract(ont, order, store, NotationProperties.STANDARD);
  }

  private Result extract(OWLOntology ont, SourceOrder order, SnapshotStore store,
                         NotationProperties properties) throws SQLException {
    OWLDataFactory df = ont.getOWLOntologyManager().getOWLDataFactory();
    OWLAnnotationProperty deprecated = df.getOWLDeprecated();
    OWLAnnotationProperty replacedBy = df.getOWLAnnotationProperty(TERM_REPLACED_BY);

    int classCount = 0;
    List<SnapshotStore.LabelRow> labelRows = new ArrayList<>();
    List<SnapshotStore.DefinitionRow> definitionRows = new ArrayList<>();
    List<SnapshotStore.NotationRow> notationRows = new ArrayList<>();
    for (OWLClass cls : ont.getClassesInSignature(Imports.INCLUDED)) {
      if (cls.isOWLThing() || cls.isOWLNothing()) {
        continue;
      }
      requireNamedIdentifier(cls.getIRI());
      store.addConcept(cls.getIRI().toString(), label(cls, ont, order),
          isDeprecated(cls, ont, deprecated), replacedBy(cls, ont, replacedBy));
      captureLabels(cls, ont, labelRows);
      captureDefinitions(cls, ont, definitionRows);
      captureNotations(cls, ont, properties, notationRows);
      classCount++;
    }
    // Preserve every language variant of every name (labels + synonyms) alongside the single served
    // pref_label. Additive: pref_label (and thus content identity) is unchanged; this only records what
    // the single-label pick discards.
    LabelProperties.storeLabels(store, labelRows);
    // What each concept means, beside what it is called. Additive: content identity hashes
    // concepts (with their preferred labels), edges, relations, and properties, so admitting
    // definitions to it would change the identity of every snapshot already written.
    // OWLAPI can type an undeclared literal property as a data assertion on a punned
    // individual. SnapshotStore joins only subjects that are also concepts in this release.
    for (var ax : ont.getAxioms(AxiomType.DATA_PROPERTY_ASSERTION, Imports.INCLUDED)) {
      if (ax.getSubject().isAnonymous() || ax.getProperty().isAnonymous()) continue;
      IRI propIri = ax.getProperty().asOWLDataProperty().getIRI();
      OWLLiteral literal = ax.getObject();
      String text = literal.getLiteral().trim();
      if (text.isEmpty()) continue;
      String subjectIri = ax.getSubject().asOWLNamedIndividual().getIRI().toString();
      String defProperty = DefinitionProperties.curieFor(propIri);
      if (defProperty != null) {
        definitionRows.add(new SnapshotStore.DefinitionRow(subjectIri, defProperty, literal.getLang(), text));
      }
      String notationProperty = properties.curieFor(propIri);
      if (notationProperty != null) {
        notationRows.add(new SnapshotStore.NotationRow(subjectIri, notationProperty, text));
      }
    }
    store.addDefinitions(definitionRows);
    store.addNotations(notationRows);

    int edgeCount = 0;
    // Asserted rdfs:subClassOf. A named superclass is a parent; a named genus inside an
    // intersection superclass is too. Read across the import closure: BioPortal resolves an
    // ontology's owl:imports and serves the merged graph, so a field constrained to an imported
    // branch (e.g. BAO's CHEBI/UO slims) browses the imported terms. Imports that don't resolve are
    // silently skipped at load (MissingImportHandlingStrategy.SILENT), so this stays best-effort.
    for (OWLSubClassOfAxiom ax : ont.getAxioms(AxiomType.SUBCLASS_OF, Imports.INCLUDED)) {
      OWLClassExpression sub = ax.getSubClass();
      if (sub.isAnonymous()) {
        continue;
      }
      OWLClass child = sub.asOWLClass();
      if (child.isOWLThing() || child.isOWLNothing()) {
        continue;
      }
      OWLClassExpression sup = ax.getSuperClass();
      if (!sup.isAnonymous() && sup.asOWLClass().isOWLThing()) {
        // subClassOf owl:Thing is not a hierarchy edge — owl:Thing is never materialized. The class
        // is left parentless, which is exactly what makes it a root (see SnapshotStore.materialize).
        continue;
      }
      edgeCount += addParents(store, child, namedParents(sup), "rdfs:subClassOf");
    }
    // Defined classes: the named genus of an equivalentClass intersection (genus-differentia).
    for (OWLEquivalentClassesAxiom ax : ont.getAxioms(AxiomType.EQUIVALENT_CLASSES, Imports.INCLUDED)) {
      List<OWLClassExpression> exprs = new ArrayList<>(ax.getClassExpressions());
      for (OWLClassExpression e : exprs) {
        if (e.isAnonymous()) {
          continue;
        }
        OWLClass child = e.asOWLClass();
        if (child.isOWLThing() || child.isOWLNothing()) {
          continue;
        }
        for (OWLClassExpression definiens : exprs) {
          // Only take the genus from an anonymous definition (an intersection); a named class on
          // the other side is an equivalence, not a subsumption, and is not an edge.
          if (definiens != e && definiens.isAnonymous()) {
            edgeCount += addParents(store, child, namedParents(definiens), SnapshotStore.GENUS_PREDICATE);
          }
        }
      }
    }

    if (expandNamedEquivalences) {
      expandEquivalentHierarchy(ont, store);
      edgeCount = store.allEdges().size();
    }
    store.materialize();
    log.info("Extracted {} classes and {} hierarchy edges", classCount, edgeCount);
    return new Result(classCount, edgeCount);
  }

  /** Share asserted parents and children across named aliases, without inventing alias-to-alias cycles. */
  private static void expandEquivalentHierarchy(OWLOntology ont, SnapshotStore store) throws SQLException {
    Map<String, Set<String>> adjacent = new HashMap<>();
    for (var ax : ont.getAxioms(AxiomType.EQUIVALENT_CLASSES, Imports.INCLUDED)) {
      Set<String> names = new TreeSet<>();
      for (var expression : ax.getClassExpressions()) {
        if (!expression.isAnonymous() && !expression.isOWLThing() && !expression.isOWLNothing())
          names.add(expression.asOWLClass().getIRI().toString());
      }
      if (names.size() > 1) for (String name : names)
        adjacent.computeIfAbsent(name, ignored -> new TreeSet<>()).addAll(names);
    }
    Map<String, Set<String>> aliases = new HashMap<>();
    for (String name : adjacent.keySet()) {
      if (aliases.containsKey(name)) continue;
      Set<String> group = new TreeSet<>();
      var pending = new ArrayDeque<String>();
      pending.add(name);
      while (!pending.isEmpty()) {
        String next = pending.removeFirst();
        if (group.add(next)) pending.addAll(adjacent.getOrDefault(next, Set.of()));
      }
      for (String member : group) aliases.put(member, group);
    }
    Set<String> existing = new HashSet<>();
    var edges = store.allEdgesWithPredicates();
    // An asserted derivation wins over a redundant genus derivation of the same new edge.
    edges.sort(java.util.Comparator.comparing(edge -> SnapshotStore.GENUS_PREDICATE.equals(edge[2])));
    for (var edge : edges) existing.add(edge[0] + "\t" + edge[1]);
    for (var edge : edges) {
      Set<String> children = aliases.getOrDefault(edge[0], Set.of(edge[0]));
      Set<String> parents = aliases.getOrDefault(edge[1], Set.of(edge[1]));
      for (String child : children) for (String parent : parents) {
        if (!children.contains(parent) && existing.add(child + "\t" + parent))
          store.addEdge(child, parent, SnapshotStore.GENUS_PREDICATE.equals(edge[2])
              ? SnapshotStore.GENUS_PREDICATE : "owl:equivalentClass:substitution");
      }
    }
  }

  /**
   * Extracts {@code file} read under {@code documentIri}, with every import it does not bundle answered as missing.
   * Used to replay relative identifiers after the original document has moved.
   */
  Result extractWithDocumentIri(File file, String documentIri, SnapshotStore store) throws Exception {
    try (ExtractionContext context = new ExtractionContext(
        new DocumentBase(documentIri, DocumentBase.RECORDED), ImportSession.legacy(false, null),
        SnapshotStore.CURRENT_CONTENT_FORMAT)) {
      return extractFromFile(file, context, store);
    }
  }

  /**
   * Loads an ontology from a file under the context's document base, with its imports answered by the context's
   * session, extracts it into the store, and records what the import closure read.
   */
  @Override
  public Result extractFromFile(File file, ExtractionContext context, SnapshotStore store)
      throws OWLOntologyCreationException, SQLException {
    OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
    // A missing import does not stop the load: each ontology's own asserted hierarchy is extracted, and the session
    // records which imports were missing and why.
    OWLOntologyLoaderConfiguration config = new OWLOntologyLoaderConfiguration()
        .setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT);
    SourceOrder.Recorder recorder = SourceOrder.recordOn(manager);
    OWLOntology ont = context.imports().load(manager, file.toPath(), context.base().documentIri(), config);
    Result result = extract(ont, recorder.orderOf(ont), store, context.notationProperties());
    context.imports().record(manager, ont, store);
    return result;
  }

  @Override
  public Map<String, Object> provenance() {
    Map<String, Object> provenance = new java.util.LinkedHashMap<>();
    provenance.put("name", getClass().getSimpleName());
    provenance.put("hierarchyProperties", hierarchyProperties.stream().map(IRI::toString).sorted().toList());
    provenance.put("expandNamedEquivalences", expandNamedEquivalences);
    provenance.put("imports", "closure");
    return provenance;
  }

  /**
   * The named superclasses contributed by an expression: the class itself if it is named, the named
   * conjuncts (the genus) of an {@code owl:intersectionOf}, or the named filler of an existential
   * restriction whose property is {@link #OBO_RELATIONSHIP_IS_A} or in {@link #hierarchyProperties}.
   * Anything else (other restrictions, unions) contributes nothing. {@code owl:Thing} and
   * {@code owl:Nothing} are excluded.
   */
  private List<OWLClass> namedParents(OWLClassExpression expr) {
    List<OWLClass> parents = new ArrayList<>();
    collectParents(expr, parents);
    return parents;
  }

  private void collectParents(OWLClassExpression expr, List<OWLClass> parents) {
    if (!expr.isAnonymous()) {
      addNamed(parents, expr);
    } else if (expr instanceof OWLObjectIntersectionOf intersection) {
      // A named genus contributes; a configured relation restriction inside the intersection does too.
      for (OWLClassExpression operand : intersection.getOperands()) {
        collectParents(operand, parents);
      }
    } else if (expr instanceof OWLObjectSomeValuesFrom svf
        && !svf.getProperty().isAnonymous() && !svf.getFiller().isAnonymous()) {
      IRI prop = svf.getProperty().asOWLObjectProperty().getIRI();
      // An OBO `relationship: is_a X` clause (as some ontologies write their subsumption — BSAO) is
      // rendered by obo2owl as `is_a some X` on the TEMP# namespace, not rdfs:subClassOf. It is still
      // subsumption, so treat it as a hierarchy edge everywhere. Plus, for a configured partonomy, the
      // configured relations (e.g. BTO/EHDAA part_of some system) also make the filler a parent.
      if (OBO_RELATIONSHIP_IS_A.equals(prop)
          || (!hierarchyProperties.isEmpty() && hierarchyProperties.contains(prop))) {
        addNamed(parents, svf.getFiller());
      }
    }
  }

  private static void addNamed(List<OWLClass> parents, OWLClassExpression named) {
    OWLClass c = named.asOWLClass();
    if (!c.isOWLThing() && !c.isOWLNothing()) {
      parents.add(c);
    }
  }

  private static int addParents(SnapshotStore store, OWLClass child, List<OWLClass> parents, String sourcePred)
      throws SQLException {
    int added = 0;
    for (OWLClass parent : parents) {
      if (!parent.equals(child)) {
        store.addEdge(child.getIRI().toString(), parent.getIRI().toString(), sourcePred);
        added++;
      }
    }
    return added;
  }

  /**
   * The class's preferred label, taken from its own {@code rdfs:label} assertion, falling back to
   * {@code skos:prefLabel} (which is where UMLS/TTL ontologies such as ICD10CM, MESH, and LOINC put
   * the label BioPortal serves — they carry an OWL hierarchy but SKOS labels).
   *
   * Read from the class's direct annotation-assertion axioms rather than via
   * {@code EntitySearcher.getAnnotations}, which also surfaces labels attached as <em>axiom
   * annotations</em> on other assertions — notably an OBO {@code xref} description (obo2owl exposes
   * {@code xref: X "desc"} as a second {@code rdfs:label}), which must not be mistaken for the term's
   * name and would otherwise diverge from BioPortal.
   */
  private static @Nullable String label(OWLClass cls, OWLOntology ont, SourceOrder order) {
    // A class can carry the label in several languages; BioPortal serves the English one. Pick the
    // best-ranked literal (English, then untagged, then any other) rather than the first encountered,
    // so a multilingual ontology (NANDO's Japanese, ONTOAD's French, ...) does not diverge from
    // BioPortal on which language it names the term in. rdfs:label wins over skos:prefLabel overall.
    //
    // A blank literal is not a label. ABD asserts rdfs:label "" alongside the real one on 61 of its
    // classes, and taking the blank left the class unlabeled — which then drew the IRI-fragment
    // fallback, so "White pine blister rust" was served as "?id=118".
    //
    // Nor is a list one. Where a class asserts both a plain label and a list packed into a single
    // literal, the plain one is the name the source meant, so language decides first and a literal
    // holding no line break wins among equals — see {@link Names}. ABD's meningitis class asserts
    // "Meningitis" and a six-line list of the kinds of meningitis, and the list was winning.
    //
    // The rule itself is LabelChoice's, shared with properties. Of two equally ranked literals the
    // one the source states first is kept, since the axioms are met in no fixed order.
    LabelChoice.Best best = new LabelChoice.Best();
    // Across the import closure: an imported class carries its label in the imported ontology.
    for (OWLOntology o : ont.getImportsClosure()) {
      for (OWLAnnotationAssertionAxiom ax : o.getAnnotationAssertionAxioms(cls.getIRI())) {
        if (ax.getValue() instanceof OWLLiteral literal) {
          IRI predicate = ax.getProperty().getIRI();
          best.offer(predicate.toString(), literal.getLang(), literal.getLiteral(),
              order.position(o, cls.getIRI(), predicate, literal));
        }
      }
    }
    return best.name();
  }

  /**
   * Records every name literal of a class — labels and synonyms ({@link LabelProperties}) — with its
   * language tag into {@code out}, for the snapshot's {@code label} table. Reads the class's own
   * annotation-assertion axioms across the import closure, the same clean source {@link #label} uses
   * (an OBO {@code xref} description exposed as an axiom-annotation label is not surfaced here). This
   * preserves the multilingual names the single {@code pref_label} pick drops; it does not affect
   * which literal that pick chooses.
   */
  private static void captureLabels(OWLClass cls, OWLOntology ont, List<SnapshotStore.LabelRow> out) {
    String iri = cls.getIRI().toString();
    for (OWLOntology o : ont.getImportsClosure()) {
      for (OWLAnnotationAssertionAxiom ax : o.getAnnotationAssertionAxioms(cls.getIRI())) {
        if (!(ax.getValue() instanceof OWLLiteral literal)) {
          continue;
        }
        String curie = LabelProperties.curieFor(ax.getProperty().getIRI());
        if (curie == null) {
          continue;
        }
        // A list packed into one literal becomes one name per entry, so each is findable on its own.
        // Run together they could only be matched by a query spanning two of them, and the panel
        // that shows a term's other names rendered the whole list as a single run-on line.
        String name = Names.nameOf(literal.getLiteral());
        if (name == null) {
          continue;
        }
        out.add(new SnapshotStore.LabelRow(iri, curie, literal.getLang(), name));
        for (String rest : Names.restOf(literal.getLiteral())) {
          out.add(new SnapshotStore.LabelRow(iri, curie, literal.getLang(), rest));
        }
      }
    }
  }

  /**
   * Records every definition literal of a class, with its language, into {@code out}.
   *
   * Read from the class's own annotation-assertion axioms across the import closure, the same clean
   * source the labels use, so a definition attached as an axiom annotation on some other assertion
   * is not mistaken for the class's own.
   */
  private static void captureDefinitions(OWLClass cls, OWLOntology ont,
                                         List<SnapshotStore.DefinitionRow> out) {
    String iri = cls.getIRI().toString();
    for (OWLOntology o : ont.getImportsClosure()) {
      for (OWLAnnotationAssertionAxiom ax : o.getAnnotationAssertionAxioms(cls.getIRI())) {
        if (!(ax.getValue() instanceof OWLLiteral literal)) {
          continue;
        }
        String curie = DefinitionProperties.curieFor(ax.getProperty().getIRI());
        // Whitespace-only is no definition, the same rule a label is held to. A definition runs to
        // several lines legitimately, though, so it is trimmed rather than cut at the first break.
        String text = curie == null ? null : literal.getLiteral().trim();
        if (curie != null && text != null && !text.isEmpty()) {
          out.add(new SnapshotStore.DefinitionRow(iri, curie, literal.getLang(), text));
        }
      }
    }
  }

  /** Records every declared notation literal ({@link NotationProperties}) of a class into {@code out}. */
  private static void captureNotations(OWLClass cls, OWLOntology ont, NotationProperties properties,
                                       List<SnapshotStore.NotationRow> out) {
    String iri = cls.getIRI().toString();
    for (OWLOntology o : ont.getImportsClosure()) {
      for (OWLAnnotationAssertionAxiom ax : o.getAnnotationAssertionAxioms(cls.getIRI())) {
        if (!(ax.getValue() instanceof OWLLiteral literal)) {
          continue;
        }
        String curie = properties.curieFor(ax.getProperty().getIRI());
        String text = curie == null ? null : literal.getLiteral().trim();
        if (curie != null && text != null && !text.isEmpty()) {
          out.add(new SnapshotStore.NotationRow(iri, curie, text));
        }
      }
    }
  }

  private static boolean isDeprecated(OWLClass cls, OWLOntology ont, OWLAnnotationProperty deprecated) {
    for (OWLOntology o : ont.getImportsClosure()) {
      for (OWLAnnotationAssertionAxiom ax : o.getAnnotationAssertionAxioms(cls.getIRI())) {
        if (ax.getProperty().equals(deprecated) && ax.getValue() instanceof OWLLiteral literal
            && literal.isBoolean() && literal.parseBoolean()) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * The IRI a deprecated class was replaced by, or null.
   *
   * A class may assert several. ICTV's retired virus names do: 19 of them name more than one
   * successor, because a split taxon is replaced by each of the taxa it split into. Taking whichever
   * the axiom iteration yielded first made the choice depend on iteration order, which OWLAPI does
   * not fix — so the same bytes extracted twice produced two different {@code replaced_by} values,
   * and with them two different content identities for one release. That defeats the property the
   * whole version model rests on: a release is identified by its content, so extracting it again has
   * to yield the same identity. The smallest value wins, being the one choice that does not depend on
   * how the axioms happen to be visited.
   *
   * Which of several successors is "the" replacement is not a question the annotation answers, and
   * this does not pretend to answer it either. It picks reproducibly.
   */
  private static @Nullable String replacedBy(OWLClass cls, OWLOntology ont, OWLAnnotationProperty replacedBy) {
    String smallest = null;
    for (OWLOntology o : ont.getImportsClosure()) {
      for (OWLAnnotationAssertionAxiom ax : o.getAnnotationAssertionAxioms(cls.getIRI())) {
        if (!ax.getProperty().equals(replacedBy)) {
          continue;
        }
        OWLAnnotationValue value = ax.getValue();
        String candidate = null;
        if (value instanceof IRI iri) {
          candidate = iri.toString();
        } else if (value instanceof OWLLiteral literal) {
          candidate = literal.getLiteral();
        }
        if (candidate != null && (smallest == null || candidate.compareTo(smallest) < 0)) {
          smallest = candidate;
        }
      }
    }
    return smallest;
  }

  /** Reject parser placeholders at the point where a named identifier would be stored. */
  static void requireNamedIdentifier(IRI iri) {
    String value = iri.toString();
    if (value.startsWith("http://org.semanticweb.owlapi/error#") || value.startsWith("_:")) {
      throw new IllegalArgumentException("Generated OWL identifier cannot be used as a named term");
    }
  }
}
