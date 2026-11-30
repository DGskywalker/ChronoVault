package io.chronovault.sql;

import java.util.List;

/** SQL abstract syntax tree (records give structural equality used by the planner). */
public final class Ast {
  private Ast() {}

  public sealed interface Expr
      permits Lit, Col, Bin, Un, Fn, Case, Cast, In, Between, IsNull, Star, Like {}

  /** Literal: value is Long, Double, String, Boolean, or null; interval literals are Long ns. */
  public record Lit(Object value, boolean interval) implements Expr {
    public Lit(Object value) {
      this(value, false);
    }
  }

  public record Col(String qualifier, String name) implements Expr {}

  public record Bin(String op, Expr l, Expr r) implements Expr {}

  public record Un(String op, Expr e) implements Expr {}

  public record Fn(String name, List<Expr> args, boolean star, boolean distinct, Over over) implements Expr {}

  public record Case(Expr operand, List<Expr[]> whens, Expr otherwise) implements Expr {
    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Case c) || !java.util.Objects.equals(operand, c.operand)
          || !java.util.Objects.equals(otherwise, c.otherwise) || whens.size() != c.whens.size()) {
        return false;
      }
      for (int i = 0; i < whens.size(); i++) {
        if (!java.util.Arrays.equals(whens.get(i), c.whens.get(i))) {
          return false;
        }
      }
      return true;
    }

    @Override
    public int hashCode() {
      return java.util.Objects.hash(operand, otherwise, whens.size());
    }
  }

  public record Cast(Expr e, String type) implements Expr {}

  public record In(Expr e, List<Expr> list, boolean not) implements Expr {}

  public record Between(Expr e, Expr lo, Expr hi, boolean not) implements Expr {}

  public record IsNull(Expr e, boolean not) implements Expr {}

  public record Like(Expr e, Expr pattern, boolean not) implements Expr {}

  public record Star(String qualifier) implements Expr {}

  public record OrderItem(Expr e, boolean desc, Boolean nullsFirst) {}

  /** Window: frame kinds ROWS/RANGE with preceding amount (null = unbounded). */
  public record Over(List<Expr> partitionBy, List<OrderItem> orderBy, String frame, Long preceding, boolean explicitFrame) {}

  public record SelectItem(Expr e, String alias) {}

  public record TableRef(String name, String alias) {}

  public record Join(String kind, TableRef table, List<Expr[]> on, Long tolerance, Long lo, Long hi) {
    @Override
    public boolean equals(Object o) {
      return this == o;
    }

    @Override
    public int hashCode() {
      return System.identityHashCode(this);
    }
  }

  public sealed interface Stmt
      permits Select, CreateTable, Insert, Retract, CreateSnapshot, VerifySnapshot, VerifyTable,
          ProveRow, Repair, Explain, SetStmt, ShowTables, Seal, ExportCold, Describe, ShowSnapshots,
          VerifyLog {}

  public record Select(
      boolean distinct,
      List<SelectItem> items,
      TableRef from,
      Join join,
      Expr where,
      Expr asOfKnowledge,
      Expr[] versionsBetween,
      String latestOnTs,
      List<Expr> latestPartitionBy,
      Long sampleBy,
      String fill,
      List<Expr> groupBy,
      List<OrderItem> orderBy,
      Long limit,
      Long offset)
      implements Stmt {}

  public record ColumnSpec(String name, String type) {}

  public record CreateTable(String name, List<ColumnSpec> cols, List<String> key, boolean dedup, Integer sealDays, String qualityYamlPath) implements Stmt {}

  public record Insert(String table, List<String> cols, List<List<Expr>> rows, String kind, String reason, String note) implements Stmt {}

  public record Retract(String table, List<List<Expr>> keys, String reason, String note) implements Stmt {}

  public record CreateSnapshot(String name, Expr asOf, List<String> tables) implements Stmt {}

  public record VerifySnapshot(String hash) implements Stmt {}

  public record VerifyTable(String table) implements Stmt {}

  public record VerifyLog() implements Stmt {}

  public record ProveRow(String table, List<Expr> key, Expr asOf) implements Stmt {}

  public record Repair(String table, Expr where, String reason, String note) implements Stmt {}

  public record Explain(Stmt stmt) implements Stmt {}

  public record SetStmt(String name, String value) implements Stmt {}

  public record ShowTables() implements Stmt {}

  public record ShowSnapshots() implements Stmt {}

  public record Seal(String table, Integer days) implements Stmt {}

  public record ExportCold(String table, String partition, boolean evict) implements Stmt {}

  public record Describe(String table) implements Stmt {}
}
