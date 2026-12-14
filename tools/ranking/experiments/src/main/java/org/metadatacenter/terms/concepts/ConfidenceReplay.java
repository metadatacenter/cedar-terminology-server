package org.metadatacenter.terms.concepts;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.concepts.PreferenceRanker.Candidate;
import org.metadatacenter.terms.concepts.PreferenceRanker.Observation;
import org.metadatacenter.terms.concepts.PreferenceReplay.Group;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.metadatacenter.terms.concepts.ContextReplay.digest;
import static org.metadatacenter.terms.concepts.PreferenceReplay.check;

/** Pair release-specific facts with a frozen plan. No target access. */
final class ConfidenceReplay {
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
      .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
  record Signal(double score, boolean retired, List<String> aliases, List<String> equivalents) {}
  record Signals(String id, List<Signal> values) {}
  record Profile(ConfidenceRanker.Result full, ConfidenceRanker.Result position, ConfidenceRanker.Result flat, ConfidenceRanker.Result plain) {}
  record Result(String id, ConceptPreferenceIndex.Result rich, List<Profile> profiles) {}

  static Result predict(Group g, Signals evidence, ConceptPreferenceIndex model, PreferenceRanker exact) {
    if (!g.id().equals(evidence.id()) || g.rows().size() != evidence.values().size())
      throw new IllegalArgumentException("Misaligned signals");
    var rows = new ArrayList<Candidate>();
    var facts = new ArrayList<ConceptPreferenceIndex.Evidence>();
    var scores = new ArrayList<Double>();
    for (int i = 0; i < g.rows().size(); i++) {
      var r = g.rows().get(i);
      var signal = evidence.values().get(i);
      rows.add(new Candidate(r.source(), r.iri(), r.version(), r.defining() && !signal.retired(),
          r.obsolete(), r.identifier(), r.match()));
      scores.add(signal.score());
      facts.add(new ConceptPreferenceIndex.Evidence(signal.aliases(), signal.equivalents()));
    }
    var rich = model.rank(g.label(), rows, facts);
    var plain = exact.rank(g.label(), rows, 1, 5);
    var results = new ArrayList<Profile>();
    List<List<String>> profiles = g.profiles().isEmpty() ? List.of(List.of()) : g.profiles();
    for (var votes : profiles) {
      results.add(new Profile(
          ConfidenceRanker.rank(rows, rich.decision(), rich.channel(), votes, scores),
          ConfidenceRanker.rank(rows, rich.decision(), rich.channel(), votes, List.of()),
          ConfidenceRanker.rank(rows, rich.decision(), rich.channel(), votes, Collections.nCopies(rows.size(), 1.0)),
          ConfidenceRanker.rank(rows, plain, "exact", votes, scores)));
    }
    return new Result(g.id(), rich, results);
  }

  static void replay(Path dir, Path signals, Path output) throws IOException {
    String plan = digest(dir.resolve("manifest.json"));
    String frozen = digest(signals.resolve("manifest.json"));
    if (!plan.equals(JSON.readTree(Files.readString(signals.resolve("manifest.json"))).path("plan").textValue()))
      throw new IOException("Wrong plan");
    check(dir, "training");
    check(dir, "groups");
    check(signals, "signals");
    var training = new ArrayList<Observation>();
    for (String line : Files.readAllLines(dir.resolve("training.jsonl")))
      training.add(JSON.readValue(line, Observation.class));
    var model = ConceptPreferenceIndex.fit(training);
    var exact = PreferenceRanker.fit(training);
    var ids = new HashSet<String>();
    Files.createDirectory(output);
    Path results = output.resolve("results.jsonl");
    try (var input = Files.newBufferedReader(dir.resolve("groups.jsonl"));
         var facts = Files.newBufferedReader(signals.resolve("signals.jsonl"));
         var out = Files.newBufferedWriter(results)) {
      String line;
      while ((line = input.readLine()) != null) {
        var g = JSON.readValue(line, Group.class);
        if (g.id().isBlank() || !ids.add(g.id())) throw new IOException("Missing or repeated group ID");
        var evidence = JSON.readValue(facts.readLine(), Signals.class);
        out.write(JSON.writeValueAsString(predict(g, evidence, model, exact)));
        out.newLine();
      }
      if (facts.readLine() != null) throw new IOException("Excess signals");
    }
    check(dir, "training");
    check(dir, "groups");
    check(signals, "signals");
    if (!plan.equals(digest(dir.resolve("manifest.json"))) || !frozen.equals(digest(signals.resolve("manifest.json"))))
      throw new IOException("Changed manifest");
    JSON.writeValue(output.resolve("manifest.json").toFile(),
        Map.of("plan", plan, "signals", frozen, "results", digest(results), "groups", ids.size()));
  }

  public static void main(String[] args) throws IOException {
    if (args.length == 4 && "--folds".equals(args[3])) {
      Files.createDirectory(Path.of(args[2]));
      for (int i = 0; i < 5; i++) replay(Path.of(args[0], "" + i), Path.of(args[1], "" + i), Path.of(args[2], "" + i));
      return;
    }
    if (args.length != 3) throw new IllegalArgumentException("PLAN SIGNALS NEW_RESULTS [--folds]");
    replay(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]));
  }
}
