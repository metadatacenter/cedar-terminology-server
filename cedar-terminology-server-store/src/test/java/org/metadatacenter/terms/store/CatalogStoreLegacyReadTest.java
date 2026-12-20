package org.metadatacenter.terms.store;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.metadatacenter.terms.store.CatalogStoreLegacyFixture.DOID_IRI;
import static org.metadatacenter.terms.store.CatalogStoreLegacyFixture.DOID_NAMESPACE;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore.IngestEvent;
import org.metadatacenter.terms.store.CatalogStore.OntologyInfo;
import org.metadatacenter.terms.store.CatalogStore.SnapshotInfo;

/**
 * Reads a catalog written before {@code source_system} existed, opened read-only without a
 * migration, as a server holding it on a read-only mount does. Every row reads as BioPortal's, and
 * every lookup addressed to another authority finds nothing. A catalog left half migrated, and one
 * holding rows a current catalog would refuse, are read the same way.
 */
class CatalogStoreLegacyReadTest {

  @TempDir Path directory;

  private Path legacy;

  @BeforeEach
  void writeLegacyCatalog() throws Exception {
    legacy = CatalogStoreLegacyFixture.legacyCatalog(directory.resolve("legacy.sqlite"));
  }

  private String stored(String relative) {
    return directory.resolve(relative).normalize().toString();
  }

  private static List<String> versions(List<SnapshotInfo> snapshots) {
    return snapshots.stream().map(SnapshotInfo::versionId).toList();
  }

  @Test
  void tagsVersionsAndDatesResolveAsBioPortalAndNowhereElse() throws Exception {
    byte[] before = Files.readAllBytes(legacy);
    try (CatalogStore catalog = CatalogStore.openForRead(legacy.toString())) {
      assertFalse(catalog.hasSourceSystemSchema());
      assertFalse(catalog.hasSourceSystemSchema());
      assertTrue(catalog.hasOntologySource("DOID"));
      assertFalse(catalog.hasOntologySource("NOPE"));
      assertFalse(catalog.hasOntologySource("agroportal", "DOID"));

      SnapshotInfo latest = catalog.resolveLatest("DOID").orElseThrow();
      assertEquals("v3", latest.versionId());
      assertEquals("bioportal", latest.sourceSystem());
      assertEquals(stored("DOID/v3.sqlite"), latest.filePath());
      assertEquals("v1", catalog.resolve("DOID", "release").orElseThrow().versionId());
      assertTrue(catalog.resolveLatest("agroportal", "DOID").isEmpty());

      assertEquals(Integer.valueOf(12), catalog.resolveVersion("DOID", "v2").orElseThrow().classCount());
      assertTrue(catalog.resolveVersion("DOID", "missing").isEmpty());
      assertTrue(catalog.resolveVersion("agroportal", "DOID", "v2").isEmpty());
      assertEquals("hv1", catalog.getSnapshot("hv1").orElseThrow().versionId());

      assertEquals("v1", catalog.resolveAsOfDate("DOID", "2025-03-01").orElseThrow().versionId());
      assertTrue(catalog.resolveAsOfDate("DOID", "2024-12-31").isEmpty());
      assertTrue(catalog.resolveAsOfDate("agroportal", "DOID", "2025-03-01").isEmpty());

      assertEquals(List.of("v3", "v2"), versions(catalog.resolveByDeclaredVersion("DOID", "2025-06")));
      assertTrue(catalog.resolveByDeclaredVersion("agroportal", "DOID", "2025-06").isEmpty());

      List<SnapshotInfo> history = catalog.listSnapshots("DOID");
      assertEquals(3, history.size());
      assertEquals("v1", history.get(0).versionId());
      assertTrue(catalog.listSnapshots("agroportal", "DOID").isEmpty());

      assertEquals(List.of("v1", "v3"), versions(catalog.listCurrentSnapshots("DOID")));
      assertTrue(catalog.listCurrentSnapshots("agroportal", "DOID").isEmpty());
      assertTrue(catalog.isSuperseded("v2", "DOID"));
      assertFalse(catalog.isSuperseded("v3", "DOID"));
      assertFalse(catalog.isSuperseded("v2", "agroportal", "DOID"));

      assertEquals("v3", catalog.resolveLatestByIri(DOID_IRI).orElseThrow().versionId());
      assertTrue(catalog.resolveLatestByIri("urn:unknown").isEmpty());
    }
    assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(legacy)), "a read open writes nothing");
  }

  @Test
  void inventoriesListEverySnapshotUnderItsBioPortalKey() throws Exception {
    try (CatalogStore catalog = CatalogStore.openForRead(legacy.toString())) {
      assertEquals(List.of(
              new CatalogStore.SnapshotBinding("DOID", "v1", "DOID/v1.sqlite"),
              new CatalogStore.SnapshotBinding("DOID", "v2", "DOID/v2.sqlite"),
              new CatalogStore.SnapshotBinding("DOID", "v3", "DOID/v3.sqlite"),
              new CatalogStore.SnapshotBinding("HUMANDO", "hv1", "HUMANDO/hv1.sqlite")),
          catalog.allSnapshotBindings());

      assertEquals(Map.of("DOID", stored("DOID/v3.sqlite"), "HUMANDO", stored("HUMANDO/hv1.sqlite")),
          catalog.latestSnapshotPaths());
      assertEquals(Set.of(SourceKey.bioPortal("DOID"), SourceKey.bioPortal("HUMANDO")),
          catalog.latestSnapshotPathsByKey().keySet());

      var inventory = catalog.snapshotInventory();
      assertEquals(List.of("DOID", "HUMANDO"), List.copyOf(inventory.keySet()));
      var doid = requireNonNull(inventory.get("DOID"));
      assertEquals(3, doid.size());
      assertEquals("v3", doid.get(0).snapshot().versionId());
      assertTrue(doid.get(0).current());
      assertEquals("obofoundry", doid.get(0).backend());
      assertFalse(doid.get(1).current());
    }
  }

  @Test
  void sourceMetadataReadsFromTheAcronymKeyedTable() throws Exception {
    try (CatalogStore catalog = CatalogStore.openForRead(legacy.toString())) {
      assertEquals("Disease Ontology", catalog.ontologyName("DOID"));
      assertNull(catalog.ontologyName("NOPE"));
      assertNull(catalog.ontologyName("agroportal", "DOID"));

      assertEquals(DOID_IRI, catalog.ontologyIri("DOID").orElseThrow());
      assertTrue(catalog.ontologyIri("VS").isEmpty(), "a source with no derived iri");
      assertTrue(catalog.ontologyIri("NOPE").isEmpty());
      assertTrue(catalog.ontologyIri("agroportal", "DOID").isEmpty());

      assertTrue(catalog.isValueSetCollection("VS"));
      assertFalse(catalog.isValueSetCollection("DOID"));
      assertFalse(catalog.isValueSetCollection("agroportal", "VS"));
      assertEquals(List.of(SourceKey.bioPortal("VS")), catalog.listValueSetCollectionKeys());
      assertEquals(List.of("VS"), catalog.listValueSetCollections());

      assertEquals(SourceKey.bioPortal("DOID"), catalog.sourceKeyForNamespace(DOID_NAMESPACE).orElseThrow());
      assertEquals("DOID", catalog.acronymForNamespace(DOID_NAMESPACE).orElseThrow());
      assertTrue(catalog.sourceKeyForNamespace("urn:none:").isEmpty());

      assertEquals(List.of(SourceKey.bioPortal("DOID"), SourceKey.bioPortal("HUMANDO")),
          catalog.sourceKeysForIri(DOID_IRI));
      List<OntologyInfo> sources = catalog.listSourcesByIri(DOID_IRI);
      assertEquals(List.of("DOID", "HUMANDO"), sources.stream().map(OntologyInfo::acronym).toList());
      assertEquals("http://doid.owl", sources.get(0).sourceIri());
      assertEquals("bioportal", sources.get(0).sourceSystem());
      assertEquals(List.of("DOID", "HUMANDO", "VS"),
          catalog.listOntologies().stream().map(OntologyInfo::acronym).toList());
    }
  }

  @Test
  void snapshotProvenanceEnrichmentAndIdentityReadWithoutSourceColumns() throws Exception {
    try (CatalogStore catalog = CatalogStore.openForRead(legacy.toString())) {
      assertEquals(new CatalogStore.SnapshotProvenance("bioportal", 1, "2025-01-01"),
          catalog.snapshotProvenance("v1", "DOID").orElseThrow());
      assertEquals(new CatalogStore.SnapshotProvenance("obofoundry", null, null),
          catalog.snapshotProvenance("v3", "DOID").orElseThrow());
      assertTrue(catalog.snapshotProvenance("missing", "DOID").isEmpty());
      assertTrue(catalog.snapshotProvenance("v1", "agroportal", "DOID").isEmpty());

      assertEquals("v2", catalog.propertyEnrichment("DOID", "v1").orElseThrow());
      assertTrue(catalog.propertyEnrichment("DOID", "v2").isEmpty());
      assertTrue(catalog.propertyEnrichment("agroportal", "DOID", "v1").isEmpty());

      assertEquals(new CatalogStore.SnapshotIdentity("Original DOID", "urn:original", "urn:original:"),
          catalog.snapshotIdentity("DOID", "v1").orElseThrow());
      assertEquals(new CatalogStore.SnapshotIdentity("Disease Ontology", DOID_IRI, DOID_NAMESPACE),
          catalog.snapshotIdentity("DOID", "v2").orElseThrow(), "an unreviewed version takes the source's identity");
      assertTrue(catalog.snapshotIdentity("DOID", "missing").isEmpty());
      assertTrue(catalog.snapshotIdentity("agroportal", "DOID", "v1").isEmpty());
    }
  }

  @Test
  void indexedReleasesMatchBioPortalTuplesAndApplyReviewedIdentities() throws Exception {
    try (CatalogStore catalog = CatalogStore.openForRead(legacy.toString())) {
      Map<SourceKey, String> requested = new LinkedHashMap<>();
      requested.put(SourceKey.bioPortal("DOID"), "v1");
      requested.put(SourceKey.bioPortal("HUMANDO"), "hv1");
      requested.put(SourceKey.of("agroportal", "DOID"), "v1");
      requested.put(SourceKey.bioPortal("NOPE"), "v1");
      var indexed = catalog.indexedReleasesByKey(requested);
      assertEquals(Set.of(SourceKey.bioPortal("DOID"), SourceKey.bioPortal("HUMANDO")), indexed.keySet());
      var doid = requireNonNull(indexed.get(SourceKey.bioPortal("DOID")));
      assertEquals("Original DOID", doid.name());
      assertEquals("urn:original", doid.iri());
      assertEquals("bioportal", doid.authority());
      assertEquals(2, doid.versionCount());
      assertFalse(doid.superseded());
      var humando = requireNonNull(indexed.get(SourceKey.bioPortal("HUMANDO")));
      assertEquals("Human DO", humando.name());
      assertEquals(DOID_IRI, humando.iri());

      var superseded = requireNonNull(catalog.indexedReleases(Map.of("DOID", "v2")).get("DOID"));
      assertTrue(superseded.superseded());
      assertEquals("Disease Ontology", superseded.name());
    }
    CatalogStoreLegacyFixture.sql(legacy, "DROP TABLE snapshot_identity");
    try (CatalogStore catalog = CatalogStore.openForRead(legacy.toString())) {
      var doid = requireNonNull(catalog.indexedReleases(Map.of("DOID", "v1")).get("DOID"));
      assertEquals("Disease Ontology", doid.name());
      assertEquals(DOID_IRI, doid.iri());
    }
  }

  @Test
  void ingestHistoryAndRetrievalsReadWithoutSourceColumns() throws Exception {
    try (CatalogStore catalog = CatalogStore.openForRead(legacy.toString())) {
      List<IngestEvent> history = catalog.ingestHistory("DOID");
      assertEquals(List.of("e1", "e2", "e3"), history.stream().map(IngestEvent::id).toList());
      IngestEvent first = history.get(0);
      assertEquals("bioportal", first.sourceSystem());
      assertEquals(Integer.valueOf(1), first.submissionId());
      assertEquals(directory.resolve("raw/DOID/v1.owl").toString(), first.rawFilePath());
      IngestEvent failed = history.get(1);
      assertNull(failed.versionId());
      assertNull(failed.submissionId());
      assertEquals("IOException", failed.errorType());
      assertTrue(catalog.ingestHistory("agroportal", "DOID").isEmpty());

      var retrievals = catalog.retrievals();
      assertEquals(List.of("failed", "succeeded"),
          retrievals.stream().map(CatalogStore.Retrieval::status).toList());
      assertEquals(SourceKey.bioPortal("DOID"), retrievals.get(0).sourceKey());
    }
  }

  @Test
  void rankingTablesReadAsBioPortalRows() throws Exception {
    try (CatalogStore catalog = CatalogStore.openForRead(legacy.toString())) {
      var signals = catalog.loadSignals(null, null);
      assertEquals(List.of("views", "snapshot_class_count", "snapshot_native_count"),
          signals.stream().map(CatalogStore.OntologySignal::signalKind).toList());
      var classCount = catalog.loadSignals("local", "snapshot_class_count");
      assertEquals(1, classCount.size());
      assertEquals(100.0, classCount.get(0).value());
      assertEquals(SourceKey.bioPortal("DOID"), classCount.get(0).sourceKey());

      var prefixes = catalog.loadBasePrefixes("obofoundry");
      assertEquals(List.of(new CatalogStore.OntologyBasePrefix("DOID", DOID_NAMESPACE, "obofoundry", "2025-03-01")),
          prefixes);
      assertTrue(catalog.loadBasePrefixes("other").isEmpty());

      var ranking = catalog.loadRankingSnapshot();
      assertEquals(0.7, ranking.priorOf("DOID").orElseThrow().priorScore());
      assertEquals("f1", ranking.formulaVersion());
      assertEquals("2025-03-01", ranking.computedAt());
      assertEquals(Set.of(DOID_NAMESPACE), ranking.basePrefixesOf(SourceKey.bioPortal("DOID")));
      assertEquals(new CatalogStore.OntologySizeStats(100, 80), ranking.sizeStatsOf(SourceKey.bioPortal("DOID")));
      assertEquals(100.0, ranking.averageClassCount());
      assertEquals("2025-03-01", catalog.latestPriorComputedAt().orElseThrow());

      var metadata = catalog.listOntologyRankingMetadata();
      assertEquals(List.of("DOID", "HUMANDO", "VS"),
          metadata.stream().map(CatalogStore.OntologyRankingMetadata::acronym).toList());
      assertEquals(new CatalogStore.OntologyRankingMetadata("DOID", DOID_IRI, DOID_NAMESPACE, "ontology",
          "obofoundry", 12, "2025-06-01"), metadata.get(0));
      assertEquals(SourceKey.bioPortal("DOID"), metadata.get(0).sourceKey());
      var valueSets = metadata.get(2);
      assertEquals(CatalogStore.KIND_VALUE_SET_COLLECTION, valueSets.kind());
      assertNull(valueSets.backend());
      assertNull(valueSets.classCount());
    }
  }

  @Test
  void aHalfMigratedCatalogReadsAnUnscopedIdentityTableForBioPortalOnly() throws Exception {
    Path file = directory.resolve("half.sqlite");
    try (CatalogStore writer = CatalogStore.openFile(file.toString())) {
      writer.initSchema();
      writer.upsertOntology(new OntologyInfo("DOID", "Disease Ontology", null, "OWL"));
      writer.upsertOntology(new OntologyInfo("agroportal", "DOID", "AgroPortal DOID", null, "OWL"));
      for (String version : List.of("v1", "v2")) {
        writer.addSnapshot(new SnapshotInfo(version, "DOID", version, "2025-01-01", "2025-01-02", "OWL",
            "subsumption", 1, 0, "DOID/" + version + ".sqlite", version, "open"));
      }
      writer.addSnapshot(new SnapshotInfo("a1", "DOID", "a1", "2025-01-01", "2025-01-02", "OWL",
          "subsumption", 1, 0, "agroportal/DOID/a1.sqlite", "a1", "open", "agroportal"));
    }
    CatalogStoreLegacyFixture.sql(file, CatalogStoreLegacyFixture.OPTIONAL_SCHEMA.get(0),
        "INSERT INTO snapshot_identity VALUES ('DOID', 'v1', 'Reviewed', 'urn:reviewed', 'urn:reviewed:')");
    try (CatalogStore catalog = CatalogStore.openForRead(file.toString())) {
      assertTrue(catalog.hasSourceSystemSchema());
      assertEquals("Reviewed", catalog.snapshotIdentity("DOID", "v1").orElseThrow().name());
      assertEquals("Disease Ontology", catalog.snapshotIdentity("DOID", "v2").orElseThrow().name());
      assertEquals("AgroPortal DOID", catalog.snapshotIdentity("agroportal", "DOID", "a1").orElseThrow().name());

      var indexed = catalog.indexedReleasesByKey(Map.of(
          SourceKey.bioPortal("DOID"), "v1", SourceKey.of("agroportal", "DOID"), "a1"));
      assertEquals("Reviewed", requireNonNull(indexed.get(SourceKey.bioPortal("DOID"))).name());
      assertEquals("AgroPortal DOID", requireNonNull(indexed.get(SourceKey.of("agroportal", "DOID"))).name());
    }
  }

  @Test
  void rowsACurrentCatalogWouldRefuseAreReportedRatherThanServed() throws Exception {
    Path file = directory.resolve("edge.sqlite");
    CatalogStoreLegacyFixture.sql(file,
        "CREATE TABLE ontology_source (acronym TEXT PRIMARY KEY, iri TEXT, name TEXT NOT NULL, "
            + "source_iri TEXT, default_format TEXT, raw_namespace TEXT, kind TEXT NOT NULL DEFAULT 'ontology')",
        "CREATE TABLE snapshot (version_id TEXT NOT NULL, acronym TEXT NOT NULL, declared_version TEXT, "
            + "released_at TEXT, ingested_at TEXT, format TEXT, hierarchy_status TEXT, class_count INTEGER, "
            + "edge_count INTEGER, file_path TEXT, file_hash TEXT, license_tier TEXT, backend TEXT, "
            + "submission_id INTEGER, source_date TEXT, PRIMARY KEY (version_id, acronym))",
        "CREATE TABLE version_tag (acronym TEXT NOT NULL, tag TEXT NOT NULL, version_id TEXT NOT NULL, "
            + "PRIMARY KEY (acronym, tag))",
        "INSERT INTO ontology_source (acronym, name) VALUES ('NOTIME', 'No time'), ('NOFILE', 'No file')",
        "INSERT INTO snapshot (version_id, acronym, ingested_at, file_path, file_hash) "
            + "VALUES ('t1', 'NOTIME', null, 'NOTIME/t1.sqlite', 't1'), ('f1', 'NOFILE', '2025-01-01', null, 'f1'), "
            + "('o1', 'ORPHAN', '2025-01-01', 'ORPHAN/o1.sqlite', 'o1')",
        "INSERT INTO version_tag VALUES ('NOTIME', 'latest', 't1'), ('NOFILE', 'latest', 'f1')");
    try (CatalogStore catalog = CatalogStore.openForRead(file.toString())) {
      SQLException noTime = assertThrows(SQLException.class, () -> catalog.resolveLatest("NOTIME"));
      assertEquals("The snapshot NOTIME@t1 records no ingest time", noTime.getMessage());

      SnapshotInfo noFile = catalog.resolveLatest("NOFILE").orElseThrow();
      assertNull(noFile.filePath());
      IllegalStateException missing = assertThrows(IllegalStateException.class, noFile::requireFilePath);
      assertEquals("Snapshot NOFILE@f1 records no file", missing.getMessage());

      assertEquals(Map.of("NOTIME", stored("NOTIME/t1.sqlite")), catalog.latestSnapshotPaths());
      assertEquals("o1", catalog.resolveVersion("ORPHAN", "o1").orElseThrow().versionId());
      assertTrue(catalog.snapshotIdentity("ORPHAN", "o1").isEmpty(), "a snapshot with no source has no identity");
      SQLException unfiled = assertThrows(SQLException.class, catalog::snapshotFiles);
      assertEquals("Snapshot has no file path", unfiled.getMessage());
    }
  }
}
