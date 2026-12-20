package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A FHIR CodeSystem's codes are captured as its concepts' notations, and its {@code caseSensitive} flag enters the
 * code mapping, so a case-insensitive match is never made in a system that declares case sensitive codes.
 */
class FhirCodeCaptureTest {

  private static final String SYSTEM = """
      {"resourceType":"CodeSystem","url":"http://example.org/CodeSystem/sample","version":"1","content":"complete",
       %s"concept":[{"code":"Alpha","display":"Alpha"},{"code":"beta","display":"Beta"}]}""";

  @Test
  void theDeclaredCaseSensitivityIsRecordedWithTheCapture() throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      FhirCodeSystemExtractor.extract(SYSTEM.formatted("\"caseSensitive\":true,").getBytes(StandardCharsets.UTF_8),
          store, false).orElseThrow();
      assertTrue(store.notationsCaptured());
      assertEquals(Boolean.TRUE, store.codeCaseSensitive());
      assertEquals("fhir:" + FhirCodeSystemExtractor.NOTATION_CAPTURE_REVISION,
          store.getMeta(SnapshotStore.META_NOTATION_CAPTURE).orElseThrow());
      assertEquals(SnapshotStore.digestNotationMap(true, true, store.allNotations()), store.notationMapDigest());
      assertEquals(1, store.conceptsWithNotationExactly("Alpha").size());
      assertEquals(1, store.conceptsWithNotationIgnoringCase("alpha").size());
    }
  }

  @Test
  void anUndeclaredCaseSensitivityStaysUnknown() throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      FhirCodeSystemExtractor.extract(SYSTEM.formatted("").getBytes(StandardCharsets.UTF_8), store, false)
          .orElseThrow();
      assertTrue(store.notationsCaptured());
      assertNull(store.codeCaseSensitive());
      assertEquals(SnapshotStore.digestNotationMap(true, null, store.allNotations()), store.notationMapDigest());
    }
  }
}
