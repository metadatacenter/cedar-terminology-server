package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.CatalogStore.OntologyInfo;
import org.metadatacenter.terms.store.CatalogStore.SnapshotInfo;

import org.metadatacenter.terms.store.SourceKey;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class IriDeconflictionTest {

  private CatalogStore catalog;

  @BeforeEach
  public void setUp() throws Exception {
    catalog = CatalogStore.openInMemory();
    catalog.initSchema();
  }

  @AfterEach
  public void tearDown() throws Exception {
    catalog.close();
  }

  /** Registers an ontology with a latest snapshot and a derived iri. */
  private void ontology(String acronym, String iri, String versionId) throws Exception {
    catalog.upsertOntology(new OntologyInfo(acronym, acronym, null, "OWL"));
    catalog.addSnapshot(new SnapshotInfo(versionId, acronym, "1.0", "2025-01-01", "2025-01-02T00:00:00Z",
        "OWL", "subsumption", 10, 5, "/s/" + acronym + ".sqlite", versionId, "open"));
    catalog.setTag(acronym, CatalogStore.TAG_LATEST, versionId);
    catalog.setOntologyIri(acronym, iri, iri + "/");
  }

  @Test
  public void sharedDeclarationsAlwaysRequireReviewAndAreNeverCleared() throws Exception {
    String po = "http://purl.obolibrary.org/obo/po";
    String wp = "http://webprotege.stanford.edu";
    String inc = "http://x/incentive";
    ontology("PO", po, "vPO");
    ontology("GRO-CPGA", po + "/", "vGro");
    ontology("NIST_GEL", wp, "vN1");
    ontology("COPDO", wp, "vN2");
    ontology("INCENTIVE", inc, "vShared");
    ontology("INCENTIVE-VARS", inc, "vShared");
    ontology("DOID", "http://purl.obolibrary.org/obo/doid", "vDOID");
    var expected = List.of(
        new IriDeconfliction.Group(po, List.of(SourceKey.bioPortal("GRO-CPGA"), SourceKey.bioPortal("PO"))),
        new IriDeconfliction.Group(wp, List.of(SourceKey.bioPortal("COPDO"), SourceKey.bioPortal("NIST_GEL"))),
        new IriDeconfliction.Group(inc, List.of(SourceKey.bioPortal("INCENTIVE"), SourceKey.bioPortal("INCENTIVE-VARS"))));
    assertEquals(expected, IriDeconfliction.report(catalog));
    assertEquals(po + "/", catalog.ontologyIri("GRO-CPGA").orElseThrow());
    assertEquals(List.of("COPDO", "NIST_GEL"), catalog.acronymsForIri(wp));
    assertEquals(List.of("INCENTIVE", "INCENTIVE-VARS"), catalog.acronymsForIri(inc));
    catalog.setOntologyIri("PO", "https://example.org/renamed", null);
    assertEquals(expected, IriDeconfliction.report(catalog), "the historical pin still refers to PO");
    assertThrows(IllegalArgumentException.class, () -> IriDeconfliction.main(new String[]{"unused", "--apply"}));
  }

  @Test
  public void crossAuthoritySharingIsNotAPeerConflict() throws Exception {
    ontology("LOCAL", "https://example.org/shared", "vLocal");
    catalog.upsertOntology(new OntologyInfo("fhir", "LOCAL", "Other", null, "FHIR"));
    catalog.setOntologyIri("fhir", "LOCAL", "https://example.org/shared", null);
    assertTrue(IriDeconfliction.report(catalog).isEmpty());
  }
}
