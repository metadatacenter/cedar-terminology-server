package org.metadatacenter.terms.store;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.metadatacenter.terms.store.CatalogStoreLegacyFixture.rows;
import static org.metadatacenter.terms.store.CatalogStoreLegacyFixture.sql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore.OntologyInfo;
import org.metadatacenter.terms.store.CatalogStore.SnapshotIdentity;
import org.metadatacenter.terms.store.CatalogStore.SnapshotInfo;
import org.metadatacenter.terms.store.CatalogStore.VersionRemap;

/**
 * Covers the catalog's maintenance operations and their guards: moving a source to another
 * authority, the content-hash cutover, reviewed identity promotion, and the lookups that answer for
 * missing or blank input. Each refused or failed operation is checked to leave the catalog as it was.
 */
class CatalogStoreMaintenanceTest {

  private static final String NAMESPACE = "http://purl.obolibrary.org/obo/DOID_";

  @TempDir Path directory;

  private CatalogStore catalog;

  private static SnapshotInfo snapshot(String sourceSystem, String acronym, String version) {
    return new SnapshotInfo(version, acronym, version, "2025-01-01", "2025-01-02T00:00:00Z", "OWL",
        "subsumption", 0, 0, sourceSystem + "/" + acronym + "/" + version + ".sqlite", version, "open", sourceSystem);
  }

  private static void seed(CatalogStore target) throws SQLException {
    target.initSchema();
    target.upsertOntology(new OntologyInfo("DOID", "Disease Ontology", null, "OWL"));
    target.setOntologyIri("DOID", "http://purl.obolibrary.org/obo/doid", NAMESPACE);
    target.addSnapshot(snapshot("bioportal", "DOID", "v1"));
    target.addSnapshot(snapshot("bioportal", "DOID", "v2"));
    target.setTag("DOID", CatalogStore.TAG_LATEST, "v1");
    target.setTag("DOID", "release", "v1");
  }

  private Path seededFile(String name) throws Exception {
    Path file = directory.resolve(name);
    try (CatalogStore writer = CatalogStore.openFile(file.toString())) {
      seed(writer);
    }
    return file;
  }

  @BeforeEach
  void openCatalog() throws Exception {
    catalog = CatalogStore.openInMemory();
    seed(catalog);
  }

  @AfterEach
  void closeCatalog() throws Exception {
    catalog.close();
  }

  @Test
  void databaseFileIdentifiesTheOpenedFileAndNothingForMemory() throws Exception {
    assertTrue(catalog.databaseFile().isEmpty());
    Path file = seededFile("catalog.sqlite");
    try (CatalogStore onDisk = CatalogStore.openFile(file.toString())) {
      assertTrue(Files.isSameFile(file, onDisk.databaseFile().orElseThrow()));
    }
  }

  @Test
  void snapshotFilesRefuseARowWithABlankPath() throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var statement = db.createStatement()) {
      statement.execute("CREATE TABLE snapshot (file_path TEXT)");
      statement.execute("INSERT INTO snapshot VALUES ('DOID/v1.sqlite')");
      assertEquals(List.of(Path.of("DOID/v1.sqlite")), CatalogStore.snapshotFiles(db));
      statement.execute("INSERT INTO snapshot VALUES ('  ')");
      SQLException failure = assertThrows(SQLException.class, () -> CatalogStore.snapshotFiles(db));
      assertEquals("Snapshot has no file path", failure.getMessage());
    }
  }

  @Test
  void convenienceConstructorsAddressBioPortal() {
    assertEquals("bioportal", new CatalogStore.SnapshotBinding("DOID", "v1", null).sourceSystem());
    var retrieval = new CatalogStore.Retrieval("DOID", "failed", "2025-01-01T00:00:00Z", "IOException");
    assertEquals(SourceKey.bioPortal("DOID"), retrieval.sourceKey());
    assertEquals(SourceKey.of("agroportal", "CAO"),
        new CatalogStore.OntologyBasePrefix("AgroPortal", "CAO", "http://cao/", "publisher", "2025").sourceKey());
  }

  @Test
  void aRankingSnapshotWithOnlyPrefixesIsNotEmpty() {
    var prefixesOnly = new CatalogStore.RankingSnapshot(Map.of(), Map.of("agroportal:CAO", Set.of("http://cao/")),
        null, null);
    assertFalse(prefixesOnly.isEmpty());
    assertEquals(Set.of("http://cao/"), prefixesOnly.basePrefixesOf(SourceKey.of("agroportal", "CAO")));
    assertEquals(Set.of(), prefixesOnly.basePrefixesOf(SourceKey.bioPortal("CAO")));
    assertTrue(prefixesOnly.priorOf(SourceKey.of("agroportal", "CAO")).isEmpty());
    assertNull(prefixesOnly.sizeStatsOf(SourceKey.of("agroportal", "CAO")));
    assertTrue(CatalogStore.RankingSnapshot.EMPTY.isEmpty());
  }

  @Test
  void reassigningASourceRefusesANoOpAnUnknownSourceACollisionAndAnOpenTransaction() throws Exception {
    assertFalse(catalog.reassignSourceSystem("bioportal", "DOID", " BioPortal "));
    assertFalse(catalog.reassignSourceSystem("bioportal", "NOPE", "agroportal"));

    catalog.upsertOntology(new OntologyInfo("agroportal", "DOID", "AgroPortal DOID", null, "OWL"));
    SQLException collision = assertThrows(SQLException.class,
        () -> catalog.reassignSourceSystem("bioportal", "DOID", "agroportal"));
    assertEquals("Target source already exists: agroportal:DOID", collision.getMessage());

    SQLException nested = assertThrows(SQLException.class,
        () -> catalog.inTransaction(() -> catalog.reassignSourceSystem("bioportal", "DOID", "obofoundry")));
    assertEquals("reassignSourceSystem must run outside an existing transaction", nested.getMessage());
    assertEquals("v1", catalog.resolveLatest("DOID").orElseThrow().versionId());
    assertTrue(catalog.resolveLatest("obofoundry", "DOID").isEmpty());
  }

  @Test
  void reassigningASourceThatWouldOrphanARowIsRolledBack() throws Exception {
    Path file = seededFile("orphan.sqlite");
    sql(file, "CREATE TABLE source_note (source_system TEXT NOT NULL, acronym TEXT NOT NULL, note TEXT, "
            + "FOREIGN KEY (source_system, acronym) REFERENCES ontology_source(source_system, acronym))",
        "INSERT INTO source_note VALUES ('bioportal', 'DOID', 'kept by hand')");
    try (CatalogStore writer = CatalogStore.openFile(file.toString())) {
      SQLException failure = assertThrows(SQLException.class,
          () -> writer.reassignSourceSystem("bioportal", "DOID", "obofoundry"));
      assertEquals("Foreign key violation after reassigning DOID from bioportal to obofoundry in table source_note",
          failure.getMessage());
      assertEquals("v1", writer.resolveLatest("DOID").orElseThrow().versionId());
      assertTrue(writer.resolveLatest("obofoundry", "DOID").isEmpty());
    }
  }

  @Test
  void reassigningASourceSkipsTablesWithoutASourceColumnAndKeepsEnforcement() throws Exception {
    Path file = seededFile("enforced.sqlite");
    sql(file, CatalogStoreLegacyFixture.OPTIONAL_SCHEMA.get(0),
        "INSERT INTO snapshot_identity VALUES ('DOID', 'v1', 'Reviewed', 'urn:reviewed', 'urn:reviewed:')");
    try (CatalogStore writer = CatalogStore.openFile(file + "?foreign_keys=on")) {
      assertTrue(writer.reassignSourceSystem("bioportal", "DOID", "obofoundry"));
      assertEquals("v1", writer.resolveLatest("obofoundry", "DOID").orElseThrow().versionId());
      assertTrue(writer.resolveLatest("DOID").isEmpty());
      assertThrows(SQLException.class, () -> writer.addSnapshot(snapshot("bioportal", "DOID", "v3")),
          "the connection's foreign-key enforcement is restored");
    }
    assertEquals(List.of(List.of("DOID", "v1")), rows(file, "SELECT acronym, version_id FROM snapshot_identity"));
  }

  @Test
  void cutoverLeavesAnUnchangedVersionAloneAndRollsBackOnACollision() throws Exception {
    catalog.cutoverToContentHash(List.of(new VersionRemap("DOID", "v1", "v1", true),
        new VersionRemap("DOID", "v2", "c2", true)));
    assertEquals(List.of("c2", "v1"),
        catalog.listSnapshots("DOID").stream().map(SnapshotInfo::versionId).sorted().toList());
    assertEquals("v1", catalog.resolve("DOID", "release").orElseThrow().versionId());

    SQLException collision = assertThrows(SQLException.class,
        () -> catalog.cutoverToContentHash(List.of(new VersionRemap("DOID", "v1", "c2", true))));
    assertTrue(requireNonNull(collision.getMessage()).contains("UNIQUE"), collision.toString());
    assertEquals("v1", catalog.resolve("DOID", "release").orElseThrow().versionId(), "the tag move is rolled back");
    assertEquals(List.of("c2", "v1"),
        catalog.listSnapshots("DOID").stream().map(SnapshotInfo::versionId).sorted().toList());
  }

  @Test
  void cutoverRestoresForeignKeyEnforcementAfterACommitAndAfterARollback() throws Exception {
    Path file = seededFile("cutover.sqlite");
    try (CatalogStore writer = CatalogStore.openFile(file + "?foreign_keys=on")) {
      assertTrue(writer.foreignKeysEnabled());
      writer.cutoverToContentHash(List.of(new VersionRemap("DOID", "v2", "c2", true)));
      assertTrue(writer.foreignKeysEnabled(), "enforcement is restored after a committed cutover");
      assertThrows(SQLException.class, () -> writer.addSnapshot(snapshot("bioportal", "NOSOURCE", "v9")),
          "the restored setting is in force, not only reported");

      SQLException collision = assertThrows(SQLException.class,
          () -> writer.cutoverToContentHash(List.of(new VersionRemap("DOID", "v1", "c2", true))));
      assertTrue(requireNonNull(collision.getMessage()).contains("UNIQUE"), collision.toString());
      assertTrue(writer.foreignKeysEnabled(), "enforcement is restored after a rolled-back cutover");
      assertThrows(SQLException.class, () -> writer.addSnapshot(snapshot("bioportal", "NOSOURCE", "v9")));
    }
    try (CatalogStore writer = CatalogStore.openFile(file.toString())) {
      assertFalse(writer.foreignKeysEnabled());
      writer.cutoverToContentHash(List.of(new VersionRemap("DOID", "c2", "c3", true)));
      assertFalse(writer.foreignKeysEnabled(), "a connection that did not enforce keys is left as it was");
    }
    assertEquals(List.of(List.of("c3"), List.of("v1")),
        rows(file, "SELECT version_id FROM snapshot ORDER BY version_id"));
  }

  @Test
  void identityPromotionRefusesAnIncompleteOrInconsistentReview() throws Exception {
    var original = new SnapshotIdentity("Original", "http://original", "http://original/");
    var replacement = new SnapshotIdentity("Replacement", "http://replacement", "http://replacement/");
    SnapshotIdentity sourceIdentity = catalog.snapshotIdentity("DOID", "v1").orElseThrow();

    SQLException unknownTarget = assertThrows(SQLException.class, () -> catalog.promoteReviewedIdentity("DOID",
        "v1", "v9", Map.of("v1", original, "v2", replacement)));
    assertEquals("Identity review must cover every held version: DOID", unknownTarget.getMessage());

    Map<String, SnapshotIdentity> unreviewed = new HashMap<>();
    unreviewed.put("v1", original);
    unreviewed.put("v2", null);
    for (Map<String, SnapshotIdentity> review : List.of(unreviewed,
        Map.of("v1", original, "v2", new SnapshotIdentity(" ", "http://replacement", "http://replacement/")),
        Map.of("v1", original, "v2", new SnapshotIdentity("Replacement", " ", "http://replacement/")),
        Map.of("v1", original, "v2", new SnapshotIdentity("Replacement", "http://replacement", "http://other/")),
        Map.of("v1", original, "v2", new SnapshotIdentity("Replacement", "http://replacement", null)))) {
      SQLException failure = assertThrows(SQLException.class,
          () -> catalog.promoteReviewedIdentity("DOID", "v1", "v2", review));
      assertEquals("Incomplete or inconsistent reviewed identity: DOID", failure.getMessage());
    }
    assertEquals(sourceIdentity, catalog.snapshotIdentity("DOID", "v1").orElseThrow(), "no identity is kept");
    assertEquals("v1", catalog.resolveLatest("DOID").orElseThrow().versionId());
  }

  @Test
  void anUnreviewedVersionBesideAReviewedOneTakesTheSourceIdentity() throws Exception {
    var reviewed = new SnapshotIdentity("Reviewed", "urn:reviewed", "urn:reviewed:");
    catalog.recordSnapshotIdentity("DOID", "v1", reviewed);
    assertEquals(reviewed, catalog.snapshotIdentity("DOID", "v1").orElseThrow());
    assertEquals(new SnapshotIdentity("Disease Ontology", "http://purl.obolibrary.org/obo/doid", NAMESPACE),
        catalog.snapshotIdentity("DOID", "v2").orElseThrow());
  }

  @Test
  void aBlankIriIsStoredWithoutCreatingAnIdentity() throws Exception {
    catalog.upsertOntology(new OntologyInfo("BLANK", "Blank", null, "OWL"));
    catalog.setOntologyIri("BLANK", " ", null);
    assertEquals(" ", catalog.ontologyIri("BLANK").orElseThrow());
    assertEquals(List.of("http://purl.obolibrary.org/obo/doid"), catalog.listOntologyIdentities());
  }

  @Test
  void lookupsForMissingOrBlankInputAnswerNothing() throws Exception {
    assertTrue(catalog.propertyEnrichment("DOID", "v1").isEmpty(), "no enrichment table yet");
    catalog.recordPropertyEnrichment("DOID", "v1", "v2");
    assertEquals("v2", catalog.propertyEnrichment("DOID", "v1").orElseThrow());
    assertTrue(catalog.propertyEnrichment("DOID", "v2").isEmpty());
    assertTrue(catalog.propertyEnrichment("agroportal", "DOID", "v1").isEmpty());

    assertTrue(catalog.sourceKeysForIri(null).isEmpty());
    assertTrue(catalog.acronymsForIri(null).isEmpty());
    assertTrue(catalog.listSourcesByIri(null).isEmpty());
    assertTrue(catalog.listSourcesByIri("  ").isEmpty());
    assertTrue(catalog.indexedReleasesByKey(Map.of()).isEmpty());
  }

  @Test
  void valueSetCollectionsByAcronymAreBioPortalsAlone() throws Exception {
    catalog.upsertOntology(new OntologyInfo("VS", "Value Sets", null, "SKOS"));
    catalog.upsertOntology(new OntologyInfo("agroportal", "AVS", "AgroPortal Value Sets", null, "SKOS"));
    catalog.setOntologyKind("VS", CatalogStore.KIND_VALUE_SET_COLLECTION);
    catalog.setOntologyKind("agroportal", "AVS", CatalogStore.KIND_VALUE_SET_COLLECTION);
    assertEquals(List.of(SourceKey.of("agroportal", "AVS"), SourceKey.bioPortal("VS")),
        catalog.listValueSetCollectionKeys());
    assertEquals(List.of("VS"), catalog.listValueSetCollections());
  }

  @Test
  void latestPathsByAcronymPreferBioPortalAndInventoriesKeyOtherAuthoritiesInFull() throws Exception {
    for (String system : List.of("agroportal", "bioportal", "fhir")) {
      catalog.upsertOntology(new OntologyInfo(system, "CAO", system + " CAO", null, "OWL"));
      catalog.addSnapshot(snapshot(system, "CAO", "c1"));
      catalog.setTag(system, "CAO", CatalogStore.TAG_LATEST, "c1");
    }
    catalog.upsertOntology(new OntologyInfo("fhir", "ONLY", "Only in FHIR", null, "FHIR"));
    catalog.addSnapshot(snapshot("fhir", "ONLY", "o1"));
    catalog.setTag("fhir", "ONLY", CatalogStore.TAG_LATEST, "o1");

    var paths = catalog.latestSnapshotPaths();
    assertEquals("bioportal/CAO/c1.sqlite", paths.get("CAO"));
    assertEquals("fhir/ONLY/o1.sqlite", paths.get("ONLY"));
    assertEquals(5, catalog.latestSnapshotPathsByKey().size());

    var inventory = catalog.snapshotInventory();
    assertEquals(Set.of("DOID", "CAO", "agroportal:CAO", "fhir:CAO", "fhir:ONLY"), inventory.keySet());
    assertTrue(requireNonNull(inventory.get("fhir:ONLY")).get(0).current());
  }

  @Test
  void rankingSnapshotsReadWhicheverRankingTablesACatalogHolds() throws Exception {
    Path none = directory.resolve("none.sqlite");
    sql(none, "CREATE TABLE unrelated (id INTEGER)");
    try (CatalogStore reader = CatalogStore.openForRead(none.toString())) {
      assertSame(CatalogStore.RankingSnapshot.EMPTY, reader.loadRankingSnapshot());
      assertTrue(reader.loadSignals(null, null).isEmpty());
      assertTrue(reader.listSignalFetchRuns(5).isEmpty());
      assertTrue(reader.latestPriorComputedAt().isEmpty());
    }

    Path prefixesOnly = directory.resolve("prefixes.sqlite");
    sql(prefixesOnly, CatalogStoreLegacyFixture.OPTIONAL_SCHEMA.get(4),
        "INSERT INTO ontology_base_prefix VALUES ('DOID', '" + NAMESPACE + "', 'obofoundry', '2025-03-01')");
    try (CatalogStore reader = CatalogStore.openForRead(prefixesOnly.toString())) {
      var ranking = reader.loadRankingSnapshot();
      assertTrue(ranking.priors().isEmpty());
      assertEquals(Set.of(NAMESPACE), ranking.basePrefixesOf(SourceKey.bioPortal("DOID")));
      assertNull(ranking.formulaVersion());
      assertTrue(ranking.sizeStats().isEmpty());
      assertFalse(ranking.isEmpty());
    }

    Path priorsOnly = directory.resolve("priors.sqlite");
    sql(priorsOnly, CatalogStoreLegacyFixture.OPTIONAL_SCHEMA.get(5),
        "INSERT INTO ontology_prior VALUES ('DOID', 0.4, 1, '{}', 'f2', '2025-04-01')");
    try (CatalogStore reader = CatalogStore.openForRead(priorsOnly.toString())) {
      var ranking = reader.loadRankingSnapshot();
      assertTrue(ranking.priorOf("DOID").orElseThrow().retired());
      assertTrue(ranking.basePrefixes().isEmpty());
      assertEquals("f2", ranking.formulaVersion());
    }
  }

  @Test
  void anEmptyOntologyKeepsItsSizeButStaysOutOfTheAverage() throws Exception {
    catalog.upsertOntology(new OntologyInfo("EMPTY", "Empty", null, "OWL"));
    catalog.upsertSignals(List.of(
        new CatalogStore.OntologySignal("EMPTY", "local", "snapshot_class_count", "", 0, "2025-01-01"),
        new CatalogStore.OntologySignal("DOID", "local", "snapshot_class_count", "", 50, "2025-01-01")));
    var ranking = catalog.loadRankingSnapshot();
    var empty = requireNonNull(ranking.sizeStatsOf(SourceKey.bioPortal("EMPTY")));
    assertEquals(new CatalogStore.OntologySizeStats(0, 0), empty);
    assertEquals(1.0, empty.nativeRatio());
    assertEquals(new CatalogStore.OntologySizeStats(50, 50), ranking.sizeStatsOf(SourceKey.bioPortal("DOID")));
    assertEquals(50.0, ranking.averageClassCount());
  }
}
