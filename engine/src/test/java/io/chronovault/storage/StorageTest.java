package io.chronovault.storage;

import static org.junit.jupiter.api.Assertions.*;

import io.chronovault.TestUtil;
import io.chronovault.bitemporal.ReasonCode;
import io.chronovault.bitemporal.WriteKind;
import io.chronovault.core.Ts;
import io.chronovault.db.Database;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class StorageTest {
  static final long D = Ts.parse("2024-03-01T00:00:00Z");

  static ColumnBatch trades(Database db, long[] ts, long[] ids) {
    Table t = db.table("trades");
    ColumnBatch b = new ColumnBatch(t.schema, ts.length);
    for (int i = 0; i < ts.length; i++) {
      int r = b.newRow();
      b.set("symbol", r, i % 2 == 0 ? "BTC" : "ETH");
      b.set("trade_id", r, ids[i]);
      b.set("price", r, 100.0 + i);
      b.set("size", r, 1.0);
      b.set("side", r, i % 3 == 0 ? null : "buy");
      b.set("valid_ts", r, ts[i]);
    }
    return b;
  }

  @Test
  void inOrderO3AndReopen() {
    Path dir = TestUtil.tmp("st");
    TableConfig cfg = new TableConfig();
    cfg.keyColumns = List.of("symbol", "trade_id");
    try (Database db = Database.open(dir)) {
      db.createTable("trades", TestUtil.tradeCols(), cfg);
      db.insert("trades", trades(db, new long[] {D + 10, D + 20, D + 30}, new long[] {1, 2, 3}));
      Table.CommitResult r =
          db.insert("trades", trades(db, new long[] {D + 15, D + 5, D + Ts.NS_PER_DAY + 1}, new long[] {4, 5, 6}));
      assertEquals(2, r.o3Rows());
      Table t = db.table("trades");
      try (TableReader rd = t.reader()) {
        assertEquals(2, rd.parts().size());
        Partition p = rd.parts().get(0).p();
        assertEquals(5, rd.parts().get(0).rows());
        long prev = Long.MIN_VALUE;
        for (int i = 0; i < 5; i++) {
          assertTrue(p.ts(i) >= prev);
          prev = p.ts(i);
        }
        assertEquals(D + 5, p.ts(0));
        assertEquals(1, p.version);
        for (int i = 0; i < 5; i++) {
          if (p.getLong(1, i) == 1) {
            assertNull(p.getString(t.schema.indexOf("side"), i));
          }
          if (p.getLong(1, i) == 2) {
            assertEquals("buy", p.getString(t.schema.indexOf("side"), i));
          }
        }
      }
    }
    try (Database db = Database.open(dir)) {
      Table t = db.table("trades");
      try (TableReader rd = t.reader()) {
        assertEquals(5, rd.parts().get(0).rows());
        assertEquals(1, rd.parts().get(1).rows());
        String[] syms = rd.symbols(t.schema.indexOf("symbol"));
        assertEquals("BTC", syms[0]);
        assertEquals(3, rd.parts().get(0).p().index(0).count(0));
      }
    }
  }

  @Test
  void dedupDropsIdenticalReplays() {
    Path dir = TestUtil.tmp("dd");
    TableConfig cfg = new TableConfig();
    cfg.keyColumns = List.of("symbol", "trade_id");
    cfg.dedup = true;
    try (Database db = Database.open(dir)) {
      db.createTable("trades", TestUtil.tradeCols(), cfg);
      db.insert("trades", trades(db, new long[] {D + 10, D + 20}, new long[] {1, 2}));
      Table.CommitResult r = db.insert("trades", trades(db, new long[] {D + 10, D + 20}, new long[] {1, 2}));
      assertEquals(2, r.dropped());
      assertEquals(0, r.rows());
    }
  }

  @Test
  void correctionsAreLogged() {
    Path dir = TestUtil.tmp("cl");
    TableConfig cfg = new TableConfig();
    cfg.keyColumns = List.of("symbol", "trade_id");
    try (Database db = Database.open(dir)) {
      db.createTable("trades", TestUtil.tradeCols(), cfg);
      db.insert("trades", trades(db, new long[] {D + 10}, new long[] {1}));
      db.commit("trades", trades(db, new long[] {D + 10}, new long[] {1}), WriteKind.CORRECTION, ReasonCode.LATE_PRINT, "fix");
      assertThrows(IllegalArgumentException.class,
          () -> db.commit("trades", trades(db, new long[] {D}, new long[] {1}), WriteKind.CORRECTION, ReasonCode.NONE, null));
      Table cl = db.table(Database.CORRECTIONS_LOG);
      try (TableReader rd = cl.reader()) {
        assertEquals(1, rd.parts().get(0).rows());
      }
      assertTrue(db.commitLog().verify().isEmpty());
      assertTrue(db.commitLog().seq() >= 3);
    }
  }
}
