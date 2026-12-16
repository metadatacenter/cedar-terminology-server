package org.metadatacenter.terms.refresh;

import org.jspecify.annotations.Nullable;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.config.TerminologyPolicy.Ingestion;
import org.metadatacenter.terms.ingest.RefreshCandidate;
import org.metadatacenter.terms.refresh.RefreshState.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Runs CandidateRunner against the stand-in worker on the test classpath, in a real child JVM. */
@Tag("integration")
class CandidateRunnerTest {
  private static final String HASH = "c".repeat(64);
  private static final String APPROVAL = "d".repeat(64);
  @TempDir Path root;
  private Path catalog;
  private Path classpath;
  private HttpServer portal;
  private volatile String submissions = "[]";

  @BeforeEach void setUp() throws Exception {
    catalog = root.resolve("catalog.sqlite");
    Path classes = Path.of(RefreshCandidate.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    classpath = Files.writeString(root.resolve("cp.txt"), classes + "\n");
    portal = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    portal.createContext("/", exchange -> {
      byte[] body = submissions.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      try (var out = exchange.getResponseBody()) { out.write(body); }
    });
    portal.start();
  }

  @AfterEach void tearDown() { portal.stop(0); }

  private CandidateRunner runner(@Nullable Path index) throws IOException {
    var settings = new Ingestion(true, classpath.toString(), 64, 1, Set.of("READY"), 64, 1, 7, Map.of());
    String origin = "http://127.0.0.1:" + portal.getAddress().getPort();
    return new CandidateRunner(catalog, index, settings, origin, "portal-key", "epa-key",
        new ReleaseProbe(origin, "portal-key", root.resolve("snapshots")));
  }

  private static Source source(String acronym, String provider) {
    return new Source(acronym, provider, "v1", "a".repeat(64), 4, "OWL");
  }

  private Path candidates() { return root.resolve("catalog.sqlite.refresh").resolve("candidates"); }

  @Test void isolatesStagingCredentialsAndClearsTheActivationEnvironment() throws Exception {
    var runner = runner(null);
    for (String provider : Set.of("bioportal", "epa", "obofoundry")) {
      var builder = new ProcessBuilder("java", "Worker");
      builder.environment().clear();
      builder.environment().put("UNRELATED", "must not reach worker");
      runner.configureWorker(builder, provider, root);
      var expected = switch (provider) {
        case "bioportal" -> Map.of("CEDAR_BIOPORTAL_API_KEY", "portal-key");
        case "epa" -> Map.of("CEDAR_COMP_TOX_API_KEY", "epa-key");
        default -> Map.<String,String>of();
      };
      assertEquals(expected, builder.environment());
      assertFalse(builder.command().contains("portal-key"));
      assertFalse(builder.command().contains("epa-key"));
      runner.configureWorker(builder, provider, null);
      assertTrue(builder.environment().isEmpty());
    }
  }

  @Test void retainsAReadyCandidateStagedWithThePortalKey() throws Exception {
    var result = runner(null).stage(source("READY", "bioportal"), Result.of("Changed", "5"), null);
    assertEquals(new Result("Ready", "5", null, HASH, APPROVAL), result);
    assertTrue(Files.isDirectory(candidates().resolve(APPROVAL)));
  }

  @Test void keepsTheReasonOfACandidateNeedingReviewAndGrantsNoApproval() throws Exception {
    var result = runner(null).stage(source("REVIEW", "obofoundry"), Result.of("Changed", "up"), null);
    assertEquals(new Result("Review", "up", "Labels changed", HASH, null), result);
  }

  @Test void reusesTheStagedCandidateWhileTheUpstreamReleaseIsUnchanged() throws Exception {
    var staged = new Result("Ready", "5", null, HASH, null);
    var previous = new Entry(source("FAIL", "bioportal"), 1, 2, 0, staged);
    var runner = runner(null);
    assertSame(staged, runner.stage(source("FAIL", "bioportal"), Result.of("Changed", "5"), previous));
    var moved = Result.of("Changed", "6");
    assertThrows(IOException.class, () -> runner.stage(source("FAIL", "bioportal"), moved, previous));
    var unstaged = new Entry(source("FAIL", "bioportal"), 1, 2, 0, Result.of("Changed", "5"));
    assertThrows(IOException.class, () -> runner.stage(source("FAIL", "bioportal"), moved, unstaged));
  }

  @Test void anEpaReleaseWhoseContentMatchesTheServedVersionIsCurrent() throws Exception {
    var source = new Source("SAME", "epa", HASH, "a".repeat(64), 0, "JSON");
    var staged = new Entry(source, 1, 2, 0, new Result("Ready", null, null, HASH, null));
    assertEquals(Result.of("Current", null), runner(null).stage(source, Result.of("Unsupported", null), staged));
  }

  @Test void refusesAnswersAWorkerShouldNeverGive() throws Exception {
    var runner = runner(null);
    var check = Result.of("Changed", "5");
    assertEquals("Unexpected stage status",
        assertThrows(IOException.class, () -> runner.stage(source("ODD", "bioportal"), check, null)).getMessage());
    assertEquals("Invalid worker response",
        assertThrows(IOException.class, () -> runner.stage(source("SHORT", "bioportal"), check, null)).getMessage());
    assertEquals("Candidate worker failed",
        assertThrows(IOException.class, () -> runner.stage(source("FAIL", "bioportal"), check, null)).getMessage());
    try (var left = Files.list(candidates())) {
      assertEquals(0, left.filter(p -> !p.getFileName().toString().startsWith(".")).count());
    }
  }

  @Test void refusesToStartWithoutAWorkerClasspathOrAfterAnInterrupt() throws Exception {
    var runner = runner(null);
    var check = Result.of("Changed", "5");
    Thread.currentThread().interrupt();
    try {
      assertThrows(InterruptedException.class, () -> runner.stage(source("READY", "bioportal"), check, null));
    } finally {
      Thread.interrupted();
    }
    Files.writeString(classpath, " \n");
    assertEquals("Missing worker classpath",
        assertThrows(IOException.class, () -> runner.stage(source("READY", "bioportal"), check, null)).getMessage());
  }

  @Test void activatesOnlyTheApprovedReadyCandidateOfAnUnchangedRelease() throws Exception {
    Path index = root.resolve("index");
    // Activation follows staging, which leaves the candidates directory in place.
    Files.createDirectories(candidates());
    var ready = new Result("Ready", "5", null, HASH, "approval-1");
    var bioportal = source("READY", "bioportal");
    assertThrows(IOException.class, () -> runner(null).activate(bioportal, ready, "approval-1"));
    var runner = runner(index);
    assertThrows(IOException.class, () -> runner.activate(bioportal, ready, "approval-2"));
    assertThrows(IOException.class, () -> runner.activate(bioportal,
        new Result("Review", "5", null, HASH, "approval-1"), "approval-1"));

    submissions = "[{\"submissionId\":6,\"submissionStatus\":[\"RDF\",\"INDEXED\"]}]";
    assertEquals("Release changed since review",
        assertThrows(IOException.class, () -> runner.activate(bioportal, ready, "approval-1")).getMessage());
    submissions = "[{\"submissionId\":5,\"submissionStatus\":[\"RDF\",\"INDEXED\"]}]";
    runner.activate(bioportal, ready, "approval-1");
    assertEquals(index.toAbsolutePath() + "\tapproval-1", Files.readString(root.resolve("activated")));

    Files.delete(root.resolve("activated"));
    runner.activate(new Source("SAME", "epa", "v1", "a".repeat(64), 0, "JSON"),
        new Result("Ready", null, null, HASH, "approval-3"), "approval-3");
    assertTrue(Files.exists(root.resolve("activated")));
  }
}
