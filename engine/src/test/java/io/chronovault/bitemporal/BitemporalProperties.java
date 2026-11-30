package io.chronovault.bitemporal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.chronovault.TestUtil;
import io.chronovault.core.Ts;
import io.chronovault.db.Database;
import io.chronovault.storage.ColumnBatch;
import io.chronovault.storage.Partition;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableConfig;
import io.chronovault.storage.TableReader;
import io.chronovault.storage.TableSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import net.jqwik.api.*;

/** AS OF KNOWLEDGE must equal a naive log-replay reference model for random histories. */
class BitemporalProperties {
  static final long D = Ts.parse("2024-03-01T00:00:00Z");

  record Op(int kind, int key, int day, int minute, int price) {} // kind 0 insert,1 correct,2 retract

  @Provide
  Arbitrary<List<List<Op>>> histories() {
    Arbitrary<Op> op =
        Combinators.combine(
                Arbitraries.integers().between(0, 2),
                Arbitraries.integers().between(0, 5),
                Arbitraries.integers().between(0, 2),
                Arbitraries.integers().between(0, 1439),
                Arbitraries.integers().between(1, 1000))
            .as(Op::new);
    return op.list().ofMinSize(1).ofMaxSize(6).list().ofMinSize(1).ofMaxSize(12);
  }

  /** Reference: replay ops with kf <= K; per key the last op wins; retraction hides it. */
  static Map<Integer, long[]> reference(List<long[]> log, long k) {
    Map<Integer, long[]> m = new TreeMap<>();
    for (long[] e : log) { // e = {kf, kind, key, ts, price}
      if (e[0] > k) {
        continue;
      }
      if (e[1] == 2) {
        m.remove((int) e[2]);
      } else {
        m.put((int) e[2], new long[] {e[3], e[4]});
      }
    }
    return m;
  }

  static Map<Integer, long[]> engine(Table t, long k) {
    Map<Integer, long[]> m = new TreeMap<>();
    try (TableReader rd = t.reader()) {
      for (TableSnapshot.PartRef pr : rd.parts()) {
        Partition p = pr.p();
        for (int r = 0; r < pr.rows(); r++) {
          if (Visibility.visible(p, r, k)) {
            int key = (int) p.getLong(1, r);
            long[] prev = m.put(key, new long[] {p.ts(r), Math.round(p.getDouble(2, r))});
            if (prev != null) {
              throw new AssertionError("two visible versions for key " + key);
            }
          }
        }
      }
    }
    return m;
  }

  @Property(tries = 60)
  void asOfKnowledgeMatchesReference(@ForAll("histories") List<List<Op>> batches) {
    AtomicLong now = new AtomicLong(1_000_000);
    TableConfig cfg = new TableConfig();
    cfg.keyColumns = List.of("symbol", "trade_id");
    try (Database db = Database.open(TestUtil.tmp("bt"), false)) {
      db.clock().setSource(() -> now.addAndGet(1000));
      Table t = db.createTable("trades", TestUtil.tradeCols(), cfg);
      List<long[]> log = new ArrayList<>();
      TreeSet<Long> commits = new TreeSet<>();
      for (List<Op> batch : batches) {
        // a batch has one kind (corrections and retractions are separate batches)
        int kind = batch.get(0).kind();
        ColumnBatch b = new ColumnBatch(t.schema, batch.size());
        List<long[]> pending = new ArrayList<>();
        for (Op o : batch) {
          int r = b.newRow();
          b.set("symbol", r, "S");
          b.set("trade_id", r, (long) o.key());
          long ts = D + o.day() * Ts.NS_PER_DAY + o.minute() * 60 * Ts.NS_PER_S;
          if (kind != 2) {
            b.set("price", r, (double) o.price());
            b.set("valid_ts", r, ts);
          }
          pending.add(new long[] {0, kind, o.key(), ts, o.price()});
        }
        WriteKind wk = kind == 0 ? WriteKind.INSERT : kind == 1 ? WriteKind.CORRECTION : WriteKind.RETRACTION;
        Table.CommitResult cr =
            db.commit("trades", b, wk, kind == 0 ? ReasonCode.NONE : ReasonCode.VENDOR_RESTATEMENT, "p");
        commits.add(cr.knownFrom());
        for (long[] e : pending) {
          e[0] = cr.knownFrom();
          log.add(e);
        }
      }
      List<Long> ks = new ArrayList<>();
      ks.add(0L);
      for (long c : commits) {
        ks.add(c);
        ks.add(c + 1);
        ks.add(c - 1);
      }
      ks.add(Long.MAX_VALUE - 1);
      for (long k : ks) {
        assertMaps(reference(log, k), engine(t, k), "K=" + k);
      }
    }
  }

  static void assertMaps(Map<Integer, long[]> a, Map<Integer, long[]> b, String msg) {
    assertEquals(a.keySet(), b.keySet(), msg);
    for (Integer k : a.keySet()) {
      assertEquals(a.get(k)[1], b.get(k)[1], msg + " key " + k + " price");
      assertEquals(a.get(k)[0], b.get(k)[0], msg + " key " + k + " ts");
    }
  }

  @Example
  void worksAfterReopen() {
    // corrections survive restart: known_to is rebuilt from data
    AtomicLong now = new AtomicLong(1_000_000);
    java.nio.file.Path dir = TestUtil.tmp("bt2");
    TableConfig cfg = new TableConfig();
    cfg.keyColumns = List.of("symbol", "trade_id");
    long k1;
    try (Database db = Database.open(dir, false)) {
      db.clock().setSource(() -> now.addAndGet(1000));
      Table t = db.createTable("trades", TestUtil.tradeCols(), cfg);
      ColumnBatch b = new ColumnBatch(t.schema, 1);
      int r = b.newRow();
      b.set("symbol", r, "S");
      b.set("trade_id", r, 7L);
      b.set("price", r, 10.0);
      b.set("valid_ts", r, D);
      k1 = db.insert("trades", b).knownFrom();
      ColumnBatch c = new ColumnBatch(t.schema, 1);
      r = c.newRow();
      c.set("symbol", r, "S");
      c.set("trade_id", r, 7L);
      c.set("price", r, 11.0);
      c.set("valid_ts", r, D + 5);
      db.commit("trades", c, WriteKind.CORRECTION, ReasonCode.LATE_PRINT, "x");
    }
    try (Database db = Database.open(dir, false)) {
      Table t = db.table("trades");
      assertEquals(10L, engine(t, k1).get(7)[1]);
      assertEquals(11L, engine(t, Long.MAX_VALUE - 1).get(7)[1]);
    }
  }
}
