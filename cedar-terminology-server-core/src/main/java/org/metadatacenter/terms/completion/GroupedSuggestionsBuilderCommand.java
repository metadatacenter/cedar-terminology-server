package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildResult;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionOptions;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionedBuildResult;
import org.metadatacenter.terms.search.VersionAwareSearchService;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Offline CLI command for building, validating, and atomically publishing a grouped completion
 * suggestions generation from a finite reviewed list of literal queries.
 *
 * <p>Runnable directly via {@code java -cp ... org.metadatacenter.terms.completion.GroupedSuggestionsBuilderCommand}
 * or through the shaded server jar's {@code build-suggestions} subcommand. Never writes to the
 * catalog, search index, or snapshots, and never starts a serving JVM.
 */
public final class GroupedSuggestionsBuilderCommand {

  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(SerializationFeature.INDENT_OUTPUT);

  private GroupedSuggestionsBuilderCommand() {}

  public static void main(String[] args) {
    int code = run(args, System.out, System.err);
    if (code != 0) {
      System.exit(code);
    }
  }

  public static int run(String[] args, PrintStream out, PrintStream err) {
    try {
      for (String arg : args) {
        if ("--help".equals(arg) || "-h".equals(arg)) {
          printUsage(out);
          return 0;
        }
      }
      ParsedInvocation invocation = parseInvocation(args);
      Map<String, Object> summary = new LinkedHashMap<>();
      BuildResult result;
      if (invocation.partitionOptions() == null) {
        result = GroupedSuggestionsBuilder.build(invocation.config());
      } else {
        PartitionedBuildResult partitioned = PartitionedSuggestionsBuilder.build(
            invocation.config(), invocation.partitionOptions());
        result = partitioned.buildResult();
        summary.put("partitioned", partitioned.metrics());
      }
      Map<String, Object> orderedSummary = new LinkedHashMap<>();
      orderedSummary.put("generationId", result.manifest().generationId());
      orderedSummary.put("contextDigest", result.manifest().servingContext().contextDigest());
      orderedSummary.put("artifactSha256", result.manifest().artifactSha256());
      orderedSummary.put("artifactBytes", result.manifest().artifactBytes());
      orderedSummary.put("servedReleaseCount", result.manifest().servingContext().servedReleaseCount());
      orderedSummary.put("counters", result.manifest().counters());
      if (summary.containsKey("partitioned")) {
        orderedSummary.put("partitioned", summary.get("partitioned"));
      }
      out.println(JSON.writeValueAsString(orderedSummary));
      return 0;
    } catch (IllegalArgumentException e) {
      err.println("Invalid arguments: " + e.getMessage());
      printUsage(err);
      return 2;
    } catch (Exception e) {
      err.println("Grouped suggestions build failed: " + e.getMessage());
      return 1;
    }
  }

  record ParsedInvocation(BuildConfig config, @Nullable PartitionOptions partitionOptions) {}

  static BuildConfig parseArgs(String[] args) {
    ParsedInvocation invocation = parseInvocation(args);
    if (invocation.partitionOptions() != null) {
      throw new IllegalArgumentException("Partitioned options require parseInvocation");
    }
    return invocation.config();
  }

  static ParsedInvocation parseInvocation(String[] args) {
    Path catalog = null;
    Path index = null;
    Set<String> allowed = new LinkedHashSet<>();
    Path queries = null;
    Path sortedQueries = null;
    Path output = null;

    boolean rankingEnabled = true;
    boolean defBeforePrior = false;
    double defBonus = VersionAwareSearchService.DEFAULT_DEFINITION_BONUS;
    double branchDefBonus = VersionAwareSearchService.DEFAULT_BRANCH_DEFINITION_BONUS;
    double branchBreadthBonus = VersionAwareSearchService.DEFAULT_BRANCH_BREADTH_BONUS;

    int maxInputs = BuildBounds.DEFAULT_MAX_INPUTS;
    int maxQueryLength = GroupedSuggestionsContract.MAX_QUERY_LENGTH;
    int maxMembersPerGroup = BuildBounds.DEFAULT_MAX_MEMBERS_PER_GROUP;
    int maxGroupBytes = BuildBounds.DEFAULT_MAX_GROUP_BYTES;
    int maxMembersPerQuery = BuildBounds.DEFAULT_MAX_TOTAL_MEMBERS_PER_QUERY;
    int maxQueryBytes = BuildBounds.DEFAULT_MAX_QUERY_BYTES;
    long maxTotalPayloadBytes = BuildBounds.DEFAULT_MAX_TOTAL_PAYLOAD_BYTES;
    long maxWorkMillis = BuildBounds.DEFAULT_MAX_WORK_MILLIS;

    boolean partitionedMode = false;
    boolean anyPartitionedSubOption = false;
    int partitions = 0;
    int partitionSize = 0;
    int workers = PartitionOptions.defaultWorkers();
    Path spillDir = null;
    long workingBytes = PartitionedSuggestionsConfig.DEFAULT_WORKING_BYTES;
    Long maxSpillBytes = null;
    boolean resume = false;
    boolean keepWork = false;
    boolean allowEquivalenceReuse = true;

    for (int i = 0; i < args.length; i++) {
      String flag = args[i];
      switch (flag) {
        case "--catalog" -> catalog = Path.of(requireValue(args, ++i, flag));
        case "--index" -> index = Path.of(requireValue(args, ++i, flag));
        case "--local-ontologies", "--local-roots-ontologies" -> addCsv(allowed, requireValue(args, ++i, flag));
        case "--queries" -> queries = Path.of(requireValue(args, ++i, flag));
        case "--sorted-queries" -> {
          sortedQueries = Path.of(requireValue(args, ++i, flag));
          anyPartitionedSubOption = true;
        }
        case "--output" -> output = Path.of(requireValue(args, ++i, flag));
        case "--ranking-enabled" -> rankingEnabled = parseBooleanStrict(requireValue(args, ++i, flag), flag);
        case "--ranking-definition-before-prior" ->
            defBeforePrior = parseBooleanStrict(requireValue(args, ++i, flag), flag);
        case "--ranking-definition-bonus" -> defBonus = Double.parseDouble(requireValue(args, ++i, flag));
        case "--ranking-branch-definition-bonus" -> branchDefBonus = Double.parseDouble(requireValue(args, ++i, flag));
        case "--ranking-branch-breadth-bonus" -> branchBreadthBonus = Double.parseDouble(requireValue(args, ++i, flag));
        case "--max-inputs" -> maxInputs = Integer.parseInt(requireValue(args, ++i, flag));
        case "--max-query-length" -> maxQueryLength = Integer.parseInt(requireValue(args, ++i, flag));
        case "--max-members-per-group" -> maxMembersPerGroup = Integer.parseInt(requireValue(args, ++i, flag));
        case "--max-group-bytes" -> maxGroupBytes = Integer.parseInt(requireValue(args, ++i, flag));
        case "--max-members-per-query" -> maxMembersPerQuery = Integer.parseInt(requireValue(args, ++i, flag));
        case "--max-query-bytes" -> maxQueryBytes = Integer.parseInt(requireValue(args, ++i, flag));
        case "--max-total-payload-bytes" -> maxTotalPayloadBytes = Long.parseLong(requireValue(args, ++i, flag));
        case "--max-work-ms" -> maxWorkMillis = Long.parseLong(requireValue(args, ++i, flag));
        case "--partitioned" -> partitionedMode = true;
        case "--partitions" -> {
          partitionedMode = true;
          partitions = Integer.parseInt(requireValue(args, ++i, flag));
          if (partitions < 1) {
            throw new IllegalArgumentException("--partitions must be >= 1");
          }
        }
        case "--partition-size" -> {
          partitionedMode = true;
          partitionSize = Integer.parseInt(requireValue(args, ++i, flag));
          if (partitionSize < 1) {
            throw new IllegalArgumentException("--partition-size must be >= 1");
          }
        }
        case "--workers" -> {
          workers = Integer.parseInt(requireValue(args, ++i, flag));
          anyPartitionedSubOption = true;
        }
        case "--spill-dir" -> {
          spillDir = Path.of(requireValue(args, ++i, flag));
          anyPartitionedSubOption = true;
        }
        case "--working-bytes" -> {
          workingBytes = Long.parseLong(requireValue(args, ++i, flag));
          anyPartitionedSubOption = true;
        }
        case "--max-spill-bytes" -> {
          maxSpillBytes = Long.parseLong(requireValue(args, ++i, flag));
          anyPartitionedSubOption = true;
        }
        case "--resume" -> {
          resume = true;
          anyPartitionedSubOption = true;
        }
        case "--keep-work" -> {
          keepWork = true;
          anyPartitionedSubOption = true;
        }
        case "--disable-equivalence-reuse" -> {
          allowEquivalenceReuse = false;
          anyPartitionedSubOption = true;
        }
        default -> throw new IllegalArgumentException("Unknown option: " + flag);
      }
    }

    if (anyPartitionedSubOption && !partitionedMode) {
      throw new IllegalArgumentException(
          "Partitioned options (--workers, --spill-dir, --working-bytes, --max-spill-bytes, --resume, "
              + "--sorted-queries, --keep-work, --disable-equivalence-reuse) require --partitioned, "
              + "--partitions <n>, or --partition-size <n>");
    }
    if (catalog == null) {
      throw new IllegalArgumentException("--catalog is required");
    }
    if (index == null) {
      throw new IllegalArgumentException("--index is required");
    }
    if (allowed.isEmpty()) {
      throw new IllegalArgumentException("--local-ontologies must name at least one authorized ontology");
    }
    if (queries != null && sortedQueries != null) {
      throw new IllegalArgumentException("Specify either --queries or --sorted-queries, not both");
    }
    Path effectiveQueries = sortedQueries != null ? sortedQueries : queries;
    if (effectiveQueries == null) {
      throw new IllegalArgumentException("--queries (or --sorted-queries in partitioned mode) is required");
    }
    if (output == null) {
      throw new IllegalArgumentException("--output is required");
    }

    RankingConfig rankingConfig = new RankingConfig(
        rankingEnabled, defBeforePrior, defBonus, branchDefBonus, branchBreadthBonus);
    BuildBounds bounds = new BuildBounds(
        maxInputs, maxQueryLength, maxMembersPerGroup, maxGroupBytes,
        maxMembersPerQuery, maxQueryBytes, maxTotalPayloadBytes, maxWorkMillis);
    BuildConfig buildConfig = BuildConfig.fromQueryFile(
        catalog, index, allowed, effectiveQueries, output, rankingConfig, bounds);
    if (!partitionedMode) {
      return new ParsedInvocation(buildConfig, null);
    }
    long effectiveMaxSpill = maxSpillBytes != null
        ? maxSpillBytes : PartitionOptions.defaultMaxSpillBytes(bounds);
    PartitionOptions partitionOptions = new PartitionOptions(
        partitions,
        partitionSize,
        workers,
        spillDir,
        workingBytes,
        effectiveMaxSpill,
        resume,
        sortedQueries != null,
        !keepWork,
        allowEquivalenceReuse);
    return new ParsedInvocation(buildConfig, partitionOptions);
  }

  private static String requireValue(String[] args, int index, String flag) {
    if (index >= args.length || args[index].isBlank()) {
      throw new IllegalArgumentException("Missing value for " + flag);
    }
    return args[index];
  }

  private static boolean parseBooleanStrict(String raw, String flag) {
    if ("true".equalsIgnoreCase(raw)) {
      return true;
    }
    if ("false".equalsIgnoreCase(raw)) {
      return false;
    }
    throw new IllegalArgumentException(flag + " must be true or false, got: " + raw);
  }

  private static void addCsv(Set<String> target, @Nullable String csv) {
    if (csv == null || csv.isBlank()) {
      return;
    }
    Arrays.stream(csv.split(","))
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .forEach(target::add);
  }

  private static void printUsage(PrintStream out) {
    out.println("""
        Usage: GroupedSuggestionsBuilderCommand \\
          --catalog <catalog.sqlite> \\
          --index <search-index.sqlite> \\
          --local-ontologies <A,B,...> \\
          [--local-roots-ontologies <C,D,...>] \\
          --queries <reviewed-queries.txt> | --sorted-queries <sorted-queries.txt> \\
          --output <dedicated-suggestions-dir> \\
          [--partitioned | --partitions <int> | --partition-size <int>] \\
          [--workers <int>] \\
          [--spill-dir <dedicated-work-dir>] \\
          [--working-bytes <long>] \\
          [--max-spill-bytes <long>] \\
          [--resume] \\
          [--keep-work] \\
          [--disable-equivalence-reuse] \\
          [--ranking-enabled true|false] \\
          [--ranking-definition-before-prior true|false] \\
          [--ranking-definition-bonus <double>] \\
          [--ranking-branch-definition-bonus <double>] \\
          [--ranking-branch-breadth-bonus <double>] \\
          [--max-inputs <int>] \\
          [--max-query-length <int>] \\
          [--max-members-per-group <int>] \\
          [--max-group-bytes <int>] \\
          [--max-members-per-query <int>] \\
          [--max-query-bytes <int>] \\
          [--max-total-payload-bytes <long>] \\
          [--max-work-ms <long>]""");
  }
}
