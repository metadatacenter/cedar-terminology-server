package org.metadatacenter.terms.refresh;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.refresh.RefreshState.*;

/** Only the configured BioPortal origin receives credentials. Publisher URLs are reviewed resources. */
final class ReleaseProbe implements RefreshManager.Check {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final Properties files = new Properties();
  private final String portal;
  private final String key;

  private final PublisherMetadata metadata;

  ReleaseProbe(String portal, String key, java.nio.file.Path snapshots) throws IOException {
    this.metadata = new PublisherMetadata(snapshots);
    this.portal = portal.replaceFirst("/+$", "");
    this.key = key;
    try (var in = ReleaseProbe.class.getResourceAsStream("/refresh-sources.properties")) {
      files.load(Objects.requireNonNull(in));
    }
  }

  @Nullable String publisher(Source source) {
    String url = files.getProperty(source.provider() + "." + source.acronym());
    if (url == null && source.provider().equals("obofoundry") && source.acronym().matches("[a-zA-Z0-9_-]+"))
      return "https://purl.obolibrary.org/obo/" + source.acronym().toLowerCase(Locale.ROOT) + ".owl";
    return url;
  }

  @Override public Result check(Source source) throws Exception {
    boolean portalRequest = source.provider().equals("bioportal");
    String url = portalRequest ? portal + "/ontologies/" +
        URLEncoder.encode(source.acronym(), StandardCharsets.UTF_8) +
        "/submissions?display=submissionId,submissionStatus" : publisher(source);
    if (url == null) return Result.of("Unsupported", null);
    if (!portalRequest) {
      String hash = metadata.digest(source, url);
      if (hash != null) return Result.of(hash.equals(source.rawHash()) ? "Current" : "Changed", hash);
    }
    HttpURLConnection request = (HttpURLConnection) URI.create(url).toURL().openConnection();
    request.setConnectTimeout(15000);
    request.setReadTimeout(30000);
    request.setInstanceFollowRedirects(!portalRequest);
    if (portalRequest) {
      request.setRequestProperty("Authorization", "apikey token=" + key);
      request.setRequestProperty("Accept", "application/json");
    }
    try {
      int code = request.getResponseCode();
      if (portalRequest && code == 422)
        return new Result("Failed", null, "HTTP 422: BioPortal rejected the submission request for this acronym", null, null);
      if (code != 200 || request.getHeaderField("Content-Range") != null)
        return new Result("Failed", null, "HTTP " + code, null, null);
      try (InputStream in = new BufferedInputStream(request.getInputStream())) {
        if (portalRequest) return searchable(JSON.readTree(in), source.submission());
        if (Objects.toString(request.getContentType(), "").contains("text/html"))
          return new Result("Failed", null, "Publisher returned HTML", null, null);
        return compareFile(in, request.getContentLengthLong(), source.rawHash());
      }
    } finally {
      request.disconnect();
    }
  }

  static Result compareFile(InputStream in, long expected, String current) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    byte[] buffer = new byte[65536];
    long size = 0;
    for (int count; (count = in.read(buffer)) != -1; ) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
      digest.update(buffer, 0, count);
      size += count;
    }
    if (size == 0 || (expected >= 0 && size != expected)) throw new EOFException();
    String hash = HexFormat.of().formatHex(digest.digest());
    return Result.of(hash.equals(current) ? "Current" : "Changed", hash);
  }

  // The latest upload can still be processing. Match the catalog freshness audit.
  static Result searchable(JsonNode rows, int local) {
    int parsed = 0, indexed = 0;
    boolean blocked = false;
    boolean parseFailure = false;
    if (rows.isArray()) for (JsonNode row : rows) {
      int id = row.path("submissionId").asInt(0);
      var status = row.path("submissionStatus");
      if (!row.path("submissionId").isInt() || !status.isArray() || id <= 0) continue;
      Set<String> flags = new HashSet<>();
      for (var flag : status) if (flag.isTextual()) flags.add(flag.asText());
      if (flags.contains("ARCHIVED") || flags.size() != status.size()) continue;
      if (flags.contains("ERROR_RDF")) parseFailure = true;
      if (flags.contains("INDEXED")) indexed = Math.max(indexed, id);
      if (flags.contains("RDF") && id > parsed) {
        parsed = id;
        flags.removeAll(Set.of("ERROR_DIFF", "ERROR_ANNOTATOR"));
        blocked = flags.stream().anyMatch(f -> f.startsWith("ERROR"));
      }
    }
    if (parsed == 0)
      return new Result("Unverified", null, parseFailure ? "BioPortal RDF parsing failed" :
          "No active parsed BioPortal submission", null, null);
    String release = Integer.toString(parsed);
    if (indexed != parsed)
      return new Result("Unverified", null, indexed == 0 ? "No active indexed BioPortal submission" :
          "Parsed and indexed BioPortal submissions differ", null, null);
    if (blocked)
      return new Result("Unverified", null, "BioPortal reports a processing error", null, null);
    if (local <= 0 || local > parsed)
      return new Result("Unverified", release, local <= 0 ? "Local submission ID unknown" :
          "Searchable submission predates the local release", null, null);
    return Result.of(local == parsed ? "Current" : "Changed", release);
  }
}
