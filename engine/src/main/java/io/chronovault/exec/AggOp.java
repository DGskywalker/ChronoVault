package io.chronovault.exec;

import io.chronovault.core.Nulls;
import io.chronovault.core.Ts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Hash aggregation (GROUP BY / DISTINCT / implicit QuestDB-style grouping) and SAMPLE BY with
 * FILL(NULL|PREV|LINEAR). Ungrouped numeric aggregates use Vector API kernels.
 */
public final class AggOp implements Op {
  public record AggSpec(String fn, Ev arg, Ev arg2, boolean distinct, String name) {}

  private final Op child;
  private final Ev[] keys;
  private final String[] keyNames;
  private final AggSpec[] aggs;
  private final long sampleBy; // 0 = none; else keys[0] is the bucket expression
  private final String fill;
  private final List<OutCol> schema = new ArrayList<>();
  private final KeyEncoder[] enc;
  private LongTupleMap map;
  private Rows.Emitter em;
  private final State[] st;
  private int groups;
  // key value store per group
  private final Vec[] keyVals;
  private final boolean simdOnly;

  /** Per-aggregate per-group state. */
  static final class State {
    long[] cnt = new long[16];
    long[] lsum = new long[16];
    double[] dsum = new double[16];
    double[] m2 = new double[16];
    long[] lmin = new long[16];
    long[] lmax = new long[16];
    double[] dmin = new double[16];
    double[] dmax = new double[16];
    Object[] omin = new Object[16];
    Object[] omax = new Object[16];
    Vec firstLast;
    boolean[] has = new boolean[16];
    List<Set<Long>> distinct;

    void ensure(int n) {
      if (n <= cnt.length) {
        return;
      }
      int c = Math.max(n, cnt.length * 2);
      cnt = Arrays.copyOf(cnt, c);
      lsum = Arrays.copyOf(lsum, c);
      dsum = Arrays.copyOf(dsum, c);
      m2 = Arrays.copyOf(m2, c);
      lmin = Arrays.copyOf(lmin, c);
      lmax = Arrays.copyOf(lmax, c);
      dmin = Arrays.copyOf(dmin, c);
      dmax = Arrays.copyOf(dmax, c);
      omin = Arrays.copyOf(omin, c);
      omax = Arrays.copyOf(omax, c);
      has = Arrays.copyOf(has, c);
      if (firstLast != null) {
        firstLast.ensure(c);
      }
    }
  }

  public AggOp(Op child, Ev[] keys, String[] keyNames, AggSpec[] aggs, long sampleBy, String fill) {
    this.child = child;
    this.keys = keys;
    this.keyNames = keyNames;
    this.aggs = aggs;
    this.sampleBy = sampleBy;
    this.fill = fill;
    this.enc = new KeyEncoder[keys.length];
    this.keyVals = new Vec[keys.length];
    for (int k = 0; k < keys.length; k++) {
      enc[k] = new KeyEncoder();
      DType t = keys[k].type;
      schema.add(new OutCol(keyNames[k], null, t, keys[k].dict));
      keyVals[k] = new Vec(t == DType.SYMBOL ? DType.STRING : t, 1024);
    }
    for (int k = 0; k < keys.length; k++) {
      if (keys[k].type == DType.SYMBOL) {
        schema.set(k, new OutCol(keyNames[k], null, DType.STRING, null));
      }
    }
    st = new State[aggs.length];
    boolean simd = keys.length == 0;
    for (int a = 0; a < aggs.length; a++) {
      AggSpec s = aggs[a];
      schema.add(new OutCol(s.name(), null, outType(s), null));
      st[a] = new State();
      if (s.fn().equals("first") || s.fn().equals("last")) {
        DType t = s.arg().type == DType.SYMBOL ? DType.STRING : s.arg().type;
        st[a].firstLast = new Vec(t, 16);
      }
      if (s.distinct() || s.fn().equals("count_distinct")) {
        st[a].distinct = new ArrayList<>();
      }
      simd &= !s.distinct() && (s.arg() == null || s.arg().type == DType.DOUBLE || s.arg().type == DType.LONG)
          && Set.of("sum", "avg", "min", "max", "count", "mean").contains(s.fn());
    }
    simdOnly = simd;
  }

  public static DType outType(AggSpec s) {
    return switch (s.fn()) {
      case "count", "count_distinct" -> DType.LONG;
      case "sum" -> s.arg().type == DType.DOUBLE ? DType.DOUBLE : DType.LONG;
      case "min", "max", "first", "last" -> s.arg().type == DType.SYMBOL ? DType.STRING : s.arg().type;
      default -> DType.DOUBLE;
    };
  }

  @Override
  public List<OutCol> schema() {
    return schema;
  }

  private int newGroup(Vec[] kv, int i) {
    int g = groups++;
    for (int k = 0; k < keys.length; k++) {
      keyVals[k].ensure(groups);
      Vec src = kv[k];
      if (src.isNull(i)) {
        keyVals[k].setNull(g);
      } else if (keyVals[k].type == DType.STRING) {
        keyVals[k].o[g] = src.str(i);
      } else {
        keyVals[k].copyFrom(src, i, g);
      }
    }
    for (int a = 0; a < aggs.length; a++) {
      State s = st[a];
      s.ensure(groups);
      s.lmin[g] = Long.MAX_VALUE;
      s.lmax[g] = Long.MIN_VALUE;
      s.dmin[g] = Double.NaN;
      s.dmax[g] = Double.NaN;
      if (s.firstLast != null) {
        s.firstLast.setNull(g);
      }
      if (s.distinct != null) {
        s.distinct.add(new HashSet<>());
      }
    }
    return g;
  }

  private void consume() {
    map = new LongTupleMap(keys.length);
    long[] kbuf = new long[Batch.SIZE * Math.max(1, keys.length)];
    long[] col = new long[Batch.SIZE];
    int[] gid = new int[Batch.SIZE];
    KeyEncoder distinctEnc = new KeyEncoder();
    if (keys.length == 0) {
      newGroup(new Vec[0], 0);
    }
    Batch b;
    while ((b = child.next()) != null) {
      int n = b.size;
      Vec[] kv = new Vec[keys.length];
      for (int k = 0; k < keys.length; k++) {
        kv[k] = keys[k].eval(b);
        if (k < keys.length - 1) {
          kv[k] = Functions.snapshot(kv[k], n);
        }
        enc[k].encode(kv[k], n, col);
        for (int i = 0; i < n; i++) {
          kbuf[i * keys.length + k] = col[i];
        }
      }
      if (keys.length == 0) {
        Arrays.fill(gid, 0, n, 0);
      } else {
        for (int i = 0; i < n; i++) {
          int before = map.size();
          int g = map.getOrAdd(kbuf, i * keys.length);
          if (g == before) {
            newGroup(kv, i);
          }
          gid[i] = g;
        }
      }
      for (int a = 0; a < aggs.length; a++) {
        update(aggs[a], st[a], b, gid, n, distinctEnc);
      }
    }
  }

  private void update(AggSpec s, State t, Batch b, int[] gid, int n, KeyEncoder de) {
    String fn = s.fn();
    if (fn.equals("count") && s.arg() == null) {
      for (int i = 0; i < n; i++) {
        t.cnt[gid[i]]++;
      }
      return;
    }
    Vec v = s.arg().eval(b);
    if (s.distinct() || fn.equals("count_distinct")) {
      long[] codes = new long[n];
      de.encode(v, n, codes);
      for (int i = 0; i < n; i++) {
        if (!v.isNull(i)) {
          t.distinct.get(gid[i]).add(codes[i]);
        }
      }
      return;
    }
    if (simdOnly) {
      // single group, dense vectors: Vector API reductions
      if (v.type == DType.DOUBLE) {
        double[] acc = {0, 0};
        SimdKernels.sumCountDouble(v.d, n, acc);
        t.dsum[0] += acc[0];
        t.cnt[0] += (long) acc[1];
        if (fn.equals("min")) {
          t.dmin[0] = SimdKernels.minDouble(v.d, n, t.dmin[0]);
        } else if (fn.equals("max")) {
          t.dmax[0] = SimdKernels.maxDouble(v.d, n, t.dmax[0]);
        }
      } else {
        long[] acc = {0, 0, t.lmin[0], t.lmax[0]};
        SimdKernels.aggLong(v.l, n, acc);
        t.lsum[0] += acc[0];
        t.dsum[0] += acc[0];
        t.cnt[0] += acc[1];
        t.lmin[0] = acc[2];
        t.lmax[0] = acc[3];
      }
      return;
    }
    switch (fn) {
      case "count" -> {
        for (int i = 0; i < n; i++) {
          if (!v.isNull(i)) {
            t.cnt[gid[i]]++;
          }
        }
      }
      case "sum", "avg", "mean" -> {
        for (int i = 0; i < n; i++) {
          if (v.isNull(i)) {
            continue;
          }
          int g = gid[i];
          t.cnt[g]++;
          if (v.type == DType.DOUBLE) {
            t.dsum[g] += v.d[i];
          } else {
            t.lsum[g] += v.l[i];
            t.dsum[g] += v.l[i];
          }
        }
      }
      case "min", "max" -> {
        boolean mn = fn.equals("min");
        for (int i = 0; i < n; i++) {
          if (v.isNull(i)) {
            continue;
          }
          int g = gid[i];
          t.cnt[g]++;
          switch (v.type) {
            case DOUBLE -> {
              double x = v.d[i];
              if (mn) {
                t.dmin[g] = Double.isNaN(t.dmin[g]) ? x : Math.min(t.dmin[g], x);
              } else {
                t.dmax[g] = Double.isNaN(t.dmax[g]) ? x : Math.max(t.dmax[g], x);
              }
            }
            case STRING, SYMBOL -> {
              String x = v.str(i);
              if (mn) {
                if (t.omin[g] == null || x.compareTo((String) t.omin[g]) < 0) {
                  t.omin[g] = x;
                }
              } else if (t.omax[g] == null || x.compareTo((String) t.omax[g]) > 0) {
                t.omax[g] = x;
              }
            }
            default -> {
              if (mn) {
                t.lmin[g] = Math.min(t.lmin[g], v.l[i]);
              } else {
                t.lmax[g] = Math.max(t.lmax[g], v.l[i]);
              }
            }
          }
        }
      }
      case "first", "last" -> {
        boolean first = fn.equals("first");
        for (int i = 0; i < n; i++) {
          int g = gid[i];
          if (first && t.has[g]) {
            continue;
          }
          t.has[g] = true;
          if (v.isNull(i)) {
            t.firstLast.setNull(g);
          } else if (t.firstLast.type == DType.STRING) {
            t.firstLast.o[g] = v.str(i);
          } else {
            t.firstLast.copyFrom(v, i, g);
          }
        }
      }
      case "stddev", "stddev_samp", "stddev_pop", "variance", "var_samp", "var_pop" -> {
        // Welford: dsum holds the running mean
        for (int i = 0; i < n; i++) {
          if (v.isNull(i)) {
            continue;
          }
          int g = gid[i];
          double x = v.num(i);
          t.cnt[g]++;
          double d = x - t.dsum[g];
          t.dsum[g] += d / t.cnt[g];
          t.m2[g] += d * (x - t.dsum[g]);
        }
      }
      case "vwap" -> {
        Vec w = s.arg2().eval(b);
        for (int i = 0; i < n; i++) {
          if (v.isNull(i) || w.isNull(i)) {
            continue;
          }
          int g = gid[i];
          double p = v.num(i);
          double q = w.num(i);
          t.dsum[g] += p * q;
          t.m2[g] += q;
          t.cnt[g]++;
        }
      }
      default -> throw new IllegalStateException("aggregate " + fn);
    }
  }

  private void result(AggSpec s, State t, int g, Vec out, int row) {
    String fn = s.fn();
    if (s.distinct() || fn.equals("count_distinct")) {
      Set<Long> set = t.distinct.get(g);
      if (fn.equals("count") || fn.equals("count_distinct")) {
        out.l[row] = set.size();
        return;
      }
      // sum/avg distinct
      double sum = 0;
      long ls = 0;
      for (long x : set) {
        if (s.arg().type == DType.DOUBLE) {
          sum += Double.longBitsToDouble(x);
        } else {
          ls += x;
          sum += x;
        }
      }
      if (set.isEmpty()) {
        out.setNull(row);
      } else if (fn.equals("sum")) {
        if (out.type == DType.DOUBLE) {
          out.d[row] = sum;
        } else {
          out.l[row] = ls;
        }
      } else {
        out.d[row] = sum / set.size();
      }
      return;
    }
    long c = t.cnt[g];
    switch (fn) {
      case "count" -> out.l[row] = c;
      case "sum" -> {
        if (c == 0) {
          out.setNull(row);
        } else if (out.type == DType.DOUBLE) {
          out.d[row] = t.dsum[g];
        } else {
          out.l[row] = t.lsum[g];
        }
      }
      case "avg", "mean" -> out.d[row] = c == 0 ? Double.NaN : t.dsum[g] / c;
      case "min", "max" -> {
        boolean mn = fn.equals("min");
        if (c == 0) {
          out.setNull(row);
          return;
        }
        switch (out.type) {
          case DOUBLE -> out.d[row] = mn ? t.dmin[g] : t.dmax[g];
          case STRING -> out.o[row] = mn ? t.omin[g] : t.omax[g];
          default -> out.l[row] = mn ? t.lmin[g] : t.lmax[g];
        }
      }
      case "first", "last" -> {
        if (!t.has[g] || t.firstLast.isNull(g)) {
          out.setNull(row);
        } else {
          out.copyFrom(t.firstLast, g, row);
        }
      }
      case "stddev", "stddev_samp" -> out.d[row] = c < 2 ? Double.NaN : Math.sqrt(t.m2[g] / (c - 1));
      case "stddev_pop" -> out.d[row] = c < 1 ? Double.NaN : Math.sqrt(t.m2[g] / c);
      case "variance", "var_samp" -> out.d[row] = c < 2 ? Double.NaN : t.m2[g] / (c - 1);
      case "var_pop" -> out.d[row] = c < 1 ? Double.NaN : t.m2[g] / c;
      case "vwap" -> out.d[row] = c == 0 || t.m2[g] == 0 ? Double.NaN : t.dsum[g] / t.m2[g];
      default -> throw new IllegalStateException(fn);
    }
  }

  private Rows materialise() {
    consume();
    Rows r = new Rows(schema);
    if (sampleBy <= 0 || fill == null || fill.equals("NONE") || groups == 0) {
      int[] order = null;
      if (sampleBy > 0) {
        Integer[] idx = new Integer[groups];
        for (int i = 0; i < groups; i++) {
          idx[i] = i;
        }
        Arrays.sort(idx, (a, b) -> {
          int c = Long.compare(keyVals[0].l[a], keyVals[0].l[b]);
          return c != 0 ? c : Integer.compare(a, b);
        });
        order = new int[groups];
        for (int i = 0; i < groups; i++) {
          order[i] = idx[i];
        }
      }
      r.ensure(groups);
      for (int i = 0; i < groups; i++) {
        int g = order == null ? i : order[i];
        emitGroup(r, g, i);
      }
      r.size = groups;
      return r;
    }
    // SAMPLE BY with FILL: per other-key series, synthesize missing buckets between global min/max
    long lo = Long.MAX_VALUE;
    long hi = Long.MIN_VALUE;
    Map<List<Object>, TreeMap<Long, Integer>> series = new LinkedHashMap<>();
    for (int g = 0; g < groups; g++) {
      long bucket = keyVals[0].l[g];
      lo = Math.min(lo, bucket);
      hi = Math.max(hi, bucket);
      List<Object> other = new ArrayList<>();
      for (int k = 1; k < keys.length; k++) {
        other.add(keyVals[k].get(g));
      }
      series.computeIfAbsent(other, x -> new TreeMap<>()).put(bucket, g);
    }
    // gather emitted rows as (bucket, seriesIndex, group or -1, fill source)
    List<long[]> rows = new ArrayList<>();
    int si = 0;
    for (Map.Entry<List<Object>, TreeMap<Long, Integer>> e : series.entrySet()) {
      TreeMap<Long, Integer> m = e.getValue();
      for (long bkt = lo; bkt <= hi; bkt += sampleBy) {
        Integer g = m.get(bkt);
        rows.add(new long[] {bkt, si, g == null ? -1 : g});
      }
      si++;
    }
    rows.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
    List<TreeMap<Long, Integer>> sl = new ArrayList<>(series.values());
    List<List<Object>> skeys = new ArrayList<>(series.keySet());
    r.ensure(rows.size());
    int row = 0;
    for (long[] x : rows) {
      long bkt = x[0];
      int g = (int) x[2];
      if (g >= 0) {
        emitGroup(r, g, row);
      } else {
        r.cols[0].l[row] = bkt;
        List<Object> other = skeys.get((int) x[1]);
        int anyG = sl.get((int) x[1]).firstEntry().getValue();
        for (int k = 1; k < keys.length; k++) {
          r.cols[k].copyFrom(keyVals[k], anyG, row);
        }
        TreeMap<Long, Integer> m = sl.get((int) x[1]);
        Map.Entry<Long, Integer> prev = m.lowerEntry(bkt);
        Map.Entry<Long, Integer> next = m.higherEntry(bkt);
        for (int a = 0; a < aggs.length; a++) {
          Vec out = r.cols[keys.length + a];
          switch (fill) {
            case "PREV" -> {
              if (prev == null) {
                out.setNull(row);
              } else {
                result(aggs[a], st[a], prev.getValue(), out, row);
              }
            }
            case "LINEAR" -> {
              if (prev == null || next == null || !out.type.numeric()) {
                out.setNull(row);
              } else {
                Vec tmp = new Vec(out.type, 2);
                result(aggs[a], st[a], prev.getValue(), tmp, 0);
                result(aggs[a], st[a], next.getValue(), tmp, 1);
                double y0 = tmp.num(0);
                double y1 = tmp.num(1);
                double f = (double) (bkt - prev.getKey()) / (next.getKey() - prev.getKey());
                double y = y0 + (y1 - y0) * f;
                if (out.type == DType.DOUBLE) {
                  out.d[row] = y;
                } else {
                  out.l[row] = Double.isNaN(y) ? Nulls.LONG : Math.round(y);
                }
              }
            }
            default -> {
              if (aggs[a].fn().equals("count")) {
                out.l[row] = 0;
              } else {
                out.setNull(row);
              }
              if (fill.equals("NULL") && aggs[a].fn().equals("count")) {
                out.setNull(row);
              }
            }
          }
        }
        if (other == null) {
          throw new IllegalStateException();
        }
      }
      row++;
    }
    r.size = rows.size();
    return r;
  }

  private void emitGroup(Rows r, int g, int row) {
    for (int k = 0; k < keys.length; k++) {
      r.cols[k].copyFrom(keyVals[k], g, row);
    }
    for (int a = 0; a < aggs.length; a++) {
      result(aggs[a], st[a], g, r.cols[keys.length + a], row);
    }
  }

  @Override
  public Batch next() {
    if (em == null) {
      Rows r = materialise();
      em = new Rows.Emitter(r, null, r.size);
    }
    return em.next();
  }

  @Override
  public String describe() {
    StringBuilder sb = new StringBuilder(sampleBy > 0 ? "SampleBy " + fmt(sampleBy) : "HashAggregate");
    if (fill != null) {
      sb.append(" FILL(").append(fill).append(")");
    }
    sb.append(" keys=").append(Arrays.toString(keyNames));
    List<String> a = new ArrayList<>();
    for (AggSpec s : aggs) {
      a.add(s.name());
    }
    sb.append(" aggs=").append(a);
    if (simdOnly && aggs.length > 0) {
      sb.append(" [SIMD]");
    }
    return sb.toString();
  }

  static String fmt(long ns) {
    if (ns % Ts.NS_PER_DAY == 0) {
      return ns / Ts.NS_PER_DAY + "d";
    }
    if (ns % (3600 * Ts.NS_PER_S) == 0) {
      return ns / (3600 * Ts.NS_PER_S) + "h";
    }
    if (ns % (60 * Ts.NS_PER_S) == 0) {
      return ns / (60 * Ts.NS_PER_S) + "m";
    }
    if (ns % Ts.NS_PER_S == 0) {
      return ns / Ts.NS_PER_S + "s";
    }
    return ns + "ns";
  }

  @Override
  public List<Op> children() {
    return List.of(child);
  }

  static Map<String, Object> unused() {
    return new HashMap<>();
  }
}
