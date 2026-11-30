package io.chronovault.storage;

import java.util.Arrays;

/** Per-partition symbol index: symbol id → sorted row ids. */
public final class BitmapIndex {
  private int[][] rows = new int[16][];
  private int[] counts = new int[16];

  public synchronized void add(int symbolId, int row) {
    if (symbolId < 0) {
      return;
    }
    if (symbolId >= rows.length) {
      int n = Math.max(rows.length * 2, symbolId + 1);
      rows = Arrays.copyOf(rows, n);
      counts = Arrays.copyOf(counts, n);
    }
    int[] r = rows[symbolId];
    if (r == null) {
      r = rows[symbolId] = new int[8];
    } else if (counts[symbolId] == r.length) {
      r = rows[symbolId] = Arrays.copyOf(r, r.length * 2);
    }
    r[counts[symbolId]++] = row;
  }

  /** Returns rows (sorted) with id < rowLimit; the array may be longer than count. */
  public synchronized int[] rows(int symbolId, int rowLimit, int[] countOut) {
    if (symbolId < 0 || symbolId >= rows.length || rows[symbolId] == null) {
      countOut[0] = 0;
      return new int[0];
    }
    int[] r = rows[symbolId];
    int c = counts[symbolId];
    int hi = Arrays.binarySearch(r, 0, c, rowLimit);
    countOut[0] = hi >= 0 ? hi : -hi - 1;
    return r;
  }

  public synchronized int count(int symbolId) {
    return symbolId >= 0 && symbolId < counts.length ? counts[symbolId] : 0;
  }
}
