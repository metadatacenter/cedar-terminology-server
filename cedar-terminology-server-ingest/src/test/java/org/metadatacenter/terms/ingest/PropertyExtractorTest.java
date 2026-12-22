package org.metadatacenter.terms.ingest;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;

class PropertyExtractorTest {
  @TempDir Path dir;

  @Test
  void rioCanLoadTheJsonLdProviderDuringFormatDetection() throws Exception {
    var document = new java.io.StringReader("""
        {"@id":"urn:example","urn:label":[{"@value":"Example"}]}
        """);
    var graph = org.eclipse.rdf4j.rio.Rio.parse(
        document, "urn:base", org.eclipse.rdf4j.rio.RDFFormat.JSONLD);
    assertEquals(1, graph.size());
    assertEquals("Example", graph.iterator().next().getObject().stringValue());
  }

  @Test
  void identityAtomsDoNotIntroducePropertiesButDeclarationsAndPropertyAtomsDo() throws Exception {
    var m = OWLManager.createOWLOntologyManager();
    var o = m.createOntology();
    var df = m.getOWLDataFactory();
    var x = df.getSWRLVariable(IRI.create("urn:x"));
    var y = df.getSWRLVariable(IRI.create("urn:y"));
    var same = df.getOWLObjectProperty(IRI.create("http://www.w3.org/2002/07/owl#sameAs"));
    var different = df.getOWLObjectProperty(IRI.create("http://www.w3.org/2002/07/owl#differentFrom"));
    var other = df.getOWLObjectProperty(IRI.create("urn:p"));
    var atom = df.getSWRLObjectPropertyAtom(other, x, y);
    m.addAxiom(o, df.getSWRLRule(Set.of(df.getSWRLSameIndividualAtom(x, y), atom),
        Set.of(df.getSWRLDifferentIndividualsAtom(x, y))));
    var extractor = new PropertyExtractor();
    assertEquals(List.of("urn:p"), extractor.extract(o).stream().map(p -> p.iri()).toList());

    m.addAxiom(o, df.getOWLDeclarationAxiom(same));
    m.addAxiom(o, df.getSWRLRule(Set.of(atom), Set.of(df.getSWRLObjectPropertyAtom(different, x, y))));
    assertEquals(Set.of("urn:p", same.getIRI().toString(), different.getIRI().toString()),
        new HashSet<>(extractor.extract(o).stream().map(p -> p.iri()).toList()));
  }

  @Test
  void malformedVersionInAnUnreviewedDocumentStillFails() throws Exception {
    String turtle = """
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
        <urn:ontology> a owl:Ontology ; owl:versionInfo "2019-05-01"^^xsd:dateTime .
        <urn:example> a owl:ObjectProperty .
        """;
    for (int length : List.of(236889, 295118)) {
      Path file = Files.writeString(dir.resolve("test.ttl"), turtle + " ".repeat(length - turtle.length()));
      assertThrows(org.eclipse.rdf4j.rio.RDFParseException.class, () -> new PropertyExtractor().extract(file));
    }
  }

  @Test
  void extractsEachKindAndMultipleParentsWithoutMixingInClasses() throws Exception {
    var m = OWLManager.createOWLOntologyManager();
    var o = m.createOntology();
    var df = m.getOWLDataFactory();
    var p = df.getOWLObjectProperty(IRI.create("urn:p"));
    var a = df.getOWLObjectProperty(IRI.create("urn:a"));
    var b = df.getOWLObjectProperty(IRI.create("urn:b"));
    m.addAxiom(o, df.getOWLSubObjectPropertyOfAxiom(p, a));
    m.addAxiom(o, df.getOWLSubObjectPropertyOfAxiom(p, b));
    m.addAxiom(o, df.getOWLDeclarationAxiom(df.getOWLDataProperty(IRI.create("urn:data"))));
    m.addAxiom(
        o, df.getOWLDeclarationAxiom(df.getOWLAnnotationProperty(IRI.create("urn:annotation"))));
    m.addAxiom(o, df.getOWLDeclarationAxiom(df.getOWLClass(IRI.create("urn:class"))));
    m.addAxiom(
        o,
        df.getOWLAnnotationAssertionAxiom(
            df.getRDFSLabel(), p.getIRI(), df.getOWLLiteral("Property", "en")));
    m.addAxiom(
        o,
        df.getOWLAnnotationAssertionAxiom(
            df.getRDFSLabel(), p.getIRI(), df.getOWLLiteral("Propriété", "fr")));
    var result = new PropertyExtractor().extract(o);
    assertEquals(
        Set.of("object", "datatype", "annotation"),
        new HashSet<>(result.stream().map(x -> x.kind()).toList()));
    assertFalse(result.stream().anyMatch(x -> x.iri().equals("urn:class")));
    var property = result.stream().filter(x -> x.iri().equals("urn:p")).findFirst().orElseThrow();
    assertEquals(List.of("urn:a", "urn:b"), property.parents());
    assertEquals("Property", property.label());
    assertEquals(2, property.literals().size());
  }

  @Test
  void annotatedEquivalenceDoesNotLoseAnUnrelatedPropertyLabel() throws Exception {
    Path file = Files.writeString(dir.resolve("annotated.owl"), """
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                 xmlns:rdfs="http://www.w3.org/2000/01/rdf-schema#"
                 xmlns:owl="http://www.w3.org/2002/07/owl#">
          <owl:ObjectProperty rdf:about="https://example.org/p"><rdfs:label>has version</rdfs:label></owl:ObjectProperty>
          <owl:Axiom>
            <rdfs:comment>note</rdfs:comment>
            <owl:annotatedSource rdf:resource="https://example.org/a"/>
            <owl:annotatedProperty rdf:resource="http://www.w3.org/2002/07/owl#equivalentClass"/>
            <owl:annotatedTarget rdf:resource="https://example.org/b"/>
          </owl:Axiom>
        </rdf:RDF>
        """);
    var properties = new PropertyExtractor().extract(file);
    var p = properties.stream().filter(x -> x.iri().equals("https://example.org/p")).findFirst().orElseThrow();
    assertEquals("has version", p.label());
    assertEquals(1, p.literals().size());
  }

  @Test
  void importsAreNotFetched() throws Exception {
    Path f = dir.resolve("source.owl");
    Files.writeString(
        f,
        """
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:owl="http://www.w3.org/2002/07/owl#">
          <owl:Ontology rdf:about="urn:source"><owl:imports rdf:resource="http://127.0.0.1:1/must-not-fetch"/></owl:Ontology>
          <owl:ObjectProperty rdf:about="urn:property"/>
        </rdf:RDF>
        """);
    var result = new PropertyExtractor().extract(f);
    assertTrue(result.stream().anyMatch(x -> x.iri().equals("urn:property")));
  }

  @Test
  void streamingRetainsTheFullParsersPropertyModelAcrossRdfFormats() throws Exception {
    Path turtle = dir.resolve("properties.ttl");
    Files.writeString(
        turtle,
        """
      @prefix : <urn:test:> .
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      :child a owl:ObjectProperty; rdfs:subPropertyOf :left, :right;
        rdfs:label "Child"@en, "Enfant"@fr; :note "A property annotation" .
      :left a owl:ObjectProperty . :right a owl:ObjectProperty .
      :data a owl:DatatypeProperty; rdfs:label "Data" .
      :annotation a owl:AnnotationProperty; rdfs:subPropertyOf :parentAnnotation .
      :parentAnnotation a owl:AnnotationProperty .
      :class a owl:Class; :undeclared "A class annotation"; rdfs:resource "Nonstandard property in a reserved namespace";
        rdfs:subClassOf [ a owl:Restriction; owl:onProperty :implicit; owl:someValuesFrom :class ] .
      """);
    PropertyExtractor extractor = new PropertyExtractor();
    assertEquals(
        propertyHash(extractor.extractOwl(turtle)), propertyHash(extractor.extract(turtle)));
    var manager = OWLManager.createOWLOntologyManager();
    var ontology = manager.loadOntologyFromOntologyDocument(turtle.toFile());
    Path xml = dir.resolve("properties.rdf");
    manager.saveOntology(
        ontology,
        new org.semanticweb.owlapi.formats.RDFXMLDocumentFormat(),
        IRI.create(xml.toUri()));
    assertEquals(propertyHash(extractor.extractOwl(xml)), propertyHash(extractor.extract(xml)));
  }

  private static final String PREFIXES =
      """
      @prefix : <urn:test:> .
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
      """;

  private Map<String, org.metadatacenter.terms.store.SnapshotProperties.Property> byIri(
      List<org.metadatacenter.terms.store.SnapshotProperties.Property> properties) {
    Map<String, org.metadatacenter.terms.store.SnapshotProperties.Property> out = new HashMap<>();
    for (var p : properties) out.put(p.iri(), p);
    return out;
  }

  @Test
  void aPropertysLabelIsEnglishThenUntaggedThenAnyOtherLanguageAndNeverBlank() throws Exception {
    Path turtle = dir.resolve("labels.ttl");
    Files.writeString(
        turtle,
        PREFIXES
            + """
      :english a owl:ObjectProperty; rdfs:label "Enfant"@fr, "Child plain", "Child"@en .
      :untagged a owl:ObjectProperty; rdfs:label "Enfant"@fr, "Child plain" .
      :foreign a owl:ObjectProperty; rdfs:label "Kind"@de, "Enfant"@fr .
      :blank a owl:ObjectProperty; rdfs:label "  "@en, "Real"@fr .
      :commented a owl:ObjectProperty; rdfs:comment "Not a name"@en .
      :skos a owl:ObjectProperty; skos:prefLabel "Preferred"@fr .
      """);
    var properties = byIri(new PropertyExtractor().extract(turtle));
    assertEquals("Child", requireNonNull(properties.get("urn:test:english")).label());
    assertEquals("Child plain", requireNonNull(properties.get("urn:test:untagged")).label());
    assertEquals("Kind", requireNonNull(properties.get("urn:test:foreign")).label(),
        "among other languages, the first in the source");
    assertEquals("Real", requireNonNull(properties.get("urn:test:blank")).label(), "a blank label names nothing");
    assertEquals("Preferred", requireNonNull(properties.get("urn:test:skos")).label());
    // A comment is not a name, so the property falls back to its IRI, here whole for want of a
    // '#' or '/' to cut it at.
    assertEquals("urn:test:commented", requireNonNull(properties.get("urn:test:commented")).label());
  }

  @Test
  void aPropertyWithNoLabelIsNamedByTheLastSegmentOfItsIri() throws Exception {
    var m = OWLManager.createOWLOntologyManager();
    var o = m.createOntology();
    var df = m.getOWLDataFactory();
    m.addAxiom(o, df.getOWLDeclarationAxiom(df.getOWLObjectProperty(IRI.create("http://e/a#part_of"))));
    m.addAxiom(o, df.getOWLDeclarationAxiom(df.getOWLObjectProperty(IRI.create("http://e/a/has_part"))));
    var properties = byIri(new PropertyExtractor().extract(o));
    assertEquals("part_of", requireNonNull(properties.get("http://e/a#part_of")).label());
    assertEquals("has_part", requireNonNull(properties.get("http://e/a/has_part")).label());
  }

  @Test
  void aPropertyIsObsoleteOnlyWhenDeprecatedIsTrueOrOne() throws Exception {
    var m = OWLManager.createOWLOntologyManager();
    var o = m.createOntology();
    var df = m.getOWLDataFactory();
    var deprecated = df.getOWLAnnotationProperty(IRI.create("http://www.w3.org/2002/07/owl#deprecated"));
    for (String value : List.of("true", "1", "false", "0")) {
      var p = df.getOWLObjectProperty(IRI.create("urn:p-" + value));
      m.addAxiom(o, df.getOWLDeclarationAxiom(p));
      m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(deprecated, p.getIRI(), df.getOWLLiteral(value)));
    }
    var other = df.getOWLObjectProperty(IRI.create("urn:p-commented"));
    m.addAxiom(o, df.getOWLDeclarationAxiom(other));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(df.getRDFSComment(), other.getIRI(), df.getOWLLiteral("true")));
    var properties = byIri(new PropertyExtractor().extract(o));
    assertTrue(requireNonNull(properties.get("urn:p-true")).obsolete());
    assertTrue(requireNonNull(properties.get("urn:p-1")).obsolete());
    assertFalse(requireNonNull(properties.get("urn:p-false")).obsolete());
    assertFalse(requireNonNull(properties.get("urn:p-0")).obsolete());
    assertFalse(requireNonNull(properties.get("urn:p-commented")).obsolete(), "only owl:deprecated deprecates");
  }

  @Test
  void propertiesAreReturnedInIriOrder() throws Exception {
    var m = OWLManager.createOWLOntologyManager();
    var o = m.createOntology();
    var df = m.getOWLDataFactory();
    for (String name : List.of("urn:z", "urn:a", "urn:m")) {
      m.addAxiom(o, df.getOWLDeclarationAxiom(df.getOWLObjectProperty(IRI.create(name))));
    }
    assertEquals(
        List.of("urn:a", "urn:m", "urn:z"),
        new PropertyExtractor().extract(o).stream().map(x -> x.iri()).toList());
  }

  @Test
  void streamingKeepsAPropertyDeclaredByAnyOfItsCharacteristics() throws Exception {
    Path turtle = dir.resolve("characteristics.ttl");
    Files.writeString(
        turtle,
        PREFIXES
            + """
      :transitive a owl:TransitiveProperty; rdfs:label "transitive" .
      :functional a owl:FunctionalProperty, owl:ObjectProperty; rdfs:label "functional" .
      :inverseFunctional a owl:InverseFunctionalProperty; rdfs:label "inverse functional" .
      :symmetric a owl:SymmetricProperty; rdfs:label "symmetric" .
      :asymmetric a owl:AsymmetricProperty; rdfs:label "asymmetric" .
      :reflexive a owl:ReflexiveProperty; rdfs:label "reflexive" .
      :irreflexive a owl:IrreflexiveProperty; rdfs:label "irreflexive" .
      :plain a rdf:Property; rdfs:label "plain" .
      :data a owl:DatatypeProperty; rdfs:label "data" .
      :annotation a owl:AnnotationProperty; rdfs:label "annotation"@en; owl:deprecated true .
      :inverse owl:inverseOf :transitive; rdfs:label "inverse" .
      :equivalent owl:equivalentProperty :data; rdfs:label "equivalent" .
      :sub rdfs:subPropertyOf :symmetric; rdfs:label "sub" .
      :thing a owl:Class; rdfs:label "thing" .
      """);
    PropertyExtractor extractor = new PropertyExtractor();
    var streamed = extractor.extract(turtle);
    var parsed = extractor.extractOwl(turtle);
    assertEquals(
        parsed.stream().map(x -> x.iri() + " " + x.kind() + " " + x.label() + " " + x.obsolete()).toList(),
        streamed.stream().map(x -> x.iri() + " " + x.kind() + " " + x.label() + " " + x.obsolete()).toList());
    assertEquals(propertyHash(parsed), propertyHash(streamed));
    var found = byIri(streamed);
    for (String name : List.of("transitive", "inverseFunctional", "symmetric", "asymmetric", "reflexive",
        "irreflexive", "data", "annotation", "inverse", "sub")) {
      assertTrue(found.containsKey("urn:test:" + name), name + " is a property: " + found.keySet());
    }
    assertEquals("transitive", requireNonNull(found.get("urn:test:transitive")).label());
    assertTrue(requireNonNull(found.get("urn:test:annotation")).obsolete());
    assertFalse(found.containsKey("urn:test:thing"));
  }

  @Test
  void aFunctionalSyntaxDocumentIsReadByTheFullParser() throws Exception {
    Path functional = dir.resolve("properties.ofn");
    Files.writeString(
        functional,
        """
        Prefix(rdfs:=<http://www.w3.org/2000/01/rdf-schema#>)
        Ontology(<urn:functional>
          Declaration(ObjectProperty(<urn:functional:p>))
          AnnotationAssertion(rdfs:label <urn:functional:p> "Functional property"@en)
        )
        """);
    var properties = byIri(new PropertyExtractor().extract(functional));
    assertEquals("Functional property", requireNonNull(properties.get("urn:functional:p")).label());
  }

  private String propertyHash(
      List<org.metadatacenter.terms.store.SnapshotProperties.Property> properties)
      throws Exception {
    try (var store = org.metadatacenter.terms.store.SnapshotStore.openInMemory()) {
      store.initSchema();
      store.properties().write(properties);
      return store.normalizedContentHash(true);
    }
  }
}
