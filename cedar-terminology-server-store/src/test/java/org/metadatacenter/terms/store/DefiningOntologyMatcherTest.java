package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whether an ontology defines a term IRI or imports it: OBO ownership by identifier, ownership by a
 * registered base prefix, the placeholder namespaces no ontology owns, and the shared schemes and
 * identifiers that never confer ownership.
 */
public class DefiningOntologyMatcherTest {

  private static final String OBO = "http://purl.obolibrary.org/obo/";
  private static final String M4M = "http://purl.org/m4m/";

  @Test
  public void sharedAndToolingNamespacesArePlaceholders() {
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace(null));
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace(""));
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace("   "));
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace(M4M));
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace(OBO));
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace("HTTPS://PURL.OBOLIBRARY.ORG/OBO/"));
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace("http://webprotege.stanford.edu/R"));
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace("http://www.semanticweb.org/ontologies/2020/x#"));
    assertTrue(DefiningOntologyMatcher.isPlaceholderNamespace("https://example.com/"));

    assertFalse(DefiningOntologyMatcher.isPlaceholderNamespace("http://www.ebi.ac.uk/efo/"));
    assertFalse(DefiningOntologyMatcher.isPlaceholderNamespace(OBO + "GO_"));
    assertFalse(DefiningOntologyMatcher.isPlaceholderNamespace(M4M + "char/"));
  }

  @Test
  public void anOboTermIsDefinedByTheOntologyItsIdentifierNames() {
    Map<String, Set<String>> none = Map.of();
    assertTrue(DefiningOntologyMatcher.isDefining("GO", OBO + "GO_0005739", none));
    assertTrue(DefiningOntologyMatcher.isDefining("NCBITAXON", OBO + "NCBITaxon_9606", none));
    assertFalse(DefiningOntologyMatcher.isDefining("GO-PLUS", OBO + "GO_0005739", none));
    assertFalse(DefiningOntologyMatcher.isDefining("UBERON", OBO + "GO_0005739", none));
  }

  @Test
  public void anOboTermIsAlsoDefinedByAnOntologyRegisteringItsPrefix() {
    Map<String, Set<String>> prefixes = Map.of(
        "MULTI", Set.of(OBO + "GO_", OBO + "CHEBI_"),
        "WRAPPER", Set.of(OBO));
    assertTrue(DefiningOntologyMatcher.isDefining("MULTI", OBO + "GO_0005739", prefixes));
    assertTrue(DefiningOntologyMatcher.isDefining("MULTI", OBO + "CHEBI_15377", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("MULTI", OBO + "UBERON_0000955", prefixes));
    // The OBO resolver root is a placeholder, so registering it claims nothing.
    assertFalse(DefiningOntologyMatcher.isDefining("WRAPPER", OBO + "GO_0005739", prefixes));
  }

  @Test
  public void aNonOboTermIsDefinedByTheOwnerOfARealPrefix() {
    Map<String, Set<String>> prefixes = Map.of(
        "EFO", Set.of("http://www.ebi.ac.uk/efo/"),
        "WEBPROTEGE", Set.of("http://webprotege.stanford.edu/"));
    assertTrue(DefiningOntologyMatcher.isDefining("EFO", "http://www.ebi.ac.uk/efo/EFO_0000311", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("EFO", "http://purl.org/other/1", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("UNKNOWN", "http://www.ebi.ac.uk/efo/EFO_0000311", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("WEBPROTEGE", "http://webprotege.stanford.edu/R1", prefixes));
  }

  @Test
  public void missingInputsDefineNothing() {
    Map<String, Set<String>> prefixes = Map.of("EFO", Set.of("http://www.ebi.ac.uk/efo/"));
    String term = "http://www.ebi.ac.uk/efo/EFO_0000311";
    assertFalse(DefiningOntologyMatcher.isDefining(null, term, prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining(" ", term, prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("EFO", null, prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("EFO", "", prefixes));
  }

  @Test
  public void sharedSchemesAndNumericM4mIdentifiersAreOwnedByNoOne() {
    Map<String, Set<String>> prefixes = Map.of(
        "GDMT", Set.of(DefiningOntologyMatcher.GDMT_SCHEME),
        "M4M-CHAR", Set.of(M4M + "1"),
        "M4M-WORDS", Set.of(M4M + "a"));
    assertFalse(DefiningOntologyMatcher.isDefining("GDMT", DefiningOntologyMatcher.GDMT_SCHEME, prefixes));
    assertTrue(DefiningOntologyMatcher.isDefining("GDMT", DefiningOntologyMatcher.GDMT_SCHEME + "Term1", prefixes));

    assertFalse(DefiningOntologyMatcher.isDefining("M4M-CHAR", M4M + "12345", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("M4M-CHAR", M4M, prefixes));
    // An identifier with anything but digits after the root is not one of the shared numeric ones.
    assertTrue(DefiningOntologyMatcher.isDefining("M4M-CHAR", M4M + "12-3", prefixes));
    assertTrue(DefiningOntologyMatcher.isDefining("M4M-CHAR", M4M + "12a", prefixes));
    assertTrue(DefiningOntologyMatcher.isDefining("M4M-WORDS", M4M + "abc", prefixes));
  }

  @Test
  public void aTermIsImportedOnlyWhenAnotherOntologyAloneClaimsIt() {
    Map<String, Set<String>> prefixes = Map.of(
        "EFO", Set.of("http://www.ebi.ac.uk/efo/"),
        "NCIT", Set.of("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#"),
        "NCIT-COPY", Set.of("http://ncicb.nci.nih.gov/xml/owl/EVS/"),
        "GO-PLUS", Set.of("http://example.net/go-plus/"));
    assertTrue(DefiningOntologyMatcher.isImported("OBI", "http://www.ebi.ac.uk/efo/EFO_0000311", prefixes));
    assertFalse(DefiningOntologyMatcher.isImported("EFO", "http://www.ebi.ac.uk/efo/EFO_0000311", prefixes));
    // Nobody claims it, so whether it is imported is unknown.
    assertFalse(DefiningOntologyMatcher.isImported("OBI", "http://purl.org/unclaimed/1", prefixes));
    // Two claimants make the owner ambiguous.
    assertFalse(DefiningOntologyMatcher.isImported("OBI", "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C1",
        prefixes));
    // The claimant is the same ontology under a differently punctuated acronym.
    assertFalse(DefiningOntologyMatcher.isImported("GOPLUS", "http://example.net/go-plus/1", prefixes));
  }

  @Test
  public void sharedSchemesAndMissingInputsAreNeverImports() {
    Map<String, Set<String>> prefixes = Map.of(
        "GDMT", Set.of(DefiningOntologyMatcher.GDMT_SCHEME),
        "M4M-CHAR", Set.of(M4M + "1"));
    assertFalse(DefiningOntologyMatcher.isImported("OPD-NAMBOBI", DefiningOntologyMatcher.GDMT_SCHEME + "Term1",
        prefixes));
    assertFalse(DefiningOntologyMatcher.isImported("GFF-M4M", M4M + "123", prefixes));
    assertFalse(DefiningOntologyMatcher.isImported(null, M4M + "123", prefixes));
    assertFalse(DefiningOntologyMatcher.isImported("", M4M + "123", prefixes));
    assertFalse(DefiningOntologyMatcher.isImported("GFF-M4M", null, prefixes));
    assertFalse(DefiningOntologyMatcher.isImported("GFF-M4M", " ", prefixes));
  }

  @Test
  public void psimodAndModDoNotImportFromEachOther() {
    Map<String, Set<String>> psimodOwns = Map.of("PSIMOD", Set.of("http://example.net/mod/"));
    Map<String, Set<String>> modOwns = Map.of("MOD", Set.of("http://example.net/mod/"));
    String term = "http://example.net/mod/00046";
    assertFalse(DefiningOntologyMatcher.isImported("MOD", term, psimodOwns));
    assertFalse(DefiningOntologyMatcher.isImported("PSIMOD", term, modOwns));
    assertTrue(DefiningOntologyMatcher.isImported("UNIMOD", term, modOwns));
    assertTrue(DefiningOntologyMatcher.isImported("UNIMOD", term, psimodOwns));
    assertTrue(DefiningOntologyMatcher.isImported("PSIMOD", term, Map.of("OTHER", Set.of("http://example.net/mod/"))));
    assertTrue(DefiningOntologyMatcher.isImported("MOD", term, Map.of("OTHER", Set.of("http://example.net/mod/"))));
  }
}
