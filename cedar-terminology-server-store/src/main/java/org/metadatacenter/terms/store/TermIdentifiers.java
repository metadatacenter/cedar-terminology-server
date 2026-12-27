package org.metadatacenter.terms.store;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** Literal lookup keys. An acronym is a search scope, never evidence that it owns an IRI. */
public final class TermIdentifiers {
  private static final Pattern SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9+.\\-]*:\\S+");
  private static final Pattern OBO = Pattern.compile("([A-Za-z][A-Za-z0-9]*)[:_]([0-9]+)");

  /**
   * The vocabularies whose terms are addressed by a reviewed prefix and the vocabulary's own code,
   * by the acronym a reader writes before the code. These are the BioPortal entries of
   * {@code registry.json} with a plain suffix, and a test holds the two lists equal.
   */
  public static final Map<String, String> CODE_PREFIXES = Map.ofEntries(
      Map.entry("SNOMEDCT", "http://purl.bioontology.org/ontology/SNOMEDCT/"),
      Map.entry("LOINC", "http://purl.bioontology.org/ontology/LNC/"),
      Map.entry("NCIT", "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#"),
      Map.entry("ICD10", "http://purl.bioontology.org/ontology/ICD10/"),
      Map.entry("ICD10CM", "http://purl.bioontology.org/ontology/ICD10CM/"),
      Map.entry("ICD10PCS", "http://purl.bioontology.org/ontology/ICD10PCS/"),
      Map.entry("RXNORM", "http://purl.bioontology.org/ontology/RXNORM/"),
      Map.entry("DCM", "http://dicom.nema.org/resources/ontology/DCM/"),
      Map.entry("MESH", "http://purl.bioontology.org/ontology/MESH/"),
      Map.entry("ATC", "http://purl.bioontology.org/ontology/ATC/"),
      Map.entry("CPT", "http://purl.bioontology.org/ontology/CPT/"));

  private static final Pattern PREFIXED_CODE = Pattern.compile("([A-Za-z][A-Za-z0-9]*):([A-Za-z0-9][A-Za-z0-9.\\-]*)");

  /**
   * The shapes of a bare code that identify its vocabulary, with the acronym of that vocabulary.
   * A shorter code reads as a word as often as not: "P53" is a protein and an ICD-10 code, and
   * "1191" a number in a hundred vocabularies. Those are found with the vocabulary's acronym.
   */
  private static final List<Map.Entry<String, Pattern>> BARE_CODES = List.of(
      Map.entry("NCIT", Pattern.compile("[Cc][0-9]{4,}")),
      Map.entry("MESH", Pattern.compile("[CcDd][0-9]{6,}")),
      Map.entry("LOINC", Pattern.compile("[0-9]{1,6}-[0-9]")),
      Map.entry("ICD10CM", Pattern.compile("[A-Za-z][0-9][0-9A-Za-z]\\.[0-9A-Za-z]{1,4}")));

  private TermIdentifiers() {}

  /**
   * Preserve escaping and leading zeroes. Numeric OBO spellings have one conventional
   * expansion, and a code of a vocabulary in {@link #CODE_PREFIXES} has that vocabulary's.
   * Also keep the literal in case a source actually stores it. No suffix scan, URL decoding,
   * namespace guessing or substitution of an ontology for its imports.
   */
  public static List<String> exactIris(@Nullable String query) {
    if (query == null || query.isEmpty()) return List.of();
    Set<String> iris = new LinkedHashSet<>();
    if (SCHEME.matcher(query).matches()) iris.add(query);
    var compact = OBO.matcher(query);
    if (compact.matches()) {
      iris.add(query);
      iris.add("http://purl.obolibrary.org/obo/" + compact.group(1) + "_" + compact.group(2));
    }
    String prefixed = prefixedCodeIri(query);
    if (prefixed != null) iris.add(prefixed);
    for (var bare : BARE_CODES) {
      if (bare.getValue().matcher(query).matches()) {
        iris.add(CODE_PREFIXES.get(bare.getKey()) + query.toUpperCase(Locale.ROOT));
      }
    }
    return List.copyOf(iris);
  }

  /**
   * What one release is searched for: the address of a code written after its vocabulary's acronym,
   * else the text itself. A release matches a code against the end of its own addresses, which the
   * acronym is no part of.
   */
  static String inOneRelease(String query) {
    String iri = prefixedCodeIri(query);
    return iri == null ? query : iri;
  }

  /** The address of a code such as "NCIT:C3224". These vocabularies issue their codes in capitals. */
  private static @Nullable String prefixedCodeIri(String query) {
    var prefixed = PREFIXED_CODE.matcher(query);
    if (!prefixed.matches()) return null;
    String prefix = CODE_PREFIXES.get(prefixed.group(1).toUpperCase(Locale.ROOT));
    return prefix == null ? null : prefix + prefixed.group(2).toUpperCase(Locale.ROOT);
  }
}
