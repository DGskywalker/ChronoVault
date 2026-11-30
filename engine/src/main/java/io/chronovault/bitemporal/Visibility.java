package io.chronovault.bitemporal;

import io.chronovault.storage.Partition;

/** The visibility predicate of docs/design/bitemporal.md. */
public final class Visibility {
  private Visibility() {}

  public static boolean visible(Partition p, int r, long k) {
    long kf = p.knownFrom(r);
    return kf <= k && k < p.knownTo(r) && p.getByte(p.schema.op(), r) == 0;
  }
}
