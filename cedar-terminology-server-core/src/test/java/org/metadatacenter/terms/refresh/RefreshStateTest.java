package org.metadatacenter.terms.refresh;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class RefreshStateTest {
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
