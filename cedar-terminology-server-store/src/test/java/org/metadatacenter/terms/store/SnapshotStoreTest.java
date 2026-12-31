package org.metadatacenter.terms.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the snapshot store against a small synthetic DAG:
 *
 * <pre>
 *            thing
 *           /     \
 *      animal      pet
 *        |          |
 *      mammal       |
 *       /   \       |
 *      cat   dog ---+   (dog has two parents: mammal and pet)
 * </pre>
 */
public class SnapshotStoreTest {

  private SnapshotStore store;

  @BeforeEach
  public void setUp() throws Exception {
    store = SnapshotStore.openInMemory();
    store.initSchema();

    for (String[] c : new String[][]{
        {"thing", "Thing"}, {"animal", "Animal"}, {"mammal", "Mammal"},
        {"cat", "Cat"}, {"dog", "Dog"}, {"pet", "Pet"}}) {
      store.addConcept(c[0], c[1]);
    }

    store.addEdge("animal", "thing", "rdfs:subClassOf");
    store.addEdge("mammal", "animal", "rdfs:subClassOf");
    store.addEdge("cat", "mammal", "rdfs:subClassOf");
    store.addEdge("dog", "mammal", "rdfs:subClassOf");
    store.addEdge("pet", "thing", "rdfs:subClassOf");
    store.addEdge("dog", "pet", "rdfs:subClassOf");

    store.materialize();
  }

  @AfterEach
  public void tearDown() throws Exception {
    store.close();
  }

  @Test
  public void notationCandidatesCountDistinctTermsAndNeverReturnAPartialSet() throws Exception {
    store.addNotations(List.of(
        new SnapshotStore.NotationRow("cat", "skos:notation", "FÉL_%"),
        new SnapshotStore.NotationRow("cat", "oboInOwl:id", "FÉL_2"),
        new SnapshotStore.NotationRow("dog", "skos:notation", "CAN_2")));
    assertEquals(Set.of("cat"), store.notationCandidates("fél_", 1).orElseThrow());
    assertEquals(Set.of("cat"), store.notationCandidates("_%", 1).orElseThrow());
    assertEquals(Set.of(), store.notationCandidates("missing", 0).orElseThrow());
    assertTrue(store.notationCandidates("_2", 1).isEmpty());
    assertEquals(Set.of("cat", "dog"), store.notationCandidates("_2", 2).orElseThrow());
  }

  @Test
  public void placeholdersAndRepeatedLabelsCannotEarnDefinitionCredit() throws Exception {
    for (String text : List.of("Cat", " cat ", "-", "_", " ", "An animal")) {
      store.addDefinitions(List.of(new SnapshotStore.DefinitionRow("cat", "PMA:definition", "en", text)));
    }
    assertEquals(1, store.definitionCount());
    assertEquals("An animal", store.definitions("cat").get(0).value());
  }

  @Test
  public void exactIdentifiersAndSynonymsLeadPartialLabelsWithinTheRequestedBranch() throws Exception {
    String heart = "http://purl.obolibrary.org/obo/UBERON_0000948";
    store.addConcept(heart, "heart");
    store.addConcept("http://ex/epicardium", "epicardium");
    store.addConcept("http://ex/other", "cardium unrelated");
    store.addLabels(List.of(new SnapshotStore.LabelRow(heart, "oboInOwl:hasExactSynonym", "en", "cardium")));
    store.addEdge(heart, "animal", "rdfs:subClassOf");
    store.materialize();
    for (String query : List.of(heart, "UBERON:0000948", "UBERON_0000948", "cardium")) {
      assertEquals(heart, store.searchByLabel(query, false, 1).get(0).iri(), query);
    }
    assertEquals(heart, store.searchByLabelUnderRoot("animal", "cardium", false, 1).get(0).iri());
    assertTrue(store.searchByLabelUnderRoot("dog", "UBERON:0000948", false, 0).isEmpty());
    assertTrue(store.searchByLabel("UBERON:000094", false, 0).isEmpty());
  }

  @Test
  public void childrenByLabel_ordersBeforeItLimits() throws Exception {
    // A parent with more children than a caller will ask for. The IRIs run counter to the labels, so
    // a query that limited by IRI order and left the caller to sort what came back would return the
    // wrong set: ABD's "Disease" has 280 children, and the 50 that came back skipped "African horse
    // sickness" while showing "African swine fever" two rows on, which reads as a term the release
    // does not have.
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("http://ex/parent", "Parent");
      for (int i = 0; i < 30; i++) {
        String iri = String.format("http://ex/c%02d", i);
        s.addConcept(iri, String.format("term %02d", 29 - i));
        s.addEdge(iri, "http://ex/parent", "rdfs:subClassOf");
      }
      s.materialize();

      List<SnapshotStore.LabelledConcept> first = s.childrenByLabel("http://ex/parent", 0, 3);
      assertEquals(List.of("term 00", "term 01", "term 02"),
          first.stream().map(SnapshotStore.LabelledConcept::prefLabel).toList());
      // The count is of every child, not of the ones handed over, so a caller can say what it is
      // holding back rather than presenting a subset as the whole.
      assertEquals(30, s.childCount("http://ex/parent"));
      assertEquals(30, s.childrenByLabel("http://ex/parent", 0, 100).size());

      // Paging continues the same order rather than restarting it.
      assertEquals(List.of("term 03", "term 04"),
          s.childrenByLabel("http://ex/parent", 3, 2).stream()
              .map(SnapshotStore.LabelledConcept::prefLabel).toList());
      assertTrue(s.childrenByLabel("http://ex/parent", 30, 10).isEmpty());
    }
  }

  @Test
  public void childrenByLabel_ordersAsAReaderWouldNotAsBytesDo() throws Exception {
    // The order is read by a person, and SQLite's default collation compares bytes: every capital
    // sorts before every lowercase letter. DOID's "disease" listed "Y-linked monogenic disease"
    // above "abducens nerve palsy", and with 50 of its 194 children shown, a reader scanning for
    // "anemia" concluded the release did not have it.
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("http://ex/parent", "disease");
      for (String label : List.of("Y-linked monogenic disease", "abducens nerve palsy", "Brody myopathy",
          "adrenal cortex disease", "anemia")) {
        String iri = "http://ex/" + label.replace(' ', '_');
        s.addConcept(iri, label);
        s.addEdge(iri, "http://ex/parent", "rdfs:subClassOf");
      }
      s.materialize();

      assertEquals(
          List.of("abducens nerve palsy", "adrenal cortex disease", "anemia", "Brody myopathy",
              "Y-linked monogenic disease"),
          s.childrenByLabel("http://ex/parent", 0, 10).stream()
              .map(SnapshotStore.LabelledConcept::prefLabel).toList(),
          "children are ordered by bytes rather than as a reader would read them");

      // And the cap takes the head of that order, so the first page is the first page alphabetically
      // rather than every capitalised label there happens to be.
      assertEquals(List.of("abducens nerve palsy", "adrenal cortex disease"),
          s.childrenByLabel("http://ex/parent", 0, 2).stream()
              .map(SnapshotStore.LabelledConcept::prefLabel).toList());
    }
  }

  @Test
  public void roots_areConceptsWithNoParent() throws Exception {
    assertEquals(List.of("thing"), store.roots());
  }

  @Test
  public void normalizedContentHash_ignoresIngestOrderAndInternalIds() throws Exception {
    // Same content ingested in a different order (different internal row ids) hashes identically:
    // the canonical form is over IRIs, not row ids.
    String h1, h2;
    try (SnapshotStore a = SnapshotStore.openInMemory()) {
      a.initSchema();
      a.addConcept("http://ex/z", "Zed");
      a.addConcept("http://ex/a", "Ay");
      a.addEdge("http://ex/z", "http://ex/a", "rdfs:subClassOf");
      a.materialize();
      h1 = a.normalizedContentHash(true);
    }
    try (SnapshotStore b = SnapshotStore.openInMemory()) {
      b.initSchema();
      b.addConcept("http://ex/a", "Ay"); // reverse insert order
      b.addConcept("http://ex/z", "Zed");
      b.addEdge("http://ex/z", "http://ex/a", "rdfs:subClassOf");
      b.materialize();
      h2 = b.normalizedContentHash(true);
    }
    assertEquals(h1, h2);
  }

  @Test
  public void normalizedContentHash_labelChangeMovesFullButNotStructure() throws Exception {
    String structBefore, structAfter, fullBefore, fullAfter;
    try (SnapshotStore a = SnapshotStore.openInMemory()) {
      a.initSchema();
      a.addConcept("http://ex/c", "cancer");
      a.materialize();
      structBefore = a.normalizedContentHash(false);
      fullBefore = a.normalizedContentHash(true);
    }
    try (SnapshotStore b = SnapshotStore.openInMemory()) {
      b.initSchema();
      b.addConcept("http://ex/c", "Cancer"); // only the label differs
      b.materialize();
      structAfter = b.normalizedContentHash(false);
      fullAfter = b.normalizedContentHash(true);
    }
    assertEquals(structBefore, structAfter, "structure-only hash ignores a label change");
    assertFalse(fullBefore.equals(fullAfter), "full hash moves when a label changes");
  }

  @Test
  public void normalizedContentHash_structureChangeMovesBoth() throws Exception {
    String s1, s2;
    try (SnapshotStore a = SnapshotStore.openInMemory()) {
      a.initSchema();
      a.addConcept("http://ex/p", "P");
      a.addConcept("http://ex/c", "C");
      a.materialize();
      s1 = a.normalizedContentHash(false);
    }
    try (SnapshotStore b = SnapshotStore.openInMemory()) {
      b.initSchema();
      b.addConcept("http://ex/p", "P");
      b.addConcept("http://ex/c", "C");
      b.addEdge("http://ex/c", "http://ex/p", "rdfs:subClassOf"); // an added edge is real content
      b.materialize();
      s2 = b.normalizedContentHash(false);
    }
    assertFalse(s1.equals(s2), "adding a subsumption edge changes the structure hash");
  }

  @Test
  public void normalizedContentHash_relationChangeMovesBoth() throws Exception {
    String structBefore, structAfter, fullBefore, fullAfter;
    try (SnapshotStore a = SnapshotStore.openInMemory()) {
      a.initSchema();
      a.addConcept("http://ex/drug", "Drug");
      a.addConcept("http://ex/aspirin", "Aspirin");
      a.addConcept("http://ex/tablet", "Tablet");
      a.addRelation("http://ex/drug", "has_ingredient", "http://ex/aspirin");
      a.materialize();
      structBefore = a.normalizedContentHash(false);
      fullBefore = a.normalizedContentHash(true);
    }
    try (SnapshotStore b = SnapshotStore.openInMemory()) {
      b.initSchema();
      b.addConcept("http://ex/drug", "Drug");
      b.addConcept("http://ex/aspirin", "Aspirin");
      b.addConcept("http://ex/tablet", "Tablet");
      b.addRelation("http://ex/drug", "has_ingredient", "http://ex/aspirin");
      b.addRelation("http://ex/drug", "has_dose_form", "http://ex/tablet"); // the only difference
      b.materialize();
      structAfter = b.normalizedContentHash(false);
      fullAfter = b.normalizedContentHash(true);
    }
    assertFalse(structBefore.equals(structAfter), "adding a typed relation changes the structure hash");
    assertFalse(fullBefore.equals(fullAfter), "adding a typed relation changes the full hash");
  }

  /** SHA-256 of the given bytes as lower-case hex, computed here rather than by the store. */
  private static String sha256Hex(byte[] bytes) throws Exception {
    byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
    StringBuilder hex = new StringBuilder();
    for (byte b : digest) {
      hex.append(String.format("%02x", b & 0xFF));
    }
    return hex.toString();
  }

  private static void lengthPrefixed(java.io.ByteArrayOutputStream out, String value) throws Exception {
    byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    out.write(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
    out.write(bytes);
  }

  @Test
  public void normalizedContentHash_isTheSha256OfTheDocumentedCanonicalForm() throws Exception {
    // The content hash is a stored identity, so its exact form is pinned: the documented lines,
    // in IRI order, then the all-names section an extraction opts into. Nothing else may enter it.
    try (SnapshotStore a = SnapshotStore.openInMemory()) {
      a.initSchema();
      a.addConcept("http://ex/b", "Bee", true, "http://ex/a");
      a.addConcept("http://ex/a", "Ant");
      a.addEdge("http://ex/b", "http://ex/a", "rdfs:subClassOf");
      a.addRelation("http://ex/b", "eats", "http://ex/a");
      a.materialize();

      String structure = "C\thttp://ex/a\t0\nC\thttp://ex/b\t1\n"
          + "E\thttp://ex/b\thttp://ex/a\trdfs:subClassOf\n"
          + "R\thttp://ex/b\teats\thttp://ex/a\n";
      String full = "C\thttp://ex/a\t0\tAnt\t\u0000\nC\thttp://ex/b\t1\tBee\thttp://ex/a\n"
          + "E\thttp://ex/b\thttp://ex/a\trdfs:subClassOf\n"
          + "R\thttp://ex/b\teats\thttp://ex/a\n";
      assertEquals(sha256Hex(structure.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
          a.normalizedContentHash(false));
      assertEquals(sha256Hex(full.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
          a.normalizedContentHash(true));

      a.addLabels(List.of(new SnapshotStore.LabelRow("http://ex/a", "skos:altLabel", "en", "Emmet")));
      a.setMeta(SnapshotStore.HASH_ALL_NAMES, "true");
      java.io.ByteArrayOutputStream named = new java.io.ByteArrayOutputStream();
      named.write(full.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      named.write("CEDAR-all-names-v1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      for (String column : new String[] {"http://ex/a", "skos:altLabel", "en", "Emmet"}) {
        lengthPrefixed(named, column);
      }
      assertEquals(sha256Hex(named.toByteArray()), a.normalizedContentHash(true));
      // Names never enter the structure-only identity.
      assertEquals(sha256Hex(structure.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
          a.normalizedContentHash(false));
    }
  }

  @Test
  public void normalizedContentHash_ignoresAuxiliaryLabelsDefinitionsAndNotations() throws Exception {
    try (SnapshotStore a = SnapshotStore.openInMemory()) {
      a.initSchema();
      a.addConcept("http://ex/a", "Ant");
      a.materialize();
      String structBefore = a.normalizedContentHash(false);
      String fullBefore = a.normalizedContentHash(true);

      a.addLabels(List.of(
          new SnapshotStore.LabelRow("http://ex/a", "skos:prefLabel", "fr", "Fourmi"),
          new SnapshotStore.LabelRow("http://ex/a", "skos:altLabel", "en", "Emmet")));
      a.addDefinitions(List.of(
          new SnapshotStore.DefinitionRow("http://ex/a", "IAO:0000115", "en", "A social insect.")));
      a.addNotations(List.of(
          new SnapshotStore.NotationRow("http://ex/a", "skos:notation", "ANT-001")));

      assertEquals(structBefore, a.normalizedContentHash(false));
      assertEquals(fullBefore, a.normalizedContentHash(true));
    }
  }

  @Test
  public void normalizedContentHash_withAllNamesTellsNamesApartByWhereEachEnds() throws Exception {
    String first;
    String second;
    try (SnapshotStore a = SnapshotStore.openInMemory()) {
      a.initSchema();
      a.addConcept("http://ex/a", "Ant");
      a.setMeta(SnapshotStore.HASH_ALL_NAMES, "true");
      a.addLabels(List.of(new SnapshotStore.LabelRow("http://ex/a", "skos:altLabel", "en", "ab"),
          new SnapshotStore.LabelRow("http://ex/a", "skos:altLabel", "en", "c")));
      first = a.normalizedContentHash(true);
    }
    try (SnapshotStore b = SnapshotStore.openInMemory()) {
      b.initSchema();
      b.addConcept("http://ex/a", "Ant");
      b.setMeta(SnapshotStore.HASH_ALL_NAMES, "true");
      b.addLabels(List.of(new SnapshotStore.LabelRow("http://ex/a", "skos:altLabel", "en", "a"),
          new SnapshotStore.LabelRow("http://ex/a", "skos:altLabel", "en", "bc")));
      second = b.normalizedContentHash(true);
    }
    assertFalse(first.equals(second), "the same characters split into different names are different content");
  }

  @Test
  public void servedDefinitionPrefersEnglishThenUntaggedThenAnyOtherLanguage() {
    SnapshotStore.DefinitionEntry french = new SnapshotStore.DefinitionEntry("IAO:0000115", "fr", "A un chat");
    SnapshotStore.DefinitionEntry untagged = new SnapshotStore.DefinitionEntry("IAO:0000115", "", "B untagged");
    SnapshotStore.DefinitionEntry unset = new SnapshotStore.DefinitionEntry("IAO:0000115", null, "B unset");
    SnapshotStore.DefinitionEntry english = new SnapshotStore.DefinitionEntry("IAO:0000115", "en-US", "C english");
    assertEquals("C english", SnapshotStore.servedDefinition(List.of(french, untagged, english)));
    assertEquals("B untagged", SnapshotStore.servedDefinition(List.of(french, untagged)));
    assertEquals("B unset", SnapshotStore.servedDefinition(List.of(unset, french)));
    assertEquals("A un chat", SnapshotStore.servedDefinition(List.of(french)));
    assertEquals(null, SnapshotStore.servedDefinition(List.of()));
  }

  @Test
  public void servedDefinitionPrefersADefinitionPropertyOverTheAlphabet() {
    // Within one language the property decides before the text does.
    SnapshotStore.DefinitionEntry iao = new SnapshotStore.DefinitionEntry("IAO:0000115", "en", "Z primary");
    SnapshotStore.DefinitionEntry skos = new SnapshotStore.DefinitionEntry("skos:definition", "en", "A secondary");
    assertEquals("Z primary", SnapshotStore.servedDefinition(List.of(skos, iao)));
  }

  @Test
  public void normalizedContentHash_ignoresRelationIngestOrder() throws Exception {
    // The same relations added in the opposite order hash identically. The relation table keeps its
    // rows in internal-id order, whatever order they were added in, so the concepts are added in
    // the opposite order too. Their ids then differ, and only the hash's own sort by IRI can make
    // the two hashes agree.
    String h1, h2;
    try (SnapshotStore a = SnapshotStore.openInMemory()) {
      a.initSchema();
      a.addConcept("http://ex/aspirin", "Aspirin");
      a.addConcept("http://ex/caffeine", "Caffeine");
      a.addConcept("http://ex/drug1", "Drug 1");
      a.addConcept("http://ex/drug2", "Drug 2");
      a.addRelation("http://ex/drug1", "has_ingredient", "http://ex/aspirin");
      a.addRelation("http://ex/drug2", "has_ingredient", "http://ex/aspirin");
      a.addRelation("http://ex/drug2", "has_ingredient", "http://ex/caffeine");
      a.materialize();
      h1 = a.normalizedContentHash(true);
    }
    try (SnapshotStore b = SnapshotStore.openInMemory()) {
      b.initSchema();
      b.addConcept("http://ex/drug2", "Drug 2"); // reverse insert order
      b.addConcept("http://ex/drug1", "Drug 1");
      b.addConcept("http://ex/caffeine", "Caffeine");
      b.addConcept("http://ex/aspirin", "Aspirin");
      b.addRelation("http://ex/drug2", "has_ingredient", "http://ex/caffeine");
      b.addRelation("http://ex/drug2", "has_ingredient", "http://ex/aspirin");
      b.addRelation("http://ex/drug1", "has_ingredient", "http://ex/aspirin");
      b.materialize();
      h2 = b.normalizedContentHash(true);
    }
    assertEquals(h1, h2);
  }

  @Test
  public void dominantOwnIdspace_picksOwnSpaceOverBulkImport() throws Exception {
    // OBI-like: mostly imported CHEBI_ concepts, a minority of its own OBI_ terms. Acronym-keying
    // must resolve the own space, not the more frequent import — this is the canonical-iri source.
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      for (int i = 0; i < 20; i++) {
        s.addConcept("http://purl.obolibrary.org/obo/CHEBI_" + i, "chebi " + i); // bulk import (majority)
      }
      s.addConcept("http://purl.obolibrary.org/obo/OBI_1", "assay");
      s.addConcept("http://purl.obolibrary.org/obo/OBI_2", "material");
      s.materialize();

      assertEquals("http://purl.obolibrary.org/obo/OBI_", s.dominantOwnIdspace("OBI").orElseThrow());
    }
  }

  @Test
  public void dominantOwnIdspace_nonOboNamespace() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("http://purl.bioontology.org/ontology/MESH/D000001", "Calcimycin");
      s.addConcept("http://purl.bioontology.org/ontology/MESH/D000002", "Temefos");
      s.materialize();

      assertEquals("http://purl.bioontology.org/ontology/MESH/", s.dominantOwnIdspace("MESH").orElseThrow());
    }
  }

  @Test
  public void aCodeWrittenAfterItsVocabularyFindsItsTermInOneRelease() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("http://purl.bioontology.org/ontology/MESH/D000001", "Calcimycin");
      s.addConcept("http://purl.bioontology.org/ontology/MESH/D000002", "Temefos");
      s.materialize();

      for (String code : List.of("MESH:D000002", "mesh:d000002", "D000002")) {
        assertEquals(List.of("Temefos"),
            s.searchByLabel(code, false, 10).stream().map(SnapshotStore.Concept::prefLabel).toList(), code);
      }
      assertTrue(s.searchByLabel("NCIT:D000002", false, 10).isEmpty(), "another vocabulary's code");
    }
  }

  @Test
  public void dominantOwnIdspace_emptySnapshotIsEmpty() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.materialize();
      assertTrue(s.dominantOwnIdspace("ANY").isEmpty());
    }
  }

  @Test
  public void pruneDeadEndImportRoots_dropsUnlabeledForeignLeavesButKeepsEntryPoints() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      // The ontology's own labeled root (namespace carries the acronym token).
      s.addConcept("http://ex.org/ONT#Root", "Root");
      // An unresolved-import dangling reference: unlabeled, foreign ID-space, no children.
      s.addConcept("http://purl.obolibrary.org/obo/CHEBI_1", null);
      // An unlabeled foreign class that IS a real entry point — a labeled own class hangs under it.
      s.addConcept("http://purl.obolibrary.org/obo/BFO_1", null);
      s.addConcept("http://ex.org/ONT#Sub", "Sub");
      s.addEdge("http://ex.org/ONT#Sub", "http://purl.obolibrary.org/obo/BFO_1", "rdfs:subClassOf");
      s.materialize();

      // All three parentless classes are roots before pruning.
      assertTrue(s.roots().contains("http://purl.obolibrary.org/obo/CHEBI_1"));
      assertEquals(3, s.roots().size());

      int pruned = s.pruneDeadEndImportRoots("ONT");

      assertEquals(1, pruned, "only the dead-end CHEBI reference is pruned");
      List<String> roots = s.roots();
      assertFalse(roots.contains("http://purl.obolibrary.org/obo/CHEBI_1"), "dead-end import ref dropped");
      assertTrue(roots.contains("http://ex.org/ONT#Root"), "labeled own root kept");
      assertTrue(roots.contains("http://purl.obolibrary.org/obo/BFO_1"), "entry point that leads to labeled content kept");
      // The concept itself survives — only the root entry was removed.
      assertTrue(s.contains("http://purl.obolibrary.org/obo/CHEBI_1"));
    }
  }

  /**
   * Two releases with one content identity get one root set. A foreign root with no label, filled from its IRI
   * fragment, and one asserting a label equal to that fragment store the same preferred label, so the rule treats
   * them alike, whether or not the fallback has run before the prune.
   */
  @Test
  public void pruneDeadEndImportRoots_followsContentIdentityAlone() throws Exception {
    List<List<String>> rootSets = new java.util.ArrayList<>();
    List<String> identities = new java.util.ArrayList<>();
    for (String foreignLabel : java.util.Arrays.asList(null, "CHEBI_1")) {
      for (boolean fallbackFirst : List.of(false, true)) {
        try (SnapshotStore s = SnapshotStore.openInMemory()) {
          s.initSchema();
          s.addConcept("http://ex.org/ONT#Root", "Root");
          s.addConcept("http://purl.obolibrary.org/obo/CHEBI_1", foreignLabel);
          s.materialize();
          if (fallbackFirst) {
            s.fillMissingLabelsFromIri();
            s.pruneDeadEndImportRoots("ONT");
          } else {
            s.pruneDeadEndImportRoots("ONT");
            s.fillMissingLabelsFromIri();
          }
          rootSets.add(s.roots());
          identities.add(s.normalizedContentHash(true));
          assertEquals(SnapshotStore.ROOT_POLICY, s.getMeta(SnapshotStore.META_ROOT_POLICY).orElseThrow());
        }
      }
    }
    assertEquals(1, new java.util.HashSet<>(identities).size(), "one content identity");
    assertEquals(List.of(List.of("http://ex.org/ONT#Root")), rootSets.stream().distinct().toList(),
        "one root set: " + rootSets);
  }

  @Test
  public void pruneDeadEndImportRoots_neverEmptiesAnOntology() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      // A label-less but structured ontology: every class is unlabeled and foreign, so every root
      // would otherwise be pruned. The guard must keep them so the tree stays browsable.
      s.addConcept("http://purl.obolibrary.org/obo/CHEBI_1", null);
      s.addConcept("http://purl.obolibrary.org/obo/CHEBI_2", null);
      s.addEdge("http://purl.obolibrary.org/obo/CHEBI_2", "http://purl.obolibrary.org/obo/CHEBI_1", "rdfs:subClassOf");
      s.materialize();
      assertEquals(1, s.roots().size()); // CHEBI_1 is the only root

      int pruned = s.pruneDeadEndImportRoots("ONT");

      assertEquals(0, pruned, "guard prevents pruning the ontology to zero roots");
      assertEquals(1, s.roots().size(), "the sole root is preserved");
    }
  }

  @Test
  public void fillMissingLabelsFromIri_usesVerbatimFragmentForUnlabeledConcepts() throws Exception {
    assertEquals("Alcoholic_Hallucinosis",
        SnapshotStore.labelFromIri("http://ontology.apa.org/apaonto/x.owl#Alcoholic_Hallucinosis"));
    assertEquals("3DRadiotherapyPlanning", SnapshotStore.labelFromIri("http://www.ifomis.org/acgt/1.0#3DRadiotherapyPlanning"));
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("http://x.org/o#Alcoholic_Hallucinosis", null);  // unlabeled
      s.addConcept("http://x.org/o#Hypersomnia", "");               // empty label
      s.addConcept("http://x.org/o#Real", "Real Label");            // labeled — must be left alone

      int n = s.fillMissingLabelsFromIri();

      assertEquals(2, n);
      assertEquals("Alcoholic_Hallucinosis", s.prefLabel("http://x.org/o#Alcoholic_Hallucinosis").orElseThrow());
      assertEquals("Hypersomnia", s.prefLabel("http://x.org/o#Hypersomnia").orElseThrow());
      assertEquals("Real Label", s.prefLabel("http://x.org/o#Real").orElseThrow(), "existing label untouched");
    }
  }

  @Test
  public void namespaceConceptsReceiveBioPortalFallbackLabelsWithoutChangingIdentity() throws Exception {
    String[][] cases = {
        {"http://purl.org/m4m-dk-2/variables/", "variables"},
        {"https://neic.no/neic-ahm2023-onto#", "https://neic.no/neic-ahm2023-onto"},
        {"http://purl.org/idem/", "idem"},
        {"http://example.org/a///", "a"},
        {"http://example.org/a#part/with/slashes", "part/with/slashes"},
        {"http://example.org/A+B%20C/", "A+B%20C"}
    };
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      for (String[] c : cases) {
        assertEquals(c[1], SnapshotStore.labelFromIri(c[0]));
        s.addConcept(c[0], null);
      }
      s.addConcept("http://example.org/labeled/", "Keep source label");
      s.addEdge(cases[0][0], cases[1][0], "hierarchy");
      s.materialize();
      String oldHash = s.normalizedContentHash(true);
      assertEquals(cases.length, s.fillMissingLabelsFromIri());
      for (String[] c : cases) assertEquals(c[1], s.prefLabel(c[0]).orElseThrow());
      assertEquals("Keep source label", s.prefLabel("http://example.org/labeled/").orElseThrow());
      assertEquals(0, s.fillMissingLabelsFromIri(), "fallback is idempotent");
      assertNotEquals(oldHash, s.normalizedContentHash(true), "a corrected snapshot needs a new identity");
      assertEquals(List.of(cases[0][0]), s.children(cases[1][0]));
    }
    assertNull(SnapshotStore.labelFromIri(null));
    assertNull(SnapshotStore.labelFromIri(""));
  }

  @Test
  public void pruneDeadEndImportRoots_ownNamespaceIsNotTheDominantImport() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      // An import-heavy ontology (acronym matches no namespace): the dominant ID-space is an import
      // (GO), the ontology's own namespace is a minority. own-namespace detection must fall back to
      // the dominant NON-IMPORT space (the own one), not the raw dominant, so the own root is kept
      // and only the foreign dead-ends are pruned.
      for (int i = 1; i <= 5; i++) {
        s.addConcept("http://purl.obolibrary.org/obo/GO_000000" + i, null); // 5 foreign dead-ends
      }
      s.addConcept("http://example.org/myont#Top", null); // 1 own root (unlabeled, but OWN)
      s.materialize();
      assertEquals(6, s.roots().size());

      int pruned = s.pruneDeadEndImportRoots("MYONT"); // token "MYONT" matches no namespace -> fallback

      assertEquals(5, pruned, "the 5 imported GO dead-ends are pruned");
      assertEquals(java.util.List.of("http://example.org/myont#Top"), s.roots(),
          "the own-namespace root is kept even though it is the minority and unlabeled");
    }
  }

  @Test
  public void children_areDirectSubclassesOnly() throws Exception {
    assertEquals(List.of("animal", "pet"), store.children("thing"));
    assertEquals(List.of("cat", "dog"), store.children("mammal"));
    assertEquals(List.of(), store.children("cat"));
  }

  @Test
  public void parents_includeMultipleInheritance() throws Exception {
    assertEquals(List.of("mammal", "pet"), store.parents("dog"));
    assertEquals(List.of("thing"), store.parents("animal"));
  }

  /*
   * Genus edges another parent implies.
   *
   * DOID defines "adrenal cortex disease" as "disease and has_location some adrenal cortex" and files
   * it under "adrenal gland disease". The extractor records both edges, and every direct read used to
   * draw the class straight under "disease" as well, 189 times over.
   */

  /** disease > organ disease > adrenal disease, with a genus edge from adrenal disease to disease. */
  private static SnapshotStore definedUnderItsGenus() throws SQLException {
    SnapshotStore s = SnapshotStore.openInMemory();
    s.initSchema();
    s.addConcept("disease", "Disease");
    s.addConcept("organ", "Organ disease");
    s.addConcept("adrenal", "Adrenal disease");
    s.addEdge("organ", "disease", "rdfs:subClassOf");
    s.addEdge("adrenal", "organ", "rdfs:subClassOf");
    s.addEdge("adrenal", "disease", SnapshotStore.GENUS_PREDICATE);
    s.materialize();
    return s;
  }

  @Test
  public void aGenusEdgeAnotherParentImpliesIsNotADirectEdge() throws Exception {
    try (SnapshotStore s = definedUnderItsGenus()) {
      assertEquals(List.of("organ"), s.children("disease"));
      assertEquals(1, s.childCount("disease"));
      assertEquals(List.of("organ"),
          s.childrenByLabel("disease", 0, 10).stream().map(SnapshotStore.LabelledConcept::iri).toList());
      assertEquals(List.of("organ"), s.parents("adrenal"));
      assertEquals(List.of("adrenal", "organ"), s.descendants("disease"), "the closure is unchanged");
      assertEquals(3, s.allEdges().size(), "the edge is still recorded, and so still hashed");
    }
  }

  @Test
  public void aPathRunsThroughTheFirstParentByIriAndNeverThroughAnImpliedGenus() throws Exception {
    assertEquals(java.util.Map.of("animal", "thing", "mammal", "animal", "cat", "mammal", "dog", "mammal",
        "pet", "thing"), store.pathParents(), "dog has two parents, and mammal sorts before pet");
    try (SnapshotStore s = definedUnderItsGenus()) {
      assertEquals(java.util.Map.of("organ", "disease", "adrenal", "organ"), s.pathParents());
    }
  }

  @Test
  public void aGenusEdgeIsKeptWhereNothingElseImpliesIt() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("assay", "Assay");
      s.addConcept("mhc", "MHC assay");
      s.addConcept("kit", "Kit");
      s.addConcept("boxed", "Boxed assay");
      // OBI's case: a defined class whose only parent is its genus.
      s.addEdge("mhc", "assay", SnapshotStore.GENUS_PREDICATE);
      // A second parent that is not below the genus says nothing about the genus.
      s.addEdge("boxed", "assay", SnapshotStore.GENUS_PREDICATE);
      s.addEdge("boxed", "kit", "rdfs:subClassOf");
      s.materialize();

      assertEquals(List.of("boxed", "mhc"), s.children("assay"));
      assertEquals(List.of("assay", "kit"), s.parents("boxed"));
    }
  }

  @Test
  public void anAssertedEdgeIsNeverLeftOutForBeingImplied() throws Exception {
    // A subClassOf edge to an ancestor of another parent is redundant too, but it is what the
    // ontology says, so it is drawn.
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("a", "A");
      s.addConcept("b", "B");
      s.addConcept("c", "C");
      s.addEdge("b", "a", "rdfs:subClassOf");
      s.addEdge("c", "b", "rdfs:subClassOf");
      s.addEdge("c", "a", "rdfs:subClassOf");
      s.materialize();
      assertEquals(List.of("b", "c"), s.children("a"));
    }
  }

  @Test
  public void aCycleDoesNotHideAClassFromItsGenus() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("genus", "Genus");
      s.addConcept("c", "C");
      s.addConcept("q", "Q");
      s.addEdge("c", "genus", SnapshotStore.GENUS_PREDICATE);
      // q is c's other parent and also its child, so q sits below the genus only through c.
      s.addEdge("c", "q", "rdfs:subClassOf");
      s.addEdge("q", "c", "rdfs:subClassOf");
      s.materialize();
      assertEquals(List.of("c"), s.children("genus"));
    }
  }

  @Test
  public void aBranchSearchReachesNoDeeperThanItsDepth() throws Exception {
    java.util.function.Function<List<SnapshotStore.Concept>, List<String>> iris =
        rows -> rows.stream().map(SnapshotStore.Concept::iri).sorted().toList();
    assertEquals(List.of("animal", "pet"), iris.apply(store.searchByLabelUnderRoot("thing", "", false, 0, 1)));
    assertEquals(List.of("animal", "dog", "mammal", "pet"),
        iris.apply(store.searchByLabelUnderRoot("thing", "", false, 0, 2)),
        "dog is two levels down through pet, though three through animal");
    assertEquals(List.of("animal", "cat", "dog", "mammal", "pet"),
        iris.apply(store.searchByLabelUnderRoot("thing", "", false, 0, 0)), "0 is every level");
    assertEquals(List.of("pet"), iris.apply(store.searchByLabelUnderRoot("thing", "pe", false, 0, 1)));
  }

  @Test
  public void aBranchDepthIsCountedOverTheEdgesParentsReads() throws Exception {
    try (SnapshotStore s = definedUnderItsGenus()) {
      assertEquals(List.of("organ"),
          s.searchByLabelUnderRoot("disease", "", false, 0, 1).stream().map(SnapshotStore.Concept::iri).toList(),
          "a genus edge another parent implies is no shortcut to the first level");
    }
  }

  @Test
  public void descendants_areTransitive() throws Exception {
    assertEquals(List.of("animal", "cat", "dog", "mammal", "pet"), store.descendants("thing"));
    assertEquals(List.of("cat", "dog"), store.descendants("mammal"));
    assertEquals(List.of(), store.descendants("cat"));
  }

  @Test
  public void ancestors_areTransitiveAcrossBothParents() throws Exception {
    // dog reaches thing via both mammal->animal and pet
    assertEquals(List.of("animal", "mammal", "pet", "thing"), store.ancestors("dog"));
  }

  @Test
  public void subsumes_reflectsClosure() throws Exception {
    assertTrue(store.subsumes("thing", "dog"));
    assertTrue(store.subsumes("animal", "dog"));
    assertTrue(store.subsumes("pet", "dog"));
    assertFalse(store.subsumes("pet", "cat"));
    assertFalse(store.subsumes("dog", "mammal")); // not an ancestor
  }

  @Test
  public void contains_andPrefLabel() throws Exception {
    assertTrue(store.contains("dog"));
    assertFalse(store.contains("unicorn"));
    assertEquals("Dog", store.prefLabel("dog").orElseThrow());
    assertTrue(store.prefLabel("unicorn").isEmpty());
  }

  @Test
  public void materialize_terminatesOnCycle() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("a", "A");
      s.addConcept("b", "B");
      s.addEdge("a", "b", "isa");
      s.addEdge("b", "a", "isa"); // cycle: a <-> b
      s.materialize();            // must terminate rather than loop forever
      assertTrue(s.subsumes("a", "b"));
      assertTrue(s.subsumes("b", "a"));
      // a cyclic node is its own ancestor, which is how callers can detect the cycle
      assertTrue(s.ancestors("a").contains("a"));
    }
  }

  /**
   * Opening a snapshot to serve it never creates the file. A catalogued snapshot whose file is gone
   * must fail to open, so the caller can fall back. An empty database created in its place would
   * open, be served, and fail every lookup for want of its tables.
   */
  @Test
  public void openingForReadRefusesAMissingFileAndCreatesNothing(@TempDir Path dir) {
    Path missing = dir.resolve("gone.sqlite");

    assertThrows(SQLException.class, () -> SnapshotStore.openForRead(missing.toString()));
    assertFalse(Files.exists(missing), "opening for read created the missing file");
  }

  /**
   * The same holds for the connection a reading thread opens later. Here the file goes after the
   * store was opened, and the first lookup opens a connection of its own.
   */
  @Test
  public void aReadingConnectionDoesNotRecreateAFileDeletedWhileServed(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("served.sqlite");
    try (SnapshotStore writer = SnapshotStore.openFile(file.toString())) {
      writer.initSchema();
      writer.addConcept("a", "A");
      writer.materialize();
    }
    try (SnapshotStore served = SnapshotStore.openForRead(file.toString())) {
      Files.delete(file);

      assertThrows(SQLException.class, () -> served.prefLabel("a"));
      assertFalse(Files.exists(file), "a reading connection created the deleted file");
    }
  }

  /**
   * An empty file is refused as a missing one is. SQLite reads a zero-byte file as a database with
   * no tables, so it would open, be served, and fail every lookup. A read-write open of a missing
   * snapshot used to leave exactly such a file at the catalogued path.
   */
  @Test
  public void openingForReadRefusesAnEmptyFile(@TempDir Path dir) throws Exception {
    Path empty = Files.createFile(dir.resolve("empty.sqlite"));

    assertThrows(SQLException.class, () -> SnapshotStore.openForRead(empty.toString()));
    assertEquals(0, Files.size(empty), "refusing the empty file wrote to it");
  }

  @Test
  public void emptySnapshotIsUsable() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.materialize();
      assertTrue(s.roots().isEmpty());
      assertTrue(s.children("anything").isEmpty());
      assertFalse(s.contains("anything"));
    }
  }

  @Test
  public void addRelationIgnoresNonConcepts() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("drug", "Drug");
      s.addConcept("aspirin", "Aspirin");
      s.addRelation("drug", "has_ingredient", "aspirin");
      s.addRelation("drug", "has_ingredient", "ghost"); // object not a concept -> ignored
      // A snapshot diff reads the relations this way. The stored relation keeps its direction, and
      // the one to a non-concept is not among them.
      List<String[]> all = s.allRelations();
      assertEquals(1, all.size());
      assertArrayEquals(new String[]{"drug", "has_ingredient", "aspirin"}, all.get(0));
    }
  }

  @Test
  public void addRelationsBatchIgnoresNonConcepts() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("a", "A");
      s.addConcept("b", "B");
      s.addRelations(List.of(new String[]{"a", "rel", "b"}, new String[]{"a", "rel", "missing"}));
      List<String[]> all = s.allRelations();
      assertEquals(1, all.size());
      assertArrayEquals(new String[]{"a", "rel", "b"}, all.get(0));
    }
  }

  /* Label search — the primitive behind the picker's class search and type-ahead. */

  private static List<String> iris(List<SnapshotStore.Concept> concepts) {
    List<String> out = new ArrayList<>();
    for (SnapshotStore.Concept c : concepts) {
      out.add(c.iri());
    }
    return out;
  }

  @Test
  public void trigramBudgetReachesTheLocalIdentifierAndSkipsUniversalPostings() {
    String base = "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl";
    String common = base.toLowerCase(java.util.Locale.ROOT);
    for (String separator : List.of("#", "/")) {
      String iri = base + separator + "C1000";
      assertEquals("\"c10\" AND \"000\"", SnapshotStore.candidateTrigrams(iri, ""));
      assertEquals("\"c10\" AND \"000\"", SnapshotStore.candidateTrigrams(iri, common));
    }
    assertEquals("", SnapshotStore.candidateTrigrams("THE", common));
    assertEquals("", SnapshotStore.candidateTrigrams("http", common));
    assertEquals("\"the\"", SnapshotStore.candidateTrigrams("the", ""));
    assertEquals("\"cel\" AND \"ell\"", SnapshotStore.candidateTrigrams("the cell", common));
    assertEquals("\"abc\"", SnapshotStore.candidateTrigrams("abc/xy", ""));
  }

  @Test
  public void indexedCandidateSearchMatchesTheOriginalQueriesOnReadOnlyFiles(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("labels.sqlite");
    var queries = List.of("cell", "CELL", "cel", "c", "ce", "", "cell type", "type-cell", "cellular",
        "x_cell", "x%cell", "célula", "σημείο", "lobule", "nucleus", "test:1234",
        "http://example/TEST_1234", "TEST_1234", "http://example.org/long/common/path#C1000",
        "http", "org/long", "abc/xy", "ab*cd", "unmatched", "long name", "x\0cell");
    var expected = new ArrayList<SnapshotStore.LabelMatches>();
    var prefixes = new ArrayList<List<SnapshotStore.Concept>>();
    String hash;
    try (var writer = SnapshotStore.openFile(file.toString())) {
      writer.initSchema();
      writer.addConcept("http://example/TEST_1234", "Blood CELL type");
      writer.addConcept("leaf", "cellular");
      writer.addConcept("other", "Cell type", true, null);
      writer.addConcept("unlabeled", null);
      writer.addConcept("split", "long");
      writer.addConcept("grams", "lob...ule");
      writer.addConcept("http://example.org/long/common/path#C1000", "Identifier");
      writer.addEdge("leaf", "http://example/TEST_1234", "rdfs:subClassOf");
      writer.addLabels(List.of(
          new SnapshotStore.LabelRow("unlabeled", "skos:altLabel", "es", "célula"),
          new SnapshotStore.LabelRow("unlabeled", "skos:altLabel", "el", "σημείο"),
          new SnapshotStore.LabelRow("unlabeled", "skos:altLabel", "en", "lobule"),
          new SnapshotStore.LabelRow("leaf", "skos:altLabel", "en", "x_cell"),
          new SnapshotStore.LabelRow("leaf", "skos:altLabel", "en", "x%cell"),
          new SnapshotStore.LabelRow("leaf", "skos:altLabel", "en", "ab*cd"),
          new SnapshotStore.LabelRow("split", "skos:altLabel", "en", "path#C1000 common long org example http"),
          new SnapshotStore.LabelRow("split", "skos:altLabel", "en", "name"),
          new SnapshotStore.LabelRow("split", "skos:altLabel", "en", "a\0z"),
          new SnapshotStore.LabelRow("split", "skos:altLabel", "en", "nucleus")));
      writer.materialize();
      hash = writer.normalizedContentHash(true);
      assertFalse(writer.hasLabelIndex());
      for (String query : queries) {
        expected.add(writer.searchClassAndBranchLabels(query, 10, 11));
        prefixes.add(writer.searchByLabel(query, true, 0));
      }
      writer.buildLabelIndex();
    }
    try (var reader = SnapshotStore.openForRead(file.toString())) {
      assertTrue(reader.hasLabelIndex());
      assertEquals(hash, reader.normalizedContentHash(true));
      for (int i = 0; i < queries.size(); i++) {
        String query = queries.get(i);
        assertEquals(expected.get(i), reader.searchClassAndBranchLabels(query, 10, 11), query);
        assertEquals(prefixes.get(i), reader.searchByLabel(query, true, 0), query);
        assertEquals(expected.get(i).branches(), reader.searchBranchesByLabel(query, false, 0), query);
      }
      assertTrue(reader.searchByLabel("long name", false, 10).isEmpty(), "two names cannot supply one match");
      assertEquals(List.of("unlabeled"), iris(reader.searchByLabel("lobule", false, 10)));
      assertEquals(List.of("leaf"), iris(reader.searchByLabelUnderRoot("http://example/TEST_1234", "cell", false, 10)));
    }
  }

  @Test
  public void shortWordRanksKeepTheSameBoundariesAsNormalizedLike() throws Exception {
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:")) {
      for (String word : List.of("a", "ce", "the", "12")) {
        for (boolean whole : List.of(true, false)) {
          var bindings = new ArrayList<Object>();
          String predicate = SnapshotStore.rankWords(List.of(word), whole, bindings);
          String sql = "SELECT (" + predicate + ") IS (" + SnapshotStore.wordForm("c.pref_label")
              + " LIKE ?) FROM (SELECT ? pref_label) c";
          try (var ps = db.prepareStatement(sql)) {
            ps.setObject(1, bindings.get(0));
            ps.setString(2, "% " + word + (whole ? " %" : "%"));
            for (String boundary : List.of("", " ", ",", "-", "(", ")", "/", ";", ":", ".", "'", "[", "]",
                "_", "%", "?", "*", "β", "x", "\n", "\t", "\0")) {
              String value = boundary + word.toUpperCase(java.util.Locale.ROOT) + boundary;
              ps.setString(3, value);
              try (var rs = ps.executeQuery()) {
                assertTrue(rs.next() && rs.getBoolean(1), value);
              }
            }
          }
        }
      }
    }
  }

  @Test
  public void shortRankMatchesSqlAcrossBoundariesAndLaterBetterMatches() throws Exception {
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:")) {
      SnapshotStore.registerShortRank(db);
      var separators = List.of("", " ", ",", "-", "(", ")", "/", ";", ":", ".", "'", "[", "]",
          "_", "%", "?", "*", "β", "x", "\n", "\t", "\0");
      for (String word : List.of("a", "ce", "c1", "the")) {
        String normalized = SnapshotStore.wordForm("label");
        String sql = "SELECT cedar_short_rank(label, ?), CASE WHEN " + normalized
            + " LIKE ? THEN 1 WHEN label LIKE ? THEN 2 WHEN " + normalized
            + " LIKE ? THEN 3 WHEN label LIKE ? THEN 4 ELSE 5 END FROM (SELECT ? label)";
        try (var ps = db.prepareStatement(sql)) {
          ps.setString(1, word);
          ps.setString(2, "% " + word + " %");
          ps.setString(3, word + "%");
          ps.setString(4, "% " + word + "%");
          ps.setString(5, "%" + word + "%");
          var labels = new ArrayList<String>();
          labels.add(null);
          for (String left : separators) {
            for (String right : separators) {
              labels.add(left + word.toUpperCase(java.util.Locale.ROOT) + right);
              labels.add("x" + word + " " + word + "x" + left + word + right);
            }
          }
          for (String label : labels) {
            ps.setString(6, label);
            try (var rs = ps.executeQuery()) {
              assertTrue(rs.next());
              assertEquals(rs.getInt(2), rs.getInt(1), word + " in " + label);
            }
          }
        }
      }
    }
  }

  @Test
  public void preferredOnlyProofExpiresOnNameRepairAndIsOptionalOnOldIndexes(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("short.sqlite");
    try (var db = SnapshotStore.openFile(file.toString())) {
      db.initSchema();
      db.addConcept("root", "The cell");
      db.addConcept("leaf", "Axle");
      db.addConcept("bare", null);
      db.addEdge("leaf", "root", "rdfs:subClassOf");
      db.addLabels(List.of(new SnapshotStore.LabelRow("root", "rdfs:label", "en", "The cell")));
      db.materialize();
      var scan = db.searchClassAndBranchLabels("ce", 10, 10);
      db.buildLabelIndex();
      assertEquals(scan, db.searchClassAndBranchLabels("ce", 10, 10));
      db.addLabels(List.of(new SnapshotStore.LabelRow("bare", "skos:altLabel", "fr", "ce")));
      assertFalse(db.hasLabelIndex());
      assertEquals(List.of("bare", "root"), iris(db.searchByLabel("ce", false, 10)));
      db.buildLabelIndex();
      assertEquals(List.of("bare", "root"), iris(db.searchByLabel("ce", false, 10)));
    }
    try (var older = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
         var sql = older.createStatement()) {
      sql.executeUpdate("DROP TABLE label_index_info");
    }
    try (var reader = SnapshotStore.openForRead(file.toString())) {
      assertTrue(reader.hasLabelIndex());
      assertEquals(List.of("bare", "root"), iris(reader.searchByLabel("ce", false, 10)));
      assertEquals(List.of("root"), iris(reader.searchBranchesByLabel("ce", false, 10)));
    }
  }

  @Test
  public void companionServesIndependentReadersWithoutChangingTheSnapshot(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("release #1.sqlite");
    SnapshotStore.LabelMatches expected;
    try (var writer = SnapshotStore.openFile(file.toString())) {
      writer.initSchema();
      writer.addConcept("http://ex/1234", "Blood cell");
      writer.addConcept("http://ex/1235", "Leaf");
      writer.addLabels(List.of(new SnapshotStore.LabelRow("http://ex/1235", "skos:altLabel", "en", "Cell")));
      writer.addEdge("http://ex/1235", "http://ex/1234", "rdfs:subClassOf");
      writer.materialize();
      expected = writer.searchClassAndBranchLabels("cell", 20, 20);
    }
    byte[] original = Files.readAllBytes(file);
    Path index = SnapshotLabelIndex.build(file);
    assertTrue(Files.isRegularFile(index));
    assertArrayEquals(original, Files.readAllBytes(file));
    try (var reader = SnapshotStore.openForRead(file.toString())) {
      // First request may still be scanning while the file hashes are checked.
      assertEquals(expected, reader.searchClassAndBranchLabels("cell", 20, 20));
      assertTrue(reader.hasLabelIndex());
      assertEquals(expected, reader.searchClassAndBranchLabels("cell", 20, 20));
      assertEquals(List.of("http://ex/1234"), iris(reader.searchByLabel("1234", false, 10)));
      var workers = java.util.concurrent.Executors.newFixedThreadPool(4);
      try {
        var results = new ArrayList<java.util.concurrent.Future<SnapshotStore.LabelMatches>>();
        for (int i = 0; i < 24; i++) {
          results.add(workers.submit(() -> {
            assertTrue(reader.hasLabelIndex());
            return reader.searchClassAndBranchLabels("cell", 20, 20);
          }));
        }
        for (var result : results) assertEquals(expected, result.get());
      } finally {
        workers.shutdownNow();
      }
      SnapshotLabelIndex.build(file);
      assertFalse(reader.hasLabelIndex(), "a replacement is adopted only on reopen");
      assertEquals(expected, reader.searchClassAndBranchLabels("cell", 20, 20));
    }
    assertArrayEquals(original, Files.readAllBytes(file));
  }

  @Test
  public void invalidOrMissingCompanionsFallBackToTheOriginalPredicates(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("old.sqlite");
    try (var writer = SnapshotStore.openFile(file.toString())) {
      writer.initSchema();
      writer.addConcept("dog", "Animal");
    }
    Path index = SnapshotLabelIndex.build(file);
    try (var reader = SnapshotStore.openForRead(file.toString())) {
      assertTrue(reader.hasLabelIndex());
      try (var writer = SnapshotStore.openFile(file.toString())) {
        writer.addLabels(List.of(new SnapshotStore.LabelRow("dog", "skos:altLabel", "es", "perro")));
      }
      assertFalse(reader.hasLabelIndex());
      assertEquals(List.of("dog"), iris(reader.searchByLabel("perro", false, 10)));
    }
    // A new store cannot trust a stale index under the same release name either.
    try (var reader = SnapshotStore.openForRead(file.toString())) {
      assertFalse(reader.hasLabelIndex());
      assertEquals(List.of("dog"), iris(reader.searchByLabel("perro", false, 10)));
    }
    SnapshotLabelIndex.build(file);
    try (var reader = SnapshotStore.openForRead(file.toString())) {
      assertTrue(reader.hasLabelIndex());
      assertEquals(List.of("dog"), iris(reader.searchByLabel("perro", false, 10)));
    }
    Files.writeString(index, "broken");
    try (var reader = SnapshotStore.openForRead(file.toString())) {
      assertFalse(reader.hasLabelIndex());
      assertEquals(List.of("dog"), iris(reader.searchByLabel("perro", false, 10)));
    }
    Files.delete(index);
    try (var reader = SnapshotStore.openForRead(file.toString())) {
      assertFalse(reader.hasLabelIndex());
      assertEquals(List.of("dog"), iris(reader.searchByLabel("perro", false, 10)));
      assertFalse(Files.exists(index));
    }
    assertThrows(java.io.IOException.class, () -> SnapshotLabelIndex.build(dir.resolve("absent.sqlite")));
  }

  @Test
  public void labelAndConceptChangesInvalidatePostingsUntilRebuilt() throws Exception {
    store.buildLabelIndex();
    assertTrue(store.hasLabelIndex());
    store.addLabels(List.of(new SnapshotStore.LabelRow("dog", "skos:altLabel", "es", "perro")));
    assertFalse(store.hasLabelIndex());
    assertEquals(List.of("dog"), iris(store.searchByLabel("perro", false, 10)));
    store.buildLabelIndex();
    assertTrue(store.hasLabelIndex());
    assertEquals(List.of("dog"), iris(store.searchByLabel("perro", false, 10)));
    store.addConcept("owl", "Snowy owl");
    assertFalse(store.hasLabelIndex());
    assertEquals(List.of("owl"), iris(store.searchByLabel("snowy", false, 10)));
  }

  @Test
  public void combinedLabelSearchMatchesIndependentWindowsForIdentifiersNamesAndTies() throws Exception {
    store.addConcept("http://ex/EX_123", "Cat");
    store.addEdge("cat", "http://ex/EX_123", "rdfs:subClassOf");
    store.addLabels(List.of(new SnapshotStore.LabelRow("mammal", "oboInOwl:hasExactSynonym", "fr", "chat-noir")));
    store.materialize();
    for (String query : List.of("a", "Cat", "EX:123", "chat-noir", "no match", "dog")) {
      for (int classLimit : List.of(1, 5)) {
        var both = store.searchClassAndBranchLabels(query, classLimit, 2);
        assertEquals(store.searchByLabel(query, false, classLimit), both.classes(), query);
        assertEquals(store.searchBranchesByLabel(query, false, 2), both.branches(), query);
      }
    }
  }

  @Test
  public void searchByLabel_containsMatchIsCaseInsensitiveAndRanked() throws Exception {
    // Labels containing "a": Animal starts with it, so it leads. Cat and Mammal contain it inside a word,
    // and among them the shorter label comes first.
    assertEquals(List.of("animal", "cat", "mammal"), iris(store.searchByLabel("a", false, 0)));
    assertEquals(List.of("animal", "cat", "mammal"), iris(store.searchByLabel("A", false, 0)));
  }

  @Test
  public void searchByLabel_ranksWholeWordsAboveWordPartsAndSynonymsLast() throws Exception {
    // Modelled on MESH "asthma": ranking by length alone put the drug asthmalgine and the plant
    // Tylophora, matched only through its synonym "Tylophora asthmatica", above "Asthma, Occupational".
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("tylophora", "Tylophora");
      s.addConcept("cough", "Cough-Variant Asthma");
      s.addConcept("occupational", "Asthma, Occupational");
      s.addConcept("asthma", "Asthma");
      s.addConcept("status", "Status Asthmaticus");
      s.addConcept("asthmalgine", "asthmalgine");
      s.addConcept("antiasthmatic", "Antiasthmatic");
      s.addLabels(List.of(
          new SnapshotStore.LabelRow("tylophora", "skos:altLabel", "en", "Tylophora asthmatica")));
      s.materialize();

      // Equal to the query; holding it as a whole word, shorter first; starting with it; holding it at
      // the start of a word; holding it anywhere; matched only through another name.
      assertEquals(List.of("asthma", "occupational", "cough", "asthmalgine", "status", "antiasthmatic",
              "tylophora"),
          iris(s.searchByLabel("asthma", false, 0)));
      // The cap takes the head of that order.
      assertEquals(List.of("asthma", "occupational"), iris(s.searchByLabel("asthma", false, 2)));
    }
  }

  @Test
  public void searchByLabel_putsAllLiveTextMatchesBeforeObsoleteTerms() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("root", "Root");
      s.addConcept("a-obsolete", "Diabetes", true, null);
      s.addConcept("z-live", "Diabetes");
      s.addConcept("http://example.org/GO_0000001", "Retired", true, null);
      s.addConcept("text", "GO:0000001");
      s.addConcept("short-obsolete", "Old diabetes", true, null);
      s.addConcept("long-live", "Gestational diabetes mellitus");
      s.addConcept("prefix", "Diabeteslike");
      for (String iri : List.of("a-obsolete", "z-live", "short-obsolete", "long-live", "prefix")) {
        s.addEdge(iri, "root", "rdfs:subClassOf");
      }
      s.materialize();

      assertEquals(List.of("http://example.org/GO_0000001"), iris(s.searchByLabel("GO:0000001", false, 1)));
      var expected = List.of("z-live", "long-live", "prefix", "a-obsolete", "short-obsolete");
      assertEquals(expected, iris(s.searchByLabel("diabetes", false, 0)));
      assertEquals(expected, iris(s.searchByLabelUnderRoot("root", "diabetes", false, 0)));
      assertEquals(List.of("z-live"), iris(s.searchByLabel("diabetes", false, 1)));
      assertEquals(List.of("z-live", "prefix", "a-obsolete"), iris(s.searchByLabel("diabetes", true, 0)));
      assertTrue(s.searchByLabel("diabetes", false, 0).get(3).obsolete());
    }
  }

  @Test
  public void searchByLabel_findsEveryWordOfTheQueryApartInOneName() throws Exception {
    // BioPortal finds "Breast Ductal Carcinoma" for "breast carcinoma"; the words need not be adjacent.
    // They must all be in one name, though: a label with one word and a synonym with the other is no match.
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("bc", "Breast Carcinoma");
      s.addConcept("ductal", "Breast Ductal Carcinoma");
      s.addConcept("grade", "Breast Carcinoma Grade G1");
      s.addConcept("pain", "Breast Pain");
      s.addConcept("split", "Breast Lump");
      s.addConcept("partial", "Breastfeeding Carcinomatosis");
      s.addLabels(List.of(new SnapshotStore.LabelRow("split", "skos:altLabel", "en", "Carcinoma")));
      s.materialize();

      assertEquals(List.of("bc", "ductal", "grade", "partial"),
          iris(s.searchByLabel("breast carcinoma", false, 0)));
      // Type-ahead keeps the query whole.
      assertEquals(List.of("bc", "grade"), iris(s.searchByLabel("breast carcinoma", true, 0)));
    }
  }

  @Test
  public void searchByLabel_prefixOnlyAnchorsAtLabelStart() throws Exception {
    assertEquals(List.of("mammal"), iris(store.searchByLabel("mam", true, 0)));
    // A mid-label substring does not match in prefix mode.
    assertEquals(List.of(), iris(store.searchByLabel("ammal", true, 0)));
    // ...but does in contains mode.
    assertTrue(iris(store.searchByLabel("ammal", false, 0)).contains("mammal"));
  }

  @Test
  public void searchByLabel_respectsLimit() throws Exception {
    assertEquals(1, store.searchByLabel("a", false, 1).size());
  }

  @Test
  public void searchByLabel_escapesLikeMetacharacters() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("p1", "50% off");
      s.addConcept("p2", "50 off");
      s.materialize();
      // "%" is matched literally, not as a wildcard, so "50 off" is not a hit.
      assertEquals(List.of("p1"), iris(s.searchByLabel("50%", false, 0)));
    }
  }

  @Test
  public void searchByLabelUnderRoot_restrictsToTheBranch() throws Exception {
    // Under mammal (descendants cat, dog — the root mammal is excluded); labels containing "a": Cat.
    assertEquals(List.of("cat"), iris(store.searchByLabelUnderRoot("mammal", "a", false, 0)));
    // "pet" is outside the mammal branch.
    assertEquals(List.of(), iris(store.searchByLabelUnderRoot("mammal", "pet", false, 0)));
  }

  @Test
  public void branchExcludesRootEvenWithACycle() throws Exception {
    // A broader/narrower cycle (some SKOS vocabularies have them) makes a node reach itself through
    // the closure; a branch must still never return its own root.
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("a", "A");
      s.addConcept("b", "B");
      s.addEdge("b", "a", "hierarchy");   // b under a
      s.addEdge("a", "b", "hierarchy");   // cycle: a under b
      s.materialize();
      assertEquals(List.of("b"), iris(s.searchByLabelUnderRoot("a", "", false, 0)));
    }
  }

  @Test
  public void browseIncludesUnlabeledDescendants_butSearchDoesNot() throws Exception {
    // Some ontologies carry a correct hierarchy but no labels (e.g. GALEN). An empty-query browse
    // must still enumerate label-less descendants; a real search term must not match them.
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("root", "Root");
      s.addConcept("labeled", "Labeled child");
      s.addConcept("unlabeled", null);           // no label
      s.addEdge("labeled", "root", "rdfs:subClassOf");
      s.addEdge("unlabeled", "root", "rdfs:subClassOf");
      s.materialize();

      List<String> browse = iris(s.searchByLabelUnderRoot("root", "", false, 0));
      assertEquals(2, browse.size());
      assertTrue(browse.contains("labeled") && browse.contains("unlabeled"));
      // A real term matches only the labeled child; the label-less one cannot match.
      assertEquals(List.of("labeled"), iris(s.searchByLabelUnderRoot("root", "Labeled", false, 0)));
    }
  }

  @Test
  public void allConceptsDetailed_returnsEveryConceptOrderedByIri() throws Exception {
    assertEquals(List.of("animal", "cat", "dog", "mammal", "pet", "thing"),
        iris(store.allConceptsDetailed()));
  }

  /* Roots — BioPortal's rule: a non-obsolete class with no named parent. Verified against the roots
   * goldens: the parentless set reproduces BioPortal's /classes/roots (e.g. DOID's 15). owl:Thing is
   * never materialized, so a class asserting subClassOf owl:Thing is simply parentless and is a root;
   * an explicit owl:Thing declaration does not distinguish roots. */

  @Test
  public void roots_areNonObsoleteParentlessClasses() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("top", "Top");                     // parentless -> root
      s.addConcept("obsTop", "ObsTop", true, null);   // parentless but obsolete -> not a root
      s.addConcept("alsoTop", "AlsoTop");             // parentless -> also a root
      s.addConcept("child", "Child");
      s.addEdge("child", "top", "rdfs:subClassOf");
      s.materialize();
      assertEquals(List.of("alsoTop", "top"), s.roots());   // both parentless non-obsolete; obsTop excluded
      assertTrue(s.descendants("top").contains("child"));
    }
  }

  @Test
  public void roots_areParentlessRegardlessOfEdgePredicate() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("a", "A");
      s.addConcept("b", "B");
      s.addEdge("b", "a", "isa"); // a is parentless -> root; b has a parent -> not
      s.materialize();
      assertEquals(List.of("a"), s.roots());
    }
  }

  @Test
  public void labelTable_roundTripsAndKeysOnConcept() throws Exception {
    store.addLabels(List.of(
        new SnapshotStore.LabelRow("dog", "rdfs:label", "en", "Dog"),
        new SnapshotStore.LabelRow("dog", "rdfs:label", "fr", "Chien"),
        new SnapshotStore.LabelRow("dog", "skos:altLabel", "", "canine"),
        new SnapshotStore.LabelRow("dog", "rdfs:label", "en", "Dog"),   // duplicate: dropped by PK
        new SnapshotStore.LabelRow("no-such-iri", "rdfs:label", "en", "X"))); // no concept: ignored

    List<SnapshotStore.LabelEntry> dog = store.labels("dog");
    assertEquals(3, dog.size(), "duplicate dropped, foreign-concept row ignored");
    assertTrue(dog.contains(new SnapshotStore.LabelEntry("rdfs:label", "en", "Dog")));
    assertTrue(dog.contains(new SnapshotStore.LabelEntry("rdfs:label", "fr", "Chien")));
    assertTrue(dog.contains(new SnapshotStore.LabelEntry("skos:altLabel", "", "canine")));
    assertEquals(3, store.labelCount());
    assertEquals(3, store.allLabels().size());
  }

  @Test
  public void labels_doNotParticipateInContentIdentity() throws Exception {
    // The label table is out of identity by construction: adding names must move neither the
    // structure-only nor the label-sensitive content hash.
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("http://ex/c", "cancer");
      s.materialize();
      String structBefore = s.normalizedContentHash(false);
      String fullBefore = s.normalizedContentHash(true);
      s.addLabels(List.of(
          new SnapshotStore.LabelRow("http://ex/c", "rdfs:label", "en", "cancer"),
          new SnapshotStore.LabelRow("http://ex/c", "rdfs:label", "de", "Krebs"),
          new SnapshotStore.LabelRow("http://ex/c", "oboInOwl:hasExactSynonym", "en", "malignant neoplasm")));
      assertEquals(structBefore, s.normalizedContentHash(false), "labels do not affect structure hash");
      assertEquals(fullBefore, s.normalizedContentHash(true), "labels do not affect the label-sensitive hash");
    }
  }

  @Test
  public void synonyms_returnsOnlySynonymScopesDistinctAndOrdered() throws Exception {
    store.addLabels(List.of(
        new SnapshotStore.LabelRow("dog", "rdfs:label", "en", "Dog"),                 // label proper — excluded
        new SnapshotStore.LabelRow("dog", "skos:prefLabel", "en", "Dog"),             // excluded
        new SnapshotStore.LabelRow("dog", "skos:altLabel", "en", "canine"),
        new SnapshotStore.LabelRow("dog", "oboInOwl:hasExactSynonym", "en", "domestic dog"),
        new SnapshotStore.LabelRow("dog", "oboInOwl:hasExactSynonym", "fr", "chien domestique"),
        new SnapshotStore.LabelRow("dog", "skos:altLabel", "en", "canine")));         // duplicate value
    assertEquals(List.of("canine", "chien domestique", "domestic dog"), store.synonyms("dog"));
    assertTrue(store.synonyms("cat").isEmpty());
  }

  @Test
  public void searchByLabel_matchesAnyLanguageAndSynonym() throws Exception {
    store.addLabels(List.of(
        new SnapshotStore.LabelRow("dog", "rdfs:label", "fr", "chien"),               // French label
        new SnapshotStore.LabelRow("dog", "oboInOwl:hasExactSynonym", "en", "canine"))); // synonym
    assertTrue(matches("Dog"), "served pref_label still matches");
    assertTrue(matches("chien"), "a non-English label matches");
    assertTrue(matches("canine"), "a synonym matches");
    assertEquals(1, store.searchByLabel("chien", false, 0).size(), "one concept, not duplicated");
    assertTrue(store.searchByLabel("no-such-term", false, 0).isEmpty());
  }

  private boolean matches(String q) throws Exception {
    return store.searchByLabel(q, false, 0).stream().anyMatch(c -> c.iri().equals("dog"));
  }

  @Test
  public void labelInLang_selectsLanguageWithExactnessAndPropertyPreference() throws Exception {
    store.addLabels(List.of(
        new SnapshotStore.LabelRow("dog", "rdfs:label", "en", "Dog"),
        new SnapshotStore.LabelRow("dog", "rdfs:label", "fr", "Chien"),
        new SnapshotStore.LabelRow("dog", "skos:prefLabel", "fr", "chien (skos)"),
        new SnapshotStore.LabelRow("dog", "rdfs:label", "fr-CA", "Chien quebecois"),
        new SnapshotStore.LabelRow("cat", "rdfs:label", "fr-CA", "Chat")));
    assertEquals("Chien", store.labelInLang("dog", "fr").orElseThrow());        // exact fr, rdfs over skos
    assertEquals("Chien quebecois", store.labelInLang("dog", "fr-CA").orElseThrow());
    assertEquals("Dog", store.labelInLang("dog", "en").orElseThrow());
    assertEquals("Chat", store.labelInLang("cat", "fr").orElseThrow());         // fr matches the fr-CA variant
    assertTrue(store.labelInLang("dog", "de").isEmpty());                        // absent language -> empty (fallback)
    assertTrue(store.labelInLang("dog", null).isEmpty());
  }

  @Test
  void historicalIndexesOnlyCoverSelectedLargeOfferedReleases(@TempDir Path dir) throws Exception {
    String catalog = dir.resolve("catalog.sqlite").toString();
    try (var c = CatalogStore.openFile(catalog)) {
      c.initSchema();
      for (String name : List.of("EX", "OTHER")) {
        c.upsertOntology(new CatalogStore.OntologyInfo(name, name, null, "OWL"));
        for (String version : List.of("v1", "v2", "v3", "v4")) {
          Path file = dir.resolve(name + version + ".sqlite");
          try (var db = SnapshotStore.openFile(file.toString())) {
            db.initSchema();
            db.addConcept("urn:one", name + version);
          }
          // v2 is a re-extraction of v1. v3 is below the cutoff and v4 is current.
          c.addSnapshot(new CatalogStore.SnapshotInfo(version, name, version, "2026-01-01",
              "2026-01-0" + version.charAt(1) + "T00:00:00Z", "OWL", "subsumption",
              version.equals("v3") ? 99_999 : 100_000, 0, file.toString(),
              version.equals("v1") ? "v2" : version, "public"));
        }
        c.setTag(name, CatalogStore.TAG_LATEST, "v4");
      }
    }
    var log = new java.io.ByteArrayOutputStream();
    var out = new java.io.PrintStream(log);
    SnapshotLabelIndex.history(catalog, List.of("EX", "EX"), false, out);
    assertEquals(List.of("planned EX@v2 100000 classes"), log.toString().lines().toList());
    assertThrows(IllegalArgumentException.class,
        () -> SnapshotLabelIndex.history(catalog, List.of("EX", "UNKNOWN"), true, out));
    assertFalse(Files.exists(dir.resolve(".label-index")));
    Path target = SnapshotLabelIndex.fileFor(dir.resolve("EXv2.sqlite"));
    SnapshotLabelIndex.history(catalog, List.of("EX"), true, out);
    assertTrue(Files.isRegularFile(target));
    try (var files = Files.list(target.getParent())) {
      assertEquals(2, files.count());
    }
    log.reset();
    SnapshotLabelIndex.history(catalog, List.of("EX"), true, out);
    assertEquals("indexed EX@v2", log.toString().trim());
    Files.writeString(target, "damaged");
    log.reset();
    SnapshotLabelIndex.history(catalog, List.of("EX"), true, out);
    assertEquals("check existing files EX@v2", log.toString().trim());
    assertEquals("damaged", Files.readString(target));
    try (var c = CatalogStore.openForRead(catalog)) {
      assertEquals("v4", c.resolveLatest("EX").orElseThrow().versionId());
      assertTrue(c.resolveVersion("EX", "v1").isPresent());
    }
  }

  @Test
  void notationsAreAdditiveOutsideContentHashAndSearchable() throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      store.addConcept("http://ex/diabetes", "Type 2 diabetes mellitus");
      store.addConcept("http://ex/other", "E11.9 related finding");
      store.materialize();
      String hashBeforeWithLabels = store.normalizedContentHash(true);
      String hashBeforeStructure = store.normalizedContentHash(false);

      store.addNotations(List.of(
          new SnapshotStore.NotationRow("http://ex/diabetes", "oboInOwl:id", "ICD10:E11.9"),
          new SnapshotStore.NotationRow("http://ex/diabetes", "skos:notation", "  E11.9  "),
          new SnapshotStore.NotationRow("http://ex/diabetes", "skos:notation", "A00"),
          new SnapshotStore.NotationRow("http://ex/diabetes", "skos:notation", "   "),
          new SnapshotStore.NotationRow("http://ex/missing", "skos:notation", "MISSING")));

      assertEquals(hashBeforeWithLabels, store.normalizedContentHash(true),
          "notations must stay outside normalizedContentHash(true)");
      assertEquals(hashBeforeStructure, store.normalizedContentHash(false),
          "notations must stay outside normalizedContentHash(false)");

      assertEquals(3, store.notationCount());
      assertEquals("A00", SnapshotStore.servedNotation(store.notations("http://ex/diabetes")),
          "prefers skos:notation over oboInOwl:id with deterministic lexical tie-break");
      assertEquals(null, SnapshotStore.servedNotation(store.notations("http://ex/other")));
      assertTrue(store.matchesNotation("http://ex/diabetes", "e11.9"));
      assertTrue(store.matchesNotation("http://ex/diabetes", "icd10:e11.9"));
      assertFalse(store.matchesNotation("http://ex/other", "e11.9"));

      var found = store.searchByLabel("e11.9", false, 10);
      assertEquals("http://ex/diabetes", found.get(0).iri(),
          "exact notation match ranks ahead of label match");

      store.removeConcepts(List.of("http://ex/diabetes"));
      assertEquals(0, store.notationCount());
    }
  }

  @Test
  void digestNotationMapUsesUnicodeCodePointOrderNotUtf16Order() {
    String bmpHigh = Character.toString(0xE000);       // UTF-16: 0xE000; UTF-8: EE 80 80; code point 57344
    String astral = Character.toString(0x10000);       // UTF-16: 0xD800 0xDC00; UTF-8: F0 90 80 80; code point 65536
    var rows = List.of(
        new SnapshotStore.NotationRow("urn:t", "skos:notation", astral),
        new SnapshotStore.NotationRow("urn:t", "skos:notation", bmpHigh));
    var md = CanonicalFrames.sha256();
    for (String f : java.util.Arrays.asList(
        SnapshotStore.NOTATION_MAP_FORMAT, "captured", null, "2",
        "urn:t", "skos:notation", bmpHigh,
        "urn:t", "skos:notation", astral)) {
      CanonicalFrames.field(md, f);
    }
    String expectedCodePointDigest = CanonicalFrames.hex(md.digest());
    assertEquals(expectedCodePointDigest, SnapshotStore.digestNotationMap(true, null, rows),
        "notation map digest must order rows by Unicode code-point (UTF-8 byte) order, not UTF-16 code-unit order");
  }
}
