package org.metadatacenter.terms.refresh;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.config.TerminologyPolicy;
import org.metadatacenter.terms.refresh.RefreshState.*;
import org.slf4j.LoggerFactory;

/** One coordinator per catalog. A slow publisher occupies one worker, never the timer. */
public final class RefreshManager implements AutoCloseable {
  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  public record TerminologyCheck(String status, @Nullable String lastChecked, @Nullable String nextCheck,
      @Nullable String upstream, @Nullable String reason, int failures, @Nullable String candidate,
      @Nullable String approval) {}
  interface Check { Result check(Source source) throws Exception; }
  private final Path catalog;
  private final Set<String> served;
  private final TerminologyPolicy policy;
  private final Clock clock;
  private final Check probe;
  private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
  private @Nullable ScheduledFuture<?> scheduledSweep;
  private final ExecutorService workers;
  // Only the coordinator accesses this map. Retire completed work before reading its saved state.
  private final Map<String, Future<Void>> inFlight = new HashMap<>();
  private final ConcurrentMap<String, TerminologyCheck> visible = new ConcurrentHashMap<>();
  private @Nullable RefreshState state;
  private @Nullable CandidateRunner runner;

  public RefreshManager(Path catalog, Set<String> served, TerminologyPolicy policy, String portal, String key,
                        String epaKey, @Nullable Path index)
      throws java.io.IOException {
    this(catalog, served, policy, Clock.systemUTC(), new ReleaseProbe(portal, key, catalog.resolveSibling("snapshots")));
    if (policy.ingestion().enabled()) {
      runner = new CandidateRunner(this.catalog,index,policy.ingestion(),portal,key,epaKey,(ReleaseProbe) probe);
    }
  }

  RefreshManager(Path catalog, Set<String> served, TerminologyPolicy policy, Clock clock, Check probe) {
    this.catalog = catalog.toAbsolutePath();
    this.served = Set.copyOf(served);
    this.policy = policy;
    this.clock = clock;
    this.probe = probe;
    workers = Executors.newFixedThreadPool(policy.refresh().maxConcurrentChecks());
  }

  public Map<String, TerminologyCheck> statuses() { return Map.copyOf(visible); }

  public void start() throws Exception {
    if (!policy.refresh().enabled()) return;
    var writer = new RefreshState(catalog.resolveSibling(catalog.getFileName() + ".refresh"));
    state = writer;
    // Managed.start runs before accepting requests. Never switch the served version mid-request.
    if (runner != null && !policy.ingestion().approvals().isEmpty()) {
      try {
        var entries = writer.read();
        var current = RefreshState.inventory(catalog);
        for (var approval : policy.ingestion().approvals().entrySet()) {
          String name = approval.getKey();
          Entry entry = entries.get(name);
          Source source = current.get(name);
          if (source == null || entry == null || !served.contains(name) || !source.equals(entry.source()) ||
              !policy.scheduleFor(source.provider(), name).enabled() ||
              !approval.getValue().equals(entry.result().approval())) continue;
          try {
            runner.activate(source,entry.result(),approval.getValue());
          } catch (InterruptedException interrupted) {
            throw interrupted;
          } catch (Exception failure) {
            var result = new Result("Review", entry.result().upstream(), "Activation failed. Recheck candidate",
                null, null);
            writer.save(new Entry(source, entry.checked(), entry.next(), entry.failures(), result));
          }
        }
      } catch (Exception e) {
        writer.close();
        throw e;
      }
    }
    scheduledSweep = timer.scheduleWithFixedDelay(() -> {
      try {
        sweep(writer);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (Exception e) {
        LoggerFactory.getLogger(RefreshManager.class).error("Release checks failed: {}", e.getClass().getSimpleName());
      }
    }, 0, policy.refresh().checkEvery().toMilliseconds(), TimeUnit.MILLISECONDS);
  }

  Collection<Future<Void>> sweep(RefreshState writer) throws Exception {
    for (var iterator = inFlight.values().iterator(); iterator.hasNext();) {
      var job = iterator.next();
      if (job.isDone()) {
        iterator.remove();
        job.get();
      }
    }
    var entries = writer.read();
    var current = RefreshState.inventory(catalog);
    current.keySet().retainAll(served);
    visible.keySet().retainAll(current.keySet());
    long now = clock.millis();
    record Work(String name, Callable<Void> task) {}
    var due = new TreeMap<Long, List<Work>>();
    // Spread a new installation over multiple ticks. Always admit overdue retries before
    // unchecked sources, and leave enough capacity for the configured steady-state rate.
    double expected = 0;
    for (Source source : current.values()) {
      String name = source.acronym();
      var schedule = policy.scheduleFor(source.provider(), name);
      Entry last = entries.get(name);
      if (last != null && !source.equals(last.source())) last = null;
      long interval = schedule.pollEvery().toMilliseconds();
      long next = last == null ? now : last.failures() > 0 ? Math.min(last.next(), last.checked() + interval)
          : last.checked() + interval;
      String checked = last == null ? null : time(last.checked());
      if (!schedule.enabled()) {
        visible.put(name, new TerminologyCheck("Paused", checked, null, null, null, 0, null, null));
        continue;
      }
      expected += (double) policy.refresh().checkEvery().toMilliseconds() / interval;
      if (inFlight.containsKey(name)) continue;
      visible.put(name, last == null ? new TerminologyCheck("Pending", null, time(next), null, null, 0, null, null)
          : status(last, next));
      var ingest = policy.ingestion().stages(name) ? runner : null;
      boolean stageNow = ingest != null && last != null && ("Changed".equals(last.result().status()) ||
          ("epa".equals(source.provider()) && "Unsupported".equals(last.result().status())));
      if (next > now && !stageNow) continue;
      Entry previous = last;
      int failures = last == null ? 0 : last.failures();
      due.computeIfAbsent(stageNow ? now - 1 : next, ignored -> new ArrayList<>()).add(new Work(name, () -> {
        Result result;
        try {
          result = ingest != null && source.provider().equals("epa")
              ? Result.of("Changed", null) : probe.check(source);
          if (ingest != null && "Changed".equals(result.status())) {
            visible.put(name,new TerminologyCheck("Staging", time(clock.millis()),null,result.upstream(),null,0,null,null));
            result = ingest.stage(source, result, previous);
          }
        } catch (InterruptedException e) {
          throw e;
        } catch (Exception e) {
          // Never expose arbitrary exception text, paths or credentials.
          result = new Result("Failed", null, e.getClass().getSimpleName(), null, null);
        }
        int attempts = result.status().equals("Failed") ? failures + 1 : 0;
        long delay = attempts == 0 ? interval : Math.min(interval,
            TimeUnit.HOURS.toMillis(Math.min(24, 1L << Math.min(5, attempts - 1))));
        long completed = clock.millis();
        var saved = new Entry(source, completed, completed + delay, attempts, result);
        writer.save(saved);
        visible.put(name, status(saved, saved.next()));
        return null;
      }));
    }
    long limit = Math.max(policy.refresh().maxConcurrentChecks(), (long) Math.ceil(expected * 2));
    var tasks = due.values().stream().flatMap(Collection::stream)
        .limit(Math.max(0, limit - inFlight.size())).toList();
    for (var work : tasks) inFlight.put(work.name(), workers.submit(work.task()));
    return List.copyOf(inFlight.values());
  }

  private static String time(long millis) { return Instant.ofEpochMilli(millis).toString(); }

  private static TerminologyCheck status(Entry entry, long next) {
    Result r = entry.result();
    return new TerminologyCheck(r.status(), time(entry.checked()), time(next), r.upstream(), r.reason(), entry.failures(),
        r.candidate(), r.approval());
  }

  @Override public void close() throws Exception {
    if (scheduledSweep != null) scheduledSweep.cancel(true);
    timer.shutdownNow();
    workers.shutdownNow();
    if (!workers.awaitTermination(60, TimeUnit.SECONDS) || !timer.awaitTermination(60, TimeUnit.SECONDS))
      throw new IllegalStateException("Refresh workers are still running");
    if (state != null) state.close();
  }
}
