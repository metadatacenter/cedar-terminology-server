package org.metadatacenter.terms.refresh;

import static java.util.Objects.requireNonNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class RefreshStateTest {
  @Test void repackagedPublisherReleaseUsesLatestAcceptedBytesForThisVersion(@TempDir Path root) throws Exception {
    Path file = root.resolve("catalog.sqlite");
    try (var c = CatalogStore.openFile(file.toString())) {
      c.initSchema();
      c.upsertOntology(new CatalogStore.OntologyInfo("UO", "Units", null, "OWL"));
      c.addSnapshot(new CatalogStore.SnapshotInfo("v", "UO", null, null, "2026-01-01", "OWL", "subsumption",
          1, 0, "f", "original", "public"), new CatalogStore.SnapshotProvenance("obofoundry", 1, null));
      c.setTag("UO", "latest", "v");
      assertEquals("original", requireNonNull(RefreshState.inventory(file).get("UO")).rawHash());
      for (String hash : new String[]{"accepted", "old", "failed", "other", "different"}) {
        c.recordIngestEvent(new CatalogStore.IngestEvent(hash, "UO", hash.equals("different") ? "v2" : "v",
            "ingest", hash.equals("failed") ? "failed" : "succeeded", hash.equals("other") ? "ols" : "obofoundry",
            1, null, null, null, "2026-01-01", null, hash.equals("old") ? "2026-01-01" : "2026-01-02",
            null, hash, null));
      }
    }
    assertEquals("accepted", requireNonNull(RefreshState.inventory(file).get("UO")).rawHash());
  }

  @Test void staleApprovalLosesEligibilityBeforeStartupPublication() throws Exception {
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var ready = new RefreshState.Result("Ready", "6", null, "candidate", "approval");
    assertEquals(ready, mapper.readValue(mapper.writeValueAsBytes(ready), RefreshState.Result.class));
    var old = mapper.readValue("""
        {"status":"Ready","upstream":"6","candidate":"candidate","approval":"approval"}
        """, RefreshState.Result.class);
    assertEquals("Changed", old.status());
    assertEquals("6", old.upstream());
    assertNull(old.candidate());
    assertNull(old.approval());
  }

  @Test void survivesRestartAndExcludesOtherWriters(@TempDir Path root) throws Exception {
    var source = new RefreshState.Source("NCIT", "bioportal", "a", "b", 5, "OWL");
    var entry = new RefreshState.Entry(source, 11, 20, 1, RefreshState.Result.of("failed", null));
    try (var state = new RefreshState(root)) {
      assertTrue(state.read().isEmpty());
      assertThrows(OverlappingFileLockException.class, () -> new RefreshState(root));
      state.save(entry);
    }
    try (var reopened = new RefreshState(root)) {
      assertEquals(entry, reopened.read().get("NCIT"));
    }
  }
}
