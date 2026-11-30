package io.chronovault.bench;

import io.chronovault.db.Database;
import io.chronovault.exec.SimdKernels;
import io.chronovault.plan.Session;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/** Full-table aggregation and filter queries over 2M SYNTHETIC trades: SIMD on vs off. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class ScanBench {
  @Param({"true", "false"})
  public boolean simd;

  @Param({"2000000"})
  public int rows;

  Path dir;
  Database db;
  Session s;

  @Setup(Level.Trial)
  public void setup() {
    dir = Data.tmp("scan");
    db = Database.open(dir, false);
    s = new Session(db);
    Data.trades(db, s, rows, 100);
    s.execute("SET simd = " + simd);
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    SimdKernels.enabled = true;
    db.close();
    Data.delete(dir);
  }

  @Benchmark
  public Object sumCount() {
    return s.execute("SELECT sum(price), count(*), min(price), max(price) FROM trades").asList();
  }

  @Benchmark
  public Object filterCount() {
    return s.execute("SELECT count(*) FROM trades WHERE price > 200").asList();
  }

  @Benchmark
  public Object groupBySymbol() {
    return s.execute("SELECT symbol, avg(price), sum(size) FROM trades GROUP BY symbol").asList();
  }

  @Benchmark
  public Object ohlc1m() {
    return s.execute("SELECT valid_ts, symbol, first(price), max(price), min(price), last(price), sum(size) FROM trades SAMPLE BY 1m").size();
  }
}
