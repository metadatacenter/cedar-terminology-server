package org.metadatacenter.terms.ingest;

import org.semanticweb.owlapi.model.IRI;

import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Per-ontology hierarchy overrides. Some ontologies do not express their hierarchy the way their
 * format's default would suggest: RxNorm (format UMLS) has almost no {@code rdfs:subClassOf}; its
 * backbone is an {@code isa} object property with ~107k edges. An entry here maps such an ontology
 * to the {@link HierarchyConfig} that recovers its real hierarchy.
 *
 * An ontology with no entry falls back to the default for its format (SKOS -> skos:broader;
 * OWL/OBO/UMLS -> rdfs:subClassOf).
 */
public final class HierarchyConfigs {

  private static final IRI SKOS_PREF_LABEL = IRI.create("http://www.w3.org/2004/02/skos/core#prefLabel");
  private static final IRI RXNORM_ISA = IRI.create("http://purl.bioontology.org/ontology/RXNORM/isa");
  private static final IRI PART_OF = IRI.create("http://purl.obolibrary.org/obo/BFO_0000050");
  // Old OBO files with a bare `part_of` typedef (no BFO xref) render it on obo2owl's TEMP# namespace.
  private static final IRI TEMP_PART_OF = IRI.create("http://purl.obolibrary.org/obo/TEMP#part_of");
  private static final IRI DEVELOPS_FROM = IRI.create("http://purl.obolibrary.org/obo/RO_0002202");
  private static final String SKOS = "http://www.w3.org/2004/02/skos/core#";
  private static final IRI SKOS_BROADER = IRI.create(SKOS + "broader");
  private static final IRI SKOS_BROADER_TRANSITIVE = IRI.create(SKOS + "broaderTransitive");
  private static final IRI SKOS_NARROWER = IRI.create(SKOS + "narrower");
  private static final IRI SKOS_IN_SCHEME = IRI.create(SKOS + "inScheme");
  private static final IRI SKOS_TOP_CONCEPT_OF = IRI.create(SKOS + "topConceptOf");
  private static final IRI SKOS_PREF_LABEL_IRI = IRI.create(SKOS + "prefLabel");

  private HierarchyConfigs() {
  }

  public static Optional<HierarchyConfig> forOntology(@Nullable String acronym) {
    if ("RXNORM".equalsIgnoreCase(acronym)) {
      // RxNorm's hierarchy is the isa relation, not subClassOf, and its labels are skos:prefLabel.
      // Ingredients and products have no isa parent, so they appear in the hierarchy only as roots.
      // RxNorm's other IRI-valued relations between concepts (has_ingredient, has_dose_form,
      // tradename_of, ...) are kept as Level-1 typed relations. They enter the snapshot's content
      // hash and the diff between two versions, and no query navigates by them. Every RxNorm concept
      // carries skos:prefLabel and none carries rdfs:label, so it is given no fallback label.
      return Optional.of(new HierarchyConfig(Set.of(RXNORM_ISA), Set.of(), SKOS_PREF_LABEL, "subsumption", true));
    }
    if ("GDMT".equalsIgnoreCase(acronym)) {
      // GDMT organises value lists as skos:ConceptSchemes whose members attach by skos:inScheme /
      // topConceptOf, not skos:broader — so browsing a scheme (ContributorRole, MIMEType, …) needs
      // those as broader-style edges (member -> scheme) on top of the usual SKOS broader/narrower.
      // Its labels follow the SKOS default, rdfs:label included.
      return Optional.of(new HierarchyConfig(
          Set.of(SKOS_BROADER, SKOS_BROADER_TRANSITIVE, SKOS_IN_SCHEME, SKOS_TOP_CONCEPT_OF),
          Set.of(SKOS_NARROWER), SKOS_PREF_LABEL_IRI, "subsumption", false, null, HierarchyConfig.RDFS_LABEL));
    }
    return Optional.empty();
  }

  /**
   * Object properties whose {@code some Filler} restrictions the OWL extractor should treat as
   * hierarchy edges, in addition to {@code rdfs:subClassOf}, for a partonomy ontology. BTO (BRENDA
   * Tissue) is one: its {@code is_a} tree is nearly empty and BioPortal's browse is built from
   * {@code part_of} + {@code develops_from} (verified — those two plus is_a reproduce BioPortal's
   * descendant counts exactly). An ontology with no entry uses subsumption only.
   */
  public static Optional<Set<IRI>> owlHierarchyProperties(String acronym) {
    if ("BTO".equalsIgnoreCase(acronym)) {
      return Optional.of(Set.of(PART_OF, DEVELOPS_FROM));
    }
    if ("MS".equalsIgnoreCase(acronym)) {
      // PSI-MS is a partonomy too: its instrument/acquisition branches hang off part_of, not is_a
      // (verified — is_a + part_of reproduces BioPortal's descendant counts exactly).
      return Optional.of(Set.of(PART_OF));
    }
    if ("EHDAA".equalsIgnoreCase(acronym)) {
      // Human developmental anatomy (abstract), an old OBO partonomy: its whole tree is `part_of`
      // (2335 part_of, 0 is_a), which obo2owl puts on the TEMP# namespace. BioPortal browses that tree.
      return Optional.of(Set.of(TEMP_PART_OF));
    }
    return Optional.empty();
  }
}
