package org.metadatacenter.terms.evaluation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.CodedCompositionException;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.CodedOperand;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.TermMembershipVerifier;
import org.metadatacenter.terms.TermVerification;
import org.metadatacenter.terms.codesystem.CodeSystemEntry;
import org.metadatacenter.terms.codesystem.CodeSystemRegistry;
import org.metadatacenter.terms.codesystem.CodeSystemVersionResolver;
import org.metadatacenter.terms.research.ConstraintEvaluator;
import org.metadatacenter.terms.research.ConstraintEvaluator.Evidence;
import org.metadatacenter.terms.research.ConstraintEvaluator.Expansion;
import org.metadatacenter.terms.research.ConstraintEvaluator.Lens;
import org.metadatacenter.terms.research.ConstraintEvaluator.Source;
import org.metadatacenter.terms.codesystem.CodeMapping;
import org.metadatacenter.terms.codesystem.CodeResolver;
import org.metadatacenter.terms.CodeEvidence;
import org.metadatacenter.terms.domainObjects.VersionTriple;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.UnversionedSource;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Expands coded value constraints, compares two of them, and resolves a {@code (system, code)} pair to the term a
 * field's constraints are checked against, reading local snapshots alone.
 *
 * <p>An expansion reads only releases this server holds and serves, and never asks BioPortal. Each source is first
 * bound to the exact release it reads: a pinned source to its pin, an unpinned one to the latest release held. A
 * source that cannot be bound, such as a vocabulary that is not served, a pin that is not held, or a reference that
 * carries no resolved rules, makes the answer unavailable with the reason, never a partial list. The rule is then
 * expanded by {@link ConstraintEvaluator}, which reads it as integrated search, retrieval and the membership check
 * read it.
 *
 * <p>An expansion holds at most a ceiling of members. An operand that would add more is stopped at the ceiling, and
 * the expansion says it was capped. Every member it reports still satisfies the constraints, because stopping an
 * operand of the union early can only leave members out. An operand whose terms the rule removes is read completely,
 * or the expansion is unavailable.
 */
public final class ValueConstraintEvaluationService {

  /** The most members an expansion holds. */
  public static final int MAX_EXPANDED_MEMBERS = 50_000;
  /** The most entries one list of a semantic diff holds. */
  public static final int MAX_DIFF_ITEMS = 5_000;
  /** How many times the member ceiling one evaluation reads in all, the terms its exclusions remove included. */
  private static final int READ_FACTOR = 4;
  private static final String READ_FAILURE = "A local terminology snapshot could not be read.";

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<String> GROUPED = List.of("ontologies", "branches", "classes");

  /** Checks one resolved term against a field's constraints. */
  @FunctionalInterface
  public interface TermVerifier {
    TermVerification verify(String iri, ValueConstraints constraints);
  }

  /**
   * How a {@code (system, code)} pair resolved: to the term {@code termIri}, to no term of a release this server
   * holds, to no answer because the code system is not held and served here, or to a refusal of a malformed pair.
   */
  public record CodeResolution(Outcome outcome, @Nullable String termIri, String message, List<String> candidates,
                               @Nullable CodeEvidence evidence) {
    public enum Outcome { RESOLVED, AMBIGUOUS, NOT_FOUND, UNAVAILABLE, INVALID }

    public CodeResolution(Outcome outcome, @Nullable String termIri, String message) {
      this(outcome, termIri, message, List.of(), null);
    }
  }

  private final CatalogSnapshotProvider provider;
  private final CodeSystemRegistry registry;
  private final int maxMembers;
  private final int maxDiffItems;

  public ValueConstraintEvaluationService(CatalogSnapshotProvider provider, CodeSystemRegistry registry) {
    this(provider, registry, MAX_EXPANDED_MEMBERS, MAX_DIFF_ITEMS);
  }

  /** A service with its own ceilings, so that a test can reach them with a handful of terms. */
  public ValueConstraintEvaluationService(CatalogSnapshotProvider provider, CodeSystemRegistry registry,
                                          int maxMembers, int maxDiffItems) {
    if (maxMembers < 1 || maxDiffItems < 1) {
      throw new IllegalArgumentException("The ceilings must be positive.");
    }
    this.provider = provider;
    this.registry = registry;
    this.maxMembers = maxMembers;
    this.maxDiffItems = maxDiffItems;
  }

  public int maxMembers() {
    return maxMembers;
  }

  /* ----------------------------------------------------------------------------------------------
   * Expansion
   * -------------------------------------------------------------------------------------------- */

  /**
   * One page of the terms the constraints admit.
   *
   * @throws IllegalArgumentException when the constraints are malformed; a {@link CodedCompositionException} names
   *                                  why a composed rule was refused
   */
  public ValueConstraintExpansionResponse expand(JsonNode valueConstraints, ExpansionOptions options) {
    read(valueConstraints);
    Context context = new Context();
    Evaluated evaluated;
    try {
      evaluated = evaluate(valueConstraints, lens(options, context));
    } catch (SQLException e) {
      return ValueConstraintExpansionResponse.unavailable(options.offset(), options.limit(), List.of(READ_FAILURE));
    }
    if (!evaluated.complete()) {
      return ValueConstraintExpansionResponse.unavailable(options.offset(), options.limit(), evaluated.diagnostics());
    }
    List<Member> members = evaluated.ordered();
    boolean capped = evaluated.capped();
    if (members.size() > maxMembers) {
      members = members.subList(0, maxMembers);
      capped = true;
    }
    List<String> diagnostics = new ArrayList<>(evaluated.diagnostics());
    if (capped) {
      diagnostics.add("The expansion stopped at its ceiling of " + maxMembers + " members, so more terms may satisfy "
          + "the value constraints than total counts. Every member returned satisfies them. Add a filter or narrow "
          + "the value constraints to reach the rest.");
    }
    int from = Math.min(options.offset(), members.size());
    int to = from + Math.min(options.limit(), members.size() - from);
    List<ExpandedMember> page = new ArrayList<>(to - from);
    try {
      for (Member member : members.subList(from, to)) {
        Facts facts = context.facts(member, options.includeSynonyms());
        page.add(new ExpandedMember(member.iri(), facts.code(), member.display(), facts.system(), facts.version(),
            member.inactive(), facts.acronym(), facts.synonyms()));
      }
    } catch (SQLException e) {
      return ValueConstraintExpansionResponse.unavailable(options.offset(), options.limit(), List.of(READ_FAILURE));
    }
    return new ValueConstraintExpansionResponse(ValueConstraintExpansionResponse.COMPLETE, members.size(), capped,
        options.offset(), options.limit(), page, diagnostics);
  }

  /** Records each term's label in {@code lang} where its release holds one, and keeps only the terms asked for. */
  private static Lens lens(ExpansionOptions options, Context context) {
    String filter = options.filter();
    String needle = filter == null ? null : filter.toLowerCase(Locale.ROOT);
    boolean activeOnly = options.activeOnly();
    Lens labels = labels(options.lang());
    return new Lens() {
      @Override
      public @Nullable String label(SnapshotStore store, String iri, @Nullable String preferred) throws SQLException {
        return labels.label(store, iri, preferred);
      }

      @Override
      public boolean keeps(SnapshotStore store, Source source, String iri, @Nullable String label, boolean obsolete)
          throws SQLException {
        if (activeOnly && obsolete) {
          return false;
        }
        return needle == null || contains(iri, needle) || contains(label, needle)
            || context.codeContains(store, source, iri, needle);
      }

      @Override
      public boolean keepsListed(String iri, @Nullable String label) {
        return needle == null || contains(iri, needle) || contains(label, needle);
      }
    };
  }

  private static Lens labels(@Nullable String lang) {
    if (lang == null || lang.isBlank()) {
      return Lens.PLAIN;
    }
    return new Lens() {
      @Override
      public @Nullable String label(SnapshotStore store, String iri, @Nullable String preferred) throws SQLException {
        return store.labelInLang(iri, lang).orElse(preferred);
      }
    };
  }

  private static boolean contains(@Nullable String text, String needle) {
    return text != null && text.toLowerCase(Locale.ROOT).contains(needle);
  }

  /* ----------------------------------------------------------------------------------------------
   * Semantic diff
   * -------------------------------------------------------------------------------------------- */

  /**
   * How the terms {@code after} admits differ from those {@code before} admits. Both sides are expanded in full; a
   * side that cannot be read locally, or that holds more than the expansion ceiling, makes the diff unavailable.
   *
   * @throws IllegalArgumentException when either side is malformed
   */
  public ValueConstraintDiffResponse diff(JsonNode before, JsonNode after, @Nullable String lang) {
    read(before);
    read(after);
    Context context = new Context();
    Lens lens = labels(lang);
    Evaluated left;
    Evaluated right;
    try {
      left = evaluate(before, lens);
      right = evaluate(after, lens);
    } catch (SQLException e) {
      return ValueConstraintDiffResponse.unavailable(0, 0, false, List.of(READ_FAILURE));
    }
    List<String> diagnostics = new ArrayList<>();
    if (!left.complete()) left.diagnostics().forEach(d -> diagnostics.add("before: " + d));
    if (!right.complete()) right.diagnostics().forEach(d -> diagnostics.add("after: " + d));
    if (!diagnostics.isEmpty()) {
      return ValueConstraintDiffResponse.unavailable(0, 0, false, diagnostics);
    }
    boolean leftCapped = left.capped() || left.ordered().size() > maxMembers;
    boolean rightCapped = right.capped() || right.ordered().size() > maxMembers;
    int beforeTotal = Math.min(left.ordered().size(), maxMembers);
    int afterTotal = Math.min(right.ordered().size(), maxMembers);
    if (leftCapped || rightCapped) {
      String sides = leftCapped && rightCapped ? "Both sides hold" : (leftCapped ? "The before side holds"
          : "The after side holds");
      diagnostics.add(sides + " more terms than the expansion ceiling of " + maxMembers + ". A diff of a capped "
          + "expansion would report terms as added or removed that are not, so the diff is unavailable. Narrow the "
          + "value constraints to compare them.");
      return ValueConstraintDiffResponse.unavailable(beforeTotal, afterTotal, true, diagnostics);
    }
    left.diagnostics().forEach(d -> diagnostics.add("before: " + d));
    right.diagnostics().forEach(d -> diagnostics.add("after: " + d));

    var difference = ConstraintEvaluator.compare(Objects.requireNonNull(left.expansion()),
        Objects.requireNonNull(right.expansion()));
    Set<String> shared = Objects.requireNonNull(difference.shared());
    try {
      List<DiffMember> added = members(Objects.requireNonNull(difference.added()), right, context);
      List<DiffMember> removed = members(Objects.requireNonNull(difference.removed()), left, context);
      Set<String> retired = new TreeSet<>();
      for (String iri : shared) {
        if (!left.member(iri).inactive() && right.member(iri).inactive()) retired.add(iri);
      }
      List<DiffMember> newlyObsolete = members(retired, right, context);
      List<LabelChange> labels = new ArrayList<>();
      for (String iri : ordered(Objects.requireNonNull(difference.labelsChanged()), right)) {
        Facts facts = context.facts(right.member(iri));
        labels.add(new LabelChange(iri, facts.code(), facts.system(), left.member(iri).display(),
            right.member(iri).display()));
      }
      List<String> paths = List.copyOf(Objects.requireNonNull(difference.pathsChanged()));
      List<MetadataChange> metadata = new ArrayList<>();
      for (String iri : ordered(Objects.requireNonNull(difference.metadataChanged()), right)) {
        Member was = left.member(iri);
        Member is = right.member(iri);
        Facts facts = context.facts(is);
        metadata.add(new MetadataChange(iri, facts.code(), is.display(), facts.system(), was.inactive(), is.inactive(),
            was.replacedBy(), is.replacedBy()));
      }
      boolean truncated = added.size() > maxDiffItems || removed.size() > maxDiffItems
          || newlyObsolete.size() > maxDiffItems || labels.size() > maxDiffItems || paths.size() > maxDiffItems
          || metadata.size() > maxDiffItems;
      if (truncated) {
        diagnostics.add("At least one list was cut at " + maxDiffItems + " entries. The counts count every entry.");
      }
      return new ValueConstraintDiffResponse(ValueConstraintExpansionResponse.COMPLETE, beforeTotal, afterTotal,
          shared.size(), false, truncated, added.size(), removed.size(), newlyObsolete.size(), labels.size(),
          paths.size(), metadata.size(), cut(added), cut(removed), cut(newlyObsolete), cut(labels), cut(paths),
          cut(metadata), diagnostics);
    } catch (SQLException e) {
      return ValueConstraintDiffResponse.unavailable(beforeTotal, afterTotal, false, List.of(READ_FAILURE));
    }
  }

  /**
   * The terms named, as {@code side} holds them, in the expansion's order. Only the first entries of the diff
   * ceiling are enriched, since the rest are cut; the list keeps its full length so that its size is the count.
   */
  private List<DiffMember> members(Set<String> iris, Evaluated side, Context context) throws SQLException {
    List<DiffMember> out = new ArrayList<>(iris.size());
    for (String iri : ordered(iris, side)) {
      Member member = side.member(iri);
      if (out.size() < maxDiffItems) {
        Facts facts = context.facts(member);
        out.add(new DiffMember(iri, facts.code(), member.display(), facts.system(), facts.version(), member.inactive()));
      } else {
        out.add(new DiffMember(iri, null, member.display(), null, null, member.inactive()));
      }
    }
    return out;
  }

  /** The terms named, in the expansion's order on {@code side}. */
  private static List<String> ordered(Set<String> iris, Evaluated side) {
    List<Member> members = new ArrayList<>(iris.size());
    for (String iri : iris) members.add(side.member(iri));
    members.sort(ValueConstraintEvaluationService::order);
    return members.stream().map(Member::iri).toList();
  }

  private <T> List<T> cut(List<T> list) {
    return list.size() > maxDiffItems ? list.subList(0, maxDiffItems) : list;
  }

  /* ----------------------------------------------------------------------------------------------
   * (system, code) verification
   * -------------------------------------------------------------------------------------------- */

  /**
   * Checks the term a {@code (system, code)} pair names against a field's constraints, with the local membership
   * check, which never asks BioPortal.
   */
  public TermVerification verifyCode(String system, @Nullable String version, String code,
                                     ValueConstraints constraints) {
    return verifyCode(system, version, code, null, constraints);
  }

  /** As {@link #verifyCode(String, String, String, ValueConstraints)}, under a code mapping a caller sent back. */
  public TermVerification verifyCode(String system, @Nullable String version, String code,
                                     CodeMapping.@Nullable Requested codeMapping, ValueConstraints constraints) {
    TermMembershipVerifier local = new TermMembershipVerifier(provider, null);
    return verifyCode(system, version, code, codeMapping, constraints, (iri, field) -> local.verify(iri, field, ""));
  }

  /**
   * Checks the term a {@code (system, code)} pair names against a field's constraints with {@code verifier}. A code
   * its code system's held release does not hold fails, whatever the constraints; a code system this server does not
   * hold and serve is unavailable.
   *
   * @throws IllegalArgumentException when the pair is malformed, such as a system URI with a fragment or an inline
   *                                  version that contradicts {@code version}
   */
  public TermVerification verifyCode(String system, @Nullable String version, String code,
                                     ValueConstraints constraints, TermVerifier verifier) {
    return verifyCode(system, version, code, null, constraints, verifier);
  }

  /**
   * As {@link #verifyCode(String, String, String, ValueConstraints, TermVerifier)}, under a code mapping a caller sent
   * back. The answer carries the evidence a replay needs: the code system, the code, the release and the mapping. A
   * code that names several terms fails with {@code controlledTermCodeAmbiguous} and lists each candidate with the
   * verdict it would receive; the policy does not choose one.
   */
  public TermVerification verifyCode(String system, @Nullable String version, String code,
                                     CodeMapping.@Nullable Requested codeMapping, ValueConstraints constraints,
                                     TermVerifier verifier) {
    CodeResolution resolution;
    try {
      resolution = resolveCode(system, version, code, codeMapping);
    } catch (SQLException e) {
      return TermVerification.unavailable(null, READ_FAILURE);
    }
    CodeEvidence evidence = resolution.evidence();
    return switch (resolution.outcome()) {
      case RESOLVED -> verifier.verify(Objects.requireNonNull(resolution.termIri()), constraints).with(null, evidence);
      case AMBIGUOUS -> {
        List<TermVerification.Candidate> candidates = new ArrayList<>();
        for (String iri : resolution.candidates()) {
          candidates.add(new TermVerification.Candidate(iri, verifier.verify(iri, constraints).status()));
        }
        yield new TermVerification("failed", "controlledTermCodeAmbiguous", resolution.message(), null)
            .with(candidates, evidence);
      }
      case NOT_FOUND -> new TermVerification("failed", "controlledTermCodeNotFound", resolution.message(), null)
          .with(null, evidence);
      case UNAVAILABLE -> TermVerification.unavailable(null, resolution.message()).with(null, evidence);
      case INVALID -> throw new IllegalArgumentException(resolution.message());
    };
  }

  /**
   * The term a {@code (system, code)} pair names. {@code system} is a canonical code system URI, optionally with an
   * inline {@code |version}, or the acronym of a served vocabulary, optionally as {@code sourceSystem:acronym}. The
   * code is looked up among the notations the release declares, then by the IRI its code system derives from it.
   */
  public CodeResolution resolveCode(String system, @Nullable String version, String code) throws SQLException {
    return resolveCode(system, version, code, null);
  }

  /**
   * As {@link #resolveCode(String, String, String)}, under a code mapping a caller sent back. A whole mapping also
   * names the release when no version is given. Under a mapping this server does not hold, the code is unavailable.
   */
  public CodeResolution resolveCode(String system, @Nullable String version, String code,
                                    CodeMapping.@Nullable Requested codeMapping) throws SQLException {
    String requested = system.trim();
    String wanted = code.trim();
    if (requested.isEmpty() || wanted.isEmpty()) {
      return new CodeResolution(CodeResolution.Outcome.INVALID, null, "system and code must not be blank.");
    }
    if (version != null && (version.isBlank() || !version.equals(version.strip()))) {
      return new CodeResolution(CodeResolution.Outcome.INVALID, null, "An explicit version cannot be blank or padded.");
    }
    String pinned = version;
    int pipe = requested.indexOf('|');
    String base = pipe < 0 ? requested : requested.substring(0, pipe).trim();
    String inline = pipe < 0 ? null : system.substring(system.indexOf('|') + 1);
    if (inline != null && (inline.isBlank() || !inline.equals(inline.strip()))) {
      return new CodeResolution(CodeResolution.Outcome.INVALID, null, "An inline version cannot be blank or padded.");
    }
    if (inline != null && pinned != null && !inline.equals(pinned)) {
      return new CodeResolution(CodeResolution.Outcome.INVALID, null, "The inline version '" + inline
          + "' contradicts the version '" + pinned + "'.");
    }
    String release = inline != null ? inline : pinned;
    CodeMapping full = codeMapping == null ? null : codeMapping.full();
    if (release == null && full != null) {
      release = full.release();
      pinned = full.release();
    }
    if (!base.isEmpty() && base.indexOf('/') < 0) {
      SourceKey key = SourceKey.parse(base);
      if (provider.serves(key)) {
        try {
          return inSource(key, release, wanted, codeMapping, base);
        } catch (IllegalArgumentException e) {
          return new CodeResolution(CodeResolution.Outcome.INVALID, null, String.valueOf(e.getMessage()));
        }
      }
    }
    CodeSystemRegistry.SystemUriParseResult parsed = CodeSystemRegistry.parseSystemUri(requested, pinned);
    if (parsed instanceof CodeSystemRegistry.InvalidSystemUri invalid) {
      if ("relativeSystemUri".equals(invalid.reason()) && base.indexOf('/') < 0) {
        return new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null, "No locally served vocabulary has the "
            + "acronym " + base + ", and it is not a canonical code system URI.");
      }
      return new CodeResolution(CodeResolution.Outcome.INVALID, null, invalid.detail());
    }
    CodeSystemRegistry.SystemCodeResolution result;
    try {
      result = registry.resolveSystemCode(requested, pinned, wanted, codeMapping);
    } catch (IllegalArgumentException e) {
      return new CodeResolution(CodeResolution.Outcome.INVALID, null, String.valueOf(e.getMessage()));
    }
    String canonical = result.canonicalSystem() == null ? base : result.canonicalSystem();
    String sourceAcronym = result.sourceAcronym();
    CodeEvidence evidence = new CodeEvidence(canonical, wanted, result.version(), result.matchedBy(),
        result.codeMapping());
    return switch (result.status()) {
      case "resolved", "ambiguous" -> {
        if (sourceAcronym == null || !provider.serves(result.sourceSystem(), sourceAcronym)) {
          yield new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null, "The code system " + canonical
              + " is not served locally.");
        }
        if ("ambiguous".equals(result.status())) {
          yield new CodeResolution(CodeResolution.Outcome.AMBIGUOUS, null, String.valueOf(result.detail()),
              result.candidates() == null ? List.of() : result.candidates(), evidence);
        }
        String termIri = result.termIri();
        if (Boolean.TRUE.equals(result.termVerified()) && termIri != null) {
          yield new CodeResolution(CodeResolution.Outcome.RESOLVED, termIri, "The code resolved to " + termIri + ".",
              List.of(), evidence);
        }
        if ("codeMappingUnavailable".equals(result.reason()) || "snapshotUnavailable".equals(result.reason())) {
          yield new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null, String.valueOf(result.detail()),
              List.of(), evidence);
        }
        String held = result.version() == null ? "the release held" : "release " + result.version().id();
        yield new CodeResolution(CodeResolution.Outcome.NOT_FOUND, null, "The code " + wanted + " is not in " + held
            + " of " + canonical + ".", List.of(), evidence);
      }
      case "unmapped" -> "codeNotFoundInRelease".equals(result.reason())
          ? new CodeResolution(CodeResolution.Outcome.NOT_FOUND, null, String.valueOf(result.detail()), List.of(), evidence)
          : new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null, "Unknown code system " + canonical + ".");
      case "unavailable" -> new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null,
          result.detail() == null ? "The code mapping or snapshot for " + canonical + " is unavailable." : result.detail(),
          List.of(), evidence);
      case "unheld", "resolvedUnheld" -> new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null, release == null
          ? "No release of the code system " + canonical + " is held locally."
          : "Release " + release + " of the code system " + canonical + " is not held locally.");
      case "invalid" -> new CodeResolution(CodeResolution.Outcome.INVALID, null,
          result.detail() == null ? "The code system is malformed." : result.detail());
      default -> new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null, "No code system with the canonical URI "
          + canonical + " is known to this server.");
    };
  }

  /**
   * The term a code names in a served vocabulary named by its acronym, under the release's current code mapping or
   * the one a caller sent back. The release is resolved once, and the code is resolved in the snapshot of that row.
   */
  private CodeResolution inSource(SourceKey key, @Nullable String release, String code,
                                  CodeMapping.@Nullable Requested codeMapping, String system) throws SQLException {
    if (UnversionedSource.current(key.sourceSystem()) ||
        release == null && provider.currentDistribution(key.sourceSystem(), key.acronym()))
      return new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null,
          "An unversioned vocabulary cannot verify a code mapping.");
    // Code requests carry publisher versions or exact identities. Tag discovery belongs to search.
    CodeSystemVersionResolver.Resolved observation = null;
    if (release != null) {
      var systemEntry = registry.entryFor(key.sourceSystem(), key.acronym(), null);
      var selection = CodeSystemVersionResolver.resolve(provider.catalog(), key,
          systemEntry.map(CodeSystemEntry::canonicalSystem).orElse(system),
          systemEntry.map(CodeSystemEntry::versionStyle).orElse(CodeSystemEntry.VERSION_STYLE_EXACT), release);
      if (!(selection instanceof CodeSystemVersionResolver.Resolved resolved)) {
        return new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null,
            "Release " + release + " of " + key.format() + " is not held locally.");
      }
      observation = resolved;
    }
    ReleaseSelector selector = observation == null ? ReleaseSelector.LATEST
        : new ReleaseSelector.Exact(observation.version().id());
    Optional<CatalogSnapshotProvider.OpenedRelease> opened =
        provider.openRelease(key.sourceSystem(), key.acronym(), selector);
    if (opened.isEmpty()) {
      return new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null, release == null
          ? "No release of " + key.format() + " is held locally."
          : "Release " + release + " of " + key.format() + " is not held locally.");
    }
    CatalogStore.SnapshotInfo info = opened.get().info();
    Optional<CodeSystemEntry> entry = registry.entryForRelease(key, info.versionId());
    CodeResolver.Match match = CodeResolver.resolve(opened.get().store(), info.versionId(), entry.orElse(null), code,
        observation == null ? opened.get().notationMapDigest() : observation.notationMapDigest(), codeMapping);
    VersionTriple triple = observation == null
        ? new VersionTriple(info.versionId(), info.effectiveDate(), info.declaredVersion()) : observation.version();
    CodeEvidence evidence = new CodeEvidence(system, code, triple, match.matchedBy(), match.mapping());
    return switch (match.outcome()) {
      case RESOLVED -> new CodeResolution(CodeResolution.Outcome.RESOLVED, match.iri(), match.message(), List.of(),
          evidence);
      case AMBIGUOUS -> new CodeResolution(CodeResolution.Outcome.AMBIGUOUS, null, match.message(),
          match.candidates(), evidence);
      case NOT_FOUND -> new CodeResolution(CodeResolution.Outcome.NOT_FOUND, null, match.message(), List.of(),
          evidence);
      case UNAVAILABLE -> new CodeResolution(CodeResolution.Outcome.UNAVAILABLE, null, match.message(), List.of(),
          evidence);
    };
  }

  /* ----------------------------------------------------------------------------------------------
   * Evaluation
   * -------------------------------------------------------------------------------------------- */

  /** A term an expansion holds, as the first evidence for it reads it. */
  private record Member(String iri, @Nullable String display, boolean inactive, @Nullable Source source,
                        @Nullable String replacedBy) {
    static Member of(String iri, List<Evidence> evidence) {
      String display = null;
      String replacedBy = null;
      boolean inactive = !evidence.isEmpty();
      for (Evidence e : evidence) {
        if (display == null) display = e.label();
        if (replacedBy == null) replacedBy = e.replacedBy();
        inactive &= e.obsolete();
      }
      return new Member(iri, display, inactive, evidence.isEmpty() ? null : evidence.get(0).source(), replacedBy);
    }
  }

  /**
   * One side's expansion: complete or not, its members by IRI and in order, whether it was capped, and what it
   * noticed.
   */
  private record Evaluated(boolean complete, @Nullable Expansion expansion, Map<String, Member> members,
                           List<Member> ordered, boolean capped, List<String> diagnostics) {
    static Evaluated unavailable(List<String> diagnostics) {
      return new Evaluated(false, null, Map.of(), List.of(), false, List.copyOf(new LinkedHashSet<>(diagnostics)));
    }

    Member member(String iri) {
      return Objects.requireNonNull(members.get(iri), iri);
    }
  }

  /** Active before inactive, then display label ignoring case, then IRI. */
  private static int order(Member a, Member b) {
    int compared = Boolean.compare(a.inactive(), b.inactive());
    if (compared != 0) return compared;
    String left = a.display();
    String right = b.display();
    if (left == null || right == null) {
      compared = left == null ? (right == null ? 0 : 1) : -1;
    } else {
      compared = String.CASE_INSENSITIVE_ORDER.compare(left, right);
    }
    return compared != 0 ? compared : a.iri().compareTo(b.iri());
  }

  private Evaluated evaluate(JsonNode constraints, Lens lens) throws SQLException {
    ValueConstraints read = read(constraints);
    if (!read.isComposed() && read.getOntologies().isEmpty() && read.getBranches().isEmpty()
        && read.getClasses().isEmpty()) {
      return Evaluated.unavailable(List.of("The value constraints name no terminology source, so they have no members "
          + "to expand."));
    }
    List<String> problems = new ArrayList<>();
    ObjectNode bound = bind(constraints, problems);
    if (!problems.isEmpty()) {
      return Evaluated.unavailable(problems);
    }
    int readLimit = (int) Math.min(Integer.MAX_VALUE, (long) maxMembers * READ_FACTOR);
    Expansion expansion = new ConstraintEvaluator(provider, readLimit, maxMembers).expand(bound, lens);
    if (!ValueConstraintExpansionResponse.COMPLETE.equals(expansion.status())) {
      List<String> reasons = new ArrayList<>(expansion.diagnostics());
      if (reasons.contains("Expansion limit reached")) {
        reasons.add("An excluded operand holds more than " + readLimit + " terms, the most an expansion reads to "
            + "remove terms, so the expansion cannot be bounded.");
      }
      return Evaluated.unavailable(reasons);
    }
    Map<String, Member> members = new HashMap<>();
    List<Member> ordered = new ArrayList<>(expansion.members().size());
    expansion.members().forEach((iri, evidence) -> {
      Member member = Member.of(iri, evidence);
      members.put(iri, member);
      ordered.add(member);
    });
    ordered.sort(ValueConstraintEvaluationService::order);
    return new Evaluated(true, expansion, members, ordered, expansion.capped(), expansion.diagnostics());
  }

  /**
   * A copy of the constraints in which every source names the exact release it reads. A source that cannot be bound
   * adds the reason to {@code problems}.
   */
  private ObjectNode bind(JsonNode constraints, List<String> problems) throws SQLException {
    ObjectNode copy = constraints.deepCopy();
    for (String kind : GROUPED) {
      for (JsonNode entry : copy.path(kind)) {
        if (!(entry instanceof ObjectNode object)) continue;
        String named = object.path(switch (kind) {
          case "classes" -> "source";
          default -> "acronym";
        }).asText("");
        JsonNode pin = object.path("version");
        // A mapping pins its id exactly; a legacy bare string is a selector, exact only in the form of a hash.
        ReleaseSelector selector = pin.isObject() ? ReleaseSelector.pin(pin.path("id").textValue())
            : ReleaseSelector.parse(pin.textValue());
        if (kind.equals("classes") && TermMembershipVerifier.definedByTheList(object.path("sourceSystem").textValue(),
            object.path("type").textValue(), selector, object.path("iri").textValue())) {
          continue;
        }
        String exact = release(object.path("sourceSystem").textValue(), named.substring(named.lastIndexOf('/') + 1),
            selector, problems);
        if (exact != null) object.put("version", exact);
      }
    }
    bindOperands(copy.path("values"), problems);
    bindOperands(copy.path("exclude"), problems);
    Set<String> distinct = new LinkedHashSet<>(problems);
    problems.clear();
    problems.addAll(distinct);
    return copy;
  }

  private void bindOperands(JsonNode operands, List<String> problems) throws SQLException {
    for (JsonNode operand : operands) {
      if (!(operand instanceof ObjectNode object)) continue;
      String type = object.path("type").asText("");
      if (type.equals(CodedOperand.INTERSECTION)) {
        bindOperands(object.path("of"), problems);
      } else if (type.equals(CodedOperand.REFERENCE)) {
        JsonNode resolved = object.path("resolved");
        if (resolved.isObject()) {
          bindOperands(resolved.path("values"), problems);
          bindOperands(resolved.path("exclude"), problems);
        } else {
          problems.add("The reference " + object.path("id").asText() + "@" + object.path("version").asText()
              + " carries no resolved rules, so the terms it admits cannot be read locally.");
        }
      } else {
        JsonNode pin = object.path("version");
        ReleaseSelector selector = pin.isObject() ? ReleaseSelector.pin(pin.path("id").textValue())
            : ReleaseSelector.LATEST;
        if (type.equals(CodedOperand.CLASS) && TermMembershipVerifier.definedByTheList(
            object.path("sourceSystem").textValue(), object.path("termType").textValue(), selector,
            object.path("sourceIri").textValue())) {
          continue;
        }
        String exact = release(object.path("sourceSystem").textValue(), object.path("sourceAcronym").asText(""),
            selector, problems);
        if (exact != null) object.set("version", JSON.createObjectNode().put("id", exact));
      }
    }
  }

  /** The exact release a source reads: its pin, or the latest release held when it states none. */
  private @Nullable String release(@Nullable String system, String acronym, ReleaseSelector selector,
                                   List<String> problems) throws SQLException {
    if (acronym.isBlank()) return null;
    String label = SourceKey.of(system, acronym).format();
    if (!provider.serves(system, acronym)) {
      problems.add("The vocabulary " + label + " is not served locally. Value constraints are expanded only from "
          + "local snapshots.");
      return null;
    }
    boolean pinned = !(selector instanceof ReleaseSelector.Latest);
    Optional<CatalogStore.SnapshotInfo> info = provider.releaseInfo(system, acronym, selector);
    if (info.isEmpty()) {
      problems.add(pinned ? "The pinned release " + label + "@" + selector.requestText() + " is not held locally."
          : "No release of " + label + " is held locally.");
      return null;
    }
    if (UnversionedSource.current(info.get().sourceSystem())) {
      problems.add("A complete, reproducible expansion is unavailable for unversioned " + acronym + ".");
      return null;
    }
    return info.get().versionId();
  }

  /** The constraints as the server reads them, refusing a malformed shape. */
  private static ValueConstraints read(JsonNode constraints) {
    if (!(constraints instanceof ObjectNode)) {
      throw new IllegalArgumentException("Value constraints must be a JSON object.");
    }
    try {
      return JSON.treeToValue(constraints, ValueConstraints.class);
    } catch (JsonProcessingException | IllegalArgumentException e) {
      CodedCompositionException refusal = CodedCompositionException.find(e);
      if (refusal != null) throw refusal;
      throw new IllegalArgumentException("The value constraints are malformed.", e);
    }
  }

  private static @Nullable String blankToNull(@Nullable String text) {
    return text == null || text.isBlank() ? null : text.trim();
  }

  /* ----------------------------------------------------------------------------------------------
   * Describing members
   * -------------------------------------------------------------------------------------------- */

  /** What a member's release says about it beyond its label: its code, code system, release, vocabulary and optional synonyms. */
  private record Facts(@Nullable String code, @Nullable String system, @Nullable String version,
                       @Nullable String acronym, @Nullable List<String> synonyms) {
    static final Facts NONE = new Facts(null, null, null, null, null);
  }

  /** What one request has looked up, so that each source's code system and snapshot are found once. */
  private final class Context {
    private final Map<Source, Optional<CodeSystemEntry>> entries = new HashMap<>();
    private final Map<Source, Optional<SnapshotStore>> stores = new HashMap<>();

    // A small branch or list should not pay for a scan of the entire vocabulary. For larger expansions,
    // share one bounded set of possible notation matches per release for the lifetime of this filter.
    private static final int DIRECT_LOOKUPS = 64;
    private final Map<Source, Integer> lookups = new HashMap<>();
    private final Map<Source, Optional<Set<String>>> candidates = new HashMap<>();
    private int remainingCandidates = MAX_EXPANDED_MEMBERS;

    boolean codeContains(SnapshotStore store, Source source, String iri, String needle) throws SQLException {
      if (source.resolved() == null) return false;
      Optional<Set<String>> matches = candidates.get(source);
      if (matches == null && lookups.merge(source, 1, Integer::sum) > DIRECT_LOOKUPS) {
        matches = store.notationCandidates(needle, remainingCandidates);
        candidates.put(source, matches);
        remainingCandidates -= matches.orElse(Set.of()).size();
      }
      // CodeResolver can only serve a declared notation or the code derived from this IRI. Always check
      // positives with the resolver: a matching notation can be ambiguous or outranked by a different one.
      if (matches != null && matches.isPresent() && !matches.get().contains(iri)) {
        CodeSystemEntry system = entry(source).orElse(null);
        if (system == null || !contains(system.iriToCode(iri), needle)) return false;
      }
      return contains(code(store, source, iri), needle);
    }

    Facts facts(Member member) throws SQLException {
      return facts(member, false);
    }

    Facts facts(Member member, boolean includeSynonyms) throws SQLException {
      Source source = member.source();
      if (source == null) return Facts.NONE;
      // An answer the list itself defines has no release, code or code system. Its source says so.
      if (source.resolved() == null) return new Facts(null, null, null, source.acronym(), null);
      Optional<SnapshotStore> store = store(source);
      String code = store.isPresent() ? code(store.get(), source, member.iri()) : null;
      List<String> synonyms = null;
      if (includeSynonyms && store.isPresent()) {
        List<String> rawSynonyms = store.get().synonyms(member.iri());
        if (!rawSynonyms.isEmpty()) {
          synonyms = List.copyOf(rawSynonyms);
        }
      }
      Optional<CodeSystemEntry> entry = entry(source);
      String system = entry.isPresent() ? entry.get().canonicalSystem()
          : SourceKey.of(source.sourceSystem(), source.acronym()).format();
      String version = source.resolved() != null ? source.resolved() : source.declared();
      return new Facts(code, system, version, source.acronym(), synonyms);
    }

    /**
     * The code that names a term in its release: the first declared code, in the order the release serves them, that
     * resolves back to the term, else the derived code when it does. Null when no code names the term unambiguously,
     * so a member never carries a code that would resolve to a different term.
     */
    @Nullable String code(SnapshotStore store, Source source, String iri) throws SQLException {
      String release = source.resolved();
      if (release == null) {
        return null;
      }
      return CodeResolver.codeFor(store, release, entry(source).orElse(null), iri);
    }

    /**
     * The code system of the release a source reads. A source can be renamed between releases, so one release's code
     * system never answers for another.
     */
    private Optional<CodeSystemEntry> entry(Source source) throws SQLException {
      Optional<CodeSystemEntry> known = entries.get(source);
      if (known == null) {
        String release = source.resolved();
        known = release == null ? registry.entryFor(source.sourceSystem(), source.acronym(), null)
            : registry.entryForRelease(SourceKey.of(source.sourceSystem(), source.acronym()), release);
        entries.put(source, known);
      }
      return known;
    }

    private Optional<SnapshotStore> store(Source source) {
      Optional<SnapshotStore> known = stores.get(source);
      if (known == null) {
        String release = source.resolved();
        known = release == null ? Optional.empty()
            : provider.forOntology(source.sourceSystem(), source.acronym(), release);
        stores.put(source, known);
      }
      return known;
    }
  }
}
