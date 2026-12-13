package org.metadatacenter.terms.ingest.ranking;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.CatalogStore.OntologySignal;
import org.metadatacenter.terms.store.CatalogStore.SignalFetchRun;

import java.io.IOException;
import java.net.URI;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.metadatacenter.terms.ingest.ranking.RankingSignalKinds.*;

/** Publisher status is a current source signal. Never change releases or infer retirement from age. */
public final class BioPortalStatusCollector {
  private static final URI ENDPOINT = URI.create(
      "https://data.bioontology.org/submissions?include=status,submissionId&display_links=false&display_context=false");
  private static final Pattern ID = Pattern.compile(
      "https?://data\\.bioontology\\.org/ontologies/([^/?#]+)/submissions/([0-9]+)");
  private static final Set<String> KNOWN = Set.of("retired", "production", "alpha", "beta", "active", "released",
      "published document, stable release");
  private final RankingHttpFetcher fetcher;

  public BioPortalStatusCollector(RankingHttpFetcher fetcher) {
    this.fetcher = fetcher;
  }

  public record Result(String status, int observed, int retired, int unknown) {}

  public Result collect(CatalogStore catalog, String key) throws SQLException {
    String start = Instant.now().toString();
    Set<String> eligible = new HashSet<>();
    for (var m : catalog.listOntologyRankingMetadata()) {
      if (AUTHORITY_BIOPORTAL.equals(m.backend())) eligible.add(m.acronym());
    }
    var incoming = new HashMap<String, Integer>();
    var values = new HashMap<String, Boolean>();
    try {
      var response = fetcher.get(ENDPOINT, Map.of("Authorization", "apikey token=" + key.trim()));
      if (response.statusCode() != 200) {
        return fail(catalog, start, eligible.size(), "error", "HTTP_" + response.statusCode());
      }
      var rows = new ObjectMapper().readTree(response.body());
      if (rows == null || !rows.isArray() || rows.isEmpty()) {
        return fail(catalog, start, eligible.size(), "empty", "MissingSubmissions");
      }
      for (var row : rows) {
        var match = ID.matcher(row.path("@id").asText(""));
        if (!match.matches() || !row.path("submissionId").isInt()
            || !match.group(2).equals(row.path("submissionId").asText())) {
          return fail(catalog, start, eligible.size(), "partial", "InvalidSubmission");
        }
        String acronym = match.group(1);
        if (!eligible.contains(acronym)) continue;
        if (incoming.put(acronym, row.get("submissionId").asInt()) != null) {
          return fail(catalog, start, eligible.size(), "partial", "DuplicateSubmission");
        }
        String status = row.path("status").asText("").strip().toLowerCase(Locale.ROOT);
        if (KNOWN.contains(status)) values.put(acronym, status.equals("retired"));
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return fail(catalog, start, eligible.size(), "error", "Interrupted");
    } catch (IOException | IllegalArgumentException e) {
      return fail(catalog, start, eligible.size(), "error", e.getClass().getSimpleName());
    }
    // A first import has no prior keys to compare. Reject a small subset even if valid JSON.
    if (values.isEmpty() || values.size() < .90 * eligible.size()) {
      return fail(catalog, start, eligible.size(), "partial", "InsufficientCoverage");
    }
    for (var old : catalog.loadSignals(AUTHORITY_BIOPORTAL, null)) {
      if (!eligible.contains(old.acronym())) continue;
      if ((PORTAL_RETIRED.equals(old.signalKind()) && !values.containsKey(old.acronym()))
          || (PORTAL_STATUS_SUBMISSION.equals(old.signalKind())
              && incoming.getOrDefault(old.acronym(), -1) < old.value())) {
        return fail(catalog, start, eligible.size(), "partial", "LostStatusOrOlderSubmission");
      }
    }
    var signals = new ArrayList<OntologySignal>();
    String now = Instant.now().toString();
    int retired = 0;
    for (var entry : values.entrySet()) {
      String a = entry.getKey();
      if (entry.getValue()) retired++;
      signals.add(new OntologySignal(a, AUTHORITY_BIOPORTAL, PORTAL_RETIRED, "", entry.getValue() ? 1 : 0, now));
      // A status is recorded only for an acronym whose submission was recorded first.
      Integer submission = incoming.get(a);
      if (submission == null) throw new IllegalStateException("No submission recorded for " + a);
      signals.add(new OntologySignal(a, AUTHORITY_BIOPORTAL, PORTAL_STATUS_SUBMISSION, "", submission, now));
    }
    catalog.upsertSignals(signals);
    recordRun(catalog, start, "ok", signals.size(), "");
    return new Result("ok", values.size(), retired, eligible.size() - values.size());
  }

  private static Result fail(CatalogStore catalog, String start, int total, String status, String error)
      throws SQLException {
    recordRun(catalog, start, status, 0, error);
    return new Result(status, 0, 0, total);
  }

  private static void recordRun(CatalogStore catalog, String start, String status, int count, String error)
      throws SQLException {
    catalog.recordSignalFetchRun(new SignalFetchRun(UUID.randomUUID().toString(), AUTHORITY_BIOPORTAL,
        "bioportal_status", status, count, start, Instant.now().toString(), error.isEmpty() ? null : error));
  }
}
