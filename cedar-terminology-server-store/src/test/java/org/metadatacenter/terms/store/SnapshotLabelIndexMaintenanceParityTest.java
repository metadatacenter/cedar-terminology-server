package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.IndexStatus;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.ParityReport;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.RepairHooks;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenance.RepairResult;
import org.metadatacenter.terms.store.SnapshotLabelIndexMaintenanceFixtures.Release;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.terms.store.SnapshotLabelIndexMaintenanceFixtures.*;

/**
 * The ordered search parity proof that {@link SnapshotLabelIndexMaintenance} runs on a staged
 * companion before publication: the probes it samples from unusual snapshots, and the mismatches it
 * reports when the staged postings omit a concept.
 */
class SnapshotLabelIndexMaintenanceParityTest {

  private static final String EX = "http://ex.org/";

  /** Replaces the staged candidate with standard postings for every concept except {@code omittedIri}. */
  private static RepairHooks omitPosting(Release rel, String omittedIri) {
    return new RepairHooks() {
      @Override
      public void afterStagingBuilt(Path stagingFile, Path stagingManifest) throws IOException {
        try {
          Files.delete(stagingFile);
          try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + stagingFile);
               Statement s = db.createStatement()) {
            SnapshotLabelIndex.attachReadOnly(db, rel.file(), "snapshot");
            s.executeUpdate("CREATE VIRTUAL TABLE label_trigram USING fts5("
                + "body, tokenize='trigram', content='', detail=none, columnsize=0)");
            try (PreparedStatement ps = db.prepareStatement("""
                INSERT INTO label_trigram(rowid, body)
                SELECT c.id, c.iri || char(10) || ifnull(c.pref_label, '') FROM snapshot.concept c
                WHERE c.iri <> ?""")) {
              ps.setString(1, omittedIri);
              ps.executeUpdate();
            }
          }
        } catch (SQLException e) {
          throw new IOException(e);
        }
        Files.writeString(stagingManifest,
            SnapshotLabelIndex.formatManifest(rel.sha(), SnapshotLabelIndex.hash(stagingFile)));
      }
    };
  }

  private static ParityReport failedParity(Path catalog, Release rel, String omittedIri) throws Exception {
    RepairResult result = SnapshotLabelIndexMaintenance.repairRelease(
        catalog, rel.acronym(), rel.versionId(), rel.expected(), true, false, omitPosting(rel, omittedIri));
    assertEquals("parity_mismatch", result.outcome(), result.detail());
    assertEquals(SnapshotLabelIndexMaintenance.EXIT_REPAIR_FAILED, result.exitCode());
    assertFalse(Files.exists(rel.companion()));
    return Objects.requireNonNull(result.parity());
  }

  private static RepairResult repair(Path catalog, Release rel) throws Exception {
    return SnapshotLabelIndexMaintenance.repairRelease(
        catalog, rel.acronym(), rel.versionId(), rel.expected(), true, false);
  }

  @Test
  void reportsAClassWindowMismatchWhenAProbedConceptHasNoPostings(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = rich(dir, "PCLS", "v1.sqlite", false, "1");
    registerHistorical(catalog, rel);

    ParityReport parity = failedParity(catalog, rel, "http://example.org/ont#C42");
    assertFalse(parity.passed());
    assertEquals("Ordered class window mismatch on probe #1", parity.failureReason());
    assertEquals(1, parity.classWindowChecks());
  }

  @Test
  void reportsABranchWindowMismatchBeyondTheClassWindow(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = snapshot(dir, "PBR", "v1.sqlite", db -> {
      db.addConcept(EX + "a", "Alpha");
      for (int i = 0; i < 30; i++) {
        db.addConcept(EX + String.format("b%02d", i), String.format("Alpha b%02d", i));
      }
      db.addConcept(EX + "c", "Alpha branch with a much longer label");
      db.addConcept(EX + "d", "Child");
      db.addEdge(EX + "d", EX + "c", "rdfs:subClassOf");
    });
    registerHistorical(catalog, rel);

    ParityReport parity = failedParity(catalog, rel, EX + "c");
    assertEquals("Ordered branch window mismatch on probe #1", parity.failureReason());
    assertEquals(0, parity.prefixChecks());
  }

  @Test
  void reportsAPrefixMismatchForAConceptRankedOutsideBothWindows(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = snapshot(dir, "PPRE", "v1.sqlite", db -> {
      db.addConcept(EX + "a", "Alpha");
      for (int i = 0; i < 30; i++) {
        db.addConcept(EX + String.format("b%02d", i), String.format("x alpha %02d", i));
      }
      db.addConcept(EX + "p", "Alphabet");
    });
    registerHistorical(catalog, rel);

    ParityReport parity = failedParity(catalog, rel, EX + "p");
    assertEquals("Ordered prefix search mismatch on probe #1", parity.failureReason());
    assertEquals(1, parity.prefixChecks());
  }

  @Test
  void repairsATinySnapshotWhoseProbesAreTooShortForTrigrams(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = snapshot(dir, "TINY", "v1.sqlite", db -> {
      db.addConcept("urn:aa", "Ab");
      db.addConcept("urn:ab", " ");
      db.addLabels(List.of(
          new SnapshotStore.LabelRow("urn:aa", "skos:altLabel", "en", " "),
          new SnapshotStore.LabelRow("urn:aa", "skos:altLabel", "en", "zz")));
    });
    registerHistorical(catalog, rel);

    RepairResult result = repair(catalog, rel);
    assertEquals("repaired", result.outcome(), result.detail());
    ParityReport parity = Objects.requireNonNull(result.parity());
    assertEquals(6, parity.queriesChecked());
    assertEquals(0, parity.trigramActiveProbes());
    assertEquals(2, parity.identifierProbes());
    assertEquals(1, parity.synonymProbes());
    assertEquals(IndexStatus.HEALTHY_COMPANION, inspect(catalog, rel).status());
  }

  @Test
  void samplesProbesFromBlankDuplicateAndOddlyShapedIdentifiers(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = snapshot(dir, "ODD", "v1.sqlite", db -> {
      db.addConcept("urn:nolabel", null);
      db.addConcept("urn:ab", " ");
      db.addConcept(" ", "ODD:1");
      db.addConcept(EX + "ODD_1", "Oxa yz");
      db.addConcept(EX + "sp/ ", "Space local");
      db.addConcept(EX + "z/", "Zed ending");
      db.addConcept(EX + "plain", "Plain text");
      db.addEdge(EX + "plain", EX + "z/", "rdfs:subClassOf");
      List<SnapshotStore.LabelRow> labels = new ArrayList<>();
      for (String synonym : List.of(" ", "AB", "Oxa yz", "é", "Synaa", "Synab", "Synac", "Synad", "Synae", "Synag")) {
        labels.add(new SnapshotStore.LabelRow(EX + "plain", "skos:altLabel", "en", synonym));
      }
      db.addLabels(labels);
    });
    registerHistorical(catalog, rel);

    RepairResult result = repair(catalog, rel);
    assertEquals("repaired", result.outcome(), result.detail());
    ParityReport parity = Objects.requireNonNull(result.parity());
    assertTrue(parity.passed());
    assertEquals(6, parity.identifierProbes());
    assertEquals(7, parity.synonymProbes());
    assertEquals(24, parity.queriesChecked());
    assertEquals(IndexStatus.HEALTHY_COMPANION, inspect(catalog, rel).status());
  }

  @Test
  void capsLabelAndSynonymProbesAndSkipsNamesWithoutSearchWords(@TempDir Path dir) throws Exception {
    Path catalog = newCatalog(dir);
    Release rel = snapshot(dir, "CAP", "v1.sqlite", db -> {
      db.addConcept(EX + "a", "()");
      db.addConcept(EX + "b", "A b");
      db.addConcept(EX + "c", "Cee dee");
      db.addConcept(EX + "d", "[]");
      db.addConcept(EX + "e", "Eee");
      db.addConcept(EX + "f", "Eee fff");
      List<SnapshotStore.LabelRow> labels = new ArrayList<>();
      for (String synonym : List.of("AB", "Alpha beta", "Gamma delta", "Iota kappa", "Omicron pi", "Zeta eta")) {
        labels.add(new SnapshotStore.LabelRow(EX + "a", "skos:altLabel", "en", synonym));
      }
      db.addLabels(labels);
    });
    registerHistorical(catalog, rel);

    RepairResult result = repair(catalog, rel);
    assertEquals("repaired", result.outcome(), result.detail());
    ParityReport parity = Objects.requireNonNull(result.parity());
    assertTrue(parity.passed());
    assertEquals(8, parity.synonymProbes());
    assertEquals(IndexStatus.HEALTHY_COMPANION, inspect(catalog, rel).status());
  }
}
