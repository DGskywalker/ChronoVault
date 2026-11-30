package io.chronovault.nativelib;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;

/** FFM downcalls into libchronovault (C++20). All methods fall back to Java if unavailable. */
public final class Native {
  private static final MethodHandle SORT;
  private static final MethodHandle BLAKE3;
  private static final MethodHandle LOWER_BOUND;
  private static final boolean AVAILABLE;
  private static final String LOAD_ERROR;

  static {
    MethodHandle s = null;
    MethodHandle b = null;
    MethodHandle lb = null;
    boolean ok = false;
    String err = null;
    try {
      Path lib = locate();
      if (lib == null) {
        err = "lib" + "chronovault not found (set -Dchronovault.native or CHRONOVAULT_NATIVE)";
      }
      if (lib != null && !"false".equals(System.getProperty("chronovault.native.enabled"))) {
        Linker linker = Linker.nativeLinker();
        SymbolLookup look = SymbolLookup.libraryLookup(lib, Arena.global());
        s =
            linker.downcallHandle(
                look.find("cv_radix_sort_i64_perm").orElseThrow(),
                FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS));
        b =
            linker.downcallHandle(
                look.find("cv_blake3").orElseThrow(),
                FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        lb =
            linker.downcallHandle(
                look.find("cv_ts_lower_bound").orElseThrow(),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.JAVA_LONG));
        ok = true;
      }
    } catch (Throwable t) {
      ok = false;
      err = t.toString();
    }
    LOAD_ERROR = err;
    SORT = s;
    BLAKE3 = b;
    LOWER_BOUND = lb;
    AVAILABLE = ok;
  }

  private Native() {}

  private static Path locate() {
    String name = System.mapLibraryName("chronovault");
    String[] dirs = {
      System.getProperty("chronovault.native"),
      System.getenv("CHRONOVAULT_NATIVE"),
      "native/build",
      "../native/build",
      "/opt/chronovault/native"
    };
    for (String d : dirs) {
      if (d == null) {
        continue;
      }
      Path p = Path.of(d).resolve(name);
      if (Files.exists(p)) {
        return p.toAbsolutePath();
      }
    }
    return null;
  }

  public static boolean available() {
    return AVAILABLE;
  }

  /** Why the native library is unavailable (null when loaded). */
  public static String loadError() {
    return LOAD_ERROR;
  }

  /** Stable sort of keys with permutation, both in native memory. */
  public static void radixSort(MemorySegment keys, MemorySegment perm, long n, MemorySegment tk, MemorySegment tp) {
    try {
      SORT.invokeExact(keys, perm, n, tk, tp);
    } catch (Throwable t) {
      throw new RuntimeException(t);
    }
  }

  public static void blake3(MemorySegment in, long len, MemorySegment out32) {
    try {
      BLAKE3.invokeExact(in, len, out32);
    } catch (Throwable t) {
      throw new RuntimeException(t);
    }
  }

  public static long lowerBound(MemorySegment arr, long n, long v) {
    try {
      return (long) LOWER_BOUND.invokeExact(arr, n, v);
    } catch (Throwable t) {
      throw new RuntimeException(t);
    }
  }
}
