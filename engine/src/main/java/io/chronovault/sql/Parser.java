package io.chronovault.sql;

import io.chronovault.core.Ts;
import io.chronovault.sql.Ast.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Recursive-descent statement parser with a Pratt expression parser. */
public final class Parser {
  private static final Set<String> RESERVED = Set.of(
      "where", "asof", "window", "as", "latest", "sample", "group", "order", "limit", "versions",
      "join", "on", "left", "inner", "tolerance", "range", "offset", "fill", "from", "select",
      "and", "or", "not", "union", "having", "by");

  private final List<Token> toks;
  private int p;

  private Parser(String sql) {
    this.toks = Lexer.lex(sql);
  }

  public static Stmt parse(String sql) {
    Parser ps = new Parser(sql);
    Stmt s = ps.statement();
    ps.accept(";");
    if (ps.peek().kind() != Token.Kind.EOF) {
      throw new SqlException("unexpected '" + ps.peek().text() + "'", ps.peek().pos());
    }
    return s;
  }

  public static Expr parseExpr(String sql) {
    Parser ps = new Parser(sql);
    return ps.expr(0);
  }

  // ------------------------------------------------------------------ token helpers

  private Token peek() {
    return toks.get(p);
  }

  private Token peek(int k) {
    return toks.get(Math.min(p + k, toks.size() - 1));
  }

  private Token next() {
    return toks.get(p++);
  }

  private boolean at(String kw) {
    return peek().is(kw);
  }

  private boolean accept(String kw) {
    if (at(kw)) {
      p++;
      return true;
    }
    return false;
  }

  private void expect(String kw) {
    if (!accept(kw)) {
      throw new SqlException("expected " + kw + " but found '" + peek().text() + "'", peek().pos());
    }
  }

  private String ident() {
    Token t = next();
    if (t.kind() != Token.Kind.IDENT && t.kind() != Token.Kind.QIDENT) {
      throw new SqlException("expected identifier, found '" + t.text() + "'", t.pos());
    }
    return t.kind() == Token.Kind.QIDENT ? t.text() : t.text().toLowerCase();
  }

  private String identOrString() {
    Token t = peek();
    if (t.kind() == Token.Kind.STRING) {
      p++;
      return t.text();
    }
    return ident();
  }

  private String string() {
    Token t = next();
    if (t.kind() != Token.Kind.STRING) {
      throw new SqlException("expected string literal", t.pos());
    }
    return t.text();
  }

  private long duration() {
    Token t = next();
    if (t.kind() == Token.Kind.DURATION) {
      return Ts.parseInterval(t.text());
    }
    if (t.kind() == Token.Kind.STRING) {
      return Ts.parseInterval(t.text());
    }
    if (t.kind() == Token.Kind.NUMBER && peek().kind() == Token.Kind.IDENT) {
      return Ts.parseInterval(t.text() + next().text());
    }
    throw new SqlException("expected duration such as 1m", t.pos());
  }

  private long integer() {
    Token t = next();
    if (t.kind() != Token.Kind.NUMBER) {
      throw new SqlException("expected integer", t.pos());
    }
    return Long.parseLong(t.text());
  }

  // ------------------------------------------------------------------ statements

  private Stmt statement() {
    if (accept("explain")) {
      return new Explain(statement());
    }
    if (at("select")) {
      return select();
    }
    if (accept("create")) {
      if (accept("table")) {
        return createTable();
      }
      if (accept("snapshot")) {
        String name = identOrString();
        Expr asOf = null;
        List<String> tables = new ArrayList<>();
        if (accept("as")) {
          expect("of");
          expect("knowledge");
          asOf = expr(0);
        }
        if (accept("tables")) {
          do {
            tables.add(ident());
          } while (accept(","));
        }
        return new CreateSnapshot(name, asOf, tables);
      }
      throw new SqlException("expected TABLE or SNAPSHOT after CREATE", peek().pos());
    }
    if (accept("verify")) {
      if (accept("snapshot")) {
        return new VerifySnapshot(identOrString());
      }
      if (accept("table")) {
        return new VerifyTable(ident());
      }
      if (accept("log")) {
        return new VerifyLog();
      }
      throw new SqlException("expected SNAPSHOT, TABLE or LOG after VERIFY", peek().pos());
    }
    if (accept("prove")) {
      expect("row");
      String t = ident();
      expect("(");
      List<Expr> key = new ArrayList<>();
      do {
        key.add(expr(0));
      } while (accept(","));
      expect(")");
      Expr asOf = null;
      if (accept("as")) {
        expect("of");
        expect("knowledge");
        asOf = expr(0);
      }
      return new ProveRow(t, key, asOf);
    }
    if (accept("repair")) {
      String t = ident();
      Expr where = accept("where") ? expr(0) : null;
      expect("reason");
      String reason = ident().toUpperCase();
      String note = peek().kind() == Token.Kind.STRING ? string() : null;
      return new Repair(t, where, reason, note);
    }
    if (accept("insert")) {
      expect("into");
      String t = ident();
      List<String> cols = new ArrayList<>();
      if (accept("(")) {
        do {
          cols.add(ident());
        } while (accept(","));
        expect(")");
      }
      String kind = "INSERT";
      String reason = null;
      String note = null;
      if (accept("correction")) {
        kind = "CORRECTION";
        reason = ident().toUpperCase();
        if (peek().kind() == Token.Kind.STRING) {
          note = string();
        }
      }
      expect("values");
      List<List<Expr>> rows = new ArrayList<>();
      do {
        expect("(");
        List<Expr> r = new ArrayList<>();
        do {
          r.add(expr(0));
        } while (accept(","));
        expect(")");
        rows.add(r);
      } while (accept(","));
      return new Insert(t, cols, rows, kind, reason, note);
    }
    if (accept("retract")) {
      expect("from");
      String t = ident();
      expect("key");
      List<List<Expr>> keys = new ArrayList<>();
      do {
        expect("(");
        List<Expr> r = new ArrayList<>();
        do {
          r.add(expr(0));
        } while (accept(","));
        expect(")");
        keys.add(r);
      } while (accept(","));
      expect("reason");
      String reason = ident().toUpperCase();
      String note = peek().kind() == Token.Kind.STRING ? string() : null;
      return new Retract(t, keys, reason, note);
    }
    if (accept("set")) {
      String n = ident();
      accept("=");
      Token v = next();
      return new SetStmt(n, v.text());
    }
    if (accept("show")) {
      if (accept("tables")) {
        return new ShowTables();
      }
      if (accept("snapshots")) {
        return new ShowSnapshots();
      }
      throw new SqlException("expected TABLES or SNAPSHOTS", peek().pos());
    }
    if (accept("seal")) {
      String t = ident();
      Integer days = null;
      if (accept("older")) {
        expect("than");
        days = (int) integer();
        accept("days");
        accept("day");
      }
      return new Seal(t, days);
    }
    if (accept("export")) {
      expect("cold");
      String t = ident();
      String part = accept("partition") ? identOrString() : null;
      boolean evict = accept("evict");
      return new ExportCold(t, part, evict);
    }
    if (accept("describe")) {
      return new Describe(ident());
    }
    throw new SqlException("unknown statement '" + peek().text() + "'", peek().pos());
  }

  private Stmt createTable() {
    String name = ident();
    expect("(");
    List<ColumnSpec> cols = new ArrayList<>();
    do {
      String cn = ident();
      String ty = ident();
      cols.add(new ColumnSpec(cn, ty.toUpperCase()));
    } while (accept(","));
    expect(")");
    List<String> key = new ArrayList<>();
    boolean dedup = false;
    Integer seal = null;
    String quality = null;
    while (true) {
      if (accept("key")) {
        expect("(");
        do {
          key.add(ident());
        } while (accept(","));
        expect(")");
      } else if (accept("dedup")) {
        dedup = true;
      } else if (accept("seal")) {
        expect("after");
        seal = (int) integer();
        accept("days");
        accept("day");
      } else if (accept("quality")) {
        quality = string();
      } else if (accept("partition")) {
        expect("by");
        ident();
      } else if (accept("timestamp")) {
        expect("(");
        ident();
        expect(")");
      } else {
        break;
      }
    }
    return new CreateTable(name, cols, key, dedup, seal, quality);
  }

  private boolean atAsOfKnowledge() {
    return at("as") && peek(1).is("of") && peek(2).is("knowledge");
  }

  private Select select() {
    expect("select");
    boolean distinct = accept("distinct");
    List<SelectItem> items = new ArrayList<>();
    do {
      if (at("*")) {
        p++;
        items.add(new SelectItem(new Star(null), null));
        continue;
      }
      if (peek().kind() == Token.Kind.IDENT && peek(1).is(".") && peek(2).is("*")) {
        String q = ident();
        p += 2;
        items.add(new SelectItem(new Star(q), null));
        continue;
      }
      Expr e = expr(0);
      String alias = null;
      if (accept("as")) {
        alias = ident();
      } else if ((peek().kind() == Token.Kind.IDENT && !RESERVED.contains(peek().text().toLowerCase()))
          || peek().kind() == Token.Kind.QIDENT) {
        alias = ident();
      }
      items.add(new SelectItem(e, alias));
    } while (accept(","));
    TableRef from = null;
    Join join = null;
    Expr where = null;
    Expr asOf = null;
    Expr[] versions = null;
    String latestTs = null;
    List<Expr> latestBy = null;
    Long sample = null;
    String fill = null;
    List<Expr> groupBy = new ArrayList<>();
    List<OrderItem> orderBy = new ArrayList<>();
    Long limit = null;
    Long offset = null;
    if (accept("from")) {
      from = tableRef();
      if (at("asof") || at("window") || (at("left") && peek(1).is("asof"))) {
        accept("left");
        String kind = next().text().toUpperCase();
        expect("join");
        TableRef rt = tableRef();
        List<Expr[]> on = new ArrayList<>();
        if (accept("on")) {
          if (at("(")) {
            p++;
            do {
              String c = ident();
              on.add(new Expr[] {new Col(null, c), new Col(null, c)});
            } while (accept(","));
            expect(")");
          } else {
            Expr cond = expr(0);
            collectEq(cond, on);
          }
        }
        Long tol = null;
        Long lo = null;
        Long hi = null;
        if (accept("tolerance")) {
          tol = duration();
        }
        if (kind.equals("WINDOW")) {
          expect("range");
          expect("between");
          lo = duration();
          expect("preceding");
          expect("and");
          hi = duration();
          expect("following");
        }
        join = new Join(kind, rt, on, tol, lo, hi);
      }
    }
    while (true) {
      if (atAsOfKnowledge()) {
        p += 3;
        asOf = expr(5);
      } else if (accept("versions")) {
        expect("between");
        Expr a = expr(5);
        expect("and");
        Expr b = expr(5);
        versions = new Expr[] {a, b};
      } else if (accept("where")) {
        where = expr(0);
      } else if (accept("latest")) {
        expect("on");
        latestTs = ident();
        expect("partition");
        expect("by");
        latestBy = new ArrayList<>();
        do {
          latestBy.add(expr(0));
        } while (accept(","));
      } else if (accept("sample")) {
        expect("by");
        sample = duration();
        if (accept("fill")) {
          expect("(");
          fill = ident().toUpperCase();
          expect(")");
        }
        if (accept("align")) {
          expect("to");
          ident();
        }
      } else if (accept("group")) {
        expect("by");
        do {
          groupBy.add(expr(0));
        } while (accept(","));
      } else if (accept("order")) {
        expect("by");
        do {
          Expr e = expr(0);
          boolean desc = false;
          if (accept("desc")) {
            desc = true;
          } else {
            accept("asc");
          }
          Boolean nf = null;
          if (accept("nulls")) {
            nf = accept("first");
            if (!nf) {
              expect("last");
            }
          }
          orderBy.add(new OrderItem(e, desc, nf));
        } while (accept(","));
      } else if (accept("limit")) {
        boolean neg = accept("-");
        limit = integer() * (neg ? -1 : 1);
        if (accept("offset")) {
          offset = integer();
        } else if (accept(",")) {
          long hi = integer();
          offset = limit;
          limit = hi - limit;
        }
      } else {
        break;
      }
    }
    return new Select(distinct, items, from, join, where, asOf, versions, latestTs, latestBy, sample,
        fill, groupBy, orderBy, limit, offset);
  }

  private void collectEq(Expr e, List<Expr[]> out) {
    if (e instanceof Bin b && b.op().equals("AND")) {
      collectEq(b.l(), out);
      collectEq(b.r(), out);
    } else if (e instanceof Bin b && b.op().equals("=")) {
      out.add(new Expr[] {b.l(), b.r()});
    } else if (e instanceof Bin b && (b.op().equals(">=") || b.op().equals("<="))) {
      // ASOF time inequality (DuckDB style) is implied
    } else {
      throw new SqlException("join condition must be equalities combined with AND");
    }
  }

  private TableRef tableRef() {
    String n = ident();
    String alias = null;
    if (!atAsOfKnowledge() && accept("as")) {
      alias = ident();
    } else if (peek().kind() == Token.Kind.IDENT && !RESERVED.contains(peek().text().toLowerCase())) {
      alias = ident();
    }
    return new TableRef(n, alias);
  }

  // ------------------------------------------------------------------ expressions (Pratt)

  private static int infixPrec(Token t) {
    if (t.kind() != Token.Kind.OP && t.kind() != Token.Kind.IDENT) {
      return -1;
    }
    String s = t.text().toLowerCase();
    return switch (s) {
      case "or" -> 1;
      case "and" -> 2;
      case "=", "!=", "<>", "<", "<=", ">", ">=", "is", "in", "between", "like", "not" -> 4;
      case "+", "-", "||" -> 5;
      case "*", "/", "%" -> 6;
      case "::" -> 8;
      default -> -1;
    };
  }

  Expr expr(int minPrec) {
    Expr left = prefix();
    while (true) {
      Token t = peek();
      int prec = infixPrec(t);
      if (prec < 0 || prec <= minPrec) {
        break;
      }
      String op = t.text().toLowerCase();
      if (op.equals("not")) {
        // NOT IN / NOT BETWEEN / NOT LIKE
        Token n2 = peek(1);
        if (!(n2.is("in") || n2.is("between") || n2.is("like"))) {
          break;
        }
        p++;
        left = postfixNot(left, true);
        continue;
      }
      p++;
      switch (op) {
        case "is" -> {
          boolean not = accept("not");
          expect("null");
          left = new IsNull(left, not);
        }
        case "in", "between", "like" -> {
          p--;
          left = postfixNot(left, false);
        }
        case "::" -> left = new Cast(left, ident().toUpperCase());
        default -> {
          Expr right = expr(prec);
          String o = op.equals("<>") ? "!=" : op.toUpperCase();
          left = new Bin(o, left, right);
        }
      }
    }
    return left;
  }

  private Expr postfixNot(Expr left, boolean not) {
    if (accept("in")) {
      expect("(");
      List<Expr> list = new ArrayList<>();
      do {
        list.add(expr(0));
      } while (accept(","));
      expect(")");
      return new In(left, list, not);
    }
    if (accept("between")) {
      Expr lo = expr(4);
      expect("and");
      Expr hi = expr(4);
      return new Between(left, lo, hi, not);
    }
    expect("like");
    return new Like(left, expr(4), not);
  }

  private Expr prefix() {
    Token t = next();
    switch (t.kind()) {
      case NUMBER -> {
        String s = t.text();
        if (s.contains(".") || s.contains("e") || s.contains("E")) {
          return new Lit(Double.parseDouble(s));
        }
        try {
          return new Lit(Long.parseLong(s));
        } catch (NumberFormatException e) {
          return new Lit(Double.parseDouble(s));
        }
      }
      case DURATION -> {
        return new Lit(Ts.parseInterval(t.text()), true);
      }
      case STRING -> {
        return new Lit(t.text());
      }
      case QIDENT -> {
        return columnOrQualified(t.text());
      }
      case OP -> {
        if (t.text().equals("(")) {
          Expr e = expr(0);
          expect(")");
          return e;
        }
        if (t.text().equals("-")) {
          Expr e = expr(7);
          if (e instanceof Lit l && l.value() instanceof Long v) {
            return new Lit(-v, l.interval());
          }
          if (e instanceof Lit l && l.value() instanceof Double v) {
            return new Lit(-v);
          }
          return new Un("-", e);
        }
        if (t.text().equals("+")) {
          return expr(7);
        }
        throw new SqlException("unexpected '" + t.text() + "'", t.pos());
      }
      case IDENT -> {
        String w = t.text().toLowerCase();
        switch (w) {
          case "null":
            return new Lit(null);
          case "true":
            return new Lit(Boolean.TRUE);
          case "false":
            return new Lit(Boolean.FALSE);
          case "not":
            return new Un("NOT", expr(3));
          case "case":
            return caseExpr();
          case "interval": {
            Token s = next();
            return new Lit(Ts.parseInterval(s.text().replace(" ", "")), true);
          }
          case "timestamp":
            if (peek().kind() == Token.Kind.STRING) {
              return new Cast(new Lit(next().text()), "TIMESTAMP");
            }
            break;
          case "cast": {
            expect("(");
            Expr e = expr(0);
            expect("as");
            String ty = ident().toUpperCase();
            expect(")");
            return new Cast(e, ty);
          }
          default:
            break;
        }
        if (at("(")) {
          return function(w);
        }
        return columnOrQualified(t.text());
      }
      default -> throw new SqlException("unexpected end of input", t.pos());
    }
  }

  private Expr columnOrQualified(String first) {
    if (at(".") && (peek(1).kind() == Token.Kind.IDENT || peek(1).kind() == Token.Kind.QIDENT)) {
      p++;
      String c = ident();
      return new Col(first.toLowerCase(), c);
    }
    return new Col(null, first.toLowerCase());
  }

  private Expr caseExpr() {
    Expr operand = at("when") ? null : expr(0);
    List<Expr[]> whens = new ArrayList<>();
    while (accept("when")) {
      Expr c = expr(0);
      expect("then");
      Expr v = expr(0);
      whens.add(new Expr[] {c, v});
    }
    Expr other = accept("else") ? expr(0) : null;
    expect("end");
    return new Case(operand, whens, other);
  }

  private Expr function(String name) {
    expect("(");
    List<Expr> args = new ArrayList<>();
    boolean star = false;
    boolean distinct = false;
    if (accept("*")) {
      star = true;
    } else if (!at(")")) {
      distinct = accept("distinct");
      do {
        args.add(expr(0));
      } while (accept(","));
    }
    expect(")");
    Over over = null;
    if (accept("over")) {
      expect("(");
      List<Expr> pb = new ArrayList<>();
      List<OrderItem> ob = new ArrayList<>();
      String frame = null;
      Long preceding = null;
      boolean explicit = false;
      if (accept("partition")) {
        expect("by");
        do {
          pb.add(expr(0));
        } while (accept(","));
      }
      if (accept("order")) {
        expect("by");
        do {
          Expr e = expr(0);
          boolean desc = accept("desc");
          if (!desc) {
            accept("asc");
          }
          ob.add(new OrderItem(e, desc, null));
        } while (accept(","));
      }
      if (at("rows") || at("range")) {
        explicit = true;
        frame = next().text().toUpperCase();
        expect("between");
        if (accept("unbounded")) {
          preceding = null;
        } else if (frame.equals("ROWS")) {
          preceding = integer();
        } else {
          preceding = duration();
        }
        expect("preceding");
        expect("and");
        expect("current");
        expect("row");
      }
      expect(")");
      over = new Over(pb, ob, frame, preceding, explicit);
    }
    return new Fn(name, args, star, distinct, over);
  }
}
