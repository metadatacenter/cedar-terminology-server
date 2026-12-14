import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Map;
import java.util.regex.Pattern;

/** Offline first-hit experiment. No changes to full search, its counts or its pages. */
public class ExactIdentifierProbe {
  private static final Pattern LOCAL = Pattern.compile("([A-Za-z][A-Za-z0-9]*)[:_]([0-9]+)");
  private static final String OBO = "http://purl.obolibrary.org/obo/";
  record Result(String status, String source, String version, String iri) {}

  private static Result skip(String reason) {
    return new Result(reason, null, null, null);
  }

  static Result probe(CatalogStore catalog, SearchIndexStore index, SearchRequest request) throws SQLException {
    if (request.sourcesOrEmpty().size() != 1 || request.typesOrAll().size() != 1
        || request.offset() != null && request.offset() != 0) return skip("scope");
    var source = request.sourcesOrEmpty().get(0);
    if (source.version() != null) return skip("pinned");
    if (!"bioportal".equalsIgnoreCase(source.systemOrDefault())) return skip("authority");
    var kind = request.typesOrAll().get(0);
    if (!"class".equals(kind) && !"branch".equals(kind)) return skip("kind");
    var name = source.sourceAcronym();
    var text = request.queryOrEmpty();
    var local = LOCAL.matcher(text);
    boolean compact = local.matches();
    if (compact && !local.group(1).equals(name)) return skip("namespace");
    if (!compact && !text.startsWith("http://") && !text.startsWith("https://")) return skip("text");

    var indexed = index.indexedVersion(name);
    if (indexed.isEmpty() || !indexed.equals(catalog.resolveLatest(name).map(CatalogStore.SnapshotInfo::versionId))) {
      return skip("unaligned");
    }
    String version = indexed.get();
    String iri = text;
    if (compact) {
      var prefix = catalog.snapshotIdentity(name, version).map(CatalogStore.SnapshotIdentity::rawNamespace);
      if (prefix.isEmpty() || !prefix.get().equals(OBO + name + "_")) return skip("namespace");
      iri = prefix.get() + local.group(2);
    }
    var term = index.term(name, iri);
    if (term.isEmpty()) return skip("absent");
    if ("branch".equals(kind) && !term.get().hasChildren()) return skip("leaf");
    if (term.get().obsolete()) return skip("obsolete");
    return new Result("hit", name, version, term.get().iri());
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 2) throw new IllegalArgumentException("Expected STORE REPETITIONS");
    var store = Path.of(args[0]);
    int repetitions = Integer.parseInt(args[1]);
    if (repetitions < 1 || repetitions > 1000) throw new IllegalArgumentException("Use 1–1000 repetitions");
    var mapper = new ObjectMapper();
    try (var catalog = CatalogStore.openForRead(store.resolve("catalog.sqlite").toString());
         var index = SearchIndexStore.openForRead(store.resolve("search-index.sqlite").toString());
         var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      String line;
      while ((line = input.readLine()) != null) {
        var request = mapper.readValue(line, SearchRequest.class);
        var result = probe(catalog, index, request);
        double[] ms = new double[repetitions];
        for (int i = 0; i < repetitions; i++) {
          long start = System.nanoTime();
          var next = probe(catalog, index, request);
          ms[i] = (System.nanoTime() - start) / 1e6;
          if (!next.equals(result)) throw new IllegalStateException("Unstable lookup");
        }
        Arrays.sort(ms);
        System.out.println(mapper.writeValueAsString(Map.of("request", request, "result", result,
            "repetitions", repetitions, "p50ms", ms[(repetitions-1)/2], "p95ms", ms[(95*repetitions-1)/100])));
        if (System.out.checkError()) throw new java.io.IOException("Probe output failed");
      }
    }
  }
}
