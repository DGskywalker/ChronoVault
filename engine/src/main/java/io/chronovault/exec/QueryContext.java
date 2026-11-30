package io.chronovault.exec;

/** Per-query controls: deadline (timeout) and cancellation (circuit breaker). */
public final class QueryContext {
  public final long deadlineNanos;
  private volatile boolean cancelled;
  public long rowsScanned;
  public int partitionsScanned;
  public int partitionsPruned;

  public static final class QueryTimeoutException extends RuntimeException {
    public QueryTimeoutException(String m) {
      super(m);
    }
  }

  public QueryContext(long timeoutMs) {
    this.deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L;
  }

  public void cancel() {
    cancelled = true;
  }

  public void check() {
    if (cancelled) {
      throw new QueryTimeoutException("query cancelled");
    }
    if (System.nanoTime() > deadlineNanos) {
      throw new QueryTimeoutException("query timeout exceeded");
    }
  }
}
