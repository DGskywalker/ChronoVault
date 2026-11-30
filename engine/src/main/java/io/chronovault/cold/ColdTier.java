package io.chronovault.cold;

import io.chronovault.core.ColumnDef;
import io.chronovault.core.ColumnType;
import io.chronovault.core.Nulls;
import io.chronovault.core.Schema;
import io.chronovault.db.Database;
import io.chronovault.integrity.Blake3;
import io.chronovault.integrity.PartitionHasher;
import io.chronovault.storage.ColumnBatch;
import io.chronovault.storage.Partition;
import io.chronovault.storage.SymbolMap;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableReader;
import io.chronovault.storage.TableSnapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cold tier: exports sealed partitions as Parquet to an object store (S3/MinIO, or a local
 * directory), optionally evicts the local copy, and restores evicted partitions on demand when a
 * query or write touches them. Restored data is re-hashed and must match the partition's sealed
 * Merkle root before it is published.
 */
public final class ColdTier {
  public static final String KNOWN_TO_COLUMN = "known_to";
  private final Database db;
  private volatile ObjectStore store;
  public final AtomicLong hydrations = new AtomicLong();
  public final AtomicLong hydratedBytes = new AtomicLong();

  private ColdTier(Database db) {
    this.db = db;
  }

  public static ColdTier of(Database db) {
    return db.extension("cold", () -> {
      ColdTier ct = new ColdTier(db);
      ct.install();
      return ct;
    });
  }

  /** Registers the hydrator on every table so evicted partitions are restored transparently. */
  public void install() {
    for (String n : db.tableNames()) {
      db.table(n).hydrator = this::hydrate;
    }
  }

  /** Object store from env: S3 when CHRONOVAULT_S3_ENDPOINT and AWS keys are set, else local. */
  public synchronized ObjectStore store() {
    if (store == null) {
      String ep = env("CHRONOVAULT_S3_ENDPOINT");
      String ak = env("AWS_ACCESS_KEY_ID");
      String sk = env("AWS_SECRET_ACCESS_KEY");
      if (ep != null && ak != null && sk != null) {
        S3Store s3 = new S3Store(ep, envOr("CHRONOVAULT_S3_BUCKET", "chronovault-cold"), envOr("CHRONOVAULT_S3_REGION", "us-east-1"), ak, sk);
        s3.ensureBucket();
        store = s3;
      } else {
        store = new ObjectStore.Local(db.dir.resolve("_cold"));
      }
    }
    return store;
  }

  public synchronized void setStore(ObjectStore s) {
    this.store = s;
  }

  private static String env(String k) {
    String v = System.getenv(k);
    if (v == null || v.isBlank()) {
      v = System.getProperty(k);
    }
    return v == null || v.isBlank() ? null : v;
  }

  private static String envOr(String k, String d) {
    String v = env(k);
    return v == null ? d : v;
  }

  static String key(String table, String partition) {
    return table + "/" + partition + ".parquet";
  }

  /** Exports one partition (or every sealed partition) of a table; optionally evicts. */
  public Map<String, Object> export(String table, String partition) {
    return export(table, partition, false);
  }

  public Map<String, Object> export(String table, String partition, boolean evict) {
    Table t = db.table(table);
    t.hydrator = this::hydrate;
    List<Object> done = new ArrayList<>();
    Map<String, Long> names = new LinkedHashMap<>();
    for (Partition p : t.partitionsUnsafe()) {
      if ((partition == null || p.name.equals(partition)) && p.meta.sealed && !p.meta.evicted) {
        names.put(p.name, p.dayStart);
      }
    }
    if (partition != null && names.isEmpty()) {
      throw new IllegalStateException("partition " + partition + " of " + table + " is not sealed (run SEAL first) or does not exist");
    }
    for (Map.Entry<String, Long> e : names.entrySet()) {
      String pn = e.getKey();
      long t0 = System.nanoTime();
      byte[] file;
      int rows;
      // read only this day so already-evicted partitions are not restored
      try (TableReader rd = t.reader(e.getValue(), e.getValue() + io.chronovault.core.Ts.NS_PER_DAY)) {
        TableSnapshot.PartRef ref = rd.parts().stream().filter(r -> r.p().name.equals(pn)).findFirst().orElseThrow();
        rows = ref.rows();
        file = toParquet(t, ref.p(), rows);
      }
      String k = key(table, pn);
      store().put(k, file);
      t.markCold(pn, k);
      long ms = (System.nanoTime() - t0) / 1_000_000;
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("partition", pn);
      m.put("key", k);
      m.put("rows", (long) rows);
      m.put("bytes", (long) file.length);
      m.put("blake3", Blake3.hex(Blake3.hash(file)));
      m.put("export_ms", ms);
      if (evict) {
        t.evict(pn);
        m.put("evicted", true);
      }
      done.add(m);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("table", table);
    out.put("store", store().describe());
    out.put("partitions", done);
    return out;
  }

  /** Encodes every physical row of a partition (all versions, system columns, known_to). */
  static byte[] toParquet(Table t, Partition p, int rows) {
    Schema s = t.schema;
    List<Parquet.Column> cols = new ArrayList<>();
    for (int c = 0; c < s.size(); c++) {
      ColumnDef d = s.get(c);
      Parquet.Kind k = Parquet.Kind.of(d.type());
      boolean[] nulls = new boolean[rows];
      Object vals;
      switch (d.type()) {
        case TIMESTAMP_NS, LONG -> {
          long[] v = new long[rows];
          for (int r = 0; r < rows; r++) {
            v[r] = p.getLong(c, r);
            nulls[r] = v[r] == Nulls.LONG;
          }
          vals = v;
        }
        case INT -> {
          long[] v = new long[rows];
          for (int r = 0; r < rows; r++) {
            int x = p.getInt(c, r);
            v[r] = x;
            nulls[r] = x == Nulls.INT && !s.get(c).name().equals(Schema.QUALITY);
          }
          vals = v;
        }
        case BYTE -> {
          long[] v = new long[rows];
          for (int r = 0; r < rows; r++) {
            v[r] = p.getByte(c, r);
          }
          vals = v;
        }
        case BOOLEAN -> {
          long[] v = new long[rows];
          for (int r = 0; r < rows; r++) {
            byte x = p.getByte(c, r);
            v[r] = x == 1 ? 1 : 0;
            nulls[r] = x == Nulls.BOOL;
          }
          vals = v;
        }
        case DOUBLE -> {
          double[] v = new double[rows];
          for (int r = 0; r < rows; r++) {
            v[r] = p.getDouble(c, r);
            nulls[r] = Double.isNaN(v[r]);
          }
          vals = v;
        }
        case SYMBOL -> {
          SymbolMap sm = t.symbolMap(c);
          String[] dict = sm.values();
          String[] v = new String[rows];
          for (int r = 0; r < rows; r++) {
            int id = p.getInt(c, r);
            v[r] = id < 0 ? null : dict[id];
            nulls[r] = v[r] == null;
          }
          vals = v;
        }
        case VARCHAR -> {
          String[] v = new String[rows];
          for (int r = 0; r < rows; r++) {
            v[r] = p.getString(c, r);
            nulls[r] = v[r] == null;
          }
          vals = v;
        }
        default -> throw new IllegalStateException();
      }
      cols.add(new Parquet.Column(d.name(), k, vals, nulls));
    }
    long[] kt = new long[rows];
    boolean[] ktNull = new boolean[rows];
    for (int r = 0; r < rows; r++) {
      kt[r] = p.knownTo(r);
      ktNull[r] = kt[r] == Long.MAX_VALUE;
    }
    cols.add(new Parquet.Column(KNOWN_TO_COLUMN, Parquet.Kind.TIMESTAMP_NS, kt, ktNull));
    return Parquet.write(cols, rows, "chronovault " + t.name + "/" + p.name);
  }

  /** Decodes a cold Parquet file back into a write batch plus known_to. */
  static ColumnBatch fromParquet(Schema s, Parquet.Table pt, long[] ktOut) {
    ColumnBatch b = new ColumnBatch(s, pt.rows());
    b.size = pt.rows();
    for (int c = 0; c < s.size(); c++) {
      ColumnDef d = s.get(c);
      Parquet.Column col = pt.column(d.name());
      if (col == null) {
        throw new IllegalStateException("cold file is missing column " + d.name());
      }
      boolean[] nl = col.nulls();
      for (int r = 0; r < pt.rows(); r++) {
        switch (d.type()) {
          case TIMESTAMP_NS, LONG -> b.longs(c)[r] = nl[r] ? Nulls.LONG : ((long[]) col.values())[r];
          case INT -> b.ints(c)[r] = nl[r] ? Nulls.INT : (int) ((long[]) col.values())[r];
          case BYTE -> b.bytes(c)[r] = (byte) ((long[]) col.values())[r];
          case BOOLEAN -> b.bytes(c)[r] = nl[r] ? Nulls.BOOL : (byte) ((long[]) col.values())[r];
          case DOUBLE -> b.doubles(c)[r] = nl[r] ? Double.NaN : ((double[]) col.values())[r];
          case VARCHAR, SYMBOL -> b.strings(c)[r] = nl[r] ? null : ((String[]) col.values())[r];
        }
      }
    }
    Parquet.Column kt = pt.column(KNOWN_TO_COLUMN);
    for (int r = 0; r < pt.rows(); r++) {
      ktOut[r] = kt == null || kt.nulls()[r] ? Long.MAX_VALUE : ((long[]) kt.values())[r];
    }
    return b;
  }

  /** Restores an evicted partition from its cold copy after verifying the sealed Merkle root. */
  public void hydrate(Table t, String pn) {
    Partition p = t.partitionsUnsafe().stream().filter(x -> x.name.equals(pn)).findFirst().orElse(null);
    if (p == null || !p.meta.evicted) {
      return;
    }
    byte[] file = store().get(p.meta.coldKey);
    Parquet.Table pt = Parquet.read(file);
    long[] kt = new long[pt.rows()];
    ColumnBatch b = fromParquet(t.schema, pt, kt);
    String expected = p.meta.root;
    long sealKf = p.meta.sealKf;
    long sealRows = p.meta.sealRows;
    t.installHydrated(pn, b, kt, np -> {
      PartitionHasher.Projection proj = PartitionHasher.hash(np, np.rows(), sealKf);
      return proj.count == sealRows && Blake3.hex(proj.root).equals(expected);
    });
    hydrations.incrementAndGet();
    hydratedBytes.addAndGet(file.length);
  }

  /** Column types this codec round-trips (all engine types). */
  public static boolean supports(ColumnType t) {
    return true;
  }
}
