package io.chronovault.nativelib;

import static org.junit.jupiter.api.Assertions.*;

import io.chronovault.integrity.Blake3;
import io.chronovault.o3.Sorter;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/** The C++ kernels must load under the build and agree bit-for-bit with the Java fallbacks. */
class NativeTest {
  @Test
  void libraryLoadsWhenConfigured() {
    // surefire passes -Dchronovault.native; a silent fallback would hide an arch/ABI mismatch
    if (System.getProperty("chronovault.native") != null) {
      assertTrue(Native.available(), "native library failed to load: " + Native.loadError());
    }
  }

  @Test
  void radixSortMatchesJava() {
    org.junit.jupiter.api.Assumptions.assumeTrue(Native.available());
    SplittableRandom r = new SplittableRandom(5);
    for (int n : new int[] {0, 1, 257, 10_000, 200_000}) {
      long[] k = new long[n];
      for (int i = 0; i < n; i++) {
        k[i] = r.nextInt(4) == 0 ? k[Math.max(0, i - 1)] : 1_709_251_200_000_000_000L + r.nextLong(1L << 40) * (r.nextBoolean() ? 1 : -1);
      }
      int[] a = Sorter.nativeSort(k, n);
      int[] b = Sorter.javaRadix(k, n);
      assertArrayEquals(b, a, "n=" + n);
      for (int i = 1; i < n; i++) {
        assertTrue(k[a[i - 1]] < k[a[i]] || (k[a[i - 1]] == k[a[i]] && a[i - 1] < a[i]), "stable order");
      }
    }
  }

  @Test
  void blake3MatchesJava() {
    org.junit.jupiter.api.Assumptions.assumeTrue(Native.available());
    SplittableRandom r = new SplittableRandom(9);
    for (int n : new int[] {0, 1, 63, 64, 65, 1023, 1024, 1025, 2048, 16_384, 100_000, 1 << 20}) {
      byte[] d = new byte[n];
      r.nextBytes(d);
      assertArrayEquals(Blake3.hash(d), Blake3.hashNative(d), "n=" + n);
    }
  }

  @Test
  void lowerBoundMatchesBinarySearch() {
    org.junit.jupiter.api.Assumptions.assumeTrue(Native.available());
    long[] a = new long[5000];
    for (int i = 0; i < a.length; i++) {
      a[i] = 100 + (i / 3) * 7L;
    }
    try (Arena ar = Arena.ofConfined()) {
      MemorySegment s = ar.allocate(a.length * 8L, 8);
      MemorySegment.copy(a, 0, s, ValueLayout.JAVA_LONG, 0, a.length);
      for (long v : new long[] {Long.MIN_VALUE, 0, 100, 101, 107, 5000, 11_746, 11_747, 20_000, Long.MAX_VALUE}) {
        int lo = 0;
        int hi = a.length;
        while (lo < hi) {
          int m = (lo + hi) >>> 1;
          if (a[m] < v) {
            lo = m + 1;
          } else {
            hi = m;
          }
        }
        assertEquals(lo, Native.lowerBound(s, a.length, v), "v=" + v);
      }
    }
    assertTrue(Arrays.stream(a).sorted().toArray().length == a.length);
  }
}
