package io.chronovault.exec;

import io.chronovault.core.Nulls;
import io.chronovault.core.Ts;
import java.util.Arrays;

/**
 * A typed column vector. long[] backs BOOL/LONG/TIMESTAMP/SYMBOL(codes, with dict); double[]
 * backs DOUBLE; Object[] backs STRING. NULL: Long.MIN_VALUE / NaN / null / code -1.
 */
public final class Vec {
  public final DType type;
  public long[] l;
  public double[] d;
  public Object[] o;
  public String[] dict;

  public Vec(DType type, int cap) {
    this.type = type;
    switch (type) {
      case DOUBLE -> d = new double[cap];
      case STRING -> o = new Object[cap];
      default -> l = new long[cap];
    }
  }

  public static Vec symbol(int cap, String[] dict) {
    Vec v = new Vec(DType.SYMBOL, cap);
    v.dict = dict;
    return v;
  }

  public int capacity() {
    return d != null ? d.length : o != null ? o.length : l.length;
  }

  public void ensure(int n) {
    if (n <= capacity()) {
      return;
    }
    int c = Math.max(n, capacity() * 2);
    if (d != null) {
      d = Arrays.copyOf(d, c);
    } else if (o != null) {
      o = Arrays.copyOf(o, c);
    } else {
      l = Arrays.copyOf(l, c);
    }
  }

  public boolean isNull(int i) {
    return switch (type) {
      case DOUBLE -> Double.isNaN(d[i]);
      case STRING -> o[i] == null;
      case SYMBOL -> l[i] < 0;
      default -> l[i] == Nulls.LONG;
    };
  }

  public void setNull(int i) {
    switch (type) {
      case DOUBLE -> d[i] = Double.NaN;
      case STRING -> o[i] = null;
      case SYMBOL -> l[i] = -1;
      default -> l[i] = Nulls.LONG;
    }
  }

  /** Boxed value for output (symbols decoded, booleans as Boolean). */
  public Object get(int i) {
    if (isNull(i)) {
      return null;
    }
    return switch (type) {
      case DOUBLE -> d[i];
      case STRING -> o[i];
      case SYMBOL -> dict[(int) l[i]];
      case BOOL -> l[i] != 0;
      case LONG, TIMESTAMP -> l[i];
    };
  }

  public String str(int i) {
    if (isNull(i)) {
      return null;
    }
    return switch (type) {
      case STRING -> (String) o[i];
      case SYMBOL -> dict[(int) l[i]];
      case TIMESTAMP -> Ts.format(l[i]);
      case DOUBLE -> Double.toString(d[i]);
      case BOOL -> l[i] != 0 ? "true" : "false";
      case LONG -> Long.toString(l[i]);
    };
  }

  public double num(int i) {
    return type == DType.DOUBLE ? d[i] : (l[i] == Nulls.LONG ? Double.NaN : (double) l[i]);
  }

  /** Copies element si of src into element di of this (same type; symbol dicts must match). */
  public void copyFrom(Vec src, int si, int di) {
    switch (type) {
      case DOUBLE -> d[di] = src.d[si];
      case STRING -> o[di] = src.type == DType.STRING ? src.o[si] : src.str(si);
      default -> l[di] = src.l[si];
    }
  }

  public Vec emptyLike(int cap) {
    Vec v = new Vec(type, cap);
    v.dict = dict;
    return v;
  }
}
