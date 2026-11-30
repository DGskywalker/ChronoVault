package io.chronovault.sql;

public record Token(Kind kind, String text, int pos) {
  public enum Kind { IDENT, QIDENT, STRING, NUMBER, DURATION, OP, EOF }

  public boolean is(String kw) {
    return (kind == Kind.IDENT || kind == Kind.OP) && text.equalsIgnoreCase(kw);
  }
}
