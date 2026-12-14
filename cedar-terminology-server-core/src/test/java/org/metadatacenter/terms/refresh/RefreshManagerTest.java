package org.metadatacenter.terms.refresh;

import static java.util.Objects.requireNonNull;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.util.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.config.TerminologyPolicy;
import org.metadatacenter.terms.refresh.RefreshState.*;
import org.metadatacenter.terms.store.CatalogStore;
import java.io.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class RefreshManagerTest {
  @TempDir Path root;

  private static Result verify(String rows) throws Exception {
    return ReleaseProbe.searchable(new ObjectMapper().readTree(rows), 2);
  }

  @Test void requiresSearchableRelease() throws Exception {
    var rows = """
        [{"submissionId":3,"submissionStatus":["RDF","INDEXED","ERROR_DIFF"]},
         {"submissionId":4,"submissionStatus":["UPLOADED"]}]
        """;
    assertEquals("3", verify(rows).upstream());
    assertEquals("Changed", verify(rows).status());
    assertEquals("Unverified", verify(rows.replace("UPLOADED", "INDEXED")).status());
    assertEquals("Unverified", verify(rows.replace("ERROR_DIFF", "ERROR_RDF")).status());
    assertEquals("Unverified", verify(rows.replace("ERROR_DIFF", "ARCHIVED")).status());
    assertEquals("Unverified", verify("[]").status());
    assertEquals("Current", verify(rows.replace(":3", ":2")).status());
  }

  @Test void explainsWhySubmissionEvidenceCannotEstablishFreshness() throws Exception {
    String row = "[{\"submissionId\":3,\"submissionStatus\":[\"RDF\",\"INDEXED\"]}]";
    var rows = new ObjectMapper().readTree(row);
    assertEquals("Local submission ID unknown", ReleaseProbe.searchable(rows, 0).reason());
    assertEquals("Searchable submission predates the local release", ReleaseProbe.searchable(rows, 4).reason());
    assertEquals("BioPortal RDF parsing failed", verify(row.replace("RDF","ERROR_RDF")).reason());
    assertEquals("No active indexed BioPortal submission", verify(row.replace("INDEXED","ERROR_INDEXED")).reason());
    assertEquals("BioPortal reports a processing error",
        verify(row.replace("INDEXED","INDEXED\",\"ERROR_RDF_LABELS")).reason());
  }

  @Test void comparesCompletePublisherFilesOnly() throws Exception {
    var bytes = "owl".getBytes();
    var first = ReleaseProbe.compareFile(new ByteArrayInputStream(bytes), -1, "old");
    assertEquals("Changed", first.status());
    assertEquals("Current", ReleaseProbe.compareFile(new ByteArrayInputStream(bytes), 3,
        Objects.requireNonNull(first.upstream())).status());
    assertThrows(EOFException.class, () -> ReleaseProbe.compareFile(new ByteArrayInputStream(bytes), 4, "old"));
    var probe = new ReleaseProbe("https://example.org", "", root);
    assertEquals("https://purl.obolibrary.org/obo/to.owl", probe.publisher(new Source("PTO","obofoundry","v","h",0,"OWL")));
    assertEquals("https://www.informatics.jax.org/downloads/reports/mp.owl",
        probe.publisher(new Source("MP","obofoundry","v","h",0,"OWL")));
    assertEquals("Unsupported", probe.check(new Source("OTHER","other","v","h",0,"OWL")).status());
  }

  private Path makeCatalog() throws Exception {
    Path file = root.resolve("catalog.sqlite");
    try (var c = CatalogStore.openFile(file.toString())) {
      c.initSchema();
      for (var a : List.of("A","B","C")) {
        c.upsertOntology(new CatalogStore.OntologyInfo(a, a, null, "OWL"));
        c.addSnapshot(new CatalogStore.SnapshotInfo("v",a,null,null,"2026-01-01","OWL","subsumption",1,0,
            "f","h","public"),new CatalogStore.SnapshotProvenance("bioportal",2,null));
        c.setTag(a,"latest","v");
      }
    }
    return file;
  }

  @Test void aSlowPublisherCannotBlockOrDuplicateOtherChecks() throws Exception {
    Path file = makeCatalog();
    var policy = new TerminologyPolicy(new TerminologyPolicy.Refresh(true, Duration.minutes(5),2,Duration.days(1)),
        new TerminologyPolicy.Ingestion(false,"",512,1,Set.of(),512,1,7,Map.of()), Map.of(), Map.of());
    var release = new CountDownLatch(1);
    var calls = new AtomicInteger();
    try (var state = new RefreshState(root);
         var manager = new RefreshManager(file, Set.of("A","B","C"), policy, Clock.systemUTC(), source -> {
           if (calls.incrementAndGet() == 1) release.await();
           return Result.of("Current","2");
         })) {
      try {
        assertEquals(2, manager.sweep(state).size());
        waitForResults(state, 1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (calls.get() < 3 && System.nanoTime() < deadline) {
          manager.sweep(state);
          Thread.sleep(10);
        }
        waitForResults(state, 2);
        for (int i = 0; i < 3; i++) manager.sweep(state);
        assertEquals(3, calls.get());
      } finally {
        release.countDown();
      }
      waitForResults(state, 3);
    }
  }

  private static void waitForResults(RefreshState state, int count) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (state.read().size() < count && System.nanoTime() < deadline) Thread.sleep(10);
    assertEquals(count, state.read().size());
  }

  @Test void restartRespectsRetryTimeAndDoesNotCheckPausedSources() throws Exception {
    Path file = makeCatalog();
    var policy = new TerminologyPolicy(new TerminologyPolicy.Refresh(true, Duration.minutes(5),2,Duration.days(1)),
        new TerminologyPolicy.Ingestion(false,"",512,1,Set.of(),512,1,7,Map.of()), Map.of(), Map.of("B",new TerminologyPolicy.Rule(false,null)));
    var count = new AtomicInteger();
    for (int hour : List.of(0,0,1,2)) {
      try (var state = new RefreshState(root);
           var manager = new RefreshManager(file, Set.of("A","B"), policy,
               Clock.fixed(Instant.EPOCH.plusSeconds(3600L*hour), ZoneOffset.UTC), source -> {
                 if (count.incrementAndGet()==1) throw new IOException("secret");
                 return Result.of("Current","2");
               })) {
        for (var job : manager.sweep(state)) job.get();
        assertEquals(hour == 0 ? 1 : 2, count.get());
        assertEquals("Paused", requireNonNull(manager.statuses().get("B")).status());
        assertFalse(manager.statuses().containsKey("C"));
        assertEquals(hour == 0 ? "IOException" : null, requireNonNull(manager.statuses().get("A")).reason());
      }
    }
  }
}
