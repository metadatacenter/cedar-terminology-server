package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.SourcePresentation;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Extracts a standards-agnostic {@code CEDAR-VOCAB-JSON} v1 document into a {@link SnapshotStore}.
 *
 * <p>Supports both {@code subsumption} hierarchies and {@code membership} collections, preserves
 * localized labels, synonyms, definitions, declared notations, deprecation/replacement metadata,
 * optional explicit roots, and adapter provenance, and produces deterministic content-hashed
 * snapshot identities independent of JSON element ordering.
 */
public final class NeutralVocabularyExtractor {

  /** Bump when neutral-format notation capture semantics change. */
  static final String NOTATION_CAPTURE_REVISION = "1";

  private static final ObjectMapper JSON = new ObjectMapper();

  private NeutralVocabularyExtractor() {}

  /** Summary of a neutral extraction. */
  public record ExtractionResult(
      HierarchyExtractor.Result counts,
      String relationType,
      String ontologyIri,
      String title,
      @Nullable String version) {}

  /** Extracts {@code file} into {@code store} using a content-derived deterministic document base. */
  public static ExtractionResult extract(Path file, SnapshotStore store) throws IOException, SQLException {
    JsonNode root = NeutralVocabularyFormat.readAndValidate(file);
    String rawSys = NeutralVocabularyFormat.text(root, "sourceSystem");
    String sourceSystem = SourceKey.normalizeSystem(
        rawSys != null ? rawSys : NeutralVocabularyFormat.DEFAULT_SOURCE_SYSTEM);
    String acronym = Objects.requireNonNull(NeutralVocabularyFormat.text(root, "acronym"));
    DocumentBase base = DocumentBase.deterministic(sourceSystem, acronym, IngestJob.sha256(file));
    return extractNode(root, store, base);
  }

  /** Extracts {@code file} into {@code store} under {@code base}. */
  public static ExtractionResult extract(Path file, SnapshotStore store, DocumentBase base)
      throws IOException, SQLException {
    JsonNode root = NeutralVocabularyFormat.readAndValidate(file);
    return extractNode(root, store, base);
  }

  /** Reads the declared {@code ontologyIri} from a neutral file without extracting concepts. */
  static SourceDeclaration readDeclaration(Path file) {
    try {
      JsonNode root = NeutralVocabularyFormat.readAndValidate(file);
      String iri = NeutralVocabularyFormat.text(root, "ontologyIri");
      if (iri == null) {
        return new SourceDeclaration(null, "missingDeclaration");
      }
      return new SourceDeclaration(iri, null);
    } catch (IOException e) {
      return new SourceDeclaration(null, "declarationReadFailure");
    }
  }

  /** Extracts only the declared notations from a neutral file (for notation backfills). */
  static List<SnapshotStore.NotationRow> extractNotations(Path file) throws IOException {
    JsonNode root = NeutralVocabularyFormat.readAndValidate(file);
    List<SnapshotStore.NotationRow> notations = new ArrayList<>();
    JsonNode classes = root.path("classes");
    for (JsonNode concept : classes) {
      String iri = Objects.requireNonNull(NeutralVocabularyFormat.text(concept, "iri"));
      collectNotations(iri, concept.get("notations"), notations);
    }
    notations.sort(Comparator.comparing(SnapshotStore.NotationRow::conceptIri)
        .thenComparing(SnapshotStore.NotationRow::property)
        .thenComparing(SnapshotStore.NotationRow::value));
    return notations;
  }

  /** Parses optional {@code presentation} metadata from a validated neutral document. */
  static SourcePresentation readPresentation(JsonNode root, String effectiveSourceSystem, String fallbackAuthority) {
    JsonNode pres = root.get("presentation");
    if (pres == null || !pres.isObject()) {
      return new SourcePresentation(effectiveSourceSystem, fallbackAuthority, Map.of(), Map.of());
    }
    String authority = NeutralVocabularyFormat.text(pres, "authorityLabel");
    if (authority == null) {
      authority = fallbackAuthority;
    }
    Map<String, SourcePresentation.LinkPattern> links = readLinkMap(pres.get("links"));
    Map<String, SourcePresentation.LinkPattern> resourceLinks = readLinkMap(pres.get("resourceLinks"));
    return new SourcePresentation(effectiveSourceSystem, authority, links, resourceLinks);
  }

  private static Map<String, SourcePresentation.LinkPattern> readLinkMap(@Nullable JsonNode node) {
    if (node == null || !node.isObject()) {
      return Map.of();
    }
    Map<String, SourcePresentation.LinkPattern> out = new LinkedHashMap<>();
    List<String> keys = new ArrayList<>();
    node.fieldNames().forEachRemaining(keys::add);
    keys.sort(Comparator.naturalOrder());
    for (String key : keys) {
      JsonNode value = node.get(key);
      if (value != null && value.isObject()) {
        String landing = NeutralVocabularyFormat.text(value, "landingPage");
        String icon = NeutralVocabularyFormat.text(value, "icon");
        out.put(key, new SourcePresentation.LinkPattern(landing, icon));
      }
    }
    return out;
  }

  private record ConceptRow(String iri, String prefLabel, boolean obsolete, @Nullable String replacedBy) {}
  private record EdgeRow(String child, String parent, String predicate) {}

  private static ExtractionResult extractNode(JsonNode root, SnapshotStore store, DocumentBase base)
      throws SQLException, IOException {
    String ontologyIri = Objects.requireNonNull(NeutralVocabularyFormat.text(root, "ontologyIri"));
    String title = Objects.requireNonNull(NeutralVocabularyFormat.text(root, "title"));
    String version = NeutralVocabularyFormat.text(root, "version");
    String relationType = Objects.requireNonNull(NeutralVocabularyFormat.text(root, "relationType"));
    boolean hashAllNames = root.path("hashAllNames").asBoolean(false);
    JsonNode caseSensitiveNode = root.get("codeCaseSensitive");
    Boolean codeCaseSensitive = (caseSensitiveNode != null && caseSensitiveNode.isBoolean())
        ? caseSensitiveNode.booleanValue() : null;

    List<ConceptRow> concepts = new ArrayList<>();
    List<SnapshotStore.LabelRow> labels = new ArrayList<>();
    List<SnapshotStore.DefinitionRow> definitions = new ArrayList<>();
    List<SnapshotStore.NotationRow> notations = new ArrayList<>();

    for (JsonNode node : root.path("classes")) {
      String iri = Objects.requireNonNull(NeutralVocabularyFormat.text(node, "iri"));
      String prefLabel = Objects.requireNonNull(NeutralVocabularyFormat.text(node, "prefLabel"));
      boolean obsolete = node.path("obsolete").asBoolean(false);
      String replacedBy = NeutralVocabularyFormat.text(node, "replacedBy");
      concepts.add(new ConceptRow(iri, prefLabel, obsolete, replacedBy));

      collectLabels(iri, node.get("labels"), NeutralVocabularyFormat.DEFAULT_LABEL_PROPERTY, labels);
      collectLabels(iri, node.get("synonyms"), NeutralVocabularyFormat.DEFAULT_SYNONYM_PROPERTY, labels);
      collectDefinitions(iri, node.get("definitions"), definitions);
      collectNotations(iri, node.get("notations"), notations);
    }

    List<EdgeRow> edges = new ArrayList<>();
    JsonNode edgesNode = root.get("edges");
    if (edgesNode != null && edgesNode.isArray()) {
      for (JsonNode edge : edgesNode) {
        String child = Objects.requireNonNull(NeutralVocabularyFormat.text(edge, "child"));
        String parent = Objects.requireNonNull(NeutralVocabularyFormat.text(edge, "parent"));
        String edgeRelation = NeutralVocabularyFormat.text(edge, "relationType");
        if (edgeRelation == null) {
          edgeRelation = relationType;
        }
        String predicate = NeutralVocabularyFormat.text(edge, "predicate");
        if (predicate == null) {
          predicate = NeutralVocabularyFormat.defaultPredicateFor(edgeRelation);
        }
        edges.add(new EdgeRow(child, parent, predicate));
      }
    }

    List<String> explicitRoots = new ArrayList<>();
    JsonNode rootsNode = root.get("roots");
    if (rootsNode != null && rootsNode.isArray()) {
      for (JsonNode item : rootsNode) {
        explicitRoots.add(item.asText().trim());
      }
    }

    // Sort all collections deterministically so input JSON array ordering cannot affect row insertion.
    concepts.sort(Comparator.comparing(ConceptRow::iri));
    edges.sort(Comparator.comparing(EdgeRow::child).thenComparing(EdgeRow::parent));
    labels.sort(Comparator.comparing(SnapshotStore.LabelRow::conceptIri)
        .thenComparing(SnapshotStore.LabelRow::property)
        .thenComparing(SnapshotStore.LabelRow::lang)
        .thenComparing(SnapshotStore.LabelRow::value));
    definitions.sort(Comparator.comparing(SnapshotStore.DefinitionRow::conceptIri)
        .thenComparing(SnapshotStore.DefinitionRow::property)
        .thenComparing(SnapshotStore.DefinitionRow::lang)
        .thenComparing(SnapshotStore.DefinitionRow::value));
    notations.sort(Comparator.comparing(SnapshotStore.NotationRow::conceptIri)
        .thenComparing(SnapshotStore.NotationRow::property)
        .thenComparing(SnapshotStore.NotationRow::value));
    explicitRoots.sort(Comparator.naturalOrder());

    String rawSourceSystem = NeutralVocabularyFormat.text(root, "sourceSystem");
    String sourceSystem = SourceKey.normalizeSystem(
        rawSourceSystem != null ? rawSourceSystem : NeutralVocabularyFormat.DEFAULT_SOURCE_SYSTEM);
    String rawBackend = NeutralVocabularyFormat.text(root, "backend");
    String backend = rawBackend != null ? rawBackend : NeutralVocabularyFormat.DEFAULT_BACKEND;
    SourcePresentation presentation = readPresentation(root, sourceSystem, backend);
    String presentationJson = JSON.writeValueAsString(presentation);

    store.inTransaction(() -> {
      for (ConceptRow c : concepts) {
        store.addConcept(c.iri(), c.prefLabel(), c.obsolete(), c.replacedBy());
      }
      for (EdgeRow e : edges) {
        store.addEdge(e.child(), e.parent(), e.predicate());
      }
      if (!labels.isEmpty()) {
        store.addLabels(labels);
      }
      if (!definitions.isEmpty()) {
        store.addDefinitions(definitions);
      }
      if (!notations.isEmpty()) {
        store.addNotations(notations);
      }
      store.properties().write(List.of());
      store.materialize();
      if (!explicitRoots.isEmpty()) {
        store.replaceRoots(explicitRoots);
      }
      if (hashAllNames) {
        store.setMeta(SnapshotStore.HASH_ALL_NAMES, "true");
      }
      store.recordNotationCapture("neutral:" + NOTATION_CAPTURE_REVISION, codeCaseSensitive);
      store.setMeta(NeutralVocabularyFormat.META_RELATION_TYPE, relationType);
      store.setMeta("ontology_iri", ontologyIri);
      store.setMeta("ontology_title", title);
      if (version != null) {
        store.setMeta("declared_version", version);
      }
      store.setMeta(SourcePresentation.META_KEY, presentationJson);
      ExtractionProvenance.recordNeutral(store, root.get("provenance"), relationType, base);
    });

    return new ExtractionResult(
        new HierarchyExtractor.Result(concepts.size(), edges.size()),
        relationType,
        ontologyIri,
        title,
        version);
  }

  private static void collectLabels(String conceptIri, @Nullable JsonNode arr, String defaultProperty,
                                    List<SnapshotStore.LabelRow> out) {
    if (arr == null || !arr.isArray()) {
      return;
    }
    for (JsonNode item : arr) {
      String value = Objects.requireNonNull(NeutralVocabularyFormat.text(item, "value"));
      String lang = NeutralVocabularyFormat.text(item, "lang");
      String prop = NeutralVocabularyFormat.text(item, "property");
      out.add(new SnapshotStore.LabelRow(
          conceptIri,
          prop != null ? prop : defaultProperty,
          lang != null ? lang : "",
          value));
    }
  }

  private static void collectDefinitions(String conceptIri, @Nullable JsonNode arr,
                                         List<SnapshotStore.DefinitionRow> out) {
    if (arr == null || !arr.isArray()) {
      return;
    }
    for (JsonNode item : arr) {
      String value = Objects.requireNonNull(NeutralVocabularyFormat.text(item, "value"));
      String lang = NeutralVocabularyFormat.text(item, "lang");
      String prop = NeutralVocabularyFormat.text(item, "property");
      out.add(new SnapshotStore.DefinitionRow(
          conceptIri,
          prop != null ? prop : NeutralVocabularyFormat.DEFAULT_DEFINITION_PROPERTY,
          lang != null ? lang : "",
          value));
    }
  }

  private static void collectNotations(String conceptIri, @Nullable JsonNode arr,
                                       List<SnapshotStore.NotationRow> out) {
    if (arr == null || !arr.isArray()) {
      return;
    }
    for (JsonNode item : arr) {
      String value = Objects.requireNonNull(NeutralVocabularyFormat.text(item, "value"));
      String prop = NeutralVocabularyFormat.text(item, "property");
      out.add(new SnapshotStore.NotationRow(
          conceptIri,
          prop != null ? prop : NeutralVocabularyFormat.DEFAULT_NOTATION_PROPERTY,
          value));
    }
  }
}
