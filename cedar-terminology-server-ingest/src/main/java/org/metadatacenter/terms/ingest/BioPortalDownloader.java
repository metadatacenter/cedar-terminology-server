package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.store.SourcePresentation;
import org.metadatacenter.terms.store.SourcePresentation.LinkPattern;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Downloads ontology submissions from the BioPortal REST API.
 *
 * The API key is sent in the {@code Authorization} header ({@code apikey token=...}), never in the
 * URL, so it does not leak into logs or query strings. Submission metadata is fetched as JSON;
 * the raw ontology file for a submission is streamed to disk (custody of the source of truth),
 * where the caller hashes it for provenance and retention before extracting the snapshot.
 */
public class BioPortalDownloader implements SubmissionSource {

  private static final String DEFAULT_BASE_URL = "https://data.bioontology.org";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final String apiKey;
  private final String baseUrl;
  private final String backendId;
  private final HttpClient http;

  public BioPortalDownloader(String apiKey) {
    this(apiKey, DEFAULT_BASE_URL, null);
  }

  public BioPortalDownloader(String apiKey, String baseUrl) {
    this(apiKey, baseUrl, null);
  }

  public BioPortalDownloader(String apiKey, String baseUrl, @Nullable String backendId) {
    this.apiKey = apiKey;
    this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    this.backendId = (backendId != null && !backendId.isBlank())
        ? org.metadatacenter.terms.store.SourceKey.normalizeSystem(backendId)
        : deriveBackendId(this.baseUrl);
    this.http = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(30))
        .build();
  }

  /**
   * Derives the OntoPortal authority identifier from its API base URL so AgroPortal, EcoPortal,
   * EarthPortal, IndustryPortal, MatPortal, and other OntoPortal instances record their actual
   * authority rather than defaulting to {@code "bioportal"}.
   */
  public static String deriveBackendId(String baseUrl) {
    if (baseUrl == null || baseUrl.isBlank()) {
      return "bioportal";
    }
    try {
      String host = URI.create(baseUrl.trim()).getHost();
      if (host == null || host.isBlank()) {
        return "bioportal";
      }
      String lower = host.toLowerCase(java.util.Locale.ROOT);
      if (lower.equals("data.bioontology.org") || lower.equals("bioportal.bioontology.org")) return "bioportal";
      if (lower.contains("agroportal")) return "agroportal";
      if (lower.contains("ecoportal")) return "ecoportal";
      if (lower.contains("earthportal")) return "earthportal";
      if (lower.contains("industryportal")) return "industryportal";
      if (lower.contains("matportal")) return "matportal";
      if (lower.contains("biodivportal")) return "biodivportal";
      if (lower.contains("medportal")) return "medportal";
      if (lower.equals("localhost") || lower.equals("127.0.0.1") || lower.equals("::1")) return "bioportal";
      String stripped = lower;
      if (stripped.startsWith("data.")) stripped = stripped.substring("data.".length());
      else if (stripped.startsWith("api.")) stripped = stripped.substring("api.".length());
      int dot = stripped.indexOf('.');
      String slug = dot > 0 ? stripped.substring(0, dot) : stripped;
      slug = slug.replaceAll("[^a-z0-9_-]", "");
      return slug.isEmpty() ? "ontoportal" : slug;
    } catch (IllegalArgumentException badUri) {
      return "ontoportal";
    }
  }

  @Override
  public String backendId() {
    return backendId;
  }

  @Override
  public String sourceSystem() {
    return backendId;
  }

  @Override public SourcePresentation presentation(String acronym) {
    if (DEFAULT_BASE_URL.equals(baseUrl)) {
      return publicLinks();
    }
    if ("agroportal".equals(backendId)) {
      return ontoPortalLinks("agroportal", "AgroPortal", "https://agroportal.lirmm.fr");
    }
    if ("ecoportal".equals(backendId)) {
      return ontoPortalLinks("ecoportal", "EcoPortal", "https://ecoportal.lifewatch.eu");
    }
    return SubmissionSource.super.presentation(acronym);
  }

  private static SourcePresentation ontoPortalLinks(String system, String label, String webBase) {
    String base = webBase + "/ontologies/{sourceAcronym}";
    var overview = new LinkPattern(base, null);
    var concept = new LinkPattern(base + "?p=classes&conceptid={termIri}", null);
    return new SourcePresentation(system, label,
        Map.of("ontology", overview, "valueSet", overview, "class", concept, "branch", concept), Map.of());
  }

  /** Shared by new ingestion and the explicit offline backfill of BioPortal snapshots. */
  public static SourcePresentation publicLinks() {
    String base = "https://bioportal.bioontology.org/ontologies/{sourceAcronym}";
    String icon = "{serviceBase}/resources/icons/bioportal.png";
    var overview = new LinkPattern(base, icon);
    var concept = new LinkPattern(base + "?p=classes&conceptid={termIri}", icon);
    return new SourcePresentation("bioportal", "BioPortal",
        Map.of("ontology", overview, "valueSet", overview, "class", concept, "branch", concept), Map.of());
  }

  private HttpRequest.Builder request(String url) {
    return HttpRequest.newBuilder(URI.create(url)).header("Authorization", "apikey token=" + apiKey);
  }

  @Override
  public OntologyAccess accessInfo(String acronym) throws IOException, InterruptedException {
    String url = baseUrl + "/ontologies/" + acronym + "?display=viewingRestriction,hasLicense,name";
    HttpRequest req = request(url).timeout(Duration.ofSeconds(60)).GET().build();
    HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
    if (resp.statusCode() / 100 != 2) {
      throw new IOException("HTTP " + resp.statusCode() + " fetching access info for " + acronym);
    }
    JsonNode n = MAPPER.readTree(resp.body());
    return new OntologyAccess(textOrNull(n, "viewingRestriction"), textOrNull(n, "hasLicense"),
        textOrNull(n, "name"));
  }

  @Override
  public List<Submission> listSubmissions(String acronym) throws IOException, InterruptedException {
    String url = baseUrl + "/ontologies/" + acronym
        + "/submissions?display=submissionId,version,released,hasOntologyLanguage,masterFileName";
    HttpRequest req = request(url).timeout(Duration.ofSeconds(60)).GET().build();
    HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
    if (resp.statusCode() / 100 != 2) {
      throw new IOException("HTTP " + resp.statusCode() + " listing submissions for " + acronym);
    }
    return parseSubmissions(resp.body());
  }

  @Override
  public Submission latestSubmission(String acronym) throws IOException, InterruptedException {
    return listSubmissions(acronym).stream()
        .max(Comparator.comparingInt(Submission::submissionId))
        .orElseThrow(() -> new IOException("No submissions for ontology " + acronym));
  }

  /** The submission's download endpoint; the API key travels in a header, never in the URL. */
  @Override
  public String retrievalUrl(String acronym, Submission submission) {
    return baseUrl + "/ontologies/" + acronym + "/submissions/" + submission.submissionId() + "/download";
  }

  @Override
  public Path download(String acronym, int submissionId, Path targetDir)
      throws IOException, InterruptedException {
    String url = baseUrl + "/ontologies/" + acronym + "/submissions/" + submissionId + "/download";
    HttpRequest req = request(url).GET().build();
    HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
    try (InputStream in = resp.body()) {
      int status = resp.statusCode();
      if (status == 403) {
        throw new IOException("Download not permitted for " + acronym
            + " submission " + submissionId + " (licensed ontology?)");
      }
      if (status != 200 || resp.headers().firstValue("Content-Range").isPresent()) {
        throw new IOException("HTTP " + status + " downloading " + acronym + " submission " + submissionId);
      }
      String filename = resp.headers().firstValue("Content-Disposition")
          .map(BioPortalDownloader::filenameFrom)
          .filter(f -> !f.isBlank())
          .orElse(acronym + "_sub" + submissionId);
      Files.createDirectories(targetDir);
      Path target = targetDir.resolve(filename);
      // A dropped connection must leave neither a partial submission nor a damaged prior file.
      Path pending = Files.createTempFile(targetDir, ".download-", ".part");
      try {
        long bytes = Files.copy(in, pending, StandardCopyOption.REPLACE_EXISTING);
        if (bytes == 0 || bytes != resp.headers().firstValueAsLong("Content-Length").orElse(bytes)) {
          throw new IOException("Incomplete download for " + acronym + " submission " + submissionId);
        }
        Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return target;
      } finally {
        Files.deleteIfExists(pending);
      }
    }
  }

  /** Parses a BioPortal submissions JSON array into {@link Submission} records. Package-visible for tests. */
  static List<Submission> parseSubmissions(String json) throws IOException {
    JsonNode root = MAPPER.readTree(json);
    List<Submission> out = new ArrayList<>();
    if (root.isArray()) {
      for (JsonNode n : root) {
        out.add(new Submission(
            n.path("submissionId").asInt(),
            textOrNull(n, "version"),
            textOrNull(n, "released"),
            textOrNull(n, "hasOntologyLanguage"), textOrNull(n, "masterFileName")));
      }
    }
    return out;
  }

  private static @Nullable String textOrNull(JsonNode n, String field) {
    JsonNode v = n.get(field);
    return v == null || v.isNull() ? null : v.asText();
  }

  /**
   * The file name a download's Content-Disposition gives, reduced to its last path component, so that a name
   * the server sends cannot place the file outside the target folder. A name with no usable component is empty.
   */
  static String filenameFrom(String contentDisposition) {
    for (String part : contentDisposition.split(";")) {
      String p = part.trim();
      if (p.startsWith("filename=")) {
        String name = p.substring("filename=".length()).replace("\"", "").trim();
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        return name.equals(".") || name.equals("..") ? "" : name;
      }
    }
    return "";
  }
}
