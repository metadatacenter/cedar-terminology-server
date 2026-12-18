package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourcePresentation;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Extracts a FHIR R4/R5 {@code CodeSystem} JSON resource into a version-pinned
 * {@link SnapshotStore}.
 *
 * <p>Only {@code content == "complete"} CodeSystems are extracted by default (with
 * {@code content == "example"} opt-in). Inline {@code url|version} canonical URLs (such as the R4
 * HL7 v2 tables) are split into their base canonical URL and effective {@code declaredVersion}.
 * Deterministic slugs are derived from the canonical URL path so intra-HL7 short-ID collisions
 * never alias distinct CodeSystems.
 */
public final class FhirCodeSystemExtractor {

  public static final String SOURCE_SYSTEM = "fhir";
  public static final String BACKEND = "fhir";
  public static final String FORMAT = "FHIR-JSON";

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern NON_SLUG = Pattern.compile("[^A-Za-z0-9._-]+");
  private static final Pattern MULTI_DASH = Pattern.compile("-+");

  private FhirCodeSystemExtractor() {}

  public record Extracted(
      String slug,
      String canonicalUrl,
      String name,
      @Nullable String declaredVersion,
      @Nullable String releasedAt,
      String contentMode,
      String hierarchyStatus,
      int conceptCount,
      int edgeCount,
      String versionId) {}

  /**
   * Derives a deterministic, URL-scoped slug under {@code source_system = "fhir"} from a
   * canonical FHIR CodeSystem URL.
   */
  public static String deriveSlug(String rawUrl) {
    String base = stripInlineVersion(rawUrl);
    if (base.startsWith("http://terminology.hl7.org/CodeSystem/")) {
      return "tho-" + cleanSlug(base.substring("http://terminology.hl7.org/CodeSystem/".length()));
    }
    if (base.startsWith("https://terminology.hl7.org/CodeSystem/")) {
      return "tho-" + cleanSlug(base.substring("https://terminology.hl7.org/CodeSystem/".length()));
    }
    if (base.startsWith("http://hl7.org/fhir/CodeSystem/")) {
      return "fhir-cs-" + cleanSlug(base.substring("http://hl7.org/fhir/CodeSystem/".length()));
    }
    if (base.startsWith("https://hl7.org/fhir/CodeSystem/")) {
      return "fhir-cs-" + cleanSlug(base.substring("https://hl7.org/fhir/CodeSystem/".length()));
    }
    if (base.startsWith("http://hl7.org/fhir/")) {
      String tail = base.substring("http://hl7.org/fhir/".length()).replace("/CodeSystem/", "/");
      return "fhir-" + cleanSlug(tail);
    }
    if (base.startsWith("https://hl7.org/fhir/")) {
      String tail = base.substring("https://hl7.org/fhir/".length()).replace("/CodeSystem/", "/");
      return "fhir-" + cleanSlug(tail);
    }
    try {
      URI uri = URI.create(base);
      if ("urn".equalsIgnoreCase(uri.getScheme())) {
        return "urn-" + cleanSlug(uri.getSchemeSpecificPart());
      }
      String host = uri.getHost() == null ? "" : uri.getHost();
      String path = uri.getPath() == null ? "" : uri.getPath();
      return "ext-" + cleanSlug(host + "-" + path);
    } catch (IllegalArgumentException ignored) {
      return "ext-" + cleanSlug(base);
    }
  }

  /**
   * Parses and extracts a FHIR {@code CodeSystem} JSON payload into {@code store}, materializing
   * closure tables and computing the standard {@link SnapshotStore#normalizedContentHash(boolean)}.
   *
   * @return {@link Optional#empty()} when the JSON is not a CodeSystem or its {@code content} mode
   *         is excluded (e.g. {@code not-present}, {@code supplement}, {@code fragment}, or
   *         {@code example} when {@code includeExamples} is false).
   */
  public static Optional<Extracted> extract(byte[] jsonBytes, SnapshotStore store, boolean includeExamples)
      throws IOException, SQLException {
    JsonNode root = JSON.readTree(jsonBytes);
    return extract(root, store, includeExamples);
  }

  public static Optional<Extracted> extract(JsonNode root, SnapshotStore store, boolean includeExamples)
      throws SQLException {
    if (root == null || !root.isObject()) {
      return Optional.empty();
    }
    if (!"CodeSystem".equals(text(root, "resourceType"))) {
      return Optional.empty();
    }
    String content = text(root, "content");
    if (content == null) {
      return Optional.empty();
    }
    boolean allowedContent = "complete".equals(content) || (includeExamples && "example".equals(content));
    if (!allowedContent) {
      return Optional.empty();
    }
    String rawUrl = text(root, "url");
    if (rawUrl == null || rawUrl.isBlank()) {
      return Optional.empty();
    }

    String canonicalUrl = stripInlineVersion(rawUrl);
    String inlineVersion = extractInlineVersion(rawUrl);
    String declaredVersion = inlineVersion != null ? inlineVersion : text(root, "version");
    String releasedAt = normalizeReleaseDate(text(root, "date"));
    String slug = deriveSlug(canonicalUrl);
    String name = firstNonBlank(text(root, "title"), text(root, "name"), text(root, "id"), slug);

    List<SnapshotStore.NotationRow> notations = new ArrayList<>();
    List<SnapshotStore.DefinitionRow> definitions = new ArrayList<>();
    List<SnapshotStore.LabelRow> labels = new ArrayList<>();
    Set<String> seenIris = new LinkedHashSet<>();
    int[] counts = new int[2]; // [concepts, edges]

    JsonNode concepts = root.get("concept");
    if (concepts != null && concepts.isArray()) {
      walkConcepts(canonicalUrl, concepts, null, store, seenIris, notations, definitions, labels, counts);
    }

    if (!notations.isEmpty()) {
      store.addNotations(notations);
    }
    if (!definitions.isEmpty()) {
      store.addDefinitions(definitions);
    }
    if (!labels.isEmpty()) {
      store.addLabels(labels);
    }

    store.materialize();
    writePresentation(store, canonicalUrl);
    String versionId = store.normalizedContentHash(true);
    String hierarchyStatus = counts[1] > 0 ? "subsumption" : "flat";
    return Optional.of(new Extracted(
        slug, canonicalUrl, name, declaredVersion, releasedAt, content, hierarchyStatus,
        counts[0], counts[1], versionId));
  }

  private static void walkConcepts(
      String canonicalUrl,
      JsonNode concepts,
      @Nullable String parentIri,
      SnapshotStore store,
      Set<String> seenIris,
      List<SnapshotStore.NotationRow> notations,
      List<SnapshotStore.DefinitionRow> definitions,
      List<SnapshotStore.LabelRow> labels,
      int[] counts) throws SQLException {
    for (JsonNode node : concepts) {
      if (node == null || !node.isObject()) {
        continue;
      }
      String code = text(node, "code");
      if (code == null || code.isBlank()) {
        continue;
      }
      String iri = conceptIri(canonicalUrl, code);
      String display = text(node, "display");
      String prefLabel = display != null ? display : code;
      boolean obsolete = isObsolete(node);
      String replacedBy = replacedByIri(canonicalUrl, node);

      if (seenIris.add(iri)) {
        store.addConcept(iri, prefLabel, obsolete, replacedBy);
        counts[0]++;
      }
      notations.add(new SnapshotStore.NotationRow(iri, "skos:notation", code));

      String definition = text(node, "definition");
      if (definition != null) {
        definitions.add(new SnapshotStore.DefinitionRow(iri, "skos:definition", "", definition));
      }

      JsonNode designations = node.get("designation");
      if (designations != null && designations.isArray()) {
        for (JsonNode d : designations) {
          String value = text(d, "value");
          if (value == null) {
            continue;
          }
          String lang = text(d, "language");
          String prop = designationProperty(d.get("use"));
          labels.add(new SnapshotStore.LabelRow(iri, prop, lang == null ? "" : lang, value));
        }
      }

      if (parentIri != null && !parentIri.equals(iri)) {
        store.addEdge(iri, parentIri, "rdfs:subClassOf");
        counts[1]++;
      }

      JsonNode children = node.get("concept");
      if (children != null && children.isArray() && !children.isEmpty()) {
        walkConcepts(canonicalUrl, children, iri, store, seenIris, notations, definitions, labels, counts);
      }
    }
  }

  private static boolean isObsolete(JsonNode concept) {
    JsonNode props = concept.get("property");
    if (props == null || !props.isArray()) {
      return false;
    }
    for (JsonNode prop : props) {
      String code = text(prop, "code");
      if ("status".equalsIgnoreCase(code)) {
        String val = text(prop, "valueCode");
        if (val == null) val = text(prop, "valueString");
        if (val != null && ("retired".equalsIgnoreCase(val) || "deprecated".equalsIgnoreCase(val))) {
          return true;
        }
      } else if ("deprecated".equalsIgnoreCase(code) && prop.path("valueBoolean").asBoolean(false)) {
        return true;
      } else if ("notSelectable".equalsIgnoreCase(code)) {
        // Abstract grouping concepts remain active hierarchy nodes, not obsolete.
      }
    }
    return false;
  }

  private static @Nullable String replacedByIri(String canonicalUrl, JsonNode concept) {
    JsonNode props = concept.get("property");
    if (props == null || !props.isArray()) {
      return null;
    }
    for (JsonNode prop : props) {
      String code = text(prop, "code");
      if ("replacedBy".equalsIgnoreCase(code)) {
        String val = text(prop, "valueCode");
        if (val != null) {
          return conceptIri(canonicalUrl, val);
        }
      }
    }
    return null;
  }

  private static String designationProperty(@Nullable JsonNode use) {
    if (use != null && use.isObject()) {
      String code = text(use, "code");
      if ("display".equalsIgnoreCase(code)) {
        return "rdfs:label";
      }
    }
    return "skos:altLabel";
  }

  private static void writePresentation(SnapshotStore store, String canonicalUrl) throws SQLException {
    Map<String, SourcePresentation.LinkPattern> links = new LinkedHashMap<>();
    if (canonicalUrl.startsWith("http://") || canonicalUrl.startsWith("https://")) {
      links.put("ontology", new SourcePresentation.LinkPattern(canonicalUrl, null));
      links.put("class", new SourcePresentation.LinkPattern("{termIriRaw}", null));
      links.put("branch", new SourcePresentation.LinkPattern("{termIriRaw}", null));
    }
    SourcePresentation presentation = new SourcePresentation(SOURCE_SYSTEM, "HL7 FHIR", links, Map.of());
    try {
      store.setMeta(SourcePresentation.META_KEY, JSON.writeValueAsString(presentation));
    } catch (IOException e) {
      throw new SQLException("Failed to serialize FHIR SourcePresentation", e);
    }
  }

  /** Builds the deterministic concept IRI {@code <canonicalUrl>#<urlEncodedCode>}. */
  public static String conceptIri(String canonicalUrl, String code) {
    String prefix = canonicalUrl.endsWith("/") || canonicalUrl.endsWith("#") ? canonicalUrl : canonicalUrl + "#";
    return prefix + encodeCode(code);
  }

  public static String encodeCode(String code) {
    return URLEncoder.encode(code.trim(), StandardCharsets.UTF_8)
        .replace("+", "%20")
        .replace("%2D", "-")
        .replace("%2E", ".")
        .replace("%5F", "_")
        .replace("%7E", "~");
  }

  public static String stripInlineVersion(String rawUrl) {
    int pipe = rawUrl.indexOf('|');
    return (pipe >= 0 ? rawUrl.substring(0, pipe) : rawUrl).trim();
  }

  public static @Nullable String extractInlineVersion(String rawUrl) {
    int pipe = rawUrl.indexOf('|');
    if (pipe < 0) {
      return null;
    }
    String tail = rawUrl.substring(pipe + 1).trim();
    return tail.isEmpty() ? null : tail;
  }

  private static @Nullable String normalizeReleaseDate(@Nullable String rawDate) {
    if (rawDate == null || rawDate.isBlank()) {
      return null;
    }
    String trimmed = rawDate.trim();
    return trimmed.length() >= 10 && trimmed.substring(0, 10).matches("\\d{4}-\\d{2}-\\d{2}")
        ? trimmed.substring(0, 10) : trimmed;
  }

  private static String cleanSlug(String raw) {
    String stripped = raw.replaceAll("^/+|/+$", "");
    String replaced = NON_SLUG.matcher(stripped).replaceAll("-");
    String collapsed = MULTI_DASH.matcher(replaced).replaceAll("-").replaceAll("^-+|-+$", "");
    return collapsed.toLowerCase(Locale.ROOT);
  }

  private static @Nullable String text(@Nullable JsonNode node, String field) {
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

  private static String firstNonBlank(@Nullable String... values) {
    for (String v : values) {
      if (v != null && !v.isBlank()) {
        return v;
      }
    }
    return "unknown";
  }
}
