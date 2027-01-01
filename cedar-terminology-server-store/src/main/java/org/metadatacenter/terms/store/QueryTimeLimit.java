package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;
import org.sqlite.ProgressHandler;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

/**
 * The time one request may spend reading the local stores.
 *
 * <p>A server learns that an HTTP caller has gone only when it writes the answer, so a search whose
 * caller gave up runs to its end. The limit bounds that. SQLite asks a watched connection every few
 * thousand steps whether to go on, and a statement running past the limit is stopped where it is. The
 * connection stays usable. A shorter statement is never asked, so a serving store also checks the limit
 * each time it is read.
 *
 * <p>The limit belongs to the thread that set it, and covers every watched connection it reads.
 */
public final class QueryTimeLimit {

  /** A request's reads of the local stores. */
  @FunctionalInterface
  public interface Read<T> {
    T run() throws SQLException;
  }

  /** The reads did not finish in the time they were given. */
  public static final class ExceededException extends SQLException {
    ExceededException(Duration limit, @Nullable Exception cause) {
      super("The local stores were still being read after " + limit.toMillis() + " ms", cause);
    }
  }

  /** SQLite's virtual machine runs this many steps, which take well under a millisecond, between checks. */
  private static final int STEPS_BETWEEN_CHECKS = 10_000;

  private static final ThreadLocal<@Nullable QueryTimeLimit> CURRENT = new ThreadLocal<>();

  private final Duration limit;
  private final long deadline;
  private boolean stopped;

  private QueryTimeLimit(Duration limit) {
    this.limit = limit;
    this.deadline = System.nanoTime() + limit.toNanos();
  }

  /**
   * Runs the reads, stopping them at the limit.
   *
   * @throws ExceededException when a read was stopped, even if the others then went on without it
   */
  public static <T> T within(Duration limit, Read<T> read) throws SQLException {
    if (CURRENT.get() != null) {
      throw new IllegalStateException("A time limit is already in force on this thread");
    }
    QueryTimeLimit mine = new QueryTimeLimit(limit);
    CURRENT.set(mine);
    try {
      T result = read.run();
      if (mine.stopped) {
        throw new ExceededException(limit, null);
      }
      return result;
    } catch (ExceededException e) {
      throw e;
    } catch (SQLException | RuntimeException e) {
      if (mine.stopped) {
        throw new ExceededException(limit, e);
      }
      throw e;
    } finally {
      CURRENT.remove();
    }
  }

  /** Refuses another read to a request whose time has run out. Without a limit in force it does nothing. */
  static void check() throws ExceededException {
    QueryTimeLimit limit = CURRENT.get();
    if (limit != null && limit.passed()) {
      throw new ExceededException(limit.limit, null);
    }
  }

  /** Whether the time has run out, which is remembered because a caller can pass over the failure. */
  private boolean passed() {
    if (deadline - System.nanoTime() > 0) {
      return false;
    }
    stopped = true;
    return true;
  }

  /** Makes the statements of a connection subject to the limit of the thread that runs them. */
  static void watch(Connection connection) throws SQLException {
    ProgressHandler.setHandler(connection, STEPS_BETWEEN_CHECKS, new ProgressHandler() {
      @Override
      protected int progress() {
        QueryTimeLimit limit = CURRENT.get();
        return limit != null && limit.passed() ? 1 : 0;
      }
    });
  }
}
