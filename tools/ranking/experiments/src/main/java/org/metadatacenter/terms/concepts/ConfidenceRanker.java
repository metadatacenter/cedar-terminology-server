package org.metadatacenter.terms.concepts;

import org.metadatacenter.terms.concepts.PreferenceRanker.Candidate;
import org.metadatacenter.terms.concepts.PreferenceRanker.Decision;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.IntStream;

/**
 * Deterministic, bounded confidence-based within-label source ranker.
 *
 * <p>Arbitrates between historical family evidence ({@link PreferenceRanker#rank} with
 * {@code minSupport=1, maxRows=5}), template sibling source votes, and current server relevance
 * scores. Preserves strong sibling-only evidence within the first five contiguous active defining
 * rows, applies weaker trust to {@code mapping}/{@code synonym} history channels, abstains on weak
 * or conflicting evidence, and enforces all structural safety guardrails. JDK 17 stdlib only.
 */
public final class ConfidenceRanker {

  public static final String CONFIDENCE_HIGH = "HIGH";
  public static final String CONFIDENCE_MEDIUM = "MEDIUM";
  public static final String CONFIDENCE_LOW = "LOW";
  public static final String CONFIDENCE_NONE = "NONE";

  private static final int MAX_PREFIX = 5;
  // Exact binary dyadic relative-gap thresholds: 1/8, 1/2, 3/4.
  private static final double SMALL_GAP = 0.125;
  private static final double LARGE_GAP = 0.5;
  private static final double EXTREME_GAP = 0.75;

  public record Result(List<Integer> order, String reason, String confidence) {
    public Result {
      order = List.copyOf(Objects.requireNonNull(order, "order"));
      reason = Objects.requireNonNull(reason, "reason");
      confidence = Objects.requireNonNull(confidence, "confidence");
    }
  }

  private enum Strength {
    NONE(CONFIDENCE_NONE),
    LOW(CONFIDENCE_LOW),
    MEDIUM(CONFIDENCE_MEDIUM),
    HIGH(CONFIDENCE_HIGH);

    final String label;

    Strength(String label) {
      this.label = label;
    }

    Strength stepDown() {
      return switch (this) {
        case HIGH -> MEDIUM;
        case MEDIUM -> LOW;
        case LOW, NONE -> LOW;
      };
    }
  }

  private enum ChannelTrust {
    DIRECT,
    WEAK,
    NONE
  }

  private enum SignalStatus {
    LEADER,
    ABSENT,
    TIED,
    OUTSIDE_PREFIX,
    BEYOND_MAX_ROWS,
    DILUTED
  }

  private enum ServerGap {
    NONE,
    SMALL,
    MODERATE,
    LARGE,
    EXTREME
  }

  private record Signal(
      SignalStatus status,
      String sourceKey,
      Strength strength,
      boolean soloCapable,
      boolean trusted) {

    static Signal inactive(SignalStatus status) {
      return new Signal(status, "", Strength.NONE, false, false);
    }

    boolean hasLeader() {
      return status == SignalStatus.LEADER;
    }
  }

  private ConfidenceRanker() {}

  /**
   * Ranks candidate rows within a single label group by combining historical family evidence,
   * sibling field source votes, and current server relevance scores.
   *
   * @param rows candidate rows in original server order (must be non-null with non-null elements)
   * @param history decision from {@code PreferenceRanker.rank(..., 1, 5)}, or {@code null} if absent
   * @param channel history lookup channel: {@code exact}, {@code iri}, {@code mapping},
   *     {@code synonym}, or {@code none} (null/blank/unknown treated as {@code none})
   * @param siblingVotes sibling source names repeated once per distinct sibling field, or {@code null}/empty
   * @param relevance nonnegative finite server scores aligned to {@code rows}, higher is better;
   *     empty, {@code null}, or containing nonfinite/negative/null entries falls back to original position
   * @return immutable {@link Result} with 0-based permutation, reason code, and ordinal confidence
   */
  public static Result rank(
      List<Candidate> rows,
      Decision history,
      String channel,
      List<String> siblingVotes,
      List<Double> relevance) {
    Objects.requireNonNull(rows, "rows");
    for (Candidate c : rows) {
      Objects.requireNonNull(c, "candidate");
    }
    if (relevance != null && !relevance.isEmpty() && relevance.size() != rows.size()) {
      throw new IllegalArgumentException("relevance size must be 0 or match rows size");
    }

    List<Integer> base = IntStream.range(0, rows.size()).boxed().toList();
    if (rows.isEmpty()) {
      return new Result(base, "empty", CONFIDENCE_NONE);
    }

    // Group-level safety abstentions (identifier, missing release, mixed match).
    for (Candidate c : rows) {
      if (c.identifier() || (c.match() != null && "identifier".equalsIgnoreCase(c.match().trim()))) {
        return new Result(base, "identifier", CONFIDENCE_NONE);
      }
    }
    String commonMatch = null;
    for (Candidate c : rows) {
      if (c.version() == null || c.version().isBlank()) {
        return new Result(base, "missing-release", CONFIDENCE_NONE);
      }
      if (c.match() == null || c.match().isBlank()) {
        return new Result(base, "mixed-match", CONFIDENCE_NONE);
      }
      String m = c.match().trim();
      if (commonMatch == null) {
        commonMatch = m;
      } else if (!commonMatch.equals(m)) {
        return new Result(base, "mixed-match", CONFIDENCE_NONE);
      }
    }

    // Contiguous active defining prefix starting at index 0 (never cross unknown/imported/obsolete).
    int prefixLen = 0;
    while (prefixLen < rows.size()) {
      Candidate c = rows.get(prefixLen);
      if (c.obsolete()
          || !c.defining()
          || c.identifier()
          || c.source() == null
          || c.source().isBlank()
          || c.iri() == null
          || c.iri().isBlank()) {
        break;
      }
      prefixLen++;
    }
    if (prefixLen == 0) {
      return new Result(base, "outside-prefix", CONFIDENCE_NONE);
    }

    int window = Math.min(prefixLen, MAX_PREFIX);
    Map<String, Integer> firstRowInPrefix = new LinkedHashMap<>();
    Map<String, Integer> firstRowInWindow = new LinkedHashMap<>();
    for (int i = 0; i < prefixLen; i++) {
      String srcKey = normalizeSource(rows.get(i).source());
      firstRowInPrefix.putIfAbsent(srcKey, i);
      if (i < window) {
        firstRowInWindow.putIfAbsent(srcKey, i);
      }
    }

    double[] scores = extractValidScores(relevance, rows.size());
    Signal hist = extractHistory(history, channel, firstRowInPrefix, firstRowInWindow);
    Signal sib = extractSiblings(siblingVotes, rows, prefixLen, window);

    if (!hist.hasLeader() && !sib.hasLeader()) {
      return noLeaderResult(base, hist, sib);
    }

    if (hist.hasLeader() && sib.hasLeader()) {
      if (!hist.sourceKey().equals(sib.sourceKey())) {
        return new Result(base, "conflict", CONFIDENCE_NONE);
      }
      return arbitrateAgreed(base, firstRowInWindow.get(hist.sourceKey()), hist, sib, scores);
    }

    if (hist.hasLeader()) {
      return arbitrateSolo(
          base, firstRowInWindow.get(hist.sourceKey()), hist, "promoted-history", scores);
    }
    return arbitrateSolo(
        base, firstRowInWindow.get(sib.sourceKey()), sib, "promoted-sibling", scores);
  }

  private static Result noLeaderResult(List<Integer> base, Signal hist, Signal sib) {
    if (hist.status() == SignalStatus.OUTSIDE_PREFIX || sib.status() == SignalStatus.OUTSIDE_PREFIX) {
      return new Result(base, "outside-prefix", CONFIDENCE_NONE);
    }
    if (hist.status() == SignalStatus.BEYOND_MAX_ROWS || sib.status() == SignalStatus.BEYOND_MAX_ROWS) {
      return new Result(base, "beyond-max-rows", CONFIDENCE_NONE);
    }
    if (hist.status() == SignalStatus.TIED && sib.status() == SignalStatus.TIED) {
      return new Result(base, "tie", CONFIDENCE_NONE);
    }
    if (hist.status() == SignalStatus.TIED) {
      return new Result(base, "history-tie", CONFIDENCE_NONE);
    }
    if (sib.status() == SignalStatus.TIED) {
      return new Result(base, "sibling-tie", CONFIDENCE_NONE);
    }
    if (sib.status() == SignalStatus.DILUTED) {
      return new Result(base, "weak-evidence", CONFIDENCE_LOW);
    }
    return new Result(base, "no-evidence", CONFIDENCE_NONE);
  }

  private static Result arbitrateAgreed(
      List<Integer> base, int pick, Signal hist, Signal sib, double[] scores) {
    boolean bothStrong =
        hist.strength().ordinal() >= Strength.MEDIUM.ordinal()
            && sib.strength().ordinal() >= Strength.MEDIUM.ordinal();
    boolean eitherStrong =
        hist.strength().ordinal() >= Strength.MEDIUM.ordinal()
            || sib.strength().ordinal() >= Strength.MEDIUM.ordinal();

    Strength combined;
    if (hist.strength() == Strength.HIGH
        || sib.strength() == Strength.HIGH
        || (bothStrong && hist.trusted())
        || (hist.strength() == Strength.MEDIUM && hist.trusted())
        || (sib.strength() == Strength.MEDIUM && hist.trusted())) {
      combined = Strength.HIGH;
    } else {
      combined = Strength.MEDIUM;
    }

    if (pick == 0) {
      return new Result(base, "already-first", combined.label);
    }

    ServerGap gap = computeGap(scores, pick);
    boolean hasScores = scores != null;

    if (gap == ServerGap.EXTREME) {
      return new Result(base, "server-gap", CONFIDENCE_LOW);
    }
    if (gap == ServerGap.LARGE) {
      if (bothStrong && hist.trusted()) {
        return new Result(promoteRow(base, pick), "promoted-agreed", CONFIDENCE_MEDIUM);
      }
      return new Result(base, "server-gap", CONFIDENCE_LOW);
    }
    if (gap == ServerGap.MODERATE) {
      if (!eitherStrong && (hasScores || !hist.trusted())) {
        return new Result(base, "server-gap", CONFIDENCE_LOW);
      }
      Strength out = hasScores ? combined.stepDown() : combined;
      return new Result(promoteRow(base, pick), "promoted-agreed", out.label);
    }
    return new Result(promoteRow(base, pick), "promoted-agreed", combined.label);
  }

  private static Result arbitrateSolo(
      List<Integer> base, int pick, Signal sig, String promotedReason, double[] scores) {
    if (pick == 0) {
      return new Result(base, "already-first", sig.strength().label);
    }
    if (!sig.soloCapable()) {
      return new Result(base, "weak-evidence", CONFIDENCE_LOW);
    }

    ServerGap gap = computeGap(scores, pick);
    boolean hasScores = scores != null;

    if (gap == ServerGap.LARGE || gap == ServerGap.EXTREME) {
      return new Result(base, "server-gap", CONFIDENCE_LOW);
    }

    // Weak-trust channels (mapping/synonym) and focused single-sibling signals only break small/no gaps.
    if (!sig.trusted() || sig.strength() == Strength.LOW) {
      if (gap == ServerGap.NONE || gap == ServerGap.SMALL) {
        return new Result(promoteRow(base, pick), promotedReason, sig.strength().label);
      }
      return new Result(base, "server-gap", CONFIDENCE_LOW);
    }

    if (gap == ServerGap.MODERATE) {
      Strength out = hasScores ? sig.strength().stepDown() : sig.strength();
      return new Result(promoteRow(base, pick), promotedReason, out.label);
    }
    return new Result(promoteRow(base, pick), promotedReason, sig.strength().label);
  }

  private static Signal extractHistory(
      Decision history,
      String channel,
      Map<String, Integer> firstRowInPrefix,
      Map<String, Integer> firstRowInWindow) {
    ChannelTrust trust = parseChannel(channel);
    if (history == null || trust == ChannelTrust.NONE) {
      return Signal.inactive(SignalStatus.ABSENT);
    }

    String reason = history.reason() == null ? "" : history.reason().trim();
    switch (reason) {
      case "tie" -> {
        return Signal.inactive(SignalStatus.TIED);
      }
      case "outside-prefix" -> {
        return Signal.inactive(SignalStatus.OUTSIDE_PREFIX);
      }
      case "beyond-max-rows" -> {
        return Signal.inactive(SignalStatus.BEYOND_MAX_ROWS);
      }
      case "promoted", "already-first", "below-support" -> {
        // Proceed to verify winner and counts below.
      }
      default -> {
        return Signal.inactive(SignalStatus.ABSENT);
      }
    }

    int supporters = history.supporters();
    int families = history.families();
    String winner = history.winner();
    if (supporters < 1 || families < supporters || winner == null || winner.isBlank()) {
      return Signal.inactive(SignalStatus.ABSENT);
    }

    String winnerKey = normalizeSource(winner);
    if (!firstRowInWindow.containsKey(winnerKey)) {
      return firstRowInPrefix.containsKey(winnerKey)
          ? Signal.inactive(SignalStatus.BEYOND_MAX_ROWS)
          : Signal.inactive(SignalStatus.OUTSIDE_PREFIX);
    }

    boolean strictMajority = (2L * supporters) > families;
    if (trust == ChannelTrust.DIRECT) {
      if (supporters >= 3 && strictMajority) {
        return new Signal(SignalStatus.LEADER, winnerKey, Strength.HIGH, true, true);
      }
      if (supporters == 2 && strictMajority) {
        return new Signal(SignalStatus.LEADER, winnerKey, Strength.MEDIUM, true, true);
      }
      return new Signal(SignalStatus.LEADER, winnerKey, Strength.LOW, false, true);
    }

    // Weaker trust for mapping/synonym channels.
    if (supporters >= 3 && strictMajority) {
      return new Signal(SignalStatus.LEADER, winnerKey, Strength.MEDIUM, true, false);
    }
    return new Signal(SignalStatus.LEADER, winnerKey, Strength.LOW, false, false);
  }

  private static Signal extractSiblings(
      List<String> siblingVotes, List<Candidate> rows, int prefixLen, int window) {
    if (siblingVotes == null || siblingVotes.isEmpty()) {
      return Signal.inactive(SignalStatus.ABSENT);
    }

    Map<String, Integer> counts = new HashMap<>();
    int totalVotes = 0;
    for (String vote : siblingVotes) {
      if (vote == null || vote.isBlank()) {
        continue;
      }
      counts.merge(normalizeSource(vote), 1, Integer::sum);
      totalVotes++;
    }
    if (totalVotes == 0) {
      return Signal.inactive(SignalStatus.ABSENT);
    }

    int bestVotes = 0;
    int runnerUpVotes = 0;
    int eligibleTotal = 0;
    int leaderIndex = -1;
    String leaderKey = null;
    boolean tied = false;

    Map<String, Integer> seen = new HashMap<>();
    for (int i = 0; i < prefixLen; i++) {
      String srcKey = normalizeSource(rows.get(i).source());
      if (seen.putIfAbsent(srcKey, i) != null) {
        continue;
      }
      int v = counts.getOrDefault(srcKey, 0);
      eligibleTotal += v;
      if (v > bestVotes) {
        runnerUpVotes = bestVotes;
        bestVotes = v;
        leaderKey = srcKey;
        leaderIndex = i;
        tied = false;
      } else if (v == bestVotes && v > 0) {
        runnerUpVotes = bestVotes;
        tied = true;
      } else if (v > runnerUpVotes) {
        runnerUpVotes = v;
      }
    }

    if (bestVotes == 0) {
      for (int i = prefixLen; i < rows.size(); i++) {
        String src = rows.get(i).source();
        if (src != null && !src.isBlank() && counts.getOrDefault(normalizeSource(src), 0) > 0) {
          return Signal.inactive(SignalStatus.OUTSIDE_PREFIX);
        }
      }
      return Signal.inactive(SignalStatus.ABSENT);
    }
    if (tied) {
      return Signal.inactive(SignalStatus.TIED);
    }
    if (leaderIndex >= window) {
      return Signal.inactive(SignalStatus.BEYOND_MAX_ROWS);
    }

    // FOCUSED_NEAR floor: 1 vote is eligible only in a small (<= 2) sibling neighborhood.
    int minVotes = totalVotes <= 2 ? 1 : 2;
    if (bestVotes < minVotes) {
      return Signal.inactive(SignalStatus.DILUTED);
    }

    boolean strictInGroup = (2L * bestVotes) > eligibleTotal;
    boolean decisive = runnerUpVotes == 0 || bestVotes >= (2L * runnerUpVotes);

    if (bestVotes >= 3 && strictInGroup && decisive) {
      return new Signal(SignalStatus.LEADER, leaderKey, Strength.HIGH, true, true);
    }
    if (bestVotes >= 2 && strictInGroup && decisive) {
      return new Signal(SignalStatus.LEADER, leaderKey, Strength.MEDIUM, true, true);
    }
    if (bestVotes == 1 && totalVotes <= 2) {
      return new Signal(SignalStatus.LEADER, leaderKey, Strength.LOW, true, true);
    }
    // Contested multi-vote split (e.g. 3 vs 2): insufficient alone, may corroborate history.
    return new Signal(SignalStatus.LEADER, leaderKey, Strength.LOW, false, true);
  }

  private static double[] extractValidScores(List<Double> relevance, int expectedSize) {
    if (relevance == null || relevance.isEmpty()) {
      return null;
    }
    double[] scores = new double[expectedSize];
    for (int i = 0; i < expectedSize; i++) {
      Double d = relevance.get(i);
      if (d == null || !Double.isFinite(d) || d < 0.0) {
        return null;
      }
      scores[i] = d == 0.0 ? 0.0 : d;
    }
    return scores;
  }

  private static ServerGap computeGap(double[] scores, int pick) {
    if (pick == 0) {
      return ServerGap.NONE;
    }
    if (scores == null) {
      // Missing/invalid relevance falls back to original position within the 5-row prefix.
      return pick == 1 ? ServerGap.SMALL : ServerGap.MODERATE;
    }
    double s0 = scores[0];
    double sp = scores[pick];
    if (sp >= s0) {
      return ServerGap.NONE;
    }
    double gap = (s0 - sp) / s0;
    if (gap <= SMALL_GAP) {
      return ServerGap.SMALL;
    }
    if (gap < LARGE_GAP) {
      return ServerGap.MODERATE;
    }
    if (gap < EXTREME_GAP) {
      return ServerGap.LARGE;
    }
    return ServerGap.EXTREME;
  }

  private static List<Integer> promoteRow(List<Integer> base, int pick) {
    List<Integer> moved = new ArrayList<>(base.size());
    moved.add(pick);
    for (int i = 0; i < base.size(); i++) {
      if (i != pick) {
        moved.add(i);
      }
    }
    return List.copyOf(moved);
  }

  private static ChannelTrust parseChannel(String channel) {
    if (channel == null || channel.isBlank()) {
      return ChannelTrust.NONE;
    }
    return switch (channel.trim().toLowerCase(Locale.ROOT)) {
      case "exact", "iri" -> ChannelTrust.DIRECT;
      case "mapping", "synonym" -> ChannelTrust.WEAK;
      default -> ChannelTrust.NONE;
    };
  }

  private static String normalizeSource(String source) {
    return source.trim().toUpperCase(Locale.ROOT);
  }
}
