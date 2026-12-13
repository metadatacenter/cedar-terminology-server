import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.ingest.ranking.OntologyPriorCalculator;
import org.metadatacenter.terms.ingest.ranking.OntologyPriorCalculator.RankingWeights;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.CatalogStore.OntologySignal;

import java.nio.file.Path;
import java.time.YearMonth;
import java.util.*;

/** Recompute point-in-time alternatives in memory. Never write alternative scores to the catalog. */
public class PriorVariants {
  public static void main(String[] args) throws Exception {
    try (var base = CatalogStore.openForRead(Path.of(args[0], "catalog.sqlite").toString());
         var repair = CatalogStore.openForRead(Path.of(args[1], "catalog.sqlite").toString())) {
      var current = base.loadRankingSnapshot();
      String computed = current.computedAt();
      var month = YearMonth.parse(computed.substring(0, 7));
      var meta = base.listOntologyRankingMetadata();
      var original = base.loadSignals(null, null);
      var replacement = new HashMap<String, Map<String, OntologySignal>>();
      for (var row : repair.loadSignals("local", null)) {
        replacement.computeIfAbsent(row.acronym(), k -> new HashMap<>()).put(row.signalKind(), row);
      }
      var counts = new HashMap<String, Map<String, Double>>();
      for (var row : original) {
        if (row.authority().equals("local")) {
          counts.computeIfAbsent(row.acronym(), k -> new HashMap<>()).put(row.signalKind(), row.value());
        }
      }
      var variants = new TreeMap<String, Map<String, Double>>();
      for (String mode : List.of("v1", "no_obo", "constant_coverage", "neutral_zero", "NCIT", "UBERON", "both")) {
        var rows = new ArrayList<OntologySignal>();
        for (var row : original) {
          String a = row.acronym(), kind = row.signalKind();
          if (mode.equals("no_obo") && row.authority().equals("obofoundry") && !kind.equals("obo_active")) {
            continue;
          }
          if (kind.equals("snapshot_native_def_count") || kind.equals("snapshot_total_def_count")) {
            if (mode.equals(a) || mode.equals("both")) {
              row = replacement.get(a).get(kind);
            } else if (mode.equals("constant_coverage") || (mode.equals("neutral_zero")
                && counts.get(a).get("snapshot_total_def_count") == 0.0)) {
              String denom = kind.equals("snapshot_native_def_count") ? "snapshot_native_count" : "snapshot_non_obsolete_count";
              row = new OntologySignal(a, row.authority(), kind, "", counts.get(a).get(denom) / 2, row.fetchedAt());
            }
          }
          rows.add(row);
        }
        var priors = new OntologyPriorCalculator().compute(meta, rows, RankingWeights.defaults(), month, computed);
        var scores = new TreeMap<String, Double>();
        for (var p : priors) scores.put(p.acronym(), p.priorScore());
        variants.put(mode, scores);
      }
      System.out.println(new ObjectMapper().writeValueAsString(variants));
    }
  }
}
