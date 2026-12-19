package org.metadatacenter.terms.store;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.ExpectedIdentity;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.ReleaseInspection;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Shared synthetic stores for the {@link SnapshotLabelIndexMaintenance} tests: snapshot files built
 * through {@link SnapshotStore}, a catalog that registers them, and small file-system helpers.
 */
final class SnapshotLabelIndexMaintenanceFixtures {

  static final String OBO = "http://purl.obolibrary.org/obo/";

  record Release(String acronym, String versionId, Path file, String relativePath) {
    Path companion() {
      return SnapshotLabelIndex.fileFor(file);
    }

    Path manifest() {
      return SnapshotLabelIndex.manifestFor(companion());
    }

    Path indexDir() {
      return Objects.requireNonNull(companion().getParent());
    }

    String sha() throws IOException {
      return SnapshotLabelIndex.hash(file);
    }

    ExpectedIdentity expected() throws IOException {
      return new ExpectedIdentity(sha(), null, null, null);
    }
  }

  interface Content {
    void fill(SnapshotStore db) throws SQLException;
  }

  private SnapshotLabelIndexMaintenanceFixtures() {}

  static Release snapshot(Path root, String acronym, String fileName, Content content)
      throws SQLException, IOException {
    Path rel = Path.of("snapshots", acronym, fileName);
    Path file = root.resolve(rel);
    Files.createDirectories(file.getParent());
    try (SnapshotStore db = SnapshotStore.openFile(file.toString())) {
      db.initSchema();
      content.fill(db);
      db.materialize();
      return new Release(acronym, db.normalizedContentHash(true), file, rel.toString().replace('\\', '/'));
    }
  }

  /** A small multi-name snapshot; {@code distinct} keeps sibling releases content-distinct. */
  static Release rich(Path root, String acronym, String fileName, boolean preferredOnly, String distinct)
      throws SQLException, IOException {
    return snapshot(root, acronym, fileName, db -> {
      db.addConcept(OBO + acronym + "_000100", "Disease");
      db.addConcept(OBO + acronym + "_000101", "Cardiovascular disease");
      db.addConcept(OBO + acronym + "_000102", "Myocardial infarction");
      db.addConcept(OBO + acronym + "_000103", "Blood cell disorder");
      db.addConcept("http://example.org/ont#C42", "Cellular assay");
      db.addConcept(OBO + acronym + "_9" + distinct, "Distinct " + distinct);
      db.addEdge(OBO + acronym + "_000101", OBO + acronym + "_000100", "rdfs:subClassOf");
      db.addEdge(OBO + acronym + "_000102", OBO + acronym + "_000101", "rdfs:subClassOf");
      db.addEdge(OBO + acronym + "_000103", OBO + acronym + "_000100", "rdfs:subClassOf");
      db.addEdge("http://example.org/ont#C42", OBO + acronym + "_000103", "rdfs:subClassOf");
      List<SnapshotStore.LabelRow> labels = new ArrayList<>();
      labels.add(new SnapshotStore.LabelRow(OBO + acronym + "_000100", "rdfs:label", "en", "Disease"));
      if (!preferredOnly) {
        labels.add(new SnapshotStore.LabelRow(OBO + acronym + "_000102", "oboInOwl:hasExactSynonym", "en", "Heart attack"));
        labels.add(new SnapshotStore.LabelRow("http://example.org/ont#C42", "skos:altLabel", "en", "Malignant neoplasm screen"));
      }
      db.addLabels(labels);
    });
  }

  static Path newCatalog(Path root) throws SQLException {
    Path catalogPath = root.resolve("catalog.sqlite");
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      c.initSchema();
    }
    return catalogPath;
  }

  static void register(Path catalogPath, Release rel, @Nullable Integer classCount,
      String rawHash, boolean latest) throws SQLException {
    try (CatalogStore c = CatalogStore.openFile(catalogPath.toString())) {
      if (!c.hasOntologySource(rel.acronym())) {
        c.upsertOntology(new CatalogStore.OntologyInfo(rel.acronym(), rel.acronym() + " Ontology", null, "OWL"));
        c.setOntologyIri(rel.acronym(),
            Objects.requireNonNull(OntologyIri.canonical(OBO + rel.acronym() + "_")), OBO + rel.acronym() + "_");
      }
      c.addSnapshot(
          new CatalogStore.SnapshotInfo(
              rel.versionId(), rel.acronym(), "1.0", "2024-01-01T00:00:00Z", "2024-01-02T00:00:00Z",
              "OWL", "subsumption", classCount, 5, rel.relativePath(), rawHash, "public"),
          new CatalogStore.SnapshotProvenance("bioportal", 1, "2024-01-01"));
      if (latest) {
        c.setTag(rel.acronym(), CatalogStore.TAG_LATEST, rel.versionId());
      }
    }
  }

  /** Registers a historical release that is eligible for repair. */
  static void registerHistorical(Path catalogPath, Release rel) throws SQLException {
    register(catalogPath, rel, 120_000, "raw-" + rel.versionId().substring(0, 8), false);
  }

  /** Adds a snapshot row whose stored file path is given verbatim. */
  static void addRow(Path catalogPath, String acronym, String versionId, String filePath) throws SQLException {
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + catalogPath);
         PreparedStatement ps = db.prepareStatement("""
             INSERT INTO snapshot (version_id, acronym, declared_version, released_at, ingested_at, format,
                                   hierarchy_status, class_count, edge_count, file_path, file_hash, license_tier)
             VALUES (?, ?, '1', '2024-01-01', '2024-01-01T00:00:00Z', 'OWL', 'subsumption', 120000, 1, ?, ?, 'public')
             """)) {
      ps.setString(1, versionId);
      ps.setString(2, acronym);
      ps.setString(3, filePath);
      ps.setString(4, "raw-" + versionId);
      ps.executeUpdate();
    }
  }

  static void setFilePath(Path catalogPath, Release rel, String filePath) throws SQLException {
    sql(catalogPath, "UPDATE snapshot SET file_path = '" + filePath.replace("'", "''")
        + "' WHERE acronym = '" + rel.acronym() + "' AND version_id = '" + rel.versionId() + "'");
  }

  static void sql(Path database, String... statements) throws SQLException {
    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + database);
         Statement s = db.createStatement()) {
      for (String statement : statements) {
        s.executeUpdate(statement);
      }
    }
  }

  static ReleaseInspection inspect(Path catalogPath, Release rel) throws IOException, SQLException {
    return inspect(catalogPath, rel, ExpectedIdentity.NONE);
  }

  static ReleaseInspection inspect(Path catalogPath, Release rel, ExpectedIdentity expected)
      throws IOException, SQLException {
    return SnapshotLabelIndexMaintenance.inspectRelease(catalogPath, rel.acronym(), rel.versionId(), expected)
        .releases().get(0);
  }

  /** Rewrites the manifest so it vouches for the current snapshot and companion bytes. */
  static void vouchFor(Release rel) throws IOException {
    Files.writeString(rel.manifest(),
        SnapshotLabelIndex.formatManifest(rel.sha(), SnapshotLabelIndex.hash(rel.companion())));
  }

  /** Replaces the companion with one built by {@code statements}, then vouches for it. */
  static void replaceCompanion(Release rel, String... statements) throws IOException, SQLException {
    Files.createDirectories(rel.indexDir());
    Files.deleteIfExists(rel.companion());
    sql(rel.companion(), statements);
    vouchFor(rel);
  }

  static void chmod(Path path, String permissions) throws IOException {
    Set<PosixFilePermission> perms = PosixFilePermissions.fromString(permissions);
    Files.setPosixFilePermissions(path, perms);
  }

  static Path stagingRunDirectory(Path indexDir) throws IOException {
    try (var entries = Files.list(indexDir)) {
      return entries.filter(p -> p.getFileName().toString().startsWith(".repair-run-"))
          .filter(Files::isDirectory)
          .findFirst()
          .orElseThrow(() -> new IOException("No staging run directory in " + indexDir));
    }
  }
}
