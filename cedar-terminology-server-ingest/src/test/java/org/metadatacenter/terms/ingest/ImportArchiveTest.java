package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The archive keeps each fetched import under the SHA-256 of its bytes and refuses any file that does not match. */
class ImportArchiveTest {

  private static final String RAW = "a".repeat(64);

  @TempDir Path dir;

  private Path document(String name, String content) throws IOException {
    Path file = dir.resolve(name);
    Files.writeString(file, content);
    return file;
  }

  private ImportArchive.FetchedImport kept(ImportArchive archive, String iri, String content) throws IOException {
    Path file = document(iri.replaceAll("\\W", "_"), content);
    String sha = ImportArchive.sha256(file);
    archive.keep(file, sha);
    return new ImportArchive.FetchedImport(iri, iri, sha, Files.size(file), "text/turtle", "2026-12-20T00:00:00Z");
  }

  @Test
  void aManifestIsWrittenSortedAndNamedByItsBytes() throws Exception {
    ImportArchive archive = new ImportArchive(dir.resolve("raw"));
    ImportArchive.FetchedImport b = kept(archive, "http://example.org/b", "B");
    ImportArchive.FetchedImport a = kept(archive, "http://example.org/a", "A");
    var missing = List.of(new ImportArchive.MissingImport("http://example.org/z", "http-404"),
        new ImportArchive.MissingImport("http://example.org/y", "timeout"));
    ImportArchive.Manifest first = archive.write(RAW, List.of(b, a), missing, List.of());
    byte[] bytes = Files.readAllBytes(archive.directory().resolve(first.name()));
    ImportArchive.Manifest second = archive.write(RAW, List.of(a, b), List.of(missing.get(1), missing.get(0)),
        List.of());
    assertEquals(first.name(), second.name(), "the order of the inputs changes nothing");
    assertArrayEquals(bytes, Files.readAllBytes(archive.directory().resolve(second.name())));
    assertEquals(List.of(a, b), first.fetched());
    assertEquals("http://example.org/y", first.missing().get(0).requestedIri());
    assertTrue(first.name().matches(RAW + "-[0-9a-f]{64}\\.json"));
    assertEquals(first.name().substring(65, 129), ImportArchive.sha256(archive.directory().resolve(first.name())));

    ImportArchive.Manifest read = archive.read(first.name(), RAW);
    assertEquals(first, read);
    assertEquals(a, read.fetched("http://example.org/a"));
    assertEquals("timeout", read.missing("http://example.org/y").reason());
  }

  @Test
  void aManifestIsReadOnlyIfItsBytesAndItsDownloadMatch() throws Exception {
    ImportArchive archive = new ImportArchive(dir.resolve("raw"));
    ImportArchive.Manifest m = archive.write(RAW, List.of(kept(archive, "http://example.org/a", "A")), List.of(),
        List.of());
    assertThrows(IOException.class, () -> archive.read(m.name(), "b".repeat(64)), "another download's");
    assertThrows(IOException.class, () -> archive.read("manifest.json", RAW), "not a manifest name");
    Path file = archive.directory().resolve(m.name());
    Files.writeString(file, Files.readString(file).replace("text/turtle", "text/plain"));
    IOException tampered = assertThrows(IOException.class, () -> archive.read(m.name(), RAW));
    assertTrue(tampered.getMessage().contains("other bytes"), tampered.getMessage());
  }

  @Test
  void anArchivedDocumentIsExpandedOnlyIfItHoldsItsBytes() throws Exception {
    ImportArchive archive = new ImportArchive(dir.resolve("raw"));
    ImportArchive.FetchedImport a = kept(archive, "http://example.org/a", "Alpha");
    Path work = Files.createDirectories(dir.resolve("work"));
    assertEquals("Alpha", Files.readString(archive.expandVerified(a.sha256(), a.bytes(), work)));
    assertThrows(IOException.class, () -> archive.expandVerified(a.sha256(), a.bytes() + 1, work), "other length");

    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(archive.document(a.sha256())))) {
      out.write("Forged".getBytes(StandardCharsets.UTF_8));
    }
    assertThrows(IOException.class, () -> archive.expandVerified(a.sha256(), a.bytes(), work));
    Files.writeString(archive.document(a.sha256()), "not gzip");
    assertThrows(IOException.class, () -> archive.expandVerified(a.sha256(), a.bytes(), work));
    Files.delete(archive.document(a.sha256()));
    assertThrows(IOException.class, () -> archive.expandVerified(a.sha256(), a.bytes(), work));
    try (var left = Files.list(work)) {
      assertEquals(1, left.count(), "only the verified expansion; every refused one was removed");
    }

    // Keeping the document again restores it; a file already holding the bytes is kept as it is.
    kept(archive, "http://example.org/a", "Alpha");
    long modified = Files.getLastModifiedTime(archive.document(a.sha256())).toMillis();
    kept(archive, "http://example.org/a", "Alpha");
    assertEquals(modified, Files.getLastModifiedTime(archive.document(a.sha256())).toMillis());
    Files.delete(archive.document(a.sha256()));
    assertThrows(IOException.class, () -> archive.keep(document("other", "Other"), a.sha256()),
        "bytes that do not hash to the name are never kept");
    assertTrue(Files.notExists(archive.document(a.sha256())));
  }

  @Test
  void aCaptureIsPublishedOnlyWhenEveryFileIsAccountedFor() throws Exception {
    ImportArchive archive = new ImportArchive(dir.resolve("raw"));
    assertEquals(List.of(), archive.verifiedCapture(RAW), "no directory, nothing to publish");
    ImportArchive.FetchedImport a = kept(archive, "http://example.org/a", "A");
    ImportArchive.Manifest m = archive.write(RAW, List.of(a), List.of(), List.of());
    assertEquals(List.of(archive.document(a.sha256()), archive.directory().resolve(m.name())),
        archive.verifiedCapture(RAW), "documents first, then the manifest");

    Path stray = archive.directory().resolve("stray.txt");
    Files.writeString(stray, "?");
    assertThrows(IOException.class, () -> archive.verifiedCapture(RAW));
    Files.delete(stray);
    assertThrows(IOException.class, () -> archive.verifiedCapture("b".repeat(64)), "another download's manifest");
    Files.delete(archive.document(a.sha256()));
    assertThrows(IOException.class, () -> archive.verifiedCapture(RAW), "a named document is gone");
  }
}
