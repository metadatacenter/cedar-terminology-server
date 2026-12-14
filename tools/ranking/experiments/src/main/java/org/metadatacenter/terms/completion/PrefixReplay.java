package org.metadatacenter.terms.completion;

import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.metadatacenter.terms.completion.PrefixHeads.*;

/** A bounded alternative to materializing every prefix of every name in memory. */
public final class PrefixReplay {
  private PrefixReplay() {}

  private record Stamp(Object key, long bytes, FileTime modified) {}
  private record Sample(String query, int limit, int classGroups, int branchGroups, int members,
                        double fullSearchMedianMs, double suggestionMedianMs) {}

  // Restrict this trial to a single, stable input generation. Side files and changes invalidate it.
  private static List<Stamp> stamps(Path store) throws IOException {
    var result = new ArrayList<Stamp>();
    for (var name : List.of("catalog.sqlite", "search-index.sqlite")) {
      Path p = store.resolve(name);
      if (Files.exists(Path.of(p + "-wal")) || Files.exists(Path.of(p + "-journal"))) {
        throw new IOException("Use a quiescent catalog and index");
      }
      var attributes = Files.readAttributes(p, BasicFileAttributes.class);
      result.add(new Stamp(attributes.fileKey(), attributes.size(), attributes.lastModifiedTime()));
    }
    return result;
  }

  private static SearchRequest request(String query, int limit) {
    return SearchRequest.paged(query, TYPES, List.of(), null, limit, 0);
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 3) throw new IllegalArgumentException("STORE NEW_DIRECTORY REPEATS");
    var store = Path.of(args[0]);
    int repeats = Integer.parseInt(args[2]);
    if (repeats < 1 || repeats > 50) throw new IllegalArgumentException("Use 1 to 50 repetitions");
    var before = stamps(store);
    var dir = Files.createDirectory(Path.of(args[1]));
    var file = dir.resolve("heads.sqlite");
    var queries = List.of("cell", "cellu", "cellular", "epithelial cell", "heart", "lung", "melanoma",
        "CL:0000066", "GO_0005634", "http://purl.obolibrary.org/obo/CL_0000084");
    try (var catalog = CatalogStore.openForRead(store.resolve("catalog.sqlite").toString());
         var index = SearchIndexStore.openForRead(store.resolve("search-index.sqlite").toString())) {
      var allowed = new HashSet<String>();
      for (var ontology : catalog.listOntologies()) allowed.add(ontology.acronym());
      try (var provider = new CatalogSnapshotProvider(catalog, allowed);
           var heads = new PrefixHeads(file)) {
        var service = new VersionAwareSearchService(provider, index, true, false);
        long start = System.nanoTime();
        for (var q : queries) heads.add(q, project(service.search(request(q, DEPTH))));
        heads.seal();
        long buildMs = (System.nanoTime() - start) / 1_000_000;
        var samples = new ArrayList<Sample>();
        for (var query : queries) {
          if (!before.equals(stamps(store))) throw new IOException("Input changed during trial");
          for (int limit : List.of(10, DEPTH)) {
            samples.add(measure(service, heads, request(query, limit), repeats));
          }
        }
        if (!before.equals(stamps(store))) throw new IOException("Input changed during trial");
        if (samples.stream().noneMatch(row -> row.members() > 0)) throw new IOException("No indexed targets");
        JSON.writerWithDefaultPrettyPrinter().writeValue(dir.resolve("results.json").toFile(), Map.of(
            "headBytes", Files.size(file), "buildMs", buildMs, "indexedSources", index.indexedOntologyCount(),
            "repeats", repeats, "samples", samples, "provisional", true));
        System.out.println("Verified " + samples.size() + " pages. Report " + dir.resolve("results.json"));
      }
    }
  }

  private static Sample measure(VersionAwareSearchService service, PrefixHeads heads, SearchRequest request,
                                int repeats) throws Exception {
    long[] oracle = new long[repeats], fast = new long[repeats];
    Suggestions expected = project(service.search(request));
    for (int i = -1; i < repeats; i++) {
      for (int j = 0; j < 2; j++) {
        boolean reference = (i + j) % 2 == 0;
        long start = System.nanoTime();
        var actual = reference ? project(service.search(request)) : heads.lookup(request).orElseThrow();
        long nanos = System.nanoTime() - start;
        if (!expected.equals(actual)) throw new IllegalStateException("Unexpected group or member for " + request);
        if (i >= 0) (reference ? oracle : fast)[i] = nanos;
      }
    }
    int members = expected.classes().stream().mapToInt(g -> g.members().size()).sum()
        + expected.branches().stream().mapToInt(g -> g.members().size()).sum();
    return new Sample(request.query(), request.limit(), expected.classes().size(), expected.branches().size(),
        members, median(oracle), median(fast));
  }

  private static double median(long[] samples) {
    Arrays.sort(samples);
    return (samples[samples.length / 2] + samples[(samples.length - 1) / 2]) / 2e6;
  }
}
