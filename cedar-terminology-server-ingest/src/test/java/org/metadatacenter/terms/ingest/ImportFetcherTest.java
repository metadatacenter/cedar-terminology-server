package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The fetcher reads only http and https, follows a bounded number of redirects and stops at a byte limit. */
@Tag("integration")
class ImportFetcherTest {

  @TempDir Path dir;

  private static ImportFetcher fetcher(int maxRedirects, long maxBytes) {
    return new ImportFetcher(Duration.ofSeconds(5), Duration.ofSeconds(10), maxRedirects, maxBytes);
  }

  private static List<Path> leftovers(Path dir) throws IOException {
    try (var files = Files.list(dir)) {
      return files.filter(f -> f.getFileName().toString().endsWith(".part")).toList();
    }
  }

  @Test
  void aRedirectIsFollowedAndTheFinalUrlRecorded() throws Exception {
    try (ImportServer server = new ImportServer()) {
      server.serve("final.ttl", "<urn:x> <urn:y> <urn:z> .\n");
      server.redirect("moved.ttl", "final.ttl");
      ImportFetcher.Fetched fetched = fetcher(3, 1 << 20).fetch(server.url("moved.ttl"), dir);
      assertEquals(server.url("moved.ttl"), fetched.requestedIri());
      assertEquals(server.url("final.ttl"), fetched.finalUrl());
      assertEquals("text/turtle", fetched.contentType());
      byte[] bytes = Files.readAllBytes(fetched.file());
      assertEquals(bytes.length, fetched.bytes());
      assertEquals(ImportArchive.sha256(fetched.file()), fetched.sha256());
      assertEquals("<urn:x> <urn:y> <urn:z> .\n", new String(bytes, StandardCharsets.UTF_8));
    }
  }

  @Test
  void aSchemeOtherThanHttpIsRefusedBeforeAnythingIsRead() {
    for (String iri : List.of("file:///etc/passwd", "ftp://example.org/x.owl", "jar:file:/x.jar!/y.owl",
        "urn:example:x", "http:///no-host")) {
      ImportFetcher.Unavailable refused = assertThrows(ImportFetcher.Unavailable.class,
          () -> fetcher(3, 1 << 20).fetch(iri, dir), iri);
      assertEquals("refused-scheme", refused.reason(), iri);
    }
  }

  @Test
  void aRedirectToAFileIsRefused() throws Exception {
    try (ImportServer server = new ImportServer()) {
      server.redirectTo("escape.ttl", "file:///etc/passwd");
      ImportFetcher.Unavailable refused = assertThrows(ImportFetcher.Unavailable.class,
          () -> fetcher(3, 1 << 20).fetch(server.url("escape.ttl"), dir));
      assertEquals("refused-scheme", refused.reason());
    }
  }

  @Test
  void aRedirectLoopStopsAtTheLimit() throws Exception {
    try (ImportServer server = new ImportServer()) {
      server.redirect("a.ttl", "b.ttl");
      server.redirect("b.ttl", "a.ttl");
      ImportFetcher.Unavailable refused = assertThrows(ImportFetcher.Unavailable.class,
          () -> fetcher(3, 1 << 20).fetch(server.url("a.ttl"), dir));
      assertEquals("too-many-redirects", refused.reason());
      assertEquals(4, server.requests(), "the first request and three redirects");
    }
  }

  @Test
  void aDocumentOverTheByteLimitIsRefusedAndNothingIsLeft() throws Exception {
    try (ImportServer server = new ImportServer()) {
      server.serve("big.ttl", "#".repeat(1000));
      ImportFetcher.Unavailable refused = assertThrows(ImportFetcher.Unavailable.class,
          () -> fetcher(3, 100).fetch(server.url("big.ttl"), dir));
      assertEquals("too-large", refused.reason());
      assertTrue(leftovers(dir).isEmpty(), leftovers(dir).toString());
    }
  }

  @Test
  void aStatusOtherThanSuccessIsReportedByItsCode() throws Exception {
    try (ImportServer server = new ImportServer()) {
      ImportFetcher.Unavailable refused = assertThrows(ImportFetcher.Unavailable.class,
          () -> fetcher(3, 1 << 20).fetch(server.url("absent.ttl"), dir));
      assertEquals("http-404", refused.reason());
    }
  }

  @Test
  void anUnreachableHostIsReported() throws Exception {
    int port;
    try (ImportServer server = new ImportServer()) {
      port = Integer.parseInt(server.url("").replaceAll(".*:(\\d+)/$", "$1"));
    }
    ImportFetcher.Unavailable refused = assertThrows(ImportFetcher.Unavailable.class,
        () -> fetcher(3, 1 << 20).fetch("http://127.0.0.1:" + port + "/x.ttl", dir));
    assertTrue(List.of("unreachable", "timeout").contains(refused.reason()), refused.reason());
  }
}
