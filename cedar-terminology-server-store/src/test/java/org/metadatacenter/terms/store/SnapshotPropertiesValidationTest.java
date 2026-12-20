package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers how {@link SnapshotProperties} refuses what it cannot answer: a second extraction, reads of
 * a snapshot that was never extracted, malformed queries, unknown kinds and out-of-range pages. Also
 * covers which literal predicates count as names and how a search narrows by kind.
 */
class SnapshotPropertiesValidationTest {

  private static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
  private static final String SKOS = "http://www.w3.org/2004/02/skos/core#";
  private static final String OBO = "http://www.geneontology.org/formats/oboInOwl#";

  private static SnapshotProperties.Property property(String iri, String kind, String label,
                                                      List<SnapshotProperties.Literal> literals) {
    return new SnapshotProperties.Property(iri, kind, label, false, literals, List.of());
  }

  @Test
  void aSecondExtractionIsRefusedAndTheFirstIsKept() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.properties().write(List.of(property("urn:p", "object", "part of", List.of())));
      IllegalStateException refused = assertThrows(IllegalStateException.class,
          () -> s.properties().write(List.of(property("urn:q", "object", "other", List.of()))));
      assertEquals("Properties are already extracted; create a new snapshot to replace them",
          refused.getMessage());
      assertEquals(1, s.properties().count());
      assertEquals("urn:p", s.properties().all().get(0).iri());
    }
  }

  @Test
  void aSnapshotWithoutExtractionHasNothingToCountListOrSearch() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      SnapshotProperties properties = s.properties();
      assertFalse(properties.available());
      assertEquals(0, properties.count());
      assertTrue(properties.all().isEmpty());
      IllegalStateException refused = assertThrows(IllegalStateException.class,
          () -> properties.search("part", List.of(), 0, 10));
      assertEquals("Properties were not extracted for this ontology version", refused.getMessage());
    }
  }

  @Test
  void anUnknownPropertyIsEmptyAndKindIsPartOfIdentity() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.properties().write(List.of(
          property("urn:p", "object", "part of", List.of()),
          property("urn:p", "annotation", "part of (annotation)", List.of())));
      assertEquals(Optional.empty(), s.properties().property("urn:missing", "object"));
      assertEquals(Optional.empty(), s.properties().property("urn:p", "datatype"));
      assertEquals("part of (annotation)",
          s.properties().property("urn:p", "annotation").orElseThrow().label());
    }
  }

  @Test
  void namesAreLabelsAndSynonymsButNotOtherLiterals() {
    assertTrue(SnapshotProperties.isName(RDFS_LABEL));
    assertTrue(SnapshotProperties.isName(SKOS + "prefLabel"));
    assertTrue(SnapshotProperties.isName(SKOS + "altLabel"));
    assertTrue(SnapshotProperties.isName(SKOS + "hiddenLabel"));
    assertTrue(SnapshotProperties.isName(OBO + "hasExactSynonym"));
    assertTrue(SnapshotProperties.isName(OBO + "hasRelatedSynonym"));
    assertFalse(SnapshotProperties.isName(OBO + "hasBroadSynonym"));
    assertFalse(SnapshotProperties.isName(SKOS + "definition"));

    SnapshotProperties.Property p = property("urn:p", "object", "part of", List.of(
        new SnapshotProperties.Literal(RDFS_LABEL, "en", "part of"),
        new SnapshotProperties.Literal(SKOS + "hiddenLabel", "", "partof"),
        new SnapshotProperties.Literal(OBO + "hasRelatedSynonym", "en", "component of"),
        new SnapshotProperties.Literal(SKOS + "definition", "en", "a core relation")));
    assertEquals("part of partof component of", SnapshotProperties.names(p));
  }

  @Test
  void aSynonymFindsThePropertyAndKindsNarrowTheSearch() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.properties().write(List.of(
          property("urn:obj", "object", "has part",
              List.of(new SnapshotProperties.Literal(OBO + "hasExactSynonym", "en", "contains"))),
          property("urn:ann", "annotation", "has part note", List.of()),
          property("urn:dt", "datatype", "has part count", List.of())));
      SnapshotProperties properties = s.properties();

      assertEquals("urn:obj", properties.search("contains", List.of(), 0, 10).items().get(0).iri());
      assertEquals(3, properties.search("has part", List.of(), 0, 10).total());

      SnapshotProperties.Page narrowed = properties.search("has part", List.of("annotation", "datatype"), 0, 10);
      assertEquals(2, narrowed.total());
      assertEquals(List.of("urn:dt", "urn:ann"),
          narrowed.items().stream().map(SnapshotProperties.Summary::iri).toList());
      assertEquals(List.of("datatype"),
          properties.search("has", List.of("datatype"), 0, 10).items().stream()
              .map(SnapshotProperties.Summary::kind).toList());
    }
  }

  @Test
  void queriesMustBeBoundedAndHoldALetterOrNumber() {
    IllegalArgumentException blank =
        assertThrows(IllegalArgumentException.class, () -> SnapshotProperties.queryTokens("   "));
    assertEquals("A property search needs a query of 1–500 characters", blank.getMessage());
    assertThrows(IllegalArgumentException.class, () -> SnapshotProperties.queryTokens(""));
    assertThrows(IllegalArgumentException.class, () -> SnapshotProperties.queryTokens("a".repeat(501)));
    IllegalArgumentException punctuation =
        assertThrows(IllegalArgumentException.class, () -> SnapshotProperties.queryTokens("-- ::"));
    assertEquals("The query needs a letter or number", punctuation.getMessage());

    assertEquals("\"part\"* AND \"of\"*", SnapshotProperties.queryTokens("  part-of "));
    assertEquals("\"x\"*", SnapshotProperties.queryTokens("x"));
    assertEquals(500, SnapshotProperties.queryTokens("y".repeat(500)).length() - 3);
  }

  @Test
  void onlyTheThreeOwlPropertyKindsAreAccepted() {
    SnapshotProperties.validateKinds(List.of("object", "datatype", "annotation"));
    SnapshotProperties.validateKinds(List.of());
    IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class,
        () -> SnapshotProperties.validateKinds(List.of("object", "functional")));
    assertEquals("Unknown property kind: functional", unknown.getMessage());
    List<String> withNull = new java.util.ArrayList<>();
    withNull.add(null);
    assertEquals("Unknown property kind: null", assertThrows(IllegalArgumentException.class,
        () -> SnapshotProperties.validateKinds(withNull)).getMessage());
  }

  @Test
  void pagesOutsideTheBoundsAreRefused() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.properties().write(List.of(property("urn:p", "object", "part of", List.of())));
      SnapshotProperties properties = s.properties();
      int max = SnapshotProperties.MAX_PAGE_SIZE;

      for (int[] page : new int[][] {{-1, 10}, {0, 0}, {0, max + 1}}) {
        assertEquals("Invalid search page", assertThrows(IllegalArgumentException.class,
            () -> properties.search("part", List.of(), page[0], page[1])).getMessage());
        assertEquals("Invalid child page", assertThrows(IllegalArgumentException.class,
            () -> properties.children("urn:p", "object", page[0], page[1])).getMessage());
        assertEquals("Invalid root page", assertThrows(IllegalArgumentException.class,
            () -> properties.roots("object", page[0], page[1])).getMessage());
      }

      assertEquals(1, properties.search("part", List.of(), 0, max).total());
      assertTrue(properties.children("urn:p", "object", 0, max).isEmpty());
      assertEquals("urn:p", properties.roots("object", 0, max).get(0).iri());
      assertTrue(properties.roots("object", 1, max).isEmpty());
    }
  }
}
