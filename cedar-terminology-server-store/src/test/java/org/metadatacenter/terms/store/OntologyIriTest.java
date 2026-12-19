package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Canonical-IRI normalization (VERSIONING-ROADMAP "The Model" §6.4). Cases mirror the design's worked table:
 * DOID, OBI, MESH, EFO, NIFDYS.
 */
public class OntologyIriTest {

  @Test
  public void canonicalIdentityDoesNotDependOnProcessLocale() {
    var previous = java.util.Locale.getDefault();
    try {
      for (var locale : java.util.List.of(java.util.Locale.US, java.util.Locale.forLanguageTag("tr"),
          java.util.Locale.forLanguageTag("lt"))) {
        java.util.Locale.setDefault(locale);
        assertEquals("http://purl.obolibrary.org/obo/doid", OntologyIri.canonical("http://purl.obolibrary.org/obo/DOID_"));
        assertTrue(OntologyIri.isOboOwner("DOID", "http://purl.obolibrary.org/obo/doid"));
      }
    } finally {
      java.util.Locale.setDefault(previous);
    }
  }

  @Test
  public void oboTermPrefix_dropsUnderscoreAndLowercasesId() {
    assertEquals("http://purl.obolibrary.org/obo/doid",
        OntologyIri.canonical("http://purl.obolibrary.org/obo/DOID_"));
    assertEquals("http://purl.obolibrary.org/obo/obi",
        OntologyIri.canonical("http://purl.obolibrary.org/obo/OBI_"));
    // A mixed-case OBO prefix (NCBITaxon_) still folds to all-lowercase.
    assertEquals("http://purl.obolibrary.org/obo/ncbitaxon",
        OntologyIri.canonical("http://purl.obolibrary.org/obo/NCBITaxon_"));
  }

  @Test
  public void nonOboNamespace_stripsTrailingSeparatorPreservingCase() {
    assertEquals("http://purl.bioontology.org/ontology/MESH",
        OntologyIri.canonical("http://purl.bioontology.org/ontology/MESH/"));
    assertEquals("http://www.ebi.ac.uk/efo",
        OntologyIri.canonical("http://www.ebi.ac.uk/efo/"));
    assertEquals("http://uri.neuinfo.org/nif/nifstd",
        OntologyIri.canonical("http://uri.neuinfo.org/nif/nifstd/"));
  }

  @Test
  public void hashNamespace_stripsTrailingHash() {
    assertEquals("http://www.co-ode.org/ontologies/pizza/pizza.owl",
        OntologyIri.canonical("http://www.co-ode.org/ontologies/pizza/pizza.owl#"));
  }

  @Test
  public void alreadyCleanOrEdgeInputsPassThrough() {
    assertEquals("http://www.ebi.ac.uk/efo", OntologyIri.canonical("http://www.ebi.ac.uk/efo")); // no separator
    assertEquals("", OntologyIri.canonical(""));
    assertNull(OntologyIri.canonical(null));
  }

  @Test
  public void oboId_extractsTheOntologyIdFromAnOboIri() {
    assertEquals("po", OntologyIri.oboId("http://purl.obolibrary.org/obo/po").orElseThrow());
    assertEquals("ncbitaxon", OntologyIri.oboId("http://purl.obolibrary.org/obo/ncbitaxon").orElseThrow());
    // A non-OBO iri has no derivable owner id.
    assertTrue(OntologyIri.oboId("http://webprotege.stanford.edu").isEmpty());
    assertTrue(OntologyIri.oboId("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl").isEmpty());
    assertTrue(OntologyIri.oboId(null).isEmpty());
  }

  @Test
  public void isOboOwner_ownedByTheAcronymThatIsTheOboId_notByImporters() {
    String po = "http://purl.obolibrary.org/obo/po";
    assertTrue(OntologyIri.isOboOwner("PO", po));           // PO is obo/po
    assertFalse(OntologyIri.isOboOwner("GRO-CPGA", po));    // merely imports PO
    assertFalse(OntologyIri.isOboOwner("PAE", po));
    // A GO variant is not GO: normalized "goplus" != "go".
    assertFalse(OntologyIri.isOboOwner("GO-PLUS", "http://purl.obolibrary.org/obo/go"));
    assertTrue(OntologyIri.isOboOwner("GO", "http://purl.obolibrary.org/obo/go"));
    // No OBO id ⇒ no owner, so a placeholder/host base is owned by none.
    assertFalse(OntologyIri.isOboOwner("NIST_GEL", "http://webprotege.stanford.edu"));
  }

  @Test
  @SuppressWarnings("NullAway")
  public void isOboOwner_noAcronymOwnsNothing() {
    assertFalse(OntologyIri.isOboOwner(null, "http://purl.obolibrary.org/obo/po"));
    assertFalse(OntologyIri.isOboOwner("PO", null));
  }
}
