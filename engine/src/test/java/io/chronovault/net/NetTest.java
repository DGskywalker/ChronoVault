package io.chronovault.net;

import static org.junit.jupiter.api.Assertions.*;

import io.chronovault.TestUtil;
import io.chronovault.cli.Main;
import io.chronovault.db.Database;
import io.chronovault.plan.Session;
import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.junit.jupiter.api.Test;

class NetTest {
  @Test
  void parsesLineProtocol() {
    LineProtocol.Line l = LineProtocol.parse("trades,symbol=BTC\\ USD,venue=x price=1.5,size=3i,side=\"b\\\"uy\",ok=t 1709285400000000000");
    assertEquals("trades", l.table());
    assertEquals("BTC USD", l.tags().get("symbol"));
    assertEquals(1.5, l.fields().get("price"));
    assertEquals(3L, l.fields().get("size"));
    assertEquals("b\"uy", l.fields().get("side"));
    assertEquals(Boolean.TRUE, l.fields().get("ok"));
    assertEquals(1709285400000000000L, l.ts());
    assertNull(LineProtocol.parse("m v=1").ts());
    assertThrows(LineProtocol.ParseException.class, () -> LineProtocol.parse("m"));
    assertThrows(LineProtocol.ParseException.class, () -> LineProtocol.parse("m v=abc"));
    assertThrows(LineProtocol.ParseException.class, () -> LineProtocol.parse("m v=\"open"));
  }

  @Test
  void writeAutoCreatesAndReportsErrors() {
    try (Database db = Database.open(TestUtil.tmp("lp"), false)) {
      Session s = new Session(db);
      LineProtocol.WriteResult w = LineProtocol.write(s, List.of(
          "t,sym=A p=1.0,n=1i 1000", "t,sym=B p=2.0,n=2i 2000", "t,sym=C p=\"bad\",n=3i 3000", "garbage", "# comment"));
      assertEquals(4, w.lines());
      assertEquals(2, w.rows());
      assertEquals(2, w.errors());
      assertEquals(2L, s.execute("SELECT count(*) FROM t").asList().get(0)[0]);
    }
  }

  @Test
  void httpAndIlpEndToEnd() throws Exception {
    try (Database db = Database.open(TestUtil.tmp("http"), false)) {
      Metrics m = new Metrics();
      try (HttpApi api = new HttpApi(db, 0, m); IlpServer ilp = new IlpServer(db, 0, m, 1000)) {
        api.start();
        ilp.start();
        try (Socket sock = new Socket("localhost", ilp.port())) {
          OutputStream os = sock.getOutputStream();
          StringBuilder sb = new StringBuilder();
          for (int i = 0; i < 2500; i++) {
            sb.append("ticks,sym=S").append(i % 5).append(" px=").append(100 + i * 0.01).append(",q=").append(i).append("i ")
                .append(1_709_251_200_000_000_000L + i * 1_000_000L).append('\n');
          }
          os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
          os.flush();
          sock.shutdownOutput();
          sock.getInputStream().readAllBytes();
        }
        HttpClient c = HttpClient.newHttpClient();
        String base = "http://localhost:" + api.port();
        long deadline = System.currentTimeMillis() + 10_000;
        String body = "";
        while (System.currentTimeMillis() < deadline) {
          body = c.send(HttpRequest.newBuilder(URI.create(base + "/query?query=" + URLEncoder.encode("SELECT count(*) FROM ticks", StandardCharsets.UTF_8))).build(),
              HttpResponse.BodyHandlers.ofString()).body();
          if (body.contains("[2500]")) {
            break;
          }
          Thread.sleep(50);
        }
        assertTrue(body.contains("[2500]"), body);
        HttpResponse<String> wr = c.send(HttpRequest.newBuilder(URI.create(base + "/write"))
            .POST(HttpRequest.BodyPublishers.ofString("ticks,sym=S9 px=1.0,q=1i 1709251300000000000\n")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, wr.statusCode(), wr.body());
        HttpResponse<byte[]> ar = c.send(HttpRequest.newBuilder(URI.create(base + "/query?fmt=arrow&query=" + URLEncoder.encode("SELECT valid_ts, sym, px, q FROM ticks WHERE sym = 'S1'", StandardCharsets.UTF_8))).build(),
            HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, ar.statusCode());
        long rows = 0;
        try (RootAllocator al = new RootAllocator();
            ArrowStreamReader rd = new ArrowStreamReader(Channels.newChannel(new ByteArrayInputStream(ar.body())), al)) {
          VectorSchemaRoot root = rd.getVectorSchemaRoot();
          assertEquals(4, root.getSchema().getFields().size());
          while (rd.loadNextBatch()) {
            rows += root.getRowCount();
          }
        }
        assertEquals(500, rows);
        HttpResponse<String> bad = c.send(HttpRequest.newBuilder(URI.create(base + "/query")).POST(HttpRequest.BodyPublishers.ofString("SELEC nope")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, bad.statusCode());
        String metrics = c.send(HttpRequest.newBuilder(URI.create(base + "/metrics")).build(), HttpResponse.BodyHandlers.ofString()).body();
        assertTrue(metrics.contains("chronovault_ilp_rows_total 2501"), metrics);
        assertTrue(metrics.contains("chronovault_query_seconds_count"), metrics);
        assertEquals(200, c.send(HttpRequest.newBuilder(URI.create(base + "/health")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
      }
    }
  }

  @Test
  void cliRunsSqlAndIngest() throws Exception {
    Path dir = TestUtil.tmp("cli");
    Path lp = dir.resolveSibling(dir.getFileName() + ".lp");
    Files.writeString(lp, "q,s=A bid=1.0,ask=1.1 1000\nq,s=B bid=2.0,ask=2.2 2000\n");
    assertEquals(0, Main.run(new String[] {"ingest", lp.toString(), "--data", dir.toString()}));
    assertEquals(0, Main.run(new String[] {"sql", "SELECT count(*) FROM q; SHOW TABLES", "--data", dir.toString()}));
    assertEquals(0, Main.run(new String[] {"snapshot", "s1", "--data", dir.toString()}));
    assertEquals(0, Main.run(new String[] {"tables", "--data", dir.toString()}));
    assertEquals(2, Main.run(new String[] {}));
    assertEquals(2, Main.run(new String[] {"nope", "--data", dir.toString()}));
    assertEquals(List.of("SELECT 'a;b'", "SELECT 2"), Main.splitStatements("SELECT 'a;b'; SELECT 2;"));
  }
}
