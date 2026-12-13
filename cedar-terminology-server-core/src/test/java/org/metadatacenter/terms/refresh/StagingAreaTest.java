package org.metadatacenter.terms.refresh;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.config.TerminologyPolicy.Ingestion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class StagingAreaTest {
  @TempDir Path root;
  private static final String ID = "a".repeat(64);
  private static final Ingestion POLICY = new Ingestion(true, "cp", 512, 1, Set.of("EX"), 1, 1, 7, Map.of());

  @Test void existingCandidatesShareTheBudgetAndOnlyFinishedWorkSurvives() throws Exception {
    try (var area = new StagingArea(root, POLICY)) {
      Files.write(Files.createDirectory(area.work.resolve(ID)).resolve("data"), new byte[700000]);
      area.retain();
    }
    Path scratch;
    try (var area = new StagingArea(root, POLICY)) {
      scratch = area.work;
      Files.write(Files.createDirectory(scratch.resolve("b".repeat(64))).resolve("data"), new byte[400000]);
      assertThrows(StagingArea.StagingLimitExceeded.class, area::check);
      assertThrows(StagingArea.StagingLimitExceeded.class, area::retain);
    }
    assertFalse(Files.exists(scratch));
    assertEquals(700000, Files.size(root.resolve(ID).resolve("data")));
    assertFalse(Files.exists(root.resolve("b".repeat(64))));
    Files.write(root.resolve("extra"), new byte[400000]);
    assertThrows(StagingArea.StagingLimitExceeded.class, () -> new StagingArea(root, POLICY));
  }

  @Test void refusesToStartWithoutFreeSpaceReserve() {
    var huge = new Ingestion(true, "cp", 512, 1, Set.of("EX"), 1, Integer.MAX_VALUE, 7, Map.of());
    assertThrows(StagingArea.StagingLimitExceeded.class, () -> new StagingArea(root, huge));
  }

  @Test void onlyOldOwnedAbandonedScratchExpiresWithoutFollowingLinks() throws Exception {
    Path evidence = Files.createDirectory(root.resolve(ID));
    Path unmarked = Files.createDirectory(root.resolve(".pending-no-owner"));
    Path active = Files.createDirectory(root.resolve(".pending-active"));
    Files.writeString(active.resolve(".worker-pid"), Long.toString(ProcessHandle.current().pid()));
    Path abandoned = Files.createDirectory(root.resolve(".pending-abandoned"));
    Files.writeString(abandoned.resolve(".worker-pid"), "99999999");
    Files.createSymbolicLink(abandoned.resolve("linked"), evidence);
    StagingArea.expire(root, Instant.EPOCH);
    assertTrue(Files.exists(abandoned));
    StagingArea.expire(root, Instant.now().plusSeconds(2));
    assertFalse(Files.exists(abandoned));
    for (Path path : new Path[]{evidence, unmarked, active}) assertTrue(Files.exists(path));
  }
}
