package io.chronovault.bench;

import io.chronovault.exec.SimdKernels;
import io.chronovault.integrity.Blake3;
import io.chronovault.o3.Sorter;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

/** Kernel micro-benchmarks: Vector API vs scalar, native vs Java radix sort and BLAKE3. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class KernelBench {
  double[] vals = new double[4096];
  int[] sel = new int[4096];
  long[] keys;
  byte[] chunk16k = new byte[16 * 1024];
  byte[] buf1m = new byte[1 << 20];

  @Setup
  public void setup() {
    if (!io.chronovault.nativelib.Native.available()) {
      throw new IllegalStateException("native library not loaded: " + io.chronovault.nativelib.Native.loadError());
    }
    SplittableRandom r = new SplittableRandom(1);
    for (int i = 0; i < vals.length; i++) {
      vals[i] = r.nextDouble() * 100;
    }
    keys = new long[1_000_000];
    for (int i = 0; i < keys.length; i++) {
      keys[i] = Data.BASE + r.nextLong(86_400L * Data.SEC);
    }
    r.nextBytes(chunk16k);
    r.nextBytes(buf1m);
  }

  @Benchmark
  public double sumVector() {
    SimdKernels.enabled = true;
    double[] acc = new double[2];
    SimdKernels.sumCountDouble(vals, vals.length, acc);
    return acc[0];
  }

  @Benchmark
  public double sumScalar() {
    double s = 0;
    long c = 0;
    for (double v : vals) {
      if (!Double.isNaN(v)) {
        s += v;
        c++;
      }
    }
    return s + c;
  }

  @Benchmark
  public int filterVector() {
    SimdKernels.enabled = true;
    return SimdKernels.filterDouble(vals, vals.length, 4, 50.0, sel);
  }

  @Benchmark
  public int filterScalar() {
    int n = 0;
    for (int i = 0; i < vals.length; i++) {
      if (vals[i] > 50.0) {
        sel[n++] = i;
      }
    }
    return n;
  }

  @Benchmark
  @OutputTimeUnit(TimeUnit.MILLISECONDS)
  public int[] radixSortNative1M() {
    return Sorter.nativeSort(keys, keys.length);
  }

  @Benchmark
  @OutputTimeUnit(TimeUnit.MILLISECONDS)
  public int[] radixSortJava1M() {
    return Sorter.javaRadix(keys, keys.length);
  }

  @Benchmark
  public void blake3Java16k(Blackhole bh) {
    bh.consume(Blake3.hash(chunk16k));
  }

  @Benchmark
  public void blake3Native16k(Blackhole bh) {
    bh.consume(Blake3.hashNative(chunk16k));
  }

  @Benchmark
  public void blake3Java1M(Blackhole bh) {
    bh.consume(Blake3.hash(buf1m));
  }

  @Benchmark
  public void blake3Native1M(Blackhole bh) {
    bh.consume(Blake3.hashNative(buf1m));
  }
}
