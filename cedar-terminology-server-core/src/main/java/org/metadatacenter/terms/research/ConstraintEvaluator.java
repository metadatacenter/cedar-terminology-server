package org.metadatacenter.terms.research;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.CatalogSnapshotProvider;
import org.metadatacenter.terms.SqliteTerminologyService.SnapshotProvider;
import org.metadatacenter.terms.TermMembershipVerifier;
import org.metadatacenter.terms.TermVerification;
import org.metadatacenter.terms.store.BranchOperator;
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
 * hold under either reading; a branch that states its operator is read as stated. */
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
   * children, and every other kind has none. */
  public record Source(String kind, int ordinal, String acronym, @Nullable String declared, @Nullable String resolved,
                       String target, int maxDepth, @Nullable BranchOperator operator) {
    public Source(String kind, int ordinal, String acronym, @Nullable String declared, @Nullable String resolved,
                  String target, int maxDepth) {
      this(kind, ordinal, acronym, declared, resolved, target, maxDepth, null);
    }
  }
  public record Evidence(Source source, List<String> path, @Nullable String label, boolean obsolete, @Nullable String replacedBy) {}
  public record Check(String decision, String reason, TermVerification verification) {}
  public record Coverage(Map<String,Integer> records, Map<String,Integer> occurrences) {}
  public record Expansion(String status, List<Source> sources, Map<String,List<Evidence>> members,
                          List<String> diagnostics, Map<String,Check> checks, @Nullable Coverage coverage) {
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

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<String> KINDS = List.of("branches", "classes", "valueSets", "ontologies");
  private final SnapshotProvider provider;
  private final TermMembershipVerifier verifier;
  private final int limit;

  public ConstraintEvaluator(SnapshotProvider provider, int limit) {
    if (!provider.supportsVersionPins() || limit < 1) throw new IllegalArgumentException("Require pins and a positive limit");
    this.provider = provider;
    this.verifier = new TermMembershipVerifier(provider, null);
    this.limit = limit;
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
    var result = evaluateInternal(definition, versions, policy, List.of(), null, null, new HashSet<>(requested));
    if (!result.status.equals("complete")) return new Projection("unresolved", result.diagnostics, null);
    requested.retainAll(result.members.keySet());
    return new Projection("complete", result.diagnostics, requested);
  }

  Expansion evaluate(JsonNode definition, Map<String,String> versions, RootPolicy policy,
                     Collection<String> probes, @Nullable List<List<String>> observations,
                     @Nullable PinUpgrade upgrade) throws SQLException {
    return evaluateInternal(definition, versions, policy, probes, observations, upgrade, null);
  }

  private Expansion evaluateInternal(JsonNode definition, Map<String,String> versions, RootPolicy policy,
                                    Collection<String> probes, @Nullable List<List<String>> observations,
                                    @Nullable PinUpgrade upgrade, @Nullable Set<String> projection) throws SQLException {
    Objects.requireNonNull(policy);
    if (upgrade != null) {
      String candidate = versions.get(upgrade.acronym);
      if (candidate == null || candidate.isBlank() || candidate.equalsIgnoreCase("latest")
          || upgrade.baseline.isBlank() || upgrade.baseline.equalsIgnoreCase("latest")
          || candidate.equals(upgrade.baseline))
        throw new IllegalArgumentException("Specify distinct, fixed baseline and candidate IDs");
    }
    State state = new State();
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
              kind.equals("valueSets") ? 1 : depth.asInt(0), operator);
          state.sources.add(source);
        }
      }
      constraints = JSON.treeToValue(copy, ValueConstraints.class);
      state.includeInactive = constraints.isIncludeInactive();
      if (constraints.getActions() != null) for (var action : constraints.getActions()) {
        if (action == null || !Set.of("move", "delete").contains(Objects.toString(action.getAction(), ""))
            || action.getTermUri() == null || action.getSource() == null || action.getSource().isBlank()
            || action.getTermUri().isBlank()) throw new IllegalArgumentException();
        // A move can depend on membership even when its target is outside the requested batch.
        if (projection != null) projection.add(action.getTermUri());
      }
      if (state.sources.isEmpty()) state.problems.add("No supported terminology constraint");
      for (Source source : state.sources) {
        if (source.resolved == null) continue;
        JsonNode entry = copy.path(source.kind).path(source.ordinal);
        SnapshotStore store = resolve(source, entry, state);
        if (store == null) continue;
        state.stores.add(store);
        if (source.kind.equals("ontologies")) {
          if (projection == null) state.ontology(store, source);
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
          if (state.admitted(store, source.target)) state.add(store, source, List.of(source.target));
        } else {
          state.walk(store, source);
        }
      }
      state.actions(constraints);
    } catch (IllegalArgumentException | JsonProcessingException e) {
      state.problems.add("Malformed or unsupported constraint");
      constraints = null;
    } catch (LimitReached e) {
      state.problems.add("Expansion limit reached");
      constraints = null;
    }

    String status = state.problems.isEmpty() ? "complete" : state.members.isEmpty() ? "unavailable" : "partial";
    state.warnings.addAll(state.problems);
    Map<String,Check> checks = new TreeMap<>();
    Expansion result = new Expansion(status, state.sources, state.members, state.warnings, checks, null);
    for (String iri : probes) {
      String decision = result.decision(iri);
      // An unassigned scenario must never reach the provider's implicit latest lookup.
      TermVerification original = constraints == null || state.unresolved || state.sources.stream().anyMatch(s -> s.resolved == null)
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
        for (var store : state.stores) if (store.contains(iri)) { found = true; break; }
        if (!found) unknown.add(iri);
      }
    }
    return new Expansion(status, state.sources, state.members, state.warnings, checks, result.measure(observations, unknown));
  }

  private static String required(JsonNode entry, String key) {
    String value = entry.path(key).textValue();
    if (value == null || value.isBlank()) throw new IllegalArgumentException();
    return value;
  }

  private @Nullable SnapshotStore resolve(Source source, JsonNode entry, State state) throws SQLException {
    String version = Objects.requireNonNull(source.resolved);
    String iri = entry.path("iri").textValue();
    String system = entry.path("sourceSystem").asText("");
    if (provider instanceof CatalogSnapshotProvider catalog) {
      var info = catalog.snapshotInfo(source.acronym, version);
      if (info.isEmpty() || !info.get().versionId().equals(source.resolved)) {
        state.unavailable("Unknown or non-exact release: " + source.acronym + "@" + source.resolved);
        return null;
      }
    }
    if (iri != null ? !(provider instanceof CatalogSnapshotProvider catalog)
        || catalog.sourceIdentity(source.acronym, version).filter(id -> iri.equals(id.iri())).isEmpty()
        : !system.isBlank() && !system.equalsIgnoreCase("bioportal")) {
      state.unavailable("Unverified source identity: " + source.acronym);
      return null;
    }
    var selected = provider.forOntology(source.acronym, source.resolved);
    if (selected.isEmpty()) state.unavailable("Unavailable snapshot: " + source.acronym + "@" + source.resolved);
    return selected.orElse(null);
  }

  private static final class LimitReached extends RuntimeException {}

  private final class State {
    final Map<String,List<Evidence>> members = new TreeMap<>();
    final List<String> warnings = new ArrayList<>(), problems = new ArrayList<>();
    final List<Source> sources = new ArrayList<>();
    final Map<String,String> actions = new HashMap<>();
    final Set<SnapshotStore> stores = new LinkedHashSet<>();
    final Set<String> roots = new HashSet<>();
    boolean unresolved;
    // Whether an obsolete term can be a member, as the field states; absent is false.
    boolean includeInactive;
    int count;
    long pathEntries;

    void unavailable(String message) {
      unresolved = true;
      problems.add(message);
    }

    /** Whether the snapshot holds the term, and holds it active unless obsolete terms are admitted. */
    boolean admitted(SnapshotStore store, String iri) throws SQLException {
      var meta = store.conceptMeta(iri);
      return meta.isPresent() && (includeInactive || !meta.get().obsolete());
    }

    void ontology(SnapshotStore store, Source source) throws SQLException {
      if (store.conceptCount() > limit - count) throw new LimitReached();
      String cursor = null;
      while (true) {
        var page = store.conceptStatesAfter(cursor, 512);
        for (var term : page) {
          cursor = term.iri();
          if (!includeInactive && term.obsolete()) continue;
          count++;
          pathEntries++;
          members.computeIfAbsent(cursor, ignored -> new ArrayList<>()).add(
              new Evidence(source, List.of(cursor), term.prefLabel(), term.obsolete(), term.replacedBy()));
        }
        if (page.size() < 512) break;
      }
    }

    void add(SnapshotStore store, Source source, List<String> path) throws SQLException {
      pathEntries += path.size();
      if (++count > limit || pathEntries > 64L * limit) throw new LimitReached();
      String iri = path.get(path.size() - 1);
      var meta = store.conceptMeta(iri).orElseThrow();
      members.computeIfAbsent(iri, ignored -> new ArrayList<>()).add(
          new Evidence(source, path, store.prefLabel(iri).orElse(null), meta.obsolete(), meta.replacedBy()));
    }

    // Breadth first, preserving one deterministic shortest explanation per source and member. An
    // inactive or, under descendant-leaf, inner term is walked through but is not a member.
    void walk(SnapshotStore store, Source source) throws SQLException {
      roots.add(source.target);
      BranchOperator operator = Objects.requireNonNull(source.operator);
      if (operator.admitsBase() && admitted(store, source.target))
        add(store, source, List.of(source.target));
      Set<String> seen = new HashSet<>();
      seen.add(source.target);
      Deque<List<String>> pending = new ArrayDeque<>();
      pending.add(List.of(source.target));
      while (!pending.isEmpty()) {
        var path = pending.removeFirst();
        if (source.maxDepth > 0 && path.size() > source.maxDepth) continue;
        String parent = path.get(path.size() - 1);
        for (String child : store.children(parent)) {
          if (!seen.add(child)) {
            if (warnings.size() < 100 && (path.contains(child) || store.subsumes(child, parent)))
              warnings.add("Cycle: " + parent + " -> " + child);
            continue;
          }
          var next = new ArrayList<>(path);
          next.add(child);
          var frozen = List.copyOf(next);
          if (admitted(store, child) && (operator != BranchOperator.DESCENDANT_LEAF || store.isLeaf(child)))
            add(store, source, frozen);
          pending.addLast(frozen);
        }
      }
    }

    void actions(ValueConstraints constraints) throws SQLException {
      if (constraints.getActions() == null) return;
      for (var action : constraints.getActions()) {
        String iri = action.getTermUri();
        if (action.getAction().equals("delete")) {
          actions.putIfAbsent(iri, "delete");
          continue;
        }
        if ("move".equals(actions.put(iri, "move")) || members.containsKey(iri)) continue;
        String name = action.getSource().substring(action.getSource().lastIndexOf('/') + 1);
        var releases = sources.stream().filter(s -> s.acronym.equals(name)).map(Source::resolved).distinct().toList();
        if (releases.size() != 1 || releases.get(0) == null || unresolved) {
          unavailable("Ambiguous or missing move source: " + name);
          continue;
        }
        Source moved = new Source("move", constraints.getActions().indexOf(action), name, null, releases.get(0), iri, 0);
        var store = provider.forOntology(name, moved.resolved);
        if (store.isPresent() && admitted(store.get(), iri)) add(store.get(), moved, List.of(iri));
        else warnings.add("Moved identifier absent: " + iri);
      }
      actions.forEach((iri, action) -> { if (action.equals("delete")) members.remove(iri); });
    }
  }
}
