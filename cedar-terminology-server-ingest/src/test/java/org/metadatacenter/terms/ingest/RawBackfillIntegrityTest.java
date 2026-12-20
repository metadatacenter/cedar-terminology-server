package org.metadatacenter.terms.ingest;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLClass;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyManager;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The raw-file backfills enrich a published snapshot only from the exact bytes it was built from, write rows and
 * marker together, skip only a snapshot already current for its revision, reach every source, and never add a name
 * to a snapshot whose identity covers every name.
 */
public class RawBackfillIntegrityTest {

  private static final String BASE = "http://ex/";

  private Path tempDir;
  private Path sourceOwl;
  private Path snapshotDir;
  private CatalogStore catalog;

  @BeforeEach
  void setUp() throws Exception {
    tempDir = Files.createTempDirectory("raw-backfill");
    sourceOwl = tempDir.resolve("source.owl");
    snapshotDir = tempDir.resolve("snapshots");
    writeOntology(sourceOwl, "C-100", "A domesticated canid.");
    catalog = CatalogStore.openInMemory();
    catalog.initSchema();
  }

  @AfterEach
  void tearDown() throws Exception {
    catalog.close();
    try (var paths = Files.walk(tempDir)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  /** Ingest records the current revision of every enrichment, and how its notations were captured. */
  @Test
  void ingestRecordsTheEnrichmentItApplied() throws Exception {
    IngestJob.IngestResult ingested = ingest(null, "EX");
    String fileHash = fileHash(null, "EX");
    try (SnapshotStore store = SnapshotStore.openForRead(ingested.snapshotFile().toString())) {
      assertEquals("1:" + fileHash, store.getMeta("labels_backfilled").orElseThrow());
      assertEquals(IngestJob.DEFINITION_REVISION + ":" + fileHash, store.getMeta("definitionsBackfilled").orElseThrow());
      assertEquals(IngestJob.NOTATION_REVISION + ":" + fileHash, store.getMeta("notationsBackfilled").orElseThrow());
      assertEquals("extract:" + IngestJob.NOTATION_REVISION, store.getMeta(SnapshotStore.META_NOTATION_CAPTURE).orElseThrow());
      assertTrue(store.notationsCaptured());
      assertEquals(SnapshotStore.digestNotationMap(true, null, store.allNotations()),
          store.getMeta(SnapshotStore.META_NOTATION_MAP).orElseThrow());
    }
    for (IngestJob.BackfillSummary run : List.of(
        job().backfillLabelsFromRaw(catalog, snapshotDir, Set.of()),
        job().backfillDefinitionsFromRaw(catalog, snapshotDir, Set.of()),
        job().backfillNotationsFromRaw(catalog, snapshotDir, Set.of()))) {
      assertEquals(1, run.alreadyLabeled(), "a fresh ingest is current for every backfill: " + run);
      assertEquals(0, run.filled());
    }
  }

  /**
   * A retained file under the expected name that holds other bytes is refused by every backfill, and the snapshot,
   * its markers and the catalog are left exactly as they were.
   */
  @Test
  void aRetainedFileWithOtherBytesChangesNothing() throws Exception {
    IngestJob.IngestResult ingested = ingest(null, "EX");
    forgetMarkers(ingested.snapshotFile());
    clear(ingested.snapshotFile(), "label", "definition", "notation");
    String fileHash = fileHash(null, "EX");
    Path retained = snapshotDir.resolve("EX").resolve("raw").resolve(fileHash + ".gz");
    assertTrue(Files.isRegularFile(retained), "an uncompressed download is retained wrapped in gzip");
    // Ingest leaves the expanded bytes beside the retained file. They are authentic and would be found by content.
    Files.delete(retained.resolveSibling(retained.getFileName() + ".expanded"));
    Path other = tempDir.resolve("other.owl");
    writeOntology(other, "C-999", "Another definition.");
    gzip(other, retained);
    String before = state(ingested.snapshotFile());
    String catalogBefore = catalog.resolveLatest("EX").orElseThrow().toString();

    for (IngestJob.BackfillSummary run : List.of(
        job().backfillLabelsFromRaw(catalog, snapshotDir, Set.of()),
        job().backfillDefinitionsFromRaw(catalog, snapshotDir, Set.of()),
        job().backfillNotationsFromRaw(catalog, snapshotDir, Set.of()))) {
      assertEquals(1, run.rejectedArchive(), run.toString());
      assertEquals(1, run.failed(), run.toString());
      assertEquals(0, run.filled(), run.toString());
    }
    assertEquals(before, state(ingested.snapshotFile()));
    assertEquals(catalogBefore, catalog.resolveLatest("EX").orElseThrow().toString());

    // The right bytes under another name are found by their content, and verified before use.
    Files.delete(retained);
    Files.copy(sourceOwl, retained.resolveSibling("source.owl"));
    IngestJob.BackfillSummary restored = job().backfillDefinitionsFromRaw(catalog, snapshotDir, Set.of());
    assertEquals(1, restored.filled(), restored.toString());
    assertEquals(0, restored.rejectedArchive());
  }

  /** A write that fails part way leaves the rows and the marker as they were. */
  @Test
  void aFailedWriteLeavesRowsAndMarkerUnchanged() throws Exception {
    IngestJob.IngestResult ingested = ingest(null, "EX");
    forgetMarkers(ingested.snapshotFile());
    clear(ingested.snapshotFile(), "definition");
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + ingested.snapshotFile());
         var statement = connection.createStatement()) {
      statement.execute("CREATE TRIGGER refuse_marker BEFORE INSERT ON meta "
          + "WHEN NEW.key = 'definitionsBackfilled' BEGIN SELECT RAISE(ABORT, 'refused'); END");
    }
    String before = state(ingested.snapshotFile());
    IngestJob.BackfillSummary run = job().backfillDefinitionsFromRaw(catalog, snapshotDir, Set.of());
    assertEquals(1, run.failed(), run.toString());
    assertEquals(before, state(ingested.snapshotFile()), "the definitions written before the marker roll back");
  }

  /**
   * A snapshot that holds rows but no marker for the current revision is processed again, and the extracted rows
   * replace those held. One marked current for its raw bytes is skipped.
   */
  @Test
  void rowsWithoutTheCurrentMarkerAreProcessedAgain() throws Exception {
    IngestJob.IngestResult ingested = ingest(null, "EX");
    String fileHash = fileHash(null, "EX");
    try (SnapshotStore store = SnapshotStore.openFile(ingested.snapshotFile().toString())) {
      store.setMeta("definitionsBackfilled", "5:" + fileHash);
      store.replaceDefinitions(List.of(new SnapshotStore.DefinitionRow(BASE + "dog",
          "http://purl.obolibrary.org/obo/IAO_0000115", "", "A stale wording.")));
    }
    IngestJob.BackfillSummary first = job().backfillDefinitionsFromRaw(catalog, snapshotDir, Set.of());
    assertEquals(1, first.reprocessed(), first.toString());
    assertEquals(1, first.filled());
    try (SnapshotStore store = SnapshotStore.openForRead(ingested.snapshotFile().toString())) {
      assertEquals(List.of("A domesticated canid."),
          store.definitions(BASE + "dog").stream().map(SnapshotStore.DefinitionEntry::value).toList());
      assertEquals(IngestJob.DEFINITION_REVISION + ":" + fileHash, store.getMeta("definitionsBackfilled").orElseThrow());
    }
    IngestJob.BackfillSummary second = job().backfillDefinitionsFromRaw(catalog, snapshotDir, Set.of());
    assertEquals(1, second.alreadyLabeled());
    assertEquals(0, second.reprocessed());
    assertEquals(ingested.versionId(), catalog.resolveLatest("EX").orElseThrow().versionId());
  }

  /**
   * Notations arriving by backfill replace the held map, and the map they replace stays readable under its digest,
   * so a code resolution recorded against it can be replayed. The version id does not move.
   */
  @Test
  void aNotationBackfillArchivesTheMapItReplaces() throws Exception {
    IngestJob.IngestResult ingested = ingest(null, "EX");
    String earlier;
    try (SnapshotStore store = SnapshotStore.openFile(ingested.snapshotFile().toString())) {
      earlier = store.replaceNotations(List.of(new SnapshotStore.NotationRow(BASE + "dog",
          "http://www.w3.org/2004/02/skos/core#notation", "C-OLD")), "backfill:0:test", null, "2026-01-01T00:00:00Z");
      store.setMeta("notationsBackfilled", "0:test");
    }
    IngestJob.BackfillSummary run = job().backfillNotationsFromRaw(catalog, snapshotDir, Set.of());
    assertEquals(1, run.reprocessed(), run.toString());
    try (SnapshotStore store = SnapshotStore.openForRead(ingested.snapshotFile().toString())) {
      assertEquals("C-100", SnapshotStore.servedNotation(store.notations(BASE + "dog")));
      assertNotEquals(earlier, store.notationMapDigest());
      assertEquals(List.of("C-OLD"), store.notationMap(earlier).orElseThrow().stream()
          .map(SnapshotStore.NotationRow::value).toList());
      assertEquals(ingested.versionId(), store.normalizedContentHash(true));
    }
  }

  /**
   * Every source system is enumerated, with each source's own retained downloads. A {@code system:acronym} token
   * selects one source; a bare acronym selects it in every source system.
   */
  @Test
  void everySourceSystemIsReachedAndSelectedExactly() throws Exception {
    IngestJob.IngestResult bioportal = ingest(null, "EX");
    IngestJob.IngestResult agroportal = ingest("agroportal", "EX");
    assertTrue(Files.isDirectory(snapshotDir.resolve("agroportal").resolve("EX").resolve("raw")));
    for (Path file : List.of(bioportal.snapshotFile(), agroportal.snapshotFile())) {
      forgetMarkers(file);
      clear(file, "label");
    }

    IngestJob.BackfillSummary one = job().backfillLabelsFromRaw(catalog, snapshotDir, Set.of("agroportal:EX"));
    assertEquals(1, one.sources(), one.toString());
    assertEquals(1, one.filled(), one.toString());
    assertTrue(labelCount(agroportal.snapshotFile()) > 0);
    assertEquals(0, labelCount(bioportal.snapshotFile()));

    IngestJob.BackfillSummary both = job().backfillLabelsFromRaw(catalog, snapshotDir, Set.of("EX"));
    assertEquals(2, both.sources(), both.toString());
    assertEquals(1, both.filled(), both.toString());
    assertEquals(1, both.alreadyLabeled(), both.toString());
    assertTrue(labelCount(bioportal.snapshotFile()) > 0);
  }

  /** A snapshot whose identity covers every name is never given labels in place, since that would change its pin. */
  @Test
  void aSnapshotWhoseIdentityCoversEveryNameKeepsItsLabels() throws Exception {
    IngestJob.IngestResult ingested = ingest(null, "EX");
    forgetMarkers(ingested.snapshotFile());
    clear(ingested.snapshotFile(), "label");
    try (SnapshotStore store = SnapshotStore.openFile(ingested.snapshotFile().toString())) {
      store.setMeta(SnapshotStore.HASH_ALL_NAMES, "true");
    }
    String before = state(ingested.snapshotFile());
    IngestJob.BackfillSummary run = job().backfillLabelsFromRaw(catalog, snapshotDir, Set.of());
    assertEquals(1, run.identityLabels(), run.toString());
    assertEquals(0, run.filled());
    assertEquals(before, state(ingested.snapshotFile()));
  }

  /**
   * A retained download matches by its own bytes, compressed or not, or as an uncompressed download wrapped in one
   * layer of gzip. Nothing else matches, whatever its name.
   */
  @Test
  void aRetainedDownloadMatchesOnlyByItsBytes() throws Exception {
    byte[] download = Files.readAllBytes(sourceOwl);
    String plainHash = sha256(download);
    Path raw = Files.createDirectory(tempDir.resolve("raw"));

    Path plain = raw.resolve("plain.owl");
    Files.write(plain, download);
    assertEquals(IngestJob.ArchiveForm.ORIGINAL, IngestJob.verifyRetainedArchive(plain, plainHash, null).form());

    Path wrapped = raw.resolve(plainHash + ".gz");
    gzip(sourceOwl, wrapped);
    assertEquals(IngestJob.ArchiveForm.ARCHIVAL_GZIP,
        IngestJob.verifyRetainedArchive(wrapped, plainHash, null).form());

    // A download that arrived compressed is identified by its compressed bytes.
    String compressedHash = sha256(Files.readAllBytes(wrapped));
    Path compressed = raw.resolve(compressedHash + ".raw");
    Files.copy(wrapped, compressed);
    assertEquals(IngestJob.ArchiveForm.ORIGINAL,
        IngestJob.verifyRetainedArchive(compressed, compressedHash, null).form());

    // Retention never wraps under the .raw name, so a wrapped copy there is not the download.
    Path misnamed = raw.resolve(plainHash + ".raw");
    Files.copy(wrapped, misnamed);
    assertThrows(IOException.class, () -> IngestJob.verifyRetainedArchive(misnamed, plainHash, null));

    Path tampered = raw.resolve("tampered.gz");
    Files.writeString(tampered, "not the download");
    assertThrows(IOException.class, () -> IngestJob.verifyRetainedArchive(tampered, plainHash, null));
  }

  // -- fixtures

  private static IngestJob job() {
    return new IngestJob(null);
  }

  private IngestJob.IngestResult ingest(@Nullable String sourceSystem, String acronym) throws Exception {
    return new IngestJob(source()).withSourceSystem(sourceSystem).ingestLatest(catalog, acronym, snapshotDir);
  }

  private String fileHash(@Nullable String sourceSystem, String acronym) throws Exception {
    return catalog.resolveLatest(sourceSystem, acronym).orElseThrow().fileHash();
  }

  private SubmissionSource source() {
    return new SubmissionSource() {
      @Override
      public OntologyAccess accessInfo(String acronym) {
        return new OntologyAccess("public", null);
      }

      @Override
      public List<Submission> listSubmissions(String acronym) {
        return List.of(new Submission(7, "v7", "2025-01-01", "OWL"));
      }

      @Override
      public Submission latestSubmission(String acronym) {
        return new Submission(7, "v7", "2025-01-01", "OWL");
      }

      @Override
      public Path download(String acronym, int submissionId, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        Path dest = targetDir.resolve("source.owl");
        Files.copy(sourceOwl, dest, StandardCopyOption.REPLACE_EXISTING);
        return dest;
      }
    };
  }

  private static void writeOntology(Path file, String notation, String definition) throws Exception {
    OWLOntologyManager m = OWLManager.createOWLOntologyManager();
    OWLDataFactory df = m.getOWLDataFactory();
    OWLOntology ont = m.createOntology(IRI.create(BASE + "ontology"));
    OWLClass animal = df.getOWLClass(IRI.create(BASE + "animal"));
    OWLClass dog = df.getOWLClass(IRI.create(BASE + "dog"));
    m.addAxiom(ont, df.getOWLSubClassOfAxiom(dog, animal));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), animal.getIRI(), df.getOWLLiteral("animal")));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), dog.getIRI(), df.getOWLLiteral("dog")));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(
        df.getOWLAnnotationProperty(IRI.create("http://www.w3.org/2004/02/skos/core#altLabel")), dog.getIRI(),
        df.getOWLLiteral("hound")));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(
        df.getOWLAnnotationProperty(IRI.create("http://www.w3.org/2004/02/skos/core#notation")), dog.getIRI(),
        df.getOWLLiteral(notation)));
    m.addAxiom(ont, df.getOWLAnnotationAssertionAxiom(
        df.getOWLAnnotationProperty(IRI.create("http://purl.obolibrary.org/obo/IAO_0000115")), dog.getIRI(),
        df.getOWLLiteral(definition)));
    try (OutputStream out = Files.newOutputStream(file)) {
      m.saveOntology(ont, out);
    }
  }

  private static void gzip(Path from, Path to) throws IOException {
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(to))) {
      Files.copy(from, out);
    }
  }

  private static String sha256(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static void forgetMarkers(Path snapshot) throws Exception {
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + snapshot);
         var statement = connection.createStatement()) {
      statement.executeUpdate("DELETE FROM meta WHERE key IN ('labels_backfilled', 'definitionsBackfilled', "
          + "'notationsBackfilled')");
    }
  }

  private static void clear(Path snapshot, String... tables) throws Exception {
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + snapshot);
         var statement = connection.createStatement()) {
      for (String table : tables) {
        statement.executeUpdate("DELETE FROM " + table);
      }
    }
  }

  private static int labelCount(Path snapshot) throws Exception {
    try (SnapshotStore store = SnapshotStore.openForRead(snapshot.toString())) {
      return store.labelCount();
    }
  }

  /** Every enrichment row and every meta entry of a snapshot, as text, for comparing before and after. */
  private static String state(Path snapshot) throws Exception {
    List<String> out = new ArrayList<>();
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + snapshot);
         var statement = connection.createStatement()) {
      TreeMap<String, String> meta = new TreeMap<>();
      try (var rs = statement.executeQuery("SELECT key, value FROM meta")) {
        while (rs.next()) {
          meta.put(rs.getString(1), rs.getString(2));
        }
      }
      out.add(meta.toString());
      for (String table : List.of("label", "definition", "notation")) {
        List<String> rows = new ArrayList<>();
        try (var rs = statement.executeQuery("SELECT * FROM " + table)) {
          int columns = rs.getMetaData().getColumnCount();
          while (rs.next()) {
            StringBuilder row = new StringBuilder();
            for (int i = 1; i <= columns; i++) {
              row.append(rs.getString(i)).append('\t');
            }
            rows.add(row.toString());
          }
        }
        rows.sort(null);
        out.add(table + "=" + rows);
      }
    }
    try (SnapshotStore store = SnapshotStore.openForRead(snapshot.toString())) {
      out.add(store.normalizedContentHash(true));
    }
    return String.join("\n", out).getBytes(StandardCharsets.UTF_8).length + "\n" + String.join("\n", out);
  }

  @Test
  void missingOrDamagedTargetIsNeverRecreatedOrMutatedAndIncompleteLabelCliFails() throws Exception {
    // 1. Missing snapshot file: none of the three raw backfills recreates it, and all report failed=1.
    IngestJob.IngestResult ingested = ingest(null, "MISS");
    Path snapFile = ingested.snapshotFile();
    Path moved = tempDir.resolve("moved.sqlite");
    Files.move(snapFile, moved);
    assertTrue(!Files.exists(snapFile));

    for (IngestJob.BackfillSummary run : List.of(
        job().backfillLabelsFromRaw(catalog, snapshotDir, Set.of("MISS")),
        job().backfillDefinitionsFromRaw(catalog, snapshotDir, Set.of("MISS")),
        job().backfillNotationsFromRaw(catalog, snapshotDir, Set.of("MISS")))) {
      assertEquals(1, run.failed(), run.toString());
      assertEquals(0, run.filled(), run.toString());
      assertEquals(0, run.alreadyLabeled(), run.toString());
      assertTrue(!Files.exists(snapFile), "missing target must NEVER be recreated: " + run);
    }

    // 2. Damaged (hash-mismatched) snapshot file: exact file bytes stay identical across all three backfills.
    Files.move(moved, snapFile);
    forgetMarkers(snapFile);
    try (SnapshotStore s = SnapshotStore.openFile(snapFile.toString())) {
      s.addConcept(BASE + "corrupt", "Corrupt");
      s.materialize();
    }
    byte[] damagedBytes = Files.readAllBytes(snapFile);
    for (IngestJob.BackfillSummary run : List.of(
        job().backfillLabelsFromRaw(catalog, snapshotDir, Set.of("MISS")),
        job().backfillDefinitionsFromRaw(catalog, snapshotDir, Set.of("MISS")),
        job().backfillNotationsFromRaw(catalog, snapshotDir, Set.of("MISS")))) {
      assertEquals(1, run.failed(), run.toString());
      assertEquals(0, run.filled(), run.toString());
      org.junit.jupiter.api.Assertions.assertArrayEquals(damagedBytes, Files.readAllBytes(snapFile),
          "damaged target bytes must not be mutated: " + run);
    }

    // 3. Missing raw download separates missing input (noSubmission=1) from completed work, with zero file writes.
    IngestJob.IngestResult noRaw = ingest(null, "NORAW");
    forgetMarkers(noRaw.snapshotFile());
    Path rawDir = snapshotDir.resolve("NORAW").resolve("raw");
    try (var files = Files.list(rawDir)) {
      for (Path p : files.toList()) Files.deleteIfExists(p);
    }
    byte[] beforeNoRaw = Files.readAllBytes(noRaw.snapshotFile());
    IngestJob.BackfillSummary missingInput = job().backfillLabelsFromRaw(catalog, snapshotDir, Set.of("NORAW"));
    assertEquals(1, missingInput.noSubmission(), missingInput.toString());
    assertEquals(0, missingInput.filled(), missingInput.toString());
    assertEquals(0, missingInput.alreadyLabeled(), missingInput.toString());
    assertEquals(0, missingInput.failed(), missingInput.toString());
    org.junit.jupiter.api.Assertions.assertArrayEquals(beforeNoRaw, Files.readAllBytes(noRaw.snapshotFile()));

    // 4. CLI --backfill-labels-from-raw fails (throws IOException -> non-zero exit) when an archive is rejected.
    Path cliCat = tempDir.resolve("cli-catalog.sqlite");
    Path cliSnaps = tempDir.resolve("cli-snaps");
    try (CatalogStore c = CatalogStore.openFile(cliCat.toString())) {
      c.initSchema();
      IngestJob.IngestResult cliIngest = new IngestJob(new SubmissionSource() {
        @Override public OntologyAccess accessInfo(String a) { return new OntologyAccess("public", null); }
        @Override public List<Submission> listSubmissions(String a) { return List.of(latestSubmission(a)); }
        @Override public Submission latestSubmission(String a) { return new Submission(1, "v1", "2026-01-01", "OWL"); }
        @Override public Path download(String a, int id, Path d) throws IOException {
          Files.createDirectories(d);
          Path dest = d.resolve("src.owl");
          Files.copy(sourceOwl, dest, StandardCopyOption.REPLACE_EXISTING);
          return dest;
        }
      }).ingestLatest(c, "CLI", cliSnaps);
      forgetMarkers(cliIngest.snapshotFile());
      String fh = c.resolveLatest("CLI").orElseThrow().fileHash();
      Path cliRaw = cliSnaps.resolve("CLI").resolve("raw");
      try (var files = Files.list(cliRaw)) {
        for (Path p : files.toList()) Files.deleteIfExists(p);
      }
      Files.writeString(cliRaw.resolve(fh + ".raw"), "wrong archive bytes");
    }
    assertThrows(IOException.class, () -> IngestJob.main(new String[]{
        cliCat.toString(), cliSnaps.toString(), "--backfill-labels-from-raw"
    }));
  }

  @Test
  void aWriteFailureAlsoRollsBackSchemaUpgrades() throws Exception {
    Path file = ingest(null, "FAIL").snapshotFile();
    forgetMarkers(file);
    clear(file, "label");
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
         var stmt = db.createStatement()) {
      stmt.executeUpdate("DROP TABLE definition");
      stmt.executeUpdate("CREATE TRIGGER fail BEFORE INSERT ON label BEGIN SELECT RAISE(ABORT,'fault'); END");
    }
    byte[] before = Files.readAllBytes(file);
    assertEquals(1, job().backfillLabelsFromRaw(catalog, snapshotDir, Set.of()).failed());
    org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(file));
  }
}
