package io.chronovault.storage;

import io.chronovault.bitemporal.ReasonCode;
import io.chronovault.bitemporal.VersionKey;
import io.chronovault.bitemporal.WriteKind;
import io.chronovault.core.ColumnDef;
import io.chronovault.core.ColumnType;
import io.chronovault.core.Json;
import io.chronovault.core.Nulls;
import io.chronovault.core.Schema;
import io.chronovault.core.Ts;
import io.chronovault.integrity.Blake3;
import io.chronovault.o3.Sorter;
import io.chronovault.wal.FaultInjector;
import io.chronovault.wal.Wal;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/** A bitemporal, day-partitioned table. All writes are serialised by the table monitor. */
public final class Table implements AutoCloseable {
  public final String name;
  public final Path dir;
  public final Schema schema;
  public final TableConfig config;
  private final KnowledgeClock clock;
  private final SymbolMap[] symbols;
  private final TreeMap<String, Partition> parts = new TreeMap<>();
  private final Wal wal;
  private final int[] keyCols;
  private final HashMap<VersionKey, Ref> current = new HashMap<>();
  private final Object pubLock = new Object();
  private long txn;
  private long nextSeq;
  private long lastKf = Long.MIN_VALUE;
  private volatile TableSnapshot published;
  /** When true, O3 sorts use the native radix sort (benchmarks flip this). */
  public static volatile boolean nativeSort = true;

  /** Restores an evicted partition from the cold tier (installed by {@code ColdTier}). */
  public interface Hydrator {
    void hydrate(Table t, String partition);
  }

  public volatile Hydrator hydrator;

  record Ref(String part, int row) {}

  public record CommitResult(
      long txn,
      long knownFrom,
      int rows,
      int dropped,
      int o3Rows,
      String batchHash,
      List<String> partitions) {}

  private Table(Path root, String name, Schema schema, TableConfig config, KnowledgeClock clock) {
    this.name = name;
    this.dir = root.resolve(name);
    this.schema = schema;
    this.config = config;
    this.clock = clock;
    try {
      Files.createDirectories(dir.resolve("_sym"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    symbols = new SymbolMap[schema.size()];
    for (int c = 0; c < schema.size(); c++) {
      if (schema.get(c).type() == ColumnType.SYMBOL) {
        symbols[c] = new SymbolMap(dir.resolve("_sym").resolve(schema.get(c).name() + ".sym"));
      }
    }
    keyCols = new int[config.keyColumns.size()];
    for (int i = 0; i < keyCols.length; i++) {
      keyCols[i] = schema.indexOf(config.keyColumns.get(i));
      if (keyCols[i] < 0) {
        throw new IllegalArgumentException("unknown key column " + config.keyColumns.get(i));
      }
    }
    wal = new Wal(dir.resolve("wal"), config.fsync);
  }

  public static Table create(
      Path root, String name, Schema schema, TableConfig config, KnowledgeClock clock) {
    Path d = root.resolve(name);
    if (Files.exists(d.resolve("_schema.json"))) {
      throw new IllegalArgumentException("table exists: " + name);
    }
    try {
      Files.createDirectories(d);
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("name", name);
      List<Object> cols = new ArrayList<>();
      for (ColumnDef c : schema.userColumns()) {
        Map<String, Object> cm = new LinkedHashMap<>();
        cm.put("name", c.name());
        cm.put("type", c.type().name());
        cols.add(cm);
      }
      m.put("columns", cols);
      m.put("config", config.toJson());
      Files.writeString(d.resolve("_schema.json"), Json.write(m));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    Table t = new Table(root, name, schema, config, clock);
    t.publish(0, List.of());
    return t;
  }

  @SuppressWarnings("unchecked")
  public static Table open(Path root, String name, KnowledgeClock clock) {
    Path d = root.resolve(name);
    try {
      Map<String, Object> m = Json.parseObject(Files.readString(d.resolve("_schema.json")));
      List<ColumnDef> cols = new ArrayList<>();
      for (Object o : (List<Object>) m.get("columns")) {
        Map<String, Object> cm = (Map<String, Object>) o;
        cols.add(new ColumnDef((String) cm.get("name"), ColumnType.valueOf((String) cm.get("type"))));
      }
      TableConfig cfg = TableConfig.fromJson((Map<String, Object>) m.get("config"));
      Table t = new Table(root, name, new Schema(cols), cfg, clock);
      t.recover();
      return t;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // ------------------------------------------------------------------ recovery

  @SuppressWarnings("unchecked")
  private void recover() throws IOException {
    Path txnFile = dir.resolve("_txn");
    Map<String, int[]> live = new HashMap<>();
    if (Files.exists(txnFile)) {
      Map<String, Object> m = Json.parseObject(Files.readString(txnFile));
      txn = ((Number) m.get("txn")).longValue();
      nextSeq = ((Number) m.get("seq")).longValue();
      lastKf = ((Number) m.get("last_kf")).longValue();
      Map<String, Object> ps = (Map<String, Object>) m.get("partitions");
      for (Map.Entry<String, Object> e : ps.entrySet()) {
        Map<String, Object> pm = (Map<String, Object>) e.getValue();
        live.put(
            e.getKey(),
            new int[] {((Number) pm.get("v")).intValue(), ((Number) pm.get("rows")).intValue()});
      }
    }
    // delete orphaned partition versions (crash between merge and txn swap)
    try (Stream<Path> s = Files.list(dir)) {
      for (Path p : s.toList()) {
        String fn = p.getFileName().toString();
        int dot = fn.lastIndexOf(".v");
        if (Files.isDirectory(p) && dot == 10) {
          String pn = fn.substring(0, dot);
          int v = Integer.parseInt(fn.substring(dot + 2));
          int[] lv = live.get(pn);
          if (lv == null || lv[0] != v) {
            Partition.deleteDir(p);
          }
        }
      }
    }
    for (Map.Entry<String, int[]> e : live.entrySet()) {
      parts.put(e.getKey(), Partition.open(dir, schema, e.getKey(), e.getValue()[0], e.getValue()[1]));
    }
    if (lastKf != Long.MIN_VALUE) {
      clock.observe(lastKf);
    }
    rebuildVersionIndex();
    List<String> touched = new ArrayList<>();
    for (Wal.Frame f : wal.readAll()) {
      if (f.txn() > txn) {
        Decoded d = decode(f.payload());
        clock.observe(d.kf);
        List<Partition> retired = new ArrayList<>();
        ApplyStats st = apply(d.batch, d.kind, d.kf, d.seq0, retired);
        touched.addAll(st.partitions);
        txn = f.txn();
        publish(txn, retired);
      }
    }
    publish(txn, List.of());
  }

  /** Recomputes known_to for every version from the data (it is derived state). */
  private void rebuildVersionIndex() {
    current.clear();
    if (keyCols.length == 0) {
      return;
    }
    HashMap<VersionKey, List<long[]>> versions = new HashMap<>();
    List<Partition> plist = new ArrayList<>(parts.values());
    for (int pi = 0; pi < plist.size(); pi++) {
      Partition p = plist.get(pi);
      for (int r = 0; r < p.rows(); r++) {
        VersionKey k = keyOf(p, r);
        versions
            .computeIfAbsent(k, x -> new ArrayList<>(2))
            .add(new long[] {p.knownFrom(r), p.getLong(schema.seq(), r), pi, r});
      }
    }
    for (Map.Entry<VersionKey, List<long[]>> e : versions.entrySet()) {
      List<long[]> vs = e.getValue();
      vs.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
      for (int i = 0; i < vs.size(); i++) {
        long[] v = vs.get(i);
        Partition p = plist.get((int) v[2]);
        long kt = i + 1 < vs.size() ? vs.get(i + 1)[0] : Long.MAX_VALUE;
        if (p.knownTo((int) v[3]) != kt) {
          p.setKnownTo((int) v[3], kt);
        }
        if (i == vs.size() - 1) {
          current.put(e.getKey(), new Ref(p.name, (int) v[3]));
        }
      }
    }
  }

  // ------------------------------------------------------------------ write path

  /** Commits a batch: WAL first, then apply, then txn publish. */
  public synchronized CommitResult commit(
      ColumnBatch raw, WriteKind kind, ReasonCode reason, String note) {
    if (raw.size == 0) {
      return new CommitResult(txn, lastKf, 0, 0, 0, null, List.of());
    }
    validate(raw, kind);
    ensureHotForWrite(raw);
    long kf = clock.next();
    long t = txn + 1;
    long seq0 = nextSeq;
    byte[] payload = encode(raw, kind, reason, note, kf, seq0);
    wal.append(t, payload);
    FaultInjector.point("after.wal");
    Decoded d = decode(payload);
    List<Partition> retired = new ArrayList<>();
    ApplyStats st = apply(d.batch, kind, kf, seq0, retired);
    FaultInjector.point("before.txn");
    txn = t;
    publish(t, retired);
    FaultInjector.point("after.txn");
    wal.checkpoint(t);
    return new CommitResult(
        t, kf, st.rows, st.dropped, st.o3Rows, Blake3.hex(Blake3.hash(payload)), st.partitions);
  }

  private void validate(ColumnBatch b, WriteKind kind) {
    long[] ts = b.longs(schema.validTs());
    for (int i = 0; i < b.size; i++) {
      if (ts[i] == Nulls.LONG && kind != WriteKind.RETRACTION) {
        throw new IllegalArgumentException("valid_ts must not be NULL (row " + i + ")");
      }
    }
    if (kind == WriteKind.RETRACTION && keyCols.length == 0) {
      throw new IllegalArgumentException("table " + name + " has no key columns; cannot retract");
    }
  }

  record ApplyStats(int rows, int dropped, int o3Rows, List<String> partitions) {}

  private ApplyStats apply(
      ColumnBatch b, WriteKind kind, long kf, long seq0, List<Partition> retired) {
    int n = b.size;
    long[] ts = b.longs(schema.validTs());
    long[] kfc = b.longs(schema.knownFrom());
    long[] seq = b.longs(schema.seq());
    byte[] op = b.bytes(schema.op());
    for (int i = 0; i < n; i++) {
      kfc[i] = kf;
      seq[i] = seq0 + i;
      op[i] = (byte) (kind == WriteKind.RETRACTION ? 1 : 0);
    }
    // resolve symbols
    for (int c = 0; c < schema.size(); c++) {
      if (symbols[c] != null && b.cols[c] instanceof String[] s) {
        int[] ids = new int[s.length];
        for (int i = 0; i < n; i++) {
          ids[i] = symbols[c].idOf(s[i]);
        }
        b.cols[c] = ids;
      }
    }
    VersionKey[] keys = null;
    boolean[] keep = new boolean[n];
    Arrays.fill(keep, true);
    int dropped = 0;
    if (keyCols.length > 0) {
      keys = new VersionKey[n];
      for (int i = 0; i < n; i++) {
        keys[i] = keyOf(b, i);
      }
      if (kind == WriteKind.RETRACTION) {
        for (int i = 0; i < n; i++) {
          if (ts[i] == Nulls.LONG) {
            Ref r = current.get(keys[i]);
            ts[i] = r != null ? parts.get(r.part).ts(r.row) : kf;
          }
        }
      }
      if (config.dedup && kind == WriteKind.INSERT) {
        Map<VersionKey, Integer> seen = new HashMap<>();
        for (int i = 0; i < n; i++) {
          Integer prevInBatch = seen.get(keys[i]);
          boolean dup;
          if (prevInBatch != null) {
            dup = sameUserValues(b, prevInBatch, b, i);
          } else {
            Ref r = current.get(keys[i]);
            dup = r != null && sameUserValues(parts.get(r.part), r.row, b, i);
          }
          if (dup) {
            keep[i] = false;
            dropped++;
          } else {
            seen.put(keys[i], i);
          }
        }
      }
    }
    // known_to for rows superseded inside this batch; supersede previous current versions
    long[] kt = new long[n];
    Arrays.fill(kt, Long.MAX_VALUE);
    if (keys != null) {
      Map<VersionKey, Integer> last = new HashMap<>();
      for (int i = 0; i < n; i++) {
        if (!keep[i]) {
          continue;
        }
        Integer prev = last.put(keys[i], i);
        if (prev != null) {
          kt[prev] = kf;
        } else {
          Ref r = current.get(keys[i]);
          if (r != null) {
            Partition tp = parts.get(r.part);
            tp.setKnownTo(r.row, kf);
            if (tp.meta.cold) {
              tp.meta.cold = false; // cold copy no longer matches this partition
              tp.meta.coldKey = null;
            }
          }
        }
      }
    }
    // group by day partition (rows in seq order)
    TreeMap<Long, int[]> byDay = new TreeMap<>();
    int[] cnt = new int[1];
    Map<Long, Integer> counts = new HashMap<>();
    for (int i = 0; i < n; i++) {
      if (keep[i]) {
        counts.merge(Ts.dayStart(ts[i]), 1, Integer::sum);
      }
    }
    for (Map.Entry<Long, Integer> e : counts.entrySet()) {
      byDay.put(e.getKey(), new int[e.getValue()]);
    }
    Map<Long, Integer> fill = new HashMap<>();
    for (int i = 0; i < n; i++) {
      if (keep[i]) {
        long d = Ts.dayStart(ts[i]);
        int f = fill.merge(d, 1, Integer::sum) - 1;
        byDay.get(d)[f] = i;
      }
    }
    cnt[0] = 0;
    int o3Rows = 0;
    List<String> touched = new ArrayList<>();
    for (Map.Entry<Long, int[]> e : byDay.entrySet()) {
      int[] slice = e.getValue();
      int m = slice.length;
      long[] sk = new long[m];
      for (int j = 0; j < m; j++) {
        sk[j] = ts[slice[j]];
      }
      int[] perm = Sorter.sortPerm(sk, m, nativeSort);
      int[] order = new int[m];
      for (int j = 0; j < m; j++) {
        order[j] = slice[perm[j]];
      }
      long minTs = ts[order[0]];
      String pn = Ts.dayName(e.getKey());
      touched.add(pn);
      Partition p = parts.get(pn);
      if (p == null) {
        p = Partition.create(dir, schema, pn, 0);
        p.append(b, order, 0, m, kt);
        parts.put(pn, p);
        registerAppended(p, 0, b, order, kt, keys);
      } else if (!p.meta.sealed && !p.meta.cold && (p.rows() == 0 || minTs >= p.meta.maxTs)) {
        int base = p.rows();
        p.append(b, order, 0, m, kt);
        FaultInjector.point("mid.append");
        registerAppended(p, base, b, order, kt, keys);
      } else {
        if (p.meta.cold && p.meta.sealed && p.rows() == 0) {
          throw new IllegalStateException("partition " + pn + " is evicted to cold storage");
        }
        o3Rows += m;
        Partition np = Partition.create(dir, schema, pn, p.version + 1);
        int split = p.lowerBound(minTs + 1, p.rows());
        np.appendRange(p, 0, split);
        int tail = p.rows() - split;
        int total = tail + m;
        boolean[] fromOld = new boolean[total];
        int[] pos = new int[total];
        int a = split;
        int bi = 0;
        long[] bts = ts;
        for (int k = 0; k < total; k++) {
          boolean takeOld;
          if (a >= p.rows()) {
            takeOld = false;
          } else if (bi >= m) {
            takeOld = true;
          } else {
            takeOld = p.ts(a) <= bts[order[bi]]; // ties: existing rows have smaller _seq
          }
          fromOld[k] = takeOld;
          pos[k] = takeOld ? a++ : bi++;
        }
        np.appendMerged(p, b, order, fromOld, pos, total, kt);
        FaultInjector.point("mid.merge");
        if (p.meta.sealed) {
          np.meta.sealed = true;
          np.meta.sealKf = p.meta.sealKf;
          np.meta.sealRows = p.meta.sealRows;
          np.meta.root = p.meta.root;
          // a merged partition differs from any cold copy; it must be exported again
          np.meta.cold = false;
          np.meta.coldKey = null;
          try {
            Path mk = p.dir.resolve("_merkle.bin");
            if (Files.exists(mk)) {
              Files.copy(mk, np.dir.resolve("_merkle.bin"), StandardCopyOption.REPLACE_EXISTING);
            }
          } catch (IOException ex) {
            throw new UncheckedIOException(ex);
          }
        }
        np.flush();
        parts.put(pn, np);
        retired.add(p);
        if (keys != null) {
          for (int r = 0; r < np.rows(); r++) {
            if (np.knownTo(r) == Long.MAX_VALUE) {
              current.put(keyOf(np, r), new Ref(pn, r));
            }
          }
        }
      }
    }
    lastKf = kf;
    nextSeq = seq0 + n;
    return new ApplyStats(n - dropped, dropped, o3Rows, touched);
  }

  private void registerAppended(
      Partition p, int base, ColumnBatch b, int[] order, long[] kt, VersionKey[] keys) {
    if (keys == null) {
      return;
    }
    for (int j = 0; j < order.length; j++) {
      int r = order[j];
      if (kt[r] == Long.MAX_VALUE) {
        current.put(keys[r], new Ref(p.name, base + j));
      }
    }
  }

  private boolean sameUserValues(Object src, int sr, ColumnBatch b, int br) {
    for (int c = 0; c < schema.userCount(); c++) {
      Object a = src instanceof Partition p ? partitionValue(p, c, sr) : batchValue((ColumnBatch) src, c, sr);
      Object v = batchValue(b, c, br);
      if (!Objects.equals(a, v)) {
        return false;
      }
    }
    return Objects.equals(
        src instanceof Partition p ? p.ts(sr) : ((ColumnBatch) src).longs(schema.validTs())[sr],
        b.longs(schema.validTs())[br]);
  }

  private Object batchValue(ColumnBatch b, int c, int r) {
    return switch (b.cols[c]) {
      case long[] l -> l[r];
      case double[] d -> Double.doubleToLongBits(d[r]);
      case int[] x -> x[r];
      case byte[] x -> x[r];
      case String[] s -> s[r];
      default -> null;
    };
  }

  public Object partitionValue(Partition p, int c, int r) {
    return switch (schema.get(c).type()) {
      case TIMESTAMP_NS, LONG -> p.getLong(c, r);
      case DOUBLE -> Double.doubleToLongBits(p.getDouble(c, r));
      case INT, SYMBOL -> p.getInt(c, r);
      case BOOLEAN, BYTE -> p.getByte(c, r);
      case VARCHAR -> p.getString(c, r);
    };
  }

  public VersionKey keyOf(ColumnBatch b, int r) {
    long[] nums = new long[keyCols.length];
    StringBuilder text = null;
    for (int i = 0; i < keyCols.length; i++) {
      int c = keyCols[i];
      switch (b.cols[c]) {
        case long[] l -> nums[i] = l[r];
        case double[] d -> nums[i] = Double.doubleToLongBits(d[r]);
        case int[] x -> nums[i] = x[r];
        case byte[] x -> nums[i] = x[r];
        case String[] s -> {
          text = text == null ? new StringBuilder() : text.append('\u0000');
          text.append(s[r]);
        }
        default -> throw new IllegalStateException();
      }
    }
    return new VersionKey(nums, text == null ? null : text.toString());
  }

  public VersionKey keyOf(Partition p, int r) {
    long[] nums = new long[keyCols.length];
    StringBuilder text = null;
    for (int i = 0; i < keyCols.length; i++) {
      int c = keyCols[i];
      switch (schema.get(c).type()) {
        case TIMESTAMP_NS, LONG -> nums[i] = p.getLong(c, r);
        case DOUBLE -> nums[i] = Double.doubleToLongBits(p.getDouble(c, r));
        case INT, SYMBOL -> nums[i] = p.getInt(c, r);
        case BOOLEAN, BYTE -> nums[i] = p.getByte(c, r);
        case VARCHAR -> {
          text = text == null ? new StringBuilder() : text.append('\u0000');
          text.append(p.getString(c, r));
        }
      }
    }
    return new VersionKey(nums, text == null ? null : text.toString());
  }

  /** Builds a key from Java values (symbols as strings), for PROVE ROW / lookups. */
  public VersionKey keyOfValues(List<Object> vals) {
    ColumnBatch b = new ColumnBatch(schema, 1);
    int r = b.newRow();
    for (int i = 0; i < keyCols.length; i++) {
      b.set(keyCols[i], r, vals.get(i));
    }
    for (int c = 0; c < schema.size(); c++) {
      if (symbols[c] != null && b.cols[c] instanceof String[] s) {
        b.cols[c] = new int[] {s[0] == null ? -1 : symbols[c].lookup(s[0])};
      }
    }
    return keyOf(b, 0);
  }

  public int[] keyColumns() {
    return keyCols.clone();
  }

  // ------------------------------------------------------------------ publish / read

  private void publish(long t, List<Partition> retired) {
    for (SymbolMap sm : symbols) {
      if (sm != null) {
        sm.flush();
      }
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("txn", t);
    m.put("seq", nextSeq);
    m.put("last_kf", lastKf);
    Map<String, Object> ps = new LinkedHashMap<>();
    List<TableSnapshot.PartRef> refs = new ArrayList<>();
    for (Partition p : parts.values()) {
      p.flush();
      Map<String, Object> pm = new LinkedHashMap<>();
      pm.put("v", (long) p.version);
      pm.put("rows", (long) p.rows());
      ps.put(p.name, pm);
      refs.add(new TableSnapshot.PartRef(p, p.rows()));
    }
    m.put("partitions", ps);
    try {
      Path tmp = dir.resolve("_txn.tmp");
      Files.writeString(tmp, Json.write(m));
      Files.move(tmp, dir.resolve("_txn"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    String[][] syms = new String[schema.size()][];
    for (int c = 0; c < schema.size(); c++) {
      syms[c] = symbols[c] == null ? null : symbols[c].values();
    }
    synchronized (pubLock) {
      published = new TableSnapshot(t, lastKf, List.copyOf(refs), syms);
      for (Partition p : retired) {
        p.retire();
      }
    }
  }

  public TableReader reader() {
    return reader(Long.MIN_VALUE, Long.MAX_VALUE);
  }

  /** Reader that first restores evicted partitions overlapping [lo, hi). */
  public TableReader reader(long lo, long hi) {
    ensureHot(lo, hi);
    synchronized (pubLock) {
      TableSnapshot s = published;
      for (TableSnapshot.PartRef r : s.parts()) {
        if (!r.p().acquire()) {
          throw new IllegalStateException("partition released concurrently");
        }
      }
      return new TableReader(this, s);
    }
  }

  public TableSnapshot snapshot() {
    return published;
  }

  public long lastKnowledge() {
    return published.lastKf();
  }

  public long txn() {
    return published.txn();
  }

  public SymbolMap symbolMap(int c) {
    return symbols[c];
  }

  public synchronized List<Partition> partitionsUnsafe() {
    return new ArrayList<>(parts.values());
  }

  /** Marks a partition sealed (root computed by the integrity layer) and republishes. */
  public synchronized void markSealed(String pn, long sealKf, long sealRows, String root, byte[][] leaves) {
    Partition p = parts.get(pn);
    p.meta.sealed = true;
    p.meta.sealKf = sealKf;
    p.meta.sealRows = sealRows;
    p.meta.root = root;
    try {
      ByteBuffer bb = ByteBuffer.allocate(leaves.length * 32);
      for (byte[] l : leaves) {
        bb.put(l);
      }
      Files.write(p.dir.resolve("_merkle.bin"), bb.array());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    publish(txn, List.of());
  }

  public synchronized void markCold(String pn, String key) {
    Partition p = parts.get(pn);
    p.meta.cold = true;
    p.meta.coldKey = key;
    publish(txn, List.of());
  }

  /** Restores evicted partitions whose time range overlaps [lo, hi). */
  public void ensureHot(long lo, long hi) {
    for (Partition p : partitionsUnsafe()) {
      if (p.meta.evicted && p.meta.maxTs >= lo && p.meta.minTs < hi) {
        Hydrator h = hydrator;
        if (h == null) {
          throw new IllegalStateException("partition " + p.name + " is evicted and no cold tier is configured");
        }
        h.hydrate(this, p.name);
      }
    }
  }

  private void ensureHotForWrite(ColumnBatch raw) {
    long[] ts = raw.longs(schema.validTs());
    java.util.Set<Long> days = new java.util.HashSet<>();
    for (int i = 0; i < raw.size; i++) {
      days.add(Math.floorDiv(ts[i], Ts.NS_PER_DAY));
    }
    for (long d : days) {
      Partition p = parts.get(Ts.dayName(d * Ts.NS_PER_DAY));
      if (p != null && p.meta.evicted) {
        ensureHot(d * Ts.NS_PER_DAY, (d + 1) * Ts.NS_PER_DAY);
      }
    }
  }

  /**
   * Replaces a sealed partition that has a cold copy with an empty placeholder, freeing local
   * disk. Only tables without key columns may evict: keyed tables need every version on hand to
   * maintain the known_to index.
   */
  public synchronized void evict(String pn) {
    Partition p = parts.get(pn);
    if (p == null) {
      throw new IllegalArgumentException("no partition " + pn);
    }
    if (!p.meta.sealed || !p.meta.cold) {
      throw new IllegalStateException("partition " + pn + " must be sealed and exported before eviction");
    }
    if (keyCols.length > 0) {
      throw new IllegalStateException("table " + name + " has key columns; only append-only tables can evict");
    }
    if (p.meta.evicted) {
      return;
    }
    Partition np = Partition.create(dir, schema, pn, p.version + 1);
    np.meta = p.meta.copy();
    np.meta.evicted = true;
    np.meta.rows = 0;
    copyMerkle(p, np);
    np.flush();
    parts.put(pn, np);
    publish(txn, List.of(p));
  }

  /**
   * Installs rows restored from the cold tier as a new hot version of an evicted partition. The
   * {@code verify} check runs before publication; a failing check discards the restored rows.
   */
  public synchronized void installHydrated(
      String pn, ColumnBatch b, long[] kt, java.util.function.Predicate<Partition> verify) {
    Partition p = parts.get(pn);
    if (p == null || !p.meta.evicted) {
      return;
    }
    for (int c = 0; c < schema.size(); c++) {
      if (symbols[c] != null && b.cols[c] instanceof String[] s) {
        int[] ids = new int[s.length];
        for (int i = 0; i < b.size; i++) {
          ids[i] = s[i] == null ? Nulls.SYMBOL : symbols[c].idOf(s[i]);
        }
        b.cols[c] = ids;
      }
    }
    int[] order = new int[b.size];
    for (int i = 0; i < order.length; i++) {
      order[i] = i;
    }
    Partition np = Partition.create(dir, schema, pn, p.version + 1);
    np.append(b, order, 0, b.size, kt);
    np.meta.sealed = p.meta.sealed;
    np.meta.sealKf = p.meta.sealKf;
    np.meta.sealRows = p.meta.sealRows;
    np.meta.root = p.meta.root;
    np.meta.cold = true;
    np.meta.coldKey = p.meta.coldKey;
    copyMerkle(p, np);
    np.flush();
    if (!verify.test(np)) {
      np.close();
      Partition.deleteDir(np.dir);
      throw new IllegalStateException("cold copy of " + name + "/" + pn + " failed Merkle verification");
    }
    parts.put(pn, np);
    publish(txn, List.of(p));
  }

  private static void copyMerkle(Partition from, Partition to) {
    try {
      Path mk = from.dir.resolve("_merkle.bin");
      if (Files.exists(mk)) {
        Files.copy(mk, to.dir.resolve("_merkle.bin"), StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException ex) {
      throw new UncheckedIOException(ex);
    }
  }

  // ------------------------------------------------------------------ WAL payload codec

  record Decoded(ColumnBatch batch, WriteKind kind, ReasonCode reason, String note, long kf, long seq0) {}

  private static final class Buf {
    ByteBuffer bb = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN);

    void need(int n) {
      if (bb.remaining() < n) {
        int cap = bb.capacity();
        while (cap - bb.position() < n) {
          cap *= 2;
        }
        ByteBuffer nb = ByteBuffer.allocate(cap).order(ByteOrder.LITTLE_ENDIAN);
        bb.flip();
        nb.put(bb);
        bb = nb;
      }
    }

    void str(String s) {
      if (s == null) {
        need(4);
        bb.putInt(-1);
        return;
      }
      byte[] b = s.getBytes(StandardCharsets.UTF_8);
      need(4 + b.length);
      bb.putInt(b.length).put(b);
    }
  }

  static byte[] encode(
      ColumnBatch b, WriteKind kind, ReasonCode reason, String note, long kf, long seq0) {
    Buf w = new Buf();
    int n = b.size;
    w.need(32);
    w.bb.put((byte) kind.ordinal()).put((byte) reason.ordinal()).putLong(kf).putLong(seq0).putInt(n);
    w.str(note);
    Schema s = b.schema;
    for (int c = 0; c < s.size(); c++) {
      switch (b.cols[c]) {
        case long[] l -> {
          w.need(8 * n);
          for (int i = 0; i < n; i++) {
            w.bb.putLong(l[i]);
          }
        }
        case double[] d -> {
          w.need(8 * n);
          for (int i = 0; i < n; i++) {
            w.bb.putDouble(d[i]);
          }
        }
        case int[] x -> {
          w.need(4 * n);
          for (int i = 0; i < n; i++) {
            w.bb.putInt(x[i]);
          }
        }
        case byte[] x -> {
          w.need(n);
          w.bb.put(x, 0, n);
        }
        case String[] x -> {
          for (int i = 0; i < n; i++) {
            w.str(x[i]);
          }
        }
        default -> throw new IllegalStateException();
      }
    }
    return Arrays.copyOf(w.bb.array(), w.bb.position());
  }

  Decoded decode(byte[] payload) {
    ByteBuffer bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
    WriteKind kind = WriteKind.values()[bb.get()];
    ReasonCode reason = ReasonCode.values()[bb.get()];
    long kf = bb.getLong();
    long seq0 = bb.getLong();
    int n = bb.getInt();
    String note = readStr(bb);
    ColumnBatch b = new ColumnBatch(schema, n);
    b.size = n;
    for (int c = 0; c < schema.size(); c++) {
      switch (b.cols[c]) {
        case long[] l -> {
          for (int i = 0; i < n; i++) {
            l[i] = bb.getLong();
          }
        }
        case double[] d -> {
          for (int i = 0; i < n; i++) {
            d[i] = bb.getDouble();
          }
        }
        case int[] x -> {
          for (int i = 0; i < n; i++) {
            x[i] = bb.getInt();
          }
        }
        case byte[] x -> bb.get(x, 0, n);
        case String[] x -> {
          for (int i = 0; i < n; i++) {
            x[i] = readStr(bb);
          }
        }
        default -> throw new IllegalStateException();
      }
    }
    return new Decoded(b, kind, reason, note, kf, seq0);
  }

  private static String readStr(ByteBuffer bb) {
    int len = bb.getInt();
    if (len < 0) {
      return null;
    }
    byte[] x = new byte[len];
    bb.get(x);
    return new String(x, StandardCharsets.UTF_8);
  }

  public Set<String> partitionNames() {
    Set<String> s = new HashSet<>();
    for (TableSnapshot.PartRef r : published.parts()) {
      s.add(r.p().name);
    }
    return s;
  }

  @Override
  public synchronized void close() {
    wal.close();
    synchronized (pubLock) {
      for (Partition p : parts.values()) {
        p.release();
      }
      parts.clear();
    }
  }
}
