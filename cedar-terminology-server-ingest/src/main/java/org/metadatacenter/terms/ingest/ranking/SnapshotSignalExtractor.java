package org.metadatacenter.terms.ingest.ranking;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.CatalogStore.OntologyBasePrefix;
import org.metadatacenter.terms.store.CatalogStore.OntologyRankingMetadata;
import org.metadatacenter.terms.store.CatalogStore.OntologySignal;
import org.metadatacenter.terms.store.CatalogStore.SignalFetchRun;
import org.metadatacenter.terms.store.DefiningOntologyMatcher;
import org.metadatacenter.terms.store.OntologyIri;
import org.metadatacenter.terms.store.SearchIndexStore;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Derives authoritative non-placeholder {@code raw_namespace} prefixes from {@link CatalogStore}
 * and extracts local snapshot-intrinsic ranking metrics from {@link SearchIndexStore} in one
 * streaming pass.
 */
public final class SnapshotSignalExtractor {

  public static final String COLLECTOR_NAME = "snapshot_intrinsic";
  private static final Pattern OBO_TERM_IRI = Pattern.compile(".*/obo/([A-Za-z][A-Za-z0-9]*)_[^/#]*$");

  public record Result(int prefixesWritten, int ontologiesScanned, long termsScanned, int signalsWritten) {}

  // A catalog alias alone is insufficient. Require the reviewed raw namespace too.
  // Never infer aliases for other publishers from a shared host or a similar acronym.
  static String reviewedPrefix(String acronym, String ns) {
    String obo = "http://purl.obolibrary.org/obo/";
    String sio = "http://semanticscience.org/resource/";
    if (ns.equals(sio) && (acronym.equals("SIO") || acronym.equals("CHEMINF"))) {
      return ns + acronym + "_";
    }
    if (acronym.equals("APOLLO-SV") && ns.equals(obo + "APOLLO_")) return ns + "SV_";
    if (acronym.equals("PSIMOD") && ns.equals(obo + "MOD_")) return ns;
    if (acronym.equals("MIXSCV") && ns.equals(obo + "MVC_")) return ns;
    if ((acronym.equals("VIVO") || acronym.equals("VIVO-ISF"))
        && ns.equals("http://vivoweb.org/ontology/core#")) return ns;
    if (acronym.equals("FDC-GDMT") && ns.equals(DefiningOntologyMatcher.GDMT_SCHEME)) return ns;
    return "";
  }

  private static final class Accumulator {
    long total;
    long nonObsolete;
    long totalWithDef;
    long nativeNonObsolete;
    long nativeWithDef;
  }

  /**
   * Populates {@code raw_namespace} base prefixes and scans {@code index} to write per-ontology
   * local signals into {@code catalog}.
   */
  public Result extract(CatalogStore catalog, SearchIndexStore index) throws SQLException {
    String startedAt = Instant.now().toString();
    String runId = UUID.randomUUID().toString();
    List<OntologyRankingMetadata> catalogMeta = catalog.listOntologyRankingMetadata();

    // 1. Derive uniquely owned, non-placeholder raw_namespace prefixes.
    Map<String, Set<String>> nsToIdentities = new HashMap<>();
    for (OntologyRankingMetadata m : catalogMeta) {
      String ns = m.rawNamespace();
      if (ns == null || DefiningOntologyMatcher.isPlaceholderNamespace(ns)) {
        continue;
      }
      String identity = m.iri() != null ? m.iri() : ("acronym:" + m.acronym());
      nsToIdentities.computeIfAbsent(ns, k -> new HashSet<>()).add(identity);
    }

    String now = Instant.now().toString();
    List<OntologyBasePrefix> rawPrefixes = new ArrayList<>();
    Map<String, String> oboIdToOwnerAcronym = new HashMap<>();
    Set<String> knownAcronyms = new HashSet<>();

    for (OntologyRankingMetadata m : catalogMeta) {
      knownAcronyms.add(m.acronym());
      String ns = m.rawNamespace();
      if (ns == null || DefiningOntologyMatcher.isPlaceholderNamespace(ns)) {
        continue;
      }
      String reviewed = reviewedPrefix(m.acronym(), ns);
      if (!reviewed.isEmpty()) {
        rawPrefixes.add(new OntologyBasePrefix(m.acronym(), reviewed,
            RankingSignalKinds.PREFIX_SOURCE_RAW_NAMESPACE, now));
        continue;
      }
      String canonicalNs = OntologyIri.canonical(ns);
      var oboId = OntologyIri.oboId(canonicalNs);
      boolean owned;
      if (oboId.isPresent()) {
        owned = OntologyIri.isOboOwner(m.acronym(), canonicalNs);
        if (owned) {
          oboIdToOwnerAcronym.putIfAbsent(oboId.get(), m.acronym());
        }
      } else {
        Set<String> identities = nsToIdentities.getOrDefault(ns, Set.of());
        owned = identities.size() == 1;
      }
      if (owned) {
        rawPrefixes.add(new OntologyBasePrefix(m.acronym(), ns,
            RankingSignalKinds.PREFIX_SOURCE_RAW_NAMESPACE, now));
        // Header-IRI fallback stores e.g. ".../fma.owl" while concepts live under ".../fma/" or ".../fma#".
        String stem = stripOntologyExtension(ns);
        if (stem != null && !DefiningOntologyMatcher.isPlaceholderNamespace(stem + "/")) {
          rawPrefixes.add(new OntologyBasePrefix(m.acronym(), stem + "/",
              RankingSignalKinds.PREFIX_SOURCE_RAW_NAMESPACE, now));
          rawPrefixes.add(new OntologyBasePrefix(m.acronym(), stem + "#",
              RankingSignalKinds.PREFIX_SOURCE_RAW_NAMESPACE, now));
        }
      }
    }
    catalog.replaceBasePrefixes(RankingSignalKinds.PREFIX_SOURCE_RAW_NAMESPACE, rawPrefixes);

    // 2. Load merged base prefixes (OBO Dashboard + raw_namespace) and scan all indexed terms once.
    Map<String, Set<String>> basePrefixes = catalog.loadRankingSnapshot().basePrefixes();
    Map<String, Accumulator> byAcronym = new HashMap<>();
    Map<String, Set<String>> importersByOwner = new HashMap<>();

    long termsScanned = index.scanTerms((acronym, iri, obsolete, hasDef) -> {
      if (!knownAcronyms.contains(acronym)) {
        return;
      }
      Accumulator acc = byAcronym.computeIfAbsent(acronym, k -> new Accumulator());
      acc.total++;
      if (!obsolete) {
        acc.nonObsolete++;
        if (hasDef) {
          acc.totalWithDef++;
        }
        boolean defining = DefiningOntologyMatcher.isDefining(acronym, iri, basePrefixes);
        if (defining) {
          acc.nativeNonObsolete++;
          if (hasDef) {
            acc.nativeWithDef++;
          }
        } else {
          Matcher m = OBO_TERM_IRI.matcher(iri);
          if (m.matches()) {
            String owner = oboIdToOwnerAcronym.get(m.group(1).toLowerCase(Locale.ROOT));
            if (owner != null && !owner.equals(acronym)) {
              importersByOwner.computeIfAbsent(owner, k -> new HashSet<>()).add(acronym);
            }
          }
        }
      }
    });

    List<OntologySignal> signals = new ArrayList<>(byAcronym.size() * 6);
    String fetchedAt = Instant.now().toString();
    for (var entry : byAcronym.entrySet()) {
      String acr = entry.getKey();
      Accumulator acc = entry.getValue();
      signals.add(local(acr, RankingSignalKinds.SNAPSHOT_CLASS_COUNT, acc.total, fetchedAt));
      signals.add(local(acr, RankingSignalKinds.SNAPSHOT_NON_OBSOLETE_COUNT, acc.nonObsolete, fetchedAt));
      signals.add(local(acr, RankingSignalKinds.SNAPSHOT_TOTAL_DEF_COUNT, acc.totalWithDef, fetchedAt));
      signals.add(local(acr, RankingSignalKinds.SNAPSHOT_NATIVE_COUNT, acc.nativeNonObsolete, fetchedAt));
      signals.add(local(acr, RankingSignalKinds.SNAPSHOT_NATIVE_DEF_COUNT, acc.nativeWithDef, fetchedAt));
      int importers = importersByOwner.getOrDefault(acr, Set.of()).size();
      signals.add(local(acr, RankingSignalKinds.SNAPSHOT_CROSS_ONTOLOGY_IMPORTERS, importers, fetchedAt));
    }

    catalog.upsertSignals(signals);
    catalog.recordSignalFetchRun(new SignalFetchRun(runId, RankingSignalKinds.AUTHORITY_LOCAL,
        COLLECTOR_NAME, "ok", signals.size(), startedAt, Instant.now().toString(), null));
    return new Result(rawPrefixes.size(), byAcronym.size(), termsScanned, signals.size());
  }

  private static OntologySignal local(String acronym, String kind, double value, String fetchedAt) {
    return new OntologySignal(acronym, RankingSignalKinds.AUTHORITY_LOCAL, kind, "", value, fetchedAt);
  }

  private static @Nullable String stripOntologyExtension(String ns) {
    String lower = ns.toLowerCase(Locale.ROOT);
    for (String ext : List.of(".owl", ".obo", ".rdf", ".ttl")) {
      if (lower.endsWith(ext) && ns.length() > ext.length() + 8) {
        return ns.substring(0, ns.length() - ext.length());
      }
    }
    return null;
  }
}
