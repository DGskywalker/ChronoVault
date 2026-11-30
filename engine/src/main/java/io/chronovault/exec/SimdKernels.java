package io.chronovault.exec;

import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/** Vector API kernels (NULL-aware) for scans, filters and aggregates. */
public final class SimdKernels {
  static final VectorSpecies<Double> DS = DoubleVector.SPECIES_PREFERRED;
  static final VectorSpecies<Long> LS = LongVector.SPECIES_PREFERRED;
  public static volatile boolean enabled = true;

  private SimdKernels() {}

  /** {sum, count} of non-NaN values. */
  public static void sumCountDouble(double[] a, int n, double[] acc) {
    int i = 0;
    double s = 0;
    long c = 0;
    if (enabled) {
      DoubleVector vs = DoubleVector.zero(DS);
      DoubleVector vc = DoubleVector.zero(DS);
      DoubleVector one = DoubleVector.broadcast(DS, 1.0);
      int up = DS.loopBound(n);
      for (; i < up; i += DS.length()) {
        DoubleVector v = DoubleVector.fromArray(DS, a, i);
        VectorMask<Double> ok = v.compare(VectorOperators.EQ, v); // false for NaN
        vs = vs.add(v, ok);
        vc = vc.add(one, ok);
      }
      s = vs.reduceLanes(VectorOperators.ADD);
      c = (long) vc.reduceLanes(VectorOperators.ADD);
    }
    for (; i < n; i++) {
      if (a[i] == a[i]) {
        s += a[i];
        c++;
      }
    }
    acc[0] += s;
    acc[1] += c;
  }

  public static double minDouble(double[] a, int n, double cur) {
    int i = 0;
    double m = cur;
    if (enabled) {
      DoubleVector vm = DoubleVector.broadcast(DS, Double.POSITIVE_INFINITY);
      int up = DS.loopBound(n);
      for (; i < up; i += DS.length()) {
        DoubleVector v = DoubleVector.fromArray(DS, a, i);
        vm = vm.blend(vm.min(v), v.compare(VectorOperators.EQ, v));
      }
      double r = vm.reduceLanes(VectorOperators.MIN);
      if (r != Double.POSITIVE_INFINITY || hasPosInf(a, up)) {
        m = Double.isNaN(m) ? r : Math.min(m, r);
      }
    }
    for (; i < n; i++) {
      if (a[i] == a[i]) {
        m = Double.isNaN(m) ? a[i] : Math.min(m, a[i]);
      }
    }
    return m;
  }

  public static double maxDouble(double[] a, int n, double cur) {
    int i = 0;
    double m = cur;
    if (enabled) {
      DoubleVector vm = DoubleVector.broadcast(DS, Double.NEGATIVE_INFINITY);
      int up = DS.loopBound(n);
      for (; i < up; i += DS.length()) {
        DoubleVector v = DoubleVector.fromArray(DS, a, i);
        vm = vm.blend(vm.max(v), v.compare(VectorOperators.EQ, v));
      }
      double r = vm.reduceLanes(VectorOperators.MAX);
      if (r != Double.NEGATIVE_INFINITY || hasNegInf(a, up)) {
        m = Double.isNaN(m) ? r : Math.max(m, r);
      }
    }
    for (; i < n; i++) {
      if (a[i] == a[i]) {
        m = Double.isNaN(m) ? a[i] : Math.max(m, a[i]);
      }
    }
    return m;
  }

  private static boolean hasPosInf(double[] a, int n) {
    for (int i = 0; i < n; i++) {
      if (a[i] == Double.POSITIVE_INFINITY) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasNegInf(double[] a, int n) {
    for (int i = 0; i < n; i++) {
      if (a[i] == Double.NEGATIVE_INFINITY) {
        return true;
      }
    }
    return false;
  }

  /** {sum, count, min, max} of non-NULL (Long.MIN_VALUE) longs; min/max as long bits in acc. */
  public static void aggLong(long[] a, int n, long[] acc) {
    int i = 0;
    long s = 0;
    long c = 0;
    long mn = acc[2];
    long mx = acc[3];
    if (enabled) {
      LongVector vs = LongVector.zero(LS);
      LongVector vc = LongVector.zero(LS);
      LongVector vmn = LongVector.broadcast(LS, Long.MAX_VALUE);
      LongVector vmx = LongVector.broadcast(LS, Long.MIN_VALUE);
      LongVector one = LongVector.broadcast(LS, 1L);
      int up = LS.loopBound(n);
      for (; i < up; i += LS.length()) {
        LongVector v = LongVector.fromArray(LS, a, i);
        VectorMask<Long> ok = v.compare(VectorOperators.NE, Long.MIN_VALUE);
        vs = vs.add(v, ok);
        vc = vc.add(one, ok);
        vmn = vmn.blend(vmn.min(v), ok);
        vmx = vmx.blend(vmx.max(v), ok);
      }
      s = vs.reduceLanes(VectorOperators.ADD);
      long cc = vc.reduceLanes(VectorOperators.ADD);
      c = cc;
      if (cc > 0) {
        mn = Math.min(mn, vmn.reduceLanes(VectorOperators.MIN));
        mx = Math.max(mx, vmx.reduceLanes(VectorOperators.MAX));
      }
    }
    for (; i < n; i++) {
      long v = a[i];
      if (v != Long.MIN_VALUE) {
        s += v;
        c++;
        mn = Math.min(mn, v);
        mx = Math.max(mx, v);
      }
    }
    acc[0] += s;
    acc[1] += c;
    acc[2] = mn;
    acc[3] = mx;
  }

  /** Visibility mask for the knowledge filter: kf <= k && k < kt (op checked by caller). */
  public static int visible(long[] kf, long[] kt, byte[] op, int n, long k, int[] sel) {
    int m = 0;
    int i = 0;
    if (enabled) {
      int up = LS.loopBound(n);
      for (; i < up; i += LS.length()) {
        LongVector a = LongVector.fromArray(LS, kf, i);
        LongVector b = LongVector.fromArray(LS, kt, i);
        VectorMask<Long> ok = a.compare(VectorOperators.LE, k).and(b.compare(VectorOperators.GT, k));
        if (ok.allTrue()) {
          for (int j = 0; j < LS.length(); j++) {
            if (op[i + j] == 0) {
              sel[m++] = i + j;
            }
          }
        } else if (ok.anyTrue()) {
          for (int j = 0; j < LS.length(); j++) {
            if (ok.laneIsSet(j) && op[i + j] == 0) {
              sel[m++] = i + j;
            }
          }
        }
      }
    }
    for (; i < n; i++) {
      if (kf[i] <= k && k < kt[i] && op[i] == 0) {
        sel[m++] = i;
      }
    }
    return m;
  }

  /** Selection of rows where a[i] (op) c, NaN never selected. ops: 0 =,1 !=,2 <,3 <=,4 >,5 >= */
  public static int filterDouble(double[] a, int n, int op, double c, int[] sel) {
    VectorOperators.Comparison cmp = switch (op) {
      case 0 -> VectorOperators.EQ;
      case 1 -> VectorOperators.NE;
      case 2 -> VectorOperators.LT;
      case 3 -> VectorOperators.LE;
      case 4 -> VectorOperators.GT;
      default -> VectorOperators.GE;
    };
    int m = 0;
    int i = 0;
    if (enabled) {
      int up = DS.loopBound(n);
      for (; i < up; i += DS.length()) {
        DoubleVector v = DoubleVector.fromArray(DS, a, i);
        VectorMask<Double> ok = v.compare(cmp, c).and(v.compare(VectorOperators.EQ, v));
        long bits = ok.toLong();
        while (bits != 0) {
          int j = Long.numberOfTrailingZeros(bits);
          sel[m++] = i + j;
          bits &= bits - 1;
        }
      }
    }
    for (; i < n; i++) {
      double v = a[i];
      if (v == v && Ev.Cmp.test(new String[] {"=", "!=", "<", "<=", ">", ">="}[op], Double.compare(v, c))) {
        sel[m++] = i;
      }
    }
    return m;
  }

  public static int filterLong(long[] a, int n, int op, long c, int[] sel) {
    VectorOperators.Comparison cmp = switch (op) {
      case 0 -> VectorOperators.EQ;
      case 1 -> VectorOperators.NE;
      case 2 -> VectorOperators.LT;
      case 3 -> VectorOperators.LE;
      case 4 -> VectorOperators.GT;
      default -> VectorOperators.GE;
    };
    int m = 0;
    int i = 0;
    if (enabled) {
      int up = LS.loopBound(n);
      for (; i < up; i += LS.length()) {
        LongVector v = LongVector.fromArray(LS, a, i);
        VectorMask<Long> ok = v.compare(cmp, c).and(v.compare(VectorOperators.NE, Long.MIN_VALUE));
        long bits = ok.toLong();
        while (bits != 0) {
          int j = Long.numberOfTrailingZeros(bits);
          sel[m++] = i + j;
          bits &= bits - 1;
        }
      }
    }
    for (; i < n; i++) {
      long v = a[i];
      if (v != Long.MIN_VALUE && Ev.Cmp.test(new String[] {"=", "!=", "<", "<=", ">", ">="}[op], Long.compare(v, c))) {
        sel[m++] = i;
      }
    }
    return m;
  }
}
