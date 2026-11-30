package io.chronovault.exec;

import io.chronovault.jit.CompiledFilter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Filter, project, sort, limit and values operators. */
public final class BasicOps {
  private BasicOps() {}

  static Batch compact(Batch in, int[] sel, int n, Batch out) {
    for (int c = 0; c < in.cols.length; c++) {
      Vec s = in.cols[c];
      Vec d = out.cols[c];
      d.dict = s.dict;
      switch (d.type) {
        case DOUBLE -> {
          for (int i = 0; i < n; i++) {
            d.d[i] = s.d[sel[i]];
          }
        }
        case STRING -> {
          for (int i = 0; i < n; i++) {
            d.o[i] = s.o[sel[i]];
          }
        }
        default -> {
          for (int i = 0; i < n; i++) {
            d.l[i] = s.l[sel[i]];
          }
        }
      }
    }
    out.size = n;
    return out;
  }

  static Batch newBatch(List<OutCol> schema) {
    Vec[] v = new Vec[schema.size()];
    for (int c = 0; c < v.length; c++) {
      v[c] = new Vec(schema.get(c).type(), Batch.SIZE);
      v[c].dict = schema.get(c).dict();
    }
    return new Batch(v, 0);
  }

  /** WHERE: interpreted, SIMD column-vs-constant, or JIT-compiled. */
  public static final class FilterOp implements Op {
    final Op child;
    final Ev pred;
    final CompiledFilter jit;
    final int simdCol;
    final int simdOp;
    final double simdConst;
    final String text;
    final int[] sel = new int[Batch.SIZE];
    Batch out;
    long[][] la;
    double[][] da;

    public FilterOp(Op child, Ev pred, CompiledFilter jit, int simdCol, int simdOp, double simdConst, String text) {
      this.child = child;
      this.pred = pred;
      this.jit = jit;
      this.simdCol = simdCol;
      this.simdOp = simdOp;
      this.simdConst = simdConst;
      this.text = text;
    }

    @Override
    public List<OutCol> schema() {
      return child.schema();
    }

    @Override
    public boolean timeOrdered() {
      return child.timeOrdered();
    }

    @Override
    public Batch next() {
      while (true) {
        Batch b = child.next();
        if (b == null) {
          return null;
        }
        if (out == null) {
          out = newBatch(child.schema());
          la = new long[b.cols.length][];
          da = new double[b.cols.length][];
        }
        int n;
        if (jit != null) {
          for (int c = 0; c < b.cols.length; c++) {
            la[c] = b.cols[c].l;
            da[c] = b.cols[c].d;
          }
          n = jit.filter(la, da, b.size, sel);
        } else if (simdCol >= 0) {
          Vec v = b.cols[simdCol];
          n = v.type == DType.DOUBLE
              ? SimdKernels.filterDouble(v.d, b.size, simdOp, simdConst, sel)
              : SimdKernels.filterLong(v.l, b.size, simdOp, (long) simdConst, sel);
        } else {
          long[] m = pred.eval(b).l;
          n = 0;
          for (int i = 0; i < b.size; i++) {
            if (m[i] == 1) {
              sel[n++] = i;
            }
          }
        }
        if (n == 0) {
          continue;
        }
        if (n == b.size) {
          return b;
        }
        return compact(b, sel, n, out);
      }
    }

    @Override
    public String describe() {
      return "Filter " + text + (jit != null ? " [JIT]" : simdCol >= 0 ? " [SIMD]" : " [interpreted]");
    }

    @Override
    public List<Op> children() {
      return List.of(child);
    }
  }

  public static final class ProjectOp implements Op {
    final Op child;
    final Ev[] exprs;
    final List<OutCol> schema;
    final Batch out;

    public ProjectOp(Op child, Ev[] exprs, List<OutCol> schema) {
      this.child = child;
      this.exprs = exprs;
      this.schema = schema;
      this.out = new Batch(new Vec[exprs.length], 0);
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
      Batch b = child.next();
      if (b == null) {
        return null;
      }
      for (int i = 0; i < exprs.length; i++) {
        out.cols[i] = exprs[i].eval(b);
      }
      out.size = b.size;
      return out;
    }

    @Override
    public String describe() {
      return "Project " + schema.stream().map(OutCol::name).toList();
    }

    @Override
    public List<Op> children() {
      return List.of(child);
    }
  }

  public record SortKey(int col, boolean desc, boolean nullsFirst) {}

  public static final class SortOp implements Op {
    final Op child;
    final List<SortKey> keys;
    Rows.Emitter em;
    final String text;

    public SortOp(Op child, List<SortKey> keys, String text) {
      this.child = child;
      this.keys = keys;
      this.text = text;
    }

    @Override
    public List<OutCol> schema() {
      return child.schema();
    }

    static int cmp(Vec v, int a, int b) {
      return switch (v.type) {
        case DOUBLE -> Double.compare(v.d[a], v.d[b]);
        case STRING -> ((String) v.o[a]).compareTo((String) v.o[b]);
        case SYMBOL -> v.dict[(int) v.l[a]].compareTo(v.dict[(int) v.l[b]]);
        default -> Long.compare(v.l[a], v.l[b]);
      };
    }

    public static Comparator<Integer> comparator(Rows r, List<SortKey> keys) {
      return (a, b) -> {
        for (SortKey k : keys) {
          Vec v = r.cols[k.col()];
          boolean na = v.isNull(a);
          boolean nb = v.isNull(b);
          int c;
          if (na || nb) {
            if (na && nb) {
              continue;
            }
            c = na ? (k.nullsFirst() ? -1 : 1) : (k.nullsFirst() ? 1 : -1);
            return c;
          }
          c = cmp(v, a, b);
          if (c != 0) {
            return k.desc() ? -c : c;
          }
        }
        return Integer.compare(a, b);
      };
    }

    @Override
    public Batch next() {
      if (em == null) {
        Rows r = Rows.drain(child);
        Integer[] idx = new Integer[r.size];
        for (int i = 0; i < r.size; i++) {
          idx[i] = i;
        }
        java.util.Arrays.sort(idx, comparator(r, keys));
        int[] order = new int[r.size];
        for (int i = 0; i < r.size; i++) {
          order[i] = idx[i];
        }
        em = new Rows.Emitter(r, order, r.size);
      }
      return em.next();
    }

    @Override
    public String describe() {
      return "Sort " + text;
    }

    @Override
    public List<Op> children() {
      return List.of(child);
    }
  }

  public static final class LimitOp implements Op {
    final Op child;
    final long limit;
    final long offset;
    long seen;
    long emitted;
    Rows.Emitter tail;
    Batch out;

    public LimitOp(Op child, long limit, long offset) {
      this.child = child;
      this.limit = limit;
      this.offset = offset;
    }

    @Override
    public List<OutCol> schema() {
      return child.schema();
    }

    @Override
    public boolean timeOrdered() {
      return child.timeOrdered();
    }

    @Override
    public Batch next() {
      if (limit < 0) {
        if (tail == null) {
          Rows r = Rows.drain(child);
          int n = (int) Math.min(-limit, r.size);
          int[] order = new int[n];
          for (int i = 0; i < n; i++) {
            order[i] = r.size - n + i;
          }
          tail = new Rows.Emitter(r, order, n);
        }
        return tail.next();
      }
      while (emitted < limit) {
        Batch b = child.next();
        if (b == null) {
          return null;
        }
        if (out == null) {
          out = newBatch(child.schema());
        }
        int from = (int) Math.max(0, Math.min(b.size, offset - seen));
        seen += b.size;
        int take = (int) Math.min(b.size - from, limit - emitted);
        if (take <= 0) {
          continue;
        }
        emitted += take;
        if (from == 0 && take == b.size) {
          return b;
        }
        int[] sel = new int[take];
        for (int i = 0; i < take; i++) {
          sel[i] = from + i;
        }
        return compact(b, sel, take, out);
      }
      return null;
    }

    @Override
    public String describe() {
      return "Limit " + limit + (offset > 0 ? " offset " + offset : "");
    }

    @Override
    public List<Op> children() {
      return List.of(child);
    }
  }

  /** SELECT without FROM: a single empty row. */
  public static final class ValuesOp implements Op {
    boolean done;

    @Override
    public List<OutCol> schema() {
      return new ArrayList<>();
    }

    @Override
    public Batch next() {
      if (done) {
        return null;
      }
      done = true;
      return new Batch(new Vec[0], 1);
    }

    @Override
    public String describe() {
      return "Values (1 row)";
    }

    @Override
    public List<Op> children() {
      return List.of();
    }
  }

  /** Materialised rows replayed as an operator. */
  public static final class RowsOp implements Op {
    final Rows rows;
    final Rows.Emitter em;
    final String text;

    public RowsOp(Rows rows, String text) {
      this.rows = rows;
      this.em = new Rows.Emitter(rows, null, rows.size);
      this.text = text;
    }

    @Override
    public List<OutCol> schema() {
      return rows.schema;
    }

    @Override
    public Batch next() {
      return em.next();
    }

    @Override
    public String describe() {
      return text;
    }

    @Override
    public List<Op> children() {
      return List.of();
    }
  }
}
