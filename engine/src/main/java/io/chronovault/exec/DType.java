package io.chronovault.exec;

import io.chronovault.core.ColumnType;

/** Execution types. INT columns execute as LONG. */
public enum DType {
  BOOL,
  LONG,
  DOUBLE,
  TIMESTAMP,
  STRING,
  SYMBOL;

  public boolean numeric() {
    return this == LONG || this == DOUBLE || this == TIMESTAMP || this == BOOL;
  }

  public boolean longBacked() {
    return this == LONG || this == TIMESTAMP || this == BOOL || this == SYMBOL;
  }

  public static DType of(ColumnType t) {
    return switch (t) {
      case TIMESTAMP_NS -> TIMESTAMP;
      case SYMBOL -> SYMBOL;
      case DOUBLE -> DOUBLE;
      case LONG, INT, BYTE -> LONG;
      case BOOLEAN -> BOOL;
      case VARCHAR -> STRING;
    };
  }

  public static DType parse(String s) {
    return switch (s.toUpperCase()) {
      case "TIMESTAMP", "TIMESTAMP_NS" -> TIMESTAMP;
      case "DOUBLE", "FLOAT", "FLOAT8", "REAL" -> DOUBLE;
      case "LONG", "BIGINT", "INT", "INTEGER", "INT8", "INT4", "SHORT" -> LONG;
      case "VARCHAR", "STRING", "TEXT" -> STRING;
      case "SYMBOL" -> SYMBOL;
      case "BOOLEAN", "BOOL" -> BOOL;
      default -> throw new IllegalArgumentException("unknown type " + s);
    };
  }
}
