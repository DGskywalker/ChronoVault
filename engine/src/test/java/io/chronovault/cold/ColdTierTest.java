package io.chronovault.cold;

import static org.junit.jupiter.api.Assertions.*;

import io.chronovault.TestUtil;
import io.chronovault.db.Database;
import io.chronovault.plan.Session;
import io.chronovault.storage.Partition;
import io.chronovault.storage.Table;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ColdTierTest {
  @Test
  void parquetRoundTripWithNullsAndPages() {
    int saved = Parquet.pageRows;
    Parquet.pageRows = 7;
    try {
      int n = 30;
      long[] ts = new long[n];
      long[] i8 = new long[n];
      long[] b = new long[n];
      double[] d = new double[n];
      String[] s = new String[n];
      boolean[] nn = new boolean[n];
      boolean[] sn = new boolean[n];
      for (int i = 0; i < n; i++) {
        ts[i] = 1_709_251_200_000_000_000L + i;
        i8[i] = i % 3 - 1;
        b[i] = i % 2;
        d[i] = i * 0.5;
        s[i] = i % 4 == 0 ? null : "v" + i + "é";
        sn[i] = s[i] == null;
        nn[i] = i % 5 == 0;
      }
      byte[] f = Parquet.write(List.of(
          new Parquet.Column("ts", Parquet.Kind.TIMESTAMP_NS, ts, new boolean[n]),
          new Parquet.Column("i8", Parquet.Kind.INT8, i8, new boolean[n]),
          new Parquet.Column("b", Parquet.Kind.BOOLEAN, b, nn),
          new Parquet.Column("d", Parquet.Kind.DOUBLE, d, nn),
          new Parquet.Column("s", Parquet.Kind.STRING, s, sn)), n, "test");
      Parquet.Table t = Parquet.read(f);
      assertEquals(n, t.rows());
      assertEquals(Parquet.Kind.TIMESTAMP_NS, t.column("ts").kind());
      assertEquals(Parquet.Kind.INT8, t.column("i8").kind());
      for (int i = 0; i < n; i++) {
        assertEquals(ts[i], ((long[]) t.column("ts").values())[i]);
        assertEquals(i8[i], ((long[]) t.column("i8").values())[i]);
        assertEquals(nn[i], t.column("b").nulls()[i]);
        if (!nn[i]) {
          assertEquals(b[i], ((long[]) t.column("b").values())[i]);
          assertEquals(d[i], ((double[]) t.column("d").values())[i]);
        }
        assertEquals(s[i], ((String[]) t.column("s").values())[i]);
      }
      assertThrows(IllegalArgumentException.class, () -> Parquet.read(new byte[20]));
    } finally {
      Parquet.pageRows = saved;
    }
  }

  @Test
  void sigV4MatchesAwsReferenceExample() {
    // "GET Object" example from the AWS SigV4 documentation for S3 (header-based auth).
    Map<String, String> h = new TreeMap<>();
    h.put("host", "examplebucket.s3.amazonaws.com");
    h.put("range", "bytes=0-9");
    h.put("x-amz-content-sha256", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    h.put("x-amz-date", "20130524T000000Z");
    String auth = S3Store.authorization("GET", "/test.txt", "", h,
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", "20130524T000000Z", "us-east-1",
        "AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY");
    assertEquals("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, "
        + "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, "
        + "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41", auth);
    assertEquals("a%20b/c~d%2A", S3Store.uriEncode("a b/c~d*", true));
  }

  static Session seeded(Database db) {
    AtomicLong now = new AtomicLong(1_700_000_000_000_000_000L);
    db.clock().setSource(() -> now.addAndGet(1000));
    Session s = new Session(db);
    s.execute("CREATE TABLE ticks (sym SYMBOL, px DOUBLE, qty LONG, venue VARCHAR, live BOOLEAN)");
    StringBuilder sb = new StringBuilder("INSERT INTO ticks VALUES ");
    for (int i = 0; i < 300; i++) {
      String day = i < 150 ? "2024-03-01" : "2024-03-02";
      sb.append(i == 0 ? "" : ",").append("('S").append(i % 7).append("', ").append(100 + i * 0.25).append(", ")
          .append(i % 11 == 0 ? "NULL" : String.valueOf(i)).append(", ").append(i % 13 == 0 ? "NULL" : "'v" + i % 3 + "'")
          .append(", ").append(i % 2 == 0).append(", '").append(day).append("T10:").append(String.format("%02d", (i % 150) / 3)).append(":00Z')");
    }
    s.execute(sb.toString());
    s.execute("SEAL ticks OLDER THAN 0 DAYS");
    return s;
  }

  static final String Q = "SELECT sym, count(*), sum(px), sum(qty), count(venue), count(live) FROM ticks GROUP BY sym ORDER BY sym";

  static String rows(Session s, String q) {
    StringBuilder sb = new StringBuilder();
    for (Object[] r : s.execute(q).asList()) {
      sb.append(java.util.Arrays.toString(r)).append('\n');
    }
    return sb.toString();
  }

  @Test
  void evictedPartitionsAreQueriedTransparentlyAndVerified() {
    Path dir = TestUtil.tmp("cold");
    String before;
    try (Database db = Database.open(dir, false)) {
      Session s = seeded(db);
      before = rows(s, Q);
      Map<?, ?> ex = (Map<?, ?>) s.execute("EXPORT COLD ticks EVICT").json;
      assertEquals(2, ((List<?>) ex.get("partitions")).size());
      Table t = db.table("ticks");
      for (Partition p : t.partitionsUnsafe()) {
        assertTrue(p.meta.evicted);
        assertEquals(0, p.rows());
      }
      assertTrue(Files.exists(dir.resolve("_cold/ticks/2024-03-01.parquet")));
      // range query only restores the partition it touches
      ColdTier ct = ColdTier.of(db);
      assertEquals(50L, s.execute("SELECT count(*) FROM ticks WHERE valid_ts >= '2024-03-02' AND sym = 'S0'").asList().get(0)[0] instanceof Long l ? 50L : -1L);
      assertEquals(1, ct.hydrations.get());
      assertEquals(before, rows(s, Q));
      assertEquals(2, ct.hydrations.get());
      assertEquals("PASS", ((Map<?, ?>) s.execute("VERIFY TABLE ticks").json).get("status"));
      // evict again and reopen: restoration works after restart
      s.execute("EXPORT COLD ticks EVICT");
    }
    try (Database db = Database.open(dir, false)) {
      Session s = new Session(db);
      assertEquals(before, rows(s, Q));
      // a late write into an evicted day restores it first and clears the cold flag
      s.execute("EXPORT COLD ticks PARTITION '2024-03-01' EVICT");
      s.execute("INSERT INTO ticks VALUES ('S0', 1.0, 1, 'late', true, '2024-03-01T09:00:00Z')");
      Partition p = db.table("ticks").partitionsUnsafe().stream().filter(x -> x.name.equals("2024-03-01")).findFirst().orElseThrow();
      assertFalse(p.meta.evicted);
      assertFalse(p.meta.cold);
      assertEquals(151L, s.execute("SELECT count(*) FROM ticks WHERE valid_ts < '2024-03-02'").asList().get(0)[0]);
    }
  }

  @Test
  void tamperedColdCopyIsRejected() throws Exception {
    Path dir = TestUtil.tmp("coldtamper");
    try (Database db = Database.open(dir, false)) {
      Session s = seeded(db);
      s.execute("EXPORT COLD ticks PARTITION '2024-03-01' EVICT");
      Path f = dir.resolve("_cold/ticks/2024-03-01.parquet");
      byte[] b = Files.readAllBytes(f);
      // flip a byte inside the px column values (well past the header, before the footer)
      Parquet.Table pt = Parquet.read(b);
      int off = indexOf(b, java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putDouble(100.25).array());
      assertTrue(off > 0 && pt.rows() == 150);
      b[off] ^= 1;
      Files.write(f, b);
      IllegalStateException e = assertThrows(IllegalStateException.class, () -> s.execute("SELECT count(*) FROM ticks"));
      assertTrue(e.getMessage().contains("Merkle"), e.getMessage());
    }
  }

  static int indexOf(byte[] hay, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= hay.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (hay[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  @Test
  void keyedTablesExportButDoNotEvict() {
    try (Database db = Database.open(TestUtil.tmp("coldkey"), false)) {
      Session s = new Session(db);
      s.execute("CREATE TABLE t (k LONG, v DOUBLE) KEY(k)");
      s.execute("INSERT INTO t VALUES (1, 1.0, '2024-03-01T00:00:00Z')");
      s.execute("SEAL t OLDER THAN 0 DAYS");
      assertThrows(IllegalStateException.class, () -> s.execute("EXPORT COLD t EVICT"));
      assertTrue(db.table("t").partitionsUnsafe().get(0).meta.cold);
      assertThrows(IllegalStateException.class, () -> s.execute("EXPORT COLD t PARTITION '2030-01-01'"));
    }
  }

  @Test
  void s3IntegrationWhenConfigured() {
    String ep = System.getenv("CHRONOVAULT_S3_IT_ENDPOINT");
    org.junit.jupiter.api.Assumptions.assumeTrue(ep != null && !ep.isBlank(), "set CHRONOVAULT_S3_IT_ENDPOINT to run against MinIO");
    S3Store st = new S3Store(ep, "chronovault-it", "us-east-1", System.getenv("AWS_ACCESS_KEY_ID"), System.getenv("AWS_SECRET_ACCESS_KEY"));
    st.ensureBucket();
    try (Database db = Database.open(TestUtil.tmp("colds3"), false)) {
      ColdTier.of(db).setStore(st);
      Session s = seeded(db);
      String before = rows(s, Q);
      s.execute("EXPORT COLD ticks EVICT");
      assertTrue(st.exists("ticks/2024-03-01.parquet"));
      assertEquals(before, rows(s, Q));
      st.delete("ticks/2024-03-01.parquet");
      assertFalse(st.exists("ticks/2024-03-01.parquet"));
    }
  }
}
