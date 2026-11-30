package io.chronovault.o3;

import io.chronovault.nativelib.Native;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/** Stable sort of int64 keys returning the permutation (Java LSD radix or native C++). */
public final class Sorter {
  private Sorter() {}

  /** Returns perm such that keys[perm[i]] is ascending (stable). keys is not modified. */
  public static int[] sortPerm(long[] keys, int n, boolean preferNative) {
    if (preferNative && Native.available() && n > 256) {
      return nativeSort(keys, n);
    }
    return javaRadix(keys, n);
  }

  public static int[] nativeSort(long[] keys, int n) {
    try (Arena a = Arena.ofConfined()) {
      MemorySegment k = a.allocate((long) n * 8, 8);
      MemorySegment p = a.allocate((long) n * 4, 4);
      MemorySegment tk = a.allocate((long) n * 8, 8);
      MemorySegment tp = a.allocate((long) n * 4, 4);
      MemorySegment.copy(keys, 0, k, ValueLayout.JAVA_LONG, 0, n);
      for (int i = 0; i < n; i++) {
        p.setAtIndex(ValueLayout.JAVA_INT, i, i);
      }
      Native.radixSort(k, p, n, tk, tp);
      int[] out = new int[n];
      MemorySegment.copy(p, ValueLayout.JAVA_INT, 0, out, 0, n);
      return out;
    }
  }

  /** Pure Java port of the native LSD radix sort (8-bit digits, trivial passes skipped). */
  public static int[] javaRadix(long[] keysIn, int n) {
    int[] perm = new int[n];
    for (int i = 0; i < n; i++) {
      perm[i] = i;
    }
    if (n <= 1) {
      return perm;
    }
    if (n < 64) {
      // insertion sort (stable) for tiny inputs
      for (int i = 1; i < n; i++) {
        int p = perm[i];
        long k = keysIn[p];
        int j = i - 1;
        while (j >= 0 && keysIn[perm[j]] > k) {
          perm[j + 1] = perm[j];
          j--;
        }
        perm[j + 1] = p;
      }
      return perm;
    }
    long[] src = new long[n];
    long[] dst = new long[n];
    int[] srcP = perm;
    int[] dstP = new int[n];
    final long flip = 1L << 63;
    int[][] counts = new int[8][256];
    for (int i = 0; i < n; i++) {
      long k = keysIn[i] ^ flip;
      src[i] = k;
      for (int b = 0; b < 8; b++) {
        counts[b][(int) ((k >>> (b * 8)) & 0xFF)]++;
      }
    }
    for (int b = 0; b < 8; b++) {
      int[] c = counts[b];
      boolean trivial = false;
      for (int d = 0; d < 256; d++) {
        if (c[d] == n) {
          trivial = true;
          break;
        }
      }
      if (trivial) {
        continue;
      }
      int[] offs = new int[256];
      int sum = 0;
      for (int d = 0; d < 256; d++) {
        offs[d] = sum;
        sum += c[d];
      }
      int shift = b * 8;
      for (int i = 0; i < n; i++) {
        long k = src[i];
        int o = offs[(int) ((k >>> shift) & 0xFF)]++;
        dst[o] = k;
        dstP[o] = srcP[i];
      }
      long[] t = src;
      src = dst;
      dst = t;
      int[] tp = srcP;
      srcP = dstP;
      dstP = tp;
    }
    return srcP;
  }
}
