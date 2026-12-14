package org.metadatacenter.terms.refresh;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.config.TerminologyPolicy.Ingestion;
import org.metadatacenter.terms.refresh.RefreshState.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Executes OWL extraction outside the server heap. No shell or credentials in process arguments. */
final class CandidateRunner {
  private final Path catalog;
  private final @Nullable Path index;
  private final Ingestion settings;
  private final String portal;
  private final String key;
  private final String epaKey;
  private final ReleaseProbe probe;

  CandidateRunner(Path catalog, @Nullable Path index, Ingestion settings, String portal, String key, String epaKey,
                  ReleaseProbe probe) {
    this.catalog = catalog;
    this.index = index;
    this.settings = settings;
    this.portal = portal;
    this.key = key;
    this.epaKey = epaKey;
    this.probe = probe;
  }

  synchronized Result stage(Source source, Result check, @Nullable Entry previous) throws Exception {
    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    if (!source.provider().equals("epa") && previous != null && previous.result().candidate() != null &&
        Objects.equals(check.upstream(),previous.result().upstream())) return previous.result();
    String url = source.provider().equals("bioportal") ? portal : Objects.toString(probe.publisher(source), "");
    try (var area = new StagingArea(root(), settings)) {
      String[] fields = run(source, check, "stage", url, source.format(), area).stripTrailing().split("\\t",-1);
      if (fields.length < 3 || !fields[0].matches("[a-f0-9]{64}")) throw new IOException("Invalid worker response");
      if (source.provider().equals("epa") && source.version().equals(fields[0]))
        return Result.of("Current", null);
      if (!Set.of("Ready", "Review").contains(fields[1])) throw new IOException("Unexpected stage status");
      area.retain();
      return new Result(fields[1], check.upstream(), fields[2].isEmpty() ? null : fields[2], fields[0],
          fields.length == 4 ? fields[3] : null);
    }
  }

  void activate(Source source, Result result, String id) throws Exception {
    if (index == null || !id.equals(result.approval()) || !"Ready".equals(result.status()))
      throw new IOException("Candidate or index unavailable");
    if (!source.provider().equals("epa")) {
      Result latest = probe.check(source);
      if (!latest.status().equals("Changed") || !Objects.equals(latest.upstream(), result.upstream()))
        throw new IOException("Release changed since review");
    }
    run(source,result,"activate",index.toAbsolutePath().toString(),id,null);
  }

  private Path root() {
    return catalog.resolveSibling(catalog.getFileName() + ".refresh").resolve("candidates");
  }

  private String run(Source source, Result check, String operation, String first, String second,
                     @Nullable StagingArea area) throws Exception {
    Path root = area == null ? root() : area.work;
    String cp = Files.readString(Path.of(settings.classpathFile())).trim();
    if (cp.isEmpty()) throw new IOException("Missing worker classpath");
    ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
        "-Xmx" + settings.heapMiB() + "m", "-cp", cp, "org.metadatacenter.terms.ingest.RefreshCandidate",
        catalog.toString(),root.toString(),source.acronym(),source.version(),source.provider(),
        Objects.toString(check.upstream(),""),operation,first,second);
    configureWorker(builder, source.provider(), area == null ? null : root);
    Path output = Files.createTempFile(root,"run-", ".txt");
    try {
      var process = builder.redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
      try {
        if (area != null) area.track(process);
        long started = System.nanoTime();
        while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
          if (System.nanoTime() - started >= TimeUnit.MINUTES.toNanos(settings.timeoutMinutes()))
            throw new java.util.concurrent.TimeoutException();
          if (area != null) area.check();
        }
        if (area != null) area.check();
        if (process.exitValue()!=0) throw new IOException("Candidate worker failed");
        return Files.readString(output);
      } finally {
        if (process.isAlive()) process.destroyForcibly().waitFor();
      }
    } finally {
      Files.deleteIfExists(output);
    }
  }

  /** Only the staging worker for a protected provider receives that provider's key. */
  void configureWorker(ProcessBuilder builder, String provider, @Nullable Path stagingRoot) {
    var environment = builder.environment();
    environment.clear();
    if (stagingRoot == null) return;
    builder.command().add(1, "-Djava.io.tmpdir=" + stagingRoot.toAbsolutePath());
    if (provider.equals("bioportal")) environment.put("CEDAR_BIOPORTAL_API_KEY", key);
    if (provider.equals("epa")) environment.put("CEDAR_COMP_TOX_API_KEY", epaKey);
  }
}
