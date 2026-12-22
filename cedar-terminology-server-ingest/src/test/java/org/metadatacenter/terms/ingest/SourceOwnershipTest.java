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

  @Test void reserveApprovedPublisherRootsEvenWhenPeersAreSeenFirst() {
    for (String entry : List.of("PO po GRO-CPGA PAE PSDS", "CIDO cido INBANCIDO", "PTO to TO",
        "FBbi fbbi FBBI", "FB-CV fbcv FBCV", "APOLLO-SV apollo_sv APOLLO_SV",
        "FB-BT fbbt FBBT", "PSIMOD mod MOD", "AIO https://w3id.org/aio/aio-full.owl AI",
        "GFF-M4M http://purl.org/m4m M4M-CHAR", "VIVO http://vivoweb.org/ontology/core VIVO-ISF")) {
      String[] fields = entry.split(" ");
      String iri = fields[1].startsWith("http") ? fields[1] : "http://purl.obolibrary.org/obo/" + fields[1] + ".owl";
      var root = claim(fields[0], iri);
      var selected = SourceOwnership.assess(root);
      assertEquals("approvedBinding", selected.reason());
      assertEquals(iri, selected.iri());
      assertNull(SourceOwnership.assess(claim(fields[0], null)).iri());
      assertNull(SourceOwnership.assess(claim(fields[0], EX)).iri());
      assertNull(SourceOwnership.assess(claim(fields[0], iri + "/")).iri());
      assertEquals(iri, SourceOwnership.assess(claim("agroportal:" + fields[0], iri)).iri());
      for (int i = 2; i < fields.length; i++) {
        var peer = claim(fields[i], iri);
        var rejected = SourceOwnership.assess(peer);
        assertEquals("reservedForOtherSource", rejected.reason());
        assertEquals(List.of(root.key()), rejected.peers());
        assertNull(rejected.iri());
        assertNull(SourceOwnership.assess(claim(fields[i], iri + "/")).iri());
        assertEquals(List.of(rejected), SourceOwnership.resolve(List.of(peer)));
        var both = SourceOwnership.resolve(List.of(root, peer));
        assertTrue(both.containsAll(List.of(selected, rejected)));
        assertEquals(both, SourceOwnership.resolve(List.of(peer, root)));
      }
    }
  }

  @Test void unusedRelativePrefixesCannotSupplyGraphIdentifiers() throws Exception {
    Path file = dir.resolve("scheme.ttl");
    String ttl = """
        @prefix doap: <usefulinc.com/ns/doap#> .
        @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
        <https://example.org/release> a skos:ConceptScheme .
        <https://example.org/item> skos:inScheme <https://example.org/release> .
        """;
    assertEquals(EX, SourceDeclaration.read(Files.writeString(file, ttl), "SKOS", "TEST").iri());
    for (String extra : List.of("doap:test a skos:Concept .", "<relative> a skos:Concept .",
        "<//example.org/x> a skos:Concept .", "<https://example.org/i> doap:label 'x' .",
        "<https://example.org/i> skos:prefLabel 'x'^^doap:label .",
        "<https://example.org/i> skos:inScheme <https://other.example/scheme> .",
        "<https://example.org/two> a skos:ConceptScheme .")) {
      assertNull(SourceDeclaration.read(Files.writeString(file, ttl + extra), "SKOS", "TEST").iri(), extra);
    }
    assertNull(SourceDeclaration.read(Files.writeString(file, ttl.replace(EX, "release")), "SKOS", "TEST").iri());
    assertEquals(EX, SourceDeclaration.read(Files.writeString(file,
        "@base <https://example.org/> .\n" + ttl.replace(EX, "release")), "SKOS", "TEST").iri());
  }

  @Test void namespaceEntitiesHaveALocalBoundAndNeverHideALaterDeclaration() throws Exception {
    String setting = System.getProperty("jdk.xml.entityExpansionLimit");
    String prefix = """
        <?xml version="1.0"?>
        <!DOCTYPE rdf:RDF [
          <!ENTITY ex "https://example.org/" >
        ]>
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                 xmlns:owl="http://www.w3.org/2002/07/owl#">
        <owl:Ontology rdf:about="&ex;release"/>
        """;
    String end = "</rdf:RDF>";
    String body = "<rdf:Description rdf:about='&ex;item'/>".repeat(65_000);
    assertEquals(EX, read(prefix + body + "<rdf:Description>" + "&gt;".repeat(23_000)
        + "</rdf:Description>" + end));
    assertNull(read(prefix + body + "<owl:Ontology rdf:about='&ex;other'/>" + end));
    assertNull(read(prefix + body + "<owl:Ontology rdf:about='&ex;other'>"));
    assertNull(read(prefix.replace("<!ENTITY ex", "<!ENTITY extra '&ex;'><!ENTITY ex") + body + end));
    assertNull(read(prefix.replace("\"https://example.org/\"", "SYSTEM \"file:///unreadable\"") + end));
    assertNull(read(prefix + "<rdf:Description>" + "&ex;".repeat(500_001) + "</rdf:Description>" + end));
    assertEquals(setting, System.getProperty("jdk.xml.entityExpansionLimit"));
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

  @Test void approvedDistributionRequiresExactEvidenceAndReservesTheDeclarationEvenWhenAbsent() throws Exception {
    String id = "http://purl.obolibrary.org/obo/ido-covid-19.owl";
    var rdf = claim("IDOCOVID19", read("<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' "
        + "xmlns:owl='http://www.w3.org/2002/07/owl#'><owl:Ontology rdf:about='" + id + "'/></rdf:RDF>"));
    var functional = claim("IDO-COVID-19", read("Ontology(<" + id + ">)"));
    var approved = SourceOwnership.assess(rdf);
    assertEquals(id, approved.iri());
    assertEquals("approvedBinding", approved.reason());
    var refused = SourceOwnership.assess(functional);
    assertNull(refused.iri());
    assertEquals("reservedForOtherSource", refused.reason());
    assertEquals(List.of(rdf.key()), refused.peers());
    assertEquals(List.of(refused), SourceOwnership.resolve(List.of(functional)));
    var both = SourceOwnership.resolve(List.of(functional, rdf));
    assertEquals(both, SourceOwnership.resolve(List.of(rdf, functional)));
    assertTrue(both.containsAll(List.of(approved, refused)));
    assertNull(SourceOwnership.assess(claim("IDOCOVID19", null)).iri());
    assertNull(SourceOwnership.assess(claim("IDOCOVID19", EX)).iri());
    assertNull(SourceOwnership.assess(claim("IDOCOVID19", id + "/")).iri());
    assertNull(SourceOwnership.assess(claim("OTHER", id + "/")).iri());
    assertEquals(id, SourceOwnership.assess(claim("agroportal:OTHER", id)).iri());
  }

  @Test void functionalAndManchesterClaimsCompeteWithRdfXmlInEitherOrder() throws Exception {
    String xml = "<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' "
        + "xmlns:owl='http://www.w3.org/2002/07/owl#'><owl:Ontology rdf:about='" + EX + "'/></rdf:RDF>";
    var rdf = claim("UNREGISTERED-A", read(xml));
    for (String source : List.of(
        "# ignored\nPrefix(:=<https://example.org/terms#>)\nOntology(<" + EX + "> <urn:version> "
            + "Declaration(Class(:Term)))",
        "Prefix: : <https://example.org/terms#>\nOntology: <" + EX + ">\nClass: :Term")) {
      var other = claim("UNREGISTERED-B", read(source));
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
