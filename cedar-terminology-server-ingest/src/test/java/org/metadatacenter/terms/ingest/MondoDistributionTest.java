package org.metadatacenter.terms.ingest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;

import static org.junit.jupiter.api.Assertions.*;

class MondoDistributionTest {
  @TempDir Path temp;

  @Test void fullDistributionIsOnlyTheDefaultForBioPortalMondo() throws Exception {
    assertNotNull(IngestJob.defaultPublisher(true, null, "MONDO"));
    assertNotNull(IngestJob.defaultPublisher(true, "bioportal", "MONDO"));
    assertNull(IngestJob.defaultPublisher(false, null, "MONDO"));
    assertNull(IngestJob.defaultPublisher(true, "other", "MONDO"));
    assertNull(IngestJob.defaultPublisher(true, null, "MONDO-SIMPLE"));
    var source = IngestJob.defaultPublisher(true, null, "MONDO").source();
    assertEquals("obofoundry", source.backendId());
    assertEquals("bioportal", source.sourceSystem());
    assertEquals("https://purl.obolibrary.org/obo/mondo.owl",
        source.retrievalUrl("MONDO", source.latestSubmission("MONDO")));
  }

  @Test void dateComesOnlyFromTheFullPublisherRelease() {
    var sub = new Submission(1, null, null, "OWL");
    String release = "http://purl.obolibrary.org/obo/mondo/releases/2026-12-01/mondo.owl";
    assertEquals("2026-12-01", IngestJob.mondoRelease(sub, release).version());
    assertSame(sub, IngestJob.mondoRelease(sub, null));
    assertSame(sub, IngestJob.mondoRelease(sub, release.replace("12-01", "13-01")));
    assertSame(sub, IngestJob.mondoRelease(sub, release.replace("mondo.owl", "mondo-simple.owl")));
    assertSame(sub, IngestJob.mondoRelease(sub, release.replace("purl.obolibrary.org", "other.example")));
    var dated = new Submission(1, "previous", "2026-11-01", "OWL");
    assertSame(dated, IngestJob.mondoRelease(dated, release));
  }

  private SubmissionSource fixture(String declaration) {
    return new DirectUrlSubmissionSource(IngestJob.MONDO_PUBLISHER, "OWL", "obofoundry") {
      @Override public Path download(String key, int id, Path directory) throws IOException {
        Files.createDirectories(directory);
        return Files.writeString(directory.resolve("mondo.owl"), """
            <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                     xmlns:owl="http://www.w3.org/2002/07/owl#">
              <owl:Ontology rdf:about="%s">
                <owl:versionIRI rdf:resource="http://purl.obolibrary.org/obo/mondo/releases/2026-12-01/mondo.owl"/>
              </owl:Ontology>
              <owl:Class rdf:about="http://purl.obolibrary.org/obo/MONDO_0000001"/>
            </rdf:RDF>
            """.formatted(declaration));
      }
    };
  }

  @Test void fullReleaseCarriesItsDeclaredDateThroughTheCatalogAndEvent() throws Exception {
    try (var catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      var job = new IngestJob(fixture("http://purl.obolibrary.org/obo/mondo.owl"));
      var result = job.ingestLatest(catalog, "MONDO", temp);
      assertTrue(catalog.resolveAsOfDate("MONDO", "2026-11-30").isEmpty());
      var dated = catalog.resolveAsOfDate("MONDO", "2026-12-01").orElseThrow();
      assertEquals(result.versionId(), dated.versionId());
      assertEquals("2026-12-01", dated.declaredVersion());
      var event = catalog.ingestHistory("bioportal", "MONDO").get(0);
      assertEquals(dated.declaredVersion(), event.declaredVersion());
      assertEquals(dated.declaredVersion(), event.sourceDate());
      assertEquals("obofoundry", event.backend());
    }
  }

  @Test void rejectSimpleAtPublisherUrlWithoutPublishingIt() throws Exception {
    var source = fixture("http://purl.obolibrary.org/obo/mondo/mondo-simple.owl");
    try (var catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      var job = new IngestJob(source);
      var failure = assertThrows(IOException.class, () -> job.ingestLatest(catalog, "MONDO", temp));
      assertTrue(failure.getMessage().contains("full MONDO"), failure.getMessage());
      assertTrue(catalog.resolveLatest("MONDO").isEmpty());
      assertTrue(catalog.listSnapshots("bioportal", "MONDO").isEmpty());
    }
  }
}
