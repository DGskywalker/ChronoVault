package io.chronovault.exec;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Encodes key values of any type to longs within a shared domain so that keys from different
 * tables (different symbol dictionaries) compare equal when their values are equal.
 */
public final class KeyEncoder {
  private final Map<String, Long> ids = new HashMap<>();
  private final java.util.ArrayList<String> rev = new java.util.ArrayList<>();
  private final Map<String[], long[]> dictMaps = new IdentityHashMap<>();
  public static final long NULL_KEY = Long.MIN_VALUE + 7;

  public long id(String s) {
    if (s == null) {
      return NULL_KEY;
    }
    Long v = ids.get(s);
    if (v == null) {
      v = (long) rev.size();
      ids.put(s, v);
      rev.add(s);
    }
    return v;
  }

  public String str(long id) {
    return id == NULL_KEY ? null : rev.get((int) id);
  }

  /** Encodes n values of v into out. */
  public void encode(Vec v, int n, long[] out) {
    switch (v.type) {
      case SYMBOL -> {
        long[] m = dictMaps.get(v.dict);
        if (m == null || m.length < v.dict.length) {
          m = new long[v.dict.length];
          for (int k = 0; k < v.dict.length; k++) {
            m[k] = id(v.dict[k]);
          }
          dictMaps.put(v.dict, m);
        }
        for (int i = 0; i < n; i++) {
          long c = v.l[i];
          out[i] = c < 0 ? NULL_KEY : m[(int) c];
        }
      }
      case STRING -> {
        for (int i = 0; i < n; i++) {
          out[i] = id((String) v.o[i]);
        }
      }
      case DOUBLE -> {
        for (int i = 0; i < n; i++) {
          double d = v.d[i];
          out[i] = Double.isNaN(d) ? NULL_KEY : Double.doubleToLongBits(d == 0.0 ? 0.0 : d);
        }
      }
      default -> {
        for (int i = 0; i < n; i++) {
          out[i] = v.l[i] == Long.MIN_VALUE ? NULL_KEY : v.l[i];
        }
      }
    }
  }
}
