package io.chronovault.storage;

import io.chronovault.core.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/** Contents of a partition's _meta.json. */
public final class PartitionMeta {
  public long rows;
  public long minTs = Long.MAX_VALUE;
  public long maxTs = Long.MIN_VALUE;
  public long minKf = Long.MAX_VALUE;
  public long maxKf = Long.MIN_VALUE;
  public boolean sealed;
  public long sealKf = Long.MIN_VALUE;
  public long sealRows;
  public String root;
  public boolean cold;
  public String coldKey;
  public boolean evicted;

  public Map<String, Object> toJson() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("rows", rows);
    m.put("min_ts", minTs);
    m.put("max_ts", maxTs);
    m.put("min_known_from", minKf);
    m.put("max_known_from", maxKf);
    m.put("sealed", sealed);
    m.put("seal_known_from", sealKf);
    m.put("seal_rows", sealRows);
    m.put("merkle_root", root);
    m.put("cold", cold);
    m.put("cold_key", coldKey);
    m.put("evicted", evicted);
    return m;
  }

  public static PartitionMeta fromJson(Map<String, Object> m) {
    PartitionMeta p = new PartitionMeta();
    p.rows = ((Number) m.get("rows")).longValue();
    p.minTs = ((Number) m.get("min_ts")).longValue();
    p.maxTs = ((Number) m.get("max_ts")).longValue();
    p.minKf = ((Number) m.get("min_known_from")).longValue();
    p.maxKf = ((Number) m.get("max_known_from")).longValue();
    p.sealed = Boolean.TRUE.equals(m.get("sealed"));
    p.sealKf = ((Number) m.get("seal_known_from")).longValue();
    p.sealRows = m.get("seal_rows") == null ? 0 : ((Number) m.get("seal_rows")).longValue();
    p.root = (String) m.get("merkle_root");
    p.cold = Boolean.TRUE.equals(m.get("cold"));
    p.coldKey = (String) m.get("cold_key");
    p.evicted = Boolean.TRUE.equals(m.get("evicted"));
    return p;
  }

  public PartitionMeta copy() {
    return fromJson(toJson());
  }

  public void write(Path dir) {
    try {
      Path tmp = dir.resolve("_meta.json.tmp");
      Files.writeString(tmp, Json.write(toJson()));
      Files.move(tmp, dir.resolve("_meta.json"), StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static PartitionMeta read(Path dir) {
    try {
      Path f = dir.resolve("_meta.json");
      if (!Files.exists(f)) {
        return new PartitionMeta();
      }
      return fromJson(Json.parseObject(Files.readString(f)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
