package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Imports a download does not bundle are fetched once, at ingest, archived beside the download under their SHA-256,
 * and listed in a manifest; every later re-extraction reads the archived bytes without the network.
 */
@Tag("integration")
class ImportArchiveIngestTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String EX = "http://example.org/imp#";
  private static final String PREFIXES = "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
      + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n";

  @TempDir Path dir;
  private ImportServer server;
  private CatalogStore catalog;
  private Path snapshots;
  private Path download;
  private String downloadName;
  private Submission submission;

  @BeforeEach
  void setUp() throws Exception {
    server = new ImportServer();
    catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString());
    catalog.initSchema();
    snapshots = dir.resolve("snapshots");
    submission = new Submission(1, "1", "2026-12-01", "OWL");
  }

  @AfterEach
  void tearDown() throws Exception {
    catalog.close();
    server.close();
  }

  @Test
  void readingRootDeclarationsNeverRequestsImports() throws Exception {
    String root = "https://example.org/root";
    String imported = server.url("peer.owl");
    for (String source : List.of(
        "Ontology(<" + root + "> Import(<" + imported + ">))",
        "Ontology: <" + root + ">\nImport: <" + imported + ">")) {
      Path file = Files.writeString(dir.resolve("root.owl"), source);
      assertEquals(root, SourceDeclaration.read(file, "OWL", "EX").iri());
    }
    assertEquals(0, server.requests());
  }

  private static String ontology(String iri, List<String> imports, String body) {
    StringBuilder out = new StringBuilder(PREFIXES).append("<").append(iri).append("> a owl:Ontology");
    for (String i : imports) out.append(" ; owl:imports <").append(i).append(">");
    return out.append(" .\n").append(body).toString();
  }

  private static String labelledClass(String name, String label) {
    return "<" + EX + name + "> a owl:Class ; rdfs:label \"" + label + "\"@en .\n";
  }

  private static String subclass(String child, String parent) {
    return "<" + EX + child + "> rdfs:subClassOf <" + EX + parent + "> .\n";
  }

  private void root(String content) throws IOException {
    download = dir.resolve("source").resolve("root.ttl");
    Files.createDirectories(download.getParent());
    Files.writeString(download, content);
    downloadName = "root.ttl";
  }

  private SubmissionSource source() {
    return new SubmissionSource() {
      @Override
      public OntologyAccess accessInfo(String acronym) {
        return new OntologyAccess("public", null);
      }

      @Override
      public List<Submission> listSubmissions(String acronym) {
        return List.of(submission);
      }

      @Override
      public Submission latestSubmission(String acronym) {
        return submission;
      }

      @Override
      public Path download(String acronym, int submissionId, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        Path dest = targetDir.resolve(downloadName);
        Files.copy(download, dest, StandardCopyOption.REPLACE_EXISTING);
        return dest;
      }
    };
  }

  private IngestJob job() {
    return new IngestJob(source()).withImportFetcher(
        new ImportFetcher(Duration.ofSeconds(5), Duration.ofSeconds(10), 3, 1 << 20));
  }

  private IngestJob.IngestResult ingest() throws Exception {
    return job().ingestLatest(catalog, "IMP", snapshots);
  }

  private IngestJob.MaintenanceTarget target() throws Exception {
    List<IngestJob.MaintenanceTarget> targets = IngestJob.maintenanceTargets(catalog, snapshots, Set.of("IMP"), true);
    assertEquals(1, targets.size());
    return targets.get(0);
  }

  private Path importsDir() throws Exception {
    return target().rawDir().resolve(ImportArchive.DIRECTORY);
  }

  private static JsonNode meta(Path snapshot, String key) throws Exception {
    try (SnapshotStore s = SnapshotStore.openForRead(snapshot.toString())) {
      return JSON.readTree(s.getMeta(key).orElseThrow());
    }
  }

  private record Content(List<String> concepts, List<String> edges, List<String> labels) {
    static Content of(SnapshotStore s) throws Exception {
      return new Content(
          s.allConceptStates().stream().map(c -> c.iri() + '\t' + c.prefLabel()).sorted().toList(),
          s.allEdgesWithPredicates().stream().map(e -> String.join("\t", e)).sorted().toList(),
          s.allLabels().stream().map(Object::toString).sorted().toList());
    }
  }

  private static Content content(Path snapshot) throws Exception {
    try (SnapshotStore s = SnapshotStore.openForRead(snapshot.toString())) {
      return Content.of(s);
    }
  }

  /** Re-extracts the held snapshot offline, asserting the network is not touched, and returns what it read. */
  private Content replayed(String expectedVersionId) throws Exception {
    int before = server.requests();
    try (SnapshotStore into = SnapshotStore.openInMemory()) {
      assertEquals(expectedVersionId, job().replayInto(target(), into));
      assertEquals(before, server.requests(), "a replay makes no HTTP request");
      return Content.of(into);
    }
  }

  private static final String ANONYMOUS = """
      <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
               xmlns:owl="http://www.w3.org/2002/07/owl#"
               xmlns:rdfs="http://www.w3.org/2000/01/rdf-schema#">
        <owl:Class rdf:about="http://example.org/imp#A">
          <rdfs:label xml:lang="en">Alpha</rdfs:label>
        </owl:Class>
      </rdf:RDF>
      """;

  @Test
  void directAnonymousLeafIsVerifiedAtCaptureAndAgainDuringOfflineReplay() throws Exception {
    server.serve("leaf.rdf", ANONYMOUS);
    String leaf = server.url("leaf.rdf");
    root(ontology("http://example.org/root", List.of(leaf), labelledClass("R", "Root")));
    var result = ingest();
    var captured = meta(result.snapshotFile(), ExtractionProvenance.META_IMPORTS);
    assertEquals(0, captured.path("missing").size(), captured.toString());
    assertEquals(1, captured.path("loaded").size());
    var row = captured.path("loaded").get(0);
    assertEquals("anonymous-leaf-v1", row.path("verification").asText());
    assertTrue(row.path("ontologyIri").isNull());
    assertEquals(leaf, row.path("document").asText());
    assertEquals(2, row.path("axioms").asInt());
    assertFalse(row.path("mergedInto").asText().isBlank());
    assertEquals(captured.path("requests").get(0).path("sha256"), row.path("sha256"));
    int before = server.requests();
    try (var into = SnapshotStore.openInMemory()) {
      assertEquals(result.versionId(), job().replayInto(target(), into));
      var replay = JSON.readTree(into.getMeta(ExtractionProvenance.META_IMPORTS).orElseThrow());
      assertEquals(captured.path("loaded"), replay.path("loaded"));
      assertEquals(0, replay.path("missing").size());
      assertEquals(before, server.requests());
    }
  }

  @Test
  void transitiveMergeCannotBeCreditedToTheRootEvenIfItsAxiomsArePresent() throws Exception {
    server.serve("leaf.rdf", ANONYMOUS);
    String leaf = server.url("leaf.rdf");
    server.serve("middle.ttl", ontology("http://example.org/middle", List.of(leaf), labelledClass("B", "Beta")));
    root(ontology("http://example.org/root", List.of(server.url("middle.ttl")), labelledClass("A", "Alpha")));
    var record = meta(ingest().snapshotFile(), ExtractionProvenance.META_IMPORTS);
    assertEquals(1, record.path("missing").size(), record.toString());
    assertEquals(leaf, record.path("missing").get(0).path("requestedIri").asText());
    assertEquals("unconfirmed-load", record.path("missing").get(0).path("reason").asText());
  }

  @Test
  void directAndTransitiveImportsAreFetchedArchivedAndListedInASortedManifest() throws Exception {
    server.serve("a.ttl", ontology("http://example.org/a", List.of(server.url("b.ttl")),
        labelledClass("A", "Alpha") + subclass("A", "B")));
    server.serve("b.ttl", ontology("http://example.org/b", List.of(), labelledClass("B", "Beta")));
    root(ontology("http://example.org/root", List.of(server.url("a.ttl")),
        labelledClass("R", "Root") + subclass("R", "A")));
    IngestJob.IngestResult result = ingest();

    try (SnapshotStore s = SnapshotStore.openForRead(result.snapshotFile().toString())) {
      assertEquals(SnapshotStore.CONTENT_FORMAT_V2, s.contentFormat());
      assertEquals(result.versionId(), s.normalizedContentHash(true));
    }
    Content held = content(result.snapshotFile());
    assertTrue(held.concepts().contains(EX + "B\tBeta"), held.concepts().toString());

    JsonNode imports = meta(result.snapshotFile(), ExtractionProvenance.META_IMPORTS);
    String manifestName = imports.path("manifest").asText();
    String rawHash = imports.path("rawFileHash").asText();
    assertTrue(manifestName.matches(rawHash + "-[0-9a-f]{64}\\.json"), manifestName);
    JsonNode manifest = JSON.readTree(importsDir().resolve(manifestName).toFile());
    assertEquals(ImportArchive.MANIFEST_FORMAT, manifest.path("format").asText());
    assertEquals(rawHash, manifest.path("rawFileHash").asText());
    List<String> requested = new ArrayList<>();
    for (JsonNode f : manifest.path("fetched")) {
      requested.add(f.path("requestedIri").asText());
      assertEquals(f.path("requestedIri").asText(), f.path("finalUrl").asText());
      assertTrue(f.path("bytes").asLong() > 0);
      assertNotNull(f.path("fetchedAt").asText());
      Path archived = importsDir().resolve(f.path("sha256").asText() + ".gz");
      assertEquals(f.path("sha256").asText(), ImportArchive.sha256OfGzip(archived));
    }
    assertEquals(List.of(server.url("a.ttl"), server.url("b.ttl")), requested, "both, sorted by requested IRI");
    assertEquals(0, manifest.path("missing").size());

    JsonNode provenance = meta(result.snapshotFile(), ExtractionProvenance.META_KEY);
    assertEquals(DocumentBase.DETERMINISTIC, provenance.path("basePolicy").asText());
  }

  @Test
  void aReplayAfterTheUpstreamChangesReproducesTheReleaseWithoutTheNetwork() throws Exception {
    server.serve("a.ttl", ontology("http://example.org/a", List.of(), labelledClass("A", "Alpha")));
    root(ontology("http://example.org/root", List.of(server.url("a.ttl")),
        labelledClass("R", "Root") + subclass("R", "A")));
    IngestJob.IngestResult result = ingest();
    Content held = content(result.snapshotFile());

    // The publisher renames and extends the imported ontology after the release was ingested.
    server.serve("a.ttl", ontology("http://example.org/a", List.of(),
        labelledClass("A", "Renamed") + labelledClass("Extra", "Extra") + subclass("A", "Extra")));
    assertEquals(held, replayed(result.versionId()));

    // A label backfill takes the same path and finds no drift.
    try (SnapshotStore s = SnapshotStore.openFile(result.snapshotFile().toString())) {
      s.deleteMeta("labels_backfilled");
    }
    int before = server.requests();
    IngestJob.BackfillSummary sum = job().backfillLabelsFromRaw(catalog, snapshots, Set.of("IMP"));
    assertEquals(1, sum.filled(), sum.toString());
    assertEquals(0, sum.drifted(), sum.toString());
    assertEquals(0, sum.failed(), sum.toString());
    assertEquals(before, server.requests());
  }

  @Test
  void anImportThatWasMissingStaysMissingOnReplayEvenOnceItIsServed() throws Exception {
    root(ontology("http://example.org/root", List.of(server.url("gone.ttl")), labelledClass("R", "Root")));
    IngestJob.IngestResult result = ingest();
    JsonNode imports = meta(result.snapshotFile(), ExtractionProvenance.META_IMPORTS);
    assertEquals(server.url("gone.ttl"), imports.path("missing").get(0).path("requestedIri").asText());
    assertEquals("http-404", imports.path("missing").get(0).path("reason").asText());
    JsonNode manifest = JSON.readTree(importsDir().resolve(imports.path("manifest").asText()).toFile());
    assertEquals("http-404", manifest.path("missing").get(0).path("reason").asText());
    Content held = content(result.snapshotFile());

    server.serve("gone.ttl", ontology("http://example.org/gone", List.of(), labelledClass("G", "Now served")));
    Content replay = replayed(result.versionId());
    assertEquals(held, replay);
    assertFalse(replay.concepts().stream().anyMatch(c -> c.startsWith(EX + "G")));
  }

  @Test
  void aTamperedArchivedImportIsRefusedAndNothingIsWritten() throws Exception {
    server.serve("a.ttl", ontology("http://example.org/a", List.of(),
        labelledClass("A", "Alpha") + "<" + EX + "A> <http://purl.obolibrary.org/obo/IAO_0000115> \"An A.\"@en .\n"));
    root(ontology("http://example.org/root", List.of(server.url("a.ttl")), labelledClass("R", "Root")));
    IngestJob.IngestResult result = ingest();
    Path archived;
    try (var files = Files.list(importsDir())) {
      archived = files.filter(f -> f.getFileName().toString().endsWith(".gz")).findFirst().orElseThrow();
    }
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(archived))) {
      out.write(ontology("http://example.org/a", List.of(), labelledClass("A", "Forged"))
          .getBytes(StandardCharsets.UTF_8));
    }
    try (SnapshotStore s = SnapshotStore.openFile(result.snapshotFile().toString())) {
      s.deleteMeta("definitionsBackfilled");
    }
    String before = IngestJob.sha256(result.snapshotFile());

    try (SnapshotStore into = SnapshotStore.openInMemory()) {
      IOException refused = assertThrows(IOException.class, () -> job().replayInto(target(), into));
      assertTrue(refused.getMessage().contains("other bytes"), refused.getMessage());
    }
    IngestJob.BackfillSummary sum = job().backfillDefinitionsFromRaw(catalog, snapshots, Set.of("IMP"));
    assertEquals(1, sum.failed(), sum.toString());
    assertEquals(before, IngestJob.sha256(result.snapshotFile()), "the snapshot is untouched");
  }

  @Test
  void aBundledArchiveMemberWinsOverTheWeb() throws Exception {
    server.serve("a.ttl", ontology("http://example.org/a", List.of(), labelledClass("A", "From the web")));
    String importIri = server.url("a.ttl");
    Path zip = dir.resolve("source").resolve("release.zip");
    Files.createDirectories(zip.getParent());
    try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
      put(out, "root.ttl", ontology("http://example.org/root", List.of(importIri),
          labelledClass("R", "Root") + subclass("R", "A")));
      put(out, "imports/a.ttl", ontology("http://example.org/a", List.of(), labelledClass("A", "Bundled")));
      put(out, "catalog-v001.xml", "<?xml version=\"1.0\"?>\n"
          + "<catalog xmlns=\"urn:oasis:names:tc:entity:xmlns:xml:catalog\">\n"
          + "  <uri name=\"" + importIri + "\" uri=\"imports/a.ttl\"/>\n</catalog>\n");
    }
    download = zip;
    downloadName = "release.zip";
    submission = new Submission(1, "1", "2026-12-01", "OWL", "root.ttl");
    IngestJob.IngestResult result = ingest();

    assertEquals(0, server.requests(), "the bundled member is read, not the web");
    Content held = content(result.snapshotFile());
    assertTrue(held.concepts().contains(EX + "A\tBundled"), held.concepts().toString());
    JsonNode imports = meta(result.snapshotFile(), ExtractionProvenance.META_IMPORTS);
    JsonNode loaded = imports.path("loaded").get(0);
    assertEquals("local", loaded.path("origin").asText());
    assertEquals("imports/a.ttl", loaded.path("member").asText());
    assertEquals(importIri, loaded.path("document").asText(), "read under the IRI that named it");
    assertTrue(imports.path("manifest").isNull(), "nothing needed the network, so no manifest is kept");
    assertEquals(held, replayed(result.versionId()));
  }

  private static void put(ZipOutputStream out, String name, String content) throws IOException {
    out.putNextEntry(new ZipEntry(name));
    out.write(content.getBytes(StandardCharsets.UTF_8));
    out.closeEntry();
  }

  @Test
  void aFileImportIsRefusedAndNothingIsRead() throws Exception {
    root(ontology("http://example.org/root", List.of("file:///etc/passwd"), labelledClass("R", "Root")));
    IngestJob.IngestResult result = ingest();
    JsonNode imports = meta(result.snapshotFile(), ExtractionProvenance.META_IMPORTS);
    assertEquals("file:///etc/passwd", imports.path("missing").get(0).path("requestedIri").asText());
    assertEquals("refused-scheme", imports.path("missing").get(0).path("reason").asText());
    assertEquals(0, imports.path("loaded").size());
    try (var files = Files.list(importsDir())) {
      assertEquals(1, files.count(), "only the manifest; nothing was archived");
    }
    assertEquals(content(result.snapshotFile()), replayed(result.versionId()));
  }

  @Test
  void aLegacySnapshotThatImportsFromTheWebIsRefusedUnlessTheOperatorOptsIn() throws Exception {
    server.serve("a.ttl", ontology("http://example.org/a", List.of(),
        labelledClass("A", "Alpha") + "<" + EX + "A> <http://purl.obolibrary.org/obo/IAO_0000115> \"An A.\"@en .\n"));
    root(ontology("http://example.org/root", List.of(server.url("a.ttl")), labelledClass("R", "Root")));
    IngestJob.IngestResult result = ingest();
    // A snapshot extracted before import manifests records neither the imports it read nor its base.
    try (SnapshotStore s = SnapshotStore.openFile(result.snapshotFile().toString())) {
      s.deleteMeta(ExtractionProvenance.META_IMPORTS);
      s.deleteMeta(ExtractionProvenance.META_KEY);
      s.deleteMeta("definitionsBackfilled");
    }
    String before = IngestJob.sha256(result.snapshotFile());
    int requests = server.requests();

    IngestJob.BackfillSummary refused = job().backfillDefinitionsFromRaw(catalog, snapshots, Set.of("IMP"));
    assertEquals(1, refused.failed(), refused.toString());
    assertEquals(1, refused.unarchivedImports(), refused.toString());
    assertEquals(before, IngestJob.sha256(result.snapshotFile()));
    assertEquals(requests, server.requests(), "an offline legacy replay fetches nothing");

    IngestJob.BackfillSummary live = job().withLegacyLiveImports(true)
        .backfillDefinitionsFromRaw(catalog, snapshots, Set.of("IMP"));
    assertEquals(0, live.failed(), live.toString());
    assertEquals(1, live.filled(), live.toString());
    assertTrue(server.requests() > requests, "the operator chose to fetch it again");
  }

  private static List<String> names(Path directory) throws IOException {
    try (var files = Files.list(directory)) {
      return files.map(f -> f.getFileName().toString()).sorted().toList();
    }
  }

  @Test
  void aRefreshCandidateIsApprovedWithItsArchivedImportsAndPublishesThem() throws Exception {
    root(ontology("http://example.org/root", List.of(), labelledClass("R", "Root")));
    String base = ingest().versionId();
    Path live = dir.resolve("catalog.sqlite");
    Path search = dir.resolve("index.sqlite");
    try (var index = org.metadatacenter.terms.store.SearchIndexStore.openFile(search.toString())) {
      index.initSchema();
      new SearchIndexJob(catalog, index).indexOntology("IMP", true, 0);
    }
    catalog.close();

    server.serve("a.ttl", ontology("http://example.org/a", List.of(), labelledClass("A", "Alpha")));
    root(ontology("http://example.org/root", List.of(server.url("a.ttl")),
        labelledClass("R", "Root") + subclass("R", "A")));
    Path work = Files.createDirectory(dir.resolve("staging"));
    var staged = RefreshCandidate.stage(live, work, "IMP", base, source(), submission, "1");
    assertEquals("Ready", staged.status(), staged.detail());
    Path stagedImports = work.resolve(staged.approval()).resolve("snapshots").resolve("IMP").resolve("raw")
        .resolve(ImportArchive.DIRECTORY);
    List<String> archived = names(stagedImports);
    assertEquals(2, archived.size(), "one document and its manifest: " + archived);

    // The approval covers the imports: a candidate whose archived import changed is refused.
    Path document = stagedImports.resolve(archived.stream().filter(n -> n.endsWith(".gz")).findFirst().orElseThrow());
    byte[] original = Files.readAllBytes(document);
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(document))) {
      out.write("forged".getBytes(StandardCharsets.UTF_8));
    }
    assertThrows(IOException.class, () -> RefreshCandidate.activate(live, search, work, "IMP", base,
        staged.approval()));
    Files.write(document, original);

    RefreshCandidate.activate(live, search, work, "IMP", base, staged.approval());
    catalog = CatalogStore.openFile(live.toString());
    assertEquals(staged.version(), catalog.resolveLatest("IMP").orElseThrow().versionId());
    assertEquals(archived, names(importsDir()), "the live store holds what was approved");
    server.remove("a.ttl");
    Path promoted = dir.resolve(catalog.resolveLatest("IMP").orElseThrow().requireFilePath());
    assertEquals(content(promoted), replayed(staged.version()));
  }

  @Test
  void anImportFreeReleaseKeepsNoManifestAndReplaysStrictly() throws Exception {
    root(ontology("http://example.org/root", List.of(), labelledClass("R", "Root")));
    IngestJob.IngestResult result = ingest();
    JsonNode imports = meta(result.snapshotFile(), ExtractionProvenance.META_IMPORTS);
    assertTrue(imports.path("manifest").isNull());
    assertEquals(ImportSession.Mode.CAPTURE.label(), imports.path("mode").asText());
    assertFalse(Files.exists(importsDir()));
    try (SnapshotStore s = SnapshotStore.openForRead(result.snapshotFile().toString())) {
      assertTrue(ImportSession.capturedWithoutImports(s));
      assertNull(ImportSession.recordedManifest(s));
    }
    assertEquals(content(result.snapshotFile()), replayed(result.versionId()));
  }

  private static String skosNotation(String name, String code) {
    return "<" + EX + name + "> <http://www.w3.org/2004/02/skos/core#notation> \"" + code + "\" .\n";
  }

  @Test
  void notationBackfillNeverCertifiesEmptyMapFromRootOnlyTextWhenImportsExist() throws Exception {
    // 1. Transitive archived import (root -> a -> b): neither root nor a mentions notation; only b carries skos:notation.
    server.serve("b.ttl", ontology("http://example.org/b", List.of(),
        labelledClass("B", "Beta") + skosNotation("B", "TR-9")));
    server.serve("a.ttl", ontology("http://example.org/a", List.of(server.url("b.ttl")),
        labelledClass("A", "Alpha") + subclass("A", "B")));
    root(ontology("http://example.org/root", List.of(server.url("a.ttl")),
        labelledClass("R", "Root") + subclass("R", "A")));
    IngestJob.IngestResult transitive = ingest();
    // Wipe notations & marker to trigger raw backfill without network.
    try (SnapshotStore s = SnapshotStore.openFile(transitive.snapshotFile().toString())) {
      s.replaceNotations(List.of(), "cleared", null, "2026-01-01");
      s.deleteMeta("notationsBackfilled");
    }
    int requestsBefore = server.requests();
    IngestJob.BackfillSummary sumTrans = job().backfillNotationsFromRaw(catalog, snapshots, Set.of("IMP"));
    assertEquals(0, sumTrans.failed(), sumTrans.toString());
    assertEquals(1, sumTrans.filled(), sumTrans.toString());
    assertEquals(requestsBefore, server.requests(), "must read archived imports offline");
    try (SnapshotStore s = SnapshotStore.openForRead(transitive.snapshotFile().toString())) {
      assertEquals(List.of("TR-9"),
          s.notations(EX + "B").stream().map(SnapshotStore.NotationEntry::value).toList(),
          "imported transitive notation must be captured even when root has no notation marker");
    }

    // 2. Bundled ZIP archive: root has no notation text, bundled sibling has skos:notation.
    Path zip = dir.resolve("source").resolve("bundle.zip");
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
      zos.putNextEntry(new ZipEntry("main.ttl"));
      zos.write(ontology("http://example.org/bundle-root", List.of("http://example.org/bundle-imp"),
          labelledClass("R", "Root")).getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
      zos.putNextEntry(new ZipEntry("imp.ttl"));
      zos.write(ontology("http://example.org/bundle-imp", List.of(),
          labelledClass("I", "Imported") + skosNotation("I", "BND-7")).getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
    }
    download = zip;
    downloadName = "bundle.zip";
    submission = new Submission(2, "2", "2026-12-02", "OWL", "main.ttl");
    IngestJob.IngestResult bundled = job().ingestLatest(catalog, "BND", snapshots);
    try (SnapshotStore s = SnapshotStore.openFile(bundled.snapshotFile().toString())) {
      s.replaceNotations(List.of(), "cleared", null, "2026-01-01");
      s.deleteMeta("notationsBackfilled");
    }
    IngestJob.BackfillSummary sumBnd = job().backfillNotationsFromRaw(catalog, snapshots, Set.of("BND"));
    assertEquals(0, sumBnd.failed(), sumBnd.toString());
    assertEquals(1, sumBnd.filled(), sumBnd.toString());
    try (SnapshotStore s = SnapshotStore.openForRead(bundled.snapshotFile().toString())) {
      assertEquals(List.of("BND-7"),
          s.notations(EX + "I").stream().map(SnapshotStore.NotationEntry::value).toList());
    }

    // 3. Pre-manifest legacy download with unarchived owl:imports and NO notation text in root (Extra.java).
    // Must refuse replay without clearing existing notation HAD-1 or marking capture complete!
    Path legDir = Files.createDirectories(snapshots.resolve("LEG").resolve("raw"));
    Path legSnap = snapshots.resolve("LEG").resolve("old.sqlite");
    String legTtl = ontology("http://example.org/leg", List.of("https://example.org/unarchived.owl"),
        labelledClass("L", "Legacy"));
    byte[] legBytes = legTtl.getBytes(StandardCharsets.UTF_8);
    String legHash = java.util.HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(legBytes));
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(legDir.resolve(legHash + ".gz")))) {
      out.write(legBytes);
    }
    String legId;
    String beforeDigest;
    try (SnapshotStore s = SnapshotStore.openFile(legSnap.toString())) {
      s.initSchema();
      s.addConcept(EX + "L", "Legacy");
      s.materialize();
      beforeDigest = s.replaceNotations(List.of(new SnapshotStore.NotationRow(EX + "L", "skos:notation", "HAD-1")),
          "older", null, "2025");
      legId = s.normalizedContentHash(true);
    }
    catalog.upsertOntology(new CatalogStore.OntologyInfo("LEG", "Legacy", "http://example.org/leg", "OWL"));
    catalog.addSnapshot(new CatalogStore.SnapshotInfo(legId, "LEG", "1", null, "2025-01-01",
        "OWL", "flat", 1, 0, dir.relativize(legSnap).toString(), legHash, "open"));
    catalog.setTag("LEG", CatalogStore.TAG_LATEST, legId);

    IngestJob.BackfillSummary sumLeg = new IngestJob(null).backfillNotationsFromRaw(catalog, snapshots, Set.of("LEG"));
    assertEquals(1, sumLeg.failed(), "unarchived import must be refused: " + sumLeg);
    assertEquals(0, sumLeg.filled(), sumLeg.toString());
    try (SnapshotStore s = SnapshotStore.openForRead(legSnap.toString())) {
      assertEquals(List.of("HAD-1"),
          s.notations(EX + "L").stream().map(SnapshotStore.NotationEntry::value).toList(),
          "existing notation must remain untouched after refusal");
      assertEquals(beforeDigest, s.notationMapDigest());
      assertTrue(s.getMeta("notationsBackfilled").isEmpty(), "marker must not be written on refusal");
    }

    // 4. Control: genuinely import-free, notation-free file legitimately certifies an empty captured map.
    root(ontology("http://example.org/plain", List.of(), labelledClass("P", "Plain")));
    submission = new Submission(3, "3", "2026-12-03", "OWL");
    IngestJob.IngestResult plain = job().ingestLatest(catalog, "PLN", snapshots);
    try (SnapshotStore s = SnapshotStore.openFile(plain.snapshotFile().toString())) {
      s.deleteMeta("notationsBackfilled");
      s.deleteMeta(SnapshotStore.META_NOTATION_CAPTURE);
    }
    IngestJob.BackfillSummary sumPln = job().backfillNotationsFromRaw(catalog, snapshots, Set.of("PLN"));
    assertEquals(0, sumPln.failed(), sumPln.toString());
    try (SnapshotStore s = SnapshotStore.openForRead(plain.snapshotFile().toString())) {
      assertTrue(s.notationsCaptured());
      assertEquals(0, s.notationCount());
      assertTrue(s.getMeta("notationsBackfilled").isPresent());
    }
  }
}
