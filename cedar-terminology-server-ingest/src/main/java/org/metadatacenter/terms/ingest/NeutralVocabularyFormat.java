package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Schema constants and validation rules for {@code CEDAR-VOCAB-JSON} v1, the standards-agnostic
 * neutral terminology ingest format.
 *
 * <p>External adapters translate upstream domain vocabularies into this neutral JSON shape so core
 * terminology ingestion remains completely free of domain-specific parsers and API clients.
 */
public final class NeutralVocabularyFormat {

  public static final String FORMAT = "CEDAR-VOCAB-JSON";
  public static final int SCHEMA_VERSION = 1;

  public static final String RELATION_SUBSUMPTION = "subsumption";
  public static final String RELATION_MEMBERSHIP = "membership";
  public static final Set<String> VALID_RELATION_TYPES = Set.of(RELATION_SUBSUMPTION, RELATION_MEMBERSHIP);

  public static final String DEFAULT_SUBSUMPTION_PREDICATE = "rdfs:subClassOf";
  public static final String DEFAULT_MEMBERSHIP_PREDICATE = "skos:member";

  public static final String DEFAULT_LABEL_PROPERTY = "rdfs:label";
  public static final String DEFAULT_SYNONYM_PROPERTY = "skos:altLabel";
  public static final String DEFAULT_DEFINITION_PROPERTY = "skos:definition";
  public static final String DEFAULT_NOTATION_PROPERTY = "skos:notation";

  public static final String DEFAULT_SOURCE_SYSTEM = "neutral";
  public static final String DEFAULT_BACKEND = "neutral-file";
  public static final String DEFAULT_VIEWING_RESTRICTION = "public";

  public static final String META_RELATION_TYPE = "neutral_relation_type";

  private static final Pattern ACRONYM_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");
  private static final ObjectMapper JSON = new ObjectMapper();

  private NeutralVocabularyFormat() {}

  /** Parses and validates a {@code CEDAR-VOCAB-JSON} v1 file. */
  public static JsonNode readAndValidate(Path file) throws IOException {
    JsonNode root;
    try {
      root = JSON.readTree(file.toFile());
    } catch (IOException e) {
      throw new IOException("Invalid JSON in neutral vocabulary file " + file + ": " + e.getMessage(), e);
    }
    validate(root);
    return root;
  }

  /**
   * Validates that {@code root} conforms to {@code CEDAR-VOCAB-JSON} v1.
   *
   * @throws IOException with every discovered schema violation
   */
  public static void validate(@Nullable JsonNode root) throws IOException {
    List<String> errors = validateErrors(root);
    if (!errors.isEmpty()) {
      throw new IOException("Invalid " + FORMAT + " v" + SCHEMA_VERSION + " document: " + String.join("; ", errors));
    }
  }

  /** Returns all validation errors for {@code root}, or an empty list when valid. */
  public static List<String> validateErrors(@Nullable JsonNode root) {
    List<String> errors = new ArrayList<>();
    if (root == null || !root.isObject()) {
      errors.add("root must be a JSON object");
      return errors;
    }

    String format = text(root, "format");
    if (!FORMAT.equals(format)) {
      errors.add("format must equal '" + FORMAT + "'");
    }

    JsonNode versionNode = root.get("schemaVersion");
    if (versionNode == null || !versionNode.isIntegralNumber() || versionNode.asInt() != SCHEMA_VERSION) {
      errors.add("schemaVersion must equal " + SCHEMA_VERSION);
    }

    String ontologyIri = text(root, "ontologyIri");
    if (!isValidIri(ontologyIri)) {
      errors.add("ontologyIri must be a valid absolute IRI");
    }

    if (text(root, "title") == null) {
      errors.add("title is required and must be non-blank");
    }

    String acronym = text(root, "acronym");
    if (acronym == null || !ACRONYM_PATTERN.matcher(acronym).matches()) {
      errors.add("acronym is required and must match " + ACRONYM_PATTERN.pattern());
    }

    String relationType = text(root, "relationType");
    if (relationType == null || !VALID_RELATION_TYPES.contains(relationType)) {
      errors.add("relationType must be one of " + VALID_RELATION_TYPES);
    }

    validateOptionalBoolean(root, "hashAllNames", errors);
    validateOptionalBoolean(root, "codeCaseSensitive", errors);
    validateOptionalString(root, "sourceSystem", errors);
    validateOptionalString(root, "backend", errors);
    validateOptionalString(root, "version", errors);
    validateOptionalString(root, "releasedAt", errors);
    validateOptionalString(root, "viewingRestriction", errors);
    validateOptionalString(root, "license", errors);
    validatePresentation(root.get("presentation"), errors);
    validateProvenance(root.get("provenance"), errors);

    Set<String> classIris = new HashSet<>();
    JsonNode classes = root.get("classes");
    if (classes == null || !classes.isArray() || classes.isEmpty()) {
      errors.add("classes must be a non-empty array");
    } else {
      for (int i = 0; i < classes.size(); i++) {
        validateConcept(classes.get(i), i, classIris, errors);
      }
    }

    JsonNode edges = root.get("edges");
    if (edges != null && !edges.isNull()) {
      if (!edges.isArray()) {
        errors.add("edges must be an array");
      } else {
        Set<String> seenEdges = new HashSet<>();
        for (int i = 0; i < edges.size(); i++) {
          validateEdge(edges.get(i), i, classIris, seenEdges, errors);
        }
      }
    }

    JsonNode roots = root.get("roots");
    if (roots != null && !roots.isNull()) {
      if (!roots.isArray()) {
        errors.add("roots must be an array");
      } else {
        Set<String> seenRoots = new HashSet<>();
        for (int i = 0; i < roots.size(); i++) {
          JsonNode item = roots.get(i);
          if (item == null || !item.isTextual() || item.asText().isBlank()) {
            errors.add("roots[" + i + "] must be a non-blank IRI string");
            continue;
          }
          String iri = item.asText().trim();
          if (!isValidIri(iri)) {
            errors.add("roots[" + i + "] is not a valid absolute IRI: " + iri);
          } else if (!classIris.isEmpty() && !classIris.contains(iri)) {
            errors.add("roots[" + i + "] references unknown class IRI: " + iri);
          } else if (!seenRoots.add(iri)) {
            errors.add("roots[" + i + "] duplicates root IRI: " + iri);
          }
        }
      }
    }

    return errors;
  }

  private static void validateConcept(@Nullable JsonNode node, int index, Set<String> classIris, List<String> errors) {
    String prefix = "classes[" + index + "]";
    if (node == null || !node.isObject()) {
      errors.add(prefix + " must be an object");
      return;
    }
    String iri = text(node, "iri");
    if (!isValidIri(iri)) {
      errors.add(prefix + ".iri must be a valid absolute IRI");
    } else if (iri != null && !classIris.add(iri)) {
      errors.add(prefix + ".iri duplicates concept IRI: " + iri);
    }

    if (text(node, "prefLabel") == null) {
      errors.add(prefix + ".prefLabel is required and must be non-blank");
    }

    validateOptionalBoolean(node, "obsolete", errors, prefix);

    JsonNode replacedBy = node.get("replacedBy");
    if (replacedBy != null && !replacedBy.isNull()) {
      if (!replacedBy.isTextual() || !isValidIri(replacedBy.asText().trim())) {
        errors.add(prefix + ".replacedBy must be a valid absolute IRI when present");
      }
    }

    validateLocalizedEntries(node.get("labels"), prefix + ".labels", errors);
    validateLocalizedEntries(node.get("synonyms"), prefix + ".synonyms", errors);
    validateLocalizedEntries(node.get("definitions"), prefix + ".definitions", errors);
    validateNotations(node.get("notations"), prefix + ".notations", errors);
  }

  private static void validateLocalizedEntries(@Nullable JsonNode arr, String path, List<String> errors) {
    if (arr == null || arr.isNull()) {
      return;
    }
    if (!arr.isArray()) {
      errors.add(path + " must be an array");
      return;
    }
    for (int i = 0; i < arr.size(); i++) {
      JsonNode item = arr.get(i);
      String itemPath = path + "[" + i + "]";
      if (item == null || !item.isObject()) {
        errors.add(itemPath + " must be an object");
        continue;
      }
      if (text(item, "value") == null) {
        errors.add(itemPath + ".value is required and must be non-blank");
      }
      JsonNode lang = item.get("lang");
      if (lang != null && !lang.isNull() && !lang.isTextual()) {
        errors.add(itemPath + ".lang must be a string");
      }
      JsonNode prop = item.get("property");
      if (prop != null && !prop.isNull() && (!prop.isTextual() || prop.asText().isBlank())) {
        errors.add(itemPath + ".property must be a non-blank string when present");
      }
    }
  }

  private static void validateNotations(@Nullable JsonNode arr, String path, List<String> errors) {
    if (arr == null || arr.isNull()) {
      return;
    }
    if (!arr.isArray()) {
      errors.add(path + " must be an array");
      return;
    }
    for (int i = 0; i < arr.size(); i++) {
      JsonNode item = arr.get(i);
      String itemPath = path + "[" + i + "]";
      if (item == null || !item.isObject()) {
        errors.add(itemPath + " must be an object");
        continue;
      }
      if (text(item, "value") == null) {
        errors.add(itemPath + ".value is required and must be non-blank");
      }
      JsonNode prop = item.get("property");
      if (prop != null && !prop.isNull() && (!prop.isTextual() || prop.asText().isBlank())) {
        errors.add(itemPath + ".property must be a non-blank string when present");
      }
    }
  }

  private static void validateEdge(@Nullable JsonNode node, int index, Set<String> classIris,
                                   Set<String> seenEdges, List<String> errors) {
    String prefix = "edges[" + index + "]";
    if (node == null || !node.isObject()) {
      errors.add(prefix + " must be an object");
      return;
    }
    String child = text(node, "child");
    String parent = text(node, "parent");
    if (!isValidIri(child)) {
      errors.add(prefix + ".child must be a valid absolute IRI");
    } else if (!classIris.isEmpty() && !classIris.contains(child)) {
      errors.add(prefix + ".child references unknown class IRI: " + child);
    }
    if (!isValidIri(parent)) {
      errors.add(prefix + ".parent must be a valid absolute IRI");
    } else if (!classIris.isEmpty() && !classIris.contains(parent)) {
      errors.add(prefix + ".parent references unknown class IRI: " + parent);
    }
    if (child != null && parent != null) {
      if (child.equals(parent)) {
        errors.add(prefix + " must not be a self-loop on " + child);
      } else if (!seenEdges.add(child + "\u0000" + parent)) {
        errors.add(prefix + " duplicates edge (" + child + " -> " + parent + ")");
      }
    }
    JsonNode rel = node.get("relationType");
    if (rel != null && !rel.isNull()) {
      if (!rel.isTextual() || !VALID_RELATION_TYPES.contains(rel.asText().trim())) {
        errors.add(prefix + ".relationType must be one of " + VALID_RELATION_TYPES);
      }
    }
    JsonNode pred = node.get("predicate");
    if (pred != null && !pred.isNull() && (!pred.isTextual() || pred.asText().isBlank())) {
      errors.add(prefix + ".predicate must be a non-blank string when present");
    }
  }

  private static void validatePresentation(@Nullable JsonNode node, List<String> errors) {
    if (node == null || node.isNull()) {
      return;
    }
    if (!node.isObject()) {
      errors.add("presentation must be an object");
      return;
    }
    validateOptionalString(node, "sourceSystem", errors);
    validateOptionalString(node, "authorityLabel", errors);
    validateLinkMap(node.get("links"), "presentation.links", errors);
    validateLinkMap(node.get("resourceLinks"), "presentation.resourceLinks", errors);
  }

  private static void validateLinkMap(@Nullable JsonNode node, String path, List<String> errors) {
    if (node == null || node.isNull()) {
      return;
    }
    if (!node.isObject()) {
      errors.add(path + " must be an object");
      return;
    }
    node.fields().forEachRemaining(entry -> {
      JsonNode value = entry.getValue();
      if (value == null || !value.isObject()) {
        errors.add(path + "." + entry.getKey() + " must be an object");
        return;
      }
      JsonNode landing = value.get("landingPage");
      if (landing != null && !landing.isNull() && !landing.isTextual()) {
        errors.add(path + "." + entry.getKey() + ".landingPage must be a string or null");
      }
      JsonNode icon = value.get("icon");
      if (icon != null && !icon.isNull() && !icon.isTextual()) {
        errors.add(path + "." + entry.getKey() + ".icon must be a string or null");
      }
    });
  }

  private static void validateProvenance(@Nullable JsonNode node, List<String> errors) {
    if (node == null || node.isNull()) {
      return;
    }
    if (!node.isObject()) {
      errors.add("provenance must be an object");
      return;
    }
    validateOptionalString(node, "adapter", errors);
    validateOptionalString(node, "adapterVersion", errors);
    validateOptionalString(node, "retrievedAt", errors);
    validateOptionalString(node, "sourceUrl", errors);
    validateOptionalString(node, "rawArchiveSha256", errors);
    validateOptionalString(node, "upstreamFormat", errors);
    JsonNode metadata = node.get("metadata");
    if (metadata != null && !metadata.isNull() && !metadata.isObject()) {
      errors.add("provenance.metadata must be an object");
    }
  }

  private static void validateOptionalBoolean(JsonNode parent, String field, List<String> errors) {
    validateOptionalBoolean(parent, field, errors, null);
  }

  private static void validateOptionalBoolean(JsonNode parent, String field, List<String> errors,
                                              @Nullable String prefix) {
    JsonNode node = parent.get(field);
    if (node != null && !node.isNull() && !node.isBoolean()) {
      errors.add((prefix == null ? field : prefix + "." + field) + " must be a boolean");
    }
  }

  private static void validateOptionalString(JsonNode parent, String field, List<String> errors) {
    JsonNode node = parent.get(field);
    if (node != null && !node.isNull() && !node.isTextual()) {
      errors.add(field + " must be a string");
    }
  }

  /**
   * Validates that {@code value} is a syntactically well-formed absolute IRI (e.g., {@code http://},
   * {@code https://}, {@code urn:}) containing no whitespace.
   */
  public static boolean isValidIri(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return false;
    }
    for (int i = 0; i < value.length(); i++) {
      if (Character.isWhitespace(value.charAt(i))) {
        return false;
      }
    }
    try {
      URI uri = URI.create(value);
      String scheme = uri.getScheme();
      if (scheme == null || scheme.isBlank() || !uri.isAbsolute()) {
        return false;
      }
      String lower = scheme.toLowerCase(Locale.ROOT);
      if ("http".equals(lower) || "https".equals(lower)) {
        return uri.getHost() != null && !uri.getHost().isBlank();
      }
      return uri.getRawSchemeSpecificPart() != null && !uri.getRawSchemeSpecificPart().isBlank();
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  public static String defaultPredicateFor(String relationType) {
    return RELATION_MEMBERSHIP.equals(relationType)
        ? DEFAULT_MEMBERSHIP_PREDICATE
        : DEFAULT_SUBSUMPTION_PREDICATE;
  }

  static @Nullable String text(@Nullable JsonNode node, String field) {
    if (node == null || !node.isObject()) {
      return null;
    }
    JsonNode child = node.get(field);
    if (child == null || !child.isTextual()) {
      return null;
    }
    String value = child.asText().trim();
    return value.isEmpty() ? null : value;
  }
}
