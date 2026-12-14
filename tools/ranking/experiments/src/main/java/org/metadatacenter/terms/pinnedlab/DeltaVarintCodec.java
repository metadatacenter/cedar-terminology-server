package org.metadatacenter.terms.pinnedlab;

import java.util.Arrays;

/**
 * Compact delta-varint (unsigned LEB128) encoder/decoder and sorted-array set operations
 * for ascending SQLite {@code concept.id} posting lists. Zero boxed allocations on the read path.
 */
public final class DeltaVarintCodec {
  private DeltaVarintCodec() {}

  /** Streaming delta-varint writer used during single-pass index construction. */
  public static final class StreamWriter {
    private byte[] buf = new byte[32];
    private int size = 0;
    private long lastId = 0;
    private int count = 0;
    private boolean capped = false;

    public void add(long id, int maxCount) {
      count++;
      if (capped) return;
      if (count > maxCount) {
        capped = true;
        buf = null; // Free posting bytes immediately when high-frequency cutoff is crossed.
        size = 0;
        return;
      }
      long delta = count == 1 ? id : id - lastId;
      if (delta < 0) throw new IllegalArgumentException("Posting IDs must be strictly ascending: " + id + " after " + lastId);
      lastId = id;
      ensureCapacity(size + 10);
      while ((delta & ~0x7FL) != 0L) {
        buf[size++] = (byte) ((delta & 0x7FL) | 0x80L);
        delta >>>= 7;
      }
      buf[size++] = (byte) delta;
    }

    public int count() {
      return count;
    }

    public boolean capped() {
      return capped;
    }

    public byte[] toBytesOrNull() {
      return capped || buf == null ? null : Arrays.copyOf(buf, size);
    }

    private void ensureCapacity(int needed) {
      if (needed <= buf.length) return;
      int next = Math.max(needed, buf.length + (buf.length >>> 1) + 16);
      buf = Arrays.copyOf(buf, next);
    }
  }

  /** Decodes a delta-varint blob of {@code expectedCount} strictly ascending concept IDs. */
  public static long[] decode(byte[] blob, int expectedCount) {
    if (blob == null || expectedCount <= 0) return new long[0];
    long[] out = new long[expectedCount];
    int pos = 0;
    int idx = 0;
    long prev = 0;
    while (pos < blob.length && idx < expectedCount) {
      long delta = 0;
      int shift = 0;
      while (true) {
        int b = blob[pos++] & 0xFF;
        delta |= (long) (b & 0x7F) << shift;
        if ((b & 0x80) == 0) break;
        shift += 7;
      }
      prev = idx == 0 ? delta : prev + delta;
      out[idx++] = prev;
    }
    return idx == expectedCount ? out : Arrays.copyOf(out, idx);
  }

  /** Intersects two sorted ascending arrays; uses binary-search galloping when sizes are skewed. */
  public static long[] intersect(long[] a, long[] b) {
    if (a.length == 0 || b.length == 0) return new long[0];
    if (a.length > b.length) {
      long[] tmp = a;
      a = b;
      b = tmp;
    }
    long[] out = new long[a.length];
    int k = 0;
    if (b.length > a.length * 8) {
      int lo = 0;
      for (long target : a) {
        int pos = gallop(b, lo, b.length, target);
        if (pos < b.length && b[pos] == target) {
          out[k++] = target;
          lo = pos + 1;
        } else {
          lo = pos;
        }
        if (lo >= b.length) break;
      }
    } else {
      int i = 0, j = 0;
      while (i < a.length && j < b.length) {
        long va = a[i], vb = b[j];
        if (va == vb) {
          out[k++] = va;
          i++;
          j++;
        } else if (va < vb) {
          i++;
        } else {
          j++;
        }
      }
    }
    return Arrays.copyOf(out, k);
  }

  /** Unions two sorted ascending arrays without duplicates. */
  public static long[] union(long[] a, long[] b) {
    if (a.length == 0) return b;
    if (b.length == 0) return a;
    long[] out = new long[a.length + b.length];
    int i = 0, j = 0, k = 0;
    while (i < a.length && j < b.length) {
      long va = a[i], vb = b[j];
      if (va == vb) {
        out[k++] = va;
        i++;
        j++;
      } else if (va < vb) {
        out[k++] = va;
        i++;
      } else {
        out[k++] = vb;
        j++;
      }
    }
    while (i < a.length) out[k++] = a[i++];
    while (j < b.length) out[k++] = b[j++];
    return Arrays.copyOf(out, k);
  }

  private static int gallop(long[] arr, int lo, int hi, long target) {
    int step = 1;
    int pos = lo;
    while (pos < hi && arr[pos] < target) {
      lo = pos + 1;
      pos += step;
      step <<= 1;
    }
    int right = Math.min(pos + 1, hi);
    int left = lo;
    while (left < right) {
      int mid = (left + right) >>> 1;
      if (arr[mid] < target) left = mid + 1;
      else right = mid;
    }
    return left;
  }
}
