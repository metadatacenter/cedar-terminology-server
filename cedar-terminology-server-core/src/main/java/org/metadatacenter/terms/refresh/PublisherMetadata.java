package org.metadatacenter.terms.refresh;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.refresh.RefreshState.Source;

/** Publisher checksum shortcuts for discovery only. Staging always rehashes the download. */
final class PublisherMetadata {
  private static final Pattern GITHUB = Pattern.compile(
      "https://github[.]com/([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)/releases/latest/download/([a-zA-Z0-9_.-]+)");
  private static final Pattern ZENODO = Pattern.compile(
      "https://zenodo[.]org/records/([0-9]+)/files/([a-zA-Z0-9_.-]+)(?:[?]download=1)?");
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int MAX_BYTES = 2 * 1024 * 1024;
  private final Path snapshots;

  PublisherMetadata(Path snapshots) { this.snapshots = snapshots; }

  @Nullable String digest(Source source, String url) throws InterruptedException {
    try {
      // OBO's stable PURLs redirect to a versioned deposit or a GitHub release asset.
      // Inspect only the first hop, with no provider credentials.
      if (url.startsWith("https://purl.obolibrary.org/obo/")) {
        var redirect = open(url);
        try {
          redirect.setRequestMethod("HEAD");
          int code = redirect.getResponseCode();
          String target = redirect.getHeaderField("Location");
          if (target == null || code < 301 || code > 308) return null;
          url = target;
        } finally {
          redirect.disconnect();
        }
      }
      var github = GITHUB.matcher(url);
      if (github.matches()) {
        var data = fetch("https://api.github.com/repos/" + github.group(1) + "/releases/latest");
        return githubDigest(data, github.group(2));
      }
      var deposit = ZENODO.matcher(url);
      if (deposit.matches()) {
        String file = deposit.group(2);
        var data = fetch("https://zenodo.org/api/records/" + deposit.group(1) + "/files/" + file);
        if (matchesArchive(source, file, data)) return source.rawHash();
      }
    } catch (IOException | NoSuchAlgorithmException ignored) {
      // Missing local evidence, unavailable metadata and rate limits use the original full check.
    }
    return null;
  }

  private static HttpURLConnection open(String url) throws IOException {
    var request = (HttpURLConnection) URI.create(url).toURL().openConnection();
    request.setConnectTimeout(10000);
    request.setReadTimeout(30000);
    request.setInstanceFollowRedirects(false);
    return request;
  }

  private static JsonNode fetch(String url) throws IOException {
    var request = open(url);
    request.setRequestProperty("Accept", "application/json");
    try {
      if (request.getResponseCode() != 200 || request.getHeaderField("Content-Range") != null)
        throw new IOException("No complete metadata");
      try (var stream = request.getInputStream()) {
        byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new IOException("Oversized metadata");
        return JSON.readTree(bytes);
      }
    } finally {
      request.disconnect();
    }
  }

  static @Nullable String githubDigest(JsonNode release, String name) {
    if (release.path("draft").asBoolean() || release.path("prerelease").asBoolean()) return null;
    String found = null;
    for (var asset : release.path("assets")) {
      if (!name.equals(asset.path("name").asText())) continue;
      String digest = asset.path("digest").asText();
      if (found != null || !"uploaded".equals(asset.path("state").asText()) || asset.path("size").asLong() <= 0 ||
          !digest.matches("sha256:[a-f0-9]{64}")) return null;
      found = digest.substring(7);
    }
    return found;
  }

  boolean matchesArchive(Source source, String file, JsonNode data)
      throws IOException, NoSuchAlgorithmException, InterruptedException {
    if (!"completed".equals(data.path("status").asText()) || !file.equals(data.path("key").asText()) ||
        !data.path("size").isIntegralNumber() || data.path("size").asLong() <= 0 ||
        !data.path("checksum").asText().matches("md5:[a-f0-9]{32}") ||
        !source.acronym().matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*") || !source.rawHash().matches("[a-f0-9]{64}"))
      return false;
    Path dir = snapshots.resolve(source.acronym()).resolve("raw");
    Path raw = dir.resolve(source.rawHash() + ".raw");
    boolean compressed = !Files.isRegularFile(raw);
    Path archive = compressed ? dir.resolve(source.rawHash() + ".gz") : raw;
    if (!Files.isRegularFile(archive)) return false;
    // Zenodo exposes an MD5 transport checksum. Never use it as a version or approval ID.
    var transport = MessageDigest.getInstance("MD5");
    var identity = MessageDigest.getInstance("SHA-256");
    long size = 0;
    try (var bytes = Files.newInputStream(archive);
         var in = compressed ? new GZIPInputStream(bytes, 65536) : bytes) {
      byte[] block = new byte[65536];
      for (int n; (n = in.read(block)) != -1;) {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        size += n;
        if (size > data.path("size").asLong()) return false;
        transport.update(block, 0, n);
        identity.update(block, 0, n);
      }
    }
    return size == data.path("size").asLong() &&
        source.rawHash().equals(HexFormat.of().formatHex(identity.digest())) &&
        data.path("checksum").asText().equals("md5:" + HexFormat.of().formatHex(transport.digest()));
  }
}
