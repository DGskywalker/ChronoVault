package io.chronovault.net;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.chronovault.core.Json;
import io.chronovault.db.Database;
import io.chronovault.exec.QueryContext;
import io.chronovault.plan.Session;
import io.chronovault.sql.SqlException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * HTTP API. {@code GET|POST /query?query=..&fmt=json|arrow&limit=n}, {@code POST /write} (line
 * protocol body), {@code GET /metrics} (Prometheus), {@code GET /health}.
 */
public final class HttpApi implements AutoCloseable {
  private final Database db;
  private final HttpServer server;
  private final Metrics metrics;

  public HttpApi(Database db, int port, Metrics metrics) throws IOException {
    this.db = db;
    this.metrics = metrics;
    server = HttpServer.create(new InetSocketAddress(port), 128);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/query", this::query);
    server.createContext("/write", this::write);
    server.createContext("/metrics", ex -> send(ex, 200, "text/plain; version=0.0.4", metrics.render(db).getBytes(StandardCharsets.UTF_8)));
    server.createContext("/health", ex -> send(ex, 200, "application/json", "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8)));
  }

  public void start() {
    server.start();
  }

  public int port() {
    return server.getAddress().getPort();
  }

  static Map<String, String> params(HttpExchange ex) throws IOException {
    Map<String, String> p = new LinkedHashMap<>();
    String q = ex.getRequestURI().getRawQuery();
    parseForm(q, p);
    if ("POST".equalsIgnoreCase(ex.getRequestMethod()) && ex.getRequestURI().getPath().equals("/query")) {
      String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      String ct = ex.getRequestHeaders().getFirst("Content-Type");
      if (ct != null && ct.contains("application/json")) {
        Json.parseObject(body).forEach((k, v) -> p.put(k, String.valueOf(v)));
      } else if (ct != null && ct.contains("x-www-form-urlencoded")) {
        parseForm(body, p);
      } else if (!body.isBlank()) {
        p.put("query", body);
      }
    }
    return p;
  }

  private static void parseForm(String q, Map<String, String> p) {
    if (q == null || q.isEmpty()) {
      return;
    }
    for (String kv : q.split("&")) {
      int i = kv.indexOf('=');
      String k = URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), StandardCharsets.UTF_8);
      String v = i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8);
      p.put(k, v);
    }
  }

  private void query(HttpExchange ex) throws IOException {
    try {
      Map<String, String> p = params(ex);
      String sql = p.get("query");
      if (sql == null || sql.isBlank()) {
        error(ex, 400, "missing query parameter");
        return;
      }
      Session s = new Session(db);
      if (p.containsKey("timeout_ms")) {
        s.settings.timeoutMs = Long.parseLong(p.get("timeout_ms"));
      }
      long t0 = System.nanoTime();
      Session.Result r = s.execute(sql);
      long el = System.nanoTime() - t0;
      metrics.inc("queries_total", 1);
      metrics.inc("rows_scanned_total", r.rowsScanned);
      metrics.observeQuery(el);
      if ("arrow".equals(p.get("fmt")) && r.rows != null) {
        send(ex, 200, "application/vnd.apache.arrow.stream", ArrowEncoder.encode(r));
      } else {
        int limit = p.containsKey("limit") ? Integer.parseInt(p.get("limit")) : 100_000;
        send(ex, 200, "application/json", Session.toJsonString(r, limit).getBytes(StandardCharsets.UTF_8));
      }
    } catch (QueryContext.QueryTimeoutException e) {
      metrics.inc("query_timeouts_total", 1);
      error(ex, 408, e.getMessage());
    } catch (SqlException | IllegalArgumentException | IllegalStateException e) {
      metrics.inc("query_errors_total", 1);
      error(ex, 400, e.getMessage());
    } catch (RuntimeException e) {
      metrics.inc("query_errors_total", 1);
      error(ex, 500, e.toString());
    }
  }

  private void write(HttpExchange ex) throws IOException {
    if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
      error(ex, 405, "POST line protocol to /write");
      return;
    }
    try {
      String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      LineProtocol.WriteResult wr = LineProtocol.write(new Session(db), Arrays.asList(body.split("\n")));
      metrics.inc("ilp_lines_total", wr.lines());
      metrics.inc("ilp_rows_total", wr.rows());
      metrics.inc("ilp_errors_total", wr.errors());
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("lines", wr.lines());
      m.put("rows", wr.rows());
      m.put("errors", wr.errors());
      m.put("messages", wr.messages());
      send(ex, wr.errors() > 0 && wr.rows() == 0 ? 400 : 200, "application/json", Json.write(m).getBytes(StandardCharsets.UTF_8));
    } catch (RuntimeException e) {
      error(ex, 400, e.getMessage());
    }
  }

  private static void error(HttpExchange ex, int code, String msg) throws IOException {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("error", msg == null ? "error" : msg);
    send(ex, code, "application/json", Json.write(m).getBytes(StandardCharsets.UTF_8));
  }

  private static void send(HttpExchange ex, int code, String type, byte[] body) throws IOException {
    ex.getResponseHeaders().set("Content-Type", type);
    ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
    ex.sendResponseHeaders(code, body.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(body);
    }
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
