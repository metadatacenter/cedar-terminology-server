package org.metadatacenter.terms;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.*;
import org.metadatacenter.terms.util.ValueSetIds;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

public interface ITerminologyService {

  /** Positive confirmation for an installed, reviewed, current-only distribution. */
  default boolean servesUnversioned(@Nullable String system, String acronym) { return false; }

  /** Base for BioPortal source identifiers returned by this service. */
  default String bioPortalBase() {
    return org.metadatacenter.cedar.terminology.util.Constants.DEFAULT_BP_API_BASE;
  }

  /** Exact semantic membership; callers apply their own template/instance save policy. */
  default TermVerification verifyTerm(String iri, ValueConstraints constraints, String apiKey) {
    return new TermMembershipVerifier(null, this).verify(iri, constraints, apiKey);
  }

  /**
   * Search
   */
  PagedResults<SearchResult> search(String q, List<String> scope, List<String> sources, boolean suggest, @Nullable String
      source, @Nullable String
                                        subtreeRootId, int maxDepth, int page, int pageSize, boolean displayContext,
                                    boolean displayLinks, String apiKey, ValueSetIds valueSetIds) throws IOException;

  PagedResults<SearchResult> propertySearch(String q, List<String> sources, boolean exactMatch, boolean
      requireDefinitions, int page, int pageSize, boolean displayContext, boolean displayLinks, String apiKey) throws
      IOException;

  /**
   * CEDAR Integrated Search
   */
  /** Integrated search, returning result labels in {@code lang} (BCP-47) for locally-served, single-source
   *  constraints; null/blank keeps the default label. The remote path uses BioPortal's own default. */
  PagedResults<SearchResult> integratedSearch(Optional<String> q, ValueConstraints valueConstraints,
                        int page, int pageSize, String apiKey, @Nullable String lang) throws IOException;

  default PagedResults<SearchResult> integratedSearch(Optional<String> q, ValueConstraints valueConstraints,
                        int page, int pageSize, String apiKey) throws IOException {
    return integratedSearch(q, valueConstraints, page, pageSize, apiKey, null);
  }

  /**
   * CEDAR Integrated Retrieve
   */
  PagedResults<SearchResult> integratedRetrieve(ValueConstraints valueConstraints,
                        int page, int pageSize, String apiKey) throws IOException;

  /**
   * Ontologies
   */
  List<Ontology> findAllOntologies(boolean includeDetails, String apiKey) throws IOException;

  /**
   * How many classes each remotely served ontology holds, by acronym. Slow: BioPortal gathers the
   * metrics of its whole registry to answer, so no request a person waits for should make this call.
   */
  default Map<String, Integer> findClassCounts(String apiKey) throws IOException {
    return Map.of();
  }

  /**
   * Whether this backend serves only its local catalog, with no BioPortal fallback. When true, the
   * ontology list is authoritatively small (just the versioned ontologies) rather than the full
   * ~1300-ontology registry, so callers must not treat a short list as a degraded remote fetch. The
   * plain BioPortal backend is never local-only.
   */
  default boolean isLocalOnly() {
    return false;
  }

  /**
   * The versions of an ontology available in the local version-pinned store, or empty when it is not
   * served locally (BioPortal has no equivalent). Each carries the content-hash id that pins it.
   */
  List<OntologyVersion> getVersions(String ontology) throws IOException;

  /** The exact saved extraction, including superseded IDs. Remote providers have no pinned snapshots. */
  default List<OntologyVersion> getPinnedVersion(@Nullable String sourceSystem, String ontology, String versionId)
      throws IOException {
    return List.of();
  }

  /** Source-explicit counterpart of {@link #getVersions(String)}. */
  default List<OntologyVersion> getVersions(@Nullable String sourceSystem, String ontology) throws IOException {
    if (sourceSystem != null && !sourceSystem.isBlank() && !"bioportal".equalsIgnoreCase(sourceSystem.trim())) {
      return List.of();
    }
    return getVersions(ontology);
  }

  /**
   * The version triple ({@code id}, {@code effectiveDate}, {@code declaredVersion}) of an ontology's
   * current ("latest") snapshot, or {@code null} when it is not served locally (BioPortal has no
   * content-hash triple). This is the terminology server's one publish-time capability: the publish
   * pipeline calls it per value-constraint entry to freeze the entry against its ontology's current
   * state. A branch, class, or value-set entry passes its ontology's acronym — the triple pins the
   * ontology snapshot the sub-entry lives in.
   */
  @Nullable VersionTriple resolveCurrentVersion(String ontology) throws IOException;

  /** Source-explicit counterpart of {@link #resolveCurrentVersion(String)}. */
  default @Nullable VersionTriple resolveCurrentVersion(@Nullable String sourceSystem, String ontology) throws IOException {
    if (sourceSystem != null && !sourceSystem.isBlank() && !"bioportal".equalsIgnoreCase(sourceSystem.trim())) {
      return null;
    }
    return resolveCurrentVersion(ontology);
  }

  /**
   * The version triple of the ontology that owns a class/term IRI. Maps the IRI to its ontology by
   * namespace, then resolves that ontology's current triple. {@code null} when the ontology cannot be
   * determined unambiguously or is not served locally. The owner need not be the source a constraint
   * selects, so a class-valued constraint is frozen with
   * {@link #resolveCurrentVersionForClass(String, String, String)} instead.
   */
  @Nullable VersionTriple resolveCurrentVersionForClass(String classIri) throws IOException;

  /**
   * The version triple of a named source's current local release, only when that release holds exactly
   * {@code classIri}. A class imported by the source resolves to the source's own release, never to the
   * release of the ontology whose namespace the IRI has. {@code null} when the source has no versioned local
   * release or the release lacks the class. A backend without local releases answers {@code null}.
   */
  default @Nullable VersionTriple resolveCurrentVersionForClass(@Nullable String sourceSystem, String ontology,
                                                                String classIri) throws IOException {
    return null;
  }

  /**
   * The version triple of a value-set collection's current ("latest") snapshot — the freeze capability
   * for a value-set-valued constraint, whose value space is a BioPortal value-set collection rather
   * than an ontology. {@code null} when the collection is not ingested and served locally. Value-set
   * collections are versioned by the same content-hash mechanism as ontologies, so this mirrors
   * {@link #resolveCurrentVersion}, keyed by the collection acronym.
   */
  @Nullable VersionTriple resolveCurrentVersionForValueSetCollection(String vsCollection) throws IOException;

  /** Source-explicit counterpart of {@link #resolveCurrentVersionForValueSetCollection(String)}. */
  default @Nullable VersionTriple resolveCurrentVersionForValueSetCollection(@Nullable String sourceSystem,
                                                                             String vsCollection) throws IOException {
    if (sourceSystem != null && !sourceSystem.isBlank() && !"bioportal".equalsIgnoreCase(sourceSystem.trim())) {
      return null;
    }
    return resolveCurrentVersionForValueSetCollection(vsCollection);
  }

  /**
   * The vocabulary diff between two locally-stored versions of an ontology (each a version_id or a
   * tag such as {@code latest}), or null when the ontology or a version is not available locally.
   */
  @Nullable VersionDiff diffVersions(String ontology, String fromVersion, String toVersion) throws IOException;

  /** Source-explicit counterpart of {@link #diffVersions(String, String, String)}. */
  default @Nullable VersionDiff diffVersions(@Nullable String sourceSystem, String ontology,
                                             String fromVersion, String toVersion) throws IOException {
    if (sourceSystem != null && !sourceSystem.isBlank() && !"bioportal".equalsIgnoreCase(sourceSystem.trim())) {
      return null;
    }
    return diffVersions(ontology, fromVersion, toVersion);
  }

  Ontology findOntology(String id, boolean includeDetails, String apiKey) throws IOException;

  List<OntologyClass> getRootClasses(String ontologyId, boolean isFlat, String apiKey) throws IOException;

  List<OntologyProperty> getRootProperties(String ontologyId, String apiKey) throws IOException;

  /**
   * Classes
   **/

  OntologyClass findProvisionalClass(String id, String apiKey) throws IOException;

  @Nullable OntologyClass findRegularClass(String id, String ontology, String apiKey) throws IOException;

  /** Find a class, returning its label in {@code lang} (a BCP-47 code) when the ontology is served
   *  locally and has that language; null/blank {@code lang} keeps the default (English-preferred) label.
   *  The remote (BioPortal) path uses BioPortal's own default regardless. */
  @Nullable OntologyClass findClass(String id, String ontology, String apiKey, @Nullable String lang) throws IOException;

  /** Resolve an exact release; a latest-only backend must never silently answer a pin. */
  default @Nullable OntologyClass findClassAtVersion(String id, String ontology, @Nullable String version, String apiKey,
                                                     @Nullable String lang)
      throws IOException {
    if (RetrievalSources.pinned(version))
      throw new PinnedVersionUnavailableException("This backend cannot read a class at a pinned release.");
    return findClass(id, ontology, apiKey, lang);
  }

  default @Nullable OntologyClass findClass(String id, String ontology, String apiKey) throws IOException {
    return findClass(id, ontology, apiKey, null);
  }

  PagedResults<OntologyClass> findAllClassesInOntology(String ontology, int page, int pageSize, String apiKey) throws
      IOException;

  PagedResults<OntologyClass> findAllProvisionalClasses(@Nullable String ontology, int page, int pageSize, String apiKey)
      throws IOException;

  List<TreeNode> getClassTree(String id, String ontology, boolean isFlat, String apiKey) throws IOException;

  PagedResults<OntologyClass> getClassChildren(String id, String ontology, int page, int pageSize, String apiKey)
      throws IOException;

  PagedResults<OntologyClass> getClassDescendants(String id, String ontology, int page, int pageSize, String apiKey)
      throws IOException;

  List<OntologyClass> getClassParents(String id, String ontology, String apiKey) throws IOException;

  /**
   * Relations
   **/

  Relation findProvisionalRelation(String id, String apiKey) throws IOException;

  /**
   * Value sets
   **/

  ValueSet findProvisionalValueSet(String id, String apiKey) throws IOException;

  ValueSet findRegularValueSet(String id, String vsCollection, String apiKey) throws IOException;

  ValueSet findValueSet(String id, String vsCollection, String apiKey) throws IOException;

  ValueSet findValueSetByValue(String id, String vsCollection, String apiKey) throws IOException;

  // TODO: does not support provisional classes yet
  PagedResults<ValueSet> findValueSetsByVsCollection(String vsCollection, int page, int pageSize, String apiKey)
      throws IOException;

  List<ValueSet> findAllValueSets(String apiKey) throws IOException;

  // TODO: This call does not return provisional classes yet and the vs must be a regular class
  PagedResults<Value> findValuesByValueSet(String vsId, String vsCollection, int page, int pageSize, String apiKey)
      throws IOException;

  List<ValueSetCollection> findAllVSCollections(boolean includeDetails, String apiKey) throws IOException;

  /**
   * Values
   **/

  Value findProvisionalValue(String id, String apiKey) throws IOException;

  Value findRegularValue(String id, String ontology, String apiKey) throws IOException;

  Value findValue(String id, String ontology, String apiKey) throws IOException;

  TreeNode getValueTree(String id, String vsCollection, String apiKey) throws IOException;

  TreeNode getValueSetTree(String id, String vsCollection, String apiKey) throws IOException;

  PagedResults<Value> findAllValuesInValueSetByValue(String id, String ontology, int page, int pageSize, String
      apiKey) throws IOException;

  /**
   * Properties
   */

  OntologyProperty findProperty(String id, String ontology, String apiKey) throws IOException;

  List<OntologyProperty> findAllPropertiesInOntology(String ontology, String apiKey) throws IOException;

  List<TreeNode> getPropertyTree(String id, String ontology, String apiKey) throws IOException;

  List<OntologyProperty> getPropertyChildren(String id, String ontology, String apiKey)
      throws IOException;

  List<OntologyProperty> getPropertyDescendants(String id, String ontology, String apiKey)
      throws IOException;

  List<OntologyProperty> getPropertyParents(String id, String ontology, String apiKey) throws IOException;

}
