package io.chronovault.integrity;

import static org.junit.jupiter.api.Assertions.*;

import io.chronovault.TestUtil;
import io.chronovault.bitemporal.ReasonCode;
import io.chronovault.bitemporal.WriteKind;
import io.chronovault.core.Ts;
import io.chronovault.db.Database;
import io.chronovault.storage.ColumnBatch;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableConfig;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class IntegrityTest {
  static final long D = Ts.parse("2024-03-01T00:00:00Z");

  @Test
  void blake3MatchesOfficialVectors() {
    String[][] v = {
      {"0", "af1349b9f5f9a1a6a0404dea36dcc9499bcb25c9adc112b7cc9a93cae41f3262"},
      {"1", "2d3adedff11b61f14c886e35afa036736dcd87a74d27b5c1510225d0f592e213"},
      {"1023", "10108970eeda3eb932baac1428c7a2163b0e924c9a9e25b35bba72b28f70bd11"},
      {"1024", "42214739f095a406f3fc83deb889744ac00df831c10daa55189b5d121c855af7"},
      {"1025", "d00278ae47eb27b34faecf67b4fe263f82d5412916c1ffd97c8cb7fb814b8444"},
      {"2048", "e776b6028c7cd22a4d0ba182a8bf62205d2ef576467e838ed6f2529b85fba24a"},
      {"3073", "7124b49501012f81cc7f11ca069ec9226cecb8a2c850cfe644e327d22d3e1cd3"},
      {"31744", "62b6960e1a44bcc1eb1a611a8d6235b6b4b78f32e7abc4fb4c6cdcce94895c47"},
      {"100000", "d93c23eedaf165a7e0be908ba86f1a7a520d568d2d13cde787c8580c5c72cc54"}
    };
    for (String[] x : v) {
      int n = Integer.parseInt(x[0]);
      byte[] d = new byte[n];
      for (int i = 0; i < n; i++) {
        d[i] = (byte) (i % 251);
      }
      assertEquals(x[1], Blake3.hex(Blake3.hash(d)), "java n=" + n);
      assertEquals(x[1], Blake3.hex(Blake3.hashNative(d)), "native n=" + n);
      // incremental updates in odd pieces
      Blake3.Hasher h = new Blake3.Hasher();
      for (int i = 0; i < n; i += 37) {
        h.update(d, i, Math.min(37, n - i));
      }
      assertEquals(x[1], Blake3.hex(h.digest()), "streaming n=" + n);
    }
  }

  @Test
  void merklePathsClimbToRoot() {
    for (int n = 1; n < 40; n++) {
      List<byte[]> leaves = new java.util.ArrayList<>();
      for (int i = 0; i < n; i++) {
        leaves.add(Blake3.hash(new byte[] {(byte) i}));
      }
      byte[] root = Merkle.root(leaves);
      for (int i = 0; i < n; i++) {
        assertArrayEquals(root, Merkle.climb(leaves.get(i), Merkle.path(leaves, i)));
      }
    }
  }

  static Database populated(Path dir, AtomicLong now) {
    Database db = Database.open(dir);
    db.clock().setSource(() -> now.addAndGet(1000));
    TableConfig cfg = new TableConfig();
    cfg.keyColumns = List.of("symbol", "trade_id");
    Table t = db.createTable("trades", TestUtil.tradeCols(), cfg);
    for (int day = 0; day < 4; day++) {
      ColumnBatch b = new ColumnBatch(t.schema, 5000);
      for (int i = 0; i < 5000; i++) {
        int r = b.newRow();
        b.set("symbol", r, i % 3 == 0 ? "BTC" : "ETH");
        b.set("trade_id", r, (long) (day * 10000 + i));
        b.set("price", r, 100.0 + i * 0.01);
        b.set("size", r, 0.5);
        b.set("side", r, i % 5 == 0 ? null : (i % 2 == 0 ? "buy" : "sell"));
        b.set("valid_ts", r, D + day * Ts.NS_PER_DAY + i * Ts.NS_PER_S);
      }
      db.insert("trades", b);
    }
    return db;
  }

  @Test
  void snapshotSurvivesLaterCorrectionsAndDetectsTampering() throws Exception {
    Path dir = TestUtil.tmp("integ");
    AtomicLong now = new AtomicLong(1_000_000);
    String hash;
    try (Database db = populated(dir, now)) {
      Integrity in = Integrity.of(db);
      Map<String, Object> snap = in.createSnapshot("s1", null, null);
      hash = (String) snap.get("hash");
      assertEquals(64, hash.length());
      // a later correction (O3-merged into day 0) must not break the snapshot
      Table t = db.table("trades");
      ColumnBatch c = new ColumnBatch(t.schema, 1);
      int r = c.newRow();
      c.set("symbol", r, "BTC");
      c.set("trade_id", r, 3L);
      c.set("price", r, 999.0);
      c.set("size", r, 0.5);
      c.set("valid_ts", r, D + 3 * Ts.NS_PER_S);
      db.commit("trades", c, WriteKind.CORRECTION, ReasonCode.BUSTED_TRADE, "fat finger");
      assertEquals("PASS", in.verifySnapshot(hash).get("status"));
      // the same K reproduces the same content hash
      long k = ((Number) snap.get("k")).longValue();
      assertEquals(hash, Blake3.hex(in.dbCommit(in.snapshotTables(), k).hash()));
      assertEquals(List.of("2024-03-01", "2024-03-02"), in.seal("trades", 2));
      assertEquals("PASS", in.verifyTable("trades").get("status"));
    }
    // flip one byte in a column file of day 2 (offline)
    Path day2 = Files.list(dir.resolve("trades")).filter(p -> p.getFileName().toString().startsWith("2024-03-02")).findFirst().orElseThrow();
    try (RandomAccessFile f = new RandomAccessFile(day2.resolve("price.d").toFile(), "rw")) {
      f.seek(20_000);
      int b = f.read();
      f.seek(20_000);
      f.write(b ^ 0x40);
    }
    try (Database db = Database.open(dir)) {
      Integrity in = Integrity.of(db);
      @SuppressWarnings("unchecked")
      Map<String, Object> rep = in.verifySnapshot(hash);
      assertEquals("FAIL", rep.get("status"));
      String s = rep.toString();
      assertTrue(s.contains("2024-03-02"), s);
      assertTrue(s.contains("column=price, chunk=1"), s);
      assertTrue(s.contains("partition=2024-03-01, status=PASS"), s);
      assertEquals("FAIL", in.verifyTable("trades").get("status"));
    }
  }

  @Test
  void truncatedFileAndReorderedLogAreDetected() throws Exception {
    Path dir = TestUtil.tmp("integ2");
    AtomicLong now = new AtomicLong(1_000_000);
    String hash;
    try (Database db = populated(dir, now)) {
      hash = (String) Integrity.of(db).createSnapshot("s1", null, null).get("hash");
    }
    Path day1 = Files.list(dir.resolve("trades")).filter(p -> p.getFileName().toString().startsWith("2024-03-03")).findFirst().orElseThrow();
    try (RandomAccessFile f = new RandomAccessFile(day1.resolve("size.d").toFile(), "rw")) {
      f.setLength(1000);
    }
    Path log = dir.resolve("_db/commitlog.cvl");
    List<String> lines = new java.util.ArrayList<>(Files.readAllLines(log));
    String a = lines.get(1);
    lines.set(1, lines.get(2));
    lines.set(2, a);
    Files.write(log, lines);
    try (Database db = Database.open(dir)) {
      Map<String, Object> rep = Integrity.of(db).verifySnapshot(hash);
      String s = rep.toString();
      assertEquals("FAIL", rep.get("status"));
      assertTrue(s.contains("size truncated"), s);
      assertTrue(s.contains("broken chain"), s);
    }
  }

  @Test
  void inclusionProofVerifiesInJava() {
    AtomicLong now = new AtomicLong(1_000_000);
    try (Database db = populated(TestUtil.tmp("proof"), now)) {
      Map<String, Object> p = Integrity.of(db).proveRow("trades", List.of("ETH", 10001L), null);
      @SuppressWarnings("unchecked")
      Map<String, Object> vals = (Map<String, Object>) p.get("values");
      assertEquals(100.01, (Double) vals.get("price"), 1e-9);
      assertEquals("sell", vals.get("side"));
      assertEquals(64, ((String) p.get("snapshot_hash")).length());
    }
  }
}
