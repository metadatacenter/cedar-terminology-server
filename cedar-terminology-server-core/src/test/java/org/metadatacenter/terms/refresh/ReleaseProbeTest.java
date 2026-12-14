package org.metadatacenter.terms.refresh;

import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.refresh.RefreshState.*;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
class ReleaseProbeTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  @TempDir Path root;
  private HttpServer portal;
  private volatile int code = 200;
  private volatile String body = "[]";
  private volatile boolean partial;
  private volatile @Nullable String authorization;

  @BeforeEach void setUp() throws Exception {
    portal = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    portal.createContext("/", exchange -> {
      authorization = exchange.getRequestHeaders().getFirst("Authorization");
      if (partial) exchange.getResponseHeaders().add("Content-Range", "bytes 0-1/10");
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(code, bytes.length);
      try (var out = exchange.getResponseBody()) { out.write(bytes); }
    });
    portal.start();
  }

  @AfterEach void tearDown() { portal.stop(0); }

  private ReleaseProbe probe() throws Exception {
    return new ReleaseProbe("http://127.0.0.1:" + portal.getAddress().getPort() + "//", "secret", root);
  }

  private static Source source(String acronym, String provider) {
    return new Source(acronym, provider, "v1", "a".repeat(64), 5, "OWL");
  }

  private static Result searchable(String rows, int local) throws Exception {
    return ReleaseProbe.searchable(JSON.readTree(rows), local);
  }

  @Test void asksThePortalWithItsKeyAndReportsEachRefusal() throws Exception {
    var probe = probe();
    var ontology = source("NCIT", "bioportal");
    body = "[{\"submissionId\":5,\"submissionStatus\":[\"RDF\",\"INDEXED\"]}]";
    assertEquals(Result.of("Current", "5"), probe.check(ontology));
    assertEquals("apikey token=secret", authorization);
    code = 422;
    assertEquals("HTTP 422: BioPortal rejected the submission request for this acronym",
        probe.check(ontology).reason());
    code = 503;
    assertEquals(new Result("Failed", null, "HTTP 503", null, null), probe.check(ontology));
    code = 200;
    partial = true;
    assertEquals("HTTP 200", probe.check(ontology).reason());
  }

  @Test void findsAPublisherOnlyForAReviewedSourceOrAnOboPurl() throws Exception {
    var probe = probe();
    assertEquals("https://purl.obolibrary.org/obo/xyzt.owl", probe.publisher(source("XYZT", "obofoundry")));
    assertNull(probe.publisher(source("../GO", "obofoundry")));
    assertNull(probe.publisher(source("GO", "nowhere")));
    assertEquals(Result.of("Unsupported", null), probe.check(source("GO", "nowhere")));
  }

  @Test void explainsEachReasonAPortalReleaseIsNotYetSearchable() throws Exception {
    assertEquals("No active parsed BioPortal submission", searchable("{}", 5).reason());
    assertEquals("BioPortal RDF parsing failed",
        searchable("[{\"submissionId\":6,\"submissionStatus\":[\"ERROR_RDF\"]}]", 5).reason());
    assertEquals("No active indexed BioPortal submission",
        searchable("[{\"submissionId\":6,\"submissionStatus\":[\"RDF\"]}]", 5).reason());
    assertEquals("Parsed and indexed BioPortal submissions differ", searchable(
        "[{\"submissionId\":6,\"submissionStatus\":[\"RDF\"]}," +
        "{\"submissionId\":5,\"submissionStatus\":[\"RDF\",\"INDEXED\"]}]", 5).reason());
    assertEquals("BioPortal reports a processing error",
        searchable("[{\"submissionId\":6,\"submissionStatus\":[\"RDF\",\"INDEXED\",\"ERROR_OBSOLETE\"]}]", 5)
            .reason());
  }

  @Test void ignoresArchivedMalformedAndHarmlesslyFailedSubmissions() throws Exception {
    String rows = "[{\"submissionId\":9,\"submissionStatus\":[\"RDF\",\"INDEXED\",\"ARCHIVED\"]}," +
        "{\"submissionId\":\"8\",\"submissionStatus\":[\"RDF\",\"INDEXED\"]}," +
        "{\"submissionId\":7,\"submissionStatus\":\"RDF\"}," +
        "{\"submissionId\":0,\"submissionStatus\":[\"RDF\",\"INDEXED\"]}," +
        "{\"submissionId\":6,\"submissionStatus\":[\"RDF\",\"INDEXED\",3]}," +
        "{\"submissionId\":5,\"submissionStatus\":[\"RDF\",\"INDEXED\",\"ERROR_DIFF\",\"ERROR_ANNOTATOR\"]}]";
    assertEquals(Result.of("Changed", "5"), searchable(rows, 4));
    assertEquals(Result.of("Current", "5"), searchable(rows, 5));
  }

  @Test void anEmptyPublisherFileIsNeverARelease() {
    assertThrows(EOFException.class, () -> ReleaseProbe.compareFile(new ByteArrayInputStream(new byte[0]), -1, "x"));
  }
}
