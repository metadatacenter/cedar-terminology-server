package org.metadatacenter.terms.concepts;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.concepts.ConceptReplay.SourceRow;
import org.metadatacenter.terms.concepts.NeighborReplay.Input;
import org.metadatacenter.terms.concepts.SourceRanker.Member;
import org.metadatacenter.terms.search.SearchResponse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.IntStream;

/** Replay within a group only. Rank indexes always refer to the original server response. */
final class SourceReplay {
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  record Test(int context, int position) {}
  record Batch(String id, String query, List<Input> items, List<Test> tests) {}
  enum Mode { FIELD, NAMES, SOURCES, FULL, SINGLE, REPEAT, NEAR, FOCUSED, FOCUSED_NEAR }
  record Trial(Map<Mode, List<Integer>> orders, List<List<Integer>> controls) {}
  record Stress(int position, int specimen, int equipment) {}
  record Result(String id, List<Trial> trials, List<Stress> stress) {}
  record Group(String query, String label, List<SourceRow> rows, List<Member> members, List<Integer> base) {}

  static Group align(String query, String label, List<SourceRow> rows, List<EvidenceCapture.Member> facts) {
    var members = new ArrayList<Member>();
    var active = facts.iterator();
    for (var r : rows) {
      var m = r.obsolete() ? null : active.next();
      if (m != null && (!m.iri().equals(r.iri()) || !m.source().equals(r.source()) || r.imported() && m.defining()))
        throw new IllegalArgumentException("Misaligned source evidence");
      members.add(new Member(r.source(), r.iri(), m != null && m.defining(), r.obsolete(),
          SearchResponse.MATCH_IDENTIFIER.equals(r.match()), m == null ? List.of() : m.ancestorLabels(),
          m == null ? "" : m.definition()));
    }
    if (active.hasNext()) throw new IllegalArgumentException("Extra evidence");
    return new Group(query, label, rows, members, IntStream.range(0, rows.size()).boxed().toList());
  }

  // One source gets a single opportunity. Move only its first row, preserving all other rows.
  static List<Integer> promote(Group group, List<String> sources, int minimum, int depth) {
    var counts = new HashMap<String, Integer>();
    for (String s : sources) counts.merge(s.toUpperCase(Locale.ROOT), 1, Integer::sum);
    int best = minimum - 1, pick = -1;
    boolean tie = false;
    var seen = new HashSet<String>();
    for (int i = 0; i < group.members().size(); i++) {
      Member m = group.members().get(i);
      if (m.obsolete() || !m.defining() || m.identifier()) break;
      String name = m.source().toUpperCase(Locale.ROOT);
      if (!seen.add(name)) continue;
      int votes = counts.getOrDefault(name, 0);
      if (votes > best) {
        best = votes;
        pick = i;
        tie = false;
      } else if (votes == best) tie = true;
    }
    if (tie || pick <= 0 || pick >= depth) return group.base();
    var order = new ArrayList<>(group.base());
    order.add(0, order.remove(pick));
    return order;
  }

  static List<Integer> rank(Group g, Input context, Input peers, Mode mode) {
    if (g.members().stream().anyMatch(Member::identifier)
        || g.rows().stream().anyMatch(r -> r.version() == null || r.version().isBlank())
        || g.rows().stream().map(SourceRow::match).distinct().count() != 1) return g.base();
    List<Integer> order = switch (mode) {
      // One vote is enough in a small neighborhood if it represents at least half the votes.
      case SINGLE, REPEAT, NEAR, FOCUSED, FOCUSED_NEAR -> {
        boolean focused = mode == Mode.FOCUSED || mode == Mode.FOCUSED_NEAR;
        boolean near = mode == Mode.NEAR || mode == Mode.FOCUSED_NEAR;
        int minimum = mode == Mode.SINGLE || (focused && peers.sources().size() <= 2) ? 1 : 2;
        yield promote(g, peers.sources(), minimum, near ? 5 : Integer.MAX_VALUE);
      }
      default -> SourceRanker.rank(g.query(), g.label(), g.members(),
          mode == Mode.FIELD || mode == Mode.FULL ? context.field() : "",
          mode == Mode.FIELD || mode == Mode.FULL ? context.template() : "",
          mode == Mode.NAMES || mode == Mode.FULL ? peers.neighbors() : List.of(),
          mode == Mode.SOURCES || mode == Mode.FULL ? peers.sources() : List.of());
    };
    if (order.size() != g.base().size() || !new HashSet<>(order).containsAll(g.base()))
      throw new IllegalArgumentException("Invalid source permutation");
    // The generic scorer can sort a homogeneous import band. In this experiment
    // imported and unknown rows keep their original slots, including within bands.
    order = new ArrayList<>(order);
    var seen = new HashMap<String, Integer>();
    for (int i = 0; i < order.size(); i++) {
      int j = order.get(i);
      var member = g.members().get(j);
      if (i != j && (member.obsolete() || member.defining() != g.members().get(i).defining()))
        throw new IllegalArgumentException("Crossed a protected boundary");
      if (!member.defining()) {
        order.set(i, i);
        j = i;
        member = g.members().get(i);
      }
      if (seen.getOrDefault(member.source(), -1) >= j) return g.base();
      seen.put(member.source(), j);
    }
    return order;
  }

  static Result run(Batch batch, ConceptReplay.Trace trace, ConceptReplay.SourceGroups source,
                    EvidenceCapture.Row facts, Mode control) {
    if (!List.of(trace.id(), source.id(), facts.id()).stream().allMatch(batch.id()::equals)
        || !List.of(trace.query(), source.query(), facts.query()).stream().allMatch(batch.query()::equals)
        || trace.candidate().size() != source.groups().size()) throw new IllegalArgumentException("Wrong query");
    var groups = new TreeMap<Integer, Group>();
    var stress = new ArrayList<Stress>();
    for (var score : trace.candidate()) {
      int pos = score.position();
      var rows = source.groups().get(pos - 1);
      if (score.group().members() != rows.size()) throw new IllegalArgumentException("Wrong group");
      var g = align(batch.query(), score.group().label(), rows, facts.evidence().getOrDefault(pos, List.of()));
      if (rows.stream().filter(r -> !r.obsolete()).map(SourceRow::source).distinct().count() < 2) continue;
      groups.put(pos, g);
      var specimen = batch.items().get(0);
      var equipment = batch.items().get(1);
      int a = rank(g, specimen, specimen, control).get(0);
      int b = rank(g, equipment, equipment, control).get(0);
      stress.add(new Stress(pos, a, b));
    }
    var trials = new ArrayList<Trial>();
    for (Test test : batch.tests()) {
      var g = Objects.requireNonNull(groups.get(test.position()));
      Input current = batch.items().get(test.context());
      var orders = new EnumMap<Mode, List<Integer>>(Mode.class);
      for (Mode mode : Mode.values()) orders.put(mode, rank(g, current, current, mode));
      var cache = new HashMap<Integer, List<Integer>>();
      cache.put(test.context(), orders.get(control));
      var swaps = current.swaps().stream().map(j -> cache.computeIfAbsent(j,
          k -> rank(g, current, batch.items().get(k), control))).toList();
      trials.add(new Trial(orders, swaps));
    }
    return new Result(batch.id(), trials, stress);
  }

  public static void main(String[] args) throws IOException {
    if (args.length != 4) throw new IllegalArgumentException("CAPTURE CASES NEW_REPLAY CONTROL_MODE");
    var control = Mode.valueOf(args[3]);
    Path dir = Path.of(args[0]), cases = Path.of(args[1]), out = Path.of(args[2]);
    Map<String, Path> files = Map.of("inputs", cases.resolve("inputs.jsonl"),
        "members", dir.resolve("members.jsonl"), "trace", dir.resolve("refined-trace.jsonl"),
        "evidence", dir.resolve(EvidenceCapture.FILE));
    var metadata = cases.resolve("manifest.json");
    String hash = ContextReplay.digest(metadata);
    var manifest = JSON.readTree(Files.readString(metadata));
    for (var entry : files.entrySet())
      if (!ContextReplay.digest(entry.getValue()).equals(manifest.path(entry.getKey()).textValue()))
        throw new IOException("Wrong " + entry.getKey());
    Files.createDirectory(out);
    Path results = out.resolve("results.jsonl");
    int n = 0;
    try (var inputs = Files.newBufferedReader(files.get("inputs"));
         var groups = Files.newBufferedReader(files.get("members"));
         var traces = Files.newBufferedReader(files.get("trace"));
         var facts = Files.newBufferedReader(files.get("evidence"));
         var output = Files.newBufferedWriter(results)) {
      String line;
      while ((line = inputs.readLine()) != null) {
        var result = run(JSON.readValue(line, Batch.class), JSON.readValue(traces.readLine(), ConceptReplay.Trace.class),
            JSON.readValue(groups.readLine(), ConceptReplay.SourceGroups.class),
            JSON.readValue(facts.readLine(), EvidenceCapture.Row.class), control);
        output.write(JSON.writeValueAsString(result));
        output.newLine();
        n++;
      }
      if (groups.readLine() != null || traces.readLine() != null || facts.readLine() != null
          || n != manifest.path("cases").asInt()) throw new IOException("Incomplete source replay");
    }
    for (var entry : files.entrySet())
      if (!ContextReplay.digest(entry.getValue()).equals(manifest.path(entry.getKey()).textValue()))
        throw new IOException("Changed " + entry.getKey());
    JSON.writeValue(out.resolve("manifest.json").toFile(), Map.of("cases", hash,
        "results", ContextReplay.digest(results), "control", control.name()));
  }
}
