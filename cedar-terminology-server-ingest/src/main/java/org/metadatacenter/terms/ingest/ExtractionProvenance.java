package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.model.OWLOntology;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What an extraction read besides the bytes of the download, recorded in the snapshot so that a replay can reproduce
 * its version id or show why it cannot.
 *
 * Three inputs other than the download can change what an extractor produces. The rule that chooses a label among
 * tied literals takes the one the document states first ({@link LabelChoice}), so the revision of that rule is
 * recorded. A document that writes a relative IRI has it resolved against the IRI the document is read under, so
 * that IRI and the rule that chose it ({@link DocumentBase}) are recorded, with the number of concepts resolved under
 * the {@code file} scheme. The OWL and relation extractors load the import closure, and every import is answered by
 * an {@link ImportSession}, which records each ontology of the closure with its document, its origin and the SHA-256
 * of what was read, every import that was missing and why, and the import manifest a replay reads
 * ({@link #META_IMPORTS}).
 *
 * None of this enters the content hash. It records how a version id was produced and is not part of what the id
 * identifies.
 */
final class ExtractionProvenance {

  /** The snapshot meta key holding the provenance record. */
  static final String META_KEY = "extraction_provenance";

  /** The snapshot meta key holding the import closure an OWL extraction read. */
  static final String META_IMPORTS = "extraction_imports";

  /**
   * The format of the provenance record. Version 2 records the document IRI chosen by {@link DocumentBase} and its
   * {@code basePolicy}; version 1, written by no deployed ingest, recorded the local path the document was read from.
   */
  static final String FORMAT = "CEDAR-extraction-provenance-v2";

  private static final ObjectMapper JSON = new ObjectMapper();

  /** The OWLAPI release on the class path, which parses every RDF and OBO document, or {@code unknown}. */
  static final String PARSER_VERSION = parserVersion(OWLOntology.class, "net.sourceforge.owlapi/owlapi-distribution");
  private static final String RDF4J_VERSION = parserVersion(
      org.eclipse.rdf4j.rio.turtle.TurtleParser.class, "org.eclipse.rdf4j/rdf4j-rio-turtle");

  private static String parserVersion(Class<?> type, String artifact) {
    try (var in = type.getResourceAsStream("/META-INF/maven/" + artifact + "/pom.properties")) {
      if (in == null) {
        return "unknown";
      }
      java.util.Properties properties = new java.util.Properties();
      properties.load(in);
      return properties.getProperty("version", "unknown");
    } catch (java.io.IOException e) {
      return "unknown";
    }
  }

  private ExtractionProvenance() {
  }

  /**
   * Records how {@code store} was extracted from an RDF or OBO document read under {@code base}: the extractor and
   * its configuration, the label policy, the document IRI and the rule that chose it, and the concepts resolved
   * under the {@code file} scheme.
   */
  static void record(SnapshotStore store, Map<String, Object> extractor, DocumentBase base) throws SQLException {
    Map<String, Object> record = new LinkedHashMap<>();
    record.put("format", FORMAT);
    record.put("extractor", extractor);
    record.put("labelPolicy", "label-choice-" + LabelChoice.REVISION);
    record.put("propertyPolicy", PropertyExtractor.POLICY);
    record.put("tiedLabels", "first stated in the document when known, otherwise Unicode code-point order");
    record.put("parser", "owlapi " + PARSER_VERSION);
    record.put("rdf4jVersion", RDF4J_VERSION);
    record.put("documentIri", base.documentIri());
    record.put("basePolicy", base.policy());
    record.put("fileSchemeConcepts", store.countConceptsWithIriPrefix("file:"));
    store.setMeta(META_KEY, write(record));
  }

  /**
   * Records provenance for a vocabulary ingested from the neutral {@code CEDAR-VOCAB-JSON} format.
   */
  static void recordNeutral(SnapshotStore store,
                            @Nullable JsonNode adapterProvenance,
                            String relationType,
                            DocumentBase base) throws SQLException {
    Map<String, Object> record = new LinkedHashMap<>();
    record.put("format", FORMAT);
    Map<String, Object> extractor = new LinkedHashMap<>();
    extractor.put("name", NeutralVocabularyExtractor.class.getSimpleName());
    extractor.put("vocabularyFormat", NeutralVocabularyFormat.FORMAT);
    extractor.put("schemaVersion", NeutralVocabularyFormat.SCHEMA_VERSION);
    extractor.put("relationType", relationType);
    record.put("extractor", extractor);
    record.put("documentIri", base.documentIri());
    record.put("basePolicy", base.policy());
    if (adapterProvenance != null && adapterProvenance.isObject()) {
      record.put("sourceProvenance", JSON.convertValue(adapterProvenance, Map.class));
    }
    store.setMeta(META_KEY, write(record));
  }

  private static String write(Map<String, Object> record) {
    try {
      return JSON.writeValueAsString(record);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Cannot write extraction provenance", e);
    }
  }
}
