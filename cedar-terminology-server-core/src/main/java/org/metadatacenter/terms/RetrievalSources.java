package org.metadatacenter.terms;

import org.metadatacenter.cedar.terminology.validation.integratedsearch.ValueConstraints;
import org.metadatacenter.terms.customObjects.PagedResults;
import org.metadatacenter.terms.domainObjects.SearchResult;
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
