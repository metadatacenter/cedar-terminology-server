package org.metadatacenter.terms.customObjects;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.util.http.LinkHeaderUtil;
import org.metadatacenter.util.http.PagedListResponse;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A page of results in CEDAR's body paging envelope.
 *
 * <p>{@code totalCount} counts every result, not just this page's. {@code request},
 * {@code currentOffset} and {@code paging} are the envelope, filled by {@link #envelope}.
 * {@code countCapped} is present, and true, only when the results were read from a window that did
 * not hold them all: {@code totalCount} is then the number the window reached rather than the whole,
 * and there is no {@code last} link.
 *
 * <p>The sources behind the routes page by number, and {@link #hasNextPage} records whether the
 * source holds a page after this one. It is read when a page is assembled and is never serialized.
 */
public class PagedResults<T>
{

  private @Nullable Integer totalCount;
  private @Nullable List<T> collection;
  @JsonIgnore
  private boolean hasNextPage;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private @Nullable Boolean countCapped;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private PagedListResponse.@Nullable PageRequest request;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private @Nullable Long currentOffset;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private @Nullable Map<String, String> paging;

  public PagedResults() {}

  public PagedResults(@Nullable Integer totalCount, boolean hasNextPage, List<T> collection)
  {
    this.totalCount = totalCount;
    this.hasNextPage = hasNextPage;
    this.collection = collection;
  }

  /** Every result's count, or null where the source does not count its results. */
  public @Nullable Integer getTotalCount() {
    return totalCount;
  }

  /** Every result's count, from a source that counts them. */
  @JsonIgnore
  public int requireTotalCount() {
    Integer total = totalCount;
    if (total == null)
      throw new IllegalStateException("The source of this page does not count its results");
    return total;
  }

  public void setTotalCount(@Nullable Integer totalCount) {
    this.totalCount = totalCount;
  }

  /** Whether the source holds a page after this one. */
  @JsonIgnore
  public boolean hasNextPage() {
    return hasNextPage;
  }

  @JsonIgnore
  public void setHasNextPage(boolean hasNextPage) {
    this.hasNextPage = hasNextPage;
  }

  /** The page's results; a page Jackson read without them is empty. */
  public List<T> getCollection()
  {
    return collection == null ? List.of() : collection;
  }

  public void setCollection(List<T> collection)
  {
    this.collection = collection;
  }

  public @Nullable Boolean getCountCapped() {
    return countCapped;
  }

  public void setCountCapped(Boolean countCapped) {
    this.countCapped = countCapped;
  }

  public PagedListResponse.@Nullable PageRequest getRequest() {
    return request;
  }

  public @Nullable Long getCurrentOffset() {
    return currentOffset;
  }

  public @Nullable Map<String, String> getPaging() {
    return paging;
  }

  /**
   * Fills the envelope for the page served at {@code offset} with {@code limit}. Links are given only
   * when {@code requestUrl} is: a POST search has no URL to link to, and its client asks for the next
   * page by sending the offset.
   */
  public PagedResults<T> envelope(int limit, int offset, @Nullable String requestUrl) {
    this.request = new PagedListResponse.PageRequest(limit, offset);
    this.currentOffset = (long) offset;
    if (requestUrl != null && totalCount != null) {
      Map<String, String> links =
          LinkHeaderUtil.getPagingLinkHeaders(requestUrl, totalCount.longValue(), limit, offset);
      if (Boolean.TRUE.equals(countCapped)) {
        links.remove(HttpConstants.HEADER_LINK_TYPE_LAST);
      }
      this.paging = links;
    }
    return this;
  }
}
