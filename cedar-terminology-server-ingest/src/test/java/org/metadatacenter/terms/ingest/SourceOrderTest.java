package org.metadatacenter.terms.ingest;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotProperties;
import org.metadatacenter.terms.store.SnapshotStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Of equally ranked labels, the one the source states first is served.
 *
 * OWLAPI's model keeps no order between a subject's annotations, so whichever label an extractor
 * met first depended on hash order, and one release extracted twice could be served under two
 * labels and carry two version ids. Choosing the smallest name instead was reproducible but chose
 * badly, because upper case sorts first: ABD's "Western equine encephalitis" was served as "WEE".
 * Each test writes the same tied labels in both orders and expects the first written to win, in
 * every syntax the order is recorded for, and expects one version id from two reads of one file.
 */
@Tag("integration")
class SourceOrderTest {

  private static final String EX = "http://ex/";
  private static final String RDFS = "rdfs:label";
  private static final String SKOS = "skos:prefLabel";

  @TempDir Path dir;

  /** One label literal: the subject's local name, the property, the language and the text. */
  private record Label(String subject, String property, String lang, String text) {}

  /**
   * Classes asserting labels the rule ranks equally, in the order a document states them. Every
   * first label differs from the one code-point order would choose, so a test passing in both orders
   * cannot be passing by code-point order.
   */
  private static final List<List<Label>> CLASSES = List.of(
      List.of(new Label("wee", RDFS, "en", "Western equine encephalitis"), new Label("wee", RDFS, "en", "WEE")),
      // Names are compared as served: " Zeta" is trimmed, and en-GB is English.
      List.of(new Label("padded", RDFS, "en", " Zeta"), new Label("padded", RDFS, "en-GB", "Alpha"),
          new Label("padded", RDFS, "en", "Mu")),
      // A list offers its first non-blank line, and two lists tie.
      List.of(new Label("lists", RDFS, "", "\nZeta\nAlpha"), new Label("lists", RDFS, "", "Mu\nNu")),
      List.of(new Label("other", RDFS, "fr", "chat"), new Label("other", RDFS, "de", "Katze")),
      List.of(new Label("skos", SKOS, "en", "Omega"), new Label("skos", SKOS, "en", "Gamma")));

  private static final Map<String, String> FIRST = Map.of(
      "wee", "Western equine encephalitis", "padded", "Zeta", "lists", "Zeta", "other", "chat", "skos", "Omega");
  private static final Map<String, String> LAST = Map.of(
      "wee", "WEE", "padded", "Mu", "lists", "Mu", "other", "Katze", "skos", "Gamma");

  @Test
  void theOwlExtractorServesTheLabelFirstInTheSourceInEverySyntax() throws Exception {
    Map<String, Function<List<Label>, String>> syntaxes = new LinkedHashMap<>();
    syntaxes.put("ttl", SourceOrderTest::turtle);
    syntaxes.put("rdf", SourceOrderTest::rdfXml);
    syntaxes.put("owx", SourceOrderTest::owlXml);
    syntaxes.put("ofn", SourceOrderTest::functional);
    for (Map.Entry<String, Function<List<Label>, String>> syntax : syntaxes.entrySet()) {
      for (boolean reversed : List.of(false, true)) {
        Path file = dir.resolve((reversed ? "reversed." : "listed.") + syntax.getKey());
        Files.writeString(file, syntax.getValue().apply(within(CLASSES, reversed)));
        Map<String, String> labels = owlLabels(file);
        String context = syntax.getKey() + (reversed ? ", reversed" : ", as listed");
        assertEquals(reversed ? LAST : FIRST, labels, context);
        assertEquals(owlVersionId(file), owlVersionId(file), context + ": one file has one version id");
      }
    }
  }

  @Test
  void manchesterTiesUseCodePointOrderBecauseAxiomsArriveInAnUnorderedBatch() throws Exception {
    String expected = null;
    for (boolean reversed : List.of(false, true)) {
      var names = ordered(List.of("Zeta", "Alpha"), reversed);
      Path file = Files.writeString(dir.resolve("labels.omn"), """
          Prefix: : <http://ex/>
          Ontology: <http://ex/ontology>
          Class: :term
            Annotations: rdfs:label "%s"@en, rdfs:label "%s"@en
          """.formatted(names.get(0), names.get(1)));
      assertEquals("Alpha", owlLabels(file).get("term"));
      String hash = owlVersionId(file);
      if (expected != null) assertEquals(expected, hash);
      expected = hash;
    }
  }

  @Test
  void anOboTermNamedTwiceIsServedUnderItsFirstName() throws Exception {
    // A term whose stanza is repeated is merged into one frame, holding both names in source order.
    for (boolean reversed : List.of(false, true)) {
      List<String> names = ordered(List.of("Western equine encephalitis", "WEE"), reversed);
      Path file = dir.resolve(reversed ? "reversed.obo" : "listed.obo");
      Files.writeString(file, """
          format-version: 1.2
          ontology: x

          [Term]
          id: X:0000001
          name: %s

          [Term]
          id: X:0000001
          name: %s
          """.formatted(names.get(0), names.get(1)));
      assertEquals(names.get(0), owlLabels(file).get("http://purl.obolibrary.org/obo/X_0000001"));
      assertEquals(owlVersionId(file), owlVersionId(file), "one file has one version id");
    }
  }

  @Test
  void theSkosExtractorServesThePrefLabelFirstInTheSource() throws Exception {
    List<List<Label>> concepts = List.of(
        List.of(new Label("english", SKOS, "en", " Zeta"), new Label("english", SKOS, "en-GB", "Alpha")),
        List.of(new Label("lists", SKOS, "en", "\nZeta\nAlpha"), new Label("lists", SKOS, "en", "Mu\nNu")),
        // With no English label, the other languages tie.
        List.of(new Label("other", SKOS, "fr", "chat"), new Label("other", SKOS, "de", "Katze")));
    for (String syntax : List.of("ttl", "rdf")) {
      for (boolean reversed : List.of(false, true)) {
        Path file = dir.resolve((reversed ? "skos-reversed." : "skos-listed.") + syntax);
        List<Label> ordered = within(concepts, reversed);
        Files.writeString(file, syntax.equals("ttl") ? turtle(ordered) : rdfXml(ordered));
        try (SnapshotStore s = SnapshotStore.openInMemory()) {
          s.initSchema();
          RelationHierarchyExtractor.skos().extractFromFile(file.toFile(), s);
          String context = syntax + (reversed ? ", reversed" : ", as listed");
          assertEquals(reversed ? "Alpha" : "Zeta", s.prefLabel(EX + "english").orElseThrow(), context);
          assertEquals(reversed ? "Mu" : "Zeta", s.prefLabel(EX + "lists").orElseThrow(), context);
          assertEquals(reversed ? "Katze" : "chat", s.prefLabel(EX + "other").orElseThrow(), context);
        }
        String first = skosVersionId(file);
        assertEquals(first, skosVersionId(file), "one file has one version id");
      }
    }
  }

  @Test
  void aPropertyIsServedUnderTheLabelFirstInTheSource() throws Exception {
    // U+FF21 and U+1D400 are tied labels on which code-point order and String.compareTo disagree.
    // A Turtle source is read through the reduced document the property extractor writes, and an
    // RDF/XML source directly.
    List<List<Label>> properties = List.of(
        List.of(new Label("p", RDFS, "en", "Zeta"), new Label("p", RDFS, "en", " Alpha ")),
        List.of(new Label("q", RDFS, "en", "\uD835\uDC00"), new Label("q", RDFS, "en", "\uFF21")));
    for (String syntax : List.of("ttl", "rdf")) {
      String expectedHash = null;
      for (boolean reversed : List.of(false, true)) {
        Path file = dir.resolve((reversed ? "properties-reversed." : "properties-listed.") + syntax);
        List<Label> ordered = within(properties, reversed);
        Files.writeString(file, syntax.equals("ttl")
            ? turtleDeclaring(ordered, "owl:ObjectProperty")
            : rdfXmlDeclaring(ordered, "owl:ObjectProperty"));
        List<SnapshotProperties.Property> extracted = new PropertyExtractor().extract(file);
        Map<String, String> labels = extracted.stream()
            .collect(Collectors.toMap(SnapshotProperties.Property::iri, SnapshotProperties.Property::label));
        String context = syntax + (reversed ? ", reversed" : ", as listed");
        assertEquals(reversed ? "Alpha" : "Zeta", labels.get(EX + "p"), context);
        assertEquals(reversed ? "\uFF21" : "\uD835\uDC00", labels.get(EX + "q"), context);
        assertEquals(propertyHash(new PropertyExtractor().extract(file)), propertyHash(extracted),
            context + ": one file has one content identity");
        if (expectedHash != null) {
          assertNotEquals(expectedHash, propertyHash(extracted), context + ": the order chose another label");
        }
        expectedHash = propertyHash(extracted);
      }
    }
  }

  @Test
  void theLoadedDocumentsLabelsComeBeforeAnImportsAndImportsAreOrderedByDocumentIri() throws Exception {
    // The class is labelled in the loaded document and in two documents it imports, served over HTTP and read
    // under the IRIs that name them. The loaded document's label wins whichever name is smaller; without it, the
    // import whose document IRI comes first in code-point order wins.
    try (ImportServer server = new ImportServer()) {
      server.serve("a.ttl", ontologyHeader("a", List.of())
          + turtle(List.of(new Label("wee", RDFS, "en", "Western equine encephalitis"))));
      server.serve("b.ttl", ontologyHeader("b", List.of()) + turtle(List.of(new Label("wee", RDFS, "en", "Alpha"))));
      List<String> imports = List.of(server.url("b.ttl"), server.url("a.ttl"));
      for (String own : List.of("WEE", "Zeta")) {
        Path root = dir.resolve("root-" + own + ".ttl");
        Files.writeString(root, ontologyHeaderImporting("root-" + own, imports)
            + turtle(List.of(new Label("wee", RDFS, "en", own))));
        assertEquals(own, capturedOwlLabels(root).get("wee"));
      }
      Path bare = dir.resolve("root-bare.ttl");
      Files.writeString(bare, ontologyHeaderImporting("root-bare", imports));
      assertEquals("Western equine encephalitis", capturedOwlLabels(bare).get("wee"));
    }
  }

  /** The labels an ingest extracts from {@code file}, fetching and archiving the imports it does not bundle. */
  private Map<String, String> capturedOwlLabels(Path file) throws Exception {
    String hash = IngestJob.sha256(file);
    try (SnapshotStore s = SnapshotStore.openInMemory();
         ExtractionContext context = new ExtractionContext(DocumentBase.deterministic("test", "ORDER", hash),
             ImportSession.capture(dir.resolve("raw"), hash, new ImportFetcher()),
             SnapshotStore.CURRENT_CONTENT_FORMAT)) {
      s.initSchema();
      new OwlHierarchyExtractor().extractFromFile(file.toFile(), context, s);
      Map<String, String> labels = new LinkedHashMap<>();
      for (SnapshotStore.ConceptState c : s.allConceptStates()) {
        labels.put(c.iri().startsWith(EX) ? c.iri().substring(EX.length()) : c.iri(), c.prefLabel());
      }
      return labels;
    }
  }

  private static Map<String, String> owlLabels(Path file) throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      new OwlHierarchyExtractor().extractFromFile(file.toFile(), s);
      Map<String, String> labels = new LinkedHashMap<>();
      for (SnapshotStore.ConceptState c : s.allConceptStates()) {
        labels.put(c.iri().startsWith(EX) ? c.iri().substring(EX.length()) : c.iri(), c.prefLabel());
      }
      return labels;
    }
  }

  private static String owlVersionId(Path file) throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      new OwlHierarchyExtractor().extractFromFile(file.toFile(), s);
      return s.normalizedContentHash(true);
    }
  }

  private static String skosVersionId(Path file) throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      RelationHierarchyExtractor.skos().extractFromFile(file.toFile(), s);
      return s.normalizedContentHash(true);
    }
  }

  private static String propertyHash(List<SnapshotProperties.Property> properties) throws Exception {
    try (SnapshotStore s = SnapshotStore.openInMemory()) {
      s.initSchema();
      s.properties().write(properties);
      return s.normalizedContentHash(true);
    }
  }

  /** The items, or the items in reverse order. */
  private static <T> List<T> ordered(List<T> items, boolean reversed) {
    List<T> copy = new ArrayList<>(items);
    if (reversed) {
      Collections.reverse(copy);
    }
    return copy;
  }

  /** Each subject's labels, in the order given or reversed, the subjects themselves in order. */
  private static List<Label> within(List<List<Label>> subjects, boolean reversed) {
    return subjects.stream().flatMap(labels -> ordered(labels, reversed).stream()).toList();
  }

  private static String turtle(List<Label> labels) {
    return turtleDeclaring(labels, "owl:Class");
  }

  private static String turtleDeclaring(List<Label> labels, String type) {
    StringBuilder out = new StringBuilder(prefixes());
    for (String subject : subjects(labels)) {
      out.append("<").append(EX).append(subject).append("> a ").append(type).append(" .\n");
    }
    for (Label l : labels) {
      out.append("<").append(EX).append(l.subject()).append("> ").append(l.property()).append(" \"")
          .append(l.text().replace("\n", "\\n")).append("\"").append(l.lang().isEmpty() ? "" : "@" + l.lang())
          .append(" .\n");
    }
    return out.toString();
  }

  private static String prefixes() {
    return """
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
        """;
  }

  private static String ontologyHeader(String name, List<Path> imports) {
    return ontologyHeaderImporting(name, imports.stream().map(p -> p.toUri().toString()).toList());
  }

  private static String ontologyHeaderImporting(String name, List<String> imports) {
    StringBuilder out = new StringBuilder(prefixes());
    out.append("<").append(EX).append(name).append("> a owl:Ontology");
    for (String iri : imports) {
      out.append("; owl:imports <").append(iri).append(">");
    }
    return out.append(" .\n").toString();
  }

  private static String rdfXml(List<Label> labels) {
    return rdfXmlDeclaring(labels, "owl:Class");
  }

  private static String rdfXmlDeclaring(List<Label> labels, String type) {
    StringBuilder out = new StringBuilder("""
        <?xml version="1.0"?>
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                 xmlns:rdfs="http://www.w3.org/2000/01/rdf-schema#"
                 xmlns:owl="http://www.w3.org/2002/07/owl#"
                 xmlns:skos="http://www.w3.org/2004/02/skos/core#">
          <owl:Ontology rdf:about="http://ex/ontology"/>
        """);
    for (String subject : subjects(labels)) {
      out.append("  <").append(type).append(" rdf:about=\"").append(EX).append(subject).append("\"/>\n");
    }
    for (Label l : labels) {
      out.append("  <rdf:Description rdf:about=\"").append(EX).append(l.subject()).append("\"><")
          .append(l.property()).append(l.lang().isEmpty() ? "" : " xml:lang=\"" + l.lang() + "\"").append(">")
          .append(xml(l.text())).append("</").append(l.property()).append("></rdf:Description>\n");
    }
    return out.append("</rdf:RDF>\n").toString();
  }

  private static String owlXml(List<Label> labels) {
    StringBuilder out = new StringBuilder("""
        <?xml version="1.0"?>
        <Ontology xmlns="http://www.w3.org/2002/07/owl#" ontologyIRI="http://ex/ontology">
          <Prefix name="rdfs" IRI="http://www.w3.org/2000/01/rdf-schema#"/>
          <Prefix name="skos" IRI="http://www.w3.org/2004/02/skos/core#"/>
        """);
    for (String subject : subjects(labels)) {
      out.append("  <Declaration><Class IRI=\"").append(EX).append(subject).append("\"/></Declaration>\n");
    }
    for (Label l : labels) {
      out.append("  <AnnotationAssertion><AnnotationProperty abbreviatedIRI=\"").append(l.property())
          .append("\"/><IRI>").append(EX).append(l.subject()).append("</IRI><Literal")
          .append(l.lang().isEmpty() ? "" : " xml:lang=\"" + l.lang() + "\"").append(">").append(xml(l.text()))
          .append("</Literal></AnnotationAssertion>\n");
    }
    return out.append("</Ontology>\n").toString();
  }

  private static String functional(List<Label> labels) {
    StringBuilder out = new StringBuilder("""
        Prefix(rdfs:=<http://www.w3.org/2000/01/rdf-schema#>)
        Prefix(skos:=<http://www.w3.org/2004/02/skos/core#>)
        Ontology(<http://ex/ontology>
        """);
    for (String subject : subjects(labels)) {
      out.append("Declaration(Class(<").append(EX).append(subject).append(">))\n");
    }
    for (Label l : labels) {
      out.append("AnnotationAssertion(").append(l.property()).append(" <").append(EX).append(l.subject())
          .append("> \"").append(l.text()).append("\"").append(l.lang().isEmpty() ? "" : "@" + l.lang())
          .append(")\n");
    }
    return out.append(")\n").toString();
  }

  private static Set<String> subjects(List<Label> labels) {
    return labels.stream().map(Label::subject).collect(Collectors.toCollection(java.util.LinkedHashSet::new));
  }

  private static String xml(String text) {
    return text.replace("&", "&amp;").replace("<", "&lt;").replace("\n", "&#10;");
  }
}
