package io.chronovault.exec;

import java.util.List;

/** A growable columnar row store used by blocking operators. */
public final class Rows {
  public final List<OutCol> schema;
  public final Vec[] cols;
  public int size;

  public Rows(List<OutCol> schema) {
    this.schema = schema;
    cols = new Vec[schema.size()];
    for (int c = 0; c < cols.length; c++) {
      OutCol oc = schema.get(c);
      cols[c] = new Vec(oc.type(), 1024);
      cols[c].dict = oc.dict();
    }
  }

  public void ensure(int n) {
    for (Vec v : cols) {
      v.ensure(n);
    }
  }

  public void append(Batch b) {
    ensure(size + b.size);
    for (int c = 0; c < cols.length; c++) {
      Vec src = b.cols[c];
      Vec dst = cols[c];
      if (dst.dict == null && src.dict != null) {
        dst.dict = src.dict;
      }
      switch (dst.type) {
        case DOUBLE -> System.arraycopy(src.d, 0, dst.d, size, b.size);
        case STRING -> {
          if (src.type == DType.STRING) {
            System.arraycopy(src.o, 0, dst.o, size, b.size);
          } else {
            for (int i = 0; i < b.size; i++) {
              dst.o[size + i] = src.str(i);
            }
          }
        }
        default -> System.arraycopy(src.l, 0, dst.l, size, b.size);
      }
    }
    size += b.size;
  }

  public static Rows drain(Op op) {
    Rows r = new Rows(op.schema());
    Batch b;
    while ((b = op.next()) != null) {
      r.append(b);
    }
    return r;
  }

  /** Emits the rows at the given order as batches. */
  public static final class Emitter {
    final Rows rows;
    final int[] order;
    final int n;
    int pos;
    final Batch out;

    public Emitter(Rows rows, int[] order, int n) {
      this.rows = rows;
      this.order = order;
      this.n = n;
      Vec[] v = new Vec[rows.cols.length];
      for (int c = 0; c < v.length; c++) {
        v[c] = rows.cols[c].emptyLike(Batch.SIZE);
      }
      out = new Batch(v, 0);
    }

    public Batch next() {
      if (pos >= n) {
        return null;
      }
      int k = Math.min(Batch.SIZE, n - pos);
      for (int c = 0; c < rows.cols.length; c++) {
        Vec src = rows.cols[c];
        Vec dst = out.cols[c];
        dst.dict = src.dict;
        for (int i = 0; i < k; i++) {
          int r = order == null ? pos + i : order[pos + i];
          dst.copyFrom(src, r, i);
        }
      }
      out.size = k;
      pos += k;
      return out;
    }
  }
}
