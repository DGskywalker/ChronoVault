package io.chronovault.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal JSON reader/writer (deterministic key order = insertion order). */
public final class Json {
  private Json() {}

  public static String write(Object o) {
    StringBuilder sb = new StringBuilder();
    write(sb, o);
    return sb.toString();
  }

  @SuppressWarnings("unchecked")
  public static void write(StringBuilder sb, Object o) {
    if (o == null) {
      sb.append("null");
    } else if (o instanceof String s) {
      quote(sb, s);
    } else if (o instanceof Double d) {
      if (d.isNaN() || d.isInfinite()) {
        sb.append("null");
      } else if (d == Math.rint(d) && Math.abs(d) < 1e15) {
        sb.append(d.longValue()).append(".0");
      } else {
        sb.append(d);
      }
    } else if (o instanceof Float f) {
      write(sb, (double) f);
    } else if (o instanceof Number || o instanceof Boolean) {
      sb.append(o);
    } else if (o instanceof Map<?, ?> m) {
      sb.append('{');
      boolean first = true;
      for (Map.Entry<?, ?> e : m.entrySet()) {
        if (!first) {
          sb.append(',');
        }
        first = false;
        quote(sb, String.valueOf(e.getKey()));
        sb.append(':');
        write(sb, e.getValue());
      }
      sb.append('}');
    } else if (o instanceof Iterable<?> it) {
      sb.append('[');
      boolean first = true;
      for (Object x : it) {
        if (!first) {
          sb.append(',');
        }
        first = false;
        write(sb, x);
      }
      sb.append(']');
    } else if (o instanceof long[] la) {
      List<Object> l = new ArrayList<>();
      for (long x : la) {
        l.add(x);
      }
      write(sb, l);
    } else if (o instanceof double[] da) {
      List<Object> l = new ArrayList<>();
      for (double x : da) {
        l.add(x);
      }
      write(sb, l);
    } else if (o instanceof Object[] oa) {
      write(sb, java.util.Arrays.asList(oa));
    } else {
      quote(sb, o.toString());
    }
  }

  public static void quote(StringBuilder sb, String s) {
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    sb.append('"');
  }

  public static Object parse(String s) {
    Parser p = new Parser(s);
    p.ws();
    Object o = p.value();
    p.ws();
    if (p.i != s.length()) {
      throw new IllegalArgumentException("trailing JSON at " + p.i);
    }
    return o;
  }

  @SuppressWarnings("unchecked")
  public static Map<String, Object> parseObject(String s) {
    return (Map<String, Object>) parse(s);
  }

  private static final class Parser {
    final String s;
    int i;

    Parser(String s) {
      this.s = s;
    }

    void ws() {
      while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
        i++;
      }
    }

    Object value() {
      char c = s.charAt(i);
      switch (c) {
        case '{':
          {
            i++;
            Map<String, Object> m = new LinkedHashMap<>();
            ws();
            if (s.charAt(i) == '}') {
              i++;
              return m;
            }
            while (true) {
              ws();
              String k = str();
              ws();
              expect(':');
              ws();
              m.put(k, value());
              ws();
              if (s.charAt(i) == ',') {
                i++;
                continue;
              }
              expect('}');
              return m;
            }
          }
        case '[':
          {
            i++;
            List<Object> l = new ArrayList<>();
            ws();
            if (s.charAt(i) == ']') {
              i++;
              return l;
            }
            while (true) {
              ws();
              l.add(value());
              ws();
              if (s.charAt(i) == ',') {
                i++;
                continue;
              }
              expect(']');
              return l;
            }
          }
        case '"':
          return str();
        case 't':
          i += 4;
          return Boolean.TRUE;
        case 'f':
          i += 5;
          return Boolean.FALSE;
        case 'n':
          i += 4;
          return null;
        default:
          return num();
      }
    }

    void expect(char c) {
      if (s.charAt(i) != c) {
        throw new IllegalArgumentException("expected " + c + " at " + i);
      }
      i++;
    }

    String str() {
      expect('"');
      StringBuilder sb = new StringBuilder();
      while (true) {
        char c = s.charAt(i++);
        if (c == '"') {
          return sb.toString();
        }
        if (c == '\\') {
          char e = s.charAt(i++);
          switch (e) {
            case 'n' -> sb.append('\n');
            case 'r' -> sb.append('\r');
            case 't' -> sb.append('\t');
            case 'b' -> sb.append('\b');
            case 'f' -> sb.append('\f');
            case 'u' -> {
              sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
              i += 4;
            }
            default -> sb.append(e);
          }
        } else {
          sb.append(c);
        }
      }
    }

    Object num() {
      int st = i;
      boolean dbl = false;
      while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
        char c = s.charAt(i);
        if (c == '.' || c == 'e' || c == 'E') {
          dbl = true;
        }
        i++;
      }
      String t = s.substring(st, i);
      if (dbl) {
        return Double.parseDouble(t);
      }
      return Long.parseLong(t);
    }
  }
}
