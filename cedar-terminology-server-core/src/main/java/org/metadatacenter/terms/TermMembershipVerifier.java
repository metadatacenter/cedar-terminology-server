package org.metadatacenter.terms;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.*;
import org.metadatacenter.terms.domainObjects.OntologyClass;
import org.metadatacenter.terms.store.BranchOperator;
import org.metadatacenter.terms.store.SnapshotStore;
import org.metadatacenter.terms.util.HTTPException;

import java.io.IOException;
import java.sql.SQLException;
import java.util.*;
import org.jspecify.annotations.Nullable;

/** Exact-identifier membership, independent of label search, paging, and UI save policy.
 * Every constraint is checked: a partially available union is never reported as verified.
 * An explicit pin never falls back to a current remote release.
 * A term its source marks obsolete is admitted by no operand unless the field sets includeInactive,
 * and a branch admits what its operator states, as integrated search and retrieval read them. */
public final class TermMembershipVerifier {
  private final SqliteTerminologyService.@Nullable SnapshotProvider provider;
  private final @Nullable ITerminologyService remote;
  private final java.util.function.BiPredicate<@Nullable String, String> localAvailability;
  private static final int MAX_REMOTE_PARENT_LOOKUPS = 256;
  private static final class LookupBudget {
    private int remaining = 256;
    private final long deadline = System.nanoTime() + java.time.Duration.ofSeconds(20).toNanos();
    void use() {
      if (remaining-- <= 0 || System.nanoTime() > deadline)
        throw new UnsupportedOperationException("The exact verification lookup budget was exhausted; membership is unverified.");
    }
  }

  public TermMembershipVerifier(SqliteTerminologyService.@Nullable SnapshotProvider provider, @Nullable ITerminologyService remote) {
    this(provider, remote, (system, ontology) -> true);
  }

  public TermMembershipVerifier(SqliteTerminologyService.@Nullable SnapshotProvider provider, @Nullable ITerminologyService remote,
                                java.util.function.Predicate<String> localAvailability) {
    this(provider, remote, (system, ontology) -> localAvailability.test(ontology));
  }

  public TermMembershipVerifier(SqliteTerminologyService.@Nullable SnapshotProvider provider, @Nullable ITerminologyService remote,
                                java.util.function.BiPredicate<@Nullable String, String> localAvailability) {
    this.provider = provider;
    this.remote = remote;
    this.localAvailability = localAvailability;
  }

  private record Scope(String acronym, @Nullable String version, @Nullable String iri, @Nullable String sourceSystem) {}
  @FunctionalInterface private interface Check { boolean check() throws IOException, SQLException; }

  public TermVerification verify(String iri, ValueConstraints constraints, String apiKey) {
    if (constraints == null) return TermVerification.unavailable(iri, "No value constraints were supplied.");
    LookupBudget budget = new LookupBudget();
    boolean inactive = constraints.isIncludeInactive();
    List<Check> checks = new ArrayList<>();
    List<Scope> scopes = new ArrayList<>();
    for (OntologyValueConstraint c : list(constraints.getOntologies())) {
      Scope scope = new Scope(c.getAcronym(), c.getVersion(), c.getIri(), c.getSourceSystem());
      scopes.add(scope);
      checks.add(() -> !c.getExclusions().contains(iri) && contains(scope, iri, inactive, apiKey, budget));
    }
    for (BranchValueConstraint c : list(constraints.getBranches())) {
      Scope scope = new Scope(c.getAcronym(), c.getVersion(), c.getIri(), c.getSourceSystem());
      scopes.add(scope);
      BranchOperator operator = ConstraintSemantics.operator(c);
      checks.add(() -> inBranch(scope, c.getUri(), iri, ConstraintSemantics.maxDepth(c), operator, inactive,
          apiKey, budget));
    }
    for (ValueSetValueConstraint c : list(constraints.getValueSets())) {
      Scope scope = new Scope(acronym(c.getVsCollection()), c.getVersion(), c.getIri(), c.getSourceSystem());
      scopes.add(scope);
      // Value-set values are the direct children, not every descendant of the value-set node.
      checks.add(() -> !c.getExclusions().contains(iri) && !c.getUri().equals(iri)
          && inBranch(scope, c.getUri(), iri, 1, BranchOperator.DESCENDANT_OF, inactive, apiKey, budget));
    }
    for (ClassValueConstraint c : list(constraints.getClasses())) {
      Scope scope = new Scope(acronym(c.getSource()), c.getVersion(), c.getIri(), c.getSourceSystem());
      scopes.add(scope);
      checks.add(() -> {
        // An explicit class list proves admission by equality, but the admitted term must resolve
        // in its declared source/release, and be active there unless the field admits inactive
        // terms. A stored label is not evidence of existence.
        return c.getUri().equals(iri) && contains(scope, iri, inactive, apiKey, budget);
      });
    }

    List<Action> matchingActions = list(constraints.getActions()).stream()
        .filter(a -> iri.equals(a.getTermUri())).toList();
    boolean moved = matchingActions.stream().anyMatch(a -> "move".equals(a.getAction()));
    boolean deleted = matchingActions.stream().anyMatch(a -> "delete".equals(a.getAction()));
    if (deleted && !moved) return answer(iri, false, "The identifier is excluded by the field's actions.");
    if (checks.isEmpty() && !moved) {
      return new TermVerification("notChecked", "semanticNotChecked",
          "The field declares no terminology membership constraint; term existence was not checked.", iri);
    }
    boolean admitted = false;
    List<String> unavailable = new ArrayList<>();
    for (Check check : checks) {
      try { admitted |= check.check(); }
      catch (UnsupportedOperationException e) {
        unavailable.add(e.getMessage() == null ? "A terminology source could not be checked." : e.getMessage());
      } catch (IOException | SQLException e) {
        unavailable.add("A terminology source could not be read for verification.");
      } catch (HTTPException e) {
        // A source refusing a relationship query is not proof of non-membership.
        unavailable.add("The terminology service could not verify membership (HTTP " + e.getStatusCode() + ").");
      }
    }
    if (moved && !admitted && !ResultActions.excludedFromLookup(constraints, iri)) {
      // Existing result actions can insert a named term. Inherit the field's version for that
      // source; do not silently resolve an action against latest when the field is pinned.
      Action action = matchingActions.stream().filter(a -> "move".equals(a.getAction())).findFirst().orElseThrow();
      String source = acronym(action.getSource());
      List<Scope> matching = scopes.stream().filter(s -> s.acronym().equals(source)).distinct().toList();
      try {
        if (matching.size() > 1) throw new UnsupportedOperationException("The moved term's source names multiple releases or identities.");
        Scope scope = matching.isEmpty() ? new Scope(source, null, null, null) : matching.get(0);
        admitted = contains(scope, iri, inactive, apiKey, budget);
      } catch (IOException | SQLException | UnsupportedOperationException | HTTPException e) {
        unavailable.add("The moved term could not be verified against its source.");
      }
    }
    if (!unavailable.isEmpty()) return TermVerification.unavailable(iri, String.join(" ", new LinkedHashSet<>(unavailable)));
    return answer(iri, admitted, admitted ? "The exact identifier is permitted by the field's constraints."
        : "The exact identifier is not permitted by the field's constraints.");
  }

  private static TermVerification answer(String iri, boolean admitted, String message) {
    return new TermVerification(admitted ? "passed" : "failed",
        admitted ? "controlledTermVerified" : "controlledTermMembership", message, iri);
  }

  private Optional<SnapshotStore> snapshot(Scope scope) throws SQLException {
    if (provider == null || !localAvailability.test(scope.sourceSystem(), scope.acronym())) return Optional.empty();
    if (pinned(scope.version()) && !provider.supportsVersionPins()) {
      throw new UnsupportedOperationException("The configured terminology store cannot verify a pinned release.");
    }
    if (scope.iri() != null) {
      // Canonical identity is additive, but when present it must match; acronym coincidence is
      // insufficient. A provider that cannot establish that identity must say so.
      if (!(provider instanceof CatalogSnapshotProvider catalog)
          || !catalog.sourceIdentity(scope.sourceSystem(), scope.acronym(), scope.version())
              .map(org.metadatacenter.terms.store.CatalogStore.SnapshotIdentity::iri).filter(scope.iri()::equals).isPresent()) {
        throw new UnsupportedOperationException("The requested vocabulary identity is not available: " + scope.acronym());
      }
    } else if (nonBioPortal(scope.sourceSystem())) {
      throw new UnsupportedOperationException("The requested source cannot be identified without its canonical vocabulary IRI.");
    }
    return provider.forOntology(scope.sourceSystem(), scope.acronym(), scope.version());
  }

  /** The remote service, when it may verify this scope; otherwise the reason it may not. */
  private ITerminologyService requireRemote(Scope scope) {
    if (pinned(scope.version())) throw new UnsupportedOperationException("The pinned vocabulary release is unavailable: " + scope.acronym() + "@" + scope.version());
    if (scope.iri() != null || nonBioPortal(scope.sourceSystem())) {
      throw new UnsupportedOperationException("The requested vocabulary identity cannot be verified by the remote service.");
    }
    ITerminologyService remote = this.remote;
    if (remote == null) throw new UnsupportedOperationException("The vocabulary is not available for verification: " + scope.acronym());
    return remote;
  }

  /** Whether the scope holds the term, and holds it active unless {@code inactive} admits it either way. */
  private boolean contains(Scope scope, String iri, boolean inactive, String apiKey, LookupBudget budget)
      throws SQLException, IOException {
    Optional<SnapshotStore> local = snapshot(scope);
    if (local.isPresent()) return active(local.get(), iri, inactive);
    ITerminologyService remote = requireRemote(scope);
    OntologyClass found = remoteClass(remote, scope, iri, apiKey, budget);
    return found != null && (inactive || !found.isObsolete());
  }

  /** Whether the snapshot holds the term, and holds it active unless {@code inactive}. */
  private static boolean active(SnapshotStore store, String iri, boolean inactive) throws SQLException {
    Optional<SnapshotStore.ConceptMeta> meta = store.conceptMeta(iri);
    return meta.isPresent() && (inactive || !meta.get().obsolete());
  }

  private @Nullable OntologyClass remoteClass(ITerminologyService remote, Scope scope, String iri, String apiKey, LookupBudget budget) throws IOException {
    try {
      budget.use();
      OntologyClass found = remote.findClass(iri, scope.acronym(), apiKey);
      if (found != null) {
        if (!iri.equals(found.getLdId())) throw new IOException("The terminology service returned a different identifier.");
        requireSource(remote, scope, found);
      }
      return found;
    } catch (HTTPException e) {
      // The legacy lookup tries the global provisional endpoint after any regular-class HTTP
      // failure. A terminal 404 can therefore carry a suppressed outage, not proof of absence.
      if (definitiveNotFound(e)) return null;
      throw e;
    } catch (RuntimeException e) {
      throw new IOException("The terminology service returned an unreadable class answer.", e);
    }
  }

  private static boolean definitiveNotFound(HTTPException failure) {
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    Deque<Throwable> remaining = new ArrayDeque<>();
    remaining.add(failure);
    while (!remaining.isEmpty()) {
      Throwable next = remaining.removeFirst();
      if (!seen.add(next)) continue;
      if (!(next instanceof HTTPException http) || http.getStatusCode() != 404) return false;
      if (next.getCause() != null) remaining.add(next.getCause());
      remaining.addAll(Arrays.asList(next.getSuppressed()));
    }
    return true;
  }

  private static void requireSource(ITerminologyService remote, Scope scope, OntologyClass found) throws IOException {
    String source = found.getOntology();
    // In particular, the global provisional fallback must not prove membership in an unrelated
    // ontology. Only BioPortal's source identity, at data.bioontology.org or at the BioPortal this
    // server is configured to read, or its exact acronym establishes that scope.
    if (!scope.acronym().equals(source)
        && !("http://data.bioontology.org/ontologies/" + scope.acronym()).equals(source)
        && !("https://data.bioontology.org/ontologies/" + scope.acronym()).equals(source)
        && !(remote.bioPortalBase() + "ontologies/" + scope.acronym()).equals(source)) {
      throw new IOException("The terminology service did not establish the requested vocabulary identity.");
    }
  }

  /**
   * Whether a branch admits the term: the root itself under {@code is-a} only, a term below the root
   * within {@code depth} levels (every level when it is 0), and under {@code descendant-leaf} only a
   * term with no child. An obsolete term is admitted only when {@code inactive}.
   */
  private boolean inBranch(Scope scope, String root, String iri, int depth, BranchOperator operator, boolean inactive,
                           String apiKey, LookupBudget budget)
      throws SQLException, IOException {
    Optional<SnapshotStore> local = snapshot(scope);
    if (local.isPresent()) {
      SnapshotStore store = local.get();
      if (!store.contains(root)) throw new UnsupportedOperationException("The constrained branch or value set is absent from its vocabulary release.");
      if (!active(store, iri, inactive)) return false;
      if (root.equals(iri)) return operator.admitsBase();
      boolean below = depth == 0 ? store.subsumes(root, iri)
          : reachesRoot(root, iri, depth, store::parents, Integer.MAX_VALUE);
      return below && (operator != BranchOperator.DESCENDANT_LEAF || store.isLeaf(iri));
    }
    if (operator == BranchOperator.DESCENDANT_LEAF) {
      // BioPortal has no query for a branch's leaves; an answer from it would not be exact.
      throw new UnsupportedConstraintException("The leaves of the branch " + root + " cannot be verified without a "
          + "locally served release of " + scope.acronym() + ".");
    }
    ITerminologyService remote = requireRemote(scope);
    if (remoteClass(remote, scope, root, apiKey, budget) == null) throw new UnsupportedOperationException("The constrained branch or value set cannot be resolved.");
    OntologyClass found = remoteClass(remote, scope, iri, apiKey, budget);
    if (found == null || (!inactive && found.isObsolete())) return false;
    if (root.equals(iri)) return operator.admitsBase();
    return reachesRoot(root, iri, depth, term -> {
      budget.use();
      try {
        List<OntologyClass> parents = remote.getClassParents(term, scope.acronym(), apiKey);
        if (parents == null) throw new IOException("The terminology service returned no hierarchy answer.");
        List<String> identifiers = new ArrayList<>();
        for (OntologyClass parent : parents) {
          if (parent == null || parent.getLdId() == null || parent.getLdId().isBlank())
            throw new IOException("The terminology service returned an incomplete hierarchy answer.");
          requireSource(remote, scope, parent);
          identifiers.add(parent.getLdId());
        }
        return identifiers;
      } catch (RuntimeException e) {
        throw new IOException("The terminology service returned an unreadable hierarchy answer.", e);
      }
    }, MAX_REMOTE_PARENT_LOOKUPS);
  }

  @FunctionalInterface private interface Parents { List<String> of(String iri) throws SQLException, IOException; }
  private static boolean reachesRoot(String root, String iri, int maxDepth, Parents parents, int budget)
      throws SQLException, IOException {
    Set<String> seen = new HashSet<>();
    List<String> level = List.of(iri);
    for (int distance = 1; !level.isEmpty() && (maxDepth == 0 || distance <= maxDepth); distance++) {
      List<String> next = new ArrayList<>();
      for (String node : level) {
        if (!seen.add(node)) continue;
        if (seen.size() > budget) throw new UnsupportedOperationException("The exact hierarchy verification exceeded its lookup limit.");
        for (String parent : parents.of(node)) {
          if (root.equals(parent)) return true;
          if (!seen.contains(parent)) next.add(parent);
        }
      }
      level = next;
    }
    return false;
  }

  private static String acronym(String source) {
    int slash = source.lastIndexOf('/');
    return slash < 0 ? source : source.substring(slash + 1);
  }
  private static boolean pinned(@Nullable String version) { return version != null && !version.isBlank() && !"latest".equalsIgnoreCase(version); }
  private static boolean nonBioPortal(@Nullable String system) { return system != null && !system.isBlank() && !"bioportal".equalsIgnoreCase(system); }
  private static <T> List<T> list(@Nullable List<T> value) { return value == null ? List.of() : value; }
}
