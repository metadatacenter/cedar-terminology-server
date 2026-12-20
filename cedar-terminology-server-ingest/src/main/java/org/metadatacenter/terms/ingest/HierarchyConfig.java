package org.metadatacenter.terms.ingest;

import org.semanticweb.owlapi.model.IRI;

import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Which RDF predicates encode the hierarchy for a relation-based vocabulary, and in which
 * direction. Used by {@link RelationHierarchyExtractor} to extract from vocabularies whose
 * hierarchy is expressed as plain triples between resources (annotation assertions with IRI
 * values) rather than {@code rdfs:subClassOf} axioms.
 *
 * {@code broaderPredicates} point from a concept to a broader one (child to parent);
 * {@code narrowerPredicates} are their inverse (parent to child). This covers SKOS
 * ({@code skos:broader}/{@code narrower}) and UMLS-style vocabularies whose backbone is an
 * {@code isa} object property (e.g. RxNorm), which BioPortal serializes the same way.
 *
 * {@code labelPredicate} names a concept, and a subject carrying it is a concept.
 * {@code fallbackLabelPredicate}, when set, names a concept that carries no usable literal of
 * {@code labelPredicate}. It never makes a subject a concept: in a SKOS file the scheme, the
 * ontology header and the publishing authority carry {@code rdfs:label} as well, and none of them is
 * a term.
 */
public record HierarchyConfig(
    Set<IRI> broaderPredicates,
    Set<IRI> narrowerPredicates,
    IRI labelPredicate,
    String hierarchyStatus,
    boolean retainRelations,
    @Nullable IRI conceptScheme,
    @Nullable IRI fallbackLabelPredicate) {

  public HierarchyConfig(Set<IRI> broaderPredicates, Set<IRI> narrowerPredicates,
                         IRI labelPredicate, String hierarchyStatus, boolean retainRelations) {
    this(broaderPredicates, narrowerPredicates, labelPredicate, hierarchyStatus, retainRelations, null, null);
  }

  public HierarchyConfig(Set<IRI> broaderPredicates, Set<IRI> narrowerPredicates,
                         IRI labelPredicate, String hierarchyStatus, boolean retainRelations,
                         @Nullable IRI conceptScheme) {
    this(broaderPredicates, narrowerPredicates, labelPredicate, hierarchyStatus, retainRelations, conceptScheme,
        null);
  }

  private static final String SKOS = "http://www.w3.org/2004/02/skos/core#";

  /**
   * {@code rdfs:label}, of which SKOS makes {@code skos:prefLabel} a sub-property. Some SKOS
   * vocabularies, FAST's among them, name a share of their concepts with it alone.
   */
  static final IRI RDFS_LABEL = IRI.create("http://www.w3.org/2000/01/rdf-schema#label");

  /**
   * Standard SKOS: skos:broader / broaderTransitive (up), skos:narrower (down), skos:prefLabel, and
   * rdfs:label for a concept with no skos:prefLabel.
   */
  public static HierarchyConfig skos() {
    return new HierarchyConfig(
        Set.of(IRI.create(SKOS + "broader"), IRI.create(SKOS + "broaderTransitive")),
        Set.of(IRI.create(SKOS + "narrower")),
        IRI.create(SKOS + "prefLabel"),
        "subsumption",
        false,
        null,
        RDFS_LABEL);
  }
}
