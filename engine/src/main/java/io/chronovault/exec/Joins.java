package io.chronovault.exec;

import io.chronovault.core.Ts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** ASOF JOIN (merge and keyed variants) and WINDOW JOIN. */
public final class Joins {
  private Joins() {}

  static List<OutCol> concat(List<OutCol> a, List<OutCol> b) {
    List<OutCol> out = new ArrayList<>(a);
    out.addAll(b);
    return out;
  }

  static void encodeKeys(Ev[] keys, KeyEncoder[] enc, Batch b, long[] kb, long[] col) {
    for (int k = 0; k < keys.length; k++) {
      Vec v = keys[k].eval(b);
      enc[k].encode(v, b.size, col);
      for (int i = 0; i < b.size; i++) {
        kb[i * keys.length + k] = col[i];
      }
    }
  }

  /** Per key, sorted (ts, row) of a materialised side. */
  static final class Index {
    final LongTupleMap map;
    long[][] ts = new long[64][];
    int[][] rows = new int[64][];
    int[] n = new int[64];

    Index(int arity) {
      map = new LongTupleMap(arity);
    }

    void add(long[] kb, int off, long t, int row) {
      int before = map.size();
      int s = map.getOrAdd(kb, off);
      if (s >= ts.length) {
        ts = Arrays.copyOf(ts, ts.length * 2);
        rows = Arrays.copyOf(rows, rows.length * 2);
        n = Arrays.copyOf(n, n.length * 2);
      }
      if (s == before) {
        ts[s] = new long[8];
        rows[s] = new int[8];
      }
      if (n[s] == ts[s].length) {
        ts[s] = Arrays.copyOf(ts[s], n[s] * 2);
        rows[s] = Arrays.copyOf(rows[s], n[s] * 2);
      }
      ts[s][n[s]] = t;
      rows[s][n[s]++] = row;
    }

    void sortAll() {
      for (int s = 0; s < map.size(); s++) {
        int m = n[s];
        boolean sorted = true;
        for (int i = 1; i < m; i++) {
          if (ts[s][i] < ts[s][i - 1]) {
            sorted = false;
            break;
          }
        }
        if (!sorted) {
          Integer[] idx = new Integer[m];
          for (int i = 0; i < m; i++) {
            idx[i] = i;
          }
          long[] t = ts[s];
          Arrays.sort(idx, (a, b) -> t[a] != t[b] ? Long.compare(t[a], t[b]) : Integer.compare(a, b));
          long[] nt = new long[m];
          int[] nr = new int[m];
          for (int i = 0; i < m; i++) {
            nt[i] = t[idx[i]];
            nr[i] = rows[s][idx[i]];
          }
          ts[s] = nt;
          rows[s] = nr;
        }
      }
    }

    /** Index (within slot) of last ts <= t, or -1. */
    int floor(int s, long t) {
      long[] a = ts[s];
      int lo = 0;
      int hi = n[s];
      while (lo < hi) {
        int mid = (lo + hi) >>> 1;
        if (a[mid] <= t) {
          lo = mid + 1;
        } else {
          hi = mid;
        }
      }
      return lo - 1;
    }

    int lower(int s, long t) {
      long[] a = ts[s];
      int lo = 0;
      int hi = n[s];
      while (lo < hi) {
        int mid = (lo + hi) >>> 1;
        if (a[mid] < t) {
          lo = mid + 1;
        } else {
          hi = mid;
        }
      }
      return lo;
    }
  }

  public static final class AsofJoinOp implements Op {
    final Op left;
    final Op right;
    final Ev[] lk;
    final Ev[] rk;
    final int lts;
    final int rts;
    final Long tol;
    public final boolean merge;
    final List<OutCol> schema;
    final KeyEncoder[] enc;
    Batch out;
    // keyed
    Rows rrows;
    Index idx;
    // merge state
    Rows last;
    long[] lastTs = new long[64];
    boolean[] has = new boolean[64];
    LongTupleMap lastMap;
    Batch rb;
    int rpos;
    long[] rkb;
    boolean rdone;

    public AsofJoinOp(Op left, Op right, Ev[] lk, Ev[] rk, int lts, int rts, Long tol, boolean merge) {
      this.left = left;
      this.right = right;
      this.lk = lk;
      this.rk = rk;
      this.lts = lts;
      this.rts = rts;
      this.tol = tol;
      this.merge = merge;
      this.schema = concat(left.schema(), right.schema());
      this.enc = new KeyEncoder[lk.length];
      for (int i = 0; i < lk.length; i++) {
        enc[i] = new KeyEncoder();
      }
    }

    @Override
    public List<OutCol> schema() {
      return schema;
    }

    @Override
    public boolean timeOrdered() {
      return left.timeOrdered();
    }

    private void initOut(Batch lb) {
      Vec[] v = new Vec[schema.size()];
      for (int c = 0; c < v.length; c++) {
        v[c] = new Vec(schema.get(c).type(), Batch.SIZE);
        v[c].dict = schema.get(c).dict();
      }
      out = new Batch(v, 0);
    }

    private boolean advanceRight() {
      while (rb == null || rpos >= rb.size) {
        if (rdone) {
          return false;
        }
        rb = right.next();
        rpos = 0;
        if (rb == null) {
          rdone = true;
          return false;
        }
        long[] col = new long[rb.size];
        rkb = new long[rb.size * Math.max(1, rk.length)];
        encodeKeys(rk, enc, rb, rkb, col);
      }
      return true;
    }

    @Override
    public Batch next() {
      Batch lb = left.next();
      if (lb == null) {
        return null;
      }
      if (out == null) {
        initOut(lb);
        if (merge) {
          last = new Rows(right.schema());
          lastMap = new LongTupleMap(Math.max(1, rk.length));
        } else {
          rrows = new Rows(right.schema());
          idx = new Index(Math.max(1, rk.length));
          Batch b;
          long[] col = new long[Batch.SIZE];
          long[] kb = new long[Batch.SIZE * Math.max(1, rk.length)];
          while ((b = right.next()) != null) {
            encodeKeys(rk, enc, b, kb, col);
            if (rk.length == 0) {
              Arrays.fill(kb, 0, b.size, 0);
            }
            for (int i = 0; i < b.size; i++) {
              idx.add(kb, i * Math.max(1, rk.length), b.cols[rts].l[i], rrows.size + i);
            }
            rrows.append(b);
          }
          idx.sortAll();
        }
      }
      int n = lb.size;
      int ar = Math.max(1, lk.length);
      long[] lkb = new long[n * ar];
      long[] col = new long[n];
      encodeKeys(lk, enc, lb, lkb, col);
      if (lk.length == 0) {
        Arrays.fill(lkb, 0, n, 0);
      }
      int nl = left.schema().size();
      for (int c = 0; c < nl; c++) {
        Vec s = lb.cols[c];
        Vec d = out.cols[c];
        d.dict = s.dict;
        for (int i = 0; i < n; i++) {
          d.copyFrom(s, i, i);
        }
      }
      long[] lt = lb.cols[lts].l;
      for (int i = 0; i < n; i++) {
        long t = lt[i];
        int srcRow = -1;
        Rows src;
        if (merge) {
          while (advanceRight() && rb.cols[rts].l[rpos] <= t) {
            int before = lastMap.size();
            int s = lastMap.getOrAdd(rk.length == 0 ? new long[] {0} : rkb, rk.length == 0 ? 0 : rpos * rk.length);
            if (s == before) {
              last.ensure(s + 1);
              last.size = s + 1;
              if (s >= lastTs.length) {
                lastTs = Arrays.copyOf(lastTs, lastTs.length * 2);
              }
            }
            for (int c = 0; c < last.cols.length; c++) {
              if (last.cols[c].dict == null) {
                last.cols[c].dict = rb.cols[c].dict;
              }
              last.cols[c].copyFrom(rb.cols[c], rpos, s);
            }
            lastTs[s] = rb.cols[rts].l[rpos];
            rpos++;
          }
          int s = lastMap.get(lkb, i * ar);
          if (s >= 0 && (tol == null || t - lastTs[s] <= tol)) {
            srcRow = s;
          }
          src = last;
        } else {
          int s = idx.map.get(lkb, i * ar);
          if (s >= 0) {
            int f = idx.floor(s, t);
            if (f >= 0 && (tol == null || t - idx.ts[s][f] <= tol)) {
              srcRow = idx.rows[s][f];
            }
          }
          src = rrows;
        }
        for (int c = 0; c < right.schema().size(); c++) {
          Vec d = out.cols[nl + c];
          if (srcRow < 0) {
            d.setNull(i);
          } else {
            if (d.dict == null) {
              d.dict = src.cols[c].dict;
            }
            d.copyFrom(src.cols[c], srcRow, i);
          }
        }
      }
      for (int c = 0; c < right.schema().size(); c++) {
        if (out.cols[nl + c].dict == null && out.cols[nl + c].type == DType.SYMBOL) {
          out.cols[nl + c].dict = new String[0];
        }
      }
      out.size = n;
      return out;
    }

    @Override
    public String describe() {
      return "AsofJoin algorithm=" + (merge ? "merge" : "keyed") + " keys=" + lk.length
          + (tol != null ? " tolerance=" + AggOp.fmt(tol) : "");
    }

    @Override
    public List<Op> children() {
      return List.of(left, right);
    }
  }

  /** For each left row, aggregates right rows with same key and ts in [t-lo, t+hi]. */
  public static final class WindowJoinOp implements Op {
    final Op left;
    final Op right;
    final Ev[] lk;
    final Ev[] rk;
    final int lts;
    final int rts;
    final long lo;
    final long hi;
    final String[] fns;
    final Ev[] args;
    final List<OutCol> schema;
    final KeyEncoder[] enc;
    Rows rrows;
    Index idx;
    double[][] prefix; // per agg, per slot prefix sums over sorted order
    long[][] cntPrefix;
    double[][][] vals;
    Batch out;

    public WindowJoinOp(Op left, Op right, Ev[] lk, Ev[] rk, int lts, int rts, long lo, long hi,
        String[] fns, Ev[] args, String[] names) {
      this.left = left;
      this.right = right;
      this.lk = lk;
      this.rk = rk;
      this.lts = lts;
      this.rts = rts;
      this.lo = lo;
      this.hi = hi;
      this.fns = fns;
      this.args = args;
      List<OutCol> s = new ArrayList<>(left.schema());
      for (int i = 0; i < fns.length; i++) {
        s.add(new OutCol(names[i], fns[i].equals("count") ? DType.LONG : DType.DOUBLE));
      }
      this.schema = s;
      this.enc = new KeyEncoder[lk.length];
      for (int i = 0; i < lk.length; i++) {
        enc[i] = new KeyEncoder();
      }
    }

    @Override
    public List<OutCol> schema() {
      return schema;
    }

    @Override
    public boolean timeOrdered() {
      return left.timeOrdered();
    }

    private void build() {
      int ar = Math.max(1, rk.length);
      idx = new Index(ar);
      List<double[]> argVals = new ArrayList<>();
      for (int a = 0; a < args.length; a++) {
        argVals.add(new double[1024]);
      }
      int total = 0;
      Batch b;
      long[] col = new long[Batch.SIZE];
      long[] kb = new long[Batch.SIZE * ar];
      while ((b = right.next()) != null) {
        encodeKeys(rk, enc, b, kb, col);
        if (rk.length == 0) {
          Arrays.fill(kb, 0, b.size, 0);
        }
        for (int a = 0; a < args.length; a++) {
          Vec v = args[a] == null ? null : args[a].eval(b);
          double[] d = argVals.get(a);
          if (d.length < total + b.size) {
            d = Arrays.copyOf(d, Math.max(d.length * 2, total + b.size));
            argVals.set(a, d);
          }
          for (int i = 0; i < b.size; i++) {
            d[total + i] = v == null ? 1.0 : v.num(i);
          }
        }
        for (int i = 0; i < b.size; i++) {
          idx.add(kb, i * ar, b.cols[rts].l[i], total + i);
        }
        total += b.size;
      }
      idx.sortAll();
      int slots = idx.map.size();
      vals = new double[args.length][slots][];
      prefix = new double[args.length * slots][];
      cntPrefix = new long[args.length * slots][];
      for (int a = 0; a < args.length; a++) {
        double[] d = argVals.get(a);
        for (int s = 0; s < slots; s++) {
          int m = idx.n[s];
          double[] v = new double[m];
          double[] p = new double[m + 1];
          long[] cp = new long[m + 1];
          for (int i = 0; i < m; i++) {
            v[i] = d[idx.rows[s][i]];
            boolean ok = !Double.isNaN(v[i]);
            p[i + 1] = p[i] + (ok ? v[i] : 0);
            cp[i + 1] = cp[i] + (ok ? 1 : 0);
          }
          vals[a][s] = v;
          prefix[a * slots + s] = p;
          cntPrefix[a * slots + s] = cp;
        }
      }
    }

    @Override
    public Batch next() {
      Batch lb = left.next();
      if (lb == null) {
        return null;
      }
      if (out == null) {
        build();
        Vec[] v = new Vec[schema.size()];
        for (int c = 0; c < v.length; c++) {
          v[c] = new Vec(schema.get(c).type(), Batch.SIZE);
          v[c].dict = schema.get(c).dict();
        }
        out = new Batch(v, 0);
      }
      int n = lb.size;
      int ar = Math.max(1, lk.length);
      long[] lkb = new long[n * ar];
      encodeKeys(lk, enc, lb, lkb, new long[n]);
      if (lk.length == 0) {
        Arrays.fill(lkb, 0, n, 0);
      }
      int nl = left.schema().size();
      for (int c = 0; c < nl; c++) {
        out.cols[c].dict = lb.cols[c].dict;
        for (int i = 0; i < n; i++) {
          out.cols[c].copyFrom(lb.cols[c], i, i);
        }
      }
      int slots = idx.map.size();
      for (int i = 0; i < n; i++) {
        long t = lb.cols[lts].l[i];
        int s = idx.map.get(lkb, i * ar);
        int a0 = -1;
        int a1 = -1;
        if (s >= 0) {
          a0 = idx.lower(s, t - lo);
          a1 = idx.floor(s, t + hi);
        }
        for (int a = 0; a < fns.length; a++) {
          Vec o = out.cols[nl + a];
          if (s < 0 || a1 < a0) {
            if (fns[a].equals("count")) {
              o.l[i] = 0;
            } else {
              o.setNull(i);
            }
            continue;
          }
          double[] p = prefix[a * slots + s];
          long[] cp = cntPrefix[a * slots + s];
          long cnt = cp[a1 + 1] - cp[a0];
          switch (fns[a]) {
            case "count" -> o.l[i] = args[a] == null ? (a1 - a0 + 1) : cnt;
            case "sum" -> o.d[i] = cnt == 0 ? Double.NaN : p[a1 + 1] - p[a0];
            case "avg" -> o.d[i] = cnt == 0 ? Double.NaN : (p[a1 + 1] - p[a0]) / cnt;
            case "min", "max" -> {
              double best = Double.NaN;
              double[] v = vals[a][s];
              for (int k = a0; k <= a1; k++) {
                if (!Double.isNaN(v[k])) {
                  best = Double.isNaN(best) ? v[k] : fns[a].equals("min") ? Math.min(best, v[k]) : Math.max(best, v[k]);
                }
              }
              o.d[i] = best;
            }
            default -> throw new IllegalStateException(fns[a]);
          }
        }
      }
      out.size = n;
      return out;
    }

    @Override
    public String describe() {
      return "WindowJoin range=[-" + AggOp.fmt(lo) + ", +" + AggOp.fmt(hi) + "] aggs=" + Arrays.toString(fns);
    }

    @Override
    public List<Op> children() {
      return List.of(left, right);
    }
  }

  static long unused() {
    return Ts.NS_PER_S;
  }
}
