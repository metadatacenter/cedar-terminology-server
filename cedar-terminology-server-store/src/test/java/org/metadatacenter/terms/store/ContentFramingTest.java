package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * The original canonical form separates fields with tabs and ends records with a line feed, so a value holding
 * either can make two different models produce one byte stream. The length-prefixed form frames every field, so it
 * cannot. Golden values come from an independent implementation written from the format description
 * ({@code fixtures/content_v2_golden.py} in the corrective-work report directory), not from this code.
 */
class ContentFramingTest {

  private static final String GOLDEN_V2 = "dfb9958d0502fbd50ff4beb5cc65d36866d249ea2f0dec61332744ed3c652245";
  private static final String GOLDEN_V2_STRUCTURE = "b0cca5d8401286ffb6c72c27ebdf6d2b9be2dda6cc5b0237529c43186342f5d7";
  private static final String COLLISION_V1 = "0e9be2fa697d0098ddedcbb5973d07553b012829a5742344521b1a9cd0d17295";
  private static final String COLLISION_V2_ONE = "8d80e5889a5aac40f56567c983e0a723700f188ba67645c0f400f088a2d4bedd";
  private static final String COLLISION_V2_TWO = "ba2d647c047a1b24e918582f10d4b12c575426c5782ceba0b6ec8124ed5ee7d6";

  @Test
  void theLengthPrefixedFormMatchesAnIndependentImplementation() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("http://x/a", "Alpha", false, null);
      s.addConcept("http://x/b", "Be\tta", true, "http://x/a");
      s.addEdge("http://x/b", "http://x/a", "rdfs:subClassOf");
      s.addRelation("http://x/a", "http://x/rel", "http://x/b");
      assertEquals(GOLDEN_V2, s.normalizedContentHashV2(true));
      assertEquals(GOLDEN_V2_STRUCTURE, s.normalizedContentHashV2(false));
    }
  }

  /**
   * One concept whose replacement holds a line feed and tabs, and two concepts, give the same stream in the original
   * form. The length-prefixed form tells them apart, and the hazard count finds the value that causes it.
   */
  @Test
  void twoModelsTheOriginalFormConflatesAreDistinctInTheLengthPrefixedForm() throws Exception {
    try (SnapshotStore one = SnapshotStore.openInMemory(); SnapshotStore two = SnapshotStore.openInMemory()) {
      one.initSchema();
      two.initSchema();
      one.addConcept("http://x/I1", "a", false, "R\nC\thttp://x/I2\t0\tb\tS");
      two.addConcept("http://x/I1", "a", false, "R");
      two.addConcept("http://x/I2", "b", false, "S");
      assertEquals(COLLISION_V1, one.normalizedContentHashV1(true));
      assertEquals(COLLISION_V1, two.normalizedContentHashV1(true), "the original form conflates them");
      assertEquals(COLLISION_V2_ONE, one.normalizedContentHashV2(true));
      assertEquals(COLLISION_V2_TWO, two.normalizedContentHashV2(true));
      assertEquals(1, one.v1FramingHazards());
      assertEquals(0, two.v1FramingHazards());
    }
  }

  /**
   * A snapshot is hashed in the length-prefixed form only when its meta names that form. Without it, the original
   * form applies, so every published identity keeps verifying.
   */
  @Test
  void theFormIsChosenByTheSnapshotAndDefaultsToTheOriginal() throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.addConcept("http://x/a", "Alpha", false, null);
      assertEquals(s.normalizedContentHashV1(true), s.normalizedContentHash(true));
      s.setMeta(SnapshotStore.META_CONTENT_FORMAT, SnapshotStore.CONTENT_FORMAT_V2);
      assertEquals(s.normalizedContentHashV2(true), s.normalizedContentHash(true));
      assertNotEquals(s.normalizedContentHashV1(true), s.normalizedContentHash(true));
    }
  }

  @Test
  void theLengthPrefixedFormSeparatesANullLabelFromAnEmptyOne() throws Exception {
    try (SnapshotStore missing = SnapshotStore.openInMemory(); SnapshotStore empty = SnapshotStore.openInMemory()) {
      missing.initSchema();
      empty.initSchema();
      missing.addConcept("http://x/a", null, false, null);
      empty.addConcept("http://x/a", "", false, null);
      assertNotEquals(missing.normalizedContentHashV2(true), empty.normalizedContentHashV2(true));
    }
  }
}
