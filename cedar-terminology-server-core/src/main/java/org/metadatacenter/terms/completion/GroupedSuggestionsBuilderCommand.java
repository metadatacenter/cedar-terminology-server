package org.metadatacenter.terms.completion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildConfig;
import org.metadatacenter.terms.completion.GroupedSuggestionsBuilder.BuildResult;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.RankingConfig;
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
      BuildConfig config = parseArgs(args);
      BuildResult result = GroupedSuggestionsBuilder.build(config);
      Map<String, Object> summary = new LinkedHashMap<>();
      summary.put("generationId", result.manifest().generationId());
      summary.put("contextDigest", result.manifest().servingContext().contextDigest());
      summary.put("artifactSha256", result.manifest().artifactSha256());
      summary.put("artifactBytes", result.manifest().artifactBytes());
      summary.put("servedReleaseCount", result.manifest().servingContext().servedReleaseCount());
      summary.put("counters", result.manifest().counters());
      out.println(JSON.writeValueAsString(summary));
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

  static BuildConfig parseArgs(String[] args) {
    Path catalog = null;
    Path index = null;
    Set<String> allowed = new LinkedHashSet<>();
    Path queries = null;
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

    for (int i = 0; i < args.length; i++) {
      String flag = args[i];
      switch (flag) {
        case "--catalog" -> catalog = Path.of(requireValue(args, ++i, flag));
        case "--index" -> index = Path.of(requireValue(args, ++i, flag));
        case "--local-ontologies", "--local-roots-ontologies" -> addCsv(allowed, requireValue(args, ++i, flag));
        case "--queries" -> queries = Path.of(requireValue(args, ++i, flag));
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
        default -> throw new IllegalArgumentException("Unknown option: " + flag);
      }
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
    if (queries == null) {
      throw new IllegalArgumentException("--queries is required");
    }
    if (output == null) {
      throw new IllegalArgumentException("--output is required");
    }

    RankingConfig rankingConfig = new RankingConfig(
        rankingEnabled, defBeforePrior, defBonus, branchDefBonus, branchBreadthBonus);
    BuildBounds bounds = new BuildBounds(
        maxInputs, maxQueryLength, maxMembersPerGroup, maxGroupBytes,
        maxMembersPerQuery, maxQueryBytes, maxTotalPayloadBytes, maxWorkMillis);
    return BuildConfig.fromQueryFile(catalog, index, allowed, queries, output, rankingConfig, bounds);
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
          --queries <reviewed-queries.txt> \\
          --output <dedicated-suggestions-dir> \\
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
