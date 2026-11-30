package io.chronovault.quality;

import io.chronovault.bitemporal.ReasonCode;
import io.chronovault.bitemporal.WriteKind;
import io.chronovault.core.ColumnDef;
import io.chronovault.core.ColumnType;
import io.chronovault.core.Json;
import io.chronovault.core.Nulls;
import io.chronovault.core.Ts;
import io.chronovault.db.Database;
import io.chronovault.storage.ColumnBatch;
import io.chronovault.storage.Partition;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableConfig;
import io.chronovault.storage.TableReader;
import io.chronovault.storage.TableSnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongPredicate;
import org.yaml.snakeyaml.Yaml;

/**
 * Streaming data-quality engine run on every ingest batch before commit. Each row ends ACCEPT,
 * ACCEPT_FLAGGED (written with a _quality bitmask) or QUARANTINE (written to table__quarantine).
 */
public final class QualityEngine {
  public static final int FUTURE_TS = 1;
  public static final int PAST_TS = 2;
  public static final int NON_MONOTONIC = 4;
  public static final int CROSSED = 8;
  public static final int LOCKED = 16;
  public static final int NON_POSITIVE = 32;
  public static final int OUTSIDE_NBBO = 64;
  public static final int PRICE_JUMP = 128;
  public static final int STALE_QUOTE = 256;
  public static final int BURST_DUP = 512;
  public static final int SCHEMA = 1024;
  public static final String[] NAMES = {
    "FUTURE_TS", "PAST_TS", "NON_MONOTONIC", "CROSSED", "LOCKED", "NON_POSITIVE",
    "OUTSIDE_NBBO", "PRICE_JUMP", "STALE_QUOTE", "BURST_DUP", "SCHEMA"
  };

  public enum Outcome { ACCEPT, ACCEPT_FLAGGED, QUARANTINE }

  /** Per-table rule configuration (parsed from YAML). */
  public static final class Config {
    public String table;
    public String kind = "trades"; // trades | quotes
    public String symbol = "symbol";
    public String price = "price";
    public String size = "size";
    public String bid = "bid";
    public String ask = "ask";
    public String bidSize = "bid_size";
    public String askSize = "ask_size";
    public String quoteTable = null;
    public long maxAhead = 5 * Ts.NS_PER_S;
    public long maxBehind = 3650 * Ts.NS_PER_DAY;
    public long monotonicTolerance = Ts.NS_PER_S;
    public double nbboBps = 50;
    public int jumpWindow = 64;
    public double jumpZ = 12;
    public long staleNs = 60 * Ts.NS_PER_S;
    public long marketOpenNs = 0; // ns since midnight UTC
    public long marketCloseNs = Ts.NS_PER_DAY;
    public long burstNs = 0; // 0 = disabled
    public final Map<Integer, Outcome> action = new HashMap<>();
    public final Map<Integer, Boolean> enabled = new HashMap<>();

    Outcome act(int rule) {
      return action.getOrDefault(rule, Outcome.ACCEPT_FLAGGED);
    }

    boolean on(int rule) {
      return enabled.getOrDefault(rule, true);
    }

    @SuppressWarnings("unchecked")
    public static Config fromYaml(String yaml) {
      Map<String, Object> m = new Yaml().load(yaml);
      Config c = new Config();
      c.table = (String) m.get("table");
      c.kind = (String) m.getOrDefault("kind", "trades");
      Map<String, Object> cols = (Map<String, Object>) m.getOrDefault("columns", Map.of());
      c.symbol = (String) cols.getOrDefault("symbol", c.symbol);
      c.price = (String) cols.getOrDefault("price", c.price);
      c.size = (String) cols.getOrDefault("size", c.size);
      c.bid = (String) cols.getOrDefault("bid", c.bid);
      c.ask = (String) cols.getOrDefault("ask", c.ask);
      c.bidSize = (String) cols.getOrDefault("bid_size", c.bidSize);
      c.askSize = (String) cols.getOrDefault("ask_size", c.askSize);
      c.quoteTable = (String) m.get("quote_table");
      Map<String, Object> rules = (Map<String, Object>) m.getOrDefault("rules", Map.of());
      for (Map.Entry<String, Object> e : rules.entrySet()) {
        int bit = bit(e.getKey());
        Map<String, Object> r = e.getValue() instanceof Map ? (Map<String, Object>) e.getValue() : Map.of();
        if (Boolean.FALSE.equals(r.get("enabled"))) {
          c.enabled.put(bit, false);
        }
        if (r.get("action") != null) {
          c.action.put(bit, Outcome.valueOf(r.get("action").toString().toUpperCase()));
        }
        switch (bit) {
          case FUTURE_TS -> c.maxAhead = iv(r.get("max_ahead"), c.maxAhead);
          case PAST_TS -> c.maxBehind = iv(r.get("max_behind"), c.maxBehind);
          case NON_MONOTONIC -> c.monotonicTolerance = iv(r.get("tolerance"), c.monotonicTolerance);
          case OUTSIDE_NBBO -> c.nbboBps = num(r.get("bps"), c.nbboBps);
          case PRICE_JUMP -> {
            c.jumpWindow = (int) num(r.get("window"), c.jumpWindow);
            c.jumpZ = num(r.get("z"), c.jumpZ);
          }
          case STALE_QUOTE -> {
            c.staleNs = iv(r.get("max_age"), c.staleNs);
            if (r.get("market_hours") != null) {
              String[] hh = r.get("market_hours").toString().split("-");
              c.marketOpenNs = hhmm(hh[0]);
              c.marketCloseNs = hhmm(hh[1]);
            }
          }
          case BURST_DUP -> c.burstNs = iv(r.get("window"), 1_000_000L);
          default -> {}
        }
      }
      if (!rules.containsKey("burst_duplicate")) {
        c.enabled.put(BURST_DUP, false);
      }
      return c;
    }

    static long hhmm(String s) {
      String[] p = s.trim().split(":");
      return (Long.parseLong(p[0]) * 3600 + Long.parseLong(p[1]) * 60) * Ts.NS_PER_S;
    }

    static long iv(Object o, long d) {
      return o == null ? d : Ts.parseInterval(o.toString());
    }

    static double num(Object o, double d) {
      return o == null ? d : ((Number) o).doubleValue();
    }

    static int bit(String rule) {
      return switch (rule) {
        case "future_ts" -> FUTURE_TS;
        case "past_ts" -> PAST_TS;
        case "non_monotonic" -> NON_MONOTONIC;
        case "crossed_quote" -> CROSSED;
        case "locked_quote" -> LOCKED;
        case "non_positive" -> NON_POSITIVE;
        case "trade_outside_nbbo" -> OUTSIDE_NBBO;
        case "price_jump" -> PRICE_JUMP;
        case "stale_quote" -> STALE_QUOTE;
        case "burst_duplicate" -> BURST_DUP;
        case "schema" -> SCHEMA;
        default -> throw new IllegalArgumentException("unknown quality rule " + rule);
      };
    }
  }

  /** Per-symbol streaming state. */
  static final class SymState {
    long lastTs = Long.MIN_VALUE;
    double lastPrice = Double.NaN;
    double lastSize = Double.NaN;
    final double[] window;
    int wn;
    int wpos;

    SymState(int w) {
      window = new double[w];
    }
  }

  /** Last quote per symbol, shared across tables (for NBBO / staleness checks of trades). */
  public static final class Nbbo {
    final Map<String, double[]> q = new ConcurrentHashMap<>(); // {bid, ask, ts}
  }

  public record Result(int[] mask, Outcome[] outcome, int accepted, int flagged, int quarantined) {}

  private final Database db;
  private final Config cfg;
  private final Map<String, SymState> state = new HashMap<>();
  private final Nbbo nbbo;
  public final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
  private long ruleHitsTotal;

  public QualityEngine(Database db, Config cfg) {
    this.db = db;
    this.cfg = cfg;
    this.nbbo = db.extension("nbbo", Nbbo::new);
  }

  /** The engine for a table, if it has a quality config (table/_quality.yaml). */
  public static QualityEngine of(Database db, String table) {
    java.nio.file.Path f = db.dir.resolve(table.toLowerCase()).resolve("_quality.yaml");
    if (!java.nio.file.Files.exists(f)) {
      return null;
    }
    return db.extension("quality:" + table.toLowerCase(), () -> {
      try {
        Config c = Config.fromYaml(java.nio.file.Files.readString(f));
        c.table = table.toLowerCase();
        return new QualityEngine(db, c);
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    });
  }

  /** Installs a YAML rule set for a table. */
  public static QualityEngine install(Database db, String table, String yaml) {
    try {
      java.nio.file.Files.writeString(db.dir.resolve(table.toLowerCase()).resolve("_quality.yaml"), yaml);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
    return of(db, table);
  }

  public Config config() {
    return cfg;
  }

  private static double median(double[] a, int n) {
    double[] c = Arrays.copyOf(a, n);
    Arrays.sort(c);
    return n % 2 == 1 ? c[n / 2] : 0.5 * (c[n / 2 - 1] + c[n / 2]);
  }

  /** Evaluates rules in valid-time order per symbol (state is updated by accepted rows only). */
  public synchronized Result evaluate(ColumnBatch b, long nowNs) {
    int n = b.size;
    int[] mask = new int[n];
    Outcome[] out = new Outcome[n];
    var s = b.schema;
    int cSym = s.indexOf(cfg.symbol);
    int cTs = s.validTs();
    boolean quotes = "quotes".equals(cfg.kind);
    int cPrice = s.indexOf(cfg.price);
    int cSize = s.indexOf(cfg.size);
    int cBid = s.indexOf(cfg.bid);
    int cAsk = s.indexOf(cfg.ask);
    String[] syms = cSym >= 0 ? b.strings(cSym) : null;
    long[] ts = b.longs(cTs);
    // process in (symbol arrival) order but sorted by ts for monotonic/jump state
    Integer[] order = new Integer[n];
    for (int i = 0; i < n; i++) {
      order[i] = i;
    }
    for (int ii = 0; ii < n; ii++) {
      int i = order[ii];
      int m = 0;
      if (ts[i] == Nulls.LONG) {
        m |= SCHEMA;
      } else {
        if (cfg.on(FUTURE_TS) && ts[i] > nowNs + cfg.maxAhead) {
          m |= FUTURE_TS;
        }
        if (cfg.on(PAST_TS) && ts[i] < nowNs - cfg.maxBehind) {
          m |= PAST_TS;
        }
      }
      String sym = syms == null ? "" : syms[i];
      if (syms != null && sym == null) {
        m |= SCHEMA;
        sym = "";
      }
      SymState st = state.computeIfAbsent(sym, k -> new SymState(cfg.jumpWindow));
      if (cfg.on(NON_MONOTONIC) && st.lastTs != Long.MIN_VALUE && ts[i] < st.lastTs - cfg.monotonicTolerance) {
        m |= NON_MONOTONIC;
      }
      double px;
      if (quotes) {
        double bid = cBid >= 0 ? b.doubles(cBid)[i] : Double.NaN;
        double ask = cAsk >= 0 ? b.doubles(cAsk)[i] : Double.NaN;
        if (Double.isNaN(bid) || Double.isNaN(ask)) {
          m |= SCHEMA;
        }
        if (cfg.on(NON_POSITIVE) && (bid <= 0 || ask <= 0)) {
          m |= NON_POSITIVE;
        }
        if (cfg.on(CROSSED) && bid > ask) {
          m |= CROSSED;
        } else if (cfg.on(LOCKED) && bid == ask) {
          m |= LOCKED;
        }
        double[] prev = nbbo.q.get(sym);
        if (cfg.on(STALE_QUOTE) && prev != null && inMarket(ts[i]) && ts[i] - (long) prev[2] > cfg.staleNs) {
          m |= STALE_QUOTE;
        }
        px = 0.5 * (bid + ask);
      } else {
        px = cPrice >= 0 ? b.doubles(cPrice)[i] : Double.NaN;
        double sz = cSize >= 0 ? b.doubles(cSize)[i] : 1;
        if (Double.isNaN(px)) {
          m |= SCHEMA;
        }
        if (cfg.on(NON_POSITIVE) && (px <= 0 || sz <= 0)) {
          m |= NON_POSITIVE;
        }
        double[] q = nbbo.q.get(sym);
        if (q != null && cfg.quoteTable != null) {
          if (cfg.on(OUTSIDE_NBBO)) {
            double lo = q[0] * (1 - cfg.nbboBps / 1e4);
            double hi = q[1] * (1 + cfg.nbboBps / 1e4);
            if (px < lo || px > hi) {
              m |= OUTSIDE_NBBO;
            }
          }
          if (cfg.on(STALE_QUOTE) && inMarket(ts[i]) && ts[i] - (long) q[2] > cfg.staleNs) {
            m |= STALE_QUOTE;
          }
        }
        if (cfg.on(BURST_DUP) && cfg.burstNs > 0 && px == st.lastPrice && sz == st.lastSize
            && ts[i] - st.lastTs <= cfg.burstNs && ts[i] >= st.lastTs) {
          m |= BURST_DUP;
        }
        if (!Double.isNaN(sz)) {
          st.lastSize = sz;
        }
      }
      // robust z-score of log return against rolling MAD
      if (cfg.on(PRICE_JUMP) && px > 0 && !Double.isNaN(px) && st.wn >= Math.min(16, cfg.jumpWindow)) {
        double med = median(st.window, st.wn);
        double[] dev = new double[st.wn];
        for (int k = 0; k < st.wn; k++) {
          dev[k] = Math.abs(st.window[k] - med);
        }
        double mad = median(dev, st.wn) * 1.4826;
        double floor = med * 1e-5;
        double z = Math.abs(px - med) / Math.max(mad, floor);
        if (z > cfg.jumpZ) {
          m |= PRICE_JUMP;
        }
      }
      Outcome o = Outcome.ACCEPT;
      for (int bit = 1; bit <= SCHEMA; bit <<= 1) {
        if ((m & bit) != 0) {
          Outcome a = bit == SCHEMA ? Outcome.QUARANTINE : cfg.act(bit);
          if (a.ordinal() > o.ordinal()) {
            o = a;
          }
        }
      }
      if (o == Outcome.ACCEPT && m != 0) {
        o = Outcome.ACCEPT_FLAGGED;
      }
      mask[i] = m;
      out[i] = o;
      if (o != Outcome.QUARANTINE) {
        if (ts[i] != Nulls.LONG) {
          st.lastTs = Math.max(st.lastTs, ts[i]);
        }
        if (px > 0 && !Double.isNaN(px)) {
          st.window[st.wpos] = px;
          st.wpos = (st.wpos + 1) % st.window.length;
          st.wn = Math.min(st.wn + 1, st.window.length);
          st.lastPrice = px;
        }
        if (quotes && (m & (CROSSED | NON_POSITIVE | SCHEMA)) == 0) {
          nbbo.q.put(sym, new double[] {b.doubles(cBid)[i], b.doubles(cAsk)[i], ts[i]});
        }
      }
    }
    int acc = 0;
    int fl = 0;
    int qu = 0;
    for (Outcome o : out) {
      switch (o) {
        case ACCEPT -> acc++;
        case ACCEPT_FLAGGED -> fl++;
        case QUARANTINE -> qu++;
      }
    }
    return new Result(mask, out, acc, fl, qu);
  }

  private boolean inMarket(long ts) {
    long tod = Math.floorMod(ts, Ts.NS_PER_DAY);
    return tod >= cfg.marketOpenNs && tod < cfg.marketCloseNs;
  }

  public static String reasons(int mask) {
    List<String> r = new ArrayList<>();
    for (int i = 0; i < NAMES.length; i++) {
      if ((mask & (1 << i)) != 0) {
        r.add(NAMES[i]);
      }
    }
    return String.join(",", r);
  }

  // ------------------------------------------------------------------ ingest pipeline

  public record IngestResult(Table.CommitResult main, Table.CommitResult quarantine, Result quality) {}

  public static String quarantineName(String table) {
    return table + "__quarantine";
  }

  /** Runs the rules, commits accepted rows to the table and quarantined rows to the side table. */
  public IngestResult ingest(ColumnBatch b, WriteKind kind, ReasonCode reason, String note) {
    Table t = db.table(cfg.table);
    Result r = evaluate(b, Ts.nowNs());
    int[] acc = new int[b.size];
    int[] qua = new int[b.size];
    int na = 0;
    int nq = 0;
    for (int i = 0; i < b.size; i++) {
      if (r.outcome()[i] == Outcome.QUARANTINE) {
        qua[nq++] = i;
      } else {
        acc[na++] = i;
      }
    }
    int[] qcol = b.ints(t.schema.quality());
    for (int i = 0; i < b.size; i++) {
      qcol[i] = r.mask()[i];
    }
    Table.CommitResult main = null;
    if (na > 0) {
      ColumnBatch ab = na == b.size ? b : b.select(acc, na);
      main = db.commit(cfg.table, ab, kind, reason, note);
    }
    Table.CommitResult q = null;
    if (nq > 0) {
      Table qt = quarantineTable(t);
      ColumnBatch qb = new ColumnBatch(qt.schema, nq);
      long base = qIdSeq(qt, nq);
      for (int j = 0; j < nq; j++) {
        int i = qua[j];
        int row = qb.newRow();
        for (int c = 0; c < t.schema.userCount(); c++) {
          qb.set(c, row, b.get(c, i));
        }
        long tsv = b.longs(t.schema.validTs())[i];
        qb.set("valid_ts", row, tsv == Nulls.LONG ? db.clock().last() : tsv);
        qb.set("q_id", row, base + j);
        qb.set("q_mask", row, r.mask()[i]);
        qb.set("q_reasons", row, reasons(r.mask()[i]));
        qb.set("q_kind", row, kind.name());
      }
      q = db.commit(qt.name, qb, WriteKind.INSERT, ReasonCode.NONE, "quarantine");
    }
    recordMetrics(t, b, r);
    return new IngestResult(main, q, r);
  }

  private long qIdSeq(Table qt, int n) {
    return db.<AtomicLong>extension("qid:" + qt.name, () -> {
      long mx = 0;
      try (TableReader rd = qt.reader()) {
        int c = qt.schema.indexOf("q_id");
        for (TableSnapshot.PartRef pr : rd.parts()) {
          for (int r = 0; r < pr.rows(); r++) {
            mx = Math.max(mx, pr.p().getLong(c, r));
          }
        }
      }
      return new AtomicLong(mx + 1);
    }).getAndAdd(n);
  }

  public Table quarantineTable(Table t) {
    String qn = quarantineName(t.name);
    if (db.hasTable(qn)) {
      return db.table(qn);
    }
    synchronized (db) {
      if (db.hasTable(qn)) {
        return db.table(qn);
      }
      List<ColumnDef> cols = new ArrayList<>(t.schema.userColumns());
      cols.add(new ColumnDef("q_id", ColumnType.LONG));
      cols.add(new ColumnDef("q_mask", ColumnType.INT));
      cols.add(new ColumnDef("q_reasons", ColumnType.VARCHAR));
      cols.add(new ColumnDef("q_kind", ColumnType.SYMBOL));
      TableConfig c = new TableConfig();
      c.keyColumns = List.of("q_id");
      return db.createTable(qn, cols, c);
    }
  }

  private void recordMetrics(Table t, ColumnBatch b, Result r) {
    int cSym = t.schema.indexOf(cfg.symbol);
    String[] syms = cSym >= 0 ? b.strings(cSym) : null;
    long[] ts = b.longs(t.schema.validTs());
    // (symbol, minute) -> {rows, acc, flagged, quarantined, hits per rule...}
    TreeMap<String, long[]> agg = new TreeMap<>();
    for (int i = 0; i < b.size; i++) {
      long minute = ts[i] == Nulls.LONG ? 0 : Math.floorDiv(ts[i], 60 * Ts.NS_PER_S) * 60 * Ts.NS_PER_S;
      String key = (syms == null || syms[i] == null ? "" : syms[i]) + "\u0000" + minute;
      long[] a = agg.computeIfAbsent(key, k -> new long[4 + NAMES.length]);
      a[0]++;
      a[1 + r.outcome()[i].ordinal()]++;
      for (int k = 0; k < NAMES.length; k++) {
        if ((r.mask()[i] & (1 << k)) != 0) {
          a[4 + k]++;
          counters.computeIfAbsent(NAMES[k], x -> new AtomicLong()).incrementAndGet();
        }
      }
    }
    counters.computeIfAbsent("rows", x -> new AtomicLong()).addAndGet(b.size);
    counters.computeIfAbsent("accepted", x -> new AtomicLong()).addAndGet(r.accepted());
    counters.computeIfAbsent("flagged", x -> new AtomicLong()).addAndGet(r.flagged());
    counters.computeIfAbsent("quarantined", x -> new AtomicLong()).addAndGet(r.quarantined());
    Table qm = db.table(Database.QUALITY_METRICS);
    ColumnBatch mb = new ColumnBatch(qm.schema, agg.size());
    for (Map.Entry<String, long[]> e : agg.entrySet()) {
      String[] kp = e.getKey().split("\u0000");
      long[] a = e.getValue();
      int row = mb.newRow();
      mb.set("valid_ts", row, Long.parseLong(kp[1]));
      mb.set("table_name", row, t.name);
      mb.set("symbol", row, kp[0]);
      mb.set("rows", row, a[0]);
      mb.set("accepted", row, a[1]);
      mb.set("flagged", row, a[2]);
      mb.set("quarantined", row, a[3]);
      Map<String, Object> hits = new LinkedHashMap<>();
      for (int k = 0; k < NAMES.length; k++) {
        if (a[4 + k] > 0) {
          hits.put(NAMES[k], a[4 + k]);
        }
      }
      mb.set("rule_hits", row, Json.write(hits));
    }
    qm.commit(mb, WriteKind.INSERT, ReasonCode.NONE, null);
  }

  /**
   * REPAIR: moves quarantined rows (selected by predicate over q_id/row) back into the main table
   * as a new knowledge version with a reason, and retracts them from the quarantine table.
   */
  public int repair(LongPredicate selectQid, ReasonCode reason, String note, boolean clearMask) {
    Table t = db.table(cfg.table);
    Table qt = quarantineTable(t);
    List<Object[]> rows = new ArrayList<>();
    List<Long> qids = new ArrayList<>();
    long k;
    try (TableReader rd = qt.reader()) {
      k = rd.snap.lastKf();
      int cq = qt.schema.indexOf("q_id");
      int cm = qt.schema.indexOf("q_mask");
      for (TableSnapshot.PartRef pr : rd.parts()) {
        Partition p = pr.p();
        for (int r = 0; r < pr.rows(); r++) {
          if (!io.chronovault.bitemporal.Visibility.visible(p, r, k)) {
            continue;
          }
          long qid = p.getLong(cq, r);
          if (!selectQid.test(qid)) {
            continue;
          }
          Object[] v = new Object[t.schema.userCount() + 2];
          for (int c = 0; c < t.schema.userCount(); c++) {
            v[c] = value(qt, rd, p, c, r);
          }
          v[t.schema.userCount()] = p.ts(r);
          v[t.schema.userCount() + 1] = p.getInt(cm, r);
          rows.add(v);
          qids.add(qid);
        }
      }
    }
    if (rows.isEmpty()) {
      return 0;
    }
    ColumnBatch mb = new ColumnBatch(t.schema, rows.size());
    for (Object[] v : rows) {
      int row = mb.newRow();
      for (int c = 0; c < t.schema.userCount(); c++) {
        mb.set(c, row, v[c]);
      }
      mb.set("valid_ts", row, v[t.schema.userCount()]);
      mb.ints(t.schema.quality())[row] = clearMask ? 0 : (Integer) v[t.schema.userCount() + 1];
    }
    db.commit(t.name, mb, WriteKind.REPAIR, reason, note);
    ColumnBatch rb = new ColumnBatch(qt.schema, qids.size());
    for (long q : qids) {
      int row = rb.newRow();
      rb.set("q_id", row, q);
    }
    db.commit(qt.name, rb, WriteKind.RETRACTION, reason, note);
    return rows.size();
  }

  static Object value(Table t, TableReader rd, Partition p, int c, int r) {
    return switch (t.schema.get(c).type()) {
      case TIMESTAMP_NS, LONG -> nl(p.getLong(c, r));
      case DOUBLE -> Double.isNaN(p.getDouble(c, r)) ? null : p.getDouble(c, r);
      case INT -> p.getInt(c, r) == Nulls.INT ? null : p.getInt(c, r);
      case SYMBOL -> p.getInt(c, r) < 0 ? null : rd.symbols(c)[p.getInt(c, r)];
      case BOOLEAN -> p.getByte(c, r) == Nulls.BOOL ? null : p.getByte(c, r) == 1;
      case BYTE -> p.getByte(c, r);
      case VARCHAR -> p.getString(c, r);
    };
  }

  private static Long nl(long v) {
    return v == Nulls.LONG ? null : v;
  }
}
