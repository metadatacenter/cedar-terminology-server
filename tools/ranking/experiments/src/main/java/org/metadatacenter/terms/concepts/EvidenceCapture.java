package org.metadatacenter.terms.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract;
import org.metadatacenter.terms.search.SearchResponse.ClassHit;
import org.metadatacenter.terms.store.DefiningOntologyMatcher;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedTerm;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;

/** Private offline evidence for the exact members returned by search, keyed by baseline position. */
final class EvidenceCapture implements AutoCloseable {
  static final String FILE = "evidence.jsonl";
  record Member(String source, String iri, boolean defining, List<String> ancestors,
                List<String> ancestorLabels, String definition) {}
  record Row(String id, String query, Map<Integer, List<Member>> evidence) {}

  private final BufferedWriter out;
  private final ObjectMapper json = new ObjectMapper();
  private final SearchIndexStore index;

  EvidenceCapture(Path directory, SearchIndexStore index) throws IOException {
    out = Files.newBufferedWriter(directory.resolve(FILE));
    this.index = index;
  }

  static Member member(ClassHit h, boolean defining, List<IndexedTerm> rootFirst) {
    List<String> iris = new ArrayList<>(), labels = new ArrayList<>();
    // The index records one display parent, not all ontology relations.
    for (int i = rootFirst.size() - 1; i >= 0 && iris.size() < 3; i--) {
      var term = rootFirst.get(i);
      if (term.obsolete() || !term.acronym().equals(h.sourceAcronym()) ||
          term.iri().equals(h.termIri()) || iris.contains(term.iri())) break;
      iris.add(term.iri());
      labels.add(Objects.toString(term.prefLabel(), ""));
    }
    return new Member(h.sourceAcronym(), h.termIri(), defining, iris, labels,
        Objects.toString(h.definition(), ""));
  }

  void capture(ConceptReplay.Task task, List<ClassHit> hits, Map<String, Set<String>> prefixes)
      throws IOException, SQLException {
    Map<String, Integer> positions = new LinkedHashMap<>();
    Map<Integer, List<Member>> evidence = new TreeMap<>();
    for (var h : hits) {
      int position = positions.computeIfAbsent(GroupedSuggestionsContract.labelKey(h.termLabel()),
          k -> positions.size() + 1);
      if (h.obsolete()) continue;
      boolean owner = !Boolean.TRUE.equals(h.imported()) &&
          DefiningOntologyMatcher.isDefining(h.sourceAcronym(), h.termIri(), prefixes);
      var parents = index.ancestors(h.sourceAcronym(), h.termIri(), 3);
      evidence.computeIfAbsent(position, k -> new ArrayList<>()).add(member(h, owner, parents));
    }
    out.write(json.writeValueAsString(new Row(task.id(), task.query(), evidence)));
    out.newLine();
  }

  String finish(Path directory) throws Exception {
    out.flush();
    return org.metadatacenter.terms.completion.ServingContextFingerprint.sha256File(directory.resolve(FILE));
  }

  @Override public void close() throws IOException { out.close(); }
}
