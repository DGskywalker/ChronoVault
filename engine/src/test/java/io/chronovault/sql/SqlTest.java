package io.chronovault.sql;

import static org.junit.jupiter.api.Assertions.*;

import io.chronovault.TestUtil;
import io.chronovault.db.Database;
import io.chronovault.plan.Session;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SqlTest {
  Database db;
  Session s;
  AtomicLong now = new AtomicLong(1_700_000_000_000_000_000L);

  @BeforeEach
  void setUp() {
    db = Database.open(TestUtil.tmp("sql"), false);
    db.clock().setSource(() -> now.addAndGet(1_000_000));
    s = new Session(db);
    s.execute("CREATE TABLE trades (symbol SYMBOL, trade_id LONG, price DOUBLE, size DOUBLE, side VARCHAR) KEY(symbol, trade_id)");
    s.execute("CREATE TABLE quotes (symbol SYMBOL, bid DOUBLE, ask DOUBLE, bid_size DOUBLE, ask_size DOUBLE)");
    s.execute("INSERT INTO quotes VALUES "
        + "('A', 9.9, 10.1, 5, 7, '2024-03-01T09:30:00Z'),"
        + "('B', 19.8, 20.2, 1, 2, '2024-03-01T09:30:00Z'),"
        + "('A', 10.0, 10.2, 6, 6, '2024-03-01T09:31:00Z'),"
        + "('B', 20.0, 20.4, 3, 1, '2024-03-01T09:33:00Z')");
    s.execute("INSERT INTO trades VALUES "
        + "('A', 1, 10.0, 100, 'buy', '2024-03-01T09:30:10Z'),"
        + "('B', 2, 20.0, 50, 'sell', '2024-03-01T09:30:20Z'),"
        + "('A', 3, 10.1, 200, NULL, '2024-03-01T09:31:30Z'),"
        + "('A', 4, 10.2, 300, 'buy', '2024-03-01T09:34:00Z'),"
        + "('B', 5, 20.3, 10, 'buy', '2024-03-01T09:34:30Z')");
  }

  @AfterEach
  void tearDown() {
    db.close();
  }

  List<Object[]> q(String sql) {
    return s.execute(sql).asList();
  }

  @Test
  void basicSelectWhereOrderLimit() {
    assertEquals(5, q("SELECT * FROM trades").size());
    List<Object[]> r = q("SELECT trade_id, price * 2 AS p2 FROM trades WHERE price > 10 AND symbol = 'A' ORDER BY trade_id DESC LIMIT 1");
    assertEquals(1, r.size());
    assertEquals(4L, r.get(0)[0]);
    assertEquals(20.4, (Double) r.get(0)[1], 1e-9);
    assertEquals(1, q("SELECT * FROM trades WHERE side IS NULL").size());
    assertEquals(2, q("SELECT * FROM trades WHERE valid_ts >= '2024-03-01T09:31:00Z' AND valid_ts < '2024-03-01T09:34:15Z'").size());
    assertEquals(List.of(1L, 3L), q("SELECT trade_id FROM trades WHERE symbol IN ('A') AND trade_id < 4 ORDER BY 1").stream().map(x -> x[0]).toList());
    assertEquals(2L, q("SELECT 1 + 1").get(0)[0]);
  }

  @Test
  void aggregatesAndGroupBy() {
    List<Object[]> r = q("SELECT symbol, count(*), sum(size), avg(price), min(price), max(price), vwap(price, size) FROM trades GROUP BY symbol ORDER BY symbol");
    assertEquals(2, r.size());
    assertEquals("A", r.get(0)[0]);
    assertEquals(3L, r.get(0)[1]);
    assertEquals(600.0, (Double) r.get(0)[2], 1e-9);
    assertEquals((10.0 * 100 + 10.1 * 200 + 10.2 * 300) / 600, (Double) r.get(0)[6], 1e-9);
    // implicit group by (QuestDB style) and ungrouped SIMD path
    assertEquals(2, q("SELECT symbol, count(*) FROM trades").size());
    Object[] one = q("SELECT count(*), sum(price), min(trade_id), max(trade_id) FROM trades").get(0);
    assertEquals(5L, one[0]);
    assertEquals(70.6, (Double) one[1], 1e-9);
    assertEquals(1L, one[2]);
    assertEquals(5L, one[3]);
    assertEquals(0L, q("SELECT count(*) FROM trades WHERE price > 1000").get(0)[0]);
    assertNull(q("SELECT sum(price) FROM trades WHERE price > 1000").get(0)[0]);
    assertEquals(4L, q("SELECT count(side) FROM trades WHERE symbol = 'A' OR symbol = 'B'").get(0)[0]);
    assertEquals(2, q("SELECT DISTINCT symbol FROM trades").size());
  }

  @Test
  void sampleByWithFill() {
    List<Object[]> r = q("SELECT valid_ts, first(price) AS open, max(price) AS high, min(price) AS low, last(price) AS close, sum(size) FROM trades WHERE symbol = 'A' SAMPLE BY 1m");
    assertEquals(3, r.size());
    List<Object[]> f = q("SELECT valid_ts, symbol, avg(price) FROM trades SAMPLE BY 1m FILL(PREV)");
    // buckets 09:30..09:34 for each of 2 symbols = 10 rows
    assertEquals(10, f.size());
    List<Object[]> lin = q("SELECT valid_ts, avg(price) AS p FROM trades WHERE symbol = 'A' SAMPLE BY 1m FILL(LINEAR)");
    assertEquals(5, lin.size());
    assertEquals(10.1 + 0.1 / 3, (Double) lin.get(2)[1], 1e-9); // 09:32 is 1/3 of the way from 09:31 (10.1) to 09:34 (10.2)
    List<Object[]> nul = q("SELECT valid_ts, avg(price) FROM trades WHERE symbol = 'A' SAMPLE BY 1m FILL(NULL)");
    assertNull(nul.get(2)[1]);
  }

  @Test
  void latestOn() {
    List<Object[]> r = q("SELECT symbol, trade_id, price FROM trades LATEST ON valid_ts PARTITION BY symbol");
    assertEquals(2, r.size());
    assertEquals(4L, r.get(0)[1]);
    assertEquals(5L, r.get(1)[1]);
  }

  @Test
  void asofJoinMergeAndKeyedAgree() {
    String sql = "SELECT t.trade_id, q.bid, q.ask, mid(q.bid, q.ask) AS m FROM trades t ASOF JOIN quotes q ON (symbol) ORDER BY t.trade_id";
    List<Object[]> m = q(sql);
    s.execute("SET asof_algorithm = 'keyed'");
    List<Object[]> k = q(sql);
    s.execute("SET asof_algorithm = 'auto'");
    assertEquals(5, m.size());
    for (int i = 0; i < 5; i++) {
      assertArrayEquals(m.get(i), k.get(i));
    }
    assertEquals(9.9, m.get(0)[1]);
    assertEquals(10.0, m.get(2)[1]);
    assertEquals(19.8, m.get(1)[1]);
    assertEquals(20.0, m.get(4)[1]);
    List<Object[]> tol = q("SELECT t.trade_id, q.bid FROM trades t ASOF JOIN quotes q ON (symbol) TOLERANCE 30s ORDER BY t.trade_id");
    assertNull(tol.get(3)[1]);
    assertEquals(9.9, tol.get(0)[1]);
    String ex = s.execute("EXPLAIN " + sql).plan;
    assertTrue(ex.contains("AsofJoin algorithm=merge"), ex);
  }

  @Test
  void windowJoinAndWindowFunctions() {
    List<Object[]> r = q("SELECT t.trade_id, avg(q.bid) AS ab, count(*) AS n FROM trades t WINDOW JOIN quotes q ON (symbol) RANGE BETWEEN 1m PRECEDING AND 1m FOLLOWING ORDER BY t.trade_id");
    assertEquals(5, r.size());
    assertEquals(9.95, (Double) r.get(0)[1], 1e-9);
    assertEquals(2L, r.get(0)[2]);
    List<Object[]> w = q("SELECT trade_id, lag(price) OVER (PARTITION BY symbol ORDER BY valid_ts) AS prev, row_number() OVER (PARTITION BY symbol ORDER BY valid_ts) AS rn, avg(price) OVER (PARTITION BY symbol ORDER BY valid_ts ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) AS ma FROM trades ORDER BY trade_id");
    assertNull(w.get(0)[1]);
    assertEquals(10.0, w.get(2)[1]);
    assertEquals(3L, w.get(3)[2]);
    assertEquals(10.15, (Double) w.get(3)[3], 1e-9);
  }

  @Test
  void bitemporalSql() {
    long beforeFix = db.clock().last();
    s.execute("INSERT INTO trades CORRECTION LATE_PRINT 'vendor fix' VALUES ('A', 3, 10.5, 200, 'buy', '2024-03-01T09:31:30Z')");
    s.execute("RETRACT FROM trades KEY ('B', 5) REASON BUSTED_TRADE 'busted'");
    assertEquals(10.5, q("SELECT price FROM trades WHERE trade_id = 3").get(0)[0]);
    assertEquals(10.1, q("SELECT price FROM trades AS OF KNOWLEDGE " + beforeFix + " WHERE trade_id = 3").get(0)[0]);
    assertEquals(4, q("SELECT * FROM trades").size());
    assertEquals(5, q("SELECT * FROM trades AS OF KNOWLEDGE " + beforeFix).size());
    List<Object[]> v = q("SELECT trade_id, price, known_from, known_to, _op FROM trades VERSIONS BETWEEN 0 AND 9223372036854775806 WHERE trade_id IN (3, 5) ORDER BY trade_id, known_from");
    assertEquals(4, v.size());
    assertNotNull(v.get(0)[3]); // superseded version has a known_to
    assertNull(v.get(1)[3]);
    assertEquals(1L, v.get(3)[4]); // tombstone
    assertEquals(2, q("SELECT * FROM corrections_log").size());
    Session.Result snap = s.execute("CREATE SNAPSHOT s1");
    String hash = (String) ((Map<?, ?>) snap.json).get("hash");
    Map<?, ?> ver = (Map<?, ?>) s.execute("VERIFY SNAPSHOT '" + hash + "'").json;
    assertEquals("PASS", ver.get("status"));
    Map<?, ?> proof = (Map<?, ?>) s.execute("PROVE ROW trades ('A', 3)").json;
    assertEquals(10.5, ((Map<?, ?>) proof.get("values")).get("price"));
  }

  @Test
  void explainShowsPruningAndJit() {
    String p = s.execute("EXPLAIN SELECT price FROM trades WHERE valid_ts >= '2024-03-02' AND price > 1 AND size < 1000").plan;
    assertTrue(p.contains("pruned"), p);
    assertTrue(p.contains("JIT"), p);
    String p2 = s.execute("EXPLAIN SELECT price FROM trades WHERE symbol = 'A' AND 1 + 1 = 2").plan;
    assertTrue(p2.contains("symbol_index"), p2);
    assertTrue(p2.contains("constant folding"), p2);
    // JIT and interpreted give identical results
    String sql = "SELECT trade_id FROM trades WHERE (price > 10 AND size >= 100) OR NOT (trade_id <> 2) ORDER BY 1";
    List<Object[]> a = q(sql);
    s.execute("SET jit = false");
    List<Object[]> b = q(sql);
    assertEquals(a.size(), b.size());
    assertEquals(List.of(2L, 3L, 4L), a.stream().map(x -> x[0]).toList());
  }

  @Test
  void financeFunctionsAndCasts() {
    Object[] r = q("SELECT spread_bps(bid, ask), weighted_mid(bid, bid_size, ask, ask_size), microprice(bid, bid_size, ask, ask_size), l2_price(8, bid_size, bid, ask_size, ask) FROM quotes WHERE symbol = 'A' LIMIT 1").get(0);
    assertEquals((10.1 - 9.9) / 10.0 * 1e4, (Double) r[0], 1e-9);
    assertEquals((9.9 * 5 + 10.1 * 7) / 12, (Double) r[1], 1e-9);
    assertEquals((9.9 * 7 + 10.1 * 5) / 12, (Double) r[2], 1e-9);
    assertEquals((5 * 9.9 + 3 * 10.1) / 8, (Double) r[3], 1e-9);
    assertEquals("10", q("SELECT trade_id::VARCHAR || '0' FROM trades WHERE trade_id = 1").get(0)[0]);
    assertEquals("big", q("SELECT CASE WHEN size > 150 THEN 'big' ELSE 'small' END FROM trades WHERE trade_id = 3").get(0)[0]);
  }

  @Test
  void timeoutTrips() {
    s.execute("SET query_timeout_ms = 0");
    assertThrows(io.chronovault.exec.QueryContext.QueryTimeoutException.class, () -> q("SELECT * FROM trades"));
  }
}
