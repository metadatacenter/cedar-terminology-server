package org.metadatacenter.terms.ingest;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SourceKey;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashMap;
import java.util.Comparator;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Read-only inventory of shared source IRIs in an existing catalog, including frozen
 * releases. Neither a matching acronym nor equal content authorizes reassignment.
 * For fresh submissions use {@link DeriveOntologyIriBackfill} to review the actual
 * declarations and registry aliases before assembling a serving catalog.
 */
public final class IriDeconfliction {
  public record Group(String iri, List<SourceKey> sources) {}

  private record ScopedIri(String system, String iri) {}

  static List<Group> report(CatalogStore catalog) throws SQLException {
    Map<ScopedIri, Set<SourceKey>> holders = new HashMap<>();
    for (var source : catalog.listOntologies()) {
      var key = source.key();
      add(holders, key, catalog.ontologyIri(key.sourceSystem(), key.acronym()).orElse(null));
      for (var snapshot : catalog.listSnapshots(key.sourceSystem(), key.acronym())) {
        var frozen = catalog.snapshotIdentity(key.sourceSystem(), key.acronym(), snapshot.versionId());
        if (frozen.isPresent()) add(holders, key, frozen.get().iri());
      }
    }
    return holders.entrySet().stream().filter(row -> row.getValue().size() > 1)
        .map(row -> new Group(row.getKey().iri(), List.copyOf(row.getValue())))
        .sorted(Comparator.comparing(Group::iri).thenComparing(g -> g.sources().get(0)))
        .toList();
  }

  private static void add(Map<ScopedIri, Set<SourceKey>> holders, SourceKey key, @Nullable String iri) {
    if (iri == null || iri.isBlank()) return;
    var id = new ScopedIri(key.sourceSystem(), SourceOwnership.comparisonKey(iri));
    holders.computeIfAbsent(id, ignored -> new TreeSet<>()).add(key);
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 1) {
      throw new IllegalArgumentException("Usage: IriDeconfliction <catalogPath>. Automatic reassignment is disabled.");
    }
    try (var catalog = CatalogStore.openForRead(args[0])) {
      var groups = report(catalog);
      for (Group group : groups) System.out.printf("REVIEW %s %s%n", group.iri(), group.sources());
      System.out.printf("%d shared source identifiers%n", groups.size());
    }
  }

  private IriDeconfliction() {}
}
