package org.metadatacenter.terms.ingest.ranking;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CatalogStore.OntologyPrior;
import org.metadatacenter.terms.store.CatalogStore.OntologyRankingMetadata;
import org.metadatacenter.terms.store.CatalogStore.OntologySignal;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Pure offline calculator that turns raw {@code ontology_signal} observations into bounded
 * {@code [0.0, 1.0]} {@link OntologyPrior} records with an explainable JSON component breakdown.
 */
public final class OntologyPriorCalculator {

  private static final ObjectMapper JSON = new ObjectMapper();

  public enum MonthlyNormMode {
    /** Within each complete month, {@code clamp(log10(1 + visits) / p99.8_log, 0, 1)}. */
    P99_LOG,
    /** Within each complete month, rank percentile among positive-visit ontologies. */
    PERCENTILE
  }

  public record RankingWeights(
      double adoptionWeight,
      double oboBonusBlend,
      double hygieneWeight,
      double cedarWeight,
      double retiredMultiplier,
      double stalenessFloor,
      double missingAdoptionNeutral,
      double minMonthShareOfMedian,
      int trailingMonths,
      double definitionSmoothingAlpha,
      MonthlyNormMode monthlyNormMode,
      boolean inheritVisitsByCanonicalIri,
      String formulaVersion) {

    public static RankingWeights defaults() {
      return new RankingWeights(
          0.90,
          0.25,
          0.10,
          0.00,
          0.25,
          0.75,
          0.50,
          0.20,
          12,
          50.0,
          MonthlyNormMode.P99_LOG,
          false,
          "v1");
    }
  }

  private record VisitComputation(
      Map<String, Double> visitScores,
      Map<String, Double> visits12mo,
      Map<String, String> visitAuthority) {}

  public List<OntologyPrior> compute(
      List<OntologyRankingMetadata> catalogMeta,
      List<OntologySignal> signals,
      RankingWeights weights) {
    return compute(catalogMeta, signals, weights, YearMonth.now(ZoneOffset.UTC), Instant.now().toString());
  }

  public List<OntologyPrior> compute(
      List<OntologyRankingMetadata> catalogMeta,
      List<OntologySignal> signals,
      RankingWeights weights,
      YearMonth currentMonthUtc,
      String computedAt) {

    Map<String, OntologyRankingMetadata> metaByAcr = new LinkedHashMap<>();
    for (OntologyRankingMetadata m : catalogMeta) {
      metaByAcr.put(m.acronym(), m);
    }

    Map<String, Map<String, Double>> pointSignals = new HashMap<>();
    Map<String, TreeMap<String, Map<String, Double>>> visitsByAuthority = new HashMap<>();
    Map<String, Double> cedarPicks12m = new HashMap<>();

    String currentYm = currentMonthUtc.toString();
    String minCedarYm = currentMonthUtc.minusMonths(weights.trailingMonths()).toString();

    for (OntologySignal s : signals) {
      if (!metaByAcr.containsKey(s.acronym())) {
        continue;
      }
      if (RankingSignalKinds.PORTAL_VISITS_MONTHLY.equals(s.signalKind())) {
        if (s.period().compareTo(currentYm) < 0 && s.period().length() == 7) {
          visitsByAuthority
              .computeIfAbsent(s.authority(), k -> new TreeMap<>())
              .computeIfAbsent(s.period(), k -> new HashMap<>())
              .put(s.acronym(), s.value());
        }
      } else if (RankingSignalKinds.CEDAR_PICK_COUNT.equals(s.signalKind())) {
        if (s.period().compareTo(minCedarYm) >= 0 && s.period().compareTo(currentYm) < 0) {
          cedarPicks12m.merge(s.acronym(), s.value(), Double::sum);
        }
      } else if (s.period().isEmpty()) {
        pointSignals.computeIfAbsent(s.acronym(), k -> new HashMap<>()).put(s.signalKind(), s.value());
      }
    }

    VisitComputation visitComp = computeVisitScores(visitsByAuthority, weights);
    Map<String, Double> oboScores = computeOboScores(pointSignals);
    Map<String, Double> hygieneScores = computeHygieneScores(catalogMeta, pointSignals, weights.definitionSmoothingAlpha());
    Map<String, Double> cedarScores = computeCedarScores(pointSignals, cedarPicks12m);
    Map<String, Double> sizeResiduals = computeSizeResiduals(catalogMeta, pointSignals, visitComp);

    Map<String, List<String>> siblingsByIri = new HashMap<>();
    for (OntologyRankingMetadata m : catalogMeta) {
      if (m.iri() != null && !m.iri().isBlank()) {
        siblingsByIri.computeIfAbsent(m.iri(), k -> new ArrayList<>()).add(m.acronym());
      }
    }

    LocalDate refDate = currentMonthUtc.atDay(1);
    List<OntologyPrior> priors = new ArrayList<>(catalogMeta.size());

    for (OntologyRankingMetadata m : catalogMeta) {
      String acr = m.acronym();
      Map<String, Double> pts = pointSignals.getOrDefault(acr, Map.of());

      Double sVisits = visitComp.visitScores().get(acr);
      String inheritedFrom = null;
      if (sVisits == null && weights.inheritVisitsByCanonicalIri() && m.iri() != null) {
        for (String sibling : siblingsByIri.getOrDefault(m.iri(), List.of())) {
          Double sibScore = visitComp.visitScores().get(sibling);
          if (sibScore != null && (sVisits == null || sibScore > sVisits)) {
            sVisits = sibScore;
            inheritedFrom = visitComp.visitAuthority().getOrDefault(sibling, "portal") + ":" + sibling;
          }
        }
      }

      Double sObo = oboScores.get(acr);
      Double sHygiene = hygieneScores.get(acr);
      Double sCedar = cedarScores.get(acr);

      // Non-penalizing OBO combination: a high OBO dashboard+impact score lifts an ontology, but a
      // low/partial OBO mirror entry never drags down a heavily visited ontology (e.g., NCIT).
      Double sAdoption;
      boolean adoptionFallback = false;
      if (sVisits != null && sObo != null) {
        double blended = (1.0 - weights.oboBonusBlend()) * sVisits + weights.oboBonusBlend() * sObo;
        sAdoption = Math.max(sVisits, blended);
      } else if (sVisits != null) {
        sAdoption = sVisits;
      } else if (sObo != null) {
        sAdoption = sObo;
      } else {
        sAdoption = weights.missingAdoptionNeutral();
        adoptionFallback = true;
      }

      boolean retired = isRetired(m, pts);
      double freshness = computeFreshnessMultiplier(m.releasedAt(), refDate, weights.stalenessFloor());

      double weightedSum = weights.adoptionWeight() * sAdoption;
      double totalWeight = weights.adoptionWeight();
      if (sHygiene != null && weights.hygieneWeight() > 0) {
        weightedSum += weights.hygieneWeight() * sHygiene;
        totalWeight += weights.hygieneWeight();
      }
      if (sCedar != null && weights.cedarWeight() > 0) {
        weightedSum += weights.cedarWeight() * sCedar;
        totalWeight += weights.cedarWeight();
      }

      double rawScore = totalWeight > 0 ? clamp01(weightedSum / totalWeight) : weights.missingAdoptionNeutral();
      double adjusted = clamp01(rawScore * freshness);
      double finalScore = retired ? clamp01(adjusted * weights.retiredMultiplier()) : adjusted;
      double rounded = round3(finalScore);

      Map<String, Object> breakdown = new LinkedHashMap<>();
      if (sVisits != null) breakdown.put("visits", round3(sVisits));
      if (visitComp.visits12mo().containsKey(acr)) breakdown.put("visits12m", Math.round(visitComp.visits12mo().get(acr)));
      if (visitComp.visitAuthority().containsKey(acr)) breakdown.put("visitAuthority", visitComp.visitAuthority().get(acr));
      if (inheritedFrom != null) breakdown.put("visitsInheritedFrom", inheritedFrom);
      if (sObo != null) breakdown.put("obo", round3(sObo));
      if (sHygiene != null) breakdown.put("hygiene", round3(sHygiene));
      if (sCedar != null) breakdown.put("cedar", round3(sCedar));
      if (freshness < 0.999) breakdown.put("freshness", round3(freshness));
      if (sizeResiduals.containsKey(acr)) breakdown.put("sizeResidual", round3(sizeResiduals.get(acr)));
      if (adoptionFallback) breakdown.put("adoptionFallback", true);
      if (retired) breakdown.put("retired", true);

      priors.add(new OntologyPrior(acr, rounded, retired, toJson(breakdown), weights.formulaVersion(), computedAt));
    }
    return priors;
  }

  /**
   * Gentle release-staleness taper: {@code 1.0} when release date is unknown (e.g. OBO PURL ingests
   * without upload dates) or {@code <= 3} years old, tapering by {@code 0.025/year} thereafter down
   * to {@code stalenessFloor} (default {@code 0.75} at 13+ years).
   */
  static double computeFreshnessMultiplier(@Nullable String releasedAt, LocalDate refDate, double stalenessFloor) {
    if (stalenessFloor >= 1.0 || releasedAt == null || releasedAt.length() < 10) {
      return 1.0;
    }
    LocalDate released;
    try {
      released = LocalDate.parse(releasedAt.substring(0, 10));
    } catch (Exception e) {
      return 1.0;
    }
    long days = ChronoUnit.DAYS.between(released, refDate);
    double years = days / 365.25;
    if (years <= 3.0) {
      return 1.0;
    }
    double mult = 1.0 - 0.025 * (years - 3.0);
    return Math.max(stalenessFloor, Math.min(1.0, mult));
  }

  private static VisitComputation computeVisitScores(
      Map<String, TreeMap<String, Map<String, Double>>> visitsByAuthority,
      RankingWeights weights) {
    Map<String, Double> bestScore = new HashMap<>();
    Map<String, Double> best12m = new HashMap<>();
    Map<String, String> bestAuth = new HashMap<>();

    for (var authEntry : visitsByAuthority.entrySet()) {
      String authority = authEntry.getKey();
      TreeMap<String, Map<String, Double>> byPeriod = authEntry.getValue();
      if (byPeriod.isEmpty()) {
        continue;
      }
      List<String> allPeriods = new ArrayList<>(byPeriod.keySet());
      int startIdx = Math.max(0, allPeriods.size() - weights.trailingMonths());
      List<String> window = allPeriods.subList(startIdx, allPeriods.size());

      Map<String, Double> periodTotals = new LinkedHashMap<>();
      List<Double> positiveTotals = new ArrayList<>();
      for (String p : window) {
        double sum = 0.0;
        for (double v : byPeriod.get(p).values()) {
          if (v > 0) sum += v;
        }
        periodTotals.put(p, sum);
        if (sum > 0) {
          positiveTotals.add(sum);
        }
      }
      if (positiveTotals.isEmpty()) {
        continue;
      }
      double medianTotal = median(positiveTotals);
      double minAccepted = medianTotal * weights.minMonthShareOfMedian();

      List<String> validPeriods = new ArrayList<>();
      for (String p : window) {
        if (periodTotals.getOrDefault(p, 0.0) >= minAccepted) {
          validPeriods.add(p);
        }
      }
      if (validPeriods.isEmpty()) {
        validPeriods = window;
      }

      Map<String, Double> sumNorm = new HashMap<>();
      Map<String, Double> sumRaw = new HashMap<>();

      for (String p : validPeriods) {
        Map<String, Double> monthMap = byPeriod.get(p);
        Map<String, Double> monthNorm = normalizeSingleMonth(monthMap, weights.monthlyNormMode());
        for (var e : monthMap.entrySet()) {
          sumRaw.merge(e.getKey(), e.getValue(), Double::sum);
        }
        for (var e : monthNorm.entrySet()) {
          sumNorm.merge(e.getKey(), e.getValue(), Double::sum);
        }
      }

      int numValid = validPeriods.size();
      for (var e : sumRaw.entrySet()) {
        String acr = e.getKey();
        double avgNorm = sumNorm.getOrDefault(acr, 0.0) / numValid;
        if (!bestScore.containsKey(acr) || avgNorm > bestScore.get(acr)) {
          bestScore.put(acr, clamp01(avgNorm));
          best12m.put(acr, e.getValue());
          bestAuth.put(acr, authority);
        }
      }
    }

    return new VisitComputation(bestScore, best12m, bestAuth);
  }

  private static Map<String, Double> normalizeSingleMonth(Map<String, Double> monthMap, MonthlyNormMode mode) {
    List<Map.Entry<String, Double>> positives = new ArrayList<>();
    for (var e : monthMap.entrySet()) {
      if (e.getValue() > 0) {
        positives.add(e);
      }
    }
    if (positives.isEmpty()) {
      return Map.of();
    }
    Map<String, Double> out = new HashMap<>(positives.size());
    if (mode == MonthlyNormMode.PERCENTILE) {
      positives.sort(Comparator.comparingDouble(Map.Entry::getValue));
      int n = positives.size();
      int i = 0;
      while (i < n) {
        int j = i;
        while (j + 1 < n && Double.compare(positives.get(j + 1).getValue(), positives.get(i).getValue()) == 0) {
          j++;
        }
        double midRank = (i + j) / 2.0 + 1.0;
        double pct = midRank / n;
        for (int k = i; k <= j; k++) {
          out.put(positives.get(k).getKey(), pct);
        }
        i = j + 1;
      }
      return out;
    }

    // P99_LOG mode anchored at p99.8 (~top-3 winsorized anchor) so flagship ontologies retain separation.
    List<Double> logs = new ArrayList<>(positives.size());
    for (var e : positives) {
      logs.add(Math.log10(1.0 + e.getValue()));
    }
    double anchor = percentile(logs, 0.998);
    if (anchor <= 0.0) {
      return Map.of();
    }
    for (var e : positives) {
      out.put(e.getKey(), clamp01(Math.log10(1.0 + e.getValue()) / anchor));
    }
    return out;
  }

  private static Map<String, Double> computeOboScores(Map<String, Map<String, Double>> pointSignals) {
    List<Double> logImporters = new ArrayList<>();
    List<Double> logExtUses = new ArrayList<>();
    for (var pts : pointSignals.values()) {
      Double imp = pts.get(RankingSignalKinds.OBO_IMPORTER_COUNT);
      if (imp != null && imp > 0) logImporters.add(Math.log10(1.0 + imp));
      Double ext = pts.get(RankingSignalKinds.OBO_EXTERNAL_USES);
      if (ext != null && ext > 0) logExtUses.add(Math.log10(1.0 + ext));
    }
    double p99Imp = logImporters.isEmpty() ? 1.0 : Math.max(percentile(logImporters, 0.99), 1e-6);
    double p99Ext = logExtUses.isEmpty() ? 1.0 : Math.max(percentile(logExtUses, 0.99), 1e-6);

    Map<String, Double> out = new HashMap<>();
    for (var entry : pointSignals.entrySet()) {
      Map<String, Double> pts = entry.getValue();
      Double dash = pts.get(RankingSignalKinds.OBO_DASHBOARD_SCORE);
      Double imp = pts.get(RankingSignalKinds.OBO_IMPORTER_COUNT);
      Double ext = pts.get(RankingSignalKinds.OBO_EXTERNAL_USES);
      // Require an actual Dashboard evaluation (dashboard score or importer graph), not just a stray registry usage entry.
      if (dash == null && imp == null) {
        continue;
      }
      Double impactPart = null;
      if (imp != null || ext != null) {
        double impScore = imp != null ? clamp01(Math.log10(1.0 + imp) / p99Imp) : 0.0;
        double extScore = ext != null ? clamp01(Math.log10(1.0 + ext) / p99Ext) : 0.0;
        if (imp != null && ext != null) {
          impactPart = 0.5 * impScore + 0.5 * extScore;
        } else {
          impactPart = imp != null ? impScore : extScore;
        }
      }
      double score;
      if (dash != null && impactPart != null) {
        score = 0.5 * clamp01(dash) + 0.5 * impactPart;
      } else if (dash != null) {
        score = clamp01(dash);
      } else {
        score = impactPart;
      }
      out.put(entry.getKey(), clamp01(score));
    }
    return out;
  }

  private static Map<String, Double> computeHygieneScores(
      List<OntologyRankingMetadata> catalogMeta,
      Map<String, Map<String, Double>> pointSignals,
      double alpha) {
    double sumRates = 0.0;
    int rateCount = 0;
    for (OntologyRankingMetadata m : catalogMeta) {
      Map<String, Double> pts = pointSignals.get(m.acronym());
      if (pts == null) continue;
      double denom = definitionDenominator(pts);
      double num = definitionNumerator(pts);
      if (denom > 0) {
        sumRates += clamp01(num / denom);
        rateCount++;
      }
    }
    double meanDefRate = rateCount > 0 ? sumRates / rateCount : 0.30;

    Map<String, Double> out = new HashMap<>();
    for (OntologyRankingMetadata m : catalogMeta) {
      Map<String, Double> pts = pointSignals.get(m.acronym());
      if (pts == null) continue;
      Double total = pts.get(RankingSignalKinds.SNAPSHOT_CLASS_COUNT);
      Double nonObs = pts.get(RankingSignalKinds.SNAPSHOT_NON_OBSOLETE_COUNT);
      if (total == null || total <= 0 || nonObs == null) {
        continue;
      }
      double denom = definitionDenominator(pts);
      double num = definitionNumerator(pts);
      double smoothedDef = (num + alpha * meanDefRate) / (denom + alpha);
      double liveRatio = clamp01(nonObs / total);
      out.put(m.acronym(), clamp01(0.70 * smoothedDef + 0.30 * liveRatio));
    }
    return out;
  }

  private static double definitionDenominator(Map<String, Double> pts) {
    double nat = pts.getOrDefault(RankingSignalKinds.SNAPSHOT_NATIVE_COUNT, 0.0);
    if (nat > 0) return nat;
    return pts.getOrDefault(RankingSignalKinds.SNAPSHOT_NON_OBSOLETE_COUNT, 0.0);
  }

  private static double definitionNumerator(Map<String, Double> pts) {
    double nat = pts.getOrDefault(RankingSignalKinds.SNAPSHOT_NATIVE_COUNT, 0.0);
    if (nat > 0) return pts.getOrDefault(RankingSignalKinds.SNAPSHOT_NATIVE_DEF_COUNT, 0.0);
    return pts.getOrDefault(RankingSignalKinds.SNAPSHOT_TOTAL_DEF_COUNT, 0.0);
  }

  private static Map<String, Double> computeCedarScores(
      Map<String, Map<String, Double>> pointSignals,
      Map<String, Double> cedarPicks12m) {
    List<Double> logAuthors = new ArrayList<>();
    List<Double> logTemplates = new ArrayList<>();
    List<Double> logPicks = new ArrayList<>();
    for (var pts : pointSignals.values()) {
      Double authors = pts.get(RankingSignalKinds.CEDAR_AUTHOR_COUNT);
      if (authors != null && authors > 0) logAuthors.add(Math.log10(1.0 + authors));
      Double templates = pts.get(RankingSignalKinds.CEDAR_TEMPLATE_COUNT);
      if (templates != null && templates > 0) logTemplates.add(Math.log10(1.0 + templates));
    }
    for (double p : cedarPicks12m.values()) {
      if (p > 0) logPicks.add(Math.log10(1.0 + p));
    }
    double p99Authors = logAuthors.isEmpty() ? 1.0 : Math.max(percentile(logAuthors, 0.99), 1e-6);
    double p99Templates = logTemplates.isEmpty() ? 1.0 : Math.max(percentile(logTemplates, 0.99), 1e-6);
    double p99Picks = logPicks.isEmpty() ? 1.0 : Math.max(percentile(logPicks, 0.99), 1e-6);

    Map<String, Double> out = new HashMap<>();
    var acronyms = new java.util.HashSet<String>(pointSignals.keySet());
    acronyms.addAll(cedarPicks12m.keySet());
    for (String acr : acronyms) {
      Map<String, Double> pts = pointSignals.getOrDefault(acr, Map.of());
      Double authors = pts.get(RankingSignalKinds.CEDAR_AUTHOR_COUNT);
      Double templates = pts.get(RankingSignalKinds.CEDAR_TEMPLATE_COUNT);
      Double picks = cedarPicks12m.get(acr);
      if (authors == null && templates == null && picks == null) {
        continue;
      }
      double sum = 0.0;
      double wt = 0.0;
      if (authors != null && authors > 0) {
        sum += 0.50 * clamp01(Math.log10(1.0 + authors) / p99Authors);
        wt += 0.50;
      }
      if (templates != null && templates > 0) {
        sum += 0.25 * clamp01(Math.log10(1.0 + templates) / p99Templates);
        wt += 0.25;
      }
      if (picks != null && picks > 0) {
        sum += 0.25 * clamp01(Math.log10(1.0 + picks) / p99Picks);
        wt += 0.25;
      }
      if (wt > 0) {
        out.put(acr, clamp01(sum / wt));
      }
    }
    return out;
  }

  private static Map<String, Double> computeSizeResiduals(
      List<OntologyRankingMetadata> catalogMeta,
      Map<String, Map<String, Double>> pointSignals,
      VisitComputation visitComp) {
    Map<String, List<double[]>> byAuthXY = new HashMap<>();
    Map<String, List<String>> byAuthAcr = new HashMap<>();
    for (OntologyRankingMetadata m : catalogMeta) {
      String acr = m.acronym();
      Double v = visitComp.visits12mo().get(acr);
      String auth = visitComp.visitAuthority().get(acr);
      if (v == null || v <= 0 || auth == null) continue;
      double size = sizeForResidual(m, pointSignals.get(acr));
      if (size <= 0) continue;
      byAuthXY.computeIfAbsent(auth, k -> new ArrayList<>())
          .add(new double[] {Math.log10(1.0 + size), Math.log10(1.0 + v)});
      byAuthAcr.computeIfAbsent(auth, k -> new ArrayList<>()).add(acr);
    }

    Map<String, Double> out = new HashMap<>();
    for (var entry : byAuthXY.entrySet()) {
      List<double[]> pts = entry.getValue();
      if (pts.size() < 3) continue;
      double mx = 0.0, my = 0.0;
      for (double[] p : pts) {
        mx += p[0];
        my += p[1];
      }
      mx /= pts.size();
      my /= pts.size();
      double sxx = 0.0, sxy = 0.0;
      for (double[] p : pts) {
        double dx = p[0] - mx;
        sxx += dx * dx;
        sxy += dx * (p[1] - my);
      }
      if (sxx <= 1e-9) continue;
      double slope = sxy / sxx;
      double intercept = my - slope * mx;
      List<String> acrs = byAuthAcr.get(entry.getKey());
      for (int i = 0; i < pts.size(); i++) {
        double expected = slope * pts.get(i)[0] + intercept;
        out.put(acrs.get(i), pts.get(i)[1] - expected);
      }
    }
    return out;
  }

  private static double sizeForResidual(OntologyRankingMetadata m, @Nullable Map<String, Double> pts) {
    if (pts != null) {
      double nat = pts.getOrDefault(RankingSignalKinds.SNAPSHOT_NATIVE_COUNT, 0.0);
      if (nat > 0) return nat;
      double nonObs = pts.getOrDefault(RankingSignalKinds.SNAPSHOT_NON_OBSOLETE_COUNT, 0.0);
      if (nonObs > 0) return nonObs;
    }
    return m.classCount() != null ? m.classCount() : 0.0;
  }

  private static boolean isRetired(OntologyRankingMetadata meta, Map<String, Double> pts) {
    Double portalRet = pts.get(RankingSignalKinds.PORTAL_RETIRED);
    if (portalRet != null && portalRet >= 0.5) {
      return true;
    }
    // Only honor OBO Foundry's inactive status as retired when the snapshot actually comes from OBO Foundry;
    // BioPortal-hosted ontologies (e.g. FMA) may remain actively served even after leaving OBO Foundry.
    if (RankingSignalKinds.AUTHORITY_OBOFOUNDRY.equals(meta.backend())) {
      Double oboActive = pts.get(RankingSignalKinds.OBO_ACTIVE);
      return oboActive != null && oboActive <= 0.0;
    }
    return false;
  }

  static double percentile(List<Double> values, double p) {
    if (values.isEmpty()) return 0.0;
    List<Double> sorted = new ArrayList<>(values);
    Collections.sort(sorted);
    int idx = (int) Math.ceil(p * sorted.size()) - 1;
    idx = Math.max(0, Math.min(idx, sorted.size() - 1));
    return sorted.get(idx);
  }

  private static double median(List<Double> values) {
    List<Double> sorted = new ArrayList<>(values);
    Collections.sort(sorted);
    int n = sorted.size();
    return (n % 2 == 1) ? sorted.get(n / 2) : 0.5 * (sorted.get(n / 2 - 1) + sorted.get(n / 2));
  }

  private static double clamp01(double v) {
    return Math.max(0.0, Math.min(1.0, v));
  }

  private static double round3(double v) {
    return Math.round(v * 1000.0) / 1000.0;
  }

  private static String toJson(Map<String, Object> map) {
    try {
      return JSON.writeValueAsString(map);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Failed to serialize ranking components", e);
    }
  }
}
