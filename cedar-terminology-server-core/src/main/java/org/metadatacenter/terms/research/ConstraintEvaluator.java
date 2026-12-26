package org.metadatacenter.terms.research;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.CodedOperand;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.SqliteTerminologyService.SnapshotProvider;
import org.metadatacenter.terms.TermMembershipVerifier;
import org.metadatacenter.terms.TermVerification;
import org.metadatacenter.terms.store.BranchOperator;
import org.metadatacenter.terms.store.ReleaseSelector;
import org.metadatacenter.terms.store.SnapshotStore;

import org.jspecify.annotations.Nullable;
import java.sql.SQLException;
import java.util.*;

/** Offline, bounded expansion of coded fields. No label queries or remote fallback.
 * One evaluator per immutable set of snapshots and permission scope.
 *
 * <p>A branch admits what its operator states, and an obsolete term is a member only when the field
 * sets {@code includeInactive}, as the membership check reads them. A legacy {@link RootPolicy} still
 * decides a branch that states no operator, so a study of root handling can ask what a field would
 * hold under either reading; a branch that states its operator is read as stated.
 *
 * <p>A composed rule, which states {@code values} and {@code exclude}, is expanded as
 * {@code (⋃ values) \ (⋃ exclude)}, an intersection as what every one of its operands holds. Each resolved
 * reference is expanded under its own {@code includeInactive}, and the referring rule then keeps an inactive term
 * only when it admits inactive terms itself. A reference without resolved rules, like any operand that cannot be
 * read, leaves the whole expansion unavailable: no exclusion or intersection operand is ever skipped. A projection
 * of a composed rule asks the exact membership check about each requested identifier, so no operand is enumerated
 * to answer it.
 *
 * <p>A production expansion, {@link #expand(JsonNode, Lens)}, reads a rule whose every source already names its exact
 * release. A {@link Lens} chooses the label recorded for each term and which terms of the rule's union are kept, and
 * a bounded evaluator stops each operand whose terms the rule admits at its cap. Stopping such an operand early can
 * only leave members out, so the expansion stays exact for the members it reports and says it was capped. An
 * operand whose terms the rule removes is never stopped early: it is read completely or the expansion is
 * unavailable.
 *
 * <p>A class that the rule itself defines, such as a caDSR permissible value, belongs to no vocabulary. The entry is
 * the only evidence for it, so it is a member under its stated label, active, and read from no release. */
public final class ConstraintEvaluator {
  /**
   * How a branch that states no operator is read. {@link #DECLARED} reads it as the default,
   * {@code is-a}, which is what search, retrieval and the membership check do. {@link #INCLUSIVE}
   * reads it as {@code is-a} too and {@link #DESCENDANTS} as {@code descendant-of}.
   */
  public enum RootPolicy {
    DESCENDANTS, INCLUSIVE, DECLARED;

    BranchOperator unstated() {
      return this == DESCENDANTS ? BranchOperator.DESCENDANT_OF : BranchOperator.IS_A;
    }
  }
  /** One operand. {@code operator} is the reading a branch applies; a value set reads its direct
   * children, and every other kind has none. {@code sourceSystem} is the system the vocabulary comes from, null for
   * BioPortal. */
  public record Source(String kind, int ordinal, String acronym, @Nullable String declared, @Nullable String resolved,
                       String target, int maxDepth, @Nullable BranchOperator operator, @Nullable String sourceSystem) {
    public Source(String kind, int ordinal, String acronym, @Nullable String declared, @Nullable String resolved,
                  String target, int maxDepth, @Nullable BranchOperator operator) {
      this(kind, ordinal, acronym, declared, resolved, target, maxDepth, operator, null);
    }

    public Source(String kind, int ordinal, String acronym, @Nullable String declared, @Nullable String resolved,
                  String target, int maxDepth) {
      this(kind, ordinal, acronym, declared, resolved, target, maxDepth, null, null);
    }
  }
  public record Evidence(Source source, List<String> path, @Nullable String label, boolean obsolete, @Nullable String replacedBy) {}
  public record Check(String decision, String reason, TermVerification verification) {}
  public record Coverage(Map<String,Integer> records, Map<String,Integer> occurrences) {}
  /** {@code capped} says a bounded evaluator stopped an operand at its cap, so more terms may belong to the rule. */
  public record Expansion(String status, List<Source> sources, Map<String,List<Evidence>> members,
                          List<String> diagnostics, Map<String,Check> checks, @Nullable Coverage coverage,
                          boolean capped) {
    public Expansion(String status, List<Source> sources, Map<String,List<Evidence>> members,
                     List<String> diagnostics, Map<String,Check> checks, @Nullable Coverage coverage) {
      this(status, sources, members, diagnostics, checks, coverage, false);
    }

    public String decision(@Nullable String iri) {
      if (iri == null || iri.isBlank()) return "missing";
      if (!status.equals("complete")) return "unresolved";
      return members.containsKey(iri) ? "included" : "excluded";
    }

    /** Record counts are mutually exclusive. A known exclusion dominates an incomplete record. */
    private Coverage measure(List<List<String>> observations, Set<String> unknown) {
      Map<String,Integer> records = new TreeMap<>(), occurrences = new TreeMap<>();
      for (List<String> record : observations) {
        Set<String> outcomes = new HashSet<>();
        for (String iri : record) {
          String outcome = unknown.contains(iri) ? "unresolved" : decision(iri);
          occurrences.merge(outcome, 1, Integer::sum);
          outcomes.add(outcome);
        }
        String outcome = outcomes.contains("excluded") ? "excluded" : outcomes.contains("unresolved")
            ? "unresolved" : outcomes.contains("missing") || outcomes.isEmpty() ? "missing" : "included";
        records.merge(outcome, 1, Integer::sum);
      }
      return new Coverage(records, occurrences);
    }
  }

  public record Difference(String status, @Nullable Set<String> added, @Nullable Set<String> removed, @Nullable Set<String> shared,
                           @Nullable Set<String> labelsChanged, @Nullable Set<String> pathsChanged, @Nullable Set<String> metadataChanged) {}

  public static Difference compare(Expansion before, Expansion after) {
    if (!before.status.equals("complete") || !after.status.equals("complete"))
      return new Difference("unavailable", null, null, null, null, null, null);
    Set<String> removed = new TreeSet<>(before.members.keySet()), added = new TreeSet<>(after.members.keySet());
    Set<String> shared = new TreeSet<>(removed);
    shared.retainAll(added);
    removed.removeAll(shared);
    added.removeAll(shared);
    Set<String> labels = new TreeSet<>(), paths = new TreeSet<>(), metadata = new TreeSet<>();
    for (String iri : shared) {
      var left = Objects.requireNonNull(before.members.get(iri));
      var right = Objects.requireNonNull(after.members.get(iri));
      if (!attributes(left, Evidence::label).equals(attributes(right, Evidence::label))) labels.add(iri);
      if (!attributes(left, e -> Arrays.asList(e.obsolete, e.replacedBy))
          .equals(attributes(right, e -> Arrays.asList(e.obsolete, e.replacedBy)))) metadata.add(iri);
      if (!attributes(left, ConstraintEvaluator::route).equals(attributes(right, ConstraintEvaluator::route)))
        paths.add(iri);
    }
    return new Difference("complete", added, removed, shared, labels, paths, metadata);
  }

  private static Set<Object> attributes(List<Evidence> evidence, java.util.function.Function<Evidence,Object> fn) {
    Set<Object> values = new HashSet<>();
    evidence.forEach(e -> values.add(fn.apply(e)));
    return values;
  }

  private static Object route(Evidence e) {
    return List.of(e.source.kind, e.source.acronym, e.path);
  }

  /**
   * How an evaluation reads each term a rule admits. The default records the preferred label and keeps every term.
   *
   * <p>{@link #keeps} is asked only about a term of the rule's union, never about a term an exclusion removes, so a
   * lens can narrow what the rule reports but never what it removes.
   */
  public interface Lens {
    /** Records each term's preferred label and keeps every term. */
    Lens PLAIN = new Lens() {};

    /** The label to record for a term, given its preferred label in the snapshot. */
    default @Nullable String label(SnapshotStore store, String iri, @Nullable String preferred) throws SQLException {
      return preferred;
    }

    /** Whether to keep a term the rule's union admits, given the label recorded for it. */
    default boolean keeps(SnapshotStore store, Source source, String iri, @Nullable String label, boolean obsolete)
        throws SQLException {
      return true;
    }

    /** Whether to keep an answer the rule itself defines, which no snapshot holds, given its stated label. */
    default boolean keepsListed(String iri, @Nullable String label) {
      return true;
    }
  }

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<String> KINDS = List.of("branches", "classes", "valueSets", "ontologies");
  private final SnapshotProvider provider;
  private final TermMembershipVerifier verifier;
  private final int limit;
  private final int cap;
  private final boolean bounded;

  public ConstraintEvaluator(SnapshotProvider provider, int limit) {
    this(provider, limit, Integer.MAX_VALUE, false);
  }

  /**
   * A bounded evaluator. Each operand whose terms the rule admits stops at {@code cap} members, and all of them
   * together at {@code limit}; the expansion then reports itself capped. An operand whose terms the rule removes
   * must fit within {@code limit} or the expansion is unavailable.
   */
  public ConstraintEvaluator(SnapshotProvider provider, int limit, int cap) {
    this(provider, limit, cap, true);
  }

  private ConstraintEvaluator(SnapshotProvider provider, int limit, int cap, boolean bounded) {
    if (!provider.supportsVersionPins() || limit < 1 || cap < 1) {
      throw new IllegalArgumentException("Require pins, a positive limit and a positive cap");
    }
    this.provider = provider;
    this.verifier = new TermMembershipVerifier(provider, null);
    this.limit = limit;
    this.cap = cap;
    this.bounded = bounded;
  }

  /**
   * Expands a rule whose every source names the exact release to read. Nothing is assigned a release here, and no
   * source is read at its latest release: a source without an exact release leaves the expansion unavailable.
   * Every branch is read as it states its operator.
   */
  public Expansion expand(JsonNode definition, Lens lens) throws SQLException {
    return evaluateInternal(definition, Map.of(), RootPolicy.DECLARED, List.of(), null, null, null, lens);
  }

  /** Assign a scenario release only where a source has no fixed pin. Never mutate the input. */
  public Expansion evaluate(JsonNode definition, Map<String,String> versions, RootPolicy policy,
                            Collection<String> probes, @Nullable List<List<String>> observations) throws SQLException {
    return evaluate(definition, versions, policy, probes, observations, null);
  }

  /** As {@link #evaluate(JsonNode, Map, RootPolicy, Collection, List)}, every branch read as it states. */
  public Expansion evaluate(JsonNode definition, Map<String,String> versions,
                            Collection<String> probes, @Nullable List<List<String>> observations) throws SQLException {
    return evaluate(definition, versions, RootPolicy.DECLARED, probes, observations, null);
  }

  /** Only exact pins matching this baseline and vocabulary participate in this hypothetical change. */
  record PinUpgrade(String acronym, String baseline) {}

  /** Membership on the requested keys only. Never treat this as an enumeration or compare its size to one. */
  record Projection(String status, List<String> diagnostics, @Nullable Set<String> included) {}

  Projection project(JsonNode definition, Map<String,String> versions, Collection<String> identifiers)
      throws SQLException {
    return project(definition, versions, RootPolicy.DECLARED, identifiers);
  }

  Projection project(JsonNode definition, Map<String,String> versions, RootPolicy policy,
                     Collection<String> identifiers) throws SQLException {
    if (identifiers.size() > limit || identifiers.stream().anyMatch(iri -> iri == null || iri.isBlank()))
      throw new IllegalArgumentException("Provide a bounded batch of nonblank IRIs");
    var requested = new TreeSet<>(identifiers);
    var result = evaluateInternal(definition, versions, policy, List.of(), null, null, new HashSet<>(requested),
        Lens.PLAIN);
    if (!result.status.equals("complete")) return new Projection("unresolved", result.diagnostics, null);
    requested.retainAll(result.members.keySet());
    return new Projection("complete", result.diagnostics, requested);
  }

  Expansion evaluate(JsonNode definition, Map<String,String> versions, RootPolicy policy,
                     Collection<String> probes, @Nullable List<List<String>> observations,
                     @Nullable PinUpgrade upgrade) throws SQLException {
    return evaluateInternal(definition, versions, policy, probes, observations, upgrade, null, Lens.PLAIN);
  }

  private Expansion evaluateInternal(JsonNode definition, Map<String,String> versions, RootPolicy policy,
                                    Collection<String> probes, @Nullable List<List<String>> observations,
                                    @Nullable PinUpgrade upgrade, @Nullable Set<String> projection, Lens lens)
      throws SQLException {
    Objects.requireNonNull(policy);
    if (upgrade != null) {
      String candidate = versions.get(upgrade.acronym);
      if (candidate == null || candidate.isBlank() || candidate.equalsIgnoreCase("latest")
          || upgrade.baseline.isBlank() || upgrade.baseline.equalsIgnoreCase("latest")
          || candidate.equals(upgrade.baseline))
        throw new IllegalArgumentException("Specify distinct, fixed baseline and candidate IDs");
    }
    State state = new State(lens);
    ValueConstraints constraints;
    try {
      if (!(definition instanceof ObjectNode object)) throw new IllegalArgumentException();
      ObjectNode copy = object.deepCopy();
      for (String kind : KINDS) {
        JsonNode entries = copy.path(kind);
        if (entries.isMissingNode() || entries.isNull()) continue;
        if (!entries.isArray()) throw new IllegalArgumentException();
        for (int i = 0; i < entries.size(); i++) {
          if (!(entries.get(i) instanceof ObjectNode entry)) throw new IllegalArgumentException();
          String name = required(entry, switch (kind) {
            case "classes" -> "source";
            case "valueSets" -> "vsCollection";
            default -> "acronym";
          });
          name = name.substring(name.lastIndexOf('/') + 1);
          if (name.isBlank()) throw new IllegalArgumentException();
          String target = kind.equals("ontologies") ? "" : required(entry, "uri");
          JsonNode pin = entry.path("version");
          String declared = pin.isObject() ? required(pin, "id") : pin.textValue();
          if (kind.equals("classes") && TermMembershipVerifier.definedByTheList(entry.path("sourceSystem").textValue(),
              name, ReleaseSelector.parse(declared), entry.path("iri").textValue())) {
            Source source = new Source(kind, i, name, null, null, target, 0, null, entry.path("sourceSystem").textValue());
            state.sources.add(source);
            state.listed.put(source, stated(entry, "prefLabel", "label"));
            continue;
          }
          if (pin.isArray() || (pin.isValueNode() && !pin.isNull() && !pin.isTextual())) throw new IllegalArgumentException();
          String resolved = declared;
          boolean upgradePin = upgrade != null && name.equals(upgrade.acronym) && upgrade.baseline.equals(declared);
          if (upgradePin || declared == null || declared.isBlank() || declared.equalsIgnoreCase("latest")) {
            resolved = versions.get(name);
            if (resolved == null || resolved.isBlank() || resolved.equalsIgnoreCase("latest")) {
              state.problems.add("No explicit simulation release for " + name);
              resolved = null;
            } else entry.put("version", resolved);
          }
          JsonNode depth = entry.path("maxDepth");
          if (!depth.isMissingNode() && !depth.isNull() && (!depth.isIntegralNumber() || !depth.canConvertToInt()
              || depth.asInt() < 0)) throw new IllegalArgumentException();
          BranchOperator operator = switch (kind) {
            case "branches" -> entry.has("operator")
                ? BranchOperator.fromText(entry.path("operator").textValue()).orElseThrow(IllegalArgumentException::new)
                : policy.unstated();
            case "valueSets" -> BranchOperator.DESCENDANT_OF;
            default -> null;
          };
          Source source = new Source(kind, i, name, declared, resolved, target,
              kind.equals("valueSets") ? 1 : depth.asInt(0), operator, entry.path("sourceSystem").textValue());
          state.sources.add(source);
          // An ontology or value set can name terms it leaves out, as the membership check reads them.
          JsonNode exclusions = entry.path("exclusions");
          if (exclusions.isArray() && !exclusions.isEmpty()) {
            Set<String> excluded = new HashSet<>();
            exclusions.forEach(term -> { if (term.isTextual()) excluded.add(term.textValue()); });
            state.excluded.put(source, excluded);
          }
        }
      }
      CompositeRule composed = null;
      if (copy.has("values") || copy.has("exclude")) {
        // Read the rule as stated first, so a refusal names what was stated, not what a release assignment added.
        JSON.treeToValue(copy, ValueConstraints.class);
        composed = state.bind(copy, versions, policy, upgrade);
      }
      constraints = JSON.treeToValue(copy, ValueConstraints.class);
      state.includeInactive = constraints.isIncludeInactive();
      if (constraints.getActions() != null) for (var action : constraints.getActions()) {
        if (action == null || !Set.of("move", "delete").contains(Objects.toString(action.getAction(), ""))
            || action.getTermUri() == null || action.getSource() == null || action.getSource().isBlank()
            || action.getTermUri().isBlank()) throw new IllegalArgumentException();
      }
      if (state.sources.isEmpty() && composed == null) state.problems.add("No supported terminology constraint");
      if (composed != null) state.evaluate(composed, constraints, projection);
      else for (Source source : state.sources) {
        if (state.listed.containsKey(source)) {
          if (projection == null) state.readOperand(true, () -> state.addListed(source, state.members));
          else if (projection.contains(source.target)) state.members.putIfAbsent(source.target, new ArrayList<>());
          continue;
        }
        if (source.resolved == null) continue;
        JsonNode entry = copy.path(source.kind).path(source.ordinal);
        SnapshotStore store = resolve(source, entry, state);
        if (store == null) continue;
        state.stores.add(store);
        if (source.kind.equals("ontologies")) {
          if (projection == null) state.readOperand(true, () -> state.ontology(store, source));
          else {
            // No paths or labels leave the projection. Keep keys for union and action semantics only.
            for (String iri : projection) {
              if (!state.members.containsKey(iri) && state.admitted(store, iri)) state.members.put(iri, new ArrayList<>());
            }
          }
        } else if (!store.contains(source.target)) {
          state.problems.add("Missing target: " + source.target);
        } else if (projection != null && state.sources.stream().anyMatch(s -> s.kind.equals("ontologies")
            && s.acronym.equals(source.acronym) && Objects.equals(s.resolved, source.resolved))) {
          // This exact release already contributes every concept. The target must still resolve.
          continue;
        } else if (source.kind.equals("classes")) {
          if (state.admitted(store, source.target)) state.readOperand(true, () -> state.add(store, source, List.of(source.target)));
        } else {
          state.readOperand(true, () -> state.walk(store, source));
        }
      }
      state.actions(constraints);
    } catch (IllegalArgumentException | JsonProcessingException e) {
      var refusal = org.metadatacenter.cedar.terminology.validation.integratedsearch.CodedCompositionException.find(e);
      state.problems.add(refusal == null ? "Malformed or unsupported constraint"
          : "Malformed or unsupported constraint (" + refusal.failure().code() + "): " + refusal.getMessage());
      constraints = null;
    } catch (LimitReached e) {
      state.problems.add("Expansion limit reached");
      constraints = null;
    }

    String status = state.problems.isEmpty() ? "complete" : state.members.isEmpty() ? "unavailable" : "partial";
    state.warnings.addAll(state.problems);
    Map<String,Check> checks = new TreeMap<>();
    Expansion result = new Expansion(status, state.sources, state.members, state.warnings, checks, null, state.capped);
    for (String iri : probes) {
      String decision = result.decision(iri);
      // An unassigned scenario must never reach the provider's implicit latest lookup.
      TermVerification original = constraints == null || state.unresolved || state.sources.stream()
              .anyMatch(s -> s.resolved == null && !state.listed.containsKey(s))
          ? TermVerification.unavailable(iri, "Cannot bind every source to an exact release.")
          : verifier.verify(iri, constraints, "");
      String reason = state.actions.getOrDefault(iri, switch (decision) {
        case "included" -> "See membership paths";
        case "excluded" -> state.roots.contains(iri) ? "Branch root excluded by its operator or policy"
            : "Outside evaluated sources, depth or activity";
        default -> "See diagnostics";
      });
      checks.put(iri, new Check(decision, reason, original));
    }
    if (observations == null) return result;
    // A code absent from every selected source is unresolved for historical coverage.
    // The exact verifier's separate pass/fail status is deliberately preserved above.
    Set<String> unknown = new HashSet<>();
    if (status.equals("complete")) {
      Set<String> checked = new HashSet<>();
      for (var record : observations) for (var iri : record) {
        if (iri == null || iri.isBlank() || state.members.containsKey(iri) || !checked.add(iri)) continue;
        boolean found = false;
        for (var source : state.listed.keySet()) if (source.target.equals(iri)) { found = true; break; }
        for (var store : state.stores) if (store.contains(iri)) { found = true; break; }
        if (!found) unknown.add(iri);
      }
    }
    return new Expansion(status, state.sources, state.members, state.warnings, checks, result.measure(observations, unknown),
        state.capped);
  }

  /** The first of these properties that the entry states as text, or null. */
  private static @Nullable String stated(JsonNode entry, String... keys) {
    for (String key : keys) {
      String value = entry.path(key).textValue();
      if (value != null && !value.isBlank()) return value;
    }
    return null;
  }

  private static String required(JsonNode entry, String key) {
    String value = entry.path(key).textValue();
    if (value == null || value.isBlank()) throw new IllegalArgumentException();
    return value;
  }

  /**
   * The snapshot a source names, read at its exact release from the system it names. A composed operand states its
   * vocabulary's identity as {@code sourceIri} and a grouped entry as {@code iri}; when stated it must match the
   * release's identity. A source outside BioPortal must state it, as the membership check requires.
   */
  private @Nullable SnapshotStore resolve(Source source, JsonNode entry, State state) throws SQLException {
    String version = Objects.requireNonNull(source.resolved);
    String iri = entry.path(entry.has("sourceAcronym") ? "sourceIri" : "iri").textValue();
    String system = system(source.sourceSystem());
    if (provider instanceof CatalogSnapshotProvider catalog) {
      var info = catalog.snapshotInfo(system, source.acronym, version);
      if (info.isEmpty() || !info.get().versionId().equals(source.resolved)) {
        state.unavailable("Unknown or non-exact release: " + source.acronym + "@" + source.resolved);
        return null;
      }
    }
    if (iri != null ? !(provider instanceof CatalogSnapshotProvider catalog)
        || catalog.sourceIdentity(system, source.acronym, version).filter(id -> iri.equals(id.iri())).isEmpty()
        : system != null) {
      state.unavailable("Unverified source identity: " + source.acronym);
      return null;
    }
    var selected = open(system, source.acronym, version);
    if (selected.isEmpty()) state.unavailable("Unavailable snapshot: " + source.acronym + "@" + source.resolved);
    return selected.orElse(null);
  }

  /** A source's snapshot at one release, asking a BioPortal source's provider as it always has been asked. */
  private Optional<SnapshotStore> open(@Nullable String system, String acronym, String version) {
    return system == null ? provider.forOntology(acronym, version) : provider.forOntology(system, acronym, version);
  }

  /** A source system, or null for BioPortal, whichever way it is spelled. */
  private static @Nullable String system(@Nullable String sourceSystem) {
    return sourceSystem == null || sourceSystem.isBlank() || sourceSystem.equalsIgnoreCase("bioportal")
        ? null : sourceSystem;
  }

  /** A composed rule with each operand bound to its release. */
  private record CompositeRule(List<Operand> values, List<Operand> exclude, boolean includeInactive) {}
  private sealed interface Operand permits Atom, Both, Referenced {}
  /** A class, branch or ontology, with its entry as bound. */
  private record Atom(Source source, ObjectNode entry) implements Operand {}
  /** An intersection. */
  private record Both(List<Operand> of) implements Operand {}
  /** A reference, with its resolved rules when the snapshot carries them. */
  private record Referenced(String label, @Nullable CompositeRule rule) implements Operand {}
  /** A term a composed operand holds: whether an active witness holds it, and the evidence for it. */
  private record Hit(boolean active, List<Evidence> evidence) {
    Hit or(Hit other) {
      List<Evidence> both = new ArrayList<>(evidence);
      both.addAll(other.evidence);
      return new Hit(active || other.active, both);
    }

    Hit and(Hit other) {
      List<Evidence> both = new ArrayList<>(evidence);
      both.addAll(other.evidence);
      return new Hit(active && other.active, both);
    }
  }

  private static final class LimitReached extends RuntimeException {}

  /** A bounded evaluation stopping the operand it is reading, keeping what the operand has added. */
  private static final class OperandFull extends RuntimeException {}

  @FunctionalInterface private interface Read { void run() throws SQLException; }

  private final class State {
    final Map<String,List<Evidence>> members = new TreeMap<>();
    final List<String> warnings = new ArrayList<>(), problems = new ArrayList<>();
    final List<Source> sources = new ArrayList<>();
    final Map<String,String> actions = new HashMap<>();
    final Set<SnapshotStore> stores = new LinkedHashSet<>();
    final Set<String> roots = new HashSet<>();
    // The terms an ontology or value set entry names as left out of it.
    final Map<Source,Set<String>> excluded = new HashMap<>();
    // The classes the rule itself defines, each with the label it states.
    final Map<Source,@Nullable String> listed = new HashMap<>();
    final Lens lens;
    boolean unresolved;
    // Whether an obsolete term can be a member, as the field states; absent is false.
    boolean includeInactive;
    int count;
    long pathEntries;
    // Above zero while an operand whose terms the rule removes is read: such an operand is read completely.
    int removing;
    // While an operand of the rule's own union is read, the lens decides which of its terms to keep.
    boolean filtering;
    // What the operand being read has added, and what every operand of the union has added, in a bounded evaluation.
    int operandCount;
    long unionCount, unionPathEntries;
    boolean capped;

    State(Lens lens) {
      this.lens = lens;
    }

    void unavailable(String message) {
      unresolved = true;
      problems.add(message);
    }

    /** Whether reading may stop early here: in a bounded evaluation, outside every operand whose terms are removed. */
    boolean truncating() {
      return bounded && removing == 0;
    }

    /**
     * Reads one operand. {@code filter} says the operand belongs to the rule's own union, so the lens decides which
     * of its terms are kept. A bounded evaluation stops the operand at its cap and keeps what it has read.
     */
    void readOperand(boolean filter, Read read) throws SQLException {
      boolean outer = filtering;
      filtering = filter;
      operandCount = 0;
      try {
        read.run();
      } catch (OperandFull full) {
        capped = true;
      } finally {
        filtering = outer;
      }
    }

    /**
     * Accounts for one more member with a path of {@code length} terms. A bounded evaluation stops the operand of
     * the union at its cap, and every operand of the union once all of them reach the limit; anything else past the
     * limit fails the evaluation.
     */
    void charge(int length) {
      if (truncating()) {
        if (operandCount >= cap || unionCount >= limit || unionPathEntries + length > 64L * limit) {
          throw new OperandFull();
        }
        operandCount++;
        unionCount++;
        unionPathEntries += length;
        return;
      }
      pathEntries += length;
      if (++count > limit || pathEntries > 64L * limit) throw new LimitReached();
    }

    /** The label recorded for a term: the lens chooses one for a term the rule may report. */
    @Nullable String label(SnapshotStore store, String iri, @Nullable String preferred) throws SQLException {
      return removing == 0 ? lens.label(store, iri, preferred) : preferred;
    }

    /** Whether the snapshot holds the term, and holds it active unless obsolete terms are admitted. */
    boolean admitted(SnapshotStore store, String iri) throws SQLException {
      return admitted(store, iri, includeInactive);
    }

    boolean admitted(SnapshotStore store, String iri, boolean inactive) throws SQLException {
      var meta = store.conceptMeta(iri);
      return meta.isPresent() && (inactive || !meta.get().obsolete());
    }

    void ontology(SnapshotStore store, Source source) throws SQLException {
      ontology(store, source, members, includeInactive);
    }

    void ontology(SnapshotStore store, Source source, Map<String,List<Evidence>> into, boolean inactive)
        throws SQLException {
      // Every term counts toward an unbounded evaluation's limit, so a whole ontology too large for it is refused
      // before a page is read.
      if (!truncating() && store.conceptCount() > limit - count) throw new LimitReached();
      Set<String> skipped = excluded.getOrDefault(source, Set.of());
      String cursor = null;
      while (true) {
        var page = store.conceptStatesAfter(cursor, 512);
        for (var term : page) {
          cursor = term.iri();
          if ((!inactive && term.obsolete()) || skipped.contains(cursor)) continue;
          String label = label(store, cursor, term.prefLabel());
          if (filtering && !lens.keeps(store, source, cursor, label, term.obsolete())) continue;
          if (truncating()) charge(1);
          else {
            count++;
            pathEntries++;
          }
          into.computeIfAbsent(cursor, ignored -> new ArrayList<>()).add(
              new Evidence(source, List.of(cursor), label, term.obsolete(), term.replacedBy()));
        }
        if (page.size() < 512) break;
      }
    }

    void add(SnapshotStore store, Source source, List<String> path) throws SQLException {
      add(store, source, path, members);
    }

    void add(SnapshotStore store, Source source, List<String> path, Map<String,List<Evidence>> into)
        throws SQLException {
      String iri = path.getLast();
      if (excluded.getOrDefault(source, Set.of()).contains(iri)) return;
      var meta = store.conceptMeta(iri).orElseThrow();
      String label = label(store, iri, store.prefLabel(iri).orElse(null));
      if (filtering && !lens.keeps(store, source, iri, label, meta.obsolete())) return;
      charge(path.size());
      into.computeIfAbsent(iri, ignored -> new ArrayList<>()).add(
          new Evidence(source, path, label, meta.obsolete(), meta.replacedBy()));
    }

    /** Adds an answer the rule itself defines. */
    void addListed(Source source, Map<String,List<Evidence>> into) {
      String label = listed.get(source);
      if (filtering && !lens.keepsListed(source.target, label)) return;
      charge(1);
      into.computeIfAbsent(source.target, ignored -> new ArrayList<>()).add(
          new Evidence(source, List.of(source.target), label, false, null));
    }

    // Breadth first, preserving one deterministic shortest explanation per source and member. An
    // inactive or, under descendant-leaf, inner term is walked through but is not a member.
    void walk(SnapshotStore store, Source source) throws SQLException {
      walk(store, source, members, includeInactive);
    }

    void walk(SnapshotStore store, Source source, Map<String,List<Evidence>> into, boolean inactive)
        throws SQLException {
      roots.add(source.target);
      BranchOperator operator = Objects.requireNonNull(source.operator);
      if (operator.admitsBase() && admitted(store, source.target, inactive))
        add(store, source, List.of(source.target), into);
      Set<String> seen = new HashSet<>();
      seen.add(source.target);
      Deque<List<String>> pending = new ArrayDeque<>();
      pending.add(List.of(source.target));
      while (!pending.isEmpty()) {
        var path = pending.removeFirst();
        if (source.maxDepth > 0 && path.size() > source.maxDepth) continue;
        String parent = path.getLast();
        for (String child : store.children(parent)) {
          if (!seen.add(child)) {
            if (warnings.size() < 100 && (path.contains(child) || store.subsumes(child, parent)))
              warnings.add("Cycle: " + parent + " -> " + child);
            continue;
          }
          var next = new ArrayList<>(path);
          next.add(child);
          var frozen = List.copyOf(next);
          if (admitted(store, child, inactive) && (operator != BranchOperator.DESCENDANT_LEAF || store.isLeaf(child)))
            add(store, source, frozen, into);
          pending.addLast(frozen);
        }
      }
    }

    /* ----------------------------------------------------------------------------------------------
     * Composed rules.
     * -------------------------------------------------------------------------------------------- */

    /** Assigns each composed operand its release, as {@link #evaluateInternal} does for grouped entries. */
    CompositeRule bind(JsonNode rules, Map<String,String> versions, RootPolicy policy, @Nullable PinUpgrade upgrade) {
      JsonNode flag = rules.path("includeInactive");
      return new CompositeRule(operands(rules.path("values"), versions, policy, upgrade),
          operands(rules.path("exclude"), versions, policy, upgrade), flag.isBoolean() && flag.booleanValue());
    }

    private List<Operand> operands(JsonNode entries, Map<String,String> versions, RootPolicy policy,
                                   @Nullable PinUpgrade upgrade) {
      if (entries.isMissingNode()) return List.of();
      if (!entries.isArray()) throw new IllegalArgumentException();
      List<Operand> operands = new ArrayList<>();
      for (JsonNode entry : entries) {
        if (CodedOperand.INTERSECTION.equals(entry.path("type").textValue())) {
          List<Operand> of = new ArrayList<>();
          for (JsonNode atom : entry.path("of")) of.add(atom(atom, versions, policy, upgrade));
          operands.add(new Both(of));
        } else operands.add(atom(entry, versions, policy, upgrade));
      }
      return operands;
    }

    private Operand atom(JsonNode entry, Map<String,String> versions, RootPolicy policy, @Nullable PinUpgrade upgrade) {
      if (!(entry instanceof ObjectNode object)) throw new IllegalArgumentException();
      String type = Objects.requireNonNull(object.path("type").textValue());
      if (type.equals(CodedOperand.REFERENCE)) {
        String label = object.path("id").asText() + "@" + object.path("version").asText();
        JsonNode resolved = object.path("resolved");
        if (!resolved.isObject()) {
          problems.add("Unresolved reference: " + label);
          return new Referenced(label, null);
        }
        return new Referenced(label, bind(resolved, versions, policy, upgrade));
      }
      String kind = switch (type) {
        case CodedOperand.CLASS -> "classes";
        case CodedOperand.BRANCH -> "branches";
        default -> "ontologies";
      };
      String name = required(object, "sourceAcronym");
      String target = kind.equals("ontologies") ? "" : required(object, kind.equals("classes") ? "termIri" : "termBaseIri");
      JsonNode pin = object.path("version");
      String declared = pin.isObject() ? required(pin, "id") : null;
      if (kind.equals("classes") && TermMembershipVerifier.definedByTheList(object.path("sourceSystem").textValue(), name,
          ReleaseSelector.parse(declared), object.path("sourceIri").textValue())) {
        Source own = new Source(kind, sources.size(), name, null, null, target, 0, null,
            object.path("sourceSystem").textValue());
        sources.add(own);
        listed.put(own, stated(object, "termLabel", "termDisplayLabel"));
        return new Atom(own, object);
      }
      String resolved = declared;
      boolean upgradePin = upgrade != null && name.equals(upgrade.acronym) && upgrade.baseline.equals(declared);
      if (upgradePin || declared == null) {
        resolved = versions.get(name);
        if (resolved == null || resolved.isBlank() || resolved.equalsIgnoreCase("latest")) {
          problems.add("No explicit simulation release for " + name);
          resolved = null;
        } else object.set("version", JSON.createObjectNode().put("id", resolved));
      }
      BranchOperator operator = kind.equals("branches") ? object.has("operator")
          ? BranchOperator.fromText(object.path("operator").textValue()).orElseThrow(IllegalArgumentException::new)
          : policy.unstated() : null;
      Source source = new Source(kind, sources.size(), name, declared, resolved, target,
          object.path("termMaxDepth").asInt(0), operator, object.path("sourceSystem").textValue());
      sources.add(source);
      return new Atom(source, object);
    }

    /**
     * Expands a composed rule, or, for a projection, asks the exact check about each requested identifier. Every
     * operand's release is read and its base term found first. Any problem leaves no member reported, since without
     * one operand neither a union, an intersection nor an exclusion bounds what the rule holds.
     */
    void evaluate(CompositeRule rule, ValueConstraints constraints, @Nullable Set<String> projection)
        throws SQLException {
      Map<Source,SnapshotStore> selected = new HashMap<>();
      Map<Source,Atom> atoms = atoms(rule);
      for (Source source : sources) {
        Atom atom = atoms.get(source);
        if (source.resolved == null || atom == null) continue;
        SnapshotStore store = resolve(source, atom.entry, this);
        if (store == null) continue;
        stores.add(store);
        selected.put(source, store);
        if (!source.kind.equals("ontologies") && !store.contains(source.target))
          problems.add("Missing target: " + source.target);
      }
      if (!problems.isEmpty()) return;
      if (projection != null) {
        for (String iri : projection) {
          TermVerification verdict = verifier.verify(iri, constraints, "");
          if (verdict.status().equals("passed")) members.put(iri, new ArrayList<>());
          else if (!verdict.status().equals("failed")) unavailable(verdict.message());
        }
      } else {
        expand(rule, selected, true).forEach((iri, hit) -> members.put(iri, hit.evidence()));
      }
      if (!problems.isEmpty()) members.clear();
    }

    private Map<Source,Atom> atoms(CompositeRule rule) {
      Map<Source,Atom> found = new HashMap<>();
      collect(rule, found);
      return found;
    }

    private void collect(CompositeRule rule, Map<Source,Atom> found) {
      for (List<Operand> operands : List.of(rule.values(), rule.exclude())) {
        for (Operand operand : operands) {
          for (Operand part : operand instanceof Both both ? both.of() : List.of(operand)) {
            switch (part) {
              case Atom atom -> found.put(atom.source(), atom);
              case Referenced referenced when referenced.rule() != null ->
                  collect(Objects.requireNonNull(referenced.rule()), found);
              default -> { }
            }
          }
        }
      }
    }

    /**
     * {@code (⋃ values) \ (⋃ exclude)}. {@code own} says the rule is the field's own, whose union the lens narrows. A
     * referenced rule's union is narrowed where the field's rule takes it in, and every exclusion is read whole.
     */
    private Map<String,Hit> expand(CompositeRule rule, Map<Source,SnapshotStore> selected, boolean own)
        throws SQLException {
      Map<String,Hit> admitted = new TreeMap<>();
      for (Operand operand : rule.values()) union(admitted, operand(operand, rule.includeInactive(), selected, own));
      Set<String> removed = new HashSet<>();
      removing++;
      try {
        for (Operand operand : rule.exclude()) {
          removed.addAll(operand(operand, rule.includeInactive(), selected, false).keySet());
        }
      } finally {
        removing--;
      }
      admitted.keySet().removeAll(removed);
      return admitted;
    }

    /**
     * The terms one operand admits. {@code own} says the operand belongs to the field's own union: an atom is then
     * narrowed by the lens as it is read, and an intersection or a reference once it is complete, since the lens
     * judges a term by all the evidence for it.
     */
    private Map<String,Hit> operand(Operand operand, boolean inactive, Map<Source,SnapshotStore> selected, boolean own)
        throws SQLException {
      if (operand instanceof Both both) {
        Map<String,Hit> common = null;
        for (Operand part : both.of()) {
          Map<String,Hit> next = operand(part, inactive, selected, false);
          if (common == null) common = new TreeMap<>(next);
          else {
            common.keySet().retainAll(next.keySet());
            for (var entry : common.entrySet()) entry.setValue(entry.getValue().and(Objects.requireNonNull(next.get(entry.getKey()))));
          }
        }
        return common == null ? Map.of() : own ? kept(common, selected) : common;
      }
      if (operand instanceof Referenced referenced) {
        CompositeRule nested = referenced.rule();
        if (nested == null) return Map.of();
        Map<String,Hit> held = expand(nested, selected, false);
        // The referenced rule kept its own flag; this rule now applies its own.
        if (!inactive) held.values().removeIf(hit -> !hit.active());
        return own ? kept(held, selected) : held;
      }
      Atom atom = (Atom) operand;
      Source source = atom.source();
      Map<String,List<Evidence>> found = new TreeMap<>();
      if (listed.containsKey(source)) {
        readOperand(own, () -> addListed(source, found));
        Map<String,Hit> stated = new TreeMap<>();
        found.forEach((iri, evidence) -> stated.put(iri, new Hit(true, evidence)));
        return stated;
      }
      SnapshotStore store = Objects.requireNonNull(selected.get(source));
      readOperand(own, () -> {
        switch (source.kind) {
          case "ontologies" -> ontology(store, source, found, true);
          case "classes" -> { if (admitted(store, source.target, true)) add(store, source, List.of(source.target), found); }
          default -> walk(store, source, found, true);
        }
      });
      Map<String,Hit> held = new TreeMap<>();
      found.forEach((iri, evidence) -> {
        boolean active = evidence.stream().anyMatch(e -> !e.obsolete());
        if (inactive || active) held.put(iri, new Hit(active, evidence));
      });
      return held;
    }

    /** The terms the lens keeps, each with the evidence it keeps them by. */
    private Map<String,Hit> kept(Map<String,Hit> held, Map<Source,SnapshotStore> selected) throws SQLException {
      if (lens == Lens.PLAIN) return held;
      Map<String,Hit> out = new TreeMap<>();
      for (var entry : held.entrySet()) {
        List<Evidence> evidence = new ArrayList<>();
        for (Evidence e : entry.getValue().evidence()) {
          SnapshotStore store = selected.get(e.source());
          if (listed.containsKey(e.source()) && lens.keepsListed(entry.getKey(), e.label())) evidence.add(e);
          if (store != null && lens.keeps(store, e.source(), entry.getKey(), e.label(), e.obsolete())) evidence.add(e);
        }
        if (!evidence.isEmpty()) out.put(entry.getKey(), new Hit(entry.getValue().active(), evidence));
      }
      return out;
    }

    private void union(Map<String,Hit> into, Map<String,Hit> more) {
      more.forEach((iri, hit) -> into.merge(iri, hit, Hit::or));
    }

    /**
     * Removes every term a 'delete' action names. A stored 'move' is ignored, as integrated search,
     * retrieval and the membership check ignore it: it neither adds a term nor overrides a 'delete'.
     */
    void actions(ValueConstraints constraints) {
      if (constraints.getActions() == null) return;
      for (var action : constraints.getActions()) {
        if (action.getAction().equals("delete")) actions.put(action.getTermUri(), "delete");
      }
      actions.keySet().forEach(members::remove);
    }
  }
}
