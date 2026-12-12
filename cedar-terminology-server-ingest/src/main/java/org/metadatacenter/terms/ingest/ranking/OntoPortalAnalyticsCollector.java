package org.metadatacenter.terms.ingest.ranking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.CatalogStore.OntologySignal;
import org.metadatacenter.terms.store.CatalogStore.SignalFetchRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.sql.SQLException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pulls monthly ontology visit counts from an OntoPortal instance's bare {@code GET /analytics}
 * endpoint and stores them unmodified in {@code ontology_signal}.
 *
 * <p>Fetching the bare endpoint and filtering locally avoids both BioPortal's query-string auth
 * quirk and the OntoPortal-LIRMM fork ignoring {@code year}/{@code month} on the per-ontology
 * route. Failures never overwrite or clear previously stored signals, and error records store only
 * status codes or exception types (never URLs or API keys).
 */
public final class OntoPortalAnalyticsCollector {

  public static final String COLLECTOR_NAME = "ontoportal_analytics";
  /** Retain the trailing 24 months by default so {@code catalog.sqlite} stays compact for sync/backup. */
  public static final int DEFAULT_RETENTION_MONTHS = 24;
  private static final Logger log = LoggerFactory.getLogger(OntoPortalAnalyticsCollector.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  public record Result(String status, int matchedOntologies, int rowsWritten, @Nullable String errorType) {}

  private final RankingHttpFetcher fetcher;
  private final int retentionMonths;

  public OntoPortalAnalyticsCollector() {
    this(RankingHttpFetcher.defaultClient(), DEFAULT_RETENTION_MONTHS);
  }

  public OntoPortalAnalyticsCollector(RankingHttpFetcher fetcher) {
    this(fetcher, DEFAULT_RETENTION_MONTHS);
  }

  /**
   * @param retentionMonths keep only months within the trailing {@code retentionMonths} of UTC now,
   *                        or {@code <= 0} to retain full history.
   */
  public OntoPortalAnalyticsCollector(RankingHttpFetcher fetcher, int retentionMonths) {
    this.fetcher = fetcher;
    this.retentionMonths = retentionMonths;
  }

  public Result collect(CatalogStore catalog, String authority, String baseUrl, @Nullable String apiKey)
      throws SQLException {
    String startedAt = Instant.now().toString();
    String runId = UUID.randomUUID().toString();
    Set<String> knownAcronyms = new HashSet<>();
    for (var meta : catalog.listOntologyRankingMetadata()) {
      knownAcronyms.add(meta.acronym());
    }

    URI endpoint = URI.create(stripTrailingSlash(baseUrl) + "/analytics");
    Map<String, String> headers = new LinkedHashMap<>();
    if (apiKey != null && !apiKey.isBlank()) {
      headers.put("Authorization", "apikey token=" + apiKey.trim());
    }

    RankingHttpFetcher.Response response;
    try {
      response = fetcher.get(endpoint, headers);
    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      String errType = e.getClass().getSimpleName();
      log.warn("OntoPortal analytics fetch failed for authority={}: {}", authority, errType);
      recordRun(catalog, runId, authority, "error", 0, startedAt, errType);
      return new Result("error", 0, 0, errType);
    }

    if (response.statusCode() != 200) {
      String errType = "HTTP_" + response.statusCode();
      log.warn("OntoPortal analytics returned {} for authority={}", errType, authority);
      recordRun(catalog, runId, authority, "error", 0, startedAt, errType);
      return new Result("error", 0, 0, errType);
    }

    JsonNode root;
    try {
      root = JSON.readTree(response.body());
    } catch (Exception e) {
      String errType = e.getClass().getSimpleName();
      recordRun(catalog, runId, authority, "error", 0, startedAt, errType);
      return new Result("error", 0, 0, errType);
    }

    if (root == null || !root.isObject() || root.isEmpty()) {
      recordRun(catalog, runId, authority, "empty", 0, startedAt, null);
      return new Result("empty", 0, 0, null);
    }

    String fetchedAt = Instant.now().toString();
    @Nullable String minPeriod = retentionMonths > 0
        ? YearMonth.now(ZoneOffset.UTC).minusMonths(retentionMonths).toString()
        : null;
    List<OntologySignal> signals = new ArrayList<>();
    int matchedOntologies = 0;

    Iterator<Map.Entry<String, JsonNode>> ontIt = root.fields();
    while (ontIt.hasNext()) {
      var ontEntry = ontIt.next();
      String acronym = ontEntry.getKey();
      if (!knownAcronyms.contains(acronym)) {
        continue;
      }
      JsonNode yearsNode = ontEntry.getValue();
      if (yearsNode == null || !yearsNode.isObject()) {
        continue;
      }
      boolean wroteForOnt = false;
      Iterator<Map.Entry<String, JsonNode>> yearIt = yearsNode.fields();
      while (yearIt.hasNext()) {
        var yearEntry = yearIt.next();
        Integer year = parseYear(yearEntry.getKey());
        JsonNode monthsNode = yearEntry.getValue();
        if (year == null || monthsNode == null || !monthsNode.isObject()) {
          continue;
        }
        Iterator<Map.Entry<String, JsonNode>> monthIt = monthsNode.fields();
        while (monthIt.hasNext()) {
          var monthEntry = monthIt.next();
          Integer month = parseMonth(monthEntry.getKey());
          JsonNode countNode = monthEntry.getValue();
          if (month == null || countNode == null || !countNode.isNumber()) {
            continue;
          }
          double visits = countNode.asDouble();
          if (!Double.isFinite(visits) || visits < 0) {
            continue;
          }
          String period = String.format("%04d-%02d", year, month);
          if (minPeriod != null && period.compareTo(minPeriod) < 0) {
            continue;
          }
          signals.add(new OntologySignal(acronym, authority, RankingSignalKinds.PORTAL_VISITS_MONTHLY,
              period, visits, fetchedAt));
          wroteForOnt = true;
        }
      }
      if (wroteForOnt) {
        matchedOntologies++;
      }
    }

    // A successful HTTP response can be truncated at an ontology or month boundary.
    // Compare keys within the requested window, so a rolling cutoff can advance.
    if (!signals.isEmpty()) {
      record Key(String acronym, String period) {}
      Set<Key> incoming = new HashSet<>();
      for (var row : signals) {
        incoming.add(new Key(row.acronym(), row.period()));
      }
      for (var old : catalog.loadSignals(authority, RankingSignalKinds.PORTAL_VISITS_MONTHLY)) {
        if ((minPeriod == null || old.period().compareTo(minPeriod) >= 0)
            && !incoming.contains(new Key(old.acronym(), old.period()))) {
          recordRun(catalog, runId, authority, "partial", 0, startedAt, "LostMonthCoverage");
          return new Result("partial", matchedOntologies, 0, "LostMonthCoverage");
        }
      }
      catalog.upsertSignals(signals);
    }
    String status = signals.isEmpty() ? "empty" : "ok";
    recordRun(catalog, runId, authority, status, signals.size(), startedAt, null);
    return new Result(status, matchedOntologies, signals.size(), null);
  }

  private static void recordRun(CatalogStore catalog, String id, String authority, String status,
      int rowsWritten, String startedAt, @Nullable String errorType) throws SQLException {
    catalog.recordSignalFetchRun(new SignalFetchRun(
        id, authority, COLLECTOR_NAME, status, rowsWritten, startedAt, Instant.now().toString(), errorType));
  }

  private static String stripTrailingSlash(String url) {
    int end = url.length();
    while (end > 0 && url.charAt(end - 1) == '/') {
      end--;
    }
    return url.substring(0, end);
  }

  private static @Nullable Integer parseYear(String raw) {
    try {
      int y = Integer.parseInt(raw.trim());
      return (y >= 2000 && y <= 2100) ? y : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static @Nullable Integer parseMonth(String raw) {
    try {
      int m = Integer.parseInt(raw.trim());
      return (m >= 1 && m <= 12) ? m : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
