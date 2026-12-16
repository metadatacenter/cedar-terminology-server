package org.metadatacenter.terms.ingest.ranking;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.ingest.ranking.OntologyPriorCalculator.MonthlyNormMode;
import org.metadatacenter.terms.ingest.ranking.OntologyPriorCalculator.RankingWeights;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.DefiningOntologyMatcher;
import org.metadatacenter.terms.store.CatalogStore.OntologyInfo;
import org.metadatacenter.terms.store.CatalogStore.OntologyPrior;
import org.metadatacenter.terms.store.CatalogStore.OntologySignal;
import org.metadatacenter.terms.store.CatalogStore.SnapshotInfo;
import org.metadatacenter.terms.store.CatalogStore.SnapshotProvenance;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedTerm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RankingIngestTest {

  private static SnapshotInfo snap(String acr, String ver, int classes) {
    return new SnapshotInfo(ver, acr, "1.0", "2026-01-01", "2026-01-02T00:00:00Z",
        "OWL", "subsumption", classes, classes, "/tmp/" + acr + ".sqlite", ver, "open");
  }

  @Test
  public void reviewedOwnershipRequiresNamespaceAndRespectsSharedSchemes() {
    String sio = "http://semanticscience.org/resource/";
    String obo = "http://purl.obolibrary.org/obo/";
    assertEquals(sio + "SIO_", SnapshotSignalExtractor.reviewedPrefix("SIO", sio));
    assertEquals(sio + "CHEMINF_", SnapshotSignalExtractor.reviewedPrefix("CHEMINF", sio));
    assertEquals("", SnapshotSignalExtractor.reviewedPrefix("SIO", "https://example.org/"));
    assertEquals(obo + "APOLLO_SV_", SnapshotSignalExtractor.reviewedPrefix("APOLLO-SV", obo + "APOLLO_"));
    assertEquals("", SnapshotSignalExtractor.reviewedPrefix("GFF-M4M", "http://purl.org/m4m/"));
    String gdmt = DefiningOntologyMatcher.GDMT_SCHEME;
    var prefixes = Map.of("FDC-GDMT", Set.of(SnapshotSignalExtractor.reviewedPrefix("FDC-GDMT", gdmt)));
    assertTrue(DefiningOntologyMatcher.isDefining("FDC-GDMT", gdmt + "Distributor", prefixes));
    assertFalse(DefiningOntologyMatcher.isDefining("FDC-GDMT", gdmt, prefixes));
    assertFalse(DefiningOntologyMatcher.isImported("OPD-NAMBOBI", gdmt + "Noma", prefixes));
  }

  @Test
  public void publisherStatusIsScopedRetainedAndReversible() throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      for (String a : List.of("ONE", "TWO", "OTHER")) {
        catalog.upsertOntology(new OntologyInfo(a, a, null, "OWL"));
        catalog.addSnapshot(snap(a, "v1", 20),
            new SnapshotProvenance(a.equals("OTHER") ? "obofoundry" : "bioportal", 1, null));
        catalog.setTag(a, CatalogStore.TAG_LATEST, "v1");
      }
      String payload = """
          [{"@id":"https://data.bioontology.org/ontologies/ONE/submissions/2","submissionId":2,"status":"retired"},
           {"@id":"https://data.bioontology.org/ontologies/TWO/submissions/2","submissionId":2,"status":"beta"},
           {"@id":"https://data.bioontology.org/ontologies/OTHER/submissions/2","submissionId":2,"status":"retired"}]
          """;
      var collector = new BioPortalStatusCollector((uri, headers) -> {
        assertEquals("data.bioontology.org", uri.getHost());
        assertEquals("apikey token=test", headers.get("Authorization"));
        return new RankingHttpFetcher.Response(200, payload);
      });
      var ok = collector.collect(catalog, "test");
      assertEquals(1, ok.retired());
      assertEquals(2, ok.observed());
      var saved = catalog.loadSignals("bioportal", null);
      assertEquals(4, saved.size());
      assertFalse(saved.stream().anyMatch(s -> s.acronym().equals("OTHER")));
      for (String bad : List.of("[]", "invalid", payload.replace("beta", "unconfirmed"),
          payload.replace("TWO", "ONE"), payload.replace("/2", "/1").replace(":2,", ":1,"))) {
        var broken = new BioPortalStatusCollector((u, h) -> new RankingHttpFetcher.Response(200, bad));
        assertFalse(broken.collect(catalog, "test").status().equals("ok"));
        assertEquals(saved, catalog.loadSignals("bioportal", null));
      }
      var stable = new BioPortalStatusCollector((u, h) ->
          new RankingHttpFetcher.Response(200, payload.replace("beta", "Published document, stable release")));
      assertEquals(2, stable.collect(catalog, "test").observed());
      assertEquals(0.0, catalog.loadSignals("bioportal", "portal_retired").stream()
          .filter(s -> s.acronym().equals("TWO")).findFirst().orElseThrow().value());
      var active = new BioPortalStatusCollector((u, h) ->
          new RankingHttpFetcher.Response(200, payload.replace("retired", "production")));
      assertEquals(0, active.collect(catalog, "test").retired());
      assertTrue(catalog.loadSignals("bioportal", "portal_retired").stream().allMatch(s -> s.value() == 0));
      assertEquals("v1", catalog.resolveLatest("ONE").orElseThrow().versionId());
    }
  }

  @Test
  public void ontoPortalCollectorParsesMonthlyVisitsAndFailsSoft() throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      catalog.upsertOntology(new OntologyInfo("NCIT", "NCI Thesaurus", null, "OWL"));
      catalog.upsertOntology(new OntologyInfo("DOID", "Disease Ontology", null, "OWL"));

      String payload = """
          {
            "NCIT": {"2014": {"1": 777}, "2026": {"1": 1000, "10": 5000, "bad": 10, "11": -5}},
            "DOID": {"2026": {"1": 200, "10": 400}},
            "UNKNOWN": {"2026": {"1": 9999}}
          }""";
      var okCollector = new OntoPortalAnalyticsCollector((uri, headers) -> {
        assertEquals("https://data.bioontology.org/analytics", uri.toString());
        assertEquals("apikey token=secret-key", headers.get("Authorization"));
        return new RankingHttpFetcher.Response(200, payload);
      });

      var res = okCollector.collect(catalog, "bioportal", "https://data.bioontology.org/", "secret-key");
      assertEquals("ok", res.status());
      assertEquals(2, res.matchedOntologies());
      assertEquals(4, res.rowsWritten());
      assertNull(res.errorType());

      List<OntologySignal> stored = catalog.loadSignals("bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY);
      assertEquals(4, stored.size());
      assertEquals("2026-01", stored.get(0).period());

      var partial = new OntoPortalAnalyticsCollector((uri, h) ->
          new RankingHttpFetcher.Response(200, "{\"NCIT\":{\"2026\":{\"1\":4}}}"), 0);
      var loss = partial.collect(catalog, "bioportal", "https://example.test", null);
      assertEquals("partial", loss.status());
      assertEquals(0, loss.rowsWritten());
      assertEquals(stored, catalog.loadSignals("bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY));
      var ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
          () -> RefreshRankingSignalsJob.checkFetch(catalog, "bioportal", loss.status()));
      assertTrue(java.util.Objects.requireNonNull(ex.getMessage()).contains(stored.get(0).fetchedAt()));

      // HTTP error retains prior rows and records error code only.
      var errCollector = new OntoPortalAnalyticsCollector((uri, h) -> new RankingHttpFetcher.Response(401, "nope"));
      var errRes = errCollector.collect(catalog, "bioportal", "https://data.bioontology.org", null);
      assertEquals("error", errRes.status());
      assertEquals("HTTP_401", errRes.errorType());
      assertEquals(4, catalog.loadSignals("bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY).size());

      // Empty JSON object -> status "empty"
      var emptyCollector = new OntoPortalAnalyticsCollector((uri, h) -> new RankingHttpFetcher.Response(200, "{}"));
      assertEquals("empty", emptyCollector.collect(catalog, "agroportal", "https://data.agroportal.eu", null).status());

      // Network exception -> status "error" with exception simple name
      var ioCollector = new OntoPortalAnalyticsCollector((uri, h) -> { throw new IOException("boom"); });
      var ioRes = ioCollector.collect(catalog, "ecoportal", "https://data.ecoportal.lifewatch.eu", null);
      assertEquals("error", ioRes.status());
      assertEquals("IOException", ioRes.errorType());
    }
  }

  @Test
  public void oboDashboardCollectorExtractsSignalsAndBasePrefixes() throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      catalog.upsertOntology(new OntologyInfo("DOID", "Disease Ontology", null, "OWL"));
      catalog.setOntologyIri("DOID", "http://purl.obolibrary.org/obo/doid", "http://purl.obolibrary.org/obo/DOID_");
      catalog.upsertOntology(new OntologyInfo("OLDONT", "Old OBO", null, "OWL"));

      String registryJson = """
          {"ontologies": [
            {"id": "doid", "activity_status": "active", "usages": [{"user": "u1"}, {"user": "u2"}]},
            {"id": "oldont", "activity_status": "inactive", "usages": [{"user": "u1"}]}
          ]}""";
      String dashboardJson = """
          {"ontologies": [
            {
              "namespace": "doid",
              "base_prefixes": ["DOID", "DOID"],
              "metrics": {
                "Info: Experimental OBO score": {"_dashboard": 0.91, "_impact": 0.45},
                "Info: How many ontologies use it?": 42,
                "Info: How many externally documented uses?": 6,
                "Entities: % of entities reused": 12.5
              }
            }
          ]}""";

      var collector = new OboDashboardCollector((uri, h) -> {
        if (uri.toString().contains("registry")) {
          return new RankingHttpFetcher.Response(200, registryJson);
        }
        return new RankingHttpFetcher.Response(200, dashboardJson);
      });

      var res = collector.collect(catalog, "https://example.test/registry", "https://example.test/dashboard");
      assertEquals("ok", res.status());
      assertEquals(2, res.matchedOntologies());
      assertEquals(2, res.prefixesWritten()); // http + https for deduplicated DOID
      var snap = catalog.loadRankingSnapshot();
      assertEquals(Set.of("http://purl.obolibrary.org/obo/DOID_", "https://purl.obolibrary.org/obo/DOID_"),
          snap.basePrefixes().get("DOID"));

      // Dashboard external uses (6) wins over registry fallback (2) for DOID; OLDONT gets fallback (1) + active=0.0
      var signals = catalog.loadSignals("obofoundry", null);
      assertTrue(signals.stream().anyMatch(s -> s.acronym().equals("DOID")
          && s.signalKind().equals(RankingSignalKinds.OBO_EXTERNAL_USES) && s.value() == 6.0));
      assertTrue(signals.stream().anyMatch(s -> s.acronym().equals("OLDONT")
          && s.signalKind().equals(RankingSignalKinds.OBO_ACTIVE) && s.value() == 0.0));
      assertTrue(signals.stream().anyMatch(s -> s.acronym().equals("OLDONT")
          && s.signalKind().equals(RankingSignalKinds.OBO_EXTERNAL_USES) && s.value() == 1.0));

      for (String response : List.of("{}", registryJson, dashboardJson.replace("DOID", "ALT"))) {
        var incomplete = new OboDashboardCollector((uri, h) ->
            new RankingHttpFetcher.Response(200, response));
        var rejected = incomplete.collect(catalog);
        assertEquals(response.equals("{}") ? "empty" : "partial", rejected.status());
        assertEquals(0, rejected.signalsWritten());
        assertEquals(snap.basePrefixes(), catalog.loadRankingSnapshot().basePrefixes());
        assertEquals(signals, catalog.loadSignals("obofoundry", null));
      }
      var failing = new OboDashboardCollector((uri, h) -> new RankingHttpFetcher.Response(503, ""));
      assertEquals("HTTP_503", failing.collect(catalog).errorType());
    }
  }

  @Test
  public void snapshotSignalExtractorComputesNativeCountsAndCrossOntologyImporters(@TempDir Path dir) throws Exception {
    Path catPath = dir.resolve("catalog.sqlite");
    Path idxPath = dir.resolve("index.sqlite");

    try (CatalogStore catalog = CatalogStore.openFile(catPath.toString());
         SearchIndexStore index = SearchIndexStore.openFile(idxPath.toString())) {
      catalog.initSchema();
      index.initSchema();

      catalog.upsertOntology(new OntologyInfo("DOID", "Disease Ontology", null, "OWL"));
      catalog.setOntologyIri("DOID", "http://purl.obolibrary.org/obo/doid", "http://purl.obolibrary.org/obo/DOID_");
      catalog.upsertOntology(new OntologyInfo("GENEPIO", "Genomic Epidemiology", null, "OWL"));
      catalog.setOntologyIri("GENEPIO", "http://purl.obolibrary.org/obo/genepio", "http://purl.obolibrary.org/obo/GENEPIO_");
      catalog.upsertOntology(new OntologyInfo("BAD", "Placeholder", null, "OWL"));
      catalog.setOntologyIri("BAD", "http://webprotege.stanford.edu", "http://webprotege.stanford.edu/");

      index.replaceOntology("DOID", "v1", "2026-12-11T00:00:00Z", List.of(
          new IndexedTerm("DOID", "http://purl.obolibrary.org/obo/DOID_4", "disease", false, null, false, 0, null, null, "A disposition"),
          new IndexedTerm("DOID", "http://purl.obolibrary.org/obo/DOID_9", "old disease", true, null, false, 0, null, null, null)),
          Map.of());
      index.replaceOntology("GENEPIO", "v1", "2026-12-11T00:00:00Z", List.of(
          new IndexedTerm("GENEPIO", "http://purl.obolibrary.org/obo/GENEPIO_1", "own term", false, null, false, 0, null, null, null),
          new IndexedTerm("GENEPIO", "http://purl.obolibrary.org/obo/DOID_4", "disease", false, null, false, 0, null, null, null)),
          Map.of());
      index.replaceOntology("BAD", "v1", "2026-12-11T00:00:00Z", List.of(
          new IndexedTerm("BAD", "http://webprotege.stanford.edu/R1", "draft", false, null, false, 0, null, null, null)),
          Map.of());

      var res = new SnapshotSignalExtractor().extract(catalog, index);
      assertEquals(2, res.prefixesWritten()); // DOID and GENEPIO, NOT placeholder BAD
      assertEquals(3, res.ontologiesScanned());
      assertEquals(5, res.termsScanned());

      var local = catalog.loadSignals("local", null);
      assertTrue(local.stream().anyMatch(s -> s.acronym().equals("DOID")
          && s.signalKind().equals(RankingSignalKinds.SNAPSHOT_NATIVE_COUNT) && s.value() == 1.0));
      assertTrue(local.stream().anyMatch(s -> s.acronym().equals("DOID")
          && s.signalKind().equals(RankingSignalKinds.SNAPSHOT_CROSS_ONTOLOGY_IMPORTERS) && s.value() == 1.0));
      assertTrue(local.stream().anyMatch(s -> s.acronym().equals("GENEPIO")
          && s.signalKind().equals(RankingSignalKinds.SNAPSHOT_NATIVE_COUNT) && s.value() == 1.0));
    }
  }

  @Test
  public void rankingTreatsMissingSignalsAsAbsentAndKeepsVisitsWithTheirOntology() throws Exception {
    try (var catalog = CatalogStore.openInMemory(); var index = SearchIndexStore.openInMemory()) {
      catalog.initSchema();
      index.initSchema();
      String ts = "2026-12-11T00:00:00Z";
      for (String acr : List.of("DASH", "IMPORT", "USAGE", "BOTH")) {
        catalog.upsertOntology(new OntologyInfo(acr, acr, null, "OWL"));
      }
      index.replaceOntology("DASH", "v1", ts, List.of(
          new IndexedTerm("DASH", "urn:d", "term", false, null, false, 0, null, null, null)), Map.of());
      var result = new SnapshotSignalExtractor().extract(catalog, index);
      assertEquals(0, result.prefixesWritten());
      assertEquals(1, result.termsScanned());

      List<OntologySignal> signals = List.of(
          new OntologySignal("DASH", "obofoundry", RankingSignalKinds.OBO_DASHBOARD_SCORE, "", 0.6, ts),
          new OntologySignal("IMPORT", "obofoundry", RankingSignalKinds.OBO_IMPORTER_COUNT, "", 8, ts),
          new OntologySignal("USAGE", "obofoundry", RankingSignalKinds.OBO_EXTERNAL_USES, "", 8, ts),
          new OntologySignal("BOTH", "obofoundry", RankingSignalKinds.OBO_DASHBOARD_SCORE, "", 0.4, ts),
          new OntologySignal("BOTH", "obofoundry", RankingSignalKinds.OBO_EXTERNAL_USES, "", 8, ts),
          new OntologySignal("DASH", "local", RankingSignalKinds.SNAPSHOT_NATIVE_COUNT, "", 9, ts),
          new OntologySignal("IMPORT", "local", RankingSignalKinds.SNAPSHOT_NATIVE_COUNT, "", 99, ts),
          new OntologySignal("USAGE", "local", RankingSignalKinds.SNAPSHOT_NATIVE_COUNT, "", 999, ts),
          new OntologySignal("USAGE", "portal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-11", 999, ts),
          new OntologySignal("DASH", "portal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-11", 9, ts),
          new OntologySignal("IMPORT", "portal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-11", 999, ts));
      var priors = new OntologyPriorCalculator().compute(catalog.listOntologyRankingMetadata(),
          signals, RankingWeights.defaults(), YearMonth.of(2026, 12), ts);
      var json = new com.fasterxml.jackson.databind.ObjectMapper();
      var parts = json.createObjectNode();
      for (var prior : priors) parts.set(prior.acronym(), json.readTree(prior.componentsJson()));
      assertEquals(0.6, parts.required("DASH").required("obo").asDouble());
      assertEquals(1.0, parts.required("IMPORT").required("obo").asDouble());
      assertFalse(parts.required("USAGE").has("obo"));
      assertEquals(0.7, parts.required("BOTH").required("obo").asDouble());
      // log10(1 + size) = [1,2,3], log10(1 + visits) = [1,3,3].
      assertEquals(-0.333, parts.required("DASH").required("sizeResidual").asDouble());
      assertEquals(0.667, parts.required("IMPORT").required("sizeResidual").asDouble());
      assertEquals(-0.333, parts.required("USAGE").required("sizeResidual").asDouble());
      assertFalse(parts.required("BOTH").has("sizeResidual"));
    }
  }

  @Test
  public void priorCalculatorHandlesOutagesPartialMonthsRetirementInheritanceAndZeroCedarWeight(@TempDir Path dir)
      throws Exception {
    try (CatalogStore catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      catalog.upsertOntology(new OntologyInfo("NCIT", "NCI Thesaurus", null, "OWL"));
      catalog.upsertOntology(new OntologyInfo("DOID", "Disease Ontology", null, "OWL"));
      catalog.upsertOntology(new OntologyInfo("DOID_MIRROR", "Disease Ontology Mirror", null, "OWL"));
      catalog.upsertOntology(new OntologyInfo("NDFRT", "Retired Drugs", null, "OWL"));
      catalog.upsertOntology(new OntologyInfo("LOCALONLY", "Local Vocab", null, "OWL"));

      catalog.setOntologyIri("DOID", "http://purl.obolibrary.org/obo/doid", "http://purl.obolibrary.org/obo/DOID_");
      catalog.setOntologyIri("DOID_MIRROR", "http://purl.obolibrary.org/obo/doid", "http://purl.obolibrary.org/obo/DOID_");

      catalog.addSnapshot(snap("NCIT", "v1", 200000), new SnapshotProvenance("bioportal", 1, null));
      catalog.setTag("NCIT", CatalogStore.TAG_LATEST, "v1");
      catalog.addSnapshot(snap("DOID", "v1", 19000), new SnapshotProvenance("bioportal", 1, null));
      catalog.setTag("DOID", CatalogStore.TAG_LATEST, "v1");
      catalog.addSnapshot(snap("DOID_MIRROR", "v1", 19000), new SnapshotProvenance("obofoundry", null, null));
      catalog.setTag("DOID_MIRROR", CatalogStore.TAG_LATEST, "v1");
      catalog.addSnapshot(snap("NDFRT", "v1", 40000), new SnapshotProvenance("bioportal", 1, null));
      catalog.setTag("NDFRT", CatalogStore.TAG_LATEST, "v1");
      catalog.addSnapshot(snap("LOCALONLY", "v1", 500), new SnapshotProvenance("url", null, null));
      catalog.setTag("LOCALONLY", CatalogStore.TAG_LATEST, "v1");

      String ts = "2026-12-11T00:00:00Z";
      List<OntologySignal> signals = List.of(
          // 2 normal months (2026-10, 2026-11), 1 outage month (2026-09), 1 partial current month (2026-12)
          new OntologySignal("NCIT", "bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-09", 10, ts),
          new OntologySignal("NCIT", "bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-10", 100000, ts),
          new OntologySignal("NCIT", "bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-11", 120000, ts),
          new OntologySignal("NCIT", "bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-12", 5, ts),
          new OntologySignal("DOID", "bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-09", 1, ts),
          new OntologySignal("DOID", "bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-10", 10000, ts),
          new OntologySignal("DOID", "bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-11", 12000, ts),
          new OntologySignal("NDFRT", "bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-10", 150000, ts),
          new OntologySignal("NDFRT", "bioportal", RankingSignalKinds.PORTAL_VISITS_MONTHLY, "2026-11", 160000, ts),
          new OntologySignal("NDFRT", "bioportal", RankingSignalKinds.PORTAL_RETIRED, "", 1.0, ts),
          new OntologySignal("DOID", "obofoundry", RankingSignalKinds.OBO_DASHBOARD_SCORE, "", 0.90, ts),
          new OntologySignal("DOID", "obofoundry", RankingSignalKinds.OBO_IMPORTER_COUNT, "", 40, ts),
          new OntologySignal("DOID", "obofoundry", RankingSignalKinds.OBO_EXTERNAL_USES, "", 8, ts),
          new OntologySignal("LOCALONLY", "local", RankingSignalKinds.SNAPSHOT_CLASS_COUNT, "", 500, ts),
          new OntologySignal("LOCALONLY", "local", RankingSignalKinds.SNAPSHOT_NON_OBSOLETE_COUNT, "", 500, ts),
          new OntologySignal("LOCALONLY", "local", RankingSignalKinds.SNAPSHOT_NATIVE_COUNT, "", 500, ts),
          new OntologySignal("LOCALONLY", "local", RankingSignalKinds.SNAPSHOT_NATIVE_DEF_COUNT, "", 500, ts)
      );
      catalog.upsertSignals(signals);

      // Import CEDAR usage TSV (weight 0 by default)
      Path tsv = dir.resolve("cedar-usage.tsv");
      Files.writeString(tsv, "acronym\ttemplates\tauthors\nDOID\t183\t49\nNCIT\t647\t185\nMISSING\t10\t2\n");
      assertEquals(4, RefreshRankingSignalsJob.importCedarUsageTsv(catalog, tsv));

      // Roll up picker telemetry DB (weight 0 by default)
      Path telDb = dir.resolve("telemetry.sqlite");
      try (var tel = org.metadatacenter.terms.store.PickerTelemetryStore.openFile(telDb.toString())) {
        tel.initSchema();
        tel.recordBatch(List.of(
            new org.metadatacenter.terms.store.PickerTelemetryStore.SelectionEvent(
                ts, "2026-11", "melanoma", "termFold", "bioportal", "DOID",
                "http://purl.obolibrary.org/obo/DOID_1909", true, 0, 10, 0, false, "v1", "s1"),
            new org.metadatacenter.terms.store.PickerTelemetryStore.SelectionEvent(
                ts, "2026-11", "melanoma", "termFold", "bioportal", "UNKNOWN",
                null, null, 0, 10, 0, false, "v1", "s2")));
      }
      assertEquals(1, RefreshRankingSignalsJob.importPickerTelemetry(catalog, telDb));

      var calc = new OntologyPriorCalculator();
      var defaults = RankingWeights.defaults();
      List<OntologyPrior> p99 = calc.compute(catalog.listOntologyRankingMetadata(),
          catalog.loadSignals(null, null), defaults, YearMonth.of(2026, 12), ts);
      Map<String, OntologyPrior> byAcr = new java.util.HashMap<>();
      for (var p : p99) byAcr.put(p.acronym(), p);

      assertTrue(requireNonNull(byAcr.get("NCIT")).priorScore() > requireNonNull(byAcr.get("NDFRT")).priorScore(),
          "Retired NDFRT should drop well below active NCIT");
      assertTrue(byAcr.get("NDFRT").retired());
      assertFalse(byAcr.get("NCIT").retired());
      assertTrue(requireNonNull(byAcr.get("DOID")).componentsJson().contains("\"cedar\":"));
      assertTrue(requireNonNull(byAcr.get("LOCALONLY")).componentsJson().contains("\"adoptionFallback\":true"));
      assertTrue(byAcr.get("LOCALONLY").priorScore() < 0.75,
          "Local-only ontology with 100% defs should be anchored by neutral adoption prior");
      assertFalse(requireNonNull(byAcr.get("DOID_MIRROR")).componentsJson().contains("visitsInheritedFrom"));

      // With inheritVisitsByCanonicalIri = true, DOID_MIRROR inherits DOID's visit score
      RankingWeights withInherit = new RankingWeights(
          defaults.adoptionWeight(), defaults.oboBonusBlend(), defaults.hygieneWeight(), defaults.cedarWeight(),
          defaults.retiredMultiplier(), defaults.stalenessFloor(), defaults.missingAdoptionNeutral(),
          defaults.minMonthShareOfMedian(), defaults.trailingMonths(), defaults.definitionSmoothingAlpha(),
          MonthlyNormMode.PERCENTILE, true, "v1-pct");
      List<OntologyPrior> pct = calc.compute(catalog.listOntologyRankingMetadata(),
          catalog.loadSignals(null, null), withInherit, YearMonth.of(2026, 12), ts);
      OntologyPrior mirror = pct.stream().filter(p -> p.acronym().equals("DOID_MIRROR")).findFirst().orElseThrow();
      assertTrue(mirror.componentsJson().contains("\"visitsInheritedFrom\":\"bioportal:DOID\""));

      // Freshness taper: recent <= 3yr = 1.0, unknown = 1.0, 13+ yr = stalenessFloor
      assertEquals(1.0, OntologyPriorCalculator.computeFreshnessMultiplier(null, java.time.LocalDate.of(2026, 12, 1), 0.75));
      assertEquals(1.0, OntologyPriorCalculator.computeFreshnessMultiplier("2025-01-01", java.time.LocalDate.of(2026, 12, 1), 0.75));
      assertEquals(0.75, OntologyPriorCalculator.computeFreshnessMultiplier("2013-05-08", java.time.LocalDate.of(2026, 12, 1), 0.75), 0.001);
      assertEquals(1.0, OntologyPriorCalculator.computeFreshnessMultiplier("2013-05-08", java.time.LocalDate.of(2026, 12, 1), 1.0));
    }
  }
}
