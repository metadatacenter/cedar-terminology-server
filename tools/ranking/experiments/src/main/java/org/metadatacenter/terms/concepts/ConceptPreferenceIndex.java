package org.metadatacenter.terms.concepts;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable concept-to-ontology preference index layering conservative fallback channels
 * onto PreferenceRanker (minSupport=1, maxRows=5).
 *
 * Exact channel runs PreferenceRanker unchanged. Only on "no-evidence" does lookup fall back
 * in strict order:
 *   1. "iri"     - same active (source, IRI) with a changed label
 *   2. "mapping" - unambiguous one-hop equivalent IRI within the same source
 *   3. "synonym" - unambiguous curated alias matching an old saved label in the same source
 *   4. "none"    - no eligible evidence or structural abstention
 *
 * Never transfers votes across sources, never weakens a tie or blocked decision into a lower
 * channel, enforces exact pins and all PreferenceRanker guardrails. JDK 17 stdlib only.
 */
public final class ConceptPreferenceIndex {

  public record Evidence(List<String> aliases, List<String> equivalents) {}

  public record Result(PreferenceRanker.Decision decision, String channel) {}

  private static final int MIN_SUPPORT = 1;
  private static final int MAX_ROWS = 5;

  private record Entry(String family, String label, String sourceKey, String iri, String version) {}

  private record SourceIri(String sourceKey, String iri) {}

  private record SourceLabel(String sourceKey, String label) {}

  private final PreferenceRanker exactRanker;
  private final Map<SourceIri, List<Entry>> bySourceIri;
  private final Map<SourceLabel, List<Entry>> bySourceLabel;

  private ConceptPreferenceIndex(
      PreferenceRanker exactRanker,
      Map<SourceIri, List<Entry>> bySourceIri,
      Map<SourceLabel, List<Entry>> bySourceLabel) {
    this.exactRanker = exactRanker;
    this.bySourceIri = bySourceIri;
    this.bySourceLabel = bySourceLabel;
  }

  public static ConceptPreferenceIndex fit(List<PreferenceRanker.Observation> training) {
    Objects.requireNonNull(training, "training");
    PreferenceRanker exact = PreferenceRanker.fit(training);

    Map<SourceIri, Set<Entry>> iriIdx = new HashMap<>();
    Map<SourceLabel, Set<Entry>> labelIdx = new HashMap<>();
    for (PreferenceRanker.Observation obs : training) {
      String family = obs.family().trim();
      String label = obs.label().trim();
      String sourceKey = normalizeSource(obs.source());
      String iri = obs.iri().trim();
      String version = obs.version() == null ? "" : obs.version().trim();
      Entry entry = new Entry(family, label, sourceKey, iri, version);
      iriIdx.computeIfAbsent(new SourceIri(sourceKey, iri), k -> new HashSet<>()).add(entry);
      labelIdx.computeIfAbsent(new SourceLabel(sourceKey, label), k -> new HashSet<>()).add(entry);
    }

    return new ConceptPreferenceIndex(exact, freezeMap(iriIdx), freezeMap(labelIdx));
  }

  public Result rank(String label, List<PreferenceRanker.Candidate> rows, List<Evidence> evidence) {
    Objects.requireNonNull(rows, "rows");
    Objects.requireNonNull(evidence, "evidence");
    if (evidence.size() != rows.size()) {
      throw new IllegalArgumentException("evidence size must match rows size");
    }
    for (Evidence ev : evidence) {
      Objects.requireNonNull(ev, "evidence element");
    }

    // Channel 1: exact PreferenceRanker unchanged (minSupport=1, maxRows=5).
    PreferenceRanker.Decision exact = exactRanker.rank(label, rows, MIN_SUPPORT, MAX_ROWS);
    String exactReason = exact.reason();
    if (!"no-evidence".equals(exactReason)) {
      String ch = isStructuralAbstention(exactReason) ? "none" : "exact";
      return new Result(exact, ch);
    }

    // Build active candidate lookup structures once for all fallback channels.
    Set<String> allActiveIris = new HashSet<>();
    Set<SourceIri> activeSourceIris = new HashSet<>();
    for (int i = 0; i < rows.size(); i++) {
      PreferenceRanker.Candidate c = rows.get(i);
      String srcRaw = trimOrEmpty(c.source());
      String iriRaw = trimOrEmpty(c.iri());
      if (srcRaw.isEmpty()) continue;
      String srcKey = normalizeSource(srcRaw);
      if (!c.obsolete() && !iriRaw.isEmpty()) {
        allActiveIris.add(iriRaw);
        activeSourceIris.add(new SourceIri(srcKey, iriRaw));
      }
    }

    // Channel 2: same active (source, IRI) with a changed label.
    Map<String, Set<String>> iriVotes = collectSameIriVotes(rows);
    if (!iriVotes.isEmpty()) {
      return new Result(PreferenceRanker.decide(rows, iriVotes, MIN_SUPPORT, MAX_ROWS), "iri");
    }

    // Channel 3: explicit unambiguous one-hop equivalent IRI within the same source.
    Map<String, Set<String>> mappingVotes = collectMappingVotes(rows, evidence, activeSourceIris);
    if (!mappingVotes.isEmpty()) {
      return new Result(PreferenceRanker.decide(rows, mappingVotes, MIN_SUPPORT, MAX_ROWS), "mapping");
    }

    // Channel 4: unambiguous curated synonym matching an old saved label in the same source.
    Map<String, Set<String>> synonymVotes = collectSynonymVotes(label.trim(), rows, evidence, allActiveIris);
    if (!synonymVotes.isEmpty()) {
      return new Result(PreferenceRanker.decide(rows, synonymVotes, MIN_SUPPORT, MAX_ROWS), "synonym");
    }

    return new Result(exact, "none");
  }

  private Map<String, Set<String>> collectSameIriVotes(List<PreferenceRanker.Candidate> rows) {
    Map<String, Set<String>> familySources = new HashMap<>();
    for (PreferenceRanker.Candidate c : rows) {
      if (c.obsolete()) continue;
      String srcKey = normalizeSource(c.source());
      String iri = trimOrEmpty(c.iri());
      if (srcKey.isEmpty() || iri.isEmpty()) continue;
      String ver = trimOrEmpty(c.version());
      List<Entry> entries = bySourceIri.get(new SourceIri(srcKey, iri));
      if (entries == null) continue;
      for (Entry e : entries) {
        if (!matchesPin(e.version(), ver)) continue;
        familySources.computeIfAbsent(e.family(), k -> new HashSet<>()).add(srcKey);
      }
    }
    return familySources;
  }

  private Map<String, Set<String>> collectMappingVotes(
      List<PreferenceRanker.Candidate> rows,
      List<Evidence> evidence,
      Set<SourceIri> activeSourceIris) {
    // Track how many distinct active IRIs within the same source claim each equivalent IRI.
    Map<SourceIri, Set<String>> claimantsByEq = new HashMap<>();
    for (int i = 0; i < rows.size(); i++) {
      PreferenceRanker.Candidate c = rows.get(i);
      if (c.obsolete()) continue;
      String srcKey = normalizeSource(c.source());
      String iri = trimOrEmpty(c.iri());
      if (srcKey.isEmpty() || iri.isEmpty()) continue;
      for (String rawEq : safeList(evidence.get(i).equivalents())) {
        String eq = trimOrEmpty(rawEq);
        if (eq.isEmpty() || eq.equals(iri)) continue;
        claimantsByEq.computeIfAbsent(new SourceIri(srcKey, eq), k -> new HashSet<>()).add(iri);
      }
    }

    Map<String, Set<String>> familySources = new HashMap<>();
    for (int i = 0; i < rows.size(); i++) {
      PreferenceRanker.Candidate c = rows.get(i);
      if (c.obsolete()) continue;
      String srcKey = normalizeSource(c.source());
      String iri = trimOrEmpty(c.iri());
      if (srcKey.isEmpty() || iri.isEmpty()) continue;
      String ver = trimOrEmpty(c.version());

      Set<String> matchedEqIris = new HashSet<>();
      List<Entry> candidateMatches = new ArrayList<>();
      Set<String> seenEq = new HashSet<>();
      for (String rawEq : safeList(evidence.get(i).equivalents())) {
        String eq = trimOrEmpty(rawEq);
        if (eq.isEmpty() || eq.equals(iri) || !seenEq.add(eq)) continue;
        SourceIri eqKey = new SourceIri(srcKey, eq);
        // Reject if eq is already an active IRI in this source or claimed by >1 active candidate IRI.
        if (activeSourceIris.contains(eqKey)) continue;
        Set<String> claimants = claimantsByEq.get(eqKey);
        if (claimants == null || claimants.size() != 1) continue;

        List<Entry> entries = bySourceIri.get(eqKey);
        if (entries == null) continue;
        boolean matchedAny = false;
        for (Entry e : entries) {
          if (!matchesPin(e.version(), ver)) continue;
          candidateMatches.add(e);
          matchedAny = true;
        }
        if (matchedAny) {
          matchedEqIris.add(eq);
        }
      }
      // Require unambiguous resolution: at most one distinct equivalent IRI in this source.
      if (matchedEqIris.size() == 1) {
        for (Entry e : candidateMatches) {
          familySources.computeIfAbsent(e.family(), k -> new HashSet<>()).add(srcKey);
        }
      }
    }
    return familySources;
  }

  private Map<String, Set<String>> collectSynonymVotes(
      String currentLabel,
      List<PreferenceRanker.Candidate> rows,
      List<Evidence> evidence,
      Set<String> allActiveIris) {
    // Track how many distinct active candidate IRIs within the same source claim each exact alias.
    Map<SourceLabel, Set<String>> claimantsByAlias = new HashMap<>();
    for (int i = 0; i < rows.size(); i++) {
      PreferenceRanker.Candidate c = rows.get(i);
      if (c.obsolete()) continue;
      String srcKey = normalizeSource(c.source());
      String iri = trimOrEmpty(c.iri());
      if (srcKey.isEmpty() || iri.isEmpty()) continue;
      for (String rawAlias : safeList(evidence.get(i).aliases())) {
        String alias = trimOrEmpty(rawAlias);
        if (alias.isEmpty() || alias.equals(currentLabel)) continue;
        claimantsByAlias.computeIfAbsent(new SourceLabel(srcKey, alias), k -> new HashSet<>()).add(iri);
      }
    }

    Map<String, Set<String>> familySources = new HashMap<>();
    for (int i = 0; i < rows.size(); i++) {
      PreferenceRanker.Candidate c = rows.get(i);
      if (c.obsolete()) continue;
      String srcKey = normalizeSource(c.source());
      String iri = trimOrEmpty(c.iri());
      if (srcKey.isEmpty() || iri.isEmpty()) continue;
      String ver = trimOrEmpty(c.version());

      Set<String> resolvedHistIris = new HashSet<>();
      List<Entry> candidateMatches = new ArrayList<>();
      Set<String> seenAlias = new HashSet<>();

      for (String rawAlias : safeList(evidence.get(i).aliases())) {
        String alias = trimOrEmpty(rawAlias);
        if (alias.isEmpty() || alias.equals(currentLabel) || !seenAlias.add(alias)) continue;
        SourceLabel key = new SourceLabel(srcKey, alias);

        // Reject alias claimed by more than one active candidate IRI in this source.
        Set<String> claimants = claimantsByAlias.get(key);
        if (claimants == null || claimants.size() != 1) continue;

        List<Entry> entries = bySourceLabel.get(key);
        if (entries == null) continue;

        // Check pin-compatible entries: reject ambiguous historical alias (>1 distinct IRI) or
        // conflicting active IRI already present in rows under a different concept.
        Set<String> histIris = new HashSet<>();
        List<Entry> compatible = new ArrayList<>();
        boolean conflict = false;
        for (Entry e : entries) {
          if (!matchesPin(e.version(), ver)) continue;
          if (!e.iri().equals(iri) && allActiveIris.contains(e.iri())) {
            conflict = true;
            break;
          }
          histIris.add(e.iri());
          compatible.add(e);
        }
        if (conflict || histIris.size() != 1) continue;

        resolvedHistIris.addAll(histIris);
        candidateMatches.addAll(compatible);
      }

      // Reject candidate whose multiple matched aliases point to distinct historical IRIs.
      if (resolvedHistIris.size() == 1) {
        for (Entry e : candidateMatches) {
          familySources.computeIfAbsent(e.family(), k -> new HashSet<>()).add(srcKey);
        }
      }
    }
    return familySources;
  }

  private static boolean isStructuralAbstention(String reason) {
    return switch (reason) {
      case "empty", "blank-label", "identifier", "missing-release", "mixed-match" -> true;
      default -> false;
    };
  }

  private static boolean matchesPin(String obsVersion, String candVersion) {
    return obsVersion.isEmpty() || obsVersion.equals(candVersion);
  }

  private static <K> Map<K, List<Entry>> freezeMap(Map<K, Set<Entry>> raw) {
    Map<K, List<Entry>> out = new HashMap<>(raw.size());
    for (var e : raw.entrySet()) {
      out.put(e.getKey(), List.copyOf(e.getValue()));
    }
    return Map.copyOf(out);
  }

  private static String normalizeSource(String source) {
    return source == null ? "" : source.trim().toUpperCase(Locale.ROOT);
  }

  private static String trimOrEmpty(String s) {
    return s == null ? "" : s.trim();
  }

  private static List<String> safeList(List<String> list) {
    return list == null ? List.of() : list;
  }
}
