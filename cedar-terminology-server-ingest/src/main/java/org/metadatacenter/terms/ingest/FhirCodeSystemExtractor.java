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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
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
  /** Bump when the codes captured from a CodeSystem change. */
  static final String NOTATION_CAPTURE_REVISION = "1";

  /** Bump when the concepts, labels or hierarchy extracted from a CodeSystem can change. */
  static final String EXTRACTION_REVISION = "2";

  public static Optional<Extracted> extract(byte[] jsonBytes, SnapshotStore store, boolean includeExamples)
      throws IOException, SQLException {
    JsonNode root = JSON.readTree(jsonBytes);
    return extract(root, store, includeExamples);
  }

  /** Fast structural pre-check so package ingestion skips ineligible resources before creating a temp SQLite file. */
  static boolean mayExtract(@Nullable JsonNode root, boolean includeExamples) {
    if (root == null || !root.isObject()) return false;
    if (!"CodeSystem".equals(text(root, "resourceType"))) return false;
    String content = text(root, "content");
    if (content == null) return false;
    if (!"complete".equals(content) && !(includeExamples && "example".equals(content))) return false;
    String rawUrl = text(root, "url");
    if (rawUrl == null || rawUrl.isBlank()) return false;
    JsonNode concepts = root.get("concept");
    if ((concepts == null || (concepts.isArray() && concepts.isEmpty())) && root.path("count").asInt() == 0) return false;
    return true;
  }

  public static Optional<Extracted> extract(JsonNode root, SnapshotStore store, boolean includeExamples)
      throws SQLException {
    return extract(root, store, includeExamples, null, null);
  }

  public static Optional<Extracted> extract(
      JsonNode root,
      SnapshotStore store,
      boolean includeExamples,
      @Nullable String sourceSystemOverride,
      @Nullable String authorityLabelOverride)
      throws SQLException {
    if (!mayExtract(root, includeExamples)) {
      return Optional.empty();
    }
    String content = text(root, "content");
    String rawUrl = text(root, "url");
    if (content == null || rawUrl == null || rawUrl.isBlank()) {
      return Optional.empty();
    }

    String canonicalUrl = stripInlineVersion(rawUrl);
    String inlineVersion = extractInlineVersion(rawUrl);
    String declaredVersion = inlineVersion != null ? inlineVersion : text(root, "version");
    String releasedAt = normalizeReleaseDate(text(root, "date"));
    String slug = deriveSlug(canonicalUrl);
    String name = firstNonBlank(text(root, "title"), text(root, "name"), text(root, "id"), slug);
    String effectiveSourceSystem = (sourceSystemOverride == null || sourceSystemOverride.isBlank())
        ? SOURCE_SYSTEM : sourceSystemOverride.trim().toLowerCase(Locale.ROOT);
    String effectiveAuthority = (authorityLabelOverride != null && !authorityLabelOverride.isBlank())
        ? authorityLabelOverride.trim()
        : (SOURCE_SYSTEM.equals(effectiveSourceSystem) ? "HL7 FHIR" : firstNonBlank(text(root, "publisher"), effectiveSourceSystem.toUpperCase(Locale.ROOT)));

    List<SnapshotStore.NotationRow> notations = new ArrayList<>();
    List<SnapshotStore.DefinitionRow> definitions = new ArrayList<>();
    List<SnapshotStore.LabelRow> labels = new ArrayList<>();
    Map<String, ConceptState> conceptStates = new LinkedHashMap<>();
    List<String[]> edges = new ArrayList<>(); // [childIri, parentIri]

    JsonNode concepts = root.get("concept");
    // Some HL7 packages declare complete systems without publishing any codes. A zero-row
    // snapshot fails store verification and must never replace a held release.
    if ((concepts == null || (concepts.isArray() && concepts.isEmpty())) && root.path("count").asInt() == 0) {
      return Optional.empty();
    }
    if (concepts == null || !concepts.isArray()) {
      throw new IllegalArgumentException("Missing or invalid concept array for " + canonicalUrl);
    }
    walkConcepts(canonicalUrl, concepts, null, conceptStates, edges, notations, definitions, labels);
    if (conceptStates.isEmpty()) {
      throw new IllegalArgumentException("No valid concept codes for " + canonicalUrl);
    }
    int[] counts = {conceptStates.size(), edges.size()}; // [concepts, edges]
    String[] versionIdRef = new String[1];
    store.inTransaction(() -> {
      // Every concept is written before any edge, since an edge joins on both of its concepts.
      for (Map.Entry<String, ConceptState> concept : conceptStates.entrySet()) {
        ConceptState state = concept.getValue();
        store.addConcept(concept.getKey(), state.prefLabel, state.obsolete, state.replacedBy);
      }
      for (String[] edge : edges) {
        store.addEdge(edge[0], edge[1], "rdfs:subClassOf");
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
      // Every concept's code is captured as its notation. The CodeSystem says whether its codes are case sensitive.
      JsonNode caseSensitive = root.get("caseSensitive");
      store.recordNotationCapture("fhir:" + NOTATION_CAPTURE_REVISION,
          caseSensitive != null && caseSensitive.isBoolean() ? caseSensitive.booleanValue() : null);
      writePresentation(store, canonicalUrl, effectiveSourceSystem, effectiveAuthority);
      int conflictingDisplays = (int) conceptStates.values().stream().filter(c -> c.conflictingDisplay).count();
      ExtractionProvenance.recordFhir(store, EXTRACTION_REVISION, conflictingDisplays);
      store.selectContentFormat(SnapshotStore.CURRENT_CONTENT_FORMAT);
      versionIdRef[0] = store.normalizedContentHash(true);
    });
    String versionId = versionIdRef[0];
    String hierarchyStatus = counts[1] > 0 ? "subsumption" : "flat";
    return Optional.of(new Extracted(
        slug, canonicalUrl, name, declaredVersion, releasedAt, content, hierarchyStatus,
        counts[0], counts[1], versionId));
  }

  /**
   * The concept row of one code. A code that occurs more than once in a CodeSystem's tree keeps the
   * display of its first occurrence, as other extractors keep the label a source states first, so a
   * code listed twice under different displays takes its label from the order of the concept arrays.
   * Such codes are counted in the extraction provenance ({@link ExtractionProvenance}). The
   * code is obsolete if any occurrence marks it so, and its successor is the smallest any occurrence
   * names. Neither of those depends on which occurrence comes first.
   */
  private static final class ConceptState {
    private final String prefLabel;
    private boolean conflictingDisplay;
    private boolean obsolete;
    private @Nullable String replacedBy;

    ConceptState(String prefLabel) {
      this.prefLabel = prefLabel;
    }

    void merge(boolean obsolete, @Nullable String replacedBy) {
      this.obsolete |= obsolete;
      this.replacedBy = smaller(this.replacedBy, replacedBy);
    }
  }

  private static @Nullable String smaller(@Nullable String held, @Nullable String offered) {
    return held == null || offered != null && offered.compareTo(held) < 0 ? offered : held;
  }

  private static void walkConcepts(
      String canonicalUrl,
      JsonNode concepts,
      @Nullable String parentIri,
      Map<String, ConceptState> conceptStates,
      List<String[]> edges,
      List<SnapshotStore.NotationRow> notations,
      List<SnapshotStore.DefinitionRow> definitions,
      List<SnapshotStore.LabelRow> labels) {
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
      ConceptState state = conceptStates.get(iri);
      if (state == null) {
        state = new ConceptState(prefLabel);
        conceptStates.put(iri, state);
      } else if (!state.prefLabel.equals(prefLabel)) {
        state.conflictingDisplay = true;
      }
      state.merge(isObsolete(node), replacedByIri(canonicalUrl, node));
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
        edges.add(new String[]{iri, parentIri});
      }

      JsonNode children = node.get("concept");
      if (children != null && children.isArray() && !children.isEmpty()) {
        walkConcepts(canonicalUrl, children, iri, conceptStates, edges, notations, definitions, labels);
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
        if (val != null && ("retired".equalsIgnoreCase(val)
            || "deprecated".equalsIgnoreCase(val)
            || "inactive".equalsIgnoreCase(val))) {
          return true;
        }
      } else if (("deprecated".equalsIgnoreCase(code) || "inactive".equalsIgnoreCase(code))
          && prop.path("valueBoolean").asBoolean(false)) {
        return true;
      } else if ("notSelectable".equalsIgnoreCase(code)) {
        // Abstract grouping concepts remain active hierarchy nodes, not obsolete.
      }
    }
    return false;
  }

  /**
   * The successor a concept names, or null. Of several, the smallest IRI is kept, as the OWL and
   * relation extractors keep it, rather than whichever the property array lists first.
   */
  private static @Nullable String replacedByIri(String canonicalUrl, JsonNode concept) {
    JsonNode props = concept.get("property");
    if (props == null || !props.isArray()) {
      return null;
    }
    String smallest = null;
    for (JsonNode prop : props) {
      String code = text(prop, "code");
      if ("replacedBy".equalsIgnoreCase(code)) {
        String val = text(prop, "valueCode");
        if (val != null) {
          smallest = smaller(smallest, conceptIri(canonicalUrl, val));
        }
      }
    }
    return smallest;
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

  private static void writePresentation(
      SnapshotStore store, String canonicalUrl, String sourceSystem, String authorityLabel) throws SQLException {
    Map<String, SourcePresentation.LinkPattern> links = new LinkedHashMap<>();
    if (canonicalUrl.startsWith("http://") || canonicalUrl.startsWith("https://")) {
      links.put("ontology", new SourcePresentation.LinkPattern(canonicalUrl, null));
      links.put("class", new SourcePresentation.LinkPattern("{termIriRaw}", null));
      links.put("branch", new SourcePresentation.LinkPattern("{termIriRaw}", null));
    }
    SourcePresentation presentation = new SourcePresentation(sourceSystem, authorityLabel, links, Map.of());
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
