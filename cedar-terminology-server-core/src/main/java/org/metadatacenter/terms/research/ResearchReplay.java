package org.metadatacenter.terms.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;

import org.jspecify.annotations.Nullable;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Offline JSON Lines adapter. No credentials, network clients or server startup. */
public final class ResearchReplay {
  private ResearchReplay() {}

  record Request(JsonNode constraints, Map<String,String> before, @Nullable Map<String,String> after,
                 ConstraintEvaluator.RootPolicy policy, @Nullable List<String> probes, @Nullable List<List<String>> observations,
                 @Nullable String upgradePinsFor, @Nullable List<String> membershipOnly) {}

  public static void main(String[] args) throws Exception {
    if (args.length < 2) throw new IllegalArgumentException("Expected catalog and allowed acronyms");
    var mapper = new ObjectMapper();
    try (var catalog = CatalogStore.openForRead(args[0]);
         var provider = new CatalogSnapshotProvider(catalog, new HashSet<>(Arrays.asList(args).subList(1, args.length)));
         var lines = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      var engine = new ConstraintEvaluator(provider, 25000);
      for (String line; (line = lines.readLine()) != null;) {
        Request request = mapper.readValue(line, Request.class);
        if (request.membershipOnly != null) {
          if (request.upgradePinsFor != null || request.observations != null || request.probes != null || request.after == null)
            throw new IllegalArgumentException("Membership batches require two scenarios and no expansion options");
          Map<String,Object> page = new TreeMap<>();
          page.put("before", engine.project(request.constraints, request.before, request.policy, request.membershipOnly));
          page.put("after", engine.project(request.constraints, request.after, request.policy, request.membershipOnly));
          System.out.println(mapper.writeValueAsString(page));
          if (System.out.checkError()) throw new java.io.IOException("Result stream closed");
          continue;
        }
        var probes = request.probes == null ? List.<String>of() : request.probes;
        var before = engine.evaluate(request.constraints, request.before, request.policy, probes, request.observations);
        Map<String,Object> result = new TreeMap<>();
        result.put("before", before);
        ConstraintEvaluator.PinUpgrade upgrade = null;
        if (request.upgradePinsFor != null) {
          String baseline = request.before.get(request.upgradePinsFor);
          if (request.after == null || baseline == null)
            throw new IllegalArgumentException("Pin simulations require both releases");
          upgrade = new ConstraintEvaluator.PinUpgrade(request.upgradePinsFor, baseline);
        }
        if (request.after != null) {
          var after = engine.evaluate(request.constraints, request.after, request.policy, probes, request.observations, upgrade);
          result.put("after", after);
          result.put("difference", ConstraintEvaluator.compare(before, after));
        }
        System.out.println(mapper.writeValueAsString(result));
        if (System.out.checkError()) throw new java.io.IOException("Result stream closed");
      }
    }
  }
}
