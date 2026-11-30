package io.chronovault.exec;

import io.chronovault.core.Nulls;
import io.chronovault.core.Ts;
import io.chronovault.sql.SqlException;
import java.util.List;
import java.util.Set;

/** Scalar function library (math, string, time and finance functions). */
public final class Functions {
  private Functions() {}

  public static final Set<String> AGGREGATES = Set.of(
      "count", "sum", "avg", "min", "max", "first", "last", "stddev", "stddev_samp", "stddev_pop",
      "variance", "var_samp", "var_pop", "vwap", "count_distinct", "mean");

  public static final Set<String> WINDOW_ONLY = Set.of("lag", "lead", "row_number", "rank", "dense_rank");

  interface D1 {
    double f(double a);
  }

  interface DN {
    double f(double[] a);
  }

  /** Row-wise numeric function over N args producing DOUBLE. */
  static final class NumFn extends Ev {
    final Ev[] args;
    final DN fn;

    NumFn(Ev[] args, DN fn) {
      super(DType.DOUBLE);
      this.args = args;
      this.fn = fn;
    }

    @Override
    public Vec eval(Batch b) {
      Vec[] v = new Vec[args.length];
      for (int k = 0; k < args.length; k++) {
        v[k] = args[k].eval(b);
      }
      Vec o = out(b.size);
      double[] tmp = new double[args.length];
      for (int i = 0; i < b.size; i++) {
        boolean nul = false;
        for (int k = 0; k < args.length; k++) {
          tmp[k] = v[k].num(i);
          nul |= Double.isNaN(tmp[k]);
        }
        o.d[i] = nul ? Double.NaN : fn.f(tmp);
      }
      return o;
    }
  }

  static Vec snapshot(Vec v, int n) {
    Vec c = v.emptyLike(Math.max(n, 1));
    for (int i = 0; i < n; i++) {
      c.copyFrom(v, i, i);
    }
    return c;
  }

  /** Long-preserving unary op (abs, sign) */
  static final class LongFn extends Ev {
    final Ev a;
    final java.util.function.LongUnaryOperator fn;

    LongFn(Ev a, java.util.function.LongUnaryOperator fn, DType t) {
      super(t);
      this.a = a;
      this.fn = fn;
    }

    @Override
    public Vec eval(Batch b) {
      Vec v = a.eval(b);
      Vec o = out(b.size);
      for (int i = 0; i < b.size; i++) {
        o.l[i] = v.l[i] == Nulls.LONG ? Nulls.LONG : fn.applyAsLong(v.l[i]);
      }
      return o;
    }
  }

  static final class StrFn extends Ev {
    final Ev[] args;
    final java.util.function.Function<String[], Object> fn;

    StrFn(Ev[] args, DType t, java.util.function.Function<String[], Object> fn) {
      super(t);
      this.args = args;
      this.fn = fn;
    }

    @Override
    public Vec eval(Batch b) {
      Vec[] v = new Vec[args.length];
      for (int k = 0; k < args.length; k++) {
        v[k] = snapshot(args[k].eval(b), b.size);
      }
      Vec o = out(b.size);
      String[] tmp = new String[args.length];
      for (int i = 0; i < b.size; i++) {
        boolean nul = false;
        for (int k = 0; k < args.length; k++) {
          tmp[k] = v[k].str(i);
          nul |= tmp[k] == null;
        }
        Object r = nul ? null : fn.apply(tmp);
        if (r == null) {
          o.setNull(i);
        } else if (type == DType.STRING) {
          o.o[i] = r;
        } else {
          o.l[i] = ((Number) r).longValue();
        }
      }
      return o;
    }
  }

  static final class Coalesce extends Ev {
    final Ev[] args;

    Coalesce(Ev[] args, DType t) {
      super(t);
      this.args = args;
    }

    @Override
    public Vec eval(Batch b) {
      Vec o = out(b.size);
      boolean[] done = new boolean[b.size];
      for (Ev a : args) {
        Vec v = a.eval(b);
        for (int i = 0; i < b.size; i++) {
          if (!done[i] && !v.isNull(i)) {
            done[i] = true;
            Ev.CaseEv.put(o, i, v);
          }
        }
      }
      for (int i = 0; i < b.size; i++) {
        if (!done[i]) {
          o.setNull(i);
        }
      }
      return o;
    }
  }

  /** timestamp_floor / date_trunc: floor a timestamp to an interval. */
  static final class TsFloor extends Ev {
    final Ev ts;
    final long unit;

    TsFloor(Ev ts, long unit) {
      super(DType.TIMESTAMP);
      this.ts = ts;
      this.unit = unit;
    }

    @Override
    public Vec eval(Batch b) {
      Vec v = ts.eval(b);
      Vec o = out(b.size);
      for (int i = 0; i < b.size; i++) {
        o.l[i] = v.l[i] == Nulls.LONG ? Nulls.LONG : Math.floorDiv(v.l[i], unit) * unit;
      }
      return o;
    }
  }

  /** SAMPLE BY bucket: floor(valid_ts / interval) * interval. */
  public static final class SampleBucket extends Ev {
    final Ev ts;
    final long unit;

    public SampleBucket(Ev ts, long unit) {
      super(DType.TIMESTAMP);
      this.ts = ts;
      this.unit = unit;
    }

    @Override
    public Vec eval(Batch b) {
      Vec v = ts.eval(b);
      Vec o = out(b.size);
      for (int i = 0; i < b.size; i++) {
        o.l[i] = v.l[i] == Nulls.LONG ? Nulls.LONG : Math.floorDiv(v.l[i], unit) * unit;
      }
      return o;
    }
  }

  static long truncUnit(String u) {
    return switch (u.toLowerCase()) {
      case "second", "seconds", "s" -> Ts.NS_PER_S;
      case "minute", "minutes", "m" -> 60 * Ts.NS_PER_S;
      case "hour", "hours", "h" -> 3600 * Ts.NS_PER_S;
      case "day", "days", "d" -> Ts.NS_PER_DAY;
      case "millisecond", "milliseconds", "ms" -> Ts.NS_PER_MS;
      default -> Ts.parseInterval(u);
    };
  }

  public static DType common(List<DType> ts) {
    boolean dbl = false;
    boolean str = false;
    DType first = null;
    boolean allSame = true;
    for (DType t : ts) {
      if (t == null) {
        continue;
      }
      if (first == null) {
        first = t;
      } else if (first != t) {
        allSame = false;
      }
      dbl |= t == DType.DOUBLE;
      str |= t == DType.STRING || t == DType.SYMBOL;
    }
    if (first == null) {
      return DType.LONG;
    }
    if (str) {
      return DType.STRING;
    }
    if (allSame) {
      return first;
    }
    return dbl ? DType.DOUBLE : DType.LONG;
  }

  static double round(double x, int n) {
    double p = Math.pow(10, n);
    double r = Math.signum(x) * Math.floor(Math.abs(x) * p + 0.5) / p;
    return r == 0 ? 0.0 : r;
  }

  /** Average execution price for target size walking (size, price) levels; NaN if too thin. */
  static double l2(double[] a) {
    double target = a[0];
    double rem = target;
    double cost = 0;
    for (int k = 1; k + 1 < a.length && rem > 0; k += 2) {
      double take = Math.min(rem, a[k]);
      cost += take * a[k + 1];
      rem -= take;
    }
    return rem > 1e-12 || target <= 0 ? Double.NaN : cost / target;
  }

  public static Ev make(String name, Ev[] a, List<Object> constArgs) {
    switch (name) {
      case "abs":
        need(name, a, 1);
        return a[0].type == DType.DOUBLE ? new NumFn(a, x -> Math.abs(x[0])) : new LongFn(a[0], Math::abs, DType.LONG);
      case "sign":
        need(name, a, 1);
        return a[0].type == DType.DOUBLE ? new NumFn(a, x -> Math.signum(x[0])) : new LongFn(a[0], Long::signum, DType.LONG);
      case "round": {
        int n = a.length > 1 ? ((Number) constArgs.get(1)).intValue() : 0;
        Ev[] one = {a[0]};
        if (a[0].type != DType.DOUBLE && n >= 0) {
          return new LongFn(a[0], x -> x, DType.LONG);
        }
        return new NumFn(one, x -> round(x[0], n));
      }
      case "floor":
        return a[0].type == DType.DOUBLE ? new NumFn(a, x -> Math.floor(x[0])) : new LongFn(a[0], x -> x, DType.LONG);
      case "ceil", "ceiling":
        return a[0].type == DType.DOUBLE ? new NumFn(a, x -> Math.ceil(x[0])) : new LongFn(a[0], x -> x, DType.LONG);
      case "sqrt":
        return new NumFn(a, x -> x[0] < 0 ? Double.NaN : Math.sqrt(x[0]));
      case "ln":
        return new NumFn(a, x -> x[0] <= 0 ? Double.NaN : Math.log(x[0]));
      case "log", "log10":
        return new NumFn(a, x -> x[0] <= 0 ? Double.NaN : Math.log10(x[0]));
      case "exp":
        return new NumFn(a, x -> Math.exp(x[0]));
      case "power", "pow":
        need(name, a, 2);
        return new NumFn(a, x -> Math.pow(x[0], x[1]));
      case "greatest", "least": {
        boolean g = name.equals("greatest");
        DType t = common(java.util.Arrays.stream(a).map(e -> e.type).toList());
        if (t != DType.DOUBLE && t.longBacked()) {
          return new Ev(t) {
            @Override
            public Vec eval(Batch b) {
              Vec[] vs = new Vec[a.length];
              for (int k = 0; k < a.length; k++) {
                vs[k] = snapshot(a[k].eval(b), b.size);
              }
              Vec o = out(b.size);
              for (int i = 0; i < b.size; i++) {
                long best = Nulls.LONG;
                for (Vec v : vs) {
                  long x = v.l[i];
                  if (x != Nulls.LONG && (best == Nulls.LONG || (g ? x > best : x < best))) {
                    best = x;
                  }
                }
                o.l[i] = best;
              }
              return o;
            }
          };
        }
        // NULL arguments are skipped (PostgreSQL/DuckDB semantics); NULL only if all are NULL
        return new Ev(DType.DOUBLE) {
          @Override
          public Vec eval(Batch b) {
            Vec[] vs = new Vec[a.length];
            for (int k = 0; k < a.length; k++) {
              vs[k] = snapshot(a[k].eval(b), b.size);
            }
            Vec o = out(b.size);
            for (int i = 0; i < b.size; i++) {
              double best = Double.NaN;
              for (Vec v : vs) {
                if (v.isNull(i)) {
                  continue;
                }
                double x = v.num(i);
                if (Double.isNaN(best) || (g ? x > best : x < best)) {
                  best = x;
                }
              }
              o.d[i] = best;
            }
            return o;
          }
        };
      }
      case "coalesce", "ifnull":
        return new Coalesce(a, common(java.util.Arrays.stream(a).map(e -> e.type).toList()));
      case "nullif": {
        need(name, a, 2);
        Ev eq = new Ev.Cmp("=", a[0], a[1]);
        return new Ev.CaseEv(new Ev[] {eq}, new Ev[] {new Ev.ConstEv(null, a[0].type == DType.SYMBOL ? DType.STRING : a[0].type)}, a[0],
            a[0].type == DType.SYMBOL ? DType.STRING : a[0].type);
      }
      case "length", "char_length":
        return new StrFn(a, DType.LONG, s -> (long) s[0].length());
      case "upper":
        return new StrFn(a, DType.STRING, s -> s[0].toUpperCase());
      case "lower":
        return new StrFn(a, DType.STRING, s -> s[0].toLowerCase());
      case "concat":
        return new StrFn(a, DType.STRING, s -> String.join("", s));
      case "left":
        return new StrFn(a, DType.STRING, s -> s[0].substring(0, Math.min(s[0].length(), Integer.parseInt(s[1]))));
      case "to_timestamp":
        return new StrFn(new Ev[] {a[0]}, DType.TIMESTAMP, s -> Ts.parse(s[0]));
      case "timestamp_floor": {
        long unit = truncUnit(constArgs.get(0).toString());
        return new TsFloor(a[1], unit);
      }
      case "date_trunc": {
        long unit = truncUnit(constArgs.get(0).toString());
        return new TsFloor(a[1], unit);
      }
      case "epoch_ns":
        return new LongFn(a[0], x -> x, DType.LONG);
      case "hour":
        return new LongFn(a[0], x -> Math.floorMod(x, Ts.NS_PER_DAY) / (3600 * Ts.NS_PER_S), DType.LONG);
      case "now":
        return new Ev.ConstEv(Ts.nowNs(), DType.TIMESTAMP);
      // ------------------------------------------------ finance
      case "mid":
        need(name, a, 2);
        return new NumFn(a, x -> 0.5 * (x[0] + x[1]));
      case "spread":
        need(name, a, 2);
        return new NumFn(a, x -> x[1] - x[0]);
      case "spread_bps":
        need(name, a, 2);
        return new NumFn(a, x -> (x[1] - x[0]) / (0.5 * (x[0] + x[1])) * 1e4);
      case "weighted_mid":
        need(name, a, 4); // (bid, bid_size, ask, ask_size): size-weighted average price
        return new NumFn(a, x -> (x[1] + x[3]) == 0 ? Double.NaN : (x[0] * x[1] + x[2] * x[3]) / (x[1] + x[3]));
      case "microprice":
        need(name, a, 4); // (bid, bid_size, ask, ask_size): imbalance-weighted (Stoikov) micro-price
        return new NumFn(a, x -> (x[1] + x[3]) == 0 ? Double.NaN : (x[0] * x[3] + x[2] * x[1]) / (x[1] + x[3]));
      case "l2_price":
        if (a.length < 3 || a.length % 2 == 0) {
          throw new SqlException("l2_price(target_size, size1, price1, [size2, price2, ...])");
        }
        return new NumFn(a, Functions::l2);
      default:
        throw new SqlException("unknown function " + name);
    }
  }

  static void need(String n, Ev[] a, int k) {
    if (a.length != k) {
      throw new SqlException(n + " expects " + k + " arguments");
    }
  }
}
