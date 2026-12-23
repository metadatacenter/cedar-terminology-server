package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

/**
 * Read-only source ownership review for a fresh capture or an existing selection. The old namespace backfill could
 * assign one source's identity to another or overwrite a previously reviewed binding.
 * Output is evidence for assembling a new catalog, never permission to rewrite the input.
 */
public final class DeriveOntologyIriBackfill {
  private DeriveOntologyIriBackfill() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 1) {
      throw new IllegalArgumentException("Expected catalog.sqlite [--selected] [--output FILE] [source...]");
    }
    boolean selected = args.length > 1 && "--selected".equals(args[1]);
    int offset = selected ? 2 : 1;
    Path output = null;
    if (args.length > offset && "--output".equals(args[offset])) {
      if (args.length <= offset + 1) throw new IllegalArgumentException("Missing output file");
      output = Path.of(args[offset + 1]);
      offset += 2;
    }
    var only = Arrays.stream(args).skip(offset).map(SourceKey::parse).toList();
    try (var catalog = CatalogStore.openForRead(args[0])) {
      var decisions = (selected ? reviewSelection(catalog) : review(catalog)).stream()
          .filter(d -> only.isEmpty() || only.contains(d.claim().key())).toList();
      String json = new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(decisions);
      if (output == null) System.out.println(json);
      else Files.writeString(output, json + "\n", StandardOpenOption.CREATE_NEW);
    }
  }

  static List<SourceOwnership.Decision> review(CatalogStore catalog) throws SQLException, IOException {
    var claims = new ArrayList<SourceOwnership.Claim>();
    for (var source : catalog.listOntologies()) {
      var key = source.key();
      var rows = catalog.listSnapshots(key.sourceSystem(), key.acronym());
      if (rows.size() != 1 || catalog.resolveLatest(key.sourceSystem(), key.acronym()).isEmpty()) {
        throw new IOException("Expected one fresh, current release for " + key);
      }
      claims.add(readClaim(catalog, rows.get(0)));
    }
    return SourceOwnership.resolve(claims);
  }

  /** Audit one selected release per source, retaining refusals in the output. Unlike review(),
   * this mode accepts history and must never be used as permission to mutate the catalog. */
  static List<SourceOwnership.Decision> reviewSelection(CatalogStore catalog) throws SQLException, IOException {
    var claims = new ArrayList<SourceOwnership.Claim>();
    for (var source : catalog.listOntologies()) {
      SourceKey key = source.key();
      var chosen = catalog.resolveLatest(key.sourceSystem(), key.acronym());
      if (chosen.isEmpty()) continue;
      var info = chosen.get();
      // A legacy event can refer to the location before a store move. Resolve the exact content
      // beside the selected release, never by declared version, acronym alone or event order.
      Path snapshot = Path.of(info.requireFilePath());
      Path raw = IngestJob.findRawByHash(snapshot.resolveSibling("raw"), info.fileHash());
      if (raw == null || !Files.isRegularFile(snapshot)) {
        claims.add(new SourceOwnership.Claim(key, info.versionId(), info.fileHash(), null,
            raw == null ? "missingArchive" : "missingSnapshot"));
        continue;
      }
      try {
        claims.add(readVerified(info, raw));
      } catch (IOException rejected) {
        claims.add(new SourceOwnership.Claim(key, info.versionId(), info.fileHash(), null, "archiveRejected"));
      }
    }
    return SourceOwnership.resolve(claims);
  }

  static SourceOwnership.Claim readClaim(CatalogStore catalog, CatalogStore.SnapshotInfo info)
      throws IOException, SQLException {
    var key = info.sourceKey();
    var event = catalog.ingestHistory(key.sourceSystem(), key.acronym()).stream()
        .filter(e -> "succeeded".equals(e.status()) && info.versionId().equals(e.versionId())
            && info.fileHash().equals(e.rawFileHash()) && e.rawFilePath() != null)
        .findFirst().orElseThrow(() -> new IOException("Missing retained submission for " + key));
    Path archive = Path.of(java.util.Objects.requireNonNull(event.rawFilePath()));
    if (!Files.isRegularFile(archive)) throw new IOException("Missing archive for " + key);
    return readVerified(info, archive);
  }

  private static SourceOwnership.Claim readVerified(CatalogStore.SnapshotInfo info, Path archive)
      throws IOException, SQLException {
    var key = info.sourceKey();
    Path work = Files.createTempDirectory("source-declaration-");
    try (var snapshot = SnapshotStore.openForRead(info.requireFilePath())) {
      var raw = Files.copy(archive, work.resolve(archive.getFileName()));
      var doc = IngestJob.verifyRetainedArchive(raw, info.fileHash(), snapshot.getMeta("archive_master_file").orElse(null));
      var declaration = SourceDeclaration.read(doc.expanded(), info.format(), key.acronym());
      return new SourceOwnership.Claim(key, info.versionId(), info.fileHash(), declaration.iri(), declaration.issue());
    } finally {
      try (var files = Files.walk(work)) {
        for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
      }
    }
  }
}
