package org.metadatacenter.terms.codesystem;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SnapshotStore;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/**
 * Resolves a code to the term it names in one release, under an explicit {@link CodeMapping}.
 *
 * <p>Policy revision {@value #POLICY}:
 * <ol>
 *   <li>The exact candidates are the concepts that declare the code in exactly this case, together with the IRI the
 *   code system derives from the code when the release holds that concept and the derivation turns back into the
 *   same code. One exact candidate resolves the code. Several make it ambiguous.</li>
 *   <li>Unless the code system declares its codes case-sensitive, the case-insensitive candidates are tried next: the
 *   concepts declaring the code in any ASCII case, together with the derived IRI when the release holds it. One
 *   resolves the code; several make it ambiguous.</li>
 *   <li>Otherwise the code names no term in the release.</li>
 * </ol>
 *
 * <p>The policy never picks one of several candidates. An exact-case candidate takes precedence over
 * case-insensitive ones, and a case-sensitive code system admits no case-insensitive candidate; those are the only
 * disambiguations it makes. A caller that knows which term it means sends the term's IRI instead of the code.
 */
public final class CodeResolver {

  /** The revision of the resolution policy this class implements. */
  public static final String POLICY = "1";

  private CodeResolver() { }

  /** What a resolution found. */
  public enum Outcome {
    /** The code names exactly one term. */
    RESOLVED,
    /** The code names several terms and the policy does not choose between them. */
    AMBIGUOUS,
    /** The code names no term in the release under the mapping. */
    NOT_FOUND,
    /** The mapping asked for is not held, so the code cannot be resolved under it. */
    UNAVAILABLE
  }

  /**
   * One resolution.
   *
   * @param outcome    what was found
   * @param iri        the term, when resolved
   * @param candidates the terms, when ambiguous, in IRI order
   * @param matchedBy  how the term was found: {@code notation}, {@code notationIgnoringCase}, {@code derived} or
   *                   {@code derivedIgnoringCase}; null unless resolved
   * @param mapping    the mapping the code was resolved under; null when unavailable
   * @param message    a sentence for the caller
   */
  public record Match(Outcome outcome, @Nullable String iri, List<String> candidates, @Nullable String matchedBy,
                      @Nullable CodeMapping mapping, String message) {}

  /** The derivation rule of an entry, as a code mapping records it. */
  public static @Nullable String derivationOf(@Nullable CodeSystemEntry entry) {
    return entry == null ? null : entry.codeStyle() + " " + entry.iriPrefix();
  }

  /** The current mapping of a release: its current notation map, this policy and the entry's derivation. */
  public static CodeMapping currentMapping(SnapshotStore store, String release, @Nullable CodeSystemEntry entry)
      throws SQLException {
    return CodeMapping.of(release, store.notationMapDigest(), store.notationsCaptured(), store.codeCaseSensitive(),
        POLICY, derivationOf(entry));
  }

  /**
   * Resolves {@code code} in {@code store}, the snapshot of release {@code release}, under the current mapping, or
   * under {@code requested} when a caller sent one back.
   */
  public static Match resolve(SnapshotStore store, String release, @Nullable CodeSystemEntry entry, String code,
                              CodeMapping.@Nullable Requested requested) throws SQLException {
    return resolve(store, release, entry, code, null, requested);
  }

  /**
   * As {@link #resolve(SnapshotStore, String, CodeSystemEntry, String, CodeMapping.Requested)}, binding to an
   * observed publisher release's {@code observedNotationDigest} when the caller did not specify an explicit
   * {@code requested} code mapping.
   */
  public static Match resolve(SnapshotStore store, String release, @Nullable CodeSystemEntry entry, String code,
                              @Nullable String observedNotationDigest,
                              CodeMapping.@Nullable Requested requested) throws SQLException {
    String wanted = code.trim();
    CodeMapping current = currentMapping(store, release, entry);
    if (requested == null) {
      if (observedNotationDigest == null || observedNotationDigest.equals(current.notations())) {
        return resolveCurrent(store, entry, wanted, current);
      }
      CodeMapping observed = archivedByNotationDigest(store, release, entry, observedNotationDigest);
      if (observed == null || !held(store, observed)) {
        return unavailable("The observed notation map " + observedNotationDigest + " of release " + release
            + " is not held, so the code cannot be resolved under that publisher release.");
      }
      return decide(store, lookup(store, observed), entry, wanted, observed);
    }
    if (requested.id().equals(current.id())) {
      return resolveCurrent(store, entry, wanted, current);
    }
    CodeMapping full = requested.full();
    CodeMapping mapping = full != null ? full : archived(store, release, entry, requested.id());
    if (mapping == null) {
      return unavailable("The code mapping " + requested.id() + " is not the current mapping of release " + release
          + " and is not among its archived mappings. Send the whole mapping to replay it.");
    }
    if (!mapping.release().equals(release)) {
      throw new IllegalArgumentException("The code mapping belongs to release " + mapping.release()
          + ", not to release " + release + ".");
    }
    if (!POLICY.equals(mapping.policy())) {
      return unavailable("Resolution policy revision " + mapping.policy() + " is not supported; this server applies "
          + "revision " + POLICY + ".");
    }
    if (!held(store, mapping)) {
      return unavailable("The requested notation map and case policy are not held for release " + release + ".");
    }
    String rule = mapping.derivation();
    CodeSystemEntry derivation = rule == null ? null : derivationEntry(rule);
    Lookup lookup = lookup(store, mapping);
    return decide(store, lookup, derivation, wanted, mapping);
  }

  /** The archived mapping of this release whose notation-map digest equals {@code digest}, or null if absent. */
  private static @Nullable CodeMapping archivedByNotationDigest(SnapshotStore store, String release,
                                                                @Nullable CodeSystemEntry entry, String digest)
      throws SQLException {
    for (SnapshotStore.NotationMapRecord map : store.notationMaps()) {
      if (map.digest().equals(digest)) {
        return CodeMapping.of(release, map.digest(), map.captured(), map.caseSensitive(), POLICY, derivationOf(entry));
      }
    }
    return null;
  }

  /**
   * The code that names {@code iri} under {@code mapping} (supporting archived notation maps as well as the current
   * map). Returns null when no code names the term unambiguously under that mapping.
   */
  public static @Nullable String codeFor(SnapshotStore store, CodeMapping mapping, @Nullable CodeSystemEntry entry,
                                         String iri) throws SQLException {
    CodeMapping current = currentMapping(store, mapping.release(), entry);
    if (mapping.id().equals(current.id())) {
      return codeFor(store, mapping.release(), entry, iri);
    }
    if (!held(store, mapping)) return null;
    entry = mapping.derivation() == null ? null : derivationEntry(mapping.derivation());
    Lookup lookup = lookup(store, mapping);
    var declared = new ArrayList<>(notations(store, mapping, iri));
    declared.sort(Comparator.comparingInt((SnapshotStore.NotationEntry e) -> propertyRank(e.property()))
        .thenComparing(SnapshotStore.NotationEntry::value));
    for (SnapshotStore.NotationEntry candidate : declared) {
      Match match = decide(store, lookup, entry, candidate.value(), mapping);
      if (match.outcome() == Outcome.RESOLVED && iri.equals(match.iri())) {
        return candidate.value();
      }
    }
    String derived = entry == null ? null : entry.iriToCode(iri);
    if (derived != null) {
      Match match = decide(store, lookup, entry, derived, mapping);
      if (match.outcome() == Outcome.RESOLVED && iri.equals(match.iri())) {
        return derived;
      }
    }
    return null;
  }

  /**
   * The code that names {@code iri} in this release under the current mapping: the first of its declared codes, in
   * the order {@link SnapshotStore#servedNotation} prefers, that resolves back to {@code iri}, else the derived code
   * when it does. Null when no code names the term unambiguously.
   */
  public static @Nullable String codeFor(SnapshotStore store, String release, @Nullable CodeSystemEntry entry,
                                         String iri) throws SQLException {
    CodeMapping current = currentMapping(store, release, entry);
    List<SnapshotStore.NotationEntry> declared = new ArrayList<>(store.notations(iri));
    declared.sort(Comparator.comparingInt((SnapshotStore.NotationEntry e) -> propertyRank(e.property()))
        .thenComparing(SnapshotStore.NotationEntry::value));
    for (SnapshotStore.NotationEntry candidate : declared) {
      Match match = resolveCurrent(store, entry, candidate.value(), current);
      if (match.outcome() == Outcome.RESOLVED && iri.equals(match.iri())) {
        return candidate.value();
      }
    }
    String derived = entry == null ? null : entry.iriToCode(iri);
    if (derived != null) {
      Match match = resolveCurrent(store, entry, derived, current);
      if (match.outcome() == Outcome.RESOLVED && iri.equals(match.iri())) {
        return derived;
      }
    }
    return null;
  }

  private static int propertyRank(String property) {
    return switch (property) {
      case "skos:notation" -> 0;
      case "oboInOwl:id" -> 1;
      default -> 2;
    };
  }

  private static Match resolveCurrent(SnapshotStore store, @Nullable CodeSystemEntry entry, String code,
                                      CodeMapping mapping) throws SQLException {
    return decide(store, new StoreLookup(store), entry, code, mapping);
  }

  private static Match decide(SnapshotStore store, Lookup lookup, @Nullable CodeSystemEntry entry, String code,
                              CodeMapping mapping) throws SQLException {
    if (code.isEmpty()) {
      return new Match(Outcome.NOT_FOUND, null, List.of(), null, mapping, "The code is blank.");
    }
    String derived = null;
    boolean derivedExact = false;
    if (entry != null) {
      String candidate = entry.codeToIri(code);
      if (store.contains(candidate)) {
        derived = candidate;
        derivedExact = code.equals(entry.iriToCode(candidate));
      }
    }

    TreeSet<String> exact = new TreeSet<>(lookup.exactly(code));
    if (derived != null && derivedExact) {
      exact.add(derived);
    }
    if (exact.size() == 1) {
      String iri = exact.first();
      boolean byNotation = lookup.exactly(code).contains(iri);
      return resolved(iri, byNotation ? "notation" : "derived", mapping);
    }
    if (exact.size() > 1) {
      return ambiguous(code, exact, mapping);
    }
    if (!Boolean.TRUE.equals(mapping.caseSensitive())) {
      TreeSet<String> folded = new TreeSet<>(lookup.ignoringCase(code));
      if (derived != null) {
        folded.add(derived);
      }
      if (folded.size() == 1) {
        String iri = folded.first();
        boolean byNotation = lookup.ignoringCase(code).contains(iri);
        return resolved(iri, byNotation ? "notationIgnoringCase" : "derivedIgnoringCase", mapping);
      }
      if (folded.size() > 1) {
        return ambiguous(code, folded, mapping);
      }
    }
    String scope = mapping.notationsCaptured() ? "" : " The release's declared codes were not captured, so only the "
        + "IRI its code system derives from the code was checked.";
    return new Match(Outcome.NOT_FOUND, null, List.of(), null, mapping,
        "The code " + code + " names no term in release " + mapping.release() + "." + scope);
  }

  private static Match resolved(String iri, String matchedBy, CodeMapping mapping) {
    return new Match(Outcome.RESOLVED, iri, List.of(), matchedBy, mapping, "The code resolved to " + iri + ".");
  }

  private static Match ambiguous(String code, TreeSet<String> candidates, CodeMapping mapping) {
    return new Match(Outcome.AMBIGUOUS, null, List.copyOf(candidates), null, mapping, "The code " + code + " names "
        + candidates.size() + " terms in release " + mapping.release() + ". Send the IRI of the term meant.");
  }

  private static Match unavailable(String message) {
    return new Match(Outcome.UNAVAILABLE, null, List.of(), null, null, message);
  }

  /** The archived mapping of this release with {@code id}, under this policy and the current derivation. */
  private static @Nullable CodeMapping archived(SnapshotStore store, String release, @Nullable CodeSystemEntry entry,
                                                String id) throws SQLException {
    for (SnapshotStore.NotationMapRecord map : store.notationMaps()) {
      CodeMapping candidate = CodeMapping.of(release, map.digest(), map.captured(), map.caseSensitive(), POLICY,
          derivationOf(entry));
      if (candidate.id().equals(id)) {
        return candidate;
      }
    }
    // Before its notations were captured, a release had the empty map of an uncaptured release, which holds no rows
    // and so never needs archiving: every release can still resolve a code under it.
    for (Boolean flag : java.util.Arrays.asList(null, Boolean.TRUE, Boolean.FALSE)) {
      CodeMapping candidate = CodeMapping.of(release, SnapshotStore.uncapturedNotationMap(flag), false, flag, POLICY,
          derivationOf(entry));
      if (candidate.id().equals(id)) {
        return candidate;
      }
    }
    return null;
  }

  /** An entry carrying only a recorded derivation rule, {@code <codeStyle> <iriPrefix>}. */
  static CodeSystemEntry derivationEntry(String derivation) {
    int space = derivation.indexOf(' ');
    if (space <= 0 || space == derivation.length() - 1) {
      throw new IllegalArgumentException("codeMapping.derivation must be a code style and an IRI prefix.");
    }
    String style = derivation.substring(0, space);
    if (!List.of(CodeSystemEntry.CODE_STYLE_SUFFIX, CodeSystemEntry.CODE_STYLE_URL_ENCODED_SUFFIX,
        CodeSystemEntry.CODE_STYLE_OBO_CURIE, CodeSystemEntry.CODE_STYLE_HASH_FRAGMENT).contains(style)) {
      throw new IllegalArgumentException("codeMapping.derivation names an unknown code style: " + style);
    }
    String prefix = derivation.substring(space + 1);
    return new CodeSystemEntry(prefix, List.of(), prefix, "recorded", "recorded", "recorded", null, prefix, style,
        CodeSystemEntry.VERSION_STYLE_EXACT, CodeSystemEntry.TIER_CURATED);
  }

  /** Concepts declaring a code, exactly or ignoring ASCII case. */
  private interface Lookup {
    List<String> exactly(String code) throws SQLException;

    List<String> ignoringCase(String code) throws SQLException;
  }

  /** The release's current notation table. */
  private record StoreLookup(SnapshotStore store) implements Lookup {
    @Override
    public List<String> exactly(String code) throws SQLException {
      return store.conceptsWithNotationExactly(code);
    }

    @Override
    public List<String> ignoringCase(String code) throws SQLException {
      return store.conceptsWithNotationIgnoringCase(code);
    }
  }

  /**
   * Select a held mapping for reverse lookup. An explicit identifier must match this release and
   * derivation, including when the caller supplies the complete mapping. Never substitute the current one.
   */
  public static @Nullable CodeMapping selectMapping(SnapshotStore store, String release, CodeSystemEntry entry,
                                                    CodeMapping.@Nullable Requested requested) throws SQLException {
    CodeMapping current = currentMapping(store, release, entry);
    if (requested == null || requested.id().equals(current.id())) return current;
    CodeMapping saved = archived(store, release, entry, requested.id());
    return saved != null && held(store, saved) ? saved : null;
  }

  private static boolean held(SnapshotStore store, CodeMapping mapping) throws SQLException {
    if (!mapping.notationsCaptured()
        && SnapshotStore.uncapturedNotationMap(mapping.caseSensitive()).equals(mapping.notations())) return true;
    boolean entries = store.hasArchivedNotationEntries();
    return store.notationMaps().stream().anyMatch(m -> m.digest().equals(mapping.notations())
        && m.captured() == mapping.notationsCaptured()
        && java.util.Objects.equals(m.caseSensitive(), mapping.caseSensitive())
        && (m.current() || entries));
  }

  public static List<SnapshotStore.NotationEntry> notations(SnapshotStore store, CodeMapping mapping, String iri)
      throws SQLException {
    return store.notationMapDigest().equals(mapping.notations()) ? store.notations(iri)
        : store.archivedNotations(mapping.notations(), iri);
  }

  private static Lookup lookup(SnapshotStore store, CodeMapping mapping) throws SQLException {
    return store.notationMapDigest().equals(mapping.notations()) ? new StoreLookup(store)
        : new ArchivedLookup(store, mapping.notations());
  }

  private record ArchivedLookup(SnapshotStore store, String digest) implements Lookup {
    @Override public List<String> exactly(String code) throws SQLException {
      return store.archivedConceptsWithNotation(digest, code, false);
    }

    @Override public List<String> ignoringCase(String code) throws SQLException {
      return store.archivedConceptsWithNotation(digest, code, true);
    }
  }
}
