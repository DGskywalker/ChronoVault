package io.chronovault.integrity;

import io.chronovault.bitemporal.VersionKey;
import io.chronovault.bitemporal.Visibility;
import io.chronovault.core.ColumnType;
import io.chronovault.core.Json;
import io.chronovault.core.Schema;
import io.chronovault.core.Ts;
import io.chronovault.db.Database;
import io.chronovault.storage.Partition;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableReader;
import io.chronovault.storage.TableSnapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Sealing, snapshots, verification and inclusion proofs. */
public final class Integrity {
  private final Database db;
  private final Path snapDir;

  public Integrity(Database db) {
    this.db = db;
    this.snapDir = db.dir.resolve("_db").resolve("snapshots");
    try {
      Files.createDirectories(snapDir);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static Integrity of(Database db) {
    return db.extension("integrity", () -> new Integrity(db));
  }

  // ------------------------------------------------------------------ roots

  public record PartCommit(String name, long rows, byte[] root, byte[] treeRoot, List<byte[]> leaves, List<int[]> ids) {}

  public record TableCommit(String name, byte[] root, byte[] merkleRoot, List<PartCommit> parts, Map<String, Integer> symbols, List<byte[]> treeLeaves) {}

  public TableCommit tableCommit(Table t, TableReader rd, long k) {
    List<PartCommit> parts = new ArrayList<>();
    List<byte[]> leaves = new ArrayList<>();
    int[] maxSym = new int[t.schema.size()];
    for (TableSnapshot.PartRef pr : rd.parts()) {
      if (pr.p().meta.minKf > k) {
        continue; // knowledge-time pruning: nothing known yet
      }
      PartitionHasher.Projection p = PartitionHasher.hash(pr.p(), pr.rows(), k);
      if (p.count == 0) {
        continue;
      }
      parts.add(new PartCommit(pr.p().name, p.count, p.root, p.treeRoot, p.leaves, p.leafIds));
      leaves.add(p.root);
      for (int c = 0; c < maxSym.length; c++) {
        maxSym[c] = Math.max(maxSym[c], p.maxSymbol[c]);
      }
    }
    Map<String, Integer> syms = new LinkedHashMap<>();
    for (int c = 0; c < t.schema.size(); c++) {
      if (t.schema.get(c).type() == ColumnType.SYMBOL) {
        syms.put(t.schema.get(c).name(), maxSym[c]);
        leaves.add(PartitionHasher.symbolDictHash(c, rd.symbols(c), maxSym[c]));
      }
    }
    byte[] mr = Merkle.root(leaves);
    return new TableCommit(t.name, PartitionHasher.tableRoot(t.name, mr), mr, parts, syms, leaves);
  }

  public List<String> snapshotTables() {
    List<String> out = new ArrayList<>();
    for (String n : db.tableNames()) {
      if (!n.equals(Database.QUALITY_METRICS) && !n.endsWith("__quarantine")) {
        out.add(n);
      }
    }
    return out;
  }

  // ------------------------------------------------------------------ seal

  /** Seals partitions whose day is older than (max day - sealAfterDays). Returns sealed names. */
  public List<String> seal(String tableName, Integer days) {
    Table t = db.table(tableName);
    int d = days == null ? t.config.sealAfterDays : days;
    List<String> sealed = new ArrayList<>();
    try (TableReader rd = t.reader()) {
      long maxDay = Long.MIN_VALUE;
      for (TableSnapshot.PartRef pr : rd.parts()) {
        maxDay = Math.max(maxDay, pr.p().dayStart);
      }
      long k = rd.snap.lastKf();
      for (TableSnapshot.PartRef pr : rd.parts()) {
        Partition p = pr.p();
        if (p.meta.sealed || p.dayStart > maxDay - (long) d * Ts.NS_PER_DAY) {
          continue;
        }
        PartitionHasher.Projection proj = PartitionHasher.hash(p, pr.rows(), k);
        String root = Blake3.hex(proj.root);
        t.markSealed(p.name, k, proj.count, root, proj.leaves.toArray(new byte[0][]));
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("table", t.name);
        f.put("partition", p.name);
        f.put("rows", (long) proj.count);
        f.put("roots", Map.of(p.name, root));
        db.commitLog().append("SEAL", k, f);
        sealed.add(p.name);
      }
    }
    return sealed;
  }

  /** Re-verifies sealed partitions of a table against their stored leaves. */
  public Map<String, Object> verifyTable(String tableName) {
    Table t = db.table(tableName);
    List<Object> parts = new ArrayList<>();
    boolean ok = true;
    try (TableReader rd = t.reader()) {
      for (TableSnapshot.PartRef pr : rd.parts()) {
        Partition p = pr.p();
        if (!p.meta.sealed) {
          continue;
        }
        PartitionHasher.Projection proj = PartitionHasher.hash(p, pr.rows(), p.meta.sealKf);
        byte[][] stored = readLeaves(p.dir.resolve("_merkle.bin"));
        Map<String, Object> r = compare(t.schema, p, proj, stored, p.meta.sealRows, p.meta.root);
        ok &= "PASS".equals(r.get("status"));
        parts.add(r);
      }
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("table", t.name);
    out.put("status", ok ? "PASS" : "FAIL");
    out.put("partitions", parts);
    return out;
  }

  private Map<String, Object> compare(
      Schema s, Partition p, PartitionHasher.Projection proj, byte[][] stored, long rows, String root) {
    Map<String, Object> r = new LinkedHashMap<>();
    r.put("partition", p.name);
    List<PartitionHasher.Stream> sts = PartitionHasher.streams(s);
    String detail = null;
    if (!p.openWarnings.isEmpty()) {
      detail = String.join("; ", p.openWarnings);
    }
    if (proj.count != rows) {
      detail = (detail == null ? "" : detail + "; ")
          + "row count mismatch: expected " + rows + ", found " + proj.count;
    }
    int n = Math.min(stored.length, proj.leaves.size());
    List<Object> bad = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      if (!java.util.Arrays.equals(stored[i], proj.leaves.get(i))) {
        int[] id = proj.leafIds.get(i);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("column", sts.get(id[0]).name());
        b.put("chunk", (long) id[1]);
        b.put("byte_range", List.of((long) id[1] * PartitionHasher.CHUNK, (long) (id[1] + 1) * PartitionHasher.CHUNK));
        bad.add(b);
      }
    }
    if (stored.length != proj.leaves.size()) {
      detail = (detail == null ? "" : detail + "; ")
          + "leaf count mismatch: expected " + stored.length + ", found " + proj.leaves.size();
    }
    boolean rootOk = Blake3.hex(proj.root).equals(root);
    r.put("status", rootOk && bad.isEmpty() && detail == null ? "PASS" : "FAIL");
    r.put("expected_root", root);
    r.put("actual_root", Blake3.hex(proj.root));
    r.put("mismatched_chunks", bad);
    r.put("detail", detail);
    return r;
  }

  static byte[][] readLeaves(Path f) {
    try {
      if (!Files.exists(f)) {
        return new byte[0][];
      }
      byte[] all = Files.readAllBytes(f);
      byte[][] out = new byte[all.length / 32][];
      for (int i = 0; i < out.length; i++) {
        out[i] = java.util.Arrays.copyOfRange(all, i * 32, i * 32 + 32);
      }
      return out;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // ------------------------------------------------------------------ snapshots

  public record DbCommit(byte[] dbRoot, byte[] hash, List<TableCommit> tables, List<byte[]> tableRoots) {}

  public DbCommit dbCommit(List<String> tables, long k) {
    List<TableCommit> tcs = new ArrayList<>();
    List<byte[]> roots = new ArrayList<>();
    for (String n : new java.util.TreeSet<>(tables)) {
      Table t = db.table(n);
      try (TableReader rd = t.reader()) {
        TableCommit tc = tableCommit(t, rd, k);
        tcs.add(tc);
        roots.add(tc.root());
      }
    }
    byte[] dbr = PartitionHasher.dbRoot(Merkle.root(roots));
    return new DbCommit(dbr, PartitionHasher.snapshotHash(k, dbr), tcs, roots);
  }

  public Map<String, Object> createSnapshot(String name, Long kOrNull, List<String> tables) {
    long k = kOrNull == null ? db.clock().last() : kOrNull;
    List<String> tl = tables == null || tables.isEmpty() ? snapshotTables() : tables;
    if (Files.exists(snapDir.resolve(name + ".json"))) {
      throw new IllegalArgumentException("snapshot exists: " + name);
    }
    DbCommit dc = dbCommit(tl, k);
    try {
      java.io.ByteArrayOutputStream leaves = new java.io.ByteArrayOutputStream();
      List<Object> tj = new ArrayList<>();
      long off = 0;
      for (TableCommit tc : dc.tables()) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", tc.name());
        m.put("root", Blake3.hex(tc.root()));
        m.put("symbols", tc.symbols());
        List<Object> pj = new ArrayList<>();
        for (PartCommit pc : tc.parts()) {
          Map<String, Object> pm = new LinkedHashMap<>();
          pm.put("name", pc.name());
          pm.put("rows", pc.rows());
          pm.put("root", Blake3.hex(pc.root()));
          pm.put("leaf_offset", off);
          pm.put("leaf_count", (long) pc.leaves().size());
          for (byte[] l : pc.leaves()) {
            leaves.write(l);
          }
          off += pc.leaves().size();
          pj.add(pm);
        }
        m.put("partitions", pj);
        tj.add(m);
      }
      Map<String, Object> s = new LinkedHashMap<>();
      s.put("name", name);
      s.put("hash", Blake3.hex(dc.hash()));
      s.put("k", k);
      s.put("k_iso", Ts.format(k));
      s.put("db_root", Blake3.hex(dc.dbRoot()));
      s.put("tables", tj);
      Files.write(snapDir.resolve(name + ".leaves"), leaves.toByteArray());
      Files.writeString(snapDir.resolve(name + ".json"), Json.write(s));
      Map<String, Object> f = new LinkedHashMap<>();
      f.put("snapshot", name);
      f.put("snapshot_hash", Blake3.hex(dc.hash()));
      f.put("as_of_knowledge", k);
      Map<String, Object> roots = new LinkedHashMap<>();
      for (TableCommit tc : dc.tables()) {
        roots.put(tc.name(), Blake3.hex(tc.root()));
      }
      f.put("roots", roots);
      db.commitLog().append("SNAPSHOT", db.clock().next(), f);
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("name", name);
      out.put("hash", Blake3.hex(dc.hash()));
      out.put("k", k);
      out.put("db_root", Blake3.hex(dc.dbRoot()));
      out.put("tables", roots);
      return out;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public List<Map<String, Object>> listSnapshots() {
    List<Map<String, Object>> out = new ArrayList<>();
    try (Stream<Path> s = Files.list(snapDir)) {
      for (Path p : s.sorted().toList()) {
        if (p.toString().endsWith(".json")) {
          Map<String, Object> m = Json.parseObject(Files.readString(p));
          m.remove("tables");
          out.add(m);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  public Map<String, Object> findSnapshot(String hashOrName) {
    try (Stream<Path> s = Files.list(snapDir)) {
      for (Path p : s.toList()) {
        if (p.toString().endsWith(".json")) {
          Map<String, Object> m = Json.parseObject(Files.readString(p));
          if (hashOrName.equals(m.get("hash")) || hashOrName.equals(m.get("name"))
              || (hashOrName.length() >= 8 && ((String) m.get("hash")).startsWith(hashOrName))) {
            return m;
          }
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    throw new IllegalArgumentException("unknown snapshot " + hashOrName);
  }

  /** Recomputes the snapshot from the data and compares it leaf by leaf. */
  @SuppressWarnings("unchecked")
  public Map<String, Object> verifySnapshot(String hashOrName) {
    Map<String, Object> s = findSnapshot(hashOrName);
    long k = ((Number) s.get("k")).longValue();
    byte[][] leaves = readLeaves(snapDir.resolve(s.get("name") + ".leaves"));
    List<Object> tres = new ArrayList<>();
    List<byte[]> troots = new ArrayList<>();
    boolean ok = true;
    for (Object to : (List<Object>) s.get("tables")) {
      Map<String, Object> tm = (Map<String, Object>) to;
      String tn = (String) tm.get("name");
      Map<String, Object> tr = new LinkedHashMap<>();
      tr.put("table", tn);
      if (!db.hasTable(tn)) {
        tr.put("status", "FAIL");
        tr.put("detail", "table missing");
        ok = false;
        tres.add(tr);
        continue;
      }
      Table t = db.table(tn);
      List<Object> pres = new ArrayList<>();
      boolean tok = true;
      try (TableReader rd = t.reader()) {
        TableCommit tc = tableCommit(t, rd, k);
        troots.add(tc.root());
        Map<String, PartCommit> actual = new LinkedHashMap<>();
        for (PartCommit pc : tc.parts()) {
          actual.put(pc.name(), pc);
        }
        Map<String, Partition> phys = new LinkedHashMap<>();
        for (TableSnapshot.PartRef pr : rd.parts()) {
          phys.put(pr.p().name, pr.p());
        }
        for (Object po : (List<Object>) tm.get("partitions")) {
          Map<String, Object> pm = (Map<String, Object>) po;
          String pn = (String) pm.get("name");
          int lo = ((Number) pm.get("leaf_offset")).intValue();
          int lc = ((Number) pm.get("leaf_count")).intValue();
          byte[][] stored = java.util.Arrays.copyOfRange(leaves, lo, lo + lc);
          PartCommit pc = actual.remove(pn);
          Map<String, Object> r;
          if (pc == null) {
            r = new LinkedHashMap<>();
            r.put("partition", pn);
            r.put("status", "FAIL");
            r.put("detail", "partition missing");
          } else {
            PartitionHasher.Projection proj = new PartitionHasher.Projection(null, (int) pc.rows());
            proj.leaves.addAll(pc.leaves());
            proj.leafIds.addAll(pc.ids());
            proj.root = pc.root();
            r = compare(t.schema, phys.get(pn), proj, stored, ((Number) pm.get("rows")).longValue(), (String) pm.get("root"));
          }
          tok &= "PASS".equals(r.get("status"));
          pres.add(r);
        }
        for (String extra : actual.keySet()) {
          Map<String, Object> r = new LinkedHashMap<>();
          r.put("partition", extra);
          r.put("status", "FAIL");
          r.put("detail", "unexpected partition with rows known at K");
          pres.add(r);
          tok = false;
        }
        boolean rootOk = Blake3.hex(tc.root()).equals(tm.get("root"));
        tr.put("status", tok && rootOk ? "PASS" : "FAIL");
        if (tok && !rootOk) {
          tr.put("detail", "symbol dictionary mismatch");
        }
        tr.put("partitions", pres);
      }
      ok &= "PASS".equals(tr.get("status"));
      tres.add(tr);
    }
    byte[] dbr = PartitionHasher.dbRoot(Merkle.root(troots));
    String recomputed = Blake3.hex(PartitionHasher.snapshotHash(k, dbr));
    List<CommitLog.Problem> clp = db.commitLog().verify();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("snapshot", s.get("name"));
    out.put("hash", s.get("hash"));
    out.put("recomputed_hash", recomputed);
    out.put("k", k);
    boolean hashOk = recomputed.equals(s.get("hash"));
    out.put("status", ok && hashOk ? "PASS" : "FAIL");
    out.put("tables", tres);
    List<Object> pl = new ArrayList<>();
    for (CommitLog.Problem p : clp) {
      pl.add(Map.of("line", p.line(), "reason", p.reason()));
    }
    Map<String, Object> cl = new LinkedHashMap<>();
    cl.put("status", clp.isEmpty() ? "PASS" : "FAIL");
    cl.put("problems", pl);
    out.put("commit_log", cl);
    return out;
  }

  // ------------------------------------------------------------------ proofs

  /** Builds an inclusion proof for the version of a key visible at K. */
  public Map<String, Object> proveRow(String tableName, List<Object> keyVals, Long kOrNull) {
    long k = kOrNull == null ? db.clock().last() : kOrNull;
    Table t = db.table(tableName);
    if (t.keyColumns().length == 0) {
      throw new IllegalArgumentException("table has no key columns");
    }
    VersionKey key = t.keyOfValues(keyVals);
    List<String> tables = snapshotTables();
    if (!tables.contains(t.name)) {
      tables.add(t.name);
    }
    DbCommit dc = dbCommit(tables, k);
    try (TableReader rd = t.reader()) {
      for (TableSnapshot.PartRef pr : rd.parts()) {
        Partition p = pr.p();
        for (int r = 0; r < pr.rows(); r++) {
          if (Visibility.visible(p, r, k) && t.keyOf(p, r).equals(key)) {
            return buildProof(t, rd, p, pr.rows(), r, k, dc, keyVals);
          }
        }
      }
    }
    throw new IllegalArgumentException("no visible row for key " + keyVals + " at K=" + k);
  }

  private Map<String, Object> buildProof(
      Table t, TableReader rd, Partition p, int rowLimit, int row, long k, DbCommit dc, List<Object> keyVals) {
    Schema s = t.schema;
    int[] cnt = new int[1];
    int[] sel = PartitionHasher.select(p, rowLimit, k, cnt);
    int proj = 0;
    for (int r = 0; r < row; r++) {
      if (p.knownFrom(r) <= k) {
        proj++;
      }
    }
    TableCommit tc = null;
    for (TableCommit x : dc.tables()) {
      if (x.name().equals(t.name)) {
        tc = x;
      }
    }
    PartCommit pc = null;
    int pIndex = -1;
    for (int i = 0; i < tc.parts().size(); i++) {
      if (tc.parts().get(i).name().equals(p.name)) {
        pc = tc.parts().get(i);
        pIndex = i;
      }
    }
    List<PartitionHasher.Stream> sts = PartitionHasher.streams(s);
    // leaf index base per stream
    Map<Integer, Integer> streamBase = new LinkedHashMap<>();
    for (int i = 0; i < pc.ids().size(); i++) {
      streamBase.putIfAbsent(pc.ids().get(i)[0], i);
    }
    List<Object> chunks = new ArrayList<>();
    List<Object> cols = new ArrayList<>();
    Map<String, Object> values = new LinkedHashMap<>();
    for (int si = 0; si < sts.size(); si++) {
      PartitionHasher.Stream st = sts.get(si);
      ColumnType type = s.get(st.column()).type();
      byte[] data = PartitionHasher.streamBytes(p, st, sel, cnt[0]);
      long from;
      long to;
      if (type != ColumnType.VARCHAR) {
        from = (long) proj * type.width;
        to = from + type.width;
      } else if (!st.varBytes()) {
        from = Math.max(0, (long) (proj - 1) * 8);
        to = (long) proj * 8 + 8;
      } else {
        byte[] offs = PartitionHasher.streamBytes(p, sts.get(si - 1), sel, cnt[0]);
        long end = readLong(offs, proj * 8) & ~Partition.VARCHAR_NULL;
        long start = proj == 0 ? 0 : readLong(offs, (proj - 1) * 8) & ~Partition.VARCHAR_NULL;
        from = start;
        to = end;
      }
      if (to > from) {
        int c0 = (int) (from / PartitionHasher.CHUNK);
        int c1 = (int) ((to - 1) / PartitionHasher.CHUNK);
        for (int ch = c0; ch <= c1; ch++) {
          int li = streamBase.get(si) + ch;
          int off = ch * PartitionHasher.CHUNK;
          int len = Math.min(PartitionHasher.CHUNK, data.length - off);
          Map<String, Object> cm = new LinkedHashMap<>();
          cm.put("stream", (long) si);
          cm.put("stream_name", st.name());
          cm.put("chunk", (long) ch);
          cm.put("data_b64", Base64.getEncoder().encodeToString(java.util.Arrays.copyOfRange(data, off, off + len)));
          cm.put("leaf_index", (long) li);
          cm.put("path", steps(Merkle.path(pc.leaves(), li)));
          chunks.add(cm);
        }
      }
      if (!st.varBytes()) {
        Map<String, Object> cm = new LinkedHashMap<>();
        cm.put("name", s.get(st.column()).name());
        cm.put("type", type.name());
        cm.put("stream", (long) si);
        cols.add(cm);
        values.put(s.get(st.column()).name(), jsonValue(t, rd, p, st.column(), row));
      }
    }
    Map<String, Object> symbolDicts = new LinkedHashMap<>();
    int symLeaf = tc.parts().size();
    for (int c = 0; c < s.size(); c++) {
      if (s.get(c).type() == ColumnType.SYMBOL) {
        int n = tc.symbols().get(s.get(c).name());
        Map<String, Object> sd = new LinkedHashMap<>();
        sd.put("column", (long) c);
        sd.put("values", java.util.Arrays.asList(java.util.Arrays.copyOf(rd.symbols(c), n)));
        sd.put("leaf_index", (long) symLeaf);
        sd.put("path", steps(Merkle.path(tc.treeLeaves(), symLeaf)));
        symbolDicts.put(s.get(c).name(), sd);
        symLeaf++;
      }
    }
    int tIndex = dc.tables().indexOf(tc);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("version", 1L);
    out.put("table", t.name);
    out.put("key", keyVals);
    out.put("k", k);
    out.put("partition", p.name);
    out.put("projected_row", (long) proj);
    out.put("columns", cols);
    out.put("values", values);
    out.put("chunk_size", (long) PartitionHasher.CHUNK);
    out.put("chunks", chunks);
    out.put("symbol_dicts", symbolDicts);
    Map<String, Object> part = new LinkedHashMap<>();
    part.put("name", p.name);
    part.put("rows", pc.rows());
    part.put("tree_root", Blake3.hex(pc.treeRoot()));
    part.put("root", Blake3.hex(pc.root()));
    part.put("leaf_index", (long) pIndex);
    part.put("path", steps(Merkle.path(tc.treeLeaves(), pIndex)));
    out.put("partition_proof", part);
    Map<String, Object> tp = new LinkedHashMap<>();
    tp.put("name", t.name);
    tp.put("merkle_root", Blake3.hex(tc.merkleRoot()));
    tp.put("root", Blake3.hex(tc.root()));
    tp.put("leaf_index", (long) tIndex);
    tp.put("path", steps(Merkle.path(dc.tableRoots(), tIndex)));
    out.put("table_proof", tp);
    out.put("db_root", Blake3.hex(dc.dbRoot()));
    out.put("snapshot_hash", Blake3.hex(dc.hash()));
    return out;
  }

  private static Object jsonValue(Table t, TableReader rd, Partition p, int c, int r) {
    return switch (t.schema.get(c).type()) {
      case TIMESTAMP_NS, LONG -> p.getLong(c, r);
      case DOUBLE -> p.getDouble(c, r);
      case INT -> (long) p.getInt(c, r);
      case SYMBOL -> {
        int id = p.getInt(c, r);
        yield id < 0 ? null : rd.symbols(c)[id];
      }
      case BOOLEAN, BYTE -> (long) p.getByte(c, r);
      case VARCHAR -> p.getString(c, r);
    };
  }

  private static long readLong(byte[] b, int off) {
    long v = 0;
    for (int i = 7; i >= 0; i--) {
      v = (v << 8) | (b[off + i] & 0xFF);
    }
    return v;
  }

  private static List<Object> steps(List<Merkle.Step> path) {
    List<Object> out = new ArrayList<>();
    for (Merkle.Step s : path) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("h", Blake3.hex(s.hash()));
      m.put("side", s.siblingOnLeft() ? "L" : "R");
      out.add(m);
    }
    return out;
  }
}
