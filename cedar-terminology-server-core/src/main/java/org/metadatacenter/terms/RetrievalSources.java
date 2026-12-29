package org.metadatacenter.terms;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.ClassValueConstraint;
import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.SearchResult;
import org.metadatacenter.terms.store.SourceKey;
import org.metadatacenter.terms.util.OffsetPaging;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Retrieval concatenates source populations; unlike search, it neither sorts nor deduplicates the union. */
final class RetrievalSources {
  private RetrievalSources() {}

  /** One part per source, each admitting inactive terms exactly when the field does. */
  static List<ValueConstraints> parts(ValueConstraints constraints) {
    boolean inactive = constraints.isIncludeInactive();
    List<ValueConstraints> parts = new ArrayList<>();
    if (!list(constraints.getClasses()).isEmpty())
      parts.add(ValueConstraints.part(List.of(), List.of(), List.of(), constraints.getClasses(), inactive));
    for (var source : list(constraints.getOntologies()))
      parts.add(ValueConstraints.part(List.of(source), List.of(), List.of(), List.of(), inactive));
    for (var source : list(constraints.getBranches()))
      parts.add(ValueConstraints.part(List.of(), List.of(source), List.of(), List.of(), inactive));
    for (var source : list(constraints.getValueSets()))
      parts.add(ValueConstraints.part(List.of(), List.of(), List.of(source), List.of(), inactive));
    return parts;
  }

  /**
   * Whether any entry names a system other than BioPortal, which BioPortal can never answer for. The system is read
   * as {@link SourceKey} reads it, so an absent or blank one is BioPortal.
   */
  static boolean namesAnotherSystem(ValueConstraints constraints) {
    return list(constraints.getClasses()).stream().anyMatch(c -> anotherSystem(c.getSourceSystem()))
        || list(constraints.getOntologies()).stream().anyMatch(c -> anotherSystem(c.getSourceSystem()))
        || list(constraints.getBranches()).stream().anyMatch(c -> anotherSystem(c.getSourceSystem()))
        || list(constraints.getValueSets()).stream().anyMatch(c -> anotherSystem(c.getSourceSystem()));
  }

  /** Whether only the local store can answer these entries: they name another system, or a value set. */
  static boolean localOnly(ValueConstraints constraints) {
    return !list(constraints.getValueSets()).isEmpty() || namesAnotherSystem(constraints);
  }

  private static boolean anotherSystem(@Nullable String system) {
    return !SourceKey.DEFAULT_SYSTEM.equals(SourceKey.normalizeSystem(system));
  }

  /**
   * One part of {@link #parts}, divided so that each piece names only BioPortal or only other systems. Only listed
   * classes can mix the two. They are divided where the kind of system changes, so the pieces keep the list's order.
   */
  static List<ValueConstraints> bySystem(ValueConstraints part) {
    List<ClassValueConstraint> classes = list(part.getClasses());
    if (classes.isEmpty()) return List.of(part);
    List<ValueConstraints> pieces = new ArrayList<>();
    int from = 0;
    for (int i = 1; i <= classes.size(); i++) {
      if (i == classes.size() || anotherSystem(classes.get(i).getSourceSystem())
          != anotherSystem(classes.get(from).getSourceSystem())) {
        pieces.add(ValueConstraints.part(List.of(), List.of(), List.of(), classes.subList(from, i),
            part.isIncludeInactive()));
        from = i;
      }
    }
    return pieces;
  }

  static boolean restricted(ValueConstraints constraints) {
    return list(constraints.getOntologies()).stream().anyMatch(c -> !c.getExclusions().isEmpty())
        || list(constraints.getValueSets()).stream().anyMatch(c -> !c.getExclusions().isEmpty());
  }

  static boolean pinned(ValueConstraints constraints) {
    return list(constraints.getClasses()).stream().anyMatch(c -> !(ConstraintReleases.of(c) instanceof org.metadatacenter.terms.store.ReleaseSelector.Latest))
        || list(constraints.getOntologies()).stream().anyMatch(c -> !(ConstraintReleases.of(c) instanceof org.metadatacenter.terms.store.ReleaseSelector.Latest))
        || list(constraints.getBranches()).stream().anyMatch(c -> !(ConstraintReleases.of(c) instanceof org.metadatacenter.terms.store.ReleaseSelector.Latest))
        || list(constraints.getValueSets()).stream().anyMatch(c -> !(ConstraintReleases.of(c) instanceof org.metadatacenter.terms.store.ReleaseSelector.Latest));
  }

  static boolean pinned(@Nullable String version) {
    return version != null && !version.isBlank() && !"latest".equalsIgnoreCase(version);
  }

  static PagedResults<SearchResult> page(List<OffsetPaging.PageSource<SearchResult>> sources, int page, int size)
      throws IOException {
    long start = (long) (page - 1) * size;
    int total = 0;
    List<SearchResult> result = new ArrayList<>();
    for (var source : sources) {
      var first = source.page(1, size);
      int count = first.requireTotalCount();
      long localOffset = Math.max(0, start - total);
      if (result.size() < size && localOffset < count) {
        int remaining = Math.min(size - result.size(), count - (int) localOffset);
        if (localOffset == 0 && first.getCollection().size() >= remaining)
          result.addAll(first.getCollection().subList(0, remaining));
        else
          result.addAll(OffsetPaging.fetch(new OffsetPaging.Request((int) localOffset, remaining), source).getCollection());
      }
      total = Math.addExact(total, count);
    }
    return new PagedResults<>(total, start + result.size() < total, result);
  }

  private static <T> List<T> list(@Nullable List<T> values) { return values == null ? List.of() : values; }
}
