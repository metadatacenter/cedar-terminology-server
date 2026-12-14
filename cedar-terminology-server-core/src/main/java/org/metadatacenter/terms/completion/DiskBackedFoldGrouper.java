package org.metadatacenter.terms.completion;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SearchIndexStore.IndexedName;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded-memory, disk-backed label-fold grouper mirroring {@code SearchIndexStore.labelPagesSql}
 * fold aggregation and top-K selection.
 *
 * <p>Accepts per-term match records, spills sorted runs to private temporary files whenever memory
 * exceeds {@code workingBudgetBytes}, K-way merges runs by {@code (labelKey, termId)}, and
 * maintains bounded top-25 heaps for class and branch folds in exact SQLite fold rank order.
 */
final class DiskBackedFoldGrouper implements AutoCloseable {

  private static final int IO_BUFFER_BYTES = 16 * 1024;

  /** One matched term record ready for grouping by folded label key. */
  record MatchedTerm(
      String labelKey,
      long termId,
      String acronym,
      String iri,
      String prefLabel,
      boolean obsolete,
      boolean hasChildren,
      int descendantCount,
      @Nullable String definition,
      int termScore,
      int termMinLen,
      List<IndexedName> matchedNames) {}

  /** Exact SQLite class-fold sort key: {@code (score, obsolete, shortest, votes DESC, labelKey)}. */
  record ClassFoldKey(int score, int obsolete, int shortest, int votes, String labelKey)
      implements Comparable<ClassFoldKey> {
    @Override
    public int compareTo(ClassFoldKey o) {
      int c = Integer.compare(score, o.score);
      if (c != 0) return c;
      c = Integer.compare(obsolete, o.obsolete);
      if (c != 0) return c;
      c = Integer.compare(shortest, o.shortest);
      if (c != 0) return c;
      c = Integer.compare(o.votes, votes);
      if (c != 0) return c;
      return labelKey.compareTo(o.labelKey);
    }
  }

  /** Exact SQLite branch-fold sort key: {@code (score, breadth DESC, obsolete, votes DESC, labelKey)}. */
  record BranchFoldKey(int score, int breadth, int obsolete, int votes, String labelKey)
      implements Comparable<BranchFoldKey> {
    @Override
    public int compareTo(BranchFoldKey o) {
      int c = Integer.compare(score, o.score);
      if (c != 0) return c;
      c = Integer.compare(o.breadth, breadth);
      if (c != 0) return c;
      c = Integer.compare(obsolete, o.obsolete);
      if (c != 0) return c;
      c = Integer.compare(o.votes, votes);
      if (c != 0) return c;
      return labelKey.compareTo(o.labelKey);
    }
  }

  /** One winning folded group; retains either complete members or an exact oversized-group marker. */
  record FoldGroup(String labelKey, List<MatchedTerm> members, boolean exceededMemberLimit) {}

  /** Result of streaming aggregation into bounded top-K class and branch folds. */
  record Result(
      List<FoldGroup> classFolds,
      List<FoldGroup> branchFolds,
      long spillRunsWritten,
      long peakWorkingBytes) {}

  private static final Comparator<MatchedTerm> TERM_RUN_ORDER =
      Comparator.comparing(MatchedTerm::labelKey).thenComparingLong(MatchedTerm::termId);

  private final long workingBudgetBytes;
  private final int maxMembersPerGroup;
  private final Path spillDir;
  private final SpillBudget spillBudget;

  private final List<MatchedTerm> buffer = new ArrayList<>();
  private final List<Path> spillFiles = new ArrayList<>();
  private final List<Long> spillSizes = new ArrayList<>();
  private long bufferedBytes = 0L;
  private long peakWorkingBytes = 0L;
  private boolean closed = false;

  DiskBackedFoldGrouper(long workingBudgetBytes, int maxMembersPerGroup,
                        Path spillDir, SpillBudget spillBudget) {
    this.workingBudgetBytes = Math.max(16L * 1024L, workingBudgetBytes);
    this.maxMembersPerGroup = maxMembersPerGroup;
    this.spillDir = spillDir;
    this.spillBudget = spillBudget;
  }

  void add(MatchedTerm term) throws IOException {
    if (closed) {
      throw new IllegalStateException("DiskBackedFoldGrouper already closed");
    }
    buffer.add(term);
    bufferedBytes += estimateBytes(term);
    if (bufferedBytes > peakWorkingBytes) {
      peakWorkingBytes = bufferedBytes;
    }
    if (bufferedBytes >= workingBudgetBytes) {
      spillBuffer();
    }
  }

  Result finish(int depth, boolean countClassVotes, boolean countBranchVotes) throws IOException {
    if (closed) {
      throw new IllegalStateException("DiskBackedFoldGrouper already closed");
    }
    try {
      // Max-heaps (worst fold at head) so eviction stays O(log depth).
      PriorityQueue<ClassFoldEntry> topClasses = new PriorityQueue<>(
          depth + 1, (a, b) -> b.key.compareTo(a.key));
      PriorityQueue<BranchFoldEntry> topBranches = new PriorityQueue<>(
          depth + 1, (a, b) -> b.key.compareTo(a.key));

      if (spillFiles.isEmpty()) {
        if (!buffer.isEmpty()) {
          buffer.sort(TERM_RUN_ORDER);
          streamSortedInMemory(buffer, depth, countClassVotes, countBranchVotes, topClasses, topBranches);
        }
      } else {
        if (!buffer.isEmpty()) {
          spillBuffer();
        }
        streamSpilledRuns(depth, countClassVotes, countBranchVotes, topClasses, topBranches);
      }

      List<ClassFoldEntry> orderedClasses = new ArrayList<>(topClasses);
      orderedClasses.sort(Comparator.comparing(e -> e.key));
      List<FoldGroup> classFolds = new ArrayList<>(orderedClasses.size());
      for (ClassFoldEntry entry : orderedClasses) {
        classFolds.add(entry.group);
      }

      List<BranchFoldEntry> orderedBranches = new ArrayList<>(topBranches);
      orderedBranches.sort(Comparator.comparing(e -> e.key));
      List<FoldGroup> branchFolds = new ArrayList<>(orderedBranches.size());
      for (BranchFoldEntry entry : orderedBranches) {
        branchFolds.add(entry.group);
      }

      return new Result(List.copyOf(classFolds), List.copyOf(branchFolds), spillFiles.size(), peakWorkingBytes);
    } finally {
      close();
    }
  }

  private void streamSortedInMemory(List<MatchedTerm> sorted, int depth,
                                    boolean countClassVotes, boolean countBranchVotes,
                                    PriorityQueue<ClassFoldEntry> topClasses,
                                    PriorityQueue<BranchFoldEntry> topBranches) {
    int n = sorted.size();
    int i = 0;
    while (i < n) {
      String labelKey = sorted.get(i).labelKey();
      int j = i + 1;
      while (j < n && sorted.get(j).labelKey().equals(labelKey)) {
        j++;
      }
      acceptLabelGroup(labelKey, sorted.subList(i, j), depth, countClassVotes, countBranchVotes,
          topClasses, topBranches);
      i = j;
    }
  }

  private void streamSpilledRuns(int depth, boolean countClassVotes, boolean countBranchVotes,
                                 PriorityQueue<ClassFoldEntry> topClasses,
                                 PriorityQueue<BranchFoldEntry> topBranches) throws IOException {
    List<RunReader> readers = new ArrayList<>(spillFiles.size());
    try {
      PriorityQueue<RunReader> pq = new PriorityQueue<>(
          Comparator.comparing((RunReader r) -> Objects.requireNonNull(r.current), TERM_RUN_ORDER)
              .thenComparingInt(r -> r.index));
      for (int i = 0; i < spillFiles.size(); i++) {
        RunReader reader = new RunReader(i, spillFiles.get(i));
        readers.add(reader);
        if (reader.current != null) {
          pq.add(reader);
        }
      }
      String currentLabel = null;
      List<MatchedTerm> currentGroup = new ArrayList<>();
      boolean currentOversized = false;
      int classRank = Integer.MAX_VALUE;
      int classObsolete = 1;
      int shortest = Integer.MAX_VALUE;
      Set<String> classAcronyms = countClassVotes ? new HashSet<>() : null;

      List<MatchedTerm> branchGroup = new ArrayList<>();
      boolean branchOversized = false;
      int branchCount = 0;
      int branchRank = Integer.MAX_VALUE;
      int breadth = Integer.MIN_VALUE;
      int branchObsolete = 1;
      Set<String> branchAcronyms = countBranchVotes ? new HashSet<>() : null;

      while (!pq.isEmpty()) {
        RunReader reader = pq.poll();
        MatchedTerm term = reader.current;
        if (term == null) {
          continue;
        }
        if (currentLabel != null && !currentLabel.equals(term.labelKey())) {
          emitFold(currentLabel, classRank, classObsolete, shortest,
              classAcronyms == null ? 0 : classAcronyms.size(), currentGroup, currentOversized,
              branchCount, branchRank, breadth, branchObsolete,
              branchAcronyms == null ? 0 : branchAcronyms.size(), branchGroup, branchOversized,
              depth, topClasses, topBranches);
          currentGroup = new ArrayList<>();
          currentOversized = false;
          classRank = Integer.MAX_VALUE;
          classObsolete = 1;
          shortest = Integer.MAX_VALUE;
          if (classAcronyms != null) {
            classAcronyms.clear();
          }
          branchGroup = new ArrayList<>();
          branchOversized = false;
          branchCount = 0;
          branchRank = Integer.MAX_VALUE;
          breadth = Integer.MIN_VALUE;
          branchObsolete = 1;
          if (branchAcronyms != null) {
            branchAcronyms.clear();
          }
        }
        currentLabel = term.labelKey();
        if (term.termScore() < classRank) classRank = term.termScore();
        if (!term.obsolete()) classObsolete = 0;
        if (term.termMinLen() < shortest) shortest = term.termMinLen();
        if (classAcronyms != null) classAcronyms.add(term.acronym());
        if (!currentOversized) {
          if (currentGroup.size() >= maxMembersPerGroup) {
            currentOversized = true;
            currentGroup.clear();
          } else {
            currentGroup.add(term);
          }
        }
        if (term.hasChildren()) {
          branchCount++;
          if (term.termScore() < branchRank) branchRank = term.termScore();
          if (term.descendantCount() > breadth) breadth = term.descendantCount();
          if (!term.obsolete()) branchObsolete = 0;
          if (branchAcronyms != null) branchAcronyms.add(term.acronym());
          if (!branchOversized) {
            if (branchGroup.size() >= maxMembersPerGroup) {
              branchOversized = true;
              branchGroup.clear();
            } else {
              branchGroup.add(term);
            }
          }
        }
        if (reader.advance()) {
          pq.add(reader);
        }
      }
      if (currentLabel != null) {
        emitFold(currentLabel, classRank, classObsolete, shortest,
            classAcronyms == null ? 0 : classAcronyms.size(), currentGroup, currentOversized,
            branchCount, branchRank, breadth, branchObsolete,
            branchAcronyms == null ? 0 : branchAcronyms.size(), branchGroup, branchOversized,
            depth, topClasses, topBranches);
      }
    } finally {
      for (RunReader reader : readers) {
        try {
          reader.close();
        } catch (IOException ignored) {
          // Best-effort cleanup.
        }
      }
    }
  }

  private void acceptLabelGroup(String labelKey, List<MatchedTerm> terms, int depth,
                                boolean countClassVotes, boolean countBranchVotes,
                                PriorityQueue<ClassFoldEntry> topClasses,
                                PriorityQueue<BranchFoldEntry> topBranches) {
    int classRank = Integer.MAX_VALUE;
    int classObsolete = 1;
    int shortest = Integer.MAX_VALUE;
    Set<String> classAcronyms = countClassVotes ? new HashSet<>() : null;

    int branchCount = 0;
    int branchRank = Integer.MAX_VALUE;
    int breadth = Integer.MIN_VALUE;
    int branchObsolete = 1;
    Set<String> branchAcronyms = countBranchVotes ? new HashSet<>() : null;

    for (MatchedTerm t : terms) {
      if (t.termScore() < classRank) classRank = t.termScore();
      if (!t.obsolete()) classObsolete = 0;
      if (t.termMinLen() < shortest) shortest = t.termMinLen();
      if (classAcronyms != null) classAcronyms.add(t.acronym());
      if (t.hasChildren()) {
        branchCount++;
        if (t.termScore() < branchRank) branchRank = t.termScore();
        if (t.descendantCount() > breadth) breadth = t.descendantCount();
        if (!t.obsolete()) branchObsolete = 0;
        if (branchAcronyms != null) branchAcronyms.add(t.acronym());
      }
    }

    ClassFoldKey cKey = new ClassFoldKey(
        classRank, classObsolete, shortest, classAcronyms == null ? 0 : classAcronyms.size(), labelKey);
    ClassFoldEntry worstClass = topClasses.peek();
    if (topClasses.size() < depth || (worstClass != null && cKey.compareTo(worstClass.key) < 0)) {
      boolean oversized = terms.size() > maxMembersPerGroup;
      List<MatchedTerm> members = oversized ? List.of() : List.copyOf(terms);
      topClasses.add(new ClassFoldEntry(cKey, new FoldGroup(labelKey, members, oversized)));
      if (topClasses.size() > depth) {
        topClasses.poll();
      }
    }

    if (branchCount > 0) {
      BranchFoldKey bKey = new BranchFoldKey(
          branchRank, breadth, branchObsolete, branchAcronyms == null ? 0 : branchAcronyms.size(), labelKey);
      BranchFoldEntry worstBranch = topBranches.peek();
      if (topBranches.size() < depth || (worstBranch != null && bKey.compareTo(worstBranch.key) < 0)) {
        boolean oversized = branchCount > maxMembersPerGroup;
        List<MatchedTerm> branchMembers;
        if (oversized) {
          branchMembers = List.of();
        } else {
          List<MatchedTerm> filtered = new ArrayList<>(branchCount);
          for (MatchedTerm t : terms) {
            if (t.hasChildren()) {
              filtered.add(t);
            }
          }
          branchMembers = List.copyOf(filtered);
        }
        topBranches.add(new BranchFoldEntry(bKey, new FoldGroup(labelKey, branchMembers, oversized)));
        if (topBranches.size() > depth) {
          topBranches.poll();
        }
      }
    }
  }

  private void emitFold(String labelKey,
                        int classRank, int classObsolete, int shortest, int classVotes,
                        List<MatchedTerm> classMembers, boolean classOversized,
                        int branchCount, int branchRank, int breadth, int branchObsolete, int branchVotes,
                        List<MatchedTerm> branchMembers, boolean branchOversized,
                        int depth,
                        PriorityQueue<ClassFoldEntry> topClasses,
                        PriorityQueue<BranchFoldEntry> topBranches) {
    ClassFoldKey cKey = new ClassFoldKey(classRank, classObsolete, shortest, classVotes, labelKey);
    ClassFoldEntry worstClass = topClasses.peek();
    if (topClasses.size() < depth || (worstClass != null && cKey.compareTo(worstClass.key) < 0)) {
      topClasses.add(new ClassFoldEntry(cKey,
          new FoldGroup(labelKey, classOversized ? List.of() : List.copyOf(classMembers), classOversized)));
      if (topClasses.size() > depth) {
        topClasses.poll();
      }
    }
    if (branchCount > 0) {
      BranchFoldKey bKey = new BranchFoldKey(branchRank, breadth, branchObsolete, branchVotes, labelKey);
      BranchFoldEntry worstBranch = topBranches.peek();
      if (topBranches.size() < depth || (worstBranch != null && bKey.compareTo(worstBranch.key) < 0)) {
        topBranches.add(new BranchFoldEntry(bKey,
            new FoldGroup(labelKey, branchOversized ? List.of() : List.copyOf(branchMembers), branchOversized)));
        if (topBranches.size() > depth) {
          topBranches.poll();
        }
      }
    }
  }

  private void spillBuffer() throws IOException {
    if (buffer.isEmpty()) {
      return;
    }
    Files.createDirectories(spillDir);
    buffer.sort(TERM_RUN_ORDER);
    Path runFile = spillDir.resolve("fold-run-" + spillFiles.size() + "-" + UUID.randomUUID() + ".bin");
    try (DataOutputStream out = new DataOutputStream(
        new BufferedOutputStream(Files.newOutputStream(runFile,
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), IO_BUFFER_BYTES))) {
      for (MatchedTerm term : buffer) {
        writeTerm(out, term);
      }
      out.flush();
    }
    long size = Files.size(runFile);
    try {
      spillBudget.reserve(size, "fold-grouper-spill");
    } catch (IOException e) {
      Files.deleteIfExists(runFile);
      throw e;
    }
    spillFiles.add(runFile);
    spillSizes.add(size);
    buffer.clear();
    bufferedBytes = 0L;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    buffer.clear();
    bufferedBytes = 0L;
    for (int i = 0; i < spillFiles.size(); i++) {
      try {
        Files.deleteIfExists(spillFiles.get(i));
      } catch (IOException ignored) {
        // Best-effort cleanup of spill run.
      }
      spillBudget.release(spillSizes.get(i));
    }
    spillFiles.clear();
    spillSizes.clear();
  }

  private static void writeTerm(DataOutputStream out, MatchedTerm term) throws IOException {
    writeString(out, term.labelKey());
    out.writeLong(term.termId());
    writeString(out, term.acronym());
    writeString(out, term.iri());
    writeString(out, term.prefLabel());
    out.writeBoolean(term.obsolete());
    out.writeBoolean(term.hasChildren());
    out.writeInt(term.descendantCount());
    writeNullableString(out, term.definition());
    out.writeInt(term.termScore());
    out.writeInt(term.termMinLen());
    out.writeInt(term.matchedNames().size());
    for (IndexedName name : term.matchedNames()) {
      writeNullableString(out, name.property());
      writeNullableString(out, name.lang());
      writeString(out, name.value());
    }
  }

  private static @Nullable MatchedTerm readTerm(DataInputStream in) throws IOException {
    String labelKey = readStringOrEof(in);
    if (labelKey == null) {
      return null;
    }
    long termId = in.readLong();
    String acronym = readString(in);
    String iri = readString(in);
    String prefLabel = readString(in);
    boolean obsolete = in.readBoolean();
    boolean hasChildren = in.readBoolean();
    int descendantCount = in.readInt();
    String definition = readNullableString(in);
    int termScore = in.readInt();
    int termMinLen = in.readInt();
    int nameCount = in.readInt();
    List<IndexedName> names = new ArrayList<>(nameCount);
    for (int i = 0; i < nameCount; i++) {
      String prop = readNullableString(in);
      String lang = readNullableString(in);
      String val = readString(in);
      names.add(new IndexedName(prop == null ? "" : prop, lang, val));
    }
    return new MatchedTerm(labelKey, termId, acronym, iri, prefLabel, obsolete, hasChildren,
        descendantCount, definition, termScore, termMinLen, List.copyOf(names));
  }

  private static void writeString(DataOutputStream out, String value) throws IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static void writeNullableString(DataOutputStream out, @Nullable String value) throws IOException {
    if (value == null) {
      out.writeInt(-1);
    } else {
      writeString(out, value);
    }
  }

  private static @Nullable String readStringOrEof(DataInputStream in) throws IOException {
    int len;
    try {
      len = in.readInt();
    } catch (EOFException eof) {
      return null;
    }
    if (len < 0) {
      throw new IOException("Corrupt spill string length: " + len);
    }
    byte[] bytes = in.readNBytes(len);
    if (bytes.length != len) {
      throw new EOFException("Truncated spill string");
    }
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private static String readString(DataInputStream in) throws IOException {
    String s = readStringOrEof(in);
    if (s == null) {
      throw new EOFException("Unexpected EOF in fold spill run");
    }
    return s;
  }

  private static @Nullable String readNullableString(DataInputStream in) throws IOException {
    int len = in.readInt();
    if (len < 0) {
      return null;
    }
    byte[] bytes = in.readNBytes(len);
    if (bytes.length != len) {
      throw new EOFException("Truncated nullable spill string");
    }
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private static long estimateBytes(MatchedTerm term) {
    long total = 160L
        + term.labelKey().length() * 2L
        + term.acronym().length() * 2L
        + term.iri().length() * 2L
        + term.prefLabel().length() * 2L
        + (term.definition() == null ? 0L : term.definition().length() * 2L);
    for (IndexedName name : term.matchedNames()) {
      total += 64L
          + (name.property() == null ? 0L : name.property().length() * 2L)
          + (name.lang() == null ? 0L : name.lang().length() * 2L)
          + (name.value() == null ? 0L : name.value().length() * 2L);
    }
    return total;
  }

  private record ClassFoldEntry(ClassFoldKey key, FoldGroup group) {}

  private record BranchFoldEntry(BranchFoldKey key, FoldGroup group) {}

  private static final class RunReader implements AutoCloseable {
    final int index;
    private final DataInputStream in;
    @Nullable MatchedTerm current;

    RunReader(int index, Path file) throws IOException {
      this.index = index;
      this.in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), IO_BUFFER_BYTES));
      this.current = readTerm(in);
    }

    boolean advance() throws IOException {
      current = readTerm(in);
      return current != null;
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }
}
