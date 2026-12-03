package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A store opened to serve refuses every read once it is closed.
 *
 * Each thread reads on a connection of its own, opened the first time it asks. A closed store used
 * to open one for any thread that had none, and nothing closed it afterwards, because the store's
 * owner had already closed the store. Two kinds of thread are checked for each read: the one that
 * read before the close and holds a connection, and one that never read and would have opened one.
 */
public class ReadAfterCloseTest {

  @Test
  public void aClosedSnapshotRefusesConceptReads(@TempDir Path dir) throws Exception {
    SnapshotStore store = SnapshotStore.openForRead(writeSnapshot(dir).toString());
    assertTrue(store.contains("http://ex/a"));
    store.close();

    int takenByAll = ReadConnections.takenByAll();
    assertRefused(() -> store.contains("http://ex/a"));
    assertRefusedOnAnotherThread(() -> store.contains("http://ex/a"));
    assertRefusedOnAnotherThread(store::roots);
    assertEquals(takenByAll, ReadConnections.takenByAll(), "a refused read took a connection");
  }

  @Test
  public void aClosedSnapshotRefusesPropertyReads(@TempDir Path dir) throws Exception {
    SnapshotStore store = SnapshotStore.openForRead(writeSnapshot(dir).toString());
    assertTrue(store.properties().available());
    store.close();

    assertRefused(() -> store.properties().available());
    assertRefusedOnAnotherThread(() -> store.properties().count());
  }

  @Test
  public void aClosedSearchIndexRefusesTermReads(@TempDir Path dir) throws Exception {
    SearchIndexStore index = SearchIndexStore.openForRead(writeIndex(dir).toString());
    assertEquals("hash-v1", index.indexedVersion("EX").orElseThrow());
    index.close();

    assertRefused(() -> index.indexedVersion("EX"));
    assertRefusedOnAnotherThread(() -> index.indexedVersion("EX"));
    assertRefusedOnAnotherThread(() -> index.term("EX", "http://ex/melanoma"));
  }

  @Test
  public void aClosedSearchIndexRefusesPropertyReads(@TempDir Path dir) throws Exception {
    SearchIndexStore index = SearchIndexStore.openForRead(writeIndex(dir).toString());
    assertEquals("hash-v1", index.properties().version("EX").orElseThrow());
    index.close();

    assertRefused(() -> index.properties().version("EX"));
    assertRefusedOnAnotherThread(() -> index.properties().version("EX"));
  }

  @Test
  public void aClosedCatalogRefusesReads(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("catalog.sqlite");
    try (CatalogStore writer = CatalogStore.openFile(file.toString())) {
      writer.initSchema();
      writer.upsertOntology(new CatalogStore.OntologyInfo("EX", "Example", null, "OWL"));
    }
    CatalogStore catalog = CatalogStore.openForRead(file.toString());
    assertEquals(1, catalog.listOntologies().size());
    catalog.close();

    assertRefused(catalog::listOntologies);
    assertRefusedOnAnotherThread(catalog::listOntologies);
  }

  @Test
  public void theRefusalNamesTheClosedFile(@TempDir Path dir) throws Exception {
    Path file = writeSnapshot(dir);
    SnapshotStore store = SnapshotStore.openForRead(file.toString());
    store.close();
    IllegalStateException refused = assertThrows(IllegalStateException.class, store::roots);
    assertEquals("The store at " + file + " is closed; open it again to read it", refused.getMessage());
  }

  @Test
  public void closingAServedStoreTwiceIsHarmless(@TempDir Path dir) throws Exception {
    SnapshotStore store = SnapshotStore.openForRead(writeSnapshot(dir).toString());
    store.roots();
    store.close();
    int takenByAll = ReadConnections.takenByAll();
    store.close();
    assertEquals(takenByAll, ReadConnections.takenByAll(), "a second close gave back connections twice");
  }

  @FunctionalInterface
  private interface Read {
    Object run() throws Exception;
  }

  private static void assertRefused(Read read) {
    assertThrows(IllegalStateException.class, read::run);
  }

  /** A thread that never read from the store is the one that used to open a connection. */
  private static void assertRefusedOnAnotherThread(Read read) throws InterruptedException {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    Thread reader = new Thread(() -> {
      try {
        read.run();
      } catch (Throwable t) {
        thrown.set(t);
      }
    });
    reader.start();
    reader.join();
    assertInstanceOf(IllegalStateException.class, thrown.get(), "a new thread read from a closed store");
  }

  private static Path writeSnapshot(Path dir) throws Exception {
    Path file = dir.resolve("snapshot.sqlite");
    try (SnapshotStore writer = SnapshotStore.openFile(file.toString())) {
      writer.initSchema();
      writer.addConcept("http://ex/a", "a");
      writer.materialize();
      writer.properties().write(List.of(new SnapshotProperties.Property(
          "http://ex/p", "object", "p", false, List.of(), List.of())));
    }
    return file;
  }

  private static Path writeIndex(Path dir) throws Exception {
    Path file = dir.resolve("search-index.sqlite");
    try (SearchIndexStore writer = SearchIndexStore.openFile(file.toString())) {
      writer.initSchema();
      writer.replaceOntology("EX", "hash-v1", "2026-08-13T00:00:00Z",
          List.of(new SearchIndexStore.IndexedTerm("EX", "http://ex/melanoma", "melanoma", false, null, false, 0)),
          Map.of(), List.of());
    }
    return file;
  }
}
