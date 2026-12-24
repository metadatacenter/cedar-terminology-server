package org.metadatacenter.terms.ingest;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.TreeSet;

/** Build a separately identified review file. Never register it, infer a release or change a tag. */
public final class ParserErrorRepairJob {
  private ParserErrorRepairJob() {}

  record Result(String version, int removed, int rootsAdded) {}

  public static void main(String[] args) throws Exception {
    if (args.length != 4 || !args[1].startsWith("bioportal:")) {
      throw new IllegalArgumentException(
          "Usage: ParserErrorRepairJob CATALOG bioportal:ACRONYM CONTENT_ID NEW_FILE");
    }
    SourceKey key = SourceKey.parse(args[1]);
    Path catalog = Path.of(args[0]).toRealPath();
    try (var source = CatalogStore.openForRead(catalog.toString())) {
      var old = source.resolveVersion(key.sourceSystem(), key.acronym(), args[2]).orElseThrow();
      Path input = catalog.resolveSibling(old.requireFilePath()).toRealPath();
      Result result = prepare(input, old.versionId(), Path.of(args[3]).toAbsolutePath());
      System.out.printf("%s\t%s\t%s\tremoved=%d\trootsAdded=%d%n", args[1], old.versionId(),
          result.version(), result.removed(), result.rootsAdded());
    }
  }

  static Result prepare(Path input, String expected, Path output) throws Exception {
    if (Files.exists(output)) throw new IOException("Output already exists");
    Path temp = Files.createTempFile(output.toAbsolutePath().getParent(), ".parser-repair-", ".sqlite");
    try {
      // Work only on a quiescent, independently copied snapshot. Never open the input for writing.
      if (Files.exists(Path.of(input + "-wal")) || Files.exists(Path.of(input + "-journal"))) {
        throw new IOException("Snapshot has an active journal");
      }
      Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING);
      Result result;
      try (var copy = SnapshotStore.openFile(temp.toString())) {
        if (!expected.equals(copy.normalizedContentHash(true)) || !copy.damagedNotationMaps().isEmpty()) {
          throw new IOException("Snapshot identity or notation map mismatch");
        }
        copy.initSchema();
        var roots = new TreeSet<>(copy.roots());
        String codes = copy.computeNotationMapDigest();
        int removed = copy.removeParserErrors();
        if (removed == 0) throw new IOException("No OWLAPI error concepts");
        if (!codes.equals(copy.computeNotationMapDigest())) throw new IOException("Removal changes declared codes");
        var added = new TreeSet<>(copy.roots());
        added.removeAll(roots);
        copy.selectContentFormat(SnapshotStore.CURRENT_CONTENT_FORMAT);
        copy.setMeta("parser_error_repair_from", expected);
        result = new Result(copy.normalizedContentHash(true), removed, added.size());
      }
      Files.move(temp, output);
      return result;
    } finally {
      Files.deleteIfExists(temp);
    }
  }
}
