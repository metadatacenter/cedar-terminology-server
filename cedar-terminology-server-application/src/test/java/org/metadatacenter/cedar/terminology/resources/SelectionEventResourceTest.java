package org.metadatacenter.cedar.terminology.resources;

import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.cedar.terminology.LocalStoreTestProperties;
import org.metadatacenter.cedar.terminology.TerminologyServerApplication;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.search.SelectionEventRequest;
import org.metadatacenter.terms.search.VersionAwareSearchService;
import org.metadatacenter.terms.store.AsyncPickerTelemetryWriter;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.PickerTelemetryStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SelectionEventResourceTest {

  private VersionAwareSearchResource resource;

  @BeforeEach
  public void setUp() {
    CedarConfig config = CedarConfig.getInstance(
        CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_TERMINOLOGY));
    resource = new VersionAwareSearchResource(config);
    VersionAwareSearchResource.injectSearchService(null);
    VersionAwareSearchResource.injectTelemetryWriter(null);
  }

  @AfterEach
  public void tearDown() {
    VersionAwareSearchResource.injectSearchService(null);
    VersionAwareSearchResource.injectTelemetryWriter(null);
    LocalStoreTestProperties.clear();
  }

  @Test
  public void returns503WhenTelemetryDisabled() throws Exception {
    Response r = resource.recordSelectionEvent(new SelectionEventRequest(
        "melanoma", "termFold", "bioportal", "DOID",
        "http://purl.obolibrary.org/obo/DOID_1909", null, 0, 10, 0, false, null, "s1"));
    assertEquals(503, r.getStatus());
  }

  @Test
  public void validatesAndEnrichesSelectionEvents(@TempDir Path dir) throws Exception {
    Path catPath = dir.resolve("catalog.sqlite");
    Path telPath = dir.resolve("telemetry.sqlite");

    try (CatalogStore catalog = CatalogStore.openFile(catPath.toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("DOID", "Disease Ontology", null, "OWL"));
      catalog.upsertPriors(List.of(
          new CatalogStore.OntologyPrior("DOID", 0.85, false, "{}", "v1", "2026-12-11T00:00:00Z")));

      var provider = new CatalogSnapshotProvider(catalog, Set.of("DOID"));
      var searchService = new VersionAwareSearchService(provider, null);
      VersionAwareSearchResource.injectSearchService(searchService);

      PickerTelemetryStore store = PickerTelemetryStore.openFile(telPath.toString());
      store.initSchema();
      try (AsyncPickerTelemetryWriter writer = new AsyncPickerTelemetryWriter(store)) {
        VersionAwareSearchResource.injectTelemetryWriter(writer);

        // Null body -> 400
        assertEquals(400, resource.recordSelectionEvent(null).getStatus());
        // Invalid surface -> 400
        assertEquals(400, resource.recordSelectionEvent(new SelectionEventRequest(
            "melanoma", "bogus", null, "DOID", null, null, 0, 5, 0, false, null, null)).getStatus());
        // Blank sourceAcronym -> 400
        assertEquals(400, resource.recordSelectionEvent(new SelectionEventRequest(
            "melanoma", "termFold", null, "  ", null, null, 0, 5, 0, false, null, null)).getStatus());
        // Negative rank -> 400
        assertEquals(400, resource.recordSelectionEvent(new SelectionEventRequest(
            "melanoma", "termFold", null, "DOID", null, null, -1, 5, 0, false, null, null)).getStatus());
        // Zero foldSize -> 400
        assertEquals(400, resource.recordSelectionEvent(new SelectionEventRequest(
            "melanoma", "termFold", null, "DOID", null, null, 0, 0, 0, false, null, null)).getStatus());
        // Negative offset -> 400
        assertEquals(400, resource.recordSelectionEvent(new SelectionEventRequest(
            "melanoma", "termFold", null, "DOID", null, null, 0, 5, -1, false, null, null)).getStatus());

        // Valid request -> 202 Accepted (with service enrichment)
        Response ok = resource.recordSelectionEvent(new SelectionEventRequest(
            "  Melanoma  ", "termFold", "bioportal", "DOID",
            "http://purl.obolibrary.org/obo/DOID_1909", null, 1, 54, 0, false, null, "sess-1"));
        assertEquals(202, ok.getStatus());
        String body = ok.getEntity().toString();
        assertTrue(body.contains("\"accepted\":true") && body.contains("\"queued\":true"));

        // Valid request when searchService is null -> still 202 Accepted without enrichment
        VersionAwareSearchResource.injectSearchService(null);
        Response okNoSvc = resource.recordSelectionEvent(new SelectionEventRequest(
            "melanoma", "branchFold", null, "DOID",
            "http://purl.obolibrary.org/obo/DOID_1909", null, 0, 1, 0, true, "v1", "sess-2"));
        assertEquals(202, okNoSvc.getStatus());
      }
    }

    try (PickerTelemetryStore verify = PickerTelemetryStore.openFile(telPath.toString())) {
      assertEquals(2L, verify.totalEvents());
      var counts = verify.monthlyPickCounts();
      // sess-2 had narrowed=true so only sess-1 counts in unnarrowed rollup.
      assertEquals(1, counts.size());
      assertEquals("DOID", counts.get(0).acronym());
      assertEquals(1L, counts.get(0).picks());
    }
  }

  @Test
  public void openPickerTelemetryHonorsEnabledAndPathProperties(@TempDir Path dir) throws Exception {
    Path catPath = dir.resolve("catalog.sqlite");
    System.setProperty("terminologyStore.telemetryEnabled", "false");
    assertNull(TerminologyServerApplication.openPickerTelemetry(catPath.toString()));

    System.setProperty("terminologyStore.telemetryEnabled", "true");
    System.clearProperty("terminologyStore.telemetryPath");
    try (AsyncPickerTelemetryWriter w = TerminologyServerApplication.openPickerTelemetry(catPath.toString())) {
      assertNotNull(w);
    }
    assertTrue(Files.exists(dir.resolve("telemetry.sqlite")));

    Path custom = dir.resolve("custom-tel.sqlite");
    System.setProperty("terminologyStore.telemetryPath", custom.toString());
    try (AsyncPickerTelemetryWriter w = TerminologyServerApplication.openPickerTelemetry(catPath.toString())) {
      assertNotNull(w);
    }
    assertTrue(Files.exists(custom));

    // Unwritable path -> returns null cleanly instead of crashing startup.
    System.setProperty("terminologyStore.telemetryPath", dir.resolve("no-such-dir").resolve("t.sqlite").toString());
    assertNull(TerminologyServerApplication.openPickerTelemetry(catPath.toString()));
  }
}
