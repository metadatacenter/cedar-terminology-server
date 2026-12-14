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

  public static void main(String[] args) throws Exception {
    if (args.length != 4) throw new IllegalArgumentException("STORE ALLOWLIST CORPUS NEW_OUTPUT_DIR");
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
         var provider = new CatalogSnapshotProvider(catalog, allowed)) {
      var context = ServingContextFingerprint.capture(db, search, provider, index,
          GroupedSuggestionsContract.RankingConfig.defaults());
      var prefixes = catalog.loadRankingSnapshot().basePrefixes();
      var service = new VersionAwareSearchService(provider, index);
      Map<Variant, List<Comparison>> runs = new EnumMap<>(Variant.class);
      Map<Variant, List<Trace>> traces = new EnumMap<>(Variant.class);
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
        var baseline = groups.stream().map(Group::label).toList();
        for (Variant variant : Variant.values()) {
          var scores = ConceptRanker.rank(q, groups, variant);
          var candidate = scores.stream().map(s -> s.group().label()).toList();
          runs.computeIfAbsent(variant, k -> new ArrayList<>())
              .add(new Comparison(task.id(), q, baseline, candidate));
          traces.computeIfAbsent(variant, k -> new ArrayList<>())
              .add(new Trace(task.id(), q, page.totalCount(), page.distinctLabelCount(),
                  page.countCapped() || Boolean.TRUE.equals(page.distinctLabelCountCapped()), scores));
        }
        if (++done % 25 == 0) System.err.println("Replayed " + done + " / " + cases.size());
      }
      if (!ServingContextFingerprint.isFastCheckValid(context, db, search)
          || !ServingContextFingerprint.areSnapshotsUnchanged(context.allSnapshots())
          || !inputHash.equals(ServingContextFingerprint.sha256File(corpus))
          || !scopeHash.equals(ServingContextFingerprint.sha256File(scope))) {
        throw new IllegalStateException("Inputs changed during replay");
      }
      for (var v : Variant.values()) {
        String name = v.name().toLowerCase(Locale.ROOT);
        write(out.resolve(name + ".jsonl"), runs.get(v));
        write(out.resolve(name + "-trace.jsonl"), traces.get(v));
      }
      JSON.writerWithDefaultPrettyPrinter().writeValue(out.resolve("manifest.json").toFile(),
          Map.of("servingContext", context.servingContext(), "depth", DEPTH, "cases", cases.size(),
              "corpusSha256", inputHash, "allowlistSha256", scopeHash, "variants", Variant.values()));
    }
  }
}
