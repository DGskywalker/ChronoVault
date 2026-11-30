package io.chronovault.quality;

import static org.junit.jupiter.api.Assertions.*;

import io.chronovault.TestUtil;
import io.chronovault.bitemporal.ReasonCode;
import io.chronovault.bitemporal.WriteKind;
import io.chronovault.core.ColumnDef;
import io.chronovault.core.ColumnType;
import io.chronovault.core.Ts;
import io.chronovault.db.Database;
import io.chronovault.storage.ColumnBatch;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableConfig;
import io.chronovault.storage.TableReader;
import java.util.List;
import org.junit.jupiter.api.Test;

class QualityEngineTest {
  static final long D = Ts.parse("2024-03-01T14:00:00Z");

  @Test
  void flagsQuarantinesAndRepairs() {
    try (Database db = Database.open(TestUtil.tmp("q"), false)) {
      db.createTable("quotes", List.of(new ColumnDef("symbol", ColumnType.SYMBOL), new ColumnDef("bid", ColumnType.DOUBLE),
          new ColumnDef("ask", ColumnType.DOUBLE)), new TableConfig());
      TableConfig tc = new TableConfig();
      tc.keyColumns = List.of("symbol", "trade_id");
      db.createTable("trades", TestUtil.tradeCols(), tc);
      QualityEngine qq = QualityEngine.install(db, "quotes", """
          kind: quotes
          rules:
            crossed_quote: {action: quarantine}
            locked_quote: {action: accept_flagged}
            non_positive: {action: quarantine}
          """);
      QualityEngine qt = QualityEngine.install(db, "trades", """
          kind: trades
          quote_table: quotes
          rules:
            non_positive: {action: quarantine}
            trade_outside_nbbo: {bps: 20, action: accept_flagged}
            price_jump: {window: 32, z: 10, action: accept_flagged}
            future_ts: {max_ahead: 1d, action: quarantine}
            burst_duplicate: {window: 1ms, action: quarantine}
          """);
      Table q = db.table("quotes");
      ColumnBatch qb = new ColumnBatch(q.schema, 4);
      double[][] quotes = {{100, 100.1}, {100.2, 100.1}, {100, 100}, {-1, 100}};
      for (int i = 0; i < 4; i++) {
        int r = qb.newRow();
        qb.set("symbol", r, "X");
        qb.set("bid", r, quotes[i][0]);
        qb.set("ask", r, quotes[i][1]);
        qb.set("valid_ts", r, D + i);
      }
      QualityEngine.IngestResult ir = qq.ingest(qb, WriteKind.INSERT, ReasonCode.NONE, null);
      assertEquals(QualityEngine.Outcome.ACCEPT, ir.quality().outcome()[0]);
      assertEquals(QualityEngine.Outcome.QUARANTINE, ir.quality().outcome()[1]);
      assertEquals(QualityEngine.Outcome.ACCEPT_FLAGGED, ir.quality().outcome()[2]);
      assertEquals(QualityEngine.Outcome.QUARANTINE, ir.quality().outcome()[3]);
      assertEquals(2, ir.main().rows());
      assertEquals(2, ir.quarantine().rows());

      Table t = db.table("trades");
      ColumnBatch tb = new ColumnBatch(t.schema, 60);
      for (int i = 0; i < 60; i++) {
        int r = tb.newRow();
        tb.set("symbol", r, "X");
        tb.set("trade_id", r, (long) i);
        double px = 100.0 + (i % 5) * 0.001;
        if (i == 40) px = 150; // spike & outside NBBO
        if (i == 50) px = -3; // non-positive
        tb.set("price", r, px);
        tb.set("size", r, 1.0 + i);
        tb.set("valid_ts", r, D + 1000 + i * Ts.NS_PER_S);
      }
      int dup = tb.newRow(); // burst duplicate of row 59
      tb.set("symbol", dup, "X");
      tb.set("trade_id", dup, 999L);
      tb.set("price", dup, 100.0 + (59 % 5) * 0.001);
      tb.set("size", dup, 60.0);
      tb.set("valid_ts", dup, D + 1000 + 59 * Ts.NS_PER_S + 10);
      QualityEngine.IngestResult tr = qt.ingest(tb, WriteKind.INSERT, ReasonCode.NONE, null);
      int[] m = tr.quality().mask();
      assertNotEquals(0, m[40] & QualityEngine.PRICE_JUMP);
      assertNotEquals(0, m[40] & QualityEngine.OUTSIDE_NBBO);
      assertEquals(QualityEngine.Outcome.QUARANTINE, tr.quality().outcome()[50]);
      assertEquals(QualityEngine.Outcome.QUARANTINE, tr.quality().outcome()[60]);
      assertEquals(0, m[10]);
      assertEquals(2, tr.quality().quarantined());
      // repair the quarantined negative price back with a reason
      Table quar = db.table("trades__quarantine");
      int moved = qt.repair(qid -> true, ReasonCode.QUALITY_FIX, "verified with venue", true);
      assertEquals(2, moved);
      try (TableReader rd = t.reader()) {
        assertEquals(61, rd.parts().get(0).rows());
      }
      assertNotNull(quar);
      assertTrue(qt.counters.get("rows").get() >= 61);
    }
  }
}
