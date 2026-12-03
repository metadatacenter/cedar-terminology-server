package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLAnnotationProperty;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the RxNorm-shaped case: an isa hierarchy plus retained compositional relations
 * (has_ingredient) captured as Level-1 typed relations.
 */
public class RelationHierarchyExtractorTest {

  private static final String EX = "http://ex/rx/";
  private static final String PREF_LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel";

  @Test
  public void retainsCompositionalRelationsAlongsideHierarchy() throws Exception {
    IRI isa = IRI.create(EX + "isa");
    IRI hasIngredient = IRI.create(EX + "has_ingredient");
    IRI prefLabel = IRI.create(PREF_LABEL);
    HierarchyConfig cfg = new HierarchyConfig(Set.of(isa), Set.of(), prefLabel, "subsumption", true);

    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    OWLOntology o = m.createOntology(IRI.create(EX + "scheme"));
    OWLAnnotationProperty isaP = df.getOWLAnnotationProperty(isa);
    OWLAnnotationProperty hiP = df.getOWLAnnotationProperty(hasIngredient);
    OWLAnnotationProperty labelP = df.getOWLAnnotationProperty(prefLabel);

    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(isaP, IRI.create(EX + "drug"), IRI.create(EX + "drugClass")));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(hiP, IRI.create(EX + "drug"), IRI.create(EX + "aspirin")));
    for (String c : new String[]{"drug", "drugClass", "aspirin"}) {
      m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(labelP, IRI.create(EX + c), df.getOWLLiteral(c, "en")));
    }

    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      new RelationHierarchyExtractor(cfg).extract(o, s);

      // isa gives the hierarchy edge
      assertEquals(List.of(EX + "drug"), s.children(EX + "drugClass"));

      // has_ingredient is retained as a typed relation. It is the only one, since isa gave the edge.
      List<String[]> rels = s.allRelations();
      assertEquals(1, rels.size());
      assertArrayEquals(new String[]{EX + "drug", EX + "has_ingredient", EX + "aspirin"}, rels.get(0));
    }
  }

  @Test
  public void capturesAllNameLanguagesOnTheSkosPath() throws Exception {
    IRI broader = IRI.create("http://www.w3.org/2004/02/skos/core#broader");
    IRI prefLabel = IRI.create(PREF_LABEL);
    IRI altLabel = IRI.create("http://www.w3.org/2004/02/skos/core#altLabel");
    IRI rdfsLabel = IRI.create("http://www.w3.org/2000/01/rdf-schema#label");
    HierarchyConfig cfg = new HierarchyConfig(Set.of(broader), Set.of(), prefLabel, "subsumption", false);

    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    OWLOntology o = m.createOntology(IRI.create(EX + "skos"));
    OWLAnnotationProperty prefP = df.getOWLAnnotationProperty(prefLabel);
    OWLAnnotationProperty altP = df.getOWLAnnotationProperty(altLabel);
    OWLAnnotationProperty rdfsP = df.getOWLAnnotationProperty(rdfsLabel);
    IRI eau = IRI.create(EX + "eau");
    // French pref label first, then English (English still wins the single pref_label pick).
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(prefP, eau, df.getOWLLiteral("eau", "fr")));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(prefP, eau, df.getOWLLiteral("water", "en")));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(altP, eau, df.getOWLLiteral("aqua", "la")));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(rdfsP, eau, df.getOWLLiteral("Eau", "")));

    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      new RelationHierarchyExtractor(cfg).extract(o, s);
      assertEquals("water", s.prefLabel(EX + "eau").orElseThrow());
      List<SnapshotStore.LabelEntry> labels = s.labels(EX + "eau");
      assertEquals(4, labels.size());
      assertTrue(labels.contains(new SnapshotStore.LabelEntry("skos:prefLabel", "en", "water")));
      assertTrue(labels.contains(new SnapshotStore.LabelEntry("skos:prefLabel", "fr", "eau")));
      assertTrue(labels.contains(new SnapshotStore.LabelEntry("skos:altLabel", "la", "aqua")));
      assertTrue(labels.contains(new SnapshotStore.LabelEntry("rdfs:label", "", "Eau")));
    }
  }

  private static HierarchyConfig skosConfig() {
    return new HierarchyConfig(Set.of(IRI.create("http://www.w3.org/2004/02/skos/core#broader")), Set.of(),
        IRI.create(PREF_LABEL), "subsumption", false);
  }

  @Test
  public void aPlainLabelDisplacesAListInOneLiteralWhicheverIsReadFirst() throws Exception {
    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    OWLOntology o = m.createOntology(IRI.create(EX + "lists"));
    OWLAnnotationProperty prefP = df.getOWLAnnotationProperty(IRI.create(PREF_LABEL));
    // One concept asserts the list first and one asserts it second; English and untagged literals
    // take the two language preferences through the same rule.
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(prefP, IRI.create(EX + "flu"),
        df.getOWLLiteral("Influenza A\nInfluenza B", "en")));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(prefP, IRI.create(EX + "flu"),
        df.getOWLLiteral("Influenza", "en")));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(prefP, IRI.create(EX + "cold"),
        df.getOWLLiteral("Common cold")));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(prefP, IRI.create(EX + "cold"),
        df.getOWLLiteral("Rhinitis\nNasopharyngitis")));

    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      new RelationHierarchyExtractor(skosConfig()).extract(o, s);
      assertEquals("Influenza", s.prefLabel(EX + "flu").orElseThrow());
      assertEquals("Common cold", s.prefLabel(EX + "cold").orElseThrow());
    }
  }

  @Test
  public void aConceptLabelledOnlyInAnotherLanguageIsNamedByThatLabel() throws Exception {
    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    OWLOntology o = m.createOntology(IRI.create(EX + "french"));
    OWLAnnotationProperty prefP = df.getOWLAnnotationProperty(IRI.create(PREF_LABEL));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(prefP, IRI.create(EX + "c42"), df.getOWLLiteral("chat", "fr")));

    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      new RelationHierarchyExtractor(skosConfig()).extract(o, s);
      assertEquals("chat", s.prefLabel(EX + "c42").orElseThrow());
    }
  }

  @Test
  public void extractionCountsConceptsAndEdgesAndKeepsDefinitions() throws Exception {
    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    OWLOntology o = m.createOntology(IRI.create(EX + "counts"));
    OWLAnnotationProperty broaderP =
        df.getOWLAnnotationProperty(IRI.create("http://www.w3.org/2004/02/skos/core#broader"));
    OWLAnnotationProperty definitionP =
        df.getOWLAnnotationProperty(IRI.create("http://www.w3.org/2004/02/skos/core#definition"));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(broaderP, IRI.create(EX + "cat"), IRI.create(EX + "animal")));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(broaderP, IRI.create(EX + "dog"), IRI.create(EX + "animal")));
    m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(definitionP, IRI.create(EX + "cat"),
        df.getOWLLiteral(" A small domesticated feline. ", "en")));

    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      HierarchyExtractor.Result result = new RelationHierarchyExtractor(skosConfig()).extract(o, s);
      assertEquals(3, result.classCount());
      assertEquals(2, result.edgeCount());
      assertEquals(List.of(new SnapshotStore.DefinitionRow(EX + "cat", "skos:definition", "en",
          "A small domesticated feline.")), s.allDefinitions());
    }
  }

  @Test
  public void equallyRankedLabelsChooseTheSmallestNameWhicheverIsReadFirst() throws Exception {
    // Each concept asserts skos:prefLabel literals this extractor ranks equally: two English ones,
    // two lists, or two in other languages with no English beside them. Whichever was read first
    // was kept, and that order is not fixed. The names are compared as served, after trimming and
    // the first-line rule.
    List<String[]> labels = List.of(
        new String[]{"english", "en", " Zeta"}, new String[]{"english", "en-GB", "Alpha"},
        new String[]{"lists", "en", "\nZeta\nAlpha"}, new String[]{"lists", "en", "Mu\nNu"},
        new String[]{"other", "fr", "chat"}, new String[]{"other", "de", "Katze"});
    String expectedHash = null;
    for (boolean reversed : List.of(false, true)) {
      OWLOntologyManager m = OWLManager.createOWLOntologyManager();
      OWLDataFactory df = m.getOWLDataFactory();
      OWLOntology o = m.createOntology(IRI.create(EX + "ties"));
      OWLAnnotationProperty prefP = df.getOWLAnnotationProperty(IRI.create(PREF_LABEL));
      List<String[]> ordered = new ArrayList<>(labels);
      if (reversed) {
        Collections.reverse(ordered);
      }
      for (String[] l : ordered) {
        m.addAxiom(o, df.getOWLAnnotationAssertionAxiom(prefP, IRI.create(EX + l[0]), df.getOWLLiteral(l[2], l[1])));
      }
      try (SnapshotStore s = SnapshotStore.openInMemory()) {
        s.initSchema();
        new RelationHierarchyExtractor(skosConfig()).extract(o, s);
        String order = reversed ? "reversed" : "as listed";
        assertEquals("Alpha", s.prefLabel(EX + "english").orElseThrow(), order);
        assertEquals("Mu", s.prefLabel(EX + "lists").orElseThrow(), order);
        assertEquals("Katze", s.prefLabel(EX + "other").orElseThrow(), order);
        String hash = s.normalizedContentHash(true);
        if (expectedHash == null) {
          expectedHash = hash;
        } else {
          assertEquals(expectedHash, hash, "one release read in either order has one content identity");
        }
      }
    }
  }
}
