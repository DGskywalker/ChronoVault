package io.chronovault.exec;

import java.util.Arrays;

/** Open-addressing hash map from fixed-arity long tuples to dense int ids. */
public final class LongTupleMap {
  private final int arity;
  private long[] keys;
  private int[] slots;
  private int size;
  private long[] store;

  public LongTupleMap(int arity) {
    this.arity = Math.max(arity, 1);
    slots = new int[1024];
    Arrays.fill(slots, -1);
    store = new long[1024 * this.arity];
  }

  public int size() {
    return size;
  }

  private static int mix(long h) {
    h ^= h >>> 33;
    h *= 0xff51afd7ed558ccdL;
    h ^= h >>> 33;
    return (int) h;
  }

  private int hash(long[] k, int off) {
    long h = 0x9E3779B97F4A7C15L;
    for (int i = 0; i < arity; i++) {
      h = h * 31 + k[off + i];
    }
    return mix(h);
  }

  /** Returns id for tuple k[off..off+arity), inserting if absent. */
  public int getOrAdd(long[] k, int off) {
    if (size * 2 >= slots.length) {
      grow();
    }
    int mask = slots.length - 1;
    int s = hash(k, off) & mask;
    while (true) {
      int id = slots[s];
      if (id < 0) {
        if ((size + 1) * arity > store.length) {
          store = Arrays.copyOf(store, store.length * 2);
        }
        System.arraycopy(k, off, store, size * arity, arity);
        slots[s] = size;
        return size++;
      }
      if (eq(id, k, off)) {
        return id;
      }
      s = (s + 1) & mask;
    }
  }

  public int get(long[] k, int off) {
    int mask = slots.length - 1;
    int s = hash(k, off) & mask;
    while (true) {
      int id = slots[s];
      if (id < 0) {
        return -1;
      }
      if (eq(id, k, off)) {
        return id;
      }
      s = (s + 1) & mask;
    }
  }

  private boolean eq(int id, long[] k, int off) {
    int b = id * arity;
    for (int i = 0; i < arity; i++) {
      if (store[b + i] != k[off + i]) {
        return false;
      }
    }
    return true;
  }

  public long key(int id, int part) {
    return store[id * arity + part];
  }

  private void grow() {
    int[] ns = new int[slots.length * 2];
    Arrays.fill(ns, -1);
    int mask = ns.length - 1;
    for (int id = 0; id < size; id++) {
      int s = hash(store, id * arity) & mask;
      while (ns[s] >= 0) {
        s = (s + 1) & mask;
      }
      ns[s] = id;
    }
    slots = ns;
  }
}
