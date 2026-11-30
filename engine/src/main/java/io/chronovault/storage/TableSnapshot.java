package io.chronovault.storage;

import java.util.List;

/** An immutable, published view of a table: partition versions and their committed row counts. */
public record TableSnapshot(long txn, long lastKf, List<PartRef> parts, String[][] symbols) {
  public record PartRef(Partition p, int rows) {}
}
