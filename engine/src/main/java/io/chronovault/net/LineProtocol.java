package io.chronovault.net;

import io.chronovault.bitemporal.ReasonCode;
import io.chronovault.bitemporal.WriteKind;
import io.chronovault.core.ColumnDef;
import io.chronovault.core.ColumnType;
import io.chronovault.core.Ts;
import io.chronovault.db.Database;
import io.chronovault.plan.Session;
import io.chronovault.storage.ColumnBatch;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableConfig;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * InfluxDB-style line protocol: {@code table,tag=v field=1.5,n=3i,s="x",b=t 1709285400000000000}.
 * Tags become SYMBOL columns, floats DOUBLE, {@code i}-suffixed integers LONG, quoted strings
 * VARCHAR and booleans BOOLEAN. Unknown tables are created on first sight; the trailing timestamp
 * (ns) is valid time and defaults to now.
 */
public final class LineProtocol {
  public record Line(String table, Map<String, String> tags, Map<String, Object> fields, Long ts) {}

  public static final class ParseException extends RuntimeException {
    public ParseException(String m) {
      super(m);
    }
  }

  private LineProtocol() {}

  public static Line parse(String line) {
    int n = line.length();
    int i = 0;
    StringBuilder sb = new StringBuilder();
    // measurement
    while (i < n && line.charAt(i) != ',' && line.charAt(i) != ' ') {
      char c = line.charAt(i);
      if (c == '\\' && i + 1 < n) {
        c = line.charAt(++i);
      }
      sb.append(c);
      i++;
    }
    String table = sb.toString();
    if (table.isEmpty()) {
      throw new ParseException("missing table name");
    }
    Map<String, String> tags = new LinkedHashMap<>();
    while (i < n && line.charAt(i) == ',') {
      i++;
      int[] pos = {i};
      String k = token(line, pos, '=');
      i = pos[0] + 1;
      pos[0] = i;
      String v = tokenUntil(line, pos, ", ");
      i = pos[0];
      tags.put(k, v);
    }
    if (i >= n || line.charAt(i) != ' ') {
      throw new ParseException("missing fields");
    }
    i++;
    Map<String, Object> fields = new LinkedHashMap<>();
    while (i < n) {
      int[] pos = {i};
      String k = token(line, pos, '=');
      i = pos[0] + 1;
      if (i >= n) {
        throw new ParseException("missing value for " + k);
      }
      Object v;
      if (line.charAt(i) == '"') {
        StringBuilder s = new StringBuilder();
        i++;
        while (i < n && line.charAt(i) != '"') {
          char c = line.charAt(i);
          if (c == '\\' && i + 1 < n) {
            c = line.charAt(++i);
          }
          s.append(c);
          i++;
        }
        if (i >= n) {
          throw new ParseException("unterminated string");
        }
        i++;
        v = s.toString();
      } else {
        int st = i;
        while (i < n && line.charAt(i) != ',' && line.charAt(i) != ' ') {
          i++;
        }
        v = scalar(line.substring(st, i));
      }
      fields.put(k, v);
      if (i < n && line.charAt(i) == ',') {
        i++;
        continue;
      }
      break;
    }
    if (fields.isEmpty()) {
      throw new ParseException("no fields");
    }
    Long ts = null;
    if (i < n && line.charAt(i) == ' ') {
      String t = line.substring(i + 1).trim();
      if (!t.isEmpty()) {
        try {
          ts = Long.parseLong(t);
        } catch (NumberFormatException e) {
          throw new ParseException("bad timestamp " + t);
        }
      }
    }
    return new Line(table, tags, fields, ts);
  }

  private static Object scalar(String s) {
    if (s.isEmpty()) {
      throw new ParseException("empty value");
    }
    switch (s) {
      case "t", "T", "true", "True", "TRUE" -> {
        return Boolean.TRUE;
      }
      case "f", "F", "false", "False", "FALSE" -> {
        return Boolean.FALSE;
      }
      default -> {}
    }
    try {
      if (s.endsWith("i") || s.endsWith("u")) {
        return Long.parseLong(s.substring(0, s.length() - 1));
      }
      return Double.parseDouble(s);
    } catch (NumberFormatException e) {
      throw new ParseException("bad value " + s);
    }
  }

  private static String token(String line, int[] pos, char stop) {
    StringBuilder sb = new StringBuilder();
    int i = pos[0];
    while (i < line.length() && line.charAt(i) != stop) {
      char c = line.charAt(i);
      if (c == '\\' && i + 1 < line.length()) {
        c = line.charAt(++i);
      }
      sb.append(c);
      i++;
    }
    if (i >= line.length()) {
      throw new ParseException("expected '" + stop + "'");
    }
    pos[0] = i;
    return sb.toString();
  }

  private static String tokenUntil(String line, int[] pos, String stops) {
    StringBuilder sb = new StringBuilder();
    int i = pos[0];
    while (i < line.length() && stops.indexOf(line.charAt(i)) < 0) {
      char c = line.charAt(i);
      if (c == '\\' && i + 1 < line.length()) {
        c = line.charAt(++i);
      }
      sb.append(c);
      i++;
    }
    pos[0] = i;
    return sb.toString();
  }

  static ColumnType typeOf(Object v) {
    return switch (v) {
      case Boolean b -> ColumnType.BOOLEAN;
      case Long l -> ColumnType.LONG;
      case Double d -> ColumnType.DOUBLE;
      default -> ColumnType.VARCHAR;
    };
  }

  /** Result of applying a set of lines. */
  public record WriteResult(long lines, long rows, long errors, List<String> messages) {}

  /** Parses, groups by table, auto-creates tables and commits each group through the session. */
  public static WriteResult write(Session s, List<String> lines) {
    Database db = s.db;
    Map<String, List<Line>> byTable = new LinkedHashMap<>();
    List<String> msgs = new ArrayList<>();
    long errors = 0;
    long count = 0;
    for (String raw : lines) {
      String l = raw.strip();
      if (l.isEmpty() || l.startsWith("#")) {
        continue;
      }
      count++;
      try {
        Line p = parse(l);
        byTable.computeIfAbsent(p.table(), k -> new ArrayList<>()).add(p);
      } catch (ParseException e) {
        errors++;
        if (msgs.size() < 20) {
          msgs.add("line " + count + ": " + e.getMessage());
        }
      }
    }
    long rows = 0;
    long now = Ts.nowNs();
    for (Map.Entry<String, List<Line>> e : byTable.entrySet()) {
      String name = e.getKey();
      List<Line> ls = e.getValue();
      Table t;
      synchronized (db) {
        if (!db.hasTable(name)) {
          Map<String, ColumnType> cols = new LinkedHashMap<>();
          for (Line l : ls) {
            l.tags().keySet().forEach(k -> cols.putIfAbsent(k, ColumnType.SYMBOL));
            l.fields().forEach((k, v) -> cols.putIfAbsent(k, typeOf(v)));
          }
          List<ColumnDef> defs = new ArrayList<>();
          cols.forEach((k, v) -> defs.add(new ColumnDef(k, v)));
          db.createTable(name, defs, new TableConfig());
        }
        t = db.table(name);
      }
      ColumnBatch b = new ColumnBatch(t.schema, ls.size());
      int vt = t.schema.validTs();
      for (Line l : ls) {
        int r = b.newRow();
        try {
          for (Map.Entry<String, String> tag : l.tags().entrySet()) {
            setChecked(b, tag.getKey(), r, tag.getValue());
          }
          for (Map.Entry<String, Object> f : l.fields().entrySet()) {
            setChecked(b, f.getKey(), r, f.getValue());
          }
          b.set(vt, r, l.ts() == null ? now : l.ts());
        } catch (RuntimeException ex) {
          b.size--;
          errors++;
          if (msgs.size() < 20) {
            msgs.add(name + ": " + ex.getMessage());
          }
        }
      }
      if (b.size > 0) {
        s.commit(name, b, WriteKind.INSERT, ReasonCode.NONE, null);
        rows += b.size;
      }
    }
    return new WriteResult(count, rows, errors, msgs);
  }

  private static void setChecked(ColumnBatch b, String col, int r, Object v) {
    int c = b.schema.indexOf(col);
    if (c < 0 || c >= b.schema.userCount()) {
      throw new ParseException("unknown column " + col);
    }
    ColumnType t = b.schema.get(c).type();
    if (t == ColumnType.DOUBLE && !(v instanceof Number)
        || (t == ColumnType.LONG || t == ColumnType.INT) && !(v instanceof Long)
        || t == ColumnType.BOOLEAN && !(v instanceof Boolean)) {
      throw new ParseException("type mismatch for " + col + ": " + v);
    }
    b.set(c, r, v);
  }
}
