package io.chronovault.storage;

import static io.chronovault.storage.MappedColumn.BYTE;
import static io.chronovault.storage.MappedColumn.DOUBLE;
import static io.chronovault.storage.MappedColumn.INT;
import static io.chronovault.storage.MappedColumn.LONG;

import io.chronovault.core.ColumnType;
import io.chronovault.core.Schema;
import io.chronovault.core.Ts;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** One version of a day partition: memory-mapped column files plus side files. */
public final class Partition implements AutoCloseable {
  public static final long VARCHAR_NULL = 1L << 63;
  public final String name;
  public final long dayStart;
  public final int version;
  public final Path dir;
  public final Schema schema;
  private final MappedColumn[] cols;
  private final MappedColumn[] vbytes;
  private final MappedColumn knownTo;
  private final BitmapIndex[] idx;
  private volatile int rows;
  public PartitionMeta meta;
  private final AtomicInteger refs = new AtomicInteger(1);
  private volatile boolean retired;
  public final java.util.List<String> openWarnings = new java.util.ArrayList<>();

  private Partition(Path tableDir, Schema schema, String name, int version, boolean create) {
    this.name = name;
    this.dayStart = Ts.dayFromName(name);
    this.version = version;
    this.schema = schema;
    this.dir = tableDir.resolve(name + ".v" + version);
    try {
      Files.createDirectories(dir);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    cols = new MappedColumn[schema.size()];
    vbytes = new MappedColumn[schema.size()];
    idx = new BitmapIndex[schema.size()];
    for (int c = 0; c < schema.size(); c++) {
      String cn = schema.get(c).name();
      if (schema.get(c).type() == ColumnType.VARCHAR) {
        cols[c] = MappedColumn.open(dir.resolve(cn + ".o"), true);
        vbytes[c] = MappedColumn.open(dir.resolve(cn + ".v"), true);
      } else {
        cols[c] = MappedColumn.open(dir.resolve(cn + ".d"), true);
      }
      if (schema.get(c).type() == ColumnType.SYMBOL) {
        idx[c] = new BitmapIndex();
      }
    }
    knownTo = MappedColumn.open(dir.resolve("_known_to.d"), true);
    meta = create ? new PartitionMeta() : PartitionMeta.read(dir);
  }

  public static Partition create(Path tableDir, Schema schema, String name, int version) {
    Partition p = new Partition(tableDir, schema, name, version, true);
    p.rows = 0;
    return p;
  }

  /** Opens an existing version, truncating any rows beyond the committed row count. */
  public static Partition open(Path tableDir, Schema schema, String name, int version, int rows) {
    Partition p = new Partition(tableDir, schema, name, version, false);
    p.rows = rows;
    for (int c = 0; c < schema.size(); c++) {
      ColumnType t = schema.get(c).type();
      long expect = (long) rows * (t == ColumnType.VARCHAR ? 8 : t.width);
      if (p.cols[c].size() < expect) {
        p.openWarnings.add(
            "column " + schema.get(c).name() + " truncated: file has " + p.cols[c].size()
                + " bytes, expected " + expect);
      }
      if (t == ColumnType.VARCHAR) {
        p.cols[c].setSize((long) rows * 8);
        p.vbytes[c].setSize(rows == 0 ? 0 : p.varEnd(c, rows - 1));
      } else {
        p.cols[c].setSize((long) rows * t.width);
      }
      if (t == ColumnType.SYMBOL) {
        MemorySegment s = p.cols[c].segment();
        for (int r = 0; r < rows; r++) {
          p.idx[c].add(s.get(INT, (long) r * 4), r);
        }
      }
    }
    p.knownTo.setSize((long) rows * 8);
    p.meta.rows = rows;
    if (p.meta.evicted) {
      return p; // data lives in the cold tier; keep the stats recorded at eviction
    }
    // recompute stats from committed rows (meta may be ahead after a crash)
    p.meta.minTs = rows == 0 ? Long.MAX_VALUE : p.ts(0);
    p.meta.maxTs = rows == 0 ? Long.MIN_VALUE : p.ts(rows - 1);
    long mn = Long.MAX_VALUE;
    long mx = Long.MIN_VALUE;
    for (int r = 0; r < rows; r++) {
      long k = p.knownFrom(r);
      mn = Math.min(mn, k);
      mx = Math.max(mx, k);
    }
    p.meta.minKf = mn;
    p.meta.maxKf = mx;
    return p;
  }

  public int rows() {
    return rows;
  }

  public MemorySegment seg(int c) {
    return cols[c].segment();
  }

  public MemorySegment varSeg(int c) {
    return vbytes[c].segment();
  }

  public MemorySegment knownToSeg() {
    return knownTo.segment();
  }

  public BitmapIndex index(int c) {
    return idx[c];
  }

  public long getLong(int c, int r) {
    return cols[c].segment().get(LONG, (long) r * 8);
  }

  public double getDouble(int c, int r) {
    return cols[c].segment().get(DOUBLE, (long) r * 8);
  }

  public int getInt(int c, int r) {
    return cols[c].segment().get(INT, (long) r * 4);
  }

  public byte getByte(int c, int r) {
    return cols[c].segment().get(BYTE, r);
  }

  public long ts(int r) {
    return getLong(schema.validTs(), r);
  }

  public long knownFrom(int r) {
    return getLong(schema.knownFrom(), r);
  }

  public long knownTo(int r) {
    return knownTo.segment().get(LONG, (long) r * 8);
  }

  public void setKnownTo(int r, long v) {
    knownTo.segment().set(LONG, (long) r * 8, v);
  }

  long varEnd(int c, int r) {
    return cols[c].segment().get(LONG, (long) r * 8) & ~VARCHAR_NULL;
  }

  public String getString(int c, int r) {
    long raw = cols[c].segment().get(LONG, (long) r * 8);
    if ((raw & VARCHAR_NULL) != 0) {
      return null;
    }
    long start = r == 0 ? 0 : varEnd(c, r - 1);
    int len = (int) (raw - start);
    byte[] b = new byte[len];
    MemorySegment.copy(vbytes[c].segment(), BYTE, start, b, 0, len);
    return new String(b, StandardCharsets.UTF_8);
  }

  /** Appends rows order[from..to) of a resolved batch. */
  public void append(ColumnBatch b, int[] order, int from, int to, long[] kt) {
    int n = to - from;
    if (n <= 0) {
      return;
    }
    int base = rows;
    for (int c = 0; c < schema.size(); c++) {
      ColumnType t = schema.get(c).type();
      MappedColumn mc = cols[c];
      if (t == ColumnType.VARCHAR) {
        mc.ensure((long) (base + n) * 8);
        String[] s = b.strings(c);
        long end = base == 0 ? 0 : varEnd(c, base - 1);
        for (int i = 0; i < n; i++) {
          String v = s[order[from + i]];
          long off = (long) (base + i) * 8;
          if (v == null) {
            mc.segment().set(LONG, off, end | VARCHAR_NULL);
          } else {
            byte[] bytes = v.getBytes(StandardCharsets.UTF_8);
            vbytes[c].setSize(end);
            vbytes[c].appendBytes(bytes, 0, bytes.length);
            end += bytes.length;
            mc.segment().set(LONG, off, end);
          }
        }
        vbytes[c].setSize(end);
        mc.setSize((long) (base + n) * 8);
      } else {
        mc.ensure((long) (base + n) * t.width);
        MemorySegment seg = mc.segment();
        for (int i = 0; i < n; i++) {
          writeFixed(seg, t, base + i, b.cols[c], order[from + i]);
        }
        mc.setSize((long) (base + n) * t.width);
        if (t == ColumnType.SYMBOL) {
          int[] ids = b.ints(c);
          for (int i = 0; i < n; i++) {
            idx[c].add(ids[order[from + i]], base + i);
          }
        }
      }
    }
    knownTo.ensure((long) (base + n) * 8);
    for (int i = 0; i < n; i++) {
      knownTo.segment().set(LONG, (long) (base + i) * 8, kt == null ? Long.MAX_VALUE : kt[order[from + i]]);
    }
    knownTo.setSize((long) (base + n) * 8);
    updateMeta(b, order, from, to);
    rows = base + n;
    meta.rows = rows;
  }

  private void updateMeta(ColumnBatch b, int[] order, int from, int to) {
    long[] ts = b.longs(schema.validTs());
    long[] kf = b.longs(schema.knownFrom());
    for (int i = from; i < to; i++) {
      int r = order[i];
      meta.minTs = Math.min(meta.minTs, ts[r]);
      meta.maxTs = Math.max(meta.maxTs, ts[r]);
      meta.minKf = Math.min(meta.minKf, kf[r]);
      meta.maxKf = Math.max(meta.maxKf, kf[r]);
    }
  }

  static void writeFixed(MemorySegment seg, ColumnType t, int row, Object arr, int src) {
    switch (t) {
      case TIMESTAMP_NS, LONG -> seg.set(LONG, (long) row * 8, ((long[]) arr)[src]);
      case DOUBLE -> seg.set(DOUBLE, (long) row * 8, ((double[]) arr)[src]);
      case INT, SYMBOL -> seg.set(INT, (long) row * 4, ((int[]) arr)[src]);
      case BOOLEAN, BYTE -> seg.set(BYTE, row, ((byte[]) arr)[src]);
      default -> throw new IllegalStateException();
    }
  }

  /**
   * Appends a merged sequence. For each output i: if fromOld[i] then row pos[i] of old, else row
   * order[pos[i]] of batch b.
   */
  public void appendMerged(
      Partition old, ColumnBatch b, int[] order, boolean[] fromOld, int[] pos, int n, long[] kt) {
    int base = rows;
    for (int c = 0; c < schema.size(); c++) {
      ColumnType t = schema.get(c).type();
      MappedColumn mc = cols[c];
      if (t == ColumnType.VARCHAR) {
        mc.ensure((long) (base + n) * 8);
        String[] s = b == null ? null : b.strings(c);
        long end = base == 0 ? 0 : varEnd(c, base - 1);
        for (int i = 0; i < n; i++) {
          String v = fromOld[i] ? old.getString(c, pos[i]) : s[order[pos[i]]];
          long off = (long) (base + i) * 8;
          if (v == null) {
            mc.segment().set(LONG, off, end | VARCHAR_NULL);
          } else {
            byte[] bytes = v.getBytes(StandardCharsets.UTF_8);
            vbytes[c].setSize(end);
            vbytes[c].appendBytes(bytes, 0, bytes.length);
            end += bytes.length;
            mc.segment().set(LONG, off, end);
          }
        }
        vbytes[c].setSize(end);
        mc.setSize((long) (base + n) * 8);
      } else {
        int w = t.width;
        mc.ensure((long) (base + n) * w);
        MemorySegment seg = mc.segment();
        MemorySegment os = old == null ? null : old.seg(c);
        for (int i = 0; i < n; i++) {
          if (fromOld[i]) {
            MemorySegment.copy(os, (long) pos[i] * w, seg, (long) (base + i) * w, w);
          } else {
            writeFixed(seg, t, base + i, b.cols[c], order[pos[i]]);
          }
        }
        mc.setSize((long) (base + n) * w);
        if (t == ColumnType.SYMBOL) {
          for (int i = 0; i < n; i++) {
            idx[c].add(seg.get(INT, (long) (base + i) * 4), base + i);
          }
        }
      }
    }
    knownTo.ensure((long) (base + n) * 8);
    MemorySegment ktSeg = knownTo.segment();
    long[] ts = b == null ? null : b.longs(schema.validTs());
    long[] kf = b == null ? null : b.longs(schema.knownFrom());
    for (int i = 0; i < n; i++) {
      long v;
      long t0;
      long k0;
      if (fromOld[i]) {
        v = old.knownTo(pos[i]);
        t0 = old.ts(pos[i]);
        k0 = old.knownFrom(pos[i]);
      } else {
        v = kt == null ? Long.MAX_VALUE : kt[order[pos[i]]];
        t0 = ts[order[pos[i]]];
        k0 = kf[order[pos[i]]];
      }
      ktSeg.set(LONG, (long) (base + i) * 8, v);
      meta.minTs = Math.min(meta.minTs, t0);
      meta.maxTs = Math.max(meta.maxTs, t0);
      meta.minKf = Math.min(meta.minKf, k0);
      meta.maxKf = Math.max(meta.maxKf, k0);
    }
    knownTo.setSize((long) (base + n) * 8);
    rows = base + n;
    meta.rows = rows;
  }

  /** Bulk-copies rows [from,to) of src (same schema) to the end of this partition. */
  public void appendRange(Partition src, int from, int to) {
    int n = to - from;
    if (n <= 0) {
      return;
    }
    boolean[] fo = new boolean[n];
    int[] pos = new int[n];
    for (int i = 0; i < n; i++) {
      fo[i] = true;
      pos[i] = from + i;
    }
    appendMerged(src, null, null, fo, pos, n, null);
  }

  public void flush() {
    for (MappedColumn c : cols) {
      c.force();
    }
    for (MappedColumn c : vbytes) {
      if (c != null) {
        c.force();
      }
    }
    knownTo.force();
    meta.write(dir);
  }

  public void flushKnownTo() {
    knownTo.force();
  }

  /** Lower bound on valid_ts within [0, rows). */
  public int lowerBound(long ts, int rowLimit) {
    MemorySegment s = seg(schema.validTs());
    int lo = 0;
    int hi = rowLimit;
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (s.get(LONG, (long) mid * 8) < ts) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  public boolean acquire() {
    while (true) {
      int r = refs.get();
      if (r <= 0) {
        return false;
      }
      if (refs.compareAndSet(r, r + 1)) {
        return true;
      }
    }
  }

  public void release() {
    if (refs.decrementAndGet() == 0) {
      closeAndMaybeDelete();
    }
  }

  public void retire() {
    retired = true;
    release();
  }

  private void closeAndMaybeDelete() {
    close();
    if (retired) {
      deleteDir(dir);
    }
  }

  public static void deleteDir(Path d) {
    if (!Files.exists(d)) {
      return;
    }
    try (Stream<Path> s = Files.walk(d)) {
      s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public long columnBytes(int c) {
    return cols[c].size();
  }

  public long varBytes(int c) {
    return vbytes[c] == null ? 0 : vbytes[c].size();
  }

  @Override
  public void close() {
    for (MappedColumn c : cols) {
      c.close();
    }
    for (MappedColumn c : vbytes) {
      if (c != null) {
        c.close();
      }
    }
    knownTo.close();
  }
}
