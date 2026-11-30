package io.chronovault.storage;

import io.chronovault.core.ColumnDef;
import io.chronovault.core.ColumnType;
import io.chronovault.core.Nulls;
import io.chronovault.core.Schema;
import io.chronovault.core.Ts;
import java.util.Arrays;

/**
 * Columnar on-heap batch used on the write path. Array per column: long[] (TIMESTAMP_NS, LONG),
 * double[] (DOUBLE), int[] (INT, resolved SYMBOL), byte[] (BOOLEAN, BYTE), String[] (VARCHAR, raw
 * SYMBOL).
 */
public final class ColumnBatch {
  public final Schema schema;
  public final Object[] cols;
  public int size;
  private int cap;

  public ColumnBatch(Schema schema, int cap) {
    this.schema = schema;
    this.cap = Math.max(cap, 4);
    this.cols = new Object[schema.size()];
    for (int i = 0; i < schema.size(); i++) {
      cols[i] = alloc(schema.get(i).type(), this.cap);
    }
  }

  private static Object alloc(ColumnType t, int n) {
    return switch (t) {
      case TIMESTAMP_NS, LONG -> new long[n];
      case DOUBLE -> new double[n];
      case INT -> new int[n];
      case BOOLEAN, BYTE -> new byte[n];
      case VARCHAR, SYMBOL -> new String[n];
    };
  }

  public void ensure(int n) {
    if (n <= cap) {
      return;
    }
    int c = cap;
    while (c < n) {
      c *= 2;
    }
    for (int i = 0; i < cols.length; i++) {
      Object a = cols[i];
      cols[i] =
          switch (a) {
            case long[] l -> Arrays.copyOf(l, c);
            case double[] d -> Arrays.copyOf(d, c);
            case int[] x -> Arrays.copyOf(x, c);
            case byte[] b -> Arrays.copyOf(b, c);
            case String[] s -> Arrays.copyOf(s, c);
            default -> throw new IllegalStateException();
          };
    }
    cap = c;
  }

  /** Starts a new row with all columns NULL; returns its index. */
  public int newRow() {
    ensure(size + 1);
    int r = size++;
    for (int i = 0; i < cols.length; i++) {
      setNull(i, r);
    }
    ((byte[]) cols[schema.op()])[r] = 0;
    ((int[]) cols[schema.quality()])[r] = 0;
    return r;
  }

  public void setNull(int c, int r) {
    switch (cols[c]) {
      case long[] l -> l[r] = Nulls.LONG;
      case double[] d -> d[r] = Double.NaN;
      case int[] x -> x[r] = schema.get(c).type() == ColumnType.SYMBOL ? Nulls.SYMBOL : Nulls.INT;
      case byte[] b -> b[r] = Nulls.BOOL;
      case String[] s -> s[r] = null;
      default -> throw new IllegalStateException();
    }
  }

  /** Sets a value from a Java object, converting as needed. */
  public void set(int c, int r, Object v) {
    if (v == null) {
      setNull(c, r);
      return;
    }
    ColumnType t = schema.get(c).type();
    switch (t) {
      case TIMESTAMP_NS -> ((long[]) cols[c])[r] = v instanceof String s ? Ts.parse(s) : toLong(v);
      case LONG -> ((long[]) cols[c])[r] = toLong(v);
      case DOUBLE -> ((double[]) cols[c])[r] = ((Number) v).doubleValue();
      case INT -> ((int[]) cols[c])[r] = (int) toLong(v);
      case BOOLEAN ->
          ((byte[]) cols[c])[r] =
              (byte) (v instanceof Boolean b ? (b ? 1 : 0) : (toLong(v) != 0 ? 1 : 0));
      case BYTE -> ((byte[]) cols[c])[r] = (byte) toLong(v);
      case VARCHAR, SYMBOL -> ((String[]) cols[c])[r] = v.toString();
    }
  }

  private static long toLong(Object v) {
    if (v instanceof Number n) {
      return n.longValue();
    }
    if (v instanceof Boolean b) {
      return b ? 1 : 0;
    }
    return Long.parseLong(v.toString());
  }

  public void set(String col, int r, Object v) {
    int c = schema.indexOf(col);
    if (c < 0) {
      throw new IllegalArgumentException("unknown column " + col);
    }
    set(c, r, v);
  }

  public Object get(int c, int r) {
    ColumnType t = schema.get(c).type();
    return switch (cols[c]) {
      case long[] l -> l[r] == Nulls.LONG ? null : l[r];
      case double[] d -> Double.isNaN(d[r]) ? null : d[r];
      case int[] x -> t == ColumnType.SYMBOL ? x[r] : (x[r] == Nulls.INT ? null : x[r]);
      case byte[] b ->
          t == ColumnType.BOOLEAN ? (b[r] == Nulls.BOOL ? null : b[r] == 1) : (Object) b[r];
      case String[] s -> s[r];
      default -> throw new IllegalStateException();
    };
  }

  public long[] longs(int c) {
    return (long[]) cols[c];
  }

  public double[] doubles(int c) {
    return (double[]) cols[c];
  }

  public int[] ints(int c) {
    return (int[]) cols[c];
  }

  public byte[] bytes(int c) {
    return (byte[]) cols[c];
  }

  public String[] strings(int c) {
    return (String[]) cols[c];
  }

  /** Copies row r of this batch into row dr of dst (same schema, same representation). */
  public void copyRow(int r, ColumnBatch dst, int dr) {
    for (int c = 0; c < cols.length; c++) {
      System.arraycopy(cols[c], r, dst.cols[c], dr, 1);
    }
  }

  /** A new batch containing the rows at the given indices (in that order). */
  public ColumnBatch select(int[] idx, int n) {
    ColumnBatch out = new ColumnBatch(schema, n);
    for (int c = 0; c < cols.length; c++) {
      out.cols[c] = gather(cols[c], idx, n, out.cap);
    }
    out.size = n;
    return out;
  }

  static Object gather(Object src, int[] idx, int n, int cap) {
    switch (src) {
      case long[] a -> {
        long[] d = new long[cap];
        for (int i = 0; i < n; i++) {
          d[i] = a[idx[i]];
        }
        return d;
      }
      case double[] a -> {
        double[] d = new double[cap];
        for (int i = 0; i < n; i++) {
          d[i] = a[idx[i]];
        }
        return d;
      }
      case int[] a -> {
        int[] d = new int[cap];
        for (int i = 0; i < n; i++) {
          d[i] = a[idx[i]];
        }
        return d;
      }
      case byte[] a -> {
        byte[] d = new byte[cap];
        for (int i = 0; i < n; i++) {
          d[i] = a[idx[i]];
        }
        return d;
      }
      case String[] a -> {
        String[] d = new String[cap];
        for (int i = 0; i < n; i++) {
          d[i] = a[idx[i]];
        }
        return d;
      }
      default -> throw new IllegalStateException();
    }
  }

  public static ColumnBatch of(Schema s) {
    return new ColumnBatch(s, 64);
  }

  public ColumnDef def(int c) {
    return schema.get(c);
  }
}
