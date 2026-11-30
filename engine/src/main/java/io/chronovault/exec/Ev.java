package io.chronovault.exec;

import io.chronovault.core.Nulls;
import io.chronovault.core.Ts;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Vectorised expression evaluator; each instance reuses its output vector across batches. */
public abstract class Ev {
  public final DType type;
  public String[] dict;
  private Vec out;

  protected Ev(DType type) {
    this.type = type;
  }

  public abstract Vec eval(Batch b);

  public boolean isConst() {
    return false;
  }

  protected Vec out(int n) {
    if (out == null || out.capacity() < n) {
      out = new Vec(type, Math.max(n, Batch.SIZE));
    }
    out.dict = dict;
    return out;
  }

  static final long NL = Nulls.LONG;

  // ---------------------------------------------------------------- leaves

  public static final class ColEv extends Ev {
    public final int idx;
    public final String name;

    public ColEv(int idx, DType t, String[] dict, String name) {
      super(t);
      this.idx = idx;
      this.dict = dict;
      this.name = name;
    }

    @Override
    public Vec eval(Batch b) {
      return b.cols[idx];
    }
  }

  public static final class ConstEv extends Ev {
    public final Object value;
    private int filled = -1;
    private Vec cache;

    public ConstEv(Object value, DType t) {
      super(t);
      this.value = value;
    }

    @Override
    public boolean isConst() {
      return true;
    }

    public double num() {
      return value == null ? Double.NaN : value instanceof Boolean bb ? (bb ? 1 : 0) : ((Number) value).doubleValue();
    }

    public long lng() {
      return value == null ? NL : value instanceof Boolean bb ? (bb ? 1 : 0) : ((Number) value).longValue();
    }

    @Override
    public Vec eval(Batch b) {
      int n = b == null ? 1 : b.size;
      if (cache != null && filled >= n) {
        return cache;
      }
      Vec v = out(Math.max(n, 1));
      for (int i = 0; i < Math.max(n, 1); i++) {
        switch (type) {
          case DOUBLE -> v.d[i] = num();
          case STRING -> v.o[i] = value == null ? null : value.toString();
          default -> v.l[i] = lng();
        }
      }
      cache = v;
      filled = Math.max(n, 1);
      return v;
    }
  }

  // ---------------------------------------------------------------- arithmetic

  public static final class Arith extends Ev {
    final String op;
    final Ev l;
    final Ev r;

    public Arith(String op, Ev l, Ev r, DType t) {
      super(t);
      this.op = op;
      this.l = l;
      this.r = r;
    }

    @Override
    public Vec eval(Batch b) {
      Vec a = l.eval(b);
      Vec c = r.eval(b);
      int n = b.size;
      Vec o = out(n);
      if (type == DType.STRING) {
        for (int i = 0; i < n; i++) {
          String x = a.str(i);
          String y = c.str(i);
          o.o[i] = x == null || y == null ? null : x + y;
        }
        return o;
      }
      if (type == DType.DOUBLE) {
        for (int i = 0; i < n; i++) {
          double x = a.num(i);
          double y = c.num(i);
          double z;
          switch (op) {
            case "+" -> z = x + y;
            case "-" -> z = x - y;
            case "*" -> z = x * y;
            case "/" -> z = y == 0 ? Double.NaN : x / y;
            default -> z = y == 0 ? Double.NaN : x % y;
          }
          o.d[i] = Double.isInfinite(z) ? z : z;
        }
        return o;
      }
      long[] x = a.l;
      long[] y = c.l;
      long[] z = o.l;
      switch (op) {
        case "+" -> {
          for (int i = 0; i < n; i++) {
            z[i] = x[i] == NL || y[i] == NL ? NL : x[i] + y[i];
          }
        }
        case "-" -> {
          for (int i = 0; i < n; i++) {
            z[i] = x[i] == NL || y[i] == NL ? NL : x[i] - y[i];
          }
        }
        case "*" -> {
          for (int i = 0; i < n; i++) {
            z[i] = x[i] == NL || y[i] == NL ? NL : x[i] * y[i];
          }
        }
        default -> {
          for (int i = 0; i < n; i++) {
            z[i] = x[i] == NL || y[i] == NL || y[i] == 0 ? NL : x[i] % y[i];
          }
        }
      }
      return o;
    }
  }

  public static final class Neg extends Ev {
    final Ev e;

    public Neg(Ev e) {
      super(e.type);
      this.e = e;
    }

    @Override
    public Vec eval(Batch b) {
      Vec a = e.eval(b);
      Vec o = out(b.size);
      for (int i = 0; i < b.size; i++) {
        if (type == DType.DOUBLE) {
          o.d[i] = -a.d[i];
        } else {
          o.l[i] = a.l[i] == NL ? NL : -a.l[i];
        }
      }
      return o;
    }
  }

  // ---------------------------------------------------------------- comparison / logic

  public static final class Cmp extends Ev {
    public final String op;
    public final Ev l;
    public final Ev r;
    final int mode; // 0 long, 1 double, 2 string, 3 symbol-vs-const-code
    private long symCode = -2;
    private String[] symDict;

    public Cmp(String op, Ev l, Ev r) {
      super(DType.BOOL);
      this.op = op;
      this.l = l;
      this.r = r;
      boolean str = l.type == DType.STRING || r.type == DType.STRING || l.type == DType.SYMBOL || r.type == DType.SYMBOL;
      if (str) {
        mode = (l.type == DType.SYMBOL && r.isConst() && (op.equals("=") || op.equals("!="))) ? 3 : 2;
      } else if (l.type == DType.DOUBLE || r.type == DType.DOUBLE) {
        mode = 1;
      } else {
        mode = 0;
      }
    }

    static boolean test(String op, int c) {
      return switch (op) {
        case "=" -> c == 0;
        case "!=" -> c != 0;
        case "<" -> c < 0;
        case "<=" -> c <= 0;
        case ">" -> c > 0;
        default -> c >= 0;
      };
    }

    @Override
    public Vec eval(Batch b) {
      Vec a = l.eval(b);
      Vec c = r.eval(b);
      int n = b.size;
      Vec o = out(n);
      switch (mode) {
        case 0 -> {
          for (int i = 0; i < n; i++) {
            long x = a.l[i];
            long y = c.l[i];
            o.l[i] = x == NL || y == NL ? NL : (test(op, Long.compare(x, y)) ? 1 : 0);
          }
        }
        case 1 -> {
          for (int i = 0; i < n; i++) {
            double x = a.num(i);
            double y = c.num(i);
            o.l[i] = Double.isNaN(x) || Double.isNaN(y) ? NL : (test(op, Double.compare(x, y)) ? 1 : 0);
          }
        }
        case 3 -> {
          if (symDict != a.dict) {
            symDict = a.dict;
            Object v = ((ConstEv) r).value;
            symCode = -2;
            if (v != null && a.dict != null) {
              for (int k = 0; k < a.dict.length; k++) {
                if (a.dict[k].equals(v.toString())) {
                  symCode = k;
                  break;
                }
              }
            }
            if (v == null) {
              symCode = -3;
            }
          }
          boolean eq = op.equals("=");
          for (int i = 0; i < n; i++) {
            long x = a.l[i];
            o.l[i] = x < 0 || symCode == -3 ? NL : ((x == symCode) == eq ? 1 : 0);
          }
        }
        default -> {
          for (int i = 0; i < n; i++) {
            String x = a.str(i);
            String y = c.str(i);
            o.l[i] = x == null || y == null ? NL : (test(op, x.compareTo(y)) ? 1 : 0);
          }
        }
      }
      return o;
    }
  }

  public static final class Logic extends Ev {
    public final String op;
    public final Ev l;
    public final Ev r;

    public Logic(String op, Ev l, Ev r) {
      super(DType.BOOL);
      this.op = op;
      this.l = l;
      this.r = r;
    }

    @Override
    public Vec eval(Batch b) {
      Vec a = l.eval(b);
      long[] x = a.l;
      // copy left first: right evaluation may reuse buffers of shared sub-expressions
      Vec o = out(b.size);
      System.arraycopy(x, 0, o.l, 0, b.size);
      long[] y = r.eval(b).l;
      long[] z = o.l;
      int n = b.size;
      if (op.equals("AND")) {
        for (int i = 0; i < n; i++) {
          long p = z[i];
          long q = y[i];
          z[i] = (p == 0 || q == 0) ? 0 : (p == NL || q == NL) ? NL : 1;
        }
      } else {
        for (int i = 0; i < n; i++) {
          long p = z[i];
          long q = y[i];
          z[i] = (p == 1 || q == 1) ? 1 : (p == NL || q == NL) ? NL : 0;
        }
      }
      return o;
    }
  }

  public static final class Not extends Ev {
    public final Ev e;

    public Not(Ev e) {
      super(DType.BOOL);
      this.e = e;
    }

    @Override
    public Vec eval(Batch b) {
      long[] x = e.eval(b).l;
      Vec o = out(b.size);
      for (int i = 0; i < b.size; i++) {
        o.l[i] = x[i] == NL ? NL : 1 - x[i];
      }
      return o;
    }
  }

  public static final class IsNull extends Ev {
    final Ev e;
    final boolean not;

    public IsNull(Ev e, boolean not) {
      super(DType.BOOL);
      this.e = e;
      this.not = not;
    }

    @Override
    public Vec eval(Batch b) {
      Vec a = e.eval(b);
      Vec o = out(b.size);
      for (int i = 0; i < b.size; i++) {
        o.l[i] = a.isNull(i) != not ? 1 : 0;
      }
      return o;
    }
  }

  public static final class InList extends Ev {
    final Ev e;
    final boolean not;
    final Set<Object> set = new HashSet<>();
    final boolean numeric;
    final boolean hasNull;

    public InList(Ev e, List<Object> values, boolean not) {
      super(DType.BOOL);
      this.e = e;
      this.not = not;
      this.numeric = e.type.numeric();
      boolean hn = false;
      for (Object v : values) {
        if (v == null) {
          hn = true;
        } else if (numeric) {
          set.add(v instanceof Boolean bb ? (bb ? 1.0 : 0.0) : ((Number) v).doubleValue());
        } else {
          set.add(v.toString());
        }
      }
      hasNull = hn;
    }

    @Override
    public Vec eval(Batch b) {
      Vec a = e.eval(b);
      Vec o = out(b.size);
      for (int i = 0; i < b.size; i++) {
        if (a.isNull(i)) {
          o.l[i] = NL;
          continue;
        }
        boolean in = numeric ? set.contains(a.num(i)) : set.contains(a.str(i));
        if (!in && hasNull) {
          o.l[i] = NL;
        } else {
          o.l[i] = in != not ? 1 : 0;
        }
      }
      return o;
    }
  }

  public static final class LikeEv extends Ev {
    final Ev e;
    final Pattern p;
    final boolean not;

    public LikeEv(Ev e, String pattern, boolean not) {
      super(DType.BOOL);
      this.e = e;
      this.not = not;
      StringBuilder sb = new StringBuilder();
      for (char c : pattern.toCharArray()) {
        switch (c) {
          case '%' -> sb.append(".*");
          case '_' -> sb.append('.');
          default -> sb.append(Pattern.quote(String.valueOf(c)));
        }
      }
      this.p = Pattern.compile(sb.toString(), Pattern.DOTALL);
    }

    @Override
    public Vec eval(Batch b) {
      Vec a = e.eval(b);
      Vec o = out(b.size);
      for (int i = 0; i < b.size; i++) {
        String s = a.str(i);
        o.l[i] = s == null ? NL : (p.matcher(s).matches() != not ? 1 : 0);
      }
      return o;
    }
  }

  public static final class CaseEv extends Ev {
    final Ev[] conds;
    final Ev[] vals;
    final Ev other;

    public CaseEv(Ev[] conds, Ev[] vals, Ev other, DType t) {
      super(t);
      this.conds = conds;
      this.vals = vals;
      this.other = other;
    }

    @Override
    public Vec eval(Batch b) {
      int n = b.size;
      Vec o = out(n);
      boolean[] done = new boolean[n];
      for (int k = 0; k < conds.length; k++) {
        Vec c = conds[k].eval(b);
        long[] cl = c.l.clone();
        Vec v = vals[k].eval(b);
        for (int i = 0; i < n; i++) {
          if (!done[i] && cl[i] == 1) {
            done[i] = true;
            put(o, i, v);
          }
        }
      }
      Vec ov = other == null ? null : other.eval(b);
      for (int i = 0; i < n; i++) {
        if (!done[i]) {
          if (ov == null) {
            o.setNull(i);
          } else {
            put(o, i, ov);
          }
        }
      }
      return o;
    }

    static void put(Vec o, int i, Vec v) {
      if (v.isNull(i)) {
        o.setNull(i);
        return;
      }
      switch (o.type) {
        case DOUBLE -> o.d[i] = v.num(i);
        case STRING -> o.o[i] = v.str(i);
        default -> o.l[i] = v.l[i];
      }
    }
  }

  public static final class CastEv extends Ev {
    final Ev e;

    public CastEv(Ev e, DType t) {
      super(t);
      this.e = e;
    }

    @Override
    public Vec eval(Batch b) {
      Vec a = e.eval(b);
      if (a.type == type && type != DType.SYMBOL) {
        return a;
      }
      Vec o = out(b.size);
      for (int i = 0; i < b.size; i++) {
        if (a.isNull(i)) {
          o.setNull(i);
          continue;
        }
        switch (type) {
          case DOUBLE -> o.d[i] = a.type == DType.STRING || a.type == DType.SYMBOL ? Double.parseDouble(a.str(i).trim()) : a.num(i);
          case STRING, SYMBOL -> {
            if (type == DType.SYMBOL) {
              throw new IllegalArgumentException("cannot cast to SYMBOL");
            }
            o.o[i] = a.type == DType.DOUBLE ? fmtDouble(a.d[i]) : a.str(i);
          }
          case LONG -> o.l[i] = switch (a.type) {
            case DOUBLE -> (long) Math.rint(a.d[i]);
            case STRING, SYMBOL -> Long.parseLong(a.str(i).trim());
            default -> a.l[i];
          };
          case TIMESTAMP -> o.l[i] = switch (a.type) {
            case STRING, SYMBOL -> Ts.parse(a.str(i));
            case DOUBLE -> (long) a.d[i];
            default -> a.l[i];
          };
          case BOOL -> o.l[i] = switch (a.type) {
            case STRING, SYMBOL -> Boolean.parseBoolean(a.str(i).trim()) || a.str(i).trim().equals("1") ? 1 : 0;
            case DOUBLE -> a.d[i] != 0 ? 1 : 0;
            default -> a.l[i] != 0 ? 1 : 0;
          };
        }
      }
      return o;
    }
  }

  static String fmtDouble(double d) {
    if (d == Math.rint(d) && Math.abs(d) < 1e15) {
      return Long.toString((long) d) + ".0";
    }
    return Double.toString(d);
  }
}
