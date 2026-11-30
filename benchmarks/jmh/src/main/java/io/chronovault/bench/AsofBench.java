package io.chronovault.bench;

import io.chronovault.db.Database;
import io.chronovault.plan.Session;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/** ASOF JOIN of 500k trades against 1M quotes: streaming merge vs keyed per-symbol index. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class AsofBench {
  @Param({"merge", "keyed"})
  public String algorithm;

  Path dir;
  Database db;
  Session s;

  @Setup(Level.Trial)
  public void setup() {
    dir = Data.tmp("asof");
    db = Database.open(dir, false);
    s = new Session(db);
    Data.trades(db, s, 500_000, 100);
    Data.quotes(db, s, 1_000_000, 100);
    s.execute("SET asof_algorithm = '" + algorithm + "'");
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    db.close();
    Data.delete(dir);
  }

  @Benchmark
  public Object asofJoinAgg() {
    return s.execute("SELECT t.symbol, avg(t.price - mid(q.bid, q.ask)) FROM trades t ASOF JOIN quotes q ON (symbol) GROUP BY t.symbol").asList();
  }
}
