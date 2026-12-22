package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.CatalogStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PublisherDistributionTest {
  @TempDir Path dir;

  @Test void defaultsAreLimitedToUnqualifiedLatestForTheExactSource() {
    for (String key : List.of("MARC-LANGUAGES", "VIVO")) {
      var publisher = IngestJob.defaultPublisher(true, null, key);
      assertEquals(publisher, IngestJob.defaultPublisher(true, "bioportal", key));
      assertEquals("bioportal", publisher.source().sourceSystem());
      assertNull(IngestJob.defaultPublisher(true, "other", key));
      assertNull(IngestJob.defaultPublisher(false, "bioportal", key));
    }
    assertNull(IngestJob.defaultPublisher(true, null, "VIVO-ISF"));
    assertEquals("https://id.loc.gov/vocabulary/languages.rdf",
        IngestJob.defaultPublisher(true, null, "MARC-LANGUAGES").url());
    assertTrue(IngestJob.defaultPublisher(true, null, "VIVO").url().endsWith("/vivo-ontology-1.8.0/vivo.owl"));
  }

  private IngestJob fixture(String key, String statements) {
    var publisher = IngestJob.defaultPublisher(true, null, key);
    return new IngestJob(new DirectUrlSubmissionSource(publisher.url(), publisher.format(), publisher.backend()) {
      @Override public Path download(String name, int id, Path directory) throws IOException {
        Files.createDirectories(directory);
        return Files.writeString(directory.resolve("test.rdf"), """
            <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                     xmlns:owl="http://www.w3.org/2002/07/owl#"
                     xmlns:skos="http://www.w3.org/2004/02/skos/core#">
              %s
              <skos:Concept rdf:about="http://id.loc.gov/vocabulary/languages/eng">
                <skos:prefLabel xml:lang="en">English</skos:prefLabel>
              </skos:Concept>
            </rdf:RDF>
            """.formatted(statements));
      }
    });
  }

  @Test void marcRequiresOneDeclaredLanguageScheme() throws Exception {
    String key = "MARC-LANGUAGES";
    String scheme = "<skos:ConceptScheme rdf:about=\"" + IngestJob.MARC_SCHEME + "\"/>";
    String other = "<skos:ConceptScheme rdf:about=\"https://example.org/other\"/>";
    String header = "<owl:Ontology rdf:about=\"" + IngestJob.MARC_SCHEME + "\"/>";
    try (var catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      for (String invalid : List.of(other, header, header + scheme + other)) {
        assertThrows(IOException.class, () -> fixture(key, invalid).ingestLatest(catalog, key, dir));
        assertTrue(catalog.resolveLatest(key).isEmpty());
      }
      fixture(key, scheme).ingestLatest(catalog, key, dir);
      assertEquals(IngestJob.MARC_SCHEME, catalog.ontologyIri(key).orElseThrow());
      assertEquals("loc", catalog.ingestHistory("bioportal", key).get(0).backend());
    }
  }

  @Test void vivoRejectsChangedBytesEvenWithTheRightDeclaration() throws Exception {
    var job = fixture("VIVO", "<owl:Ontology rdf:about=\"http://vivoweb.org/ontology/core\"/>");
    try (var catalog = CatalogStore.openInMemory()) {
      catalog.initSchema();
      var failure = assertThrows(IOException.class, () -> job.ingestLatest(catalog, "VIVO", dir));
      assertTrue(failure.getMessage().contains("1.8.0"));
      assertTrue(catalog.resolveLatest("VIVO").isEmpty());
    }
  }
}
