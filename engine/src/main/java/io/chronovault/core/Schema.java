package io.chronovault.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Table schema: user columns followed by system columns. */
public final class Schema {
  public static final String VALID_TS = "valid_ts";
  public static final String KNOWN_FROM = "known_from";
  public static final String SEQ = "_seq";
  public static final String OP = "_op";
  public static final String QUALITY = "_quality";
  public static final String KNOWN_TO = "known_to";
  public static final List<String> SYSTEM =
      List.of(VALID_TS, KNOWN_FROM, SEQ, OP, QUALITY);

  private final List<ColumnDef> columns;
  private final Map<String, Integer> index = new LinkedHashMap<>();
  private final int userCount;

  /** @param user user columns (must not include system columns). */
  public Schema(List<ColumnDef> user) {
    List<ColumnDef> all = new ArrayList<>();
    for (ColumnDef c : user) {
      if (SYSTEM.contains(c.name())) {
        throw new IllegalArgumentException("reserved column name " + c.name());
      }
      all.add(new ColumnDef(c.name().toLowerCase(), c.type()));
    }
    userCount = all.size();
    all.add(new ColumnDef(VALID_TS, ColumnType.TIMESTAMP_NS));
    all.add(new ColumnDef(KNOWN_FROM, ColumnType.TIMESTAMP_NS));
    all.add(new ColumnDef(SEQ, ColumnType.LONG));
    all.add(new ColumnDef(OP, ColumnType.BYTE));
    all.add(new ColumnDef(QUALITY, ColumnType.INT));
    this.columns = Collections.unmodifiableList(all);
    for (int i = 0; i < all.size(); i++) {
      if (index.put(all.get(i).name(), i) != null) {
        throw new IllegalArgumentException("duplicate column " + all.get(i).name());
      }
    }
  }

  public List<ColumnDef> columns() {
    return columns;
  }

  public List<ColumnDef> userColumns() {
    return columns.subList(0, userCount);
  }

  public int userCount() {
    return userCount;
  }

  public int size() {
    return columns.size();
  }

  public ColumnDef get(int i) {
    return columns.get(i);
  }

  public int indexOf(String name) {
    Integer i = index.get(name.toLowerCase());
    return i == null ? -1 : i;
  }

  public int validTs() {
    return userCount;
  }

  public int knownFrom() {
    return userCount + 1;
  }

  public int seq() {
    return userCount + 2;
  }

  public int op() {
    return userCount + 3;
  }

  public int quality() {
    return userCount + 4;
  }
}
