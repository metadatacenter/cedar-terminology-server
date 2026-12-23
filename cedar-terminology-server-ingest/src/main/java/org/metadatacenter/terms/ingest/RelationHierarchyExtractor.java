package org.metadatacenter.terms.ingest;

import java.util.Locale;

import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLAnnotationAssertionAxiom;
import org.semanticweb.owlapi.model.OWLAnnotationValue;
import org.semanticweb.owlapi.model.OWLClassAssertionAxiom;
import org.semanticweb.owlapi.model.OWLDeclarationAxiom;
import org.semanticweb.owlapi.model.OWLEntity;
import org.semanticweb.owlapi.model.OWLLiteral;
import org.semanticweb.owlapi.model.OWLObjectPropertyAssertionAxiom;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Extracts a subsumption hierarchy from a vocabulary whose hierarchy is expressed as plain RDF
 * triples between resources (annotation assertions with IRI values), configured by a
 * {@link HierarchyConfig}: broader predicates give child-to-parent edges, narrower predicates their
 * inverse. This covers SKOS ({@code skos:broader}/{@code narrower}) and UMLS-style vocabularies with
 * an {@code isa} backbone (e.g. RxNorm) — BioPortal serializes both the same way.
 *
 * Concepts are the endpoints of those relations plus anything typed {@code skos:Concept} or
 * carrying the configured label predicate, except a property the source declares and does not also
 * type {@code skos:Concept}. A concept is named by its label predicate, English first, then any
 * language. A concept with no usable literal of it is named the same way by the configured fallback
 * label predicate, which for SKOS is {@code rdfs:label}. The fallback predicate never makes a subject
 * a concept. Obsolescence is {@code owl:deprecated} with a successor from {@code dct:isReplacedBy}.
 * Object-property assertions of the configured predicates are also handled defensively.
 */
public class RelationHierarchyExtractor implements HierarchyExtractor {

  private static final Logger log = LoggerFactory.getLogger(RelationHierarchyExtractor.class);

  private static final IRI SKOS_CONCEPT = IRI.create("http://www.w3.org/2004/02/skos/core#Concept");
  private static final IRI DCT_IS_REPLACED_BY = IRI.create("http://purl.org/dc/terms/isReplacedBy");
  private static final IRI OWL_DEPRECATED = IRI.create("http://www.w3.org/2002/07/owl#deprecated");

  private final HierarchyConfig config;

  public RelationHierarchyExtractor(HierarchyConfig config) {
    this.config = config;
  }

  /** Convenience factory for standard SKOS. */
  public static RelationHierarchyExtractor skos() {
    return new RelationHierarchyExtractor(HierarchyConfig.skos());
  }

  /** Extracts with no source order: equally ranked labels are decided by code-point order. */
  @Override
  public Result extract(OWLOntology ont, SnapshotStore store) throws SQLException {
    return extract(ont, SourceOrder.NONE, store);
  }

  /**
   * Extracts as {@link #extract(OWLOntology, SnapshotStore)} does, deciding between equally ranked
   * labels by the order of the source the ontology was read from.
   */
  public Result extract(OWLOntology ont, SourceOrder order, SnapshotStore store) throws SQLException {
    return extract(ont, order, store, NotationProperties.STANDARD);
  }

  // Both entry points dispatch through this method so source-specific readers can select their hierarchy.
  Result extract(OWLOntology ont, SourceOrder order, SnapshotStore store,
                 NotationProperties properties) throws SQLException {
    Set<String> concepts = new LinkedHashSet<>();
    Labels en = new Labels();
    Labels any = new Labels();
    // Names from the fallback predicate, consulted only for a concept the label predicate leaves
    // unnamed. Held apart so that a label-predicate literal in any language outranks every one of them.
    Labels fallbackEn = new Labels();
    Labels fallbackAny = new Labels();
    Set<String> deprecated = new HashSet<>();
    Map<String, String> replacedBy = new HashMap<>();
    Set<String> edges = new LinkedHashSet<>(); // "child\tparent"
    List<String[]> relations = new ArrayList<>(); // [subject, predicate, object] when retainRelations
    List<SnapshotStore.LabelRow> labelRows = new ArrayList<>(); // every name literal, all languages
    List<SnapshotStore.DefinitionRow> definitionRows = new ArrayList<>();
    List<SnapshotStore.NotationRow> notationRows = new ArrayList<>();

    for (OWLAnnotationAssertionAxiom ax : ont.getAxioms(AxiomType.ANNOTATION_ASSERTION)) {
      if (!(ax.getSubject() instanceof IRI subject)) {
        continue;
      }
      String s = subject.toString();
      IRI prop = ax.getProperty().getIRI();
      OWLAnnotationValue value = ax.getValue();

      if (value instanceof OWLLiteral defLiteral) {
        String curie = DefinitionProperties.curieFor(prop);
        String text = curie == null ? null : defLiteral.getLiteral().trim();
        if (curie != null && text != null && !text.isEmpty()) {
          definitionRows.add(new SnapshotStore.DefinitionRow(s, curie, defLiteral.getLang(), text));
        }
        String notationCurie = properties.curieFor(prop);
        if (notationCurie != null) {
          String notation = defLiteral.getLiteral().trim();
          if (!notation.isEmpty()) {
            notationRows.add(new SnapshotStore.NotationRow(s, notationCurie, notation));
          }
        }
      }

      // Preserve every language variant of every name (labels + synonyms) alongside the single served
      // pref_label the dispatch below picks from the configured label predicate. Additive; a row is
      // kept below only if its subject turns out to be a concept.
      if (value instanceof OWLLiteral nameLiteral) {
        String curie = LabelProperties.curieFor(prop);
        // A list packed into one literal becomes one name per entry, so each is findable on its own.
        String name = curie == null ? null : Names.nameOf(nameLiteral.getLiteral());
        if (curie != null && name != null) {
          labelRows.add(new SnapshotStore.LabelRow(s, curie, nameLiteral.getLang(), name));
          for (String rest : Names.restOf(nameLiteral.getLiteral())) {
            labelRows.add(new SnapshotStore.LabelRow(s, curie, nameLiteral.getLang(), rest));
          }
        }
      }

      if (config.broaderPredicates().contains(prop)) {
        if (value instanceof IRI parent) {
          addEdge(edges, concepts, s, parent.toString());
        }
      } else if (config.narrowerPredicates().contains(prop)) {
        if (value instanceof IRI child) {
          addEdge(edges, concepts, child.toString(), s);
        }
      } else if (prop.equals(config.labelPredicate())) {
        if (value instanceof OWLLiteral literal) {
          concepts.add(s);
          recordLabel(any, en, s, literal, order.position(ont, subject, prop, literal));
        }
      } else if (value instanceof OWLLiteral literal && prop.equals(config.fallbackLabelPredicate())) {
        // Not added to concepts: a scheme, an ontology header or a publishing authority carries this
        // predicate too. The name is used below only if the subject is a concept on other grounds.
        recordLabel(fallbackAny, fallbackEn, s, literal, order.position(ont, subject, prop, literal));
      } else if (prop.equals(DCT_IS_REPLACED_BY)) {
        if (value instanceof IRI r) {
          // A concept can name several successors. Keeping the last one met made the choice follow
          // the order OWLAPI yields the axioms in, which nothing fixes. The smallest is kept, as
          // OwlHierarchyExtractor keeps it, so one release always gives one replaced_by.
          replacedBy.merge(s, r.toString(), (held, offered) -> offered.compareTo(held) < 0 ? offered : held);
        }
      } else if (prop.equals(OWL_DEPRECATED)) {
        if (value instanceof OWLLiteral literal && literal.isBoolean() && literal.parseBoolean()) {
          deprecated.add(s);
        }
      } else if (config.retainRelations() && value instanceof IRI object) {
        // Any other IRI-valued predicate is a candidate Level-1 relation (kept below if both
        // endpoints turn out to be concepts).
        relations.add(new String[]{s, prop.toString(), object.toString()});
      }
    }

    // Defensive: some vocabularies declare the relation predicates as object properties.
    for (OWLObjectPropertyAssertionAxiom ax : ont.getAxioms(AxiomType.OBJECT_PROPERTY_ASSERTION)) {
      if (ax.getProperty().isAnonymous() || !ax.getSubject().isNamed() || !ax.getObject().isNamed()) {
        continue;
      }
      IRI prop = ax.getProperty().asOWLObjectProperty().getIRI();
      String subj = ax.getSubject().asOWLNamedIndividual().getIRI().toString();
      String obj = ax.getObject().asOWLNamedIndividual().getIRI().toString();
      if (config.broaderPredicates().contains(prop)) {
        addEdge(edges, concepts, subj, obj);
      } else if (config.narrowerPredicates().contains(prop)) {
        addEdge(edges, concepts, obj, subj);
      } else if (config.retainRelations()) {
        relations.add(new String[]{subj, prop.toString(), obj});
      }
    }

    Set<String> typedConcepts = new HashSet<>();
    for (OWLClassAssertionAxiom ax : ont.getAxioms(AxiomType.CLASS_ASSERTION)) {
      if (!ax.getClassExpression().isAnonymous()
          && ax.getClassExpression().asOWLClass().getIRI().equals(SKOS_CONCEPT)
          && ax.getIndividual().isNamed()) {
        typedConcepts.add(ax.getIndividual().asOWLNamedIndividual().getIRI().toString());
      }
    }
    concepts.addAll(typedConcepts);
    concepts.removeAll(declaredProperties(ont, typedConcepts));

    if (config.conceptScheme() != null) {
      concepts.retainAll(madsMembers(ont, config.conceptScheme()));
    }

    int classCount = 0;
    for (String iri : concepts) {
      String label = en.get(iri);
      if (label == null) label = any.get(iri);
      if (label == null) label = fallbackEn.get(iri);
      if (label == null) label = fallbackAny.get(iri);
      OwlHierarchyExtractor.requireNamedIdentifier(IRI.create(iri));
      store.addConcept(iri, label, deprecated.contains(iri), replacedBy.get(iri));
      classCount++;
    }
    // Insert after the concepts exist; addLabels joins on concept IRI, so name literals of a subject
    // that did not become a concept are dropped, exactly as its edges/relations would be.
    LabelProperties.storeLabels(store, labelRows);
    store.addDefinitions(definitionRows);
    for (var ax : ont.getAxioms(AxiomType.DATA_PROPERTY_ASSERTION)) {
      if (ax.getSubject().isAnonymous() || ax.getProperty().isAnonymous()) continue;
      String notationCurie = properties.curieFor(ax.getProperty().asOWLDataProperty().getIRI());
      if (notationCurie == null) continue;
      String text = ax.getObject().getLiteral().trim();
      if (!text.isEmpty()) {
        notationRows.add(new SnapshotStore.NotationRow(
            ax.getSubject().asOWLNamedIndividual().getIRI().toString(), notationCurie, text));
      }
    }
    store.addNotations(notationRows);
    int edgeCount = 0;
    for (String edge : edges) {
      int tab = edge.indexOf('\t');
      if (!concepts.contains(edge.substring(0, tab)) || !concepts.contains(edge.substring(tab + 1))) continue;
      store.addEdge(edge.substring(0, tab), edge.substring(tab + 1), "hierarchy");
      edgeCount++;
    }

    if (config.retainRelations() && !relations.isEmpty()) {
      List<String[]> kept = new ArrayList<>();
      for (String[] triple : relations) {
        if (concepts.contains(triple[0]) && concepts.contains(triple[2])) {
          kept.add(triple);
        }
      }
      store.addRelations(kept);
      log.info("Retained {} Level-1 relations (of {} IRI-valued candidates)", kept.size(), relations.size());
    }

    store.materialize();
    log.info("Extracted {} concepts and {} hierarchy edges (predicates {})",
        classCount, edgeCount, config.broaderPredicates());
    return new Result(classCount, edgeCount);
  }

  @Override
  public Result extractFromFile(File file, ExtractionContext context, SnapshotStore store) throws Exception {
    OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
    // A missing import does not stop the load (see OwlHierarchyExtractor). Only this document's own statements are
    // read, but the import closure is loaded through the session, since the types it declares decide how OWLAPI reads
    // some of this document's statements.
    OWLOntologyLoaderConfiguration config = new OWLOntologyLoaderConfiguration()
        .setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT);
    SourceOrder.Recorder recorder = SourceOrder.recordOn(manager);
    OWLOntology ont = context.imports().load(manager, file.toPath(), context.base().documentIri(), config);
    Result result = extract(ont, recorder.orderOf(ont), store, context.notationProperties());
    context.imports().record(manager, ont, store);
    return result;
  }

  @Override
  public java.util.Map<String, Object> provenance() {
    java.util.Map<String, Object> provenance = new java.util.LinkedHashMap<>();
    provenance.put("name", getClass().getSimpleName());
    provenance.put("broaderPredicates", config.broaderPredicates().stream().map(String::valueOf).sorted().toList());
    provenance.put("narrowerPredicates", config.narrowerPredicates().stream().map(String::valueOf).sorted().toList());
    provenance.put("labelPredicate", String.valueOf(config.labelPredicate()));
    IRI fallback = config.fallbackLabelPredicate();
    IRI scheme = config.conceptScheme();
    provenance.put("fallbackLabelPredicate", fallback == null ? null : fallback.toString());
    provenance.put("conceptScheme", scheme == null ? null : scheme.toString());
    provenance.put("retainRelations", config.retainRelations());
    provenance.put("imports", "closure loaded, document read");
    return provenance;
  }

  private static void addEdge(Set<String> edges, Set<String> concepts, String child, String parent) {
    edges.add(child + '\t' + parent);
    concepts.add(child);
    concepts.add(parent);
  }

  /**
   * The properties the source declares, other than those it also types {@code skos:Concept}. A
   * property is a predicate of the vocabulary rather than one of its terms, even when it carries the
   * label predicate as a term does, and BioPortal serves none of them as a class. HRAVS, for one,
   * declares each metadata field it describes as an {@code owl:AnnotationProperty} with a
   * {@code skos:prefLabel}.
   */
  static Set<String> declaredProperties(OWLOntology ont, Set<String> typedConcepts) {
    Set<String> properties = new HashSet<>();
    for (OWLDeclarationAxiom ax : ont.getAxioms(AxiomType.DECLARATION)) {
      OWLEntity entity = ax.getEntity();
      String iri = entity.getIRI().toString();
      if ((entity.isOWLAnnotationProperty() || entity.isOWLObjectProperty() || entity.isOWLDataProperty())
          && !typedConcepts.contains(iri)) {
        properties.add(iri);
      }
    }
    return properties;
  }

  /** Scheme membership selects vocabulary terms; a labeled publishing authority is not a term. */
  static Set<String> madsMembers(OWLOntology ont, IRI scheme) {
    IRI hasMember = IRI.create("http://www.loc.gov/mads/rdf/v1#hasMADSSchemeMember");
    IRI memberOf = IRI.create("http://www.loc.gov/mads/rdf/v1#isMemberOfMADSScheme");
    Set<String> members = new HashSet<>();
    for (var ax : ont.getAxioms(AxiomType.ANNOTATION_ASSERTION)) {
      if (ax.getSubject() instanceof IRI subject && ax.getValue() instanceof IRI object) {
        if (ax.getProperty().getIRI().equals(hasMember) && subject.equals(scheme)) members.add(object.toString());
        if (ax.getProperty().getIRI().equals(memberOf) && object.equals(scheme)) members.add(subject.toString());
      }
    }
    for (var ax : ont.getAxioms(AxiomType.OBJECT_PROPERTY_ASSERTION)) {
      if (ax.getProperty().isAnonymous() || !ax.getSubject().isNamed() || !ax.getObject().isNamed()) continue;
      IRI subject = ax.getSubject().asOWLNamedIndividual().getIRI();
      IRI object = ax.getObject().asOWLNamedIndividual().getIRI();
      IRI property = ax.getProperty().asOWLObjectProperty().getIRI();
      if (property.equals(hasMember) && subject.equals(scheme)) members.add(object.toString());
      if (property.equals(memberOf) && object.equals(scheme)) members.add(subject.toString());
    }
    return members;
  }

  private static void recordLabel(Labels any, Labels en, String concept, OWLLiteral literal,
                                  long position) {
    // A blank literal is not a label, and neither is a list packed into one literal. Taking a blank
    // leaves the concept unlabeled as far as everything downstream is concerned, and it then draws
    // the IRI-fragment fallback; a list reaches a reader as its entries run together on one line.
    String name = Names.nameOf(literal.getLiteral());
    if (name == null) {
      return;
    }
    boolean list = Names.hasBreak(literal.getLiteral());
    any.offer(concept, name, list, position);
    if (literal.hasLang() && literal.getLang().toLowerCase(Locale.ROOT).startsWith("en")) {
      en.offer(concept, name, list, position);
    }
  }

  /**
   * The best label seen so far for each concept, under one language preference.
   *
   * A name displaces a list: where a concept asserts both a plain label and a list packed into one
   * literal, the plain one is the name the source meant. Of two names, or of two lists, the one the
   * source states first is kept ({@link LabelChoice#precedes}). Both hold whichever order the
   * literals are read in, which is not fixed.
   */
  private static final class Labels {
    private record Held(String name, boolean list, long position) {}

    private final Map<String, Held> held = new HashMap<>();

    void offer(String concept, String name, boolean list, long position) {
      Held current = held.get(concept);
      if (current == null
          || current.list() && !list
          || current.list() == list
              && LabelChoice.precedes(position, name, current.position(), current.name())) {
        held.put(concept, new Held(name, list, position));
      }
    }

    @Nullable String get(String concept) {
      Held h = held.get(concept);
      return h == null ? null : h.name();
    }
  }
}
