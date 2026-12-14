package org.metadatacenter.terms.concepts;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.completion.ServingContextFingerprint;
import org.metadatacenter.terms.concepts.ConceptRanker.Score;
import org.metadatacenter.terms.concepts.SemanticRanker.Evidence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Offline only. No observed targets enter ranking, no field or template text leaves the replay. */
public final class ContextReplay {
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  record Context(String field, String template, List<List<String>> controls) {}
  record Batch(String id, String query, List<Context> items) {}
  record Order(List<Integer> order, Map<Integer, SemanticRanker.Decision> decisions) {}
  record Comparison(Order field, Order template, Order both, List<List<Integer>> controls) {}
  record Output(String id, List<Comparison> results) {}

  final List<Score> base;
  final Map<Integer, List<Evidence>> evidence;
  private final Map<String, Integer> ranks = new HashMap<>();
  final String query;

  ContextReplay(String query, List<Score> base, Map<Integer, List<Evidence>> evidence) {
    this.query = query;
    this.base = base;
    this.evidence = evidence;
    var groups = base.stream().sorted(Comparator.comparingInt(Score::position)).map(Score::group).toList();
    if (!ConceptRanker.rank(query, groups, ConceptRanker.Variant.REFINED).equals(base)) {
      throw new IllegalArgumentException("Refined trace mismatch");
    }
    for (int i = 0; i < base.size(); i++) {
      if (ranks.put(base.get(i).group().label(), i + 1) != null) throw new IllegalArgumentException("Duplicate");
    }
    if (!score("", "").decisions().isEmpty()) throw new IllegalArgumentException("Missing context fallback");
  }

  Order score(String field, String template) {
    return apply(ContextRanker.decide(query, base, evidence, field, template));
  }

  Order apply(Map<Integer, SemanticRanker.Decision> decisions) {
    var changes = new TreeMap<>(decisions);
    var labels = SemanticReplay.apply(base, changes);
    return new Order(labels.stream().map(ranks::get).toList(), changes);
  }

  private Comparison compare(Context c) {
    var controls = new ArrayList<List<Integer>>();
    for (var pair : c.controls()) {
      if (pair.size() != 2) throw new IllegalArgumentException("Expected context pair");
      controls.add(score(pair.get(0), pair.get(1)).order());
    }
    return new Comparison(score(c.field(), ""), score("", c.template()), score(c.field(), c.template()), controls);
  }

  static String digest(Path file) throws IOException {
    return ServingContextFingerprint.sha256File(file);
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 3 && args.length != 4) throw new IllegalArgumentException("CAPTURE CASES NEW_OUTPUT [MODE]");
    var policy = args.length == 4 ? Arrays.stream(NeighborReplay.Policy.values())
        .filter(p -> p.name().equals(args[3])).findFirst().orElse(null) : null;
    boolean neighbors = policy != null;
    var mode = args.length == 4 && !neighbors ? SemanticReplay.Mode.valueOf(args[3]) : SemanticReplay.Mode.FULL;
    if (!Set.of(SemanticReplay.Mode.FULL, SemanticReplay.Mode.EMPTY, SemanticReplay.Mode.HIERARCHY,
        SemanticReplay.Mode.DEFINITIONS).contains(mode)) throw new IllegalArgumentException("Unknown evidence mode");
    Path dir = Path.of(args[0]), cases = Path.of(args[1]), out = Path.of(args[2]);
    Map<String, Path> files = Map.of("inputs", cases.resolve("inputs.jsonl"),
        "evidence", dir.resolve(EvidenceCapture.FILE), "trace", dir.resolve("refined-trace.jsonl"));
    Path metadata = cases.resolve("manifest.json");
    var hash = digest(metadata);
    var manifest = JSON.readTree(Files.readString(metadata));
    for (var file : files.entrySet()) {
      if (!digest(file.getValue()).equals(manifest.path(file.getKey()).textValue()))
        throw new IOException("Changed " + file.getKey());
    }
    Files.createDirectory(out);
    Path results = out.resolve("results.jsonl");
    Set<String> seen = new HashSet<>();
    try (var batches = Files.newBufferedReader(files.get("inputs"));
         var traces = Files.newBufferedReader(files.get("trace"));
         var facts = Files.newBufferedReader(files.get("evidence"));
         var output = Files.newBufferedWriter(results)) {
      String line;
      while ((line = batches.readLine()) != null) {
        var context = neighbors ? null : JSON.readValue(line, Batch.class);
        var nearby = neighbors ? JSON.readValue(line, NeighborReplay.Batch.class) : null;
        var id = neighbors ? nearby.id() : context.id();
        var query = neighbors ? nearby.query() : context.query();
        var trace = JSON.readValue(traces.readLine(), ConceptReplay.Trace.class);
        var row = JSON.readValue(facts.readLine(), EvidenceCapture.Row.class);
        if (!seen.add(id) || !id.equals(trace.id()) || !id.equals(row.id()) ||
            !query.equals(trace.query()) || !query.equals(row.query()))
          throw new IOException("Misaligned context");
        var evidence = SemanticReplay.inputs(mode, row, 0, 0);
        var replay = new ContextReplay(query, trace.candidate(), evidence);
        Object result = neighbors ? NeighborReplay.compare(replay, nearby, policy)
            : new Output(id, context.items().stream().map(replay::compare).toList());
        output.write(JSON.writeValueAsString(result));
        output.newLine();
      }
      if (traces.readLine() != null || facts.readLine() != null || manifest.path("queries").asInt() != seen.size())
        throw new IOException("Incomplete context replay");
    }
    for (var file : files.entrySet()) {
      if (!digest(file.getValue()).equals(manifest.path(file.getKey()).textValue()))
        throw new IOException("Inputs changed during replay");
    }
    JSON.writeValue(out.resolve("manifest.json").toFile(), Map.of(
        "mode", neighbors ? policy.name() : mode.name(), "cases", hash, "results", digest(results)));
  }
}
