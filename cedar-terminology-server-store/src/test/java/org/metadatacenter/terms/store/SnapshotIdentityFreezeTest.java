package org.metadatacenter.terms.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.CatalogStore.OntologyInfo;
import org.metadatacenter.terms.store.CatalogStore.SnapshotIdentity;
import org.metadatacenter.terms.store.CatalogStore.SnapshotInfo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every release can be given the identity its source has now, so no later change to a source's name or IRI changes
 * what an existing pin names; clearing a source's IRI freezes its releases first.
 */
class SnapshotIdentityFreezeTest {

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

  private void release(String sys, String acronym, String version) throws Exception {
    catalog.addSnapshot(new SnapshotInfo(version, acronym, null, "2025-01-01", "2025-01-01T00:00:00Z", "OWL",
        "subsumption", 1, 0, "/s/" + acronym + "/" + version + ".sqlite", "raw-" + acronym + version, "open", sys));
  }

  private Map<String, Optional<SnapshotIdentity>> identities() throws Exception {
    Map<String, Optional<SnapshotIdentity>> out = new LinkedHashMap<>();
    for (OntologyInfo o : catalog.listOntologies()) {
      for (SnapshotInfo s : catalog.listSnapshots(o.sourceSystem(), o.acronym())) {
        out.put(o.key().format() + "@" + s.versionId(),
            catalog.snapshotIdentity(o.sourceSystem(), o.acronym(), s.versionId()));
      }
    }
    return out;
  }

  @Test
  void clearingAnIriFreezesEveryReleaseUnderTheIriItHad() throws Exception {
    catalog.upsertOntology(new OntologyInfo("bioportal", "EX", "Example", null, "OWL"));
    catalog.setOntologyIri("bioportal", "EX", "http://example.org/EX", "http://example.org/EX#");
    release("bioportal", "EX", V1);
    release("bioportal", "EX", V2);
    catalog.clearOntologyIri("bioportal", "EX");
    assertTrue(catalog.ontologyIri("bioportal", "EX").isEmpty());
    for (String v : List.of(V1, V2)) {
      assertEquals("http://example.org/EX", catalog.snapshotIdentity("bioportal", "EX", v).orElseThrow().iri(), v);
    }
    // A release that arrives afterwards has no identity of its own and reads the source's, which has no IRI.
    release("bioportal", "EX", V3);
    assertNull(catalog.snapshotIdentity("bioportal", "EX", V3).orElseThrow().iri());
  }

  @Test
  void clearingAnIriThatWasNeverSetFreezesNothing() throws Exception {
    catalog.upsertOntology(new OntologyInfo("bioportal", "NOIRI", "No IRI", null, "OWL"));
    release("bioportal", "NOIRI", V1);
    catalog.clearOntologyIri("bioportal", "NOIRI");
    catalog.setOntologyIri("bioportal", "NOIRI", "http://late.org/NOIRI", null);
    assertEquals("http://late.org/NOIRI", catalog.snapshotIdentity("bioportal", "NOIRI", V1).orElseThrow().iri(),
        "the first IRI still fills in the release");
  }

  @Test
  void freezingIsTransactionalIdempotentAndChangesNoAnswer() throws Exception {
    catalog.upsertOntology(new OntologyInfo("bioportal", "EX", "Example", null, "OWL"));
    catalog.setOntologyIri("bioportal", "EX", "http://example.org/EX", "http://example.org/EX#");
    release("bioportal", "EX", V1);
    release("bioportal", "EX", V2);
    catalog.recordSnapshotIdentity("bioportal", "EX", V2,
        new SnapshotIdentity("Example as published", "http://example.org/EX", "http://example.org/EX#"));
    catalog.upsertOntology(new OntologyInfo("obofoundry", "OBO", "An OBO ontology", null, "OBO"));
    catalog.setOntologyIri("obofoundry", "OBO", "http://purl.obolibrary.org/obo/obo.owl", null);
    release("obofoundry", "OBO", V1);
    catalog.upsertOntology(new OntologyInfo("bioportal", "NOIRI", "No IRI", null, "OWL"));
    release("bioportal", "NOIRI", V3);
    Map<String, Optional<SnapshotIdentity>> before = identities();

    CatalogStore.IdentityFreezeSummary dry = catalog.freezeMissingSnapshotIdentities(false);
    assertEquals(new CatalogStore.IdentityFreezeSummary(4, 1, 2, 1, 0, false), dry);
    assertEquals(before, identities());
    assertEquals(dry, catalog.freezeMissingSnapshotIdentities(false), "a dry run writes nothing");

    CatalogStore.IdentityFreezeSummary applied = catalog.freezeMissingSnapshotIdentities(true);
    assertEquals(new CatalogStore.IdentityFreezeSummary(4, 1, 2, 1, 0, true), applied);
    assertEquals(before, identities(), "every pin names what it named before");
    assertEquals(new CatalogStore.IdentityFreezeSummary(4, 3, 0, 1, 0, true),
        catalog.freezeMissingSnapshotIdentities(true), "a second run freezes nothing");

    // Now no change to the source moves an earlier pin.
    catalog.upsertOntology(new OntologyInfo("obofoundry", "OBO", "Renamed", null, "OBO"));
    assertEquals("An OBO ontology", catalog.snapshotIdentity("obofoundry", "OBO", V1).orElseThrow().name());
    // A source with no IRI yet is left to read its source, so the first IRI set fills it in.
    catalog.setOntologyIri("bioportal", "NOIRI", "http://late.org/NOIRI", null);
    assertEquals("http://late.org/NOIRI", catalog.snapshotIdentity("bioportal", "NOIRI", V3).orElseThrow().iri());
    assertFalse(identities().isEmpty());
  }
}
