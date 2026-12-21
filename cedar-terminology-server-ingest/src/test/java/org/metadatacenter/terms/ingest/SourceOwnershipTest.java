package org.metadatacenter.terms.ingest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SourceKey;

import static org.junit.jupiter.api.Assertions.*;

class SourceOwnershipTest {
  private static final String GO = "http://purl.obolibrary.org/obo/go.owl";
  private static final String EX = "https://example.org/release";
  @TempDir Path dir;

  private SourceOwnership.Claim claim(String key, String id) {
    return new SourceOwnership.Claim(SourceKey.parse(key), "same-model", "file", id);
  }

  @Test void requirePositiveEvidenceAndHonorRegistryAliases() {
    assertEquals(GO, SourceOwnership.assess(claim("GO", GO)).iri());
    assertEquals(GO, SourceOwnership.assess(claim("GO", GO.replace(".owl", ""))).iri());
    assertEquals("registryConflict", SourceOwnership.assess(claim("GO", EX)).reason());
    assertEquals("reservedForOtherSource", SourceOwnership.assess(claim("GO-EXT", GO)).reason());
    assertEquals("reservedForOtherSource", SourceOwnership.assess(claim("MDM", "http://id.nlm.nih.gov/mesh")).reason());
    assertNull(SourceOwnership.assess(claim("OBI_IEE","http://purl.obolibrary.org/obo/obi.owl")).iri());
    assertNull(SourceOwnership.assess(claim("GO", null)).iri());
    for (String iri : List.of("http:/", "https://", "file:/tmp/ont", "urn:x:demo", " https://example.org",
        "https://user@example.org", "http://bad_host.example", "http://ex/#foo", "&missing;", "", "http://x/a|v",
        "http://www.co-ode.org/ontologies/ont.owl")) {
      assertNull(SourceOwnership.assess(claim("EX", iri)).iri(), iri);
    }
  }

  @Test void assessAllClaimsBeforeFilteringEvenWhenContentMatches() {
    var a = claim("AA", EX);
    var b = claim("BB", EX + "/");
    var other = claim("agroportal:AA", EX);
    var d = SourceOwnership.resolve(List.of(a, b, other));
    assertEquals(d, SourceOwnership.resolve(List.of(other, b, a)));
    assertEquals(2, d.stream().filter(x -> x.iri() == null && x.reason().equals("sharedDeclaration")).count());
    assertEquals(1, d.stream().filter(x -> EX.equals(x.iri())).count());
    assertThrows(IllegalArgumentException.class, () -> SourceOwnership.resolve(List.of(a, a)));
  }

  private String read(String text) throws Exception {
    return SourceDeclaration.read(Files.writeString(dir.resolve("source"), text), "OWL", "EX").iri();
  }

  @Test void functionalAndManchesterClaimsCompeteWithRdfXmlInEitherOrder() throws Exception {
    String xml = "<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' "
        + "xmlns:owl='http://www.w3.org/2002/07/owl#'><owl:Ontology rdf:about='" + EX + "'/></rdf:RDF>";
    var rdf = claim("IDOCOVID19", read(xml));
    for (String source : List.of(
        "# ignored\nPrefix(:=<https://example.org/terms#>)\nOntology(<" + EX + "> <urn:version> "
            + "Declaration(Class(:Term)))",
        "Prefix: : <https://example.org/terms#>\nOntology: <" + EX + ">\nClass: :Term")) {
      var other = claim("IDO-COVID-19", read(source));
      assertEquals(EX, other.declaration());
      var decisions = SourceOwnership.resolve(List.of(rdf, other));
      assertEquals(decisions, SourceOwnership.resolve(List.of(other, rdf)));
      assertEquals(2, decisions.size());
      for (var d : decisions) {
        assertNull(d.iri());
        assertEquals("sharedDeclaration", d.reason());
        assertEquals(1, d.peers().size());
      }
    }
  }

  @Test void owlTextRequiresOneExplicitRootAndDoesNotMaskTurtle() throws Exception {
    assertNull(read("Ontology(Import(<" + EX + ">))"));
    assertNull(read("Ontology(<relative>)"));
    assertNull(read("Ontology(<" + EX + ">"));
    assertNull(read("Ontology(<" + EX + ">) Ontology(<" + GO + ">)"));
    assertNull(read("Ontology: <" + EX + ">\nOntology: <" + GO + ">"));
    assertNull(read("Prefix: : <" + EX + "#>\nClass: :Term"));
    assertEquals(EX, read("Ontology(<" + EX + "> Annotation(<urn:label> \"Ontology(<urn:fake>)\"))"));
    assertEquals(EX, read("PREFIX : <http://www.w3.org/2002/07/owl#>\n<" + EX + "> a :Ontology ."));
  }

  @Test void skosRequiresOneDeclaredSchemeAndConsistentMembership() throws Exception {
    Path file = dir.resolve("vocab.ttl");
    String ttl = "@prefix s: <http://www.w3.org/2004/02/skos/core#> . <" + EX + "> a s:ConceptScheme . ";
    assertEquals(EX, SourceDeclaration.read(Files.writeString(file, ttl), "SKOS", "EX").iri());
    assertNull(SourceDeclaration.read(file, "OWL", "EX").iri());
    for (String extra : List.of("<urn:p> s:inScheme <urn:other> .", "<urn:other> a s:ConceptScheme .")) {
      assertEquals("ambiguousDeclaration", SourceDeclaration.read(
          Files.writeString(file, ttl + extra), "SKOS", "EX").issue());
    }
    String xml = "<r:RDF xmlns:r='http://www.w3.org/1999/02/22-rdf-syntax-ns#' "
        + "xmlns:s='http://www.w3.org/2004/02/skos/core#'><s:ConceptScheme r:about='" + EX + "'/></r:RDF>";
    assertEquals(EX, SourceDeclaration.read(Files.writeString(file, xml), "SKOS", "EX").iri());
  }

  @Test void rootDeclarationIgnoresCommentsAndRejectsAmbiguity() throws Exception {
    String head = """
        <r:RDF xmlns:r="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:o="http://www.w3.org/2002/07/owl#"
               xml:base="https://example.org/release">
        <!-- <owl:Ontology rdf:about="https://example.org/fake"/> -->
        """;
    String item = "<o:Ontology r:about=''/>";
    assertEquals(EX, read(head + item + "</r:RDF>"));
    assertNull(read(head + item + "<o:Ontology r:about='https://example.org/other'/></r:RDF>"));
    String typed = "<r:Description r:about='https://example.org/other'><r:type r:resource='http://www.w3.org/2002/07/owl#Ontology'/></r:Description>";
    assertEquals("https://example.org/other", read(head + typed + "</r:RDF>"));
    assertNull(read(head + item + typed + "</r:RDF>"));
    assertNull(read(head + "</r:RDF>"));
    assertNull(read(head + item));
    assertNull(read(head + "<o:Ontology/></r:RDF>"));
    assertEquals(EX, read("<Ontology xmlns='http://www.w3.org/2002/07/owl#' ontologyIRI='" + EX + "'/>"));
    assertEquals(GO, read("format-version: 1.2\nontology: go\n[Term]\nid: GO:0000001"));
    assertEquals("http://purl.obolibrary.org/obo/hp.owl", read("format-version: 1.2\nontology: hp.obo"));
    assertNull(read("format-version: 1.2\nontology: ../hp.obo"));
    assertNull(read("format-version: 1.2\nontology: go\nontology: hp"));
    assertNull(read("format-version: 1.2\n[Term]\nid: GO:0000001"));
    assertEquals(EX, read("@prefix owl: <http://www.w3.org/2002/07/owl#> .\n<" + EX + "> a owl:Ontology ."));
  }
}
