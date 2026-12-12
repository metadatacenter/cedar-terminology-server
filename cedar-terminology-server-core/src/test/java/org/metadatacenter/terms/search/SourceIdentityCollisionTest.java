package org.metadatacenter.terms.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.SqliteTerminologyService;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

class SourceIdentityCollisionTest {
  @TempDir Path dir;
  private static final ObjectMapper JSON = new ObjectMapper();

  @Test void pinnedSearchDescriptionsAndMembershipKeepTheOriginalIdentity() throws Exception {
    try (var catalog = CatalogStore.openFile(dir.resolve("catalog.sqlite").toString())) {
      catalog.initSchema();
      for (String acronym : List.of("RO", "TRANS")) {
        catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, "Original ontology", null, "OWL"));
        for (String version : List.of("old", "new")) {
          Path file = dir.resolve(acronym + version + ".sqlite");
          try (var snapshot = SnapshotStore.openFile(file.toString())) {
            snapshot.initSchema(); snapshot.addConcept("urn:" + version + ":term", "Term"); snapshot.materialize();
          }
          catalog.addSnapshot(new CatalogStore.SnapshotInfo(version, acronym, version, "2026-01-01",
              "2026-01-02", "OWL", "subsumption", 1, 0, file.toString(), version, "public"));
          catalog.recordSnapshotIdentity(acronym, version, new CatalogStore.SnapshotIdentity(
              version.equals("old") ? "Original ontology" : "Replacement ontology", "urn:" + version, "urn:" + version + ":"));
        }
        catalog.upsertOntology(new CatalogStore.OntologyInfo(acronym, "Replacement ontology", null, "OWL"));
        catalog.setOntologyIri(acronym, "urn:new", "urn:new:");
        catalog.setTag(acronym, "latest", "new");
        catalog.setTag(acronym, "historic", "old");
      }
      try (var provider = new CatalogSnapshotProvider(catalog, Set.of("RO", "TRANS"))) {
        var search = new VersionAwareSearchService(provider, null);
        var descriptions = new ResourceDescriptionService(provider);
        var legacy = new SqliteTerminologyService(provider);
        for (String acronym : List.of("RO", "TRANS")) {
          for (String selector : List.of("old", "historic", "latest")) {
            boolean old = !selector.equals("latest");
            String identity = old ? "urn:old" : "urn:new";
            String term = identity + ":term";
            var request = new SearchRequest("Term", List.of("class"), List.of(new SearchRequest.SourceSelector(
                null, acronym, new SearchRequest.VersionSelector(selector))), null);
            var response = search.search(request);
            assertEquals(identity, response.sources().get(0).sourceIri());
            assertEquals(old ? "Original ontology" : "Replacement ontology", response.sources().get(0).sourceName());
            assertEquals(1, requireNonNull(response.results().get("class")).collection().size());
            var ref = new ResourceDescription.Reference("class", "bioportal", acronym, identity, term, null,
                new SearchResponse.VersionInfo(selector, null, null));
            assertEquals(identity, descriptions.describe(ref).constraint().sourceIri());
            var wrong = new ResourceDescription.Reference("class", "bioportal", acronym,
                old ? "urn:new" : "urn:old", term, null, ref.version());
            assertThrows(ResourceDescriptionService.NotFoundException.class, () -> descriptions.describe(wrong));
            var constraints = JSON.readValue("{\"ontologies\":[{\"acronym\":\"" + acronym
                + "\",\"iri\":\"" + identity + "\",\"version\":\"" + selector + "\"}]}", ValueConstraints.class);
            assertEquals("passed", legacy.verifyTerm(term, constraints, "unused").status());
            assertEquals("failed", legacy.verifyTerm(old ? "urn:new:term" : "urn:old:term", constraints, "unused").status());
          }
          var oldOntology = search.search(new SearchRequest("Original", List.of("ontology"),
              List.of(new SearchRequest.SourceSelector(null, acronym, new SearchRequest.VersionSelector("old"))), null));
          assertEquals(1, requireNonNull(oldOntology.results().get("ontology")).collection().size());
          assertTrue(provider.forOntology(acronym, "missing").isEmpty());
        }
      }
    }
  }
}
