package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

/**
 * Read-only source ownership review for a fresh capture. The old namespace backfill could
 * assign one source's identity to another or overwrite a previously reviewed binding.
 * Output is evidence for assembling a new catalog, never permission to rewrite the input.
 */
public final class DeriveOntologyIriBackfill {
  private DeriveOntologyIriBackfill() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 1) throw new IllegalArgumentException("Expected catalog.sqlite [acronym...]");
    var only = Arrays.stream(args).skip(1).map(SourceKey::parse).toList();
    try (var catalog = CatalogStore.openForRead(args[0])) {
      var decisions = review(catalog).stream()
          .filter(d -> only.isEmpty() || only.contains(d.claim().key())).toList();
      System.out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(decisions));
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

  static SourceOwnership.Claim readClaim(CatalogStore catalog, CatalogStore.SnapshotInfo info)
      throws IOException, SQLException {
    var key = info.sourceKey();
    var event = catalog.ingestHistory(key.sourceSystem(), key.acronym()).stream()
        .filter(e -> "succeeded".equals(e.status()) && info.versionId().equals(e.versionId())
            && info.fileHash().equals(e.rawFileHash()) && e.rawFilePath() != null)
        .findFirst().orElseThrow(() -> new IOException("Missing retained submission for " + key));
    Path archive = Path.of(java.util.Objects.requireNonNull(event.rawFilePath()));
    if (!Files.isRegularFile(archive)) throw new IOException("Missing archive for " + key);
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
