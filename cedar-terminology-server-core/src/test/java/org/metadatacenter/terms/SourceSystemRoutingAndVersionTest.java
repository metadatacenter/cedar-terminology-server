package org.metadatacenter.terms;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.search.HierarchyLookup;
import org.metadatacenter.terms.search.SearchRequest;
import org.metadatacenter.terms.search.SearchRequest.SourceSelector;
import org.metadatacenter.terms.search.SearchResponse;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.search.VersionedPropertyService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SearchIndexStore;
import org.metadatacenter.terms.store.SnapshotProperties;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies end-to-end source-explicit authority identity across CatalogSnapshotProvider,
 * SqliteTerminologyService, RoutingTerminologyService, VersionAwareSearchService, and
 * VersionedPropertyService when two authorities share an acronym or use system wildcards.
 */
class SourceSystemRoutingAndVersionTest {

  @Test
  void coexistingAuthoritiesStayIsolatedAcrossVersionsHierarchyPropertiesAndCorpusSearch(@TempDir Path dir)
      throws Exception {
    Path bpSnap = dir.resolve("bp_ex_v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(bpSnap.toString())) {
      s.initSchema();
      s.addConcept("http://bp.ex/root", "BioRoot");
      s.addConcept("http://bp.ex/child", "BioChild");
      s.addEdge("http://bp.ex/child", "http://bp.ex/root", "rdfs:subClassOf");
      s.properties().write(List.of(
          new SnapshotProperties.Property("http://bp.ex/hasBio", "object", "hasBio", false,
              List.of(), List.of())));
      s.materialize();
    }

    Path agroSnap1 = dir.resolve("agro_ex_v1.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(agroSnap1.toString())) {
      s.initSchema();
      s.addConcept("http://agro.ex/root", "AgroRoot");
      s.addConcept("http://agro.ex/crop", "AgroCrop");
      s.addEdge("http://agro.ex/crop", "http://agro.ex/root", "rdfs:subClassOf");
      s.properties().write(List.of(
          new SnapshotProperties.Property("http://agro.ex/hasCrop", "object", "hasCrop", false,
              List.of(), List.of())));
      s.materialize();
    }

    Path agroSnap2 = dir.resolve("agro_ex_v2.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(agroSnap2.toString())) {
      s.initSchema();
      s.addConcept("http://agro.ex/root", "AgroRoot");
      s.addConcept("http://agro.ex/crop", "AgroCrop");
      s.addConcept("http://agro.ex/soil", "AgroSoil");
      s.addEdge("http://agro.ex/crop", "http://agro.ex/root", "rdfs:subClassOf");
      s.addEdge("http://agro.ex/soil", "http://agro.ex/root", "rdfs:subClassOf");
      s.materialize();
    }

    Path fhirSnap = dir.resolve("fhir_obs.sqlite");
    try (SnapshotStore s = SnapshotStore.openFile(fhirSnap.toString())) {
      s.initSchema();
      s.addConcept("http://hl7.org/fhir/observation-status#final", "Final");
      s.materialize();
    }

    Path catalogPath = dir.resolve("catalog.sqlite");
    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString());
         SearchIndexStore index = SearchIndexStore.openInMemory()) {
      catalog.initSchema();
      index.initSchema();

      catalog.upsertOntology(new CatalogStore.OntologyInfo("bioportal", "EX", "BioPortal Example", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("bp-v1", "EX", "1.0", "2025-01-01",
          "2025-01-01T00:00:00Z", "OWL", "subsumption", 2, 1, bpSnap.toString(), "f-bp", "open", "bioportal"));
      catalog.setTag("bioportal", "EX", CatalogStore.TAG_LATEST, "bp-v1");
      catalog.setOntologyIri("bioportal", "EX", "http://bp.ex", "http://bp.ex/");

      catalog.upsertOntology(new CatalogStore.OntologyInfo("agroportal", "EX", "AgroPortal Example", null, "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("agro-v1", "EX", "1.0", "2025-01-01",
          "2025-01-01T00:00:00Z", "OWL", "subsumption", 2, 1, agroSnap1.toString(), "f-a1", "open", "agroportal"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("agro-v2", "EX", "2.0", "2025-06-01",
          "2025-06-01T00:00:00Z", "OWL", "subsumption", 3, 2, agroSnap2.toString(), "f-a2", "open", "agroportal"));
      catalog.setTag("agroportal", "EX", CatalogStore.TAG_LATEST, "agro-v2");
      catalog.setOntologyIri("agroportal", "EX", "http://agro.ex", "http://agro.ex/");

      catalog.upsertOntology(new CatalogStore.OntologyInfo("fhir", "fhir-observation-status", "ObservationStatus", null, "FHIR-JSON"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo("fhir-v1", "fhir-observation-status", "4.0.1", "2019-11-01",
          "2025-01-01T00:00:00Z", "FHIR-JSON", "flat", 1, 0, fhirSnap.toString(), "f-fh", "open", "fhir"));
      catalog.setTag("fhir", "fhir-observation-status", CatalogStore.TAG_LATEST, "fhir-v1");
      catalog.setOntologyIri("fhir", "fhir-observation-status", "http://hl7.org/fhir/observation-status", null);

      index.replaceOntology(SourceKey.bioPortal("EX"), "bp-v1", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", "http://bp.ex/root", "BioRoot", false, null, true, 1, null, null, null, null, "bioportal"),
          new SearchIndexStore.IndexedTerm("EX", "http://bp.ex/child", "BioChild", false, null, false, 0, "http://bp.ex/root", "BioRoot", null, null, "bioportal")),
          Map.of());
      index.replaceOntology(SourceKey.of("agroportal", "EX"), "agro-v2", "now", List.of(
          new SearchIndexStore.IndexedTerm("EX", "http://agro.ex/root", "AgroRoot", false, null, true, 2, null, null, null, null, "agroportal"),
          new SearchIndexStore.IndexedTerm("EX", "http://agro.ex/crop", "AgroCrop", false, null, false, 0, "http://agro.ex/root", "AgroRoot", null, null, "agroportal"),
          new SearchIndexStore.IndexedTerm("EX", "http://agro.ex/soil", "AgroSoil", false, null, false, 0, "http://agro.ex/root", "AgroRoot", null, null, "agroportal")),
          Map.of());
      index.replaceOntology(SourceKey.of("fhir", "fhir-observation-status"), "fhir-v1", "now", List.of(
          new SearchIndexStore.IndexedTerm("fhir-observation-status", "http://hl7.org/fhir/observation-status#final",
              "Final", false, null, false, 0, null, null, null, "final", "fhir")),
          Map.of());

      try (CatalogSnapshotProvider provider = new CatalogSnapshotProvider(catalog, Set.of("EX", "agroportal:EX", "fhir:*"))) {
        SqliteTerminologyService local = new SqliteTerminologyService(provider, index);
        RoutingTerminologyService router = new RoutingTerminologyService(
            new TerminologyService("http://127.0.0.1:1/", 100, 100),
            local,
            new RoutingTerminologyService.LocalAvailability() {
              @Override public boolean isLocal(String ontology) { return isLocal("bioportal", ontology); }
              @Override public boolean isLocal(@Nullable String sys, String ontology) {
                return provider.serves(sys, ontology) && local.isAvailable(sys, ontology);
              }
            });

        // Current version & version list stay distinct per authority
        assertEquals("bp-v1", java.util.Objects.requireNonNull(router.resolveCurrentVersion("bioportal", "EX")).id());
        assertEquals("agro-v2", java.util.Objects.requireNonNull(router.resolveCurrentVersion("agroportal", "EX")).id());
        assertEquals("fhir-v1", java.util.Objects.requireNonNull(router.resolveCurrentVersion("fhir", "fhir-observation-status")).id());
        assertNull(router.resolveCurrentVersion("ecoportal", "EX"));
        assertEquals(1, router.getVersions("bioportal", "EX").size());
        assertEquals(2, router.getVersions("agroportal", "EX").size());
        assertEquals(0, router.getVersions("ecoportal", "EX").size());

        // Diff resolves within agroportal only
        var diff = router.diffVersions("agroportal", "EX", "agro-v1", "agro-v2");
        assertNotNull(diff);
        assertEquals(1, diff.conceptsAdded());

        // Hierarchy routes by sourceSystem
        VersionAwareSearchService search = new VersionAwareSearchService(provider, index);
        var bpTree = assertInstanceOf(HierarchyLookup.Found.class,
            search.hierarchy("bioportal", "EX", "http://bp.ex/root", null, 0, 10, false));
        assertEquals("bioportal", bpTree.hierarchy().sourceSystem());
        assertEquals("BioRoot", bpTree.hierarchy().termLabel());

        var agroTree = assertInstanceOf(HierarchyLookup.Found.class,
            search.hierarchy("agroportal", "EX", "http://agro.ex/root", null, 0, 10, false));
        assertEquals("agroportal", agroTree.hierarchy().sourceSystem());
        assertEquals("AgroRoot", agroTree.hierarchy().termLabel());
        assertEquals(2L, agroTree.hierarchy().totalCount());

        // Default un-scoped corpus search excludes fhir:* while explicit scoped search includes it
        SearchResponse unscoped = search.search(new SearchRequest("Final", List.of("class"), List.of(), null, false, null, null, null));
        assertEquals(0, java.util.Objects.requireNonNull(unscoped.results().get("class")).totalCount());

        SearchResponse scopedFhir = search.search(new SearchRequest("Final", List.of("class"),
            List.of(new SourceSelector("fhir", "fhir-observation-status", null)), null, false, null, null, null));
        assertEquals(1, java.util.Objects.requireNonNull(scopedFhir.results().get("class")).totalCount());
        assertEquals("fhir", scopedFhir.sources().get(0).sourceSystem());

        // Property routes resolve per sourceSystem
        VersionedPropertyService props = new VersionedPropertyService(provider, index);
        var bpProp = props.find("bioportal", "EX", "bp-v1", "http://bp.ex/hasBio", "object");
        assertEquals("bioportal", bpProp.sourceSystem());
        assertEquals("hasBio", bpProp.property().label());

        var agroProp = props.find("agroportal", "EX", "agro-v1", "http://agro.ex/hasCrop", "object");
        assertEquals("agroportal", agroProp.sourceSystem());
        assertEquals("hasCrop", agroProp.property().label());

        var agroRoots = props.roots("agroportal", "EX", "agro-v1", "object", 0, 10);
        assertEquals("agroportal", agroRoots.sourceSystem());
        assertEquals(1, agroRoots.items().size());

        var agroSearch = props.search(VersionedPropertyService.Request.paged(
            "hasCrop", List.of(new VersionedPropertyService.Source("agroportal", "EX", "agro-v1")), null, 10, 0));
        assertEquals(1, agroSearch.totalCount());
        assertEquals("agroportal", agroSearch.items().get(0).sourceSystem());

        var bpSearch = props.search(VersionedPropertyService.Request.paged(
            "hasBio", List.of(new VersionedPropertyService.Source("bioportal", "EX", "bp-v1")), null, 10, 0));
        assertEquals(1, bpSearch.totalCount());
        assertEquals("bioportal", bpSearch.items().get(0).sourceSystem());
      }
    }
  }
}
