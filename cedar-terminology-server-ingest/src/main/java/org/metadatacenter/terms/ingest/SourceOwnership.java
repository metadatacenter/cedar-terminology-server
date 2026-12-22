package org.metadatacenter.terms.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.store.CatalogStore;

/**
 * Decide source ownership independently of the model hash and the term namespace.
 * The ingest and FHIR modules read the same versioned resource from the store jar.
 * A registry entry reserves its identifiers. It does not excuse conflicting input.
 */
public final class SourceOwnership {
  private static final String RESOURCE = "/org/metadatacenter/terms/codesystem/registry.json";
  private static final Map<SourceKey, String> CANONICAL = new HashMap<>();
  private static final Map<String, SourceKey> RESERVED = new HashMap<>();
  // Approved source ownership only. This does not register a FHIR code system or a code prefix.
  // Reserve against competing distributions even before the approved owner arrives.
  private static final Map<SourceKey, String> SOURCE_BINDINGS = Map.ofEntries(
      Map.entry(SourceKey.bioPortal("PO"), "http://purl.obolibrary.org/obo/po.owl"),
      Map.entry(SourceKey.bioPortal("CIDO"), "http://purl.obolibrary.org/obo/cido.owl"),
      Map.entry(SourceKey.bioPortal("PTO"), "http://purl.obolibrary.org/obo/to.owl"),
      Map.entry(SourceKey.bioPortal("FBbi"), "http://purl.obolibrary.org/obo/fbbi.owl"),
      Map.entry(SourceKey.bioPortal("FB-CV"), "http://purl.obolibrary.org/obo/fbcv.owl"),
      Map.entry(SourceKey.bioPortal("APOLLO-SV"), "http://purl.obolibrary.org/obo/apollo_sv.owl"),
      Map.entry(SourceKey.bioPortal("IDOCOVID19"), "http://purl.obolibrary.org/obo/ido-covid-19.owl"),
      Map.entry(SourceKey.bioPortal("AIO"), "https://w3id.org/aio/aio-full.owl"),
      Map.entry(SourceKey.bioPortal("FB-BT"), "http://purl.obolibrary.org/obo/fbbt.owl"),
      Map.entry(SourceKey.bioPortal("GFF-M4M"), "http://purl.org/m4m"),
      Map.entry(SourceKey.bioPortal("PSIMOD"), "http://purl.obolibrary.org/obo/mod.owl"),
      Map.entry(SourceKey.bioPortal("VIVO"), "http://vivoweb.org/ontology/core"));
  private static final Map<String, SourceKey> SOURCE_RESERVATIONS = new HashMap<>();
  private static final Set<String> PLACEHOLDERS = Set.of("http://www.owl-ontologies.com/unnamed.owl",
      "http://www.co-ode.org/ontologies/ont.owl", "http://www.semanticweb.org/ontologies/Ontology.owl");

  static {
    try (var stream = SourceOwnership.class.getResourceAsStream(RESOURCE)) {
      if (stream == null) throw new IOException("Missing " + RESOURCE);
      var entries = new ObjectMapper().readTree(stream).required("entries");
      if (!entries.isArray() || entries.isEmpty()) throw new IOException("Empty " + RESOURCE);
      for (JsonNode entry : entries) {
        SourceKey key = SourceKey.of(entry.required("sourceSystem").asText(), entry.required("sourceAcronym").asText());
        String iri = entry.required("sourceIri").asText();
        if (CANONICAL.putIfAbsent(key, iri) != null) throw new IOException("Duplicate owner " + key);
        reserve(key, iri);
        reserve(key, entry.required("canonicalSystem").asText());
        for (var alias : entry.path("aliases")) reserve(key, alias.asText());
      }
      for (var binding : SOURCE_BINDINGS.entrySet()) {
        var key = binding.getKey();
        String iri = binding.getValue();
        if (CANONICAL.containsKey(key) || !valid(iri) || RESERVED.containsKey(comparisonKey(iri))
            || SOURCE_RESERVATIONS.putIfAbsent(reservationKey(key, iri), key) != null) {
          throw new IOException("Invalid or duplicate source binding " + key);
        }
      }
      SourceKey epa = SourceKey.of("epa", EpaPfasSource.ACRONYM);
      CANONICAL.put(epa, EpaPfasSource.COLLECTION_IRI);
      reserve(epa, EpaPfasSource.COLLECTION_IRI);
    } catch (IOException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private SourceOwnership() {}

  private static void reserve(SourceKey key, String iri) throws IOException {
    var old = RESERVED.putIfAbsent(comparisonKey(iri), key);
    if (old != null && !old.equals(key)) throw new IOException("Conflicting registry owners for " + iri);
  }

  // Treat variants as competitors, without rewriting the spelling declared by the publisher.
  static String comparisonKey(String iri) {
    return iri.replaceFirst("[/#]+$", "");
  }

  private static String reservationKey(SourceKey key, String iri) {
    return key.sourceSystem() + "\u0000" + comparisonKey(iri);
  }

  // A previously published peer may still have one of the registry aliases frozen
  // even though the new admission policy would never assign it to that source.
  static Set<String> identifiers(SourceKey key, String iri) {
    Set<String> ids = new LinkedHashSet<>();
    ids.add(comparisonKey(iri));
    if (CANONICAL.containsKey(key)) {
      RESERVED.forEach((alias, owner) -> {
        if (key.equals(owner)) ids.add(alias);
      });
    }
    return ids;
  }

  static boolean hasPeer(CatalogStore catalog, SourceKey key, String iri) throws SQLException {
    for (var id : identifiers(key, iri)) {
      if (catalog.identityHasPeer(key, id)) return true;
    }
    return false;
  }

  public record Claim(SourceKey key, String version, String fileHash,
                      @Nullable String declaration, @Nullable String declarationIssue) {
    public Claim(SourceKey key, String version, String fileHash, @Nullable String declaration) {
      this(key, version, fileHash, declaration, null);
    }
  }
  public record Decision(Claim claim, @Nullable String iri, String reason, List<SourceKey> peers) {}

  static boolean valid(@Nullable String iri) {
    if (iri == null || iri.isBlank() || PLACEHOLDERS.contains(comparisonKey(iri))) return false;
    try {
      URI uri = URI.create(iri);
      return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
          && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null
          && uri.getPort() <= 65535;
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  static Decision assess(Claim claim) {
    if (claim.declarationIssue() != null) return new Decision(claim, null, claim.declarationIssue(), List.of());
    String id = claim.declaration();
    if (id == null || id.isBlank()) return new Decision(claim, null, "missingDeclaration", List.of());
    if (!valid(id)) return new Decision(claim, null, "invalidDeclaration", List.of());
    SourceKey owner = RESERVED.get(comparisonKey(id));
    if (owner == null) owner = SOURCE_RESERVATIONS.get(reservationKey(claim.key(), id));
    if (owner != null && !owner.equals(claim.key())) {
      return new Decision(claim, null, "reservedForOtherSource", List.of(owner));
    }
    String binding = SOURCE_BINDINGS.get(claim.key());
    if (binding != null) {
      // Comparison variants reserve the name against peers. Only the exact declaration is approved.
      return binding.equals(id) ? new Decision(claim, id, "approvedBinding", List.of())
          : new Decision(claim, null, "bindingConflict", List.of());
    }
    var curated = CANONICAL.get(claim.key());
    if (curated != null) {
      if (owner == null || !valid(curated)) return new Decision(claim, null, "registryConflict", List.of());
      return new Decision(claim, curated, "registry", List.of());
    }
    return new Decision(claim, id, "declaration", List.of());
  }

  /** Evaluate the complete fresh population before filtering for other admission failures. */
  public static List<Decision> resolve(Collection<Claim> claims) {
    Map<SourceKey, Decision> decisions = new TreeMap<>();
    Map<String, List<SourceKey>> groups = new HashMap<>();
    for (Claim claim : claims) {
      var d = assess(claim);
      if (decisions.putIfAbsent(claim.key(), d) != null) {
        throw new IllegalArgumentException("Expected a single fresh release per source: " + claim.key());
      }
      if (d.iri() != null) {
        String group = reservationKey(claim.key(), d.iri());
        groups.computeIfAbsent(group, ignored -> new ArrayList<>()).add(claim.key());
      }
    }
    for (var group : groups.values()) {
      if (group.size() < 2) continue;
      for (var key : group) {
        var peers = group.stream().filter(k -> !k.equals(key)).sorted().toList();
        var prior = Objects.requireNonNull(decisions.get(key), "Grouped source has no assessment");
        decisions.put(key, new Decision(prior.claim(), null, "sharedDeclaration", peers));
      }
    }
    return List.copyOf(decisions.values());
  }
}
