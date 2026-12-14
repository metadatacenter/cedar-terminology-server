package org.metadatacenter.terms.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.concepts.ConfidenceReplay.Signal;
import org.metadatacenter.terms.concepts.ConfidenceReplay.Signals;
import org.metadatacenter.terms.concepts.PreferenceRanker.Candidate;
import org.metadatacenter.terms.concepts.PreferenceRanker.Observation;
import org.metadatacenter.terms.concepts.PreferenceReplay.Group;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.terms.concepts.ContextReplay.digest;

class ConfidenceReplayTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<Candidate> ROWS = List.of(
      new Candidate("A", "a", "1", true, false, false, "label"),
      new Candidate("B", "b", "1", true, false, false, "label"));
  private static final Signal ACTIVE = new Signal(.9, false, List.of(), List.of());
  private static final Signal RETIRED = new Signal(.9, true, List.of(), List.of());
  private static final List<Observation> HISTORY = List.of(
      new Observation("1", "before", "B", "b", ""), new Observation("2", "before", "B", "b", ""));

  @Test void protectsRetiredRowsAndRejectsWrongEvidence() {
    var g = new Group("q", "after", ROWS, List.of(List.of("B", "B")));
    var model = ConceptPreferenceIndex.fit(HISTORY);
    var exact = PreferenceRanker.fit(HISTORY);
    for (var values : List.of(List.of(RETIRED, ACTIVE), List.of(ACTIVE, RETIRED))) {
      var r = ConfidenceReplay.predict(g, new Signals("q", values), model, exact);
      assertEquals(List.of(0, 1), r.profiles().get(0).full().order());
      assertEquals(List.of(0, 1), r.rich().decision().order());
    }
    assertThrows(IllegalArgumentException.class, () ->
        ConfidenceReplay.predict(g, new Signals("wrong", List.of(ACTIVE, ACTIVE)), model, exact));
    assertThrows(IllegalArgumentException.class, () ->
        ConfidenceReplay.predict(g, new Signals("q", List.of(ACTIVE)), model, exact));
  }

  @Test void unprofiledReplayNeverNeedsTargetsAndBindsInputs(@TempDir Path root) throws Exception {
    var plan = Files.createDirectory(root.resolve("plan"));
    var signals = Files.createDirectory(root.resolve("signals"));
    var output = root.resolve("output");
    var training = plan.resolve("training.jsonl");
    Files.writeString(training, JSON.writeValueAsString(HISTORY.get(0)) + "\n" + JSON.writeValueAsString(HISTORY.get(1)));
    var groups = plan.resolve("groups.jsonl");
    JSON.writeValue(groups.toFile(), new Group("q", "after", ROWS, List.of()));
    var manifest = plan.resolve("manifest.json");
    JSON.writeValue(manifest.toFile(), Map.of("groups", digest(groups), "training", digest(training)));
    var facts = signals.resolve("signals.jsonl");
    JSON.writeValue(facts.toFile(), new Signals("q", List.of(ACTIVE, ACTIVE)));
    JSON.writeValue(signals.resolve("manifest.json").toFile(), Map.of("plan", digest(manifest), "signals", digest(facts)));
    ConfidenceReplay.replay(plan, signals, output);
    var result = JSON.readValue(output.resolve("results.jsonl").toFile(), ConfidenceReplay.Result.class);
    assertEquals("iri", result.rich().channel());
    assertEquals(1, result.profiles().size());
    assertEquals(List.of(1, 0), result.profiles().get(0).full().order());
    assertEquals(List.of(0, 1), result.profiles().get(0).plain().order());
    Files.writeString(facts, "");
    assertThrows(IOException.class, () -> ConfidenceReplay.replay(plan, signals, root.resolve("wrong")));
  }
}
