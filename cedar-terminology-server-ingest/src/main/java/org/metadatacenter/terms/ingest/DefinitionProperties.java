package org.metadatacenter.terms.ingest;

import org.semanticweb.owlapi.model.IRI;

import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The properties under which a source states what a concept means.
 *
 * A definition is the thing that tells two identically-labelled terms apart, and the corpus is full
 * of them: GENEPIO offers "disease" three times over from three upstream vocabularies, and nothing
 * in a row distinguishes them but an accession. Measured over a sample of the store, about half the
 * ontologies assert one.
 *
 * Four properties do most of the work — the OBO definition annotation, SKOS, Dublin Core's
 * description, and the OBO flat-file {@code def:}, which obo2owl renders as the first of these. They
 * are not enough alone: a large vocabulary often mints its own, and NCIT's {@code DEFINITION} and
 * {@code ALT_DEFINITION} carry 46,000 definitions between them. Those are listed beside the standard
 * set, the way {@link HierarchyConfig} lists a vocabulary's own hierarchy predicates.
 *
 * {@code rdfs:comment} is deliberately absent. It is commoner than any of these — two files in five
 * carry one — and it is an editorial note rather than a definition, so taking it would fill an
 * author's panel with remarks addressed to curators.
 */
final class DefinitionProperties {

  private static final String OBO = "http://purl.obolibrary.org/obo/";
  private static final String SKOS = "http://www.w3.org/2004/02/skos/core#";
  private static final String DCTERMS = "http://purl.org/dc/terms/";
  private static final String DC = "http://purl.org/dc/elements/1.1/";
  private static final String NCIT = "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#";

  /** Property IRI -> CURIE, for every literal-valued definition property captured. */
  private static final Map<IRI, String> CURIES = Map.ofEntries(
      Map.entry(IRI.create("http://www.loc.gov/mads/rdf/v1#definitionNote"), "mads:definitionNote"),
      // The OBO definition annotation, and what obo2owl renders a flat file's `def:` as.
      Map.entry(IRI.create(OBO + "IAO_0000115"), "IAO:0000115"),
      Map.entry(IRI.create(SKOS + "definition"), "skos:definition"),
      Map.entry(IRI.create(DCTERMS + "description"), "dcterms:description"),
      Map.entry(IRI.create(DC + "description"), "dc:description"),
      // Literal definitions only. Citation, source, isDefinedBy and editorial annotations
      // can occur on the same subject, and must not enter the picker as explanations.
      Map.entry(IRI.create("http://www.geneontology.org/formats/oboInOwl#hasDefinition"), "oboInOwl:hasDefinition"),
      Map.entry(IRI.create("http://www.ebi.ac.uk/efo/definition"), "efo:definition"),
      Map.entry(IRI.create("http://www.radlex.org/RID/Definition"), "RID:Definition"),
      Map.entry(IRI.create("http://purl.bioontology.org/NEMO/ontology/NEMO_annotation_properties.owl#definition"),
          "NEMO:definition"),
      Map.entry(IRI.create("http://purl.bioontology.org/NEMO/ontology/NEMO_annotation_properties.owl#onto_definition"),
          "NEMO:onto_definition"),
      // Additional exact literal predicates verified against retained publisher releases.
      Map.entry(IRI.create("http://bioportal.bioontology.org/ontologies/FISHO#definition"), "FISHO:definition"),
      Map.entry(IRI.create("http://ncicb.nci.nih.gov/xml/owl/EVS/ctcae5.owl#ALT_DEFINITION"), "ctcae5:ALT_DEFINITION"),
      Map.entry(IRI.create("http://ncicb.nci.nih.gov/xml/owl/EVS/ctcae5.owl#DEFINITION"), "ctcae5:DEFINITION"),
      Map.entry(IRI.create("http://opendata.inra.fr/ATOL/definitionByCirad"), "ATOL:definitionByCirad"),
      Map.entry(IRI.create("http://purl.bioontology.org/net/brunel/panda#hasDefinition"), "panda:hasDefinition"),
      Map.entry(IRI.create("http://purl.bioontology.org/ontology/phenX/Definition"), "phenX:Definition"),
      Map.entry(IRI.create("http://purl.obolibrary.org/obo/Definition"), "obo:Definition"),
      Map.entry(IRI.create("http://purl.obolibrary.org/obo/LMMA/LMMA.owl#definition"), "lmma:definition"),
      Map.entry(IRI.create("http://purl.org/autism-ontology/1.0/autism-rules.owl#has_definition"), "ADAR:has_definition"),
      Map.entry(IRI.create("http://purl.org/imbi/ru-meta.owl#definition"), "ru-meta:definition"),
      Map.entry(IRI.create("http://purl.org/stemnet/HLA#definition"), "HLA:definition"),
      Map.entry(IRI.create("http://purl.org/stemnet/MHC#definition"), "MHC:definition"),
      Map.entry(IRI.create("http://rds.posccaesar.org/2008/07/OWL/ISO-15926-2_2003_annotations#definition"), "iso15926:definition"),
      Map.entry(IRI.create("http://www.CareLex.org/2012/carelex.owl#Definition"), "carelex:Definition"),
      Map.entry(IRI.create("http://www.lungmap.net/ontologies/database#definition"), "lungmap:definition"),
      Map.entry(IRI.create("http://www.pepathway.org/peo/1.2#Definitions"), "peo:Definitions"),
      Map.entry(IRI.create("http://www.phoc.org.cn/pmo/class/Definition"), "pmo:Definition"),
      Map.entry(IRI.create("http://www.stkos-ontology/domain/plantbiodiversity#definition"), "plantbiodiversity:definition"),
      Map.entry(IRI.create("http://www.w3.org/ns/prov#definition"), "prov:definition"),
      Map.entry(IRI.create("https://bioportal.bioontology.org/ontologies/STMSO#definition"), "STMSO:definition"),
      // Direct literal assertions confirmed on live class IRIs in RDF/XML, OWL/XML and Turtle.
      Map.entry(IRI.create("http://bioontology.org/projects/ontologies/birnlex#definition"), "birnlex:definition"),
      Map.entry(IRI.create("http://purl.obolibrary.org#Definition"), "DINTO:Definition"),
      Map.entry(IRI.create("http://www.bioontology.org/pma.owl#definition"), "PMA:definition"),
      Map.entry(IRI.create("http://purl.bioontology.org/ontology/PMR.owl#description"), "PMR:description"),
      Map.entry(IRI.create("http://www.bootstrep.eu/ontology/GRO#definition"), "GRO:definition"),
      Map.entry(IRI.create("http://www.w3.org/2004/02/skos/core#definitions"), "skos:definitions"),
      Map.entry(IRI.create("http://www.tcmkg.com/ISPO/IAO_0000115"), "ISPO:IAO_0000115"),
      Map.entry(IRI.create("http://multiplex_example.org/my_taxonomy#description"), "multiplex:description"),
      Map.entry(IRI.create("http://app.thrombus.eu/ontology/physiotherapy#description"), "PHY:description"),
      Map.entry(IRI.create("http://ccdb.ucsd.edu/SAO/1.2#definition"), "SAO:definition"),
      Map.entry(IRI.create("http://www.semanticweb.org/administrator/ontologies/2022/0/untitled-ontology-34#MESH_Definition"),
          "WWECA:MESH_Definition"),
      Map.entry(IRI.create("http://www.semanticweb.org/administrator/ontologies/2022/0/untitled-ontology-34#NCIt_Definition"),
          "WWECA:NCIt_Definition"),
      Map.entry(IRI.create("http://www.semanticweb.org/administrator/ontologies/2022/0/untitled-ontology-34#Definition"),
          "WWECA:Definition"),
      Map.entry(IRI.create("http://ontologies.dbmi.pitt.edu/edda/TermMapping.owl#Definition"), "EDDA:Definition"),
      Map.entry(IRI.create("http://www.semanticweb.org/hyewon/ontologies/2024/3/untitled-ontology-14#definition"),
          "SLEEP:definition"),
      Map.entry(IRI.create("http://www.co-ode.org/ontologies/ont.owl#description"), "PHYLONT:description"),
      Map.entry(IRI.create("http://www.semanticweb.org/alan/ontologies/2013/8/untitled-ontology-9#NCI_definition"),
          "DLORO:NCI_definition"),
      Map.entry(IRI.create("http://www.semanticweb.org/hx-jta/ontologies/thyroid_cancer_ontology#Definition"),
          "TCO:Definition"),
      Map.entry(IRI.create("http://www.semanticweb.org/hx-jta/ontologies/thyroid_cancer_ontology#CDISC_definition"),
          "TCO:CDISC_definition"),
      Map.entry(IRI.create("http://example.org/irAEs.owl#Definition"), "IRAEO:Definition"),
      Map.entry(IRI.create("http://www.owl-ontologies.com/Ontology1358660052.owl#NCI_Definition"), "PEDTERM:NCI_Definition"),
      Map.entry(IRI.create("http://www.owl-ontologies.com/Ontology1358660052.owl#NICHD_Definition"), "PEDTERM:NICHD_Definition"),
      Map.entry(IRI.create("https://bio.scai.fraunhofer.de/ontology/GECCO_#hasDefinition"), "GECCO:hasDefinition"),
      Map.entry(IRI.create("http://who.int/ictm#definitionEnglish"), "ICTM:definitionEnglish"),
      // NCIT's own, which no standard property covers.
      Map.entry(IRI.create(NCIT + "P97"), "NCIT:P97"),
      Map.entry(IRI.create(NCIT + "P325"), "NCIT:P325"),
      Map.entry(IRI.create(NCIT + "DEFINITION"), "NCIT:DEFINITION"),
      Map.entry(IRI.create(NCIT + "ALT_DEFINITION"), "NCIT:ALT_DEFINITION"));

  private DefinitionProperties() {
  }

  /** The CURIE for a captured definition property, or {@code null} if this property is not one. */
  static @Nullable String curieFor(IRI property) {
    return CURIES.get(property);
  }
}
