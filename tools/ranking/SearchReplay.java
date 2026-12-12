import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;

/** Run JSONL search requests against an isolated catalog using the server's own implementation. */
public class SearchReplay {
  public static void main(String[] args) throws Exception {
    if (args.length != 1 && !(args.length == 2 && args[1].equals("--legacy"))) {
      throw new IllegalArgumentException("STORE [--legacy]");
    }
    var dir = Path.of(args[0]);
    var json = new ObjectMapper();
    try (var catalog = CatalogStore.openForRead(dir.resolve("catalog.sqlite").toString());
         var index = SearchIndexStore.openForRead(dir.resolve("search-index.sqlite").toString());
         var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      var allowed = new HashSet<String>();
      for (var o : catalog.listOntologies()) {
        allowed.add(o.acronym());
      }
      try (var provider = new CatalogSnapshotProvider(catalog, allowed)) {
        var service = new VersionAwareSearchService(provider, index, args.length == 1, false);
        String line;
        while ((line = input.readLine()) != null) {
          var request = json.readValue(line, SearchRequest.class);
          long start = System.nanoTime();
          var response = service.search(request);
          double ms = (System.nanoTime() - start) / 1e6;
          System.out.println(json.writeValueAsString(Map.of("request", request, "ms", ms, "response", response)));
          if (System.out.checkError()) throw new java.io.IOException("Replay output failed");
        }
      }
    }
  }
}
