package org.metadatacenter.terms.ingest.ranking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.CatalogStore.OntologyBasePrefix;
import org.metadatacenter.terms.store.CatalogStore.OntologyRankingMetadata;
import org.metadatacenter.terms.store.CatalogStore.OntologySignal;
import org.metadatacenter.terms.store.CatalogStore.SignalFetchRun;
import org.metadatacenter.terms.store.OntologyIri;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pulls public OBO Foundry registry metadata and OBO Dashboard scores/base prefixes into
 * {@code ontology_signal} and {@code ontology_base_prefix}.
 */
public final class OboDashboardCollector {

  public static final String DEFAULT_REGISTRY_URL = "https://obofoundry.org/registry/ontologies.jsonld";
  public static final String DEFAULT_DASHBOARD_URL = "https://dashboard.obofoundry.org/dashboard/dashboard-results.json";
  public static final String COLLECTOR_NAME = "obo_foundry_dashboard";

  private static final Logger log = LoggerFactory.getLogger(OboDashboardCollector.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  public record Result(String status, int matchedOntologies, int signalsWritten, int prefixesWritten,
      @Nullable String errorType) {}

  private final RankingHttpFetcher fetcher;

  public OboDashboardCollector() {
    this(RankingHttpFetcher.defaultClient());
  }

  public OboDashboardCollector(RankingHttpFetcher fetcher) {
    this.fetcher = fetcher;
  }

  public Result collect(CatalogStore catalog) throws SQLException {
    return collect(catalog, DEFAULT_REGISTRY_URL, DEFAULT_DASHBOARD_URL);
  }

  public Result collect(CatalogStore catalog, String registryUrl, String dashboardUrl) throws SQLException {
    String startedAt = Instant.now().toString();
    String runId = UUID.randomUUID().toString();
    Map<String, List<String>> oboIdToAcronyms = indexCatalogByOboId(catalog.listOntologyRankingMetadata());

    JsonNode registryRoot;
    JsonNode dashboardRoot;
    try {
      registryRoot = fetchJson(registryUrl);
      dashboardRoot = fetchJson(dashboardUrl);
    } catch (FetchFailure f) {
      log.warn("OBO collection failed: {}", f.errorType);
      recordRun(catalog, runId, "error", 0, startedAt, f.errorType);
      return new Result("error", 0, 0, 0, f.errorType);
    }

    String now = Instant.now().toString();
    List<OntologySignal> signals = new ArrayList<>();
    List<OntologyBasePrefix> prefixes = new ArrayList<>();
    Set<String> matchedAcronyms = new HashSet<>();
    Set<String> dashboardHasExternalUses = new HashSet<>();

    // 1. Dashboard results (individual components + authoritative base_prefixes)
    JsonNode dashOnts = dashboardRoot.get("ontologies");
    if (dashOnts != null && dashOnts.isArray()) {
      for (JsonNode entry : dashOnts) {
        String ns = text(entry, "namespace");
        if (ns == null || ns.isBlank()) {
          continue;
        }
        List<String> acronyms = oboIdToAcronyms.get(ns.toLowerCase(Locale.ROOT));
        if (acronyms == null || acronyms.isEmpty()) {
          continue;
        }
        JsonNode metrics = entry.get("metrics");
        JsonNode basePrefixesNode = entry.get("base_prefixes");
        Set<String> cleanPrefixes = new LinkedHashSet<>();
        if (basePrefixesNode != null && basePrefixesNode.isArray()) {
          for (JsonNode p : basePrefixesNode) {
            if (p.isTextual() && !p.asText().isBlank()) {
              cleanPrefixes.add(p.asText().trim());
            }
          }
        }

        for (String acronym : acronyms) {
          matchedAcronyms.add(acronym);
          for (String bp : cleanPrefixes) {
            prefixes.add(new OntologyBasePrefix(acronym, "http://purl.obolibrary.org/obo/" + bp + "_",
                RankingSignalKinds.PREFIX_SOURCE_OBO_DASHBOARD, now));
            prefixes.add(new OntologyBasePrefix(acronym, "https://purl.obolibrary.org/obo/" + bp + "_",
                RankingSignalKinds.PREFIX_SOURCE_OBO_DASHBOARD, now));
          }
          if (metrics != null && metrics.isObject()) {
            JsonNode scoreNode = metrics.get("Info: Experimental OBO score");
            if (scoreNode != null && scoreNode.isObject()) {
              addNumberSignal(signals, acronym, RankingSignalKinds.OBO_DASHBOARD_SCORE, scoreNode.get("_dashboard"), now);
              addNumberSignal(signals, acronym, RankingSignalKinds.OBO_IMPACT_SCORE, scoreNode.get("_impact"), now);
            }
            addNumberSignal(signals, acronym, RankingSignalKinds.OBO_IMPORTER_COUNT,
                metrics.get("Info: How many ontologies use it?"), now);
            JsonNode extUses = metrics.get("Info: How many externally documented uses?");
            if (addNumberSignal(signals, acronym, RankingSignalKinds.OBO_EXTERNAL_USES, extUses, now)) {
              dashboardHasExternalUses.add(acronym);
            }
            addNumberSignal(signals, acronym, RankingSignalKinds.OBO_ENTITY_REUSE_PCT,
                metrics.get("Entities: % of entities reused"), now);
          }
        }
      }
    }

    int dashboardSignals = signals.size();

    // 2. Registry metadata (activity_status + fallback external usages count)
    JsonNode regOnts = registryRoot.get("ontologies");
    if (regOnts != null && regOnts.isArray()) {
      for (JsonNode entry : regOnts) {
        String id = text(entry, "id");
        if (id == null || id.isBlank()) {
          continue;
        }
        List<String> acronyms = oboIdToAcronyms.get(id.toLowerCase(Locale.ROOT));
        if (acronyms == null || acronyms.isEmpty()) {
          continue;
        }
        String status = text(entry, "activity_status");
        Double activeVal = mapActivityStatus(status);
        JsonNode usages = entry.get("usages");
        int usageCount = (usages != null && usages.isArray()) ? usages.size() : -1;

        for (String acronym : acronyms) {
          matchedAcronyms.add(acronym);
          if (activeVal != null) {
            signals.add(new OntologySignal(acronym, RankingSignalKinds.AUTHORITY_OBOFOUNDRY,
                RankingSignalKinds.OBO_ACTIVE, "", activeVal, now));
          }
          if (usageCount >= 0 && !dashboardHasExternalUses.contains(acronym)) {
            signals.add(new OntologySignal(acronym, RankingSignalKinds.AUTHORITY_OBOFOUNDRY,
                RankingSignalKinds.OBO_EXTERNAL_USES, "", usageCount, now));
          }
        }
      }
    }

    if (signals.isEmpty() && prefixes.isEmpty()) {
      recordRun(catalog, runId, "empty", 0, startedAt, null);
      return new Result("empty", 0, 0, 0, null);
    }
    // Both inputs must contribute. A smaller set needs review before retiring old evidence.
    record Key(String acronym, String value) {}
    Set<Key> incoming = new LinkedHashSet<>();
    for (var s : signals) {
      incoming.add(new Key(s.acronym(), s.signalKind()));
    }
    Set<Key> bases = new LinkedHashSet<>();
    for (var p : prefixes) {
      bases.add(new Key(p.acronym(), p.prefix()));
    }
    if (dashboardSignals == 0 || signals.size() == dashboardSignals || prefixes.isEmpty()
        || catalog.loadSignals(RankingSignalKinds.AUTHORITY_OBOFOUNDRY, null).stream()
            .anyMatch(s -> !incoming.contains(new Key(s.acronym(), s.signalKind())))
        || catalog.loadBasePrefixes(RankingSignalKinds.PREFIX_SOURCE_OBO_DASHBOARD).stream()
            .anyMatch(p -> !bases.contains(new Key(p.acronym(), p.prefix())))) {
      recordRun(catalog, runId, "partial", 0, startedAt, "IncompleteOboCoverage");
      return new Result("partial", matchedAcronyms.size(), 0, 0, "IncompleteOboCoverage");
    }
    catalog.upsertSignals(signals);
    catalog.replaceBasePrefixes(RankingSignalKinds.PREFIX_SOURCE_OBO_DASHBOARD, prefixes);
    String status = "ok";
    recordRun(catalog, runId, status, signals.size(), startedAt, null);
    return new Result(status, matchedAcronyms.size(), signals.size(), prefixes.size(), null);
  }

  private JsonNode fetchJson(String url) throws FetchFailure {
    RankingHttpFetcher.Response resp;
    try {
      resp = fetcher.get(URI.create(url), Map.of());
    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw new FetchFailure(e.getClass().getSimpleName());
    }
    if (resp.statusCode() != 200) {
      throw new FetchFailure("HTTP_" + resp.statusCode());
    }
    try {
      JsonNode root = JSON.readTree(resp.body());
      if (root == null || !root.isObject()) {
        throw new FetchFailure("InvalidJsonRoot");
      }
      return root;
    } catch (FetchFailure f) {
      throw f;
    } catch (Exception e) {
      throw new FetchFailure(e.getClass().getSimpleName());
    }
  }

  private static Map<String, List<String>> indexCatalogByOboId(List<OntologyRankingMetadata> rows) {
    Map<String, List<String>> map = new HashMap<>();
    for (OntologyRankingMetadata row : rows) {
      String acr = row.acronym();
      String iri = row.iri();
      // Catalog rows without a canonical IRI still match by lowercase acronym.
      String key = acr.toLowerCase(Locale.ROOT);
      if (iri != null && OntologyIri.isOboOwner(acr, iri)) {
        key = OntologyIri.oboId(iri).orElse(key);
      }
      map.computeIfAbsent(key, k -> new ArrayList<>()).add(acr);
    }
    return map;
  }

  private static boolean addNumberSignal(List<OntologySignal> out, String acronym, String kind,
      @Nullable JsonNode node, String fetchedAt) {
    if (node == null || !node.isNumber()) {
      return false;
    }
    double v = node.asDouble();
    if (!Double.isFinite(v) || v < 0) {
      return false;
    }
    out.add(new OntologySignal(acronym, RankingSignalKinds.AUTHORITY_OBOFOUNDRY, kind, "", v, fetchedAt));
    return true;
  }

  private static @Nullable Double mapActivityStatus(@Nullable String status) {
    if (status == null) {
      return null;
    }
    return switch (status.toLowerCase(Locale.ROOT)) {
      case "active" -> 1.0;
      case "orphaned" -> 0.5;
      case "inactive", "obsolete" -> 0.0;
      default -> null;
    };
  }

  private static @Nullable String text(JsonNode node, String field) {
    JsonNode v = node.get(field);
    return (v != null && v.isTextual()) ? v.asText() : null;
  }

  private static void recordRun(CatalogStore catalog, String id, String status, int rowsWritten,
      String startedAt, @Nullable String errorType) throws SQLException {
    catalog.recordSignalFetchRun(new SignalFetchRun(id, RankingSignalKinds.AUTHORITY_OBOFOUNDRY,
        COLLECTOR_NAME, status, rowsWritten, startedAt, Instant.now().toString(), errorType));
  }

  private static final class FetchFailure extends Exception {
    final String errorType;

    FetchFailure(String errorType) {
      this.errorType = errorType;
    }
  }
}
