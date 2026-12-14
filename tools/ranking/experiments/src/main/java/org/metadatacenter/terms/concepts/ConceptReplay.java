package org.metadatacenter.terms.concepts;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract;
import org.metadatacenter.terms.completion.ServingContextFingerprint;
import org.metadatacenter.terms.concepts.ConceptRanker.Group;
import org.metadatacenter.terms.concepts.ConceptRanker.Score;
import org.metadatacenter.terms.concepts.ConceptRanker.Variant;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.SearchResponse.ClassHit;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.DefiningOntologyMatcher;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Replay the served Terms tab once per case. Only query text reaches the experimental ranker. */
public final class ConceptReplay {
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  private static final int DEPTH = 100;
  record SourceRow(String source, String iri, String version, String match, boolean obsolete, boolean imported) {}
  record SourceGroups(String id, String query, List<List<SourceRow>> groups) {}
  record Task(String id, String query) {}
  record Comparison(String id, String query, List<String> baseline, List<String> candidate) {}
  record Trace(String id, String query, long totalHits, Integer totalLabels, boolean capped,
               List<Score> candidate) {}

  static List<Task> tasks(Path corpus) throws Exception {
    List<Task> tasks = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (String line : Files.readAllLines(corpus)) {
      var row = JSON.readTree(line);
      String id = row.path("id").textValue();
      String query = row.path("query").textValue();
      if (id == null || id.isBlank() || !seen.add(id) || query == null ||
          query.isBlank() || !query.equals(query.strip())) {
        throw new IllegalArgumentException("Invalid or repeated case at line " + (tasks.size() + 1));
      }
      tasks.add(new Task(id, query));
    }
    if (tasks.isEmpty()) throw new IllegalArgumentException("Empty corpus");
    return tasks;
  }

  static List<Group> groups(String query, List<ClassHit> hits, Map<String, Set<String>> prefixes,
                            Map<String, List<SearchIndexStore.IndexedName>> names) {
    Map<String, List<ClassHit>> byLabel = new LinkedHashMap<>();
    for (var hit : hits) {
      byLabel.computeIfAbsent(GroupedSuggestionsContract.labelKey(hit.termLabel()),
          k -> new ArrayList<>()).add(hit);
    }
    List<Group> result = new ArrayList<>();
    for (var members : byLabel.values()) {
      Set<String> owners = new HashSet<>();
      Set<String> iris = new HashSet<>();
      boolean exactAlias = false, identifier = false, obsolete = true;
      for (var h : members) {
        identifier |= SearchResponse.MATCH_IDENTIFIER.equals(h.matchType());
        if (h.obsolete()) continue;
        obsolete = false;
        // Unknown provenance and known imports are not independent votes.
        if (!Boolean.TRUE.equals(h.imported()) &&
            DefiningOntologyMatcher.isDefining(h.sourceAcronym(), h.termIri(), prefixes)) {
          owners.add(h.sourceAcronym());
          iris.add(h.termIri());
        }
        String key = SearchIndexStore.nameKey(h.sourceAcronym(), h.termIri());
        for (var name : names.getOrDefault(key, List.of())) {
          if (!"skos:hiddenLabel".equals(name.property()) && !"prefLabel".equals(name.property())
              && query.equalsIgnoreCase(name.value())) exactAlias = true;
        }
      }
      result.add(new Group(members.get(0).termLabel(), identifier, obsolete, exactAlias,
          Math.min(owners.size(), iris.size()), members.size()));
    }
    return List.copyOf(result);
  }

  private static void write(Path output, List<?> rows) throws Exception {
    try (BufferedWriter writer = Files.newBufferedWriter(output)) {
      for (Object row : rows) {
        writer.write(JSON.writeValueAsString(row));
        writer.newLine();
      }
    }
  }

  private static final class Runs {
    private final Map<Variant, List<Comparison>> comparisons = new EnumMap<>(Variant.class);
    private final Map<Variant, List<Trace>> traces = new EnumMap<>(Variant.class);

    void add(Task task, List<Group> groups, long hits, Integer labels, boolean capped) {
      var baseline = groups.stream().map(Group::label).toList();
      for (Variant variant : Variant.values()) {
        var scores = ConceptRanker.rank(task.query(), groups, variant);
        var candidate = scores.stream().map(s -> s.group().label()).toList();
        comparisons.computeIfAbsent(variant, k -> new ArrayList<>())
            .add(new Comparison(task.id(), task.query(), baseline, candidate));
        traces.computeIfAbsent(variant, k -> new ArrayList<>())
            .add(new Trace(task.id(), task.query(), hits, labels, capped, scores));
      }
    }

    void writeTo(Path out) throws Exception {
      for (var v : Variant.values()) {
        String name = v.name().toLowerCase(Locale.ROOT);
        write(out.resolve(name + ".jsonl"), comparisons.get(v));
        write(out.resolve(name + "-trace.jsonl"), traces.get(v));
      }
    }
  }

  /** Recover only the original evidence. Never feed an earlier candidate order into a new model. */
  static List<Group> recover(Task task, Trace trace) {
    if (!task.id().equals(trace.id()) || !task.query().equals(trace.query())
        || trace.candidate().size() > DEPTH) throw new IllegalArgumentException("Wrong trace for " + task.id());
    var groups = trace.candidate().stream().sorted(Comparator.comparingInt(Score::position))
        .map(Score::group).toList();
    if (!ConceptRanker.rank(task.query(), groups, Variant.LEXICAL).equals(trace.candidate())) {
      throw new IllegalArgumentException("Cannot reproduce lexical control for " + task.id());
    }
    return groups;
  }

  // Reuse an already verified capture without accessing the service or its store.
  static void rescore(Path archive, Path corpus, Path output) throws Exception {
    Path source = archive.resolve("lexical-trace.jsonl");
    String hash = ServingContextFingerprint.sha256File(source);
    var manifest = JSON.readTree(Files.readString(archive.resolve("manifest.json")));
    var cases = tasks(corpus);
    if (!manifest.isObject() || !manifest.path("servingContext").isObject()
        || !manifest.path("allowlistSha256").isTextual() || manifest.path("depth").asInt() != DEPTH
        || cases.size() != manifest.path("cases").asInt()
        || !ServingContextFingerprint.sha256File(corpus).equals(manifest.path("corpusSha256").textValue())) {
      throw new IllegalArgumentException("Capture does not match the corpus or depth");
    }
    Runs runs = new Runs();
    try (var reader = Files.newBufferedReader(source)) {
      for (var task : cases) {
        String line = reader.readLine();
        if (line == null) throw new IllegalArgumentException("Missing case " + task.id());
        var trace = JSON.readValue(line, Trace.class);
        runs.add(task, recover(task, trace), trace.totalHits(), trace.totalLabels(), trace.capped());
      }
      if (reader.readLine() != null || !hash.equals(ServingContextFingerprint.sha256File(source))
          || !ServingContextFingerprint.sha256File(corpus).equals(manifest.path("corpusSha256").textValue())) {
        throw new IllegalArgumentException("Extra cases or changing inputs");
      }
    }
    var out = Files.createDirectory(output);
    runs.writeTo(out);
    var derived = (com.fasterxml.jackson.databind.node.ObjectNode) manifest;
    derived.remove("membersSha256");
    derived.remove("evidenceSha256"); // Rescoring labels does not copy member evidence.
    derived.put("rescoredLexicalTraceSha256", hash);
    derived.set("variants", JSON.valueToTree(Variant.values()));
    JSON.writerWithDefaultPrettyPrinter().writeValue(out.resolve("manifest.json").toFile(), derived);
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 4 && args[0].equals("--rescore")) {
      rescore(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
      return;
    }
    boolean members = args.length == 5 && args[4].equals("--members");
    boolean capture = members || args.length == 5 && args[4].equals("--evidence");
    if (!capture && args.length != 4) throw new IllegalArgumentException("STORE ALLOWLIST CORPUS NEW_OUTPUT_DIR [--evidence|--members]");
    Path store = Path.of(args[0]), scope = Path.of(args[1]), corpus = Path.of(args[2]);
    Path db = store.resolve("catalog.sqlite"), search = store.resolve("search-index.sqlite");
    String inputHash = ServingContextFingerprint.sha256File(corpus);
    String scopeHash = ServingContextFingerprint.sha256File(scope);
    var cases = tasks(corpus);
    Set<String> allowed = new TreeSet<>();
    for (String line : Files.readAllLines(scope)) if (!line.isBlank()) allowed.add(line.strip());
    if (allowed.isEmpty()) throw new IllegalArgumentException("Empty scope");
    Path out = Files.createDirectory(Path.of(args[3]));
    try (var catalog = CatalogStore.openForRead(db.toString());
         var index = SearchIndexStore.openForRead(search.toString());
         var provider = new CatalogSnapshotProvider(catalog, allowed);
         var detail = members ? Files.newBufferedWriter(out.resolve("members.jsonl")) : null;
         var evidence = capture ? new EvidenceCapture(out, index) : null) {
      var context = ServingContextFingerprint.capture(db, search, provider, index,
          GroupedSuggestionsContract.RankingConfig.defaults());
      var prefixes = catalog.loadRankingSnapshot().basePrefixes();
      var service = new VersionAwareSearchService(provider, index);
      Runs runs = new Runs();
      int done = 0;
      for (Task task : cases) {
        String q = task.query();
        var response = service.search(SearchRequest.paged(q, List.of("class"), List.of(), null, DEPTH, 0));
        var page = response.results().get("class");
        var hits = page.collection().stream().map(ClassHit.class::cast).toList();
        // The public response deliberately suppresses some matched synonyms. Read the typed names
        // of these same hits in one offline lookup to distinguish exact aliases from hidden labels.
        var names = index.namesOf(hits.stream().map(ClassHit::termIri).toList());
        var groups = groups(q, hits, prefixes, names);
        if (detail != null) {
          var versions = new TreeMap<String, String>();
          for (var source : response.sources()) {
            if (source.version() != null) versions.put(source.sourceAcronym(), source.version().id());
          }
          var rows = new LinkedHashMap<String, List<SourceRow>>();
          for (var hit : hits) {
            var member = new SourceRow(hit.sourceAcronym(), hit.termIri(), versions.get(hit.sourceAcronym()),
                hit.matchType(), hit.obsolete(), Boolean.TRUE.equals(hit.imported()));
            rows.computeIfAbsent(GroupedSuggestionsContract.labelKey(hit.termLabel()), k -> new ArrayList<>()).add(member);
          }
          detail.write(JSON.writeValueAsString(new SourceGroups(task.id(), task.query(), List.copyOf(rows.values()))));
          detail.newLine();
        }
        if (evidence != null) evidence.capture(task, hits, prefixes);
        runs.add(task, groups, page.totalCount(), page.distinctLabelCount(),
            page.countCapped() || Boolean.TRUE.equals(page.distinctLabelCountCapped()));
        if (++done % 25 == 0) System.err.println("Replayed " + done + " / " + cases.size());
      }
      if (!ServingContextFingerprint.isFastCheckValid(context, db, search)
          || !ServingContextFingerprint.areSnapshotsUnchanged(context.allSnapshots())
          || !inputHash.equals(ServingContextFingerprint.sha256File(corpus))
          || !scopeHash.equals(ServingContextFingerprint.sha256File(scope))) {
        throw new IllegalStateException("Inputs changed during replay");
      }
      runs.writeTo(out);
      Map<String, Object> manifest = new TreeMap<>(Map.of("servingContext", context.servingContext(), "depth", DEPTH, "cases", cases.size(),
              "corpusSha256", inputHash, "allowlistSha256", scopeHash, "variants", Variant.values()));
      if (detail != null) {
        detail.flush();
        manifest.put("membersSha256", ServingContextFingerprint.sha256File(out.resolve("members.jsonl")));
      }
      if (evidence != null) manifest.put("evidenceSha256", evidence.finish(out));
      JSON.writerWithDefaultPrettyPrinter().writeValue(out.resolve("manifest.json").toFile(), manifest);
    }
  }
}
