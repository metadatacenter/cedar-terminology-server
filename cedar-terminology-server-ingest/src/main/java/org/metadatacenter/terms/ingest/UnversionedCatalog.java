package org.metadatacenter.terms.ingest;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.TagHistory;
import org.metadatacenter.terms.store.UnversionedSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Properties;

/**
 * Offline installer for a disposable serving copy. An incomplete copy must be discarded.
 * The private review manifest binds both input bytes and extracted content to the approved key.
 * A release ID is used internally by the store and index only.
 */
public final class UnversionedCatalog {
  private UnversionedCatalog() {}

  private record Input(String acronym, String name, int concepts, int edges, String backend, String format) {}
  private static final List<Input> INPUTS = List.of(
      new Input("GAZ", "Gazetteer", 668838, 10102, "obofoundry", "OWL"),
      new Input("HHEARVS", "HHEAR Value Sets", 10430, 10410, "bioportal", "SKOS"));

  public static void main(String[] args) throws Exception {
    if (args.length != 3 || !"--offline-copy".equals(args[0])) {
      throw new IllegalArgumentException("Usage: --offline-copy <offline store directory> <reviewed.properties>");
    }
    Path root = Path.of(args[1]).toRealPath();
    Path manifest = Path.of(args[2]).toRealPath();
    Properties review = new Properties();
    try (var stream = Files.newInputStream(manifest)) { review.load(stream); }
    for (String name : List.of("catalog.sqlite", "search-index.sqlite")) {
      Path path = root.resolve(name);
      if (Files.isSymbolicLink(path) || Files.exists(root.resolve(name + "-wal")))
        throw new IllegalArgumentException("Expected an offline, checkpointed store");
    }
    if (Files.exists(root.resolve("catalog.sqlite")) != Files.exists(root.resolve("search-index.sqlite")))
      throw new IllegalArgumentException("Supply a matching catalog and index or an empty directory");
    String system = UnversionedSource.SYSTEM;
    Path directory = root.resolve("snapshots").resolve(system);
    if (Files.isSymbolicLink(root.resolve("snapshots")) || Files.exists(directory))
      throw new IllegalArgumentException("Expected a new distribution directory");
    Files.createDirectories(directory);
    for (Input input : INPUTS) {
      String name = input.acronym();
      String raw = review.getProperty(name + ".raw", "");
      String content = review.getProperty(name + ".content", "");
      if (!raw.matches("[a-f0-9]{64}") || !content.matches("[a-f0-9]{64}"))
        throw new IllegalArgumentException("Invalid receipt for " + name);
      Path source = manifest.resolveSibling(review.getProperty(name + ".file")).toRealPath();
      if (!Files.isRegularFile(source) || Files.exists(source.resolveSibling(source.getFileName() + "-wal")))
        throw new IllegalArgumentException("Expected an offline snapshot for " + name);
      Path file = Files.createDirectory(directory.resolve(name)).resolve(content + ".sqlite");
      Files.copy(source, file);
      var digest = java.security.MessageDigest.getInstance("SHA-256");
      try (var stream = new java.security.DigestInputStream(Files.newInputStream(file), digest)) {
        stream.transferTo(java.io.OutputStream.nullOutputStream());
      }
      if (!java.util.HexFormat.of().formatHex(digest.digest()).equals(review.getProperty(name + ".sqliteSha256")))
        throw new IllegalArgumentException("Snapshot bytes differ from the reviewed file for " + name);
      try (SnapshotStore store = SnapshotStore.openFile(file.toString())) {
        if (store.conceptCount() != input.concepts()
            || !store.getMeta("labels_backfilled").orElse("").equals("1:" + raw)
            || !store.getMeta("content_hash_format").orElse("").equals("CEDAR-content-v2")
            || !store.normalizedContentHash(true).equals(content)
            || store.allEdges().size() != input.edges())
          throw new IllegalArgumentException("Reviewed extraction does not match " + name);
        // These claims describe the upstream document, not this limited distribution.
        store.deleteMeta("ontology_iri");
        store.deleteMeta("resource_presentation_v1");
      }
    }
    try (CatalogStore catalog = CatalogStore.openFile(root.resolve("catalog.sqlite").toString());
         SearchIndexStore index = SearchIndexStore.openFile(root.resolve("search-index.sqlite").toString())) {
      catalog.initSchema();
      index.initSchema();
      SearchIndexJob job = new SearchIndexJob(catalog, index);
      for (Input input : INPUTS) {
        String name = input.acronym();
        if (catalog.resolveLatest(system, name).isPresent() || catalog.resolveLatest("bioportal", name).isPresent()
            || index.indexedVersion(system, name).isPresent())
          throw new IllegalStateException("Review existing selection before enabling " + name);
        String id = review.getProperty(name + ".content");
        Path file = directory.resolve(name).resolve(id + ".sqlite");
        catalog.upsertOntology(new CatalogStore.OntologyInfo(system, name, input.name(), null, input.format()));
        if (!catalog.addSnapshot(new CatalogStore.SnapshotInfo(id, name, null, null, Instant.now().toString(),
            input.format(), "subsumption", input.concepts(), input.edges(), root.relativize(file).toString(),
            review.getProperty(name + ".raw"), "public", system),
            new CatalogStore.SnapshotProvenance(input.backend(), null, null)))
          throw new IllegalStateException("Existing snapshot for " + name);
        catalog.setTag(system, name, CatalogStore.TAG_LATEST, id, TagHistory.Reason.UNVERSIONED_INSTALL);
        var outcome = job.indexOntology(SourceKey.of(system, name), true, 0);
        if (!outcome.indexed() || outcome.terms() != input.concepts()
            || !index.indexedVersion(system, name).orElse("").equals(id))
          throw new IllegalStateException("Incomplete index for " + name);
        System.out.println(name + " " + outcome.terms() + " terms. " + UnversionedSource.warning(name));
      }
    }
  }
}
