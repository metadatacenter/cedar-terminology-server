package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteOpenMode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When a reading connection fails to open, its place in both allowances is given back.
 *
 * Neither count is ever reset, so a connection counted and never opened stays counted for the life
 * of the process. When enough of them accumulate in one store, every thread shares its first
 * connection. When enough accumulate across all stores, none of them can open another.
 */
public class ReadConnectionsTest {

  @Test
  public void aConnectionThatFailsToOpenIsGivenBack(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("served.sqlite");
    createSnapshot(file);
    String path = readOnly(file);
    Connection first = DriverManager.getConnection("jdbc:sqlite:" + path);
    try (ReadConnections reads = ReadConnections.of(path, first, c -> { }, 2)) {
      int taken = reads.taken();
      int takenByAll = ReadConnections.takenByAll();
      Files.delete(file);

      assertThrows(SQLException.class, reads::get);
      assertEquals(taken, reads.taken(), "the store still counts the connection it failed to open");
      assertEquals(takenByAll, ReadConnections.takenByAll(), "all stores still count it");

      // With its place given back, the store has room for this thread. Once the file returns, the
      // thread gets a connection of its own rather than the first one.
      createSnapshot(file);
      assertNotSame(first, reads.get());
    }
  }

  @Test
  public void aConnectionThatCannotBePreparedIsClosedAndGivenBack(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("served.sqlite");
    createSnapshot(file);
    String path = readOnly(file);
    Connection[] prepared = new Connection[1];
    ReadConnections.Configurer refuse = fresh -> {
      prepared[0] = fresh;
      throw new SQLException("refused");
    };
    try (ReadConnections reads =
             ReadConnections.of(path, DriverManager.getConnection("jdbc:sqlite:" + path), refuse, 2)) {
      int taken = reads.taken();
      int takenByAll = ReadConnections.takenByAll();

      assertThrows(SQLException.class, reads::get);
      assertEquals(taken, reads.taken(), "the store still counts the connection it could not prepare");
      assertEquals(takenByAll, ReadConnections.takenByAll(), "all stores still count it");
      assertTrue(prepared[0].isClosed(), "the connection it could not prepare was left open");
    }
  }

  @Test
  public void aStoreTheProcessHoldsOneOfKeepsItsOwnAllowance(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("index.sqlite");
    createSnapshot(file);
    String path = readOnly(file);
    Connection first = DriverManager.getConnection("jdbc:sqlite:" + path);
    try (ReadConnections reads = ReadConnections.single(path, first, c -> { }, 3)) {
      int takenByAll = ReadConnections.takenByAll();

      // Each thread gets a connection of its own until the store's own limit, whatever the snapshots
      // have taken, and none of them is charged to the allowance the snapshots share. The threads
      // stay alive while the others ask, as a busy server's workers do.
      Connection[] got = new Connection[3];
      java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
      Thread[] workers = new Thread[3];
      for (int i = 0; i < got.length; i++) {
        int index = i;
        java.util.concurrent.CountDownLatch holding = new java.util.concurrent.CountDownLatch(1);
        workers[i] = new Thread(() -> {
          got[index] = connectionOf(reads);
          holding.countDown();
          try {
            release.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
        workers[i].start();
        holding.await();
      }
      release.countDown();
      for (Thread worker : workers) {
        worker.join();
      }
      assertNotSame(first, got[0]);
      assertNotSame(first, got[1]);
      assertNotSame(got[0], got[1]);
      assertEquals(first, got[2], "past its own limit a thread shares the first connection");
      assertEquals(3, reads.taken());
      assertEquals(takenByAll, ReadConnections.takenByAll(), "the shared allowance is untouched");
    }
  }

  @Test
  public void aFinishedThreadsConnectionIsTakenOverRatherThanLost(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("served.sqlite");
    createSnapshot(file);
    String path = readOnly(file);
    Connection first = DriverManager.getConnection("jdbc:sqlite:" + path);
    try (ReadConnections reads = ReadConnections.single(path, first, c -> { }, 2)) {
      Connection[] got = new Connection[2];
      // A worker thread takes the store's only spare connection and then finishes, as a server's
      // pool retires an idle thread.
      Thread retired = new Thread(() -> got[0] = connectionOf(reads));
      retired.start();
      retired.join();
      assertNotSame(first, got[0]);
      assertEquals(2, reads.taken());

      // Its replacement must not be left sharing the first connection for the life of the process.
      Thread replacement = new Thread(() -> got[1] = connectionOf(reads));
      replacement.start();
      replacement.join();
      assertEquals(got[0], got[1], "the new thread takes over the finished thread's connection");
      assertEquals(2, reads.taken(), "and no further connection is opened for it");

      // A thread that is still running keeps its connection, so this one shares the first.
      assertEquals(first, takenWhileOthersLive(reads, first));
    }
  }

  @Test
  public void aConnectionOpenedWhileTheStoreClosesIsClosedAndGivenBack(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("served.sqlite");
    createSnapshot(file);
    String path = readOnly(file);
    for (boolean counted : new boolean[] {true, false}) {
      // The new connection is held in preparation until the store has closed, so the close cannot
      // have seen it.
      java.util.concurrent.CountDownLatch preparing = new java.util.concurrent.CountDownLatch(1);
      java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);
      Connection[] prepared = new Connection[1];
      ReadConnections.Configurer waitForClose = fresh -> {
        prepared[0] = fresh;
        preparing.countDown();
        try {
          closed.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      };
      Connection first = DriverManager.getConnection("jdbc:sqlite:" + path);
      ReadConnections reads = counted
          ? ReadConnections.of(path, first, waitForClose, 2)
          : ReadConnections.single(path, first, waitForClose, 2);
      int takenByAll = ReadConnections.takenByAll();
      Throwable[] thrown = new Throwable[1];
      Thread reader = new Thread(() -> {
        try {
          reads.get();
        } catch (Throwable t) {
          thrown[0] = t;
        }
      });
      reader.start();
      preparing.await();
      reads.close();
      closed.countDown();
      reader.join();

      assertTrue(thrown[0] instanceof IllegalStateException, "the read was not refused: " + thrown[0]);
      assertTrue(prepared[0].isClosed(), "the connection opened during the close was left open");
      assertEquals(1, reads.taken(), "the store still counts the connection it closed");
      assertEquals(takenByAll, ReadConnections.takenByAll(), "all stores still count it");
    }
  }

  @Test
  public void aStoreTheProcessHoldsOneOfGivesBackAConnectionItCannotPrepare(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("index.sqlite");
    createSnapshot(file);
    String path = readOnly(file);
    ReadConnections.Configurer refuse = fresh -> {
      throw new IllegalStateException("refused");
    };
    try (ReadConnections reads =
             ReadConnections.single(path, DriverManager.getConnection("jdbc:sqlite:" + path), refuse, 2)) {
      int takenByAll = ReadConnections.takenByAll();

      assertThrows(IllegalStateException.class, reads::get);
      assertEquals(1, reads.taken(), "the store still counts the connection it could not prepare");
      assertEquals(takenByAll, ReadConnections.takenByAll(), "the shared allowance changed");
    }
  }

  @Test
  public void pastTheSharedAllowanceAThreadTakesOverAFinishedThreadsConnection(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("served.sqlite");
    createSnapshot(file);
    String path = readOnly(file);
    Connection first = DriverManager.getConnection("jdbc:sqlite:" + path);
    int before = ReadConnections.takenByAll();
    int opened = 0;
    try (ReadConnections reads = ReadConnections.of(path, first, c -> { }, Integer.MAX_VALUE)) {
      // Each thread finishes before the next asks. While the shared allowance lasts, the store's own
      // limit leaves room for every one of them to open a connection of its own.
      java.util.Set<Connection> handedOut = new java.util.HashSet<>();
      handedOut.add(first);
      Connection got = connectionOnNewThread(reads);
      while (handedOut.add(got)) {
        opened++;
        assertTrue(opened < 10_000, "the shared allowance never ran out");
        got = connectionOnNewThread(reads);
      }
      assertTrue(opened > 0, "no connection was opened before the shared allowance ran out");
      assertNotSame(first, got, "a finished thread's connection was free, yet the first was shared");
      assertEquals(opened + 1, reads.taken(), "a connection was opened past the shared allowance");
      assertEquals(before + opened, ReadConnections.takenByAll());
    }
    assertEquals(before, ReadConnections.takenByAll(), "closing the store did not give back its allowance");
  }

  @Test
  public void aClosedStoreRefusesReadsAndIdentifiesItsFile(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("served.sqlite");
    createSnapshot(file);
    for (String path : new String[] {file.toString(), readOnly(file)}) {
      ReadConnections reads = ReadConnections.single(path, DriverManager.getConnection("jdbc:sqlite:" + path),
          c -> { }, 2);
      reads.close();
      IllegalStateException refused = assertThrows(IllegalStateException.class, reads::get);
      assertEquals("The store at " + file + " is closed; open it again to read it", refused.getMessage());
      reads.close();
    }
  }

  private static Connection connectionOnNewThread(ReadConnections reads) throws InterruptedException {
    Connection[] got = new Connection[1];
    Thread thread = new Thread(() -> got[0] = connectionOf(reads));
    thread.start();
    thread.join();
    return got[0];
  }

  private static Connection connectionOf(ReadConnections reads) {
    try {
      return reads.get();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /** What a third thread gets while the thread holding the spare connection is still alive. */
  private static Connection takenWhileOthersLive(ReadConnections reads, Connection first) throws Exception {
    Connection[] held = new Connection[2];
    java.util.concurrent.CountDownLatch holding = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    Thread holder = new Thread(() -> {
      held[0] = connectionOf(reads);
      holding.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    holder.start();
    holding.await();
    Thread other = new Thread(() -> held[1] = connectionOf(reads));
    other.start();
    other.join();
    release.countDown();
    holder.join();
    assertNotSame(first, held[0]);
    return held[1];
  }

  private static String readOnly(Path file) {
    return file + "?open_mode=" + SQLiteOpenMode.READONLY.flag;
  }

  private static void createSnapshot(Path file) throws SQLException {
    try (SnapshotStore writer = SnapshotStore.openFile(file.toString())) {
      writer.initSchema();
    }
  }
}
