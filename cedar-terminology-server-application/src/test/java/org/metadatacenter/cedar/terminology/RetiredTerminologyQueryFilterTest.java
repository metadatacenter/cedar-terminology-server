package org.metadatacenter.cedar.terminology;

import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.internal.MapPropertiesDelegate;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class RetiredTerminologyQueryFilterTest {
  private ContainerRequest request(String method, String path) {
    var request = new ContainerRequest(URI.create("http://localhost/"), URI.create("http://localhost/" + path),
        method, null, new MapPropertiesDelegate());
    new RetiredTerminologyQueryFilter().filter(request);
    return request;
  }

  @Test void eachRetiredNameIsRefusedEvenAlongsideItsCanonicalName() {
    for (String path : new String[]{"properties", "properties/hierarchy", "properties/roots",
        "properties/versions", "search/hierarchy"}) {
      for (var name : Map.of("sourceAcronym", "source_acronym", "versionId", "version_id",
          "termIri", "term_iri", "propertyIri", "property_iri").entrySet()) {
        for (String suffix : new String[]{"", "&" + name.getValue() + "=urn:test"}) {
          var result = request("GET", path + "?" + name.getKey() + "=urn:test" + suffix);
          assertEquals(400, result.getAbortResponse().getStatus(), path + " " + name);
        }
      }
    }
  }

  @Test void canonicalQueriesAreUnchanged() {
    String path = "search/hierarchy?source_acronym=TEST&version_id=v1&term_iri=urn%3Atest&limit=3";
    var result = request("GET", path);
    assertNull(result.getAbortResponse());
    assertEquals(URI.create("http://localhost/" + path), result.getRequestUri());
  }

  @Test void otherRoutesAndPostBodiesKeepTheirContracts() {
    for (String path : new String[]{"bioportal/search", "bioportal/property-search",
        "bioportal/ontologies/TEST/properties", "properties-unrelated"}) {
      assertNull(request("GET", path + "?sourceAcronym=TEST").getAbortResponse());
    }
    assertNull(request("POST", "properties/search?sourceAcronym=TEST").getAbortResponse());
  }
}
