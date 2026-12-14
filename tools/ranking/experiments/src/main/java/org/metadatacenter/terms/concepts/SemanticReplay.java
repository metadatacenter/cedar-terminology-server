package org.metadatacenter.terms.concepts;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.completion.ServingContextFingerprint;
import org.metadatacenter.terms.concepts.ConceptRanker.Score;
import org.metadatacenter.terms.concepts.SemanticRanker.Decision;
import org.metadatacenter.terms.concepts.SemanticRanker.Evidence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Compare evidence ablations on one fixed pool. Terms, scores and decisions stay offline. */
public final class SemanticReplay {
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  enum Mode { EMPTY, IDENTITY, HIERARCHY, PATHS_ONLY, DEFINITIONS, FULL, SHUFFLED }
  record Result(List<String> labels, Map<Integer, Decision> decisions) {}
  record Comparison(String id, String query, List<String> baseline, Map<Mode, Result> results, List<List<Integer>> controls) {}

  static Map<Integer, List<Evidence>> inputs(Mode mode, EvidenceCapture.Row row, int anchor, long seed) {
    if (mode == Mode.EMPTY) return Map.of();
    Map<Integer, List<Evidence>> result = new TreeMap<>();
    boolean paths = mode == Mode.PATHS_ONLY || mode == Mode.HIERARCHY || mode == Mode.FULL || mode == Mode.SHUFFLED;
    boolean definitions = mode == Mode.DEFINITIONS || mode == Mode.FULL || mode == Mode.SHUFFLED;
    row.evidence().forEach((pos, members) -> result.put(pos, members.stream()
        .map(m -> new Evidence(m.source(), m.iri(), m.defining(),
            paths ? m.ancestors() : List.of(), paths ? m.ancestorLabels() : List.of(),
            definitions ? m.definition() : "")).toList()));
    if (mode == Mode.SHUFFLED) {
      // Permute only semantic payloads. Retain the exact winner, identities, owner
      // counts and whether each target has text and/or a path. Never shuffle imports in.
      Map<Integer, List<Evidence>> bundles = new TreeMap<>();
      for (var entry : result.entrySet()) {
        if (entry.getKey() == anchor) continue;
        for (var e : entry.getValue()) if (e.defining()) {
          bundles.computeIfAbsent(stratum(e), k -> new ArrayList<>()).add(e);
        }
      }
      Random random = new Random(seed ^ row.id().hashCode());
      bundles.values().forEach(group -> Collections.shuffle(group, random));
      result.replaceAll((pos, entries) -> pos == anchor ? entries : entries.stream().map(e -> {
        if (!e.defining()) return e;
        var group = bundles.get(stratum(e));
        var sample = group.remove(group.size() - 1);
        return new Evidence(e.source(), e.iri(), true, sample.ancestors(), sample.ancestorLabels(),
            sample.definition());
      }).toList());
    }
    return result;
  }

  private static int stratum(Evidence e) {
    return (e.definition().isBlank() ? 0 : 1) + (e.ancestors().isEmpty() ? 0 : 2);
  }

  static List<String> apply(List<Score> base, Map<Integer, Decision> changes) {
    Set<Integer> eligible = new HashSet<>();
    for (Score score : base) if (score.tier() == 2) eligible.add(score.position());
    if (!eligible.containsAll(changes.keySet())) throw new IllegalArgumentException("Protected or unknown group");
    for (var d : changes.values()) {
      if (d.adjustment() == 0 || d.reason().isBlank()) throw new IllegalArgumentException("Invalid adjustment");
    }
    List<Score> order = new ArrayList<>(base);
    order.sort(Comparator.comparingInt(Score::tier).thenComparingInt(s -> {
      var d = changes.get(s.position());
      return d == null ? s.cost() : Math.addExact(s.cost(), d.adjustment());
    }).thenComparingInt(Score::position));
    if (!order.isEmpty() && order.get(0) != base.get(0)) throw new IllegalArgumentException("Changed winner");
    return order.stream().map(s -> s.group().label()).toList();
  }

  static Comparison compare(ConceptReplay.Task task, ConceptReplay.Trace trace, EvidenceCapture.Row row, int repeats) {
    if (!trace.id().equals(task.id()) || !row.id().equals(task.id()) ||
        !trace.query().equals(task.query()) || !row.query().equals(task.query())) {
      throw new IllegalArgumentException("Misaligned case " + task.id());
    }
    var base = trace.candidate();
    var groups = base.stream().sorted(Comparator.comparingInt(Score::position)).map(Score::group).toList();
    if (!ConceptRanker.rank(task.query(), groups, ConceptRanker.Variant.REFINED).equals(base)) {
      throw new IllegalArgumentException("Changed refined baseline for " + task.id());
    }
    for (var entry : row.evidence().entrySet()) {
      var group = groups.get(entry.getKey() - 1);
      if (entry.getValue().size() > group.members() || group.obsolete()) {
        throw new IllegalArgumentException("Inconsistent group " + task.id());
      }
    }
    List<String> labels = apply(base, Map.of());
    Map<Mode, Result> results = new EnumMap<>(Mode.class);
    int anchor = base.isEmpty() ? 0 : base.get(0).position();
    long seed = 20261214L;
    for (Mode mode : Mode.values()) {
      var evidence = inputs(mode, row, anchor, seed);
      var changes = new TreeMap<>(SemanticRanker.decide(task.query(), base, evidence, mode == Mode.PATHS_ONLY));
      if (mode == Mode.EMPTY && !changes.isEmpty()) throw new IllegalArgumentException("No evidence");
      results.put(mode, new Result(apply(base, changes), changes));
    }
    // Store order as zero-based indexes into the refined list to avoid copying labels.
    Map<String, Integer> positions = new HashMap<>();
    for (int i = 0; i < labels.size(); i++) positions.put(labels.get(i), i);
    List<List<Integer>> controls = new ArrayList<>();
    for (int i = 1; i <= repeats; i++) {
      var facts = inputs(Mode.SHUFFLED, row, anchor, seed + i);
      var changes = SemanticRanker.decide(task.query(), base, facts);
      controls.add(apply(base, changes).stream().map(positions::get).toList());
    }
    return new Comparison(task.id(), task.query(), labels, results, controls);
  }

  private static String hash(Path p) throws IOException {
    return ServingContextFingerprint.sha256File(p);
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 3 && args.length != 4)
      throw new IllegalArgumentException("CAPTURE CORPUS NEW_DIRECTORY [EXTRA_SHUFFLES]");
    int repeats = args.length == 4 ? Integer.parseInt(args[3]) : 0;
    if (repeats < 0 || repeats > 1000) throw new IllegalArgumentException("Expected 0 to 1000 extra shuffles");
    Path dir = Path.of(args[0]), corpus = Path.of(args[1]), dest = Path.of(args[2]);
    Path trace = dir.resolve("refined-trace.jsonl"), evidence = dir.resolve(EvidenceCapture.FILE);
    var manifest = JSON.readTree(Files.readString(dir.resolve("manifest.json")));
    String corpusHash = hash(corpus), traceHash = hash(trace), evidenceHash = hash(evidence);
    var tasks = ConceptReplay.tasks(corpus);
    if (!corpusHash.equals(manifest.path("corpusSha256").textValue()) ||
        !evidenceHash.equals(manifest.path("evidenceSha256").textValue()) ||
        manifest.path("cases").asInt() != tasks.size()) throw new IllegalArgumentException("Wrong capture");
    Files.createDirectory(dest);
    Path comparisons = dest.resolve("comparisons.jsonl");
    try (var traces = Files.newBufferedReader(trace);
         var facts = Files.newBufferedReader(evidence);
         var out = Files.newBufferedWriter(comparisons)) {
      for (var task : tasks) {
        var row = compare(task, JSON.readValue(traces.readLine(), ConceptReplay.Trace.class),
            JSON.readValue(facts.readLine(), EvidenceCapture.Row.class), repeats);
        out.write(JSON.writeValueAsString(row));
        out.newLine();
      }
      if (traces.readLine() != null || facts.readLine() != null) throw new IOException("Extra cases");
    }
    if (!hash(trace).equals(traceHash) || !hash(evidence).equals(evidenceHash) ||
        !hash(corpus).equals(corpusHash)) throw new IOException("Inputs changed");
    JSON.writeValue(dest.resolve("manifest.json").toFile(), Map.of("cases", tasks.size(),
        "corpusSha256", corpusHash, "traceSha256", traceHash, "evidenceSha256", evidenceHash,
        "comparisonsSha256", hash(comparisons), "modes", Mode.values(), "extraShuffles", repeats));
  }
}
