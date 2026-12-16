import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** Synchronized search batches against a fixed local store or the native loopback server. */
public class SearchBatchReplay {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<String> SHAPES = List.of("single", "same", "mixed");
  @FunctionalInterface
  interface Search {
    Object search(SearchRequest request) throws Exception;
  }

  // Decode HTTP responses and serialize in-process objects only after the timers stop.
  static JsonNode tree(Object response) throws Exception {
    return response instanceof byte[] bytes ? JSON.readTree(bytes) : JSON.valueToTree(response);
  }

  record Page(SearchRequest request, JsonNode expected) {}
  record Call(long start, long end, Object response) {}
  record Batch(String shape, List<Integer> offsets, double processCpuMs, double wallMs,
               List<Double> callMs, boolean allOverlapped) {}

  static List<Page> reference(Search service, SearchRequest base, int width) throws Exception {
    if (base.queryOrEmpty().isEmpty() || base.limit() == null || base.limit() < 1 || base.limit() > 100
        || base.offset() != null && base.offset() != 0 || base.typesOrAll().size() != 1
        || !Set.of("class", "branch").contains(base.typesOrAll().get(0))) {
      throw new IllegalArgumentException("Provide a class or branch query with limit 1–100 and initial offset zero");
    }
    List<Page> pages = new ArrayList<>();
    for (int page = 0; page < width; page++) {
      int offset = page * base.limit();
      var request = new SearchRequest(base.query(), base.types(), base.sources(), base.lang(),
          base.includeVersions(), base.ontologyOrder(), base.limit(), offset);
      var result = tree(service.search(request));
      var block = result.path("results").path(base.typesOrAll().get(0));
      if (!base.queryOrEmpty().equals(result.path("query").asText()) || block.path("currentOffset").asInt(-1) != offset
          || !block.path("collection").isArray() || block.path("collection").isEmpty()) {
        throw new IllegalArgumentException("Need nonempty, distinct pages at each offset");
      }
      for (var selector : base.sourcesOrEmpty()) {
        var source = java.util.stream.StreamSupport.stream(result.path("sources").spliterator(), false)
            .filter(s -> selector.sourceAcronym().equals(s.path("sourceAcronym").asText()))
            .findFirst().orElseThrow();
        String version = source.path("version").path("id").asText("");
        if (version.isBlank() || selector.version() != null && !selector.version().id().equals(version)) {
          throw new IllegalArgumentException("Unresolved or non-exact control release");
        }
      }
      pages.add(new Page(request, result));
    }
    return pages;
  }

  static Batch batch(Search service, ExecutorService pool, List<Page> pages,
                     String shape, int first, LongSupplier cpuTime) throws Exception {
    int n = shape.equals("single") ? 1 : pages.size();
    var ready = new CountDownLatch(n);
    var go = new CountDownLatch(1);
    List<Future<Call>> futures = new ArrayList<>();
    List<Page> tasks = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      var page = pages.get((first + (shape.equals("mixed") ? i : 0)) % pages.size());
      tasks.add(page);
      futures.add(pool.submit(() -> {
        ready.countDown();
        go.await();
        long start = System.nanoTime();
        var result = service.search(page.request());
        return new Call(start, System.nanoTime(), result);
      }));
    }
    if (!ready.await(10, TimeUnit.SECONDS)) throw new TimeoutException("Workers did not reach barrier");
    long cpu = cpuTime.getAsLong();
    long start = System.nanoTime();
    go.countDown();
    List<Call> calls = new ArrayList<>();
    for (var future : futures) calls.add(future.get(120, TimeUnit.SECONDS));
    long end = System.nanoTime();
    long cpuEnd = cpuTime.getAsLong();
    if (cpu < 0 || cpuEnd < cpu) throw new IllegalStateException("Process CPU measurement unavailable");
    // Keep serialization and all assertions outside both measured intervals.
    for (int i = 0; i < n; i++) {
      if (!tasks.get(i).expected().equals(tree(calls.get(i).response()))) {
        throw new IllegalStateException("Response differs from serial page at " + tasks.get(i).request().offset());
      }
    }
    long latestStart = calls.stream().mapToLong(Call::start).max().orElseThrow();
    long earliestEnd = calls.stream().mapToLong(Call::end).min().orElseThrow();
    return new Batch(shape, tasks.stream().map(p -> p.request().offset()).toList(),
        (cpuEnd - cpu) / 1e6, (end - start) / 1e6,
        calls.stream().map(c -> (c.end() - c.start()) / 1e6).toList(), n > 1 && latestStart < earliestEnd);
  }

  static double percentile(List<Double> values, double p) {
    return values.stream().sorted().toList().get((int) Math.ceil(values.size() * p) - 1);
  }

  static Map<String,Object> summarize(List<Batch> results, String shape) {
    var rows = results.stream().filter(b -> b.shape().equals(shape)).toList();
    var cpu = rows.stream().map(Batch::processCpuMs).toList();
    var wall = rows.stream().map(Batch::wallMs).toList();
    var calls = rows.stream().flatMap(b -> b.callMs().stream()).toList();
    return Map.of("batches", rows.size(), "calls", calls.size(),
        "overlapping", rows.stream().filter(Batch::allOverlapped).count(),
        "processCpuMeanMs", cpu.stream().mapToDouble(Double::doubleValue).average().orElseThrow(),
        "batchWallP50ms", percentile(wall, .5), "batchWallP95ms", percentile(wall, .95),
        "callP50ms", percentile(calls, .5), "callP95ms", percentile(calls, .95));
  }

  static void run(Search service, LongSupplier cpuTime, Map<String, Object> target,
                  int width, int cycles, BufferedReader input) throws Exception {
    var pool = Executors.newFixedThreadPool(width);
    try {
      String line;
      while ((line = input.readLine()) != null) {
        var request = JSON.readValue(line, SearchRequest.class);
        var pages = reference(service, request, width);
        List<Batch> measured = new ArrayList<>();
        // One unreported warmup cycle. Balance every mode across starting offsets and rotate order.
        for (int round = -width; round < cycles * width; round++) {
          for (int mode = 0; mode < SHAPES.size(); mode++) {
            String shape = SHAPES.get(Math.floorMod(round + Math.floorDiv(round, width) + mode, SHAPES.size()));
            var b = batch(service, pool, pages, shape, Math.floorMod(round, width), cpuTime);
            if (round >= 0) measured.add(b);
          }
        }
        var summary = new TreeMap<String, Object>();
        for (var shape : SHAPES) summary.put(shape, summarize(measured, shape));
        var checksums = new ArrayList<String>();
        var hash = MessageDigest.getInstance("SHA-256");
        for (var page : pages) {
          checksums.add(HexFormat.of().formatHex(hash.digest(JSON.writeValueAsBytes(page.expected()))));
        }
        System.out.println(JSON.writeValueAsString(Map.of("target", target, "request", request, "width", width,
            "cycles", cycles, "serialPageDigests", checksums, "summary", summary, "batches", measured)));
        if (System.out.checkError()) throw new java.io.IOException("Batch output failed");
      }
    } finally {
      pool.shutdownNow();
      if (!pool.awaitTermination(120, TimeUnit.SECONDS)) throw new TimeoutException("Active search workers");
    }
  }

  // macOS Java 17 can expose a process start time without a CPU duration. Its ps
  // reports cumulative minutes and seconds to the nearest centisecond.
  static long macCpuNanos(long pid) {
    try {
      var ps = new ProcessBuilder("/bin/ps", "-p", Long.toString(pid), "-o", "time=").start();
      if (!ps.waitFor(5, TimeUnit.SECONDS)) {
        ps.destroyForcibly();
        throw new IllegalStateException("CPU counter timed out");
      }
      String value = new String(ps.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).trim();
      if (ps.exitValue() != 0 || !value.matches("[0-9]+:[0-5][0-9]\\.[0-9]{2}")) {
        throw new IllegalStateException("Server CPU time unavailable");
      }
      var parts = value.split("[:.]");
      return (Long.parseLong(parts[0]) * 6000 + Long.parseLong(parts[1]) * 100 + Long.parseLong(parts[2]))
          * 10_000_000L;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    } catch (java.io.IOException error) {
      throw new IllegalStateException(error);
    }
  }

  static void localHttp(Path pidFile, int width, int cycles, BufferedReader input) throws Exception {
    long pid = Long.parseLong(Files.readString(pidFile).trim());
    var server = ProcessHandle.of(pid).orElseThrow();
    var info = server.info();
    if (!info.command().orElse("").endsWith("/java")
        || Arrays.stream(info.arguments().orElseThrow()).noneMatch(arg -> arg.contains("cedar-terminology-server"))) {
      throw new IllegalArgumentException("Expected the native terminology Java process");
    }
    boolean ps = info.totalCpuDuration().isEmpty() && System.getProperty("os.name").startsWith("Mac");
    LongSupplier cpuTime = ps ? () -> macCpuNanos(pid)
        : () -> server.info().totalCpuDuration().orElseThrow().toNanos();
    var target = Map.<String, Object>of("mode", "local-http", "pid", pid, "counter", ps ? "mac-ps" : "java",
        "started", info.startInstant().orElseThrow().toString());
    var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER)
        .proxy(HttpClient.Builder.NO_PROXY).build();
    Search search = request -> {
      var post = HttpRequest.newBuilder(URI.create("http://127.0.0.1:9004/search"))
          .header("Content-Type", "application/json").timeout(Duration.ofSeconds(90))
          .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(request))).build();
      var response = client.send(post, HttpResponse.BodyHandlers.ofByteArray());
      if (response.statusCode() != 200) throw new IllegalStateException("Search HTTP " + response.statusCode());
      return response.body();
    };
    run(search, cpuTime, target, width, cycles, input);
    if (!server.isAlive() || Long.parseLong(Files.readString(pidFile).trim()) != pid) {
      throw new IllegalStateException("Server changed during measurement");
    }
  }

  public static void main(String[] args) throws Exception {
    boolean http = args.length == 4 && args[0].equals("--local-http");
    if (!http && args.length != 3) throw new IllegalArgumentException("Expected (STORE | --local-http PID_FILE) WIDTH CYCLES");
    int i = http ? 1 : 0;
    Path path = Path.of(args[i]);
    int width = Integer.parseInt(args[i + 1]), cycles = Integer.parseInt(args[i + 2]);
    if (width < 2 || width > 8 || cycles < 1 || cycles > 100) {
      throw new IllegalArgumentException("Use 2–8 workers and 1–100 cycles");
    }
    try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      if (http) {
        localHttp(path, width, cycles, input);
        return;
      }
      var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
      try (var catalog = CatalogStore.openForRead(path.resolve("catalog.sqlite").toString());
           var index = SearchIndexStore.openForRead(path.resolve("search-index.sqlite").toString())) {
        var allowed = new HashSet<String>();
        for (var source : catalog.listOntologies()) allowed.add(source.acronym());
        try (var provider = new CatalogSnapshotProvider(catalog, allowed)) {
          var service = new VersionAwareSearchService(provider, index, true, false);
          run(service::search, os::getProcessCpuTime, Map.of("mode", "offline"), width, cycles, input);
        }
      }
    }
  }
}
