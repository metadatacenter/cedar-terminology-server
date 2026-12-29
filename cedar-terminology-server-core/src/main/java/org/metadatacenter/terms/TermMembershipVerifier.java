package org.metadatacenter.terms;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.*;
import org.metadatacenter.terms.domainObjects.OntologyClass;
import org.metadatacenter.terms.store.BranchOperator;
import org.metadatacenter.terms.store.ReleaseSelector;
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
 * and a branch admits what its operator states, as integrated search and retrieval read them.
 * A composed rule is decided for the one identifier, operand by operand, so an ontology or a branch
 * is never enumerated to answer whether one term is in it, out of it, or in an intersection with it.
 * Of a field's actions only a 'delete' counts, and it excludes the term it names. A stored 'move' is
 * ignored: it neither admits a term outside the constraints nor overrides a 'delete'. */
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

  /** One source a constraint names: its acronym, release, canonical IRI and source system. */
  /** The source of an answer that a list defines itself; the artifact library's version freezer reads the same one. */
  private static final String LIST_SOURCE = "LOCAL";

  private record Scope(String acronym, ReleaseSelector release, @Nullable String iri, @Nullable String sourceSystem) {
    /** The release as request text, for messages and the remote service; null for latest. */
    @Nullable String version() {
      return release.requestText();
    }
  }
  @FunctionalInterface private interface Check { boolean check() throws IOException, SQLException; }

  public TermVerification verify(String iri, ValueConstraints constraints, String apiKey) {
    if (constraints == null) return TermVerification.unavailable(iri, "No value constraints were supplied.");
    if (constraints.isComposed()) return verifyComposed(iri, ComposedRule.of(constraints), apiKey);
    LookupBudget budget = new LookupBudget();
    boolean inactive = constraints.isIncludeInactive();
    List<Check> checks = new ArrayList<>();
    for (OntologyValueConstraint c : list(constraints.getOntologies())) {
      checks.add(check(c, iri, inactive, apiKey, budget));
    }
    for (BranchValueConstraint c : list(constraints.getBranches())) {
      checks.add(check(c, iri, inactive, apiKey, budget));
    }
    for (ValueSetValueConstraint c : list(constraints.getValueSets())) {
      checks.add(check(c, iri, inactive, apiKey, budget));
    }
    for (ClassValueConstraint c : list(constraints.getClasses())) {
      checks.add(check(c, iri, inactive, apiKey, budget));
    }

    boolean deleted = list(constraints.getActions()).stream()
        .anyMatch(a -> iri.equals(a.getTermUri()) && "delete".equals(a.getAction()));
    if (deleted) return answer(iri, false, "The identifier is excluded by the field's actions.");
    if (checks.isEmpty()) {
      return new TermVerification("notChecked", "semanticNotChecked",
          "The field declares no terminology membership constraint; term existence was not checked.", iri);
    }
    boolean admitted = false;
    List<String> unavailable = new ArrayList<>();
    for (Check check : checks) {
      admitted |= run(check, unavailable);
    }
    if (!unavailable.isEmpty()) return TermVerification.unavailable(iri, String.join(" ", new LinkedHashSet<>(unavailable)));
    return answer(iri, admitted, admitted ? "The exact identifier is permitted by the field's constraints."
        : "The exact identifier is not permitted by the field's constraints.");
  }

  /** Runs one check. A check that cannot be answered is recorded as unavailable, never read as non-membership. */
  private static boolean run(Check check, List<String> unavailable) {
    try {
      return check.check();
    } catch (UnsupportedOperationException e) {
      unavailable.add(e.getMessage() == null ? "A terminology source could not be checked." : e.getMessage());
    } catch (IOException | SQLException e) {
      unavailable.add("A terminology source could not be read for verification.");
    } catch (HTTPException e) {
      // A source refusing a relationship query is not proof of non-membership.
      unavailable.add("The terminology service could not verify membership (HTTP " + e.getStatusCode() + ").");
    }
    return false;
  }

  private static Scope scope(OntologyValueConstraint c) {
    return new Scope(c.getAcronym(), ConstraintReleases.of(c), c.getIri(), c.getSourceSystem());
  }

  private static Scope scope(BranchValueConstraint c) {
    return new Scope(c.getAcronym(), ConstraintReleases.of(c), c.getIri(), c.getSourceSystem());
  }

  private static Scope scope(ValueSetValueConstraint c) {
    return new Scope(acronym(c.getVsCollection()), ConstraintReleases.of(c), c.getIri(), c.getSourceSystem());
  }

  private static Scope scope(ClassValueConstraint c) {
    return new Scope(acronym(c.getSource()), ConstraintReleases.of(c), c.getIri(), c.getSourceSystem());
  }

  private Check check(OntologyValueConstraint c, String iri, boolean inactive, String apiKey, LookupBudget budget) {
    Scope scope = scope(c);
    return () -> !c.getExclusions().contains(iri) && contains(scope, iri, inactive, apiKey, budget);
  }

  private Check check(BranchValueConstraint c, String iri, boolean inactive, String apiKey, LookupBudget budget) {
    Scope scope = scope(c);
    BranchOperator operator = ConstraintSemantics.operator(c);
    return () -> inBranch(scope, c.getUri(), iri, ConstraintSemantics.maxDepth(c), operator, inactive, apiKey, budget);
  }

  private Check check(ValueSetValueConstraint c, String iri, boolean inactive, String apiKey, LookupBudget budget) {
    Scope scope = scope(c);
    // Value-set values are the direct children, not every descendant of the value-set node.
    return () -> !c.getExclusions().contains(iri) && !c.getUri().equals(iri) && servedLocally(scope)
        && inBranch(scope, c.getUri(), iri, 1, BranchOperator.DESCENDANT_OF, inactive, apiKey, budget);
  }

  /** Whether a value set's collection is served locally. Only a local release answers for a value set. */
  private boolean servedLocally(Scope scope) throws SQLException {
    if (snapshot(scope).isEmpty()) {
      throw new UnsupportedOperationException("The value-set collection is not served locally: " + scope.acronym());
    }
    return true;
  }

  private Check check(ClassValueConstraint c, String iri, boolean inactive, String apiKey, LookupBudget budget) {
    Scope scope = scope(c);
    // An explicit class list proves admission by equality, but the admitted term must resolve
    // in its declared source/release, and be active there unless the field admits inactive
    // terms. A stored label is not evidence of existence.
    return () -> c.getUri().equals(iri) && (definedByTheList(scope) || contains(scope, iri, inactive, apiKey, budget));
  }

  /**
   * Whether an answer is defined by the list that states it. The caDSR importer writes this source for a permissible
   * value, which belongs to no vocabulary, so there is no release to find it in and the list is the evidence.
   */
  private static boolean definedByTheList(Scope scope) {
    return definedByTheList(scope.sourceSystem(), scope.acronym(), scope.release(), scope.iri());
  }

  /** As {@link #definedByTheList(Scope)}, for the source, release and identity a class entry states. */
  public static boolean definedByTheList(@Nullable String sourceSystem, String acronym, ReleaseSelector release,
                                         @Nullable String sourceIri) {
    return LIST_SOURCE.equals(acronym) && !pinned(release) && sourceIri == null && !nonBioPortal(sourceSystem);
  }

  /** Whether a composed rule's operand is an answer that the rule itself defines. */
  static boolean definedByTheList(AtomicCodedOperand atom) {
    return atom instanceof ClassOperand term && definedByTheList(term.getSourceSystem(), term.getSourceAcronym(),
        ConstraintReleases.of(term), term.getSourceIri());
  }

  /* ------------------------------------------------------------------------------------------------
   * Composed rules.
   * ---------------------------------------------------------------------------------------------- */

  /**
   * Whether a rule admits a term, and whether it admits the term through an active witness.
   *
   * <p>{@code member} is the rule's answer under its own {@code includeInactive}. {@code active} says whether the term
   * is still admitted when every source is read as admitting only active terms. A referring rule that admits no
   * inactive term keeps a referenced member only when it is active in this sense.
   */
  private record Verdict(boolean member, boolean active) {
    static final Verdict NONE = new Verdict(false, false);

    Verdict or(Verdict other) {
      return new Verdict(member || other.member, active || other.active);
    }

    Verdict and(Verdict other) {
      return new Verdict(member && other.member, active && other.active);
    }
  }

  /**
   * Exact membership of one identifier in a composed rule, without enumerating any operand. Every operand is
   * evaluated: one that cannot be, a missing release, an unresolved reference or an outage, makes the answer
   * unavailable, so an exclusion or intersection is never skipped and a union never stands in for either.
   */
  private TermVerification verifyComposed(String iri, ComposedRule rule, String apiKey) {
    List<String> unavailable = new ArrayList<>();
    Verdict verdict = rule(rule, iri, apiKey, new LookupBudget(), unavailable);
    if (!unavailable.isEmpty()) return TermVerification.unavailable(iri, String.join(" ", new LinkedHashSet<>(unavailable)));
    return answer(iri, verdict.member(), verdict.member() ? "The exact identifier is permitted by the field's constraints."
        : "The exact identifier is not permitted by the field's constraints.");
  }

  /** {@code (⋃ values) \ (⋃ exclude)}, each operand read under the rule's own flag. */
  private Verdict rule(ComposedRule rule, String iri, String apiKey, LookupBudget budget, List<String> unavailable) {
    boolean inactive = rule.includeInactive();
    Verdict admitted = Verdict.NONE;
    for (CodedOperand operand : rule.values()) {
      admitted = admitted.or(operand(operand, iri, inactive, apiKey, budget, unavailable));
    }
    boolean removed = false;
    for (CodedOperand operand : rule.exclude()) {
      removed |= operand(operand, iri, inactive, apiKey, budget, unavailable).member();
    }
    return new Verdict(admitted.member() && !removed, admitted.active() && !removed);
  }

  /** An atomic operand, or {@code ⋂ of} for an intersection. */
  private Verdict operand(CodedOperand operand, String iri, boolean inactive, String apiKey, LookupBudget budget,
                          List<String> unavailable) {
    Verdict verdict = new Verdict(true, true);
    for (AtomicCodedOperand atom : operand.atoms()) {
      verdict = verdict.and(atom(atom, iri, inactive, apiKey, budget, unavailable));
    }
    return verdict;
  }

  private Verdict atom(AtomicCodedOperand atom, String iri, boolean inactive, String apiKey, LookupBudget budget,
                       List<String> unavailable) {
    if (atom instanceof ReferenceOperand reference) {
      ComposedRule nested = ComposedRule.resolved(reference);
      if (nested == null) {
        unavailable.add(ComposedRule.unresolvedMessage(reference));
        return Verdict.NONE;
      }
      // The referenced rules keep their own flag; this rule then applies its own.
      Verdict referenced = rule(nested, iri, apiKey, budget, unavailable);
      return new Verdict(referenced.member() && (inactive || referenced.active()), referenced.active());
    }
    if (!inactive) {
      boolean admitted = run(check(atom, iri, false, apiKey, budget), unavailable);
      return new Verdict(admitted, admitted);
    }
    if (!run(check(atom, iri, true, apiKey, budget), unavailable)) return Verdict.NONE;
    return new Verdict(true, run(check(atom, iri, false, apiKey, budget), unavailable));
  }

  private Check check(AtomicCodedOperand atom, String iri, boolean inactive, String apiKey, LookupBudget budget) {
    return switch (atom) {
      case ClassOperand c -> {
        // The named term is read even for another identifier, so a release that cannot be read makes the answer
        // unavailable instead of a silent non-member.
        ClassValueConstraint named = c.asConstraint();
        Scope scope = scope(named);
        yield () -> {
          boolean same = named.getUri().equals(iri);
          boolean held = definedByTheList(scope)
              || contains(scope, named.getUri(), inactive || !same, apiKey, budget);
          return same && held;
        };
      }
      case BranchOperand b -> check(b.asConstraint(), iri, inactive, apiKey, budget);
      default -> check(((OntologyOperand) atom).asConstraint(), iri, inactive, apiKey, budget);
    };
  }

  /**
   * Refuses a composed rule that cannot be evaluated wholly from local snapshots: one holding an unresolved
   * reference, naming a release or source that is not served, or whose branch base term is absent from its
   * release. Search and retrieval enumerate candidates from the snapshots and verify each, so a source they cannot
   * read would otherwise be skipped silently, and with it an exclusion or an intersection.
   *
   * @throws UnresolvedReferenceException       for a reference without resolved rules
   * @throws PinnedVersionUnavailableException   for a pinned release that is not served
   * @throws UnsupportedConstraintException      for a source that is not served or whose identity differs
   * @throws UnresolvedConstraintException       for a branch whose base term is absent from its release
   */
  public void requireLocal(ValueConstraints constraints) throws IOException {
    ComposedRule rule = ComposedRule.of(constraints);
    List<ReferenceOperand> unresolved = rule.unresolved();
    if (!unresolved.isEmpty()) throw new UnresolvedReferenceException(unresolved.get(0));
    for (AtomicCodedOperand atom : rule.sources()) {
      if (definedByTheList(atom)) continue;
      Scope scope = new Scope(ComposedRule.acronym(atom), ConstraintReleases.of(atom), sourceIri(atom),
          ComposedRule.sourceSystem(atom));
      Optional<SnapshotStore> store;
      try {
        store = snapshot(scope);
      } catch (SQLException e) {
        throw new IOException(e);
      } catch (UnsupportedOperationException e) {
        if (pinned(scope.release())) throw new PinnedVersionUnavailableException(String.valueOf(e.getMessage()));
        throw new UnsupportedConstraintException(String.valueOf(e.getMessage()));
      }
      if (store.isEmpty()) {
        if (pinned(scope.release())) {
          throw new PinnedVersionUnavailableException("Pinned version not served locally: " + scope.acronym() + "@"
              + scope.version());
        }
        throw new UnsupportedConstraintException("The vocabulary " + scope.acronym() + " is not served locally. A "
            + "composed value constraint is evaluated only against locally served snapshots, so it cannot be answered.");
      }
      if (atom instanceof BranchOperand branch) {
        try {
          if (!store.get().contains(branch.getTermBaseIri())) {
            throw new UnresolvedConstraintException(scope.acronym(), branch.getTermBaseIri());
          }
        } catch (SQLException e) {
          throw new IOException(e);
        }
      }
    }
  }

  private static @Nullable String sourceIri(AtomicCodedOperand atom) {
    return switch (atom) {
      case ClassOperand c -> c.getSourceIri();
      case BranchOperand b -> b.getSourceIri();
      default -> ((OntologyOperand) atom).getSourceIri();
    };
  }

  private static TermVerification answer(String iri, boolean admitted, String message) {
    return new TermVerification(admitted ? "passed" : "failed",
        admitted ? "controlledTermVerified" : "controlledTermMembership", message, iri);
  }

  private Optional<SnapshotStore> snapshot(Scope scope) throws SQLException {
    if (provider == null || !localAvailability.test(scope.sourceSystem(), scope.acronym())) return Optional.empty();
    if (pinned(scope.release()) && !provider.supportsVersionPins()) {
      throw new UnsupportedOperationException("The configured terminology store cannot verify a pinned release.");
    }
    if (provider instanceof CatalogSnapshotProvider catalog) {
      // The release is resolved once, and the identity check reads the same catalog row the store was opened from.
      Optional<CatalogSnapshotProvider.OpenedRelease> opened =
          catalog.openRelease(scope.sourceSystem(), scope.acronym(), scope.release());
      if (opened.isPresent() && org.metadatacenter.terms.store.UnversionedSource.current(opened.get().info().sourceSystem())) {
        if (scope.iri() != null) throw new UnsupportedOperationException("Unverified vocabulary identity.");
        return opened.map(CatalogSnapshotProvider.OpenedRelease::store);
      }
      if (scope.iri() != null) {
        // Canonical identity is additive, but when present it must match; acronym coincidence is insufficient.
        boolean same = opened.isPresent() && catalog.catalog()
            .snapshotIdentity(opened.get().info().sourceSystem(), opened.get().info().acronym(),
                opened.get().info().versionId())
            .map(org.metadatacenter.terms.store.CatalogStore.SnapshotIdentity::iri).filter(scope.iri()::equals)
            .isPresent();
        if (!same) {
          throw new UnsupportedOperationException("The requested vocabulary identity is not available: " + scope.acronym());
        }
      } else if (nonBioPortal(scope.sourceSystem())) {
        throw new UnsupportedOperationException("The requested source cannot be identified without its canonical vocabulary IRI.");
      }
      return opened.map(CatalogSnapshotProvider.OpenedRelease::store);
    }
    if (scope.iri() != null) {
      // A provider that cannot establish canonical identity must say so.
      throw new UnsupportedOperationException("The requested vocabulary identity is not available: " + scope.acronym());
    } else if (nonBioPortal(scope.sourceSystem())) {
      throw new UnsupportedOperationException("The requested source cannot be identified without its canonical vocabulary IRI.");
    }
    return provider.forRelease(scope.sourceSystem(), scope.acronym(), scope.release());
  }

  /** The remote service, when it may verify this scope; otherwise the reason it may not. */
  private ITerminologyService requireRemote(Scope scope) {
    if (pinned(scope.release())) throw new UnsupportedOperationException("The pinned vocabulary release is unavailable: " + scope.acronym() + "@" + scope.version());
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
    if (local.isPresent()) {
      boolean found = active(local.get(), iri, inactive);
      if (!found && partial(scope)) throw new UnsupportedOperationException("HHEARVS coverage is incomplete.");
      return found;
    }
    ITerminologyService remote = requireRemote(scope);
    OntologyClass found = remoteClass(remote, scope, iri, apiKey, budget);
    if (found == null) requireKnown(remote, scope, apiKey, budget);
    return found != null && (inactive || !found.isObsolete());
  }

  /**
   * Requires that the remote service holds the scope's vocabulary. A form can name a source that is no vocabulary,
   * such as ENUM, and a term missing from a source nobody holds has not been shown to be absent.
   */
  private static void requireKnown(ITerminologyService remote, Scope scope, String apiKey, LookupBudget budget)
      throws IOException {
    try {
      budget.use();
      remote.findOntology(scope.acronym(), false, apiKey);
    } catch (HTTPException e) {
      if (!definitiveNotFound(e)) throw e;
      throw new UnsupportedOperationException("The vocabulary is not known, so the term could not be looked up in it: "
          + scope.acronym());
    } catch (RuntimeException e) {
      throw new IOException("The terminology service returned an unreadable vocabulary answer.", e);
    }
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
      boolean partial = partial(scope);
      if (partial && operator == BranchOperator.DESCENDANT_LEAF)
        throw new UnsupportedOperationException("Incomplete HHEARVS coverage cannot establish leaf status.");
      if (!active(store, iri, inactive)) {
        if (partial) throw new UnsupportedOperationException("HHEARVS coverage is incomplete.");
        return false;
      }
      if (root.equals(iri)) return operator.admitsBase();
      boolean below = depth == 0 ? store.subsumes(root, iri)
          : reachesRoot(root, iri, depth, store::parents, Integer.MAX_VALUE);
      if (!below && partial) throw new UnsupportedOperationException("HHEARVS parent links are incomplete.");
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
  private boolean partial(Scope scope) {
    return "HHEARVS".equals(scope.acronym()) && !pinned(scope.release())
        && provider instanceof CatalogSnapshotProvider catalog
        && catalog.currentDistribution(scope.sourceSystem(), scope.acronym());
  }

  private static boolean pinned(ReleaseSelector release) { return !(release instanceof ReleaseSelector.Latest); }
  private static boolean nonBioPortal(@Nullable String system) { return system != null && !system.isBlank() && !"bioportal".equalsIgnoreCase(system); }
  private static <T> List<T> list(@Nullable List<T> value) { return value == null ? List.of() : value; }
}
