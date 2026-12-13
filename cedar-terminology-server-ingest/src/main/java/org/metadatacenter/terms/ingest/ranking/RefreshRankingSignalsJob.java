package org.metadatacenter.terms.ingest.ranking;

import org.metadatacenter.terms.ingest.ranking.OntologyPriorCalculator.MonthlyNormMode;
import org.metadatacenter.terms.ingest.ranking.OntologyPriorCalculator.RankingWeights;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.CatalogStore.OntologyPrior;
import org.metadatacenter.terms.store.CatalogStore.OntologySignal;
import org.metadatacenter.terms.store.PickerTelemetryStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Standalone CLI to refresh external/local ranking signals and materialize {@code ontology_prior}
 * rows in {@code catalog.sqlite} without touching ontology snapshot content hashes.
 *
 * <p>Usage:
 * <pre>
 *   RefreshRankingSignalsJob --catalog &lt;catalog.sqlite&gt;
 *     [--index &lt;search-index.sqlite&gt;]
 *     [--bioportal-url https://data.bioontology.org] [--bioportal-key &lt;key&gt;]
 *     [--bioportal-status] [--obo]
 *     [--snapshot-stats]
 *     [--cedar-usage-tsv &lt;path&gt;]
 *     [--compute-priors]
 *     [--monthly-mode p99_log|percentile]
 *     [--inherit-visits]
 * </pre>
 */
public final class RefreshRankingSignalsJob {

  public static void main(String[] args) throws Exception {
    Path catalogPath = null;
    Path indexPath = null;
    String bioportalUrl = null;
    String bioportalKey = null;
    boolean fetchStatus = false;
    boolean fetchObo = false;
    boolean extractSnapshotStats = false;
    Path cedarUsageTsv = null;
    Path telemetryDb = null;
    boolean computePriors = false;
    MonthlyNormMode monthlyMode = MonthlyNormMode.P99_LOG;
    boolean inheritVisits = false;
    double stalenessFloor = RankingWeights.defaults().stalenessFloor();

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--catalog" -> catalogPath = Path.of(args[++i]);
        case "--index" -> indexPath = Path.of(args[++i]);
        case "--bioportal-url" -> bioportalUrl = args[++i];
        case "--bioportal-key" -> bioportalKey = args[++i];
        case "--bioportal-status" -> fetchStatus = true;
        case "--obo" -> fetchObo = true;
        case "--snapshot-stats" -> extractSnapshotStats = true;
        case "--cedar-usage-tsv" -> cedarUsageTsv = Path.of(args[++i]);
        case "--telemetry-db" -> telemetryDb = Path.of(args[++i]);
        case "--compute-priors" -> computePriors = true;
        case "--monthly-mode" -> monthlyMode = MonthlyNormMode.valueOf(args[++i].toUpperCase(Locale.ROOT));
        case "--inherit-visits" -> inheritVisits = true;
        case "--staleness-floor" -> stalenessFloor = Double.parseDouble(args[++i]);
        default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
      }
    }
    if (catalogPath == null) {
      throw new IllegalArgumentException("--catalog <path> is required");
    }

    if ("https://data.bioontology.org".equals(bioportalUrl) && bioportalKey == null) {
      bioportalKey = System.getenv("BIOPORTAL_API_KEY");
    }
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();

      if (bioportalUrl != null) {
        var r = new OntoPortalAnalyticsCollector().collect(catalog,
            RankingSignalKinds.AUTHORITY_BIOPORTAL, bioportalUrl, bioportalKey);
        System.out.printf("bioportal analytics: status=%s matched=%d rows=%d error=%s%n",
            r.status(), r.matchedOntologies(), r.rowsWritten(), r.errorType());
        checkFetch(catalog, RankingSignalKinds.AUTHORITY_BIOPORTAL, r.status());
      }

      if (fetchStatus) {
        String key = System.getenv("BIOPORTAL_API_KEY");
        if (key == null || key.isBlank()) key = System.getenv("CEDAR_BIOPORTAL_API_KEY");
        if (key == null || key.isBlank()) throw new IllegalArgumentException("Missing BioPortal credential");
        var r = new BioPortalStatusCollector(RankingHttpFetcher.client(java.net.http.HttpClient.Redirect.NEVER))
            .collect(catalog, key);
        System.out.printf("bioportal publisher status: status=%s observed=%d retired=%d unknown=%d%n",
            r.status(), r.observed(), r.retired(), r.unknown());
        checkFetch(catalog, RankingSignalKinds.AUTHORITY_BIOPORTAL, r.status());
      }

      if (fetchObo) {
        var r = new OboDashboardCollector().collect(catalog);
        System.out.printf("obo dashboard: status=%s matched=%d signals=%d prefixes=%d error=%s%n",
            r.status(), r.matchedOntologies(), r.signalsWritten(), r.prefixesWritten(), r.errorType());
        checkFetch(catalog, RankingSignalKinds.AUTHORITY_OBOFOUNDRY, r.status());
      }

      if (extractSnapshotStats) {
        if (indexPath == null) {
          throw new IllegalArgumentException("--index <path> is required when --snapshot-stats is set");
        }
        try (SearchIndexStore index = SearchIndexStore.openForRead(indexPath.toString())) {
          var r = new SnapshotSignalExtractor().extract(catalog, index);
          System.out.printf("snapshot intrinsic: prefixes=%d ontologies=%d terms=%d signals=%d%n",
              r.prefixesWritten(), r.ontologiesScanned(), r.termsScanned(), r.signalsWritten());
        }
      }

      if (cedarUsageTsv != null) {
        int rows = importCedarUsageTsv(catalog, cedarUsageTsv);
        System.out.printf("cedar usage import (weight 0): signals=%d%n", rows);
      }

      if (telemetryDb != null) {
        int rows = importPickerTelemetry(catalog, telemetryDb);
        System.out.printf("cedar picker telemetry rollup (weight 0): signals=%d%n", rows);
      }

      if (computePriors) {
        RankingWeights base = RankingWeights.defaults();
        RankingWeights weights = new RankingWeights(
            base.adoptionWeight(), base.oboBonusBlend(), base.hygieneWeight(), base.cedarWeight(),
            base.retiredMultiplier(), stalenessFloor, base.missingAdoptionNeutral(), base.minMonthShareOfMedian(),
            base.trailingMonths(), base.definitionSmoothingAlpha(),
            monthlyMode, inheritVisits, base.formulaVersion());
        List<OntologyPrior> priors = new OntologyPriorCalculator().compute(
            catalog.listOntologyRankingMetadata(), catalog.loadSignals(null, null), weights);
        catalog.upsertPriors(priors);
        System.out.printf("computed priors: count=%d mode=%s stalenessFloor=%.2f inheritVisits=%s%n",
            priors.size(), monthlyMode, stalenessFloor, inheritVisits);
      }
    }
  }

  static void checkFetch(CatalogStore catalog, String authority, String status) throws SQLException {
    if (!"ok".equals(status)) {
      String latest = catalog.loadSignals(authority, null).stream()
          .map(OntologySignal::fetchedAt).max(String::compareTo).orElse("never");
      throw new IllegalStateException(authority + " refresh " + status
          + ", latest retained fetch (UTC)=" + latest + ". Discard this candidate.");
    }
  }

  /**
   * Imports tab-separated {@code acronym\ttemplate_count\tauthor_count} rows into
   * {@code ontology_signal} under {@code authority = 'cedar'}. Unknown acronyms are skipped.
   */
  public static int importCedarUsageTsv(CatalogStore catalog, Path tsvPath) throws IOException, SQLException {
    Set<String> known = new HashSet<>();
    for (var m : catalog.listOntologyRankingMetadata()) {
      known.add(m.acronym());
    }
    String now = Instant.now().toString();
    List<OntologySignal> out = new ArrayList<>();
    for (String line : Files.readAllLines(tsvPath)) {
      String trimmed = line.trim();
      if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("acronym\t")) {
        continue;
      }
      String[] parts = trimmed.split("\t");
      if (parts.length < 3) {
        continue;
      }
      String acr = parts[0].trim();
      if (!known.contains(acr)) {
        continue;
      }
      double templates = Double.parseDouble(parts[1].trim());
      double authors = Double.parseDouble(parts[2].trim());
      out.add(new OntologySignal(acr, RankingSignalKinds.AUTHORITY_CEDAR,
          RankingSignalKinds.CEDAR_TEMPLATE_COUNT, "", templates, now));
      out.add(new OntologySignal(acr, RankingSignalKinds.AUTHORITY_CEDAR,
          RankingSignalKinds.CEDAR_AUTHOR_COUNT, "", authors, now));
    }
    catalog.upsertSignals(out);
    return out.size();
  }

  /**
   * Rolls up deduplicated non-narrowed monthly picker selections from {@code telemetry.sqlite} into
   * {@code ontology_signal} under {@code authority = 'cedar'}, {@code signal_kind = 'cedar_pick_count'}.
   */
  public static int importPickerTelemetry(CatalogStore catalog, Path telemetryPath) throws SQLException {
    Set<String> known = new HashSet<>();
    for (var m : catalog.listOntologyRankingMetadata()) {
      known.add(m.acronym());
    }
    String now = Instant.now().toString();
    List<OntologySignal> out = new ArrayList<>();
    try (PickerTelemetryStore telemetry = PickerTelemetryStore.openFile(telemetryPath.toString())) {
      telemetry.initSchema();
      for (var row : telemetry.monthlyPickCounts()) {
        if (!known.contains(row.acronym())) {
          continue;
        }
        out.add(new OntologySignal(row.acronym(), RankingSignalKinds.AUTHORITY_CEDAR,
            RankingSignalKinds.CEDAR_PICK_COUNT, row.period(), row.picks(), now));
      }
    }
    catalog.upsertSignals(out);
    return out.size();
  }

  private RefreshRankingSignalsJob() {}
}
