package io.chronovault.differential;

import static org.junit.jupiter.api.Assertions.*;

import io.chronovault.TestUtil;
import io.chronovault.core.Json;
import io.chronovault.db.Database;
import io.chronovault.plan.Session;
import io.chronovault.storage.ColumnBatch;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Replays the DuckDB-generated corpus (tests/differential/gen_corpus.py) against ChronoVault and
 * compares every result set. Writes a summary to target/differential-report.json.
 */
class DifferentialTest {
  static final double REL = 1e-9;
  static final double ABS = 1e-9;

  static String res(String name) throws Exception {
    try (InputStream in = DifferentialTest.class.getResourceAsStream("/differential/" + name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  static void load(Database db, Session s, String table, String ddl, String csv) throws Exception {
    s.execute(ddl);
    var t = db.table(table);
    try (BufferedReader r = new BufferedReader(new InputStreamReader(DifferentialTest.class.getResourceAsStream("/differential/" + csv), StandardCharsets.UTF_8))) {
      String[] header = r.readLine().split(",");
      ColumnBatch b = new ColumnBatch(t.schema, 4096);
      String line;
      while ((line = r.readLine()) != null) {
        String[] f = line.split(",", -1);
        int row = b.newRow();
        for (int i = 0; i < header.length; i++) {
          String v = f[i];
          if (v.isEmpty()) {
            continue;
          }
          int c = t.schema.indexOf(header[i]);
          Object val = switch (t.schema.get(c).type()) {
            case DOUBLE -> Double.parseDouble(v);
            case LONG, TIMESTAMP_NS -> Long.parseLong(v);
            default -> v;
          };
          b.set(c, row, val);
        }
        if (b.size == 1000) { // several commits: later batches land out of order (O3 merges)
          db.insert(table, b);
          b = new ColumnBatch(t.schema, 4096);
        }
      }
      if (b.size > 0) {
        db.insert(table, b);
      }
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  void corpusMatchesDuckDb() throws Exception {
    Map<String, Object> corpus = Json.parseObject(res("corpus.json"));
    Map<String, Object> meta = (Map<String, Object>) corpus.get("meta");
    List<Object> queries = (List<Object>) corpus.get("queries");
    assertTrue(queries.size() >= 300, "corpus must hold at least 300 queries");
    Map<String, int[]> perCat = new TreeMap<>();
    List<String> failures = new ArrayList<>();
    try (Database db = Database.open(TestUtil.tmp("diff"), false)) {
      Session s = new Session(db);
      load(db, s, "trades", "CREATE TABLE trades (symbol SYMBOL, trade_id LONG, price DOUBLE, size DOUBLE, side VARCHAR)", "trades.csv");
      load(db, s, "quotes", "CREATE TABLE quotes (symbol SYMBOL, bid DOUBLE, ask DOUBLE, bid_size DOUBLE, ask_size DOUBLE)", "quotes.csv");
      for (Object o : queries) {
        Map<String, Object> q = (Map<String, Object>) o;
        String cat = (String) q.get("category");
        String sql = (String) q.get("sql");
        int[] pc = perCat.computeIfAbsent(cat, k -> new int[2]);
        pc[1]++;
        String err;
        try {
          List<Object[]> got = s.execute(sql).asList();
          List<List<Object>> exp = (List<List<Object>>) q.get("rows");
          err = compare(got, exp, Boolean.TRUE.equals(q.get("ordered")));
        } catch (RuntimeException e) {
          err = "exception: " + e;
        }
        if (err == null) {
          pc[0]++;
        } else {
          failures.add("#" + q.get("id") + " [" + cat + "] " + sql + "\n    " + err);
        }
      }
    }
    int pass = perCat.values().stream().mapToInt(a -> a[0]).sum();
    Map<String, Object> rep = new LinkedHashMap<>();
    rep.put("label", "SYNTHETIC");
    rep.put("reference", "DuckDB " + meta.get("duckdb_version"));
    rep.put("queries", (long) queries.size());
    rep.put("passed", (long) pass);
    Map<String, Object> cats = new LinkedHashMap<>();
    perCat.forEach((k, v) -> cats.put(k, List.of((long) v[0], (long) v[1])));
    rep.put("categories", cats);
    rep.put("failures", failures);
    Files.createDirectories(Path.of("target"));
    Files.writeString(Path.of("target/differential-report.json"), Json.write(rep));
    if (!failures.isEmpty()) {
      fail(failures.size() + "/" + queries.size() + " differential queries disagree with DuckDB:\n"
          + String.join("\n", failures.subList(0, Math.min(40, failures.size()))));
    }
  }

  static String compare(List<Object[]> got, List<List<Object>> exp, boolean ordered) {
    if (got.size() != exp.size()) {
      return "row count " + got.size() + " != expected " + exp.size() + (got.isEmpty() ? "" : "; first row " + java.util.Arrays.toString(got.get(0)))
          + (exp.isEmpty() ? "" : " vs " + exp.get(0));
    }
    List<List<Object>> g = new ArrayList<>();
    for (Object[] r : got) {
      g.add(java.util.Arrays.asList(r));
    }
    List<List<Object>> e = new ArrayList<>(exp);
    if (!ordered) {
      Comparator<List<Object>> cmp = Comparator.comparing(DifferentialTest::sortKey);
      g.sort(cmp);
      e.sort(cmp);
    }
    for (int i = 0; i < g.size(); i++) {
      List<Object> a = g.get(i);
      List<Object> b = e.get(i);
      if (a.size() != b.size()) {
        return "column count " + a.size() + " != " + b.size();
      }
      for (int c = 0; c < a.size(); c++) {
        if (!same(a.get(c), b.get(c))) {
          return "row " + i + " col " + c + ": got " + a.get(c) + " expected " + b.get(c) + "  (row " + a + " vs " + b + ")";
        }
      }
    }
    return null;
  }

  static String sortKey(List<Object> r) {
    StringBuilder sb = new StringBuilder();
    for (Object o : r) {
      if (o == null) {
        sb.append("~null");
      } else if (o instanceof Long l) {
        sb.append(String.format("%021d", l));
      } else if (o instanceof Number n) {
        double d = n.doubleValue();
        // integral doubles key like longs so LONG vs DOUBLE columns sort identically
        sb.append(d == Math.rint(d) && Math.abs(d) < 9e18 ? String.format("%021d", (long) d) : String.format("%.6e", d));
      } else {
        sb.append(o);
      }
      sb.append('|');
    }
    return sb.toString();
  }

  static boolean same(Object a, Object b) {
    if (a == null || b == null) {
      return a == null && b == null;
    }
    if (a instanceof Number x && b instanceof Number y) {
      if (x instanceof Long && y instanceof Long) {
        return x.longValue() == y.longValue();
      }
      double p = x.doubleValue();
      double q = y.doubleValue();
      if (p == q) {
        return true;
      }
      return Math.abs(p - q) <= ABS + REL * Math.max(Math.abs(p), Math.abs(q));
    }
    if (a instanceof Boolean || b instanceof Boolean) {
      return a.equals(b);
    }
    return a.toString().equals(b.toString());
  }
}
