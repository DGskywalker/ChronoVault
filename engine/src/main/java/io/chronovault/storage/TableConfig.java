package io.chronovault.storage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Per-table options persisted in _schema.json. */
public final class TableConfig {
  public List<String> keyColumns = new ArrayList<>();
  public boolean dedup = false;
  public int sealAfterDays = 2;
  public boolean fsync = false;
  public String qualityYaml = null;

  public Map<String, Object> toJson() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("key", keyColumns);
    m.put("dedup", dedup);
    m.put("seal_after_days", (long) sealAfterDays);
    m.put("fsync", fsync);
    m.put("quality", qualityYaml);
    return m;
  }

  @SuppressWarnings("unchecked")
  public static TableConfig fromJson(Map<String, Object> m) {
    TableConfig c = new TableConfig();
    if (m == null) {
      return c;
    }
    if (m.get("key") instanceof List<?> l) {
      for (Object o : l) {
        c.keyColumns.add(o.toString());
      }
    }
    c.dedup = Boolean.TRUE.equals(m.get("dedup"));
    if (m.get("seal_after_days") instanceof Number n) {
      c.sealAfterDays = n.intValue();
    }
    c.fsync = Boolean.TRUE.equals(m.get("fsync"));
    c.qualityYaml = (String) m.get("quality");
    return c;
  }
}
