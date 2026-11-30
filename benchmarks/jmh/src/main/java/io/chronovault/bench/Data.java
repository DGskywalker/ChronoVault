package io.chronovault.bench;

import io.chronovault.db.Database;
import io.chronovault.plan.Session;
import io.chronovault.storage.ColumnBatch;
import io.chronovault.storage.Table;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.SplittableRandom;
import java.util.stream.Stream;

/** SYNTHETIC benchmark data (deterministic). */
final class Data {
  static final long BASE = 1_709_303_400_000_000_000L; // 2024-03-01T14:30Z
  static final long SEC = 1_000_000_000L;

  private Data() {}

  static Path tmp(String name) {
    try {
      return Files.createTempDirectory("cvbench-" + name);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  static void delete(Path p) {
    try (Stream<Path> s = Files.walk(p)) {
      s.sorted(Comparator.reverseOrder()).forEach(x -> x.toFile().delete());
    } catch (IOException ignored) {
      // best effort
    }
  }

  /** trades(symbol, trade_id, price, size, side) over 2 days, in time order. */
  static void trades(Database db, Session s, int rows, int symbols) {
    s.execute("CREATE TABLE trades (symbol SYMBOL, trade_id LONG, price DOUBLE, size DOUBLE, side VARCHAR)");
    Table t = db.table("trades");
    SplittableRandom r = new SplittableRandom(42);
    double[] px = new double[symbols];
    for (int i = 0; i < symbols; i++) {
      px[i] = 20 + r.nextDouble() * 400;
    }
    long step = 2 * 23_400 * SEC / rows;
    int batch = 100_000;
    for (int off = 0; off < rows; off += batch) {
      int n = Math.min(batch, rows - off);
      ColumnBatch b = new ColumnBatch(t.schema, n);
      for (int i = 0; i < n; i++) {
        int k = off + i;
        int sym = r.nextInt(symbols);
        px[sym] *= 1 + (r.nextDouble() - 0.5) * 0.002;
        int row = b.newRow();
        b.set(0, row, "S" + String.format("%03d", sym));
        b.set(1, row, (long) k);
        b.set(2, row, Math.round(px[sym] * 100) / 100.0);
        b.set(3, row, (double) (1 + r.nextInt(500)));
        b.set(4, row, r.nextBoolean() ? "buy" : "sell");
        long day = k < rows / 2 ? 0 : 86_400 * SEC;
        long within = (k < rows / 2 ? k : k - rows / 2) * step;
        b.set(t.schema.validTs(), row, BASE + day + within);
      }
      db.insert("trades", b);
    }
  }

  /** quotes(symbol, bid, ask, bid_size, ask_size) for the same window. */
  static void quotes(Database db, Session s, int rows, int symbols) {
    s.execute("CREATE TABLE quotes (symbol SYMBOL, bid DOUBLE, ask DOUBLE, bid_size DOUBLE, ask_size DOUBLE)");
    Table t = db.table("quotes");
    SplittableRandom r = new SplittableRandom(7);
    double[] px = new double[symbols];
    for (int i = 0; i < symbols; i++) {
      px[i] = 20 + r.nextDouble() * 400;
    }
    long step = 2 * 23_400 * SEC / rows;
    int batch = 100_000;
    for (int off = 0; off < rows; off += batch) {
      int n = Math.min(batch, rows - off);
      ColumnBatch b = new ColumnBatch(t.schema, n);
      for (int i = 0; i < n; i++) {
        int k = off + i;
        int sym = r.nextInt(symbols);
        px[sym] *= 1 + (r.nextDouble() - 0.5) * 0.001;
        int row = b.newRow();
        b.set(0, row, "S" + String.format("%03d", sym));
        b.set(1, row, Math.round(px[sym] * 100) / 100.0 - 0.01);
        b.set(2, row, Math.round(px[sym] * 100) / 100.0 + 0.01);
        b.set(3, row, (double) (100 * (1 + r.nextInt(40))));
        b.set(4, row, (double) (100 * (1 + r.nextInt(40))));
        long day = k < rows / 2 ? 0 : 86_400 * SEC;
        long within = (k < rows / 2 ? k : k - rows / 2) * step;
        b.set(t.schema.validTs(), row, BASE + day + within + 1);
      }
      db.insert("quotes", b);
    }
  }
}
