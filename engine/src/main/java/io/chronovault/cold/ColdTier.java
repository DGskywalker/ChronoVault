package io.chronovault.cold;

import io.chronovault.db.Database;
import java.util.Map;

/** Cold tier: Parquet export of sealed partitions to S3-compatible storage. */
public final class ColdTier {
  private final Database db;

  private ColdTier(Database db) {
    this.db = db;
  }

  public static ColdTier of(Database db) {
    return db.extension("cold", () -> new ColdTier(db));
  }

  public Object export(String table, String partition) {
    throw new UnsupportedOperationException("cold tier not configured for " + db.dir + " " + table + " " + partition + Map.of());
  }
}
