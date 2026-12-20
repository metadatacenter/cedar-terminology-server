package org.metadatacenter.cedar.terminology.validation.integratedsearch;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.model.validation.IdentifierPolicy;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

/** Match the artifact reader's absolute-IRI and URI uniqueness checks, retaining the original spellings. */
final class SourceExclusions {
  private SourceExclusions() {}

  static Set<String> parse(JsonNode entries) {
    if (!entries.isArray()) throw new IllegalArgumentException("Expected an array of excluded IRIs");
    Set<URI> seen = new HashSet<>();
    Set<String> terms = new LinkedHashSet<>();
    for (JsonNode entry : entries) {
      if (!entry.isTextual()) throw new IllegalArgumentException("Expected an excluded IRI");
      String iri = entry.asText();
      try {
        if (!seen.add(IdentifierPolicy.absolute(iri))) throw new IllegalArgumentException("Duplicate exclusion");
      } catch (URISyntaxException e) {
        throw new IllegalArgumentException("Expected an absolute excluded IRI", e);
      }
      terms.add(iri);
    }
    return Collections.unmodifiableSet(terms);
  }
}
