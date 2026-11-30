package io.chronovault.sql;

import java.util.ArrayList;
import java.util.List;

/** Hand-written SQL lexer. */
public final class Lexer {
  private Lexer() {}

  public static List<Token> lex(String s) {
    List<Token> out = new ArrayList<>();
    int i = 0;
    int n = s.length();
    while (i < n) {
      char c = s.charAt(i);
      if (Character.isWhitespace(c)) {
        i++;
        continue;
      }
      if (c == '-' && i + 1 < n && s.charAt(i + 1) == '-') {
        while (i < n && s.charAt(i) != '\n') {
          i++;
        }
        continue;
      }
      if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
        int e = s.indexOf("*/", i + 2);
        i = e < 0 ? n : e + 2;
        continue;
      }
      int st = i;
      if (Character.isLetter(c) || c == '_') {
        while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) {
          i++;
        }
        out.add(new Token(Token.Kind.IDENT, s.substring(st, i), st));
      } else if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1)))) {
        while (i < n && Character.isDigit(s.charAt(i))) {
          i++;
        }
        boolean frac = false;
        if (i < n && s.charAt(i) == '.' && !(i + 1 < n && s.charAt(i + 1) == '.')) {
          frac = true;
          i++;
          while (i < n && Character.isDigit(s.charAt(i))) {
            i++;
          }
        }
        if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')
            && i + 1 < n && (Character.isDigit(s.charAt(i + 1))
                || ((s.charAt(i + 1) == '-' || s.charAt(i + 1) == '+') && i + 2 < n && Character.isDigit(s.charAt(i + 2))))) {
          i += 2;
          while (i < n && Character.isDigit(s.charAt(i))) {
            i++;
          }
          out.add(new Token(Token.Kind.NUMBER, s.substring(st, i), st));
          continue;
        }
        int us = i;
        while (i < n && Character.isLetter(s.charAt(i))) {
          i++;
        }
        String unit = s.substring(us, i).toLowerCase();
        if (!unit.isEmpty()) {
          if (unit.matches("ns|us|ms|s|m|h|d|t|u") && !frac) {
            out.add(new Token(Token.Kind.DURATION, s.substring(st, i), st));
          } else {
            throw new SqlException("bad number literal '" + s.substring(st, i) + "'", st);
          }
        } else {
          out.add(new Token(Token.Kind.NUMBER, s.substring(st, i), st));
        }
      } else if (c == '\'') {
        StringBuilder sb = new StringBuilder();
        i++;
        while (true) {
          if (i >= n) {
            throw new SqlException("unterminated string", st);
          }
          char x = s.charAt(i);
          if (x == '\'') {
            if (i + 1 < n && s.charAt(i + 1) == '\'') {
              sb.append('\'');
              i += 2;
              continue;
            }
            i++;
            break;
          }
          sb.append(x);
          i++;
        }
        out.add(new Token(Token.Kind.STRING, sb.toString(), st));
      } else if (c == '"') {
        int e = s.indexOf('"', i + 1);
        if (e < 0) {
          throw new SqlException("unterminated identifier", st);
        }
        out.add(new Token(Token.Kind.QIDENT, s.substring(i + 1, e), st));
        i = e + 1;
      } else {
        String two = i + 1 < n ? s.substring(i, i + 2) : "";
        if (two.equals("::") || two.equals("<=") || two.equals(">=") || two.equals("<>")
            || two.equals("!=") || two.equals("||")) {
          out.add(new Token(Token.Kind.OP, two, st));
          i += 2;
        } else if ("(),.;*+-/%=<>".indexOf(c) >= 0) {
          out.add(new Token(Token.Kind.OP, String.valueOf(c), st));
          i++;
        } else {
          throw new SqlException("unexpected character '" + c + "'", st);
        }
      }
    }
    out.add(new Token(Token.Kind.EOF, "", n));
    return out;
  }
}
