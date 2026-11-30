package io.chronovault.core;

/** Physical column types. */
public enum ColumnType {
  TIMESTAMP_NS(8),
  SYMBOL(4),
  DOUBLE(8),
  LONG(8),
  INT(4),
  BOOLEAN(1),
  BYTE(1),
  VARCHAR(-1);

  public final int width;

  ColumnType(int width) {
    this.width = width;
  }

  public boolean fixed() {
    return width > 0;
  }

  public static ColumnType parse(String s) {
    String u = s.trim().toUpperCase();
    return switch (u) {
      case "TIMESTAMP", "TIMESTAMP_NS" -> TIMESTAMP_NS;
      case "SYMBOL" -> SYMBOL;
      case "DOUBLE", "FLOAT", "FLOAT8" -> DOUBLE;
      case "LONG", "BIGINT", "INT8" -> LONG;
      case "INT", "INTEGER", "INT4" -> INT;
      case "BOOLEAN", "BOOL" -> BOOLEAN;
      case "BYTE" -> BYTE;
      case "VARCHAR", "STRING", "TEXT" -> VARCHAR;
      default -> throw new IllegalArgumentException("unknown type " + s);
    };
  }
}
