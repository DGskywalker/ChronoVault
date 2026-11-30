package io.chronovault.db;

import io.chronovault.bitemporal.ReasonCode;
import io.chronovault.bitemporal.WriteKind;
import io.chronovault.core.ColumnDef;
import io.chronovault.core.ColumnType;
import io.chronovault.core.Schema;
import io.chronovault.core.Ts;
import io.chronovault.integrity.CommitLog;
import io.chronovault.integrity.Signer;
import io.chronovault.storage.ColumnBatch;
import io.chronovault.storage.KnowledgeClock;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/** A ChronoVault database: tables, knowledge clock, commit log and system tables. */
public final class Database implements AutoCloseable {
  public static final String CORRECTIONS_LOG = "corrections_log";
  public static final String QUALITY_METRICS = "quality_metrics";
  public final Path dir;
  private final Map<String, Table> tables = new ConcurrentHashMap<>();
  private final Clock clock;
  private final CommitLog commitLog;
  private final Map<String, Object> extensions = new ConcurrentHashMap<>();

  /** Strictly monotonic knowledge clock; wall time by default, injectable for tests. */
  public static final class Clock implements KnowledgeClock {
    private long last = Long.MIN_VALUE;
    private volatile LongSupplier source = Ts::nowNs;

    @Override
    public synchronized long next() {
      long now = source.getAsLong();
      last = Math.max(now, last == Long.MIN_VALUE ? now : last + 1);
      return last;
    }

    @Override
    public synchronized void observe(long kf) {
      last = Math.max(last, kf);
    }

    public synchronized long last() {
      return last;
    }

    public void setSource(LongSupplier s) {
      source = s;
    }
  }

  private Database(Path dir, boolean sign) {
    this.dir = dir;
    this.clock = new Clock();
    try {
      Files.createDirectories(dir.resolve("_db"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    Signer signer = sign ? Signer.load(dir.resolve("_db")) : null;
    this.commitLog = new CommitLog(dir.resolve("_db").resolve("commitlog.cvl"), signer);
    try (Stream<Path> s = Files.list(dir)) {
      for (Path p : s.toList()) {
        if (Files.exists(p.resolve("_schema.json"))) {
          String n = p.getFileName().toString();
          tables.put(n, Table.open(dir, n, clock));
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    ensureSystemTables();
    io.chronovault.cold.ColdTier.of(this).install();
  }

  public static Database open(Path dir) {
    return new Database(dir, true);
  }

  public static Database open(Path dir, boolean sign) {
    return new Database(dir, sign);
  }

  private void ensureSystemTables() {
    if (!tables.containsKey(CORRECTIONS_LOG)) {
      createTable(
          CORRECTIONS_LOG,
          List.of(
              new ColumnDef("table_name", ColumnType.SYMBOL),
              new ColumnDef("kind", ColumnType.SYMBOL),
              new ColumnDef("reason_code", ColumnType.SYMBOL),
              new ColumnDef("note", ColumnType.VARCHAR),
              new ColumnDef("rows", ColumnType.LONG),
              new ColumnDef("txn", ColumnType.LONG),
              new ColumnDef("batch_hash", ColumnType.VARCHAR)),
          new TableConfig());
    }
    if (!tables.containsKey(QUALITY_METRICS)) {
      createTable(
          QUALITY_METRICS,
          List.of(
              new ColumnDef("table_name", ColumnType.SYMBOL),
              new ColumnDef("symbol", ColumnType.SYMBOL),
              new ColumnDef("rows", ColumnType.LONG),
              new ColumnDef("accepted", ColumnType.LONG),
              new ColumnDef("flagged", ColumnType.LONG),
              new ColumnDef("quarantined", ColumnType.LONG),
              new ColumnDef("rule_hits", ColumnType.VARCHAR)),
          new TableConfig());
    }
  }

  public static boolean isSystem(String name) {
    return name.equals(CORRECTIONS_LOG) || name.equals(QUALITY_METRICS);
  }

  public synchronized Table createTable(String name, List<ColumnDef> cols, TableConfig cfg) {
    String n = name.toLowerCase();
    if (tables.containsKey(n)) {
      throw new IllegalArgumentException("table exists: " + n);
    }
    Table t = Table.create(dir, n, new Schema(cols), cfg, clock);
    tables.put(n, t);
    if (extensions.get("cold") instanceof io.chronovault.cold.ColdTier ct) {
      ct.install();
    }
    if (!isSystem(n)) {
      Map<String, Object> f = new LinkedHashMap<>();
      f.put("table", n);
      commitLog.append("CREATE_TABLE", clock.next(), f);
    }
    return t;
  }

  public Table table(String name) {
    Table t = tables.get(name.toLowerCase());
    if (t == null) {
      throw new IllegalArgumentException("no such table: " + name);
    }
    return t;
  }

  public boolean hasTable(String name) {
    return tables.containsKey(name.toLowerCase());
  }

  public List<String> tableNames() {
    return new ArrayList<>(new TreeMap<>(tables).keySet());
  }

  public Clock clock() {
    return clock;
  }

  public CommitLog commitLog() {
    return commitLog;
  }

  /** Commits a batch and records it in the commit log (and corrections_log when applicable). */
  public Table.CommitResult commit(
      String tableName, ColumnBatch batch, WriteKind kind, ReasonCode reason, String note) {
    Table t = table(tableName);
    if ((kind == WriteKind.CORRECTION || kind == WriteKind.RETRACTION) && reason == ReasonCode.NONE) {
      throw new IllegalArgumentException(kind + " requires a reason_code");
    }
    Table.CommitResult r;
    synchronized (commitLog) {
      r = t.commit(batch, kind, reason, note);
      if (r.rows() == 0 && r.dropped() == 0) {
        return r;
      }
      if (!isSystem(t.name)) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("table", t.name);
        f.put("txn", r.txn());
        f.put("rows", (long) r.rows());
        f.put("batch_hash", r.batchHash());
        f.put("partitions", r.partitions());
        f.put("reasons", reason == ReasonCode.NONE ? List.of() : List.of(reason.name()));
        f.put("note", note);
        commitLog.append(kind.name(), r.knownFrom(), f);
      }
    }
    if (kind != WriteKind.INSERT && !isSystem(t.name)) {
      Table cl = table(CORRECTIONS_LOG);
      ColumnBatch b = new ColumnBatch(cl.schema, 1);
      int row = b.newRow();
      b.set("valid_ts", row, r.knownFrom());
      b.set("table_name", row, t.name);
      b.set("kind", row, kind.name());
      b.set("reason_code", row, reason.name());
      b.set("note", row, note);
      b.set("rows", row, (long) r.rows());
      b.set("txn", row, r.txn());
      b.set("batch_hash", row, r.batchHash());
      cl.commit(b, WriteKind.INSERT, ReasonCode.NONE, null);
    }
    return r;
  }

  public Table.CommitResult insert(String table, ColumnBatch b) {
    return commit(table, b, WriteKind.INSERT, ReasonCode.NONE, null);
  }

  @SuppressWarnings("unchecked")
  public <T> T extension(String key, java.util.function.Supplier<T> make) {
    // not computeIfAbsent: creating one extension may create tables, which touches others
    Object v = extensions.get(key);
    if (v == null) {
      synchronized (extensions) {
        v = extensions.get(key);
        if (v == null) {
          v = make.get();
          Object prev = extensions.putIfAbsent(key, v);
          if (prev != null) {
            v = prev;
          }
        }
      }
    }
    return (T) v;
  }

  @Override
  public void close() {
    for (Table t : tables.values()) {
      t.close();
    }
    tables.clear();
  }
}
