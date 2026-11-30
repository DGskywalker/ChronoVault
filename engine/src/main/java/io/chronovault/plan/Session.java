package io.chronovault.plan;

import io.chronovault.bitemporal.ReasonCode;
import io.chronovault.bitemporal.WriteKind;
import io.chronovault.core.ColumnDef;
import io.chronovault.core.ColumnType;
import io.chronovault.core.Json;
import io.chronovault.core.Ts;
import io.chronovault.db.Database;
import io.chronovault.exec.Batch;
import io.chronovault.exec.DType;
import io.chronovault.exec.OutCol;
import io.chronovault.exec.QueryContext;
import io.chronovault.exec.Rows;
import io.chronovault.integrity.Integrity;
import io.chronovault.quality.QualityEngine;
import io.chronovault.sql.Ast.*;
import io.chronovault.sql.Parser;
import io.chronovault.sql.SqlException;
import io.chronovault.storage.ColumnBatch;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Executes SQL statements against a database. */
public final class Session {
  public final Database db;
  public final Planner.Settings settings = new Planner.Settings();
  private final ThreadLocal<QueryContext> current = new ThreadLocal<>();

  /** A statement result: tabular rows, a JSON document, or a message. */
  public static final class Result {
    public List<OutCol> schema = List.of();
    public Rows rows;
    public Object json;
    public String message;
    public String plan;
    public long elapsedNs;
    public long rowsScanned;

    public int size() {
      return rows == null ? 0 : rows.size;
    }

    public Object get(int row, int col) {
      return rows.cols[col].get(row);
    }

    public List<Object[]> asList() {
      List<Object[]> out = new ArrayList<>();
      for (int r = 0; r < size(); r++) {
        Object[] o = new Object[schema.size()];
        for (int c = 0; c < o.length; c++) {
          o[c] = get(r, c);
        }
        out.add(o);
      }
      return out;
    }

    public Map<String, Object> toJson(int maxRows) {
      Map<String, Object> m = new LinkedHashMap<>();
      if (rows != null) {
        List<Object> cols = new ArrayList<>();
        for (OutCol c : schema) {
          Map<String, Object> cm = new LinkedHashMap<>();
          cm.put("name", c.name());
          cm.put("type", c.type().name());
          cols.add(cm);
        }
        m.put("columns", cols);
        List<Object> data = new ArrayList<>();
        int n = Math.min(size(), maxRows);
        for (int r = 0; r < n; r++) {
          List<Object> row = new ArrayList<>();
          for (int c = 0; c < schema.size(); c++) {
            Object v = get(r, c);
            if (v != null && schema.get(c).type() == DType.TIMESTAMP) {
              v = Ts.format((Long) v);
            }
            row.add(v);
          }
          data.add(row);
        }
        m.put("dataset", data);
        m.put("count", (long) size());
      }
      if (json != null) {
        m.put("result", json);
      }
      if (message != null) {
        m.put("message", message);
      }
      if (plan != null) {
        m.put("plan", plan);
      }
      m.put("elapsed_ms", elapsedNs / 1e6);
      return m;
    }
  }

  public Session(Database db) {
    this.db = db;
  }

  public void cancelCurrent() {
    QueryContext c = current.get();
    if (c != null) {
      c.cancel();
    }
  }

  public Result execute(String sql) {
    long t0 = System.nanoTime();
    Stmt st = Parser.parse(sql);
    Result r = execute(st);
    r.elapsedNs = System.nanoTime() - t0;
    return r;
  }

  public Result execute(Stmt st) {
    Result r = new Result();
    switch (st) {
      case Select s -> runSelect(s, r);
      case Explain e -> {
        if (!(e.stmt() instanceof Select s)) {
          throw new SqlException("EXPLAIN supports SELECT only");
        }
        QueryContext ctx = new QueryContext(settings.timeoutMs);
        Planner.Plan p = new Planner(db, settings).plan(s, ctx);
        try {
          r.plan = p.explain();
          r.message = r.plan;
        } finally {
          p.close();
        }
      }
      case CreateTable c -> {
        List<ColumnDef> cols = new ArrayList<>();
        for (ColumnSpec cs : c.cols()) {
          if (cs.name().equals("valid_ts")) {
            continue;
          }
          cols.add(new ColumnDef(cs.name(), ColumnType.parse(cs.type())));
        }
        TableConfig cfg = new TableConfig();
        cfg.keyColumns = c.key();
        cfg.dedup = c.dedup();
        if (c.sealDays() != null) {
          cfg.sealAfterDays = c.sealDays();
        }
        db.createTable(c.name(), cols, cfg);
        if (c.qualityYamlPath() != null) {
          try {
            QualityEngine.install(db, c.name(), Files.readString(Path.of(c.qualityYamlPath())));
          } catch (java.io.IOException ex) {
            throw new SqlException("cannot read quality config " + c.qualityYamlPath());
          }
        }
        r.message = "created table " + c.name();
      }
      case Insert in -> {
        Table t = db.table(in.table());
        ColumnBatch b = new ColumnBatch(t.schema, in.rows().size());
        List<String> cols = in.cols().isEmpty() ? defaultCols(t) : in.cols();
        for (List<Expr> row : in.rows()) {
          if (row.size() != cols.size()) {
            throw new SqlException("INSERT has " + row.size() + " values for " + cols.size() + " columns");
          }
          int ri = b.newRow();
          for (int i = 0; i < cols.size(); i++) {
            Object v = ExprCompiler.constValue(row.get(i));
            b.set(cols.get(i), ri, v);
          }
        }
        WriteKind kind = in.kind().equals("CORRECTION") ? WriteKind.CORRECTION : WriteKind.INSERT;
        ReasonCode rc = ReasonCode.parse(in.reason());
        r.json = commit(t.name, b, kind, rc, in.note());
      }
      case Retract rt -> {
        Table t = db.table(rt.table());
        int[] kc = t.keyColumns();
        ColumnBatch b = new ColumnBatch(t.schema, rt.keys().size());
        for (List<Expr> key : rt.keys()) {
          int ri = b.newRow();
          for (int i = 0; i < kc.length; i++) {
            b.set(kc[i], ri, ExprCompiler.constValue(key.get(i)));
          }
        }
        Table.CommitResult cr = db.commit(t.name, b, WriteKind.RETRACTION, ReasonCode.parse(rt.reason()), rt.note());
        r.json = commitJson(cr);
      }
      case CreateSnapshot cs -> {
        Long k = cs.asOf() == null ? null : ExprCompiler.constTimestamp(cs.asOf());
        r.json = Integrity.of(db).createSnapshot(cs.name(), k, cs.tables());
      }
      case VerifySnapshot vs -> r.json = Integrity.of(db).verifySnapshot(vs.hash());
      case VerifyTable vt -> r.json = Integrity.of(db).verifyTable(vt.table());
      case VerifyLog vl -> {
        List<Object> probs = new ArrayList<>();
        db.commitLog().verify().forEach(p -> probs.add(Map.of("line", p.line(), "reason", p.reason())));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", probs.isEmpty() ? "PASS" : "FAIL");
        m.put("entries", db.commitLog().seq());
        m.put("head", db.commitLog().head());
        m.put("problems", probs);
        r.json = m;
      }
      case ProveRow pr -> {
        List<Object> key = new ArrayList<>();
        for (Expr e : pr.key()) {
          key.add(ExprCompiler.constValue(e));
        }
        Long k = pr.asOf() == null ? null : ExprCompiler.constTimestamp(pr.asOf());
        r.json = Integrity.of(db).proveRow(pr.table(), key, k);
      }
      case Repair rp -> {
        QualityEngine qe = QualityEngine.of(db, rp.table());
        if (qe == null) {
          throw new SqlException("table " + rp.table() + " has no quality rules");
        }
        String qn = QualityEngine.quarantineName(rp.table());
        Set<Long> ids = new HashSet<>();
        String where = rp.where() == null ? "" : " WHERE " + Planner.render(rp.where());
        Result q = execute(Parser.parse("SELECT q_id FROM " + qn + where));
        for (int i = 0; i < q.size(); i++) {
          ids.add((Long) q.get(i, 0));
        }
        int n = qe.repair(ids::contains, ReasonCode.parse(rp.reason()), rp.note(), true);
        r.message = "repaired " + n + " row(s)";
        r.json = Map.of("repaired", (long) n);
      }
      case SetStmt ss -> {
        switch (ss.name()) {
          case "asof_algorithm" -> settings.asofAlgorithm = ss.value().toLowerCase();
          case "jit" -> settings.jit = Boolean.parseBoolean(ss.value()) || ss.value().equals("1") || ss.value().equalsIgnoreCase("on");
          case "simd" -> {
            settings.simd = Boolean.parseBoolean(ss.value()) || ss.value().equalsIgnoreCase("on");
            io.chronovault.exec.SimdKernels.enabled = settings.simd;
          }
          case "symbol_index" -> settings.symbolIndex = Boolean.parseBoolean(ss.value()) || ss.value().equalsIgnoreCase("on");
          case "query_timeout_ms" -> settings.timeoutMs = Long.parseLong(ss.value());
          default -> throw new SqlException("unknown setting " + ss.name());
        }
        r.message = ss.name() + " = " + ss.value();
      }
      case ShowTables s -> {
        List<Object> l = new ArrayList<>(db.tableNames());
        r.json = l;
      }
      case ShowSnapshots s -> r.json = Integrity.of(db).listSnapshots();
      case Seal s -> r.json = Integrity.of(db).seal(s.table(), s.days());
      case ExportCold ec -> r.json = io.chronovault.cold.ColdTier.of(db).export(ec.table(), ec.partition(), ec.evict());
      case Describe d -> {
        Table t = db.table(d.table());
        List<Object> cols = new ArrayList<>();
        for (ColumnDef c : t.schema.columns()) {
          cols.add(Map.of("name", c.name(), "type", c.type().name()));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("table", t.name);
        m.put("columns", cols);
        m.put("key", t.config.keyColumns);
        m.put("partitions", (long) t.snapshot().parts().size());
        r.json = m;
      }
    }
    return r;
  }

  private static List<String> defaultCols(Table t) {
    List<String> c = new ArrayList<>();
    for (ColumnDef d : t.schema.userColumns()) {
      c.add(d.name());
    }
    c.add("valid_ts");
    return c;
  }

  public Map<String, Object> commit(String table, ColumnBatch b, WriteKind kind, ReasonCode rc, String note) {
    QualityEngine qe = QualityEngine.of(db, table);
    if (qe != null) {
      QualityEngine.IngestResult ir = qe.ingest(b, kind, rc, note);
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("accepted", (long) ir.quality().accepted());
      m.put("flagged", (long) ir.quality().flagged());
      m.put("quarantined", (long) ir.quality().quarantined());
      if (ir.main() != null) {
        m.put("commit", commitJson(ir.main()));
      }
      return m;
    }
    return commitJson(db.commit(table, b, kind, rc, note));
  }

  static Map<String, Object> commitJson(Table.CommitResult cr) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("txn", cr.txn());
    m.put("known_from", Ts.format(cr.knownFrom()));
    m.put("rows", (long) cr.rows());
    m.put("deduplicated", (long) cr.dropped());
    m.put("o3_rows", (long) cr.o3Rows());
    m.put("batch_hash", cr.batchHash());
    return m;
  }

  private void runSelect(Select s, Result r) {
    QueryContext ctx = new QueryContext(settings.timeoutMs);
    current.set(ctx);
    Planner.Plan p = new Planner(db, settings).plan(s, ctx);
    try {
      r.schema = p.root.schema();
      Rows rows = new Rows(r.schema);
      Batch b;
      while ((b = p.root.next()) != null) {
        rows.append(b);
        ctx.check();
      }
      r.rows = rows;
      r.rowsScanned = ctx.rowsScanned;
    } finally {
      p.close();
      current.remove();
    }
  }

  public static String toJsonString(Result r, int maxRows) {
    return Json.write(r.toJson(maxRows));
  }
}
