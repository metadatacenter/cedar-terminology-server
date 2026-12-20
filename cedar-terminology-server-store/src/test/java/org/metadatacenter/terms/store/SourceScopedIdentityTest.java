package org.metadatacenter.terms.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.CatalogStore.OntologyInfo;
import org.metadatacenter.terms.store.CatalogStore.SnapshotIdentity;
import org.metadatacenter.terms.store.CatalogStore.SnapshotInfo;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pin is addressed by source system, acronym and content identity, and keeps naming the ontology it named when it
 * was published: reusing an acronym, sharing a canonical IRI or holding the same content under two authorities never
 * redirects it.
 */
class SourceScopedIdentityTest {

  private static final String V1 = "1".repeat(64);
  private static final String V2 = "2".repeat(64);
  private static final String V3 = "3".repeat(64);

  private CatalogStore catalog;

  @BeforeEach
  void setUp() throws Exception {
    catalog = CatalogStore.openInMemory();
    catalog.initSchema();
  }

  @AfterEach
  void tearDown() throws Exception {
    catalog.close();
  }

  private static SnapshotInfo snapshot(String sys, String acronym, String version) {
    return new SnapshotInfo(version, acronym, null, "2025-01-01", "2025-01-01T00:00:00Z", "OWL", "subsumption", 1, 0,
        "/s/" + sys + "/" + acronym + "/" + version + ".sqlite", "raw-" + acronym + version, "open", sys);
  }

  /** An acronym reused for another ontology changes what latest names, never what an earlier pin names. */
  @Test
  void aReusedAcronymLeavesEarlierPinsWithTheirOntology() throws Exception {
    catalog.upsertOntology(new OntologyInfo("bioportal", "EX", "First ontology", null, "OWL"));
    catalog.setOntologyIri("bioportal", "EX", "http://first.org/EX", "http://first.org/EX#");
    catalog.addSnapshot(snapshot("bioportal", "EX", V1));
    catalog.addSnapshot(snapshot("bioportal", "EX", V2));
    catalog.setTag("bioportal", "EX", CatalogStore.TAG_LATEST, V2);

    catalog.upsertOntology(new OntologyInfo("bioportal", "EX", "Second ontology", null, "OWL"));
    catalog.addSnapshot(snapshot("bioportal", "EX", V3));
    catalog.setTag("bioportal", "EX", CatalogStore.TAG_LATEST, V3);
    catalog.recordSnapshotIdentityIfAbsent("bioportal", "EX", V3,
        new SnapshotIdentity("Second ontology", "http://second.org/EX", "http://second.org/EX#"));
    catalog.setOntologyIri("bioportal", "EX", "http://second.org/EX", "http://second.org/EX#");

    for (String earlier : List.of(V1, V2)) {
      SnapshotIdentity kept = catalog.snapshotIdentity("bioportal", "EX", earlier).orElseThrow();
      assertEquals("http://first.org/EX", kept.iri(), earlier);
    }
    assertEquals("http://second.org/EX", catalog.snapshotIdentity("bioportal", "EX", V3).orElseThrow().iri());
    assertEquals("Second ontology", catalog.snapshotIdentity("bioportal", "EX", V3).orElseThrow().name());
    assertEquals(V1, catalog.resolveRelease("bioportal", "EX", new ReleaseSelector.Exact(V1)).orElseThrow()
        .snapshot().versionId());
  }

  /** Setting an IRI where there was none fills in the identity of every release; it redirects nothing. */
  @Test
  void anIriSetForTheFirstTimeFillsInEveryRelease() throws Exception {
    catalog.upsertOntology(new OntologyInfo("bioportal", "NOIRI", "No IRI yet", null, "OWL"));
    catalog.addSnapshot(snapshot("bioportal", "NOIRI", V1));
    assertNull(catalog.snapshotIdentity("bioportal", "NOIRI", V1).orElseThrow().iri());
    catalog.setOntologyIri("bioportal", "NOIRI", "http://late.org/NOIRI", null);
    assertEquals("http://late.org/NOIRI", catalog.snapshotIdentity("bioportal", "NOIRI", V1).orElseThrow().iri());
  }

  /**
   * Two acronyms of one authority can claim one canonical IRI and hold the same content. Each pin resolves to its
   * own source's row.
   */
  @Test
  void twoSourcesSharingAnIriAndContentKeepTheirOwnPins() throws Exception {
    for (String acronym : List.of("DUP-A", "DUP-B")) {
      catalog.upsertOntology(new OntologyInfo("bioportal", acronym, acronym, null, "OWL"));
      catalog.setOntologyIri("bioportal", acronym, "http://shared.org/dup", null);
      catalog.addSnapshot(snapshot("bioportal", acronym, V1));
      catalog.setTag("bioportal", acronym, CatalogStore.TAG_LATEST, V1);
    }
    assertEquals(2, catalog.listSourcesByIri("http://shared.org/dup").size());
    for (String acronym : List.of("DUP-A", "DUP-B")) {
      var resolved = catalog.resolveRelease("bioportal", acronym, new ReleaseSelector.Exact(V1)).orElseThrow();
      assertEquals(acronym, resolved.snapshot().acronym());
      assertTrue(resolved.snapshot().requireFilePath().contains("/" + acronym + "/"));
    }
  }

  /** The same content held by two authorities is two rows; a pin of one never resolves to the other. */
  @Test
  void theSameContentUnderTwoAuthoritiesIsTwoReleases() throws Exception {
    for (String sys : List.of("bioportal", "agroportal")) {
      catalog.upsertOntology(new OntologyInfo(sys, "SAME", "Same", null, "OWL"));
      catalog.addSnapshot(snapshot(sys, "SAME", V1));
    }
    catalog.upsertOntology(new OntologyInfo("ontoportal", "SAME", "Same", null, "OWL"));
    for (String sys : List.of("bioportal", "agroportal")) {
      assertEquals(sys, catalog.resolveRelease(sys, "SAME", new ReleaseSelector.Exact(V1)).orElseThrow()
          .snapshot().sourceSystem());
    }
    assertTrue(catalog.resolveRelease("ontoportal", "SAME", new ReleaseSelector.Exact(V1)).isEmpty());
  }
}
