package org.metadatacenter.terms.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.metadatacenter.terms.store.CatalogStoreLegacyFixture.rows;
import static org.metadatacenter.terms.store.CatalogStoreLegacyFixture.sql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore.OntologyInfo;
import org.metadatacenter.terms.store.CatalogStore.SnapshotIdentity;
import org.metadatacenter.terms.store.CatalogStore.SnapshotInfo;
import org.metadatacenter.terms.store.CatalogStore.VersionRemap;

/** Every tag move the catalog makes is recorded with it. Reads, repeated writes and failed writes record nothing. */
class CatalogStoreTagHistoryTest {

  private static final SourceKey DOID = SourceKey.bioPortal("DOID");
  private static final String LATEST = CatalogStore.TAG_LATEST;

  @TempDir Path directory;

  private Path file;
  private CatalogStore catalog;

  @BeforeEach
  void openCatalog() throws Exception {
    file = directory.resolve("catalog.sqlite");
    catalog = CatalogStore.openFile(file.toString());
    catalog.initSchema();
    catalog.upsertOntology(new OntologyInfo("DOID", "Disease Ontology", null, "OWL"));
    for (String version : List.of("v1", "v2")) {
      catalog.addSnapshot(new SnapshotInfo(version, "DOID", version, "2001-01-01", "2001-01-02T00:00:00Z", "OWL",
          "subsumption", 0, 0, "DOID/" + version + ".sqlite", version, "open", "bioportal"));
    }
  }

  @AfterEach
  void closeCatalog() throws Exception {
    catalog.close();
  }

  /** The moves of a tag without their times: previous version, version and reason. */
  private static List<String> moves(CatalogStore store, SourceKey key, String tag) throws Exception {
    return store.tagHistory(key, tag).stream()
        .map(e -> e.previousVersionId() + ">" + e.versionId() + " " + e.reason()).toList();
  }

  private boolean hasHistoryTable() throws Exception {
    return !rows(file, "SELECT 1 FROM sqlite_master WHERE name='version_tag_event'").isEmpty();
  }

  @Test
  void firstActivationAndLaterMovesAreRecordedAtTheTimeOfTheMove() throws Exception {
    assertFalse(hasHistoryTable(), "initializing a schema records nothing");
    Instant before = Instant.now();
    catalog.setTag("bioportal", "DOID", LATEST, "v1", TagHistory.Reason.INGEST);
    catalog.setTag("DOID", LATEST, "v2");
    catalog.setTag("DOID", "release", "v1");
    Instant after = Instant.now();

    assertEquals(List.of("null>v1 ingest", "v1>v2 unspecified"), moves(catalog, DOID, LATEST));
    assertEquals(List.of("null>v1 unspecified"), moves(catalog, DOID, "release"));
    for (var event : catalog.tagHistory(DOID, LATEST)) {
      Instant recorded = Instant.parse(event.recordedAt());
      assertFalse(recorded.isBefore(before) || recorded.isAfter(after), "the release dates are from 2001");
    }
  }

  @Test
  void settingTheHeldVersionAndReadingRecordNothing() throws Exception {
    catalog.setTag("DOID", LATEST, "v1");
    List<List<Object>> recorded = rows(file, "SELECT * FROM version_tag_event");
    catalog.setTag("DOID", LATEST, "v1");
    catalog.resolveLatest("DOID");
    catalog.tagHistory(DOID, LATEST);
    assertEquals(recorded, rows(file, "SELECT * FROM version_tag_event"));
  }

  @Test
  void aRefusedTagRecordsNothing() throws Exception {
    assertThrows(SQLException.class, () -> catalog.setTag("DOID", LATEST, "unknown"));
    assertFalse(hasHistoryTable());
    catalog.setTag("DOID", LATEST, "v1");
    assertThrows(SQLException.class, () -> catalog.setTag("DOID", LATEST, "unknown"));
    assertEquals(List.of("null>v1 unspecified"), moves(catalog, DOID, LATEST));
  }

  @Test
  void aFailureLaterInTheTransactionRollsBackTheMoveAndItsHistory() throws Exception {
    assertThrows(IllegalStateException.class, () -> catalog.inTransaction(() -> {
      catalog.setTag("DOID", LATEST, "v1");
      throw new IllegalStateException("later step");
    }));
    assertTrue(catalog.resolveLatest("DOID").isEmpty());
    assertFalse(hasHistoryTable());
  }

  @Test
  void aMoveWhoseHistoryCannotBeWrittenIsRolledBack() throws Exception {
    catalog.setTag("DOID", LATEST, "v1");
    sql(file, "CREATE TRIGGER refuse BEFORE INSERT ON version_tag_event BEGIN SELECT RAISE(ABORT,'stop'); END");
    assertThrows(SQLException.class, () -> catalog.setTag("DOID", LATEST, "v2"));
    assertEquals("v1", catalog.resolveLatest("DOID").orElseThrow().versionId());
  }

  @Test
  void recordingOutsideATransactionIsRefused() throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      assertThrows(SQLException.class,
          () -> TagHistory.record(db, "main", DOID, LATEST, null, "v1", TagHistory.Reason.INGEST));
    }
  }

  @Test
  void aTagWhoseSnapshotIsMissingStatesTheVersionItNamed() throws Exception {
    catalog.setTag("DOID", LATEST, "v1");
    sql(file, "PRAGMA foreign_keys=OFF", "UPDATE version_tag SET version_id='gone'");
    catalog.setTag("DOID", LATEST, "v2");
    assertEquals(List.of("null>v1 unspecified", "gone>v2 unspecified"), moves(catalog, DOID, LATEST));
  }

  @Test
  void theContentHashCutoverRecordsEachTagItMoves() throws Exception {
    catalog.setTag("DOID", LATEST, "v2");
    catalog.setTag("DOID", "release", "v1");
    List<VersionRemap> remaps = List.of(new VersionRemap("DOID", "v1", "v1", true),
        new VersionRemap("DOID", "v2", "c2", true));
    catalog.cutoverToContentHash(remaps);
    catalog.cutoverToContentHash(remaps);
    assertEquals(List.of("null>v2 unspecified", "v2>c2 content-hash-cutover"), moves(catalog, DOID, LATEST));
    assertEquals(List.of("null>v1 unspecified"), moves(catalog, DOID, "release"));

    assertThrows(SQLException.class,
        () -> catalog.cutoverToContentHash(List.of(new VersionRemap("DOID", "v1", "c2", true))));
    assertEquals(List.of("null>v1 unspecified"), moves(catalog, DOID, "release"), "a failed cutover records nothing");
  }

  @Test
  void reassignmentEndsTheTagUnderTheOldKeyAndSetsItUnderTheNewOne() throws Exception {
    catalog.setTag("DOID", LATEST, "v1");
    assertTrue(catalog.reassignSourceSystem("bioportal", "DOID", "obofoundry"));
    assertEquals(List.of("null>v1 unspecified", "v1>null source-reassignment"), moves(catalog, DOID, LATEST));
    assertEquals(List.of("null>v1 source-reassignment"),
        moves(catalog, SourceKey.of("obofoundry", "DOID"), LATEST));
  }

  @Test
  void aReviewedIdentityPromotionRecordsItsMove() throws Exception {
    catalog.setTag("DOID", LATEST, "v1");
    var reviewed = Map.of("v1", new SnapshotIdentity("Original", "http://original", "http://original/"),
        "v2", new SnapshotIdentity("Replacement", "http://replacement", "http://replacement/"));
    assertThrows(SQLException.class, () -> catalog.promoteReviewedIdentity("DOID", "stale", "v2", reviewed));
    catalog.promoteReviewedIdentity("DOID", "v1", "v2", reviewed);
    assertEquals(List.of("null>v1 unspecified", "v1>v2 identity-review"), moves(catalog, DOID, LATEST));
  }

  @Test
  void aCatalogWithoutHistoryStaysReadableAndStartsWithItsNextMove() throws Exception {
    Path legacy = CatalogStoreLegacyFixture.legacyCatalog(directory.resolve("legacy.sqlite"));
    byte[] original = Files.readAllBytes(legacy);
    try (CatalogStore reader = CatalogStore.openForRead(legacy.toString())) {
      assertEquals("v3", reader.resolveLatest("DOID").orElseThrow().versionId());
      assertEquals(List.of(), reader.tagHistory(DOID, LATEST));
    }
    assertArrayEquals(original, Files.readAllBytes(legacy));

    try (CatalogStore writer = CatalogStore.openFile(legacy.toString())) {
      writer.initSchema();
      assertEquals(List.of(), writer.tagHistory(DOID, LATEST), "no history is invented for an existing tag");
      writer.setTag("DOID", LATEST, "v2");
      assertEquals(List.of("v3>v2 unspecified"), moves(writer, DOID, LATEST));
    }
  }

  /** Raw tag writes are confined to the two classes that record them. A new writer must record its moves too. */
  @Test
  void onlyRecordingClassesWriteTheTagTable() throws Exception {
    Pattern write = Pattern.compile("(?i)\\b(update|insert\\s+into|insert\\s+or\\s+\\w+\\s+into|replace\\s+into|"
        + "delete\\s+from)\\s+(\\w+\\.)?version_tag\\b");
    var writers = new TreeSet<String>();
    try (var modules = Files.list(Path.of("").toAbsolutePath().getParent())) {
      for (Path sources : modules.map(m -> m.resolve("src/main/java")).filter(Files::isDirectory).toList()) {
        try (var files = Files.walk(sources)) {
          for (Path source : files.filter(f -> f.toString().endsWith(".java")).toList()) {
            if (write.matcher(Files.readString(source)).find()) writers.add(source.getFileName().toString());
          }
        }
      }
    }
    assertEquals(new TreeSet<>(List.of("CatalogStore.java", "RefreshCandidate.java")), writers);
  }
}
