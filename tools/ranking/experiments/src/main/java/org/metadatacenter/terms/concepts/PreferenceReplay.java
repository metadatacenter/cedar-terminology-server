package org.metadatacenter.terms.concepts;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.concepts.PreferenceRanker.Candidate;
import org.metadatacenter.terms.concepts.PreferenceRanker.Decision;
import org.metadatacenter.terms.concepts.PreferenceRanker.Observation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Replay a frozen history on every supplied group, without opening the held-out judgments. */
final class PreferenceReplay {
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
  record Group(String id, String label, List<Candidate> rows, List<List<String>> profiles) {}
  record Result(String id, Decision single, Decision confirmed, Decision deep,
                List<List<Integer>> siblings, List<List<Integer>> combined) {}

  static List<List<Integer>> siblings(Group g) {
    if (g.profiles().isEmpty()) return List.of();
    var members = g.rows().stream().map(c -> new SourceRanker.Member(c.source(), c.iri(), c.defining(),
        c.obsolete(), c.identifier(), List.of(), "")).toList();
    var rows = g.rows().stream().map(c -> new ConceptReplay.SourceRow(c.source(), c.iri(), c.version(),
        c.match(), c.obsolete(), !c.defining())).toList();
    var base = java.util.stream.IntStream.range(0, rows.size()).boxed().toList();
    var group = new SourceReplay.Group(g.label(), g.label(), rows, members, base);
    return g.profiles().stream().map(votes -> {
      var peers = new NeighborReplay.Input("", "", List.of(), votes, List.of());
      return SourceReplay.rank(group, peers, peers, SourceReplay.Mode.FOCUSED_NEAR);
    }).toList();
  }

  static void check(Path dir, String key) throws IOException {
    var meta = JSON.readTree(Files.readString(dir.resolve("manifest.json")));
    if (!ContextReplay.digest(dir.resolve(key + ".jsonl")).equals(meta.path(key).textValue()))
      throw new IOException("Changed " + key);
  }

  static void replay(Path dir, Path output) throws IOException {
    String manifest = ContextReplay.digest(dir.resolve("manifest.json"));
    check(dir, "training");
    check(dir, "groups");
    var history = new ArrayList<Observation>();
    for (String line : Files.readAllLines(dir.resolve("training.jsonl")))
      history.add(JSON.readValue(line, Observation.class));
    var model = PreferenceRanker.fit(history);
    var ids = new HashSet<String>();
    Files.createDirectory(output);
    Path results = output.resolve("results.jsonl");
    try (var input = Files.newBufferedReader(dir.resolve("groups.jsonl"));
         var out = Files.newBufferedWriter(results)) {
      String line;
      while ((line = input.readLine()) != null) {
        Group g = JSON.readValue(line, Group.class);
        if (g.id().isBlank() || !ids.add(g.id())) throw new IOException("Missing or repeated group ID");
        var single = model.rank(g.label(), g.rows(), 1, 5);
        var siblings = siblings(g);
        var result = new Result(g.id(), single,
            model.rank(g.label(), g.rows(), 2, 5), model.rank(g.label(), g.rows(), 1, Integer.MAX_VALUE),
            siblings, siblings.stream().map(single::withSiblingFallback).toList());
        out.write(JSON.writeValueAsString(result));
        out.newLine();
      }
    }
    check(dir, "training");
    check(dir, "groups");
    if (!manifest.equals(ContextReplay.digest(dir.resolve("manifest.json"))))
      throw new IOException("Changed manifest");
    JSON.writeValue(output.resolve("manifest.json").toFile(),
        Map.of("plan", manifest, "results", ContextReplay.digest(results), "groups", ids.size()));
  }

  public static void main(String[] args) throws IOException {
    if (args.length == 3 && "--folds".equals(args[2])) {
      Files.createDirectory(Path.of(args[1]));
      for (int i = 0; i < 5; i++) replay(Path.of(args[0], "" + i), Path.of(args[1], "" + i));
      return;
    }
    if (args.length != 2) throw new IllegalArgumentException("PLAN NEW_RESULTS [--folds]");
    replay(Path.of(args[0]), Path.of(args[1]));
  }
}
