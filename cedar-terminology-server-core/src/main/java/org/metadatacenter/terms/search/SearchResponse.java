package org.metadatacenter.terms.search;

import org.metadatacenter.util.http.PagedListResponse;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The body of a {@code POST /search} response: the sources that were searched, described once, and
 * the results of each constraint type.
 *
 * The split between the two is between a key and an attribute. A hit names its source with the
 * {@code sourceSystem} and {@code sourceAcronym} pair and carries nothing else about it, because
 * whether a source can be pinned, and which version it was searched at, are properties of the
 * source within this request rather than of any one term. Saying them per hit would state one fact
 * once per result and let the copies disagree.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(requiredProperties = {"sources", "results"})
public record SearchResponse(String query, List<SourceBlock> sources, Map<String, TypeResults> results) {

  /** How one source answered: at which version, from where, and therefore whether it can be pinned. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record SourceBlock(
      String sourceSystem,
      String sourceAcronym,
      @Nullable String sourceName,
      @Nullable String sourceIri,
      String served,
      /**
       * Which repository the bytes were ingested from — {@code bioportal}, {@code obofoundry}, a
       * named OntoPortal instance, or {@code url} for a direct download.
       *
       * Descriptive, and deliberately not {@code sourceSystem}: that one is part of the constraint
       * and decides how a source is resolved, so an ontology harvested from OBO Foundry still
       * resolves as it always did. This says where a release came from, which is a thing an author
       * choosing between two vocabularies of the same name wants to see and could not.
       */
      @Nullable String authority,
      boolean pinnable,
      @Nullable VersionInfo version,
      /** How many versions the store holds, so a client knows whether stepping back is possible. */
      @Nullable Integer versionCount,
      /** The versions themselves, newest first, when the request asked for them. */
      @Nullable List<VersionInfo> versions,
      @Nullable String reason,
      SearchRequest.@Nullable VersionSelector requestedVersion, org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links, @Nullable String authorityLabel) {
    public SourceBlock(String sourceSystem, String sourceAcronym, @Nullable String sourceName, @Nullable String sourceIri, String served, @Nullable String authority, boolean pinnable, @Nullable VersionInfo version, @Nullable Integer versionCount, @Nullable List<VersionInfo> versions, @Nullable String reason, SearchRequest.@Nullable VersionSelector requestedVersion) {
      this(sourceSystem, sourceAcronym, sourceName, sourceIri, served, authority, pinnable, version, versionCount, versions, reason, requestedVersion, null, authorityName(authority));
    }

    public SourceBlock withLinks(org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
      return new SourceBlock(sourceSystem, sourceAcronym, sourceName, sourceIri, served, authority, pinnable, version, versionCount, versions, reason, requestedVersion, links, authorityLabel);
    }


    public SourceBlock withAuthorityLabel(String label) {
      return new SourceBlock(sourceSystem, sourceAcronym, sourceName, sourceIri, served, authority, pinnable, version, versionCount, versions, reason, requestedVersion, links, label);
    }

    private static @Nullable String authorityName(@Nullable String authority) {
      if (authority == null) return null;
      return switch (authority) {
        case "bioportal" -> "BioPortal";
        case "obofoundry" -> "OBO Foundry";
        case "agroportal" -> "AgroPortal";
        case "ecoportal" -> "EcoPortal";
        case "eionet" -> "Eionet";
        case "url" -> "Direct download";
        default -> authority;
      };
    }

    @com.fasterxml.jackson.annotation.JsonProperty("mode")
    public @Nullable String mode() {
      return SERVED_LOCAL.equals(served) && org.metadatacenter.terms.store.UnversionedSource.current(sourceSystem)
          ? "unversioned" : null;
    }

    @com.fasterxml.jackson.annotation.JsonProperty("warning")
    public @Nullable String warning() {
      return mode() == null ? null : org.metadatacenter.terms.store.UnversionedSource.warning(sourceAcronym);
    }

    /** Locally served. Consult pinnable before offering releases. */
    public static final String SERVED_LOCAL = "local";
    /** Served from BioPortal at whatever it currently holds; no content hash, never pinnable. */
    public static final String SERVED_PROXIED = "proxied";
    /** Not searched. The results say nothing about this source, which is why it is reported. */
    public static final String SERVED_UNAVAILABLE = "unavailable";

    /** The store holds the source but not the version the request pinned. */
    public static final String REASON_VERSION_NOT_HELD = "versionNotHeld";
    /** The source is not served from the local store. */
    public static final String REASON_SOURCE_NOT_SERVED = "sourceNotServed";
    /** No such source in the catalog. */
    public static final String REASON_SOURCE_UNKNOWN = "sourceUnknown";
  }

  /**
   * The version a source was searched at. {@code id} is the content hash and is what makes a pin
   * reproducible; the other two are human-facing labels and identify nothing.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record VersionInfo(String id, @Nullable String effectiveDate, @Nullable String declaredVersion,
                            /**
                             * Set when a later extraction of the same source bytes exists.
                             *
                             * Only ever on a version a request pinned: the offered list holds the
                             * current extraction of each release, so nothing in it is superseded.
                             * A pin written before one was superseded still resolves — it has to,
                             * or a published template would stop meaning what it meant — and this
                             * is how a client says so rather than leaving it to be inferred.
                             */
                            @Nullable Boolean superseded) {

    public VersionInfo(String id, @Nullable String effectiveDate, @Nullable String declaredVersion) {
      this(id, effectiveDate, declaredVersion, null);
    }
  }

  /**
   * One type's results. {@code countCapped} distinguishes a count from a ceiling: when it is true,
   * {@code totalCount} is where counting stopped rather than how many matched, and a client that
   * renders it as an exact figure is lying on the server's behalf.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record TypeResults(
      long totalCount,
      boolean countCapped,
      @Nullable Integer distinctLabelCount,
      @Nullable Boolean distinctLabelCountCapped,
      /**
       * The page itself. Which hit shape it holds follows from the type this block answers for, so
       * the schema names all four rather than the interface they share: {@link Hit} declares only
       * the three fields every hit carries, and a client model built from it would drop the rest.
       */
      @ArraySchema(schema = @Schema(oneOf = {OntologyHit.class, BranchHit.class, ClassHit.class,
          ValueSetHit.class}))
      List<? extends Hit> collection,
      /** The page asked for, as CEDAR's paging states it: the limit and the offset. */
      PagedListResponse.PageRequest request,
      /** Where this page starts, counted as {@code limit} counts: labels for terms and branches. */
      long currentOffset) {

    /** A block for the page at {@code offset} with {@code limit}. */
    public static TypeResults at(long totalCount, boolean countCapped, @Nullable Integer distinctLabelCount,
                                 @Nullable Boolean distinctLabelCountCapped, int offset, int limit,
                                 List<? extends Hit> collection) {
      return new TypeResults(totalCount, countCapped, distinctLabelCount, distinctLabelCountCapped,
          collection, new PagedListResponse.PageRequest(limit, offset), offset);
    }

    public static TypeResults at(long totalCount, boolean countCapped, int offset, int limit,
                                 List<? extends Hit> collection) {
      return at(totalCount, countCapped, null, null, offset, limit, collection);
    }
  }

  /** A match. Every hit names its constraint type and the source it came from, and nothing more of it. */
  public interface Hit {
    String type();

    String sourceSystem();

    String sourceAcronym();
  }

  /** A term identified and named — a path step, an example descendant, a matched value. */
  public record TermRef(String termIri, @Nullable String termLabel) {}

  /** A captured name that matched the query, in the language it was recorded under. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record MatchedLabel(String label, @Nullable String language) {}

  /** An exact stored IRI or its numeric OBO spelling. */
  public static final String MATCH_IDENTIFIER = "identifier";
  /** Matched on the served preferred label. */
  public static final String MATCH_TERM_LABEL = "termLabel";
  /** Matched on a synonym or on a label in another language; {@code matchedLabels} says which. */
  public static final String MATCH_SYNONYM = "synonym";
  /** An ontology matched on its acronym. */
  public static final String MATCH_SOURCE_ACRONYM = "sourceAcronym";
  /** An ontology matched on its name. */
  public static final String MATCH_SOURCE_NAME = "sourceName";
  /** A value set matched on its own name. */
  public static final String MATCH_TERM_BASE_LABEL = "termBaseLabel";
  /** A value set matched because one of its values did; {@code matchedTerms} says which. */
  public static final String MATCH_MEMBER = "member";
  /** An ontology surfaced because the query matched terms in it, not because of its name. */
  public static final String MATCH_TERMS = "terms";

  /** A specific term. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record ClassHit(
      String type,
      @Nullable String sourceSystem,
      String sourceAcronym,
      String termIri,
      String termType,
      String termLabel,
      String matchType,
      @Nullable List<MatchedLabel> matchedLabels,
      boolean obsolete,
      @Nullable TermRef replacedBy,
      boolean hasChildren,
      int descendantCount,
      @Nullable List<TermRef> path,
      @Nullable List<MatchedLabel> names,
      /**
       * What the source says the term means, where it says anything.
       *
       * The one piece of evidence that settles a choice between terms of one name: GENEPIO offers
       * "disease" from three upstream vocabularies and a label cannot tell them apart. Absent for
       * roughly half the corpus, which asserts no definition at all.
       */
      @Nullable String definition,
      org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links,
      /**
       * {@code true} when this term IRI is known to belong to another ontology (imported/reused),
       * absent when defined natively by {@code sourceAcronym} or when provenance is unknown.
       */
      @Nullable Boolean imported,
      /** All direct parents on a source-scoped identifier hit, independent of the navigation path. */
      @Nullable List<TermRef> parents,
      /** Declared local code ({@code skos:notation}, then {@code oboInOwl:id}, then source-specific codes). */
      @Nullable String notation) implements Hit {
    public ClassHit(String type, @Nullable String sourceSystem, String sourceAcronym, String termIri, String termType, String termLabel, String matchType, @Nullable List<MatchedLabel> matchedLabels, boolean obsolete, @Nullable TermRef replacedBy, boolean hasChildren, int descendantCount, @Nullable List<TermRef> path, @Nullable List<MatchedLabel> names, @Nullable String definition) {
      this(type, sourceSystem, sourceAcronym, termIri, termType, termLabel, matchType, matchedLabels, obsolete, replacedBy, hasChildren, descendantCount, path, names, definition, null, null, null, null);
    }

    public ClassHit(String type, @Nullable String sourceSystem, String sourceAcronym, String termIri, String termType, String termLabel, String matchType, @Nullable List<MatchedLabel> matchedLabels, boolean obsolete, @Nullable TermRef replacedBy, boolean hasChildren, int descendantCount, @Nullable List<TermRef> path, @Nullable List<MatchedLabel> names, @Nullable String definition, org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
      this(type, sourceSystem, sourceAcronym, termIri, termType, termLabel, matchType, matchedLabels, obsolete, replacedBy, hasChildren, descendantCount, path, names, definition, links, null, null, null);
    }

    public ClassHit(String type, @Nullable String sourceSystem, String sourceAcronym, String termIri, String termType, String termLabel, String matchType, @Nullable List<MatchedLabel> matchedLabels, boolean obsolete, @Nullable TermRef replacedBy, boolean hasChildren, int descendantCount, @Nullable List<TermRef> path, @Nullable List<MatchedLabel> names, @Nullable String definition, org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links, @Nullable Boolean imported, @Nullable List<TermRef> parents) {
      this(type, sourceSystem, sourceAcronym, termIri, termType, termLabel, matchType, matchedLabels, obsolete, replacedBy, hasChildren, descendantCount, path, names, definition, links, imported, parents, null);
    }

    public ClassHit withLinks(org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
      return new ClassHit(type, sourceSystem, sourceAcronym, termIri, termType, termLabel, matchType, matchedLabels, obsolete, replacedBy, hasChildren, descendantCount, path, names, definition, links, imported, parents, notation);
    }

    public ClassHit withParents(List<TermRef> parents) {
      return new ClassHit(type, sourceSystem, sourceAcronym, termIri, termType, termLabel, matchType,
          matchedLabels, obsolete, replacedBy, hasChildren, descendantCount, path, names, definition,
          links, imported, parents, notation);
    }

    public ClassHit withImported(@Nullable Boolean imported) {
      return new ClassHit(type, sourceSystem, sourceAcronym, termIri, termType, termLabel, matchType, matchedLabels, obsolete, replacedBy, hasChildren, descendantCount, path, names, definition, links, imported, parents, notation);
    }

    public ClassHit withNotation(@Nullable String notation) {
      return new ClassHit(type, sourceSystem, sourceAcronym, termIri, termType, termLabel, matchType, matchedLabels, obsolete, replacedBy, hasChildren, descendantCount, path, names, definition, links, imported, parents, notation);
    }
}

  /** Everything at or below a term. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record BranchHit(
      String type,
      @Nullable String sourceSystem,
      String sourceAcronym,
      String termBaseIri,
      String termBaseLabel,
      int descendantCount,
      String matchType,
      @Nullable List<MatchedLabel> matchedLabels,
      boolean obsolete,
      @Nullable List<TermRef> path,
      @Nullable List<TermRef> examples,
      @Nullable List<MatchedLabel> names,
      org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links,
      /**
       * {@code true} when this branch IRI is known to belong to another ontology (imported/reused),
       * absent when defined natively by {@code sourceAcronym} or when provenance is unknown.
       */
      @Nullable Boolean imported,
      /** Declared local code ({@code skos:notation}, then {@code oboInOwl:id}, then source-specific codes). */
      @Nullable String notation) implements Hit {
    public BranchHit(String type, @Nullable String sourceSystem, String sourceAcronym, String termBaseIri, String termBaseLabel, int descendantCount, String matchType, @Nullable List<MatchedLabel> matchedLabels, boolean obsolete, @Nullable List<TermRef> path, @Nullable List<TermRef> examples, @Nullable List<MatchedLabel> names) {
      this(type, sourceSystem, sourceAcronym, termBaseIri, termBaseLabel, descendantCount, matchType, matchedLabels, obsolete, path, examples, names, null, null, null);
    }

    public BranchHit(String type, @Nullable String sourceSystem, String sourceAcronym, String termBaseIri, String termBaseLabel, int descendantCount, String matchType, @Nullable List<MatchedLabel> matchedLabels, boolean obsolete, @Nullable List<TermRef> path, @Nullable List<TermRef> examples, @Nullable List<MatchedLabel> names, org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
      this(type, sourceSystem, sourceAcronym, termBaseIri, termBaseLabel, descendantCount, matchType, matchedLabels, obsolete, path, examples, names, links, null, null);
    }

    public BranchHit(String type, @Nullable String sourceSystem, String sourceAcronym, String termBaseIri, String termBaseLabel, int descendantCount, String matchType, @Nullable List<MatchedLabel> matchedLabels, boolean obsolete, @Nullable List<TermRef> path, @Nullable List<TermRef> examples, @Nullable List<MatchedLabel> names, org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links, @Nullable Boolean imported) {
      this(type, sourceSystem, sourceAcronym, termBaseIri, termBaseLabel, descendantCount, matchType, matchedLabels, obsolete, path, examples, names, links, imported, null);
    }

    public BranchHit withLinks(org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
      return new BranchHit(type, sourceSystem, sourceAcronym, termBaseIri, termBaseLabel, descendantCount, matchType, matchedLabels, obsolete, path, examples, names, links, imported, notation);
    }

    public BranchHit withImported(@Nullable Boolean imported) {
      return new BranchHit(type, sourceSystem, sourceAcronym, termBaseIri, termBaseLabel, descendantCount, matchType, matchedLabels, obsolete, path, examples, names, links, imported, notation);
    }

    public BranchHit withNotation(@Nullable String notation) {
      return new BranchHit(type, sourceSystem, sourceAcronym, termBaseIri, termBaseLabel, descendantCount, matchType, matchedLabels, obsolete, path, examples, names, links, imported, notation);
    }
}

  /**
   * A whole vocabulary. Thin, because its source block already carries everything else.
   *
   * {@code termCount} is the vocabulary's size, as the constraint spec defines it. {@code matchCount}
   * is how many of its terms this query matched, which is evidence rather than part of a constraint
   * and is the difference between "is there a vocabulary named this" and "which vocabulary should
   * this field draw from".
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record OntologyHit(
      String type,
      @Nullable String sourceSystem,
      String sourceAcronym,
      @Nullable Integer termCount,
      String matchType,
      @Nullable Integer matchCount, org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) implements Hit {
    public OntologyHit(String type, @Nullable String sourceSystem, String sourceAcronym, @Nullable Integer termCount, String matchType, @Nullable Integer matchCount) {
      this(type, sourceSystem, sourceAcronym, termCount, matchType, matchCount, null);
    }

    public OntologyHit withLinks(org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
      return new OntologyHit(type, sourceSystem, sourceAcronym, termCount, matchType, matchCount, links);
    }
}

  /** A curated list. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record ValueSetHit(
      String type,
      String sourceSystem,
      String sourceAcronym,
      String termBaseIri,
      @Nullable String termBaseLabel,
      Integer termCount,
      String matchType,
      @Nullable List<TermRef> matchedTerms, org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) implements Hit {
    public ValueSetHit(String type, String sourceSystem, String sourceAcronym, String termBaseIri, @Nullable String termBaseLabel, Integer termCount, String matchType, @Nullable List<TermRef> matchedTerms) {
      this(type, sourceSystem, sourceAcronym, termBaseIri, termBaseLabel, termCount, matchType, matchedTerms, null);
    }

    public ValueSetHit withLinks(org.metadatacenter.artifacts.model.core.fields.constraints.@Nullable ConstraintLinks links) {
      return new ValueSetHit(type, sourceSystem, sourceAcronym, termBaseIri, termBaseLabel, termCount, matchType, matchedTerms, links);
    }
}
}
