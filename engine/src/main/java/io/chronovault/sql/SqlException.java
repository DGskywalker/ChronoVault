package io.chronovault.sql;

public class SqlException extends RuntimeException {
  public final int pos;

  public SqlException(String msg, int pos) {
    super(pos >= 0 ? msg + " (at " + pos + ")" : msg);
    this.pos = pos;
  }

  public SqlException(String msg) {
    this(msg, -1);
  }
}
