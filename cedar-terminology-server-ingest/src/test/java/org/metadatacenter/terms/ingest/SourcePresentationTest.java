package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Test;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

class SourcePresentationTest {
  @Test void onlyTheBioPortalAdapterSuppliesBioPortalPublicPages() {
    var profile = new BioPortalDownloader("test-key").presentation("EX");
    assertEquals(BioPortalDownloader.publicLinks(), profile);
    for (String type : java.util.List.of("ontology", "class", "branch")) {
      assertTrue(requireNonNull(requireNonNull(profile.links().get(type)).landingPage()).startsWith("https://bioportal.bioontology.org/ontologies/{sourceAcronym}"));
      assertEquals("{serviceBase}/resources/icons/bioportal.png", profile.links().get(type).icon());
    }
    assertNull(profile.links().get("property"));
    assertTrue(new BioPortalDownloader("test-key", "https://new-api.example")
        .presentation("EX").links().isEmpty());
    assertTrue(new DirectUrlSubmissionSource("https://new-api.example/vocabulary.owl", "OWL", "future")
        .presentation("EX").links().isEmpty());
  }

  @Test void ontoPortalDownloaderDerivesAuthorityFromBaseUrlOrExplicitBackend() {
    assertEquals("bioportal", new BioPortalDownloader("k").backendId());
    assertEquals("bioportal", new BioPortalDownloader("k").sourceSystem());

    var agro = new BioPortalDownloader("k", "https://data.agroportal.eu");
    assertEquals("agroportal", agro.backendId());
    assertEquals("agroportal", agro.sourceSystem());
    assertEquals("agroportal", agro.presentation("AGROVOC").sourceSystem());
    assertEquals("AgroPortal", agro.presentation("AGROVOC").authorityLabel());
    assertTrue(requireNonNull(requireNonNull(agro.presentation("AGROVOC").links().get("ontology")).landingPage())
        .startsWith("https://agroportal.lirmm.fr/ontologies/"));

    var eco = new BioPortalDownloader("k", "https://data.ecoportal.lifewatch.eu");
    assertEquals("ecoportal", eco.backendId());
    assertEquals("ecoportal", eco.sourceSystem());
    assertEquals("EcoPortal", eco.presentation("ENVO").authorityLabel());

    var earth = new BioPortalDownloader("k", "https://data.earthportal.eu");
    assertEquals("earthportal", earth.backendId());
    assertEquals("earthportal", earth.sourceSystem());

    var custom = new BioPortalDownloader("k", "https://new-api.example", "myportal");
    assertEquals("myportal", custom.backendId());
    assertEquals("myportal", custom.sourceSystem());
    assertEquals("myportal", custom.presentation("EX").sourceSystem());
  }
}
