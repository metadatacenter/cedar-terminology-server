package org.metadatacenter.terms.store;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Decides whether a given ontology {@code acronym} is the defining (native) source for a term IRI,
 * rather than an importing or aggregating vocabulary.
 *
 * <p>Two rules:
 * <ol>
 *   <li>OBO term IRIs ({@code .../obo/<PREFIX>_<local>}) are owned only by the acronym matching the
 *       OBO id ({@link OntologyIri#isOboOwner}) or explicitly carrying a registered base prefix for
 *       that term (multi-prefix OBO ontologies). Importing wrappers never match.</li>
 *   <li>Non-OBO term IRIs match when they start with a non-placeholder base prefix registered to
 *       {@code acronym} (from {@code ontology_base_prefix}).</li>
 * </ol>
 */
public final class DefiningOntologyMatcher {

  // OPD-NAMBOBI also uses this scheme IRI but its members form a disjoint vocabulary.
  public static final String GDMT_SCHEME = "http://vocab.fairdatacollective.org/gdmt/";

  // GFF-M4M and M4M-CHAR reuse the same numeric identifiers for different concepts.
  // A partial catalog or an older prefix cache can make this root look unique.
  private static final String M4M_ROOT = "http://purl.org/m4m/";

  private static final Pattern OBO_TERM_IRI = Pattern.compile("(.*/obo/)([A-Za-z][A-Za-z0-9]*)_[^/#]*$");

  private static final List<String> PLACEHOLDER_SUBSTRINGS = List.of(
      "webprotege.stanford.edu",
      "www.w3.org/2002/07/owl",
      "www.w3.org/2000/01/rdf-schema",
      "www.w3.org/1999/02/22-rdf-syntax-ns",
      "www.w3.org/2004/02/skos/core",
      "www.geneontology.org/formats/oboinowl",
      "purl.org/dc/elements",
      "purl.org/dc/terms",
      "xmlns.com/foaf",
      "schema.org",
      "semanticweb.org/ontologies/",
      "example.org/",
      "example.com/"
  );

  private DefiningOntologyMatcher() {}

  /** Whether {@code namespace} is a shared generic/tooling base that no single ontology owns. */
  public static boolean isPlaceholderNamespace(@Nullable String namespace) {
    if (namespace == null || namespace.isBlank()) {
      return true;
    }
    String lower = namespace.toLowerCase(Locale.ROOT);
    // The OBO resolver root is shared by every publisher under it.
    if (lower.equals(M4M_ROOT) || lower.equals("http://purl.obolibrary.org/obo/") || lower.equals("https://purl.obolibrary.org/obo/")) {
      return true;
    }
    for (String marker : PLACEHOLDER_SUBSTRINGS) {
      if (lower.contains(marker)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether {@code acronym} is the defining ontology for {@code termIri} given registered owned
   * prefixes.
   */
  public static boolean isDefining(@Nullable String acronym, @Nullable String termIri,
      Map<String, Set<String>> basePrefixes) {
    if (acronym == null || acronym.isBlank() || termIri == null || termIri.isBlank()) {
      return false;
    }
    if (termIri.equals(GDMT_SCHEME) || sharedM4mId(termIri)) return false;
    Set<String> owned = basePrefixes.getOrDefault(acronym, Set.of());
    Matcher obo = OBO_TERM_IRI.matcher(termIri);
    if (obo.matches()) {
      String canonical = OntologyIri.canonical(obo.group(1) + obo.group(2) + "_");
      if (OntologyIri.isOboOwner(acronym, canonical)) {
        return true;
      }
      return matchesOwnedPrefix(termIri, owned);
    }
    return matchesOwnedPrefix(termIri, owned);
  }

  /**
   * Whether {@code termIri} is known to be imported (reused from another ontology) rather than
   * defined by {@code acronym}. Returns {@code false} when ownership is unknown so ontologies
   * without registered base prefixes are not falsely labelled imported.
   */
  public static boolean isImported(@Nullable String acronym, @Nullable String termIri,
      Map<String, Set<String>> basePrefixes) {
    if (acronym == null || acronym.isBlank() || termIri == null || termIri.isBlank()) {
      return false;
    }
    // Scheme membership in the defining source does not transfer to a different scheme user.
    if (termIri.startsWith(GDMT_SCHEME) || sharedM4mId(termIri) || isDefining(acronym, termIri, basePrefixes)) {
      return false;
    }
    // A miss against this source's own prefix says nothing about who issued the IRI.
    // Require an independent, unambiguous claim, including for unfamiliar OBO aliases.
    String owner = null;
    for (var entry : basePrefixes.entrySet()) {
      if (matchesOwnedPrefix(termIri, entry.getValue())) {
        if (owner != null) {
          return false;
        }
        owner = entry.getKey();
      }
    }
    if (owner == null || OntologyIri.normalizeAcronym(owner).equals(OntologyIri.normalizeAcronym(acronym))) {
      return false;
    }
    // BioPortal PSIMOD and OLS MOD both distribute the MOD vocabulary. Suppress a false
    // import without merging their releases or granting either source extra ranking weight.
    return !(acronym.equals("PSIMOD") && owner.equals("MOD"))
        && !(acronym.equals("MOD") && owner.equals("PSIMOD"));
  }

  private static boolean sharedM4mId(String iri) {
    if (!iri.startsWith(M4M_ROOT)) return false;
    for (int i = M4M_ROOT.length(); i < iri.length(); i++) {
      if (iri.charAt(i) < '0' || iri.charAt(i) > '9') return false;
    }
    return true;
  }

  private static boolean matchesOwnedPrefix(String termIri, Set<String> owned) {
    for (String prefix : owned) {
      if (termIri.startsWith(prefix) && !isPlaceholderNamespace(prefix)) {
        return true;
      }
    }
    return false;
  }
}
