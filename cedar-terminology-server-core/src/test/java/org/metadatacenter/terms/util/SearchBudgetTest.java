package org.metadatacenter.terms.util;

import org.apache.hc.client5.http.fluent.Request;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every way a BioPortal call can use up a search's time, against a server that behaves that way. */
@Tag("integration")
@Timeout(60)
class SearchBudgetTest {

  private static final Duration LIMIT = Duration.ofMillis(1_500);
  private static final Duration AMPLE = Duration.ofSeconds(30);
  /** Far below the response timeout, and long enough for a busy machine. */
  private static final Duration PROMPTLY = Duration.ofSeconds(10);

  private interface Answer {
    void write(OutputStream out) throws Exception;
  }

  private static final Answer AT_ONCE = out -> out.write(
      "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n\r\n{}".getBytes(StandardCharsets.US_ASCII));
  private static final Answer NEVER = out -> Thread.sleep(60_000);
  /** One byte at a time, each well inside the response timeout. */
  private static final Answer TRICKLED = out -> {
    out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
    while (true) {
      out.write(' ');
      Thread.sleep(50);
    }
  };

  private static Answer after(int millis) {
    return out -> {
      Thread.sleep(millis);
      AT_ONCE.write(out);
    };
  }

  private final AtomicInteger requests = new AtomicInteger();
  private final CountDownLatch hungUp = new CountDownLatch(1);
  private volatile Answer answer = AT_ONCE;
  private ServerSocket server;

  @BeforeEach
  void start() throws IOException {
    HttpUtil.install(20_000, 40_000);
    server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    Thread.ofVirtual().start(() -> {
      while (!server.isClosed()) {
        try {
          Socket socket = server.accept();
          Thread.ofVirtual().start(() -> serve(socket));
        } catch (IOException closed) {
          return;
        }
      }
    });
  }

  /** Back to what a call outside this class runs under, the external class's own timeouts. */
  @AfterAll
  static void restore() {
    HttpUtil.install(5_000, 20_000);
  }

  @AfterEach
  void stop() throws IOException {
    server.close();
  }

  private void serve(Socket socket) {
    try (socket) {
      InputStream in = socket.getInputStream();
      StringBuilder head = new StringBuilder();
      while (head.indexOf("\r\n\r\n") < 0) {
        int read = in.read();
        if (read < 0) return;
        head.append((char) read);
      }
      requests.incrementAndGet();
      Thread writing = Thread.ofVirtual().start(() -> {
        try {
          answer.write(socket.getOutputStream());
          socket.shutdownOutput();
        } catch (Exception done) {
          // The client hung up, or the test is over.
        }
      });
      try {
        // The client sends nothing more, so the next read ends when it closes the connection.
        in.read();
      } finally {
        hungUp.countDown();
        writing.interrupt();
      }
    } catch (IOException reset) {
      // The client closed the connection with an answer still arriving.
    }
  }

  private int call() throws IOException {
    return HttpUtil.makeHttpRequest(Request.get("http://127.0.0.1:" + server.getLocalPort() + "/search")).getCode();
  }

  private static Duration since(long started) {
    return Duration.ofNanos(System.nanoTime() - started);
  }

  private void isCutOff(Answer slow) throws Exception {
    answer = slow;
    long started = System.nanoTime();
    assertThrows(SearchBudgetExceededException.class, () -> SearchBudget.within(LIMIT, this::call));
    Duration took = since(started);
    assertTrue(took.compareTo(LIMIT) >= 0 && took.compareTo(PROMPTLY) < 0, "took " + took);
    assertTrue(hungUp.await(10, TimeUnit.SECONDS), "the call was abandoned with its connection still open");
  }

  @Test
  void aCallThatIsNeverAnsweredIsCutOff() throws Exception {
    isCutOff(NEVER);
  }

  @Test
  void aCallWhoseAnswerTricklesInIsCutOff() throws Exception {
    isCutOff(TRICKLED);
  }

  @Test
  void theCallsOfOneSearchShareItsTime() {
    Duration limit = Duration.ofSeconds(3);
    long started = System.nanoTime();
    assertThrows(SearchBudgetExceededException.class, () -> SearchBudget.within(limit, () -> {
      answer = after(2_000);
      assertEquals(200, call());
      answer = NEVER;
      return call();
    }));
    Duration took = since(started);
    assertEquals(2, requests.get());
    // A second call with three seconds of its own would end after five.
    assertTrue(took.compareTo(limit) >= 0 && took.toMillis() < 4_500, "took " + took);
  }

  @Test
  void aCallAfterTheTimeIsSpentNeverStarts() {
    assertThrows(SearchBudgetExceededException.class, () -> SearchBudget.within(Duration.ofMillis(1), () -> {
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        throw new IOException(e);
      }
      return call();
    }));
    assertEquals(0, requests.get());
  }

  @Test
  void aSearchThatFinishesInTimeIsUnchanged() throws Exception {
    assertEquals(200, SearchBudget.within(AMPLE, this::call));
  }

  @Test
  void aSearchLeavesNoBudgetBehind() throws Exception {
    answer = after(500);
    assertThrows(SearchBudgetExceededException.class, () -> SearchBudget.within(Duration.ofMillis(100), this::call));
    assertEquals(200, call(), "a call outside a search has only its own timeouts");
  }

  @Test
  void aFailureOfTheCallReachesTheSearchAsItself() {
    IOException refused = new IOException("refused");
    assertSame(refused, assertThrows(IOException.class, () -> SearchBudget.within(AMPLE, () ->
        SearchBudget.current().spend(canceller -> {
          throw refused;
        }))));
    HTTPException answered = new HTTPException(429);
    assertSame(answered, assertThrows(HTTPException.class, () -> SearchBudget.within(AMPLE, () ->
        SearchBudget.current().spend(canceller -> {
          throw answered;
        }))));
  }

  @Test
  void aSearchInterruptedWhileItWaitsStopsAndStaysInterrupted() throws Exception {
    answer = NEVER;
    CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
    Thread search = Thread.ofPlatform().start(() -> {
      try {
        SearchBudget.within(AMPLE, this::call);
        interrupted.complete(false);
      } catch (IOException e) {
        interrupted.complete(!(e instanceof SearchBudgetExceededException) && Thread.currentThread().isInterrupted());
      }
    });
    while (requests.get() == 0) {
      Thread.sleep(10);
    }
    search.interrupt();
    assertTrue(interrupted.get(10, TimeUnit.SECONDS));
    assertTrue(hungUp.await(10, TimeUnit.SECONDS));
  }

  @Test
  void aSearchCannotStartInsideAnother() {
    assertThrows(IllegalStateException.class, () -> SearchBudget.within(LIMIT, () -> SearchBudget.within(LIMIT, () -> 1)));
  }
}
