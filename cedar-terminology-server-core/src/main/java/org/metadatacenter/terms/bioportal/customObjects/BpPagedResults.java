package org.metadatacenter.terms.bioportal.customObjects;


import java.util.List;
import org.jspecify.annotations.Nullable;

public class BpPagedResults<T>
{

  private @Nullable Integer page;
  private @Nullable Integer pageCount;
  private @Nullable Integer totalCount;
  private @Nullable Integer prevPage;
  private @Nullable Integer nextPage;
  private @Nullable List<T> collection;

  public BpPagedResults() {}

  public BpPagedResults(Integer page, Integer pageCount, Integer totalCount, @Nullable Integer prevPage, @Nullable Integer nextPage, List<T> collection)
  {
    this.page = page;
    this.pageCount = pageCount;
    this.totalCount = totalCount;
    this.prevPage = prevPage;
    this.nextPage = nextPage;
    this.collection = collection;
  }

  public @Nullable Integer getPage()
  {
    return page;
  }

  public @Nullable Integer getPageCount()
  {
    return pageCount;
  }

  /** The number of results BioPortal holds. BioPortal sends one with every page; a page without one counts none. */
  public int getTotalCount() { return totalCount == null ? 0 : totalCount; }

  public @Nullable Integer getPrevPage()
  {
    return prevPage;
  }

  public @Nullable Integer getNextPage()
  {
    return nextPage;
  }

  /** The page's results; a page that carries none is empty. */
  public List<T> getCollection()
  {
    return collection == null ? List.of() : collection;
  }

  public void setCollection(List<T> collection)
  {
    this.collection = collection;
  }
}
