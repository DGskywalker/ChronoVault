package io.chronovault.plan;

import io.chronovault.core.ColumnType;
import io.chronovault.core.Schema;
import io.chronovault.core.Ts;
import io.chronovault.db.Database;
import io.chronovault.exec.AggOp;
import io.chronovault.exec.BasicOps;
import io.chronovault.exec.DType;
import io.chronovault.exec.Ev;
import io.chronovault.exec.Functions;
import io.chronovault.exec.Joins;
import io.chronovault.exec.LatestOnOp;
import io.chronovault.exec.Op;
import io.chronovault.exec.OutCol;
import io.chronovault.exec.QueryContext;
import io.chronovault.exec.ScanOp;
import io.chronovault.exec.WindowOp;
import io.chronovault.jit.CompiledFilter;
import io.chronovault.jit.PredicateCompiler;
import io.chronovault.sql.Ast.*;
import io.chronovault.sql.SqlException;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Logical → physical planning with rule-based optimisation (see docs/design/query-planner.md). */
public final class Planner {
  public static final class Settings {
    public String asofAlgorithm = "auto";
    public boolean jit = true;
    public boolean simd = true;
    public boolean symbolIndex = true;
    public long timeoutMs = 60_000;
  }

  public static final class Plan {
    public Op root;
    public final List<String> rules = new ArrayList<>();
    public final List<TableReader> readers = new ArrayList<>();
    public int hiddenCols;

    public void close() {
      if (root != null) {
        root.close();
      }
      for (TableReader r : readers) {
        r.close();
      }
    }

    public String explain() {
      StringBuilder sb = new StringBuilder();
      tree(root, 0, sb);
      if (!rules.isEmpty()) {
        sb.append("-- optimiser:\n");
        for (String r : rules) {
          sb.append("--   ").append(r).append('\n');
        }
      }
      return sb.toString();
    }

    private static void tree(Op op, int depth, StringBuilder sb) {
      sb.append("  ".repeat(depth)).append(depth == 0 ? "" : "-> ").append(op.describe()).append('\n');
      for (Op c : op.children()) {
        tree(c, depth + 1, sb);
      }
    }
  }

  private final Database db;
  private final Settings settings;

  public Planner(Database db, Settings settings) {
    this.db = db;
    this.settings = settings;
  }

  // ------------------------------------------------------------------ helpers

  static List<Expr> conjuncts(Expr e) {
    List<Expr> out = new ArrayList<>();
    if (e == null) {
      return out;
    }
    if (e instanceof Bin b && b.op().equals("AND")) {
      out.addAll(conjuncts(b.l()));
      out.addAll(conjuncts(b.r()));
    } else {
      out.add(e);
    }
    return out;
  }

  static Expr and(List<Expr> es) {
    Expr r = null;
    for (Expr e : es) {
      r = r == null ? e : new Bin("AND", r, e);
    }
    return r;
  }

  static void cols(Expr e, List<Col> out) {
    switch (e) {
      case Col c -> out.add(c);
      case Bin b -> {
        cols(b.l(), out);
        cols(b.r(), out);
      }
      case Un u -> cols(u.e(), out);
      case Fn f -> {
        f.args().forEach(a -> cols(a, out));
        if (f.over() != null) {
          f.over().partitionBy().forEach(a -> cols(a, out));
          f.over().orderBy().forEach(o -> cols(o.e(), out));
        }
      }
      case Case c -> {
        if (c.operand() != null) {
          cols(c.operand(), out);
        }
        for (Expr[] w : c.whens()) {
          cols(w[0], out);
          cols(w[1], out);
        }
        if (c.otherwise() != null) {
          cols(c.otherwise(), out);
        }
      }
      case Cast c -> cols(c.e(), out);
      case In i -> {
        cols(i.e(), out);
        i.list().forEach(a -> cols(a, out));
      }
      case Between b -> {
        cols(b.e(), out);
        cols(b.lo(), out);
        cols(b.hi(), out);
      }
      case IsNull n -> cols(n.e(), out);
      case Like l -> cols(l.e(), out);
      case Lit l -> {}
      case Star s -> {}
    }
  }

  static void aggs(Expr e, List<Fn> out) {
    switch (e) {
      case Fn f -> {
        if (f.over() == null && Functions.AGGREGATES.contains(f.name())) {
          if (!out.contains(f)) {
            out.add(f);
          }
          return;
        }
        f.args().forEach(a -> aggs(a, out));
      }
      case Bin b -> {
        aggs(b.l(), out);
        aggs(b.r(), out);
      }
      case Un u -> aggs(u.e(), out);
      case Case c -> {
        if (c.operand() != null) {
          aggs(c.operand(), out);
        }
        for (Expr[] w : c.whens()) {
          aggs(w[0], out);
          aggs(w[1], out);
        }
        if (c.otherwise() != null) {
          aggs(c.otherwise(), out);
        }
      }
      case Cast c -> aggs(c.e(), out);
      case In i -> aggs(i.e(), out);
      case Between b -> {
        aggs(b.e(), out);
        aggs(b.lo(), out);
        aggs(b.hi(), out);
      }
      case IsNull n -> aggs(n.e(), out);
      case Like l -> aggs(l.e(), out);
      default -> {}
    }
  }

  static void windows(Expr e, List<Fn> out) {
    switch (e) {
      case Fn f -> {
        if (f.over() != null) {
          if (!out.contains(f)) {
            out.add(f);
          }
          return;
        }
        f.args().forEach(a -> windows(a, out));
      }
      case Bin b -> {
        windows(b.l(), out);
        windows(b.r(), out);
      }
      case Un u -> windows(u.e(), out);
      case Cast c -> windows(c.e(), out);
      case Case c -> {
        for (Expr[] w : c.whens()) {
          windows(w[0], out);
          windows(w[1], out);
        }
        if (c.otherwise() != null) {
          windows(c.otherwise(), out);
        }
      }
      default -> {}
    }
  }

  private static boolean belongs(Col c, String alias, String table, Schema s, boolean leftDefault, boolean isRight) {
    if (c.qualifier() != null) {
      return c.qualifier().equals(alias) || c.qualifier().equals(table);
    }
    if (c.name().equals("known_to")) {
      return !isRight;
    }
    return s.indexOf(c.name()) >= 0 && (leftDefault || !isRight);
  }

  // ------------------------------------------------------------------ select planning

  public Plan plan(Select s, QueryContext ctx) {
    Plan plan = new Plan();
    try {
      build(s, ctx, plan);
      return plan;
    } catch (RuntimeException e) {
      plan.close();
      throw e;
    }
  }

  private record Range(long lo, long hi, boolean exact) {}

  /** valid_ts range extraction for one conjunct; null if not a pure valid_ts range on the scan table. */
  private Range tsRange(Expr e, String alias, String table) {
    if (e instanceof Between b && !b.not() && isTsCol(b.e(), alias, table)
        && ExprCompiler.isConstant(b.lo()) && ExprCompiler.isConstant(b.hi())) {
      return new Range(ExprCompiler.constTimestamp(b.lo()), ExprCompiler.constTimestamp(b.hi()) + 1, true);
    }
    if (e instanceof Bin b && Set.of("=", "<", "<=", ">", ">=").contains(b.op())) {
      Expr col = b.l();
      Expr lit = b.r();
      String op = b.op();
      if (!isTsCol(col, alias, table)) {
        col = b.r();
        lit = b.l();
        op = switch (op) {
          case "<" -> ">";
          case "<=" -> ">=";
          case ">" -> "<";
          case ">=" -> "<=";
          default -> op;
        };
      }
      if (!isTsCol(col, alias, table) || !ExprCompiler.isConstant(lit)) {
        return null;
      }
      Object v = ExprCompiler.constValue(lit);
      if (v == null) {
        return null;
      }
      long t = v instanceof String str ? Ts.parse(str) : ((Number) v).longValue();
      return switch (op) {
        case "=" -> new Range(t, t + 1, true);
        case "<" -> new Range(Long.MIN_VALUE, t, true);
        case "<=" -> new Range(Long.MIN_VALUE, t + 1, true);
        case ">" -> new Range(t + 1, Long.MAX_VALUE, true);
        default -> new Range(t, Long.MAX_VALUE, true);
      };
    }
    return null;
  }

  private static boolean isTsCol(Expr e, String alias, String table) {
    return e instanceof Col c && c.name().equals(Schema.VALID_TS)
        && (c.qualifier() == null || c.qualifier().equals(alias) || c.qualifier().equals(table));
  }

  private void build(Select s, QueryContext ctx, Plan plan) {
    if (s.from() == null) {
      Op op = new BasicOps.ValuesOp();
      project(s, op, plan, Map.of());
      return;
    }
    Table lt = db.table(s.from().name());
    String la = s.from().alias() != null ? s.from().alias() : lt.name;
    Table rtab = s.join() == null ? null : db.table(s.join().table().name());
    String ra = rtab == null ? null : (s.join().table().alias() != null ? s.join().table().alias() : rtab.name);

    // knowledge mode
    ScanOp.Mode mode = ScanOp.Mode.LATEST;
    long k = 0;
    long k2 = 0;
    if (s.asOfKnowledge() != null) {
      mode = ScanOp.Mode.AS_OF;
      k = ExprCompiler.constTimestamp(s.asOfKnowledge());
      plan.rules.add("knowledge-time pruning: AS OF KNOWLEDGE " + Ts.format(k));
    } else if (s.versionsBetween() != null) {
      mode = ScanOp.Mode.VERSIONS;
      k = ExprCompiler.constTimestamp(s.versionsBetween()[0]);
      k2 = ExprCompiler.constTimestamp(s.versionsBetween()[1]);
    }

    // collect referenced columns
    List<Col> refs = new ArrayList<>();
    boolean star = false;
    for (SelectItem it : s.items()) {
      if (it.e() instanceof Star) {
        star = true;
      } else {
        cols(it.e(), refs);
      }
    }
    if (s.where() != null) {
      cols(s.where(), refs);
    }
    s.groupBy().forEach(g -> cols(g, refs));
    s.orderBy().forEach(o -> cols(o.e(), refs));
    if (s.latestPartitionBy() != null) {
      s.latestPartitionBy().forEach(g -> cols(g, refs));
    }
    if (s.join() != null) {
      for (Expr[] on : s.join().on()) {
        cols(on[0], refs);
        cols(on[1], refs);
      }
    }
    // left columns
    Set<Integer> lcols = new LinkedHashSet<>();
    boolean wantKnownTo = false;
    if (star) {
      for (int c = 0; c < lt.schema.userCount(); c++) {
        lcols.add(c);
      }
      lcols.add(lt.schema.validTs());
      if (mode == ScanOp.Mode.VERSIONS) {
        lcols.add(lt.schema.knownFrom());
        wantKnownTo = true;
        lcols.add(lt.schema.op());
      }
    }
    lcols.add(lt.schema.validTs());
    for (Col c : refs) {
      if (rtab != null && c.qualifier() == null && lt.schema.indexOf(c.name()) < 0 && rtab.schema.indexOf(c.name()) >= 0) {
        continue;
      }
      if (belongs(c, la, lt.name, lt.schema, true, false)) {
        if (c.name().equals("known_to")) {
          wantKnownTo = true;
        } else if (lt.schema.indexOf(c.name()) >= 0) {
          lcols.add(lt.schema.indexOf(c.name()));
        }
      }
    }
    // where analysis: valid_ts ranges, symbol index, join-side pushdown
    long lo = Long.MIN_VALUE;
    long hi = Long.MAX_VALUE;
    int symCol = -1;
    int[] symCodes = null;
    List<Expr> leftResidual = new ArrayList<>();
    List<Expr> residual = new ArrayList<>();
    for (Expr c : conjuncts(s.where())) {
      Range r = tsRange(c, la, lt.name);
      if (r != null) {
        lo = Math.max(lo, r.lo());
        hi = Math.min(hi, r.hi());
        plan.rules.add("partition pruning by valid_ts: " + render(c));
        continue;
      }
      int[] sym = settings.symbolIndex && symCodes == null ? symbolFilter(c, la, lt) : null;
      if (sym != null) {
        symCol = sym[0];
        symCodes = java.util.Arrays.copyOfRange(sym, 1, sym.length);
        plan.rules.add("symbol index: " + render(c));
        continue;
      }
      List<Col> cc = new ArrayList<>();
      cols(c, cc);
      boolean leftOnly = true;
      for (Col x : cc) {
        boolean isLeft = x.qualifier() == null
            ? lt.schema.indexOf(x.name()) >= 0 || x.name().equals("known_to")
            : x.qualifier().equals(la) || x.qualifier().equals(lt.name);
        leftOnly &= isLeft;
      }
      if (rtab != null && leftOnly) {
        leftResidual.add(c);
        plan.rules.add("predicate pushdown below join: " + render(c));
      } else if (rtab == null) {
        leftResidual.add(c);
      } else {
        residual.add(c);
      }
    }
    if (lo >= hi) {
      lo = 0;
      hi = 0;
    }
    List<Integer> lcl = new ArrayList<>(lcols);
    if (wantKnownTo) {
      lcl.add(ScanOp.KNOWN_TO);
    }
    int[] lcolArr = lcl.stream().mapToInt(Integer::intValue).toArray();
    plan.rules.add("projection pushdown: " + lt.name + " reads " + lcolArr.length + "/" + (lt.schema.size()) + " columns");
    TableReader lr = lt.reader(lo, hi == Long.MAX_VALUE ? hi : hi + 1);
    plan.readers.add(lr);
    Op op = new ScanOp(lr, la, lcolArr, mode, k, k2, lo, hi, symCol, symCodes, ctx);
    if (!leftResidual.isEmpty()) {
      op = filter(op, and(leftResidual), plan);
    }
    // joins
    Map<Expr, String> subst = new LinkedHashMap<>();
    if (rtab != null) {
      Join j = s.join();
      Set<Integer> rcols = new LinkedHashSet<>();
      rcols.add(rtab.schema.validTs());
      for (Col c : refs) {
        boolean right = c.qualifier() != null
            ? c.qualifier().equals(ra) || c.qualifier().equals(rtab.name)
            : lt.schema.indexOf(c.name()) < 0 && rtab.schema.indexOf(c.name()) >= 0;
        if (right && rtab.schema.indexOf(c.name()) >= 0) {
          rcols.add(rtab.schema.indexOf(c.name()));
        }
      }
      if (star) {
        for (int c = 0; c < rtab.schema.userCount(); c++) {
          rcols.add(c);
        }
      }
      for (Expr[] on : j.on()) {
        for (Expr side : on) {
          if (side instanceof Col c && rtab.schema.indexOf(c.name()) >= 0
              && (c.qualifier() == null || c.qualifier().equals(ra) || c.qualifier().equals(rtab.name))) {
            rcols.add(rtab.schema.indexOf(c.name()));
          }
        }
      }
      TableReader rr = rtab.reader();
      plan.readers.add(rr);
      ScanOp.Mode rmode = mode == ScanOp.Mode.VERSIONS ? ScanOp.Mode.LATEST : mode;
      Op right = new ScanOp(rr, ra, rcols.stream().mapToInt(Integer::intValue).toArray(), rmode, k, k2,
          Long.MIN_VALUE, Long.MAX_VALUE, -1, null, ctx);
      List<OutCol> ls = op.schema();
      List<OutCol> rs = right.schema();
      Ev[] lk = new Ev[j.on().size()];
      Ev[] rk = new Ev[j.on().size()];
      for (int i = 0; i < lk.length; i++) {
        Expr a = j.on().get(i)[0];
        Expr b = j.on().get(i)[1];
        // decide which side each expression refers to
        Expr le = a;
        Expr re = b;
        if (a instanceof Col ca && ca.qualifier() != null && (ca.qualifier().equals(ra) || ca.qualifier().equals(rtab.name))) {
          le = b;
          re = a;
        }
        lk[i] = new ExprCompiler(ls, null).compile(unqualify(le, la, lt.name));
        rk[i] = new ExprCompiler(rs, null).compile(unqualify(re, ra, rtab.name));
      }
      int lts = ExprCompiler.resolve(ls, null, Schema.VALID_TS);
      int rts = ExprCompiler.resolve(rs, null, Schema.VALID_TS);
      if (j.kind().equals("ASOF")) {
        boolean merge = switch (settings.asofAlgorithm) {
          case "merge" -> true;
          case "keyed" -> false;
          default -> op.timeOrdered() && right.timeOrdered();
        };
        plan.rules.add("ASOF algorithm: " + (merge ? "merge (both inputs time-ordered)" : "keyed (memoised per key)"));
        op = new Joins.AsofJoinOp(op, right, lk, rk, lts, rts, j.tolerance(), merge);
      } else {
        // WINDOW JOIN: aggregates over right columns are computed per left row
        List<Fn> wa = new ArrayList<>();
        for (SelectItem it : s.items()) {
          if (!(it.e() instanceof Star)) {
            aggs(it.e(), wa);
          }
        }
        String[] fns = new String[wa.size()];
        Ev[] args = new Ev[wa.size()];
        String[] names = new String[wa.size()];
        for (int i = 0; i < wa.size(); i++) {
          Fn f = wa.get(i);
          fns[i] = f.name().equals("mean") ? "avg" : f.name();
          if (!Set.of("count", "sum", "avg", "min", "max").contains(fns[i])) {
            throw new SqlException("WINDOW JOIN supports count/sum/avg/min/max");
          }
          args[i] = f.star() || f.args().isEmpty() ? null : new ExprCompiler(rs, null).compile(unqualify(f.args().get(0), ra, rtab.name));
          names[i] = "__wj" + i;
          subst.put(f, names[i]);
        }
        op = new Joins.WindowJoinOp(op, right, lk, rk, lts, rts, j.lo(), j.hi(), fns, args, names);
      }
      if (!residual.isEmpty()) {
        op = filter(op, and(residual), plan);
      }
    }
    // LATEST ON
    if (s.latestOnTs() != null) {
      List<OutCol> sc = op.schema();
      int tsc = ExprCompiler.resolve(sc, null, s.latestOnTs());
      Ev[] keys = new Ev[s.latestPartitionBy().size()];
      for (int i = 0; i < keys.length; i++) {
        keys[i] = new ExprCompiler(sc, null).compile(s.latestPartitionBy().get(i));
      }
      op = new LatestOnOp(op, keys, tsc);
    }
    // window functions
    List<Fn> wins = new ArrayList<>();
    for (SelectItem it : s.items()) {
      if (!(it.e() instanceof Star)) {
        windows(it.e(), wins);
      }
    }
    if (!wins.isEmpty()) {
      List<OutCol> sc = op.schema();
      ExprCompiler ec = new ExprCompiler(sc, null);
      WindowOp.WinFn[] wf = new WindowOp.WinFn[wins.size()];
      for (int i = 0; i < wins.size(); i++) {
        Fn f = wins.get(i);
        Over o = f.over();
        Ev arg = f.args().isEmpty() || f.star() ? null : ec.compile(f.args().get(0));
        long off = f.args().size() > 1 ? ((Number) ExprCompiler.constValue(f.args().get(1))).longValue() : 1;
        Ev def = f.args().size() > 2 ? ec.compile(f.args().get(2)) : null;
        Ev[] pb = o.partitionBy().stream().map(ec::compile).toArray(Ev[]::new);
        Ev[] ob = o.orderBy().stream().map(x -> ec.compile(x.e())).toArray(Ev[]::new);
        boolean[] desc = new boolean[ob.length];
        for (int q = 0; q < desc.length; q++) {
          desc[q] = o.orderBy().get(q).desc();
        }
        String name = "__w" + i;
        String fn = f.name().equals("mean") ? "avg" : f.name();
        wf[i] = new WindowOp.WinFn(fn, arg, off, def, pb, ob, desc, o.frame(), o.preceding(), o.explicitFrame(), name);
        subst.put(f, name);
      }
      op = new WindowOp(op, wf);
    }
    // aggregation
    List<Fn> aggList = new ArrayList<>();
    if (s.join() == null || !s.join().kind().equals("WINDOW")) {
      for (SelectItem it : s.items()) {
        if (!(it.e() instanceof Star)) {
          aggs(it.e(), aggList);
        }
      }
      for (OrderItem oi : s.orderBy()) {
        aggs(oi.e(), aggList);
      }
    }
    boolean aggregate = !aggList.isEmpty() || !s.groupBy().isEmpty() || s.sampleBy() != null || s.distinct();
    if (aggregate) {
      List<OutCol> sc = op.schema();
      ExprCompiler ec = new ExprCompiler(sc, subst);
      List<Expr> keyExprs = new ArrayList<>();
      List<Ev> keyEvs = new ArrayList<>();
      List<String> keyNames = new ArrayList<>();
      Map<Expr, String> post = new LinkedHashMap<>(subst);
      if (s.sampleBy() != null) {
        int tsc = ExprCompiler.resolve(sc, null, Schema.VALID_TS);
        Ev tsEv = new Ev.ColEv(tsc, DType.TIMESTAMP, null, Schema.VALID_TS);
        keyEvs.add(new io.chronovault.exec.Functions.SampleBucket(tsEv, s.sampleBy()));
        keyNames.add("__k0");
        post.put(new Col(null, Schema.VALID_TS), "__k0");
        post.put(new Col(la, Schema.VALID_TS), "__k0");
        keyExprs.add(new Col(null, Schema.VALID_TS));
      }
      List<Expr> groupExprs = new ArrayList<>(s.groupBy());
      if (s.distinct()) {
        groupExprs.clear();
        for (SelectItem it : s.items()) {
          if (it.e() instanceof Star) {
            throw new SqlException("SELECT DISTINCT * is not supported");
          }
          groupExprs.add(it.e());
        }
      } else if (groupExprs.isEmpty() && !aggList.isEmpty()) {
        // QuestDB-style implicit grouping by non-aggregate select items
        for (SelectItem it : s.items()) {
          if (it.e() instanceof Star) {
            throw new SqlException("* cannot be combined with aggregates");
          }
          List<Fn> a = new ArrayList<>();
          aggs(it.e(), a);
          if (a.isEmpty() && !(s.sampleBy() != null && isTsCol(it.e(), la, lt.name)) && !ExprCompiler.isConstant(it.e())) {
            groupExprs.add(it.e());
          }
        }
        if (!groupExprs.isEmpty()) {
          plan.rules.add("implicit GROUP BY on non-aggregate columns: " + groupExprs.stream().map(Planner::render).toList());
        }
      }
      // GROUP BY ordinal / alias resolution
      for (int gi = 0; gi < groupExprs.size(); gi++) {
        Expr g = groupExprs.get(gi);
        if (g instanceof Lit l && l.value() instanceof Long n) {
          groupExprs.set(gi, s.items().get((int) (n - 1)).e());
        } else if (g instanceof Col c && c.qualifier() == null && ExprCompiler.resolve(sc, null, c.name()) < 0) {
          for (SelectItem it : s.items()) {
            if (c.name().equals(it.alias())) {
              groupExprs.set(gi, it.e());
            }
          }
        }
      }
      for (Expr g : groupExprs) {
        if (s.sampleBy() != null && isTsCol(g, la, lt.name)) {
          continue;
        }
        String name = "__k" + keyEvs.size();
        keyEvs.add(ec.compile(g));
        keyNames.add(name);
        keyExprs.add(g);
        post.put(g, name);
      }
      AggOp.AggSpec[] specs = new AggOp.AggSpec[aggList.size()];
      for (int i = 0; i < specs.length; i++) {
        Fn f = aggList.get(i);
        String fn = f.name().equals("mean") ? "avg" : f.name();
        Ev arg = f.star() || f.args().isEmpty() ? null : ec.compile(f.args().get(0));
        Ev arg2 = f.args().size() > 1 ? ec.compile(f.args().get(1)) : null;
        if (fn.equals("vwap") && arg2 == null) {
          throw new SqlException("vwap(price, size) needs two arguments");
        }
        if (!fn.equals("count") && arg == null) {
          throw new SqlException(fn + "() needs an argument");
        }
        specs[i] = new AggOp.AggSpec(fn, arg, arg2, f.distinct(), "__a" + i);
        post.put(f, "__a" + i);
      }
      op = new AggOp(op, keyEvs.toArray(new Ev[0]), keyNames.toArray(new String[0]), specs,
          s.sampleBy() == null ? 0 : s.sampleBy(), s.fill());
      if (s.sampleBy() != null) {
        plan.rules.add("SAMPLE BY " + s.sampleBy() + "ns as hash aggregate on bucket(valid_ts)");
      }
      project(s, op, plan, post);
      return;
    }
    project(s, op, plan, subst);
  }

  private static Expr unqualify(Expr e, String alias, String table) {
    if (e instanceof Col c && (c.qualifier() == null || c.qualifier().equals(alias) || c.qualifier().equals(table))) {
      return new Col(null, c.name());
    }
    return e;
  }

  private int[] symbolFilter(Expr c, String alias, Table t) {
    Col col = null;
    List<Expr> vals = new ArrayList<>();
    if (c instanceof Bin b && b.op().equals("=")) {
      if (b.l() instanceof Col x && b.r() instanceof Lit) {
        col = x;
        vals.add(b.r());
      } else if (b.r() instanceof Col x && b.l() instanceof Lit) {
        col = x;
        vals.add(b.l());
      }
    } else if (c instanceof In in && !in.not() && in.e() instanceof Col x) {
      col = x;
      vals.addAll(in.list());
    }
    if (col == null || (col.qualifier() != null && !col.qualifier().equals(alias) && !col.qualifier().equals(t.name))) {
      return null;
    }
    int ci = t.schema.indexOf(col.name());
    if (ci < 0 || t.schema.get(ci).type() != ColumnType.SYMBOL) {
      return null;
    }
    int[] out = new int[vals.size() + 1];
    out[0] = ci;
    for (int i = 0; i < vals.size(); i++) {
      if (!(vals.get(i) instanceof Lit l) || !(l.value() instanceof String str)) {
        return null;
      }
      out[i + 1] = t.symbolMap(ci).lookup(str);
    }
    return out;
  }

  private Op filter(Op child, Expr pred, Plan plan) {
    ExprCompiler ec = new ExprCompiler(child.schema(), null);
    Ev ev = ec.compile(pred);
    if (ec.folded > 0) {
      plan.rules.add("constant folding: " + ec.folded + " sub-expression(s)");
    }
    if (ev.type != DType.BOOL) {
      throw new SqlException("WHERE must be boolean");
    }
    // SIMD single comparison column vs numeric constant
    if (settings.simd && ev instanceof Ev.Cmp cmp && cmp.l instanceof Ev.ColEv col && cmp.r instanceof Ev.ConstEv cst
        && cst.value instanceof Number && (col.type == DType.DOUBLE || col.type == DType.LONG || col.type == DType.TIMESTAMP)) {
      int opc = List.of("=", "!=", "<", "<=", ">", ">=").indexOf(cmp.op);
      return new BasicOps.FilterOp(child, ev, null, col.idx, opc, cst.num(), render(pred));
    }
    CompiledFilter jit = settings.jit ? PredicateCompiler.tryCompile(ev) : null;
    if (jit != null) {
      plan.rules.add("JIT-compiled filter: " + render(pred));
    }
    return new BasicOps.FilterOp(child, ev, jit, -1, 0, 0, render(pred));
  }

  // ------------------------------------------------------------------ projection / order / limit

  private void project(Select s, Op op, Plan plan, Map<Expr, String> subst) {
    List<OutCol> sc = op.schema();
    ExprCompiler ec = new ExprCompiler(sc, subst);
    List<Ev> evs = new ArrayList<>();
    List<OutCol> outs = new ArrayList<>();
    List<Expr> itemExprs = new ArrayList<>();
    int idx = 0;
    for (SelectItem it : s.items()) {
      if (it.e() instanceof Star st) {
        for (int i = 0; i < sc.size(); i++) {
          OutCol c = sc.get(i);
          if (c.name().startsWith("__")) {
            continue;
          }
          if (st.qualifier() != null && !st.qualifier().equals(c.qualifier())) {
            continue;
          }
          evs.add(new Ev.ColEv(i, c.type(), c.dict(), c.name()));
          outs.add(new OutCol(c.name(), c.qualifier(), c.type(), c.dict()));
          itemExprs.add(new Col(c.qualifier(), c.name()));
        }
        continue;
      }
      Ev ev = ec.compile(it.e());
      String name = it.alias() != null ? it.alias() : deriveName(it.e(), idx);
      evs.add(ev);
      outs.add(new OutCol(name, null, ev.type, ev.dict));
      itemExprs.add(it.e());
      idx++;
    }
    if (ec.folded > 0) {
      plan.rules.add("constant folding: " + ec.folded + " sub-expression(s) in SELECT");
    }
    // ORDER BY resolution; hidden columns for expressions not in the select list
    List<BasicOps.SortKey> keys = new ArrayList<>();
    int visible = evs.size();
    for (OrderItem oi : s.orderBy()) {
      int col = -1;
      Expr e = oi.e();
      if (e instanceof Lit l && l.value() instanceof Long n) {
        col = (int) (n - 1);
      } else if (e instanceof Col c && c.qualifier() == null) {
        for (int i = 0; i < visible; i++) {
          if (outs.get(i).name().equals(c.name()) && (s.items().stream().anyMatch(x -> c.name().equals(x.alias())))) {
            col = i;
            break;
          }
        }
      }
      if (col < 0) {
        for (int i = 0; i < itemExprs.size(); i++) {
          if (itemExprs.get(i).equals(e) || (e instanceof Col c && itemExprs.get(i) instanceof Col d
              && d.name().equals(c.name()) && (c.qualifier() == null || c.qualifier().equals(d.qualifier())))) {
            col = i;
            break;
          }
        }
      }
      if (col < 0) {
        Ev ev = ec.compile(e);
        evs.add(ev);
        outs.add(new OutCol("__order" + keys.size(), null, ev.type, ev.dict));
        col = evs.size() - 1;
      }
      boolean nf = oi.nullsFirst() != null ? oi.nullsFirst() : false;
      keys.add(new BasicOps.SortKey(col, oi.desc(), nf));
    }
    Op out = new BasicOps.ProjectOp(op, evs.toArray(new Ev[0]), outs);
    if (!keys.isEmpty()) {
      out = new BasicOps.SortOp(out, keys, s.orderBy().stream().map(o -> render(o.e()) + (o.desc() ? " DESC" : "")).toList().toString());
    }
    if (s.limit() != null) {
      out = new BasicOps.LimitOp(out, s.limit(), s.offset() == null ? 0 : s.offset());
    }
    if (evs.size() > visible) {
      List<OutCol> vo = outs.subList(0, visible);
      Ev[] ve = new Ev[visible];
      for (int i = 0; i < visible; i++) {
        ve[i] = new Ev.ColEv(i, outs.get(i).type(), outs.get(i).dict(), outs.get(i).name());
      }
      out = new BasicOps.ProjectOp(out, ve, new ArrayList<>(vo));
      plan.hiddenCols = evs.size() - visible;
    }
    plan.root = out;
  }

  static String deriveName(Expr e, int i) {
    return switch (e) {
      case Col c -> c.name();
      case Fn f -> f.name();
      default -> "column" + (i + 1);
    };
  }

  public static String render(Expr e) {
    return switch (e) {
      case Lit l -> l.value() instanceof String s ? "'" + s + "'" : String.valueOf(l.value());
      case Col c -> (c.qualifier() != null ? c.qualifier() + "." : "") + c.name();
      case Bin b -> render(b.l()) + " " + b.op() + " " + render(b.r());
      case Un u -> u.op() + " " + render(u.e());
      case Fn f -> f.name() + "(" + (f.star() ? "*" : String.join(", ", f.args().stream().map(Planner::render).toList())) + ")";
      case Case c -> "CASE...END";
      case Cast c -> render(c.e()) + "::" + c.type();
      case In i -> render(i.e()) + (i.not() ? " NOT" : "") + " IN (" + String.join(", ", i.list().stream().map(Planner::render).toList()) + ")";
      case Between b -> render(b.e()) + " BETWEEN " + render(b.lo()) + " AND " + render(b.hi());
      case IsNull n -> render(n.e()) + (n.not() ? " IS NOT NULL" : " IS NULL");
      case Like l -> render(l.e()) + " LIKE " + render(l.pattern());
      case Star s -> "*";
    };
  }
}
