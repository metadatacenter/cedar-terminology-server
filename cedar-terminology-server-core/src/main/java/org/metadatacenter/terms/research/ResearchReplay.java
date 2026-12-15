package org.metadatacenter.terms.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.store.CatalogStore;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Offline JSON Lines adapter and read-only evidence query CLI. No credentials, network clients or server startup. */
public final class ResearchReplay {
  private ResearchReplay() {}

  record LargeBranchOptions(
      @Nullable String exportPath,
      @Nullable String evidenceDir,
      @Nullable String fingerprint,
      @Nullable String scope,
      @Nullable String corpus,
      @Nullable String observationsFile,
      @Nullable String fieldKey,
      @Nullable Long maxMembers,
      @Nullable Integer maxPathDepth,
      @Nullable Long maxTempBytes,
      @Nullable Long timeoutMillis,
      @Nullable Integer sqliteCacheKib,
      @Nullable Long inlineMemberLimit,
      @Nullable Boolean publishCompanion,
      @Nullable Boolean largeOntologies
  ) {}

  record WorkerCliArgs(
      boolean largeBranches,
      boolean largeOntologies,
      String catalogPath,
      Set<String> allowedAcronyms
  ) {}

  static WorkerCliArgs parseWorkerArgs(String[] args) {
    boolean largeBranches = false;
    boolean largeOntologies = false;
    int idx = 0;
    while (idx < args.length) {
      String arg = args[idx];
      if ("--".equals(arg)) {
        idx++;
        break;
      }
      if ("--large-branches".equals(arg)) {
        largeBranches = true;
        idx++;
      } else if ("--large-ontologies".equals(arg)) {
        largeOntologies = true;
        idx++;
      } else if (arg.startsWith("--")) {
        throw new ImpactLimits.InvalidInputException("Unknown flag: " + arg);
      } else {
        break;
      }
    }
    if (largeOntologies && !largeBranches) {
      throw new ImpactLimits.InvalidInputException("--large-ontologies requires --large-branches");
    }
    if (args.length - idx < 2) {
      throw new ImpactLimits.InvalidInputException("Expected catalog and allowed acronyms");
    }
    String catalogPath = args[idx];
    Set<String> allowed = new HashSet<>(Arrays.asList(args).subList(idx + 1, args.length));
    return new WorkerCliArgs(largeBranches, largeOntologies, catalogPath, Set.copyOf(allowed));
  }

  record Request(JsonNode constraints, Map<String,String> before, @Nullable Map<String,String> after,
                 ConstraintEvaluator.RootPolicy policy, @Nullable List<String> probes, @Nullable List<List<String>> observations,
                 @Nullable String upgradePinsFor, @Nullable List<String> membershipOnly,
                 @Nullable LargeBranchOptions largeBranch) {}

  public static void main(String[] args) throws Exception {
    if (args.length > 0 && "--evidence-query".equals(args[0])) {
      System.exit(runEvidenceQuery(Arrays.copyOfRange(args, 1, args.length)));
      return;
    }
    if (args.length > 0 && "--companion-export".equals(args[0])) {
      System.exit(CompanionIndexExporter.runCli(Arrays.copyOfRange(args, 1, args.length)));
      return;
    }
    int result = runWorker(args, System.in, System.out, System.err);
    if (result != 0) System.exit(result);
  }

  static int runWorker(String[] args, InputStream input, PrintStream out, PrintStream errors) throws Exception {
    WorkerCliArgs cli;
    try {
      cli = parseWorkerArgs(args);
    } catch (ImpactLimits.ImpactException e) {
      errors.println("error: " + e.getMessage());
      return e.exitCode();
    }
    var mapper = ResearchJson.mapper();
    Set<String> allowed = cli.allowedAcronyms();
    ImpactLimits.CancellationToken cancellation = new ImpactLimits.CancellationToken();
    Path[] sessionCacheDir = new Path[1];
    ImpactWorkDatabase.SharedSourceCache[] sessionCache = new ImpactWorkDatabase.SharedSourceCache[1];
    int exitCode = 0;

    Thread shutdownHook = new Thread(() -> {
      cancellation.cancel();
      if (sessionCache[0] != null) sessionCache[0].close();
      LargeBranchImpactEngine.deleteRecursively(sessionCacheDir[0]);
    }, "cedar-research-replay-cleanup");
    Runtime.getRuntime().addShutdownHook(shutdownHook);

    try (var catalog = CatalogStore.openForRead(cli.catalogPath());
         var provider = new CatalogSnapshotProvider(catalog, allowed);
         var lines = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
      var engine = new ConstraintEvaluator(provider, 25000);
      var largeEngine = new LargeBranchImpactEngine(provider, allowed);
      for (String line; (line = lines.readLine()) != null;) {
        Request request = mapper.readValue(line, Request.class);
        if (request.largeBranch != null) {
          if (request.membershipOnly != null) {
            throw new IllegalArgumentException("Large-branch mode cannot be combined with membershipOnly");
          }
          LargeBranchOptions opts = request.largeBranch;
          ImpactLimits limits = resolveLimits(opts, cli.largeOntologies());
          if (sessionCache[0] == null) {
            sessionCacheDir[0] = Files.createTempDirectory(".cedar-replay-cache-");
            ResearchJson.setOwnerOnlyDir(sessionCacheDir[0]);
            sessionCache[0] = ImpactWorkDatabase.SharedSourceCache.create(
                sessionCacheDir[0].resolve("source_cache.sqlite"), limits.sqliteCacheKib());
          }
          var largeReq = new LargeBranchImpactEngine.Request(
              request.constraints,
              request.before,
              request.after,
              request.policy,
              request.probes == null ? List.of() : request.probes,
              request.observations,
              request.upgradePinsFor,
              opts.fingerprint,
              opts.scope,
              opts.corpus,
              opts.observationsFile == null ? null : Path.of(opts.observationsFile),
              opts.fieldKey,
              opts.evidenceDir == null ? null : Path.of(opts.evidenceDir),
              opts.exportPath == null ? null : Path.of(opts.exportPath),
              opts.publishCompanion != null ? opts.publishCompanion : opts.evidenceDir != null
          );
          LargeBranchImpactEngine.Outcome outcome = largeEngine.evaluate(largeReq, limits, cancellation, sessionCache[0]);
          Map<String, Object> response = new LinkedHashMap<>();
          response.put("status", outcome.status());
          response.put("mode", limits.mode());
          response.put("largeOntologies", limits.allowLargeOntologies());
          response.put("inlineMode", outcome.inlineMode());
          response.put("fingerprint", outcome.fingerprint());
          response.put("summary", outcome.summary());
          response.put("worker", LargeBranchImpactEngine.workerIdentity());
          if (outcome.manifest() != null) {
            response.put("manifestOutputs", outcome.manifest().get("outputs"));
          }
          response.put("elapsedMillis", outcome.elapsedMillis());
          response.put("peakTempBytes", outcome.peakTempBytes());
          response.put("cacheHits", sessionCache[0].hits());
          response.put("cacheMisses", sessionCache[0].misses());
          out.println(ResearchJson.toCompactJson(response));
          if (out.checkError()) throw new IOException("Result stream closed");
          continue;
        }
        if (request.membershipOnly != null) {
          if (request.upgradePinsFor != null || request.observations != null || request.probes != null || request.after == null)
            throw new IllegalArgumentException("Membership batches require two scenarios and no expansion options");
          Map<String,Object> page = new TreeMap<>();
          page.put("before", engine.project(request.constraints, request.before, request.policy, request.membershipOnly));
          page.put("after", engine.project(request.constraints, request.after, request.policy, request.membershipOnly));
          out.println(mapper.writeValueAsString(page));
          if (out.checkError()) throw new IOException("Result stream closed");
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
        out.println(mapper.writeValueAsString(result));
        if (out.checkError()) throw new IOException("Result stream closed");
      }
    } catch (ImpactLimits.ImpactException e) {
      errors.println("error: " + e.getMessage());
      exitCode = e.exitCode();
    } finally {
      try { Runtime.getRuntime().removeShutdownHook(shutdownHook); } catch (IllegalStateException ignored) { /* The JVM is already shutting down, so the hook runs anyway. */ }
      if (sessionCache[0] != null) sessionCache[0].close();
      LargeBranchImpactEngine.deleteRecursively(sessionCacheDir[0]);
    }
    return exitCode;
  }

  static ImpactLimits resolveLimits(LargeBranchOptions opts, boolean workerLargeOntologies) {
    if (Boolean.TRUE.equals(opts.largeOntologies) && !workerLargeOntologies) {
      throw new ImpactLimits.InvalidInputException(
          "Large-ontology mode requires launching the worker with --large-branches and --large-ontologies");
    }
    ImpactLimits limits = ImpactLimits.defaults();
    if (opts.maxMembers != null) limits = limits.withMaxMembers(opts.maxMembers);
    if (opts.maxPathDepth != null) limits = limits.withMaxPathDepth(opts.maxPathDepth);
    if (opts.maxTempBytes != null) limits = limits.withMaxTempBytes(opts.maxTempBytes);
    if (opts.timeoutMillis != null) limits = limits.withTimeoutMillis(opts.timeoutMillis);
    if (opts.sqliteCacheKib != null) limits = limits.withSqliteCacheKib(opts.sqliteCacheKib);
    if (opts.inlineMemberLimit != null) limits = limits.withInlineMemberLimit(opts.inlineMemberLimit);
    boolean allowLargeOntologies = opts.largeOntologies != null ? opts.largeOntologies : workerLargeOntologies;
    limits = limits.withAllowLargeOntologies(allowLargeOntologies);
    return limits;
  }

  static int runEvidenceQuery(String[] args) {
    if (args.length < 1) {
      System.err.println("error: expected evidence query subcommand (verify|summary|changes|explain|observations)");
      return 2;
    }
    String sub = args[0];
    try {
      Path evidenceDir = null;
      Path catalog = null;
      Path fieldMapFile = null;
      Path observationsFile = null;
      boolean verifyJsonl = false;
      String category = "all";
      String afterIri = null;
      String iri = null;
      String fieldKey = null;
      String state = null;
      int offset = 0;
      int limit = 50;

      for (int i = 1; i < args.length; i++) {
        switch (args[i]) {
          case "--evidence" -> evidenceDir = Path.of(requireArg(args, ++i, "--evidence"));
          case "--catalog" -> catalog = Path.of(requireArg(args, ++i, "--catalog"));
          case "--field-map" -> fieldMapFile = Path.of(requireArg(args, ++i, "--field-map"));
          case "--observations" -> observationsFile = Path.of(requireArg(args, ++i, "--observations"));
          case "--verify-jsonl" -> verifyJsonl = true;
          case "--category" -> category = requireArg(args, ++i, "--category");
          case "--after-iri" -> afterIri = requireArg(args, ++i, "--after-iri");
          case "--iri" -> iri = requireArg(args, ++i, "--iri");
          case "--field" -> fieldKey = requireArg(args, ++i, "--field");
          case "--state" -> state = requireArg(args, ++i, "--state");
          case "--offset" -> offset = Integer.parseInt(requireArg(args, ++i, "--offset"));
          case "--limit" -> limit = Integer.parseInt(requireArg(args, ++i, "--limit"));
          default -> throw new ImpactLimits.InvalidInputException("Unknown flag: " + args[i]);
        }
      }
      if ("batch-observations".equals(sub)) {
        if (fieldMapFile == null || observationsFile == null) {
          throw new ImpactLimits.InvalidInputException("--field-map and --observations are required");
        }
        JsonNode mapNode = ResearchJson.readTreeStrict(fieldMapFile);
        if (!mapNode.isObject()) {
          throw new ImpactLimits.InvalidInputException("--field-map must be a JSON object mapping fieldKey -> evidenceDir");
        }
        Map<String, Path> map = new LinkedHashMap<>();
        for (var e : mapNode.properties()) {
          if (!e.getValue().isTextual() || e.getValue().asText().isBlank()) {
            throw new ImpactLimits.InvalidInputException("Invalid evidenceDir path for field " + e.getKey());
          }
          map.put(e.getKey(), Path.of(e.getValue().asText()));
        }
        Map<String, Object> result = ImpactEvidenceReader.evaluateBatchObservations(map, observationsFile, catalog);
        System.out.println(ResearchJson.toCompactJson(result));
        return 0;
      }
      if (evidenceDir == null) throw new ImpactLimits.InvalidInputException("--evidence is required");

      switch (sub) {
        case "verify" -> {
          ImpactEvidenceReader.VerificationReport report = ImpactEvidenceReader.verify(evidenceDir, catalog, verifyJsonl);
          System.out.println(ResearchJson.toCompactJson(report));
          return report.valid() ? 0 : 5;
        }
        case "summary" -> {
          try (ImpactEvidenceReader reader = ImpactEvidenceReader.openVerified(evidenceDir, catalog)) {
            System.out.println(ResearchJson.toCompactJson(reader.summary()));
            return 0;
          }
        }
        case "changes" -> {
          try (ImpactEvidenceReader reader = ImpactEvidenceReader.openVerified(evidenceDir, catalog)) {
            System.out.println(ResearchJson.toCompactJson(reader.pageChanges(category, afterIri, offset, limit)));
            return 0;
          }
        }
        case "explain" -> {
          if (iri == null) throw new ImpactLimits.InvalidInputException("--iri is required");
          try (ImpactEvidenceReader reader = ImpactEvidenceReader.openVerified(evidenceDir, catalog)) {
            System.out.println(ResearchJson.toCompactJson(reader.explainTerm(iri)));
            return 0;
          }
        }
        case "observations" -> {
          try (ImpactEvidenceReader reader = ImpactEvidenceReader.openVerified(evidenceDir, catalog)) {
            System.out.println(ResearchJson.toCompactJson(reader.pageObservations(fieldKey, state, offset, limit)));
            return 0;
          }
        }
        default -> throw new ImpactLimits.InvalidInputException("Unknown evidence query subcommand: " + sub);
      }
    } catch (ImpactLimits.ImpactException e) {
      System.err.println("error: " + e.getMessage());
      return e.exitCode();
    } catch (NumberFormatException e) {
      System.err.println("error: invalid integer argument");
      return 2;
    } catch (Exception e) {
      System.err.println("error: " + e.getMessage());
      return 5;
    }
  }

  private static String requireArg(String[] args, int index, String flag) {
    if (index >= args.length) throw new ImpactLimits.InvalidInputException("Missing value for " + flag);
    return args[index];
  }
}
