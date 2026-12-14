package org.metadatacenter.terms.concepts;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Frozen historical concept-to-ontology preference ranker for within-label ontology ordering.
 *
 * Fits an immutable table of historical observations per canonical label and ranks active
 * defining candidate rows using exact rational family voting (one vote per distinct family split
 * equally across its distinct eligible sources). Strictly enforces identifier, release, match-type,
 * defining-prefix, and max-row guardrails. JDK 17 stdlib only.
 */
public final class PreferenceRanker {

  public record Observation(String family, String label, String source, String iri, String version) {}

  public record Candidate(String source, String iri, String version, boolean defining,
                          boolean obsolete, boolean identifier, String match) {}

  public record Decision(List<Integer> order, String reason, int families, int supporters, String winner) {
    public Decision {
      order = List.copyOf(order);
    }

    /** Accept the existing guarded sibling ranking only when history cannot resolve this group. */
    public List<Integer> withSiblingFallback(List<Integer> siblingOrder) {
      return switch (reason) {
        case "no-evidence", "tie", "below-support", "outside-prefix", "beyond-max-rows" -> List.copyOf(siblingOrder);
        default -> order;
      };
    }
  }

  private record Entry(String family, String sourceKey, String iri, String version) {}

  private record SourceIri(String sourceKey, String iri) {}

  private record Rational(BigInteger num, BigInteger den) implements Comparable<Rational> {
    static Rational unitFraction(int denom) {
      return new Rational(BigInteger.ONE, BigInteger.valueOf(denom));
    }

    Rational add(Rational other) {
      BigInteger n = num.multiply(other.den).add(other.num.multiply(den));
      BigInteger d = den.multiply(other.den);
      BigInteger g = n.gcd(d);
      return new Rational(n.divide(g), d.divide(g));
    }

    @Override
    public int compareTo(Rational other) {
      return num.multiply(other.den).compareTo(other.num.multiply(den));
    }
  }

  private final Map<String, List<Entry>> byLabel;

  private PreferenceRanker(Map<String, List<Entry>> byLabel) {
    this.byLabel = byLabel;
  }

  public static PreferenceRanker fit(List<Observation> training) {
    Objects.requireNonNull(training, "training");
    Map<String, Set<Entry>> grouped = new HashMap<>();
    for (Observation obs : training) {
      Objects.requireNonNull(obs, "observation");
      String family = requireNonBlank(obs.family(), "family");
      String label = requireNonBlank(obs.label(), "label");
      String sourceKey = normalizeSource(requireNonBlank(obs.source(), "source"));
      String iri = requireNonBlank(obs.iri(), "iri");
      String version = obs.version() == null ? "" : obs.version().trim();
      grouped.computeIfAbsent(label, k -> new HashSet<>())
          .add(new Entry(family, sourceKey, iri, version));
    }
    Map<String, List<Entry>> frozen = new HashMap<>(grouped.size());
    for (var e : grouped.entrySet()) {
      frozen.put(e.getKey(), List.copyOf(e.getValue()));
    }
    return new PreferenceRanker(Map.copyOf(frozen));
  }

  public Decision rank(String label, List<Candidate> rows, int minSupport, int maxRows) {
    Objects.requireNonNull(rows, "rows");
    if (minSupport < 1) throw new IllegalArgumentException("minSupport must be >= 1");
    if (maxRows < 1) throw new IllegalArgumentException("maxRows must be >= 1");
    for (Candidate c : rows) {
      Objects.requireNonNull(c, "candidate");
    }

    List<Integer> base = IntStream.range(0, rows.size()).boxed().toList();
    if (rows.isEmpty()) {
      return new Decision(base, "empty", 0, 0, "");
    }
    if (label == null || label.isBlank()) {
      return new Decision(base, "blank-label", 0, 0, "");
    }

    // Group-level safety abstentions (identifier lookups, missing releases, mixed match types).
    String commonMatch = null;
    for (Candidate c : rows) {
      if (c.identifier() || "identifier".equals(c.match())) {
        return new Decision(base, "identifier", 0, 0, "");
      }
    }
    for (Candidate c : rows) {
      if (c.version() == null || c.version().isBlank()) {
        return new Decision(base, "missing-release", 0, 0, "");
      }
      if (c.match() == null || c.match().isBlank()) {
        return new Decision(base, "mixed-match", 0, 0, "");
      }
      String m = c.match().trim();
      if (commonMatch == null) {
        commonMatch = m;
      } else if (!commonMatch.equals(m)) {
        return new Decision(base, "mixed-match", 0, 0, "");
      }
    }

    List<Entry> entries = byLabel.get(label);
    if (entries == null || entries.isEmpty()) {
      return new Decision(base, "no-evidence", 0, 0, "");
    }

    // Index present ACTIVE source+IRI pairs -> active versions.
    Map<SourceIri, Set<String>> activeVersions = new HashMap<>();
    for (int i = 0; i < rows.size(); i++) {
      Candidate c = rows.get(i);
      String srcRaw = c.source() == null ? "" : c.source().trim();
      String iriRaw = c.iri() == null ? "" : c.iri().trim();
      if (srcRaw.isEmpty()) continue;
      String srcKey = normalizeSource(srcRaw);
      if (!c.obsolete() && !iriRaw.isEmpty()) {
        activeVersions.computeIfAbsent(new SourceIri(srcKey, iriRaw), k -> new HashSet<>())
            .add(c.version().trim());
      }
    }

    // Filter training entries matching this label and a present active source+IRI (and version if pinned).
    Map<String, Set<String>> familyEligibleSources = new HashMap<>();
    for (Entry e : entries) {
      Set<String> versions = activeVersions.get(new SourceIri(e.sourceKey(), e.iri()));
      if (versions == null) continue;
      if (!e.version().isEmpty() && !versions.contains(e.version())) continue;
      familyEligibleSources.computeIfAbsent(e.family(), k -> new HashSet<>()).add(e.sourceKey());
    }

    return decide(rows, familyEligibleSources, minSupport, maxRows);
  }

  /** Share exact split voting and movement limits across all eligible evidence channels. */
  static Decision decide(List<Candidate> rows, Map<String, Set<String>> familyEligibleSources,
                         int minSupport, int maxRows) {
    List<Integer> base = IntStream.range(0, rows.size()).boxed().toList();
    int totalFamilies = familyEligibleSources.size();
    if (totalFamilies == 0) {
      return new Decision(base, "no-evidence", 0, 0, "");
    }

    // Exact fractional voting: each distinct family casts 1 vote split equally over its distinct eligible sources.
    Map<String, Rational> votes = new HashMap<>();
    Map<String, Integer> supportCounts = new HashMap<>();
    for (Set<String> srcs : familyEligibleSources.values()) {
      Rational share = Rational.unitFraction(srcs.size());
      for (String srcKey : srcs) {
        votes.merge(srcKey, share, Rational::add);
        supportCounts.merge(srcKey, 1, Integer::sum);
      }
    }

    Rational bestVote = null;
    String leaderKey = null;
    boolean tied = false;
    for (var e : votes.entrySet()) {
      int cmp = bestVote == null ? 1 : e.getValue().compareTo(bestVote);
      if (cmp > 0) {
        bestVote = e.getValue();
        leaderKey = e.getKey();
        tied = false;
      } else if (cmp == 0) {
        tied = true;
      }
    }

    if (tied || leaderKey == null) {
      return new Decision(base, "tie", totalFamilies, 0, "");
    }

    int supporters = supportCounts.getOrDefault(leaderKey, 0);
    int pick = 0;
    while (pick < rows.size() && !leaderKey.equalsIgnoreCase(Objects.toString(rows.get(pick).source(), "").trim())) {
      pick++;
    }
    if (pick == rows.size()) throw new IllegalArgumentException("Winner missing from candidate group");
    String winner = rows.get(pick).source().trim();

    if (supporters < minSupport) {
      return new Decision(base, "below-support", totalFamilies, supporters, winner);
    }

    // Contiguous active defining prefix starting at index 0 (never cross imports/unknowns/obsolete).
    int prefixLen = 0;
    while (prefixLen < rows.size()) {
      Candidate c = rows.get(prefixLen);
      if (c.obsolete() || !c.defining() || c.identifier() || c.source() == null || c.source().isBlank()
          || c.iri() == null || c.iri().isBlank()) {
        break;
      }
      prefixLen++;
    }

    if (pick < 0 || pick >= prefixLen) {
      return new Decision(base, "outside-prefix", totalFamilies, supporters, winner);
    }
    if (pick == 0) {
      return new Decision(base, "already-first", totalFamilies, supporters, winner);
    }
    if (pick >= maxRows) {
      return new Decision(base, "beyond-max-rows", totalFamilies, supporters, winner);
    }

    List<Integer> moved = new ArrayList<>(rows.size());
    moved.add(pick);
    for (int i = 0; i < rows.size(); i++) {
      if (i != pick) moved.add(i);
    }
    return new Decision(moved, "promoted", totalFamilies, supporters, winner);
  }

  private static String requireNonBlank(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must be non-blank");
    }
    return value.trim();
  }

  private static String normalizeSource(String source) {
    return source.trim().toUpperCase(Locale.ROOT);
  }
}
