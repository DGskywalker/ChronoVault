package io.chronovault.net;

import io.chronovault.db.Database;
import io.chronovault.plan.Session;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * TCP line-protocol ingest. Each connection gets a virtual thread; lines are buffered and committed
 * every {@code batchLines} lines, whenever the socket goes idle, and at disconnect. Errors are
 * written back as {@code ERR ...} lines; the connection stays open.
 */
public final class IlpServer implements AutoCloseable {
  private final Database db;
  private final ServerSocket ss;
  private final Metrics metrics;
  private final int batchLines;
  private volatile boolean running = true;
  private final Thread acceptor;

  public IlpServer(Database db, int port, Metrics metrics, int batchLines) throws IOException {
    this.db = db;
    this.metrics = metrics;
    this.batchLines = batchLines;
    ss = new ServerSocket();
    ss.setReuseAddress(true);
    ss.bind(new InetSocketAddress(port));
    acceptor = Thread.ofPlatform().daemon().name("ilp-accept").unstarted(this::acceptLoop);
  }

  public void start() {
    acceptor.start();
  }

  public int port() {
    return ss.getLocalPort();
  }

  private void acceptLoop() {
    while (running) {
      try {
        Socket s = ss.accept();
        Thread.ofVirtual().start(() -> handle(s));
      } catch (IOException e) {
        if (running) {
          metrics.inc("ilp_accept_errors_total", 1);
        }
      }
    }
  }

  private void handle(Socket sock) {
    metrics.inc("ilp_connections_total", 1);
    Session session = new Session(db);
    try (sock;
        BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8), 1 << 16)) {
      OutputStream out = sock.getOutputStream();
      List<String> buf = new ArrayList<>();
      String line;
      while ((line = in.readLine()) != null) {
        buf.add(line);
        if (buf.size() >= batchLines || !in.ready()) {
          flush(session, buf, out);
        }
      }
      flush(session, buf, out);
    } catch (IOException e) {
      metrics.inc("ilp_io_errors_total", 1);
    }
  }

  private void flush(Session s, List<String> buf, OutputStream out) throws IOException {
    if (buf.isEmpty()) {
      return;
    }
    LineProtocol.WriteResult wr;
    try {
      wr = LineProtocol.write(s, buf);
    } catch (RuntimeException e) {
      buf.clear();
      metrics.inc("ilp_errors_total", 1);
      out.write(("ERR " + e.getMessage() + "\n").getBytes(StandardCharsets.UTF_8));
      out.flush();
      return;
    }
    buf.clear();
    metrics.inc("ilp_lines_total", wr.lines());
    metrics.inc("ilp_rows_total", wr.rows());
    metrics.inc("ilp_errors_total", wr.errors());
    if (wr.errors() > 0) {
      for (String m : wr.messages()) {
        out.write(("ERR " + m + "\n").getBytes(StandardCharsets.UTF_8));
      }
      out.flush();
    }
  }

  @Override
  public void close() throws IOException {
    running = false;
    ss.close();
  }
}
