package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLAnnotationProperty;
import org.semanticweb.owlapi.model.OWLAnnotationValue;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Builds a small SKOS vocabulary in memory (skos:broader/narrower as annotation assertions with
 * IRI values, the way real SKOS files present it) and verifies the extractor's hierarchy, labels,
 * and obsolescence handling.
 *
 * <pre>
 *        root        echo   (roots)
 *         |
 *         B
 *       / | \
 *      A  C  D
 *  A: deprecated, replaced by C.  D reached via B skos:narrower D.
 * </pre>
 */
public class SkosHierarchyExtractorTest {

  private static final String SKOS = "http://www.w3.org/2004/02/skos/core#";
  private static final String DCT = "http://purl.org/dc/terms/";
  private static final String BASE = "http://ex/skos/";

  private SnapshotStore store;
  private OWLOntology ont;

  private static IRI c(String s) {
    return IRI.create(BASE + s);
  }

  @BeforeEach
  public void setUp() throws Exception {
    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    ont = m.createOntology(IRI.create(BASE + "scheme"));

    OWLAnnotationProperty broader = df.getOWLAnnotationProperty(IRI.create(SKOS + "broader"));
    OWLAnnotationProperty narrower = df.getOWLAnnotationProperty(IRI.create(SKOS + "narrower"));
    OWLAnnotationProperty prefLabel = df.getOWLAnnotationProperty(IRI.create(SKOS + "prefLabel"));
    OWLAnnotationProperty isReplacedBy = df.getOWLAnnotationProperty(IRI.create(DCT + "isReplacedBy"));

    // Hierarchy via broader (child -> parent) and one narrower (parent -> child).
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(broader, c("A"), c("B")));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(broader, c("C"), c("B")));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(broader, c("B"), c("root")));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(narrower, c("B"), c("D"))); // D is a child of B

    // Labels (English preferred over other languages).
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(prefLabel, c("A"), df.getOWLLiteral("Alpha", "en")));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(prefLabel, c("A"), df.getOWLLiteral("Alfa", "de")));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(prefLabel, c("B"), df.getOWLLiteral("Beta", "en")));

    // A is obsolete, replaced by C.
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(df.getOWLDeprecated(), c("A"), df.getOWLLiteral(true)));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(isReplacedBy, c("A"), c("C")));

    // A concept typed skos:Concept with no broader/narrower (a standalone root).
    m.addAxiom(ont, df.getOWLClassAssertionAxiom(
        df.getOWLClass(IRI.create(SKOS + "Concept")), df.getOWLNamedIndividual(c("echo"))));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(prefLabel, c("echo"), df.getOWLLiteral("Echo", "en")));

    store = SnapshotStore.openInMemory();
    store.initSchema();
    new SkosHierarchyExtractor().extract(ont, store);
  }

  @AfterEach
  public void tearDown() throws Exception {
    store.close();
  }

  @Test
  public void broaderAndNarrowerBecomeChildToParentEdges() throws Exception {
    // children of B are A, C (broader) and D (narrower inverse)
    assertEquals(List.of(BASE + "A", BASE + "C", BASE + "D"), store.children(BASE + "B"));
    assertEquals(List.of(BASE + "B"), store.parents(BASE + "A"));
  }

  @Test
  public void rootsAreConceptsWithNoBroader() throws Exception {
    // "root" (top of the broader chain) and "echo" (typed skos:Concept, no broader)
    assertEquals(List.of(BASE + "echo", BASE + "root"), store.roots());
  }

  @Test
  public void descendantsAreTransitive() throws Exception {
    assertEquals(List.of(BASE + "A", BASE + "B", BASE + "C", BASE + "D"), store.descendants(BASE + "root"));
  }

  @Test
  public void prefersEnglishPrefLabel() throws Exception {
    assertEquals("Alpha", store.prefLabel(BASE + "A").orElseThrow());
    assertEquals("Echo", store.prefLabel(BASE + "echo").orElseThrow());
  }

  @Test
  public void aDeclaredPropertyIsNotAConceptUnlessTypedOne() throws Exception {
    // HRAVS declares each metadata field it describes as an annotation property with a prefLabel.
    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    OWLOntology vocabulary = m.createOntology(IRI.create(BASE + "fields"));
    OWLAnnotationProperty prefLabel = df.getOWLAnnotationProperty(IRI.create(SKOS + "prefLabel"));
    OWLAnnotationProperty broader = df.getOWLAnnotationProperty(IRI.create(SKOS + "broader"));
    m.addAxiom(vocabulary, df.getOWLDeclarationAxiom(df.getOWLAnnotationProperty(c("sample_id"))));
    m.addAxiom(vocabulary, df.getOWLAnnotationAssertionAxiom(prefLabel, c("sample_id"), df.getOWLLiteral("sample_id")));
    m.addAxiom(vocabulary, df.getOWLDeclarationAxiom(df.getOWLObjectProperty(c("relatedTo"))));
    m.addAxiom(vocabulary, df.getOWLAnnotationAssertionAxiom(broader, c("relatedTo"), c("unit")));
    m.addAxiom(vocabulary, df.getOWLDeclarationAxiom(df.getOWLDataProperty(c("measured"))));
    m.addAxiom(vocabulary, df.getOWLAnnotationAssertionAxiom(prefLabel, c("measured"), df.getOWLLiteral("measured")));
    m.addAxiom(vocabulary, df.getOWLDeclarationAxiom(df.getOWLAnnotationProperty(c("both"))));
    m.addAxiom(vocabulary, df.getOWLClassAssertionAxiom(
        df.getOWLClass(IRI.create(SKOS + "Concept")), df.getOWLNamedIndividual(c("both"))));
    m.addAxiom(vocabulary, df.getOWLAnnotationAssertionAxiom(prefLabel, c("unit"), df.getOWLLiteral("Unit", "en")));
    m.addAxiom(vocabulary, df.getOWLAnnotationAssertionAxiom(broader, c("mm"), c("unit")));

    try (SnapshotStore fields = SnapshotStore.openInMemory()) {
      fields.initSchema();
      new SkosHierarchyExtractor().extract(vocabulary, fields);
      assertEquals(List.of(BASE + "both", BASE + "mm", BASE + "unit"),
          fields.allConceptMeta().stream().map(SnapshotStore.ConceptMeta::iri).sorted().toList());
      assertEquals(List.of(BASE + "both", BASE + "unit"), fields.roots());
      assertEquals(List.of(BASE + "mm"), fields.children(BASE + "unit"));
    }
  }

  @Test
  public void capturesObsoleteAndReplacedBy() throws Exception {
    SnapshotStore.ConceptMeta a = store.allConceptMeta().stream()
        .filter(x -> x.iri().equals(BASE + "A")).findFirst().orElseThrow();
    assertTrue(a.obsolete());
    assertEquals(BASE + "C", a.replacedBy());
  }

  @Test
  public void capturesSkosNotationAndOboInOwlId() throws Exception {
    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    OWLOntology vocabulary = m.createOntology(IRI.create(BASE + "codes"));
    OWLAnnotationProperty prefLabel = df.getOWLAnnotationProperty(IRI.create(SKOS + "prefLabel"));
    OWLAnnotationProperty notation = df.getOWLAnnotationProperty(IRI.create(SKOS + "notation"));
    OWLAnnotationProperty oboId =
        df.getOWLAnnotationProperty(IRI.create("http://www.geneontology.org/formats/oboInOwl#id"));
    m.addAxiom(vocabulary, df.getOWLAnnotationAssertionAxiom(prefLabel, c("x"), df.getOWLLiteral("Ex", "en")));
    m.addAxiom(vocabulary, df.getOWLAnnotationAssertionAxiom(notation, c("x"), df.getOWLLiteral("X-01")));
    m.addAxiom(vocabulary, df.getOWLAnnotationAssertionAxiom(oboId, c("x"), df.getOWLLiteral("EX:01")));
    m.addAxiom(vocabulary, df.getOWLAnnotationAssertionAxiom(notation, c("notaconcept"), df.getOWLLiteral("IGN")));

    try (SnapshotStore codes = SnapshotStore.openInMemory()) {
      codes.initSchema();
      new SkosHierarchyExtractor().extract(vocabulary, codes);
      assertEquals("X-01", SnapshotStore.servedNotation(codes.notations(BASE + "x")));
      assertEquals(2, codes.notationCount());
    }
  }

  /* ------------------------------------------------------------------------------------------
   * rdfs:label as the fallback name of a concept with no skos:prefLabel
   * ---------------------------------------------------------------------------------------- */

  private static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
  private static final String OWL = "http://www.w3.org/2002/07/owl#";

  /** A fresh vocabulary for one test, with helpers to state its triples. */
  private static final class Vocabulary {
    final OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    final OWLDataFactory df = m.getOWLDataFactory();
    final OWLOntology ont;

    Vocabulary(String name) throws Exception {
      ont = m.createOntology(IRI.create(BASE + name));
    }

    Vocabulary concept(String s) {
      m.addAxiom(ont, df.getOWLClassAssertionAxiom(
          df.getOWLClass(IRI.create(SKOS + "Concept")), df.getOWLNamedIndividual(c(s))));
      return this;
    }

    Vocabulary typed(String s, String type) {
      m.addAxiom(ont, df.getOWLClassAssertionAxiom(df.getOWLClass(IRI.create(type)), df.getOWLNamedIndividual(c(s))));
      return this;
    }

    Vocabulary link(String s, String p, String o) {
      return state(s, p, c(o));
    }

    Vocabulary text(String s, String p, String value, String lang) {
      return state(s, p, df.getOWLLiteral(value, lang));
    }

    private Vocabulary state(String s, String p, OWLAnnotationValue value) {
      m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(df.getOWLAnnotationProperty(IRI.create(p)), c(s), value));
      return this;
    }

    SnapshotStore extract() throws Exception {
      SnapshotStore out = SnapshotStore.openInMemory();
      out.initSchema();
      new SkosHierarchyExtractor().extract(ont, out);
      return out;
    }
  }

  @Test
  public void aConceptWithOnlyRdfsLabelIsNamedByIt() throws Exception {
    // FAST's shape: an LCSH concept typed skos:Concept and named only by an untagged rdfs:label.
    Vocabulary v = new Vocabulary("fast")
        .concept("lcsh").text("lcsh", RDFS_LABEL, "World beat (Music)", "")
        .link("fast", SKOS + "relatedMatch", "lcsh").text("fast", SKOS + "prefLabel", "World music", "")
        // English displaces another language, even one stated first.
        .concept("cat").text("cat", RDFS_LABEL, "chat", "fr").text("cat", RDFS_LABEL, "Cat", "en")
        // A regional English is English.
        .concept("colour").text("colour", RDFS_LABEL, "Farbe", "de").text("colour", RDFS_LABEL, "Colour", "en-GB")
        // With no English, any language serves.
        .concept("chien").text("chien", RDFS_LABEL, "chien", "fr")
        // A plain name displaces a list packed into one literal, whichever is stated first.
        .concept("flu").text("flu", RDFS_LABEL, "Influenza A\nInfluenza B", "en").text("flu", RDFS_LABEL, "Influenza", "en")
        .concept("cold").text("cold", RDFS_LABEL, "Common cold", "").text("cold", RDFS_LABEL, "Rhinitis\nCoryza", "")
        // An endpoint of skos:broader is a concept too.
        .link("leaf", SKOS + "broader", "cat").text("leaf", RDFS_LABEL, "Kitten", "en")
        // A concept with neither predicate.
        .concept("bare");

    try (SnapshotStore s = v.extract()) {
      assertEquals("World beat (Music)", s.prefLabel(BASE + "lcsh").orElseThrow());
      assertEquals("Cat", s.prefLabel(BASE + "cat").orElseThrow());
      assertEquals("Colour", s.prefLabel(BASE + "colour").orElseThrow());
      assertEquals("chien", s.prefLabel(BASE + "chien").orElseThrow());
      assertEquals("Influenza", s.prefLabel(BASE + "flu").orElseThrow());
      assertEquals("Common cold", s.prefLabel(BASE + "cold").orElseThrow());
      assertEquals("Kitten", s.prefLabel(BASE + "leaf").orElseThrow());
      // The IRI fragment is left for a concept with neither predicate, and for no other.
      s.fillMissingLabelsFromIri();
      assertEquals("bare", s.prefLabel(BASE + "bare").orElseThrow());
      assertEquals("World beat (Music)", s.prefLabel(BASE + "lcsh").orElseThrow());
    }
  }

  @Test
  public void skosPrefLabelInAnyLanguageOutranksRdfsLabel() throws Exception {
    Vocabulary v = new Vocabulary("precedence")
        // A German skos:prefLabel outranks an English rdfs:label stated before it.
        .concept("katze").text("katze", RDFS_LABEL, "Cat", "en").text("katze", SKOS + "prefLabel", "Katze", "de")
        // An untagged skos:prefLabel outranks an English rdfs:label.
        .concept("plain").text("plain", SKOS + "prefLabel", "Plain", "").text("plain", RDFS_LABEL, "Labelled", "en")
        // English against English: skos:prefLabel.
        .concept("both").text("both", RDFS_LABEL, "Alpha", "en").text("both", SKOS + "prefLabel", "Omega", "en")
        // A packed skos:prefLabel list still outranks a plain rdfs:label: the predicate ranks first.
        .concept("listed").text("listed", SKOS + "prefLabel", "First\nSecond", "en")
        .text("listed", RDFS_LABEL, "Single", "en")
        // A blank skos:prefLabel offers no name, so rdfs:label names the concept.
        .concept("blank").text("blank", SKOS + "prefLabel", "  ", "en").text("blank", RDFS_LABEL, "Named", "en");

    try (SnapshotStore s = v.extract()) {
      assertEquals("Katze", s.prefLabel(BASE + "katze").orElseThrow());
      assertEquals("Plain", s.prefLabel(BASE + "plain").orElseThrow());
      assertEquals("Omega", s.prefLabel(BASE + "both").orElseThrow());
      assertEquals("First", s.prefLabel(BASE + "listed").orElseThrow());
      assertEquals("Named", s.prefLabel(BASE + "blank").orElseThrow());
      // Both predicates stay in the label table.
      List<SnapshotStore.LabelEntry> katze = s.labels(BASE + "katze");
      assertTrue(katze.contains(new SnapshotStore.LabelEntry("skos:prefLabel", "de", "Katze")), katze.toString());
      assertTrue(katze.contains(new SnapshotStore.LabelEntry("rdfs:label", "en", "Cat")), katze.toString());
    }
  }

  @Test
  public void rdfsLabelNeverMakesASubjectAConcept() throws Exception {
    Vocabulary v = new Vocabulary("scheme")
        .typed("scheme", SKOS + "ConceptScheme").text("scheme", RDFS_LABEL, "The Scheme", "en")
        .typed("header", OWL + "Ontology").text("header", RDFS_LABEL, "The Ontology", "en")
        .text("authority", RDFS_LABEL, "Publishing Authority", "en")
        .link("authority", SKOS + "related", "unrelated")
        .link("annotation", SKOS + "inScheme", "scheme").text("annotation", RDFS_LABEL, "a note", "en")
        .concept("term").text("term", RDFS_LABEL, "Term", "en").link("term", SKOS + "inScheme", "scheme")
        .link("child", SKOS + "broader", "term");

    try (SnapshotStore s = v.extract()) {
      assertEquals(List.of(BASE + "child", BASE + "term"),
          s.allConceptMeta().stream().map(SnapshotStore.ConceptMeta::iri).sorted().toList());
      assertEquals("Term", s.prefLabel(BASE + "term").orElseThrow());
      assertTrue(s.prefLabel(BASE + "child").isEmpty(), "child carries no name");
      assertFalse(s.allLabels().stream().anyMatch(row -> !row.conceptIri().equals(BASE + "term")),
          "a name of a non-concept is dropped: " + s.allLabels());
    }
  }
}
