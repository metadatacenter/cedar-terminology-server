package org.metadatacenter.terms.util;

import org.apache.hc.core5.concurrent.Cancellable;
import org.apache.hc.core5.concurrent.CancellableDependency;
import org.apache.hc.core5.concurrent.ComplexCancellable;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The time one search or retrieval may take, shared by every BioPortal call it makes.
 *
 * <p>A BioPortal call has timeouts of its own, and a search makes its calls in series, so without a
 * budget a search can wait for those timeouts once per call. A call made within a budget may take only
 * the time that is left. When none is left, a call in progress is cancelled and a later one never starts.
 *
 * <p>The response timeout cannot do this, because it bounds each read of the socket rather than the
 * call. A response that trickles in resets it with every byte, and connecting, waiting for a pooled
 * connection and the one repeat of an unanswered GET are bounded separately. A call within a budget
 * therefore runs on a virtual thread, so that the search stops waiting on time whatever the call is doing.
 */
public final class SearchBudget {

  /** A search or retrieval, which fails as a BioPortal call does. */
  @FunctionalInterface
  public interface Search<T> {
    T run() throws IOException;
  }

  /** One BioPortal call, which the canceller it is given can end. */
  @FunctionalInterface
  interface Call<T> {
    T run(CancellableDependency canceller) throws IOException;
  }

  /** Counts as cancelled from the deadline on, so a call that looks stops even before it is told to. */
  private final class Deadline implements CancellableDependency {
    private final ComplexCancellable call = new ComplexCancellable();

    @Override
    public boolean isCancelled() {
      return call.isCancelled() || left() <= 0;
    }

    @Override
    public void setDependency(Cancellable dependency) {
      call.setDependency(dependency);
    }

    @Override
    public boolean cancel() {
      return call.cancel();
    }
  }

  private static final ThreadLocal<@Nullable SearchBudget> CURRENT = new ThreadLocal<>();

  private final String request;
  private final Duration limit;
  private final long deadline;

  private SearchBudget(String request, Duration limit) {
    this.request = request;
    this.limit = limit;
    this.deadline = System.nanoTime() + limit.toNanos();
  }

  /** Runs a search whose BioPortal calls, made on this thread, share the given time. */
  public static <T> T within(Duration limit, Search<T> search) throws IOException {
    return within("search", limit, search);
  }

  /** The same for a request of another name, which the message of an exceeded budget gives. */
  public static <T> T within(String request, Duration limit, Search<T> search) throws IOException {
    if (CURRENT.get() != null) {
      throw new IllegalStateException("A search budget is already in force on this thread");
    }
    CURRENT.set(new SearchBudget(request, limit));
    try {
      return search.run();
    } finally {
      CURRENT.remove();
    }
  }

  /** Stops a search whose time has run out before it reads another source. Outside a search it does nothing. */
  public static void check() throws SearchBudgetExceededException {
    SearchBudget budget = CURRENT.get();
    if (budget != null && budget.left() <= 0) {
      throw new SearchBudgetExceededException(budget.request, budget.limit);
    }
  }

  /** The budget of the search this thread is running, or null outside one. */
  static @Nullable SearchBudget current() {
    return CURRENT.get();
  }

  /** Runs one call in the time that is left. */
  <T> T spend(Call<T> call) throws IOException {
    check();
    Deadline canceller = new Deadline();
    FutureTask<T> task = new FutureTask<>(() -> call.run(canceller));
    Thread.ofVirtual().name("bioportal-call").start(task);
    try {
      return task.get(left(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      cancel(canceller);
      throw new SearchBudgetExceededException(request, limit);
    } catch (InterruptedException e) {
      cancel(canceller);
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted while BioPortal was answering");
    } catch (ExecutionException e) {
      switch (e.getCause()) {
        case IOException failure -> {
          // The call can notice the deadline first, and it then fails before this wait runs out.
          check();
          throw failure;
        }
        case RuntimeException failure -> throw failure;
        case Error failure -> throw failure;
        case null, default -> throw new IllegalStateException(e);
      }
    }
  }

  /** Returning a connection can wait for the pool's lock, and the search has no time left to wait. */
  private static void cancel(Deadline canceller) {
    Thread.ofVirtual().name("bioportal-cancel").start(canceller::cancel);
  }

  private long left() {
    return deadline - System.nanoTime();
  }
}
