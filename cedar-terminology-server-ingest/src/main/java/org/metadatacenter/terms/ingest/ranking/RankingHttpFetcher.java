package org.metadatacenter.terms.ingest.ranking;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Minimal HTTP GET abstraction so signal collectors stay cleanly testable without live network I/O. */
@FunctionalInterface
public interface RankingHttpFetcher {

  record Response(int statusCode, String body) {}

  Response get(URI uri, Map<String, String> headers) throws IOException, InterruptedException;

  static RankingHttpFetcher defaultClient() {
    return client(HttpClient.Redirect.NORMAL);
  }

  static RankingHttpFetcher client(HttpClient.Redirect redirects) {
    HttpClient client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(redirects)
        .build();
    return (uri, headers) -> {
      HttpRequest.Builder req = HttpRequest.newBuilder(uri)
          .GET()
          .timeout(Duration.ofSeconds(45))
          .header("Accept", "application/json");
      for (var entry : headers.entrySet()) {
        req.header(entry.getKey(), entry.getValue());
      }
      HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
      return new Response(resp.statusCode(), resp.body() == null ? "" : resp.body());
    };
  }
}
