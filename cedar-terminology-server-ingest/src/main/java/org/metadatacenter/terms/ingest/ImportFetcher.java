package org.metadatacenter.terms.ingest;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CanonicalFrames;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Fetches an ontology document named by an {@code owl:imports} IRI, under limits the extraction controls.
 *
 * <p>OWLAPI fetches an import from whatever its IRI names, through any scheme the JVM supports and without a size
 * limit. Ingest instead fetches every import it does not find in the download through this class: only {@code http}
 * and {@code https}, with connect and read timeouts, a bounded number of redirects, each of which must again be
 * {@code http} or {@code https}, and a ceiling on the bytes read. The request asks for RDF as OWLAPI's own request
 * does, so a server that negotiates content serves what OWLAPI was served. A compressed transfer encoding is
 * decoded, so the bytes kept are the document's own.
 */
final class ImportFetcher {

  /** The {@code Accept} header OWLAPI 4 sends for an import, so content negotiation serves the same document. */
  static final String ACCEPT = "application/rdf+xml, application/xml; q=0.7, text/xml; q=0.6, "
      + "text/turtle; q=0.5, text/plain; q=0.1, */*; q=0.09";

  /** The largest import document read, by default. */
  static final long DEFAULT_MAX_BYTES = 4L * 1024 * 1024 * 1024;

  /** Why an import could not be fetched; recorded in the manifest beside the IRI. */
  static final class Unavailable extends IOException {
    private final String reason;

    Unavailable(String reason, String detail) {
      super(reason + ": " + detail);
      this.reason = reason;
    }

    Unavailable(String reason, String detail, Throwable cause) {
      super(reason + ": " + detail, cause);
      this.reason = reason;
    }

    String reason() {
      return reason;
    }
  }

  /** A fetched document, written to {@code file}, with the SHA-256 and length of its bytes. */
  record Fetched(String requestedIri, String finalUrl, String sha256, long bytes, @Nullable String contentType,
                 String fetchedAt, Path file) {}

  private final HttpClient http;
  private final Duration readTimeout;
  private final int maxRedirects;
  private final long maxBytes;

  ImportFetcher() {
    this(Duration.ofSeconds(30), Duration.ofMinutes(30), 10, DEFAULT_MAX_BYTES);
  }

  ImportFetcher(Duration connectTimeout, Duration readTimeout, int maxRedirects, long maxBytes) {
    // Redirects are followed here, one at a time, so each target is checked before it is requested.
    this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).followRedirects(HttpClient.Redirect.NEVER)
        .build();
    this.readTimeout = readTimeout;
    this.maxRedirects = maxRedirects;
    this.maxBytes = maxBytes;
  }

  /** Whether an IRI names a document this fetcher may request. */
  static boolean fetchable(String iri) {
    try {
      URI uri = URI.create(iri);
      String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
      return (scheme.equals("http") || scheme.equals("https")) && uri.getHost() != null && !uri.getHost().isBlank();
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /**
   * Fetches {@code iri} into a new file in {@code workDir}.
   *
   * @throws Unavailable with reason {@code refused-scheme}, {@code http-<status>}, {@code too-many-redirects},
   *                     {@code too-large}, {@code timeout} or {@code unreachable}
   */
  Fetched fetch(String iri, Path workDir) throws Unavailable, InterruptedException {
    if (!fetchable(iri)) {
      throw new Unavailable("refused-scheme", iri);
    }
    URI current = URI.create(iri);
    for (int hop = 0; ; hop++) {
      HttpRequest request = HttpRequest.newBuilder(current).timeout(readTimeout)
          .header("Accept", ACCEPT).header("Accept-Encoding", "gzip, deflate").GET().build();
      HttpResponse<InputStream> response;
      try {
        response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      } catch (java.net.http.HttpTimeoutException e) {
        throw new Unavailable("timeout", current.toString(), e);
      } catch (IOException | IllegalArgumentException e) {
        throw new Unavailable("unreachable", current + " (" + e.getClass().getSimpleName() + ")", e);
      }
      int status = response.statusCode();
      if (status >= 300 && status < 400 && status != 304) {
        close(response);
        String location = response.headers().firstValue("Location").orElse(null);
        if (location == null) {
          throw new Unavailable("http-" + status, current + " redirects without a Location");
        }
        if (hop >= maxRedirects) {
          throw new Unavailable("too-many-redirects", iri);
        }
        URI next;
        try {
          next = current.resolve(location);
        } catch (IllegalArgumentException e) {
          throw new Unavailable("refused-scheme", location, e);
        }
        if (!fetchable(next.toString())) {
          throw new Unavailable("refused-scheme", next.toString());
        }
        current = next;
        continue;
      }
      if (status / 100 != 2) {
        close(response);
        throw new Unavailable("http-" + status, current.toString());
      }
      String contentType = response.headers().firstValue("Content-Type").orElse(null);
      String encoding = response.headers().firstValue("Content-Encoding").orElse("identity")
          .trim().toLowerCase(Locale.ROOT);
      Path file;
      try {
        file = Files.createTempFile(workDir, ".import-", ".part");
      } catch (IOException e) {
        close(response);
        throw new Unavailable("unreachable", "cannot create a work file: " + e.getMessage(), e);
      }
      try (InputStream body = decoded(response.body(), encoding); OutputStream out = Files.newOutputStream(file)) {
        MessageDigest digest = CanonicalFrames.sha256();
        byte[] buffer = new byte[1 << 16];
        long total = 0;
        for (int n; (n = body.read(buffer)) != -1; ) {
          total += n;
          if (total > maxBytes) {
            throw new Unavailable("too-large", current + " exceeds " + maxBytes + " bytes");
          }
          digest.update(buffer, 0, n);
          out.write(buffer, 0, n);
        }
        return new Fetched(iri, current.toString(), CanonicalFrames.hex(digest.digest()), total, contentType,
            Instant.now().toString(), file);
      } catch (Unavailable e) {
        deleteQuietly(file);
        throw e;
      } catch (java.net.http.HttpTimeoutException e) {
        deleteQuietly(file);
        throw new Unavailable("timeout", current.toString(), e);
      } catch (IOException e) {
        deleteQuietly(file);
        throw new Unavailable("unreachable", current + " (" + e.getClass().getSimpleName() + ")", e);
      }
    }
  }

  private static InputStream decoded(InputStream body, String encoding) throws IOException {
    return switch (encoding) {
      case "gzip", "x-gzip" -> new GZIPInputStream(body);
      case "deflate" -> new InflaterInputStream(body);
      case "identity", "" -> body;
      default -> throw new Unavailable("unsupported-encoding", encoding);
    };
  }

  private static void close(HttpResponse<InputStream> response) {
    try {
      response.body().close();
    } catch (IOException ignored) {
      // The response is abandoned either way.
    }
  }

  private static void deleteQuietly(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException ignored) {
      // A work file left behind is removed with its directory.
    }
  }
}
