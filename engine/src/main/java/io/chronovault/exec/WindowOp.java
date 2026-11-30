package io.chronovault.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Window functions: lag, lead, row_number, rank, dense_rank and framed aggregates. */
public final class WindowOp implements Op {
  public record WinFn(String fn, Ev arg, long offset, Ev deflt, Ev[] partition, Ev[] order,
      boolean[] desc, String frame, Long preceding, boolean explicitFrame, String name) {}

  private final Op child;
  private final WinFn[] fns;
  private final List<OutCol> schema;
  private Rows.Emitter em;

  public WindowOp(Op child, WinFn[] fns) {
    this.child = child;
    this.fns = fns;
    List<OutCol> s = new ArrayList<>(child.schema());
    for (WinFn f : fns) {
      s.add(new OutCol(f.name(), outType(f)));
    }
    this.schema = s;
  }

  static DType outType(WinFn f) {
    return switch (f.fn()) {
      case "row_number", "rank", "dense_rank", "count" -> DType.LONG;
      case "lag", "lead", "first_value", "last_value", "min", "max" ->
          f.arg().type == DType.SYMBOL ? DType.STRING : f.arg().type;
      case "sum" -> f.arg().type == DType.DOUBLE ? DType.DOUBLE : DType.LONG;
      default -> DType.DOUBLE;
    };
  }

  @Override
  public List<OutCol> schema() {
    return schema;
  }

  @Override
  public boolean timeOrdered() {
    return child.timeOrdered();
  }

  @Override
  public Batch next() {
    if (em == null) {
      compute();
    }
    return em.next();
  }

  private void compute() {
    List<OutCol> extra = new ArrayList<>();
    // materialise child columns plus evaluated arg/partition/order vectors per fn
    Rows base = new Rows(child.schema());
    List<List<Rows>> aux = new ArrayList<>();
    List<Ev[]> auxEvs = new ArrayList<>();
    for (WinFn f : fns) {
      List<Ev> evs = new ArrayList<>();
      evs.add(f.arg());
      evs.add(f.deflt());
      evs.addAll(Arrays.asList(f.partition()));
      evs.addAll(Arrays.asList(f.order()));
      Ev[] arr = evs.toArray(new Ev[0]);
      auxEvs.add(arr);
      List<Rows> rs = new ArrayList<>();
      for (Ev e : arr) {
        rs.add(e == null ? null : new Rows(List.of(new OutCol("x", e.type == DType.SYMBOL ? DType.STRING : e.type))));
      }
      aux.add(rs);
    }
    Batch b;
    while ((b = child.next()) != null) {
      base.append(b);
      for (int fi = 0; fi < fns.length; fi++) {
        Ev[] arr = auxEvs.get(fi);
        for (int k = 0; k < arr.length; k++) {
          if (arr[k] == null) {
            continue;
          }
          Vec v = arr[k].eval(b);
          Rows r = aux.get(fi).get(k);
          r.ensure(r.size + b.size);
          Vec d = r.cols[0];
          for (int i = 0; i < b.size; i++) {
            if (v.isNull(i)) {
              d.setNull(r.size + i);
            } else if (d.type == DType.STRING) {
              d.o[r.size + i] = v.str(i);
            } else {
              d.copyFrom(v, i, r.size + i);
            }
          }
          r.size += b.size;
        }
      }
    }
    int n = base.size;
    Rows out = new Rows(schema);
    out.ensure(n);
    for (int c = 0; c < base.cols.length; c++) {
      out.cols[c] = base.cols[c];
    }
    for (int fi = 0; fi < fns.length; fi++) {
      WinFn f = fns[fi];
      List<Rows> rs = aux.get(fi);
      Vec arg = rs.get(0) == null ? null : rs.get(0).cols[0];
      Vec def = rs.get(1) == null ? null : rs.get(1).cols[0];
      int np = f.partition().length;
      int no = f.order().length;
      Vec[] pv = new Vec[np];
      Vec[] ov = new Vec[no];
      for (int k = 0; k < np; k++) {
        pv[k] = rs.get(2 + k).cols[0];
      }
      for (int k = 0; k < no; k++) {
        ov[k] = rs.get(2 + np + k).cols[0];
      }
      Integer[] idx = new Integer[n];
      for (int i = 0; i < n; i++) {
        idx[i] = i;
      }
      Arrays.sort(idx, (a, c) -> {
        for (Vec v : pv) {
          int r = cmpNullsLast(v, a, c, false);
          if (r != 0) {
            return r;
          }
        }
        for (int k = 0; k < no; k++) {
          int r = cmpNullsLast(ov[k], a, c, f.desc()[k]);
          if (r != 0) {
            return r;
          }
        }
        return Integer.compare(a, c);
      });
      Vec res = out.cols[base.cols.length + fi];
      int start = 0;
      while (start < n) {
        int end = start + 1;
        while (end < n && samePartition(pv, idx[start], idx[end])) {
          end++;
        }
        computePartition(f, idx, start, end, arg, def, ov, res);
        start = end;
      }
    }
    out.size = n;
    em = new Rows.Emitter(out, null, n);
    extra.clear();
  }

  static int cmpNullsLast(Vec v, int a, int b, boolean desc) {
    boolean na = v.isNull(a);
    boolean nb = v.isNull(b);
    if (na || nb) {
      return na == nb ? 0 : (na ? 1 : -1);
    }
    int c = BasicOps.SortOp.cmp(v, a, b);
    return desc ? -c : c;
  }

  static boolean samePartition(Vec[] pv, int a, int b) {
    for (Vec v : pv) {
      if (v.isNull(a) != v.isNull(b)) {
        return false;
      }
      if (!v.isNull(a) && BasicOps.SortOp.cmp(v, a, b) != 0) {
        return false;
      }
    }
    return true;
  }

  static boolean peers(Vec[] ov, int a, int b) {
    return samePartition(ov, a, b);
  }

  private void computePartition(WinFn f, Integer[] idx, int s, int e, Vec arg, Vec def, Vec[] ov, Vec res) {
    String fn = f.fn();
    switch (fn) {
      case "row_number" -> {
        for (int i = s; i < e; i++) {
          res.l[idx[i]] = i - s + 1;
        }
      }
      case "rank", "dense_rank" -> {
        long rank = 0;
        long dense = 0;
        for (int i = s; i < e; i++) {
          if (i == s || !peers(ov, idx[i - 1], idx[i])) {
            rank = i - s + 1;
            dense++;
          }
          res.l[idx[i]] = fn.equals("rank") ? rank : dense;
        }
      }
      case "lag", "lead" -> {
        long off = f.offset();
        for (int i = s; i < e; i++) {
          long j = fn.equals("lag") ? i - off : i + off;
          int row = idx[i];
          if (j < s || j >= e) {
            if (def == null || def.isNull(row)) {
              res.setNull(row);
            } else {
              Ev.CaseEv.put(res, row, def);
            }
          } else {
            int src = idx[(int) j];
            if (arg.isNull(src)) {
              res.setNull(row);
            } else {
              if (res.type != DType.DOUBLE && res.type != DType.STRING) {
                res.l[row] = arg.l[src];
              } else if (res.type == DType.DOUBLE) {
                res.d[row] = arg.num(src);
              } else {
                res.o[row] = arg.str(src);
              }
            }
          }
        }
      }
      default -> framedAggregate(f, idx, s, e, arg, ov, res);
    }
  }

  private void framedAggregate(WinFn f, Integer[] idx, int s, int e, Vec arg, Vec[] ov, Vec res) {
    String fn = f.fn();
    boolean ordered = ov.length > 0;
    for (int i = s; i < e; i++) {
      int lo;
      int hi;
      if (!ordered) {
        lo = s;
        hi = e - 1;
      } else if (!f.explicitFrame() || (f.frame().equals("RANGE") && f.preceding() == null)) {
        // RANGE UNBOUNDED PRECEDING .. CURRENT ROW, including peers
        lo = s;
        hi = i;
        while (hi + 1 < e && peers(ov, idx[i], idx[hi + 1])) {
          hi++;
        }
      } else if (f.frame().equals("ROWS")) {
        lo = f.preceding() == null ? s : (int) Math.max(s, i - f.preceding());
        hi = i;
      } else {
        // RANGE <interval> PRECEDING .. CURRENT ROW on a single numeric/timestamp order key
        Vec o = ov[0];
        double cur = o.num(idx[i]);
        double from = cur - f.preceding();
        lo = i;
        while (lo - 1 >= s && o.num(idx[lo - 1]) >= from) {
          lo--;
        }
        hi = i;
        while (hi + 1 < e && o.num(idx[hi + 1]) == cur) {
          hi++;
        }
      }
      long cnt = 0;
      double sum = 0;
      long lsum = 0;
      double best = Double.NaN;
      long lbest = Long.MIN_VALUE;
      boolean any = false;
      for (int k = lo; k <= hi; k++) {
        int r = idx[k];
        if (arg == null) {
          cnt++;
          continue;
        }
        if (arg.isNull(r)) {
          continue;
        }
        cnt++;
        double x = arg.num(r);
        sum += x;
        if (arg.type != DType.DOUBLE) {
          lsum += arg.l[r];
          if (fn.equals("min") && (!any || arg.l[r] < lbest)) {
            lbest = arg.l[r];
          }
          if (fn.equals("max") && (!any || arg.l[r] > lbest)) {
            lbest = arg.l[r];
          }
        }
        if (fn.equals("min")) {
          best = !any ? x : Math.min(best, x);
        } else if (fn.equals("max")) {
          best = !any ? x : Math.max(best, x);
        }
        any = true;
      }
      int row = idx[i];
      switch (fn) {
        case "count" -> res.l[row] = cnt;
        case "sum" -> {
          if (cnt == 0) {
            res.setNull(row);
          } else if (res.type == DType.DOUBLE) {
            res.d[row] = sum;
          } else {
            res.l[row] = lsum;
          }
        }
        case "avg" -> res.d[row] = cnt == 0 ? Double.NaN : sum / cnt;
        case "min", "max" -> {
          if (!any) {
            res.setNull(row);
          } else if (res.type == DType.DOUBLE) {
            res.d[row] = best;
          } else {
            res.l[row] = lbest;
          }
        }
        default -> throw new IllegalStateException("window function " + fn);
      }
    }
  }

  @Override
  public String describe() {
    List<String> s = new ArrayList<>();
    for (WinFn f : fns) {
      s.add(f.fn() + (f.explicitFrame() ? "[" + f.frame() + " " + f.preceding() + "]" : ""));
    }
    return "Window " + s;
  }

  @Override
  public List<Op> children() {
    return List.of(child);
  }
}
