package io.chronovault.bench;

import io.chronovault.db.Database;
import io.chronovault.plan.Session;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/** Planner features toggled one at a time: JIT filters and the symbol bitmap index. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class PlannerBench {
  @Param({"on", "off"})
  public String feature;

  Path dir;
  Database db;
  Session s;

  @Setup(Level.Trial)
  public void setup() {
    dir = Data.tmp("plan");
    db = Database.open(dir, false);
    s = new Session(db);
    Data.trades(db, s, 2_000_000, 100);
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    db.close();
    Data.delete(dir);
  }

  @Benchmark
  public Object jitFilter() {
    s.execute("SET jit = " + feature.equals("on"));
    return s.execute("SELECT count(*) FROM trades WHERE (price > 150 AND size < 250) OR (trade_id % 7 = 3 AND price < 100)").asList();
  }

  @Benchmark
  public Object symbolIndex() {
    s.execute("SET symbol_index = " + feature.equals("on"));
    return s.execute("SELECT sum(size), count(*) FROM trades WHERE symbol = 'S042'").asList();
  }
}
