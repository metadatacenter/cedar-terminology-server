package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.store.SnapshotStore;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.FileDocumentSource;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.model.OWLOntologyManager;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One release always extracts to one version id.
 *
 * Pinning, freeze-on-publish, re-ingest idempotence and cross-source deduplication all rest on that.
 * OWLAPI keeps axioms in hash-based sets, so an extractor meets a subject's assertions in an order
 * nothing fixes, and any single-valued column filled by "first wins" or "last wins" can differ
 * between two extractions of the same bytes. These tests hold every extractor to a result that does
 * not depend on that order, in two ways.
 *
 * The first way reorders the model. A loaded ontology is wrapped so that every set it returns comes
 * back reversed or shuffled, as OWLAPI's hash order may return it. Extraction then runs with no
 * source order, so equally ranked labels fall back to code-point order and every competing value
 * moves.
 *
 * The second way reorders the document. The statements, stanzas, clauses and arrays of a source are
 * written in several orders, and each is ingested as ingestion reads a file. The relative order of
 * {@code rdfs:label} and {@code skos:prefLabel} literals is kept, because the label a source states
 * first wins among equal ones ({@link SourceOrder}). Reversing those literals changes the label by
 * design, and {@link SourceOrderTest} covers that rule.
 *
 * Every comparison is of a {@link Fingerprint}: the three content-identity hashes and every row of
 * the tables beside them. The real-ontology tests extract small open-licence releases twice and hold
 * each to its expected IDs. Archived IDs use the earlier projection when the parser changed.
 */
class ExtractionDeterminismTest {

  private static final String RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
  private static final String RDFS = "http://www.w3.org/2000/01/rdf-schema#";
  private static final String OWL = "http://www.w3.org/2002/07/owl#";
  private static final String XSD = "http://www.w3.org/2001/XMLSchema#";
  private static final String SKOS = "http://www.w3.org/2004/02/skos/core#";
  private static final String DCT = "http://purl.org/dc/terms/";
  private static final String MADS = "http://www.loc.gov/mads/rdf/v1#";
  private static final String OBO = "http://purl.obolibrary.org/obo/";
  private static final String OBO_IN_OWL = "http://www.geneontology.org/formats/oboInOwl#";
  private static final String NCIT = "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#";
  private static final String RXNORM = "http://purl.bioontology.org/ontology/RXNORM/";
  private static final String EX = "http://example.org/det#";
  private static final String PART_OF = OBO + "BFO_0000050";
  private static final String TERM_REPLACED_BY = OBO + "IAO_0100001";
  private static final String DEFINITION = OBO + "IAO_0000115";
  private static final String MEDIA = "http://id.loc.gov/vocabulary/mediaTypes";

  /** The predicates whose literals {@link SourceOrder} records. */
  private static final Set<String> ORDERED_LABELS = Set.of(RDFS + "label", SKOS + "prefLabel");

  /** The written order, its reversal, and four shuffles. */
  private static final long AS_WRITTEN = 0;
  private static final long REVERSED = -1;
  private static final List<Long> ORDERS = List.of(AS_WRITTEN, REVERSED, 1L, 7L, 42L, 1009L);
  /** The reorderings of a loaded model: every set reversed, and eight shuffles. */
  private static final List<Long> MODEL_ORDERS = List.of(REVERSED, 1L, 2L, 3L, 7L, 42L, 101L, 1009L, 65537L);

  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path dir;

  /* ------------------------------------------------------------------------------------------
   * What is compared
   * ---------------------------------------------------------------------------------------- */

  /**
   * The content identity of a snapshot under each of its three modes in the current canonical form, its labelled
   * identity in the original form, and every row of the tables it is drawn from or kept beside, each sorted. The
   * hashes are computed in a named form, so a snapshot extracted through ingest, which names the current form, and
   * one extracted from a model, which names none, are compared on their content.
   */
  private record Fingerprint(String labelled, String structural, String allNames, String original,
                             List<String> concepts, List<String> edges, List<String> roots, List<String> relations,
                             List<String> labels, List<String> definitions, List<String> notations,
                             List<String> properties) {

    static Fingerprint of(SnapshotStore store) throws Exception {
      String labelled = store.normalizedContentHashV2(true);
      String structural = store.normalizedContentHashV2(false);
      String original = store.normalizedContentHashV1(true);
      String flag = store.getMeta(SnapshotStore.HASH_ALL_NAMES).orElse("false");
      store.setMeta(SnapshotStore.HASH_ALL_NAMES, "true");
      String allNames = store.normalizedContentHashV2(true);
      store.setMeta(SnapshotStore.HASH_ALL_NAMES, flag);
      return new Fingerprint(labelled, structural, allNames, original,
          sorted(store.allConceptStates(), c -> c.iri() + '\t' + c.prefLabel() + '\t' + c.obsolete() + '\t' + c.replacedBy()),
          sorted(store.allEdgesWithPredicates(), e -> String.join("\t", e)),
          sorted(store.roots(), r -> r),
          sorted(store.allRelations(), r -> String.join("\t", r)),
          sorted(store.allLabels(), Object::toString),
          sorted(store.allDefinitions(), Object::toString),
          sorted(store.allNotations(), Object::toString),
          sorted(store.properties().all(), Object::toString));
    }

    private static <T> List<String> sorted(List<T> rows, Function<T, String> line) {
      return rows.stream().map(line).sorted().toList();
    }

    @Nullable String concept(String iri) {
      return concepts.stream().filter(c -> c.startsWith(iri + '\t')).findFirst().orElse(null);
    }

    @Nullable String edgePredicate(String child, String parent) {
      String prefix = child + '\t' + parent + '\t';
      return edges.stream().filter(e -> e.startsWith(prefix)).map(e -> e.substring(prefix.length()))
          .findFirst().orElse(null);
    }
  }

  /** Asserts every fingerprint equals the first, naming the order that differs. */
  private static void assertAllEqual(Map<String, Fingerprint> byOrder) {
    Iterator<Map.Entry<String, Fingerprint>> it = byOrder.entrySet().iterator();
    Map.Entry<String, Fingerprint> first = it.next();
    while (it.hasNext()) {
      Map.Entry<String, Fingerprint> next = it.next();
      assertEquals(first.getValue(), next.getValue(), next.getKey() + " differs from " + first.getKey());
    }
  }

  /* ------------------------------------------------------------------------------------------
   * The reordering adversaries
   * ---------------------------------------------------------------------------------------- */

  /**
   * {@code ontology}, returning every set it is asked for reversed or in an order {@code seed}
   * chooses. A reversal turns any choice of the first or the last of two values around, which a
   * shuffle of two may not. Wherever a set holds the ontology itself (its imports closure), it is
   * replaced by the wrapper, and any other ontology by one of its own, so an extractor reading the
   * closure reads only wrappers.
   */
  private static OWLOntology reordering(OWLOntology ontology, long seed) {
    Random random = new Random(seed);
    return (OWLOntology) Proxy.newProxyInstance(ExtractionDeterminismTest.class.getClassLoader(),
        new Class<?>[]{OWLOntology.class}, (proxy, method, args) -> {
          switch (method.getName()) {
            case "equals":
              return proxy == args[0];
            case "hashCode":
              return System.identityHashCode(proxy);
            case "toString":
              return "reordered " + ontology;
            default:
              break;
          }
          Object result;
          try {
            result = method.invoke(ontology, args);
          } catch (InvocationTargetException e) {
            throw e.getCause();
          }
          if (result instanceof Set<?> set) {
            List<Object> items = new ArrayList<>(set.size());
            for (Object item : set) {
              // The manager hands back the ontology it holds, which may be the one the loaded
              // ontology wraps rather than the same instance, so an ontology is matched by its id.
              items.add(item instanceof OWLOntology held
                  ? held.getOntologyID().equals(ontology.getOntologyID()) ? proxy : reordering(held, seed)
                  : item);
            }
            if (seed == REVERSED) {
              Collections.reverse(items);
            } else {
              Collections.shuffle(items, random);
            }
            return new LinkedHashSet<>(items);
          }
          return result;
        });
  }

  /**
   * {@code items} in the order {@code seed} gives them, with the items {@code fixed} selects kept in
   * their relative order. They may move among the others, but not past one another.
   */
  private static <T> List<T> reorder(List<T> items, long seed, java.util.function.Predicate<T> fixed) {
    List<T> moved = new ArrayList<>(items);
    if (seed == REVERSED) {
      Collections.reverse(moved);
    } else if (seed != AS_WRITTEN) {
      Collections.shuffle(moved, new Random(seed));
    }
    Iterator<T> inOrder = items.stream().filter(fixed).toList().iterator();
    for (int i = 0; i < moved.size(); i++) {
      if (fixed.test(moved.get(i))) {
        moved.set(i, inOrder.next());
      }
    }
    return moved;
  }

  private static String orderName(long seed) {
    return seed == AS_WRITTEN ? "as written" : seed == REVERSED ? "reversed" : "shuffle " + seed;
  }

  /* ------------------------------------------------------------------------------------------
   * RDF documents
   * ---------------------------------------------------------------------------------------- */

  /** One statement. A subject or object beginning {@code _:} is a blank node. */
  private record Triple(String s, String p, String o, boolean literal, String lang, @Nullable String datatype) {

    static Triple link(String s, String p, String o) {
      return new Triple(s, p, o, false, "", null);
    }

    static Triple text(String s, String p, String value, String lang) {
      return new Triple(s, p, value, true, lang, null);
    }

    static Triple typed(String s, String p, String value, String datatype) {
      return new Triple(s, p, value, true, "", datatype);
    }

    boolean orderedLabel() {
      return literal && ORDERED_LABELS.contains(p);
    }
  }

  private static List<Triple> reorder(List<Triple> triples, long seed) {
    return reorder(triples, seed, Triple::orderedLabel);
  }

  private static String turtle(List<Triple> triples) {
    // The prefix line makes PropertyExtractor read the document as Turtle, as it reads a real one.
    StringBuilder out = new StringBuilder("@prefix rdf: <" + RDF + "> .\n");
    for (Triple t : triples) {
      out.append(node(t.s())).append(' ').append('<').append(t.p()).append("> ");
      if (t.literal()) {
        out.append('"').append(escapeTurtle(t.o())).append('"');
        String datatype = t.datatype();
        if (datatype != null) {
          out.append("^^<").append(datatype).append('>');
        } else if (!t.lang().isEmpty()) {
          out.append('@').append(t.lang());
        }
      } else {
        out.append(node(t.o()));
      }
      out.append(" .\n");
    }
    return out.toString();
  }

  /** N-Triples: what a MADS vocabulary such as LC-MEDIA is served as. */
  private static String nTriples(List<Triple> triples) {
    String withPrefix = turtle(triples);
    return withPrefix.substring(withPrefix.indexOf('\n') + 1);
  }

  private static String node(String term) {
    return term.startsWith("_:") ? term : "<" + term + ">";
  }

  private static String escapeTurtle(String value) {
    return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
  }

  /** RDF/XML, one description per statement, so that statements can be reordered freely. */
  private static String rdfXml(List<Triple> triples) {
    Map<String, String> prefixes = new LinkedHashMap<>();
    StringBuilder body = new StringBuilder();
    for (Triple t : triples) {
      int split = Math.max(t.p().lastIndexOf('#'), t.p().lastIndexOf('/')) + 1;
      String prefix = prefixes.computeIfAbsent(t.p().substring(0, split), ns -> "ns" + prefixes.size());
      String element = prefix + ':' + t.p().substring(split);
      body.append("  <rdf:Description ").append(xmlNode("rdf:about", t.s())).append(">\n    <").append(element);
      if (t.literal()) {
        String datatype = t.datatype();
        if (datatype != null) {
          body.append(" rdf:datatype=\"").append(escapeXml(datatype)).append('"');
        } else if (!t.lang().isEmpty()) {
          body.append(" xml:lang=\"").append(t.lang()).append('"');
        }
        body.append('>').append(escapeXml(t.o())).append("</").append(element).append(">\n");
      } else {
        body.append(' ').append(xmlNode("rdf:resource", t.o())).append("/>\n");
      }
      body.append("  </rdf:Description>\n");
    }
    StringBuilder out = new StringBuilder("<?xml version=\"1.0\"?>\n<rdf:RDF xmlns:rdf=\"" + RDF + "\"");
    prefixes.forEach((ns, prefix) -> out.append("\n    xmlns:").append(prefix).append("=\"").append(ns).append('"'));
    return out.append(">\n").append(body).append("</rdf:RDF>\n").toString();
  }

  private static String xmlNode(String attribute, String term) {
    return term.startsWith("_:")
        ? "rdf:nodeID=\"" + term.substring(2) + '"'
        : attribute + "=\"" + escapeXml(term) + '"';
  }

  private static String escapeXml(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
  }

  /* ------------------------------------------------------------------------------------------
   * Extraction
   * ---------------------------------------------------------------------------------------- */

  /** Extracts a file exactly as ingest does, prune, IRI-fragment labels and properties included. */
  private static Fingerprint ingest(Path file, String acronym, String format) throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      String versionId = new IngestJob(null).extract(store, acronym, new Submission(1, "1", null, format), file);
      Fingerprint fingerprint = Fingerprint.of(store);
      assertEquals(SnapshotStore.CONTENT_FORMAT_V2, store.contentFormat(), "ingest names the current form");
      assertEquals(fingerprint.labelled(), versionId, "ingest's version id is the labelled hash in the current form");
      return fingerprint;
    }
  }

  /** An extractor that reads a loaded ontology with a given source order. */
  @FunctionalInterface
  private interface ModelExtractor {
    void extract(OWLOntology ontology, SourceOrder order, SnapshotStore store) throws Exception;
  }

  /**
   * Extracts a loaded ontology with no source order, then applies ingest's post-processing, so that
   * the result can be compared across reorderings of the same model.
   */
  private static Fingerprint extractModel(OWLOntology ontology, String acronym, ModelExtractor extractor)
      throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      extractor.extract(ontology, SourceOrder.NONE, store);
      store.pruneDeadEndImportRoots(acronym);
      store.fillMissingLabelsFromIri();
      store.properties().write(new PropertyExtractor().extract(ontology, SourceOrder.NONE));
      return Fingerprint.of(store);
    }
  }

  private static OWLOntology load(Path file) throws Exception {
    OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
    return manager.loadOntologyFromOntologyDocument(new FileDocumentSource(file.toFile()),
        new OWLOntologyLoaderConfiguration().setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT));
  }

  /** The model of {@code file} extracted as loaded and under every shuffle, all equal. */
  private static Fingerprint assertModelOrderFree(Path file, String acronym, ModelExtractor extractor)
      throws Exception {
    OWLOntology ontology = load(file);
    Map<String, Fingerprint> byOrder = new LinkedHashMap<>();
    byOrder.put("model as loaded", extractModel(ontology, acronym, extractor));
    for (long seed : MODEL_ORDERS) {
      byOrder.put("model " + orderName(seed), extractModel(reordering(ontology, seed), acronym, extractor));
    }
    assertAllEqual(byOrder);
    return byOrder.values().iterator().next();
  }

  /** The document written in every order and ingested, all equal. Returns the as-written result. */
  private Fingerprint assertDocumentOrderFree(String name, List<Triple> triples,
                                              Function<List<Triple>, String> syntax, String acronym, String format)
      throws Exception {
    Map<String, Fingerprint> byOrder = new LinkedHashMap<>();
    for (long seed : ORDERS) {
      Path file = dir.resolve(name + "-" + orderName(seed).replace(' ', '-'));
      Files.writeString(file, syntax.apply(reorder(triples, seed)));
      byOrder.put(name + " " + orderName(seed), ingest(file, acronym, format));
    }
    assertAllEqual(byOrder);
    return byOrder.values().iterator().next();
  }

  private Path write(String name, String content) throws IOException {
    Path file = dir.resolve(name);
    Files.writeString(file, content);
    return file;
  }

  /* ------------------------------------------------------------------------------------------
   * OWL
   * ---------------------------------------------------------------------------------------- */

  /**
   * An OWL release with every competing value the OWL extractor decides between: tied labels, three
   * successors of one obsolete class, a true and a false deprecation, a parent asserted both by
   * subsumption and as a definition's genus and, for a partonomy, through a restriction, a named
   * equivalence, properties with tied labels, and NCIT names so the release hashes all of its names.
   */
  private static List<Triple> owlRelease() {
    String a = EX + "A";
    String b = EX + "B";
    String c = EX + "C";
    String d = EX + "D";
    String e = EX + "E";
    String old = EX + "Old";
    String note = EX + "note";
    List<Triple> t = new ArrayList<>();
    t.add(Triple.link("http://example.org/det", RDF + "type", OWL + "Ontology"));
    for (String cls : List.of(a, b, c, d, e, old, EX + "New1", EX + "New2", EX + "New3")) {
      t.add(Triple.link(cls, RDF + "type", OWL + "Class"));
    }
    t.add(Triple.text(a, RDFS + "label", "Alpha", "en"));
    t.add(Triple.text(a, RDFS + "label", "Aleph", "en"));
    t.add(Triple.text(a, RDFS + "label", "Alfa", "es"));
    t.add(Triple.text(a, SKOS + "prefLabel", "Alpha preferred", "en"));
    t.add(Triple.text(a, DEFINITION, "The first definition.", "en"));
    t.add(Triple.text(a, DEFINITION, "The second definition.", "en"));
    t.add(Triple.text(a, SKOS + "notation", "A-2", ""));
    t.add(Triple.text(a, SKOS + "notation", "A-1", ""));
    t.add(Triple.text(a, OBO_IN_OWL + "hasExactSynonym", "Alpha synonym", "en"));
    t.add(Triple.text(a, NCIT + "FULL_SYN", "Alpha full", ""));
    t.add(Triple.text(a, note, "an editor's note", "en"));
    t.add(Triple.text(b, RDFS + "label", "Bravo", ""));
    t.add(Triple.text(b, RDFS + "label", "Beta", "en"));
    t.add(Triple.link(b, RDFS + "subClassOf", a));
    // B is also defined as A and (part_of some D): its genus A repeats the subsumption.
    t.add(Triple.link(b, OWL + "equivalentClass", "_:def"));
    t.add(Triple.link("_:def", RDF + "type", OWL + "Class"));
    t.add(Triple.link("_:def", OWL + "intersectionOf", "_:l1"));
    t.add(Triple.link("_:l1", RDF + "first", a));
    t.add(Triple.link("_:l1", RDF + "rest", "_:l2"));
    t.add(Triple.link("_:l2", RDF + "first", "_:r1"));
    t.add(Triple.link("_:l2", RDF + "rest", RDF + "nil"));
    t.add(Triple.link("_:r1", RDF + "type", OWL + "Restriction"));
    t.add(Triple.link("_:r1", OWL + "onProperty", PART_OF));
    t.add(Triple.link("_:r1", OWL + "someValuesFrom", d));
    t.add(Triple.text(c, RDFS + "label", "Charlie", "en"));
    t.add(Triple.link(c, RDFS + "subClassOf", a));
    t.add(Triple.link(c, RDFS + "subClassOf", d));
    // C part_of some D: a partonomy edge where one is configured, repeating C subClassOf D.
    t.add(Triple.link(c, RDFS + "subClassOf", "_:r2"));
    t.add(Triple.link("_:r2", RDF + "type", OWL + "Restriction"));
    t.add(Triple.link("_:r2", OWL + "onProperty", PART_OF));
    t.add(Triple.link("_:r2", OWL + "someValuesFrom", d));
    t.add(Triple.text(d, RDFS + "label", "Delta", "en"));
    // E is a named equivalent of B, which shares B's parents when equivalences are expanded.
    t.add(Triple.text(e, RDFS + "label", "Echo", "en"));
    t.add(Triple.link(e, OWL + "equivalentClass", b));
    t.add(Triple.text(old, RDFS + "label", "Old", "en"));
    t.add(Triple.typed(old, OWL + "deprecated", "true", XSD + "boolean"));
    t.add(Triple.typed(old, OWL + "deprecated", "false", XSD + "boolean"));
    t.add(Triple.link(old, TERM_REPLACED_BY, EX + "New3"));
    t.add(Triple.link(old, TERM_REPLACED_BY, EX + "New1"));
    t.add(Triple.link(old, TERM_REPLACED_BY, EX + "New2"));
    t.add(Triple.link(old, RDFS + "subClassOf", a));
    t.add(Triple.text(EX + "New1", RDFS + "label", "New one", "en"));
    t.add(Triple.text(EX + "New2", RDFS + "label", "New two", "en"));
    // New3 has no label, so it takes its IRI fragment.
    t.add(Triple.link(PART_OF, RDF + "type", OWL + "ObjectProperty"));
    t.add(Triple.text(PART_OF, RDFS + "label", "part of", "en"));
    t.add(Triple.text(PART_OF, RDFS + "label", "is part of", "en"));
    t.add(Triple.link(PART_OF, RDFS + "subPropertyOf", EX + "overlaps"));
    t.add(Triple.link(EX + "overlaps", RDF + "type", OWL + "ObjectProperty"));
    t.add(Triple.link(note, RDF + "type", OWL + "AnnotationProperty"));
    t.add(Triple.text(note, RDFS + "label", "remark", "en"));
    t.add(Triple.text(note, RDFS + "label", "note", "en"));
    t.add(Triple.typed(note, OWL + "deprecated", "true", XSD + "boolean"));
    return t;
  }

  @Test
  void owlExtractionDoesNotDependOnTheOrderOfTheModel() throws Exception {
    Path file = write("owl-model.ttl", turtle(owlRelease()));
    Fingerprint plain = assertModelOrderFree(file, "DET",
        (o, order, s) -> new OwlHierarchyExtractor().extract(o, order, s));
    // With no source order, tied labels go to the code-point smallest name.
    assertEquals(EX + "A\tAleph\tfalse\tnull", plain.concept(EX + "A"));
    assertEquals(EX + "B\tBeta\tfalse\tnull", plain.concept(EX + "B"));
    assertEquals(EX + "Old\tOld\ttrue\t" + EX + "New1", plain.concept(EX + "Old"));
    assertEquals(EX + "New3\tNew3\tfalse\tnull", plain.concept(EX + "New3"));
    assertEquals("rdfs:subClassOf", plain.edgePredicate(EX + "B", EX + "A"));
    assertEquals("rdfs:subClassOf", plain.edgePredicate(EX + "C", EX + "D"));
    assertTrue(plain.properties().stream().anyMatch(p -> p.contains(PART_OF) && p.contains("is part of")),
        plain.properties().toString());

    Fingerprint partonomy = assertModelOrderFree(file, "BTO",
        (o, order, s) -> new OwlHierarchyExtractor(Set.of(IRI.create(PART_OF))).extract(o, order, s));
    assertEquals("rdfs:subClassOf", partonomy.edgePredicate(EX + "C", EX + "D"));
    assertEquals("rdfs:subClassOf", partonomy.edgePredicate(EX + "B", EX + "A"));

    Fingerprint expanded = assertModelOrderFree(file, "KTAO",
        (o, order, s) -> new OwlHierarchyExtractor(Set.of(), true).extract(o, order, s));
    assertEquals("owl:equivalentClass:substitution", expanded.edgePredicate(EX + "E", EX + "A"));
  }

  @Test
  void owlExtractionDoesNotDependOnTheOrderOfTheDocument() throws Exception {
    for (Map.Entry<String, Function<List<Triple>, String>> syntax
        : Map.<String, Function<List<Triple>, String>>of("ttl", ExtractionDeterminismTest::turtle,
            "rdf", ExtractionDeterminismTest::rdfXml).entrySet()) {
      for (String acronym : List.of("DET", "BTO", "KTAO")) {
        Fingerprint fingerprint = assertDocumentOrderFree("owl-" + acronym + "." + syntax.getKey(), owlRelease(),
            syntax.getValue(), acronym, "OWL");
        // The source order decides between tied labels: the first stated wins.
        assertEquals(EX + "A\tAlpha\tfalse\tnull", fingerprint.concept(EX + "A"), syntax.getKey());
        assertEquals(EX + "Old\tOld\ttrue\t" + EX + "New1", fingerprint.concept(EX + "Old"), syntax.getKey());
        assertEquals("rdfs:subClassOf", fingerprint.edgePredicate(EX + "B", EX + "A"), syntax.getKey());
        assertTrue(fingerprint.properties().stream().anyMatch(p -> p.contains(PART_OF) && p.contains("part of")));
      }
    }
  }

  @Test
  void theTurtleAndRdfXmlRenderingsOfOneReleaseShareAVersionId() throws Exception {
    Fingerprint ttl = ingest(write("same.ttl", turtle(owlRelease())), "DET", "OWL");
    Fingerprint rdf = ingest(write("same.rdf", rdfXml(owlRelease())), "DET", "OWL");
    assertEquals(ttl, rdf);
  }

  /* ------------------------------------------------------------------------------------------
   * OBO
   * ---------------------------------------------------------------------------------------- */

  /** An OBO stanza: its header, its {@code id} clause, and the clauses after it. */
  private record Stanza(String header, String id, List<String> clauses) {}

  private static List<Stanza> oboRelease() {
    return List.of(
        new Stanza("[Term]", "DET:0000001", List.of("name: root thing", "def: \"The top.\" []",
            "synonym: \"top\" EXACT []", "synonym: \"summit\" RELATED []", "xref: EX:1", "xref: EX:2")),
        new Stanza("[Term]", "DET:0000002", List.of("name: child", "is_a: DET:0000001",
            "intersection_of: DET:0000001", "intersection_of: part_of DET:0000004",
            "relationship: part_of DET:0000004", "is_a: DET:0000004")),
        new Stanza("[Term]", "DET:0000003", List.of("name: old term", "is_obsolete: true",
            "replaced_by: DET:0000007", "replaced_by: DET:0000005", "replaced_by: DET:0000006",
            "consider: DET:0000001")),
        new Stanza("[Term]", "DET:0000004", List.of("name: part", "is_a: DET:0000001")),
        new Stanza("[Term]", "DET:0000005", List.of("name: successor five")),
        new Stanza("[Term]", "DET:0000006", List.of("name: successor six")),
        new Stanza("[Term]", "DET:0000007", List.of("name: successor seven", "is_a: DET:0000001")),
        new Stanza("[Typedef]", "part_of", List.of("name: part of", "xref: BFO:0000050", "is_transitive: true")));
  }

  private static String obo(List<Stanza> stanzas, long seed) {
    StringBuilder out = new StringBuilder("format-version: 1.2\nontology: det\n");
    // Typedefs follow terms, as an OBO document lists them.
    List<Stanza> terms = reorder(stanzas.stream().filter(s -> s.header().equals("[Term]")).toList(), seed, s -> false);
    List<Stanza> typedefs = stanzas.stream().filter(s -> !s.header().equals("[Term]")).toList();
    long clauseSeed = seed;
    for (Stanza stanza : concat(terms, typedefs)) {
      out.append('\n').append(stanza.header()).append("\nid: ").append(stanza.id()).append('\n');
      for (String clause : reorder(stanza.clauses(), clauseSeed, c -> false)) {
        out.append(clause).append('\n');
      }
      clauseSeed = clauseSeed > 0 ? clauseSeed + 1 : clauseSeed;
    }
    return out.toString();
  }

  private static <T> List<T> concat(List<T> first, List<T> second) {
    List<T> all = new ArrayList<>(first);
    all.addAll(second);
    return all;
  }

  @Test
  void oboExtractionDoesNotDependOnTheOrderOfStanzasOrClauses() throws Exception {
    String child = OBO + "DET_0000002";
    for (String acronym : List.of("DET", "BTO")) {
      Map<String, Fingerprint> byOrder = new LinkedHashMap<>();
      for (long seed : ORDERS) {
        Path file = write("det-" + acronym + "-" + orderName(seed).replace(' ', '-') + ".obo", obo(oboRelease(), seed));
        byOrder.put(acronym + " " + orderName(seed), ingest(file, acronym, "OBO"));
      }
      assertAllEqual(byOrder);
      Fingerprint fingerprint = byOrder.values().iterator().next();
      // obo2owl writes replaced_by as the successor's CURIE, a literal; the smallest is kept.
      assertEquals(OBO + "DET_0000003\told term\ttrue\tDET:0000005", fingerprint.concept(OBO + "DET_0000003"));
      assertEquals("rdfs:subClassOf", fingerprint.edgePredicate(child, OBO + "DET_0000001"));
      assertEquals("rdfs:subClassOf", fingerprint.edgePredicate(child, OBO + "DET_0000004"));

      Fingerprint model = assertModelOrderFree(dir.resolve("det-" + acronym + "-as-written.obo"), acronym,
          acronym.equals("BTO")
              ? (o, order, s) -> new OwlHierarchyExtractor(Set.of(IRI.create(PART_OF))).extract(o, order, s)
              : (o, order, s) -> new OwlHierarchyExtractor().extract(o, order, s));
      assertEquals(fingerprint.labelled(), model.labelled(), "no label ties: source order changes nothing");
    }
  }

  /* ------------------------------------------------------------------------------------------
   * SKOS and relation vocabularies
   * ---------------------------------------------------------------------------------------- */

  /**
   * A SKOS vocabulary in which one pair is linked by {@code broader}, {@code broaderTransitive},
   * {@code narrower} and, for GDMT, scheme membership; an obsolete concept names three successors and
   * is deprecated both true and false; labels tie; and RxNorm-style relations are present for a
   * configuration that keeps them.
   */
  private static List<Triple> skosRelease() {
    String scheme = EX + "scheme";
    String k1 = EX + "k1";
    String k2 = EX + "k2";
    String k3 = EX + "k3";
    String k4 = EX + "k4";
    String k5 = EX + "k5";
    List<Triple> t = new ArrayList<>();
    t.add(Triple.link(scheme, RDF + "type", SKOS + "ConceptScheme"));
    t.add(Triple.text(scheme, SKOS + "prefLabel", "Scheme", "en"));
    for (String k : List.of(k1, k2, k3, k4, k5)) {
      t.add(Triple.link(k, RDF + "type", SKOS + "Concept"));
      t.add(Triple.link(k, SKOS + "inScheme", scheme));
    }
    t.add(Triple.text(k1, SKOS + "prefLabel", "One", "en"));
    t.add(Triple.text(k1, SKOS + "prefLabel", "Uno", "en"));
    t.add(Triple.text(k1, SKOS + "prefLabel", "Eins", "de"));
    t.add(Triple.text(k1, SKOS + "altLabel", "First", "en"));
    t.add(Triple.text(k1, SKOS + "altLabel", "Premier", "fr"));
    t.add(Triple.link(k1, SKOS + "topConceptOf", scheme));
    t.add(Triple.text(k2, SKOS + "prefLabel", "Two", "en"));
    t.add(Triple.link(k2, SKOS + "broader", k1));
    t.add(Triple.link(k2, SKOS + "broaderTransitive", k1));
    t.add(Triple.link(k1, SKOS + "narrower", k2));
    t.add(Triple.link(k2, RXNORM + "isa", k1));
    t.add(Triple.text(k3, SKOS + "prefLabel", "Three", "en"));
    t.add(Triple.text(k3, SKOS + "prefLabel", "Drei", "de"));
    t.add(Triple.link(k3, SKOS + "broader", k1));
    t.add(Triple.link(k3, SKOS + "broader", k2));
    t.add(Triple.link(k3, RXNORM + "isa", k2));
    t.add(Triple.link(k3, RXNORM + "has_ingredient", k5));
    t.add(Triple.link(k3, RXNORM + "has_ingredient", k1));
    t.add(Triple.link(k3, RXNORM + "has_dose_form", k5));
    t.add(Triple.text(k4, SKOS + "prefLabel", "Four", "en"));
    t.add(Triple.typed(k4, OWL + "deprecated", "true", XSD + "boolean"));
    t.add(Triple.typed(k4, OWL + "deprecated", "false", XSD + "boolean"));
    t.add(Triple.link(k4, DCT + "isReplacedBy", k5));
    t.add(Triple.link(k4, DCT + "isReplacedBy", k2));
    t.add(Triple.link(k4, DCT + "isReplacedBy", k3));
    t.add(Triple.link(k4, SKOS + "broader", k1));
    t.add(Triple.text(k5, SKOS + "prefLabel", "Five", "en"));
    t.add(Triple.text(k5, SKOS + "notation", "5", ""));
    t.add(Triple.text(k5, SKOS + "notation", "V", ""));
    t.add(Triple.text(k5, SKOS + "definition", "The fifth.", "en"));
    t.add(Triple.text(k5, SKOS + "definition", "Der fuenfte.", "de"));
    // A declared property carrying a label is a predicate of the vocabulary, never a concept.
    t.add(Triple.link(EX + "hasThing", RDF + "type", OWL + "AnnotationProperty"));
    t.add(Triple.text(EX + "hasThing", SKOS + "prefLabel", "has thing", "en"));
    t.add(Triple.text(EX + "hasThing", SKOS + "prefLabel", "has a thing", "en"));
    return t;
  }

  /** The relation configuration ingest chooses for an acronym given as SKOS. */
  private static ModelExtractor relationExtractor(String acronym) {
    HierarchyConfig config = HierarchyConfigs.forOntology(acronym).orElse(HierarchyConfig.skos());
    return (o, order, s) -> new RelationHierarchyExtractor(config).extract(o, order, s);
  }

  @Test
  void relationExtractionDoesNotDependOnTheOrderOfTheModel() throws Exception {
    Path file = write("skos-model.ttl", turtle(skosRelease()));
    for (String acronym : List.of("DETSKOS", "GDMT", "RXNORM")) {
      Fingerprint fingerprint = assertModelOrderFree(file, acronym, relationExtractor(acronym));
      assertEquals(EX + "k1\tOne\tfalse\tnull", fingerprint.concept(EX + "k1"), acronym);
      assertEquals(EX + "k4\tFour\ttrue\t" + EX + "k2", fingerprint.concept(EX + "k4"), acronym);
      assertEquals("hierarchy", fingerprint.edgePredicate(EX + "k2", EX + "k1"), acronym);
      assertEquals(null, fingerprint.concept(EX + "hasThing"), acronym);
    }
  }

  @Test
  void relationExtractionDoesNotDependOnTheOrderOfTheDocument() throws Exception {
    for (String acronym : List.of("DETSKOS", "GDMT", "RXNORM")) {
      Fingerprint ttl = assertDocumentOrderFree("skos-" + acronym + ".ttl", skosRelease(),
          ExtractionDeterminismTest::turtle, acronym, "SKOS");
      Fingerprint rdf = assertDocumentOrderFree("skos-" + acronym + ".rdf", skosRelease(),
          ExtractionDeterminismTest::rdfXml, acronym, "SKOS");
      assertEquals(ttl, rdf, acronym + ": Turtle and RDF/XML give one release");
      assertEquals(EX + "k4\tFour\ttrue\t" + EX + "k2", ttl.concept(EX + "k4"), acronym);
      if (acronym.equals("RXNORM")) {
        assertTrue(ttl.relations().contains(EX + "k3\t" + RXNORM + "has_ingredient\t" + EX + "k1"));
      }
    }
  }

  /**
   * A SKOS vocabulary, FAST's shape, in which some concepts carry only {@code rdfs:label}: tied
   * English names, a name in another language stated first, an untagged name, a list packed into one
   * literal, and a concept carrying both predicates. The scheme, the ontology header and a publishing
   * authority carry {@code rdfs:label} as well and are not concepts.
   */
  private static List<Triple> rdfsLabelledSkosRelease() {
    String scheme = EX + "fast";
    String lcsh = EX + "lcsh";
    String tied = EX + "tied";
    String listed = EX + "listed";
    String both = EX + "both";
    String child = EX + "child";
    List<Triple> t = new ArrayList<>();
    t.add(Triple.link("http://example.org/det", RDF + "type", OWL + "Ontology"));
    t.add(Triple.text("http://example.org/det", RDFS + "label", "Determinism", "en"));
    t.add(Triple.link(scheme, RDF + "type", SKOS + "ConceptScheme"));
    t.add(Triple.text(scheme, RDFS + "label", "FAST", "en"));
    t.add(Triple.text(EX + "oclc", RDFS + "label", "OCLC", ""));
    t.add(Triple.link(EX + "oclc", DCT + "publisher", scheme));
    for (String k : List.of(lcsh, tied, listed, both)) {
      t.add(Triple.link(k, RDF + "type", SKOS + "Concept"));
    }
    t.add(Triple.text(lcsh, RDFS + "label", "World beat (Music)", ""));
    t.add(Triple.text(tied, RDFS + "label", "Chanson", "fr"));
    t.add(Triple.text(tied, RDFS + "label", "Apple", "en"));
    t.add(Triple.text(tied, RDFS + "label", "Zebra", "en"));
    t.add(Triple.text(tied, RDFS + "label", "Zebra", "de"));
    t.add(Triple.text(listed, RDFS + "label", "Rhinitis\nCoryza", "en"));
    t.add(Triple.text(listed, RDFS + "label", "Common cold", "en"));
    t.add(Triple.text(both, RDFS + "label", "Cat", "en"));
    t.add(Triple.text(both, SKOS + "prefLabel", "Katze", "de"));
    t.add(Triple.text(both, SKOS + "prefLabel", "Mieze", "de"));
    t.add(Triple.link(child, SKOS + "broader", tied));
    t.add(Triple.text(child, RDFS + "label", "Kitten", "en"));
    t.add(Triple.link(lcsh, SKOS + "relatedMatch", both));
    return t;
  }

  @Test
  void rdfsLabelNamesDoNotDependOnOrder() throws Exception {
    Path file = write("skos-rdfs-model.ttl", turtle(rdfsLabelledSkosRelease()));
    for (String acronym : List.of("DETSKOS", "GDMT")) {
      Fingerprint model = assertModelOrderFree(file, acronym, relationExtractor(acronym));
      Fingerprint ttl = assertDocumentOrderFree("skos-rdfs-" + acronym + ".ttl", rdfsLabelledSkosRelease(),
          ExtractionDeterminismTest::turtle, acronym, "SKOS");
      Fingerprint rdf = assertDocumentOrderFree("skos-rdfs-" + acronym + ".rdf", rdfsLabelledSkosRelease(),
          ExtractionDeterminismTest::rdfXml, acronym, "SKOS");
      assertEquals(ttl, rdf, acronym + ": Turtle and RDF/XML give one release");
      // No tie here depends on source order, so the model and the document agree in all three hashes.
      for (Fingerprint f : List.of(ttl, rdf)) {
        assertEquals(model.labelled(), f.labelled(), acronym + " labelled hash");
        assertEquals(model.structural(), f.structural(), acronym + " structural hash");
        assertEquals(model.allNames(), f.allNames(), acronym + " all-names hash");
        assertEquals(model.concepts(), f.concepts(), acronym);
      }
      assertEquals(EX + "lcsh\tWorld beat (Music)\tfalse\tnull", ttl.concept(EX + "lcsh"), acronym);
      assertEquals(EX + "tied\tApple\tfalse\tnull", ttl.concept(EX + "tied"), acronym);
      assertEquals(EX + "listed\tCommon cold\tfalse\tnull", ttl.concept(EX + "listed"), acronym);
      assertEquals(EX + "both\tKatze\tfalse\tnull", ttl.concept(EX + "both"), acronym);
      assertEquals(EX + "child\tKitten\tfalse\tnull", ttl.concept(EX + "child"), acronym);
      assertEquals(List.of(EX + "both", EX + "child", EX + "lcsh", EX + "listed", EX + "tied"),
          ttl.concepts().stream().map(c -> c.substring(0, c.indexOf('\t'))).toList(), acronym);
    }
  }

  /** A MADS vocabulary: membership asserted both ways, broader and narrower both, tied labels. */
  private static List<Triple> madsRelease() {
    String audio = MEDIA + "/s";
    String computer = MEDIA + "/c";
    String video = MEDIA + "/v";
    List<Triple> t = new ArrayList<>();
    t.add(Triple.link(MEDIA, RDF + "type", MADS + "MADSScheme"));
    t.add(Triple.text(MEDIA, MADS + "authoritativeLabel", "Media Types", "en"));
    for (String member : List.of(audio, computer, video)) {
      t.add(Triple.link(MEDIA, MADS + "hasMADSSchemeMember", member));
      t.add(Triple.link(member, MADS + "isMemberOfMADSScheme", MEDIA));
      t.add(Triple.link(member, RDF + "type", MADS + "Authority"));
    }
    t.add(Triple.text(audio, MADS + "authoritativeLabel", "audio", ""));
    t.add(Triple.text(audio, MADS + "authoritativeLabel", "Audio", ""));
    t.add(Triple.text(computer, MADS + "authoritativeLabel", "computer", ""));
    t.add(Triple.link(computer, MADS + "hasBroaderAuthority", audio));
    t.add(Triple.link(audio, MADS + "hasNarrowerAuthority", computer));
    t.add(Triple.text(video, MADS + "authoritativeLabel", "video", "en"));
    t.add(Triple.text(video, MADS + "authoritativeLabel", "unmediated", "en"));
    t.add(Triple.text(EX + "loc", MADS + "authoritativeLabel", "Library of Congress", ""));
    return t;
  }

  @Test
  void madsExtractionDoesNotDependOnOrderEvenWithoutARecordedLabelOrder() throws Exception {
    // SourceOrder records no mads:authoritativeLabel, so its ties fall to code-point order and every
    // statement, labels included, is free to move.
    Fingerprint document = assertDocumentOrderFree("lc-media.nt", madsRelease(),
        ExtractionDeterminismTest::nTriples, "LC-MEDIA", "SKOS");
    Fingerprint model = assertModelOrderFree(dir.resolve("lc-media.nt-as-written"), "LC-MEDIA",
        (o, order, s) -> new LcMediaHierarchyExtractor().extract(o, order, s));
    assertEquals(document, model);
    assertEquals(MEDIA + "/s\tAudio\tfalse\tnull", document.concept(MEDIA + "/s"));
    assertEquals("hierarchy", document.edgePredicate(MEDIA + "/c", MEDIA + "/s"));
    assertEquals(null, document.concept(EX + "loc"));
    for (long seed : ORDERS) {
      List<Triple> shuffled = new ArrayList<>(madsRelease());
      Collections.shuffle(shuffled, new Random(seed));
      assertEquals(document, ingest(write("lc-media-free-" + seed + ".nt", nTriples(shuffled)), "LC-MEDIA", "SKOS"));
    }
  }

  /* ------------------------------------------------------------------------------------------
   * FHIR
   * ---------------------------------------------------------------------------------------- */

  private static final String CODE_SYSTEM = "http://example.org/fhir/CodeSystem/det";

  /**
   * A CodeSystem with a code listed under two parents, once retired and once not; a retired code
   * naming three successors among other properties; and designations in several languages.
   */
  private static ObjectNode codeSystem() {
    ObjectNode cs = JSON.createObjectNode().put("resourceType", "CodeSystem").put("url", CODE_SYSTEM)
        .put("version", "1").put("name", "Det").put("status", "active").put("content", "complete");
    ArrayNode top = cs.putArray("concept");
    ObjectNode root = concept(top, "root", "Root");
    root.put("definition", "The root.");
    ArrayNode designations = root.putArray("designation");
    designations.addObject().put("language", "en").put("value", "Root").putObject("use").put("code", "display");
    designations.addObject().put("language", "de").put("value", "Wurzel");
    designations.addObject().put("language", "fr").put("value", "Racine");
    ArrayNode underRoot = root.putArray("concept");
    concept(underRoot, "a", "A").putArray("property").addObject().put("code", "status").put("valueCode", "active");
    ArrayNode oldProperties = concept(underRoot, "old", "Old").putArray("property");
    oldProperties.addObject().put("code", "status").put("valueCode", "retired");
    oldProperties.addObject().put("code", "replacedBy").put("valueCode", "z");
    oldProperties.addObject().put("code", "replacedBy").put("valueCode", "b");
    oldProperties.addObject().put("code", "replacedBy").put("valueCode", "m");
    oldProperties.addObject().put("code", "notSelectable").put("valueBoolean", true);
    concept(underRoot, "dup", "Duplicate").putArray("property").addObject().put("code", "deprecated")
        .put("valueBoolean", true);
    ArrayNode underOther = concept(top, "other", "Other").putArray("concept");
    concept(underOther, "dup", "Duplicate");
    for (String code : List.of("b", "m", "z")) {
      concept(underOther, code, code.toUpperCase(java.util.Locale.ROOT));
    }
    return cs;
  }

  private static ObjectNode concept(ArrayNode into, String code, String display) {
    return into.addObject().put("code", code).put("display", display);
  }

  /** {@code node} with every array beneath it reordered. */
  private static JsonNode reorderArrays(JsonNode node, long seed, Random random) {
    if (node instanceof ObjectNode object) {
      ObjectNode copy = JSON.createObjectNode();
      object.fields().forEachRemaining(f -> copy.set(f.getKey(), reorderArrays(f.getValue(), seed, random)));
      return copy;
    }
    if (node instanceof ArrayNode array) {
      List<JsonNode> items = new ArrayList<>();
      array.forEach(item -> items.add(reorderArrays(item, seed, random)));
      if (seed == REVERSED) {
        Collections.reverse(items);
      } else if (seed != AS_WRITTEN) {
        Collections.shuffle(items, random);
      }
      ArrayNode copy = JSON.createArrayNode();
      items.forEach(copy::add);
      return copy;
    }
    return node;
  }

  private static Fingerprint fhir(byte[] json) throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      FhirCodeSystemExtractor.Extracted extracted =
          FhirCodeSystemExtractor.extract(json, store, false).orElseThrow();
      Fingerprint fingerprint = Fingerprint.of(store);
      assertEquals(SnapshotStore.CONTENT_FORMAT_V2, store.contentFormat(), "a FHIR extraction names the current form");
      assertEquals(fingerprint.labelled(), extracted.versionId());
      return fingerprint;
    }
  }

  @Test
  void fhirExtractionDoesNotDependOnTheOrderOfTheResourceArrays() throws Exception {
    Map<String, Fingerprint> byOrder = new LinkedHashMap<>();
    for (long seed : ORDERS) {
      JsonNode reordered = reorderArrays(codeSystem(), seed, new Random(seed));
      byOrder.put("fhir " + orderName(seed), fhir(JSON.writeValueAsBytes(reordered)));
    }
    assertAllEqual(byOrder);
    Fingerprint fingerprint = byOrder.values().iterator().next();
    assertEquals(CODE_SYSTEM + "#old\tOld\ttrue\t" + CODE_SYSTEM + "#b", fingerprint.concept(CODE_SYSTEM + "#old"));
    assertEquals(CODE_SYSTEM + "#dup\tDuplicate\ttrue\tnull", fingerprint.concept(CODE_SYSTEM + "#dup"));
    assertEquals("rdfs:subClassOf", fingerprint.edgePredicate(CODE_SYSTEM + "#dup", CODE_SYSTEM + "#root"));
    assertEquals("rdfs:subClassOf", fingerprint.edgePredicate(CODE_SYSTEM + "#dup", CODE_SYSTEM + "#other"));
  }

  /* ------------------------------------------------------------------------------------------
   * EPA PFAS
   * ---------------------------------------------------------------------------------------- */

  private static ObjectNode epaArchive() {
    ObjectNode archive = JSON.createObjectNode().put("format", EpaPfasSource.FORMAT).put("schemaVersion", 1)
        .put("collectionIri", EpaPfasSource.COLLECTION_IRI);
    ArrayNode chemicals = archive.putArray("chemicals");
    String[][] rows = {
        {"DTXSID3031864", "335-67-1", "PFOA", "Perfluorooctanoic acid"},
        {"DTXSID8031865", "1763-23-1", "PFOS", "Perfluorooctanesulfonic acid"},
        {"DTXSID7040150", "375-22-4", "PFBA", "Perfluorobutanoic acid"}};
    for (String[] row : rows) {
      ObjectNode chemical = chemicals.addObject().put("dtxsid", row[0]).put("casrn", row[1]).put("label", row[2]);
      ArrayNode names = chemical.putArray("names");
      names.add(row[1]).add(row[2]).add(row[3]).add(row[0]);
    }
    ArrayNode sets = archive.putArray("sets");
    ArrayNode first = sets.addObject().put("iri", EpaPfasSource.COLLECTION_IRI + "/533").put("label", "Method 533")
        .putArray("members");
    first.add(rows[0][0]).add(rows[1][0]);
    ArrayNode second = sets.addObject().put("iri", EpaPfasSource.COLLECTION_IRI + "/537-1")
        .put("label", "Method 537.1").putArray("members");
    second.add(rows[1][0]).add(rows[2][0]);
    ArrayNode combined = sets.addObject().put("iri", EpaPfasSource.COMBINED_IRI).put("label", "Combined")
        .putArray("members");
    for (String[] row : rows) {
      combined.add(row[0]);
    }
    return archive;
  }

  @Test
  void epaExtractionDoesNotDependOnTheOrderOfTheArchive() throws Exception {
    Map<String, Fingerprint> byOrder = new LinkedHashMap<>();
    for (long seed : ORDERS) {
      Path file = dir.resolve("epa-" + orderName(seed).replace(' ', '-') + ".json");
      Files.write(file, JSON.writeValueAsBytes(reorderArrays(epaArchive(), seed, new Random(seed))));
      try (SnapshotStore store = SnapshotStore.openInMemory()) {
        store.initSchema();
        EpaPfasExtractor.extract(file, store);
        byOrder.put("epa " + orderName(seed), Fingerprint.of(store));
      }
    }
    assertAllEqual(byOrder);
    Fingerprint fingerprint = byOrder.values().iterator().next();
    assertEquals("value-set:member",
        fingerprint.edgePredicate(EpaPfasSource.CHEMICAL_IRI + "DTXSID8031865", EpaPfasSource.COMBINED_IRI));
    assertEquals(fingerprint.labelled(), fingerprint.allNames(), "the collection hashes all of its names");
  }

  /* ------------------------------------------------------------------------------------------
   * Real releases
   * ---------------------------------------------------------------------------------------- */

  /**
   * A small open-licence release kept under {@code determinism/}, with the acronym and format ingest
   * reads it under, the version id it was served under, which is its identity in the original form, and its
   * identity in the current form, which ingest now mints and the content-format cutover registers it under.
   */
  private record Release(String resource, String acronym, String format, String versionId, String currentId) {}

  private static final List<Release> RELEASES = List.of(
      // FlyBase Development, OBO, CC BY 4.0.
      new Release("fb-dv.obo.gz", "FB-DV", "OBO",
          "02916fd4bdcca026148af8d4fc56ae7324c8bc2bae2e69d4d4388aeeb4a7d81c",
          "e31195c060ad958bfcdb36bf0b088d279202256e0d7a38dd9d3eeb5525326cd3"),
      // Information Artifact Ontology, OWL in RDF/XML, CC BY 4.0.
      new Release("iao.owl.gz", "IAO", "OWL",
          "fd84d108873fa20060509940fdbf72834afc2f591e123c13c7353ccfeabfdf4f",
          "08099d06d1f61ce70c4cff9c25ccd13e67b8316f2be27469a43fb835250af7e2"),
      // IAML Medium of Performance, SKOS in Turtle with labels in many languages, CC BY 4.0.
      new Release("iaml-mop.ttl.gz", "IAML-MOP", "SKOS",
          "fd85f75aa385d0a9814bdf0490e3e39644fefa50d584bea62d88ae3db6c2d9a9",
          "2f20b8254750e439d21779ed61018a938f2deedf8dc09ec8eecaf7a173bc601e"),
      // DOREMUS Keys, SKOS in RDF/XML with labels in five languages, CC BY 4.0.
      new Release("doremus-keys.rdf.gz", "DOREMUS-KEYS", "SKOS",
          "0a7dcfb55636ca8d68dce71dfc54b2b6b5fe6f5fde54dda661083c466d0288b6",
          "b6506585111f78b086e9889a3d75c61d52e17291d238fd25823ec9d36eb9fc77"),
      // Library of Congress Media Types, MADS in N-Triples, public domain.
      new Release("lc-media.nt.gz", "LC-MEDIA", "SKOS",
          "db3b7f1224ceb1b1ebbd83a6d19d5ecf42730358e85cca28c88cda24a0c73836",
          "613040728279339501200a4ed1c45443adeda287e3f3d2e807f770784f9313e8"));

  private Path unpack(String resource) throws IOException {
    Path file = dir.resolve(resource.substring(0, resource.length() - ".gz".length()));
    try (InputStream packed = Objects.requireNonNull(getClass().getResourceAsStream("/determinism/" + resource),
        resource);
         InputStream in = new GZIPInputStream(packed)) {
      Files.copy(in, file);
    }
    return file;
  }

  @Test
  void oboTermAndQualifierHaveSeparateNamespacesInBothOrders() throws Exception {
    String header = "format-version: 1.4\nontology: review\n\n";
    String term = "[Term]\nid: customtag\nname: example\n\n";
    String other = "[Term]\nid: TEST:123\nname: name\nis_a: TEST:001 {customtag=\"marker\"}\n\n";
    Fingerprint first = ingest(write("first.obo", header + term + other), "DET", "OBO");
    Fingerprint last = ingest(write("last.obo", header + other + term), "DET", "OBO");
    assertEquals(first, last);
    assertNotNull(first.concept(OBO + "review#customtag"));
    assertTrue(first.properties().stream().anyMatch(row ->
        row.contains("http://www.geneontology.org/formats/oboInOwl#customtag")));
  }

  @Test
  void lossyOboTermIdsDoNotBecomeOneConcept() throws Exception {
    String header = "format-version: 1.4\nontology: review\n\n";
    String terms = "[Term]\nid: TEST:α\nname: first\n\n[Term]\nid: TEST:β\nname: second\n";
    Path file = write("lossy.obo", header + terms);
    IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ingest(file, "DET", "OBO"));
    assertTrue(error.getMessage().contains("Lossy OBO"));
  }

  @Test
  void lossyUndeclaredOboReferencesCannotCoalesce() throws Exception {
    String header = "format-version: 1.4\nontology: review\n\n";
    String term = "[Term]\nid: TEST:123\nname: example\nis_a: TEST:α\nis_a: TEST:β\n";
    Path file = write("refs.obo", header + term);
    IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ingest(file, "DET", "OBO"));
    assertTrue(error.getMessage().contains("Lossy OBO"));
  }

  @Test
  void distinctDeclaredIdsCannotSilentlyCoalesce() throws Exception {
    String header = "format-version: 1.4\nontology: review\n\n";
    String terms = "[Term]\nid: TEST:123\nname: first\n\n[Term]\nid: " + OBO + "TEST_123\nname: second\n";
    Path file = write("collision.obo", header + terms);
    IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ingest(file, "DET", "OBO"));
    assertTrue(error.getMessage().contains("share an IRI"));
  }

  @Test
  void generatedIdentifiersCannotServeAsNamedEntities() {
    for (String id : List.of("http://org.semanticweb.owlapi/error#Error42", "_:genid1")) {
      assertThrows(IllegalArgumentException.class, () -> OwlHierarchyExtractor.requireNamedIdentifier(IRI.create(id)));
    }
    OwlHierarchyExtractor.requireNamedIdentifier(IRI.create("https://example.org/error#Error42"));
  }


  @Test
  void eachRealReleaseExtractsTwiceAndKeepsArchivedIdentitiesReadable() throws Exception {
    for (Release release : RELEASES) {
      Path file = unpack(release.resource());
      Fingerprint first = ingest(file, release.acronym(), release.format());
      Fingerprint second = ingest(file, release.acronym(), release.format());
      assertEquals(first, second, release.acronym() + " extracted twice");
      if ("FB-DV".equals(release.acronym())) {
        // The public OBO fixture yields two different property metadata rows under OWLAPI 5.
        // Verify old IDs from the archived projection, never from the new row set.
        try (var archived = SnapshotStore.openForRead(unpack("fb-dv-v4.sqlite.gz").toString())) {
          assertEquals(release.versionId(), archived.normalizedContentHashV1(true));
          assertEquals(release.currentId(), archived.normalizedContentHashV2(true));
          assertEquals(archived.conceptCount(), first.concepts().size());
        }
        assertEquals("571d4aaaf0e62d7d60e39b9b5eab3c3c9357f2d860fb3a0fbeb08d15d93c6d01", first.original());
        assertEquals("13d8c3e82890a9fdc43f5d8c35ac00771a4e813f2fce063327fb1a4365de6110", first.labelled());
      } else {
        assertEquals(release.versionId(), first.original(), release.acronym() + "'s served version id");
        assertEquals(release.currentId(), first.labelled(), release.acronym() + "'s identity in the current form");
      }
      assertTrue(first.concepts().size() >= 10, release.acronym() + " " + first.concepts().size());
    }
  }

  @Test
  void eachRealReleaseExtractsTheSameWhateverOrderItsModelIsReadIn() throws Exception {
    for (Release release : RELEASES) {
      Path file = unpack(release.resource());
      ModelExtractor extractor = release.acronym().equals("LC-MEDIA")
          ? (o, order, s) -> new LcMediaHierarchyExtractor().extract(o, order, s)
          : release.format().equals("SKOS")
              ? relationExtractor(release.acronym())
              : (o, order, s) -> new OwlHierarchyExtractor().extract(o, order, s);
      Fingerprint fingerprint = assertModelOrderFree(file, release.acronym(), extractor);
      assertFalse(fingerprint.concepts().isEmpty(), release.acronym());
    }
  }

  /**
   * The version id ingest gave HL7 R4's v3-RoleClass (CC0) in the original form, held here as the served ids are,
   * and the identity ingest now mints for it in the current form.
   */
  private static final String ROLE_CLASS_VERSION_ID =
      "c1fa739b2b2c30c11d92116fee941580f909eac9dcea7079c67a6b7a4d620b2c";
  private static final String ROLE_CLASS_CURRENT_ID =
      "f17ebef383c3cf8d46470f2d7b2e6f0ea3dba0006265f355b5aeef5e2fa52439";

  @Test
  void aRealFhirCodeSystemExtractsTwiceAndInAnyArrayOrderToOneVersionId() throws Exception {
    byte[] json = Files.readAllBytes(unpack("fhir-r4-v3-RoleClass.json.gz"));
    Fingerprint first = fhir(json);
    assertEquals(first, fhir(json), "v3-RoleClass extracted twice");
    assertEquals(ROLE_CLASS_VERSION_ID, first.original());
    assertEquals(ROLE_CLASS_CURRENT_ID, first.labelled());
    assertTrue(first.edges().size() > 100, "v3-RoleClass is a hierarchy");
    // Its concepts and their properties are distinct, so no reordering of its arrays changes a row.
    JsonNode parsed = JSON.readTree(json);
    for (long seed : ORDERS) {
      byte[] reordered = JSON.writeValueAsBytes(reorderArrays(parsed, seed, new Random(seed)));
      assertEquals(first, fhir(reordered), "v3-RoleClass " + orderName(seed));
    }
    assertNotNull(first.concept("http://terminology.hl7.org/CodeSystem/v3-RoleClass#ROL"));
  }

  /** Probing the all-names hash leaves the snapshot's own identity as it was. */
  @Test
  void theFingerprintRestoresTheAllNamesFlagItProbes() throws Exception {
    try (SnapshotStore store = SnapshotStore.openInMemory()) {
      store.initSchema();
      store.addConcept(EX + "x", "X");
      store.addLabels(List.of(new SnapshotStore.LabelRow(EX + "x", "skos:altLabel", "en", "Ex")));
      store.materialize();
      String before = store.normalizedContentHash(true);
      Fingerprint fingerprint = Fingerprint.of(store);
      assertEquals(before, store.normalizedContentHash(true));
      // A store that names no form is identified in the original form.
      assertEquals(SnapshotStore.CONTENT_FORMAT_V1, store.contentFormat());
      assertEquals(before, fingerprint.original());
      assertNotEquals(fingerprint.labelled(), fingerprint.allNames(), "a synonym moves the all-names hash");
      assertEquals(List.of(new SnapshotStore.LabelRow(EX + "x", "skos:altLabel", "en", "Ex").toString()),
          fingerprint.labels());
    }
  }
}
