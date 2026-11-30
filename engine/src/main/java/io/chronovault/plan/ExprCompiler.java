package io.chronovault.plan;

import io.chronovault.core.Ts;
import io.chronovault.exec.Batch;
import io.chronovault.exec.DType;
import io.chronovault.exec.Ev;
import io.chronovault.exec.Functions;
import io.chronovault.exec.OutCol;
import io.chronovault.exec.Vec;
import io.chronovault.sql.Ast.*;
import io.chronovault.sql.SqlException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Compiles AST expressions to evaluators against a column scope, folding constants. */
public final class ExprCompiler {
  private final List<OutCol> scope;
  private final Map<Expr, String> subst;
  public int folded;

  public ExprCompiler(List<OutCol> scope, Map<Expr, String> subst) {
    this.scope = scope;
    this.subst = subst;
  }

  public static int resolve(List<OutCol> scope, String qualifier, String name) {
    int found = -1;
    for (int i = 0; i < scope.size(); i++) {
      OutCol c = scope.get(i);
      if (!c.name().equals(name)) {
        continue;
      }
      if (qualifier != null && !qualifier.equals(c.qualifier())) {
        continue;
      }
      if (found < 0) {
        found = i;
      }
    }
    return found;
  }

  public Ev compile(Expr e) {
    if (subst != null) {
      String s = subst.get(e);
      if (s != null) {
        int i = resolve(scope, null, s);
        OutCol c = scope.get(i);
        return new Ev.ColEv(i, c.type(), c.dict(), c.name());
      }
    }
    Ev ev = compileInner(e);
    if (!ev.isConst() && isConstant(e)) {
      Vec v = ev.eval(new Batch(new Vec[0], 1));
      folded++;
      Object val = v.isNull(0) ? null : switch (ev.type) {
        case DOUBLE -> v.d[0];
        case STRING -> v.o[0];
        case BOOL -> v.l[0] != 0;
        default -> v.l[0];
      };
      return new Ev.ConstEv(val, ev.type == DType.SYMBOL ? DType.STRING : ev.type);
    }
    return ev;
  }

  static boolean isConstant(Expr e) {
    return switch (e) {
      case Lit l -> true;
      case Col c -> false;
      case Star s -> false;
      case Bin b -> isConstant(b.l()) && isConstant(b.r());
      case Un u -> isConstant(u.e());
      case Fn f -> !Functions.AGGREGATES.contains(f.name()) && f.over() == null && !f.name().equals("now")
          && !f.star() && f.args().stream().allMatch(ExprCompiler::isConstant);
      case Case c -> (c.operand() == null || isConstant(c.operand()))
          && c.whens().stream().allMatch(w -> isConstant(w[0]) && isConstant(w[1]))
          && (c.otherwise() == null || isConstant(c.otherwise()));
      case Cast c -> isConstant(c.e());
      case In i -> isConstant(i.e()) && i.list().stream().allMatch(ExprCompiler::isConstant);
      case Between b -> isConstant(b.e()) && isConstant(b.lo()) && isConstant(b.hi());
      case IsNull n -> isConstant(n.e());
      case Like l -> isConstant(l.e()) && isConstant(l.pattern());
    };
  }

  /** Evaluates a constant expression to a Java value. */
  public static Object constValue(Expr e) {
    ExprCompiler c = new ExprCompiler(List.of(), null);
    Ev ev = c.compileInner(e);
    Vec v = ev.eval(new Batch(new Vec[0], 1));
    if (v.isNull(0)) {
      return null;
    }
    return switch (ev.type) {
      case DOUBLE -> v.d[0];
      case STRING -> v.o[0];
      case BOOL -> v.l[0] != 0;
      default -> v.l[0];
    };
  }

  /** Evaluates a constant as a timestamp (ns), parsing strings. */
  public static long constTimestamp(Expr e) {
    Object v = constValue(e);
    if (v instanceof String s) {
      return Ts.parse(s);
    }
    if (v instanceof Number n) {
      return n.longValue();
    }
    throw new SqlException("expected a timestamp constant");
  }

  private Ev coerceToTs(Ev target, Ev other) {
    if (target.type == DType.TIMESTAMP && other instanceof Ev.ConstEv ce && ce.value instanceof String s) {
      return new Ev.ConstEv(Ts.parse(s), DType.TIMESTAMP);
    }
    return other;
  }

  Ev compileInner(Expr e) {
    switch (e) {
      case Lit l -> {
        Object v = l.value();
        if (v == null) {
          return new Ev.ConstEv(null, DType.LONG);
        }
        if (v instanceof Long) {
          return new Ev.ConstEv(v, DType.LONG);
        }
        if (v instanceof Double) {
          return new Ev.ConstEv(v, DType.DOUBLE);
        }
        if (v instanceof Boolean b) {
          return new Ev.ConstEv(b, DType.BOOL);
        }
        return new Ev.ConstEv(v.toString(), DType.STRING);
      }
      case Col c -> {
        int i = resolve(scope, c.qualifier(), c.name());
        if (i < 0) {
          throw new SqlException("unknown column " + (c.qualifier() != null ? c.qualifier() + "." : "") + c.name());
        }
        OutCol oc = scope.get(i);
        return new Ev.ColEv(i, oc.type(), oc.dict(), oc.name());
      }
      case Star s -> throw new SqlException("* not allowed here");
      case Un u -> {
        Ev x = compile(u.e());
        if (u.op().equals("NOT")) {
          return new Ev.Not(x);
        }
        if (!x.type.numeric()) {
          throw new SqlException("cannot negate " + x.type);
        }
        return new Ev.Neg(x);
      }
      case Bin b -> {
        String op = b.op();
        if (op.equals("AND") || op.equals("OR")) {
          return new Ev.Logic(op, bool(compile(b.l())), bool(compile(b.r())));
        }
        Ev l = compile(b.l());
        Ev r = compile(b.r());
        switch (op) {
          case "=", "!=", "<", "<=", ">", ">=" -> {
            r = coerceToTs(l, r);
            l = coerceToTs(r, l);
            return new Ev.Cmp(op, l, r);
          }
          case "||" -> {
            return new Ev.Arith("+", l, r, DType.STRING);
          }
          default -> {
            r = coerceToTs(l, r);
            l = coerceToTs(r, l);
            if (!l.type.numeric() && !(l.isConst() && ((Ev.ConstEv) l).value == null)
                || !r.type.numeric() && !(r.isConst() && ((Ev.ConstEv) r).value == null)) {
              throw new SqlException("arithmetic on non-numeric operands");
            }
            DType t;
            if (l.type == DType.DOUBLE || r.type == DType.DOUBLE || op.equals("/")) {
              t = DType.DOUBLE;
            } else if (l.type == DType.TIMESTAMP && r.type == DType.TIMESTAMP && op.equals("-")) {
              t = DType.LONG;
            } else if ((l.type == DType.TIMESTAMP || r.type == DType.TIMESTAMP) && (op.equals("+") || op.equals("-"))) {
              t = DType.TIMESTAMP;
            } else {
              t = DType.LONG;
            }
            return new Ev.Arith(op, l, r, t);
          }
        }
      }
      case Fn f -> {
        if (f.over() != null) {
          throw new SqlException("window function " + f.name() + " not allowed here");
        }
        if (Functions.AGGREGATES.contains(f.name())) {
          throw new SqlException("aggregate " + f.name() + "() not allowed here");
        }
        Ev[] args = new Ev[f.args().size()];
        List<Object> consts = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
          Expr a = f.args().get(i);
          args[i] = compile(a);
          consts.add(isConstant(a) ? constValue(a) : null);
        }
        return Functions.make(f.name(), args, consts);
      }
      case Case c -> {
        Ev[] conds = new Ev[c.whens().size()];
        Ev[] vals = new Ev[c.whens().size()];
        List<DType> types = new ArrayList<>();
        for (int i = 0; i < conds.length; i++) {
          Expr cond = c.operand() == null ? c.whens().get(i)[0] : new Bin("=", c.operand(), c.whens().get(i)[0]);
          conds[i] = bool(compile(cond));
          vals[i] = compile(c.whens().get(i)[1]);
          if (!(vals[i].isConst() && ((Ev.ConstEv) vals[i]).value == null)) {
            types.add(vals[i].type);
          }
        }
        Ev other = c.otherwise() == null ? null : compile(c.otherwise());
        if (other != null && !(other.isConst() && ((Ev.ConstEv) other).value == null)) {
          types.add(other.type);
        }
        DType t = Functions.common(types);
        return new Ev.CaseEv(conds, vals, other, t);
      }
      case Cast c -> {
        Ev x = compile(c.e());
        DType t = DType.parse(c.type());
        if (t == DType.SYMBOL) {
          t = DType.STRING;
        }
        if (x.type == DType.SYMBOL && t == DType.STRING) {
          return new Ev.CastEv(x, DType.STRING);
        }
        return new Ev.CastEv(x, t);
      }
      case In i -> {
        Ev x = compile(i.e());
        List<Object> vals = new ArrayList<>();
        for (Expr v : i.list()) {
          if (!isConstant(v)) {
            throw new SqlException("IN list must be constants");
          }
          Object cv = constValue(v);
          if (x.type == DType.TIMESTAMP && cv instanceof String s) {
            cv = Ts.parse(s);
          }
          vals.add(cv);
        }
        return new Ev.InList(x, vals, i.not());
      }
      case Between b -> {
        Ev and = new Ev.Logic("AND", compile(new Bin(">=", b.e(), b.lo())), compile(new Bin("<=", b.e(), b.hi())));
        return b.not() ? new Ev.Not(and) : and;
      }
      case IsNull n -> {
        return new Ev.IsNull(compile(n.e()), n.not());
      }
      case Like l -> {
        if (!isConstant(l.pattern())) {
          throw new SqlException("LIKE pattern must be constant");
        }
        return new Ev.LikeEv(compile(l.e()), String.valueOf(constValue(l.pattern())), l.not());
      }
    }
  }

  private static Ev bool(Ev e) {
    if (e.type == DType.BOOL) {
      return e;
    }
    if (e.isConst() && ((Ev.ConstEv) e).value == null) {
      return new Ev.ConstEv(null, DType.BOOL);
    }
    throw new SqlException("expected boolean expression");
  }
}
