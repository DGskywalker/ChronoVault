package io.chronovault.cli;

import io.chronovault.core.Json;
import io.chronovault.db.Database;
import io.chronovault.net.HttpApi;
import io.chronovault.net.IlpServer;
import io.chronovault.net.LineProtocol;
import io.chronovault.net.Metrics;
import io.chronovault.plan.Session;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/** Command-line entry point. */
public final class Main {
  private Main() {}

  static final String USAGE =
      """
      chronovault <command> [options]

        server  [--http 9000] [--ilp 9009]        start HTTP + line-protocol ingest servers
        sql     "<statement>" | -f file.sql        run SQL (statements separated by ';')
        ingest  <file.lp> [--batch 50000]          load a line-protocol file
        snapshot <name>                            CREATE SNAPSHOT <name>
        verify  <snapshot-hash>                    VERIFY SNAPSHOT
        tables                                     SHOW TABLES

      global: --data <dir> (default $CHRONOVAULT_DATA_DIR or ./data/db)
      """;

  public static void main(String[] argv) throws Exception {
    System.exit(run(argv));
  }

  static String opt(List<String> a, String name, String def) {
    int i = a.indexOf(name);
    if (i >= 0 && i + 1 < a.size()) {
      String v = a.get(i + 1);
      a.remove(i + 1);
      a.remove(i);
      return v;
    }
    return def;
  }

  static Path dataDir(List<String> a) {
    String env = System.getenv("CHRONOVAULT_DATA_DIR");
    return Path.of(opt(a, "--data", env == null || env.isBlank() ? "data/db" : env));
  }

  public static int run(String[] argv) throws Exception {
    List<String> a = new ArrayList<>(Arrays.asList(argv));
    if (a.isEmpty() || a.get(0).equals("-h") || a.get(0).equals("--help")) {
      System.out.print(USAGE);
      return a.isEmpty() ? 2 : 0;
    }
    String cmd = a.remove(0);
    Path dir = dataDir(a);
    switch (cmd) {
      case "server" -> {
        int http = Integer.parseInt(opt(a, "--http", env("CHRONOVAULT_HTTP_PORT", "9000")));
        int ilp = Integer.parseInt(opt(a, "--ilp", env("CHRONOVAULT_ILP_PORT", "9009")));
        Database db = Database.open(dir);
        HttpApi api = new HttpApi(db, http, Metrics.GLOBAL);
        IlpServer ing = new IlpServer(db, ilp, Metrics.GLOBAL, 50_000);
        api.start();
        ing.start();
        System.out.println("chronovault: http on :" + api.port() + ", line protocol on :" + ing.port() + ", data " + dir.toAbsolutePath());
        CountDownLatch done = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
          api.close();
          try {
            ing.close();
          } catch (IOException ignored) {
            // shutting down
          }
          db.close();
          done.countDown();
        }));
        done.await();
        return 0;
      }
      case "sql" -> {
        String f = opt(a, "-f", null);
        String text = f != null ? Files.readString(Path.of(f)) : String.join(" ", a);
        try (Database db = Database.open(dir)) {
          Session s = new Session(db);
          for (String st : splitStatements(text)) {
            Session.Result r = s.execute(st);
            System.out.println(Json.write(r.toJson(1000)));
          }
        }
        return 0;
      }
      case "ingest" -> {
        int batch = Integer.parseInt(opt(a, "--batch", "50000"));
        if (a.isEmpty()) {
          System.err.println("ingest: missing file");
          return 2;
        }
        try (Database db = Database.open(dir);
            BufferedReader in = a.get(0).equals("-")
                ? new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))
                : Files.newBufferedReader(Path.of(a.get(0)))) {
          Session s = new Session(db);
          long rows = 0;
          long errs = 0;
          long t0 = System.nanoTime();
          List<String> buf = new ArrayList<>(batch);
          String line;
          while ((line = in.readLine()) != null) {
            buf.add(line);
            if (buf.size() >= batch) {
              LineProtocol.WriteResult w = LineProtocol.write(s, buf);
              rows += w.rows();
              errs += w.errors();
              buf.clear();
            }
          }
          LineProtocol.WriteResult w = LineProtocol.write(s, buf);
          rows += w.rows();
          errs += w.errors();
          double sec = (System.nanoTime() - t0) / 1e9;
          System.out.printf("ingested %d rows (%d errors) in %.2fs = %.0f rows/s%n", rows, errs, sec, rows / sec);
        }
        return 0;
      }
      case "snapshot" -> {
        return sqlOne(dir, "CREATE SNAPSHOT " + a.get(0));
      }
      case "verify" -> {
        return sqlOne(dir, "VERIFY SNAPSHOT '" + a.get(0) + "'");
      }
      case "tables" -> {
        return sqlOne(dir, "SHOW TABLES");
      }
      default -> {
        System.err.println("unknown command " + cmd + "\n" + USAGE);
        return 2;
      }
    }
  }

  static int sqlOne(Path dir, String sql) {
    try (Database db = Database.open(dir)) {
      System.out.println(Json.write(new Session(db).execute(sql).toJson(1000)));
    }
    return 0;
  }

  static String env(String k, String d) {
    String v = System.getenv(k);
    return v == null || v.isBlank() ? d : v;
  }

  /** Splits on ';' outside quotes. */
  public static List<String> splitStatements(String text) {
    List<String> out = new ArrayList<>();
    StringBuilder sb = new StringBuilder();
    boolean q = false;
    for (char c : text.toCharArray()) {
      if (c == '\'') {
        q = !q;
      }
      if (c == ';' && !q) {
        if (!sb.toString().isBlank()) {
          out.add(sb.toString().trim());
        }
        sb.setLength(0);
      } else {
        sb.append(c);
      }
    }
    if (!sb.toString().isBlank()) {
      out.add(sb.toString().trim());
    }
    return out;
  }
}
