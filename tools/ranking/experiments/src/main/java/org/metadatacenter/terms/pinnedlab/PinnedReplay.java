package org.metadatacenter.terms.pinnedlab;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.metadatacenter.terms.store.SnapshotLabelIndex;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.StoreOracleBridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

/** A paired offline trial against the current server's verified trigram index on identical snapshot bytes. */
public final class PinnedReplay {
  private PinnedReplay() {}

  private record Trial(String query, int classes, int branches) {}
  private record Sample(Trial trial, String plan, int classCount, int branchCount,
                        double baselineMedianMs, double candidateMedianMs) {}

  public static void main(String[] args) throws Exception {
    if (args.length < 5 || args.length > 6) {
      throw new IllegalArgumentException("SNAPSHOT NEW_DIRECTORY AUTHORITY ACRONYM VERSION [REPEATS]");
    }
    var source = Path.of(args[0]).toRealPath();
    int repeats = args.length == 6 ? Integer.parseInt(args[5]) : 5;
    if (repeats < 1 || repeats > 50) throw new IllegalArgumentException("Use 1 to 50 repetitions");
    var identity = new AuxIdentity(args[2], args[3], args[4], StrategyKind.HYBRID_TIERED,
        AuxIdentity.CURRENT_SCHEMA_VERSION);
    if (!Files.isRegularFile(source) || Files.exists(Path.of(source + "-wal"))
        || Files.exists(Path.of(source + "-journal"))) {
      throw new IOException("An immutable standalone snapshot is required");
    }
    Path dir = Files.createDirectory(Path.of(args[1]).toAbsolutePath());
    String before = PinnedAuxIndex.sha256File(source);
    Path copy = Files.copy(source, dir.resolve("input.sqlite"));
    if (!before.equals(PinnedAuxIndex.sha256File(copy))) throw new IOException("Snapshot changed while copying");
    // Both contenders must have their normal index enabled. Do not attribute the benefit
    // of basic trigram lookup or a preferred-only profile to the short-query experiment.
    long start = System.nanoTime();
    Path companion = SnapshotLabelIndex.build(copy);
    long baselineBuildMs = (System.nanoTime() - start) / 1_000_000;
    var build = PinnedAuxIndex.build(copy, dir.resolve("candidate"), identity, AuxBuildConfig.DEFAULT);
    var report = new TreeMap<String, Object>();
    report.put("identity", identity);
    report.put("snapshotSha256", before);
    report.put("snapshotBytes", Files.size(copy));
    report.put("concepts", build.manifest().conceptCount());
    report.put("labels", build.manifest().labelCount());
    report.put("baselineIndexBytes", Files.size(companion));
    report.put("baselineBuildMs", baselineBuildMs);
    report.put("candidateIndexBytes", build.auxBytes());
    report.put("candidateBuildMs", build.buildTimeMs());
    report.put("repeats", repeats);
    List<Sample> samples = new ArrayList<>();
    try (var oracle = SnapshotStore.openForRead(copy.toString());
         var candidate = AcceleratedSnapshotReader.open(copy, dir.resolve("candidate"), identity,
             AuxBuildConfig.DEFAULT, false)) {
      if (!StoreOracleBridge.hasLabelIndex(oracle) || !candidate.awaitVerification()) {
        throw new IllegalStateException("Both index files must pass verification");
      }
      List<Trial> trials = new ArrayList<>();
      for (String q : List.of("a", "e", "q", "z", "in", "ce", "qx", "zz", "cd-4", "a b", "the", "Ω", "cell")) {
        trials.add(new Trial(q, 1000, 1001));
      }
      trials.add(new Trial("a", 25, 0));
      trials.add(new Trial("ce", 25, 0));
      // Empty text has browse semantics that differ across snapshot vintages.
      var concepts = oracle.searchByLabel("a", false, 25);
      if (!concepts.isEmpty()) trials.add(new Trial(concepts.get(0).iri(), 1000, 1001));
      for (var trial : trials) samples.add(measure(oracle, candidate, trial, repeats));
    }
    if (!before.equals(PinnedAuxIndex.sha256File(source)) || !before.equals(PinnedAuxIndex.sha256File(copy))) {
      throw new IOException("Snapshot changed during pilot");
    }
    report.put("snapshotUnmutated", true);
    report.put("exactParityPassed", true);
    report.put("samples", samples);
    Path out = dir.resolve("readonly-pilot-results.json");
    new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(out.toFile(), report);
    System.out.println("Verified " + samples.size() + " ordered comparisons. Report " + out);
  }

  private static Sample measure(SnapshotStore oracle, AcceleratedSnapshotReader candidate,
                                Trial trial, int repeats) throws Exception {
    String q = trial.query();
    var expected = baseline(oracle, trial);
    var check = candidate.searchWithTrace(null, q, false, trial.classes(), trial.branches(), 0, false);
    equal(expected, check.matches(), q);
    if (!check.trace().auxVerified()) throw new IllegalStateException("Unverified auxiliary index");
    long[] reference = new long[repeats], accelerated = new long[repeats];
    for (int i = 0; i < repeats; i++) {
      for (int pass = 0; pass < 2; pass++) {
        boolean first = (pass + i) % 2 == 0;
        long start = System.nanoTime();
        var answer = first ? baseline(oracle, trial)
            : candidate.searchWithTrace(null, q, false, trial.classes(), trial.branches(), 0, false).matches();
        (first ? reference : accelerated)[i] = System.nanoTime() - start;
        equal(expected, answer, q);
      }
    }
    return new Sample(trial, check.trace().planPath(), expected.classes().size(), expected.branches().size(),
        median(reference), median(accelerated));
  }

  private static SnapshotStore.LabelMatches baseline(SnapshotStore store, Trial t) throws Exception {
    return t.branches() == 0
        ? new SnapshotStore.LabelMatches(store.searchByLabel(t.query(), false, t.classes()), List.of())
        : store.searchClassAndBranchLabels(t.query(), t.classes(), t.branches());
  }

  private static void equal(SnapshotStore.LabelMatches expected, SnapshotStore.LabelMatches actual, String query) {
    if (!expected.equals(actual)) throw new IllegalStateException("Ordered result mismatch on " + query);
  }

  private static double median(long[] times) {
    Arrays.sort(times);
    return (times[times.length / 2] + times[(times.length - 1) / 2]) / 2e6;
  }
}
