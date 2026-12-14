import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** Offline, synchronized search batches against a fixed local store. */
public class SearchBatchReplay {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<String> SHAPES = List.of("single", "same", "mixed");
  record Page(SearchRequest request, JsonNode expected) {}
  record Call(long start, long end, SearchResponse response) {}
  record Batch(String shape, List<Integer> offsets, double processCpuMs, double wallMs,
               List<Double> callMs, boolean allOverlapped) {}

  static List<Page> reference(VersionAwareSearchService service, SearchRequest base, int width) throws Exception {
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
      var result = service.search(request);
      var block = result.results().get(base.typesOrAll().get(0));
      if (block.currentOffset() != offset || block.collection().isEmpty()) {
        throw new IllegalArgumentException("Need nonempty, distinct pages at each offset");
      }
      for (var selector : base.sourcesOrEmpty()) {
        var source = result.sources().stream().filter(s -> s.sourceAcronym().equals(selector.sourceAcronym()))
            .findFirst().orElseThrow();
        if (source.version() == null || selector.version() != null
            && !selector.version().id().equals(source.version().id())) {
          throw new IllegalArgumentException("Unresolved or non-exact control release");
        }
      }
      pages.add(new Page(request, JSON.valueToTree(result)));
    }
    return pages;
  }

  static Batch batch(VersionAwareSearchService service, ExecutorService pool, List<Page> pages,
                     String shape, int first, com.sun.management.OperatingSystemMXBean os) throws Exception {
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
    long cpu = os.getProcessCpuTime();
    long start = System.nanoTime();
    go.countDown();
    List<Call> calls = new ArrayList<>();
    for (var future : futures) calls.add(future.get(120, TimeUnit.SECONDS));
    long end = System.nanoTime();
    long cpuEnd = os.getProcessCpuTime();
    if (cpu < 0 || cpuEnd < cpu) throw new IllegalStateException("Process CPU measurement unavailable");
    // Keep serialization and all assertions outside both measured intervals.
    for (int i = 0; i < n; i++) {
      if (!tasks.get(i).expected().equals(JSON.valueToTree(calls.get(i).response()))) {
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

  public static void main(String[] args) throws Exception {
    if (args.length != 3) throw new IllegalArgumentException("Expected STORE WIDTH CYCLES");
    Path dir = Path.of(args[0]);
    int width = Integer.parseInt(args[1]), cycles = Integer.parseInt(args[2]);
    if (width < 2 || width > 8 || cycles < 1 || cycles > 100) {
      throw new IllegalArgumentException("Use 2–8 workers and 1–100 cycles");
    }
    var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    try (var catalog = CatalogStore.openForRead(dir.resolve("catalog.sqlite").toString());
         var index = SearchIndexStore.openForRead(dir.resolve("search-index.sqlite").toString());
         var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      var allowed = new HashSet<String>();
      for (var source : catalog.listOntologies()) allowed.add(source.acronym());
      try (var provider = new CatalogSnapshotProvider(catalog, allowed)) {
        var service = new VersionAwareSearchService(provider, index, true, false);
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
                var b = batch(service, pool, pages, shape, Math.floorMod(round, width), os);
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
            System.out.println(JSON.writeValueAsString(Map.of("request", request, "width", width,
                "cycles", cycles, "serialPageDigests", checksums, "summary", summary, "batches", measured)));
            if (System.out.checkError()) throw new java.io.IOException("Batch output failed");
          }
        } finally {
          pool.shutdownNow();
          if (!pool.awaitTermination(120, TimeUnit.SECONDS)) throw new TimeoutException("Active search workers");
        }
      }
    }
  }
}
