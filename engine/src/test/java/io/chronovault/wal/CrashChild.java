package io.chronovault.wal;

import io.chronovault.core.ColumnDef;
import io.chronovault.core.ColumnType;
import io.chronovault.db.Database;
import io.chronovault.storage.ColumnBatch;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableConfig;
import java.nio.file.Path;
import java.util.List;

/** Child process for fault-injection tests: writes batches until the injected fault halts it. */
public final class CrashChild {
  public static void main(String[] args) {
    Path dir = Path.of(args[0]);
    int batches = Integer.parseInt(args[1]);
    try (Database db = Database.open(dir, false)) {
      Table t;
      if (!db.hasTable("t")) {
        TableConfig cfg = new TableConfig();
        cfg.keyColumns = List.of("id");
        t = db.createTable("t", List.of(new ColumnDef("id", ColumnType.LONG), new ColumnDef("v", ColumnType.DOUBLE)), cfg);
      } else {
        t = db.table("t");
      }
      long base = 1_709_251_200_000_000_000L; // 2024-03-01
      for (int k = 0; k < batches; k++) {
        ColumnBatch b = new ColumnBatch(t.schema, 100);
        for (int i = 0; i < 100; i++) {
          int r = b.newRow();
          b.set("id", r, (long) (k * 100 + i));
          b.set("v", r, (double) k);
          // odd batches are out-of-order (exercise merge path)
          long ts = k % 2 == 0 ? base + k * 1_000_000_000L + i * 1_000_000L : base + i * 1_000L + k;
          b.set("valid_ts", r, ts);
        }
        db.insert("t", b);
        System.out.println("committed " + k);
        System.out.flush();
      }
    }
  }
}
