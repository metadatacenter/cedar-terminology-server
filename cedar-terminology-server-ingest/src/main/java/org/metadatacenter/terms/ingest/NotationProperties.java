package org.metadatacenter.terms.ingest;

import org.jspecify.annotations.Nullable;
import org.semanticweb.owlapi.model.IRI;

import java.util.Map;

/**
 * The properties under which a source declares a concept's local code / notation.
 *
 * Capturing these verbatim avoids guessing codes by slicing IRIs and preserves the exact local
 * code that ontologies and FHIR CodeSystems publish (for example ICD-10-CM {@code E11.9},
 * LOINC {@code 29463-7}, or OBO {@code DOID:530}).
 */
final class NotationProperties {

  private static final String SKOS = "http://www.w3.org/2004/02/skos/core#";
  private static final String OBO_IN_OWL = "http://www.geneontology.org/formats/oboInOwl#";

  private static final Map<IRI, String> CURIES = Map.of(
      IRI.create(SKOS + "notation"), "skos:notation",
      IRI.create(OBO_IN_OWL + "id"), "oboInOwl:id");

  private NotationProperties() {}

  static @Nullable String curieFor(IRI property) {
    return CURIES.get(property);
  }
}
