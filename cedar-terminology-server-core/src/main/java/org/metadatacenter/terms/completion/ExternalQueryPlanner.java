package org.metadatacenter.terms.completion;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.completion.GroupedSuggestionsContract.BuildBounds;
import org.metadatacenter.terms.completion.PartitionedJobManifest.PartitionDescriptor;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.CancellationSignal;
import org.metadatacenter.terms.completion.PartitionedSuggestionsConfig.PartitionOptions;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded-memory query normalizer, deduplicator, external sorter, sorted-stream validator, and
 * deterministic contiguous partition slicer.
 *
 * <p>Applies the exact normalization and validation rules of {@link GroupedSuggestionsBuilder}
 * ({@code trim()}, {@link GroupedSuggestionsRequestValidator#isValidCorpusQuery}, Java UTF-16
 * {@link String#compareTo} global ordering, and canonical {@code inputListSha256}) without keeping
 * all keys in heap when input exceeds {@code workingBytes}.
 */
final class ExternalQueryPlanner {

  private static final long MAX_UNSORTED_QUERY_FILE_BYTES = 64L * 1024L * 1024L;
  private static final int IO_BUFFER_BYTES = 16 * 1024;

  private ExternalQueryPlanner() {}

  /** Deterministic planning output written to private partition key files on disk. */
  record PlanSummary(
      int rawLines,
      int blankLines,
      int duplicateInputs,
      int excludedInvalid,
      int uniqueQueryCount,
      String inputListSha256,
      List<PartitionDescriptor> partitions,
      long externalSortSpillRuns,
      long peakWorkingBytes) {}

  /** Streaming reader over one binary length-prefixed UTF-8 partition key file. */
  static final class PartitionKeyStream implements AutoCloseable {
    private final DataInputStream in;
    private @Nullable String nextKey;

    PartitionKeyStream(Path keyFile) throws IOException {
      if (Files.isSymbolicLink(keyFile)) {
        throw new IOException("Refusing linked partition key file: " + keyFile);
      }
      this.in = new DataInputStream(new BufferedInputStream(Files.newInputStream(keyFile), IO_BUFFER_BYTES));
      this.nextKey = readNext(in);
    }

    boolean hasNext() {
      return nextKey != null;
    }

    @Nullable String peek() {
      return nextKey;
    }

    String next() throws IOException {
      String current = nextKey;
      if (current == null) {
        throw new EOFException("No more keys in partition stream");
      }
      nextKey = readNext(in);
      return current;
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }

  static PlanSummary plan(@Nullable Path queryListPath,
                          @Nullable Iterable<String> literalQueries,
                          BuildBounds bounds,
                          PartitionOptions options,
                          Path keysDir,
                          Path spillDir,
                          SpillBudget spillBudget,
                          CancellationSignal cancel,
                          long startedNanos) throws IOException {
    if ((queryListPath == null) == (literalQueries == null)) {
      throw new IllegalArgumentException("Supply exactly one of queryListPath or literalQueries");
    }
    if (queryListPath != null && !options.sortedInput() && Files.size(queryListPath) > MAX_UNSORTED_QUERY_FILE_BYTES) {
      throw new IllegalArgumentException("Reviewed query file exceeds 64 MiB");
    }
    if (Files.isSymbolicLink(keysDir) || Files.isSymbolicLink(spillDir)) {
      throw new IOException("Refusing linked keys or spill directory");
    }
    Files.createDirectories(keysDir);
    Path sortTempDir = Files.createDirectories(spillDir.resolve("sort-" + UUID.randomUUID()));
    try {
      if (options.sortedInput()) {
        return planSortedStream(queryListPath, literalQueries, bounds, options,
            keysDir, sortTempDir, spillBudget, cancel, startedNanos);
      }
      return planUnsorted(queryListPath, literalQueries, bounds, options,
          keysDir, sortTempDir, spillBudget, cancel, startedNanos);
    } finally {
      GroupedSuggestionsBuilder.deleteRecursivelyQuietly(sortTempDir);
    }
  }

  private static PlanSummary planSortedStream(@Nullable Path queryListPath,
                                              @Nullable Iterable<String> literalQueries,
                                              BuildBounds bounds,
                                              PartitionOptions options,
                                              Path keysDir,
                                              Path sortTempDir,
                                              SpillBudget spillBudget,
                                              CancellationSignal cancel,
                                              long startedNanos) throws IOException {
    int[] counters = new int[5]; // raw, blank, dup, invalid, unique
    MessageDigest inputMd = ServingContextFingerprint.sha256();
    Path mergedAll = sortTempDir.resolve("sorted-all.keys");
    long mergedBytes = 0L;
    long peakWorking = 0L;
    String[] prevValid = new String[1];

    try (DataOutputStream out = new DataOutputStream(
        new BufferedOutputStream(Files.newOutputStream(mergedAll,
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), IO_BUFFER_BYTES))) {
      LineConsumer consumer = line -> {
        checkBudget(cancel, bounds, startedNanos);
        counters[0]++;
        if (line == null || line.trim().isEmpty()) {
          counters[1]++;
          return;
        }
        String trimmed = line.trim();
        if (!GroupedSuggestionsRequestValidator.isValidCorpusQuery(trimmed, bounds.maxQueryLength())) {
          counters[3]++;
          return;
        }
        String prev = prevValid[0];
        if (prev != null) {
          int cmp = trimmed.compareTo(prev);
          if (cmp < 0) {
            throw new IllegalArgumentException(
                "Sorted query input is out of order at line " + counters[0]
                    + ": '" + trimmed + "' precedes '" + prev + "'");
          }
          if (cmp == 0) {
            counters[2]++;
            return;
          }
        }
        if (counters[4] >= bounds.maxInputs()) {
          throw new IllegalArgumentException(
              "Distinct valid queries exceed maxInputs bound (" + bounds.maxInputs() + ")");
        }
        prevValid[0] = trimmed;
        counters[4]++;
        ServingContextFingerprint.updateField(inputMd, trimmed);
        writeKey(out, trimmed);
      };
      streamLines(queryListPath, literalQueries, consumer);
      out.flush();
    }
    if (counters[4] == 0) {
      throw new IllegalArgumentException("Input query list contains no valid literal queries");
    }
    mergedBytes = Files.size(mergedAll);
    spillBudget.reserve(mergedBytes, "sorted-stream-buffer");
    peakWorking = Math.max(peakWorking, IO_BUFFER_BYTES * 2L);
    try {
      String inputListSha256 = ServingContextFingerprint.hex(inputMd);
      List<PartitionDescriptor> partitions = sliceIntoPartitions(
          mergedAll, counters[4], options, keysDir, spillBudget, cancel, bounds, startedNanos);
      return new PlanSummary(
          counters[0], counters[1], counters[2], counters[3], counters[4],
          inputListSha256, partitions, 0L, peakWorking);
    } finally {
      Files.deleteIfExists(mergedAll);
      spillBudget.release(mergedBytes);
    }
  }

  private static PlanSummary planUnsorted(@Nullable Path queryListPath,
                                          @Nullable Iterable<String> literalQueries,
                                          BuildBounds bounds,
                                          PartitionOptions options,
                                          Path keysDir,
                                          Path sortTempDir,
                                          SpillBudget spillBudget,
                                          CancellationSignal cancel,
                                          long startedNanos) throws IOException {
    // Keep external sort run buffer strictly within workingBytes.
    long runBudget = Math.max(32L * 1024L, options.workingBytes() / 2L);
    int[] counters = new int[4]; // raw, blank, dup, invalid
    long[] memBytes = new long[1];
    long[] peakWorking = new long[1];
    List<Path> spillRuns = new ArrayList<>();
    List<Long> spillRunSizes = new ArrayList<>();
    Set<String> buffer = new HashSet<>();

    try {
      LineConsumer consumer = line -> {
        checkBudget(cancel, bounds, startedNanos);
        counters[0]++;
        if (line == null || line.trim().isEmpty()) {
          counters[1]++;
          return;
        }
        String trimmed = line.trim();
        if (!GroupedSuggestionsRequestValidator.isValidCorpusQuery(trimmed, bounds.maxQueryLength())) {
          counters[3]++;
          return;
        }
        if (!buffer.add(trimmed)) {
          counters[2]++;
          return;
        }
        long entryBytes = estimateStringMemory(trimmed);
        memBytes[0] += entryBytes;
        if (memBytes[0] > peakWorking[0]) {
          peakWorking[0] = memBytes[0];
        }
        if (spillRuns.isEmpty() && buffer.size() > bounds.maxInputs()) {
          throw new IllegalArgumentException(
              "Distinct valid queries exceed maxInputs bound (" + bounds.maxInputs() + ")");
        }
        if (memBytes[0] >= runBudget) {
          Path runFile = writeSortedRun(buffer, sortTempDir, spillRuns.size(), spillBudget);
          spillRuns.add(runFile);
          spillRunSizes.add(Files.size(runFile));
          buffer.clear();
          memBytes[0] = 0L;
        }
      };
      streamLines(queryListPath, literalQueries, consumer);

      if (spillRuns.isEmpty()) {
        if (buffer.isEmpty()) {
          throw new IllegalArgumentException("Input query list contains no valid literal queries");
        }
        List<String> sorted = new ArrayList<>(buffer);
        buffer.clear();
        sorted.sort(Comparator.naturalOrder());
        MessageDigest inputMd = ServingContextFingerprint.sha256();
        for (String q : sorted) {
          ServingContextFingerprint.updateField(inputMd, q);
        }
        String inputListSha256 = ServingContextFingerprint.hex(inputMd);
        List<PartitionDescriptor> partitions = sliceMemoryListIntoPartitions(
            sorted, options, keysDir, spillBudget, cancel, bounds, startedNanos);
        return new PlanSummary(
            counters[0], counters[1], counters[2], counters[3], sorted.size(),
            inputListSha256, partitions, 0L, peakWorking[0]);
      }

      // Spill final partial run if non-empty, then k-way merge all sorted runs on disk.
      if (!buffer.isEmpty()) {
        Path runFile = writeSortedRun(buffer, sortTempDir, spillRuns.size(), spillBudget);
        spillRuns.add(runFile);
        spillRunSizes.add(Files.size(runFile));
        buffer.clear();
        memBytes[0] = 0L;
      }

      Path mergedAll = sortTempDir.resolve("merged-all.keys");
      long mergedBytes = 0L;
      int uniqueCount = 0;
      MessageDigest inputMd = ServingContextFingerprint.sha256();
      List<RunCursor> cursors = new ArrayList<>(spillRuns.size());
      try {
        PriorityQueue<RunCursor> pq = new PriorityQueue<>(
            Comparator.comparing((RunCursor c) -> Objects.requireNonNull(c.current)).thenComparingInt(c -> c.runIndex));
        for (int i = 0; i < spillRuns.size(); i++) {
          RunCursor cursor = new RunCursor(i, spillRuns.get(i));
          cursors.add(cursor);
          if (cursor.current != null) {
            pq.add(cursor);
          }
        }
        String prev = null;
        try (DataOutputStream out = new DataOutputStream(
            new BufferedOutputStream(Files.newOutputStream(mergedAll,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), IO_BUFFER_BYTES))) {
          while (!pq.isEmpty()) {
            checkBudget(cancel, bounds, startedNanos);
            RunCursor cursor = pq.poll();
            String q = cursor.current;
            if (q == null) {
              continue;
            }
            if (prev != null && q.equals(prev)) {
              counters[2]++;
            } else {
              if (uniqueCount >= bounds.maxInputs()) {
                throw new IllegalArgumentException(
                    "Distinct valid queries exceed maxInputs bound (" + bounds.maxInputs() + ")");
              }
              prev = q;
              uniqueCount++;
              ServingContextFingerprint.updateField(inputMd, q);
              writeKey(out, q);
            }
            if (cursor.advance()) {
              pq.add(cursor);
            }
          }
          out.flush();
        }
      } finally {
        for (RunCursor cursor : cursors) {
          closeQuietly(cursor);
        }
      }

      if (uniqueCount == 0) {
        throw new IllegalArgumentException("Input query list contains no valid literal queries");
      }
      mergedBytes = Files.size(mergedAll);
      spillBudget.reserve(mergedBytes, "merged-sorted-keys");

      // Release sort runs immediately before slicing partitions so peak disk stays tight.
      for (int i = 0; i < spillRuns.size(); i++) {
        Files.deleteIfExists(spillRuns.get(i));
        spillBudget.release(spillRunSizes.get(i));
      }
      spillRuns.clear();
      spillRunSizes.clear();

      try {
        String inputListSha256 = ServingContextFingerprint.hex(inputMd);
        List<PartitionDescriptor> partitions = sliceIntoPartitions(
            mergedAll, uniqueCount, options, keysDir, spillBudget, cancel, bounds, startedNanos);
        return new PlanSummary(
            counters[0], counters[1], counters[2], counters[3], uniqueCount,
            inputListSha256, partitions, cursors.size(), peakWorking[0]);
      } finally {
        Files.deleteIfExists(mergedAll);
        spillBudget.release(mergedBytes);
      }
    } finally {
      for (int i = 0; i < spillRuns.size(); i++) {
        Files.deleteIfExists(spillRuns.get(i));
        spillBudget.release(spillRunSizes.get(i));
      }
    }
  }

  private static Path writeSortedRun(Set<String> buffer, Path sortTempDir, int runIndex,
                                     SpillBudget spillBudget) throws IOException {
    List<String> sorted = new ArrayList<>(buffer);
    sorted.sort(Comparator.naturalOrder());
    Path runFile = sortTempDir.resolve(String.format(java.util.Locale.ROOT, "run-%05d.bin", runIndex));
    try (DataOutputStream out = new DataOutputStream(
        new BufferedOutputStream(Files.newOutputStream(runFile,
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), IO_BUFFER_BYTES))) {
      for (String q : sorted) {
        writeKey(out, q);
      }
      out.flush();
    }
    long size = Files.size(runFile);
    try {
      spillBudget.reserve(size, "external-sort-run-" + runIndex);
    } catch (IOException e) {
      Files.deleteIfExists(runFile);
      throw e;
    }
    return runFile;
  }

  private static int[] computePartitionSizes(int totalUnique, PartitionOptions options) {
    if (options.partitionSize() > 0) {
      int size = options.partitionSize();
      int count = (totalUnique + size - 1) / size;
      if (count > PartitionedSuggestionsConfig.MAX_PARTITIONS) {
        throw new IllegalArgumentException(
            "partitionSize=" + size + " over " + totalUnique + " queries produces " + count
                + " partitions, exceeding limit " + PartitionedSuggestionsConfig.MAX_PARTITIONS);
      }
      int[] sizes = new int[count];
      int remaining = totalUnique;
      for (int i = 0; i < count; i++) {
        int take = Math.min(size, remaining);
        sizes[i] = take;
        remaining -= take;
      }
      return sizes;
    }
    int count = Math.min(options.partitions(), totalUnique);
    int base = totalUnique / count;
    int rem = totalUnique % count;
    int[] sizes = new int[count];
    for (int i = 0; i < count; i++) {
      sizes[i] = base + (i < rem ? 1 : 0);
    }
    return sizes;
  }

  private static List<PartitionDescriptor> sliceMemoryListIntoPartitions(
      List<String> sorted, PartitionOptions options, Path keysDir,
      SpillBudget spillBudget, CancellationSignal cancel,
      BuildBounds bounds, long startedNanos) throws IOException {
    int[] sizes = computePartitionSizes(sorted.size(), options);
    List<PartitionDescriptor> descriptors = new ArrayList<>(sizes.length);
    int offset = 0;
    for (int p = 0; p < sizes.length; p++) {
      checkBudget(cancel, bounds, startedNanos);
      int len = sizes[p];
      String fileName = PartitionedJobManifest.partitionKeysFileName(p);
      Path keyFile = keysDir.resolve(fileName);
      if (Files.isSymbolicLink(keyFile)) {
        throw new IOException("Refusing linked partition key file: " + keyFile);
      }
      MessageDigest md = ServingContextFingerprint.sha256();
      String firstKey = sorted.get(offset);
      String lastKey = sorted.get(offset + len - 1);
      try (DataOutputStream out = new DataOutputStream(
          new BufferedOutputStream(Files.newOutputStream(keyFile,
              StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE),
              IO_BUFFER_BYTES))) {
        for (int i = 0; i < len; i++) {
          String q = sorted.get(offset + i);
          ServingContextFingerprint.updateField(md, q);
          writeKey(out, q);
        }
        out.flush();
      }
      spillBudget.reserve(Files.size(keyFile), fileName);
      descriptors.add(new PartitionDescriptor(
          p, offset, offset + len, len, firstKey, lastKey, fileName, ServingContextFingerprint.hex(md)));
      offset += len;
    }
    return List.copyOf(descriptors);
  }

  private static List<PartitionDescriptor> sliceIntoPartitions(
      Path mergedAll, int totalUnique, PartitionOptions options, Path keysDir,
      SpillBudget spillBudget, CancellationSignal cancel,
      BuildBounds bounds, long startedNanos) throws IOException {
    int[] sizes = computePartitionSizes(totalUnique, options);
    List<PartitionDescriptor> descriptors = new ArrayList<>(sizes.length);
    int offset = 0;
    try (PartitionKeyStream in = new PartitionKeyStream(mergedAll)) {
      for (int p = 0; p < sizes.length; p++) {
        checkBudget(cancel, bounds, startedNanos);
        int len = sizes[p];
        String fileName = PartitionedJobManifest.partitionKeysFileName(p);
        Path keyFile = keysDir.resolve(fileName);
        if (Files.isSymbolicLink(keyFile)) {
          throw new IOException("Refusing linked partition key file: " + keyFile);
        }
        MessageDigest md = ServingContextFingerprint.sha256();
        String firstKey = null;
        String lastKey = null;
        try (DataOutputStream out = new DataOutputStream(
            new BufferedOutputStream(Files.newOutputStream(keyFile,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE),
                IO_BUFFER_BYTES))) {
          for (int i = 0; i < len; i++) {
            String q = in.next();
            if (firstKey == null) {
              firstKey = q;
            }
            lastKey = q;
            ServingContextFingerprint.updateField(md, q);
            writeKey(out, q);
          }
          out.flush();
        }
        spillBudget.reserve(Files.size(keyFile), fileName);
        if (firstKey == null || lastKey == null) {
          throw new IOException("Partition " + p + " produced no keys");
        }
        descriptors.add(new PartitionDescriptor(
            p, offset, offset + len, len, firstKey, lastKey, fileName, ServingContextFingerprint.hex(md)));
        offset += len;
      }
    }
    return List.copyOf(descriptors);
  }

  private static void streamLines(@Nullable Path queryListPath,
                                  @Nullable Iterable<String> literalQueries,
                                  LineConsumer consumer) throws IOException {
    if (queryListPath != null) {
      try (BufferedReader reader = Files.newBufferedReader(queryListPath, StandardCharsets.UTF_8)) {
        String line;
        while ((line = reader.readLine()) != null) {
          consumer.accept(line);
        }
      }
    } else if (literalQueries != null) {
      for (String line : literalQueries) {
        consumer.accept(line);
      }
    }
  }

  private static void writeKey(DataOutputStream out, String key) throws IOException {
    byte[] utf8 = key.getBytes(StandardCharsets.UTF_8);
    out.writeInt(utf8.length);
    out.write(utf8);
  }

  static @Nullable String readNext(DataInputStream in) throws IOException {
    int len;
    try {
      len = in.readInt();
    } catch (EOFException eof) {
      return null;
    }
    if (len < 0 || len > 1024 * 1024) {
      throw new IOException("Corrupt key record length: " + len);
    }
    byte[] bytes = in.readNBytes(len);
    if (bytes.length != len) {
      throw new EOFException("Truncated key record");
    }
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private static long estimateStringMemory(String s) {
    return 64L + (long) s.length() * 2L;
  }

  static void checkBudget(CancellationSignal cancel, BuildBounds bounds, long startedNanos) throws IOException {
    if (cancel.isCancelled()) {
      String reason = cancel.reason();
      throw new IOException(reason == null ? "Partitioned build cancelled" : "Partitioned build cancelled: " + reason);
    }
    if (bounds.maxWorkMillis() > 0) {
      long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L;
      if (elapsedMs > bounds.maxWorkMillis()) {
        throw new IOException("Build exceeded maxWorkMillis budget (" + bounds.maxWorkMillis() + " ms)");
      }
    }
  }

  @FunctionalInterface
  private interface LineConsumer {
    void accept(@Nullable String line) throws IOException;
  }

  private static final class RunCursor implements AutoCloseable {
    final int runIndex;
    private final DataInputStream in;
    @Nullable String current;

    RunCursor(int runIndex, Path runFile) throws IOException {
      this.runIndex = runIndex;
      this.in = new DataInputStream(new BufferedInputStream(Files.newInputStream(runFile), IO_BUFFER_BYTES));
      this.current = readNext(in);
    }

    boolean advance() throws IOException {
      current = readNext(in);
      return current != null;
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }

  private static void closeQuietly(AutoCloseable closeable) {
    try {
      closeable.close();
    } catch (Exception ignored) {
      // Best-effort cleanup of run cursor.
    }
  }
}
