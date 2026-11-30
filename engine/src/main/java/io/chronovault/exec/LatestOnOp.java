package io.chronovault.exec;

import java.util.Arrays;
import java.util.List;

/** LATEST ON valid_ts PARTITION BY keys: the most recent row per key, emitted in time order. */
public final class LatestOnOp implements Op {
  private final Op child;
  private final Ev[] keys;
  private final int tsCol;
  private Rows.Emitter em;
  private final KeyEncoder[] enc;

  public LatestOnOp(Op child, Ev[] keys, int tsCol) {
    this.child = child;
    this.keys = keys;
    this.tsCol = tsCol;
    this.enc = new KeyEncoder[keys.length];
    for (int i = 0; i < keys.length; i++) {
      enc[i] = new KeyEncoder();
    }
  }

  @Override
  public List<OutCol> schema() {
    return child.schema();
  }

  @Override
  public boolean timeOrdered() {
    return true;
  }

  @Override
  public Batch next() {
    if (em == null) {
      Rows store = new Rows(child.schema());
      LongTupleMap map = new LongTupleMap(keys.length);
      long[] kb = new long[Batch.SIZE * Math.max(1, keys.length)];
      long[] col = new long[Batch.SIZE];
      long[] bestTs = new long[1024];
      Batch b;
      while ((b = child.next()) != null) {
        for (int k = 0; k < keys.length; k++) {
          Vec v = keys[k].eval(b);
          enc[k].encode(v, b.size, col);
          for (int i = 0; i < b.size; i++) {
            kb[i * keys.length + k] = col[i];
          }
        }
        Vec tsv = b.cols[tsCol];
        for (int i = 0; i < b.size; i++) {
          int before = map.size();
          int slot = keys.length == 0 ? 0 : map.getOrAdd(kb, i * keys.length);
          if (keys.length == 0 && store.size == 0) {
            before = 0;
            slot = 0;
          }
          boolean isNew = keys.length == 0 ? store.size == 0 : slot == before;
          if (isNew) {
            store.ensure(slot + 1);
            store.size = slot + 1;
            if (bestTs.length <= slot) {
              bestTs = Arrays.copyOf(bestTs, bestTs.length * 2);
            }
            bestTs[slot] = Long.MIN_VALUE;
          }
          long t = tsv.l[i];
          if (t >= bestTs[slot]) {
            bestTs[slot] = t;
            for (int c = 0; c < store.cols.length; c++) {
              Vec d = store.cols[c];
              Vec s = b.cols[c];
              if (d.dict == null) {
                d.dict = s.dict;
              }
              d.copyFrom(s, i, slot);
            }
          }
        }
      }
      Integer[] idx = new Integer[store.size];
      for (int i = 0; i < store.size; i++) {
        idx[i] = i;
      }
      long[] bt = bestTs;
      Arrays.sort(idx, (a, c) -> bt[a] != bt[c] ? Long.compare(bt[a], bt[c]) : Integer.compare(a, c));
      int[] order = new int[store.size];
      for (int i = 0; i < order.length; i++) {
        order[i] = idx[i];
      }
      em = new Rows.Emitter(store, order, store.size);
    }
    return em.next();
  }

  @Override
  public String describe() {
    return "LatestOn ts=" + child.schema().get(tsCol).name() + " partitionKeys=" + keys.length;
  }

  @Override
  public List<Op> children() {
    return List.of(child);
  }
}
