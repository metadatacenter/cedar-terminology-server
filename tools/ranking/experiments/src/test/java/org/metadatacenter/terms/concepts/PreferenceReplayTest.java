package org.metadatacenter.terms.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.concepts.PreferenceRanker.Candidate;
import org.metadatacenter.terms.concepts.PreferenceRanker.Observation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PreferenceReplayTest {
  @Test void blindedReplayAndInputIntegrity(@TempDir Path dir) throws Exception {
    var json = new ObjectMapper();
    var training = dir.resolve("training.jsonl");
    var groups = dir.resolve("groups.jsonl");
    var output = dir.resolve("results");
    json.writeValue(training.toFile(), new Observation("family", "cell", "B", "b", ""));
    var rows = List.of(new Candidate("A", "a", "v", true, false, false, "label"),
        new Candidate("B", "b", "v", true, false, false, "label"));
    json.writeValue(groups.toFile(), new PreferenceReplay.Group("q", "cell", rows, List.of(List.of("A"))));
    json.writeValue(dir.resolve("manifest.json").toFile(), Map.of("training", ContextReplay.digest(training),
        "groups", ContextReplay.digest(groups)));
    // No judgments exist at prediction time.
    PreferenceReplay.replay(dir, output);
    var result = json.readValue(output.resolve("results.jsonl").toFile(), PreferenceReplay.Result.class);
    assertEquals(List.of(1, 0), result.single().order());
    assertEquals(List.of(0, 1), result.confirmed().order());
    assertEquals(List.of(List.of(0, 1)), result.siblings());
    assertEquals(List.of(result.single().order()), result.combined());
    Files.writeString(training, "");
    assertThrows(IOException.class, () -> PreferenceReplay.replay(dir, dir.resolve("wrong")));
  }
}
