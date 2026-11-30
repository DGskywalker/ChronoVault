package io.chronovault.net;

import io.chronovault.db.Database;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/** Prometheus text-format counters and a latency histogram. */
public final class Metrics {
  private static final double[] BUCKETS = {0.001, 0.005, 0.01, 0.05, 0.1, 0.5, 1, 5};
  public static final Metrics GLOBAL = new Metrics();
  private final Map<String, LongAdder> counters = new ConcurrentHashMap<>();
  private final LongAdder[] hist = new LongAdder[BUCKETS.length + 1];
  private final LongAdder histCount = new LongAdder();
  private final AtomicLong histSumNs = new AtomicLong();

  public Metrics() {
    for (int i = 0; i < hist.length; i++) {
      hist[i] = new LongAdder();
    }
  }

  public void inc(String name, long by) {
    counters.computeIfAbsent(name, k -> new LongAdder()).add(by);
  }

  public long get(String name) {
    LongAdder a = counters.get(name);
    return a == null ? 0 : a.sum();
  }

  public void observeQuery(long ns) {
    double s = ns / 1e9;
    int i = 0;
    while (i < BUCKETS.length && s > BUCKETS[i]) {
      i++;
    }
    hist[i].increment();
    histCount.increment();
    histSumNs.addAndGet(ns);
  }

  public String render(Database db) {
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<String, LongAdder> e : new TreeMap<>(counters).entrySet()) {
      sb.append("# TYPE chronovault_").append(e.getKey()).append(" counter\n");
      sb.append("chronovault_").append(e.getKey()).append(' ').append(e.getValue().sum()).append('\n');
    }
    sb.append("# TYPE chronovault_query_seconds histogram\n");
    long cum = 0;
    for (int i = 0; i < BUCKETS.length; i++) {
      cum += hist[i].sum();
      sb.append("chronovault_query_seconds_bucket{le=\"").append(BUCKETS[i]).append("\"} ").append(cum).append('\n');
    }
    cum += hist[BUCKETS.length].sum();
    sb.append("chronovault_query_seconds_bucket{le=\"+Inf\"} ").append(cum).append('\n');
    sb.append("chronovault_query_seconds_sum ").append(histSumNs.get() / 1e9).append('\n');
    sb.append("chronovault_query_seconds_count ").append(histCount.sum()).append('\n');
    if (db != null) {
      sb.append("# TYPE chronovault_tables gauge\nchronovault_tables ").append(db.tableNames().size()).append('\n');
      sb.append("# TYPE chronovault_knowledge_clock gauge\nchronovault_knowledge_clock ").append(db.clock().last()).append('\n');
    }
    return sb.toString();
  }
}
